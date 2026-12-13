import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { nextTick, onMounted, ref, type Ref } from 'vue'
import { mount, type VueWrapper } from '@vue/test-utils'
import { useConfirm, useConfirmHost } from '../composables/useConfirm'
import { useToast } from '../composables/useToast'
import UiButton from '../components/ui/UiButton.vue'
import UiConfirmHost from '../components/ui/UiConfirmHost.vue'
import UiModal from '../components/ui/UiModal.vue'
import UiToastHost from '../components/ui/UiToastHost.vue'

describe('confirm and modal layering', () => {
  let stateStore: Map<string, Ref<unknown>>
  let wrapper: VueWrapper | null = null

  beforeEach(() => {
    stateStore = new Map()
    vi.stubGlobal('useState', <T>(key: string, init: () => T) => {
      if (!stateStore.has(key)) {
        stateStore.set(key, ref(init()) as Ref<unknown>)
      }
      return stateStore.get(key) as Ref<T>
    })
    vi.stubGlobal('ref', ref)
    vi.stubGlobal('onMounted', onMounted)
    vi.stubGlobal('useConfirmHost', useConfirmHost)
    vi.stubGlobal('useToast', useToast)
  })

  afterEach(() => {
    wrapper?.unmount()
    wrapper = null
    document.body.style.overflow = ''
    vi.unstubAllGlobals()
  })

  it('useConfirm 并发调用会先以 false 结束上一个等待中的确认请求', async () => {
    const ask = useConfirm()
    const { state, answer } = useConfirmHost()

    const p1 = ask({ message: '一' })
    const p2 = ask({ message: '二' })

    expect(await p1).toBe(false)
    expect(state.value?.message).toBe('二')

    answer(true)
    expect(await p2).toBe(true)
    expect(state.value).toBeNull()
  })

  it('UiModal 默认使用 z-50 并支持通过 zClass 覆盖层级', async () => {
    wrapper = mount(UiModal, {
      props: { modelValue: true, title: '默认弹窗' },
      global: { stubs: { teleport: true } },
    })
    await nextTick()

    expect(wrapper.find('.fixed.inset-0').classes()).toContain('z-50')

    await wrapper.setProps({ zClass: 'z-[80]' })
    await nextTick()
    const customOverlay = wrapper.find('.fixed.inset-0')
    expect(customOverlay.classes()).toContain('z-[80]')
    expect(customOverlay.classes()).not.toContain('z-50')
  })

  it('UiConfirmHost 渲染确认弹层为 z-[80] 以覆盖普通弹窗', async () => {
    const ask = useConfirm()
    const pending = ask({ title: '确认操作', message: '确认继续吗？' })

    wrapper = mount(UiConfirmHost, {
      global: {
        components: { UiModal, UiButton },
        stubs: { teleport: true },
      },
    })
    await nextTick()

    const overlay = wrapper.find('.fixed.inset-0')
    expect(overlay.exists()).toBe(true)
    expect(overlay.classes()).toContain('z-[80]')
    expect(overlay.classes()).not.toContain('z-50')

    // 清理未决确认
    await wrapper.find('button[aria-label="关闭"]').trigger('click')
    expect(await pending).toBe(false)
  })

  it('UiToastHost 渲染层级为 z-[90] 高于全部弹窗与确认框', async () => {
    const toast = useToast()
    toast.show('保存成功', 'success', 0)

    wrapper = mount(UiToastHost, {
      global: { stubs: { teleport: true } },
    })
    await nextTick()

    const container = wrapper.find('.fixed.inset-x-0')
    expect(container.exists()).toBe(true)
    expect(container.classes()).toContain('z-[90]')
    expect(container.text()).toContain('保存成功')
  })
})
