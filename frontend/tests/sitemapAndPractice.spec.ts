import { describe, expect, it } from 'vitest'
import { buildSitemapFromSettled, escapeSitemapXml } from '../utils/sitemap'
import { safeRedirect } from '../utils/auth'
import { isPositiveIntParam } from '../utils/route'

describe('sitemap resilience, XML escaping and practice route guards', () => {
  it('sitemap 在部分上游接口失败时仍保留已成功路径并标记降级', () => {
    const { xml, degraded } = buildSitemapFromSettled({
      chapters: {
        status: 'fulfilled',
        value: [
          {
            id: 40,
            questionCount: 10,
            children: [
              { id: -100040, questionCount: 2 },
              { id: 41, questionCount: 0 },
              { id: 42, questionCount: 5 },
            ],
          },
        ],
      },
      papers: {
        status: 'rejected',
        reason: new Error('papers timeout'),
      },
      knowledge: {
        status: 'fulfilled',
        value: [
          {
            id: 1,
            code: 'A1',
            level: 1,
            kpCount: 4,
            children: [
              { id: 2, code: 'A1-1', level: 2, kpCount: 4 },
              { id: 3, code: 'A1-2', level: 2, kpCount: 0 },
            ],
          },
        ],
      },
    })

    expect(degraded).toBe(true)
    expect(xml).toContain('<loc>https://quiz.teacher-wishes.asia/chapters/40</loc>')
    expect(xml).toContain('<loc>https://quiz.teacher-wishes.asia/chapters/42</loc>')
    expect(xml).not.toContain('/chapters/-100040')
    expect(xml).not.toContain('/chapters/41')
    expect(xml).toContain('<loc>https://quiz.teacher-wishes.asia/knowledge/course/A</loc>')
    expect(xml).toContain('<loc>https://quiz.teacher-wishes.asia/knowledge/section/2</loc>')
    expect(xml).not.toContain('/knowledge/section/3')
  })

  it('sitemap 全部成功时返回非降级标记并正确转义 XML 特殊字符', () => {
    expect(escapeSitemapXml(`https://example.com/?a=1&b='2'"3"<4>`)).toBe(
      'https://example.com/?a=1&amp;b=&apos;2&apos;&quot;3&quot;&lt;4&gt;',
    )

    const { xml, degraded } = buildSitemapFromSettled({
      chapters: { status: 'fulfilled', value: [] },
      papers: { status: 'fulfilled', value: [{ id: 280 }, { id: 0 }] },
      knowledge: { status: 'fulfilled', value: [] },
    })

    expect(degraded).toBe(false)
    expect(xml).toContain('<loc>https://quiz.teacher-wishes.asia/papers/280</loc>')
    expect(xml).not.toContain('/papers/0')
  })

  it('practice session 参数校验与离开页 safeRedirect 守卫拦阻非法与外跳输入', () => {
    expect(isPositiveIntParam('123')).toBe(true)
    expect(isPositiveIntParam('abc')).toBe(false)
    expect(isPositiveIntParam('0')).toBe(false)
    expect(isPositiveIntParam('-1')).toBe(false)
    expect(isPositiveIntParam(null)).toBe(false)

    expect(safeRedirect('/knowledge/section/12#kp-3')).toBe('/knowledge/section/12#kp-3')
    expect(safeRedirect('https://evil.example/phish')).toBe('/')
    expect(safeRedirect('//evil.example/phish')).toBe('/')
    expect(safeRedirect('/chapters\\evil')).toBe('/')
    expect(safeRedirect('/chapters\nLocation: evil')).toBe('/')
    expect(safeRedirect('/login?next=/')).toBe('/')
  })
})
