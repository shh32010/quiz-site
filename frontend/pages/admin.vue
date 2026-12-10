<script setup lang="ts">
// 管理后台主工作台：顶部待办概览 + 快捷题号直达 + 6 大模块化 Tab 工作区 + 共用题目快修弹窗
import { normalizeAdminTab } from '~/utils/admin'
import type { AdminStatsSummary, AdminTabKey } from '~/types/admin'

definePageMeta({ middleware: 'admin' })
useHead({ title: '管理后台 · 专转本刷题' })

const api = useApi()
const route = useRoute()
const router = useRouter()
const toast = useToast()

const adminVerified = useState<boolean>('admin_verified', () => false)
const authorized = ref(adminVerified.value)
const checkingAuth = ref(!adminVerified.value)
const error = ref('')
const stats = ref<AdminStatsSummary | null>(null)

const activeTab = ref<AdminTabKey>(normalizeAdminTab(route.query.tab))
const quickQuestionInput = ref('')
const editorOpen = ref(false)
const editingQuestionId = ref<number | null>(null)
const activeTabRef = ref<{ reload?: () => void } | null>(null)

watch(() => route.query.tab, (val) => {
  activeTab.value = normalizeAdminTab(val)
})

function switchTab(next: string | number) {
  const normalized = normalizeAdminTab(String(next))
  activeTab.value = normalized
  router.replace({ query: { ...route.query, tab: normalized === 'overview' ? undefined : normalized } })
}

const tabItems = computed(() => [
  { value: 'overview', label: '概览与趋势' },
  { value: 'feedback', label: '反馈与巡检', count: stats.value?.feedbackPending ?? undefined },
  { value: 'questions', label: '题库与缓存' },
  { value: 'users', label: '用户与工单', count: stats.value?.resetPending ?? undefined },
  { value: 'announcement', label: '站内公告' },
  { value: 'audit', label: '操作审计' },
])

function openQuestionEditor(questionId: number) {
  editingQuestionId.value = questionId
  editorOpen.value = true
}

function onQuickJumpQuestion() {
  const raw = quickQuestionInput.value.trim().replace(/^#/, '')
  if (!/^[1-9]\d{0,8}$/.test(raw)) {
    toast.show('请输入有效的正整数题号（如 354502）', 'warn')
    return
  }
  openQuestionEditor(Number(raw))
}

async function loadStats() {
  try {
    stats.value = await api.get<AdminStatsSummary>('/api/admin/stats')
  } catch (e: unknown) {
    error.value = e instanceof Error ? e.message : '加载概览指标失败'
  }
}

function onQuestionSaved() {
  loadStats()
  activeTabRef.value?.reload?.()
}

async function initConsole() {
  error.value = ''
  try {
    if (!authorized.value) {
      if (adminVerified.value) {
        authorized.value = true
        checkingAuth.value = false
      } else {
        const me = await api.get<{ role?: string }>('/api/auth/me')
        if (me?.role !== 'admin') {
          checkingAuth.value = false
          error.value = '无管理员访问权限'
          await navigateTo('/', { replace: true })
          return
        }
        adminVerified.value = true
        authorized.value = true
        checkingAuth.value = false
      }
    }
    await loadStats()
  } catch (e: unknown) {
    checkingAuth.value = false
    error.value = e instanceof Error ? e.message : '权限验证失败'
  }
}

onMounted(initConsole)
</script>

<template>
  <section v-if="authorized" class="space-y-4">
    <!-- 顶部栏：标题 + 待办速览 + 快捷题号直达 -->
    <div class="flex flex-wrap items-center justify-between gap-3 rounded-2xl border border-line-subtle bg-surface-card p-4">
      <div>
        <div class="flex flex-wrap items-center gap-2">
          <h1 class="text-xl font-bold text-fg-primary sm:text-2xl">管理后台工作台</h1>
          <UiBadge v-if="(stats?.feedbackPending ?? 0) > 0" tone="amber">
            待处理报错 {{ stats!.feedbackPending }}
          </UiBadge>
          <UiBadge v-if="(stats?.resetPending ?? 0) > 0" tone="red">
            找回申请 {{ stats!.resetPending }}
          </UiBadge>
        </div>
        <p class="mt-0.5 text-xs text-fg-muted">
          数据大盘 · 报错与高错巡检 · 非金标题受控快修 · 用户角色与工单 · 公告热更新 · 全量审计回滚
        </p>
      </div>

      <form class="flex flex-wrap items-center gap-2 text-xs" @submit.prevent="onQuickJumpQuestion">
        <input v-model="quickQuestionInput" placeholder="输入题号直达查题/快修…"
               class="min-h-10 w-44 rounded-lg border border-line-strong bg-surface-card px-3 text-fg-primary outline-none focus:border-brand sm:w-52" />
        <button type="submit" class="min-h-10 rounded-lg bg-brand px-3.5 font-medium text-white hover:bg-brand-hover">
          直达题目
        </button>
        <button type="button"
                class="min-h-10 rounded-lg border border-line-strong bg-surface-card px-3 text-fg-secondary hover:border-brand hover:text-brand"
                @click="loadStats">
          刷新指标
        </button>
      </form>
    </div>

    <p v-if="error" class="rounded-lg border border-danger-border bg-danger-bg px-3 py-2 text-sm text-danger-fg">{{ error }}</p>

    <!-- 六大模块 Tab 导航 -->
    <UiTabs :model-value="activeTab" :items="tabItems" @update:model-value="switchTab" />

    <!-- 当前激活工作区 -->
    <AdminOverviewTab v-if="activeTab === 'overview'" :stats="stats" @switch-tab="switchTab" />
    <AdminFeedbackTab v-else-if="activeTab === 'feedback'" ref="activeTabRef" @open-question="openQuestionEditor" @changed="loadStats" />
    <AdminQuestionsTab v-else-if="activeTab === 'questions'" ref="activeTabRef" @open-question="openQuestionEditor" @changed="loadStats" />
    <AdminUsersTab v-else-if="activeTab === 'users'" ref="activeTabRef" @changed="loadStats" />
    <AdminAnnouncementTab v-else-if="activeTab === 'announcement'" @changed="loadStats" />
    <AdminAuditTab v-else-if="activeTab === 'audit'" ref="activeTabRef" @open-question="openQuestionEditor" @changed="loadStats" />

    <!-- 全局共用题目详情检视与快修弹窗 -->
    <AdminQuestionEditorModal v-model="editorOpen" :question-id="editingQuestionId" @saved="onQuestionSaved" />
  </section>

  <p v-else class="py-12 text-center text-sm text-fg-secondary">
    {{ checkingAuth ? '正在验证管理员权限…' : (error || '无管理员访问权限') }}
  </p>
</template>
