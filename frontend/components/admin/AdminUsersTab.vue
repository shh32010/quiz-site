<script setup lang="ts">
// Tab 4：密码找回工单闭环（含驳回/历史/一键复制）与用户搜索、免限角色切换、封禁/踢下线管控
import type {
  AdminPasswordResetTicket,
  AdminUserListResponse,
  AdminUserRow,
} from '~/types/admin'

const emit = defineEmits<{
  'changed': []
}>()

const api = useApi()
const ask = useConfirm()
const toast = useToast()

// 密码重置与工单状态
const ticketFilter = ref<'open' | 'all'>('open')
const tickets = ref<AdminPasswordResetTicket[]>([])
const rejectNotes = ref<Record<number, string>>({})
const resetUserInput = ref('')
const resetResult = ref<{ username: string; password: string } | null>(null)
const resetError = ref('')

// 用户列表状态
const userQuery = ref('')
const roleFilter = ref('all')
const statusFilter = ref('all')
const page = ref(1)
const size = 30
const users = ref<AdminUserRow[]>([])
const total = ref(0)
const loading = ref(false)
const error = ref('')
const busyKey = ref('')
const confirming = ref(false)
const resetBannerRef = ref<HTMLElement | null>(null)
let ticketsSeq = 0
let usersSeq = 0

function scrollToResetBanner() {
  nextTick(() => {
    resetBannerRef.value?.scrollIntoView({ behavior: 'smooth', block: 'nearest' })
  })
}

const totalPages = computed(() => Math.max(1, Math.ceil(total.value / size)))

function roleLabel(role: string) {
  if (role === 'admin') return '管理员'
  if (role === 'unlimited') return '免限用户'
  return '普通用户'
}

function fmtTime(v?: string | null) {
  if (!v) return '—'
  return new Date(v).toLocaleString('zh-CN', {
    month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit',
  })
}

async function loadTickets() {
  const seq = ++ticketsSeq
  try {
    const res = await api.get<{ rows: AdminPasswordResetTicket[] }>(
      `/api/admin/password-resets?status=${ticketFilter.value}`,
    )
    if (seq !== ticketsSeq) return
    tickets.value = res.rows ?? []
  } catch { /* 非阻塞 */ }
}

async function loadUsers(targetPage = page.value) {
  const seq = ++usersSeq
  loading.value = true
  error.value = ''
  try {
    const params = new URLSearchParams({
      role: roleFilter.value,
      status: statusFilter.value,
      page: String(targetPage),
      size: String(size),
    })
    if (userQuery.value.trim()) params.set('q', userQuery.value.trim())
    const res = await api.get<AdminUserListResponse>(`/api/admin/users?${params.toString()}`)
    if (seq !== usersSeq) return
    users.value = res.rows ?? []
    total.value = res.total ?? 0
    page.value = res.page ?? targetPage
  } catch (e: unknown) {
    if (seq !== usersSeq) return
    error.value = e instanceof Error ? e.message : '加载用户列表失败'
  } finally {
    if (seq === usersSeq) loading.value = false
  }
}

async function resetByUsername(targetName?: string) {
  if (busyKey.value || confirming.value) return
  resetError.value = ''
  resetResult.value = null
  const name = (targetName ?? resetUserInput.value).trim()
  if (!name) {
    resetError.value = '请输入用户名'
    return
  }
  confirming.value = true
  let ok = false
  try {
    ok = await ask({
      title: '生成一次性临时密码',
      message: `确定为用户「${name}」生成临时密码？该用户当前所有已登录设备将被强制踢下线。`,
      confirmText: '生成临时密码',
      danger: true,
    })
  } finally {
    confirming.value = false
  }
  if (!ok) return
  busyKey.value = `reset:${name}`
  try {
    resetResult.value = await api.post<{ username: string; password: string }>(
      '/api/admin/password-resets/reset',
      { username: name },
    )
    toast.show(`已为「${name}」生成临时密码`, 'success')
    scrollToResetBanner()
    await Promise.all([loadTickets(), loadUsers(page.value)])
    emit('changed')
  } catch (e: unknown) {
    resetError.value = e instanceof Error ? e.message : '重置密码失败'
  } finally {
    busyKey.value = ''
  }
}

async function approveTicket(t: AdminPasswordResetTicket) {
  if (busyKey.value || confirming.value) return
  resetError.value = ''
  resetResult.value = null
  confirming.value = true
  let ok = false
  try {
    ok = await ask({
      title: '处理找回密码申请',
      message: `确定为工单 #${t.id}（用户「${t.username}」）重置密码并生成临时密码吗？`,
      confirmText: '重置并发放密码',
      danger: true,
    })
  } finally {
    confirming.value = false
  }
  if (!ok) return
  busyKey.value = `ticket-approve:${t.id}`
  try {
    resetResult.value = await api.post<{ username: string; password: string }>(
      `/api/admin/password-resets/${t.id}/reset`,
      {},
    )
    toast.show(`已处理工单 #${t.id}，临时密码已生成`, 'success')
    scrollToResetBanner()
    await Promise.all([loadTickets(), loadUsers(page.value)])
    emit('changed')
  } catch (e: unknown) {
    resetError.value = e instanceof Error ? e.message : '工单处理失败'
    await loadTickets()
  } finally {
    busyKey.value = ''
  }
}

async function rejectTicket(t: AdminPasswordResetTicket) {
  if (busyKey.value || confirming.value) return
  const note = (rejectNotes.value[t.id] ?? '').trim() || '信息核验未通过，已驳回'
  confirming.value = true
  let ok = false
  try {
    ok = await ask({
      title: '驳回找回密码申请',
      message: `确定驳回「${t.username}」的找回密码申请（#${t.id}）吗？`,
      confirmText: '确认驳回',
      danger: true,
    })
  } finally {
    confirming.value = false
  }
  if (!ok) return
  busyKey.value = `ticket-reject:${t.id}`
  try {
    await api.post(`/api/admin/password-resets/${t.id}/reject`, { note })
    toast.show(`已驳回工单 #${t.id}`, 'success')
    await loadTickets()
    emit('changed')
  } catch (e: unknown) {
    toast.show(e instanceof Error ? e.message : '驳回失败', 'error')
  } finally {
    busyKey.value = ''
  }
}

async function copyText(text: string, label: string) {
  try {
    await navigator.clipboard.writeText(text)
    toast.show(`${label}已复制到剪贴板`, 'success')
  } catch {
    toast.show('浏览器未能自动复制，请手动选中复制', 'warn')
  }
}

async function toggleUnlimited(u: AdminUserRow) {
  if (busyKey.value || confirming.value) return
  const nextRole = u.role === 'unlimited' ? 'user' : 'unlimited'
  const label = nextRole === 'unlimited' ? '授予免限角色（不受每日 200 题限制）' : '恢复为普通用户（恢复每日 200 题限制）'
  confirming.value = true
  let ok = false
  try {
    ok = await ask({
      title: '修改用户角色',
      message: `确定将「${u.username}」${label}吗？下次请求立即生效。`,
      confirmText: '确认切换',
    })
  } finally {
    confirming.value = false
  }
  if (!ok) return
  busyKey.value = `role:${u.id}`
  try {
    await api.put(`/api/admin/users/${u.id}/role`, { role: nextRole })
    toast.show(`用户「${u.username}」已切换为${roleLabel(nextRole)}`, 'success')
    await loadUsers(page.value)
    emit('changed')
  } catch (e: unknown) {
    toast.show(e instanceof Error ? e.message : '切换角色失败', 'error')
  } finally {
    busyKey.value = ''
  }
}

async function toggleDisabled(u: AdminUserRow) {
  if (busyKey.value || confirming.value) return
  const nextDisabled = !u.disabled
  confirming.value = true
  let ok = false
  try {
    ok = await ask({
      title: nextDisabled ? '停用账号' : '解封账号',
      message: nextDisabled
        ? `确定停用账号「${u.username}」吗？该账号所有在线会话将立即失效且无法再次登录。`
        : `确定解封账号「${u.username}」并恢复正常登录吗？`,
      confirmText: nextDisabled ? '确认停用' : '确认解封',
      danger: nextDisabled,
    })
  } finally {
    confirming.value = false
  }
  if (!ok) return
  busyKey.value = `status:${u.id}`
  try {
    await api.put(`/api/admin/users/${u.id}/status`, { disabled: nextDisabled })
    toast.show(`已${nextDisabled ? '停用' : '解封'}账号「${u.username}」`, 'success')
    await loadUsers(page.value)
    emit('changed')
  } catch (e: unknown) {
    toast.show(e instanceof Error ? e.message : '更新状态失败', 'error')
  } finally {
    busyKey.value = ''
  }
}

async function kickUser(u: AdminUserRow) {
  if (busyKey.value || confirming.value) return
  confirming.value = true
  let ok = false
  try {
    ok = await ask({
      title: '强制踢下线',
      message: `确定强制吊销「${u.username}」在所有设备上的当前登录态吗？（不修改其密码）`,
      confirmText: '强制下线',
      danger: true,
    })
  } finally {
    confirming.value = false
  }
  if (!ok) return
  busyKey.value = `kick:${u.id}`
  try {
    await api.post(`/api/admin/users/${u.id}/kick`, {})
    toast.show(`已将「${u.username}」全端会话强制下线`, 'success')
  } catch (e: unknown) {
    toast.show(e instanceof Error ? e.message : '操作失败', 'error')
  } finally {
    busyKey.value = ''
  }
}

defineExpose({ reload: () => { loadTickets(); loadUsers(page.value) } })
onMounted(() => {
  loadTickets()
  loadUsers(1)
})
</script>

<template>
  <div class="space-y-5">
    <!-- 1. 密码重置与找回申请工单区 -->
    <div class="space-y-3 rounded-xl border border-line-subtle bg-surface-card p-4">
      <div class="flex flex-wrap items-center justify-between gap-2">
        <div>
          <h2 class="text-sm font-semibold text-fg-primary">密码重置与找回工单</h2>
          <p class="mt-0.5 text-xs text-fg-muted">生成 16 位高强度临时密码（仅显示一次），并立即吊销旧登录态</p>
        </div>
        <div class="flex gap-1 text-xs">
          <button type="button" class="min-h-9 rounded-lg border px-2.5"
                  :class="ticketFilter === 'open' ? 'border-brand bg-brand-soft text-brand-on-soft' : 'border-line-subtle text-fg-secondary'"
                  @click="ticketFilter = 'open'; loadTickets()">待处理工单</button>
          <button type="button" class="min-h-9 rounded-lg border px-2.5"
                  :class="ticketFilter === 'all' ? 'border-brand bg-brand-soft text-brand-on-soft' : 'border-line-subtle text-fg-secondary'"
                  @click="ticketFilter = 'all'; loadTickets()">全部历史</button>
        </div>
      </div>

      <form class="flex flex-wrap gap-2" @submit.prevent="resetByUsername()">
        <input v-model="resetUserInput" placeholder="输入用户名直接重置密码…"
               class="min-h-10 min-w-0 flex-1 rounded-lg border border-line-strong bg-surface-card px-3 text-xs text-fg-primary outline-none focus:border-brand sm:max-w-xs" />
        <button type="submit" :disabled="Boolean(busyKey) || confirming"
                class="min-h-10 rounded-lg bg-brand px-4 text-xs font-medium text-white hover:bg-brand-hover disabled:opacity-50">
          生成临时密码
        </button>
      </form>

      <p v-if="resetError" class="text-xs text-danger-fg">{{ resetError }}</p>

      <div v-if="resetResult" ref="resetBannerRef" class="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-success-border bg-success-bg px-3 py-2.5 text-xs text-success-fg">
        <div>
          用户 <b>{{ resetResult.username }}</b> 的一次性临时密码：
          <code class="rounded bg-surface-card px-2 py-0.5 font-mono text-sm font-bold">{{ resetResult.password }}</code>
        </div>
        <div class="flex flex-wrap gap-1.5">
          <button type="button" class="min-h-9 rounded border border-success-border bg-surface-card px-2.5 font-medium text-fg-primary"
                  @click="copyText(resetResult.password, '临时密码')">
            复制密码
          </button>
          <button type="button" class="min-h-9 rounded border border-success-border bg-surface-card px-2.5 font-medium text-fg-primary"
                  @click="copyText(`你好，专转本刷题站账号「${resetResult.username}」的密码已重置为临时密码：${resetResult.password} ，请登录后第一时间在「账号」页修改密码并绑定验证邮箱。`, '通知话术')">
            复制通知话术
          </button>
        </div>
      </div>

      <ul v-if="tickets.length" class="divide-y divide-line-subtle rounded-xl border border-line-subtle">
        <li v-for="t in tickets" :key="t.id" class="space-y-2 px-4 py-3 text-xs">
          <div class="flex flex-wrap items-center justify-between gap-2">
            <div class="flex flex-wrap items-center gap-1.5">
              <span class="font-mono text-fg-muted">#{{ t.id }}</span>
              <b class="text-fg-primary">{{ t.username }}</b>
              <span class="text-fg-secondary">· 联系方式：{{ t.contact }}</span>
              <UiBadge v-if="t.status === 'handled'" tone="green">已处理</UiBadge>
              <UiBadge v-else-if="t.status === 'rejected'" tone="slate">已驳回</UiBadge>
              <UiBadge v-else tone="amber">待处理</UiBadge>
            </div>
            <span class="text-fg-muted">{{ fmtTime(t.createdAt) }}</span>
          </div>
          <p v-if="t.note" class="text-fg-secondary">申请说明：{{ t.note }}</p>
          <p v-if="t.adminNote && t.status !== 'open'" class="text-fg-muted">处理记录：{{ t.adminNote }}（{{ fmtTime(t.handledAt) }}）</p>

          <div v-if="t.status === 'open'" class="flex flex-wrap items-center gap-2 pt-0.5">
            <button type="button" :disabled="Boolean(busyKey) || confirming"
                    class="min-h-9 rounded-lg bg-brand px-3 font-medium text-white hover:bg-brand-hover disabled:opacity-50"
                    @click="approveTicket(t)">
              重置并发放临时密码
            </button>
            <input v-model="rejectNotes[t.id]" placeholder="可选填写驳回原因…"
                   class="min-h-9 min-w-0 flex-1 rounded-lg border border-line-strong bg-surface-card px-2.5 text-fg-primary outline-none focus:border-brand sm:max-w-xs" />
            <button type="button" :disabled="Boolean(busyKey) || confirming"
                    class="min-h-9 rounded-lg border border-line-strong px-3 text-fg-secondary hover:border-danger-fg hover:text-danger-fg disabled:opacity-50"
                    @click="rejectTicket(t)">
              驳回申请
            </button>
          </div>
        </li>
      </ul>
      <p v-else class="text-xs text-fg-muted">当前无{{ ticketFilter === 'open' ? '待处理' : '' }}找回密码工单。</p>
    </div>

    <!-- 2. 用户检索与权限/状态管控 -->
    <div class="space-y-3 rounded-xl border border-line-subtle bg-surface-card p-4">
      <div class="flex flex-wrap items-center justify-between gap-2">
        <div>
          <h2 class="text-sm font-semibold text-fg-primary">用户管理与角色授权（共 {{ total.toLocaleString() }} 人）</h2>
          <p class="mt-0.5 text-xs text-fg-muted">支持在线切换 `user ↔ unlimited` 免限角色、强制踢下线与账号停用（管理员账号受保护）</p>
        </div>
      </div>

      <form class="flex flex-wrap items-center gap-2 text-xs" @submit.prevent="loadUsers(1)">
        <input v-model="userQuery" placeholder="搜索用户名或绑定邮箱…"
               class="min-h-10 min-w-0 flex-1 rounded-lg border border-line-strong bg-surface-card px-3 text-fg-primary outline-none focus:border-brand" />

        <select v-model="roleFilter"
                class="min-h-10 rounded-lg border border-line-strong bg-surface-card px-2.5 text-fg-primary outline-none focus:border-brand"
                @change="loadUsers(1)">
          <option value="all">全部角色</option>
          <option value="user">普通用户 (user)</option>
          <option value="unlimited">免限用户 (unlimited)</option>
          <option value="admin">管理员 (admin)</option>
        </select>

        <select v-model="statusFilter"
                class="min-h-10 rounded-lg border border-line-strong bg-surface-card px-2.5 text-fg-primary outline-none focus:border-brand"
                @change="loadUsers(1)">
          <option value="all">全部状态</option>
          <option value="active">正常可用</option>
          <option value="disabled">已停用</option>
        </select>

        <button type="submit" class="min-h-10 rounded-lg bg-brand px-4 font-medium text-white hover:bg-brand-hover">
          搜索
        </button>
      </form>

      <p v-if="error" class="text-sm text-danger-fg">{{ error }}</p>
      <p v-else-if="loading && !users.length" class="py-8 text-center text-xs text-fg-muted">正在加载用户列表…</p>

      <!-- 移动端自适应卡片视图 -->
      <div class="space-y-2.5 sm:hidden">
        <div v-for="u in users" :key="u.id" class="space-y-2 rounded-xl border border-line-subtle p-3 text-xs">
          <div class="flex flex-wrap items-center justify-between gap-1.5">
            <b class="truncate text-sm text-fg-primary">{{ u.username }}</b>
            <div class="flex items-center gap-1">
              <UiBadge :tone="u.role === 'admin' ? 'blue' : (u.role === 'unlimited' ? 'green' : 'slate')">
                {{ roleLabel(u.role) }}
              </UiBadge>
              <UiBadge v-if="u.disabled" tone="red">已停用</UiBadge>
            </div>
          </div>
          <p class="truncate text-fg-secondary">
            {{ u.email || '未绑定邮箱' }}
            <span v-if="u.email && u.emailVerified" class="text-success-fg">✓已验证</span>
          </p>
          <p class="text-fg-muted">注册 {{ fmtTime(u.createdAt) }} · 最近 {{ fmtTime(u.lastLoginAt) }}</p>
          <p class="text-fg-muted">
            累计 {{ u.sessions }} 卷 / {{ u.answers }} 题 · 今日 {{ u.todayAnswers ?? 0 }} 题 / AI {{ u.todayAiUsed ?? 0 }} 次
          </p>
          <div v-if="u.role !== 'admin'" class="flex flex-wrap gap-1.5 pt-1">
            <button type="button" :disabled="Boolean(busyKey) || confirming"
                    class="min-h-9 rounded-lg border border-line-strong px-2.5 text-fg-primary hover:border-brand disabled:opacity-50"
                    @click="toggleUnlimited(u)">
              {{ u.role === 'unlimited' ? '恢复普通' : '设为免限' }}
            </button>
            <button type="button" :disabled="Boolean(busyKey) || confirming"
                    class="min-h-9 rounded-lg border border-line-strong px-2.5 text-fg-secondary disabled:opacity-50"
                    @click="resetByUsername(u.username)">
              重置密码
            </button>
            <button type="button" :disabled="Boolean(busyKey) || confirming"
                    class="min-h-9 rounded-lg border border-line-strong px-2.5 text-fg-secondary disabled:opacity-50"
                    @click="kickUser(u)">
              踢下线
            </button>
            <button type="button" :disabled="Boolean(busyKey) || confirming"
                    class="min-h-9 rounded-lg border px-2.5 disabled:opacity-50"
                    :class="u.disabled ? 'border-success-border text-success-fg' : 'border-line-strong text-danger-fg'"
                    @click="toggleDisabled(u)">
              {{ u.disabled ? '解封' : '停用' }}
            </button>
          </div>
        </div>
      </div>

      <!-- 桌面端宽屏表格视图 -->
      <div class="hidden overflow-x-auto sm:block">
        <table class="min-w-full whitespace-nowrap text-left text-xs">
          <thead class="border-b border-line-subtle text-fg-muted">
            <tr>
              <th class="py-2 pr-3 font-normal">账号</th>
              <th class="pr-3 font-normal">角色 / 状态</th>
              <th class="pr-3 font-normal">绑定邮箱</th>
              <th class="pr-3 font-normal">今日题 / AI</th>
              <th class="pr-3 font-normal">累计卷 / 题</th>
              <th class="pr-3 font-normal">最近登录 / IP</th>
              <th class="font-normal">管理操作</th>
            </tr>
          </thead>
          <tbody class="divide-y divide-line-subtle text-fg-secondary">
            <tr v-for="u in users" :key="u.id" class="hover:bg-surface-muted/40">
              <td class="py-2 pr-3 font-medium text-fg-primary">{{ u.username }}</td>
              <td class="pr-3">
                <span class="inline-flex items-center gap-1">
                  <UiBadge :tone="u.role === 'admin' ? 'blue' : (u.role === 'unlimited' ? 'green' : 'slate')">
                    {{ roleLabel(u.role) }}
                  </UiBadge>
                  <UiBadge v-if="u.disabled" tone="red">停用</UiBadge>
                </span>
              </td>
              <td class="pr-3">
                <span>{{ u.email || '—' }}</span>
                <span v-if="u.email && u.emailVerified" class="ml-1 text-success-fg" title="邮箱已验证">✓</span>
              </td>
              <td class="pr-3 tabular-nums">{{ u.todayAnswers ?? 0 }} / {{ u.todayAiUsed ?? 0 }}</td>
              <td class="pr-3 tabular-nums">{{ u.sessions }} / {{ u.answers }}</td>
              <td class="pr-3">
                <div>{{ fmtTime(u.lastLoginAt) }}</div>
                <div class="font-mono text-[11px] text-fg-muted">{{ u.lastIp || '—' }}</div>
              </td>
              <td class="py-1.5">
                <div v-if="u.role !== 'admin'" class="flex items-center gap-1.5">
                  <button type="button" :disabled="Boolean(busyKey) || confirming"
                          class="min-h-8 rounded border border-line-strong px-2 text-fg-primary hover:border-brand hover:text-brand disabled:opacity-50"
                          @click="toggleUnlimited(u)">
                    {{ u.role === 'unlimited' ? '恢复普通' : '设为免限' }}
                  </button>
                  <button type="button" :disabled="Boolean(busyKey) || confirming"
                          class="min-h-8 rounded border border-line-strong px-2 text-fg-secondary hover:border-brand disabled:opacity-50"
                          @click="resetByUsername(u.username)">
                    重置密码
                  </button>
                  <button type="button" :disabled="Boolean(busyKey) || confirming"
                          class="min-h-8 rounded border border-line-strong px-2 text-fg-secondary hover:border-brand disabled:opacity-50"
                          @click="kickUser(u)">
                    踢下线
                  </button>
                  <button type="button" :disabled="Boolean(busyKey) || confirming"
                          class="min-h-8 rounded border px-2 disabled:opacity-50"
                          :class="u.disabled ? 'border-success-border text-success-fg' : 'border-line-subtle text-fg-muted hover:text-danger-fg'"
                          @click="toggleDisabled(u)">
                    {{ u.disabled ? '解封' : '停用' }}
                  </button>
                </div>
                <span v-else class="text-[11px] text-fg-muted">系统管理员受保护</span>
              </td>
            </tr>
          </tbody>
        </table>
      </div>

      <div v-if="!loading && !users.length" class="py-6 text-center text-sm text-fg-muted">
        未找到匹配的用户账号。
      </div>

      <div v-if="totalPages > 1" class="flex items-center justify-center gap-2 pt-1 text-xs">
        <button v-if="page > 1" type="button" class="min-h-10 rounded-lg border border-line-strong px-3"
                @click="loadUsers(page - 1)">上一页</button>
        <span class="tabular-nums text-fg-muted">{{ page }} / {{ totalPages }}</span>
        <button v-if="page < totalPages" type="button" class="min-h-10 rounded-lg border border-line-strong px-3"
                @click="loadUsers(page + 1)">下一页</button>
      </div>
    </div>
  </div>
</template>
