import type { AdminTabKey } from '~/types/admin'

const VALID_ADMIN_TABS = new Set<AdminTabKey>([
  'overview',
  'feedback',
  'questions',
  'users',
  'announcement',
  'audit',
])

export const AUDIT_ACTION_LABEL: Record<string, string> = {
  'question.update': '在线快修题目',
  'question.rollback': '回滚题目快照',
  'user.role': '切换用户角色',
  'user.disable': '停用账号',
  'user.enable': '解封账号',
  'user.kick': '强制踢下线',
  'pwd.reset': '重置密码',
  'pwd.reject': '驳回找回工单',
  'feedback.resolve': '处理用户反馈',
  'feedback.reject': '驳回用户反馈',
  'cache.evict': '刷新业务缓存',
  'cache.ai_question_evict': '清除单题 AI 缓存',
  'announcement.update': '发布站内公告',
}

/** 规范化后台 URL ?tab= 查询参数 */
export function normalizeAdminTab(raw: unknown): AdminTabKey {
  const s = (Array.isArray(raw) ? raw[0] : raw)
  const val = String(s ?? '').trim().toLowerCase() as AdminTabKey
  return VALID_ADMIN_TABS.has(val) ? val : 'overview'
}

/** 转义单个 CSV 单元格并防御 Excel/WPS 公式注入（= / + / - / @ 开头字符串前置单引号） */
function escapeCsvCell(cell: unknown): string {
  if (cell === null || cell === undefined) return ''
  if (typeof cell === 'number' || typeof cell === 'boolean') {
    return String(cell)
  }
  let text = String(cell)
  if (/^[=+\-@\t\r]/.test(text) && !/^-\d+(?:\.\d+)?$/.test(text)) {
    text = `'${text}`
  }
  if (/[",\r\n]/.test(text)) {
    return `"${text.replace(/"/g, '""')}"`
  }
  return text
}

/** 生成带 UTF-8 BOM 的标准 CSV 字符串（Windows Excel 直接打开不乱码） */
export function buildCsvWithBom(headers: string[], rows: Array<Array<unknown>>): string {
  const lines = [
    headers.map(escapeCsvCell).join(','),
    ...rows.map(row => row.map(escapeCsvCell).join(',')),
  ]
  return `\uFEFF${lines.join('\r\n')}`
}

/** 在浏览器端触发下载 CSV 文件 */
export function downloadCsvFile(filename: string, csvContent: string): void {
  if (typeof window === 'undefined') return
  const blob = new Blob([csvContent], { type: 'text/csv;charset=utf-8;' })
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = filename
  document.body.appendChild(link)
  link.click()
  document.body.removeChild(link)
  // 延迟释放，避免部分浏览器在下载真正开始前回收 Blob 导致下载失败
  setTimeout(() => URL.revokeObjectURL(url), 1000)
}

export interface EditableOptionEntry {
  key: string
  text: string
}

/** 将题目的 optionJson 解析为有序可编辑选项数组（默认提供 A~D 空槽） */
export function parseEditableOptions(questionType: number, optionJson?: string | null): EditableOptionEntry[] {
  if (questionType !== 1 && questionType !== 2) return []
  const defaults = ['A', 'B', 'C', 'D'].map(k => ({ key: k, text: '' }))
  if (!optionJson || !optionJson.trim()) return defaults
  try {
    const obj = JSON.parse(optionJson)
    if (!obj || typeof obj !== 'object' || Array.isArray(obj)) return defaults
    const entries = Object.entries(obj)
      .map(([k, v]) => ({ key: k.trim().toUpperCase(), text: String(v ?? '') }))
      .filter(item => item.key.length > 0)
      .sort((a, b) => a.key.localeCompare(b.key, 'en'))
    return entries.length ? entries : defaults
  } catch {
    return defaults
  }
}

/** 将结构化选项数组序列化回标准 JSON 字符串；非单选/多选题返回空串 */
export function serializeEditableOptions(questionType: number, entries: EditableOptionEntry[]): string {
  if (questionType !== 1 && questionType !== 2) return ''
  const out: Record<string, string> = {}
  for (const entry of entries) {
    const k = entry.key.trim().toUpperCase()
    const v = entry.text.trim()
    if (k && v) {
      out[k] = v
    }
  }
  return Object.keys(out).length ? JSON.stringify(out) : ''
}

export interface ComparableQuestionFields {
  stem: string
  optionJson?: string | null
  correct: string
  analysis?: string | null
  questionType: number
  blankCount?: number | null
  score: number
  reviewStatus: string
  qcGrade?: string | null
}

function normOpt(raw?: string | null): string {
  return (raw ?? '').trim()
}

/** 将选项 JSON 规范化为可比较键：键大写去空白、值去首尾空白、丢弃空值、按键排序；非法 JSON 退回原文 */
function canonicalOptionKey(raw?: string | null): string {
  const text = normOpt(raw)
  if (!text) return ''
  try {
    const obj = JSON.parse(text)
    if (!obj || typeof obj !== 'object' || Array.isArray(obj)) return text
    const pairs = Object.entries(obj as Record<string, unknown>)
      .map(([k, v]) => [k.trim().toUpperCase(), String(v ?? '').trim()] as [string, string])
      .filter(([k, v]) => k && v)
      .sort(([a], [b]) => a.localeCompare(b, 'en'))
    return JSON.stringify(pairs)
  } catch {
    return text
  }
}

/** 判断两份选项 JSON 语义是否一致（忽略键序、空白与首尾空格） */
export function sameOptionContent(a?: string | null, b?: string | null): boolean {
  return canonicalOptionKey(a) === canonicalOptionKey(b)
}

/**
 * 与数据库 admin_update_question 口径完全一致的判分实质变更检测：
 * 仅修改题干错字或润色解析返回 false；修改答案/选项/题型/空数/分值、转入隔离池或勾选强制重置时返回 true。
 */
export function willTriggerAnswerReset(
  original: ComparableQuestionFields,
  draft: ComparableQuestionFields,
  forceReset = false,
): boolean {
  if (forceReset) return true
  if (original.correct.trim() !== draft.correct.trim()) return true
  if (!sameOptionContent(original.optionJson, draft.optionJson)) return true
  if (Number(original.questionType) !== Number(draft.questionType)) return true
  if (Number(original.blankCount ?? 0) !== Number(draft.blankCount ?? 0)) return true
  if (Number(original.score) !== Number(draft.score)) return true
  if (original.reviewStatus !== 'quarantined' && draft.reviewStatus === 'quarantined') return true
  return false
}
