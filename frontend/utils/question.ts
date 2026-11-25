/** 解析题目选项；判断题没有 optionJson 时与练习页一致，用 A/B 表示正确/错误 */
export function parseQuestionOptions(questionType: number, raw: unknown): [string, string][] {
  try {
    if (raw) {
      const obj = typeof raw === 'string' ? JSON.parse(raw) : raw
      if (obj && typeof obj === 'object') {
        const entries = Object.entries(obj as Record<string, unknown>)
          .filter(([, value]) => value !== null && value !== undefined)
          .map(([key, value]) => [key, String(value)] as [string, string])
        if (entries.length) return entries.sort(([a], [b]) => a.localeCompare(b))
      }
    }
  } catch {
    // 选项 JSON 异常时走判断题/兜底选项
  }
  if (questionType === 3 || questionType === 1) return [['A', '正确'], ['B', '错误']]
  return []
}

export interface QuestionSearchState {
  q: string
  kp: number
  page: number
}

function firstQueryString(raw: unknown): string {
  if (Array.isArray(raw)) return raw.length ? String(raw[0] ?? '') : ''
  return raw === null || raw === undefined ? '' : String(raw)
}

/** 从 route.query 归一化解析题库搜索状态（防数组参数与非法页码） */
export function parseQuestionSearchQuery(query: Record<string, unknown>): QuestionSearchState {
  const q = firstQueryString(query.q).trim()
  const kpNum = Math.trunc(Number(firstQueryString(query.kp)) || 0)
  const pageNum = Math.trunc(Number(firstQueryString(query.page)) || 1)
  return {
    q,
    kp: kpNum > 0 ? kpNum : 0,
    page: pageNum > 0 ? pageNum : 1,
  }
}

/** 构造题库搜索 API 地址；当未指定知识点且关键词少于 2 字时返回 null 不发请求 */
export function buildQuestionSearchApiUrl(state: QuestionSearchState, size: number = 20): string | null {
  const kw = (state.q ?? '').trim()
  if (!state.kp && kw.length < 2) {
    return null
  }
  const params = new URLSearchParams({
    q: kw,
    page: String(Math.max(1, state.page || 1)),
    size: String(Math.max(1, size)),
  })
  if (state.kp > 0) {
    params.set('kp', String(state.kp))
  }
  return `/api/questions/search?${params.toString()}`
}
