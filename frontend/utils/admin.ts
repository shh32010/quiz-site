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
 * 解析保存时提交的 optionJson：
 * - 单选/多选题：语义未变时保留原字符串，避免键序差异误触发历史作答重算；
 * - 从单选/多选题切换为非选择题（如填空/综合）：清空旧选项（返回 null），禁止残留 A/B/C/D；
 * - 原本即为非选择题（如判断题）：原样保留库中选项。
 */
export function resolveDraftOptionJson(
  originalType: number | null | undefined,
  currentType: number,
  originalOptionJson: string | null | undefined,
  serializedChoiceOptions: string,
): string | null {
  const original = originalOptionJson ?? null
  if (currentType === 1 || currentType === 2) {
    return sameOptionContent(original, serializedChoiceOptions)
      ? original
      : (serializedChoiceOptions || null)
  }
  if (originalType === 1 || originalType === 2) {
    return null
  }
  return original
}

export interface AdminQuestionDraftCheckInput {
  stem: string
  correct: string
  questionType: number
  score: unknown
  blankCount: unknown
  optionJson: string | null
}

/** 校验管理后台题目快修表单，返回空串表示通过，否则返回中文错误提示 */
export function validateAdminQuestionDraft(draft: AdminQuestionDraftCheckInput): string {
  if (!draft.stem.trim()) return '题干不能为空'
  if (!draft.correct.trim()) return '标准答案不能为空'
  const scoreNum = typeof draft.score === 'number' ? draft.score : Number(String(draft.score ?? '').trim())
  if (String(draft.score ?? '').trim() === '' || !Number.isInteger(scoreNum) || scoreNum < 1 || scoreNum > 50) {
    return '分值必须为 1~50 的整数'
  }
  if ((draft.questionType === 1 || draft.questionType === 2) && !draft.optionJson) {
    return '单选/多选题至少需要填写有效选项'
  }
  if (draft.questionType === 4) {
    const rawBlank = String(draft.blankCount ?? '').trim()
    let parsedBlank = 0
    if (rawBlank !== '') {
      parsedBlank = Number(rawBlank)
      if (!Number.isInteger(parsedBlank) || parsedBlank < 1 || parsedBlank > 20) {
        return '填空空数必须为 1~20 的整数'
      }
    }
    if (parsedBlank > 1 && /[\r\n]/.test(draft.correct) && !draft.correct.includes('；')) {
      return '多空填空题标准答案请使用中文分号 ； 分隔，不要用换行'
    }
  }
  return ''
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
