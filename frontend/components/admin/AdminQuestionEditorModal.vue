<script setup lang="ts">
// 共用题目检视与受控在线快修弹窗（支持结构化选项编辑、实时 KaTeX 预览、智能清记录提示与审计回滚）
import { TYPE_LABEL } from '~/utils/constants'
import { renderMathText } from '~/utils/math'
import { resolveKnowledgeHref } from '~/utils/question'
import {
  parseEditableOptions,
  resolveDraftOptionJson,
  serializeEditableOptions,
  validateAdminQuestionDraft,
  willTriggerAnswerReset,
  type EditableOptionEntry,
} from '~/utils/admin'
import type {
  AdminQuestionCore,
  AdminQuestionDetailResponse,
  AdminQuestionMutationResult,
} from '~/types/admin'

const props = defineProps<{
  modelValue: boolean
  questionId: number | null
}>()
const emit = defineEmits<{
  'update:modelValue': [value: boolean]
  'saved': [questionId: number]
}>()

const api = useApi()
const toast = useToast()
const ask = useConfirm()

const loading = ref(false)
const saving = ref(false)
const confirming = ref(false)
const clearingAiCache = ref(false)
const error = ref('')
const detail = ref<AdminQuestionDetailResponse | null>(null)
const viewTab = ref<'edit' | 'preview'>('edit')

const stem = ref('')
const questionType = ref<number>(1)
const optionEntries = ref<EditableOptionEntry[]>([])
const correct = ref('')
const analysis = ref('')
const score = ref<number>(2)
const blankCount = ref<number | null>(null)
// 保留原始状态值，不把未知状态静默改成 ok（非 ok/quarantined 时由数据库拒绝并提示）
const reviewStatus = ref<string>('ok')
const qcGrade = ref('')
const forceResetAnswers = ref(false)
const reason = ref('')

const lightboxOpen = ref(false)
const lightboxImages = ref<string[]>([])
const lightboxStart = ref(0)

const q = computed<AdminQuestionCore | null>(() => detail.value?.question ?? null)
const isGolden = computed(() => Boolean(q.value?.isGolden))
const isChoice = computed(() => questionType.value === 1 || questionType.value === 2)
const knowledgeHref = computed(() => {
  if (!q.value?.chapterId) return ''
  return resolveKnowledgeHref({
    sectionId: q.value.sectionId,
    nodeId: q.value.nodeId,
    courseCode: q.value.courseCode,
    nodeCode: q.value.chapterCode,
  })
})

const images = computed<string[]>(() => {
  const raw = q.value?.imageUrls ?? ''
  return raw.split(',').map(s => s.trim()).filter(Boolean)
})

const serializedOptions = computed(() => serializeEditableOptions(questionType.value, optionEntries.value))

const draftOptionJson = computed<string | null>(() =>
  resolveDraftOptionJson(q.value?.questionType, questionType.value, q.value?.optionJson, serializedOptions.value),
)

const resetTriggered = computed(() => {
  if (!q.value) return false
  return willTriggerAnswerReset(
    {
      stem: q.value.stem ?? '',
      optionJson: q.value.optionJson ?? '',
      correct: q.value.correct ?? '',
      analysis: q.value.analysis ?? '',
      questionType: q.value.questionType,
      blankCount: q.value.blankCount ?? null,
      score: q.value.score,
      reviewStatus: q.value.reviewStatus,
      qcGrade: q.value.qcGrade ?? '',
    },
    {
      stem: stem.value,
      optionJson: draftOptionJson.value,
      correct: correct.value,
      analysis: analysis.value,
      questionType: questionType.value,
      blankCount: blankCount.value,
      score: score.value,
      reviewStatus: reviewStatus.value,
      qcGrade: qcGrade.value,
    },
    forceResetAnswers.value,
  )
})

function syncDraftFromQuestion(src: AdminQuestionCore) {
  stem.value = src.stem ?? ''
  questionType.value = Number(src.questionType) || 1
  optionEntries.value = parseEditableOptions(questionType.value, src.optionJson)
  correct.value = src.correct ?? ''
  analysis.value = src.analysis ?? ''
  score.value = Number(src.score) || 2
  blankCount.value = src.blankCount ?? null
  reviewStatus.value = src.reviewStatus || 'ok'
  qcGrade.value = src.qcGrade ?? ''
  forceResetAnswers.value = false
  reason.value = ''
}

// 递增请求令牌：快速切换题目时丢弃过期响应，避免旧题数据覆盖当前弹窗
let fetchSeq = 0

async function fetchDetail() {
  if (!props.modelValue || !props.questionId) return
  const seq = ++fetchSeq
  const targetId = props.questionId
  // 切换题目时先清空上一题残留快照，避免加载失败时仍显示并误提交旧题
  detail.value = null
  loading.value = true
  error.value = ''
  try {
    const res = await api.get<AdminQuestionDetailResponse>(`/api/admin/questions/${targetId}`)
    if (seq !== fetchSeq) return
    detail.value = res
    syncDraftFromQuestion(res.question)
    viewTab.value = res.question.isGolden ? 'preview' : 'edit'
  } catch (e: unknown) {
    if (seq !== fetchSeq) return
    error.value = e instanceof Error ? e.message : '加载题目详情失败'
  } finally {
    if (seq === fetchSeq) loading.value = false
  }
}

watch(() => [props.modelValue, props.questionId], () => {
  if (props.modelValue && props.questionId) {
    fetchDetail()
  }
}, { immediate: true })

watch(questionType, (nextType) => {
  if ((nextType === 1 || nextType === 2) && optionEntries.value.length === 0) {
    optionEntries.value = parseEditableOptions(nextType, q.value?.optionJson)
  }
})

function addOptionSlot() {
  const nextCharCode = 65 + optionEntries.value.length
  const nextKey = nextCharCode <= 90 ? String.fromCharCode(nextCharCode) : `OPT${optionEntries.value.length + 1}`
  optionEntries.value.push({ key: nextKey, text: '' })
}

function removeOptionSlot(idx: number) {
  if (optionEntries.value.length <= 2) return
  optionEntries.value.splice(idx, 1)
}

function openImage(idx: number) {
  lightboxImages.value = images.value
  lightboxStart.value = idx
  lightboxOpen.value = true
}

function normalizedBlankCount(): number | null {
  const raw = blankCount.value as unknown
  if (raw === null || raw === undefined || String(raw).trim() === '') return null
  return Number(raw)
}

async function saveChanges() {
  if (!q.value || isGolden.value || saving.value || confirming.value) return
  error.value = ''
  const validationErr = validateAdminQuestionDraft({
    stem: stem.value,
    correct: correct.value,
    questionType: questionType.value,
    score: score.value,
    blankCount: blankCount.value,
    optionJson: draftOptionJson.value,
  })
  if (validationErr) {
    error.value = validationErr
    return
  }
  const qid = q.value.id
  // 确认弹窗弹出前先拍下完整提交快照，防止等待确认期间表单被修改导致提交预期外内容
  const payload = {
    stem: stem.value,
    optionJson: draftOptionJson.value,
    correct: correct.value,
    analysis: analysis.value,
    questionType: questionType.value,
    // 将空字符串归一化为 null，不为历史 null 值自动补 1，避免误判为「填空数变更」
    blankCount: normalizedBlankCount(),
    score: Number(score.value),
    reviewStatus: reviewStatus.value,
    qcGrade: qcGrade.value,
    forceResetAnswers: forceResetAnswers.value,
    reason: reason.value,
  }

  if (resetTriggered.value) {
    confirming.value = true
    let confirmed = false
    try {
      confirmed = await ask({
        title: '确认修改判分字段并重算记录',
        message: `本题（#${qid}）的答案/选项/题型/分值或隔离状态已变更（或勾选了强制重置）。保存后将自动清理该题历史作答与错题记录并重算已完结会话得分，确定继续吗？`,
        confirmText: '确认保存并重算',
        danger: true,
      })
    } finally {
      confirming.value = false
    }
    if (!confirmed) return
  }
  // 二次校验弹窗仍打开且当前题目未被切换，避免跨题误提交
  if (!props.modelValue || q.value?.id !== qid) return

  saving.value = true
  try {
    const res = await api.put<AdminQuestionMutationResult>(`/api/admin/questions/${qid}`, payload)
    const extra = res.judgeChanged
      ? `（已清作答 ${res.answersCleared ?? 0} 条、错题 ${res.wrongCleared ?? 0} 条、重算会话 ${res.sessionsRecalculated ?? 0} 个）`
      : '（仅文本更新，保留考生记录）'
    toast.show(`题目 #${qid} 已保存生效${extra}`, 'success', 4500)
    await fetchDetail()
    emit('saved', qid)
  } catch (e: unknown) {
    error.value = e instanceof Error ? e.message : '保存失败'
  } finally {
    saving.value = false
  }
}

async function clearAiCache() {
  if (!q.value || clearingAiCache.value) return
  clearingAiCache.value = true
  try {
    const r = await api.del<{ removed: number }>(`/api/admin/questions/${q.value.id}/ai-cache`)
    toast.show(`已清除本题 AI 解析缓存 ${r.removed} 条`, 'success')
    await fetchDetail()
  } catch (e: unknown) {
    toast.show(e instanceof Error ? e.message : '清理 AI 缓存失败', 'error')
  } finally {
    clearingAiCache.value = false
  }
}

async function rollbackToAudit(auditId: number) {
  if (!q.value || saving.value || confirming.value) return
  const qid = q.value.id
  confirming.value = true
  let ok = false
  try {
    ok = await ask({
      title: '回滚题目版本',
      message: `确定将题目 #${qid} 恢复至审计记录 #${auditId} 修改前的快照吗？若回滚涉及答案/选项/分值等判分字段，将重新清理当前作答记录并重算会话成绩（先前已被删除的历史作答无法随回滚恢复）。`,
      confirmText: '确认回滚',
      danger: true,
    })
  } finally {
    confirming.value = false
  }
  if (!ok) return
  if (!props.modelValue || q.value?.id !== qid) return
  saving.value = true
  try {
    await api.post(`/api/admin/questions/rollback/${auditId}`, { reason: '管理后台手动点击回滚' })
    toast.show(`已回滚至审计 #${auditId} 修改前状态`, 'success')
    await fetchDetail()
    emit('saved', qid)
  } catch (e: unknown) {
    error.value = e instanceof Error ? e.message : '回滚失败'
  } finally {
    saving.value = false
  }
}

function fmtShortTime(v?: string | null) {
  if (!v) return '—'
  return new Date(v).toLocaleString('zh-CN', {
    month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit',
  })
}
</script>

<template>
  <UiModal :model-value="modelValue" :title="questionId ? `题目详情与快修 · #${questionId}` : '题目详情'" size="xl"
           @update:model-value="emit('update:modelValue', $event)">
    <div v-if="loading" class="py-10 text-center text-sm text-fg-secondary">正在加载题目完整数据…</div>
    <p v-else-if="error && !q" class="py-6 text-center text-sm text-danger-fg">{{ error }}</p>

    <div v-else-if="q && detail" class="space-y-4 text-xs sm:text-sm">
      <!-- 顶部元信息与金标锁提示 -->
      <div class="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-line-subtle bg-surface-muted/50 p-3">
        <div class="flex flex-wrap items-center gap-1.5 text-xs">
          <UiBadge tone="blue">{{ TYPE_LABEL[q.questionType] ?? `题型${q.questionType}` }}</UiBadge>
          <UiBadge :tone="q.reviewStatus === 'ok' ? 'green' : 'amber'">
            {{ q.reviewStatus === 'ok' ? '正常可练 (ok)' : '隔离下架 (quarantined)' }}
          </UiBadge>
          <UiBadge v-if="q.isGolden" tone="amber">🔒 金标保护题（禁止在线修改）</UiBadge>
          <span v-if="q.chapterPath || q.chapterName" class="text-fg-secondary">
            考纲归属：{{ q.chapterPath || `${q.chapterCode ? `${q.chapterCode} ` : ''}${q.chapterName}` }}
          </span>
          <NuxtLink v-if="knowledgeHref" :to="knowledgeHref" target="_blank"
                    class="rounded bg-brand-soft px-2 py-0.5 font-medium text-brand hover:underline">
            查看对应讲义 ↗
          </NuxtLink>
          <span class="text-fg-muted">
            · 累计作答 {{ detail.answerStats.attempts }} 次（错误率 {{ detail.answerStats.wrongPct }}%）
          </span>
        </div>

        <div class="flex gap-1 text-xs">
          <button type="button" class="min-h-9 rounded-lg border px-3"
                  :class="viewTab === 'edit' ? 'border-brand bg-brand text-white' : 'border-line-strong bg-surface-card text-fg-secondary'"
                  @click="viewTab = 'edit'">
            {{ isGolden ? '字段检视' : '编辑字段' }}
          </button>
          <button type="button" class="min-h-9 rounded-lg border px-3"
                  :class="viewTab === 'preview' ? 'border-brand bg-brand text-white' : 'border-line-strong bg-surface-card text-fg-secondary'"
                  @click="viewTab = 'preview'">
            排版与公式预览
          </button>
        </div>
      </div>

      <p v-if="isGolden" class="rounded-lg border border-warn-border bg-warn-bg px-3 py-2 text-xs text-warn-fg">
        本题为 200 道基准金标题目之一，受数据库 `trg_protect_gold_question` 与存储过程双重只读保护；如需调整请联系数据库管理员走专项脚本。
      </p>

      <p v-if="error" class="rounded-lg border border-danger-border bg-danger-bg px-3 py-2 text-xs text-danger-fg">
        {{ error }}
      </p>

      <!-- 编辑视图 -->
      <div v-if="viewTab === 'edit'" class="space-y-3">
        <div class="grid gap-3 sm:grid-cols-4">
          <label class="block">
            <span class="text-xs text-fg-secondary">题型</span>
            <select v-model.number="questionType" :disabled="isGolden"
                    class="mt-1 min-h-10 w-full rounded-lg border border-line-strong bg-surface-card px-2.5 text-sm text-fg-primary outline-none focus:border-brand disabled:opacity-60">
              <option :value="1">1 · 单选题</option>
              <option :value="2">2 · 多选题</option>
              <option :value="3">3 · 判断题</option>
              <option :value="4">4 · 填空题</option>
              <option :value="5">5 · 综合应用题</option>
            </select>
          </label>
          <label class="block">
            <span class="text-xs text-fg-secondary">分值（1~50）</span>
            <input v-model.number="score" type="number" min="1" max="50" :disabled="isGolden"
                   class="mt-1 min-h-10 w-full rounded-lg border border-line-strong bg-surface-card px-2.5 text-sm text-fg-primary outline-none focus:border-brand disabled:opacity-60" />
          </label>
          <label class="block">
            <span class="text-xs text-fg-secondary">上线状态</span>
            <select v-model="reviewStatus" :disabled="isGolden"
                    class="mt-1 min-h-10 w-full rounded-lg border border-line-strong bg-surface-card px-2.5 text-sm text-fg-primary outline-none focus:border-brand disabled:opacity-60">
              <option value="ok">正常可练 (ok)</option>
              <option value="quarantined">隔离下架 (quarantined)</option>
            </select>
          </label>
          <label class="block">
            <span class="text-xs text-fg-secondary">质检等级（qc_grade）</span>
            <select v-model="qcGrade" :disabled="isGolden"
                    class="mt-1 min-h-10 w-full rounded-lg border border-line-strong bg-surface-card px-2.5 text-sm text-fg-primary outline-none focus:border-brand disabled:opacity-60">
              <option value="">未标记</option>
              <option value="good">good（已核验优质）</option>
              <option value="ok">ok（正常）</option>
              <option value="warn">warn（存疑待查）</option>
              <option value="error">error（前台提示可能不准）</option>
            </select>
          </label>
        </div>

        <label class="block">
          <span class="text-xs text-fg-secondary">题干（支持 `$...$` KaTeX 行内公式）</span>
          <textarea v-model="stem" rows="4" :disabled="isGolden"
                    class="mt-1 w-full rounded-lg border border-line-strong bg-surface-card p-2.5 text-sm leading-6 text-fg-primary outline-none focus:border-brand disabled:opacity-60" />
        </label>

        <!-- 配图预览 -->
        <div v-if="images.length" class="space-y-1.5">
          <span class="text-xs text-fg-secondary">题目配图（点击可放大核对）</span>
          <div class="flex flex-wrap gap-2">
            <button v-for="(src, idx) in images" :key="`${src}-${idx}`" type="button"
                    class="cursor-zoom-in rounded-lg border border-line-subtle p-1 hover:border-brand"
                    @click="openImage(idx)">
              <img :src="src" alt="题目配图" class="max-h-32 w-auto object-contain" />
            </button>
          </div>
        </div>

        <!-- 结构化选项编辑（单选/多选） -->
        <div v-if="isChoice" class="space-y-2 rounded-xl border border-line-subtle bg-surface-card p-3">
          <div class="flex items-center justify-between">
            <span class="text-xs font-medium text-fg-secondary">选项配置（留空项自动忽略）</span>
            <button v-if="!isGolden" type="button"
                    class="min-h-9 rounded-lg border border-line-strong px-2.5 text-xs text-fg-primary hover:border-brand hover:text-brand"
                    @click="addOptionSlot">+ 添加选项</button>
          </div>
          <div v-for="(opt, idx) in optionEntries" :key="idx" class="flex items-center gap-2">
            <input v-model="opt.key" maxlength="4" :disabled="isGolden"
                   class="min-h-10 w-12 shrink-0 rounded-lg border border-line-strong bg-surface-muted px-2 text-center font-mono text-xs font-bold text-fg-primary outline-none focus:border-brand" />
            <input v-model="opt.text" :disabled="isGolden" placeholder="选项内容（支持 $...$ 公式）"
                   class="min-h-10 min-w-0 flex-1 rounded-lg border border-line-strong bg-surface-card px-2.5 text-sm text-fg-primary outline-none focus:border-brand" />
            <button v-if="!isGolden && optionEntries.length > 2" type="button"
                    class="min-h-10 shrink-0 rounded-lg border border-line-subtle px-2.5 text-xs text-fg-muted hover:text-danger-fg"
                    @click="removeOptionSlot(idx)">删除</button>
          </div>
        </div>

        <div class="grid gap-3 sm:grid-cols-2">
          <div class="space-y-1">
            <span class="text-xs text-fg-secondary">
              标准答案
              <span v-if="questionType === 2" class="text-fg-muted">（多选如 A,B,C）</span>
              <span v-else-if="questionType === 3" class="text-fg-muted">（判断：A=正确，B=错误）</span>
              <span v-else-if="questionType === 4" class="text-fg-muted">（多空用中文分号 ； 分隔，同空备选答案用 ¦ 分隔）</span>
            </span>
            <div v-if="questionType === 3" class="flex gap-2 pt-0.5">
              <button type="button" :disabled="isGolden"
                      class="min-h-10 flex-1 rounded-lg border text-xs font-medium"
                      :class="correct.trim().toUpperCase() === 'A' ? 'border-brand bg-brand-soft text-brand-on-soft' : 'border-line-strong bg-surface-card text-fg-secondary'"
                      @click="correct = 'A'">A · 正确（√）</button>
              <button type="button" :disabled="isGolden"
                      class="min-h-10 flex-1 rounded-lg border text-xs font-medium"
                      :class="correct.trim().toUpperCase() === 'B' ? 'border-brand bg-brand-soft text-brand-on-soft' : 'border-line-strong bg-surface-card text-fg-secondary'"
                      @click="correct = 'B'">B · 错误（×）</button>
            </div>
            <textarea v-else v-model="correct" rows="2" :disabled="isGolden"
                      class="w-full rounded-lg border border-line-strong bg-surface-card p-2.5 font-mono text-sm text-fg-primary outline-none focus:border-brand disabled:opacity-60" />
          </div>

          <label v-if="questionType === 4" class="block">
            <span class="text-xs text-fg-secondary">填空空数（blank_count）</span>
            <input v-model.number="blankCount" type="number" min="1" max="20" :disabled="isGolden"
                   class="mt-1 min-h-10 w-full rounded-lg border border-line-strong bg-surface-card px-2.5 text-sm text-fg-primary outline-none focus:border-brand disabled:opacity-60" />
          </label>
        </div>

        <label class="block">
          <span class="text-xs text-fg-secondary">题目解析（支持 `$...$` 行内公式）</span>
          <textarea v-model="analysis" rows="4" :disabled="isGolden"
                    class="mt-1 w-full rounded-lg border border-line-strong bg-surface-card p-2.5 text-sm leading-6 text-fg-primary outline-none focus:border-brand disabled:opacity-60" />
        </label>

        <div v-if="!isGolden" class="grid gap-3 sm:grid-cols-2">
          <label class="block">
            <span class="text-xs text-fg-secondary">修改原因备注（写入审计日志）</span>
            <input v-model="reason" maxlength="300" placeholder="如：根据考生报错 #89 修正选项 C 错别字"
                   class="mt-1 min-h-10 w-full rounded-lg border border-line-strong bg-surface-card px-2.5 text-sm text-fg-primary outline-none focus:border-brand" />
          </label>
          <label class="flex items-center gap-2 pt-5 text-xs text-fg-secondary">
            <input v-model="forceResetAnswers" type="checkbox" class="h-4 w-4 rounded border-line-strong" />
            <span>强制重置该题历史作答与错题（即使未改答案）</span>
          </label>
        </div>

        <!-- 智能影响范围提示 -->
        <div v-if="!isGolden" class="rounded-lg border px-3 py-2 text-xs"
             :class="resetTriggered ? 'border-warn-border bg-warn-bg text-warn-fg' : 'border-success-border bg-success-bg text-success-fg'">
          <template v-if="resetTriggered">
            ⚠️ <b>将重算历史作答：</b>检测到答案 / 选项 / 题型 / 分值 / 隔离状态变更（或已勾选强制重置）。保存后将自动清理该题考生作答与错题记录并重算已交卷得分，同时刷新 AI 与只读缓存。
          </template>
          <template v-else>
            ✓ <b>无损润色模式：</b>仅修改题干文本、解析或质检标记，保存后保留考生现有作答与错题本，仅清除该题旧 AI 缓存并刷新只读缓存。
          </template>
        </div>
      </div>

      <!-- 实时渲染预览视图 -->
      <div v-else class="space-y-3 rounded-xl border border-line-subtle bg-surface-card p-4">
        <p class="whitespace-pre-wrap break-words text-sm leading-6 text-fg-primary" v-html="renderMathText(stem)" />
        <div v-if="images.length" class="flex flex-wrap gap-2">
          <img v-for="(src, idx) in images" :key="`preview-${src}-${idx}`" :src="src" alt="题目配图" class="max-h-52 rounded-lg border border-line-subtle" />
        </div>
        <ul v-if="isChoice" class="space-y-1.5 text-sm">
          <li v-for="opt in optionEntries.filter(o => o.text.trim())" :key="opt.key"
              class="rounded-lg border border-line-subtle px-3 py-2">
            <b class="mr-1.5 font-mono text-brand">{{ opt.key }}.</b>
            <span v-html="renderMathText(opt.text)" />
          </li>
        </ul>
        <div class="rounded-lg bg-success-bg px-3 py-2 text-xs text-success-fg">
          <b>标准答案：</b><span v-html="renderMathText(correct)" />
        </div>
        <div v-if="analysis" class="rounded-lg bg-surface-muted px-3 py-2 text-xs leading-6 text-fg-secondary">
          <b>解析：</b><span class="whitespace-pre-wrap" v-html="renderMathText(analysis)" />
        </div>
        <div v-if="q.chapterPath || q.chapterName || detail.kps.length" class="flex flex-wrap items-center gap-1.5 pt-1 text-xs">
          <span class="text-fg-muted">考纲节点：</span>
          <NuxtLink v-if="knowledgeHref" :to="knowledgeHref" target="_blank"
                    class="rounded bg-brand-soft px-2 py-0.5 font-medium text-brand hover:underline">
            {{ q.chapterPath || `${q.chapterCode ?? ''} ${q.chapterName ?? ''}`.trim() }} ↗
          </NuxtLink>
          <span v-for="kp in detail.kps" :key="kp.id" class="rounded bg-surface-muted px-2 py-0.5 text-fg-muted" title="细粒度历史标签">
            #{{ kp.title }}
          </span>
        </div>
      </div>

      <!-- 折叠抽屉：AI 缓存 & 修改审计回滚 -->
      <details class="rounded-xl border border-line-subtle bg-surface-card p-3 text-xs">
        <summary class="cursor-pointer font-medium text-fg-primary">
          AI 解析缓存（{{ detail.aiCaches.length }} 条）与本题修改审计历史（{{ detail.audits.length }} 条）
        </summary>
        <div class="mt-3 space-y-3 border-t border-line-subtle pt-3">
          <div class="flex flex-wrap items-center justify-between gap-2">
            <span class="text-fg-secondary">持久化 AI 缓存：{{ detail.aiCaches.length }} 条</span>
            <button v-if="detail.aiCaches.length" type="button" :disabled="clearingAiCache"
                    class="min-h-9 rounded-lg border border-line-strong px-3 text-xs text-fg-primary hover:border-danger-fg hover:text-danger-fg disabled:opacity-50"
                    @click="clearAiCache">
              {{ clearingAiCache ? '清理中…' : '清除本题 AI 缓存（下次重新生成）' }}
            </button>
          </div>
          <ul v-if="detail.aiCaches.length" class="space-y-1.5">
            <li v-for="c in detail.aiCaches" :key="c.id" class="rounded-lg bg-surface-muted px-3 py-2 text-fg-secondary">
              <div class="flex justify-between text-[11px] text-fg-muted">
                <span>模式：<b>{{ c.mode }}</b> · 模型：{{ c.model || '—' }}</span>
                <span>{{ fmtShortTime(c.createdAt) }}</span>
              </div>
              <p class="mt-1 truncate">{{ c.preview }}</p>
            </li>
          </ul>

          <div v-if="detail.audits.length" class="space-y-1.5 pt-2">
            <p class="font-medium text-fg-secondary">最近修改记录（支持一键恢复修改前快照）</p>
            <div v-for="a in detail.audits" :key="a.id"
                 class="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-line-subtle px-3 py-2">
              <div class="min-w-0 flex-1">
                <p class="truncate font-medium text-fg-primary">#{{ a.id }} · {{ a.summary }}</p>
                <p class="text-[11px] text-fg-muted">{{ a.adminUsername || 'admin' }} · {{ fmtShortTime(a.createdAt) }}</p>
              </div>
              <button v-if="a.beforeJson && !isGolden" type="button" :disabled="saving || confirming"
                      class="min-h-9 shrink-0 rounded-lg border border-line-strong px-2.5 text-xs text-brand hover:bg-brand-soft disabled:opacity-50"
                      @click="rollbackToAudit(a.id)">
                回滚到此修改前
              </button>
            </div>
          </div>
        </div>
      </details>
    </div>

    <template v-if="q && !isGolden" #footer>
      <div class="flex items-center justify-end gap-2">
        <button type="button" class="min-h-11 rounded-lg border border-line-strong px-4 text-sm text-fg-secondary hover:bg-surface-muted"
                @click="emit('update:modelValue', false)">
          取消
        </button>
        <button type="button" :disabled="saving || confirming"
                class="min-h-11 rounded-lg bg-brand px-5 text-sm font-medium text-white hover:bg-brand-hover disabled:opacity-50"
                @click="saveChanges">
          {{ saving ? '保存中…' : '保存修改并刷新缓存' }}
        </button>
      </div>
    </template>
  </UiModal>

  <UiImageLightbox v-model="lightboxOpen" :images="lightboxImages" :start-index="lightboxStart" />
</template>
