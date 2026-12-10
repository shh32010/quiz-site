<script setup lang="ts">
// Tab 1：核心中文指标大盘、访问与学习趋势、来源分布与 CSV 报表导出
import { buildCsvWithBom, downloadCsvFile } from '~/utils/admin'
import type { AdminStatsSummary, AdminTabKey, AdminVisitsResponse } from '~/types/admin'

const props = defineProps<{
  stats: AdminStatsSummary | null
}>()
const emit = defineEmits<{
  'switch-tab': [tab: AdminTabKey]
}>()

const api = useApi()
const toast = useToast()
const visitDays = ref(7)
const visits = ref<AdminVisitsResponse | null>(null)
const visitLoading = ref(false)
const visitError = ref('')
let visitSeq = 0

function shouldShowDayLabel(idx: number, totalLen: number): boolean {
  if (totalLen <= 14 || idx === 0 || idx === totalLen - 1) return true
  const step = totalLen <= 35 ? 3 : 7
  return idx % step === 0
}

const maxDailyPv = computed(() =>
  Math.max(1, ...(visits.value?.daily ?? []).map(d => Number(d.pv) || 0)))

const maxDailyAnswers = computed(() =>
  Math.max(1, ...(visits.value?.learningDaily ?? []).map(d => Number(d.answers) || 0)))

const metricCards = computed(() => {
  const s = props.stats
  if (!s) return []
  return [
    { label: '注册用户总数', value: s.users, sub: `免限 ${s.usersUnlimited ?? 0} · 停用 ${s.usersDisabled ?? 0}`, tab: 'users' as AdminTabKey },
    { label: '今日活跃登录', value: s.usersActiveToday ?? 0, sub: 'Asia/Shanghai 自然日', tab: 'users' as AdminTabKey },
    { label: '今日作答题数', value: s.answersToday ?? 0, sub: `累计作答 ${s.answers.toLocaleString()}`, tab: 'overview' as AdminTabKey },
    { label: '练习会话总数', value: s.sessions, sub: `待复习错题 ${s.wrongPending.toLocaleString()}`, tab: 'overview' as AdminTabKey },
    { label: '可练习题池', value: s.activeQuestions ?? 0, sub: `隔离池 ${s.quarantinedQuestions ?? 0} 题`, tab: 'questions' as AdminTabKey },
    { label: '今日 AI 调用', value: s.aiCallsToday ?? 0, sub: `AI 缓存池 ${(s.aiCacheEntries ?? 0).toLocaleString()} 条`, tab: 'questions' as AdminTabKey },
    { label: '待处理考生报错', value: s.feedbackPending, sub: '点击前往反馈工作台', tab: 'feedback' as AdminTabKey, alert: s.feedbackPending > 0 },
    { label: '待处理找回密码', value: s.resetPending ?? 0, sub: '点击前往工单中心', tab: 'users' as AdminTabKey, alert: (s.resetPending ?? 0) > 0 },
  ]
})

async function loadVisits() {
  const seq = ++visitSeq
  visitLoading.value = true
  visitError.value = ''
  try {
    const res = await api.get<AdminVisitsResponse>(`/api/admin/visits?days=${visitDays.value}`)
    if (seq !== visitSeq) return
    visits.value = res
  } catch (e: unknown) {
    if (seq !== visitSeq) return
    visitError.value = e instanceof Error ? e.message : '加载趋势失败'
  } finally {
    if (seq === visitSeq) visitLoading.value = false
  }
}

function exportTrendsCsv() {
  if (!visits.value) return
  const learnMap = new Map(
    (visits.value.learningDaily ?? []).map(item => [item.date || item.day, item]),
  )
  const rows = visits.value.daily.map((d) => {
    const key = d.date || d.day
    const l = learnMap.get(key)
    return [
      key,
      d.pv,
      d.uv,
      l?.registrations ?? 0,
      l?.answers ?? 0,
      l?.aiCalls ?? 0,
    ]
  })
  const csv = buildCsvWithBom(
    ['日期', '页面浏览量(PV)', '独立访客(UV)', '新增注册用户', '有效作答题次', 'AI答疑调用次数'],
    rows,
  )
  downloadCsvFile(`quiz-site-trends-${visitDays.value}d.csv`, csv)
  toast.show(`已导出近 ${visitDays.value} 天运营趋势 CSV`, 'success')
}

onMounted(loadVisits)
</script>

<template>
  <div class="space-y-5">
    <!-- 核心中文指标卡 -->
    <div v-if="metricCards.length" class="grid grid-cols-2 gap-3 sm:grid-cols-4">
      <button v-for="c in metricCards" :key="c.label" type="button"
              class="rounded-xl border p-4 text-left transition hover:border-brand hover:shadow-sm"
              :class="c.alert ? 'border-warn-border bg-warn-bg/40' : 'border-line-subtle bg-surface-card'"
              @click="emit('switch-tab', c.tab)">
        <p class="text-xs text-fg-secondary">{{ c.label }}</p>
        <p class="mt-1 text-2xl font-bold tabular-nums"
           :class="c.alert ? 'text-warn-fg' : 'text-fg-primary'">
          {{ Number(c.value).toLocaleString() }}
        </p>
        <p class="mt-1 truncate text-[11px] text-fg-muted">{{ c.sub }}</p>
      </button>
    </div>

    <!-- 访问与学习活跃趋势 -->
    <div class="rounded-xl border border-line-subtle bg-surface-card p-4">
      <div class="flex flex-wrap items-center justify-between gap-2">
        <div>
          <h2 class="text-sm font-semibold text-fg-primary">访问流量与刷题活跃趋势</h2>
          <p class="mt-0.5 text-xs text-fg-muted">第一方匿名 PV/UV（不记录访客 IP 与原始 UA）与每日注册/作答/AI 用量对齐</p>
        </div>
        <div class="flex flex-wrap items-center gap-2">
          <select v-model.number="visitDays"
                  class="min-h-10 rounded-lg border border-line-strong bg-surface-card px-2.5 text-xs text-fg-primary outline-none focus:border-brand"
                  @change="loadVisits">
            <option :value="7">近 7 天</option>
            <option :value="30">近 30 天</option>
            <option :value="90">近 90 天</option>
          </select>
          <button type="button" :disabled="!visits"
                  class="min-h-10 rounded-lg border border-line-strong bg-surface-card px-3 text-xs font-medium text-fg-primary hover:border-brand hover:text-brand disabled:opacity-50"
                  @click="exportTrendsCsv">
            导出 CSV 报表
          </button>
        </div>
      </div>

      <p v-if="visitError" class="mt-2 text-sm text-danger-fg">{{ visitError }}</p>
      <p v-else-if="visitLoading && !visits" class="py-6 text-center text-xs text-fg-muted">正在加载趋势统计…</p>

      <template v-if="visits">
        <div class="mt-3 grid grid-cols-3 gap-3">
          <div class="rounded-lg border border-line-subtle p-3">
            <p class="text-xs text-fg-secondary">期间总 PV</p>
            <p class="mt-1 text-xl font-bold tabular-nums text-fg-primary">{{ Number(visits.summary.pv).toLocaleString() }}</p>
          </div>
          <div class="rounded-lg border border-line-subtle p-3">
            <p class="text-xs text-fg-secondary">独立访客 UV</p>
            <p class="mt-1 text-xl font-bold tabular-nums text-fg-primary">{{ Number(visits.summary.uv).toLocaleString() }}</p>
          </div>
          <div class="rounded-lg border border-line-subtle p-3">
            <p class="text-xs text-fg-secondary">移动端 PV</p>
            <p class="mt-1 text-xl font-bold tabular-nums text-fg-primary">{{ Number(visits.summary.mobilePv).toLocaleString() }}</p>
          </div>
        </div>

        <div class="mt-4 grid gap-4 lg:grid-cols-2">
          <!-- 每日 PV 柱状图 -->
          <div class="rounded-xl border border-line-subtle p-3">
            <p class="text-xs font-medium text-fg-secondary">每日访问 PV / UV</p>
            <div class="mt-2 overflow-x-auto">
              <div class="flex h-32 min-w-[460px] items-end gap-1">
                <div v-for="(d, idx) in visits.daily" :key="d.day" class="flex h-full min-w-0 flex-1 flex-col items-center gap-1">
                  <div class="flex w-full flex-1 items-end">
                    <div class="w-full rounded-t bg-brand/75 transition-all"
                         :style="{ height: `${Number(d.pv) ? Math.max(3, Math.round(Number(d.pv) / maxDailyPv * 100)) : 0}%` }"
                         :title="`${d.date || d.day}：PV ${d.pv} / UV ${d.uv}`" />
                  </div>
                  <span class="h-3.5 whitespace-nowrap text-[10px] tabular-nums text-fg-muted">
                    {{ shouldShowDayLabel(idx, visits.daily.length) ? d.day : '' }}
                  </span>
                </div>
              </div>
            </div>
          </div>

          <!-- 每日作答与 AI 活跃柱状图 -->
          <div class="rounded-xl border border-line-subtle p-3">
            <p class="text-xs font-medium text-fg-secondary">每日有效作答 / 新增注册 / AI 调用</p>
            <div class="mt-2 overflow-x-auto">
              <div class="flex h-32 min-w-[460px] items-end gap-1">
                <div v-for="(l, idx) in visits.learningDaily ?? []" :key="l.day" class="flex h-full min-w-0 flex-1 flex-col items-center gap-1">
                  <div class="flex w-full flex-1 items-end">
                    <div class="w-full rounded-t bg-emerald-500/75 transition-all"
                         :style="{ height: `${Number(l.answers) ? Math.max(3, Math.round(Number(l.answers) / maxDailyAnswers * 100)) : 0}%` }"
                         :title="`${l.date || l.day}：作答 ${l.answers} 题 · 注册 ${l.registrations} 人 · AI ${l.aiCalls} 次`" />
                  </div>
                  <span class="h-3.5 whitespace-nowrap text-[10px] tabular-nums text-fg-muted">
                    {{ shouldShowDayLabel(idx, (visits.learningDaily ?? []).length) ? l.day : '' }}
                  </span>
                </div>
              </div>
            </div>
          </div>
        </div>

        <div class="mt-4 grid gap-4 lg:grid-cols-2">
          <!-- 热门受访页面 -->
          <div class="rounded-xl border border-line-subtle p-3">
            <p class="text-xs font-medium text-fg-secondary">热门页面 Top 20</p>
            <ul class="mt-2 max-h-60 space-y-1.5 overflow-y-auto pr-1 text-xs">
              <li v-for="p in visits.top" :key="p.path" class="flex items-center justify-between gap-2">
                <span class="truncate font-mono text-fg-secondary">{{ p.path }}</span>
                <span class="shrink-0 tabular-nums text-fg-muted">{{ p.pv }} PV · {{ p.uv }} UV</span>
              </li>
              <li v-if="!visits.top.length" class="py-4 text-center text-fg-muted">暂无访问数据。</li>
            </ul>
          </div>

          <!-- 来源域名分布 -->
          <div class="rounded-xl border border-line-subtle p-3">
            <p class="text-xs font-medium text-fg-secondary">来源域名分布 Top 15</p>
            <ul class="mt-2 max-h-60 space-y-1.5 overflow-y-auto pr-1 text-xs">
              <li v-for="r in visits.referrers ?? []" :key="r.referrer" class="flex items-center justify-between gap-2">
                <span class="truncate font-mono text-fg-secondary">{{ r.referrer }}</span>
                <span class="shrink-0 tabular-nums text-fg-muted">{{ r.pv }} PV · {{ r.uv }} UV</span>
              </li>
              <li v-if="!(visits.referrers?.length)" class="py-4 text-center text-fg-muted">暂无来源记录。</li>
            </ul>
          </div>
        </div>
      </template>
    </div>
  </div>
</template>
