/**
 * URL 查询参数脱敏与访问统计过滤工具。
 */

const PRIVATE_TRACK_PREFIXES = ['/api/', '/admin', '/verify-email', '/login', '/reset', '/forgot'] as const

/**
 * 判断路径是否匹配排除前缀（精确命中前缀或紧跟斜杠/查询串）。
 */
function matchesExcludedPrefix(path: string, prefix: string): boolean {
  if (prefix.endsWith('/')) return path.startsWith(prefix)
  return path === prefix || path.startsWith(`${prefix}/`) || path.startsWith(`${prefix}?`)
}

/**
 * 从 URL 或相对路径中移除指定查询参数，保留其余查询与哈希。
 */
export function stripQueryParam(href: string, param: string): string {
  try {
    const parsed = new URL(href, 'http://localhost')
    if (!parsed.searchParams.has(param)) return `${parsed.pathname}${parsed.search}${parsed.hash}`
    parsed.searchParams.delete(param)
    return `${parsed.pathname}${parsed.search}${parsed.hash}`
  } catch {
    return href
  }
}

/**
 * 客户端挂载读取敏感参数后，通过 replaceState 从地址栏与历史记录中擦除该参数。
 */
export function scrubLocationQueryParam(param: string): void {
  if (typeof window === 'undefined' || !window.location || !window.history?.replaceState) return
  try {
    const parsed = new URL(window.location.href)
    if (!parsed.searchParams.has(param)) return
    parsed.searchParams.delete(param)
    const clean = `${parsed.pathname}${parsed.search}${parsed.hash}`
    window.history.replaceState(window.history.state, '', clean)
  } catch {
    // 受限环境不允许 replaceState 时静默忽略
  }
}

/**
 * 判断页面路径是否允许写入访问统计（屏蔽管理端、认证与一次性令牌页）。
 */
export function shouldTrackVisitPath(path: string): boolean {
  if (!path || !path.startsWith('/')) return false
  const normalized = path.replace(/^\/+/, '/')
  return !PRIVATE_TRACK_PREFIXES.some(prefix => matchesExcludedPrefix(normalized, prefix))
}

/**
 * 对统计上报中的 referrer 去敏：仅保留 http(s) 的 origin + pathname，并屏蔽敏感来源路径。
 */
export function sanitizeTrackerReferrer(referrer: string): string {
  const raw = referrer?.trim()
  if (!raw) return ''
  try {
    const parsed = new URL(raw)
    if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') return ''
    if (!shouldTrackVisitPath(parsed.pathname)) return ''
    return `${parsed.origin}${parsed.pathname}`
  } catch {
    return ''
  }
}
