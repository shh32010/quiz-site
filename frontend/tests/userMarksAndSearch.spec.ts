import { describe, expect, it, vi, beforeEach } from 'vitest'
import { buildWrongListQuery, resolveWrongTotalPages, buildUserMarksFromPayload } from '../utils/wrong'
import { parseQuestionSearchQuery, buildQuestionSearchApiUrl } from '../utils/question'

describe('user marks payload mapping & wrong pagination helpers', () => {
  it('支持超过 300 题的全量轻量标记映射（wrong 对象列表 + favorites 题号数组）', () => {
    const favorites = Array.from({ length: 420 }, (_, i) => i + 1)
    const wrong = Array.from({ length: 350 }, (_, i) => ({
      questionId: i + 1000,
      wrongCount: (i % 3) + 1,
      resolved: i % 2 === 0,
    }))
    const { wrongMap, favMap } = buildUserMarksFromPayload({ wrong, favorites })

    expect(Object.keys(favMap)).toHaveLength(420)
    expect(favMap[420]).toBe(true)
    expect(Object.keys(wrongMap)).toHaveLength(350)
    expect(wrongMap[1349]).toEqual({ wrongCount: 2, resolved: false })
  })

  it('生成错题本服务端分页与筛选查询参数，并按 filteredTotal 计算总页数', () => {
    expect(buildWrongListQuery('all', 0, 1, 50)).toBe('/api/wrong?page=1&size=50')
    expect(buildWrongListQuery('frequent', 2, 3, 50)).toBe('/api/wrong?page=3&size=50&status=frequent&type=2')
    expect(resolveWrongTotalPages(0, 50)).toBe(1)
    expect(resolveWrongTotalPages(460, 50)).toBe(10)
  })
})

describe('question search route query sync & validation', () => {
  it('正确解析 route.query（兼容数组参数与非法页码）并拦截不足 2 字的无知识点搜索', () => {
    expect(parseQuestionSearchQuery({ q: '  二叉树 ', kp: '12', page: '3' })).toEqual({
      q: '二叉树',
      kp: 12,
      page: 3,
    })
    expect(parseQuestionSearchQuery({ q: ['CPU', '内存'], page: '-5' })).toEqual({
      q: 'CPU',
      kp: 0,
      page: 1,
    })

    // 无 kp 且关键词少于 2 个字符时不发请求（返回 null）
    expect(buildQuestionSearchApiUrl({ q: 'a', kp: 0, page: 1 })).toBeNull()
    // 有 kp 时允许空关键词查询该知识点关联题目
    expect(buildQuestionSearchApiUrl({ q: '', kp: 45, page: 2 })).toBe('/api/questions/search?q=&page=2&size=20&kp=45')
    expect(buildQuestionSearchApiUrl({ q: 'TCP', kp: 0, page: 1 })).toBe('/api/questions/search?q=TCP&page=1&size=20')
  })
})

describe('useUserMarks cross-account cache isolation', () => {
  beforeEach(() => {
    const stateStore = new Map<string, { value: any }>()
    vi.stubGlobal('useState', <T>(key: string, init: () => T) => {
      if (!stateStore.has(key)) {
        stateStore.set(key, { value: init() })
      }
      return stateStore.get(key)!
    })
  })

  it('clearMarks 立即清空缓存与 loadedAt，防止 30 秒内切换账号串显错题与收藏角标', async () => {
    let currentToken = 'token_user_a'
    const getMock = vi.fn()
      .mockResolvedValueOnce({
        wrong: [{ questionId: 101, wrongCount: 3, resolved: false }],
        favorites: [202],
      })
      .mockResolvedValueOnce({
        wrong: [{ questionId: 999, wrongCount: 1, resolved: false }],
        favorites: [],
      })

    vi.stubGlobal('useApi', () => ({
      hasToken: () => Boolean(currentToken),
      get: getMock,
    }))

    const { useUserMarks } = await import('../composables/useUserMarks')
    const marks = useUserMarks()

    // 账号 A 加载标记
    await marks.refreshMarks()
    expect(marks.wrongMap.value[101]?.wrongCount).toBe(3)
    expect(marks.favMap.value[202]).toBe(true)

    // 账号 A 退出或切换至账号 B 时调用 clearMarks()
    marks.clearMarks()
    expect(marks.wrongMap.value).toEqual({})
    expect(marks.favMap.value).toEqual({})

    // 30 秒内账号 B 立即进入章节页，必须重新请求账号 B 的数据而非命中账号 A 缓存
    currentToken = 'token_user_b'
    await marks.refreshMarks()
    expect(getMock).toHaveBeenCalledTimes(2)
    expect(marks.wrongMap.value[101]).toBeUndefined()
    expect(marks.wrongMap.value[999]?.wrongCount).toBe(1)
    expect(marks.favMap.value[202]).toBeUndefined()
  })

  it('在途 refreshMarks 请求期间发生 clearMarks 时丢弃旧账号慢响应，禁止脏回写', async () => {
    let resolveInFlight!: (val: any) => void
    const getMock = vi.fn().mockImplementationOnce(
      () => new Promise((resolve) => { resolveInFlight = resolve }),
    )

    vi.stubGlobal('useApi', () => ({
      hasToken: () => true,
      get: getMock,
    }))

    const { useUserMarks } = await import('../composables/useUserMarks')
    const marks = useUserMarks()

    const pendingPromise = marks.refreshMarks()
    // 请求尚未返回时切换账号触发 clearMarks()
    marks.clearMarks()
    // 随后旧账号的慢响应返回
    resolveInFlight({
      wrong: [{ questionId: 777, wrongCount: 5, resolved: false }],
      favorites: [888],
    })
    await pendingPromise

    expect(marks.wrongMap.value).toEqual({})
    expect(marks.favMap.value).toEqual({})
  })
})
