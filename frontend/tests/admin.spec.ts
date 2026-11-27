import { describe, expect, it } from 'vitest'
import {
  buildCsvWithBom,
  normalizeAdminTab,
  parseEditableOptions,
  sameOptionContent,
  serializeEditableOptions,
  willTriggerAnswerReset,
} from '../utils/admin'

describe('admin CSV export & formula injection defense', () => {
  it('生成带 UTF-8 BOM 的 CSV，正确转义逗号/双引号/换行并拦截 Excel 公式注入前缀', () => {
    const csv = buildCsvWithBom(
      ['日期', '页面路径', '备注'],
      [
        ['2026-11-26', '/chapters/40', '正常,含"引号"\n换行'],
        ['2026-11-26', '=HYPERLINK("http://evil")', -15],
      ],
    )

    expect(csv.startsWith('\uFEFF日期,页面路径,备注\r\n')).toBe(true)
    expect(csv).toContain('"正常,含""引号""\n换行"')
    // 字符串以 =/+/-/@ 开头时自动前置单引号阻断 Excel 公式注入，但合法负数数值不受影响
    expect(csv).toContain('\'=HYPERLINK')
    expect(csv).toContain(',-15')
  })
})

describe('structured question option editor helpers', () => {
  it('单选/多选题解析并序列化结构化键值选项，非选择题返回空字符串', () => {
    const parsed = parseEditableOptions(1, '{"B":"8 bit","A":"4 bit"}')
    expect(parsed).toEqual([
      { key: 'A', text: '4 bit' },
      { key: 'B', text: '8 bit' },
    ])

    const json = serializeEditableOptions(1, [
      { key: 'a', text: ' 4 bit ' },
      { key: 'B', text: '8 bit' },
      { key: 'C', text: '   ' },
    ])
    expect(json).toBe('{"A":"4 bit","B":"8 bit"}')
    expect(serializeEditableOptions(4, parsed)).toBe('')
  })
})

describe('smart answer-reset detector & tab query normalizer', () => {
  const baseQuestion = {
    stem: '原题干',
    optionJson: '{"A":"1","B":"2"}',
    correct: 'B',
    analysis: '原解析',
    questionType: 1,
    blankCount: null,
    score: 2,
    reviewStatus: 'ok' as const,
    qcGrade: 'good',
  }

  it('仅修改题干或润色解析时不触发考生历史作答清理，改答案/选项/分值/转隔离或强制勾选时触发', () => {
    expect(willTriggerAnswerReset(baseQuestion, {
      ...baseQuestion,
      stem: '修正错别字后的题干',
      analysis: '补充详细推导步骤',
    }, false)).toBe(false)

    expect(willTriggerAnswerReset(baseQuestion, {
      ...baseQuestion,
      correct: 'A',
    }, false)).toBe(true)

    expect(willTriggerAnswerReset(baseQuestion, {
      ...baseQuestion,
      reviewStatus: 'quarantined',
    }, false)).toBe(true)

    expect(willTriggerAnswerReset(baseQuestion, baseQuestion, true)).toBe(true)
  })

  it('选项 JSON 仅键序/空白/首尾空格不同视为未变更，不得误清考生记录', () => {
    expect(sameOptionContent('{"B": "2", "A":"1"}', '{"A":"1","B":"2"}')).toBe(true)
    expect(sameOptionContent('{"A":" 1 ","B":"2"}', '{"A":"1","B":"2"}')).toBe(true)
    expect(sameOptionContent('{"A":"1","B":"2"}', '{"A":"1","B":"3"}')).toBe(false)
    expect(sameOptionContent(null, '')).toBe(true)
    expect(sameOptionContent('非法json', '非法json')).toBe(true)

    expect(willTriggerAnswerReset(baseQuestion, {
      ...baseQuestion,
      optionJson: '{"B": "2", "A": "1"}',
      analysis: '只润色解析',
    }, false)).toBe(false)
  })

  it('合法化管理后台 Tab 路由参数', () => {
    expect(normalizeAdminTab('feedback')).toBe('feedback')
    expect(normalizeAdminTab('audit')).toBe('audit')
    expect(normalizeAdminTab('unknown')).toBe('overview')
    expect(normalizeAdminTab(undefined)).toBe('overview')
  })
})
