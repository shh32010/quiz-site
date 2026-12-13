/**
 * 带 JWT 的 API 客户端（仅浏览器端使用）。
 * token 存在 localStorage，随请求头 Authorization 发送。
 */
const TOKEN_KEY = 'quiz_token'

function readTokenSafe(): string {
  if (typeof localStorage === 'undefined') return ''
  try {
    return localStorage.getItem(TOKEN_KEY) ?? ''
  } catch {
    return ''
  }
}

function writeTokenSafe(token: string): void {
  if (typeof localStorage === 'undefined') return
  try {
    localStorage.setItem(TOKEN_KEY, token)
  } catch {
    // 隐私模式或受限存储策略下忽略写入失败
  }
}

function removeTokenSafe(): void {
  if (typeof localStorage === 'undefined') return
  try {
    localStorage.removeItem(TOKEN_KEY)
  } catch {
    // 隐私模式或受限存储策略下忽略清理失败
  }
}

export interface ApiError extends Error {
  status?: number
}

export function useApi() {
  const token = () => readTokenSafe()

  async function request<T = any>(path: string, opts: RequestInit = {}): Promise<T> {
    const headers: Record<string, string> = {
      'Content-Type': 'application/json',
      ...(opts.headers as Record<string, string> | undefined),
    }
    const sentToken = token()
    if (sentToken) headers.Authorization = `Bearer ${sentToken}`
    const res = await fetch(path, { ...opts, headers })
    const text = await res.text()
    let data: any = null
    try { data = text ? JSON.parse(text) : null } catch { data = null }
    // 登录/注册的 401 是“账号密码错误”，不能当成 token 过期
    const isCredentialCheck = path === '/api/auth/login' || path === '/api/auth/register'
    // 仅当当前存储的 token 仍为发起请求时的凭据才清理，避免慢请求 401 误杀新登录账号
    if (res.status === 401 && sentToken && !isCredentialCheck && token() === sentToken) {
      removeTokenSafe()
      if (typeof window !== 'undefined') window.dispatchEvent(new Event('quiz-auth-expired'))
    }
    if (!res.ok) {
      const msg = data?.message
        ?? (res.status === 401 ? '登录已过期，请重新登录' : `请求失败 (${res.status})`)
      const err: ApiError = new Error(msg)
      err.status = res.status
      throw err
    }
    return data as T
  }

  return {
    get: <T = any>(path: string) => request<T>(path),
    post: <T = any>(path: string, body: unknown) =>
      request<T>(path, { method: 'POST', body: JSON.stringify(body) }),
    put: <T = any>(path: string, body: unknown) =>
      request<T>(path, { method: 'PUT', body: JSON.stringify(body) }),
    del: <T = any>(path: string) => request<T>(path, { method: 'DELETE' }),
    hasToken: () => Boolean(token()),
    setToken: (t: string) => writeTokenSafe(t),
    clearToken: () => removeTokenSafe(),
  }
}
