import { ANNOUNCEMENT, announcementMarker, type Announcement } from '~/utils/announcement'

/** 仅在公告版本更新变动时提示一次 */
const SEEN_KEY = 'quiz_announcement_daily'

export function useAnnouncement() {
  const open = useState<boolean>('announcement_open', () => false)
  const announcement = useState<Announcement>('announcement_data', () => ANNOUNCEMENT)
  const loaded = useState<boolean>('announcement_loaded', () => false)
  const api = useApi()

  function isServerEnv(): boolean {
    return Boolean(import.meta.server) || typeof window === 'undefined'
  }

  async function load(force = false): Promise<Announcement> {
    if (isServerEnv()) return announcement.value
    if (loaded.value && !force) return announcement.value
    try {
      const remote = await api.get<Announcement>('/api/announcement')
      if (remote && remote.version && remote.title) {
        announcement.value = remote
      }
      loaded.value = true
    } catch {
      // 离线或接口异常时暂不标记 loaded，保留后续重试机会
    }
    return announcement.value
  }

  function marker(): string {
    return announcementMarker(announcement.value.version)
  }

  function hasSeen(): boolean {
    if (isServerEnv()) return true
    try {
      const m = marker()
      const stored = localStorage.getItem(SEEN_KEY) ?? ''
      return stored === m || stored.startsWith(`${m}|`)
    } catch {
      return false
    }
  }

  /** 手动打开（页脚入口），不改变已读状态 */
  async function show() {
    await load()
    open.value = true
  }

  /** 关闭并记为当天已读 */
  function dismiss() {
    open.value = false
    if (isServerEnv()) return
    try {
      localStorage.setItem(SEEN_KEY, marker())
    } catch {
      /* 隐私模式下写入失败时，仅本次会话不再弹 */
    }
  }

  /** 当天未读时自动打开；支持在拉取完成前被外部状态取消 */
  async function showIfNew(canShow: () => boolean = () => true) {
    await load()
    if (canShow() && !hasSeen()) open.value = true
  }

  return { open, announcement, load, hasSeen, show, dismiss, showIfNew }
}
