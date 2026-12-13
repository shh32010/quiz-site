/**
 * 动态 Sitemap 构造与局部降级容错工具。
 */

export interface SitemapChapterNode {
  id: number
  code?: string | null
  level?: number
  questionCount?: number
  children?: SitemapChapterNode[]
}

export interface SitemapKnowledgeNode {
  id: number
  code: string | null
  level: number
  kpCount?: number
  children?: SitemapKnowledgeNode[]
}

const DEFAULT_BASE_URL = 'https://quiz.teacher-wishes.asia'

function courseOf(code: string | null): string | null {
  if (!code) return null
  if (/^A\d/.test(code)) return 'A'
  if (/^B\d/.test(code)) return 'B'
  if (/^S[1-6]$/.test(code)) return code
  return null
}

/**
 * 转义 XML 文本节点与 URL 中的特殊字符。
 */
export function escapeSitemapXml(value: string): string {
  return value
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&apos;')
}

/**
 * 汇总 Promise.allSettled 结果生成 sitemap XML；任意数据源失败仅标记 degraded，保留其余已获取路径。
 */
export function buildSitemapFromSettled(settled: {
  chapters: PromiseSettledResult<SitemapChapterNode[] | null | undefined>
  papers: PromiseSettledResult<Array<{ id: number }> | null | undefined>
  knowledge: PromiseSettledResult<SitemapKnowledgeNode[] | null | undefined>
}, base = DEFAULT_BASE_URL): { xml: string; degraded: boolean } {
  const paths = new Set(['/', '/chapters', '/knowledge', '/papers'])
  const degraded = settled.chapters.status === 'rejected'
    || settled.papers.status === 'rejected'
    || settled.knowledge.status === 'rejected'

  if (settled.chapters.status === 'fulfilled') {
    const walk = (nodes: SitemapChapterNode[]) => {
      for (const node of nodes) {
        // 虚拟“综合题”负数节点与 0 题空章节不写入公开 sitemap
        if (node.id > 0 && (node.questionCount ?? 1) > 0) paths.add(`/chapters/${node.id}`)
        if (node.children?.length) walk(node.children)
      }
    }
    walk(settled.chapters.value ?? [])
  }

  if (settled.papers.status === 'fulfilled') {
    for (const paper of settled.papers.value ?? []) {
      if (paper.id > 0) paths.add(`/papers/${paper.id}`)
    }
  }

  if (settled.knowledge.status === 'fulfilled') {
    const courses = new Set<string>()
    const walkKnowledge = (nodes: SitemapKnowledgeNode[]) => {
      for (const node of nodes) {
        const course = courseOf(node.code)
        if (course) courses.add(course)
        if (node.level === 2 && node.id > 0 && (node.kpCount ?? 1) > 0) paths.add(`/knowledge/section/${node.id}`)
        if (node.children?.length) walkKnowledge(node.children)
      }
    }
    walkKnowledge(settled.knowledge.value ?? [])
    for (const course of courses) paths.add(`/knowledge/course/${course}`)
  }

  const urls = [...paths]
    .map(path => `<url><loc>${escapeSitemapXml(base + path)}</loc></url>`)
    .join('')

  return {
    xml: `<?xml version="1.0" encoding="UTF-8"?><urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">${urls}</urlset>`,
    degraded,
  }
}
