<script setup lang="ts">
// Tab 2：考生报错工作台（支持内联展开完整原题、同题批量结单/驳回）与近 30 天高错率异常题巡检榜
import { FEEDBACK_TYPE_LABEL, TYPE_LABEL } from '~/utils/constants'
import { renderMathText } from '~/utils/math'
import { parseQuestionOptions } from '~/utils/question'
import { buildCsvWithBom, downloadCsvFile } from '~/utils/admin'
import type {
  AdminFeedbackListResponse,
  AdminFeedbackRow,
  AdminPatrolResponse,
  AdminPatrolRow,
  AdminQuestionDetailResponse,
} from '~/types/admin'

const emit = defineEmits<{
  'open-question': [questionId: number]
  'changed': []
}>()

const api = useApi()
const toast = useToast()

const subMode = ref<'feedback' | 'patrol'>('feedback')

// 报错列表状态
const fbStatus = ref<'pending' | 'handled' | 'rejected' | 'all'>('pending')
const fbType = ref('all')
const fbQuery = ref('')
const fbPage = ref(1)
const fbSize = 30
const fbRows = ref<AdminFeedbackRow[]>([])
const fbTotal = ref(0)
const fbLoading = ref(false)
const fbError = ref('')

const noteMap = ref<Record<number, string>>({})
const batchSameMap = ref<Record<number, boolean>>({})
const expandedQuestionMap = ref<Record<number, AdminQuestionDetailResponse | null>>({})
const expandingId = ref<number | null>(null)
const resolvingId = ref<number | null>(null)
let fbSeq = 0
let patrolSeq = 0

const fbTotalPages = computed(() => Math.max(1, Math.ceil(fbTotal.value / fbSize)))

async function loadFeedback(targetPage = fbPage.value) {
  const seq = ++fbSeq
  fbLoading.value = true
  fbError.value = ''
  try {
    const params = new URLSearchParams({
      status: fbStatus.value,
      type: fbType.value,
      page: String(targetPage),
      size: String(fbSize),
    })
    if (fbQuery.value.trim()) params.set('q', fbQuery.value.trim())
    const res = await api.get<AdminFeedbackListResponse>(`/api/admin/feedback?${params.toString()}`)
    if (seq !== fbSeq) return
    expandedQuestionMap.value = {}
    fbRows.value = res.rows ?? []
    fbTotal.value = res.total ?? 0
    fbPage.value = res.page ?? targetPage
    for (const row of fbRows.value) {
      if ((row.openSameQuestionCount ?? 0) > 1 && batchSameMap.value[row.id] === undefined) {
        batchSameMap.value[row.id] = true
      }
    }
  } catch (e: unknown) {
    if (seq !== fbSeq) return
    fbError.value = e instanceof Error ? e.message : '加载反馈失败'
  } finally {
    if (seq === fbSeq) fbLoading.value = false
  }
}

async function toggleInlineQuestion(row: AdminFeedbackRow) {
  if (!row.questionId) return
  if (expandedQuestionMap.value[row.id]) {
    delete expandedQuestionMap.value[row.id]
    return
  }
  expandingId.value = row.id
  try {
    const detail = await api.get<AdminQuestionDetailResponse>(`/api/admin/questions/${row.questionId}`)
    expandedQuestionMap.value[row.id] = detail
  } catch (e: unknown) {
    toast.show(e instanceof Error ? e.message : '加载原题失败', 'error')
  } finally {
    expandingId.value = null
  }
}

async function resolveFeedback(row: AdminFeedbackRow, status: 'handled' | 'rejected') {
  if (resolvingId.value !== null) return
  resolvingId.value = row.id
  try {
    const res = await api.post<{ updated: number }>(`/api/admin/feedback/${row.id}/resolve`, {
      note: noteMap.value[row.id] ?? '',
      status,
      applyToSameQuestion: Boolean(batchSameMap.value[row.id]),
    })
    toast.show(
      `${status === 'rejected' ? '已驳回' : '已处理'}反馈（更新 ${res.updated} 条）`,
      'success',
    )
    await loadFeedback(fbPage.value)
    emit('changed')
  } catch (e: unknown) {
    toast.show(e instanceof Error ? e.message : '操作失败', 'error')
  } finally {
    resolvingId.value = null
  }
}

// 高错率巡检状态
const patrolDays = ref(30)
const patrolMinAttempts = ref(10)
const patrolMinPct = ref(85)
const patrolRows = ref<AdminPatrolRow[]>([])
const patrolLoading = ref(false)
const patrolError = ref('')

async function loadPatrol() {
  const seq = ++patrolSeq
  patrolLoading.value = true
  patrolError.value = ''
  try {
    const res = await api.get<AdminPatrolResponse>(
      `/api/admin/patrol/high-wrong?days=${patrolDays.value}&minAttempts=${patrolMinAttempts.value}&minWrongPct=${patrolMinPct.value}`,
    )
    if (seq !== patrolSeq) return
    patrolRows.value = res.rows ?? []
  } catch (e: unknown) {
    if (seq !== patrolSeq) return
    patrolError.value = e instanceof Error ? e.message : '加载巡检数据失败'
  } finally {
    if (seq === patrolSeq) patrolLoading.value = false
  }
}

function exportPatrolCsv() {
  if (!patrolRows.value.length) return
  const csv = buildCsvWithBom(
    ['题号', '题型', '作答次数', '答错次数', '错误率(%)', '待处理报错数', '是否金标', '上线状态', '题干预览'],
    patrolRows.value.map(r => [
      r.questionId,
      TYPE_LABEL[r.questionType] ?? r.questionType,
      r.attempts,
      r.wrongCount,
      r.wrongPct,
      r.openFeedbackCount,
      r.isGolden ? '是' : '否',
      r.reviewStatus,
      r.stemPreview,
    ]),
  )
  downloadCsvFile(`quiz-high-wrong-patrol-${patrolDays.value}d.csv`, csv)
}

function switchSubMode(mode: 'feedback' | 'patrol') {
  subMode.value = mode
  if (mode === 'patrol' && !patrolRows.value.length) {
    loadPatrol()
  }
}

function fmtTime(v?: string | null) {
  if (!v) return '—'
  return new Date(v).toLocaleString('zh-CN', {
    month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit',
  })
}

defineExpose({ reload: () => loadFeedback(fbPage.value) })
onMounted(() => loadFeedback(1))
</script>

<template>
  <div class="space-y-4">
    <!-- 二级功能切换 -->
    <div class="flex flex-wrap items-center justify-between gap-2">
      <div class="flex gap-2">
        <button type="button" class="min-h-10 rounded-lg border px-3.5 text-xs font-medium transition"
                :class="subMode === 'feedback' ? 'border-brand bg-brand text-white' : 'border-line-strong bg-surface-card text-fg-secondary'"
                @click="switchSubMode('feedback')">
          考生报错处理（{{ fbTotal }}）
        </button>
        <button type="button" class="min-h-10 rounded-lg border px-3.5 text-xs font-medium transition"
                :class="subMode === 'patrol' ? 'border-brand bg-brand text-white' : 'border-line-strong bg-surface-card text-fg-secondary'"
                @click="switchSubMode('patrol')">
          高错率异常题巡检榜
        </button>
      </div>
    </div>

    <!-- 1. 考生报错工作台 -->
    <div v-if="subMode === 'feedback'" class="space-y-3">
      <form class="flex flex-wrap items-center gap-2 rounded-xl border border-line-subtle bg-surface-card p-3 text-xs"
            @submit.prevent="loadFeedback(1)">
        <select v-model="fbStatus"
                class="min-h-10 rounded-lg border border-line-strong bg-surface-card px-2.5 text-fg-primary outline-none focus:border-brand"
                @change="loadFeedback(1)">
          <option value="pending">待处理 (open)</option>
          <option value="handled">已处理 (handled)</option>
          <option value="rejected">已驳回 (rejected)</option>
          <option value="all">全部状态</option>
        </select>

        <select v-model="fbType"
                class="min-h-10 rounded-lg border border-line-strong bg-surface-card px-2.5 text-fg-primary outline-none focus:border-brand"
                @change="loadFeedback(1)">
          <option value="all">全部反馈类型</option>
          <option value="answer">答案有误</option>
          <option value="stem">题干问题</option>
          <option value="option">选项问题</option>
          <option value="image">配图问题</option>
          <option value="other">其他勘误</option>
          <option value="contact">联系作者留言</option>
        </select>

        <input v-model="fbQuery" placeholder="搜题号（如 354502）、用户名或内容…"
               class="min-h-10 min-w-0 flex-1 rounded-lg border border-line-strong bg-surface-card px-3 text-fg-primary outline-none focus:border-brand" />

        <button type="submit" class="min-h-10 rounded-lg bg-brand px-4 font-medium text-white hover:bg-brand-hover">
          检索
        </button>
      </form>

      <p v-if="fbError" class="text-sm text-danger-fg">{{ fbError }}</p>
      <p v-else-if="fbLoading && !fbRows.length" class="py-8 text-center text-xs text-fg-muted">正在加载反馈列表…</p>

      <ul class="divide-y divide-line-subtle rounded-xl border border-line-subtle bg-surface-card">
        <li v-for="f in fbRows" :key="f.id" class="space-y-2.5 px-4 py-3.5 text-sm sm:px-5">
          <div class="flex flex-wrap items-center justify-between gap-2">
            <div class="flex flex-wrap items-center gap-1.5 text-xs">
              <span class="font-mono text-fg-muted">#{{ f.id }}</span>
              <button v-if="f.questionId" type="button"
                      class="rounded bg-brand-soft px-2 py-0.5 font-mono font-semibold text-brand hover:underline"
                      @click="emit('open-question', f.questionId)">
                题 #{{ f.questionId }}
              </button>
              <UiBadge v-else tone="blue">联系作者</UiBadge>

              <UiBadge v-if="f.questionType" tone="slate">{{ TYPE_LABEL[f.questionType] ?? f.questionType }}</UiBadge>
              <UiBadge v-if="f.isGolden" tone="amber">🔒 金标</UiBadge>
              <UiBadge v-if="f.reviewStatus === 'quarantined'" tone="red">已隔离</UiBadge>

              <span class="text-fg-secondary">· {{ FEEDBACK_TYPE_LABEL[f.type] ?? f.type }} · {{ f.username || '匿名' }}</span>

              <span v-if="f.questionId && Number(f.questionFeedbackCount) > 1"
                    class="rounded bg-warn-bg px-1.5 py-0.5 text-[11px] text-warn-fg">
                累计同题 {{ f.questionFeedbackCount }} 条（待处理 {{ f.openSameQuestionCount ?? 0 }}）
              </span>

              <UiBadge v-if="f.status === 'handled'" tone="green">已处理</UiBadge>
              <UiBadge v-else-if="f.status === 'rejected'" tone="slate">已驳回</UiBadge>
            </div>

            <div class="flex items-center gap-2 text-xs">
              <button v-if="f.questionId" type="button"
                      class="min-h-9 rounded-lg border border-line-strong px-2.5 text-fg-secondary hover:border-brand hover:text-brand"
                      @click="toggleInlineQuestion(f)">
                {{ expandedQuestionMap[f.id] ? '收起原题' : (expandingId === f.id ? '加载中…' : '展开原题') }}
              </button>
              <button v-if="f.questionId" type="button"
                      class="min-h-9 rounded-lg border border-brand/40 bg-brand-soft/50 px-2.5 font-medium text-brand hover:bg-brand-soft"
                      @click="emit('open-question', f.questionId)">
                {{ f.isGolden ? '查看详情' : '在线快修' }}
              </button>
              <span class="text-fg-muted">{{ fmtTime(f.createdAt) }}</span>
            </div>
          </div>

          <p class="whitespace-pre-wrap break-words text-fg-primary">{{ f.content }}</p>
          <p v-if="f.stemPreview && !expandedQuestionMap[f.id]" class="text-xs text-fg-muted">
            题干摘要：{{ formatText(f.stemPreview) }}
          </p>

          <!-- 内联展开完整原题上下文 -->
          <div v-if="expandedQuestionMap[f.id]" class="space-y-2 rounded-xl border border-line-subtle bg-surface-muted/40 p-3 text-xs">
            <p class="whitespace-pre-wrap break-words font-medium leading-6 text-fg-primary"
               v-html="renderMathText(expandedQuestionMap[f.id]!.question.stem)" />
            <ul v-if="expandedQuestionMap[f.id]!.question.optionJson" class="space-y-1 pl-1">
              <li v-for="[k, v] in parseQuestionOptions(expandedQuestionMap[f.id]!.question.questionType, expandedQuestionMap[f.id]!.question.optionJson)"
                  :key="k">
                <b class="mr-1 font-mono text-brand">{{ k }}.</b><span v-html="renderMathText(v)" />
              </li>
            </ul>
            <p class="rounded bg-success-bg px-2.5 py-1.5 text-success-fg">
              <b>当前标准答案：</b><span v-html="renderMathText(expandedQuestionMap[f.id]!.question.correct)" />
            </p>
            <p v-if="expandedQuestionMap[f.id]!.question.analysis" class="whitespace-pre-wrap leading-5 text-fg-secondary">
              <b>当前解析：</b><span v-html="renderMathText(expandedQuestionMap[f.id]!.question.analysis)" />
            </p>
          </div>

          <p v-if="f.adminNote && f.status !== 'open'" class="text-xs text-fg-secondary">
            管理员回复：{{ f.adminNote }}（{{ fmtTime(f.handledAt) }}）
          </p>

          <!-- 处理与批量结单操作栏 -->
          <div v-if="f.status === 'open'" class="space-y-2 pt-1">
            <div class="flex flex-wrap gap-2">
              <input v-model="noteMap[f.id]" maxlength="500"
                     placeholder="填写回复备注（考生可在「我的 → 我的反馈」中看到）"
                     class="min-h-10 min-w-0 flex-1 rounded-lg border border-line-strong bg-surface-card px-3 text-xs text-fg-primary outline-none focus:border-brand" />
              <button type="button" :disabled="resolvingId === f.id"
                      class="min-h-10 rounded-lg bg-brand px-3.5 text-xs font-medium text-white hover:bg-brand-hover disabled:opacity-50"
                      @click="resolveFeedback(f, 'handled')">
                {{ resolvingId === f.id ? '提交中…' : '标记已处理' }}
              </button>
              <button type="button" :disabled="resolvingId === f.id"
                      class="min-h-10 rounded-lg border border-line-strong bg-surface-card px-3 text-xs text-fg-secondary hover:border-danger-fg hover:text-danger-fg disabled:opacity-50"
                      @click="resolveFeedback(f, 'rejected')">
                驳回
              </button>
            </div>
            <label v-if="f.questionId && (f.openSameQuestionCount ?? 0) > 1"
                   class="inline-flex items-center gap-1.5 text-xs text-fg-secondary">
              <input v-model="batchSameMap[f.id]" type="checkbox" class="h-4 w-4 rounded border-line-strong" />
              <span>同步结单本题名下全部 {{ f.openSameQuestionCount }} 条待处理报错</span>
            </label>
          </div>
        </li>
        <li v-if="!fbLoading && !fbRows.length" class="px-5 py-8 text-center text-sm text-fg-muted">
          当前筛选条件下暂无反馈记录。
        </li>
      </ul>

      <div v-if="fbTotalPages > 1" class="flex items-center justify-center gap-2 pt-1 text-xs">
        <button v-if="fbPage > 1" type="button" class="min-h-10 rounded-lg border border-line-strong px-3"
                @click="loadFeedback(fbPage - 1)">上一页</button>
        <span class="tabular-nums text-fg-muted">{{ fbPage }} / {{ fbTotalPages }}（共 {{ fbTotal }} 条）</span>
        <button v-if="fbPage < fbTotalPages" type="button" class="min-h-10 rounded-lg border border-line-strong px-3"
                @click="loadFeedback(fbPage + 1)">下一页</button>
      </div>
    </div>

    <!-- 2. 近 N 天高错率异常题巡检面板 -->
    <div v-else class="space-y-3">
      <form class="flex flex-wrap items-center gap-2 rounded-xl border border-line-subtle bg-surface-card p-3 text-xs"
            @submit.prevent="loadPatrol">
        <label class="inline-flex items-center gap-1.5 text-fg-secondary">
          <span>近</span>
          <input v-model.number="patrolDays" type="number" min="1" max="180"
                 class="min-h-10 w-16 rounded-lg border border-line-strong bg-surface-card px-2 text-center text-fg-primary" />
          <span>天</span>
        </label>
        <label class="inline-flex items-center gap-1.5 text-fg-secondary">
          <span>作答 ≥</span>
          <input v-model.number="patrolMinAttempts" type="number" min="3" max="500"
                 class="min-h-10 w-16 rounded-lg border border-line-strong bg-surface-card px-2 text-center text-fg-primary" />
          <span>次</span>
        </label>
        <label class="inline-flex items-center gap-1.5 text-fg-secondary">
          <span>错误率 ≥</span>
          <input v-model.number="patrolMinPct" type="number" min="50" max="100"
                 class="min-h-10 w-16 rounded-lg border border-line-strong bg-surface-card px-2 text-center text-fg-primary" />
          <span>%</span>
        </label>
        <button type="submit" class="min-h-10 rounded-lg bg-brand px-4 font-medium text-white hover:bg-brand-hover">
          运行巡检
        </button>
        <button type="button" :disabled="!patrolRows.length"
                class="min-h-10 rounded-lg border border-line-strong bg-surface-card px-3 text-fg-primary hover:border-brand hover:text-brand disabled:opacity-50"
                @click="exportPatrolCsv">
          导出 CSV
        </button>
      </form>

      <p v-if="patrolError" class="text-sm text-danger-fg">{{ patrolError }}</p>
      <p v-else-if="patrolLoading" class="py-8 text-center text-xs text-fg-muted">正在聚合高频易错与疑似错题数据…</p>

      <ul v-else class="divide-y divide-line-subtle rounded-xl border border-line-subtle bg-surface-card">
        <li v-for="r in patrolRows" :key="r.questionId"
            class="flex flex-wrap items-center justify-between gap-3 px-4 py-3 text-xs sm:px-5">
          <div class="min-w-0 flex-1 space-y-1">
            <div class="flex flex-wrap items-center gap-1.5">
              <b class="font-mono text-fg-primary">#{{ r.questionId }}</b>
              <UiBadge tone="slate">{{ TYPE_LABEL[r.questionType] ?? r.questionType }}</UiBadge>
              <UiBadge tone="red">错率 {{ r.wrongPct }}%（{{ r.wrongCount }}/{{ r.attempts }}）</UiBadge>
              <UiBadge v-if="r.openFeedbackCount > 0" tone="amber">待处理报错 {{ r.openFeedbackCount }}</UiBadge>
              <UiBadge v-if="r.isGolden" tone="amber">🔒 金标</UiBadge>
              <UiBadge v-if="r.reviewStatus === 'quarantined'" tone="slate">已隔离</UiBadge>
            </div>
            <p class="truncate text-fg-secondary">{{ formatText(r.stemPreview) }}</p>
          </div>
          <button type="button"
                  class="min-h-10 shrink-0 rounded-lg border border-brand/40 bg-brand-soft/50 px-3 font-medium text-brand hover:bg-brand-soft"
                  @click="emit('open-question', r.questionId)">
            {{ r.isGolden ? '查看原题' : '核查 / 快修' }}
          </button>
        </li>
        <li v-if="!patrolRows.length" class="px-5 py-8 text-center text-sm text-fg-muted">
          当前阈值下未发现异常高错率题目。
        </li>
      </ul>
    </div>
  </div>
</template>
