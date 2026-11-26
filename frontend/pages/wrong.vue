<script setup lang="ts">
// 错题本（服务端筛选与分页，支持超过 300 题浏览与按条件全量打印）
import { TYPE_LABEL, TYPE_TABS } from '~/utils/constants'
import { renderMathText } from '~/utils/math'
import { parseQuestionOptions } from '~/utils/question'
import {
  WRONG_STATUS_TABS,
  buildWrongListQuery,
  buildWrongPracticeUrl,
  fmtReviewDue,
  resolveWrongTotalPages,
  type WrongStatusFilter,
} from '~/utils/wrong'
import type { WrongPrintRow } from '~/types/quiz'

definePageMeta({ middleware: 'auth' })

interface WrongRow {
  questionId: number
  questionType: number
  wrongCount: number
  resolved: boolean
  nextReviewAt?: string | null
  available?: boolean
  stem: string
  kps?: string
}

interface WrongResponse {
  total: number
  pending: number
  unavailable?: number
  filteredTotal?: number
  page?: number
  size?: number
  typeCounts?: Array<{ type: number; count: number }>
  statusCounts?: Record<string, number>
  rows: WrongRow[]
}

const api = useApi()
const toast = useToast()
const data = ref<WrongResponse | null>(null)
const loading = ref(true)
const error = ref('')
const selectedType = ref(0)
const statusFilter = ref<WrongStatusFilter>('all')
const page = ref(1)
const size = 50
let loadSeq = 0

async function load(targetPage = page.value) {
  const seq = ++loadSeq
  loading.value = true
  error.value = ''
  try {
    const res = await api.get<WrongResponse>(
      buildWrongListQuery(statusFilter.value, selectedType.value, targetPage, size),
    )
    if (seq !== loadSeq) return
    const count = Number(res.filteredTotal ?? res.rows?.length ?? 0)
    const maxPage = resolveWrongTotalPages(count, size)
    if (targetPage > maxPage && count > 0) {
      await load(maxPage)
      return
    }
    data.value = res
    page.value = res.page ?? targetPage
  } catch (e: any) {
    if (seq !== loadSeq) return
    error.value = e.message ?? '加载失败'
  } finally {
    if (seq === loadSeq) {
      loading.value = false
    }
  }
}

onMounted(() => load(1))

function onChangeType(nextType: number | string) {
  const normalized = Number(nextType) || 0
  if (selectedType.value === normalized) return
  selectedType.value = normalized
  page.value = 1
  load(1)
}

function onChangeStatus(nextStatus: WrongStatusFilter | string | number) {
  const normalized = String(nextStatus) as WrongStatusFilter
  if (statusFilter.value === normalized) return
  statusFilter.value = normalized
  page.value = 1
  load(1)
}

const typeCountsMap = computed<Record<number, number>>(() => {
  const m: Record<number, number> = {}
  for (const item of data.value?.typeCounts ?? []) {
    m[Number(item.type)] = Number(item.count)
  }
  return m
})

const typeTabs = computed(() => TYPE_TABS.map(t => ({
  ...t,
  count: t.value === 0 ? (data.value?.total ?? 0) : (typeCountsMap.value[t.value] ?? 0),
})))

const statusTabs = computed(() => {
  const sc = data.value?.statusCounts ?? {}
  return WRONG_STATUS_TABS.map(tab => ({
    ...tab,
    count: Number(sc[tab.value] ?? 0),
  }))
})

const currentRows = computed(() => data.value?.rows ?? [])
const filteredTotal = computed(() => data.value?.filteredTotal ?? currentRows.value.length)
const totalPages = computed(() => resolveWrongTotalPages(filteredTotal.value, size))
const canPracticeFiltered = computed(() =>
  Boolean(data.value && (data.value.total - (data.value.unavailable ?? 0)) > 0 && filteredTotal.value > 0),
)

const printing = ref(false)
const printRows = ref<WrongPrintRow[]>([])

/** 按当前筛选条件从服务端加载可打印错题并调起浏览器打印（使用 Toast 提示，不覆盖主列表状态） */
async function printPage() {
  if (typeof window === 'undefined') return
  printing.value = true
  try {
    const params = new URLSearchParams()
    if (statusFilter.value !== 'all') params.set('status', statusFilter.value)
    if (selectedType.value > 0) params.set('type', String(selectedType.value))
    const qs = params.toString()
    const r = await api.get<{ rows: WrongPrintRow[] }>(`/api/wrong/print${qs ? `?${qs}` : ''}`)
    printRows.value = r.rows ?? []
  } catch (e: unknown) {
    toast.show(e instanceof Error ? e.message : '打印数据加载失败', 'error')
    return
  } finally {
    printing.value = false
  }
  await nextTick()
  if (!printRows.value.length) {
    toast.show('当前筛选条件下暂无可打印错题', 'warn')
    return
  }
  window.print()
}
</script>

<template>
  <section class="space-y-4">
    <UiPageHeader title="错题本" subtitle="按间隔复习；已下架题不可进入" class="print:hidden">
      <template #actions>
        <NuxtLink v-if="canPracticeFiltered"
                  :to="buildWrongPracticeUrl(selectedType, statusFilter)"
                  class="print:hidden inline-flex min-h-11 items-center rounded-lg bg-brand px-4 text-sm font-medium text-white hover:bg-brand-hover">
          {{ selectedType || statusFilter !== 'all' ? '复习当前筛选错题' : '复习全部错题' }}
        </NuxtLink>
        <NuxtLink v-if="canPracticeFiltered"
                  :to="buildWrongPracticeUrl(selectedType, statusFilter, 20)"
                  class="print:hidden inline-flex min-h-11 items-center rounded-lg border border-line-strong bg-surface-card px-4 text-sm font-medium text-fg-secondary outline-none hover:border-brand hover:text-brand focus:border-brand">
          抽测 20 题
        </NuxtLink>
        <UiButton v-if="canPracticeFiltered" class="print:hidden" variant="secondary" size="md"
                  :loading="printing" @click="printPage">
          {{ printing ? '准备中…' : '打印错题' }}
        </UiButton>
      </template>
    </UiPageHeader>

    <div v-if="data" class="space-y-4 print:hidden">
      <UiCard padded="sm">
        <div class="flex flex-wrap items-center gap-3">
          <div>
            <p class="text-2xl font-bold tabular-nums text-fg-primary">{{ data.pending }}</p>
            <p class="text-xs text-fg-muted">待复习</p>
          </div>
          <div class="h-8 w-px bg-line-subtle" />
          <div>
            <p class="text-2xl font-bold tabular-nums text-fg-primary">{{ data.total }}</p>
            <p class="text-xs text-fg-muted">全部错题</p>
          </div>
          <UiBadge v-if="data.unavailable" tone="slate" class="ml-auto">
            {{ data.unavailable }} 题已下架
          </UiBadge>
        </div>
      </UiCard>

      <div class="space-y-2">
        <UiTabs :model-value="selectedType" :items="typeTabs" @update:model-value="onChangeType" />
        <UiTabs :model-value="statusFilter" :items="statusTabs" @update:model-value="onChangeStatus" />
      </div>
    </div>

    <UiState :loading="loading" :error="error" @retry="load(page)">
      <template v-if="data">
        <p v-if="!currentRows.length" class="rounded-xl border border-line-subtle bg-surface-card px-5 py-8 text-center text-sm text-fg-muted print:hidden">
          {{ selectedType || statusFilter !== 'all' ? '当前筛选条件下暂无错题。' : '还没有错题。' }}
        </p>

        <ul v-else class="divide-y divide-line-subtle overflow-hidden rounded-xl border border-line-subtle bg-surface-card print:hidden">
          <li v-for="q in currentRows" :key="q.questionId">
            <NuxtLink :to="q.available === false ? '/wrong' : `/practice?mode=single&target=${q.questionId}&from=/wrong`"
                      :title="q.available === false ? '题目已下架，暂不可复习' : '点击复习这道错题'"
                      class="flex min-h-14 items-start gap-3 px-4 py-3 hover:bg-surface-muted"
                      :class="q.available === false ? 'pointer-events-none opacity-60' : ''">
              <UiBadge class="mt-0.5 shrink-0">{{ TYPE_LABEL[q.questionType] ?? q.questionType }}</UiBadge>
              <div class="min-w-0 flex-1">
                <span class="text-sm leading-6 text-fg-primary" v-html="renderMathText(q.stem)"></span>
                <p class="mt-1 flex flex-wrap items-center gap-2 text-xs text-fg-muted">
                  <UiBadge tone="red">错 {{ q.wrongCount }} 次</UiBadge>
                  <span>· {{ fmtReviewDue(q.nextReviewAt, q.resolved) }}</span>
                  <span v-if="q.kps">· {{ q.kps }}</span>
                </p>
              </div>
              <UiBadge v-if="q.available === false" tone="slate" class="shrink-0">已下架</UiBadge>
              <template v-else>
                <UiBadge :tone="q.resolved ? 'green' : 'amber'" class="shrink-0">
                  {{ q.resolved ? '已掌握' : '待复习' }}
                </UiBadge>
                <span class="shrink-0 text-xs font-medium text-brand">复习 →</span>
              </template>
            </NuxtLink>
          </li>
        </ul>

        <div v-if="totalPages > 1" class="flex items-center justify-center gap-2 pt-2 print:hidden">
          <UiButton v-if="page > 1" variant="secondary" size="md" @click="load(page - 1)">上一页</UiButton>
          <span class="text-sm tabular-nums text-fg-muted">{{ page }} / {{ totalPages }}</span>
          <UiButton v-if="page < totalPages" variant="secondary" size="md" @click="load(page + 1)">下一页</UiButton>
        </div>
      </template>
    </UiState>

    <!-- 打印视图：只在浏览器打印/导出 PDF 时显示 -->
    <div v-if="printRows.length" class="hidden print:block">
      <h1 class="text-lg font-bold">错题本</h1>
      <p class="mt-1 text-xs text-fg-secondary">共 {{ printRows.length }} 题</p>
      <ol class="mt-4 space-y-4">
        <li v-for="(row, i) in printRows" :key="row.questionId" class="break-inside-avoid">
          <p class="whitespace-pre-wrap text-sm font-medium">{{ i + 1 }}. <span v-html="renderMathText(row.stem)"></span></p>
          <p v-for="[k, v] in parseQuestionOptions(row.questionType, row.optionJson)" :key="k" class="ml-4 whitespace-pre-wrap text-sm">
            {{ k }}. <span v-html="renderMathText(v)"></span>
          </p>
          <p class="mt-1 text-sm"><b>正确答案：</b><span v-html="renderMathText(row.correct)"></span></p>
          <p v-if="row.analysis" class="mt-1 whitespace-pre-wrap text-sm text-fg-secondary">
            <b>解析：</b><span v-html="renderMathText(row.analysis)"></span>
          </p>
        </li>
      </ol>
    </div>
  </section>
</template>
