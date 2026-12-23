// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// 需要账户的功能用到时就地登录（登录后置设计 2026-09-29 §5.1，dev-board#1046）。
//
//   const ok = await requireAccount({ reason: 'ai' })   // 已连接直接 true；否则弹登录层
//   if (!ok) return                                     // 用户取消：停在原地
//   ... 继续原动作（不 reLaunch、不刷新页面）
//
// 判定逻辑（缓存、并发去重、自动触发的冷却）在同目录 requireAccountCore.js，零依赖可单测；
// 这里只做接线：弹层挂 <body>、调账户状态接口、登录成功广播 awd:account-changed。
//
// ── 为什么弹层挂 <body> 而不是某个页面里 ──
// 调用方遍布工作台、设置页、广场、会议面板，还有 services/api.js 收到 4011 时的兜底。
// 照 utils/dialog.js / feedbackWidget.js 的先例在 <body> 下单独 createApp 一个实例
// （App.vue 的模板会被 uni 的 LayoutComponent 整个替换，挂不进去），用完即卸。
// 打开期间持有全局浮层（overlayState.js）：桌面端 BrowserView 是原生层、永远盖在 DOM 上，
// 不让开的话登录框被网页视图挡住、点不到，等它结果的调用方就永远挂着（同 dev-board#968）。

import { createApp, ref } from 'vue'
import AccountLoginDialog from '@/components/account/AccountLoginDialog.vue'
import RechargeDialog from '@/components/RechargeDialog.vue'
import ProSubscribeDialog from '@/components/ProSubscribeDialog.vue'
import PluginSubscribeDialog from '@/components/PluginSubscribeDialog.vue'
import { i18n } from '@/i18n/index.js'
import { vAwdModal } from '@/utils/modalEscape.js'
import { getAccountStatus, getCloudAccountGeneration } from '@/services/api.js'
import { isDesktopHost } from '@/services/host.js'
import { planPrices } from '@/utils/offers.js'
import { activeSite, loadSiteLinks, topUpClosed } from '@/utils/siteLinks.js'
import { setGlobalOverlay } from '@/utils/overlayState.js'
import { refreshEntitlements } from '@/composables/useEntitlement.js'
import { showDialog } from '@/utils/dialog.js'
import { createAccountGate, reasonFromBackend } from './requireAccountCore.js'

export { isAccountLoginRetry, REASONS } from './requireAccountCore.js'

/** 账户连接状态变了（登录成功 / 退出登录）。订阅方重拉自己依赖账户的数据。 */
export const ACCOUNT_CHANGED_EVENT = 'awd:account-changed'

const CONTAINER_ID = 'awd-account-login-host'
const OVERLAY_HOLDER = 'awd-account-login'
let sessionExpired = false

/**
 * 登录弹层此刻开着没有。登录层 z-index 9990，压不过 9999 的业务弹窗遮罩（协作弹窗、加人弹窗）；
 * 那些弹窗据此先把自己收起、登录完再回来，否则登录层被盖住点不到、调用方一直挂着（问题 126/127）。
 */
export const accountLoginOpen = ref(false)
export function isAccountSessionExpired() { return sessionExpired }

function openDialog({ reason }) {
  return new Promise((resolve) => {
    if (typeof document === 'undefined' || !document.body) {
      resolve({ ok: false })
      return
    }
    let el = document.getElementById(CONTAINER_ID)
    if (!el) {
      el = document.createElement('div')
      el.id = CONTAINER_ID
      document.body.appendChild(el)
    }
    let app = null
    let settled = false
    const finish = (result) => {
      if (settled) return
      settled = true
      try { app && app.unmount() } catch (e) { /* ignore */ }
      accountLoginOpen.value = false
      setGlobalOverlay(false, OVERLAY_HOLDER)
      resolve(result)
    }
    try {
      app = createApp(AccountLoginDialog, {
        variant: 'dialog',
        reason: reason || '',
        captchaId: 'awd-login-dialog-captcha',
        // 粘 Key 那条路（仅 trialCodeEnabled）只解锁不连账户时，不算「已登录」
        onSuccess: (res) => finish({ ok: !(res && res.connected === false), result: res || {} }),
        onCancel: () => finish({ ok: false }),
      })
      app.use(i18n)
      app.directive('awd-modal', vAwdModal) // Esc + focus return (dev-board#2154)
      setGlobalOverlay(true, OVERLAY_HOLDER)
      accountLoginOpen.value = true
      app.mount(el)
    } catch (e) {
      console.warn('[requireAccount] 登录弹层挂载失败:', e)
      finish({ ok: false })
    }
  })
}

const gate = createAccountGate({
  getStatus: () => getAccountStatus(),
  openDialog,
  onLoggedIn: (result) => {
    broadcastAccountChanged({ connected: true, ...(result || {}) })
  },
})

/**
 * 账户连接变了之后的广播（登录弹层成功 / 退出登录共用）：
 * - awd:account-changed：本模块的缓存与各处账户态（设置页、团队、会议面板、C 卡的 rail 入口）；
 * - awd:market-changed(-from-sidebar)：广场付费项的按钮形态随账户变（同 AdminPane.notifyMarketAccountChanged）；
 * - 权益按新账户同步一次，完了发 awd:entitlements-changed，被额度挡着的面板重拉列表
 *   （契约见 licensing-billing.md「SKU 解锁的前端刷新契约」）。
 */
export function broadcastAccountChanged(payload) {
  if (typeof payload?.connected === 'boolean') sessionExpired = payload.authExpired === true
  try { uni.$emit(ACCOUNT_CHANGED_EVENT, payload || {}) } catch (e) { /* ignore */ }
  try {
    uni.$emit('awd:market-changed')
    uni.$emit('awd:market-changed-from-sidebar')
  } catch (e) { /* ignore */ }
  refreshEntitlements(true)
    .then(() => { try { uni.$emit('awd:entitlements-changed', { source: 'account' }) } catch (e) { /* ignore */ } })
    .catch(() => {})
}

// 别处改了连接状态（设置页粘 Key、退出登录）也走同一个事件：缓存跟着改，
// 否则退出登录之后 30 秒内点 AI 发送不会弹登录层，直接撞后端 4011
try {
  uni.$on(ACCOUNT_CHANGED_EVENT, (payload) => {
    if (payload && typeof payload.connected === 'boolean') gate.noteConnected(payload.connected)
    else gate.invalidate()
  })
} catch (e) { /* 非 uni 环境（单测）无事件总线 */ }

/**
 * @param {object} [opts]
 * @param {'ai'|'market'|'team'|'mobile'|'meeting'|'gateway'|'dictation'|'settings'|'account'} [opts.reason]
 * @param {boolean} [opts.force]  不看本地缓存直接开弹层（后端刚回了 4011）
 * @param {boolean} [opts.auto]   由 4011 自动触发（非用户点击）：刚取消过就不再追着弹
 * @returns {Promise<boolean>}
 */
export function requireAccount(opts = {}) {
  // 浏览器端（团队服务器）没有「本机连官网账户」这回事：账户在服务端按人桥接，这里不拦
  if (!isDesktopHost()) return Promise.resolve(true)
  return gate.requireAccount(sessionExpired ? { ...opts, force: true, reason: 'expired' } : opts)
}

/** Confirmed expiry is sticky until an explicit account change; cancelling keeps a visible recovery entry. */
export function handleAccountExpired({ prompt = true } = {}) {
  if (!isDesktopHost()) return
  const newlyExpired = !sessionExpired
  if (newlyExpired) {
    sessionExpired = true
    gate.noteConnected(false)
    broadcastAccountChanged({ connected: false, authExpired: true })
  }
  if (prompt && newlyExpired) void requireAccount({ reason: 'expired', force: true, auto: true }).catch(() => {})
}

/** services/api.js 收到 4011 时调用：reason 取后端回包里的那个。 */
export async function requireAccountFor4011(backend) {
  if (isDesktopHost() && (backend?.kind === 'UNAUTHORIZED' || backend?.gatewayKind === 'UNAUTHORIZED')) {
    const generation = getCloudAccountGeneration()
    // A runtime provider key can also be rejected; verify the account rather than guessing.
    try {
      const status = await getAccountStatus({ accountPrompt: false })
      if (generation !== getCloudAccountGeneration()) return false
      if (status?.authExpired) handleAccountExpired({ prompt: false })
      else if (status?.connected) return false
    } catch (e) { return false }
  }
  return requireAccount({ reason: reasonFromBackend(backend && backend.reason), force: true, auto: true })
}

// An unrecoverable local session is a workspace error, not evidence that the cloud key expired.
let workspaceRecovery = null
let workspaceRecoverySuppressedUntil = 0
export function handleWorkspaceSessionFailure() {
  if (workspaceRecovery) return workspaceRecovery
  if (Date.now() < workspaceRecoverySuppressedUntil) return Promise.resolve(false)
  workspaceRecovery = showDialog({
    title: i18n.global.t('common.workspaceSessionUnavailable'),
    content: i18n.global.t('common.serviceErrorRetryLater'),
    confirmText: i18n.global.t('common.retry'),
    cancelText: i18n.global.t('common.close'),
  }).then(result => {
    if (!result.confirm) workspaceRecoverySuppressedUntil = Date.now() + 60000
    return !!result.confirm
  }).finally(() => { workspaceRecovery = null })
  return workspaceRecovery
}

/** 退出登录 / 在别处连上账户之后，让下一次判定重新问后端。 */
export function invalidateAccountCache() {
  gate.invalidate()
}

/** 已知连接状态（如设置页刚读过 status）时顺手喂给缓存，省一次查询。 */
export function noteAccountConnected(connected) {
  gate.noteConnected(connected)
}

let pluginSubscribePending = null
export function requirePluginSubscription({ pluginId = 'aifirm-partner' } = {}) {
  if (pluginSubscribePending) return pluginSubscribePending
  if (typeof document === 'undefined' || !document.body) return Promise.resolve({ subscribed: false, expiresAt: null })
  const el = document.createElement('div')
  document.body.appendChild(el)
  let app
  let resolveClosed
  let outcome = { subscribed: false, expiresAt: null }
  pluginSubscribePending = new Promise(resolve => { resolveClosed = resolve })
  const pending = pluginSubscribePending
  const finish = () => {
    if (!pluginSubscribePending) return
    app?.unmount()
    el.remove()
    setGlobalOverlay(false, 'awd-plugin-subscribe')
    pluginSubscribePending = null
    resolveClosed(outcome)
  }
  try {
    app = createApp(PluginSubscribeDialog, {
      visible: true,
      pluginId,
      onSubscribed: payload => {
        outcome = { subscribed: true, expiresAt: (payload && payload.expiresAt) || null }
      },
      'onUpdate:visible': visible => { if (!visible) finish() },
    })
    app.use(i18n)
    app.directive('awd-modal', vAwdModal) // Esc + focus return (dev-board#2154)
    setGlobalOverlay(true, 'awd-plugin-subscribe')
    app.mount(el)
  } catch (error) {
    finish()
    console.warn('[requirePluginSubscription] 订阅弹层挂载失败:', error)
  }
  return pending
}

// Keep above the recharge state block below (tests slice from the recharge declaration to EOF).
let subscribePending = null
export async function requireSubscription({ auto = false } = {}) {
  const ok = await requireAccount({ reason: 'account', auto })
  if (!ok) return false
  await loadSiteLinks() // signing in may have changed the site
  if (activeSite() && !planPrices(activeSite())) return false
  if (subscribePending) return subscribePending
  if (typeof document === 'undefined' || !document.body) return false
  const el = document.createElement('div')
  document.body.appendChild(el)
  let app
  let resolveClosed
  let subscribed = false
  subscribePending = new Promise(resolve => { resolveClosed = resolve })
  const pending = subscribePending
  const finish = () => {
    if (!subscribePending) return
    app?.unmount()
    el.remove()
    setGlobalOverlay(false, 'awd-account-subscribe')
    subscribePending = null
    resolveClosed(subscribed)
  }
  try {
    app = createApp(ProSubscribeDialog, {
      visible: true,
      onSubscribed: () => { subscribed = true },
      'onUpdate:visible': visible => { if (!visible) finish() },
    })
    app.use(i18n)
    app.directive('awd-modal', vAwdModal) // Esc + focus return (dev-board#2154)
    setGlobalOverlay(true, 'awd-account-subscribe')
    app.mount(el)
  } catch (error) {
    finish()
    console.warn('[requireSubscription] 订阅弹层挂载失败:', error)
  }
  return pending
}

// One in-place wallet dialog for all paid-service entry points. Closing an automatic
// prompt suppresses repeated background failures; an explicit click always works.
let rechargePending = null
let rechargeSuppressedUntil = 0
export function requireRecharge({ auto = false } = {}) {
  if (topUpClosed()) return Promise.resolve()
  if (rechargePending) return rechargePending
  if (auto && Date.now() < rechargeSuppressedUntil) return Promise.resolve()
  if (typeof document === 'undefined' || !document.body) return Promise.resolve()
  const el = document.createElement('div')
  document.body.appendChild(el)
  let app
  let resolveClosed
  rechargePending = new Promise(resolve => { resolveClosed = resolve })
  const pending = rechargePending
  const finish = () => {
    if (!rechargePending) return
    app?.unmount()
    el.remove()
    setGlobalOverlay(false, 'awd-account-recharge')
    rechargeSuppressedUntil = Date.now() + 60000
    rechargePending = null
    resolveClosed()
  }
  try {
    app = createApp(RechargeDialog, { visible: true, 'onUpdate:visible': visible => { if (!visible) finish() } })
    app.use(i18n)
    app.directive('awd-modal', vAwdModal) // Esc + focus return (dev-board#2154)
    setGlobalOverlay(true, 'awd-account-recharge')
    app.mount(el)
  } catch (error) {
    finish()
    console.warn('[requireRecharge] 充值弹层挂载失败:', error)
  }
  return pending
}
