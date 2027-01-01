// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// zetaOfficeSelectionDrag.js — Word-style mouse click-and-drag to move selected
// text on the LibreOffice WASM canvas (dev-board#1286).
//
// WHY: Qt5-WASM cannot enter a modal QDrag::exec() loop inside the browser
// sandbox. Pressing the left mouse button inside an active text selection on
// #qtcanvas and dragging the pointer causes Writer to collapse the existing
// selection and drag out a brand-new selection instead of moving the selected
// text to the drop position.
//
// HOW:
//   1. Explicit get_cursor_rect({selectionRects:true}) reads a non-collapsed
//      selection with native
//      start/end caret geometry (selectionRects), we map those bounds into
//      canvas client rects (single-line box or 3-band multi-line polygon).
//   2. On capture-phase mousedown on #qtcanvas inside the selection bounds
//      (single left-click, no modifiers), we intercept the event before Qt sees
//      it so the selection stays intact while the user decides whether to click
//      or drag.
//   3. If mouseup occurs within 5px (plain click inside selection), we forward
//      a synthetic click to #qtcanvas so Qt collapses the cursor at that point
//      as normal.
//   4. If the pointer drags >= 5px and releases outside the selection bounds:
//      - stash_selection_for_drag captures the source range + XTransferable;
//      - a synthetic click at (upX, upY) lets Qt + Writer natively hit-test
//        the exact drop character;
//      - complete_selection_drag deletes the source and inserts the stashed
//        transferable at the drop position inside a single Undo context, then
//        re-selects the moved text at its new location (Word parity).

import { nativeCursorRectToPixels } from './zetaOfficeImeOverlay.js'

/**
 * Convert worker get_cursor_rect selectionRects ({ start, end }) to client-space
 * hit boxes over the canvas.
 * @param {object} raw result of get_cursor_rect
 * @param {{left:number,top:number,width:number,height:number}} surface canvas.getBoundingClientRect()
 * @returns {Array<{left:number,right:number,top:number,bottom:number,height:number}>}
 */
export function selectionClientRects(raw, surface) {
  if (!raw || raw.collapsed !== false || !raw.selectionRects || !surface) return []
  const { start, end } = raw.selectionRects
  if (!start || !end) return []
  const startPx = nativeCursorRectToPixels({ nativeCaret: start }, surface)
  const endPx = nativeCursorRectToPixels({ nativeCaret: end }, surface)
  if (!startPx || !endPx) return []

  const lineH = Math.max(startPx.height || 16, endPx.height || 16, 12)
  // Same line when start and end caret tops are within 60% of line height.
  if (Math.abs(endPx.top - startPx.top) <= lineH * 0.6) {
    const left = Math.min(startPx.left, endPx.left)
    const right = Math.max(startPx.left, endPx.left)
    const padX = Math.max(0, (4 - (right - left)) / 2)
    return [{
      left: left - padX,
      right: right + padX,
      top: Math.min(startPx.top, endPx.top) - 2,
      bottom: Math.max(startPx.top + startPx.height, endPx.top + endPx.height) + 2,
      height: lineH,
    }]
  }

  const [topPt, botPt] = startPx.top <= endPx.top ? [startPx, endPx] : [endPx, startPx]
  const scale = start.frameWidth > 0 ? surface.width / start.frameWidth : 1
  const vpLeft = start.viewport && Number.isFinite(start.viewport.x)
    ? (surface.left || 0) + start.viewport.x * scale
    : (surface.left || 0)
  const vpRight = start.viewport && Number.isFinite(start.viewport.width)
    ? vpLeft + start.viewport.width * scale
    : (surface.left || 0) + surface.width

  const boxes = []
  boxes.push({
    left: Math.min(topPt.left, vpRight),
    right: Math.max(topPt.left + 4, vpRight),
    top: topPt.top - 2,
    bottom: topPt.top + topPt.height + 2,
    height: topPt.height || lineH,
  })
  if (botPt.top > topPt.top + topPt.height + 2) {
    boxes.push({
      left: vpLeft,
      right: vpRight,
      top: topPt.top + topPt.height,
      bottom: botPt.top,
      height: lineH,
    })
  }
  boxes.push({
    left: Math.min(vpLeft, botPt.left),
    right: Math.max(vpLeft + 4, botPt.left),
    top: botPt.top - 2,
    bottom: botPt.top + botPt.height + 2,
    height: botPt.height || lineH,
  })
  return boxes
}

/**
 * Test whether client point (x, y) falls inside any selection client box.
 */
export function hitSelectionRects(x, y, boxes) {
  if (!Array.isArray(boxes) || !boxes.length || !Number.isFinite(x) || !Number.isFinite(y)) return false
  return boxes.some((b) => x >= b.left && x <= b.right && y >= b.top && y <= b.bottom)
}

// dev-board#2196: get_cursor_rect({selectionRects:true}) moves Writer's view cursor to measure both ends of
// the selection. If it runs while a mouse button is held, it breaks the drag: the press and release reach
// Writer as a click (with Format Painter on, only the paragraph format is painted). A delay before sending is
// not enough: the worker runs commands in order, so when commands are queued (a slower engine, a busy machine)
// the read starts hundreds of ms later, inside the next drag. So the read is sent only when no command is
// waiting for the worker (it then starts at once) and no button is down. Busy for longer than this: skip it.
const IDLE_WAIT_MS = 2000

/**
 * Attach Word-style selected-text drag-and-drop move behavior to the LOWA canvas.
 */
export function attachSelectionDrag({ canvas, execute, whenIdle, onAfterDrop, onLog, idleWaitMs = IDLE_WAIT_MS } = {}) {
  if (!canvas || typeof execute !== 'function') {
    return {
      updateFromCursorRaw() {},
      refreshSelection() {},
      invalidate() {},
      destroy() {},
    }
  }
  const doc = canvas.ownerDocument || document
  const win = doc.defaultView || window
  const forwarded = new WeakSet()

  const dropIndicator = doc.createElement('div')
  dropIndicator.setAttribute('data-lo-drag-caret', '')
  dropIndicator.setAttribute('aria-hidden', 'true')
  Object.assign(dropIndicator.style, {
    position: 'fixed',
    top: '0',
    left: '0',
    width: '2px',
    height: '18px',
    background: 'var(--awd-accent, #2563eb)',
    borderRadius: '1px',
    pointerEvents: 'none',
    display: 'none',
    zIndex: '8',
  })
  ;(canvas.parentElement || doc.body || doc.documentElement).appendChild(dropIndicator)

  let cachedSelectionBoxes = []
  let cachedLineHeight = 18
  let pointerDown = false
  let selectionPointer = null
  let dragState = null
  let refreshTimer = 0
  let refreshSeq = 0
  // The last input was a key: measure the selection when the mouse next moves, not between two key presses
  // (dev-board#3163). Measuring moves the view cursor, and Writer then forgets the column Shift+Up/Down aim for.
  // The result is only needed for a press of the mouse inside the selection.
  let measureOnMove = false
  let lastPoint = null
  let disposed = false

  function hideIndicator() {
    dropIndicator.style.display = 'none'
    if (canvas.style.cursor === 'copy' || canvas.style.cursor === 'default') {
      canvas.style.cursor = ''
    }
  }

  function updateFromCursorRaw(raw) {
    if (disposed || pointerDown || dragState) return
    if (!raw || raw.collapsed !== false || !raw.selectionRects) {
      cachedSelectionBoxes = []
      if (!pointerDown && canvas.style.cursor === 'default') canvas.style.cursor = ''
      return
    }
    const surface = canvas.getBoundingClientRect()
    cachedSelectionBoxes = selectionClientRects(raw, surface)
    if (cachedSelectionBoxes.length > 0) {
      cachedLineHeight = cachedSelectionBoxes[0].height || 18
    }
  }

  function refreshSelection(delayMs = 35) {
    if (disposed || pointerDown || dragState || measureOnMove) return
    clearTimeout(refreshTimer)
    const seq = ++refreshSeq
    refreshTimer = setTimeout(async () => {
      refreshTimer = 0
      if (disposed || pointerDown || dragState) return
      if (typeof whenIdle === 'function') {
        let timer = 0
        const idle = await Promise.race([
          Promise.resolve(whenIdle()).then(() => true, () => false),
          new Promise((r) => { timer = setTimeout(() => r(false), idleWaitMs) }),
        ])
        clearTimeout(timer)
        if (!idle || disposed || pointerDown || dragState || seq !== refreshSeq) return
      }
      Promise.resolve(execute('get_cursor_rect', { selectionRects: true }))
        .then((raw) => {
          if (!disposed && seq === refreshSeq && !pointerDown && !dragState) {
            updateFromCursorRaw(raw)
          }
        })
        .catch(() => {})
    }, delayMs)
  }

  function invalidate() {
    refreshSeq++
    clearTimeout(refreshTimer)
    refreshTimer = 0
    cachedSelectionBoxes = []
    if (!dragState) hideIndicator()
  }

  let lastCanvasClick = null

  function emitRawClick(x, y) {
    const down = new win.MouseEvent('mousedown', {
      bubbles: true,
      cancelable: true,
      clientX: x,
      clientY: y,
      button: 0,
      buttons: 1,
      detail: 1,
      view: win,
    })
    const up = new win.MouseEvent('mouseup', {
      bubbles: true,
      cancelable: true,
      clientX: x,
      clientY: y,
      button: 0,
      buttons: 0,
      detail: 1,
      view: win,
    })
    forwarded.add(down)
    forwarded.add(up)
    canvas.dispatchEvent(down)
    canvas.dispatchEvent(up)
    lastCanvasClick = { x, y }
  }

  function dispatchCanvasClick(clientX, clientY, downX, downY) {
    // Older Qt5-WASM builds narrow epoch milliseconds to a 32-bit timestamp,
    // causing nearby presses to be treated as double-clicks even seconds apart.
    // Keep this compensation for those engines; r7 uses Qt elapsed-time overloads.
    // Because we intercept mousedown at (downX, downY), Qt only
    // sees the drop clicks; if the previous canvas click seen by Qt was near
    // (clientX, clientY), first click at (downX, downY) (or a distant margin X)
    // after stashing so Qt resets mnClickCount to 1 for the drop click.
    if (lastCanvasClick && Math.hypot(clientX - lastCanvasClick.x, clientY - lastCanvasClick.y) < 16) {
      const hasFarOrigin = Number.isFinite(downX) && Number.isFinite(downY)
        && Math.hypot(clientX - downX, clientY - downY) >= 16
      const resetX = hasFarOrigin ? downX : (clientX > 100 ? 2 : 180)
      const resetY = hasFarOrigin ? downY : clientY
      emitRawClick(resetX, resetY)
    }
    emitRawClick(clientX, clientY)
  }

  function onMouseDown(ev) {
    if (disposed || forwarded.has(ev) || ev.target !== canvas) return
    pointerDown = true
    measureOnMove = false
    selectionPointer = ev.button === 0 && !ev.ctrlKey && !ev.metaKey ? { x: ev.clientX, y: ev.clientY } : null
    clearTimeout(refreshTimer)
    refreshTimer = 0
    // 格式刷开着（dev-board#2165）：按下是在刷目标，不是搬移选中文字——整条交给引擎。
    if (ev.button !== 0 || ev.metaKey || ev.ctrlKey || ev.shiftKey || ev.altKey || ev.detail > 1 || doc.documentElement.classList.contains('lo-format-painter')) {
      cachedSelectionBoxes = []
      lastCanvasClick = { x: ev.clientX, y: ev.clientY }
      return
    }
    if (!hitSelectionRects(ev.clientX, ev.clientY, cachedSelectionBoxes)) {
      cachedSelectionBoxes = []
      if (canvas.style.cursor === 'default') canvas.style.cursor = ''
      lastCanvasClick = { x: ev.clientX, y: ev.clientY }
      return
    }
    ev.preventDefault()
    ev.stopImmediatePropagation()
    dragState = {
      downX: ev.clientX,
      downY: ev.clientY,
      lastX: ev.clientX,
      lastY: ev.clientY,
      dragging: false,
      boxes: cachedSelectionBoxes.slice(),
      lineHeight: cachedLineHeight,
    }
  }

  function onMouseMove(ev) {
    if (disposed || forwarded.has(ev)) return
    // The browser also sends a mousemove when the page changes under a mouse that stays still.
    const moved = !lastPoint || lastPoint.x !== ev.clientX || lastPoint.y !== ev.clientY
    lastPoint = { x: ev.clientX, y: ev.clientY }
    if (!dragState) {
      if (measureOnMove && moved && !pointerDown && ev.target === canvas) {
        measureOnMove = false
        refreshSelection(0)
      }
      if (selectionPointer && (ev.buttons & 1)) selectionPointer = { x: ev.clientX, y: ev.clientY }
      if (!pointerDown && ev.target === canvas) {
        const hit = hitSelectionRects(ev.clientX, ev.clientY, cachedSelectionBoxes)
        if (hit && canvas.style.cursor !== 'default') canvas.style.cursor = 'default'
        else if (!hit && canvas.style.cursor === 'default') canvas.style.cursor = ''
      }
      return
    }
    ev.preventDefault()
    ev.stopImmediatePropagation()
    dragState.lastX = ev.clientX
    dragState.lastY = ev.clientY
    if (!dragState.dragging && Math.hypot(ev.clientX - dragState.downX, ev.clientY - dragState.downY) >= 5) {
      dragState.dragging = true
    }
    if (dragState.dragging) {
      const inside = hitSelectionRects(ev.clientX, ev.clientY, dragState.boxes)
      canvas.style.cursor = inside ? 'default' : 'copy'
      if (inside) {
        dropIndicator.style.display = 'none'
      } else {
        const h = Math.round(dragState.lineHeight || 18)
        Object.assign(dropIndicator.style, {
          display: 'block',
          left: Math.round(ev.clientX) + 'px',
          top: Math.round(ev.clientY - h / 2) + 'px',
          height: h + 'px',
        })
      }
    }
  }

  function onMouseUp(ev) {
    if (disposed || forwarded.has(ev)) return
    pointerDown = false
    selectionPointer = null
    if (!dragState) {
      if (ev.target === canvas && ev.button === 0) {
        refreshSelection(60)
      }
      return
    }
    const state = dragState
    dragState = null
    hideIndicator()
    ev.preventDefault()
    ev.stopImmediatePropagation()

    const upX = Number.isFinite(ev.clientX) ? ev.clientX : state.lastX
    const upY = Number.isFinite(ev.clientY) ? ev.clientY : state.lastY

    if (!state.dragging) {
      cachedSelectionBoxes = []
      dispatchCanvasClick(upX, upY, state.downX, state.downY)
      return
    }

    if (hitSelectionRects(upX, upY, state.boxes)) {
      if (typeof onAfterDrop === 'function') {
        onAfterDrop({ success: true, moved: false, reason: 'inside-source-box' })
      }
      return
    }

    cachedSelectionBoxes = []
    ;(async () => {
      try {
        const stashed = await execute('stash_selection_for_drag', {})
        if (!stashed || !stashed.success) {
          dispatchCanvasClick(upX, upY, state.downX, state.downY)
          return
        }
        dispatchCanvasClick(upX, upY, state.downX, state.downY)
        await new Promise((r) => setTimeout(r, 35))
        let res = null
        for (let attempt = 0; attempt < 5; attempt++) {
          res = await execute('complete_selection_drag', { force: attempt === 4 })
          if (!res || !res.pendingClick) break
          await new Promise((r) => setTimeout(r, 35))
        }
        if (typeof onAfterDrop === 'function') onAfterDrop(res)
        refreshSelection(40)
      } catch (err) {
        if (typeof onLog === 'function') onLog('selection drag error: ' + (err && err.message || err))
      }
    })()
  }

  function onWheel(ev) {
    invalidate()
    if (disposed || !pointerDown || !selectionPointer || dragState || ev.ctrlKey) return
    // Qt scrolls without updating the active selection when the pointer stays
    // still. A changed coordinate defeats its same-position mousemove filter;
    // finish at the actual pointer so the endpoint stays under the mouse.
    for (const dx of [1, 0]) {
      const move = new win.MouseEvent('mousemove', {
        bubbles: true, clientX: selectionPointer.x + dx, clientY: selectionPointer.y,
        button: 0, buttons: 1, shiftKey: ev.shiftKey, altKey: ev.altKey, view: win,
      })
      forwarded.add(move)
      canvas.dispatchEvent(move)
    }
  }

  function onKeyDown() {
    if (dragState) {
      dragState = null
      hideIndicator()
    }
    cachedSelectionBoxes = []
    clearTimeout(refreshTimer)
    refreshTimer = 0
    refreshSeq++
    measureOnMove = true
  }

  function onBlur() {
    pointerDown = false
    selectionPointer = null
    if (dragState) {
      dragState = null
      hideIndicator()
    }
  }

  const viewportKey = () => {
    const r = canvas.getBoundingClientRect()
    return [win.innerWidth, win.innerHeight, r.left, r.top, r.width, r.height].join(':')
  }
  let lastViewport = viewportKey()
  function onResize() {
    const next = viewportKey()
    if (next === lastViewport) return
    lastViewport = next
    invalidate()
    refreshSelection(60)
  }

  doc.addEventListener('mousedown', onMouseDown, true)
  doc.addEventListener('mousemove', onMouseMove, true)
  doc.addEventListener('mouseup', onMouseUp, true)
  doc.addEventListener('keydown', onKeyDown, true)
  canvas.addEventListener('wheel', onWheel, { passive: true })
  win.addEventListener('resize', onResize)
  win.addEventListener('blur', onBlur)

  return {
    updateFromCursorRaw,
    refreshSelection,
    invalidate,
    destroy() {
      disposed = true
      invalidate()
      doc.removeEventListener('mousedown', onMouseDown, true)
      doc.removeEventListener('mousemove', onMouseMove, true)
      doc.removeEventListener('mouseup', onMouseUp, true)
      doc.removeEventListener('keydown', onKeyDown, true)
      canvas.removeEventListener('wheel', onWheel)
      win.removeEventListener('resize', onResize)
      win.removeEventListener('blur', onBlur)
      dropIndicator.remove()
    },
  }
}
