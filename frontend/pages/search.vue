<script setup lang="ts">
// 题库搜索（题干关键词 + 路由联动 + 输入草稿解耦 + 越界页码自动回退 + 公式渲染）
import { TYPE_LABEL } from '~/utils/constants'
import { renderMathText } from '~/utils/math'
import { buildQuestionSearchApiUrl, parseQuestionSearchQuery } from '~/utils/question'
import { resolveWrongTotalPages } from '~/utils/wrong'

const route = useRoute()
const router = useRouter()
const api = useApi()
const pageSize = 20

const initial = parseQuestionSearchQuery(route.query as Record<string, unknown>)
// inputQ 绑定搜索框草稿，committedQ 表示当前已提交生效的查询词（避免改输入框未点搜索直接点翻页串词）
const inputQ = ref(initial.q)
const committedQ = ref(initial.q)
const kp = ref(initial.kp)
const kpTitle = ref('')
const page = ref(initial.page)
const data = ref<any>(null)
const loading = ref(false)
const error = ref('')
let searchSeq = 0
let kpSeq = 0

async function loadKpTitle(kpId: number) {
  const seq = ++kpSeq
  if (!kpId) {
    kpTitle.value = ''
    return
  }
  try {
    const k = await api.get<any>(`/api/knowledge/${kpId}`)
    if (seq === kpSeq) kpTitle.value = k?.title ?? ''
  } catch {
    if (seq === kpSeq) kpTitle.value = ''
  }
}

async function run() {
  const seq = ++searchSeq
  error.value = ''
  const url = buildQuestionSearchApiUrl({ q: committedQ.value, kp: kp.value, page: page.value }, pageSize)
  if (!url) {
    loading.value = false
    data.value = { total: 0, rows: [] }
    return
  }
  loading.value = true
  try {
    const res = await api.get<any>(url)
    if (seq !== searchSeq) return
    const totalCount = Number(res?.total ?? 0)
    const maxPage = resolveWrongTotalPages(totalCount, pageSize)
    // URL 传入越界页码（如 total=15 但 page=2）时自动替换回有效末页
    if (page.value > maxPage && totalCount > 0) {
      const fixedQuery: Record<string, string> = {}
      if (committedQ.value) fixedQuery.q = committedQ.value
      if (kp.value > 0) fixedQuery.kp = String(kp.value)
      if (maxPage > 1) fixedQuery.page = String(maxPage)
      router.replace({ path: '/search', query: fixedQuery })
      return
    }
    data.value = res
  } catch (e: any) {
    if (seq === searchSeq) {
      error.value = e?.message ?? '搜索失败，请稍后重试'
    }
  } finally {
    if (seq === searchSeq) {
      loading.value = false
    }
  }
}

function pushSearchRoute(nextQ: string, nextKp: number, nextPage: number) {
  const trimmed = nextQ.trim()
  const nextQuery: Record<string, string> = {}
  if (trimmed) nextQuery.q = trimmed
  if (nextKp > 0) nextQuery.kp = String(nextKp)
  if (nextPage > 1) nextQuery.page = String(nextPage)

  const cur = parseQuestionSearchQuery(route.query as Record<string, unknown>)
  const same = cur.q === trimmed && cur.kp === nextKp && cur.page === nextPage
  inputQ.value = trimmed
  committedQ.value = trimmed
  kp.value = nextKp
  page.value = nextPage
  if (same) {
    run()
  } else {
    router.push({ path: '/search', query: nextQuery })
  }
}

function submit() {
  pushSearchRoute(inputQ.value, kp.value, 1)
}

function go(p: number) {
  pushSearchRoute(committedQ.value, kp.value, p)
}

function clearKp() {
  kpTitle.value = ''
  pushSearchRoute(inputQ.value, 0, 1)
}

// 响应顶栏二次搜索、外部知识点跳转与浏览器前进/后退
watch(
  () => [route.query.q, route.query.kp, route.query.page],
  () => {
    const parsed = parseQuestionSearchQuery(route.query as Record<string, unknown>)
    const kpChanged = parsed.kp !== kp.value
    inputQ.value = parsed.q
    committedQ.value = parsed.q
    kp.value = parsed.kp
    page.value = parsed.page
    if (kpChanged) {
      loadKpTitle(parsed.kp)
    }
    run()
  },
)

onMounted(() => {
  if (kp.value) {
    loadKpTitle(kp.value)
  }
  run()
})

const totalPages = computed(() => resolveWrongTotalPages(data.value?.total ?? 0, pageSize))
</script>

<template>
  <section class="space-y-4">
    <UiPageHeader title="题库搜索" subtitle="按题干关键词或知识点定位题目，直接开练" />

    <form class="flex gap-2" @submit.prevent="submit">
      <input v-model="inputQ" type="search"
             :placeholder="kp ? '可留空，直接搜该知识点的题' : '输入题干关键词（至少 2 个字）'"
             class="min-h-11 flex-1 rounded-lg border border-line-strong bg-surface-card px-3 text-sm text-fg-primary outline-none focus:border-brand" />
      <button type="submit" :disabled="loading"
              class="min-h-11 rounded-lg bg-brand px-5 text-sm font-medium text-white hover:bg-brand-hover disabled:opacity-60">
        {{ loading ? '搜索中…' : '搜索' }}
      </button>
    </form>

    <div v-if="kp" class="flex items-center gap-2 text-sm">
      <span class="rounded bg-brand-soft px-2 py-1 text-xs text-brand">知识点：{{ kpTitle || ('#' + kp) }}</span>
      <button type="button" class="min-h-9 px-2 text-xs text-fg-muted hover:text-danger-fg" @click="clearKp">清除</button>
    </div>

    <div v-if="error" class="flex items-center justify-between gap-3 rounded-lg border border-danger-border bg-danger-bg px-4 py-2.5 text-sm text-danger-fg">
      <span>{{ error }}</span>
      <button type="button" class="shrink-0 font-medium underline" @click="run">重试</button>
    </div>

    <p v-else-if="loading && !data" class="py-6 text-center text-sm text-fg-muted">搜索中…</p>

    <template v-if="data">
      <p class="text-sm text-fg-secondary">找到 {{ data.total }} 题</p>

      <ul class="divide-y divide-line-subtle rounded-xl border border-line-subtle bg-surface-card">
        <li v-for="r in data?.rows ?? []" :key="r.id" class="flex items-start gap-3 px-5 py-3">
          <span class="mt-0.5 shrink-0 rounded bg-surface-muted px-1.5 py-0.5 text-xs text-fg-secondary">
            {{ TYPE_LABEL[r.questionType] ?? r.questionType }}
          </span>
          <span class="min-w-0 flex-1 text-sm leading-6 text-fg-primary" v-html="renderMathText(r.stem)"></span>
          <NuxtLink :to="`/practice?mode=single&target=${r.id}&from=${encodeURIComponent(route.fullPath)}`"
                    class="inline-flex min-h-9 shrink-0 items-center text-xs font-medium text-brand hover:underline">练这题 →</NuxtLink>
        </li>
        <li v-if="!data.rows?.length" class="px-5 py-6 text-sm text-fg-muted">
          {{ !kp && committedQ.length < 2 ? '请输入至少 2 个字' : (kp ? '该知识点下没有匹配题目' : '没有匹配的题目') }}
        </li>
      </ul>

      <div v-if="totalPages > 1" class="flex items-center justify-center gap-2 text-sm">
        <button v-if="page > 1" type="button"
                class="min-h-11 rounded-lg border border-line-strong bg-surface-card px-3 py-1 text-fg-secondary hover:border-brand"
                @click="go(page - 1)">上一页</button>
        <span class="tabular-nums text-fg-secondary">{{ page }} / {{ totalPages }}</span>
        <button v-if="page < totalPages" type="button"
                class="min-h-11 rounded-lg border border-line-strong bg-surface-card px-3 py-1 text-fg-secondary hover:border-brand"
                @click="go(page + 1)">下一页</button>
      </div>
    </template>
  </section>
</template>
