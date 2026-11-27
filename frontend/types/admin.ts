/** 管理后台各工作台共用强类型定义 */

export type AdminTabKey = 'overview' | 'feedback' | 'questions' | 'users' | 'announcement' | 'audit'

export interface AdminStatsSummary {
  users: number
  usersUnlimited?: number
  usersDisabled?: number
  usersActiveToday?: number
  activeQuestions?: number
  quarantinedQuestions?: number
  sessions: number
  answers: number
  answersToday?: number
  wrongPending: number
  feedbackPending: number
  resetPending?: number
  aiCallsToday?: number
  aiCacheEntries?: number
}

export interface AdminVisitDailyItem {
  day: string
  date?: string
  pv: number
  uv: number
}

export interface AdminLearningDailyItem {
  day: string
  date?: string
  registrations: number
  answers: number
  aiCalls: number
}

export interface AdminTopPathItem {
  path: string
  pv: number
  uv: number
}

export interface AdminReferrerItem {
  referrer: string
  pv: number
  uv: number
}

export interface AdminVisitsResponse {
  days: number
  summary: {
    pv: number
    uv: number
    mobilePv: number
  }
  daily: AdminVisitDailyItem[]
  learningDaily?: AdminLearningDailyItem[]
  top: AdminTopPathItem[]
  referrers?: AdminReferrerItem[]
}

export interface AdminFeedbackRow {
  id: number
  questionId: number | null
  type: string
  content: string
  status: 'open' | 'handled' | 'rejected' | string
  adminNote?: string | null
  createdAt: string
  handledAt?: string | null
  username?: string | null
  stemPreview?: string | null
  questionType?: number | null
  isGolden?: boolean
  reviewStatus?: string | null
  questionFeedbackCount: number
  openSameQuestionCount?: number
}

export interface AdminFeedbackListResponse {
  rows: AdminFeedbackRow[]
  total: number
  page: number
  size: number
}

export interface AdminPatrolRow {
  questionId: number
  questionType: number
  stemPreview: string
  reviewStatus: string
  qcGrade?: string | null
  isGolden: boolean
  attempts: number
  wrongCount: number
  wrongPct: number
  lastAnswerAt: string
  openFeedbackCount: number
}

export interface AdminPatrolResponse {
  days: number
  minAttempts: number
  minWrongPct: number
  rows: AdminPatrolRow[]
}

export interface AdminUserRow {
  id: string
  username: string
  email: string
  emailVerified?: boolean
  role: 'user' | 'unlimited' | 'admin' | string
  disabled?: boolean
  createdAt: string
  lastIp?: string | null
  lastLoginAt?: string | null
  sessions: number
  answers: number
  todayAnswers?: number
  todayAiUsed?: number
}

export interface AdminUserListResponse {
  rows: AdminUserRow[]
  total: number
  page: number
  size: number
}

export interface AdminPasswordResetTicket {
  id: number
  username: string
  contact: string
  note?: string | null
  status: 'open' | 'handled' | 'rejected' | string
  adminNote?: string | null
  createdAt: string
  handledAt?: string | null
}

export interface AdminQuestionListRow {
  id: number
  questionType: number
  stemPreview: string
  correct: string
  score: number
  blankCount?: number | null
  reviewStatus: 'ok' | 'quarantined' | string
  qcGrade?: string | null
  isGolden: boolean
  hasImage: boolean
  chapterId?: number | null
  chapterName?: string | null
  openFeedbackCount: number
}

export interface AdminQuestionListResponse {
  rows: AdminQuestionListRow[]
  total: number
  page: number
  size: number
}

export interface AdminQuestionCore {
  id: number
  questionType: number
  subjectId?: number | null
  stem: string
  optionJson?: string | null
  correct: string
  analysis?: string | null
  score: number
  blankCount?: number | null
  reviewStatus: 'ok' | 'quarantined' | string
  qcGrade?: string | null
  isGolden: boolean
  hasImage: boolean
  source?: string | null
  courseCode?: string | null
  chapterId?: number | null
  chapterLevel?: number | null
  chapterCode?: string | null
  chapterName?: string | null
  chapterPath?: string | null
  sectionId?: number | null
  nodeId?: number | null
  imageUrls?: string | null
}

export interface AdminQuestionDetailResponse {
  question: AdminQuestionCore
  answerStats: {
    attempts: number
    wrongCount: number
    wrongPct: number
  }
  kps: Array<{ id: number; title: string; nodeId?: number | null }>
  feedbacks: Array<{
    id: number
    type: string
    content: string
    status: string
    adminNote?: string | null
    createdAt: string
    username?: string | null
  }>
  aiCaches: Array<{
    id: number
    mode: string
    model?: string | null
    createdAt: string
    preview: string
  }>
  audits: Array<{
    id: number
    action: string
    summary: string
    createdAt: string
    beforeJson?: string | null
    afterJson?: string | null
    adminUsername?: string | null
  }>
}

export interface AdminQuestionMutationResult {
  ok: boolean
  auditId: number
  questionId: number
  judgeChanged: boolean
  answersCleared?: number
  wrongCleared?: number
  sessionsRecalculated?: number
  aiCacheCleared?: number
}

export interface AdminCacheStatusResponse {
  namespaces: Array<{ name: string; description: string }>
  aiByMode: Array<{ mode: string; count: number }>
}

export interface AdminAuditLogRow {
  id: number
  adminId: string
  adminUsername?: string | null
  action: string
  targetType: string
  targetId: string
  summary: string
  beforeJson?: string | null
  afterJson?: string | null
  createdAt: string
}

export interface AdminAuditListResponse {
  rows: AdminAuditLogRow[]
  total: number
  page: number
  size: number
}
