<script setup lang="ts">
// Tab 3：题库检索、受控快修入口与 Redis 业务缓存定向刷新面板
import { TYPE_LABEL } from '~/utils/constants'
import type {
  AdminCacheStatusResponse,
  AdminQuestionListResponse,
  AdminQuestionListRow,
} from '~/types/admin'

const emit = defineEmits<{
  'open-question': [questionId: number]
  'changed': []
}>()

const api = useApi()
const toast = useToast()

const q = ref('')
const reviewStatus = ref('all')
const qcGrade = ref('all')
const qType = ref(0)
const goldenOnly = ref(false)
const page = ref(1)
const size = 20
const rows = ref<AdminQuestionListRow[]>([])
const total = ref(0)
const loading = ref(false)
const error = ref('')

const cacheStatus = ref<AdminCacheStatusResponse | null>(null)
const evicting = ref('')
let searchSeq = 0

const totalPages = computed(() => Math.max(1, Math.ceil(total.value / size)))

async function searchQuestions(targetPage = page.value) {
  const seq = ++searchSeq
  loading.value = true
  error.value = ''
  try {
    const params = new URLSearchParams({
      reviewStatus: reviewStatus.value,
      qcGrade: qcGrade.value,
      goldenOnly: String(goldenOnly.value),
      page: String(targetPage),
      size: String(size),
    })
    if (q.value.trim()) params.set('q', q.value.trim())
    if (qType.value > 0) params.set('type', String(qType.value))
    const res = await api.get<AdminQuestionListResponse>(`/api/admin/questions?${params.toString()}`)
    if (seq !== searchSeq) return
    rows.value = res.rows ?? []
    total.value = res.total ?? 0
    page.value = res.page ?? targetPage
  } catch (e: unknown) {
    if (seq !== searchSeq) return
    error.value = e instanceof Error ? e.message : '题库检索失败'
  } finally {
    if (seq === searchSeq) loading.value = false
  }
}

async function loadCacheStatus() {
  try {
    cacheStatus.value = await api.get<AdminCacheStatusResponse>('/api/admin/cache/status')
  } catch { /* 忽略非阻塞错误 */ }
}

async function evictNamespace(namespace: string) {
  evicting.value = namespace
  try {
    const res = await api.post<{ cleared: string[] }>('/api/admin/cache/evict', { namespace })
    toast.show(`已定向刷新缓存：${res.cleared.join(', ')}`, 'success')
    await loadCacheStatus()
    emit('changed')
  } catch (e: unknown) {
    toast.show(e instanceof Error ? e.message : '刷新缓存失败', 'error')
  } finally {
    evicting.value = ''
  }
}

defineExpose({ reload: () => { searchQuestions(page.value); loadCacheStatus() } })
onMounted(() => {
  searchQuestions(1)
  loadCacheStatus()
})
</script>

<template>
  <div class="space-y-5">
    <!-- 题库多维检索与快修 -->
    <div class="space-y-3 rounded-xl border border-line-subtle bg-surface-card p-4">
      <div>
        <h2 class="text-sm font-semibold text-fg-primary">题库多维检索与受控快修</h2>
        <p class="mt-0.5 text-xs text-fg-muted">支持输入题号精确直达（如 354502）或按题干/解析关键词检索；金标题自动只读保护</p>
      </div>

      <form class="flex flex-wrap items-center gap-2 text-xs" @submit.prevent="searchQuestions(1)">
        <input v-model="q" placeholder="输入题号或题干/解析关键词…"
               class="min-h-10 min-w-0 flex-1 rounded-lg border border-line-strong bg-surface-card px-3 text-fg-primary outline-none focus:border-brand" />

        <select v-model="reviewStatus"
                class="min-h-10 rounded-lg border border-line-strong bg-surface-card px-2.5 text-fg-primary outline-none focus:border-brand"
                @change="searchQuestions(1)">
          <option value="all">全部状态</option>
          <option value="ok">正常可练 (ok)</option>
          <option value="quarantined">隔离池 (quarantined)</option>
        </select>

        <select v-model.number="qType"
                class="min-h-10 rounded-lg border border-line-strong bg-surface-card px-2.5 text-fg-primary outline-none focus:border-brand"
                @change="searchQuestions(1)">
          <option :value="0">全部题型</option>
          <option :value="1">单选题</option>
          <option :value="2">多选题</option>
          <option :value="3">判断题</option>
          <option :value="4">填空题</option>
          <option :value="5">综合应用题</option>
        </select>

        <select v-model="qcGrade"
                class="min-h-10 rounded-lg border border-line-strong bg-surface-card px-2.5 text-fg-primary outline-none focus:border-brand"
                @change="searchQuestions(1)">
          <option value="all">全部质检等级</option>
          <option value="error">error</option>
          <option value="warn">warn</option>
          <option value="good">good</option>
          <option value="ok">ok</option>
        </select>

        <label class="inline-flex min-h-10 items-center gap-1.5 rounded-lg border border-line-subtle px-2.5 text-fg-secondary">
          <input v-model="goldenOnly" type="checkbox" class="h-4 w-4 rounded" @change="searchQuestions(1)" />
          <span>仅看金标</span>
        </label>

        <button type="submit" class="min-h-10 rounded-lg bg-brand px-4 font-medium text-white hover:bg-brand-hover">
          检索（{{ total.toLocaleString() }}）
        </button>
      </form>

      <p v-if="error" class="text-sm text-danger-fg">{{ error }}</p>
      <p v-else-if="loading && !rows.length" class="py-8 text-center text-xs text-fg-muted">正在查询题库…</p>

      <ul class="divide-y divide-line-subtle rounded-xl border border-line-subtle">
        <li v-for="row in rows" :key="row.id"
            class="flex flex-wrap items-center justify-between gap-3 px-4 py-3 text-xs hover:bg-surface-muted/50">
          <div class="min-w-0 flex-1 space-y-1">
            <div class="flex flex-wrap items-center gap-1.5">
              <b class="font-mono text-fg-primary">#{{ row.id }}</b>
              <UiBadge tone="blue">{{ TYPE_LABEL[row.questionType] ?? row.questionType }}</UiBadge>
              <UiBadge :tone="row.reviewStatus === 'ok' ? 'green' : 'amber'">
                {{ row.reviewStatus === 'ok' ? '可练' : '隔离' }}
              </UiBadge>
              <UiBadge v-if="row.isGolden" tone="amber">🔒 金标</UiBadge>
              <UiBadge v-if="row.qcGrade === 'error'" tone="red">qc: error</UiBadge>
              <UiBadge v-if="row.hasImage" tone="slate">含图</UiBadge>
              <UiBadge v-if="row.openFeedbackCount > 0" tone="amber">待处理报错 {{ row.openFeedbackCount }}</UiBadge>
              <span v-if="row.chapterName" class="truncate text-fg-muted">· {{ row.chapterName }}</span>
            </div>
            <p class="truncate text-fg-secondary">{{ formatText(row.stemPreview) }}</p>
            <p class="truncate text-[11px] text-fg-muted">答案：{{ row.correct }} · 分值：{{ row.score }}</p>
          </div>
          <button type="button"
                  class="min-h-10 shrink-0 rounded-lg border border-brand/40 bg-brand-soft/50 px-3 font-medium text-brand hover:bg-brand-soft"
                  @click="emit('open-question', row.id)">
            {{ row.isGolden ? '查看详情' : '编辑 / 快修' }}
          </button>
        </li>
        <li v-if="!loading && !rows.length" class="px-5 py-8 text-center text-sm text-fg-muted">
          未找到匹配的题目。
        </li>
      </ul>

      <div v-if="totalPages > 1" class="flex items-center justify-center gap-2 pt-1 text-xs">
        <button v-if="page > 1" type="button" class="min-h-10 rounded-lg border border-line-strong px-3"
                @click="searchQuestions(page - 1)">上一页</button>
        <span class="tabular-nums text-fg-muted">{{ page }} / {{ totalPages }}</span>
        <button v-if="page < totalPages" type="button" class="min-h-10 rounded-lg border border-line-strong px-3"
                @click="searchQuestions(page + 1)">下一页</button>
      </div>
    </div>

    <!-- Redis 只读业务缓存定向管理 -->
    <div class="space-y-3 rounded-xl border border-line-subtle bg-surface-card p-4">
      <div class="flex flex-wrap items-center justify-between gap-2">
        <div>
          <h2 class="text-sm font-semibold text-fg-primary">业务缓存定向刷新（安全模式）</h2>
          <p class="mt-0.5 text-xs text-fg-muted">
            仅清空 Spring Cache 只读命名空间与公告内存快照，完整保留登录冷却（`quiz:auth:fail:*`）与每日配额计数
          </p>
        </div>
        <button type="button" :disabled="Boolean(evicting)"
                class="min-h-10 rounded-lg bg-brand px-4 text-xs font-medium text-white hover:bg-brand-hover disabled:opacity-50"
                @click="evictNamespace('all')">
          {{ evicting === 'all' ? '刷新中…' : '一键刷新全部只读缓存' }}
        </button>
      </div>

      <div v-if="cacheStatus" class="grid gap-2.5 sm:grid-cols-2 lg:grid-cols-3">
        <div v-for="ns in cacheStatus.namespaces" :key="ns.name"
             class="flex items-center justify-between gap-2 rounded-lg border border-line-subtle p-3 text-xs">
          <div class="min-w-0">
            <p class="font-mono font-semibold text-fg-primary">{{ ns.name }}</p>
            <p class="mt-0.5 truncate text-fg-muted">{{ ns.description }}</p>
          </div>
          <button type="button" :disabled="Boolean(evicting)"
                  class="min-h-9 shrink-0 rounded-lg border border-line-strong px-2.5 text-fg-secondary hover:border-brand hover:text-brand disabled:opacity-50"
                  @click="evictNamespace(ns.name)">
            刷新
          </button>
        </div>
      </div>

      <div v-if="cacheStatus?.aiByMode?.length" class="flex flex-wrap items-center gap-2 border-t border-line-subtle pt-3 text-xs">
        <span class="text-fg-secondary">持久化 AI 缓存分布（PostgreSQL `ai_explain_cache`）：</span>
        <span v-for="m in cacheStatus.aiByMode" :key="m.mode"
              class="rounded-full bg-surface-muted px-2.5 py-0.5 font-mono text-fg-primary">
          {{ m.mode }}: {{ Number(m.count).toLocaleString() }}
        </span>
      </div>
    </div>
  </div>
</template>
