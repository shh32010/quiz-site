<script setup lang="ts">
// Tab 6：后台只追加操作审计日志检索、前后快照对比与题目修改一键回滚
import { AUDIT_ACTION_LABEL } from '~/utils/admin'
import type { AdminAuditListResponse, AdminAuditLogRow } from '~/types/admin'

const emit = defineEmits<{
  'open-question': [questionId: number]
  'changed': []
}>()

const api = useApi()
const ask = useConfirm()
const toast = useToast()

const actionFilter = ref('all')
const targetTypeFilter = ref('all')
const targetIdQuery = ref('')
const page = ref(1)
const size = 30
const rows = ref<AdminAuditLogRow[]>([])
const total = ref(0)
const loading = ref(false)
const error = ref('')
const expandedDiff = ref<Record<number, boolean>>({})
const rollingBackId = ref<number | null>(null)
const confirming = ref(false)
let logsSeq = 0

const totalPages = computed(() => Math.max(1, Math.ceil(total.value / size)))

async function loadLogs(targetPage = page.value) {
  const seq = ++logsSeq
  loading.value = true
  error.value = ''
  try {
    const params = new URLSearchParams({
      action: actionFilter.value,
      targetType: targetTypeFilter.value,
      page: String(targetPage),
      size: String(size),
    })
    if (targetIdQuery.value.trim()) params.set('targetId', targetIdQuery.value.trim())
    const res = await api.get<AdminAuditListResponse>(`/api/admin/audit-logs?${params.toString()}`)
    if (seq !== logsSeq) return
    rows.value = res.rows ?? []
    total.value = res.total ?? 0
    page.value = res.page ?? targetPage
  } catch (e: unknown) {
    if (seq !== logsSeq) return
    error.value = e instanceof Error ? e.message : '加载审计日志失败'
  } finally {
    if (seq === logsSeq) loading.value = false
  }
}

function prettyJson(raw?: string | null): string {
  if (!raw) return '—'
  try {
    return JSON.stringify(JSON.parse(raw), null, 2)
  } catch {
    return raw
  }
}

async function rollbackQuestion(row: AdminAuditLogRow) {
  if (rollingBackId.value !== null || confirming.value) return
  confirming.value = true
  let ok = false
  try {
    ok = await ask({
      title: '回滚题目修改',
      message: `确定将题目 #${row.targetId} 回滚至审计记录 #${row.id} 修改前的版本吗？若回滚涉及判分字段，将重新清理当前作答记录并重算会话成绩（先前已删除的历史作答无法随回滚恢复）。`,
      confirmText: '确认回滚',
      danger: true,
    })
  } finally {
    confirming.value = false
  }
  if (!ok) return
  rollingBackId.value = row.id
  try {
    await api.post(`/api/admin/questions/rollback/${row.id}`, {
      reason: `从审计中心回滚记录 #${row.id}`,
    })
    toast.show(`题目 #${row.targetId} 已回滚成功`, 'success')
    await loadLogs(page.value)
    emit('changed')
  } catch (e: unknown) {
    toast.show(e instanceof Error ? e.message : '回滚失败', 'error')
  } finally {
    rollingBackId.value = null
  }
}

function fmtTime(v?: string | null) {
  if (!v) return '—'
  return new Date(v).toLocaleString('zh-CN', {
    month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', second: '2-digit',
  })
}

defineExpose({ reload: () => loadLogs(page.value) })
onMounted(() => loadLogs(1))
</script>

<template>
  <div class="space-y-4 rounded-xl border border-line-subtle bg-surface-card p-4">
    <div>
      <h2 class="text-sm font-semibold text-fg-primary">后台写操作审计中心（共 {{ total.toLocaleString() }} 条）</h2>
      <p class="mt-0.5 text-xs text-fg-muted">所有改题、角色授权、账号封禁、密码重置与清缓存记录均以只追加方式留痕；题目修改支持一键回滚</p>
    </div>

    <form class="flex flex-wrap items-center gap-2 text-xs" @submit.prevent="loadLogs(1)">
      <select v-model="actionFilter"
              class="min-h-10 rounded-lg border border-line-strong bg-surface-card px-2.5 text-fg-primary outline-none focus:border-brand"
              @change="loadLogs(1)">
        <option value="all">全部动作类型</option>
        <option v-for="(label, key) in AUDIT_ACTION_LABEL" :key="key" :value="key">
          {{ label }} ({{ key }})
        </option>
      </select>

      <select v-model="targetTypeFilter"
              class="min-h-10 rounded-lg border border-line-strong bg-surface-card px-2.5 text-fg-primary outline-none focus:border-brand"
              @change="loadLogs(1)">
        <option value="all">全部对象类型</option>
        <option value="question">题目 (question)</option>
        <option value="user">用户 (user)</option>
        <option value="feedback">反馈 (feedback)</option>
        <option value="reset_request">找回工单 (reset_request)</option>
        <option value="cache">缓存 (cache)</option>
        <option value="announcement">公告 (announcement)</option>
      </select>

      <input v-model="targetIdQuery" placeholder="按目标 ID 过滤（如题号 354502）…"
             class="min-h-10 min-w-0 flex-1 rounded-lg border border-line-strong bg-surface-card px-3 text-fg-primary outline-none focus:border-brand" />

      <button type="submit" class="min-h-10 rounded-lg bg-brand px-4 font-medium text-white hover:bg-brand-hover">
        查询
      </button>
    </form>

    <p v-if="error" class="text-sm text-danger-fg">{{ error }}</p>
    <p v-else-if="loading && !rows.length" class="py-8 text-center text-xs text-fg-muted">正在加载审计记录…</p>

    <ul class="divide-y divide-line-subtle rounded-xl border border-line-subtle">
      <li v-for="row in rows" :key="row.id" class="space-y-2 px-4 py-3 text-xs">
        <div class="flex flex-wrap items-center justify-between gap-2">
          <div class="flex flex-wrap items-center gap-1.5">
            <span class="font-mono text-fg-muted">#{{ row.id }}</span>
            <UiBadge tone="blue">{{ AUDIT_ACTION_LABEL[row.action] ?? row.action }}</UiBadge>
            <button v-if="row.targetType === 'question' && /^\d+$/.test(row.targetId)" type="button"
                    class="rounded bg-brand-soft px-2 py-0.5 font-mono font-semibold text-brand hover:underline"
                    @click="emit('open-question', Number(row.targetId))">
              题 #{{ row.targetId }}
            </button>
            <span v-else class="font-mono text-fg-secondary">{{ row.targetType }}:{{ row.targetId }}</span>
            <span class="text-fg-muted">· 操作人：<b>{{ row.adminUsername || 'admin' }}</b></span>
          </div>

          <div class="flex items-center gap-2">
            <button v-if="row.beforeJson || row.afterJson" type="button"
                    class="min-h-8 rounded border border-line-strong px-2.5 text-fg-secondary hover:border-brand"
                    @click="expandedDiff[row.id] = !expandedDiff[row.id]">
              {{ expandedDiff[row.id] ? '收起快照' : '前后快照' }}
            </button>
            <button v-if="row.targetType === 'question' && (row.action === 'question.update' || row.action === 'question.rollback') && row.beforeJson"
                    type="button" :disabled="rollingBackId !== null || confirming"
                    class="min-h-8 rounded border border-brand/40 bg-brand-soft/50 px-2.5 font-medium text-brand hover:bg-brand-soft disabled:opacity-50"
                    @click="rollbackQuestion(row)">
              {{ rollingBackId === row.id ? '回滚中…' : '回滚到此修改前' }}
            </button>
            <span class="text-fg-muted">{{ fmtTime(row.createdAt) }}</span>
          </div>
        </div>

        <p class="break-words text-fg-primary">{{ row.summary }}</p>

        <div v-if="expandedDiff[row.id]" class="grid gap-2 pt-1 sm:grid-cols-2">
          <div class="rounded-lg border border-line-subtle bg-surface-muted/60 p-2.5">
            <p class="mb-1 font-semibold text-fg-secondary">修改前快照 (before_json)</p>
            <pre class="max-h-56 overflow-auto whitespace-pre-wrap break-words font-mono text-[11px] text-fg-secondary">{{ prettyJson(row.beforeJson) }}</pre>
          </div>
          <div class="rounded-lg border border-line-subtle bg-surface-muted/60 p-2.5">
            <p class="mb-1 font-semibold text-fg-secondary">修改后结果 (after_json)</p>
            <pre class="max-h-56 overflow-auto whitespace-pre-wrap break-words font-mono text-[11px] text-fg-secondary">{{ prettyJson(row.afterJson) }}</pre>
          </div>
        </div>
      </li>
      <li v-if="!loading && !rows.length" class="px-5 py-8 text-center text-sm text-fg-muted">
        暂无匹配的后台操作审计记录。
      </li>
    </ul>

    <div v-if="totalPages > 1" class="flex items-center justify-center gap-2 pt-1 text-xs">
      <button v-if="page > 1" type="button" class="min-h-10 rounded-lg border border-line-strong px-3"
              @click="loadLogs(page - 1)">上一页</button>
      <span class="tabular-nums text-fg-muted">{{ page }} / {{ totalPages }}</span>
      <button v-if="page < totalPages" type="button" class="min-h-10 rounded-lg border border-line-strong px-3"
              @click="loadLogs(page + 1)">下一页</button>
    </div>
  </div>
</template>
