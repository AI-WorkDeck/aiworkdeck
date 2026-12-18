// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
/**
 * 托管人机验证页（官网 `/captcha-embed`）的父页侧纯逻辑。零依赖，node 可直接导入测试
 * （`tests/captcha/captcha-embed.test.mjs`）；DOM 接线在 `utils/captcha.js`。
 *
 * ## 为什么 Turnstile 要走托管页
 * Cloudflare Turnstile 按域名放行 sitekey，而打包版桌面端主窗口是 `file://` 页面，
 * 直接 `turnstile.render` 必报 110200（2026-09-23 用真实 sitekey 实测）。官网提供一个
 * 只渲染控件、允许被任意源 iframe 嵌入的页面，控件在官网域名下跑，token 经 postMessage 交回来。
 *
 * ## postMessage 契约（所有消息都带 `source: 'awd-captcha'`）
 * 页面 → 父：`ready{provider}` / `token{token}`（空串 = 未通过）/ `error{code}` /
 *            `size{height}` / `disabled`（本站没启用人机验证）
 * 父 → 页面：`get-token`（页面取一枚 token 回 `token`）/ `reset`
 */

export const MESSAGE_SOURCE = 'awd-captcha'
export const EMBED_WIDTH = 300
export const EMBED_DEFAULT_HEIGHT = 65
const EMBED_MAX_HEIGHT = 600

/** 托管页地址。lang 只有 zh/en 两档，theme 只有 light/dark 两档，其余一律回落。 */
export function buildEmbedUrl(baseUrl, { lang, theme } = {}) {
  const base = String(baseUrl || '').replace(/\/+$/, '')
  const l = String(lang || '').toLowerCase().startsWith('en') ? 'en' : 'zh'
  const t = theme === 'dark' ? 'dark' : 'light'
  return `${base}/captcha-embed?lang=${l}&theme=${t}`
}

/** 取 URL 的 origin；解析不了回空串（空串不会等于任何真实 event.origin，等于全拒）。 */
export function originOf(url) {
  try {
    return new URL(String(url)).origin
  } catch (e) {
    return ''
  }
}

/**
 * 过滤一条 message 事件，合格时返回 data，否则 null。
 *
 * 两道判据**缺一不可**，互相补的是对方看不到的那一半：
 * - `event.source === expectedSource`（我们那个 iframe 的 contentWindow）：
 *   父页是 `file://`，它自己的 origin 是 `null`，同一窗口里别的 frame、打开者、
 *   扩展注入的脚本都能往这里 post；只认这一个窗口对象才知道消息来自我们挂的那个框。
 * - `event.origin === expectedOrigin`（官网站点的 origin）：
 *   窗口对象在导航后**不变**——框里的页面若被跳走（控件里的链接、重定向、被劫持），
 *   `source` 仍然相等，只有 origin 能说明此刻框里跑的还是官网。
 */
export function acceptMessage(event, { expectedSource, expectedOrigin }) {
  if (!event || !expectedSource || !expectedOrigin) return null
  if (event.source !== expectedSource) return null
  if (event.origin !== expectedOrigin) return null
  const data = event.data
  if (!data || typeof data !== 'object') return null
  if (data.source !== MESSAGE_SOURCE || typeof data.type !== 'string') return null
  return data
}

// webview 桥消息的「来源」哨兵：preload 经 ipc-message 交过来的消息只可能出自我们挂的那个
// webview（页面拿不到 ipcRenderer），source 那一半天然成立，origin 那一半仍要判。
const BRIDGE_SOURCE = Object.freeze({ bridge: MESSAGE_SOURCE })

/**
 * 过滤一条 webview 桥消息（`{ origin, data }`，由 `desktop/preload/captcha-webview-preload.js`
 * 经 sendToHost 交来），合格时返回 data，否则 null。
 *
 * 为什么桌面壳走 webview（dev-board#863）：主窗口 webPreferences.webSecurity=false，
 * 嵌在这种 WebContents 里的 Turnstile 挑战帧会被 Chromium 以「bad IPC message, reason 1」
 * 杀掉渲染进程，控件卡死（300030），永远拿不到 token；webview 是 web security 开着的
 * 独立 guest。`origin` 是 preload 在 guest 里读到的 `location.origin`——guest 被跳走时
 * 它跟着变，所以这里仍按官网 origin 卡一道，与 iframe 那条的 origin 判据同义。
 */
export function acceptBridgeMessage(payload, { expectedOrigin }) {
  if (!payload || typeof payload !== 'object') return null
  return acceptMessage(
    { source: BRIDGE_SOURCE, origin: payload.origin, data: payload.data },
    { expectedSource: BRIDGE_SOURCE, expectedOrigin },
  )
}

/** size 消息的高度：非有限数/非正数回 null（不改尺寸），过大截断。 */
export function normalizeHeight(h) {
  const n = Number(h)
  if (!Number.isFinite(n) || n <= 0) return null
  return Math.min(Math.round(n), EMBED_MAX_HEIGHT)
}

/**
 * 父页侧状态机。
 *
 * - `ready` 之前调 `getToken` 排队，ready 到了再发请求；等 ready 另有上限（`readyTimeoutMs`），
 *   托管页加载不出来时不让「获取验证码」按钮永远转圈。到点仍没 ready 时置 `state.loadFailed`
 *   ——这是「组件根本没加载出来」，与「控件在、但没通过」是两回事，调用方据此给不同提示
 *   （dev-board#1056）；之后若 ready 迟到，标记随之清掉。
 * - 每次取 token 先发 `reset` 再发 `get-token`：token 一次性，不 reset 的话重发会带上已核销的那枚。
 * - 请求发出后 `timeoutMs`（默认 8 秒）内没拿到非空 token 回空串。
 * - **交互式挑战**：Turnstile 平时隐形（interaction-only），判定可疑时才长出勾选框要人点
 *   （托管页发 `size` 且高度 > 0）。这时 8 秒对人来说根本不够——到点回空串、用户点完勾选框
 *   再按「发送」又会 reset 出一道新挑战，永远绕不出去。所以控件处于展开态时，在等的请求
 *   放宽到 `interactiveTimeoutMs`（默认 60 秒，与托管页自己轮询 token 的上限一致）。
 * - 等待期间收到的**空串 token 不结束等待**：reset 之后控件可能先回一枚空串（重置回调），
 *   把它当「未通过」会让每次取 token 都立刻失败；真失败由 `error` 消息或超时收口。
 * - **没人在等时自动产出的 token 留作备用**（dev-board#2492）：Turnstile 装上就自动跑一遍挑战，
 *   reset 后重跑一遍要 3-6 秒（2026-12-17 Electron 45 webview 实测 2.7-6.3 秒，网络慢的 Windows
 *   更久），点「发送」时才 reset 重取，桌面端 3 秒兜底必然先到，用户就被推去图片验证。
 *   备用 token 没交出去过、且未满 `spareMaxAgeMs`（Turnstile token 5 分钟过期，留一分钟余量）
 *   时 getToken 直接交出，不再 reset。交出一枚 token `prefetchDelayMs`（默认 15 秒）后发一次
 *   `reset`，让控件在后台预取下一枚，供 60 秒冷却后的重发使用；推迟是为了不在官网核销刚交出的
 *   那枚之前就重置控件（Cloudflare 文档没说 reset 会不会作废已发出的 token）。
 *   交出过的 token（控件回调会再报一次同一枚）不再收下。
 * - 并发调用共用同一个在途请求。
 *
 * @param {object} opts
 * @param {(msg: object) => void} opts.post 发给托管页（调用方负责 targetOrigin）
 * @param {(height: number) => void} [opts.onSize]
 * @param {() => void} [opts.onDisabled]
 * @param {number} [opts.timeoutMs=8000]
 * @param {number} [opts.readyTimeoutMs=15000]
 * @param {number} [opts.interactiveTimeoutMs=60000]
 * @param {number} [opts.spareMaxAgeMs=240000]
 * @param {number} [opts.prefetchDelayMs=15000]
 * @param {Function} [opts.setTimer=setTimeout]
 * @param {Function} [opts.clearTimer=clearTimeout]
 * @param {() => number} [opts.now=Date.now]
 */
export function createEmbedController(opts) {
  const {
    post,
    onSize = () => {},
    onDisabled = () => {},
    timeoutMs = 8000,
    readyTimeoutMs = 15000,
    interactiveTimeoutMs = 60000,
    spareMaxAgeMs = 240000,
    prefetchDelayMs = 15000,
    setTimer = (fn, ms) => setTimeout(fn, ms),
    clearTimer = (id) => clearTimeout(id),
    now = () => Date.now(),
  } = opts || {}

  // errored：托管页报过 error（如 Cloudflare 脚本被拦）且之后没再出过 token，供调用方判断控件是否真能用
  const state = { ready: false, disabled: false, destroyed: false, provider: '', interactive: false, loadFailed: false, errored: false }
  let inflight = null // { promise, resolve, timer, requested }
  let spare = null // { token, at }：没人在等时控件自动产出的、还没交出去过的 token
  const issued = [] // 最近交出去的几枚 token；控件回调会把同一枚再报一次，不能再当备用
  let prefetchTimer = null

  /** 交出一枚 token：记下它，稍后让控件在后台预取下一枚。 */
  function issue(token) {
    spare = null
    issued.push(token)
    if (issued.length > 4) issued.shift()
    if (prefetchTimer != null) clearTimer(prefetchTimer)
    prefetchTimer = setTimer(() => {
      prefetchTimer = null
      // 已经有人在取（取的时候本来就先 reset）或控件已拆，就不必再预取
      if (!state.destroyed && !state.disabled && !inflight) post({ source: MESSAGE_SOURCE, type: 'reset' })
    }, prefetchDelayMs)
  }

  function settle(token) {
    if (!inflight) return
    const cur = inflight
    inflight = null
    if (cur.timer != null) clearTimer(cur.timer)
    if (token) issue(token)
    cur.resolve(token)
  }

  function sendRequest() {
    if (!inflight || inflight.requested) return
    inflight.requested = true
    if (inflight.timer != null) clearTimer(inflight.timer)
    inflight.timer = setTimer(() => settle(''), state.interactive ? interactiveTimeoutMs : timeoutMs)
    post({ source: MESSAGE_SOURCE, type: 'reset' })
    post({ source: MESSAGE_SOURCE, type: 'get-token' })
  }

  function handle(data) {
    if (state.destroyed || !data) return
    switch (data.type) {
      case 'ready':
        state.ready = true
        state.loadFailed = false
        state.provider = typeof data.provider === 'string' ? data.provider : ''
        sendRequest()
        break
      case 'token':
        // 交出过的 token 已被（或将被）官网核销，无论有没有人在等都不再收
        if (typeof data.token !== 'string' || !data.token || issued.includes(data.token)) break
        state.errored = false
        if (inflight && inflight.requested) settle(data.token)
        else if (!inflight) spare = { token: data.token, at: now() }
        break
      case 'error':
        state.errored = true
        spare = null
        if (inflight && inflight.requested) settle('')
        break
      case 'size': {
        const h = normalizeHeight(data.height)
        if (h != null) onSize(h)
        const wasInteractive = state.interactive
        state.interactive = h != null
        // 控件在等待中长出来了：人要点勾选框，把在等的请求放宽到交互上限
        if (state.interactive && !wasInteractive && inflight && inflight.requested) {
          if (inflight.timer != null) clearTimer(inflight.timer)
          inflight.timer = setTimer(() => settle(''), interactiveTimeoutMs)
        }
        break
      }
      case 'disabled':
        state.disabled = true
        spare = null
        onDisabled()
        settle('')
        break
      default:
        break
    }
  }

  function getToken() {
    if (state.destroyed || state.disabled) return Promise.resolve('')
    if (inflight) return inflight.promise
    if (spare && now() - spare.at < spareMaxAgeMs) {
      const token = spare.token
      issue(token)
      return Promise.resolve(token)
    }
    spare = null
    let resolve
    const promise = new Promise((r) => { resolve = r })
    inflight = { promise, resolve, timer: null, requested: false }
    if (state.ready) {
      sendRequest()
    } else {
      inflight.timer = setTimer(() => {
        if (!state.ready) state.loadFailed = true
        settle('')
      }, readyTimeoutMs)
    }
    return promise
  }

  function destroy() {
    state.destroyed = true
    spare = null
    if (prefetchTimer != null) { clearTimer(prefetchTimer); prefetchTimer = null }
    settle('')
  }

  return { handle, getToken, destroy, state }
}
