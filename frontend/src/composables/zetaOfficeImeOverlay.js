// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// zetaOfficeImeOverlay.js — transparent IME overlay for the LibreOffice WASM
// canvas (Epic #43, Phase A+B). DORMANT until a page calls attachImeOverlay().
//
// WHY: Qt5-WASM gives the <canvas> no usable IME (no candidate box) — an upstream
// limitation, not a bug. To host the system IME we overlay a focusable <input> on
// the canvas:
//   - clicks pass THROUGH (pointer-events:none) so Qt still positions the LO
//     view cursor by the click coords;
//   - keystrokes + IME composition land on the overlay (it holds keyboard focus);
//   - on commit the composed/typed text is inserted at the LO view cursor via the
//     caller's `commit` callback — the SAME verified path as agent commands:
//     executor.executeCommand('insert_at_cursor', {text}).
//
// PHASE A (default, no getCursorRaw): the overlay covers the whole canvas until
// the first click, then follows the last click point — the IME candidate box
// pops there instead of the canvas top-left.
//
// PHASE B (when getCursorRaw is supplied): the overlay anchors a small box at the
// LO view cursor's pixel rect so the native candidate window appears AT the
// cursor.
//
// 组合期间将原生输入框移到正文光标上方显示，保留输入法真实光标、选区与滚动。
// 非组合期间保持透明，避免输入法下划线覆盖正文（#606）。
//
// Native mapping uses the live Writer controller caret/visible-area twips and
// the native editing window origin. It follows scrolling, zoom, keyboard moves
// and Qt snapping a margin click to text without calibrating against that click.
// Older guests without native geometry retain the click-derived fallback below;
// model viewData is only a saved snapshot and cannot track live scrolling.
//
// Control keys (Phase B, when sendCommand is supplied): Enter inserts a paragraph
// break via onEnter; Backspace/Delete delete around the cursor; arrow keys move
// the LO view cursor; desktop shortcuts (Cmd/Ctrl+Z/Y undo-redo, +A select all,
// +C/X/V clipboard, +B/I/U format toggles, Home/End(+Shift sel), Cmd/Option/Ctrl
// +arrows line-word-doc nav, Tab, Shift+Enter soft break, Esc deselect, PageUp/
// Down) — all forwarded to UNO, not applied to the empty <input>. Without
// sendCommand these keys fall through to the (harmless, empty) input.

// The STABLE half of the mapping. offset is derived live per click (see above).
// nudgeX/nudgeY are a small constant px correction for the residual between the
// click-derived anchor and the true caret (glyph-snap + caret-top vs click
// estimate) — roughly constant at a given zoom; tune once, then bake.
export const CURSOR_MAP = {
  scale: 96 / 2540, // CSS px per 1/100 mm at 100% zoom (verified exact)
  useZoom: true,
  nudgeX: 0,
  nudgeY: 0,
  // Unit of viewData scroll (VisibleTop/Left) -> 1/100 mm. 1 if viewData is
  // already 1/100 mm; set 2540/1440 (~1.7639) if a real device shows it's twips.
  viewDataToMm: 1,
}

function scaleFromZoom(raw) {
  const z = (CURSOR_MAP.useZoom && raw && raw.zoom) ? raw.zoom / 100 : 1
  return CURSOR_MAP.scale * z
}

// Scrolled view origin in 1/100 mm from get_cursor_rect's viewData, or null if
// absent. Prefer VisibleTop/Left; fall back to ViewTop/Left.
function scrollMm(raw) {
  const vd = raw && raw.viewData
  if (!vd) return null
  const k = CURSOR_MAP.viewDataToMm || 1
  const top = typeof vd.VisibleTop === 'number' ? vd.VisibleTop : vd.ViewTop
  const left = typeof vd.VisibleLeft === 'number' ? vd.VisibleLeft : vd.ViewLeft
  if (typeof top !== 'number' || typeof left !== 'number') return null
  return { x: left * k, y: top * k }
}

/**
 * Map a worker get_cursor_rect raw result to a host CSS-px rect, given the live
 * origin offset. Pure helper (exported for the spike's debug box).
 * @returns {{left,top,height}|null}
 */
export function cursorRectToPixels(raw, offset) {
  if (!raw || !raw.pos || typeof raw.pos.X !== 'number' || !offset) return null
  const s = scaleFromZoom(raw)
  const z = s / CURSOR_MAP.scale
  const sc = scrollMm(raw) || { x: 0, y: 0 }
  return {
    left: offset.x + s * (raw.pos.X - sc.x) + (CURSOR_MAP.nudgeX || 0),
    top: offset.y + s * (raw.pos.Y - sc.y) + (CURSOR_MAP.nudgeY || 0),
    height: raw.charHeightPt ? raw.charHeightPt * (96 / 72) * z : 18,
  }
}

/** Native window geometry stays correct when a margin click snaps to text,
 * and when scrolling/zooming changes the document's visible origin. */
export function nativeCursorRectToPixels(raw, surface) {
  const caret = raw?.nativeCaret
  if (!caret || !surface || ![caret.x, caret.y, caret.height, caret.frameWidth, caret.frameHeight, surface.width, surface.height].every(Number.isFinite)
    || caret.frameWidth <= 0 || caret.frameHeight <= 0 || surface.width <= 0) return null
  const scale = surface.width / caret.frameWidth
  // Qt's frame client excludes its menu bar; the canvas includes it.
  const menuHeight = Math.max(0, surface.height - caret.frameHeight * scale)
  return { left: (surface.left || 0) + caret.x * scale,
    top: (surface.top || 0) + menuHeight + caret.y * scale, height: caret.height * scale }
}

/**
 * Attach a transparent IME overlay to a LibreOffice WASM canvas.
 *
 * @param {HTMLCanvasElement} options.canvas REQUIRED. The booted qtcanvas.
 * @param {(text:string)=>(any|Promise<any>)} options.commit REQUIRED. Inserts the
 *        committed text at the LO cursor (e.g. t => executor.executeCommand(
 *        'insert_at_cursor', {text:t})).
 * @param {()=>Promise<object>} [options.getCursorRaw] OPTIONAL. Returns the
 *        worker's get_cursor_rect raw result ({pos:{X,Y}, zoom, charHeightPt}).
 *        Supplying it enables Phase B (cursor-anchored box + inline preview).
 * @param {()=>(any|Promise<any>)} [options.onEnter] OPTIONAL. Inserts a paragraph
 *        break at the LO cursor (e.g. () => executor.executeCommand(
 *        'insert_paragraph')). Without it, Enter does nothing.
 * @param {(action:string,params:object)=>Promise<any>} [options.sendCommand]
 *        OPTIONAL. A raw UI-command channel to the worker (e.g. (a,p) =>
 *        workerRequest(a,p)). Enables control-key forwarding: Backspace ->
 *        delete_backward, Delete -> delete_forward, arrow keys -> move_cursor,
 *        plus desktop shortcuts (undo/redo/select-all/clipboard/format/line-nav).
 *        Without it, those keys fall through to the (empty) input and the
 *        document is unaffected.
 * @param {()=>void} [options.onCursorMoved] OPTIONAL. Fired after every action
 *        that moves the LO cursor (commit / control key / arrow / canvas click).
 *        宿主用它刷新工具栏激活态——引擎的选区监听盖不住纯光标移动。
 * @param {()=>void} [options.onCommentRequested] Opens the host's comment form
 *        for Ctrl/Cmd+Alt+C without creating an empty native annotation.
 * @param {()=>void} [options.onSaveRequested] Ctrl/Cmd+S: ask the host to save now
 *        (the engine's own .uno:Save would only write into the WASM MEMFS).
 * @param {(step:number)=>void} [options.onTabCycleRequested] Ctrl+Alt+←/→ (Cmd+Option on mac): ask the host to switch tabs
 * @param {(msg:string)=>void} [options.onLog] optional progress/diagnostic log.
 * @returns {{element, focus, reposition, computeRect, destroy}}
 */
export function attachImeOverlay({ canvas, commit, getCursorRaw, onEnter, sendCommand, onCursorMoved, onInputCommitted, onCommitted, onAssistanceKey, onCommentRequested, onSaveRequested, onTabCycleRequested, onRecovery, getRecoveryContext, getDocumentGeneration, onError, onLog, initialActive = true, onStaleInput, onCompositionAborted, onActiveRecovered } = {}) {
  if (!canvas) throw new Error('attachImeOverlay: canvas is required')
  if (typeof commit !== 'function') throw new Error('attachImeOverlay: commit(text) is required')
  const log = (m) => { if (onLog) onLog(m) }
  let recoverySequence = 0
  const recover = event => { try { Promise.resolve(onRecovery?.(event)).catch(() => {}) } catch {} }

  const phaseB = typeof getCursorRaw === 'function'
  let positionSequence = 0, disposed = false
  let active = initialActive !== false
  let activeEpoch = 0
  const nowWall = () => (typeof performance !== 'undefined' && typeof performance.now === 'function'
    && Number.isFinite(performance.timeOrigin) && performance.timeOrigin > 1e12)
    ? performance.timeOrigin + performance.now()
    : Date.now()
  const eventWall = (e) => {
    const ts = Number(e?.timeStamp)
    if (!Number.isFinite(ts) || ts <= 0) return null
    const cur = nowWall()
    if (ts > 1e12) return Math.abs(ts - cur) <= 60000 ? ts : null
    const origin = (typeof performance !== 'undefined' && Number.isFinite(performance.timeOrigin) && performance.timeOrigin > 1e12)
      ? performance.timeOrigin
      : 0
    if (!origin) return null
    const wall = origin + ts
    return Math.abs(wall - cur) <= 60000 ? wall : null
  }
  const STALE_WALL_TOLERANCE_MS = 5
  let activatedAtWallMs = active ? nowWall() : 0
  let deactivatedAtWallMs = 0
  let suppressAbortedComposition = false
  const BARE_MODIFIERS = new Set(['Shift', 'Control', 'Alt', 'Meta', 'CapsLock', 'NumLock', 'ScrollLock'])
  const isStaleEvent = (e) => {
    if (!e || !activatedAtWallMs) return false
    const wall = eventWall(e)
    return wall != null && wall < activatedAtWallMs - STALE_WALL_TOLERANCE_MS
  }
  // A key physically pressed BEFORE this editor was deactivated belongs to this
  // old document and should finish landing instead of being silently discarded.
  const isPreDeactivationEvent = (e) => {
    if (active || !deactivatedAtWallMs) return false
    const wall = eventWall(e)
    return wall != null && wall <= deactivatedAtWallMs + STALE_WALL_TOLERANCE_MS
  }
  const notifyStale = (e, fallbackText = '') => {
    if (typeof onStaleInput !== 'function') return
    const text = fallbackText || (typeof e?.data === 'string' ? e.data : (typeof e?.key === 'string' && Array.from(e.key).length === 1 ? e.key : ''))
    try { onStaleInput({ key: e?.key || '', text }) } catch (_) { /* ignore */ }
  }
  let mapOk = phaseB     // flips false (-> Phase A) if a raw read ever throws
  let anchor = null      // {x,y} live origin offset in host px, set on canvas click
  let lastClick = null   // 最近一次画布点击（host 相对 px）——没有光标映射时的摆位依据
  let lastBox = null     // 最近一次算出的光标框，组合预览条据此贴在光标上方

  const input = document.createElement('input')
  input.setAttribute('autocomplete', 'off')
  input.setAttribute('spellcheck', 'false')
  input.setAttribute('data-lo-ime', '')
  input.setAttribute('aria-hidden', 'true')
  Object.assign(input.style, {
    position: 'absolute', top: '0', left: '0',
    margin: '0', padding: '0', border: '0', outline: '0',
    background: 'transparent', color: 'transparent', caretColor: 'transparent',
    // opacity 0 才是真的什么都不画。字设成 transparent 只管字：浏览器给组合中的
    // 文字画的输入法标记（真机上是输入法指定颜色的下划线）用的不是 color，于是
    // 正文光标后面凭空多出一根线（dev-board#606）。opacity 不动布局，输入框照旧
    // 持有焦点、几何照旧贴着光标，系统候选窗按它定位不受影响——不能改用
    // visibility/display 藏，那会连焦点和 IME 一起掐掉。
    opacity: '0',
    font: 'inherit', lineHeight: '1',
    pointerEvents: 'none', // clicks fall through to the canvas (Qt positions cursor)
    zIndex: '5',
    whiteSpace: 'pre', overflow: 'hidden',
  })

  // The overlay must live in a positioned ancestor that covers the canvas.
  const host = canvas.parentElement || canvas
  if (getComputedStyle(host).position === 'static') host.style.position = 'relative'
  host.appendChild(input)

  // Hidden preedit sizing element; the same focused input remains the native
  // IME owner and paints above the document during composition.
  const preview = document.createElement('div')
  preview.setAttribute('aria-hidden', 'true')
  Object.assign(preview.style, {
    position: 'absolute', display: 'none', zIndex: '6',
    maxWidth: '32em', padding: '2px 7px',
    // 色值走 editor.html 头部那套 --awd-*（本页是独立 document，宿主令牌继承不过来）。
    // 行内 style 里的 var() 照常解析——自定义属性挂在本文档的 documentElement 上。
    background: 'var(--awd-surface)', border: '1px solid var(--awd-border)', borderRadius: '5px',
    boxShadow: 'var(--awd-shadow-md)',
    font: '14px/1.45 system-ui, -apple-system, "PingFang SC", sans-serif',
    color: 'var(--awd-text)', whiteSpace: 'pre', overflow: 'hidden', textOverflow: 'ellipsis',
    textDecoration: 'underline', textDecorationColor: 'var(--awd-text-3)',
    pointerEvents: 'none',
  })
  // This element measures preedit only; the focused input paints the real caret.
  preview.style.visibility = 'hidden'
  host.appendChild(preview)

  function applyCover() {
    Object.assign(input.style, { left: '0', top: '0', width: '100%', height: '100%' })
    lastBox = null
    positionPreview()
  }
  function applyCursorBox(rect) {
    Object.assign(input.style, {
      left: Math.round(rect.left) + 'px',
      top: Math.round(rect.top) + 'px',
      width: '16em',
      height: Math.round(rect.height) + 'px',
    })
    lastBox = rect
    positionPreview()
  }

  // 预览条贴在光标框**上方**：系统候选窗弹在输入框下方，两者错开才不会互相盖住。
  // 顶到画布上边时翻到下方。没有光标框就退回最后点击处，再退回左上角。
  function positionPreview() {
    if (preview.style.display === 'none') return
    const box = lastBox
      || (lastClick ? { left: lastClick.x, top: Math.max(0, lastClick.y - 9), height: 18 } : { left: 8, top: 24, height: 18 })
    const above = box.top - preview.offsetHeight - 4
    const hostWidth = host.clientWidth || host.getBoundingClientRect().width || document.defaultView.innerWidth
    const availableWidth = Math.max(40, hostWidth - 8)
    const width = Math.min(availableWidth, Math.max(40, preview.offsetWidth))
    preview.style.left = Math.max(4, Math.min(Math.round(box.left), hostWidth - width - 4)) + 'px'
    preview.style.top = Math.round(above >= 2 ? above : box.top + box.height + 4) + 'px'
    Object.assign(input.style, {
      left: preview.style.left, top: preview.style.top,
      width: width + 'px', height: Math.max(26, preview.offsetHeight) + 'px',
      boxSizing: 'border-box', padding: '2px 7px',
      border: preview.style.border, borderRadius: preview.style.borderRadius,
      background: 'var(--awd-surface)', color: 'var(--awd-text)', caretColor: 'var(--awd-text)',
      opacity: '1', font: preview.style.font, lineHeight: '1.45', pointerEvents: 'auto',
    })
  }
  function showPreview(text) {
    if (!text) { hidePreview(); return }
    preview.textContent = text
    preview.style.display = 'block'
    positionPreview()
  }
  function hidePreview() {
    preview.style.display = 'none'
    Object.assign(input.style, {
      opacity: '0', color: 'transparent', caretColor: 'transparent', background: 'transparent',
      padding: '0', border: '0', borderRadius: '0', font: 'inherit', lineHeight: '1', pointerEvents: 'none',
    })
    if (lastBox) applyCursorBox(lastBox)
    else applyCover()
  }

  applyCover()

  // Re-derive the live origin offset from a canvas click: clickPx (host-relative)
  // and the cursor's doc coords AT that click give offset = clickPx - scale*pos.
  // Snap (click -> nearest glyph) leaves sub-char error, self-corrected next click.
  async function anchorFromClick(clientX, clientY) {
    if (!phaseB || !mapOk) return
    try {
      const raw = await getCursorRaw()
      if (!raw || !raw.pos) return
      const s = scaleFromZoom(raw)
      const r = host.getBoundingClientRect()
      // pos.Y is the caret's TOP; a click lands ~mid-line, so the click Y sits
      // ~half a caret-height below the caret top — subtract that so the box top
      // is near the caret top, not a half-line low. This assumes a roughly
      // center-of-line click; the residual (click-height variance, glyph snap on
      // X) is a small ~constant the maintainer zeroes once via CURSOR_MAP.nudge.
      const z = s / CURSOR_MAP.scale
      const halfCaret = raw.charHeightPt ? raw.charHeightPt * (96 / 72) * z / 2 : 8
      const sc = scrollMm(raw) || { x: 0, y: 0 }
      // origin = visible-area top-left in px (stable under scroll); see header.
      anchor = {
        x: (clientX - r.left) - s * (raw.pos.X - sc.x),
        y: (clientY - r.top) - halfCaret - s * (raw.pos.Y - sc.y),
      }
    } catch (e) {
      mapOk = false
      log('光标映射不可用，退回 Phase A 全覆盖 / cursor map unavailable: ' + (e && e.message || e))
    }
  }

  // Compute the current cursor rect in host px (native geometry needs no click). Exported via
  // the return for the spike's debug box.
  async function computeRect() {
    if (!phaseB || !mapOk) return null
    try {
      const raw = await getCursorRaw()
      const surface = canvas.getBoundingClientRect(), parent = host.getBoundingClientRect()
      const native = nativeCursorRectToPixels(raw, { left: surface.left - parent.left, top: surface.top - parent.top, width: surface.width, height: surface.height })
      // A successful native read also re-derives the live origin, so the next
      // read that cannot find the editing child (the window search has a
      // pixel tolerance and misses on fractional DPI — dev-board#725) maps from
      // real caret geometry instead of a stale click. lastClick stays the last
      // resort for a session that has never had either.
      if (native && raw && raw.pos && Number.isFinite(raw.pos.X)) {
        const s = scaleFromZoom(raw), sc = scrollMm(raw) || { x: 0, y: 0 }
        anchor = { x: native.left - s * (raw.pos.X - sc.x) - (CURSOR_MAP.nudgeX || 0),
          y: native.top - s * (raw.pos.Y - sc.y) - (CURSOR_MAP.nudgeY || 0) }
      }
      return native || cursorRectToPixels(raw, anchor)
    } catch (e) { mapOk = false; return null }
  }

  // Move the box to the current LO cursor. 拿不到光标映射时（没点过画布 / 映射
  // 失败）退回**最后一次点击处**而不是全覆盖：系统候选窗跟着输入框走，落在用户
  // 刚点的地方总比钉在画布左上角强。一次都没点过才全覆盖。
  async function reposition(reason) {
    if (disposed) return
    const sequence = ++positionSequence
    const rect = await computeRect()
    if (disposed || sequence !== positionSequence) return
    if (rect) applyCursorBox(rect)
    else if (lastClick) applyCursorBox({ left: lastClick.x, top: Math.max(0, lastClick.y - 9), height: 18 })
    else applyCover()
    // 光标动过了。覆盖层在**每一个**移动光标的动作后都会走到这里（上屏、回车、
    // 退格、方向键、快捷键、画布点击），所以这一个钩子就够宿主刷新工具栏激活态
    // ——引擎的 XSelectionChangeListener 盖不住纯光标移动，靠的就是这条补。
    if (typeof onCursorMoved === 'function') { try { onCursorMoved({ reason: reason === 'commit' ? 'commit' : 'move' }) } catch (e) { /* ignore */ } }
  }

  // The browser may report a final input before compositionend. Use that
  // explicit confirmation immediately; never infer it from Space/digit keys.
  // A later end/input pair may repeat the same text, so deduplicate only that
  // committed phrase, without swallowing cancellation or following punctuation.
  //
  // `composing` means ONE thing: the browser composition is open (start..end).
  // An early confirmation must NOT clear it — the system IME (macOS marked text)
  // keeps its session alive past that confirmation, and a flag that disagrees
  // lets the rest of the composition fall through as plain typing: raw pinyin in
  // the document, control keys stolen from the candidate window (dev-board#606).
  let compositionGeneration
  let composing = false, compositionCommitted = false, committedText = '', trailingCommit = null
  let trailingTimer = null
  const armTrailingCommit = (text) => {
    clearTimeout(trailingTimer)
    trailingCommit = text || null
    trailingTimer = trailingCommit ? setTimeout(() => { trailingCommit = null }, 0) : null
  }
  const reportError = (error, text, generation) => {
    const message = String(error?.error || error?.message || error || '编辑未完成，请重试')
    log('overlay input error: ' + message)
    if (typeof onError === 'function') onError(message, error?.code, error?.refused === true, text, ...(getDocumentGeneration ? [generation] : []))
  }
  const checked = result => {
    if (result?.undone === 0 || result?.redone === 0) return result   // nothing left to undo: no edit failed (V01)
    if (result?.success === false || result?.truncated) {
      // code: a worker refusal the host shows in the user's language (editor.inputErrors)
      // refused: the worker answered that nothing was applied (a timeout or cut-off text may have landed)
      throw Object.assign(new Error(result.error || result.message || '内容未完整处理，请缩小范围后重试'),
        { refused: result.success === false }, result.code ? { code: result.code } : {})
    }
    return result
  }
  // Every character key pressed in the input box brings an `input` event that types it. Keys whose character never came
  // are named to the user (dev-board#3203): the rest of the text may well be in the document, so nothing else shows it.
  // A key that something on this page took (preventDefault), and every key of an input method, is not waited for.
  let awaited = [], awaitedTimer = null
  const stillAwaited = () => (awaited = awaited.filter(k => !k.event.defaultPrevented))
  const awaitCharacter = (e) => {
    if (e.target !== input || !active || disposed || e.repeat || composing || e.isComposing || e.keyCode === 229
      || e.ctrlKey || e.metaKey || e.altKey || Array.from(e.key || '').length !== 1) return
    awaited.push({ event: e, char: e.key, generation: getDocumentGeneration?.() })
    clearTimeout(awaitedTimer)
    awaitedTimer = setTimeout(() => {
      // Looked at twice: after a stall this timer can run between a key and its character.
      awaitedTimer = setTimeout(() => {
        const groups = new Map()
        for (const { generation, char } of stillAwaited()) groups.set(generation, (groups.get(generation) || '') + char)
        awaited = []
        for (const [generation, text] of groups) reportError({ message: 'typed characters never arrived', code: 'INPUT_NOT_TAKEN', refused: true }, text, generation)
      }, 300)
    }, 300)
  }
  const arrived = (t) => {
    if (!awaited.length) return
    stillAwaited()
    const chars = Array.from(t)
    for (const char of chars) {
      const i = awaited.findIndex(k => k.char === char)
      if (i >= 0) awaited.splice(i, 1)
      else if (chars.length === 1) awaited.shift() // the key gave another character (full width punctuation)
    }
  }
  const doCommit = (t, { allowPreDeactivation = false } = {}) => {
    // Emptying the box while the browser composition is open tears the DOM
    // buffer away from the IME's marked-text session (the preedit stops being
    // painted and the candidate window stays at the old anchor). compositionend
    // clears it instead.
    if (!composing) input.value = ''
    if (disposed || !t || (!active && !allowPreDeactivation)) return
    arrived(t)
    const generation = getDocumentGeneration?.(), context = getRecoveryContext?.(), id = ++recoverySequence
    recover({ kind: 'text', text: t, context, id, pending: true })
    log('IME commit')
    try { Promise.resolve(commit(t)).then(async (result) => {
      // Read the caret after insertion has completed, so suggestions follow the
      // new glyph/line instead of the position before the committed phrase.
      checked(result)
      recover({ kind: 'applied', id, location: result?.inputLocation, context })
      if (result?.success !== false && typeof onInputCommitted === 'function') onInputCommitted(t)
      await reposition('commit')
      if (result?.success !== false && typeof onCommitted === 'function') onCommitted(t)
    }).catch(error => { recover({ kind: 'failed', id, context }); reportError(error, t, generation) }) }
    catch (e) { recover({ kind: 'failed', id, context }); reportError(e, t, generation) }
  }
  input.addEventListener('compositionstart', (e) => {
    awaited = [] // the keys belong to the input method from here on
    if (!active || disposed || isStaleEvent(e)) {
      suppressAbortedComposition = true
      composing = false
      compositionCommitted = false
      committedText = ''
      input.value = ''
      hidePreview()
      return
    }
    suppressAbortedComposition = false
    compositionGeneration = getDocumentGeneration?.()
    composing = true; compositionCommitted = false; committedText = ''; armTrailingCommit(null)
  })
  input.addEventListener('compositionupdate', (e) => {
    if (!active || disposed || suppressAbortedComposition) { hidePreview(); return }
    showPreview(e.data || '')
  })
  input.addEventListener('compositionend', (e) => {
    composing = false
    hidePreview()
    if (!active || disposed || suppressAbortedComposition || isStaleEvent(e)) {
      if (active) suppressAbortedComposition = false
      compositionCommitted = false; committedText = ''
      input.value = ''
      armTrailingCommit(e.data || '')
      return
    }
    // An early confirmation already typed its phrase. The end event repeats that
    // phrase on the IMEs that confirm first (#600), so type only what the IME
    // added after it — never the confirmed prefix twice, never nothing when the
    // composition went on to produce more text.
    const data = e.data || ''
    const pending = compositionCommitted && data.startsWith(committedText) ? data.slice(committedText.length) : data
    if (!compositionCommitted || pending) doCommit(pending)
    compositionCommitted = false; committedText = ''
    input.value = ''
    armTrailingCommit(data)
  })
  input.addEventListener('input', (e) => {
    if (disposed || suppressAbortedComposition) { input.value = ''; return }
    const preDeact = !active && isPreDeactivationEvent(e)
    if (!active && !preDeact) { input.value = ''; return }
    if (active && isStaleEvent(e)) {
      input.value = ''
      if (e.data) arrived(e.data)
      notifyStale(e, typeof e.data === 'string' ? e.data : '')
      return
    }
    const text = e.data != null ? e.data : input.value
    // Deletions and history edits only reshape the transparent box; committing
    // its leftover value would type raw preedit into the document.
    const inserts = !e.inputType || /^insert/.test(e.inputType)
    if (composing) {
      // Only a nonempty final insert confirms early, and only the first one.
      // Cleanup deletes, an empty input, and everything after that confirmation
      // must stay with the composition until its real compositionend.
      if (compositionCommitted || !inserts || !text
        || (e.isComposing !== false && e.inputType !== 'insertFromComposition')) {
        if (compositionCommitted) hidePreview()
        else showPreview(input.value)
        return
      }
      // Type the confirmed phrase now (#600), but leave the composition state as
      // the browser reports it — compositionend owns `composing` and the box.
      compositionCommitted = true; committedText = text
      hidePreview()
      doCommit(text, { allowPreDeactivation: preDeact })
      return
    }
    if (!inserts) { input.value = ''; return }
    if (trailingCommit !== null) {
      const duplicate = text === trailingCommit
      armTrailingCommit(null)
      if (duplicate) { input.value = ''; return }
    }
    doCommit(text, { allowPreDeactivation: preDeact })
  })

  // Forward a worker UI command, then move the box to the (now-moved) cursor.
  const forward = (action, params, label) => {
    const generation = getDocumentGeneration?.(), context = getRecoveryContext?.()
    log('IME 覆盖层 → ' + label)
    try { Promise.resolve(sendCommand(action, params || {})).then(checked).then(result => {
      if (action === 'ui_command' && params?.name === 'escape') recover({ kind: 'discard', context })
      else if (action === 'tab_key') recover({ kind: 'submit', context })
      return reposition(result)
    }).catch(error => reportError(error, undefined, generation)) }
    catch (err) { reportError(err, undefined, generation) }
  }
  const ARROW_DIR = { ArrowLeft: 'left', ArrowRight: 'right', ArrowUp: 'up', ArrowDown: 'down' }
  const isMac = /Mac/i.test((navigator && navigator.platform) || '')
  let nativeMenuOpen = false
  let clickHandoff = false
  let clickHandoffTimer = null
  let pressHeld = false
  const clearClickHandoff = () => {
    clickHandoff = false
    pressHeld = false
    if (clickHandoffTimer) { clearTimeout(clickHandoffTimer); clickHandoffTimer = null }
  }
  const armClickHandoff = (ms = 250) => {
    clearClickHandoff()
    clickHandoff = true
    clickHandoffTimer = setTimeout(() => { clickHandoffTimer = null; clickHandoff = false }, ms)
  }
  const isSecondaryClick = (e) => e.button !== 0 || (isMac && e.ctrlKey)
  const isMenuKey = (e) => (
    e.key === 'ContextMenu'
    || e.key === 'F10'
    || (!isMac && ((e.key === 'Alt' && !e.ctrlKey && !e.metaKey) || (e.altKey && !e.ctrlKey && !e.metaKey && !ARROW_DIR[e.key])))
  )
  // Coming back to this page focuses the input first and the canvas right after it: a held press still expects its keys.
  const onInputFocus = () => { nativeMenuOpen = false; if (!pressHeld) clearClickHandoff() }
  input.addEventListener('focus', onInputFocus)

  // Clipboard: the document selection lives in LO (not the DOM), so native
  // copy/cut/paste can't see it — bridge through navigator.clipboard + the
  // worker's selection primitives instead. Paste replaces the selection (same
  // as desktop); multi-line text becomes real paragraph breaks downstream.
  const copySelection = (cut) => {
    const generation = getDocumentGeneration?.()
    log('IME 覆盖层 → ' + (cut ? 'Cmd+X 剪切 / cut' : 'Cmd+C 复制 / copy'))
    Promise.resolve(sendCommand('get_selection', { clipboard: true }))
      .then(checked)
      .then((r) => {
        const text = r && r.text
        if (!text) return
        return navigator.clipboard.writeText(text).then(() => {
          // selection-aware tracked delete — same engine path as Backspace
          if (cut && generation !== getDocumentGeneration?.()) throw { refused: true, code: 'INPUT_NOT_TAKEN' }
          if (cut) return Promise.resolve(sendCommand('delete_backward', { clipboard: true })).then(checked).then(reposition)
        })
      })
      .catch(error => reportError(error, undefined, generation))
  }
  const pasteClipboard = () => {
    const generation = getDocumentGeneration?.(), context = getRecoveryContext?.()
    navigator.clipboard.readText()
      .then((t) => {
        if (!t) return
        const id = ++recoverySequence
        recover({ kind: 'text', text: t, context, id, pending: true })
        log('IME paste')
        if (generation !== getDocumentGeneration?.()) return reportError({ refused: true, code: 'INPUT_NOT_TAKEN' }, t, generation)
        return Promise.resolve(sendCommand('replace_selection', { text: t, clipboard: true })).then(checked).then(result => {
          recover({ kind: 'applied', id, location: result?.inputLocation, context }); return reposition(result)
        }).catch(error => {
          recover({ kind: 'failed', id, context })
          const chars = Array.from(t)
          reportError(error, chars.length > 40 ? chars.slice(0, 40).join('') + '…' : t, generation)
        })
      })
      .catch(error => reportError(error, undefined, generation))
  }

  // Control keys -> UNO (NOT into the single-line input). Only when NOT composing:
  // during composition these keys drive the IME candidate window. Enter routes to
  // onEnter; Backspace/arrows route through sendCommand (skipped if not supplied,
  // letting them fall through to the harmless empty input).
  const onKeyDown = (e) => {
    if (disposed) return
    if (!active && !isPreDeactivationEvent(e)) {
      e.preventDefault()
      e.stopPropagation()
      return
    }
    if (active && isStaleEvent(e)) {
      if (!BARE_MODIFIERS.has(e.key)) {
        e.preventDefault()
        e.stopPropagation()
        notifyStale(e)
      }
      return
    }
    if (composing || e.isComposing || e.keyCode === 229) return
    suppressAbortedComposition = false
    // A real keystroke starts its own input; only an IME echo may repeat the commit.
    armTrailingCommit(null)
    if (isMenuKey(e)) {
      nativeMenuOpen = true
      clearClickHandoff()
    }
    // Option can change e.key to a printable symbol on macOS; code retains C.
    if ((e.metaKey || e.ctrlKey) && e.altKey && !e.shiftKey
      && (e.code === 'KeyC' || String(e.key).toLowerCase() === 'c')
      && typeof onCommentRequested === 'function') {
      e.preventDefault()
      e.stopPropagation()
      if (!e.repeat) onCommentRequested()
      return
    }
    if ((e.metaKey || e.ctrlKey) && !e.altKey && !e.shiftKey
      && (e.code === 'KeyS' || String(e.key).toLowerCase() === 's')
      && typeof onSaveRequested === 'function') {
      e.preventDefault()
      e.stopPropagation()
      if (!e.repeat) onSaveRequested()
      return
    }
    // The workbench's next/previous tab shortcut (Alt+CmdOrCtrl+Right/Left). The Ctrl/Cmd arrow branch below would
    // take it as a word/line move, so it never switched files from the document body (dev-board#3089).
    if ((isMac ? e.metaKey : e.ctrlKey) && e.altKey && !e.shiftKey
      && (e.key === 'ArrowLeft' || e.key === 'ArrowRight')
      && typeof onTabCycleRequested === 'function') {
      e.preventDefault()
      e.stopPropagation()
      if (!e.repeat) onTabCycleRequested(e.key === 'ArrowRight' ? 1 : -1)
      return
    }
    if (typeof onAssistanceKey === 'function' && onAssistanceKey(e)) return
    if (e.key === 'Enter') {
      e.preventDefault()
      // Shift+Enter = soft line break (same paragraph), like the desktop app.
      if (e.shiftKey && typeof sendCommand === 'function') {
        forward('ui_command', { name: 'line_break' }, 'Shift+Enter 软回车 / line break')
        return
      }
      if (typeof onEnter !== 'function') return
      const generation = getDocumentGeneration?.(), context = getRecoveryContext?.()
      log('IME 覆盖层 → 回车换行 / paragraph break')
      try { Promise.resolve(onEnter()).then(checked).then(result => { recover({ kind: 'submit', context }); return reposition(result) }).catch(error => reportError(error, undefined, generation)) }
      catch (err) { reportError(err, undefined, generation) }
      return
    }
    if (typeof sendCommand !== 'function') return
    // Desktop shortcuts (Cmd on mac / Ctrl on win). Unmatched mod-combos fall
    // through UNPREVENTED so host-level accelerators keep working (Cmd/Ctrl+S is handled above).
    if (e.metaKey || e.ctrlKey) {
      const k = String(e.key).toLowerCase()
      if (k === 'z') {
        e.preventDefault()
        forward(e.shiftKey ? 'redo' : 'undo', {}, e.shiftKey ? '重做 / redo' : '撤销 / undo')
      } else if (k === 'y') {
        e.preventDefault()
        forward('redo', {}, '重做 / redo')
      } else if (k === 'a') {
        e.preventDefault()
        forward('ui_command', { name: 'select_all' }, '全选 / select all')
      } else if (k === 'b' || k === 'i' || k === 'u') {
        e.preventDefault()
        const name = k === 'b' ? 'bold' : k === 'i' ? 'italic' : 'underline'
        forward('ui_command', { name }, '格式 ' + name)
      } else if (k === 'c') {
        e.preventDefault(); copySelection(false)
      } else if (k === 'x') {
        e.preventDefault(); copySelection(true)
      } else if (k === 'v') {
        e.preventDefault(); pasteClipboard()
      } else if (e.key === 'ArrowLeft' || e.key === 'ArrowRight') {
        // mac：Cmd+←/→ = 行首/行尾；Windows：Ctrl+←/→ = 上一词/下一词。
        // Shift 叠加 = 同方向选择。
        e.preventDefault()
        const left = e.key === 'ArrowLeft'
        const base = isMac ? (left ? 'line_start' : 'line_end') : (left ? 'word_left' : 'word_right')
        const name = e.shiftKey ? base + '_sel' : base
        forward('ui_command', { name }, name)
      } else if (e.key === 'ArrowUp' || e.key === 'ArrowDown') {
        // mac 惯用 Cmd+↑/↓ = 文首/文尾
        e.preventDefault()
        forward('goto', { type: e.key === 'ArrowUp' ? 'start' : 'end' }, e.key === 'ArrowUp' ? '文首 / doc start' : '文尾 / doc end')
      }
      return
    }
    // Option/Alt+←/→ = 上一词/下一词（mac 惯用；Shift 叠加选择）
    if (e.altKey && (e.key === 'ArrowLeft' || e.key === 'ArrowRight')) {
      e.preventDefault()
      const base = e.key === 'ArrowLeft' ? 'word_left' : 'word_right'
      const name = e.shiftKey ? base + '_sel' : base
      forward('ui_command', { name }, name)
      return
    }
    if (e.key === 'Home' || e.key === 'End') {
      e.preventDefault()
      const base = e.key === 'Home' ? 'line_start' : 'line_end'
      const name = e.shiftKey ? base + '_sel' : base
      forward('ui_command', { name }, e.key + (e.shiftKey ? '+Shift 选择' : ''))
      return
    }
    if (e.key === 'PageUp' || e.key === 'PageDown') {
      e.preventDefault()
      forward('ui_command', { name: e.key === 'PageUp' ? 'page_up' : 'page_down' }, e.key)
      return
    }
    // Esc 按事件落点分两路（v0.44.1 真机走查 D1，都是真机实测出来的）：
    //   · 落在**画布**上（Qt 把焦点抢过去了，典型是 Writer 自己的原生右键弹窗开着）
    //     → 一个字都不碰，让它继续冒泡给引擎。引擎自己的按键处理是**唯一**关得掉
    //     那个弹窗的路子（宿主一 stopPropagation 它就关不掉了），而且不碰全屏、
    //     不清选区。
    //   · 落在**覆盖层输入框**上（正常打字状态）→ 引擎不管它（Chromium/Qt 不从
    //     <input> 里抢键：实测这种 Esc 引擎的选区一动不动），所以宿主自己取消选区。
    // 两路都**不派发 `.uno:Escape`**：那条槽会把全屏帧退出全屏（画布里冒出
    // 「未命名 1 — ZetaOffice Writer」标题栏的小窗），而且异步生效、补不回来。
    // worker 里的 ui_command escape 已经改成视图光标塌陷，见 deselect()。
    if (e.key === 'Escape') {
      if (e.target !== input) return
      e.preventDefault()
      forward('ui_command', { name: 'escape' }, 'Esc 取消选区 / deselect')
      return
    }
    // F9 = 更新域（dev-board#3118）。落在画布上的引擎自己会做，这里再转一次就做了两遍。
    if (e.key === 'F9' && !e.shiftKey && !e.altKey) {
      if (e.target !== input) return
      e.preventDefault()
      forward('ui_command', { name: 'update_fields' }, 'F9 更新域 / update fields')
      return
    }
    if (e.key === 'Tab') {
      // 浏览器默认的焦点切换在画布上无意义，一律吃掉。Word/Writer 语义下 Tab 是
      // 两件事：表格里跳下一格（Shift+Tab 上一格）、正文里插制表符。光标属于哪个
      // story 只有引擎知道，所以两边都交给 worker 的 tab_key 一条动作裁决。
      e.preventDefault()
      forward('tab_key', { shift: e.shiftKey }, e.shiftKey ? 'Shift+Tab 上一格 / 制表符' : 'Tab 下一格 / 制表符')
      return
    }
    if (e.key === 'Backspace') {
      e.preventDefault()
      forward('delete_backward', {}, 'Backspace 删除 / delete')
    } else if (e.key === 'Delete') {
      e.preventDefault()
      forward('delete_forward', {}, 'Delete 前删 / forward delete')
    } else if (ARROW_DIR[e.key]) {
      e.preventDefault()
      forward('move_cursor', { dir: ARROW_DIR[e.key], extend: e.shiftKey }, '方向键 ' + ARROW_DIR[e.key] + (e.shiftKey ? '+选择' : ''))
    }
  }
  input.addEventListener('keydown', onKeyDown)

  // 捕获阶段的兜底：候选卡片可见时 Tab/Enter/方向键必须由宿主先处理，而按键
  // 不一定落在覆盖层输入框上——Qt 会在某些操作后把焦点抢回画布，合成键事件也可能
  // 直接打在画布上（真机：候选出现后按 Tab 没反应，只能用鼠标点）。落在画布/文档
  // 本身的按键在 document 捕获阶段就交给同一个处理器，处理掉的再 stopPropagation，
  // 引擎（与浏览器默认的焦点跳转）都摸不到它。
  // 只接画布与文档本身：宿主自己的 DOM 面板（写作辅助 / 即时审校 / 审阅气泡）里的
  // 按键一概不碰，它们有自己的键盘处理；输入框自己的事件也不碰（上面那个监听器
  // 已经处理过，不能处理两遍）。
  const doc = canvas.ownerDocument || document
  const onDocKeyDownCapture = (e) => {
    if (disposed) return
    if (!active && !isPreDeactivationEvent(e)) {
      e.preventDefault()
      e.stopPropagation()
      if (typeof e.stopImmediatePropagation === 'function') e.stopImmediatePropagation()
      return
    }
    awaitCharacter(e)
    if (e.target !== canvas && e.target !== doc && e.target !== doc.body && e.target !== doc.documentElement) return
    if (isMenuKey(e)) {
      nativeMenuOpen = true
      clearClickHandoff()
    }
    onKeyDown(e)
    if (e.defaultPrevented) { e.stopPropagation(); return }
    // Only intercept plain printable keys during the brief post-left-click focus handoff
    // (when focus is still on #qtcanvas before mouseup hands it to the overlay input), or
    // when focus fell onto document/body outside #qtcanvas with no menu active. Never hijack
    // keys belonging to native context menus, top dropdowns, or dialogs on #qtcanvas (dev-board#3081).
    const canInterceptPrintable = !nativeMenuOpen && (e.target !== canvas || clickHandoff)
    if (canInterceptPrintable && !composing && !e.isComposing && e.keyCode !== 229
      && !e.ctrlKey && !e.metaKey && !e.altKey
      && typeof e.key === 'string' && Array.from(e.key).length === 1) {
      e.preventDefault()
      e.stopPropagation()
      clearClickHandoff()
      // A key pressed before the switch still belongs to this file: commit it, but do not take focus back (dev-board#3089)
      if (active) focus()
      doCommit(e.key, { allowPreDeactivation: !active })
    }
  }
  doc.addEventListener('keydown', onDocKeyDownCapture, true)
  const onContextMenu = (e) => {
    if (disposed) return
    if (e.target !== canvas && e.target !== doc && e.target !== doc.body && e.target !== doc.documentElement) return
    nativeMenuOpen = true
    clearClickHandoff()
  }
  doc.addEventListener('contextmenu', onContextMenu, true)

  // Recovery guard (dev-board#3089): clicking the visible canvas must ALWAYS
  // restore typing even if a host set-active(true) message was lost or delayed.
  // A stalled page handles the click late, so the time of the click counts, not the time it is handled: keys typed
  // after the click belong to this document.
  const recoverFromCanvasClick = (e) => {
    if (disposed || active) return
    setActive(true, { focus: false, activatedAtWallMs: eventWall(e) || 0 })
    if (typeof onActiveRecovered === 'function') {
      try { onActiveRecovered() } catch (_) { /* ignore */ }
    }
  }
  // FOCUS-RACE FIX (from the spike): a canvas click positions the LO cursor (Qt
  // handles it) but also steals keyboard focus, so the first keystroke after a
  // click would land on the canvas. Hand focus back after Qt processes the click
  // (mouseup), and at the same time re-anchor the live offset + move the box to
  // the freshly-set cursor so the candidate window shows up there.
  const onMouseDown = (e) => {
    if (disposed) return
    if (isSecondaryClick(e)) {
      nativeMenuOpen = true
      clearClickHandoff()
      return
    }
    recoverFromCanvasClick(e)
    if (!nativeMenuOpen) armClickHandoff(250)
  }
  canvas.addEventListener('mousedown', onMouseDown)
  const onMouseUp = (e) => {
    if (disposed) return
    // A secondary click opens a menu without moving the document caret. Taking
    // focus or reporting a cursor move here closes that menu on button release.
    if (isSecondaryClick(e)) {
      nativeMenuOpen = true
      clearClickHandoff()
      return
    }
    recoverFromCanvasClick(e)
    if (!active) return
    const cx = e.clientX, cy = e.clientY
    // Released on an item of the engine's menu or beside it, the menu is over. The right button left the focus on the
    // canvas: a letter right behind this click would be typed by the engine itself, where the caret was before.
    nativeMenuOpen = false
    armClickHandoff(250)
    setTimeout(() => {
      if (disposed) return
      clearClickHandoff()
      if (!active) return
      try { input.focus() } catch (err) {}
      // 光标映射不可用时就靠它摆输入框/预览条——所以每次点击都记，不看 phaseB。
      const r = host.getBoundingClientRect()
      lastClick = { x: cx - r.left, y: cy - r.top }
      anchorFromClick(cx, cy).then(reposition)
    }, 0)
  }
  canvas.addEventListener('mouseup', onMouseUp)

  const focus = () => { if (!active || disposed) return; try { input.focus() } catch (e) {} }
  // 宿主把焦点还给编辑器框体（弹窗关掉后，dev-board#883 / AwdDialog 的焦点归还）时，
  // 客体页窗口拿回焦点但页内没有任何元素聚焦（activeElement 是 body），键盘无处可去，
  // 用户得再点一下画布才能接着打字。此时交给覆盖层——它是唯一的键盘入口。
  // 画布或别的客体输入框聚焦着时 activeElement 不是 body，不碰。
  const view = doc.defaultView
  const WINDOW_BLOCK_EVENTS = ['keydown', 'keypress', 'keyup', 'beforeinput', 'compositionstart', 'compositionupdate', 'compositionend']
  const onWindowInputGate = (e) => {
    if (disposed) return
    if (!active) {
      if (isPreDeactivationEvent(e)) return
      e.preventDefault()
      e.stopPropagation()
      if (typeof e.stopImmediatePropagation === 'function') e.stopImmediatePropagation()
      return
    }
    if ((e.type === 'keydown' || e.type === 'keypress' || e.type === 'beforeinput') && isStaleEvent(e)) {
      if (e.type === 'beforeinput' || !BARE_MODIFIERS.has(e.key)) {
        e.preventDefault()
        e.stopPropagation()
        if (typeof e.stopImmediatePropagation === 'function') e.stopImmediatePropagation()
        if (e.type === 'keydown' || e.type === 'beforeinput') notifyStale(e)
      }
    }
  }
  const onWindowFocus = () => {
    if (disposed) return
    if (!active) {
      try { if (doc.activeElement && doc.activeElement.blur) doc.activeElement.blur() } catch (_) {}
      return
    }
    const a = doc.activeElement
    if (!a || a === doc.body || a === doc.documentElement) focus()
  }
  const onWindowBlur = () => {
    if (disposed) return
    nativeMenuOpen = false
    clearClickHandoff()
  }
  if (view) {
    view.addEventListener('focus', onWindowFocus)
    view.addEventListener('blur', onWindowBlur)
    for (const evName of WINDOW_BLOCK_EVENTS) view.addEventListener(evName, onWindowInputGate, true)
  }

  const setActive = (nextActive, opts = {}) => {
    if (disposed) return
    const next = nextActive !== false
    const nextEpoch = opts && opts.epoch != null ? Number(opts.epoch) || 0 : activeEpoch
    if (!next) {
      const hadUncommittedComposition = composing && !compositionCommitted
      const abortedText = hadUncommittedComposition ? String(preview.textContent || input.value || '') : ''
      active = false
      awaited = [] // the switch has notices of its own
      nativeMenuOpen = false
      clearClickHandoff()
      activeEpoch = nextEpoch
      deactivatedAtWallMs = Number.isFinite(opts?.deactivatedAtWallMs) ? opts.deactivatedAtWallMs : nowWall()
      if (composing || input.value) suppressAbortedComposition = true
      composing = false
      compositionCommitted = false
      committedText = ''
      armTrailingCommit(null)
      hidePreview()
      input.value = ''
      input.disabled = true
      input.tabIndex = -1
      try { input.blur() } catch (_) {}
      try { if (doc.activeElement && doc.activeElement !== doc.body && doc.activeElement.blur) doc.activeElement.blur() } catch (_) {}
      if (hadUncommittedComposition && abortedText && typeof onCompositionAborted === 'function') {
        try { onCompositionAborted({ text: abortedText, documentGeneration: compositionGeneration }) } catch (_) { /* ignore */ }
      }
      return
    }
    const epochChanged = nextEpoch !== activeEpoch
    const becameActive = !active
    active = true
    activeEpoch = nextEpoch
    deactivatedAtWallMs = 0
    suppressAbortedComposition = false
    input.disabled = false
    input.removeAttribute('tabindex')
    if (Number.isFinite(opts?.activatedAtWallMs) && opts.activatedAtWallMs > 0) {
      activatedAtWallMs = becameActive ? opts.activatedAtWallMs : Math.max(activatedAtWallMs, opts.activatedAtWallMs)
    } else if (becameActive || epochChanged) {
      activatedAtWallMs = nowWall()
    }
    if (opts.focus !== false) focus()
  }

  if (active) {
    focus()
    armClickHandoff(0)
  } else {
    input.disabled = true
    input.tabIndex = -1
  }
  reposition()
  log(phaseB
    ? 'IME 覆盖层已挂载 (Phase B：点文档放光标→框贴光标+inline 预览) / overlay attached'
    : 'IME 覆盖层已挂载 (Phase A：全覆盖) / overlay attached')

  return {
    element: input,
    focus,
    /** A press on the document is being held back, this overlay does not see it. It brings the keyboard to the canvas
     *  all the same: a letter typed before focus() has moved it on is taken from there, not left to the engine. */
    expectKeys() { if (!disposed && active && !nativeMenuOpen) { armClickHandoff(250); pressHeld = true } },
    setActive,
    documentChanged() {
      // A raw event seen for the first time after a switch has no verifiable
      // owner. Only report a generation for a key we actually captured.
      const pending = stillAwaited()
      awaited = []
      clearTimeout(awaitedTimer)
      if (pending.length) suppressAbortedComposition = true
      for (const { char, generation } of pending) onStaleInput?.({ key: char, text: char, documentGeneration: generation })
      if (composing) {
        const text = preview.textContent || input.value
        if (!compositionCommitted && text) onCompositionAborted?.({ text, documentGeneration: compositionGeneration })
        suppressAbortedComposition = true
        composing = false
        input.value = ''
        hidePreview()
      }
    },
    isComposing: () => composing,
    /** resolves when every character pressed so far has arrived, or the user was told */
    async typedIn() { for (let i = 0; i < 30 && !disposed && stillAwaited().length; i++) await new Promise(r => setTimeout(r, 50)) },
    reposition,
    computeRect,
    destroy() {
      disposed = true; positionSequence++; clearTimeout(trailingTimer); clearTimeout(awaitedTimer); clearClickHandoff()
      canvas.removeEventListener('mousedown', onMouseDown)
      canvas.removeEventListener('mouseup', onMouseUp)
      if (view) {
        view.removeEventListener('focus', onWindowFocus)
        view.removeEventListener('blur', onWindowBlur)
        for (const evName of WINDOW_BLOCK_EVENTS) view.removeEventListener(evName, onWindowInputGate, true)
      }
      doc.removeEventListener('keydown', onDocKeyDownCapture, true)
      doc.removeEventListener('contextmenu', onContextMenu, true)
      input.removeEventListener('focus', onInputFocus)
      input.remove()
      preview.remove()
    },
  }
}
