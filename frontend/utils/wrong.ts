import { fmtTime } from './constants'

export type WrongStatusFilter = 'all' | 'due' | 'pending' | 'frequent' | 'resolved'

export interface WrongMarkEntry {
  wrongCount: number
  resolved: boolean
}

export interface UserMarksPayload {
  wrong?: Array<{
    questionId?: number | string
    wrongCount?: number | string
    resolved?: boolean
  }>
  favorites?: Array<number | string | { questionId?: number | string }>
}

export const WRONG_STATUS_TABS: { value: WrongStatusFilter; label: string }[] = [
  { value: 'all', label: '全部状态' },
  { value: 'due', label: '今日到期' },
  { value: 'pending', label: '待复习' },
  { value: 'frequent', label: '高频错题（≥2次）' },
  { value: 'resolved', label: '已掌握' },
]

/** 判断错题是否已到达间隔重复复习时间 */
export function isWrongDue(
  nextReviewAt: string | null | undefined,
  resolved?: boolean,
  nowMs: number = Date.now(),
): boolean {
  if (resolved) return false
  if (!nextReviewAt) return true
  const ts = new Date(nextReviewAt).getTime()
  return Number.isNaN(ts) || ts <= nowMs
}

/** 按题型与复习状态筛选错题列表（纯前端辅助过滤） */
export function filterWrongRows<T extends {
  questionType?: number | string
  wrongCount?: number
  resolved?: boolean
  nextReviewAt?: string | null
}>(
  rows: T[],
  selectedType: number,
  statusFilter: WrongStatusFilter,
  nowMs: number = Date.now(),
): T[] {
  return rows.filter((q) => {
    if (selectedType && Number(q.questionType) !== selectedType) return false
    if (statusFilter === 'due') return isWrongDue(q.nextReviewAt, q.resolved, nowMs)
    if (statusFilter === 'pending') return !q.resolved
    if (statusFilter === 'frequent') return Number(q.wrongCount ?? 0) >= 2
    if (statusFilter === 'resolved') return Boolean(q.resolved)
    return true
  })
}

/** 构造错题本服务端分页列表请求路径 */
export function buildWrongListQuery(
  statusFilter: WrongStatusFilter,
  selectedType: number,
  page: number = 1,
  size: number = 50,
): string {
  const safePage = Math.max(1, Math.trunc(Number(page) || 1))
  const safeSize = Math.max(1, Math.trunc(Number(size) || 50))
  const params = new URLSearchParams({
    page: String(safePage),
    size: String(safeSize),
  })
  if (statusFilter && statusFilter !== 'all') {
    params.set('status', statusFilter)
  }
  if (selectedType && selectedType > 0) {
    params.set('type', String(selectedType))
  }
  return `/api/wrong?${params.toString()}`
}

/** 计算错题本或收藏夹总页数（至少 1 页） */
export function resolveWrongTotalPages(filteredTotal: number, size: number = 50): number {
  const safeSize = Math.max(1, Math.trunc(Number(size) || 50))
  const safeTotal = Math.max(0, Math.trunc(Number(filteredTotal) || 0))
  return Math.max(1, Math.ceil(safeTotal / safeSize))
}

/** 将 /api/practice/marks 轻量响应转换为错题与收藏哈希索引（无 300 题截断） */
export function buildUserMarksFromPayload(payload?: UserMarksPayload | null): {
  wrongMap: Record<number, WrongMarkEntry>
  favMap: Record<number, boolean>
} {
  const wrongMap: Record<number, WrongMarkEntry> = {}
  const favMap: Record<number, boolean> = {}

  for (const row of payload?.wrong ?? []) {
    const qid = Number(row?.questionId)
    if (Number.isInteger(qid) && qid > 0) {
      wrongMap[qid] = {
        wrongCount: Math.max(1, Number(row?.wrongCount ?? 1)),
        resolved: Boolean(row?.resolved),
      }
    }
  }

  for (const item of payload?.favorites ?? []) {
    const rawId = typeof item === 'object' && item !== null ? item.questionId : item
    const qid = Number(rawId)
    if (Number.isInteger(qid) && qid > 0) {
      favMap[qid] = true
    }
  }

  return { wrongMap, favMap }
}

/** 构造错题复习跳转链接（联动当前间隔重复状态与题型过滤） */
export function buildWrongPracticeUrl(
  selectedType: number,
  statusFilter: WrongStatusFilter,
  limit?: number,
): string {
  const params = new URLSearchParams({ mode: 'wrong' })
  if (statusFilter && statusFilter !== 'all') params.set('target', statusFilter)
  if (limit && limit > 0) params.set('limit', String(limit))
  if (selectedType && selectedType > 0) params.set('type', String(selectedType))
  return `/practice?${params.toString()}`
}

/** 格式化错题的下次复习时间提示 */
export function fmtReviewDue(
  nextReviewAt: string | null | undefined,
  resolved?: boolean,
  nowMs: number = Date.now(),
): string {
  if (resolved) return '已掌握'
  if (isWrongDue(nextReviewAt, resolved, nowMs)) return '今日待复习'
  return `下次复习 ${fmtTime(nextReviewAt!)}`
}
