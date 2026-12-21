// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { cursorRectToPixels, nativeCursorRectToPixels } from './zetaOfficeImeOverlay.js'
import { isFresh, visibleFindings } from '../utils/inlineReviewGrouping.js'
import editorZh from '../locales/zh-CN/editor.js'
import editorEn from '../locales/en-US/editor.js'

// 贴边把手：宽度够点中（16px，hover 再宽 4px），高度与浮球同量级。右侧留出引擎
// 自画的纵向滚动条那一条，把手不压滚动条。
// BALL_CLEARANCE（Round-4 Bug #13）：浮球停在默认右下角时给画布底边留出安全带，避免遮挡末行正文。
const DOCK_WIDTH = 16, DOCK_HEIGHT = 48, SCROLLBAR_GUTTER = 18, BALL_CLEARANCE = 34

// Strings live in the locale files (editor.reviewBall, dev-board#2129). `dictionary` is the app locale's
// block, loaded by the editor page for any of the 20 languages; zh-CN / en-US are built in as the fallback.
function reviewBallLabels(language, dictionary) {
  const english = Boolean(language && !String(language).startsWith('zh'))
  const base = (english ? editorEn : editorZh).reviewBall
  const t = { ...base, ...(dictionary || {}), blocked: { ...base.blocked, ...(dictionary?.blocked || {}) } }
  const count = t.count
  return { ...t, count: n => String(count).replace('{n}', n) }
}

/**
 * 正文里的那一层：只有一颗浮球和光标旁的小标记（dev-board#723/#724）。
 *
 * WHY：380px 的浮窗压着正文、关不掉，律师读一段要先把它拖开。清单搬到宿主右栏的
 * 审阅面板（「AI 审校」标签），这里只保留「有几条」和「点一下打开」。
 * 显示、检查、忽略都不改文档；浮球位置与显隐是本机习惯，不落进 docx。
 *
 * dev-board#749：AI 审校的开关也搬到这颗浮球上（工具栏不再有「审校」按钮）——
 * 开关必须和它控制的那个东西待在一起。浮球主体仍是「打开清单」，右半边的 ▾
 * 弹出三项小菜单（开/关、立即跑一次、隐藏浮球）。**浮球不再随开关消失**：
 * 关掉之后还得有地方再打开它。规则检查始终在跑，所以计数在关闭态照常显示。
 *
 * dev-board#866：「隐藏正文浮球」改成「收起到边缘」。真隐藏之后唯一的找回入口在右栏
 * 面板里，面板关着的人根本不知道去哪找。现在收起 = 浮球贴到它所在那一侧的边缘，
 * 只露一截可点的把手（.awd-ir-dock），点一下就展开回原位。持久化沿用原来的
 * hidden 偏好（协议字段与存储键都没改，只是语义从「不挂」变成「贴边」）。
 */
export function attachInlineReview({ canvas, input, execute, transport, language = 'zh-CN', dictionary, overlayContainer, bounds, onReserveBottom }) {
  const doc = canvas.ownerDocument, view = doc.defaultView
  const viewportBounds = () => bounds?.() || { left: 0, top: 0, right: view.innerWidth, bottom: view.innerHeight, width: view.innerWidth, height: view.innerHeight }
  const queryRoot = overlayContainer || doc
  const t = reviewBallLabels(language, dictionary)
  let autocomplete = { session: '', available: false, enabled: false, error: '' }
  let state = { session: '', ai: true, hidden: false, revision: null, status: 'disabled', findings: [], deepStatus: 'idle', autoBlocked: '' }
  let generation = 0, sequence = 0, timer = 0, disposed = false, composing = false, inFlight = false, again = false
  let anchor = null, click = null, context = null
  let ballPosition = null, ballSize = { width: 64, height: 32 }, drag = null, storageKey = ''
  const root = doc.createElement('div'); root.className = 'awd-inline-review'
  // 色值全部走 editor.html 头部那套 --awd-*：本 composable 注入的是编辑器页自己的
  // document（canvas.ownerDocument，桌面壳里是 <webview> 的独立文档），宿主 App.vue
  // 的 :root 令牌继承不进来，所以令牌表由 editor.html 自带一份。深浅两套靠
  // html.theme-dark 上的令牌取值切换，这里不再写 .theme-dark 分支。
  const style = doc.createElement('style')
  style.textContent = `.awd-inline-review{position:fixed;inset:0;z-index:9998;pointer-events:none;font:13px/1.5 system-ui,sans-serif;color:var(--awd-text)}.awd-inline-review button{font:inherit;color:inherit;border:1px solid var(--awd-border);border-radius:6px;background:var(--awd-surface);padding:5px 9px;cursor:pointer}.awd-inline-review button:focus-visible{outline:2px solid var(--awd-accent-text);outline-offset:2px}.awd-ir-ball{pointer-events:auto;position:absolute;right:${SCROLLBAR_GUTTER + 6}px;bottom:4px;display:flex;align-items:center;border:1px solid var(--awd-border);border-radius:999px;background:var(--awd-surface);box-shadow:var(--awd-shadow-sm);cursor:pointer;user-select:none;font-size:12px}.awd-ir-ball.busy{opacity:.7}.awd-ir-ball.off{opacity:.6}.awd-inline-review .awd-ir-ball button{border:0;background:none;border-radius:999px;padding:3px 8px;line-height:1.4}.awd-ir-open{display:flex;align-items:center;gap:5px}.awd-ir-more{padding-left:4px!important;opacity:.75}.awd-ir-ball-i{font-weight:600}.awd-ir-ball-n{min-width:17px;padding:0 5px;border-radius:999px;background:var(--awd-accent);color:var(--awd-text-on-accent);font-size:11px;text-align:center}.awd-ir-ball.off .awd-ir-ball-n{background:var(--awd-surface-3);color:var(--awd-text-2)}.awd-ir-autocomplete-state{padding:var(--awd-space-2,8px) var(--awd-space-2,8px) var(--awd-space-1,4px);color:var(--awd-text-2);font-size:var(--awd-font-size-body,13px);border-top:1px solid var(--awd-border)}.awd-ir-preference-error{max-width:20em;padding:var(--awd-space-1,4px) var(--awd-space-2,8px);color:var(--awd-danger-text);font-size:var(--awd-font-size-body,13px)}.awd-ir-menu{pointer-events:auto;position:absolute;display:flex;flex-direction:column;gap:2px;min-width:160px;padding:4px;border:1px solid var(--awd-border);border-radius:8px;background:var(--awd-surface);box-shadow:var(--awd-shadow-md)}.awd-inline-review .awd-ir-menu button{border:0;background:none;text-align:left;white-space:nowrap}.awd-inline-review .awd-ir-menu button:hover{background:var(--awd-surface-2)}.awd-inline-review .awd-ir-chip{pointer-events:auto;position:absolute;padding:2px 8px;border-radius:999px;font-size:11px;line-height:1.4;box-shadow:var(--awd-shadow-sm);white-space:nowrap}.awd-inline-review .awd-ir-dock{pointer-events:auto;position:absolute;display:flex;align-items:center;justify-content:center;width:${DOCK_WIDTH}px;height:${DOCK_HEIGHT}px;padding:0;border:1px solid var(--awd-border-strong);background:var(--awd-surface);box-shadow:var(--awd-shadow-md);transition:width .12s ease,background-color .12s ease,border-color .12s ease}.awd-inline-review .awd-ir-dock.left{left:0;border-left:0;border-radius:0 12px 12px 0}.awd-inline-review .awd-ir-dock.right{border-right:0;border-radius:12px 0 0 12px}.awd-inline-review .awd-ir-dock:hover{width:${DOCK_WIDTH + 4}px;background:var(--awd-surface-2);border-color:var(--awd-accent-text)}.awd-ir-dock-g{display:block;width:3px;height:20px;border-radius:2px;background:var(--awd-accent-text);transition:height .12s ease}.awd-inline-review .awd-ir-dock:hover .awd-ir-dock-g{height:26px}.awd-ir-dock.has .awd-ir-dock-g{box-shadow:0 0 0 2px var(--awd-accent-soft)}.awd-inline-review [hidden]{display:none!important}`
  doc.head.appendChild(style); (overlayContainer || doc.body).appendChild(root)
  function button(label, action, parent) {
    const b = doc.createElement('button'); b.type = 'button'; b.textContent = label
    b.addEventListener('mousedown', e => e.preventDefault())
    b.addEventListener('click', () => { Promise.resolve().then(action).catch(() => {}) })
    parent.appendChild(b); return b
  }
  const ball = doc.createElement('div'); ball.className = 'awd-ir-ball'; ball.hidden = true; root.appendChild(ball)
  const ballOpen = button('', openPanel, ball); ballOpen.className = 'awd-ir-open'
  const ballIcon = doc.createElement('span'); ballIcon.className = 'awd-ir-ball-i'; ballIcon.textContent = t.icon
  const ballCount = doc.createElement('span'); ballCount.className = 'awd-ir-ball-n'; ballCount.hidden = true
  ballOpen.replaceChildren(ballIcon, ballCount)
  const ballMore = button('▾', toggleMenu, ball); ballMore.className = 'awd-ir-more'
  ballMore.title = t.menu; ballMore.setAttribute('aria-label', t.menu)
  ballMore.setAttribute('aria-haspopup', 'menu'); ballMore.setAttribute('aria-expanded', 'false')
  const menu = doc.createElement('div'); menu.className = 'awd-ir-menu'; menu.hidden = true
  menu.setAttribute('role', 'menu'); root.appendChild(menu)
  // 各项都是真 <button>：Tab 能走到、Enter/空格能按、Esc 关闭并把焦点还给 ▾。
  const menuAi = button('', () => { request('preferences', { ai: state.ai === false }); closeMenu() }, menu)
  const menuRun = button(t.runNow, () => { request('deep'); closeMenu() }, menu)
  const autocompleteState = doc.createElement('div'); autocompleteState.className = 'awd-ir-autocomplete-state'; autocompleteState.hidden = true; menu.appendChild(autocompleteState)
  const menuAutocomplete = button('', () => {
    if (autocomplete.available) request('autocomplete', { enabled: !autocomplete.enabled, writingSession: autocomplete.session })
  }, menu)
  menuAutocomplete.className = 'awd-ir-autocomplete-toggle'; menuAutocomplete.hidden = true
  const preferenceNotice = doc.createElement('div'); preferenceNotice.className = 'awd-ir-preference-error'; preferenceNotice.hidden = true
  preferenceNotice.setAttribute('role', 'status'); menu.appendChild(preferenceNotice)
  const menuHide = button(t.collapse, () => { request('preferences', { hidden: true }); closeMenu() }, menu)
  for (const item of [menuAi, menuRun, menuAutocomplete, menuHide]) item.setAttribute('role', 'menuitem')
  const chip = button('', openPanel, root); chip.className = 'awd-ir-chip'; chip.hidden = true
  // 收起态的把手：一个真 <button>（Tab 走得到、Enter 按得动），点一下展开回原位。
  const dock = button('', () => request('preferences', { hidden: false }), root); dock.className = 'awd-ir-dock right'; dock.hidden = true
  const dockGrip = doc.createElement('span'); dockGrip.className = 'awd-ir-dock-g'; dock.appendChild(dockGrip)
  function findings() { return visibleFindings(state.findings, null) }
  function currentFindings() { return findings().filter(f => f.paragraphIndex === context?.paragraphIndex && (!f.expectedParagraph || f.expectedParagraph === context.text)) }
  function invalidate(markStale = true) {
    generation++; clearTimeout(timer); timer = 0; context = null; chip.hidden = true
    if (markStale) state = { ...state, status: state.status === 'disabled' ? 'disabled' : 'stale' }
    renderBall()
  }
  function request(action, data) {
    if (!state.session || disposed) return
    transport.send({ __lo: 'lo-relay', type: 'inline-review-request', session: state.session, id: ++sequence, revision: state.revision, action, ...(data ? { data } : {}) })
  }
  /** 浮球/行旁标记的唯一动作：让宿主打开右栏审阅面板的「AI 审校」标签。 */
  function openPanel() { if (!drag || !drag.moved) { closeMenu(); request('open-panel') } }
  function closeMenu(focusBack) {
    if (menu.hidden) return
    menu.hidden = true; ballMore.setAttribute('aria-expanded', 'false')
    if (focusBack) ballMore.focus()
  }
  function toggleMenu() {
    if (drag && drag.moved) return
    if (!menu.hidden) { closeMenu(); return }
    menu.hidden = false; ballMore.setAttribute('aria-expanded', 'true')
    placeMenu()
    menuAi.focus()
  }
  function placeMenu() {
    if (menu.hidden) return
    const rect = ball.getBoundingClientRect(), b = viewportBounds(), width = menu.offsetWidth || 160, height = menu.offsetHeight || 96
    const left = rect.left + width + 8 > b.right ? Math.max(b.left + 8, rect.right - width) : Math.max(b.left + 8, rect.left)
    const above = rect.top - height - 6
    menu.style.left = left + 'px'
    menu.style.maxWidth = Math.max(0, b.width - 16) + 'px'; menu.style.minWidth = Math.min(160, Math.max(0, b.width - 16)) + 'px'
    menu.style.maxHeight = Math.max(0, b.height - 16) + 'px'; menu.style.overflow = 'auto'
    menu.style.top = Math.max(b.top + 8, above >= b.top + 8 ? above : Math.min(rect.bottom + 6, b.bottom - height - 8)) + 'px'
  }
  function statusLabel() {
    // AI 那一层的三态压过规则那一层的状态：浮球上只有一行字，先说最要紧的那件事。
    if (state.deepStatus === 'checking') return t.aiBusy
    if (state.ai === false) return t.aiOffState
    if (state.autoBlocked && t.blocked[state.autoBlocked]) return t.blocked[state.autoBlocked]
    return state.status === 'checking' ? t.checking
      : state.status === 'stale' ? t.stale
        : state.status === 'error' ? t.error
          : `${t.title} · ${t.count(findings().length)}`
  }
  let reservedBottom = 0
  function syncBottomClearance() {
    const next = (!ball.hidden && !ballPosition && !bounds) ? BALL_CLEARANCE : 0
    if (next === reservedBottom) return
    reservedBottom = next
    if (typeof onReserveBottom === 'function') onReserveBottom(next)
    else doc.documentElement?.style?.setProperty('--awd-cover-bottom', next + 'px')
  }
  function renderBall() {
    // 浮球不再随开关消失（dev-board#749）：开关就在它身上，藏了就没地方再打开。
    // 只有这份文档没有审校（会话结束）或宿主显式抑制（如刚生成的 AI 交办草稿）时才整个不挂；
    // 用户「收起」只是贴边（dev-board#866）。
    const live = !!state.session && state.status !== 'disabled' && state.ballSuppressed !== true
    const docked = live && state.hidden === true
    ball.hidden = !live || docked
    dock.hidden = !docked
    if (!live) chip.hidden = true
    syncBottomClearance()
    if (!live || docked) closeMenu()
    if (!live) return
    // 规则检查始终在跑，所以计数在 AI 关闭态照常显示。
    const count = findings().length
    if (docked) {
      const label = `${t.expand}（${statusLabel()}）`
      dock.title = label; dock.setAttribute('aria-label', label)
      dock.classList.toggle('has', count > 0)
      placeDock(); return
    }
    ballCount.textContent = count ? String(count) : ''
    ballCount.hidden = !count
    ball.classList.toggle('busy', state.status === 'checking' || state.deepStatus === 'checking')
    ball.classList.toggle('off', state.ai === false)
    const label = `${statusLabel()}（${t.open}）`
    ballOpen.title = label; ballOpen.setAttribute('aria-label', label)
    menuAi.textContent = state.ai === false ? t.aiOff : t.aiOn
    menuRun.disabled = state.deepStatus === 'checking' || state.writable === false
    menuAutocomplete.hidden = !autocomplete.available
    autocompleteState.hidden = !autocomplete.available
    autocompleteState.textContent = autocomplete.enabled ? t.autocompleteOn : t.autocompleteOff
    menuAutocomplete.textContent = autocomplete.enabled ? t.autocompleteDisable : t.autocompleteEnable
    menuAutocomplete.setAttribute('aria-pressed', String(autocomplete.enabled))
    menuAutocomplete.title = t.autocompleteHint
    preferenceNotice.hidden = !autocomplete.available || !autocomplete.error
    preferenceNotice.textContent = autocomplete.error ? t.preferenceFailed : ''
    placeBall(); placeMenu()
  }
  function clampPosition(pos) {
    const width = ball.offsetWidth || 64, height = ball.offsetHeight || 32, b = viewportBounds()
    return { x: Math.max(b.left + 8, Math.min(pos.x, b.right - width - 8)), y: Math.max(b.top + 8, Math.min(pos.y, b.bottom - height - 8)) }
  }
  /** 靠边吸附：松手后回到最近的一侧，只保留纵向位置；左侧避开纵标尺、右侧让开滚动条。 */
  function snapPosition(pos) {
    const width = ball.offsetWidth || 64, b = viewportBounds()
    const left = pos.x + width / 2 < b.left + b.width / 2
    return clampPosition({ x: left ? b.left + 28 : b.right - width - SCROLLBAR_GUTTER - 8, y: pos.y })
  }
  // 位置用 localStorage：客体页每开一份文档就是一个新 webview（sessionStorage 每次重来），
  // 而浮球摆在哪是跨文档的本机习惯，与 awd_sidebar_collapsed 同一口径。
  function savePosition() { try { if (storageKey && ballPosition) view.localStorage?.setItem(storageKey, JSON.stringify(ballPosition)) } catch {} }
  function placeBall() {
    if (!ballPosition && bounds) {
      const b = viewportBounds(), width = ball.offsetWidth || 64, height = ball.offsetHeight || 26
      ballPosition = { x: b.right - width - SCROLLBAR_GUTTER - 6, y: b.bottom - height - 4 }
    }
    syncBottomClearance()
    if (!ballPosition || ball.hidden) return
    ballPosition = clampPosition(ballPosition)
    ball.style.left = ballPosition.x + 'px'; ball.style.right = 'auto'; ball.style.top = ballPosition.y + 'px'; ball.style.bottom = 'auto'
    if (ball.offsetWidth) ballSize = { width: ball.offsetWidth, height: ball.offsetHeight }
  }
  /**
   * 把手贴在浮球所在那一侧（浮球在右就吸右边），纵向对着浮球的中线；没拖过的浮球
   * 在默认的右下角（避开左侧纵标尺与页边距），把手也在右下。右侧让开滚动条那一条。
   */
  function placeDock() {
    if (dock.hidden) return
    const b = viewportBounds(), right = !ballPosition || ballPosition.x + ballSize.width / 2 >= b.left + b.width / 2
    dock.classList.toggle('right', right); dock.classList.toggle('left', !right)
    // 左侧靠 .left 的 left:0；右侧用 right 定位，hover 变宽时向正文一侧长，不压滚动条。
    dock.style.left = right ? '' : b.left + 'px'
    dock.style.right = right ? (view.innerWidth - b.right + SCROLLBAR_GUTTER) + 'px' : ''
    if (ballPosition) {
      const top = ballPosition.y + (ballSize.height - DOCK_HEIGHT) / 2
      dock.style.top = Math.max(b.top + 8, Math.min(top, b.bottom - DOCK_HEIGHT - 8)) + 'px'; dock.style.bottom = 'auto'
    } else {
      // 与 .awd-ir-ball 的默认 bottom:16px 同一条中线。
      dock.style.top = 'auto'; dock.style.bottom = (view.innerHeight - b.bottom + Math.max(8, 16 + (ballSize.height - DOCK_HEIGHT) / 2)) + 'px'
    }
  }
  function renderChip() {
    chip.hidden = true
    // 收起到边缘或宿主抑制浮球就是「别打扰我」：行旁标记一起安静，计数只在把手的提示里。
    if (state.hidden === true || state.ballSuppressed === true) return
    if ((!anchor && !context?.cursorRectRaw?.nativeCaret) || !context?.available || context.hasSelection || context.revision !== state.revision || !isFresh(state) || composing || !currentFindings().length) return
    if (!queryRoot.querySelector('.awd-wa-panel')?.hidden && queryRoot.querySelector('.awd-wa-panel')) return
    const rect = nativeCursorRectToPixels(context.cursorRectRaw, canvas.getBoundingClientRect()) || cursorRectToPixels(context.cursorRectRaw, anchor)
    const b = viewportBounds()
    if (!rect || rect.top < b.top || rect.top > b.bottom - 35 || rect.left < b.left || rect.left > b.right) return
    chip.textContent = t.count(currentFindings().length); chip.hidden = false
    // dev-board#2524：固定在右侧页边空隙（避开滚动条），与当前段落齐平，绝不盖住正文文字。
    const chipWidth = chip.offsetWidth || 68, chipHeight = chip.offsetHeight || 22
    const left = Math.max(b.left + 8, b.right - SCROLLBAR_GUTTER - chipWidth - 8)
    let top = Math.max(b.top + 8, Math.min(rect.top, b.bottom - chipHeight - 12))
    if (!ball.hidden) {
      const br = ball.getBoundingClientRect()
      if (br.width > 0 && br.right > left - 6 && top + chipHeight + 4 > br.top && top < br.bottom + 4) {
        top = Math.max(b.top + 8, br.top - chipHeight - 6)
      }
    }
    chip.style.left = left + 'px'
    chip.style.top = top + 'px'
  }
  async function refreshContext() {
    if (disposed || composing || !state.session || state.status === 'disabled' || (state.status !== 'ready' && !click)) return
    if (inFlight) { again = true; return }
    inFlight = true
    const gen = generation, session = state.session, capturedClick = click
    try {
      const result = await execute('get_review_context', {})
      if (disposed || composing || gen !== generation || session !== state.session) return
      if (capturedClick && capturedClick === click && result.cursorRectRaw?.pos) {
        const raw = result.cursorRectRaw, zero = cursorRectToPixels(raw, { x: 0, y: 0 })
        if (zero) anchor = { x: capturedClick.x - zero.left, y: capturedClick.y - zero.top - zero.height / 2 }
        click = null
      }
      if (result?.revision !== state.revision) return
      context = result
      renderChip()
    } catch { /* A read failure never interrupts typing. */ }
    finally { inFlight = false; if (again) { again = false; schedule() } }
  }
  function schedule() { clearTimeout(timer); timer = setTimeout(refreshContext, 180) }
  const unsubscribe = transport.subscribe(msg => {
    if (disposed || msg?.__lo !== 'lo-relay') return
    if (msg.type === 'writing-assistance-preferences-state') {
      autocomplete = { session: msg.session || '', available: !!msg.available, enabled: !!msg.enabled, error: msg.error || '' }
      renderBall()
      return
    }
    if (msg.type !== 'inline-review-state' || !msg.session) return
    const sameRevision = msg.session === state.session && msg.revision != null && msg.revision === state.revision
    const savedContext = sameRevision ? context : null
    if (msg.session !== state.session) {
      anchor = null; click = null; ballPosition = null
      storageKey = msg.layoutKey || `awd_inline_review_panel_${msg.session}`
      try { const saved = JSON.parse(view.localStorage?.getItem(storageKey) || 'null'); if (Number.isFinite(saved?.x) && Number.isFinite(saved?.y)) ballPosition = saved } catch {}
    }
    invalidate(false); state = { ...msg, findings: Array.isArray(msg.findings) ? msg.findings.slice(0, 200) : [] }; renderBall()
    context = savedContext
    schedule()
  })
  const moved = () => { invalidate(false); schedule() }
  const onKey = e => { if (e.target === input || e.target === canvas) { click = null; invalidate(false); schedule() } }
  const onClick = e => { if (e.button !== 0) return; closeMenu(); invalidate(false); click = { x: e.clientX, y: e.clientY }; schedule() }
  const onScroll = () => { closeMenu(); generation++; clearTimeout(timer); timer = 0; context = null; chip.hidden = true; anchor = null; click = null; schedule() }
  const viewport = () => { const r = canvas.getBoundingClientRect(); return [view.innerWidth, view.innerHeight, r.x, r.y, r.width, r.height].join(':') }
  let lastViewport = viewport()
  // The LOWA endpoint also emits synthetic resize heartbeats every second.
  // Only a changed viewport invalidates the coordinate calibration.
  const onResize = () => {
    const next = viewport()
    if (next === lastViewport) return
    lastViewport = next; onScroll()
    if (ballPosition) { ballPosition = snapPosition(ballPosition); placeBall() }
    placeDock()
  }
  const onCompositionStart = () => { composing = true; click = null; invalidate(false) }
  const onCompositionEnd = () => { composing = false; schedule() }
  const onBlur = e => { if (!root.contains(e.relatedTarget)) invalidate(false) }
  const onDragDown = e => {
    if (e.button !== 0) return
    const rect = ball.getBoundingClientRect()
    drag = { dx: e.clientX - rect.left, dy: e.clientY - rect.top, x0: e.clientX, y0: e.clientY, moved: false }
    e.preventDefault()
  }
  const onDragMove = e => {
    if (!drag) return
    // 4px 阈值：手抖不算拖动，否则每次点浮球都变成「拖了一下」而打不开面板。
    if (!drag.moved && Math.abs(e.clientX - drag.x0) + Math.abs(e.clientY - drag.y0) <= 4) return
    drag.moved = true
    closeMenu()
    ballPosition = clampPosition({ x: e.clientX - drag.dx, y: e.clientY - drag.dy })
    placeBall()
  }
  const onDragUp = () => {
    if (!drag) return
    if (drag.moved && ballPosition) { ballPosition = snapPosition(ballPosition); placeBall(); savePosition() }
    const finished = drag
    // click 紧接着 mouseup 派发，等它过去再清掉拖动标记。
    view.setTimeout(() => { if (drag === finished) drag = null }, 0)
  }
  // 菜单自己的键盘：只管自己这几个按钮，不碰画布与覆盖层的按键（见 doc-editor.md
  // 「覆盖层的控制键在 document 捕获阶段还有一层代收」那条——宿主自己的 DOM 面板
  // 里的按键一概不上交）。
  const onMenuKey = e => {
    if (e.key === 'Escape') { e.stopPropagation(); closeMenu(true); return }
    if (e.key !== 'ArrowDown' && e.key !== 'ArrowUp') return
    const items = [menuAi, menuRun, menuAutocomplete, menuHide].filter(b => !b.disabled && !b.hidden)
    const at = items.indexOf(doc.activeElement)
    const next = e.key === 'ArrowDown' ? at + 1 : at - 1
    items[(next + items.length) % items.length]?.focus()
    e.preventDefault()
  }
  input.addEventListener('keydown', onKey); input.addEventListener('compositionstart', onCompositionStart); input.addEventListener('compositionend', onCompositionEnd); input.addEventListener('blur', onBlur)
  canvas.addEventListener('mouseup', onClick, true); canvas.addEventListener('wheel', onScroll, { passive: true }); view.addEventListener('resize', onResize)
  ball.addEventListener('mousedown', onDragDown); view.addEventListener('mousemove', onDragMove); view.addEventListener('mouseup', onDragUp)
  menu.addEventListener('keydown', onMenuKey)
  const completionPanel = queryRoot.querySelector('.awd-wa-panel')
  const observer = completionPanel ? new view.MutationObserver(() => {
    // The caret-adjacent chip competes with completion choices.
    if (!completionPanel.hidden) chip.hidden = true
    else renderChip()
  }) : null
  observer?.observe(completionPanel, { attributes: true, attributeFilter: ['hidden'] })
  return {
    reposition() { onResize(); placeBall(); placeDock(); placeMenu() },
    cursorMoved: moved, committed() { click = null; invalidate(); schedule() }, documentChanged: invalidate,
    destroy() {
      disposed = true; ball.hidden = true; syncBottomClearance(); invalidate(); unsubscribe?.(); observer?.disconnect()
      input.removeEventListener('keydown', onKey); input.removeEventListener('compositionstart', onCompositionStart); input.removeEventListener('compositionend', onCompositionEnd); input.removeEventListener('blur', onBlur)
      canvas.removeEventListener('mouseup', onClick, true); canvas.removeEventListener('wheel', onScroll); view.removeEventListener('resize', onResize)
      ball.removeEventListener('mousedown', onDragDown); view.removeEventListener('mousemove', onDragMove); view.removeEventListener('mouseup', onDragUp)
      menu.removeEventListener('keydown', onMenuKey)
      root.remove(); style.remove()
    },
  }
}
