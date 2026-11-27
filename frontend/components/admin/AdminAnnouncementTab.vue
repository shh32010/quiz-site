<script setup lang="ts">
// Tab 5：站内公告可视化编辑器（支持卡片增删上移下移、发布前实时弹窗预览与免发版热更新）
import { localDateKey, nextAnnouncementVersion, type Announcement } from '~/utils/announcement'

const emit = defineEmits<{
  'changed': []
}>()

const api = useApi()
const toast = useToast()
const { announcement, load: reloadAnnouncement } = useAnnouncement()

const annForm = ref<Announcement>({
  version: '',
  title: '',
  subtitle: '',
  date: '',
  footnote: '',
  items: [],
  history: [],
})

const annSaving = ref(false)
const annMessage = ref('')
const annError = ref('')
const previewOpen = ref(false)

function syncAnnForm(src: Announcement) {
  annForm.value = {
    version: src.version,
    title: src.title,
    subtitle: src.subtitle,
    date: src.date,
    footnote: src.footnote ?? '',
    items: (src.items ?? []).map(i => ({ ...i })),
    history: (src.history ?? []).map(h => ({ ...h })),
  }
}

function bumpAnnVersion() {
  annForm.value.version = nextAnnouncementVersion(annForm.value.version)
  const d = new Date()
  annForm.value.date = `${d.getFullYear()} 年 ${d.getMonth() + 1} 月 ${d.getDate()} 日`
}

function addAnnItem() {
  annForm.value.items = [
    { tag: '更新', date: localDateKey(), title: '', desc: '' },
    ...(annForm.value.items ?? []),
  ]
}

function removeAnnItem(idx: number) {
  annForm.value.items = (annForm.value.items ?? []).filter((_, i) => i !== idx)
}

function moveAnnItem(idx: number, delta: -1 | 1) {
  const arr = [...(annForm.value.items ?? [])]
  const target = idx + delta
  if (target < 0 || target >= arr.length) return
  const tmp = arr[idx]!
  arr[idx] = arr[target]!
  arr[target] = tmp
  annForm.value.items = arr
}

function addAnnHistory() {
  annForm.value.history = [
    { date: localDateKey(), text: '' },
    ...(annForm.value.history ?? []),
  ]
}

function removeAnnHistory(idx: number) {
  annForm.value.history = (annForm.value.history ?? []).filter((_, i) => i !== idx)
}

async function saveAnnouncement() {
  annError.value = ''
  annMessage.value = ''
  annSaving.value = true
  try {
    const cleaned: Announcement = {
      ...annForm.value,
      items: (annForm.value.items ?? []).filter(i => i.title.trim().length > 0 || i.desc.trim().length > 0),
      history: (annForm.value.history ?? []).filter(h => h.text.trim().length > 0),
    }
    const saved = await api.put<Announcement>('/api/admin/announcement', cleaned)
    syncAnnForm(saved)
    await reloadAnnouncement(true)
    annMessage.value = `已保存并全站生效（版本 ${saved.version}）`
    toast.show(`站内公告已更新至 ${saved.version}`, 'success')
    emit('changed')
  } catch (e: unknown) {
    annError.value = e instanceof Error ? e.message : '保存公告失败'
  } finally {
    annSaving.value = false
  }
}

onMounted(async () => {
  const latest = await reloadAnnouncement(true)
  syncAnnForm(latest)
})
</script>

<template>
  <div class="space-y-4 rounded-xl border border-line-subtle bg-surface-card p-4 text-xs">
    <div class="flex flex-wrap items-center justify-between gap-2 border-b border-line-subtle pb-3">
      <div>
        <h2 class="text-sm font-semibold text-fg-primary">站内公告配置（免发版热更新）</h2>
        <p class="mt-0.5 text-xs text-fg-muted">
          当前线上生效版本：<code class="font-mono text-brand">{{ announcement.version }}</code> · 递增版本号后用户首次打开首页会弹出一次
        </p>
      </div>
      <div class="flex flex-wrap gap-2">
        <button type="button"
                class="min-h-10 rounded-lg border border-line-strong bg-surface-card px-3.5 text-xs font-medium text-fg-primary hover:border-brand hover:text-brand"
                @click="previewOpen = true">
          实时弹窗预览
        </button>
        <button type="button" :disabled="annSaving"
                class="min-h-10 rounded-lg bg-brand px-4 text-xs font-medium text-white hover:bg-brand-hover disabled:opacity-50"
                @click="saveAnnouncement">
          {{ annSaving ? '保存中…' : '保存并立即生效' }}
        </button>
      </div>
    </div>

    <p v-if="annMessage" class="rounded-lg border border-success-border bg-success-bg px-3 py-2 text-success-fg">{{ annMessage }}</p>
    <p v-if="annError" class="rounded-lg border border-danger-border bg-danger-bg px-3 py-2 text-danger-fg">{{ annError }}</p>

    <div class="grid gap-3 sm:grid-cols-3">
      <label class="block">
        <span class="text-fg-secondary">版本号（version）</span>
        <div class="mt-1 flex gap-1.5">
          <input v-model="annForm.version"
                 class="min-h-10 min-w-0 flex-1 rounded-lg border border-line-strong bg-surface-card px-2.5 font-mono text-fg-primary outline-none focus:border-brand" />
          <button type="button"
                  class="min-h-10 shrink-0 rounded-lg border border-line-strong bg-surface-card px-2.5 text-fg-primary hover:border-brand hover:text-brand"
                  @click="bumpAnnVersion">递增今日号</button>
        </div>
      </label>
      <label class="block">
        <span class="text-fg-secondary">展示日期</span>
        <input v-model="annForm.date"
               class="mt-1 min-h-10 w-full rounded-lg border border-line-strong bg-surface-card px-2.5 text-fg-primary outline-none focus:border-brand" />
      </label>
      <label class="block">
        <span class="text-fg-secondary">主标题</span>
        <input v-model="annForm.title"
               class="mt-1 min-h-10 w-full rounded-lg border border-line-strong bg-surface-card px-2.5 text-fg-primary outline-none focus:border-brand" />
      </label>
    </div>

    <div class="grid gap-3 sm:grid-cols-2">
      <label class="block">
        <span class="text-fg-secondary">副标题</span>
        <input v-model="annForm.subtitle"
               class="mt-1 min-h-10 w-full rounded-lg border border-line-strong bg-surface-card px-2.5 text-fg-primary outline-none focus:border-brand" />
      </label>
      <label class="block">
        <span class="text-fg-secondary">底部说明（footnote）</span>
        <input v-model="annForm.footnote"
               class="mt-1 min-h-10 w-full rounded-lg border border-line-strong bg-surface-card px-2.5 text-fg-primary outline-none focus:border-brand" />
      </label>
    </div>

    <!-- 公告主体卡片（支持增删与上下排序） -->
    <div class="space-y-2">
      <div class="flex items-center justify-between">
        <span class="font-medium text-fg-secondary">公告主体卡片（{{ annForm.items?.length ?? 0 }} 条，建议保持 3~5 条核心说明）</span>
        <button type="button"
                class="min-h-9 rounded-lg border border-line-strong bg-surface-card px-3 text-fg-primary hover:border-brand hover:text-brand"
                @click="addAnnItem">
          + 新增卡片
        </button>
      </div>

      <div class="space-y-2">
        <div v-for="(it, idx) in annForm.items" :key="idx" class="space-y-1.5 rounded-xl border border-line-subtle p-3">
          <div class="flex flex-wrap items-center gap-1.5">
            <span class="grid h-6 w-6 shrink-0 place-items-center rounded bg-brand-soft font-bold text-brand-on-soft">{{ idx + 1 }}</span>
            <input v-model="it.tag" placeholder="标签"
                   class="min-h-9 w-16 shrink-0 rounded border border-line-strong bg-surface-card px-2 text-fg-primary outline-none focus:border-brand" />
            <input v-model="it.date" placeholder="YYYY-MM-DD"
                   class="min-h-9 w-28 shrink-0 rounded border border-line-strong bg-surface-card px-2 font-mono text-fg-primary outline-none focus:border-brand" />
            <input v-model="it.title" placeholder="卡片标题"
                   class="min-h-9 min-w-0 flex-1 rounded border border-line-strong bg-surface-card px-2.5 font-medium text-fg-primary outline-none focus:border-brand" />
            <div class="flex items-center gap-1">
              <button type="button" :disabled="idx === 0"
                      class="min-h-9 rounded border border-line-subtle px-2 text-fg-secondary disabled:opacity-40"
                      title="上移" @click="moveAnnItem(idx, -1)">↑</button>
              <button type="button" :disabled="idx === (annForm.items?.length ?? 1) - 1"
                      class="min-h-9 rounded border border-line-subtle px-2 text-fg-secondary disabled:opacity-40"
                      title="下移" @click="moveAnnItem(idx, 1)">↓</button>
              <button type="button"
                      class="min-h-9 rounded border border-line-subtle px-2 text-fg-muted hover:text-danger-fg"
                      @click="removeAnnItem(idx)">删除</button>
            </div>
          </div>
          <textarea v-model="it.desc" rows="2" placeholder="卡片详细说明…"
                    class="w-full rounded border border-line-strong bg-surface-card p-2 text-fg-secondary outline-none focus:border-brand" />
        </div>
      </div>
    </div>

    <!-- 更新历史 -->
    <div class="space-y-2 border-t border-line-subtle pt-3">
      <div class="flex items-center justify-between">
        <span class="font-medium text-fg-secondary">折叠更新历史（{{ annForm.history?.length ?? 0 }} 条）</span>
        <button type="button"
                class="min-h-9 rounded-lg border border-line-strong bg-surface-card px-3 text-fg-primary hover:border-brand hover:text-brand"
                @click="addAnnHistory">
          + 新增更新记录
        </button>
      </div>
      <div class="max-h-64 space-y-1.5 overflow-y-auto pr-1">
        <div v-for="(h, idx) in annForm.history" :key="idx" class="flex items-center gap-1.5">
          <input v-model="h.date" placeholder="YYYY-MM-DD"
                 class="min-h-9 w-28 shrink-0 rounded border border-line-strong bg-surface-card px-2 font-mono text-fg-primary outline-none focus:border-brand" />
          <input v-model="h.text" placeholder="一句话说明本次对用户有感知的更新"
                 class="min-h-9 min-w-0 flex-1 rounded border border-line-strong bg-surface-card px-2.5 text-fg-primary outline-none focus:border-brand" />
          <button type="button"
                  class="min-h-9 shrink-0 rounded border border-line-subtle px-2.5 text-fg-muted hover:text-danger-fg"
                  @click="removeAnnHistory(idx)">删除</button>
        </div>
      </div>
    </div>
  </div>

  <!-- 实时弹窗草稿预览（与前台 AnnouncementModal 样式对齐） -->
  <UiModal v-model="previewOpen" title="站内公告前台效果预览（未保存草稿）" size="md">
    <div class="overflow-hidden rounded-2xl border border-line-subtle bg-surface-elevated">
      <div class="border-b border-line-subtle bg-gradient-to-br from-brand-soft via-surface-card to-amber-50 p-4">
        <span class="inline-flex items-center rounded-full border border-brand/20 bg-surface-card/80 px-2 py-0.5 text-[11px] font-medium text-brand">
          站内公告 · {{ annForm.date }}（v{{ annForm.version }}）
        </span>
        <h3 class="mt-2 text-base font-bold text-fg-primary sm:text-lg">{{ annForm.title }}</h3>
        <p class="mt-1 text-xs leading-5 text-fg-secondary">{{ annForm.subtitle }}</p>
      </div>

      <div class="space-y-2.5 p-4">
        <div v-for="(item, index) in annForm.items" :key="index"
             class="flex gap-3 rounded-xl border border-line-subtle bg-surface-card p-3">
          <span class="mt-0.5 grid h-6 w-6 shrink-0 place-items-center rounded-lg bg-brand-soft text-[11px] font-bold text-brand-on-soft">
            {{ index + 1 }}
          </span>
          <div class="min-w-0 flex-1">
            <div class="flex flex-wrap items-center gap-1.5">
              <span class="rounded bg-surface-muted px-1.5 py-0.5 text-[10px] font-semibold text-fg-muted">{{ item.tag }}</span>
              <span v-if="item.date" class="rounded bg-brand-soft/60 px-1.5 py-0.5 font-mono text-[10px] text-brand">{{ item.date }}</span>
              <p class="text-sm font-semibold text-fg-primary">{{ item.title }}</p>
            </div>
            <p class="mt-1 text-xs leading-5 text-fg-secondary">{{ item.desc }}</p>
          </div>
        </div>
      </div>

      <div class="border-t border-line-subtle bg-surface-card/60 p-3.5 text-center">
        <p class="text-[11px] text-fg-muted">{{ annForm.footnote }}</p>
      </div>
    </div>
  </UiModal>
</template>
