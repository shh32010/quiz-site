<script setup lang="ts">
// 刷题页：/practice?mode=chapter|paper|course|kp|wrong|single&target=X
//          或 /practice?session=ID
// 未登录 = 游客模式：可试做，判分不落库、不进错题本
import { MODE_LABEL, TYPE_LABEL } from '~/utils/constants'
import { resolveKnowledgeHref } from '~/utils/question'
import { hasActiveOverlay } from '~/composables/useOverlayScrollLock'
import { safeRedirect } from '~/utils/auth'
import { isPositiveIntParam } from '~/utils/route'
import {
  derivePracticeTimerState,
  formatPracticeTimerText,
  getPrimaryLabel,
  shouldAutoNext,
  shouldInstantSubmitChoice,
} from '~/utils/practice'

definePageMeta({ layout: 'immersive' })
useHead({ title: '刷题' })

const api = useApi()
const route = useRoute()
const router = useRouter()
const toast = useToast()

const sessionId = ref<number | null>(null)
const guest = ref(false)
const guestRows = ref<any[]>([])
const guestIdx = ref(0)
const guestState = ref<Record<number, { feedback: any; review: any; answer: string; multi: string[]; fill: string }>>({})

const mode = ref('')
const question = ref<any>(null)
const total = ref(0)
const answer = ref('')
const multi = ref<string[]>([])
const fill = ref('')
const feedback = ref<any>(null)
const review = ref<any>(null)
const finished = ref<any>(null)
const loading = ref(true)
const error = ref('')
const quotaExceeded = ref(false)
const quotaApplyOpen = ref(false)
const quotaApplyText = '申请免限：今日做题已达 200 题上限，希望继续练习。'
const notice = ref('')
const submitting = ref(false)
const navigating = ref(false)
const favorited = ref(false)
const relatedKps = ref<any[]>([])
const answerBox = ref<HTMLTextAreaElement | null>(null)
const ai = ref<{ loading: boolean; content: string; err: string }>({ loading: false, content: '', err: '' })
const variant = ref<{ loading: boolean; content: string; err: string }>({ loading: false, content: '', err: '' })

const timerLimitSec = ref(0)
const remain = ref(-1)
const overtimeSec = ref(0)
const isOvertime = ref(false)
const overtimeNotice = ref('')
let overtimeAlerted = false
let timer: ReturnType<typeof setInterval> | null = null
let advanceTimer: ReturnType<typeof setTimeout> | null = null
let disposed = false

const sheetOpen = ref(false)
const guestSaveOpen = ref(false)
const guestSavePrompted = ref(false)
const finishOpen = ref(false)
const helpOpen = ref(false)
const lightboxOpen = ref(false)
const lightboxIndex = ref(0)
const advancePending = ref(false)
const sheet = ref<{ total: number; answered: number; remaining: number; rows: any[] }>({
  total: 0, answered: 0, remaining: 0, rows: [],
})
const finishInfo = ref({ unanswered: 0, firstUnanswered: 1 })

/** 答题卡按题型分组：判断 → 单选 → 多选 → 填空 → 综合（按会话实际顺序） */
const sheetGroups = computed(() => {
  const rows = sheet.value.rows ?? []
  const groups = new Map<number, any[]>()
  for (const row of rows) {
    const t = Number(row.questionType)
    if (!groups.has(t)) groups.set(t, [])
    groups.get(t)!.push(row)
  }
  const present = new Set(rows.map(r => Number(r.questionType)))
  // 理论：单选→多选→判断→填空；实操：单选→判断→填空→综合
  const order = present.has(5) && !present.has(2) ? [1, 3, 4, 5] : [1, 2, 3, 4, 5]
  return [...groups.entries()]
    .sort((a, b) => {
      const ai = order.indexOf(a[0])
      const bi = order.indexOf(b[0])
      return (ai < 0 ? 99 : ai) - (bi < 0 ? 99 : bi)
    })
    .map(([type, list]) => ({
      type,
      rows: list,
      total: list.length,
      answered: list.filter(r => r.answered).length,
    }))
})
const sheetPct = computed(() =>
  sheet.value.total > 0 ? Math.round(sheet.value.answered / sheet.value.total * 100) : 0)
const sheetCorrect = computed(() =>
  (sheet.value.rows ?? []).filter(r => r.answered && r.isCorrect).length)
const sheetWrong = computed(() =>
  (sheet.value.rows ?? []).filter(r => r.answered && !r.isCorrect).length)

const modeLabel = computed(() => MODE_LABEL[mode.value] ?? '刷题')
const isSingle = computed(() => mode.value === 'single')
const instantChoice = computed(() => shouldInstantSubmitChoice(mode.value))
const canAutoNext = computed(() => shouldAutoNext(mode.value, total.value))
const currentOrder = computed(() => Number(question.value?.itemOrder ?? 1))
const isLast = computed(() => Boolean(question.value) && currentOrder.value >= total.value)
const progressPercent = computed(() => total.value ? Math.min(100, Math.round(currentOrder.value / total.value * 100)) : 0)
const remainText = computed(() => formatPracticeTimerText({
  limitSec: timerLimitSec.value,
  remainingSec: remain.value,
  overtimeSec: overtimeSec.value,
  isOvertime: isOvertime.value,
}))
const options = computed<[string, string][]>(() => {
  try {
    return (Object.entries(JSON.parse(question.value?.optionJson || '{}')) as [string, string][])
      .map(([k, v]) => [k, String(v ?? '')] as [string, string])
      // 题库源数据存在 A,C,B,D 的 JSON 键顺序；展示统一按字母排序，答案仍按原键判分
      .sort(([a], [b]) => a.localeCompare(b, 'en', { numeric: true }))
  } catch { return [] }
})
// 判断题没有 optionJson 时用 A/B 表示对/错；单选异常缺项时也至少可点
const choiceOptions = computed<[string, string][]>(() => {
  if (options.value.length) return options.value
  if (question.value?.questionType === 1 || question.value?.questionType === 3) {
    return [['A', '正确'], ['B', '错误']]
  }
  return []
})
const images = computed<string[]>(() => {
  const raw = question.value?.imageUrls || question.value?.imageUrl || ''
  return String(raw).split(',').map(s => s.trim()).filter(Boolean)
})
const hasAnswer = computed(() => {
  if (!question.value) return false
  if (question.value.questionType === 2) return multi.value.length > 0
  if (question.value.questionType === 4 || question.value.questionType === 5) return Boolean(fill.value.trim())
  return Boolean(answer.value)
})
const correctKeys = computed<string[]>(() => {
  const raw = String(review.value?.correct ?? '')
  return raw.toUpperCase().match(/[A-H]/g) ?? []
})
const primaryLabel = computed(() => getPrimaryLabel({
  submitting: submitting.value,
  hasFeedback: Boolean(feedback.value),
  hasAnswer: hasAnswer.value,
  mode: mode.value,
  isSingle: isSingle.value,
  isLast: isLast.value,
}))

function clearAdvance() {
  if (advanceTimer) { clearTimeout(advanceTimer); advanceTimer = null }
  advancePending.value = false
}

function resetAnswer() {
  answer.value = ''; multi.value = []; fill.value = ''
  feedback.value = null; review.value = null
  lightboxOpen.value = false
  clearAdvance()
  ai.value = { loading: false, content: '', err: '' }
  variant.value = { loading: false, content: '', err: '' }
}

function applyQuestion(q: any, forceUnanswered = false) {
  resetAnswer()
  question.value = q
  total.value = Number(q.total ?? total.value)
  // /next 返回的是“本会话已答总数”，不是当前题是否已答；只有 item 的布尔 true 才加载复盘
  if (!forceUnanswered && q.answered === true) {
    feedback.value = { is_correct: q.isCorrect, score_got: q.scoreGot, max_score: q.score }
    const raw = q.userAnswer ?? ''
    if (q.questionType === 2) multi.value = raw ? String(raw).split(',') : []
    else if (q.questionType === 4 || q.questionType === 5) fill.value = String(raw)
    else answer.value = String(raw)
    loadReview(q.id)
  }
}

function showGuest(i: number) {
  if (i < 0) return
  if (i >= guestRows.value.length) {
    question.value = null
    finished.value = { guest: true, score: 0, total_score: 0, correct_count: 0, question_count: guestRows.value.length }
    return
  }
  guestIdx.value = i
  const q = guestRows.value[i]
  resetAnswer()
  const saved = guestState.value[i]
  if (saved) {
    feedback.value = saved.feedback
    review.value = saved.review
    answer.value = saved.answer
    multi.value = saved.multi
    fill.value = saved.fill
  }
  question.value = {
    id: q.id, questionType: q.questionType, stem: q.stem, optionJson: q.optionJson,
    score: q.score, blankCount: q.blankCount, imageUrl: q.imageUrl, imageUrls: q.imageUrls,
    chapterId: q.chapterId, chapterCode: q.chapterCode, chapterName: q.chapterName,
    chapterPath: q.chapterPath, itemOrder: i + 1, total: guestRows.value.length,
  }
  total.value = guestRows.value.length
}

function clearTimer() {
  if (timer) { clearInterval(timer); timer = null }
}

function triggerOvertimeReminder() {
  overtimeNotice.value = '建议用时已到（仅提醒不强制交卷），可继续作答并在完成后手动交卷'
  if (!overtimeAlerted) {
    overtimeAlerted = true
    toast.show('建议用时已到，可继续作答并在完成后手动交卷', 'warn', 6000)
  }
}

async function syncTimerTick(st: any, elapsedSinceSyncSec: number): Promise<boolean> {
  const state = derivePracticeTimerState({
    mode: mode.value,
    limitSec: Number(st.limitSec || 0),
    elapsedSecAtSync: Number(st.elapsedSec || 0),
    elapsedSinceSyncSec,
    autoSubmit: typeof st.autoSubmit === 'boolean' ? st.autoSubmit : undefined,
  })
  timerLimitSec.value = state.limitSec
  remain.value = state.remainingSec
  overtimeSec.value = state.overtimeSec
  isOvertime.value = state.isOvertime
  if (state.shouldAutoSubmit) {
    // 若当前正在提交某题，保留定时器待下一次 tick 自动交卷，避免自动交卷被 submitting 锁静默跳过
    if (submitting.value) return false
    clearTimer()
    const ok = await finishSession()
    if (ok) {
      notice.value = '时间到，已自动交卷'
      return true
    }
    notice.value = '时间已到，自动交卷失败，请点击交卷重试'
    return false
  }
  if (state.isOvertime) {
    triggerOvertimeReminder()
  } else {
    overtimeNotice.value = ''
  }
  return false
}

async function loadStatus(expectedSeq = startSeq): Promise<boolean> {
  if (!sessionId.value || disposed || expectedSeq !== startSeq) return false
  try {
    const st = await api.get<any>(`/api/practice/${sessionId.value}/status`)
    if (disposed || expectedSeq !== startSeq) return true
    mode.value = st.mode || mode.value
    if (st.finished) {
      // 已交卷会话不要重新拉题，直接去历史明细复盘
      await router.replace(`/history/${sessionId.value}`)
      return true
    }
    const syncAtMs = Date.now()
    if (await syncTimerTick(st, 0)) {
      return true
    }
    if (!disposed && expectedSeq === startSeq && Number(st.limitSec || 0) > 0) {
      clearTimer()
      timer = setInterval(async () => {
        if (disposed || expectedSeq !== startSeq || finished.value) {
          clearTimer()
          return
        }
        const elapsedSinceSync = Math.floor((Date.now() - syncAtMs + 200) / 1000)
        await syncTimerTick(st, elapsedSinceSync)
      }, 1000)
    }
  } catch { /* 状态失败不阻塞答题 */ }
  return false
}

async function loadSheet() {
  if (guest.value || !sessionId.value) return
  try {
    sheet.value = await api.get<any>(`/api/practice/${sessionId.value}/sheet`)
  } catch { /* 答题卡失败不影响答题 */ }
}

async function loadReview(qid: number) {
  if (guest.value || !sessionId.value) return
  try {
    const rv = await api.get(`/api/practice/${sessionId.value}/review/${qid}`)
    if (question.value?.id === qid) review.value = rv
  } catch { /* 保留反馈卡，解析可为空 */ }
}

let startSeq = 0
let mounted = false

function resetSessionState() {
  clearTimer()
  clearAdvance()
  sessionId.value = null
  guest.value = false
  guestRows.value = []
  guestIdx.value = 0
  guestState.value = {}
  question.value = null
  total.value = 0
  resetAnswer()
  finished.value = null
  loading.value = true
  error.value = ''
  quotaExceeded.value = false
  quotaApplyOpen.value = false
  notice.value = ''
  submitting.value = false
  navigating.value = false
  favorited.value = false
  relatedKps.value = []
  timerLimitSec.value = 0
  remain.value = -1
  overtimeSec.value = 0
  isOvertime.value = false
  overtimeNotice.value = ''
  overtimeAlerted = false
  sheetOpen.value = false
  finishOpen.value = false
  helpOpen.value = false
  guestSaveOpen.value = false
  sheet.value = { total: 0, answered: 0, remaining: 0, rows: [] }
  finishInfo.value = { unanswered: 0, firstUnanswered: 1 }
}

async function start() {
  const seq = ++startSeq
  resetSessionState()
  const qmode = String(route.query.mode || 'chapter')
  const target = String(route.query.target || '')
  const type = Number(route.query.type) || 0
  mode.value = qmode
  try {
    if (route.query.session !== undefined && !isPositiveIntParam(route.query.session)) {
      throw new Error('无效的练习会话编号')
    }
    if (route.query.session && !api.hasToken()) throw new Error('请先登录后继续练习')
    if (qmode === 'wrong' && !api.hasToken()) throw new Error('错题复习需要登录')

    if (!api.hasToken()) {
      guest.value = true
      const encodedTarget = encodeURIComponent(target)
      const qs = qmode === 'paper' ? `paper=${encodedTarget}`
        : qmode === 'course' ? `course=${encodedTarget}`
        : qmode === 'kp' ? `kp=${encodedTarget}`
        : qmode === 'single' ? `id=${encodedTarget}` : `chapter=${encodedTarget}`
      const guestSize = qmode === 'paper' ? 200 : 20
      const typeQuery = type ? `&type=${type}` : ''
      const r = await api.get<any>(`/api/questions?${qs}&size=${guestSize}${typeQuery}`)
      if (disposed || seq !== startSeq) return
      guestRows.value = r.rows ?? []
      if (!guestRows.value.length) throw new Error('该范围下没有题目')
      total.value = guestRows.value.length
      showGuest(0)
      return
    }

    if (route.query.session) {
      sessionId.value = Number(route.query.session)
      if (await loadStatus(seq)) return
      if (disposed || seq !== startSeq) return
      await loadSheet()
      if (disposed || seq !== startSeq) return
      await loadNextInitial(seq)
      return
    }

    // 错题抽测可通过 ?limit=20 指定题量；默认保持原有 500/50
    const requested = Number(route.query.limit) || 0
    const limit = requested > 0
      ? Math.min(requested, 500)
      : (qmode === 'paper' || qmode === 'wrong' ? 500 : 50)
    const r = await api.post<any>('/api/practice/start', {
      mode: qmode, target, limit, ...(type ? { type } : {}),
    })
    if (disposed || seq !== startSeq) return
    sessionId.value = r.sessionId
    total.value = r.count
    if (await loadStatus(seq)) return
    if (disposed || seq !== startSeq) return
    await loadSheet()
    if (disposed || seq !== startSeq) return
    await loadNextInitial(seq)
  } catch (e: any) {
    if (disposed || seq !== startSeq) return
    error.value = e.message ?? '加载失败'
  } finally {
    if (seq === startSeq) loading.value = false
  }
}

async function loadNextInitial(expectedSeq = startSeq) {
  if (!sessionId.value || disposed || expectedSeq !== startSeq) return
  const r = await api.get<any>(`/api/practice/${sessionId.value}/next`)
  if (disposed || expectedSeq !== startSeq) return
  if (r.kind === 'done') {
    // 全部答完但还没交卷：回到第 1 题让用户复盘，并打开答题卡，而不是只弹交卷框
    await loadSheet()
    if (disposed || expectedSeq !== startSeq) return
    if ((sheet.value.rows ?? []).length) {
      await navigate(1)
      if (disposed || expectedSeq !== startSeq) return
      sheetOpen.value = true
    } else {
      await requestFinish()
    }
    return
  }
  applyQuestion(r.question, true)
}

async function navigate(order: number) {
  if (guest.value) { showGuest(order - 1); return }
  if (!sessionId.value || navigating.value || submitting.value) return
  clearAdvance()
  navigating.value = true
  error.value = ''
  try {
    const r = await api.get<any>(`/api/practice/${sessionId.value}/item/${order}`)
    if (r.kind === 'done') { await requestFinish(); return }
    applyQuestion(r.question)
  } catch (e: any) {
    error.value = e.message ?? '加载题目失败'
  } finally {
    navigating.value = false
  }
}

async function goPrev() {
  clearAdvance()
  if (!question.value || submitting.value || navigating.value) return
  const order = currentOrder.value
  if (order <= 1) return
  await navigate(order - 1)
}

async function goNext() {
  clearAdvance()
  if (!question.value || submitting.value || navigating.value) return
  if (currentOrder.value >= total.value) {
    await requestFinish()
    return
  }
  await navigate(currentOrder.value + 1)
}

async function requestFinish() {
  if (guest.value) { finishGuest(); return }
  if (!sessionId.value) return
  await loadSheet()
  const rows = sheet.value.rows ?? []
  finishInfo.value = {
    unanswered: rows.length ? sheet.value.remaining : Math.max(0, total.value - (feedback.value ? 1 : 0)),
    firstUnanswered: rows.find(r => !r.answered)?.itemOrder ?? 1,
  }
  sheetOpen.value = false
  finishOpen.value = true
}

function finishGuest() {
  finished.value = {
    guest: true, score: 0, total_score: 0, correct_count: 0, question_count: total.value,
  }
  lightboxOpen.value = false
  question.value = null
}

async function finishSession(): Promise<boolean> {
  if (!sessionId.value || submitting.value || finished.value) return false
  submitting.value = true
  try {
    finished.value = await api.post(`/api/practice/${sessionId.value}/finish`, {})
    lightboxOpen.value = false
    question.value = null
    finishOpen.value = false
    sheetOpen.value = false
    overtimeNotice.value = ''
    timerLimitSec.value = 0
    remain.value = -1
    overtimeSec.value = 0
    isOvertime.value = false
    clearTimer()
    clearAdvance()
    return true
  } catch (e: any) {
    error.value = e.message ?? '交卷失败，请重试'
    return false
  } finally {
    submitting.value = false
  }
}

function goFirstUnanswered() {
  const order = finishInfo.value.firstUnanswered
  finishOpen.value = false
  if (order && order !== currentOrder.value) navigate(order)
}

async function primaryAction() {
  if (!question.value || submitting.value || navigating.value) return
  if (!feedback.value) {
    await submit()
    return
  }
  if (isSingle.value) { exit(); return }
  if (isLast.value) { await requestFinish(); return }
  await goNext()
}

async function selectOption(rawKey: string) {
  if (!question.value || feedback.value || submitting.value) return
  // 数字键 1-9 映射为 A-I，字母键统一大写
  const key = /^[1-9]$/.test(rawKey) ? String.fromCharCode(64 + Number(rawKey)) : rawKey.toUpperCase()
  if (!choiceOptions.value.some(([k]) => k === key)) return
  clearAdvance()
  if (question.value.questionType === 2) {
    multi.value = multi.value.includes(key)
      ? multi.value.filter(k => k !== key)
      : [...multi.value, key]
    return
  }
  answer.value = key
  // 单选/判断：点击选项即判分；答对后由 submit 自动进入下一题
  if (instantChoice.value) {
    await submit()
  }
}

async function submit() {
  const q = question.value
  if (!q || feedback.value || submitting.value || navigating.value) return
  const qid = q.id
  submitting.value = true
  error.value = ''
  quotaExceeded.value = false
  try {
    let payload = ''
    if (q.questionType === 2) payload = multi.value.slice().sort().join(',')
    else if (q.questionType === 4 || q.questionType === 5) payload = fill.value
    else payload = answer.value

    if (guest.value) {
      const r = await api.post<any>('/api/guest/answer', { questionId: qid, answer: payload })
      const rv = { correct: r.correct, analysis: r.analysis, qcGrade: r.qcGrade }
      guestState.value[guestIdx.value] = {
        feedback: r, review: rv, answer: answer.value,
        multi: [...multi.value], fill: fill.value,
      }
      if (question.value?.id !== qid) return
      feedback.value = r
      review.value = rv
    } else {
      const result = await api.post<any>(`/api/practice/${sessionId.value}/answer`, { questionId: qid, answer: payload })
      const rv = await api.get<any>(`/api/practice/${sessionId.value}/review/${qid}`).catch(() => null)
      if (question.value?.id !== qid) return
      feedback.value = result
      review.value = rv
      if (!rv) notice.value = '答案已记录，但解析加载失败，可稍后重试'
      markSheetAnswered(qid, result)
      useUserMarks().invalidateMarks()
    }

    if (canAutoNext.value && feedback.value?.is_correct && !isLast.value) {
      advancePending.value = true
      advanceTimer = setTimeout(() => {
        advancePending.value = false
        if (question.value?.id === qid) goNext()
      }, 1000)
    }
  } catch (e: any) {
    const message = e.message ?? '提交失败，请重试'
    error.value = message
    quotaExceeded.value = message.includes('200 题上限')
  } finally {
    submitting.value = false
  }
}

function markSheetAnswered(qid: number, result: any) {
  const row = sheet.value.rows.find(r => Number(r.questionId) === qid)
  if (row) {
    row.answered = true
    row.isCorrect = result.is_correct
    row.scoreGot = result.score_got
  }
  const answered = sheet.value.rows.filter(r => r.answered).length
  sheet.value.answered = answered
  sheet.value.remaining = Math.max(0, sheet.value.rows.length - answered)
  if (!sheet.value.total) sheet.value.total = total.value
}

async function openSheet() {
  if (guest.value) return
  await loadSheet()
  sheetOpen.value = true
}

function jumpTo(order: number) {
  sheetOpen.value = false
  if (order !== currentOrder.value) navigate(order)
}

function markGuestSavePrompted() {
  guestSavePrompted.value = true
  try { sessionStorage.setItem('quiz_guest_save_prompted', '1') } catch { /* 忽略 */ }
}

function showGuestSavePrompt() {
  if (!guest.value) return
  guestSaveOpen.value = true
  markGuestSavePrompted()
}

function leavePractice() {
  // 从知识点阅读器进入时，练完优先回到原节/原知识点锚点，并统一经 safeRedirect 过滤
  const returnTo = safeRedirect(route.query.return)
  if (returnTo.startsWith('/knowledge/section/')) {
    router.push(returnTo)
    return
  }
  router.push(safeRedirect(route.query.from))
}

function exit() {
  // 游客做过题、还没被提示过时，退出前再给一次轻量保存提示
  if (guest.value && !finished.value && Object.keys(guestState.value).length > 0 && !guestSavePrompted.value) {
    showGuestSavePrompt()
    return
  }
  leavePractice()
}

function exitWithoutSaving() {
  guestSaveOpen.value = false
  leavePractice()
}

let aiReqSeq = 0
let variantReqSeq = 0

async function askAi(guide = false) {
  if (guest.value) { ai.value = { loading: false, content: '', err: '登录后可使用 AI 答疑' }; return }
  const qid = question.value?.id
  if (!qid || ai.value.loading) return
  const seq = ++aiReqSeq
  ai.value = { loading: true, content: '', err: '' }
  try {
    const r = await api.post<{ content: string }>('/api/ai/explain', {
      questionId: qid, mode: guide ? 'guide' : 'explain',
    })
    if (seq !== aiReqSeq || question.value?.id !== qid) return
    ai.value = { loading: false, content: r.content, err: '' }
  } catch (e: any) {
    if (seq !== aiReqSeq || question.value?.id !== qid) return
    ai.value = { loading: false, content: '', err: e.message }
  }
}

async function toggleFav() {
  if (guest.value) return
  const id = question.value?.id
  if (!id) return
  try {
    const r: any = favorited.value
      ? await api.del(`/api/favorites/${id}`)
      : await api.post(`/api/favorites/${id}`, {})
    useUserMarks().invalidateMarks()
    if (question.value?.id !== id) return
    favorited.value = Boolean(r.favorited)
  } catch { /* 忽略 */ }
}

async function askVariant() {
  if (guest.value) { variant.value = { loading: false, content: '', err: '登录后可使用' }; return }
  const qid = question.value?.id
  if (!qid || variant.value.loading) return
  const seq = ++variantReqSeq
  variant.value = { loading: true, content: '', err: '' }
  try {
    const r = await api.post<{ content: string }>('/api/ai/variant', { questionId: qid })
    if (seq !== variantReqSeq || question.value?.id !== qid) return
    variant.value = { loading: false, content: r.content, err: '' }
  } catch (e: any) {
    if (seq !== variantReqSeq || question.value?.id !== qid) return
    variant.value = { loading: false, content: '', err: e.message }
  }
}

async function loadRelated(id: number) {
  try {
    const kps = await api.get<any[]>(`/api/questions/${id}/knowledge`)
    if (question.value?.id === id) relatedKps.value = kps
  } catch {
    if (question.value?.id === id) relatedKps.value = []
  }
}

watch(() => question.value?.id, async (id) => {
  relatedKps.value = []
  if (!id) { favorited.value = false; return }
  loadRelated(id)
  if (guest.value) { favorited.value = false; return }
  try {
    const r = await api.get<any>(`/api/favorites/${id}`)
    if (question.value?.id !== id) return
    favorited.value = Boolean(r.favorited)
  } catch {
    if (question.value?.id === id) favorited.value = false
  }
})

usePracticeKeys({
  isEnabled: () => Boolean(question.value) && !finished.value && !sheetOpen.value && !finishOpen.value
    && !guestSaveOpen.value && !helpOpen.value && !lightboxOpen.value && !quotaApplyOpen.value && !hasActiveOverlay(),
  onSelect: selectOption,
  onSubmit: () => { primaryAction() },
  onNext: () => { goNext() },
  onPrev: () => { goPrev() },
  onHelp: () => { helpOpen.value = true },
  onCancelAdvance: clearAdvance,
})

watch(() => route.fullPath, (next, prev) => {
  if (!mounted || route.path !== '/practice') return
  if (next.split('#')[0] === prev?.split('#')[0]) return
  start()
})

onMounted(() => {
  mounted = true
  try { guestSavePrompted.value = sessionStorage.getItem('quiz_guest_save_prompted') === '1' } catch { /* 忽略 */ }
  window.addEventListener('pointerdown', clearAdvance)
  start()
})
onUnmounted(() => {
  disposed = true
  window.removeEventListener('pointerdown', clearAdvance)
  clearTimer()
  clearAdvance()
})
</script>

<template>
  <div class="min-h-screen text-fg-primary">
    <PracticeHeader :mode-label="modeLabel" :current-order="currentOrder" :total="total"
                    :progress-percent="progressPercent" :remain="remain" :remain-text="remainText"
                    :overtime="isOvertime" :guest="guest" :has-question="Boolean(question)"
                    @exit="exit" @open-sheet="openSheet" />

    <main class="mx-auto max-w-3xl px-3 pb-28 pt-4 sm:max-w-4xl sm:px-4">
      <div v-if="error" class="mb-3 rounded-lg border border-danger-border bg-danger-bg px-3 py-2 text-sm text-danger-fg">
        <p>{{ error }}</p>
        <button v-if="quotaExceeded" type="button"
                class="mt-2 min-h-10 rounded-lg bg-brand px-3 text-xs font-medium text-white hover:bg-brand-hover"
                @click="quotaApplyOpen = true">
          联系作者申请免限
        </button>
      </div>
      <p v-if="notice" class="mb-3 rounded-lg border border-warn-border bg-warn-bg px-3 py-2 text-sm text-warn-fg">{{ notice }}</p>
      <p v-if="!finished && overtimeNotice" role="status"
         class="mb-3 rounded-lg border border-warn-border bg-warn-bg px-3 py-2 text-sm text-warn-fg">
        {{ overtimeNotice }}
      </p>

      <div v-if="guest" class="mb-3 rounded-lg border border-warn-border bg-warn-bg px-3 py-2 text-xs text-warn-fg">
        游客模式：可以试做，但进度不会保存。
        <button type="button" class="font-medium underline" @click="showGuestSavePrompt">登录保存进度</button>
        后可记录错题与学习报告。
      </div>

      <PracticeResult v-if="finished" :finished="finished" @exit="exit" />

      <template v-else-if="question">
        <article class="min-w-0 overflow-hidden rounded-2xl border border-line-subtle bg-surface-card p-4 shadow-sm sm:p-6">
          <div class="flex flex-wrap items-center justify-between gap-2">
            <div class="flex flex-wrap items-center gap-2 text-xs text-fg-secondary">
              <span class="rounded-full bg-brand-soft px-2 py-0.5 text-brand">{{ TYPE_LABEL[question.questionType] ?? '题目' }}</span>
              <span>{{ question.score }} 分</span>
            </div>
            <span class="text-xs text-fg-muted">第 {{ currentOrder }} 题</span>
          </div>
          <p v-if="question.chapterPath || question.chapterName"
             class="mt-1 max-w-full break-words text-xs leading-5 text-fg-secondary">
            {{ question.chapterPath || ((question.chapterCode ? question.chapterCode + ' ' : '') + question.chapterName) }}
          </p>

          <p class="mt-4 whitespace-pre-wrap break-words text-base leading-7 text-fg-primary md:text-[17px]" v-html="renderMathText(question.stem)"></p>
          <div v-if="images.length" class="mt-3 space-y-2">
            <button v-for="(src, i) in images" :key="i" type="button"
                    class="block w-fit max-w-full cursor-zoom-in text-left"
                    :aria-label="`放大第 ${i + 1} 张题目配图`" @click="lightboxIndex = i; lightboxOpen = true">
              <img :src="src" alt="题目配图"
                   class="question-img max-h-80 w-auto max-w-full object-contain" />
            </button>
            <p class="text-xs text-fg-muted">点击图片放大</p>
          </div>

          <QuestionFeedback class="mt-3" :question-id="question.id" :guest="guest" />

          <div v-if="relatedKps.length" class="mt-3 flex flex-wrap items-center gap-1.5">
            <span class="text-xs text-fg-muted">相关知识点：</span>
            <NuxtLink v-for="k in relatedKps" :key="k.id"
                      :to="resolveKnowledgeHref(k)"
                      class="rounded bg-surface-muted px-1.5 py-0.5 text-xs text-fg-secondary hover:bg-brand-soft hover:text-brand"
                      :title="k.nodeName || k.title">{{ k.title }}</NuxtLink>
          </div>

          <PracticeOptionGroup v-model:multi="multi" v-model:fill="fill"
                               :question-type="question.questionType" :choice-options="choiceOptions"
                               :answer="answer" :has-feedback="Boolean(feedback)" :correct-keys="correctKeys"
                               @select-option="selectOption" />

          <p v-if="!feedback" class="mt-3 text-xs text-fg-muted">
            {{ instantChoice ? '单选/判断点击选项即判分；多选、填空、综合按 Enter 或 Ctrl+Enter 提交；← → 可切题' : '选择或填写答案后按 Enter（文本题 Ctrl+Enter）或点击底部按钮提交；← → 可切题' }}
          </p>

          <PracticeFeedbackCard v-if="feedback" :feedback="feedback" :review="review"
                                :advance-pending="advancePending" :ai="ai" :variant="variant"
                                :favorited="favorited"
                                @ask-ai="askAi" @ask-variant="askVariant" @toggle-fav="toggleFav" />
        </article>
      </template>

      <p v-else-if="loading" class="py-12 text-center text-sm text-fg-secondary">加载中…</p>
      <p v-else class="py-12 text-center text-sm text-fg-secondary">这个范围暂时没有可练习题。</p>
    </main>

    <div v-if="!finished && question" class="fixed inset-x-0 bottom-0 z-30 border-t border-line-subtle bg-surface-glass backdrop-blur">
      <div class="mx-auto flex max-w-3xl items-center gap-2 px-3 py-2.5 pb-[max(0.625rem,env(safe-area-inset-bottom))] sm:max-w-4xl sm:px-4">
        <UiButton variant="secondary" size="md" :disabled="currentOrder <= 1 || submitting || navigating" @click="goPrev">
          上一题
        </UiButton>
        <UiButton v-if="!guest" variant="ghost" size="md" @click="toggleFav">
          {{ favorited ? '★' : '☆' }}
        </UiButton>
        <UiButton variant="primary" size="lg" class="flex-1" :loading="submitting" :disabled="navigating" @click="primaryAction">
          {{ primaryLabel }}
        </UiButton>
      </div>
    </div>

    <PracticeSheet v-model="sheetOpen" :sheet="sheet" :groups="sheetGroups" :pct="sheetPct"
                   :correct="sheetCorrect" :wrong="sheetWrong" :current-order="currentOrder"
                   :submitting="submitting" @jump="jumpTo" @finish="requestFinish" />

    <PracticeFinishModal v-model="finishOpen" :info="finishInfo" :submitting="submitting"
                         @go-first="goFirstUnanswered" @finish="finishSession" />

    <UiModal v-model="guestSaveOpen" title="登录以记录学习进度" size="sm">
      <div class="space-y-3">
        <p class="text-sm leading-6 text-fg-secondary">
          登录后可自动记录后续做题进度、错题本与学习报告。当前游客试做记录在关闭页面后不会保留。
        </p>
        <NuxtLink :to="{ path: '/login', query: { redirect: route.fullPath } }"
                  class="block min-h-11 rounded-lg bg-brand px-4 py-2.5 text-center text-sm font-medium text-white hover:bg-brand-hover"
                  @click="guestSaveOpen = false">去登录 / 注册</NuxtLink>
        <button type="button"
                class="min-h-11 w-full rounded-lg border border-line-strong bg-surface-card text-fg-primary outline-none focus:border-brand text-sm text-fg-secondary hover:border-brand hover:text-brand"
                @click="guestSaveOpen = false">先不登录，继续试做</button>
        <button type="button" class="w-full py-1 text-xs text-fg-muted hover:text-fg-primary"
                @click="exitWithoutSaving">不保存，直接退出</button>
      </div>
    </UiModal>

    <UiModal v-model="helpOpen" title="键盘快捷键" size="sm">
      <dl class="space-y-2 text-sm text-fg-secondary">
        <div class="flex justify-between"><dt>选择选项</dt><dd class="text-fg-primary">1-9 / A-H</dd></div>
        <div class="flex justify-between"><dt>提交 / 下一题</dt><dd class="text-fg-primary">Enter</dd></div>
        <div class="flex justify-between"><dt>上一题 / 下一题</dt><dd class="text-fg-primary">← / →</dd></div>
        <div class="flex justify-between"><dt>文本题提交</dt><dd class="text-fg-primary">Ctrl / Cmd + Enter</dd></div>
        <div class="flex justify-between"><dt>本帮助</dt><dd class="text-fg-primary">?</dd></div>
      </dl>
    </UiModal>

    <UiImageLightbox v-model="lightboxOpen" :images="images" :start-index="lightboxIndex" />

    <FloatingFeedback :show-trigger="false" :initial-open="quotaApplyOpen"
                      preset-category="other" :preset-content="quotaApplyText"
                      @close="quotaApplyOpen = false" />
  </div>
</template>
