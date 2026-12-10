<script setup lang="ts">
// 收藏夹（服务端分页 + 越界页码自动回退 + 取消收藏同步失效章节角标缓存）
import { TYPE_LABEL } from '~/utils/constants'
import { renderMathText } from '~/utils/math'
import { resolveWrongTotalPages } from '~/utils/wrong'
import type { FavoriteListResponse } from '~/types/quiz'

definePageMeta({ middleware: 'auth' })
const api = useApi()
const { invalidateMarks } = useUserMarks()
const data = ref<FavoriteListResponse | null>(null)
const error = ref('')
const loading = ref(true)
const page = ref(1)
const size = 50
let loadSeq = 0

const totalPages = computed(() => resolveWrongTotalPages(data.value?.total ?? 0, size))

async function load(targetPage = page.value) {
  const seq = ++loadSeq
  loading.value = true
  error.value = ''
  try {
    const res = await api.get<FavoriteListResponse>(`/api/favorites?page=${targetPage}&size=${size}`)
    if (seq !== loadSeq) return
    const totalCount = Number(res?.total ?? 0)
    const maxPage = resolveWrongTotalPages(totalCount, size)
    if (targetPage > maxPage && totalCount > 0) {
      await load(maxPage)
      return
    }
    data.value = res
    page.value = res?.page ?? targetPage
  } catch (e: unknown) {
    if (seq !== loadSeq) return
    error.value = e instanceof Error ? e.message : '加载失败'
  } finally {
    if (seq === loadSeq) {
      loading.value = false
    }
  }
}

async function remove(id: number) {
  try {
    await api.del(`/api/favorites/${id}`)
    invalidateMarks()
    const nextPage = (data.value?.rows?.length === 1 && page.value > 1) ? page.value - 1 : page.value
    await load(nextPage)
  } catch (e: any) {
    error.value = e.message
  }
}

onMounted(() => load(1))
</script>

<template>
  <section class="space-y-4">
    <h1 class="text-2xl font-bold text-fg-primary">收藏夹</h1>

    <UiState :loading="loading" :error="error" :empty="!((data?.total ?? 0) > 0)"
             empty-text="还没有收藏。" @retry="load(page)">
      <p class="text-sm text-fg-secondary">共 {{ data?.total ?? 0 }} 题</p>
      <ul class="mt-3 divide-y divide-line-subtle rounded-xl border border-line-subtle bg-surface-card">
        <li v-for="q in data?.rows ?? []" :key="q.questionId" class="flex items-start gap-3 px-5 py-3">
          <UiBadge class="mt-0.5 shrink-0">{{ TYPE_LABEL[q.questionType] ?? q.questionType }}</UiBadge>
          <div class="min-w-0 flex-1">
            <span class="text-sm leading-6 text-fg-primary" v-html="renderMathText(q.stem)"></span>
            <p v-if="q.kps" class="mt-0.5 text-xs text-fg-muted">知识点：{{ q.kps }}</p>
          </div>
          <UiBadge v-if="q.available === false" tone="amber" class="mt-0.5 shrink-0">已隔离</UiBadge>
          <NuxtLink v-else :to="`/practice?mode=single&target=${q.questionId}&from=/favorites`"
                    class="shrink-0 text-xs font-medium text-brand hover:underline">练这题 →</NuxtLink>
          <UiButton variant="ghost" size="sm" class="shrink-0" @click="remove(q.questionId)">移除</UiButton>
        </li>
      </ul>

      <div v-if="totalPages > 1" class="mt-4 flex items-center justify-center gap-2">
        <UiButton v-if="page > 1" variant="secondary" size="md" @click="load(page - 1)">上一页</UiButton>
        <span class="text-sm tabular-nums text-fg-muted">{{ page }} / {{ totalPages }}</span>
        <UiButton v-if="page < totalPages" variant="secondary" size="md" @click="load(page + 1)">下一页</UiButton>
      </div>
    </UiState>
  </section>
</template>
