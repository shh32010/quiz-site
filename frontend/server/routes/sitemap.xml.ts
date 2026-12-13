// 动态 sitemap：入口页 + 章节树 + 真题卷；单路后端异常时仅降级缓存并保留其余已获取路径
import {
  buildSitemapFromSettled,
  type SitemapChapterNode,
  type SitemapKnowledgeNode,
} from '~/utils/sitemap'

export default defineEventHandler(async (event) => {
  const api = String(useRuntimeConfig(event).apiBase || 'http://127.0.0.1:8080')
  const [chapters, papers, knowledge] = await Promise.allSettled([
    $fetch<SitemapChapterNode[]>(`${api}/api/chapters/tree`, { timeout: 4000 }),
    $fetch<Array<{ id: number }>>(`${api}/api/papers`, { timeout: 4000 }),
    $fetch<SitemapKnowledgeNode[]>(`${api}/api/knowledge/tree`, { timeout: 4000 }),
  ])

  const { xml, degraded } = buildSitemapFromSettled({ chapters, papers, knowledge })

  setHeader(event, 'content-type', 'application/xml; charset=utf-8')
  setHeader(event, 'cache-control', degraded ? 'public, max-age=60' : 'public, max-age=3600')
  return xml
})
