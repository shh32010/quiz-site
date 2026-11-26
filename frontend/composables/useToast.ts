/** 轻量全局 Toast；只保存内存，不持久化（使用 useState 维护递增序号，杜绝跨 SSR 请求共享可变状态） */
export type ToastTone = 'info' | 'success' | 'warn' | 'error'
export interface ToastItem {
  id: number
  message: string
  tone: ToastTone
}

export function useToast() {
  const toasts = useState<ToastItem[]>('toasts', () => [])
  const seq = useState<number>('toast_seq', () => 0)

  function remove(id: number) {
    toasts.value = toasts.value.filter(t => t.id !== id)
  }

  function show(message: string, tone: ToastTone = 'info', duration = 2800) {
    const id = ++seq.value
    toasts.value = [...toasts.value, { id, message, tone }]
    if (import.meta.client) {
      window.setTimeout(() => remove(id), duration)
    }
  }

  return { toasts, show, remove }
}
