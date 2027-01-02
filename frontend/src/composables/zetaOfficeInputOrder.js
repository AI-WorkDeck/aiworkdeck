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
//   - A click on the text that Writer never handled leaves the caret where it was. Keys are then refused with
//     INPUT_NOT_TAKEN (the host names the characters) until a click arrives; they are never written at the old place.
//   - From the press to the engine's answer about the release is one thing: what is typed in between waits, for
//     PRESS_HOLD_MS at most while the button stays down, then it is refused. It never goes over the old selection.
//   - The browser can hand over a key before a click that was made first. The press then carries the older time stamp:
//     it waits here, the engine takes back what those keys did (take_back_typing), and they run again behind the click.
//   - A key can land on the page around the document although the document was clicked before it. The host sends it here
//     with its time (hostKey). It is written only when the click before it is known, and in its place among the others.
//   - The same when it landed on a control over there (the file list, a button, a box) that still had the keyboard: askKey.
//     Whose key it was is decided by the last press before it, not by where it landed.
//   - A dialog over the document can take a press that was made on the document. The host says when (pressMissed): what is
//     typed after it is refused until the document is pressed, never written at the old place. The word of it can come
//     behind the first letters typed after it: those are taken back and named.
//   - The engine's own right-button menu takes the click that closes it. Next to the menu, that click is made again on the
//     document; on an item, it is not about the caret and nothing waits for it. Cannot be told: refused, as above.
//   - The search box looks while the user types in it, and every result moves the caret. Once the document has been
//     pressed or typed in, a search asked for before that is not made (search), and "Replace" does not take the selection
//     for what was found (movedSince). A press during a search waits for its end.
//   - "Replace all", a click in the outline and the like also end with something selected (movesCaret). They are always
//     done, and a press made meanwhile waits for their end, so that the document is left where the user clicked last.
//   - Saving and closing wait for what is held here (emptyBy), or hear that it is not in the document yet.
//   - A click that can no longer be replayed where it was made (the page changed size, a command before it scrolled the
//     document, the page goes away) is dropped and the user is told.

import { canvasPicture, clickAndMenu } from './zetaOfficeEngineMenu.js'

/** Commands the user's own keyboard, clipboard and toolbar send. Reads and AI commands (`__agent`) are never held. */
const ORDERED_ACTIONS = new Set(['insert_at_cursor', 'insert_paragraph', 'replace_selection', 'delete_selection',
  'delete_backward', 'delete_forward', 'move_cursor', 'tab_key', 'ui_command', 'goto', 'undo', 'redo'])
export function isOrderedInput(action, params) {
  if (params && params.__agent) return false
  return ORDERED_ACTIONS.has(action) || (action === 'get_selection' && !!(params && params.clipboard))
}

/** Commands from the page around that end with something else selected. Not ordered: they do not depend on the caret. */
const CARET_MOVERS = new Set(['find_replace', 'goto_bookmark', 'goto_comment', 'goto_revision', 'goto_review_range', 'select_paragraph',
  'set_selection', 'office_activate_item', 'slide_goto', 'sheet_select_range', 'resolve_revision', 'resolve_revisions',
  'resolve_revision_at_cursor', 'reply_comment', 'insert_image', 'insert_link_with_bookmark', 'set_selection_hyperlink', 'var_insert'])
export const movesCaret = (action, params) => CARET_MOVERS.has(action) && !(params && params.__agent)

const SLOW_CLICK_MS = 1000   // an unseen click after a quick answer was on a scrollbar or ruler, not lost
const LOST_CLICK_MS = 2000   // the engine answers, the click on the text is still missing: it is not coming
const MAX_WAIT_MS = 30000    // the ordinary command budget: after that the keys are refused, never written late
const PRESS_HOLD_MS = 5000   // typed while the button is held down: refused after this
const DOUBLE_CLICK_MS = 600  // two separate single clicks replayed closer than this would select a word
const DOUBLE_CLICK_PX = 16
const SENT_MAX = 200
const HOST_PRESS_MS = 1000  // how long a key from the page around waits for the click made before it
const HOST_CLOCK_MS = 5      // two processes: times closer than this do not say which was first
const REFUSED = { success: false, refused: true, code: 'INPUT_NOT_TAKEN', error: '文字没有写进文档：编辑器没有确认刚才的点击。请点一下要输入的位置再试。' }

/**
 * @param {object} o
 * @param {HTMLCanvasElement} o.canvas
 * @param {(count:number, points:{x:number,y:number,h:number}[])=>Promise<{success:boolean,count?:number,selected?:boolean,missing?:number,pressed?:boolean}>} o.clickSeen
 *        asks the worker whether `count` left-button releases have been handled; resolves once the engine answers.
 *        points: where the last of them were pressed, in canvas widths (h: canvas height). missing: how many of those
 *        were on the text and have not arrived (a scrollbar or ruler never reports one); pressed: only a release is missing.
 * @param {(at:number)=>Promise<{ordered?:boolean,protectedByMask?:boolean}>|false} [o.confirmKey] wait for earlier host presses before sending a key
 * @param {()=>void} [o.onPressHeld] a press waits here: the keyboard must already belong to the document
 * @param {(s:{keys:boolean,click:boolean})=>void} [o.onWaiting] what is waiting here now, told on every change
 * @param {(why:string)=>void} [o.onClickLost] a waiting click was dropped
 * @param {(items:{id:number,action:string,text:string}[])=>Promise<{success:boolean}>} [o.takeBack] undoes what these
 *        commands did, all of them or none
 * @param {(text:string)=>void} [o.onTypedEarly] those characters stay where the click had not been yet
 * @param {()=>number} [o.clock] this page's event time
 * @param {()=>object|null} [o.picture] what the canvas shows now
 * @param {(text:string)=>void} [o.onRefused] not written, and nobody waits for the answer: typed again behind a click, or from hostKey
 */
export function createInputOrder({ canvas, clickSeen, confirmKey, onPressHeld, onWaiting, onClickLost, takeBack, onTypedEarly, onRefused, now = () => Date.now(), clock = () => performance.now(), picture = () => canvasPicture(canvas) }) {
  const doc = canvas.ownerDocument || document
  const win = doc.defaultView || window
  const queue = []            // { run, resolve, at, key } | { mouse: { events, plain, box, late } }
  const replayed = new WeakSet()
  let running = 0             // key commands sent and not answered
  let seen = 0, outstanding = 0, askId = 0
  let pressed = false         // the engine has a press without its release
  let pressing = ''           // the user's own press, not held here: 'down', then 'up' until its release has been dealt with
  let pressId = 0, pressedAt = 0, refusing = false
  let lastMove = null         // where the pointer was last seen with the button down
  let typedAt = null          // { at, ime }: the key the next command comes from
  let keyId = 0
  let sent = []               // commands from keys since the last press, oldest first: { id, action, text, at, run }
  let stayed = []             // written and not taken back for a host key; a missed press may still be reported
  let reached = -Infinity     // when the last press the engine has was made
  let elsewhere = -Infinity   // and the last one on something else of this page
  let missedAt = Infinity     // a press on the document that something over there took, and none on it since
  const missed = []           // the earlier ones: { from, to }, for keys from that time that still wait here
  let hostTimer = 0
  const presses = []          // the last ones on this page: { at, got, doc }, made, arrived, on the document
  let asked = [], askedTimer = 0 // keys of the page around that may have been meant for the document
  let holding = null          // the press being collected
  let lastDown = { at: -Infinity, x: 0, y: 0 }
  let points = []             // where the outstanding clicks were pressed
  let unconfirmed = null      // placing a caret cannot cancel a release still in Qt
  let keyEpoch = 0, needsPress = false, verifyPress = false
  let lost = null             // { count, points, gone }: the last click on the text did not reach Writer
  let pressedKeyAt = -Infinity // the last key on this page
  let menu = null             // { before, open }: the right button was used here and no click has arrived since
  let holds = 0               // something else is moving text or the caret (a dragged selection, a search)
  let searches = 0            // of those, the searches: nothing of the user's is in them, saving does not wait
  let waiting = '', waitingKey = null
  let waitTimer = 0, spaceTimer = 0
  let disposed = false

  async function send(run, key) {
    running++
    if (key) { sent.push(key); if (sent.length > SENT_MAX) sent.shift() }
    try {
      const result = await run(key ? key.id : 0)
      if (key && result && result.success === false && !result.outcomeUnknown) sent = sent.filter(k => k !== key)
      // Timed out means "not answered", not "not coming": the command is still in the port ahead of anything sent now.
      if (result && result.outcomeUnknown) await engineAnswers()
      if (result && result.scrolled) { if (key) key.scrolled = true; scrolled() }
      return result
    } finally { running--; pump() }
  }
  // What waits here was pressed on the document as it was before: another word or cell is there now.
  function scrolled() { for (const q of queue) if (q.mouse) q.mouse.box = null }
  async function engineAnswers() {
    while (!disposed) {
      let r = null
      try { r = await clickSeen(0) } catch (e) { r = null }
      if (r && r.success) return r
      if (!r || !r.outcomeUnknown) return null   // the engine is gone, nothing will run any more
    }
    return null
  }

  /** command(id): id is not 0 when a key of the user caused it; what: { action, text } for take_back_typing */
  function run(command, what = {}) {
    const key = typedAt ? { id: ++keyId, documentGeneration: what.documentGeneration, action: what.action || '', text: what.text || '', at: typedAt.at, run: command } : null
    typedAt = null
    if (needsPress || (key && key.at > missedAt)) return Promise.resolve({ ...REFUSED })
    // Impress cannot take a key back. Let earlier host messages enter the queue before sending it.
    const confirmation = key && confirmKey?.(key.at)
    if (confirmation) {
      key.pending = true
      // An early "no missed press" snapshot cannot authorize a write. Only the
      // host that observed the input order can confirm this particular key.
      const epoch = keyEpoch
      const finish = answer => {
        if (epoch !== keyEpoch) return
        key.pending = false
        key.refused = answer?.ordered !== true && answer?.protectedByMask !== true
        pump()
      }
      confirmation.then(finish, () => finish(null))
    }
    if (disposed) return Promise.resolve({ ...REFUSED })
    if (!confirmation && !queue.length && !outstanding && !holds && !lost && !pressing) return send(command, key)
    if (refusing) return Promise.resolve({ ...REFUSED })
    return new Promise((resolve, reject) => {
      queue.push({ run: command, resolve, reject, at: now(), key })
      armWait()
      pump()
    })
  }
  function hold(until) {
    holds++
    const done = () => { holds--; pump() }
    Promise.resolve(until).then(done, done)
  }
  /** The user has gone back to the document since: pressed it (known here or taken by a dialog) or typed in it. */
  const movedSince = at => pressedKeyAt > at || (missedAt !== Infinity && missedAt > at) || presses.some(p => p.doc && p.got > at)
  /** A search in the document, which selects what it finds. at: when the user asked for it, in this page's event time.
   *  null: not made, the user has gone back to the document since. */
  async function search(at, command) {
    if (movedSince(at)) return null
    holds++; searches++
    try {
      const result = await command()
      if (result && result.outcomeUnknown) await engineAnswers()
      if (result && result.scrolled) scrolled()
      if (result && result.success !== false && (missedAt === Infinity || missedAt <= at)) caretPlaced()
      return result
    } finally { holds--; searches--; pump() }
  }
  function caretPlaced() { if (!verifyPress) { lost = null; found(clock()) } }
  function found(to) {
    if (missedAt !== Infinity) { missed.push({ from: missedAt, to }); if (missed.length > 8) missed.shift() }
    missedAt = Infinity
  }
  const typedForMissed = key => key && (key.at > missedAt || missed.some(m => key.at > m.from && key.at < m.to))
  // only what was typed for this click: commands behind a later click have that one to go by
  function refuseHead() {
    while (queue.length && queue[0].run) queue.shift().resolve({ ...REFUSED })
    armWait()
  }
  function tellWaiting(paint = false) {
    // A first animation callback can run before the message event in the
    // same frame. Report a check only if it survives a full paint interval.
    // This affects the status indicator only, never dispatch or save settling.
    if (!paint && !waiting && !holds && !pressing && !outstanding && !lost && queue.length && queue.every(q => q.key?.pending)) {
      const key = queue[0].key
      if (waitingKey !== key) {
        waitingKey = key
        const show = () => { if (queue[0]?.key === key) tellWaiting(true) }
        if (win.requestAnimationFrame) win.requestAnimationFrame(() => win.requestAnimationFrame(show))
        else setTimeout(show)
      }
      return
    }
    waitingKey = null
    const keys = queue.some(q => q.run), click = queue.some(q => q.mouse), next = keys + ' ' + click
    if (next === waiting || (!waiting && !keys && !click)) return
    waiting = keys || click ? next : ''
    if (typeof onWaiting === 'function') onWaiting({ keys, click })
  }
  function dropped(why) { if (typeof onClickLost === 'function') onClickLost(why) }
  const box = () => { const r = canvas.getBoundingClientRect?.(); return r ? [r.left, r.top, r.width, r.height] : [] }
  // Typed after a click that did not arrive: it may have by now. If not, these keys are refused as well.
  async function recheck() {
    const mine = lost
    if (mine.checking) return
    mine.checking = true
    let r = null
    if (!mine.gone) { try { r = await clickSeen(mine.count, mine.points) } catch (e) { r = null } }
    mine.checking = false
    if (disposed) return
    if (lost === mine && !outstanding) {
      if (r && r.success && !notArrived(r) && (!mine.verify || r.matched === true)) { if (mine.verify) verifyPress = false; unconfirmed = null; lost = null; if (Number.isFinite(r.count)) seen = r.count }
      else refuseHead()
    }
    pump()
  }
  function refuseCommands() {
    for (let i = queue.length - 1; i >= 0; i--) if (queue[i].run) queue.splice(i, 1)[0].resolve({ ...REFUSED })
  }
  function armWait() {
    clearTimeout(waitTimer)
    const first = queue.find(q => q.run)
    if (!first) return
    const until = pressing ? Math.max(first.at, pressedAt) + PRESS_HOLD_MS : first.at + MAX_WAIT_MS
    waitTimer = setTimeout(() => { refusing = !!pressing; refuseCommands(); pump() }, Math.max(0, until - now()))
  }
  function pressStarts(e) { pressId++; pressing = 'down'; pressedAt = now(); refusing = false; lastMove = e; armWait() }
  // after every listener of this release, so that the click it makes (or the move of a dragged selection) is counted
  function pressEnds() {
    const mine = ++pressId
    pressing = 'up'
    setTimeout(() => {
      if (mine !== pressId || disposed) return
      pressing = ''; refusing = false
      armWait(); pump()
    }, 0)
  }
  // The button went up where this page could not see it: the engine gets the release it never had.
  function releaseMissed() {
    const at = lastMove
    const up = new win.MouseEvent('mouseup', { bubbles: true, cancelable: true, view: win, clientX: at.clientX, clientY: at.clientY,
      screenX: at.screenX, screenY: at.screenY, button: 0, buttons: 0, detail: at.detail || 1 })
    up.awdMissed = true
    replayed.add(up)
    canvas.dispatchEvent(up)
    pressEnds()
  }
  // These commands ran before a click that was made first. All of them go behind it, or none.
  async function takeBackLate(group) {
    const late = group.late
    group.late = null
    const epoch = keyEpoch
    const again = await takeBackKeys(late)
    if (epoch !== keyEpoch) { if (again) refusedText(late.map(k => k.text).join(''), late[0].documentGeneration); return }
    if (disposed) return
    if (!again) { if (typeof onTypedEarly === 'function') onTypedEarly(late.map(k => k.text).join('')); return }
    // behind every press made before them: more may have come in meanwhile, and a plain one takes the place of this one
    let place = 0
    queue.forEach((q, i) => { if (q.mouse && (q.mouse === group || q.mouse.events[0].timeStamp < late[0].at)) place = i + 1 })
    queue.splice(place, 0, ...again)
    armWait()
  }
  // Undone, and ready to run again; null: it could not be undone and stays.
  async function takeBackKeys(late) {
    let r = null
    try { r = typeof takeBack === 'function' ? await takeBack(late.map(k => ({ id: k.id, action: k.action, text: k.text }))) : null } catch (e) { r = null }
    return r && r.success ? late.map(unanswered) : null
  }
  const refusedText = (text, generation) => { if (typeof onRefused === 'function') onRefused(text, generation) }
  function reportStayed() {
    const early = stayed.filter(typedForMissed)
    if (!early.length) return
    stayed = stayed.filter(k => !typedForMissed(k))
    if (typeof onTypedEarly === 'function') onTypedEarly(early.map(k => k.text).join(''))
  }
  function unanswered(key) {
    return { run: key.run, key, at: now(), resolve: r => { if (r && r.success === false) refusedText(key.text, key.documentGeneration) }, reject: () => refusedText(key.text, key.documentGeneration) }
  }
  /** A key that landed on the page around the document. at, press: when it and the last press over there were made, in
   *  this page's event time. Written only if the press before it was on the document, in its place among the keys here. */
  function hostKey({ action, text, at, press, run: command, documentGeneration }) {
    const key = { id: ++keyId, action, text: text || '', at, run: command, host: true, documentGeneration }
    const item = Object.assign(unanswered(key), { needs: press, until: now() + HOST_PRESS_MS })
    const time = q => q.key ? q.key.at : q.mouse ? q.mouse.events[0].timeStamp : -Infinity
    const near = t => Math.abs(t - at) <= HOST_CLOCK_MS
    const late = sent.filter(k => k.at > at)
    if (needsPress || disposed || refusing || near(reached) || sent.some(k => !k.host && near(k.at)) || queue.some(q => !(q.key && q.key.host) && near(time(q)))
      || (late.length && queue.some(q => q.mouse))) { refusedText(key.text, key.documentGeneration); return }
    if (late.length) {
      sent = sent.filter(k => !late.includes(k))
      const epoch = keyEpoch
      hold(takeBackKeys(late).then(again => {
        if (disposed || epoch !== keyEpoch) {
          refusedText(key.text + (again ? late.map(k => k.text).join('') : ''), key.documentGeneration)
          return
        }
        if (again) queue.unshift(item, ...again)
        else {
          refusedText(key.text, key.documentGeneration)
          stayed = stayed.concat(late.map(({ at, text }) => ({ at, text }))).slice(-SENT_MAX)
          reportStayed() // pressMissed may have arrived while takeBack was running
        }
        armWait()
      }))
      return
    }
    const place = queue.findIndex(q => time(q) > at)
    queue.splice(place < 0 ? queue.length : place, 0, item)
    armWait(); pump()
  }

  /** A key that landed on something over there that takes keys. focus: when the keyboard last went there without the
   *  user's doing (a dialog opened). write: { action, text, run }, absent when it cannot be written from here.
   *  box: it went into a text box over there, so nothing has to wait for it.
   *  tell({ written, lost, near }): written here (or refused through onRefused); lost: to be told to the user; neither: it
   *  was meant for over there. near: the document was clicked within a second of it. */
  function askKey(q, tell) {
    asked.push({ ...q, tell, until: now() + HOST_PRESS_MS })
    judge()
  }
  function judge() {
    clearTimeout(askedTimer)
    const all = asked
    asked = []
    for (const q of all) {
      const owner = ownerOf(q)
      if (!owner) { asked.push(q); continue }
      const written = owner === 'here' && !!q.write
      q.tell({ written, lost: owner !== 'there' && !written, near: presses.some(p => p.doc && Math.abs(p.at - q.at) <= HOST_PRESS_MS) })
      if (written) hostKey({ ...q.write, at: q.at, press: q.press })
    }
    if (asked.length && !disposed) askedTimer = setTimeout(judge, Math.max(0, asked[0].until - now()))
  }
  // '' while the click before it may still be on its way
  function ownerOf(q) {
    const last = presses.filter(p => p.at <= q.at + HOST_CLOCK_MS).pop()
    const after = last && last.at >= q.press - HOST_CLOCK_MS
    const since = after && q.focus > last.at
    if (!after || (since && last.got < q.focus)) return now() >= q.until || disposed || presses.some(p => p.at > q.at + HOST_CLOCK_MS) ? 'there' : ''
    if (since || !last.doc || last.at > q.at - HOST_CLOCK_MS || last.at <= q.press + HOST_CLOCK_MS) return 'unclear'
    return 'here'
  }
  const keysHeld = () => holds > searches || asked.some(q => !q.box) || queue.some(q => q.run || q.mouse.late)
  /** false: at that time (Date.now) keys still wait here. true: all of them are with the engine, or were refused. */
  async function emptyBy(time) {
    while (!disposed && keysHeld()) {
      if (Date.now() >= time) return false
      await new Promise(r => setTimeout(r, 30))
    }
    return true
  }

  function pump() { advance(); tellWaiting() }
  function advance() {
    while (queue.length && !disposed) {
      const head = queue[0]
      if (holds) return
      if (head.run) {
        if (outstanding || pressing || head.key?.pending) return
        if (lost) { recheck(); return }
        if (head.needs !== undefined) {
          const onDocument = reached > Math.max(head.needs, elsewhere < head.key.at ? elsewhere : -Infinity)
          if (!onDocument && now() < head.until) { clearTimeout(hostTimer); hostTimer = setTimeout(pump, head.until - now()); return }
          if (!onDocument || reached > head.key.at - HOST_CLOCK_MS) { queue.shift(); armWait(); head.resolve({ ...REFUSED }); continue }
        }
        queue.shift(); armWait()
        if (head.key?.refused || typedForMissed(head.key)) { head.resolve({ ...REFUSED }); continue }
        send(head.run, head.key).then(head.resolve, head.reject)
        continue
      }
      if (running || outstanding) return
      if (head.mouse.late) { hold(takeBackLate(head.mouse)); return }
      const down = head.mouse.events[0]
      const wait = down.detail > 1 || Math.hypot(down.clientX - lastDown.x, down.clientY - lastDown.y) > DOUBLE_CLICK_PX
        ? 0 : lastDown.at + DOUBLE_CLICK_MS - now()
      if (wait > 0) { clearTimeout(spaceTimer); spaceTimer = setTimeout(pump, wait); return }
      queue.shift()
      if (!head.mouse.box || head.mouse.box.join() !== box().join()) { // the text under the pointer is another one now
        if (holding === head.mouse) holding = null
        lost = { gone: true }
        refuseHead()
        dropped('moved')
        continue
      }
      replay(head.mouse)
      // the second press of a double click belongs right behind the first
      while (queue.length && queue[0].mouse && queue[0].mouse.events[0].detail > 1) replay(queue.shift().mouse)
    }
  }
  function replay(group) {
    reached = Math.max(reached, group.events[0].timeStamp)
    if (holding === group) { holding = null; pressStarts(group.events[group.events.length - 1]) }   // still held down: the rest of the drag goes straight through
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
    if (disposed || !e.isTrusted || replayed.has(e)) return
    const press = e.type === 'mousedown' && e.button === 0
    if (press && e.target === canvas) {
      if (needsPress) { needsPress = false; verifyPress = true }
      found(e.timeStamp)
    }
    if (e.type === 'mousedown' && e.target === canvas) {
      if (e.button === 2) menu = { before: picture(), open: null }
      else if (press && menu && !outstanding) menu.open = picture()
    }
    if (press) { presses.push({ at: e.timeStamp, got: clock(), doc: e.target === canvas }); if (presses.length > 8) presses.shift() }
    orderMouse(e)
    if (press && asked.length) judge()
  }
  function orderMouse(e) {
    // The button went up where this page could not see it.
    if (holding && ((e.type === 'mousedown' && e.button === 0) || (e.type === 'mousemove' && (e.buttons & 1) === 0))) { letGo(); pump() }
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
    if (pressing === 'down') {
      if (e.type === 'mousemove' && (e.buttons & 1)) { lastMove = e; return }
      if (e.type === 'mousemove' || (e.type === 'mousedown' && e.button === 0)) releaseMissed()
      else if (e.type === 'mouseup' && e.button === 0) { pressEnds(); return }
    }
    if (e.type !== 'mousedown' || e.button !== 0) return
    if (e.target !== canvas) { elsewhere = e.timeStamp; return }
    const after = key => key && key.at > e.timeStamp   // typed after this press was made
    const late = sent.filter(after)
    const firstLate = queue.findIndex(q => after(q.key))
    sent = []; stayed = []
    // Writer counts clicks across a trip to the host (e.g. Details). The browser starts over at one.
    // On the same canvas even a double click can arrive as two singles. Keep those together only
    // while focus stayed here and the presses are close in both space and time.
    const near = (outstanding || lastDown.blurred) && now() - lastDown.at < DOUBLE_CLICK_MS &&
      Math.hypot(e.clientX - lastDown.x, e.clientY - lastDown.y) <= DOUBLE_CLICK_PX
    const separate = e.detail <= 1 && (near ? lastDown.blurred : outstanding)
    if (!late.length && firstLate < 0 && !running && !queue.length && !holds && !separate) { reached = Math.max(reached, e.timeStamp); pressStarts(e); return }
    const plain = e.detail <= 1 && !e.shiftKey && !e.ctrlKey && !e.metaKey && !e.altKey
    // before the press takes its place: an open composition is committed here, and it was typed first
    takeKeyboard()
    // The press itself is what brings the keyboard back to this page when something else had it. Cancelling it would
    // leave the keyboard there, and every key after it would be lost without a word.
    const away = typeof doc.hasFocus === 'function' && !doc.hasFocus()
    if (away) setTimeout(takeKeyboard, 0)
    const place = firstLate < 0 ? queue.length : firstLate
    const at = late.some(k => k.scrolled) ? null : box() // those keys ran already, and the document is not as it was pressed
    const before = queue[place - 1]
    // A plain click leaves nothing of a plain click right before it.
    if (plain && before && before.mouse && before.mouse.plain && before.mouse !== holding && !before.mouse.late) queue.splice(place - 1, 1, { mouse: holding = { events: [e], plain, box: at, late: null } })
    else queue.splice(place, 0, { mouse: holding = { events: [e], plain, box: at, late: late.length ? late : null } })
    if (away) e.stopImmediatePropagation()
    else swallow(e)
    pump()
  }
  function swallow(e) { e.preventDefault(); e.stopImmediatePropagation() }
  function takeKeyboard() {
    if (disposed || typeof onPressHeld !== 'function') return
    try { onPressHeld() } catch (_) { /* the click still counts */ }
  }

  function onCanvasDown(e) {
    if (e.button !== 0) return
    pressed = true
    lastDown = { at: now(), x: e.clientX, y: e.clientY, e, box: box(), plain: e.detail <= 1 && !e.shiftKey && !e.ctrlKey && !e.metaKey && !e.altKey }
  }
  function onRelease(e) {
    if (e.button !== 0 || !pressed) return
    pressed = false
    if (Math.hypot(e.clientX - lastDown.x, e.clientY - lastDown.y) >= 4) lastDown.plain = false
    // after this event has reached Qt, whose own listener is on the canvas
    outstanding++
    const [left, top, width, height] = box()
    points.push(width ? { x: (lastDown.x - left) / width, y: (lastDown.y - top) / width, h: height / width } : { x: -1, y: -1, h: 0 })
    // A direct press starts with an empty queue. On replay the previous keys have already
    // left it too. Letters typed while held belong to this release and wait for its answer.
    Promise.resolve().then(ask)
  }
  // The caret is where the click put it, or will never be.
  const notArrived = r => r.missing > 0 && !(r.pressed && !r.selected)
  // With text selected, "cannot tell whether that click was on the text" is not a yes.
  const unsure = (r, count) => r.missing === undefined && !(r.count >= count) && r.selected
  // '' while it cannot be told. Only with the click made on the document but not arrived there.
  function menuTook(r, count, where) {
    return menu && menu.open && where.length && (notArrived(r) || unsure(r, count)) ? clickAndMenu({ ...menu, after: picture(), at: where[0] }) : ''
  }
  async function ask() {
    // A release that timed out can still increment the next count. Check the engine press too.
    const verify = verifyPress || !!unconfirmed || (!!lost && !lost.gone)
    const last = points[points.length - 1]
    // Queued presses at one position, or a caret move between them, need distinct
    // receipts. A fresh retry at the same place after refusal needs one matching press.
    const overlap = unconfirmed && (!lost || lastDown.e.awdReplayed) && unconfirmed.count > seen && last?.h &&
      Math.hypot(last.x - unconfirmed.x, last.y - unconfirmed.y) * lastDown.box[2] <= 3
    if (verify && points.length) points[points.length - 1].verify = true
    const id = ++askId, at = now(), before = seen, count = seen + outstanding + (overlap ? 1 : 0), where = points.slice()
    let r = null, answeredAt = null
    for (;;) {
      try { r = await clickSeen(count, where) } catch (e) { r = null }
      if (id !== askId || disposed) return
      if (r && r.outcomeUnknown) {
        r = await engineAnswers()
        if (id !== askId || disposed) return
        if (r) continue
      }
      if (!r || !r.success || !(r.missing > 0 || unsure(r, count))) break
      const took = menuTook(r, count, where)
      // the clicks behind the one the menu took have arrived
      if (took && (where.length === 1 || r.missing === 1)) { menuClick(took, r, where); return }
      if (answeredAt === null) answeredAt = now()
      if (now() - answeredAt >= LOST_CLICK_MS) break
    }
    outstanding = 0
    points = []
    if (r && Number.isFinite(r.count)) seen = r.count
    if (verifyPress && r?.matched === true) verifyPress = false
    if ((verify && r?.matched !== true) || (r && r.success && notArrived(r))) {
      unconfirmed = { ...last, count: count - (overlap ? 1 : 0) }
      lost = { count, points: where, verify }
    }
    else if (seen > before) {
      // A busy engine may have received the press only now. Its double-click clock starts there.
      lastDown.at = now()
      unconfirmed = null; lost = null; menu = null
    }
    if (!r || !r.success || unsure(r, count) || (seen < count && r.selected && now() - at > SLOW_CLICK_MS)) refuseHead()
    pump()
  }
  function menuClick(took, r, where) {
    const again = took === 'outside' && where.length === 1
    if (again && !lastDown.plain) { // a drag or a double click: not made again from here
      lost = { count: seen + outstanding, points: where }
      refuseHead()
    } else {
      lost = null
      if (again) queue.unshift({ mouse: { events: [lastDown.e, releaseOf(lastDown.e)], plain: true, box: lastDown.box, late: null } })
    }
    outstanding = 0; points = []; menu = null
    if (Number.isFinite(r.count)) seen = r.count
    pump()
  }
  // The menu closes on a key, and the text below it moves when it is scrolled: the pictures say nothing then.
  function forgetMenu() { if (menu && !menu.open) menu = null }
  function onKey(e) {
    if (!e.isTrusted || /^(Shift|Control|Alt|Meta|CapsLock)$/.test(e.key)) return
    forgetMenu()
    pressedKeyAt = e.timeStamp
    const ime = e.isComposing || e.keyCode === 229
    if (!(ime && typedAt && typedAt.ime)) typedAt = { at: e.timeStamp, ime } // a composition counts from its first key
  }
  const releaseOf = e => ({ type: 'mouseup', clientX: e.clientX, clientY: e.clientY, screenX: e.screenX, screenY: e.screenY, button: 0, buttons: 0, detail: e.detail || 1 })
  function letGo() {
    if (!holding) return
    const last = holding.events[holding.events.length - 1]
    holding.events.push(releaseOf(last))
    holding = null
  }

  for (const type of ['mousedown', 'mousemove', 'mouseup']) win.addEventListener(type, onMouse, true)
  canvas.addEventListener('mousedown', onCanvasDown)
  const onBlur = () => { lastDown.blurred = true }
  win.addEventListener('blur', onBlur)
  win.addEventListener('mouseup', onRelease)
  win.addEventListener('keydown', onKey, true)
  win.addEventListener('wheel', forgetMenu, { capture: true, passive: true })

  return {
    run,
    hold,
    /** A command that moves the caret, given before any press that comes now. */
    moveCaret: command => send(command),
    search,
    movedSince,
    hostKey,
    askKey,
    emptyBy,
    /** The caret was put somewhere on purpose (a file was loaded, a cell selected): no click to wait for. */
    caretPlaced,
    requirePress() { needsPress = true },
    loaded() { needsPress = verifyPress = false },
    cancelChecks() {
      keyEpoch++
      refuseCommands()
      for (const q of asked) q.tell({ written: false, lost: true, near: false })
      asked = []
      sent = []; stayed = []; presses.length = 0; missed.length = 0
      missedAt = Infinity; reached = -Infinity; typedAt = null
      if (queue.length) dropped('closed')
      queue.length = 0
      holding = null
      clearTimeout(waitTimer)
      pump()
    },
    /** at: this page's event time; Infinity: the user has pressed something else since */
    pressMissed(at) {
      if (at === Infinity) { found(clock()); return }
      if (presses.some(p => p.doc && p.at > at)) return
      missedAt = at
      reportStayed()
      const late = sent.filter(k => k.at > at)
      if (!late.length) return
      sent = sent.filter(k => !late.includes(k))
      const text = late.map(k => k.text).join('')
      hold(takeBackKeys(late).then(again => { if (again) refusedText(text, late[0].documentGeneration); else if (typeof onTypedEarly === 'function') onTypedEarly(text) }))
    },
    destroy() {
      if (queue.some(q => q.mouse)) dropped('closed')
      disposed = true
      judge()
      clearTimeout(waitTimer); clearTimeout(spaceTimer); clearTimeout(hostTimer)
      refuseCommands()
      for (const type of ['mousedown', 'mousemove', 'mouseup']) win.removeEventListener(type, onMouse, true)
      canvas.removeEventListener('mousedown', onCanvasDown)
      win.removeEventListener('blur', onBlur)
      win.removeEventListener('mouseup', onRelease)
      win.removeEventListener('keydown', onKey, true)
      win.removeEventListener('wheel', forgetMenu, true)
    },
  }
}
