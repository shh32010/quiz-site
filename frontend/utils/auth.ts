/** 注册时校验两次输入的密码；返回空字符串表示通过 */
export function validateRegisterPassword(password: string, confirmPassword: string): string {
  if (!confirmPassword) return '请再次输入密码'
  if (password !== confirmPassword) return '两次输入的密码不一致'
  return ''
}

/** 只接受站内单值相对路径，阻断外站绝对地址、协议相对地址、反斜杠绕过、控制字符与登录页自跳循环 */
export function safeRedirect(raw: unknown): string {
  if (typeof raw !== 'string') return '/'
  const s = raw.trim()
  if (!s.startsWith('/') || s.startsWith('//') || s.includes('\\') || /[\u0000-\u001f]/.test(s)) return '/'
  if (/^\/login(?:[/?#]|$)/i.test(s)) return '/'
  return s
}
