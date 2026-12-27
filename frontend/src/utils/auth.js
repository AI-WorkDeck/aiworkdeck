// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 用户认证工具函数
// 说明：管理用户登录状态和 sessionId

import { getAppLanguage } from './appLanguage.js'
import { isDesktopHost } from '../services/host.js'

const SESSION_KEY = 'checkba_session_id'
const USER_KEY = 'checkba_user'
/** 会话是过期没了的（不是他自己退出）：存着过期前的用户编号，给别的页签看；重新登录时删掉 */
const EXPIRED_KEY = 'checkba_session_expired'

const sessionListeners = new Set()

/**
 * 登录、换账号、退出、会话失效时通知：内存里按上一个身份取来的东西要当场丢掉。返回取消订阅。
 * 回调收到 { otherTab, expired, userId }：expired 为真表示会话过期（后端不认了），不是他自己退出，也没有换人，
 * userId 是过期前的用户；其余见下。
 * otherTab：为真表示是同一浏览器的另一个页签改的（会话存在 localStorage，各页签共用；请求头每次现读，
 * 所以那一刻起本页签发出的请求已经是新身份）。
 */
export function onSessionChanged(fn) {
  sessionListeners.add(fn)
  return () => sessionListeners.delete(fn)
}

function notifySessionChanged(event = { otherTab: false }) {
  for (const fn of [...sessionListeners]) {
    try {
      fn(event)
    } catch (e) {
      console.error('会话变更回调出错:', e)
    }
  }
}

/** uni 把对象存成 {type, data}；只看是不是换了人，改昵称头像不算 */
function storedUserId(raw) {
  try {
    const user = JSON.parse(raw).data
    return user && user.id != null ? String(user.id) : ''
  } catch (e) {
    return ''
  }
}

// storage 事件只在别的页签里触发，本页签自己写的不会回来
if (typeof window !== 'undefined' && window.addEventListener) {
  window.addEventListener('storage', (e) => {
    const changed = e.key === null || (e.key === SESSION_KEY && e.oldValue !== e.newValue)
      || (e.key === USER_KEY && storedUserId(e.oldValue) !== storedUserId(e.newValue))
    if (!changed) return
    const userId = uni.getStorageSync(EXPIRED_KEY)
    notifySessionChanged(userId && !uni.getStorageSync(SESSION_KEY) ? { otherTab: true, expired: true, userId } : { otherTab: true })
  })
}

/**
 * 保存 sessionId
 */
export function saveSession(sessionId, user) {
  try {
    uni.removeStorageSync(EXPIRED_KEY)
    uni.setStorageSync(SESSION_KEY, sessionId)
    uni.setStorageSync(USER_KEY, user)
  } catch (e) {
    console.error('保存 session 失败:', e)
  }
  notifySessionChanged()
}

/**
 * 获取 sessionId
 */
export function getSessionId() {
  try {
    return uni.getStorageSync(SESSION_KEY)
  } catch (e) {
    console.error('获取 session 失败:', e)
    return null
  }
}

/**
 * 获取当前用户信息
 */
export function getCurrentUser() {
  try {
    return uni.getStorageSync(USER_KEY)
  } catch (e) {
    console.error('获取用户信息失败:', e)
    return null
  }
}

/**
 * 缓存里的登录用户是不是管理员。isAdmin 由 /api/auth/me 下发（桌面单机=全员管理员；
 * 云端=仅 admin 账号），username==='admin' 兜底兼容缓存的旧 userInfo（无 isAdmin 字段）。
 * **读不到用户时按管理员处理**：桌面单机免登下本来就没有会话缓存，按 false 起步会让
 * 整个「系统」组在首帧消失、默认面板也落空。真值在 AdminPane 的 loadUserInfo() 里覆盖。
 */
export function cachedIsAdmin() {
  const u = getCurrentUser()
  if (!u) return true
  return u.isAdmin === true || u.username === 'admin'
}

/**
 * 要不要把界面语言写到后端的默认语言（POST /api/app/language）。桌面端写的是本机，恒写；
 * 服务器上那是全体用户的默认语言，只有管理员写。普通用户自己的语言存在本机浏览器，
 * 随每个请求的 X-App-Language 头带过去，不靠这一次写入。
 */
export function writesDefaultLanguage() {
  return isDesktopHost() || !!(getSessionId() && getCurrentUser() && cachedIsAdmin())
}

/**
 * 更新当前用户信息
 */
export function setSessionUser(user) {
  try {
    uni.setStorageSync(USER_KEY, user)
  } catch (e) {
    console.error('更新用户信息失败:', e)
  }
}


/**
 * 清除 session。expired = 后端说会话已失效（services/api.js）；他自己退出时不传
 */
export function clearSession({ expired = false } = {}) {
  let had = true
  let userId = ''
  try {
    const user = uni.getStorageSync(USER_KEY)
    userId = (user && user.id) || ''
    // 本来就没有会话：不通知。收到通知的人会去重查身份，「未登录」的回包又会调到这里，不能来回打转
    had = !!(uni.getStorageSync(SESSION_KEY) || uni.getStorageSync(USER_KEY))
    // 赶在删会话之前写：别的页签收到「会话没了」时要能看出是过期
    if (expired && userId) uni.setStorageSync(EXPIRED_KEY, userId)
    uni.removeStorageSync(SESSION_KEY)
    uni.removeStorageSync(USER_KEY)
  } catch (e) {
    console.error('清除 session 失败:', e)
  }
  if (had) notifySessionChanged({ otherTab: false, expired, userId })
}

/**
 * 检查是否已登录
 */
export function isLoggedIn() {
  return getSessionId() != null && getCurrentUser() != null
}

/**
 * 获取请求头（包含 sessionId）
 */
export function getAuthHeaders() {
  const sessionId = getSessionId()
  const headers = {
    'Content-Type': 'application/json',
    'X-App-Language': getAppLanguage(),
  }
  if (sessionId) {
    headers['X-Session-Id'] = sessionId
  }
  return headers
}

