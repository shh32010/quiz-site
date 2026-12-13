import { expect, test } from '@playwright/test'

const CURRENT_ANNOUNCEMENT_VERSION = '2026-11-20-1'

test.describe('刷题站核心链路 E2E', () => {
  test('首页加载、站内公告弹出与关闭后已读持久化', async ({ page }) => {
    await page.route('**/api/announcement', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          version: '2026-11-02-e2e',
          title: '关于这个刷题站的几句说明',
          subtitle: '测试副标题',
          date: '2026 年 11 月 2 日',
          footnote: '测试底部说明',
          items: [{ tag: '规则', title: '每天 200 题', desc: '测试说明' }],
          history: [{ date: '2026-11-02', text: '测试更新历史' }],
        }),
      })
    })

    await page.goto('/')
    const dialog = page.getByRole('dialog')
    await expect(dialog).toBeVisible({ timeout: 5000 })
    await expect(dialog).toContainText('关于这个刷题站的几句说明')

    await page.getByRole('button', { name: '知道啦，开始学习' }).click()
    await expect(dialog).toBeHidden()

    const seenMarker = await page.evaluate(() => localStorage.getItem('quiz_announcement_daily'))
    expect(seenMarker).toBe('2026-11-02-e2e')
  })

  test('游客模式刷题：单选点击即判分、退出触发登录提示弹窗', async ({ page }) => {
    await page.route('**/api/questions**', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          rows: [
            {
              id: 1001,
              questionType: 1,
              stem: '1 Byte 等于多少 bit？',
              optionJson: JSON.stringify({ A: '4', B: '8', C: '16', D: '32' }),
            },
            {
              id: 1002,
              questionType: 1,
              stem: '二进制 10 对应的十进制是？',
              optionJson: JSON.stringify({ A: '1', B: '2', C: '3', D: '4' }),
            },
          ],
        }),
      })
    })
    await page.route('**/api/questions/*/knowledge', async (route) => {
      await route.fulfill({ status: 200, contentType: 'application/json', body: '[]' })
    })
    await page.route('**/api/guest/answer', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          is_correct: false,
          score_got: 0,
          correct: 'B',
          analysis: '1 字节 = 8 比特。',
        }),
      })
    })

    await page.goto('/practice?mode=chapter&target=40')
    await expect(page.getByText('1 Byte 等于多少 bit？')).toBeVisible()

    // 单选点击错误项 A 立即判分并展示答案解析
    await page.locator('label', { hasText: 'A.' }).click()
    await expect(page.getByText('1 字节 = 8 比特。')).toBeVisible()

    // 游客点击退出按钮弹出保存进度引导
    await page.getByRole('button', { name: /退出/ }).click()
    await expect(page.getByText('登录以记录学习进度')).toBeVisible()
  })

  test('个人页我的反馈回显与联系作者反馈弹窗', async ({ page }) => {
    await page.addInitScript((ver) => {
      localStorage.setItem('quiz_token', 'e2e-mock-token')
      localStorage.setItem('quiz_announcement_daily', ver)
    }, CURRENT_ANNOUNCEMENT_VERSION)
    await page.route('**/api/announcement', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          version: CURRENT_ANNOUNCEMENT_VERSION,
          title: '站内公告',
          subtitle: '',
          date: '2026-11-20',
          footnote: '',
          items: [],
          history: [],
        }),
      })
    })
    await page.route('**/api/auth/me', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ id: 1, username: 'e2e_user', nickname: '测试同学', role: 'user' }),
      })
    })
    await page.route('**/api/feedback/mine', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          rows: [
            {
              id: 88,
              questionId: 354502,
              type: 'analysis',
              content: '解析里进制写反了',
              status: 'handled',
              adminNote: '已修正该题解析，感谢反馈！',
              createdAt: '2026-11-02T12:00:00Z',
            },
          ],
        }),
      })
    })

    await page.goto('/me')
    await expect(page.getByText('我的反馈（1）')).toBeVisible()
    await expect(page.getByText('已修正该题解析，感谢反馈！')).toBeVisible()

    const fab = page.getByRole('button', { name: '联系作者，提交反馈' })
    await expect(fab).toBeVisible()
    await fab.click()
    await expect(page.getByRole('dialog')).toBeVisible()
  })

  test('结构化讲义页 S1-1：统一新版视图、四色图例、搜索高亮与移动端无横向溢出', async ({ page }) => {
    // 离线模式下 SSR 数据由 e2e/mock-api.mjs 提供；线上模式下直读真实 S1-1 节点
    await page.addInitScript((ver) => {
      localStorage.setItem('quiz_announcement_daily', ver)
    }, CURRENT_ANNOUNCEMENT_VERSION)
    await page.route('**/api/announcement', async (route) => {
      await route.fulfill({ status: 200, contentType: 'application/json', body: 'null' })
    })

    await page.goto('/knowledge/section/238?hl=main')
    await expect(page.getByText('结构化讲义')).toBeVisible()
    await expect(page.getByText('精编讲义 v2').first()).toBeVisible()
    await expect(page.getByText('图例：')).toBeVisible()
    await expect(page.getByText('查看旧版卡片')).toHaveCount(0)
    await expect(page.getByText('已高亮搜索词')).toBeVisible()

    // 验证全页无横向溢出（360px 移动端宽表自动转为纵向卡片）
    const overflow = await page.evaluate(() =>
      document.documentElement.scrollWidth > document.documentElement.clientWidth,
    )
    expect(overflow).toBe(false)
  })

  test('动态路由非法参数、不存在资源返回真实 404，上游故障返回 503', async ({ page }) => {
    const invalidParamResp = await page.goto('/papers/not-a-number')
    expect(invalidParamResp?.status()).toBe(404)

    const overflowParamResp = await page.goto('/papers/999999999999')
    expect(overflowParamResp?.status()).toBe(404)

    const missingPaperResp = await page.goto('/papers/999999999')
    expect(missingPaperResp?.status()).toBe(404)
    await expect(page.getByText('试卷不存在。')).toBeVisible()

    if (!process.env.PLAYWRIGHT_BASE_URL) {
      const upstreamFailResp = await page.goto('/papers/500000')
      expect(upstreamFailResp?.status()).toBe(503)
      await expect(page.getByText('服务暂时繁忙，请稍后刷新重试。')).toBeVisible()
    }
  })

  test('章节随机卷计时到点只提醒不强制交卷（含超时恢复）', async ({ page }) => {
    await page.addInitScript((ver) => {
      localStorage.setItem('quiz_token', 'e2e-mock-token')
      localStorage.setItem('quiz_announcement_daily', ver)
    }, CURRENT_ANNOUNCEMENT_VERSION)
    let finishCalled = false
    await page.route('**/api/announcement', async (route) => {
      await route.fulfill({ status: 200, contentType: 'application/json', body: 'null' })
    })
    await page.route('**/api/auth/me', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ id: 1, username: 'e2e_user', nickname: '测试同学', role: 'user' }),
      })
    })
    await page.route('**/api/practice/9001/status', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          startedAt: '2026-11-13T09:00:00Z',
          finished: false,
          mode: 'chapter_random',
          limitSec: 120,
          // 留出 4 秒缓冲应对 CI 双视口并发水合耗时，避免跳秒偶发抖动
          elapsedSec: 116,
          remainingSec: 4,
          overtimeSec: 0,
          expired: false,
          autoSubmit: false,
        }),
      })
    })
    await page.route('**/api/practice/9001/sheet', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ total: 2, answered: 0, remaining: 2, rows: [] }),
      })
    })
    await page.route('**/api/practice/9001/next', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          kind: 'question',
          question: {
            id: 5001,
            questionType: 1,
            stem: '下列哪个属于线性结构？',
            optionJson: JSON.stringify({ A: '栈', B: '树', C: '图', D: '集合' }),
            score: 2,
            itemOrder: 1,
            total: 2,
          },
        }),
      })
    })
    await page.route('**/api/questions/*/knowledge', async (route) => {
      await route.fulfill({ status: 200, contentType: 'application/json', body: '[]' })
    })
    await page.route('**/api/favorites/*', async (route) => {
      await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ favorited: false }) })
    })
    await page.route('**/api/practice/9001/finish', async (route) => {
      finishCalled = true
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ score: 0, total_score: 4, correct_count: 0, question_count: 2 }),
      })
    })

    await page.goto('/practice?session=9001')
    await expect(page.getByText('章节随机卷')).toBeVisible()
    await expect(page.getByText(/⏱ 0:0[1-4]/)).toBeVisible()

    // 等待超过 4 秒进入超时正计时：出现常驻提醒 + Toast，顶栏切为 已超时 +，绝不自动交卷
    await expect(page.getByText(/⏱ 已超时 \+0:0[012]/)).toBeVisible({ timeout: 8000 })
    await expect(page.getByRole('status')).toContainText('建议用时已到（仅提醒不强制交卷）')
    await expect(page.getByRole('button', { name: '建议用时已到，可继续作答并在完成后手动交卷' })).toBeVisible()
    await expect(page.getByText('下列哪个属于线性结构？')).toBeVisible()
    expect(finishCalled).toBe(false)

    const overflow = await page.evaluate(() =>
      document.documentElement.scrollWidth > document.documentElement.clientWidth,
    )
    expect(overflow).toBe(false)
  })

  test('管理后台工作台：中文大盘、反馈展开原题与快修弹窗、用户免限管控及移动端无溢出', async ({ page }) => {
    await page.addInitScript((ver) => {
      localStorage.setItem('quiz_token', 'e2e-admin-token')
      localStorage.setItem('quiz_announcement_daily', ver)
    }, CURRENT_ANNOUNCEMENT_VERSION)

    await page.route('**/api/announcement', async (route) => {
      await route.fulfill({ status: 200, contentType: 'application/json', body: 'null' })
    })
    await page.route('**/api/auth/me', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ id: '00000000-0000-0000-0000-000000000001', username: 'admin_e2e', role: 'admin' }),
      })
    })
    await page.route('**/api/feedback/mine', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ rows: [] }),
      })
    })
    await page.route('**/api/admin/stats', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          users: 128,
          usersUnlimited: 5,
          usersDisabled: 1,
          usersActiveToday: 19,
          sessions: 640,
          answers: 18500,
          answersToday: 420,
          wrongPending: 95,
          feedbackPending: 2,
          resetPending: 1,
          activeQuestions: 44323,
          quarantinedQuestions: 2784,
          aiCallsToday: 36,
          aiCacheEntries: 1240,
        }),
      })
    })
    await page.route('**/api/admin/visits**', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          days: 7,
          summary: { pv: 1560, uv: 312, mobilePv: 680 },
          daily: [{ date: '2026-11-26', day: '11-26', pv: 260, uv: 65 }],
          learningDaily: [{ date: '2026-11-26', day: '11-26', registrations: 4, answers: 420, aiCalls: 36 }],
          top: [{ path: '/practice', pv: 620, uv: 180 }],
          referrers: [{ referrer: '直接访问', pv: 980, uv: 210 }],
        }),
      })
    })
    await page.route('**/api/admin/feedback**', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          total: 1,
          page: 1,
          size: 30,
          rows: [
            {
              id: 89,
              questionId: 354502,
              type: 'answer',
              content: '解析第二段里的十进制结果写成了 15，应该是 16',
              status: 'open',
              createdAt: '2026-11-26T08:00:00Z',
              username: 'stu_zhang',
              stemPreview: '二进制 10000 对应的十进制整数是多少？',
              questionType: 1,
              reviewStatus: 'ok',
              isGolden: false,
              questionFeedbackCount: 2,
              openSameQuestionCount: 2,
            },
          ],
        }),
      })
    })
    await page.route('**/api/admin/questions/354502', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          question: {
            id: 354502,
            subjectId: 4,
            chapterId: 40,
            chapterCode: 'A1',
            chapterName: '计算机基础知识',
            questionType: 1,
            stem: '二进制 10000 对应的十进制整数是多少？',
            optionJson: JSON.stringify({ A: '8', B: '15', C: '16', D: '32' }),
            correct: 'C',
            analysis: '按权展开计算：$2^4 = 16$。',
            score: 2,
            blankCount: null,
            reviewStatus: 'ok',
            qcGrade: 'ok',
            isGolden: false,
            imageUrls: null,
          },
          kps: [{ id: 11, title: '进位计数制转换' }],
          aiCaches: [],
          audits: [],
          answerStats: { attempts: 50, wrongCount: 6, wrongPct: 12 },
        }),
      })
    })
    await page.route('**/api/admin/password-resets**', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ rows: [] }),
      })
    })
    await page.route('**/api/admin/users**', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          total: 1,
          page: 1,
          size: 30,
          rows: [
            {
              id: '00000000-0000-0000-0000-000000000002',
              username: 'stu_zhang',
              role: 'user',
              disabled: false,
              email: 'zhang@example.com',
              emailVerified: true,
              createdAt: '2026-11-01T08:00:00Z',
              lastLoginAt: '2026-11-26T09:00:00Z',
              lastIp: '127.0.0.1',
              sessions: 12,
              answers: 360,
              todayAnswers: 45,
              todayAiUsed: 3,
            },
          ],
        }),
      })
    })

    await page.goto('/admin')
    await expect(page.getByRole('heading', { name: '管理后台工作台' })).toBeVisible()
    await expect(page.getByText('待处理报错 2')).toBeVisible()
    await expect(page.getByText('注册用户总数')).toBeVisible()
    await expect(page.getByText('44,323')).toBeVisible()

    // 切换至「反馈与巡检」，原地展开原题并唤起在线快修弹窗
    await page.getByRole('tab', { name: /反馈与巡检/ }).click()
    await expect(page.getByText('解析第二段里的十进制结果写成了 15，应该是 16')).toBeVisible()
    await page.getByRole('button', { name: '展开原题' }).click()
    await expect(page.getByText('当前标准答案：')).toBeVisible()

    await page.getByRole('button', { name: '在线快修' }).click()
    const editorDialog = page.getByRole('dialog')
    await expect(editorDialog).toBeVisible()
    await expect(editorDialog).toContainText('题目详情与快修 · #354502')
    await expect(editorDialog).toContainText('无损润色模式')
    await editorDialog.getByRole('button', { name: '取消' }).click()
    await expect(editorDialog).toBeHidden()

    // 切换至「用户与工单」，验证免限角色授权与管控入口渲染且移动端无横向溢出
    await page.getByRole('tab', { name: /用户与工单/ }).click()
    await expect(page.getByText('用户管理与角色授权（共 1 人）')).toBeVisible()
    await expect(page.getByRole('button', { name: '设为免限' }).first()).toBeVisible()

    const overflow = await page.evaluate(() =>
      document.documentElement.scrollWidth > document.documentElement.clientWidth,
    )
    expect(overflow).toBe(false)
  })

  test('管理后台权限守卫：普通用户访问 /admin 自动重定向至首页', async ({ page }) => {
    await page.addInitScript((ver) => {
      localStorage.setItem('quiz_token', 'e2e-normal-user-token')
      localStorage.setItem('quiz_announcement_daily', ver)
    }, CURRENT_ANNOUNCEMENT_VERSION)

    await page.route('**/api/announcement', async (route) => {
      await route.fulfill({ status: 200, contentType: 'application/json', body: 'null' })
    })
    await page.route('**/api/auth/me', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ id: '00000000-0000-0000-0000-000000000009', username: 'normal_stu', role: 'user' }),
      })
    })

    await page.goto('/admin')
    await expect(page).toHaveURL(/\/$/)
    await expect(page.getByRole('heading', { name: '管理后台工作台' })).toBeHidden()
  })

  test('管理后台写操作闭环：快修保存、金标锁定、填空分号校验、反馈结单、用户免限与审计回滚', async ({ page }) => {
    let feedbackLoads = 0
    const captured = {
      put354502Body: null as Record<string, unknown> | null,
      put354503Calls: 0,
      feedbackResolveBody: null as Record<string, unknown> | null,
      userRoleBody: null as Record<string, unknown> | null,
      rollback501Called: false,
    }

    await page.addInitScript((ver) => {
      localStorage.setItem('quiz_token', 'e2e-admin-token')
      localStorage.setItem('quiz_announcement_daily', ver)
    }, CURRENT_ANNOUNCEMENT_VERSION)

    await page.route('**/api/announcement', async (route) => {
      await route.fulfill({ status: 200, contentType: 'application/json', body: 'null' })
    })
    await page.route('**/api/auth/me', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ id: '00000000-0000-0000-0000-000000000001', username: 'admin_e2e', role: 'admin' }),
      })
    })
    await page.route('**/api/feedback/mine', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ rows: [] }),
      })
    })
    await page.route('**/api/admin/stats', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          users: 128, usersUnlimited: 5, usersDisabled: 1, usersActiveToday: 19,
          sessions: 640, answers: 18500, answersToday: 420, wrongPending: 95,
          feedbackPending: 1, resetPending: 0, activeQuestions: 44323,
          quarantinedQuestions: 2784, aiCallsToday: 36, aiCacheEntries: 1240,
        }),
      })
    })
    await page.route('**/api/admin/visits**', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          days: 7,
          summary: { pv: 100, uv: 30, mobilePv: 40 },
          daily: [{ date: '2026-12-10', day: '12-10', pv: 100, uv: 30 }],
          learningDaily: [{ date: '2026-12-10', day: '12-10', registrations: 2, answers: 120, aiCalls: 5 }],
          top: [{ path: '/practice', pv: 60, uv: 20 }],
          referrers: [{ referrer: '直接访问', pv: 80, uv: 25 }],
        }),
      })
    })
    await page.route('**/api/admin/feedback**', async (route) => {
      feedbackLoads += 1
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          total: 1, page: 1, size: 30,
          rows: [{
            id: 89, questionId: 354502, type: 'answer',
            content: '解析需要补充计算步骤', status: 'open', createdAt: '2026-12-10T08:00:00Z',
            username: 'stu_zhang', stemPreview: '二进制 10000 对应的十进制整数是多少？',
            questionType: 1, reviewStatus: 'ok', isGolden: false,
            questionFeedbackCount: 1, openSameQuestionCount: 1,
          }],
        }),
      })
    })
    // 具体子路径必须后注册，避免被上面通配路由按 Playwright LIFO 优先级抢先截获
    await page.route('**/api/admin/feedback/89/resolve', async (route) => {
      captured.feedbackResolveBody = route.request().postDataJSON() as Record<string, unknown>
      await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ ok: true, updated: 1, affected: 1 }) })
    })
    await page.route('**/api/admin/questions/354502', async (route) => {
      if (route.request().method() === 'PUT') {
        captured.put354502Body = route.request().postDataJSON() as Record<string, unknown>
        await route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({ ok: true, judgeChanged: true, answersCleared: 1, wrongCleared: 0, sessionsRecalculated: 1 }),
        })
        return
      }
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          question: {
            id: 354502, subjectId: 4, chapterId: 40, chapterCode: 'A1', chapterName: '计算机基础知识',
            questionType: 1, stem: '二进制 10000 对应的十进制整数是多少？',
            optionJson: JSON.stringify({ A: '8', B: '15', C: '16', D: '32' }),
            correct: 'C', analysis: '按权展开计算：$2^4 = 16$。',
            score: 2, blankCount: null, reviewStatus: 'ok', qcGrade: 'ok', isGolden: false, imageUrls: null,
          },
          kps: [], aiCaches: [], audits: [],
          answerStats: { attempts: 50, wrongCount: 6, wrongPct: 12 },
        }),
      })
    })
    await page.route('**/api/admin/questions/100001', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          question: {
            id: 100001, subjectId: 4, chapterId: 40, chapterCode: 'A1', chapterName: '计算机基础知识',
            questionType: 1, stem: '金标基准单选题示例？',
            optionJson: JSON.stringify({ A: '对', B: '错' }),
            correct: 'A', analysis: '金标基准解析',
            score: 2, blankCount: null, reviewStatus: 'ok', qcGrade: 'good', isGolden: true, imageUrls: null,
          },
          kps: [], aiCaches: [], audits: [],
          answerStats: { attempts: 100, wrongCount: 5, wrongPct: 5 },
        }),
      })
    })
    await page.route('**/api/admin/questions/354503', async (route) => {
      if (route.request().method() === 'PUT') {
        captured.put354503Calls += 1
        await route.fulfill({ status: 400, contentType: 'application/json', body: JSON.stringify({ message: '不应触发' }) })
        return
      }
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          question: {
            id: 354503, subjectId: 4, chapterId: 40, chapterCode: 'A1', chapterName: '计算机基础知识',
            questionType: 4, stem: '请写出两个二进制特征：___ 与 ___。',
            optionJson: null, correct: '甲；乙', analysis: '两个空以中文分号分隔',
            score: 2, blankCount: 2, reviewStatus: 'ok', qcGrade: 'ok', isGolden: false, imageUrls: null,
          },
          kps: [], aiCaches: [], audits: [],
          answerStats: { attempts: 20, wrongCount: 4, wrongPct: 20 },
        }),
      })
    })
    await page.route('**/api/admin/questions/rollback/501', async (route) => {
      captured.rollback501Called = true
      await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ ok: true }) })
    })
    await page.route('**/api/admin/password-resets**', async (route) => {
      await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ rows: [] }) })
    })
    await page.route('**/api/admin/users**', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          total: 1, page: 1, size: 30,
          rows: [{
            id: '00000000-0000-0000-0000-000000000002', username: 'stu_zhang',
            role: 'user', disabled: false, email: 'zhang@example.com', emailVerified: true,
            createdAt: '2026-11-01T08:00:00Z', lastLoginAt: '2026-12-10T09:00:00Z',
            lastIp: '127.0.0.1', sessions: 12, answers: 360, todayAnswers: 45, todayAiUsed: 3,
          }],
        }),
      })
    })
    // 具体子路径必须后注册，避免被 **/api/admin/users** 抢先截获
    await page.route('**/api/admin/users/*/role', async (route) => {
      captured.userRoleBody = route.request().postDataJSON() as Record<string, unknown>
      await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ ok: true }) })
    })
    await page.route('**/api/admin/audit-logs**', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          total: 1, page: 1, size: 30,
          rows: [{
            id: 501, adminId: '00000000-0000-0000-0000-000000000001', adminUsername: 'admin_e2e',
            action: 'question.update', targetType: 'question', targetId: '354502',
            summary: '在线快修题目 #354502（状态=ok，仅文本润色）',
            beforeJson: '{"correct":"C","analysis":"旧解析文本"}',
            afterJson: '{"correct":"C","analysis":"新解析文本"}',
            createdAt: '2026-12-10T09:30:00Z',
          }],
        }),
      })
    })

    // 先访问 /me 让全局 UiConfirmHost 提前 Teleport 到 <body>，再经 SPA 跳转进入 /admin，
    // 验证后挂载的 AdminQuestionEditorModal 不会因 DOM 顺序/z-index 同级遮挡二次确认框
    await page.goto('/me')
    const adminEntry = page.locator('main a[href="/admin"]')
    await expect(adminEntry).toBeVisible()
    await adminEntry.click()
    await expect(page.getByRole('heading', { name: '管理后台工作台' })).toBeVisible()

    // 1. 切换「反馈与巡检」：修改分值 + 解析触发判分重算确认框并完成 PUT
    await page.getByRole('tab', { name: /反馈与巡检/ }).click()
    await expect(page.getByText('解析需要补充计算步骤')).toBeVisible()
    const loadsBeforeSave = feedbackLoads
    await page.getByRole('button', { name: '在线快修' }).click()
    const editorDialog = page.getByRole('dialog', { name: /题目详情与快修/ })
    await expect(editorDialog).toBeVisible()
    await editorDialog.getByLabel(/分值/).fill('3')
    await editorDialog.getByLabel(/题目解析/).fill('按权展开计算：$2^4 = 16$（已校对）。')
    await editorDialog.getByRole('button', { name: '保存修改并刷新缓存' }).click()
    const judgeConfirm = page.getByRole('dialog', { name: '确认修改判分字段并重算记录' })
    await expect(judgeConfirm).toBeVisible()
    await judgeConfirm.getByRole('button', { name: '确认保存并重算' }).click()
    await expect.poll(() => captured.put354502Body).not.toBeNull()
    expect(captured.put354502Body?.score).toBe(3)
    expect(captured.put354502Body?.analysis).toBe('按权展开计算：$2^4 = 16$（已校对）。')
    await expect.poll(() => feedbackLoads).toBeGreaterThan(loadsBeforeSave)
    await editorDialog.getByRole('button', { name: '关闭' }).click()
    await expect(editorDialog).toBeHidden()

    // 2. 反馈结单
    await page.getByPlaceholder('填写回复备注（考生可在「我的 → 我的反馈」中看到）').fill('已核实并补充解析步骤')
    await page.getByRole('button', { name: '标记已处理' }).click()
    await expect.poll(() => captured.feedbackResolveBody).not.toBeNull()
    expect(captured.feedbackResolveBody?.status).toBe('handled')

    // 3. 快捷题号直达金标保护题：只读展示且无保存按钮
    const quickInput = page.getByPlaceholder('输入题号直达查题/快修…')
    await quickInput.fill('100001')
    await page.getByRole('button', { name: '直达题目' }).click()
    const goldDialog = page.getByRole('dialog', { name: /#100001/ })
    await expect(goldDialog).toContainText('金标保护题（禁止在线修改）')
    await expect(goldDialog).toContainText('trg_protect_gold_question')
    await expect(goldDialog.getByRole('button', { name: '保存修改并刷新缓存' })).toHaveCount(0)
    await goldDialog.getByRole('button', { name: '关闭' }).click()
    await expect(goldDialog).toBeHidden()

    // 4. 多空填空分号前端防呆拦截（不允许换行分隔而不发 PUT）
    await quickInput.fill('354503')
    await page.getByRole('button', { name: '直达题目' }).click()
    const blankDialog = page.getByRole('dialog', { name: /#354503/ })
    await expect(blankDialog).toBeVisible()
    await blankDialog.locator('div:has(> span:has-text("标准答案")) textarea').fill('甲\n乙')
    await blankDialog.getByRole('button', { name: '保存修改并刷新缓存' }).click()
    await expect(blankDialog).toContainText('多空填空题标准答案请使用中文分号 ； 分隔，不要用换行')
    expect(captured.put354503Calls).toBe(0)
    await blankDialog.getByRole('button', { name: '关闭' }).click()
    await expect(blankDialog).toBeHidden()

    // 5. 「用户与工单」：切换为免限角色并确认弹窗
    await page.getByRole('tab', { name: /用户与工单/ }).click()
    await page.locator('button:visible', { hasText: '设为免限' }).click()
    const roleConfirm = page.getByRole('dialog', { name: '修改用户角色' })
    await expect(roleConfirm).toBeVisible()
    await roleConfirm.getByRole('button', { name: '确认切换' }).click()
    await expect.poll(() => captured.userRoleBody).not.toBeNull()
    expect(captured.userRoleBody?.role).toBe('unlimited')

    // 6. 「操作审计」：展开前后快照并执行回滚
    await page.getByRole('tab', { name: /操作审计/ }).click()
    await expect(page.getByText('在线快修题目 #354502')).toBeVisible()
    await page.getByRole('button', { name: '前后快照' }).click()
    await expect(page.getByText('旧解析文本')).toBeVisible()
    await page.getByRole('button', { name: '回滚到此修改前' }).click()
    const rollbackConfirm = page.getByRole('dialog', { name: '回滚题目修改' })
    await expect(rollbackConfirm).toBeVisible()
    await rollbackConfirm.getByRole('button', { name: '确认回滚' }).click()
    await expect.poll(() => captured.rollback501Called).toBe(true)

    const overflow = await page.evaluate(() =>
      document.documentElement.scrollWidth > document.documentElement.clientWidth,
    )
    expect(overflow).toBe(false)
  })
})
