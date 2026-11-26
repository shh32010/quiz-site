import { describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import PracticeOptionGroup from '../components/PracticeOptionGroup.vue'

describe('PracticeOptionGroup 选项渲染与安全边界', () => {
  it('在组件内部对原始选项文本执行公式渲染与 HTML 转义，阻断裸标签注入', () => {
    const wrapper = mount(PracticeOptionGroup, {
      props: {
        questionType: 1,
        choiceOptions: [
          ['A', '时间复杂度为 $O(n^2)$'],
          ['B', '<img src=x onerror=alert(1)>恶意选项'],
        ],
        answer: '',
        multi: [],
        fill: '',
        hasFeedback: false,
        correctKeys: [],
      },
    })

    const html = wrapper.html()
    expect(html).toContain('katex')
    expect(html).not.toContain('<img')
    expect(html).toContain('&lt;img src=x onerror=alert(1)&gt;恶意选项')
  })
})
