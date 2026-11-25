import { buildUserMarksFromPayload, type UserMarksPayload, type WrongMarkEntry } from '~/utils/wrong'

export type WrongMark = WrongMarkEntry

/**
 * 登录用户的错题与收藏标记缓存（对接 /api/practice/marks 全量轻量接口，无 300 题截断）：
 * 供章节题目列表等页面标注「错 N 次」「★ 已收藏」并支持页内过滤。
 */
export function useUserMarks() {
  const api = useApi()
  const wrongMap = useState<Record<number, WrongMark>>('user_wrong_marks', () => ({}))
  const favMap = useState<Record<number, boolean>>('user_fav_marks', () => ({}))
  const loadedAt = useState<number>('user_marks_loaded_at', () => 0)
  const reqSeq = useState<number>('user_marks_req_seq', () => 0)

  /** 登出、切换账号或清空做题进度时立即清空内存态并作废在途请求，防止跨账号回写脏数据 */
  function clearMarks() {
    reqSeq.value += 1
    wrongMap.value = {}
    favMap.value = {}
    loadedAt.value = 0
  }

  /** 答题入错题本或增删收藏后标记缓存过期并作废旧在途请求，下次进入章节页立即拉取最新角标 */
  function invalidateMarks() {
    reqSeq.value += 1
    loadedAt.value = 0
  }

  async function refreshMarks(force = false) {
    if (typeof window === 'undefined' || !api.hasToken()) {
      clearMarks()
      return
    }
    // 30 秒内复用缓存，避免章节翻页时重复请求
    if (!force && loadedAt.value > 0 && Date.now() - loadedAt.value < 30_000) return
    const seq = ++reqSeq.value
    try {
      const payload = await api.get<UserMarksPayload>('/api/practice/marks')
      // 若等待响应期间发生了登出、切号或标记失效，丢弃过期的在途响应
      if (seq !== reqSeq.value || !api.hasToken()) return
      const mapped = buildUserMarksFromPayload(payload)
      wrongMap.value = mapped.wrongMap
      favMap.value = mapped.favMap
      loadedAt.value = Date.now()
    } catch {
      /* 标记加载失败不阻塞题目列表浏览 */
    }
  }

  return {
    wrongMap,
    favMap,
    refreshMarks,
    clearMarks,
    invalidateMarks,
  }
}
