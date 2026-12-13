import { describe, expect, it } from 'vitest'
import { highlightText, normalizeKnowledgeContent, plainSnippet, renderMarkdown } from '../utils/markdown'

describe('markdown utils', () => {
  it('搜索高亮会先转义 HTML', () => {
    const html = highlightText('<b>计算机</b>基础', '计算机')
    expect(html).toContain('&lt;b&gt;')
    expect(html).toContain('<mark')
    expect(html).not.toContain('<b>')

    // 搜索 lt 时不得劈裂 <stdio.h> 转义后的 &lt; 实体，且搜索 <stdio.h> 可直接高亮
    const entitySafe = highlightText('#include <stdio.h> alt', 'lt')
    expect(entitySafe).toContain('&lt;stdio.h&gt;')
    expect(entitySafe).not.toContain('&l<mark')
    expect(entitySafe).toContain('a<mark')

    const angleHit = highlightText('#include <stdio.h>', '<stdio.h>')
    expect(angleHit).toContain('<mark')
    expect(angleHit).toContain('&lt;stdio.h&gt;</mark>')
  })

  it('表格文本片段不保留管道和分隔线', () => {
    const text = plainSnippet('| 内存 | 外存 |\n| --- | --- |\n| 快 | 慢 |')
    expect(text).not.toContain('|')
    expect(text).not.toContain('---')
    expect(text).toContain('内存')
  })

  it('搜索片段保留代码尖括号', () => {
    expect(plainSnippet('#include <stdio.h>')).toContain('<stdio.h>')
  })

  it('Markdown 渲染会转义原始 HTML', () => {
    const html = renderMarkdown('<script>alert(1)</script>')
    expect(html).not.toContain('<script>')
    expect(html).toContain('&lt;script&gt;')
  })

  it('Markdown 渲染拦截实体编码与前导空白伪装的危险协议链接和图片', () => {
    const entityLink = renderMarkdown('[点我](&#106;avascript:alert(1))')
    expect(entityLink).not.toMatch(/javascript:/i)
    expect(entityLink).toContain('href="#"')

    const spacedLink = renderMarkdown('[点我](  JaVaScRiPt:alert(1))')
    expect(spacedLink).not.toMatch(/javascript:/i)
    expect(spacedLink).toContain('href="#"')

    const dataImg = renderMarkdown('![x](data:text/html,<script>alert(1)</script>)')
    expect(dataImg).not.toMatch(/data:/i)

    // 越界数字实体不会抛 RangeError 且仍拦截危险协议
    const hugeEntity = renderMarkdown('[点我](&#9999999999;javascript:alert(1))')
    expect(hugeEntity).not.toMatch(/javascript:/i)
    expect(hugeEntity).toContain('href="#"')

    const safeLink = renderMarkdown('[官网](https://quiz.teacher-wishes.asia/chapters)')
    expect(safeLink).toContain('href="https://quiz.teacher-wishes.asia/chapters"')
  })

  it('Markdown 渲染阻断反引号逃逸属性、图片 mailto 协议与 NUL 占位符碰撞，同时保留正常行内代码', () => {
    const parseDom = (html: string) => {
      const box = document.createElement('div')
      box.innerHTML = html
      return box
    }

    const imgSrcAttack = renderMarkdown('![x](`" onerror="alert(1)`)')
    expect(imgSrcAttack).not.toContain('onerror="')
    expect(parseDom(imgSrcAttack).querySelector('img')?.hasAttribute('onerror')).toBe(false)

    const linkHrefAttack = renderMarkdown('[点我](`" onmouseover="alert(1)`)')
    expect(linkHrefAttack).not.toContain('onmouseover="')
    expect(parseDom(linkHrefAttack).querySelector('a')?.hasAttribute('onmouseover')).toBe(false)

    const imgAltAttack = renderMarkdown('![`" onload="alert(1)](/qimg/a.png)')
    expect(imgAltAttack).not.toContain('onload="')
    expect(parseDom(imgAltAttack).querySelector('img')?.hasAttribute('onload')).toBe(false)

    const mailtoImg = renderMarkdown('![x](mailto:a@b.com)')
    expect(mailtoImg).not.toContain('<img')

    const nulCollision = renderMarkdown('\u0000MEDIA_0\u0000 \u0000CODE_0\u0000 [官网](https://quiz.teacher-wishes.asia)')
    expect(nulCollision).not.toContain('\u0000')
    expect(nulCollision.match(/<a /g)?.length ?? 0).toBe(1)

    // 正常特性回归
    const normalCode = renderMarkdown('函数 `a < b && "x"` 正常')
    expect(normalCode).toContain('<code>a &lt; b &amp;&amp; &quot;x&quot;</code>')

    const linkWithCode = renderMarkdown('[`foo`](https://quiz.teacher-wishes.asia)')
    expect(linkWithCode).toContain('<a href="https://quiz.teacher-wishes.asia"><code>foo</code></a>')

    const normalImg = renderMarkdown('![图1](/qimg/1.png)')
    expect(normalImg).toContain('<img src="/qimg/1.png" alt="图1">')
  })

  it('代码块里的尖括号只转义一次', () => {
    const html = renderMarkdown('```c\n#include <stdio.h>\n```')
    expect(html).toContain('#include &lt;stdio.h&gt;')
    expect(html).not.toContain('&amp;lt;')
  })

  it('知识点清洗去除重复标题和 HTML 片段', () => {
    const content = normalizeKnowledgeContent(
      '<p>计算机基本原理</p><br/>内存储器&nbsp;是主存。',
      '计算机基本原理',
    )
    expect(content).not.toContain('<p>')
    expect(content).not.toContain('<br')
    expect(content).not.toContain('&nbsp;')
    expect(content).not.toContain('计算机基本原理')
    expect(content).toContain('内存储器 是主存')
  })

  it('清洗不会误删代码里的尖括号', () => {
    const content = normalizeKnowledgeContent('#include <stdio.h>\nint main() { }')
    expect(content).toContain('#include <stdio.h>')
    expect(content).toContain('int main()')
  })
})
