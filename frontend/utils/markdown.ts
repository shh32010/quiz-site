function escapeHtml(text: string): string {
  return (text ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;')
}

function escapeAttr(text: string): string {
  return escapeHtml(text)
}

function safeCodePoint(code: number): string {
  return Number.isInteger(code) && code >= 0 && code <= 0x10ffff
    ? String.fromCodePoint(code)
    : ''
}

/** 解码实体并剥离控制字符后校验 URL 协议白名单，阻断编码/空白伪装的 javascript:/data:/vbscript: XSS */
function sanitizeUrl(raw: string | null | undefined, fallback: string, allowMailto = true): string {
  const value = (raw ?? '').trim()
  if (!value) return fallback
  const decoded = value
    .replace(/&#x([0-9a-f]+);?/gi, (_, hex) => safeCodePoint(parseInt(hex, 16)))
    .replace(/&#(\d+);?/g, (_, dec) => safeCodePoint(parseInt(dec, 10)))
    .replace(/&colon;/gi, ':')
    .replace(/&tab;/gi, '\t')
    .replace(/&newline;/gi, '\n')
    .replace(/[\u0000-\u0020]+/g, '')
    .toLowerCase()

  // 允许单斜杠站内路径、锚点、相对路径；禁止正反斜杠协议相对 // 或 \\ 与非白名单 scheme
  if (/^[/\\]{2}/.test(decoded)) return fallback
  if (/^[a-z][a-z0-9+.-]*:/.test(decoded)) {
    const allowed = allowMailto ? /^(https?:|mailto:)/ : /^https?:/
    if (!allowed.test(decoded)) return fallback
  }
  return value
}

/** 搜索关键词高亮（在原始文本上定位关键词并对各段分别转义 HTML，防止劈裂 &lt; 等实体且支持搜含符号关键词） */
export function highlightText(text: string, keyword: string): string {
  const raw = text ?? ''
  const kw = (keyword ?? '').trim()
  if (!kw) return escapeHtml(raw)
  const escapedKw = kw.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
  const re = new RegExp(escapedKw, 'gi')
  let out = ''
  let last = 0
  let m: RegExpExecArray | null
  while ((m = re.exec(raw)) !== null) {
    out += escapeHtml(raw.slice(last, m.index))
    out += `<mark style="background:rgb(var(--warn-bg));color:inherit;border-radius:2px;padding:0 2px">${escapeHtml(m[0])}</mark>`
    last = m.index + m[0].length
  }
  out += escapeHtml(raw.slice(last))
  return out
}

/** 仅渲染元素内容区的行内反引号代码，禁止用于属性或 URL 上下文 */
function renderCodeOnly(text: string): string {
  let out = ''
  let plain = ''
  let i = 0
  while (i < text.length) {
    if (text[i] === '`') {
      const end = text.indexOf('`', i + 1)
      if (end > i + 1) {
        if (plain) {
          out += escapeHtml(plain)
          plain = ''
        }
        out += `<code>${escapeHtml(text.slice(i + 1, end))}</code>`
        i = end + 1
        continue
      }
    }
    plain += text[i]
    i += 1
  }
  if (plain) out += escapeHtml(plain)
  return out
}

/** 单遍从左到右扫描行内 Markdown，不使用占位符二次替换，阻断代码标记注入属性/URL */
function renderInlineSafe(line: string): string {
  const src = (line ?? '').replace(/\u0000/g, '')
  let out = ''
  let plain = ''
  let i = 0

  const flushPlain = () => {
    if (plain) {
      out += escapeHtml(plain)
      plain = ''
    }
  }

  while (i < src.length) {
    const ch = src[i]
    if (ch === '`') {
      const end = src.indexOf('`', i + 1)
      if (end > i + 1) {
        flushPlain()
        out += `<code>${escapeHtml(src.slice(i + 1, end))}</code>`
        i = end + 1
        continue
      }
    } else if (ch === '!' && src[i + 1] === '[') {
      const closeBracket = src.indexOf(']', i + 2)
      if (closeBracket >= i + 2 && src[closeBracket + 1] === '(') {
        const closeParen = src.indexOf(')', closeBracket + 2)
        if (closeParen !== -1) {
          flushPlain()
          const alt = src.slice(i + 2, closeBracket)
          const rawHref = src.slice(closeBracket + 2, closeParen)
          const safeSrc = sanitizeUrl(rawHref, '', false)
          out += safeSrc
            ? `<img src="${escapeAttr(safeSrc)}" alt="${escapeAttr(alt)}">`
            : escapeHtml(alt)
          i = closeParen + 1
          continue
        }
      }
    } else if (ch === '[') {
      const closeBracket = src.indexOf(']', i + 1)
      if (closeBracket > i + 1 && src[closeBracket + 1] === '(') {
        const closeParen = src.indexOf(')', closeBracket + 2)
        if (closeParen !== -1) {
          flushPlain()
          const label = src.slice(i + 1, closeBracket)
          const rawHref = src.slice(closeBracket + 2, closeParen)
          const safeHref = sanitizeUrl(rawHref, '#', true)
          out += `<a href="${escapeAttr(safeHref)}">${renderCodeOnly(label)}</a>`
          i = closeParen + 1
          continue
        }
      }
    }
    plain += ch
    i += 1
  }
  flushPlain()
  return out
}

/**
 * 轻量零依赖安全 Markdown 渲染（兼容旧版工具契约）：
 * 转义全部原始 HTML，代码块内容只转义一次，链接与图片严格执行协议白名单消毒。
 */
export function renderMarkdown(text: string): string {
  const raw = (text ?? '').replace(/\r\n?/g, '\n')
  if (!raw.trim()) return ''

  const blocks: string[] = []
  const fenceRe = /```([a-zA-Z0-9_-]*)\n([\s\S]*?)```/g
  let last = 0
  let m: RegExpExecArray | null
  while ((m = fenceRe.exec(raw)) !== null) {
    const before = raw.slice(last, m.index).trim()
    if (before) {
      for (const p of before.split(/\n{2,}/)) {
        blocks.push(`<p>${p.split('\n').map(renderInlineSafe).join('<br>')}</p>`)
      }
    }
    const lang = m[1] ? ` class="language-${escapeAttr(m[1])}"` : ''
    blocks.push(`<pre><code${lang}>${escapeHtml(m[2])}</code></pre>`)
    last = m.index + m[0].length
  }
  const rest = raw.slice(last).trim()
  if (rest) {
    for (const p of rest.split(/\n{2,}/)) {
      blocks.push(`<p>${p.split('\n').map(renderInlineSafe).join('<br>')}</p>`)
    }
  }
  return blocks.join('\n')
}

/**
 * 知识点内容展示前清洗：
 * - 统一换行、<br>、常见 HTML 实体和段落标签
 * - 保留图片并转成 Markdown
 * - 去掉与知识点标题重复的首行标题
 */
export function normalizeKnowledgeContent(text: string, title = ''): string {
  let value = (text ?? '')
    .replace(/\r\n?/g, '\n')
    .replace(/<br\s*\/?>/gi, '\n')
    .replace(/<p\b[^>]*>/gi, '')
    .replace(/<\/p>/gi, '\n\n')
    .replace(/<img[^>]+src=["']([^"']+)["'][^>]*>/gi, '![]($1)')
    .replace(/&nbsp;/gi, ' ')
    .replace(/&quot;/gi, '"')
    .replace(/&#x27;|&#39;/gi, "'")
    .replace(/&lt;/gi, '<')
    .replace(/&gt;/gi, '>')
    .replace(/&amp;/gi, '&')
    .replace(/\n{3,}/g, '\n\n')
    .trim()

  if (title.trim()) {
    const lines = value.split('\n')
    const first = lines.findIndex(line => line.trim())
    if (first >= 0) {
      const heading = lines[first]!.replace(/^#{1,6}\s*/, '').replace(/^[-*]\s*/, '').trim()
      if (heading === title.trim()) {
        lines.splice(first, 1)
        value = lines.join('\n').replace(/^\n+/, '')
      }
    }
  }
  return value
}

/** 搜索/列表用的纯文本片段 */
export function plainSnippet(text: string, max = 140): string {
  const plain = (text ?? '')
    // 去掉知识库颜色定界符，避免摘要里出现 ==/^^/@@
    .replace(/==|\^\^|@@/g, '')
    .replace(/[#*_`~\[\]()|]/g, ' ')
    .replace(/-{3,}/g, ' ')
    .replace(/\s+/g, ' ')
    .trim()
  return plain.length > max ? `${plain.slice(0, max)}…` : plain
}
