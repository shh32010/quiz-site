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
  } catch {
    adminVerified.value = false
    return navigateTo({
      path: '/login',
      query: { redirect: to.fullPath },
    })
  }
})
