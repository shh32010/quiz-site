/**
 * 动态路由参数校验与 SSR 状态码推导工具。
 * 注意：Nuxt `definePageMeta` 属于编译期宏，页面内的内联正则需与本文件保持一致。
 */

/** 校验 32 位安全正整数路由参数（1 ~ 999,999,999，覆盖真题卷、讲义节、知识点 ID） */
export function isPositiveIntParam(raw: unknown): boolean {
  return typeof raw === 'string' && /^[1-9]\d{0,8}$/.test(raw)
}

/** 校验章节路由参数：支持正整数真实章节 ID 与负整数虚拟“综合题”节点 ID（-100000 - rootId，恒 <= -100001） */
export function isChapterIdParam(raw: unknown): boolean {
  if (typeof raw !== 'string' || !/^-?[1-9]\d{0,8}$/.test(raw)) return false
  const n = Number(raw)
  return n > 0 || n <= -100001
}

/** 校验知识库课程路由参数：仅允许理论 A/B 与实操技能 S1~S6 */
export function isValidCourseParam(raw: unknown): boolean {
  return typeof raw === 'string' && /^(?:[AB]|S[1-6])$/i.test(raw)
}

/**
 * 推导公开 SSR 页面的真实 HTTP 响应状态码：
 * - 资源存在 -> null（维持 200 OK）
 * - 接口明确返回 404 或正常空载荷 -> 404（消除 Soft 404）
 * - 上游后端瞬时 5xx / 重启断连 / 超时 -> 503（防止搜索引擎误删已收录索引）
 */
export function resolveSsrResourceStatus(
  hasResource: boolean,
  fetchError?: { statusCode?: number; status?: number } | null,
): 404 | 503 | null {
  if (hasResource) return null
  if (!fetchError) return 404
  const code = Number(fetchError.statusCode ?? fetchError.status ?? 0)
  return code === 404 ? 404 : 503
}
