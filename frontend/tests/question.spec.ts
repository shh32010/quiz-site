import { describe, expect, it } from 'vitest'
import { parseQuestionOptions, resolveKnowledgeHref } from '../utils/question'

describe('question utils', () => {
  it('判断题没有选项时用 A/B', () => {
    expect(parseQuestionOptions(3, null)).toEqual([['A', '正确'], ['B', '错误']])
  })

  it('单选题正常解析并排序', () => {
    expect(parseQuestionOptions(1, '{"B":"错误","A":"正确"}')).toEqual([
      ['A', '正确'],
      ['B', '错误'],
    ])
  })

  it('选项 JSON 损坏时单选题回退为 A/B', () => {
    expect(parseQuestionOptions(1, '{bad json')).toEqual([['A', '正确'], ['B', '错误']])
  })

  it('填空题没有选项', () => {
    expect(parseQuestionOptions(4, null)).toEqual([])
  })

  it('按考纲 L3/L2/L1 层级生成精确讲义跳转地址，避免二级节和一级章触发 404', () => {
    // L3 三级考点：定位至二级节页面内对应锚点
    expect(resolveKnowledgeHref({ sectionId: 238, nodeId: 239, courseCode: 'S1' }))
      .toBe('/knowledge/section/238#group-239')

    // L2 二级节直属综合题：直接进入该二级节讲义页（无锚点，不误拿一级章做 sectionId）
    expect(resolveKnowledgeHref({ sectionId: 238, nodeId: null, courseCode: 'S1' }))
      .toBe('/knowledge/section/238')

    // L1 一级章直属题：按理论 A/B 或技能 S1~S6 进入对应课程目录页
    expect(resolveKnowledgeHref({ sectionId: null, nodeId: null, courseCode: 'A', nodeCode: 'A1' }))
      .toBe('/knowledge/course/A')
    expect(resolveKnowledgeHref({ sectionId: null, nodeId: null, nodeCode: 'B3' }))
      .toBe('/knowledge/course/B')
    expect(resolveKnowledgeHref({ sectionId: null, nodeId: null, nodeCode: 'S2' }))
      .toBe('/knowledge/course/S2')

    // 兜底：无有效章节信息时退回知识库总入口
    expect(resolveKnowledgeHref({})).toBe('/knowledge')
  })
})
