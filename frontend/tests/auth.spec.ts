import { beforeEach, describe, expect, it, vi } from 'vitest'
import { safeRedirect, validateRegisterPassword } from '../utils/auth'
import { isChapterIdParam, isPositiveIntParam, isValidCourseParam, resolveSsrResourceStatus } from '../utils/route'

describe('register password confirmation', () => {
  it('确认密码为空时提示再次输入', () => {
    expect(validateRegisterPassword('secret123', '')).toBe('请再次输入密码')
  })

  it('两次密码不一致时提示不一致', () => {
    expect(validateRegisterPassword('secret123', 'secret456')).toBe('两次输入的密码不一致')
  })

  it('两次密码一致时通过', () => {
    expect(validateRegisterPassword('secret123', 'secret123')).toBe('')
  })
})

describe('safeRedirect open-redirect defense', () => {
  it('允许合法站内路径与查询参数，拦截外站、协议相对路径、反斜杠与登录页自跳', () => {
    expect(safeRedirect('/wrong?page=2&type=1')).toBe('/wrong?page=2&type=1')
    expect(safeRedirect('/knowledge/section/238#group-40')).toBe('/knowledge/section/238#group-40')
    expect(safeRedirect('https://evil.example/phish')).toBe('/')
    expect(safeRedirect('//evil.example/phish')).toBe('/')
    expect(safeRedirect('/\\evil.example')).toBe('/')
    expect(safeRedirect('/login')).toBe('/')
    expect(safeRedirect('/login?redirect=/me')).toBe('/')
    expect(safeRedirect('/login#top')).toBe('/')
    expect(safeRedirect('/login/')).toBe('/')
    expect(safeRedirect('/wrong\r\nSet-Cookie:x')).toBe('/')
    expect(safeRedirect(undefined)).toBe('/')
    expect(safeRedirect(['/me'])).toBe('/')
  })
})

describe('dynamic route parameter validators & SSR status resolution', () => {
  it('正整数参数校验拒绝 0、负数、超长溢出、小数与非数字', () => {
    expect(isPositiveIntParam('1')).toBe(true)
    expect(isPositiveIntParam('280')).toBe(true)
    expect(isPositiveIntParam('999999999')).toBe(true)
    expect(isPositiveIntParam('9999999999')).toBe(false)
    expect(isPositiveIntParam('0')).toBe(false)
    expect(isPositiveIntParam('-5')).toBe(false)
    expect(isPositiveIntParam('12.3')).toBe(false)
    expect(isPositiveIntParam('NaN')).toBe(false)
    expect(isPositiveIntParam('12abc')).toBe(false)
  })

  it('章节路由参数允许正整数与 <= -100001 的虚拟综合题节点，拒绝 0、普通负数与畸形字符串', () => {
    expect(isChapterIdParam('40')).toBe(true)
    expect(isChapterIdParam('-100001')).toBe(true)
    expect(isChapterIdParam('-100040')).toBe(true)
    expect(isChapterIdParam('-1')).toBe(false)
    expect(isChapterIdParam('-100000')).toBe(false)
    expect(isChapterIdParam('0')).toBe(false)
    expect(isChapterIdParam('-0')).toBe(false)
    expect(isChapterIdParam('abc')).toBe(false)
  })

  it('SSR 状态码推导严格区分真实 404 与上游 5xx/断连故障 503', () => {
    expect(resolveSsrResourceStatus(true, null)).toBeNull()
    expect(resolveSsrResourceStatus(false, null)).toBe(404)
    expect(resolveSsrResourceStatus(false, { statusCode: 404 })).toBe(404)
    expect(resolveSsrResourceStatus(false, { statusCode: 502 })).toBe(503)
    expect(resolveSsrResourceStatus(false, { statusCode: 500 })).toBe(503)
    expect(resolveSsrResourceStatus(false, {})).toBe(503)
  })

  it('课程路由参数仅允许 A、B 与 S1-S6（大小写不敏感）', () => {
    expect(isValidCourseParam('A')).toBe(true)
    expect(isValidCourseParam('b')).toBe(true)
    expect(isValidCourseParam('S1')).toBe(true)
    expect(isValidCourseParam('s6')).toBe(true)
    expect(isValidCourseParam('S7')).toBe(false)
    expect(isValidCourseParam('X9')).toBe(false)
  })
})

describe('useApi 401 handling and login/register exemption', () => {
  beforeEach(() => {
    localStorage.clear()
    vi.restoreAllMocks()
  })

  it('已携带 token 请求业务接口收到 401 时清理 token 并派发 quiz-auth-expired', async () => {
    localStorage.setItem('quiz_token', 'expired-jwt')
    const expiredEvents: Event[] = []
    const onExpired = (e: Event) => expiredEvents.push(e)
    window.addEventListener('quiz-auth-expired', onExpired)

    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({
      ok: false,
      status: 401,
      text: async () => JSON.stringify({ message: '未登录或登录已过期' }),
    }))

    try {
      const { useApi } = await import('../composables/useApi')
      const api = useApi()
      await expect(api.get('/api/wrong')).rejects.toThrow('未登录或登录已过期')
      expect(localStorage.getItem('quiz_token')).toBeNull()
      expect(expiredEvents).toHaveLength(1)
    } finally {
      window.removeEventListener('quiz-auth-expired', onExpired)
    }
  })

  it('/api/auth/login 与 /api/auth/register 收到 401 时豁免清理且不派发过期事件', async () => {
    localStorage.setItem('quiz_token', 'existing-jwt')
    let expiredCount = 0
    const onExpired = () => { expiredCount += 1 }
    window.addEventListener('quiz-auth-expired', onExpired)

    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({
      ok: false,
      status: 401,
      text: async () => JSON.stringify({ message: '用户名/邮箱或密码错误' }),
    }))

    try {
      const { useApi } = await import('../composables/useApi')
      const api = useApi()
      await expect(api.post('/api/auth/login', { username: 'u', password: 'bad' }))
        .rejects.toThrow('用户名/邮箱或密码错误')
      expect(localStorage.getItem('quiz_token')).toBe('existing-jwt')
      expect(expiredCount).toBe(0)
    } finally {
      window.removeEventListener('quiz-auth-expired', onExpired)
    }
  })
})

describe('useAuth state sync, cache cleanup and admin middleware', () => {
  let stateStore: Map<string, { value: any }>
  let currentRoute: { path: string; fullPath: string }
  let pushMock: ReturnType<typeof vi.fn>
  let toastMock: ReturnType<typeof vi.fn>
  let clearMarksMock: ReturnType<typeof vi.fn>

  beforeEach(() => {
    localStorage.clear()
    stateStore = new Map()
    currentRoute = { path: '/wrong', fullPath: '/wrong?page=2' }
    pushMock = vi.fn()
    toastMock = vi.fn()
    clearMarksMock = vi.fn()

    vi.stubGlobal('useState', <T>(key: string, init: () => T) => {
      if (!stateStore.has(key)) {
        stateStore.set(key, { value: init() })
      }
      return stateStore.get(key)!
    })
    vi.stubGlobal('useRouter', () => ({ push: pushMock }))
    vi.stubGlobal('useRoute', () => currentRoute)
    vi.stubGlobal('useToast', () => ({ show: toastMock }))
    vi.stubGlobal('useUserMarks', () => ({ clearMarks: clearMarksMock }))
  })

  it('saveToken 与 clear 清理跨账号本地缓存并递增 authSeq；quiz-auth-expired 2 秒防抖跳转', async () => {
    const { useApi } = await import('../composables/useApi')
    vi.stubGlobal('useApi', useApi)
    const { useAuth } = await import('../composables/useAuth')

    localStorage.setItem('quiz_learned', '[238]')
    localStorage.setItem('quiz_reader_progress', '{"238":80}')
    localStorage.setItem('quiz_last_section', '{"id":238}')
    stateStore.set('admin_verified', { value: true })

    const auth = useAuth()
    const seqBefore = auth.authSeq.value
    auth.saveToken('jwt-user-b')

    expect(auth.loggedIn.value).toBe(true)
    expect(auth.authSeq.value).toBe(seqBefore + 1)
    expect(clearMarksMock).toHaveBeenCalledTimes(1)
    expect(stateStore.get('admin_verified')?.value).toBe(false)
    expect(localStorage.getItem('quiz_learned')).toBeNull()
    expect(localStorage.getItem('quiz_reader_progress')).toBeNull()

    auth.bindAuthExpired()
    try {
      window.dispatchEvent(new Event('quiz-auth-expired'))
      window.dispatchEvent(new Event('quiz-auth-expired'))
      expect(auth.loggedIn.value).toBe(false)
      // 2 秒内并发多次 401 只弹出一次过期 Toast
      expect(toastMock).toHaveBeenCalledTimes(1)
      expect(pushMock).toHaveBeenCalledWith({
        path: '/login',
        query: { redirect: '/wrong?page=2' },
      })
    } finally {
      auth.unbindAuthExpired()
    }
  })

  it('admin 中间件拦截未登录与普通用户，仅对 admin 角色放行并标记 admin_verified', async () => {
    vi.stubGlobal('defineNuxtRouteMiddleware', <T>(fn: T) => fn)
    const navigateToMock = vi.fn((target: any, opts?: any) => ({ target, opts }))
    vi.stubGlobal('navigateTo', navigateToMock)

    let hasToken = false
    let meResponse: { role?: string } = { role: 'user' }
    vi.stubGlobal('useApi', () => ({
      hasToken: () => hasToken,
      get: vi.fn(async () => meResponse),
    }))

    const mod = await import('../middleware/admin')
    const guard = mod.default as (to: { fullPath: string }) => Promise<any>

    // 1. 未登录 -> 跳 /login?redirect=/admin
    const r1 = await guard({ fullPath: '/admin' })
    expect(r1.target).toEqual({ path: '/login', query: { redirect: '/admin' } })
    expect(stateStore.get('admin_verified')?.value).toBe(false)

    // 2. 普通登录用户 -> 提示无权限并 replace 跳回首页
    hasToken = true
    meResponse = { role: 'user' }
    const r2 = await guard({ fullPath: '/admin' })
    expect(toastMock).toHaveBeenCalledWith('无管理员访问权限', 'warn')
    expect(r2).toEqual({ target: '/', opts: { replace: true } })
    expect(stateStore.get('admin_verified')?.value).toBe(false)

    // 3. 管理员 -> 放行（返回 undefined）且 admin_verified 置 true
    meResponse = { role: 'admin' }
    const r3 = await guard({ fullPath: '/admin' })
    expect(r3).toBeUndefined()
    expect(stateStore.get('admin_verified')?.value).toBe(true)
  })
})
