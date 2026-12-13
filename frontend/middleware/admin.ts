/**
 * 管理员专属页面守卫：客户端校验登录态与 admin 角色。
 * 非管理员直接拦截跳回首页，避免渲染后台界面与触发 403 请求风暴。
 */
export default defineNuxtRouteMiddleware(async (to) => {
  if (import.meta.server) return

  const api = useApi()
  const adminVerified = useState<boolean>('admin_verified', () => false)
  if (!api.hasToken()) {
    adminVerified.value = false
    return navigateTo({
      path: '/login',
      query: { redirect: to.fullPath },
    })
  }

  try {
    const me = await api.get<{ role?: string }>('/api/auth/me')
    if (me?.role !== 'admin') {
      adminVerified.value = false
      useToast().show('无管理员访问权限', 'warn')
      return navigateTo('/', { replace: true })
    }
    adminVerified.value = true
  } catch (err: unknown) {
    adminVerified.value = false
    const status = (err as { status?: number })?.status
    if (status === 401) {
      return navigateTo({
        path: '/login',
        query: { redirect: to.fullPath },
      })
    }
    if (status === 403) {
      useToast().show('无管理员访问权限', 'warn')
      return navigateTo('/', { replace: true })
    }
    // 后端或网络临时不可用时不清理登录态，仅提示并降级回首页
    useToast().show('后台权限校验暂时不可用，请稍后重试', 'error')
    return navigateTo('/', { replace: true })
  }
})
