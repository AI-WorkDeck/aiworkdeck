// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// zetaOfficeInputOrder.js — keys and mouse presses take effect in the order the user made them.
//
// WHY: the two reach the engine on separate queues. A key is a command on the worker's message port; a press is a DOM
// event that Qt takes from its own queue. While the engine is busy both wait, and nothing says which goes first when it
// comes back. Seen in the field and on headless r17: Shift+Up twice, a click, then "n" typed during a pause. The press
// ran before the Shift+Up still in the port, the selection then grew from the clicked cell, and "n" cleared three cells.
//
// HOW, with nothing added while the engine keeps up:
//   - A press made while an earlier key command is unanswered waits here and is replayed on the canvas afterwards.
//   - Every release on the canvas is followed at once by get_click_seen, which answers when Writer has handled it.
//     Commands behind the click wait for that answer (it is normally back before the next key).
//   - When the engine was slow, the click never arrived and typing would replace a selection, the keys are refused with
//     INPUT_NOT_TAKEN (the host names the characters) instead of being written over the selected text.

/** Commands the user's own keyboard, clipboard and toolbar send. Reads and AI commands (`__agent`) are never held. */
const ORDERED_ACTIONS = new Set(['insert_at_cursor', 'insert_paragraph', 'replace_selection', 'delete_selection',
  'delete_backward', 'delete_forward', 'move_cursor', 'tab_key', 'ui_command', 'goto', 'undo', 'redo'])
export function isOrderedInput(action, params) {
  if (params && params.__agent) return false
  return ORDERED_ACTIONS.has(action) || (action === 'get_selection' && !!(params && params.clipboard))
}

const SLOW_CLICK_MS = 1000   // an unseen click after a quick answer was on a scrollbar or ruler, not lost
const MAX_WAIT_MS = 30000    // the ordinary command budget: after that the keys are refused, never written late
const DOUBLE_CLICK_MS = 600  // two separate single clicks replayed closer than this would select a word
const DOUBLE_CLICK_PX = 16
const REFUSED = { success: false, refused: true, code: 'INPUT_NOT_TAKEN', error: '文字没有写进文档：编辑器没有确认刚才的点击。请点一下要输入的位置再试。' }

/**
 * @param {object} o
 * @param {HTMLCanvasElement} o.canvas
 * @param {(count:number)=>Promise<{success:boolean,seen?:boolean,count?:number,selected?:boolean}>} o.clickSeen
 *        asks the worker whether `count` left-button releases have been handled; resolves once the engine answers
 * @param {()=>void} [o.onPressHeld] a press waits here: the keyboard must already belong to the document
 */
export function createInputOrder({ canvas, clickSeen, onPressHeld, now = () => Date.now() }) {
  const doc = canvas.ownerDocument || document
  const win = doc.defaultView || window
  const queue = []            // { run, resolve, at } | { mouse: { events, open, plain } }
  const replayed = new WeakSet()
  let running = 0             // key commands sent and not answered
  let seen = 0, outstanding = 0, askId = 0
  let pressed = false         // the engine has a press without its release
  let holding = null          // the press being collected
  let lastDown = { at: -Infinity, x: 0, y: 0 }
  let waitTimer = 0, spaceTimer = 0
  let disposed = false

  async function send(run) {
    running++
    try {
      const result = await run()
      // Timed out means "not answered", not "not coming": the command is still in the port ahead of anything sent now.
      if (result && result.outcomeUnknown) await engineAnswers()
      return result
    } finally { running--; pump() }
  }
  async function engineAnswers() {
    while (!disposed) {
      let r = null
      try { r = await clickSeen(0) } catch (e) { r = null }
      if (r && r.success) return r
      if (!r || !r.outcomeUnknown) return null   // the engine is gone, nothing will run any more
    }
    return null
  }

  function run(command) {
    if (disposed || (!queue.length && !outstanding)) return send(command)
    return new Promise((resolve, reject) => {
      queue.push({ run: command, resolve, reject, at: now() })
      armWait()
      pump()
    })
  }
  function refuseCommands() {
    for (let i = queue.length - 1; i >= 0; i--) if (queue[i].run) queue.splice(i, 1)[0].resolve({ ...REFUSED })
  }
  function armWait() {
    clearTimeout(waitTimer)
    const first = queue.find(q => q.run)
    if (!first) return
    waitTimer = setTimeout(() => { refuseCommands(); pump() }, Math.max(0, first.at + MAX_WAIT_MS - now()))
  }

  function pump() {
    while (queue.length && !disposed) {
      const head = queue[0]
      if (head.run) {
        if (outstanding) return
        queue.shift(); armWait()
        send(head.run).then(head.resolve, head.reject)
        continue
      }
      if (running || outstanding) return
      const down = head.mouse.events[0]
      const wait = down.detail > 1 || Math.hypot(down.clientX - lastDown.x, down.clientY - lastDown.y) > DOUBLE_CLICK_PX
        ? 0 : lastDown.at + DOUBLE_CLICK_MS - now()
      if (wait > 0) { clearTimeout(spaceTimer); spaceTimer = setTimeout(pump, wait); return }
      queue.shift()
      replay(head.mouse)
      // the second press of a double click belongs right behind the first
      while (queue.length && queue[0].mouse && queue[0].mouse.events[0].detail > 1) replay(queue.shift().mouse)
    }
  }
  function replay(group) {
    if (holding === group) holding = null   // still held down: the rest of the drag goes straight through
    for (const e of group.events) {
      const copy = new win.MouseEvent(e.type, { bubbles: true, cancelable: true, view: win, clientX: e.clientX, clientY: e.clientY,
        screenX: e.screenX, screenY: e.screenY, button: e.button, buttons: e.buttons, detail: e.detail,
        ctrlKey: e.ctrlKey, shiftKey: e.shiftKey, altKey: e.altKey, metaKey: e.metaKey })
      copy.awdReplayed = true
      replayed.add(copy)
      canvas.dispatchEvent(copy)
    }
  }

  // Window capture: ahead of every other mouse listener of this page and of Qt's own on the canvas.
  function onMouse(e) {
    if (disposed) return
    if (!e.isTrusted || replayed.has(e)) return
    if (holding) {
      if (e.type === 'mousemove') {
        const last = holding.events[holding.events.length - 1]
        if (Math.hypot(e.clientX - holding.events[0].clientX, e.clientY - holding.events[0].clientY) >= 4) holding.plain = false
        if (last.type === 'mousemove') holding.events.pop()
        holding.events.push(e)
      } else if (e.type === 'mouseup' && e.button === 0) {
        holding.events.push(e)
        holding = null
      } else return
      swallow(e)
      return
    }
    if (e.type !== 'mousedown' || e.button !== 0 || e.target !== canvas) return
    if (!running && !queue.length && !(outstanding && e.detail <= 1 && now() - lastDown.at > DOUBLE_CLICK_MS)) return
    const plain = e.detail <= 1 && !e.shiftKey && !e.ctrlKey && !e.metaKey && !e.altKey
    // before the press takes its place: an open composition is committed here, and it was typed first
    if (typeof onPressHeld === 'function') { try { onPressHeld() } catch (_) { /* the click still counts */ } }
    const before = queue[queue.length - 1]
    // A plain click leaves nothing of a plain click right before it.
    if (plain && before && before.mouse && before.mouse.plain && before.mouse !== holding) queue.pop()
    holding = { events: [e], plain }
    queue.push({ mouse: holding })
    swallow(e)
    pump()
  }
  function swallow(e) { e.preventDefault(); e.stopImmediatePropagation() }

  function onCanvasDown(e) {
    if (e.button !== 0) return
    pressed = true
    lastDown = { at: now(), x: e.clientX, y: e.clientY }
  }
  function onRelease(e) {
    if (e.button !== 0 || !pressed) return
    pressed = false
    // after this event has reached Qt, whose own listener is on the canvas
    outstanding++
    Promise.resolve().then(ask)
  }
  async function ask() {
    const id = ++askId, at = now(), count = seen + outstanding
    let r = null
    try { r = await clickSeen(count) } catch (e) { r = null }
    if (id !== askId || disposed) return
    if (r && r.outcomeUnknown) r = await engineAnswers()
    if (id !== askId || disposed) return
    outstanding = 0
    if (r && Number.isFinite(r.count)) seen = r.count
    if (!r || !r.success || (seen < count && r.selected && now() - at > SLOW_CLICK_MS)) {
      // only what was typed for this click: commands behind a later click have that one to go by
      while (queue.length && queue[0].run) queue.shift().resolve({ ...REFUSED })
      armWait()
    }
    pump()
  }
  function onBlur() {
    pressed = false
    if (!holding) return
    const last = holding.events[holding.events.length - 1]
    holding.events.push({ type: 'mouseup', clientX: last.clientX, clientY: last.clientY, screenX: last.screenX, screenY: last.screenY, button: 0, buttons: 0, detail: last.detail || 1 })
    holding = null
  }

  for (const type of ['mousedown', 'mousemove', 'mouseup']) win.addEventListener(type, onMouse, true)
  canvas.addEventListener('mousedown', onCanvasDown)
  win.addEventListener('mouseup', onRelease)
  win.addEventListener('blur', onBlur)

  return {
    run,
    destroy() {
      disposed = true
      clearTimeout(waitTimer); clearTimeout(spaceTimer)
      refuseCommands()
      for (const type of ['mousedown', 'mousemove', 'mouseup']) win.removeEventListener(type, onMouse, true)
      canvas.removeEventListener('mousedown', onCanvasDown)
      win.removeEventListener('mouseup', onRelease)
      win.removeEventListener('blur', onBlur)
    },
  }
}
