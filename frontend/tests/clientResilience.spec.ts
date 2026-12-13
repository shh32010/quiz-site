import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { computed, ref, type Ref } from 'vue'
import { useApi } from '../composables/useApi'
import { useTheme } from '../composables/useTheme'
import { useAuth } from '../composables/useAuth'
import { useAnnouncement } from '../composables/useAnnouncement'

/**
 * 构造抛 SecurityError 的受限 Storage 替身，模拟隐私模式/禁第三方存储场景。
 */
function throwingStorage(): Storage {
  const err = () => new DOMException('Blocked by storage policy', 'SecurityError')
  return {
    get length() { return 0 },
    clear() { throw err() },
    getItem() { throw err() },
    key() { return null },
    removeItem() { throw err() },
    setItem() { throw err() },
  }
}

describe('client resilience: storage, sync, auth middleware and announcement', () => {
  let stateStore: Map<string, Ref<unknown>>
  let mockRoute: { path: string; fullPath: string }
  let mockRouterPush: ReturnType<typeof vi.fn>
  let mockToastShow: ReturnType<typeof vi.fn>
  let mockClearMarks: ReturnType<typeof vi.fn>
  let mockNavigateTo: ReturnType<typeof vi.fn>
  const originalLocalStorage = window.localStorage

  beforeEach(() => {
    stateStore = new Map()
    mockRoute = { path: '/chapters/1', fullPath: '/chapters/1' }
    mockRouterPush = vi.fn().mockResolvedValue(undefined)
    mockToastShow = vi.fn()
    mockClearMarks = vi.fn()
    mockNavigateTo = vi.fn((target: unknown) => target)

    vi.stubGlobal('useState', <T>(key: string, init: () => T) => {
      if (!stateStore.has(key)) {
        stateStore.set(key, ref(init()) as Ref<unknown>)
      }
      return stateStore.get(key) as Ref<T>
    })
    vi.stubGlobal('computed', computed)
    vi.stubGlobal('ref', ref)
    vi.stubGlobal('useApi', useApi)
    vi.stubGlobal('useRoute', () => mockRoute)
    vi.stubGlobal('useRouter', () => ({ push: mockRouterPush }))
    vi.stubGlobal('useToast', () => ({ show: mockToastShow }))
    vi.stubGlobal('useUserMarks', () => ({ clearMarks: mockClearMarks }))
    vi.stubGlobal('navigateTo', mockNavigateTo)
    vi.stubGlobal('defineNuxtRouteMiddleware', (fn: unknown) => fn)

    window.localStorage.clear()
  })

  afterEach(() => {
    Object.defineProperty(window, 'localStorage', {
      configurable: true,
      value: originalLocalStorage,
    })
    vi.restoreAllMocks()
    vi.unstubAllGlobals()
    window.localStorage.clear()
  })

  it('useApi 在 localStorage 抛出 SecurityError 时仍可安全读写而不崩溃', async () => {
    Object.defineProperty(window, 'localStorage', {
      configurable: true,
      value: throwingStorage(),
    })
    const fetchMock = vi.fn().mockResolvedValue(
      new Response(JSON.stringify({ ok: true }), { status: 200 }),
    )
    vi.stubGlobal('fetch', fetchMock)

    const api = useApi()
    expect(api.hasToken()).toBe(false)
    expect(() => api.setToken('tok-1')).not.toThrow()
    expect(() => api.clearToken()).not.toThrow()
    await expect(api.get('/api/ping')).resolves.toEqual({ ok: true })
  })

  it('useApi 慢请求 401 返回时若已切换新 token 不会误清并触发过期跳转', async () => {
    window.localStorage.setItem('quiz_token', 'old-token')
    const expiredEvents: Event[] = []
    const onExpired = (e: Event) => expiredEvents.push(e)
    window.addEventListener('quiz-auth-expired', onExpired)

    try {
      let resolveFetch!: (res: Response) => void
      const fetchMock = vi.fn().mockImplementation(
        () => new Promise<Response>((resolve) => { resolveFetch = resolve }),
      )
      vi.stubGlobal('fetch', fetchMock)

      const api = useApi()
      const pending = api.get('/api/auth/me')
      // 请求在途期间用户在另一请求/操作中切换了新账号 token
      api.setToken('new-token')

      resolveFetch(new Response(JSON.stringify({ message: 'expired' }), { status: 401 }))
      await expect(pending).rejects.toMatchObject({ status: 401 })

      expect(window.localStorage.getItem('quiz_token')).toBe('new-token')
      expect(expiredEvents).toHaveLength(0)
    } finally {
      window.removeEventListener('quiz-auth-expired', onExpired)
    }
  })

  it('useApi 抛出错误携带 HTTP status 并在 token 未变更且 401 时清理凭据', async () => {
    window.localStorage.setItem('quiz_token', 'tok-1')
    const expiredEvents: Event[] = []
    const onExpired = (e: Event) => expiredEvents.push(e)
    window.addEventListener('quiz-auth-expired', onExpired)

    try {
      vi.stubGlobal('fetch', vi.fn().mockResolvedValue(
        new Response(JSON.stringify({ message: '未授权' }), { status: 401 }),
      ))
      const api = useApi()
      await expect(api.get('/api/wrong')).rejects.toMatchObject({ status: 401, message: '未授权' })
      expect(window.localStorage.getItem('quiz_token')).toBeNull()
      expect(expiredEvents).toHaveLength(1)
    } finally {
      window.removeEventListener('quiz-auth-expired', onExpired)
    }
  })

  it('useTheme 在 localStorage 不可用时仍可初始化并切换主题', () => {
    Object.defineProperty(window, 'localStorage', {
      configurable: true,
      value: throwingStorage(),
    })
    Object.defineProperty(window, 'matchMedia', {
      configurable: true,
      value: vi.fn().mockReturnValue({
        matches: false,
        addEventListener: vi.fn(),
        removeEventListener: vi.fn(),
      }),
    })

    const theme = useTheme()
    expect(() => theme.init()).not.toThrow()
    expect(() => theme.setPreference('dark')).not.toThrow()
    expect(theme.resolved.value).toBe('dark')
    expect(document.documentElement.dataset.theme).toBe('dark')
  })

  it('useAuth 通过 storage 事件同步跨标签页登出与切换账号，并防重复跳转登录页', async () => {
    const auth = useAuth()
    auth.saveToken('tok-a')
    const seqAfterLogin = auth.authSeq.value
    window.localStorage.setItem('quiz_learned', '1')
    stateStore.set('admin_verified', ref(true))

    auth.bindAuthExpired()
    try {
      // 模拟另一标签页切换为 tok-b
      window.localStorage.setItem('quiz_token', 'tok-b')
      window.dispatchEvent(new StorageEvent('storage', {
        key: 'quiz_token',
        oldValue: 'tok-a',
        newValue: 'tok-b',
      }))

      expect(auth.loggedIn.value).toBe(true)
      expect(auth.authSeq.value).toBeGreaterThan(seqAfterLogin)
      expect(mockClearMarks).toHaveBeenCalled()
      expect(stateStore.get('admin_verified')?.value).toBe(false)
      expect(window.localStorage.getItem('quiz_learned')).toBeNull()

      // 模拟另一标签页登出清空 token（且当前位于 /admin）
      mockRoute.path = '/admin'
      mockRoute.fullPath = '/admin'
      const seqBeforeLogout = auth.authSeq.value
      window.localStorage.removeItem('quiz_token')
      window.dispatchEvent(new StorageEvent('storage', {
        key: 'quiz_token',
        oldValue: 'tok-b',
        newValue: null,
      }))

      expect(auth.loggedIn.value).toBe(false)
      expect(auth.authSeq.value).toBeGreaterThan(seqBeforeLogout)
      expect(mockRouterPush).toHaveBeenCalledWith({
        path: '/login',
        query: { redirect: '/admin' },
      })
      // 等待上一轮 mockRouterPush().finally() 微任务清理 redirectingToLogin 标记
      await new Promise(resolve => setTimeout(resolve, 0))

      // 模拟并发 401，router.push 挂起期间第二次不重复触发跳转
      auth.saveToken('tok-c')
      mockRoute.path = '/wrong'
      mockRoute.fullPath = '/wrong'
      mockRouterPush.mockReset()
      let finishNav!: () => void
      mockRouterPush.mockImplementation(() => new Promise<void>((r) => { finishNav = r }))
      window.dispatchEvent(new Event('quiz-auth-expired'))
      window.dispatchEvent(new Event('quiz-auth-expired'))
      expect(mockRouterPush).toHaveBeenCalledTimes(1)
      finishNav()
      await new Promise(resolve => setTimeout(resolve, 0))
    } finally {
      auth.unbindAuthExpired()
    }
  })

  it('admin 中间件区分 401/403/5xx，后端异常时降级回首页且不退登录', async () => {
    const adminMod = await import('../middleware/admin')
    const guard = adminMod.default as (to: { fullPath: string }) => Promise<unknown>

    window.localStorage.setItem('quiz_token', 'admin-tok')

    // 503：后端暂不可用，不退登录，只提示 error 并跳首页
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(
      new Response(JSON.stringify({ message: 'service unavailable' }), { status: 503 }),
    ))
    await guard({ fullPath: '/admin/questions' })
    expect(window.localStorage.getItem('quiz_token')).toBe('admin-tok')
    expect(mockNavigateTo).toHaveBeenLastCalledWith('/', { replace: true })
    expect(mockToastShow).toHaveBeenLastCalledWith(expect.any(String), 'error')

    // 403：无管理员权限，提示 warn 并跳首页
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(
      new Response(JSON.stringify({ message: 'forbidden' }), { status: 403 }),
    ))
    await guard({ fullPath: '/admin/questions' })
    expect(mockNavigateTo).toHaveBeenLastCalledWith('/', { replace: true })
    expect(mockToastShow).toHaveBeenLastCalledWith('无管理员访问权限', 'warn')

    // 401：未登录或失效，跳登录页
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(
      new Response(JSON.stringify({ message: 'unauthorized' }), { status: 401 }),
    ))
    await guard({ fullPath: '/admin/questions' })
    expect(mockNavigateTo).toHaveBeenLastCalledWith({
      path: '/login',
      query: { redirect: '/admin/questions' },
    })
  })

  it('useAnnouncement 失败后允许重试且 showIfNew 遵守回调守卫', async () => {
    const fetchMock = vi.fn()
      .mockRejectedValueOnce(new Error('network error'))
      .mockResolvedValueOnce(new Response(JSON.stringify({
        version: '2026-12-12',
        title: '系统公告',
        summary: '更新说明',
        items: ['改进一'],
      }), { status: 200 }))
    vi.stubGlobal('fetch', fetchMock)

    const ann = useAnnouncement()
    await ann.load()
    expect(fetchMock).toHaveBeenCalledTimes(1)

    // 第一次失败后第二次调用应真正发起重试，且若守卫返回 false 不应弹窗
    await ann.showIfNew(() => false)
    expect(fetchMock).toHaveBeenCalledTimes(2)
    expect(ann.announcement.value.version).toBe('2026-12-12')
    expect(ann.open.value).toBe(false)

    await ann.showIfNew(() => true)
    expect(ann.open.value).toBe(true)
  })

  it('url 脱敏工具能剥离敏感 token 参数并过滤统计路径与来源 query', async () => {
    const {
      stripQueryParam,
      scrubLocationQueryParam,
      shouldTrackVisitPath,
      sanitizeTrackerReferrer,
    } = await import('../utils/url')

    expect(stripQueryParam('/reset?token=secret-123&from=mail#done', 'token')).toBe('/reset?from=mail#done')
    expect(stripQueryParam('/verify-email?token=abc', 'token')).toBe('/verify-email')

    const replaceSpy = vi.spyOn(window.history, 'replaceState')
    window.history.replaceState({}, '', '/reset?token=top-secret')
    replaceSpy.mockClear()
    scrubLocationQueryParam('token')
    expect(replaceSpy).toHaveBeenCalledWith(expect.anything(), '', '/reset')
    expect(window.location.search).toBe('')

    expect(shouldTrackVisitPath('/chapters/1')).toBe(true)
    expect(shouldTrackVisitPath('/reset')).toBe(false)
    expect(shouldTrackVisitPath('/forgot')).toBe(false)
    expect(shouldTrackVisitPath('/verify-email')).toBe(false)
    expect(shouldTrackVisitPath('/admin/users')).toBe(false)

    expect(sanitizeTrackerReferrer('https://example.com/reset?token=secret')).toBe('')
    expect(sanitizeTrackerReferrer('https://example.com/verify-email?token=secret')).toBe('')
    expect(sanitizeTrackerReferrer('https://mail.example.com/inbox?ticket=abc#hash')).toBe('https://mail.example.com/inbox')
    expect(sanitizeTrackerReferrer('javascript:alert(1)')).toBe('')
  })
})
