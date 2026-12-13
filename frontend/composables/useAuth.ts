/**
 * 全局登录态与登录过期处理。
 * token 仍在 localStorage；SSR 首屏按未登录渲染，客户端挂载后再同步。
 */
export function useAuth() {
  const api = useApi()
  const router = useRouter()
  const route = useRoute()
  const loggedIn = useState<boolean>('logged_in', () => false)
  const initialized = useState<boolean>('auth_initialized', () => false)
  const expiredNoticeAt = useState<number>('auth_expired_notice_at', () => 0)
  // 每次保存/清除凭证递增序号，确保已登录状态下切换其他账号也能触发顶栏重新拉取 /api/auth/me
  const authSeq = useState<number>('auth_seq', () => 0)
  // 防止多个并发 401 或跨标签页事件同时触发重复跳登录页
  const redirectingToLogin = useState<boolean>('auth_redirecting_login', () => false)

  function redirectToLogin(fullPath: string) {
    if (import.meta.server || typeof window === 'undefined') return
    if (route.path === '/login' || redirectingToLogin.value) return
    redirectingToLogin.value = true
    Promise.resolve(router.push({ path: '/login', query: { redirect: fullPath } }))
      .catch(() => { /* 忽略导航中止 */ })
      .finally(() => { redirectingToLogin.value = false })
  }

  /** 从 localStorage 同步登录态（仅客户端） */
  function sync() {
    loggedIn.value = api.hasToken()
    initialized.value = true
  }

  /** 应用启动时调用一次；避免 SSR 读取 localStorage */
  function init() {
    if (import.meta.server || initialized.value) return
    sync()
  }

  /** 切换账号或登出时清理本地阅读进度缓存与内存标记缓存，防止共用设备账号间串数据 */
  function clearUserLocalCache() {
    useUserMarks().clearMarks()
    useState<boolean>('admin_verified', () => false).value = false
    if (typeof localStorage === 'undefined') return
    try {
      localStorage.removeItem('quiz_learned')
      localStorage.removeItem('quiz_reader_progress')
      localStorage.removeItem('quiz_last_section')
    } catch { /* 忽略 */ }
  }

  function saveToken(token: string, preserveCache = false) {
    if (!preserveCache) clearUserLocalCache()
    api.setToken(token)
    loggedIn.value = true
    initialized.value = true
    authSeq.value += 1
  }

  function clear() {
    api.clearToken()
    clearUserLocalCache()
    loggedIn.value = false
    initialized.value = true
    authSeq.value += 1
  }

  function logout() {
    clear()
    return router.push('/login')
  }

  /** 带 token 的请求收到 401：清状态并回登录页，保留当前地址 */
  function onAuthExpired() {
    clearUserLocalCache()
    loggedIn.value = false
    initialized.value = true
    authSeq.value += 1
    if (import.meta.server || route.path === '/login') return
    // 多个并发请求会同时 401，2 秒内只提示一次
    if (Date.now() - expiredNoticeAt.value > 2000) {
      expiredNoticeAt.value = Date.now()
      useToast().show('登录已过期，请重新登录', 'warn', 5000)
    }
    redirectToLogin(route.fullPath)
  }

  /** 监听其他标签页的登出与账号切换，保持登录态与本地缓存一致 */
  function onStorage(e: StorageEvent) {
    if (e.key !== 'quiz_token' && e.key !== null) return
    if (e.key === 'quiz_token' && e.newValue === e.oldValue) return
    const adminVerified = useState<boolean>('admin_verified', () => false)
    if (!api.hasToken()) {
      if (!loggedIn.value && !adminVerified.value) return
      clearUserLocalCache()
      loggedIn.value = false
      initialized.value = true
      authSeq.value += 1
      if (route.path.startsWith('/admin')) {
        redirectToLogin(route.fullPath)
      }
      return
    }
    clearUserLocalCache()
    loggedIn.value = true
    initialized.value = true
    authSeq.value += 1
  }

  function bindAuthExpired() {
    if (import.meta.server) return
    window.addEventListener('quiz-auth-expired', onAuthExpired)
    window.addEventListener('storage', onStorage)
  }

  function unbindAuthExpired() {
    if (import.meta.server) return
    window.removeEventListener('quiz-auth-expired', onAuthExpired)
    window.removeEventListener('storage', onStorage)
  }

  return {
    loggedIn,
    initialized,
    authSeq,
    init,
    sync,
    saveToken,
    clear,
    logout,
    bindAuthExpired,
    unbindAuthExpired,
  }
}
