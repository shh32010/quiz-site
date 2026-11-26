import { onUnmounted, watch, type Ref } from 'vue'

export interface OverlayOptions {
  onEscape?: () => void
}

interface OverlayEntry {
  id: symbol
  onEscape?: () => void
}

/**
 * 多个弹层共用 body 滚动锁与有序弹层栈：
 * 1. 用引用计数避免一个弹层关闭或卸载时误解开其他仍打开弹层的滚动锁；
 * 2. 维护打开顺序栈，按一次 Escape 仅触发栈顶弹层关闭，避免多层弹窗同时关闭。
 */
let lockCount = 0
const overlayStack: OverlayEntry[] = []
let globalKeyListenerBound = false

function applyLock() {
  if (typeof document === 'undefined') return
  document.body.style.overflow = lockCount > 0 ? 'hidden' : ''
}

/** 当前是否存在任意已打开的模态弹层（供刷题页快捷键等全局监听统一屏蔽） */
export function hasActiveOverlay(): boolean {
  return overlayStack.length > 0
}

function onGlobalEscape(e: KeyboardEvent) {
  if (e.defaultPrevented || e.key !== 'Escape') return
  if (e.altKey || e.ctrlKey || e.metaKey) return
  const top = overlayStack[overlayStack.length - 1]
  if (top?.onEscape) {
    e.preventDefault()
    top.onEscape()
  }
}

function syncGlobalListener() {
  if (typeof window === 'undefined') return
  if (overlayStack.length > 0 && !globalKeyListenerBound) {
    window.addEventListener('keydown', onGlobalEscape)
    globalKeyListenerBound = true
  } else if (overlayStack.length === 0 && globalKeyListenerBound) {
    window.removeEventListener('keydown', onGlobalEscape)
    globalKeyListenerBound = false
  }
}

export function useOverlayScrollLock(active: Ref<boolean>, options?: OverlayOptions) {
  const id = Symbol('overlay')
  let locked = false

  function isTopOverlay(): boolean {
    return overlayStack.length > 0 && overlayStack[overlayStack.length - 1]?.id === id
  }

  function sync(value: boolean) {
    if (value === locked) return
    locked = value
    lockCount = Math.max(0, lockCount + (value ? 1 : -1))
    const existingIdx = overlayStack.findIndex(item => item.id === id)
    if (existingIdx >= 0) {
      overlayStack.splice(existingIdx, 1)
    }
    if (value) {
      overlayStack.push({ id, onEscape: options?.onEscape })
    }
    applyLock()
    syncGlobalListener()
  }

  if (typeof document !== 'undefined') {
    watch(active, sync, { immediate: true })
    onUnmounted(() => sync(false))
  }

  return { isTopOverlay }
}
