import type { KbEntry } from '~/utils/knowledge'

/** 章节树节点（含子树汇总题量与虚拟“综合题”三级节点） */
export interface ChapterTreeNode {
  id: number
  subjectId: number
  code: string | null
  name: string
  level: number
  questionCount: number
  children: ChapterTreeNode[]
}

/** 单个章节基础信息 */
export interface ChapterDetail {
  id: number
  subjectId: number
  parentId?: number | null
  code: string | null
  name: string
  level: number
  virtual?: boolean
}

/** 章节已做题进度统计行 */
export interface ChapterProgressRow {
  code: string | null
  total: number
  answered: number
}

/** 真题卷列表摘要 */
export interface PaperSummary {
  id: number
  name: string
  subjectId: number
  score: number
  questionCount: number
  suggestTime: number | null
  availableCount?: number
  availableScore?: number
}

/** 真题卷分节题量统计 */
export interface PaperSectionSummary {
  sectionNo: number
  sectionName: string
  items: number
  missing: number
  available?: number
  score: number
}

/** 真题卷详情接口响应 */
export interface PaperDetailResponse {
  paper: PaperSummary | null
  sections: PaperSectionSummary[]
}

/** 题型数量聚合项 */
export interface TypeCountItem {
  type: number
  count: number
}

/** 章节题目列表单行摘要 */
export interface QuestionSummaryRow {
  id: number
  questionType: number
  stem: string
  hasImage?: boolean
  chapterName?: string
  chapterPath?: string
}

/** 章节题目分页响应 */
export interface QuestionListResponse {
  total: number
  page?: number
  size?: number
  typeCounts?: TypeCountItem[]
  rows: QuestionSummaryRow[]
}

/** 「继续上次练习」卡片会话摘要 */
export interface PracticeResumeSession {
  id: number
  mode: string
  targetId?: number | null
  targetName?: string | null
  questionCount: number
  answeredCount: number
  remainingCount: number
}

/** 做题历史会话摘要 */
export interface PracticeHistorySession {
  id: number
  mode: string
  targetId?: number | null
  targetName?: string | null
  startedAt: string
  finishedAt?: string | null
  score?: number | null
  totalScore?: number | null
  questionCount: number
  elapsedSec: number
  answeredCount: number
  correctCount: number
  paperQuestionCount?: number | null
  paperScore?: number | null
}

/** 做题历史分页响应 */
export interface PracticeHistoryListResponse {
  total: number
  totalAll?: number
  page: number
  size: number
  rows: PracticeHistorySession[]
  typeCounts?: TypeCountItem[]
}

/** 做题历史详情中的单题作答记录 */
export interface PracticeHistoryAnswerRow {
  questionId: number
  userAnswer?: string | null
  isCorrect: boolean
  scoreGot: number
  answeredAt: string
  questionType: number
  stem: string
  score: number
  blankCount?: number | null
  correct: string
  analysis?: string | null
  qcGrade?: string | null
  imageUrl?: string | null
  imageUrls?: string | null
}

/** 做题历史详情接口响应 */
export interface PracticeHistoryDetailResponse {
  session: PracticeHistorySession
  total: number
  page: number
  size: number
  rows: PracticeHistoryAnswerRow[]
}

/** 收藏夹单行与分页响应 */
export interface FavoriteRow {
  questionId: number
  questionType: number
  stem: string
  reviewStatus?: string
  available?: boolean
  kps?: string | null
}

export interface FavoriteListResponse {
  total: number
  page: number
  size: number
  rows: FavoriteRow[]
}

/** 错题本打印视图单题数据 */
export interface WrongPrintRow {
  questionId: number
  questionType: number
  stem: string
  optionJson?: string | null
  correct: string
  analysis?: string | null
}

/** 知识库节阅读器元数据与响应载荷 */
export interface KnowledgeSectionMeta {
  id: number
  code: string | null
  name: string
  chapterId?: number | null
  chapterCode?: string | null
  chapterName?: string | null
  courseCode?: string | null
  courseName?: string | null
}

export interface KnowledgeLegacyKp {
  id: number
  nodeId?: number | null
  title?: string
}

export interface KnowledgeSectionPayload {
  section: KnowledgeSectionMeta | null
  entries: KbEntry[]
  kps?: KnowledgeLegacyKp[]
}

/** 单条知识点定位响应 */
export interface KnowledgePointDetail {
  id: number
  nodeId?: number | null
  sectionId?: number | null
  title?: string
}

/** 知识库阅读进度同步结构 */
export interface KnowledgeProgressRow {
  sectionId: number
  learned?: boolean
  progressPct?: number
  lastKpId?: number | null
}

export interface KnowledgeProgressResponse {
  rows: KnowledgeProgressRow[]
}
