// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Regression & contract tests for dev-board#3089:
// 1. Deactivating an editor immediately stops post-switch keyboard input (Word/Excel/PPT)
//    while letting pre-switch in-flight keys finish landing in the old file.
// 2. Chinese IME mid-composition tab switch never writes uncommitted pinyin to any file
//    and explicitly alerts the user via onCompositionAborted (never silently swallowed).
// 3. Never locks out the editor: lost set-active(true), missing active-ack, or engine
//    restart all recover; clicking the document body ALWAYS restores typing.
// 4. Cross-process late key detection uses unified wall-clock ms
//    (`performance.timeOrigin + event.timeStamp`), never raw per-process timeStamp.
// 5. External controls (AI chat, search/find, rename, dialogs, live split sibling) never
//    have focus stolen or keys buffered; shortcuts are never buffered for delayed replay.
// 6. Dual-visible split panes stay unlocked for direct clicks while only the focused pane
//    arms host-level handoff buffering.
import { charactersOf, createTypingLedger } from '../../src/utils/unsavedTyping.js'
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { JSDOM } from 'jsdom'
import { attachImeOverlay } from '../../src/composables/zetaOfficeImeOverlay.js'
import {
  createTabInputHandoff,
  classifyHandoffKeyEvent,
  isInteractiveFocusOutsideEditor,
  noteEditorKeyboardFocused,
  clearEditorKeyboardFocused,
  eventWallTimeMs,
  isStaleWallEvent,
} from '../../src/utils/editorInputHandoff.js'

const EDITOR_VUE = readFileSync(new URL('../../src/components/LibreOfficeEditor.vue', import.meta.url), 'utf8')
const EDITOR_MAIN = readFileSync(new URL('../../src/zetaoffice/editor-main.js', import.meta.url), 'utf8')
const PRESS_CANCELLATION = EDITOR_MAIN.slice(EDITOR_MAIN.indexOf('let documentGeneration ='), EDITOR_MAIN.indexOf('function confirmPress('))
const OVERVIEW_VUE = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')

function mountOverlayInDom(opts = {}) {
  const dom = new JSDOM('<!doctype html><html><body><div id="wrap"><canvas id="qtcanvas" tabindex="0"></canvas></div></body></html>', {
    url: 'https://example.test/editor.html',
  })
  const { window } = dom
  const prev = {
    window: globalThis.window,
    document: globalThis.document,
    navigator: globalThis.navigator,
    getComputedStyle: globalThis.getComputedStyle,
  }
  globalThis.window = window
  globalThis.document = window.document
  Object.defineProperty(globalThis, 'navigator', { value: window.navigator, configurable: true })
  globalThis.getComputedStyle = window.getComputedStyle.bind(window)

  const canvas = window.document.getElementById('qtcanvas')
  const commits = []
  const commands = []
  const staleEvents = []
  const abortedCompositions = []
  let recoveredCount = 0
  const qtCanvasKeys = []
  canvas.addEventListener('keydown', (e) => {
    if (!e.defaultPrevented) qtCanvasKeys.push(e.key)
  })

  const overlay = attachImeOverlay({
    canvas,
    commit: (text) => { commits.push(text); return { success: true } },
    onEnter: () => { commands.push(['insert_paragraph', {}]); return { success: true } },
    sendCommand: (action, params) => { commands.push([action, params]); return { success: true } },
    onStaleInput: (info) => { staleEvents.push(info) },
    onCompositionAborted: (info) => { abortedCompositions.push(info) },
    onActiveRecovered: () => { recoveredCount++ },
    ...opts,
  })

  const cleanup = () => {
    overlay.destroy()
    globalThis.window = prev.window
    globalThis.document = prev.document
    Object.defineProperty(globalThis, 'navigator', { value: prev.navigator, configurable: true })
    globalThis.getComputedStyle = prev.getComputedStyle
    dom.window.close()
  }

  return {
    dom, window, canvas, overlay, commits, commands, staleEvents, abortedCompositions,
    get recoveredCount() { return recoveredCount },
    qtCanvasKeys, cleanup,
  }
}

function dispatchKey(win, target, key, init = {}) {
  const ev = new win.KeyboardEvent('keydown', { key, bubbles: true, cancelable: true, ...init })
  if (typeof init.timeStamp === 'number') {
    Object.defineProperty(ev, 'timeStamp', { value: init.timeStamp, configurable: true })
  }
  target.dispatchEvent(ev)
  return ev
}

function dispatchInput(win, target, data, init = {}) {
  const ev = new win.InputEvent('input', { data, inputType: 'insertText', bubbles: true, cancelable: true, ...init })
  if (typeof init.timeStamp === 'number') {
    Object.defineProperty(ev, 'timeStamp', { value: init.timeStamp, configurable: true })
  }
  target.value = (target.value || '') + (data || '')
  target.dispatchEvent(ev)
  return ev
}

test('deactivating overlay blocks post-switch IME & Qt canvas keys (Word/Excel/PPT) while allowing pre-switch in-flight key to finish in old file', () => {
  const env = mountOverlayInDom()
  try {
    const now = performance.now(), nowWall = performance.timeOrigin + now
    // Simulate deactivation happening at nowWall
    env.overlay.setActive(false, { epoch: 1, deactivatedAtWallMs: nowWall })
    assert.equal(env.overlay.element.disabled, true, 'overlay input must be disabled when inactive')

    // A key physically pressed BEFORE the switch (30ms earlier) still belongs to the old file
    const preSwitchTs = Math.max(1, now - 30)
    dispatchInput(env.window, env.overlay.element, 'P', { timeStamp: preSwitchTs })
    assert.deepEqual(env.commits, ['P'], 'in-flight key pressed before leaving must finish landing in old file')

    // Keys pressed AFTER deactivation must be completely blocked (both IME overlay & Qt canvas for Calc/Impress)
    const postSwitchTs = performance.now() + 40
    dispatchKey(env.window, env.overlay.element, 'A', { timeStamp: postSwitchTs })
    dispatchInput(env.window, env.overlay.element, 'A', { timeStamp: postSwitchTs })
    dispatchKey(env.window, env.overlay.element, 'Enter', { timeStamp: postSwitchTs })
    dispatchKey(env.window, env.overlay.element, 'Backspace', { timeStamp: postSwitchTs })

    const canvasEv = dispatchKey(env.window, env.canvas, 'x', { timeStamp: postSwitchTs })
    assert.equal(canvasEv.defaultPrevented, true, 'inactive guest must preventDefault post-switch canvas keydown')
    assert.deepEqual(env.qtCanvasKeys, [], 'Qt canvas listener must not receive post-switch keys while inactive')
    assert.deepEqual(env.commits, ['P'], 'no post-switch chars may enter old file')
    assert.deepEqual(env.commands, [], 'no post-switch editing commands may enter old file')

    // Re-activating resumes normal input
    env.overlay.setActive(true, { epoch: 2, activatedAtWallMs: nowWall + 100 })
    assert.equal(env.overlay.element.disabled, false)
    dispatchInput(env.window, env.overlay.element, 'Z', { timeStamp: performance.now() + 120 })
    assert.deepEqual(env.commits, ['P', 'Z'])
  } finally {
    env.cleanup()
  }
})

test('switching tabs mid Chinese IME composition never writes uncommitted pinyin and alerts via onCompositionAborted', () => {
  const env = mountOverlayInDom()
  try {
    const { window: win, overlay } = env
    overlay.element.dispatchEvent(new win.Event('compositionstart'))
    overlay.element.value = 'zhongwen'
    overlay.element.dispatchEvent(new win.CompositionEvent('compositionupdate', { data: 'zhongwen' }))

    // User switches tab while IME composition is still open
    overlay.setActive(false, { epoch: 1 })
    assert.equal(env.abortedCompositions.length, 1, 'unfinished IME composition must trigger explicit notice')
    assert.equal(env.abortedCompositions[0].text, 'zhongwen')

    // Browser/OS fires compositionend + trailing input when input blurs/disables
    overlay.element.dispatchEvent(new win.CompositionEvent('compositionend', { data: 'zhongwen' }))
    dispatchInput(win, overlay.element, 'zhongwen')
    assert.deepEqual(env.commits, [], 'uncommitted pinyin must never be written to any file')

    // Switching back allows fresh composition to commit normally
    overlay.setActive(true, { epoch: 2 })
    overlay.element.dispatchEvent(new win.Event('compositionstart'))
    overlay.element.dispatchEvent(new win.CompositionEvent('compositionupdate', { data: '中文' }))
    overlay.element.dispatchEvent(new win.CompositionEvent('compositionend', { data: '中文' }))
    assert.deepEqual(env.commits, ['中文'])
  } finally {
    env.cleanup()
  }
})

test('editor can never be locked out: clicking canvas recovers typing even when set-active(true) was lost', () => {
  const env = mountOverlayInDom({ initialActive: false })
  try {
    assert.equal(env.overlay.element.disabled, true)
    // Simulate lost set-active(true): user clicks the document canvas directly
    env.canvas.dispatchEvent(new env.window.MouseEvent('mousedown', { button: 0, bubbles: true, cancelable: true }))
    env.canvas.dispatchEvent(new env.window.MouseEvent('mouseup', { button: 0, bubbles: true, cancelable: true }))

    assert.equal(env.overlay.element.disabled, false, 'clicking canvas must unlock overlay input')
    assert.ok(env.recoveredCount >= 1, 'must notify host of self-recovery')

    dispatchInput(env.window, env.overlay.element, 'K', { timeStamp: performance.now() + 20 })
    assert.deepEqual(env.commits, ['K'], 'typing after clicking canvas must commit normally')
  } finally {
    env.cleanup()
  }
})

test('cross-process wall-clock comparison uses performance.timeOrigin + event.timeStamp instead of raw timeStamp', () => {
  const hostOrigin = 1798600000000
  const guestOrigin = 1798600005000 // guest webview booted 5 seconds after host!
  // Host switches tab at wall time hostOrigin + 10000 (= 1798600010000)
  const switchedAtWallMs = hostOrigin + 10000
  // Inside guest (origin = +5000), current wall time is switchedAtWallMs + 20 (guest perf.now() = 5020)
  const guestPerf = { timeOrigin: guestOrigin }
  const currentWallMs = switchedAtWallMs + 20

  // Late key pressed 80ms BEFORE tab switch: guest event.timeStamp = 4920
  // Note: raw 4920 vs host 10000 would be meaningless without timeOrigin!
  const lateEv = { timeStamp: 4920 }
  assert.equal(eventWallTimeMs(lateEv, currentWallMs, guestPerf), switchedAtWallMs - 80)
  assert.equal(isStaleWallEvent(lateEv, switchedAtWallMs, currentWallMs, guestPerf), true, 'key pressed 80ms before switch must be rejected')

  // Fresh key pressed 15ms AFTER tab switch: guest event.timeStamp = 5015
  const freshEv = { timeStamp: 5015 }
  assert.equal(eventWallTimeMs(freshEv, currentWallMs, guestPerf), switchedAtWallMs + 15)
  assert.equal(isStaleWallEvent(freshEv, switchedAtWallMs, currentWallMs, guestPerf), false, 'fresh key after switch must be allowed')

  // Overlay rejects late key and notifies host via onStaleInput
  const env = mountOverlayInDom({ initialActive: false })
  try {
    const activatedWall = performance.timeOrigin + performance.now()
    env.overlay.setActive(true, { epoch: 3, activatedAtWallMs: activatedWall })
    const beforeSwitchTs = Math.max(1, performance.now() - 120)
    const staleKey = dispatchKey(env.window, env.overlay.element, 'Q', { timeStamp: beforeSwitchTs })
    assert.equal(staleKey.defaultPrevented, true)
    dispatchInput(env.window, env.overlay.element, 'Q', { timeStamp: beforeSwitchTs })
    assert.deepEqual(env.commits, [], 'pre-switch late keystroke must not write into newly active file')
    assert.ok(env.staleEvents.length >= 1, 'must notify host via onStaleInput')

    const freshTs = performance.now() + 20
    dispatchInput(env.window, env.overlay.element, 'W', { timeStamp: freshTs })
    assert.deepEqual(env.commits, ['W'])
  } finally {
    env.cleanup()
  }
})

test('host input handoff buffers pre-focus typing across 0/50/100/400/1000ms, ignores external focus & shortcuts, and respects split sibling frames', async () => {
  // 1. Shortcuts and IME composing keys are never buffered
  for (const ev of [
    { key: 's', ctrlKey: true },
    { key: 'z', ctrlKey: true },
    { key: 'z', metaKey: true, shiftKey: true },
    { key: 'c', ctrlKey: true },
    { key: 'v', ctrlKey: true },
    { key: 'f', altKey: true },
    { key: 'Escape' },
    { key: 'F5' },
    { key: 'ArrowDown' },
    { key: 'a', isComposing: true },
    { key: 'a', keyCode: 229 },
    { key: 'Process' },
  ]) {
    assert.equal(classifyHandoffKeyEvent(ev), null, `must not buffer ${JSON.stringify(ev)}`)
  }
  assert.deepEqual(classifyHandoffKeyEvent({ key: 'A' }), { type: 'text', text: 'A', label: 'A' })
  assert.deepEqual(classifyHandoffKeyEvent({ key: 'Enter' }), { type: 'enter', label: '\n' })
  assert.deepEqual(classifyHandoffKeyEvent({ key: 'Backspace' }), { type: 'backspace', label: '' })
  assert.deepEqual(classifyHandoffKeyEvent({ key: 'Tab', shiftKey: true }), { type: 'tab', shift: true, label: '\t' })

  // 2. External interactive controls (dialog, find box, AI chat, rename input, live split sibling)
  const dom = new JSDOM(`<!doctype html><html><body>
    <div class="awd-dlg-mask"><div class="dlg-body" tabindex="-1"></div></div>
    <div role="dialog"><div class="inner"></div></div>
    <div class="etb-find-layer"><input id="find" /></div>
    <div class="chat-composer"><div id="ai-rich" class="chat-input-rich" contenteditable="true"></div></div>
    <input id="rename" class="file-rename-input" />
    <iframe id="split-right"></iframe>
    <iframe id="standby-hidden" style="visibility:hidden"></iframe>
    <div id="tab" class="tab-item"></div>
  </body></html>`)
  try {
    const d = dom.window.document
    const rightFrame = d.querySelector('#split-right')
    const standbyFrame = d.querySelector('#standby-hidden')
    rightFrame.getClientRects = () => [{ width: 400, height: 400 }]
    standbyFrame.getClientRects = () => [{ width: 400, height: 400 }]

    for (const sel of ['.dlg-body', '[role="dialog"] .inner', '#find', '#ai-rich', '#rename']) {
      assert.equal(isInteractiveFocusOutsideEditor(d.querySelector(sel), null, { checkModal: false, document: d, window: dom.window }), true, `${sel} must keep focus`)
    }
    assert.equal(isInteractiveFocusOutsideEditor(rightFrame, null, { checkModal: false, document: d, window: dom.window, respectSiblingFrame: true }), true, 'visible sibling split frame must keep focus')
    assert.equal(isInteractiveFocusOutsideEditor(standbyFrame, null, { checkModal: false, document: d, window: dom.window, respectSiblingFrame: true }), false, 'hidden standby frame must not block focus')
    assert.equal(isInteractiveFocusOutsideEditor(d.body, null, { checkModal: false, document: d, window: dom.window }), false)
    assert.equal(isInteractiveFocusOutsideEditor(d.querySelector('#tab'), null, { checkModal: false, document: d, window: dom.window }), false)
  } finally {
    dom.window.close()
  }

  // 3. Replays buffered keys in order strictly to the target file across 0/50/100/400/1000ms delays
  for (const delay of [0, 50, 100, 400, 1000]) {
    let wallClock = 1798600000000
    const dropped = []
    const handoff = createTabInputHandoff({ now: () => wallClock, onDropped: (e) => dropped.push(e) })
    handoff.activate({ fileId: 'doc-a', epoch: 10, armed: true, activatedAtWallMs: wallClock })
    wallClock += delay
    for (const ch of 'EVICT') {
      const r = handoff.captureKeyEvent({ key: ch, timeStamp: wallClock })
      assert.equal(r.handled, true)
      assert.equal(r.queued, true)
    }
    handoff.captureKeyEvent({ key: 'Enter', timeStamp: wallClock })
    handoff.captureKeyEvent({ key: '1', timeStamp: wallClock })

    const files = { 'doc-c': [], 'doc-a': [], 'doc-b': [] }
    const execA = {
      executeCommand: async (action, params) => {
        files['doc-a'].push([action, params])
        return { success: true }
      },
    }
    const res = await handoff.drainTo(execA, { isStillValid: (fid, ep) => fid === 'doc-a' && ep === 10 })
    assert.equal(res.ok, true)
    assert.deepEqual(files['doc-a'], [
      ['insert_at_cursor', { text: 'EVICT', replaceSelection: true }],
      ['insert_paragraph', { replaceSelection: true }],
      ['insert_at_cursor', { text: '1', replaceSelection: true }],
    ])
    assert.deepEqual(files['doc-c'], [], 'previous file must receive nothing')
    assert.deepEqual(files['doc-b'], [], 'third file must receive nothing')
    assert.deepEqual(dropped, [])
  }

  // 4. Switching away to a 3rd file before replay invalidates buffer & notifies user; 3rd file stays clean
  {
    const wallClock = 1798600010000
    const dropped = []
    const handoff = createTabInputHandoff({ now: () => wallClock, onDropped: (e) => dropped.push(e) })
    handoff.activate({ fileId: 'doc-a', epoch: 11, armed: true, activatedAtWallMs: wallClock })
    handoff.captureKeyEvent({ key: 'X', timeStamp: wallClock + 5 })
    handoff.captureKeyEvent({ key: 'Y', timeStamp: wallClock + 10 })
    handoff.deactivate('switched')
    assert.equal(dropped.length, 1)
    assert.equal(dropped[0].reason, 'switched')
    assert.equal(dropped[0].text, 'XY')
    assert.equal(handoff.pendingCount(), 0)
  }

  // 5. Late keystroke with wall time predating activation is rejected & notifies user
  {
    const wallClock = 1798600020000
    const dropped = []
    const handoff = createTabInputHandoff({ now: () => wallClock, onDropped: (e) => dropped.push(e) })
    handoff.activate({ fileId: 'doc-b', epoch: 12, armed: true, activatedAtWallMs: wallClock })
    const r = handoff.captureKeyEvent({ key: 'L', timeStamp: wallClock - 80 })
    assert.equal(r.handled, true)
    assert.equal(r.stale, true)
    assert.equal(handoff.pendingCount(), 0)
    assert.equal(dropped.length, 1)
    assert.equal(dropped[0].reason, 'stale')
  }
})

test('editing keys (Backspace/Delete/Enter/Space/Ctrl+X/V/Z) replay in exact order with typed text and FileTree keeps its own focus & keys', async () => {
  // 1. Typing 'abc' then Ctrl+Z during handoff replays insert_at_cursor('abc') strictly BEFORE undo
  //    (so undo reverts the just-typed text, NEVER prior document content).
  {
    const wallClock = 1798600030000
    const dropped = []
    const handoff = createTabInputHandoff({ now: () => wallClock, onDropped: (e) => dropped.push(e) })
    handoff.activate({ fileId: 'doc-a', epoch: 21, armed: true, activatedAtWallMs: wallClock })
    for (const ch of 'abc') {
      assert.equal(handoff.captureKeyEvent({ key: ch, timeStamp: wallClock + 5 }).queued, true)
    }
    // Ctrl+Z via host keydown while 'abc' is buffered must queue AFTER 'abc'
    const cz = handoff.captureKeyEvent({ key: 'z', ctrlKey: true, timeStamp: wallClock + 10 })
    assert.equal(cz.handled, true)
    assert.equal(cz.queued, true)
    // Ctrl+S must STILL never be buffered
    assert.equal(handoff.captureKeyEvent({ key: 's', ctrlKey: true, timeStamp: wallClock + 12 }).handled, false)

    const ops = []
    const exec = { executeCommand: async (a, p) => { ops.push([a, p]); return { success: true } } }
    const res = await handoff.drainTo(exec, { isStillValid: () => true })
    assert.equal(res.ok, true)
    assert.deepEqual(ops, [
      ['insert_at_cursor', { text: 'abc', replaceSelection: true }],
      ['undo', {}],
    ])
    assert.deepEqual(dropped, [])
  }

  // 2. Electron menuUndo() arriving while 'xyz' is buffered/replaying enqueues undo AFTER 'xyz'
  {
    const wallClock = 1798600040000
    const handoff = createTabInputHandoff({ now: () => wallClock })
    handoff.activate({ fileId: 'doc-a', epoch: 22, armed: true, activatedAtWallMs: wallClock })
    for (const ch of 'xyz') handoff.captureKeyEvent({ key: ch, timeStamp: wallClock + 2 })
    handoff.enqueueCommand({ type: 'undo', label: '' })
    const ops = []
    const exec = { executeCommand: async (a, p) => { ops.push([a, p]); return { success: true } } }
    await handoff.drainTo(exec, { isStillValid: () => true })
    assert.deepEqual(ops, [
      ['insert_at_cursor', { text: 'xyz', replaceSelection: true }],
      ['undo', {}],
    ])
  }

  // 3. Ready-tab pre-focus keys: Backspace, Delete, Enter, Space, Ctrl+X, Ctrl+V, Ctrl+Z all execute on target in order
  {
    const wallClock = 1798600050000
    const handoff = createTabInputHandoff({ now: () => wallClock })
    handoff.activate({ fileId: 'doc-a', epoch: 23, armed: true, activatedAtWallMs: wallClock })
    assert.equal(handoff.captureKeyEvent({ key: 'Backspace', timeStamp: wallClock + 1 }, { editorReady: true }).queued, true)
    assert.equal(handoff.captureKeyEvent({ key: 'Delete', timeStamp: wallClock + 2 }, { editorReady: true }).queued, true)
    assert.equal(handoff.captureKeyEvent({ key: 'Enter', timeStamp: wallClock + 3 }, { editorReady: true }).queued, true)
    assert.equal(handoff.captureKeyEvent({ key: ' ', timeStamp: wallClock + 4 }, { editorReady: true }).queued, true)
    assert.equal(handoff.captureKeyEvent({ key: 'x', ctrlKey: true, timeStamp: wallClock + 5 }, { editorReady: true }).queued, true)
    assert.equal(handoff.captureKeyEvent({ key: 'v', ctrlKey: true, timeStamp: wallClock + 6 }, { editorReady: true }).queued, true)
    assert.equal(handoff.captureKeyEvent({ key: 'z', metaKey: true, timeStamp: wallClock + 7 }, { editorReady: true }).queued, true)

    const ops = []
    let clipBuf = 'PASTED'
    const clipboard = {
      writeText: async (t) => { clipBuf = t },
      readText: async () => clipBuf,
    }
    const exec = {
      executeCommand: async (a, p) => {
        ops.push([a, p])
        if (a === 'get_selection') return { success: true, text: 'CUTSEL' }
        return { success: true }
      },
    }
    const res = await handoff.drainTo(exec, { isStillValid: () => true, clipboard })
    assert.equal(res.ok, true)
    assert.deepEqual(ops, [
      ['delete_backward', {}],
      ['delete_forward', {}],
      ['insert_paragraph', { replaceSelection: true }],
      ['insert_at_cursor', { text: ' ', replaceSelection: true }],
      ['get_selection', { clipboard: true }],
      ['delete_backward', { clipboard: true }],
      ['replace_selection', { text: 'CUTSEL', clipboard: true }],
      ['undo', {}],
    ])
  }

  // 4. Focus inside left .file-tree is external: Enter (rename), Delete, Space (Quick Look) stay in FileTree
  const dom = new JSDOM('<!doctype html><html><body><div class="file-tree" tabindex="0"><div id="item">doc-a.docx</div></div></body></html>')
  try {
    const d = dom.window.document
    const tree = d.querySelector('.file-tree')
    const item = d.querySelector('#item')
    assert.equal(isInteractiveFocusOutsideEditor(tree, null, { checkModal: false, document: d, window: dom.window }), true, '.file-tree must keep focus')
    assert.equal(isInteractiveFocusOutsideEditor(item, null, { checkModal: false, document: d, window: dom.window }), true, 'element inside .file-tree must keep focus')

    const wallClock = 1798600060000
    const handoff = createTabInputHandoff({ now: () => wallClock })
    handoff.activate({ fileId: 'doc-a', epoch: 24, armed: true, activatedAtWallMs: wallClock })
    for (const key of ['Enter', 'Delete', 'Backspace', ' ']) {
      const r = handoff.captureKeyEvent({ key, timeStamp: wallClock + 5 }, { isExternalFocus: true, editorReady: true })
      assert.equal(r.handled, false, `${key} in FileTree must not be captured into document`)
    }
    assert.equal(handoff.pendingCount(), 0)
  } finally {
    dom.window.close()
  }
})

const CLICK = Symbol('click')
function createPairedHostGuestHarness() {
  const hostDom = new JSDOM('<!doctype html><html><body><div id="mounts"></div><div class="etb"><button id="toolbar-btn">Bold</button></div><button id="chat-send">Send</button><div class="etb-find-box"><input id="find-input" /></div><input id="chat"><div class="file-tree" tabindex="0" id="tree"></div></body></html>', { url: 'https://host.test/' })
  const guestDom = new JSDOM('<!doctype html><html><body><div id="wrap"><canvas id="qtcanvas" tabindex="0"></canvas></div></body></html>', { url: 'https://guest.test/' })
  const hw = hostDom.window, doc = hw.document
  const gw = guestDom.window
  gw.focus = () => {}

  const swap = (w, fn) => {
    const prev = [globalThis.window, globalThis.document, Object.getOwnPropertyDescriptor(globalThis, 'navigator'), globalThis.getComputedStyle]
    globalThis.window = w
    globalThis.document = w.document
    Object.defineProperty(globalThis, 'navigator', { value: w.navigator, configurable: true })
    globalThis.getComputedStyle = w.getComputedStyle.bind(w)
    try { return fn() } finally {
      globalThis.window = prev[0]
      globalThis.document = prev[1]
      if (prev[2]) Object.defineProperty(globalThis, 'navigator', prev[2])
      globalThis.getComputedStyle = prev[3]
    }
  }

  const body = EDITOR_VUE.slice(EDITOR_VUE.indexOf('<script>') + 8, EDITOR_VUE.indexOf('</script>'))
    .replace(/^import OfficeNavigation .*$/m, 'const OfficeNavigation = {}')
    .replace(/^import .*$/gm, '')
    .replace(/export default \{/, 'return {')

  let ep = 0
  const makePairedEditor = ({ active = false, docKind = 'writer', execDelay = 1, dropSetActive = false, dropFirstSetActiveOnly = false, stallMs = 0 } = {}) => {
    const toasts = [], ops = [], sentToGuest = [], sentToHost = []
    let setActiveDropCount = 0
    let dead = false
    // Stalled guest (dev-board#3089): while busy, messages and keys wait in the guest. When it recovers,
    // Chromium runs the queued keys before the queued messages, so keys can meet a still inactive guest.
    let stallEndsAt = 0
    let stallTimer = null
    const stalledKeys = [], stalledTasks = []
    const guestBusy = () => performance.now() < stallEndsAt
    const inGuest = fn => (guestBusy() ? stalledTasks.push(fn) : fn())
    const endStall = () => {
      stallEndsAt = 0
      if (dead) return
      for (const [key, at] of stalledKeys.splice(0)) (key === CLICK ? guestClick : guestKey)(key === CLICK ? at : key, at)
      for (const fn of stalledTasks.splice(0)) fn()
    }
    const guestKey = (key, timeStamp = performance.now()) => swap(gw, () => {
      const input = guest.overlay.element
      const target = !input.disabled && gw.document.activeElement === input ? input : gw.document.body
      if (dispatchKey(gw, target, key, { timeStamp }).defaultPrevented || target !== input) return
      dispatchInput(gw, input, key, { timeStamp })
    })
    const guestClick = (timeStamp = performance.now()) => swap(gw, () => {
      for (const type of ['mousedown', 'mouseup']) {
        const ev = new gw.MouseEvent(type, { button: 0, bubbles: true, cancelable: true })
        Object.defineProperty(ev, 'timeStamp', { value: timeStamp, configurable: true })
        gw.document.getElementById('qtcanvas').dispatchEvent(ev)
      }
    })
    const el = doc.createElement('iframe')
    el.tabIndex = 0
    el.getClientRects = () => [{ width: 100, height: 100 }]
    doc.getElementById('mounts').appendChild(el)
    let focusCalls = 0
    el.focus = () => {
      focusCalls++
      if (!el.inert) Object.defineProperty(doc, 'activeElement', { value: el, configurable: true })
    }
    el.blur = () => {
      Object.defineProperty(doc, 'activeElement', { value: doc.body, configurable: true })
    }
    const env = {
      ReviewPanel: null, EditorToolbar: null, EvidenceStaleBar: null,
      uni: { showToast: o => toasts.push(o.title), $emit() {}, $on() {}, $off() {} },
      STATUS_OPEN_FAILED: 'openFailed',
      nextInputSwitchEpoch: () => (++ep),
      nowWallMs: () => performance.timeOrigin + performance.now(),
      isExternalInteractiveFocus: (a, b, o = {}) => isInteractiveFocusOutsideEditor(a, b, { ...o, document: doc, window: hw, checkModal: false }),
      createTabInputHandoff, charactersOf, createTypingLedger,
      document: doc, window: hw,
    }
    const opts = new Function(...Object.keys(env), body)(...Object.values(env))
    const vm = {
      file: { id: 'doc-a', name: 'doc-a.docx' },
      active, ready: true, _documentOpened: true, loadingOverlayVisible: false, docLoadFailed: false, noWebGL: false,
      statusKey: 'ready', docKind, canWrite: true, formatReadOnly: false, paneFocused: true,
      inputError: '', inputErrorTitle: '', webviewEl: el, $el: el,
      $t: (k, p) => k + (p ? JSON.stringify(p) : ''),
      $nextTick: f => Promise.resolve().then(f),
      $emit() {},
      $refs: { toolbar: { run: a => ops.push(['toolbar:' + a, {}]) } },
    }
    for (const [k, f] of Object.entries(opts.methods)) vm[k] = f.bind(vm)
    vm._watch = opts.watch
    vm.executor = { executeCommand: async (a, p) => { if (guestBusy()) await new Promise(r => stalledTasks.push(r)); ops.push([a, p]); await new Promise(r => setTimeout(r, execDelay)); return { success: true } } }
    vm._activeEpoch = 0
    vm._inputHandoff = createTabInputHandoff({ onDropped: i => vm.notifyDroppedHandoffInput(i) })

    const a0 = EDITOR_MAIN.indexOf("let editorActive = q.get('active')")
    const a1 = EDITOR_MAIN.indexOf('// The app locale', a0)
    const s0 = EDITOR_MAIN.indexOf("if (msg.type === 'set-active')")
    const s1 = EDITOR_MAIN.indexOf("if (msg.type === 'paint-sync')", s0)
    const hostSubs = new Set()
    const toHost = m => {
      if (dead) return
      sentToHost.push(m)
      setTimeout(() => { if (!dead) hostSubs.forEach(h => h(m)) }, 0)
    }
    const guest = swap(gw, () => {
      const canvas = gw.document.getElementById('qtcanvas')
      const fn = new Function('window', 'document', 'q', 'hostTransport', 'mk',
        EDITOR_MAIN.slice(a0, a1)
        + PRESS_CANCELLATION
        + '\nlet activeOverlay = null;\n'
        + 'activeOverlay = mk({ onActiveRecovered(){ editorActive = true; hostTransport.send({__lo:"lo-relay",type:"active-recovered",epoch:editorActiveEpoch}) }, onStaleInput: i => hostTransport.send({__lo:"lo-relay",type:"stale-input",...i}), onCompositionAborted: i => hostTransport.send({__lo:"lo-relay",type:"composition-aborted",...i}), initialActive: editorActive });\n'
        + 'return { overlay: activeOverlay, isActive: () => editorActive, onMsg(msg){\n' + EDITOR_MAIN.slice(s0, s1) + '\n} }')
      return fn(gw, gw.document, new URLSearchParams(active ? 'active=1' : 'active=0'), { send: toHost },
        o => attachImeOverlay({ canvas, commit: t => { ops.push(['guest-commit', t]); return { success: true } }, ...o }))
    })
    const transport = {
      subscribe: h => { hostSubs.add(h); return () => hostSubs.delete(h) },
      send: m => {
        if (dead) return
        sentToGuest.push(m)
        if (m.type === 'set-active') {
          if (dropSetActive) return
          if (dropFirstSetActiveOnly && setActiveDropCount === 0) { setActiveDropCount++; return }
        }
        setTimeout(() => inGuest(() => { if (!dead) swap(gw, () => guest.onMsg(m)) }), 0)
      },
    }
    vm.subscribeHostEvents(transport)
    return {
      vm, el, transport, ops, guest, sentToGuest, sentToHost, toasts,
      get focusCalls() { return focusCalls },
      setActive(v) {
        if (v && stallMs) {
          stallEndsAt = performance.now() + stallMs
          if (Number.isFinite(stallMs)) stallTimer = setTimeout(endStall, stallMs)
        }
        vm.active = v
        vm.onActiveStateChanged(v)
      },
      endStall,
      fromGuest: toHost,
      // A real key goes to whichever page owns the keyboard: the focused editor frame, else the host page.
      userKey(key) {
        if (doc.activeElement !== el || el.inert) this.hostKey(key)
        else if (guestBusy()) stalledKeys.push([key, performance.now()])
        else guestKey(key)
      },
      // The browser gives the clicked frame the keyboard at once; the click itself waits like a key while the guest is stalled.
      userClick() {
        el.focus()
        if (guestBusy()) stalledKeys.push([CLICK, performance.now()])
        else guestClick()
      },
      written: () => ops.filter(([a]) => a === 'guest-commit' || a === 'insert_at_cursor').map(([a, p]) => (a === 'guest-commit' ? p : p.text)).join(''),
      hostKey(key, target = doc.body) {
        const ev = new hw.KeyboardEvent('keydown', { key, bubbles: true, cancelable: true })
        Object.defineProperty(ev, 'timeStamp', { value: performance.now(), configurable: true })
        Object.defineProperty(ev, 'target', { value: target, configurable: true })
        vm.handleHostPageKeyDown(ev)
        return ev
      },
      destroy() {
        dead = true
        clearTimeout(stallTimer)
        clearTimeout(vm._handoffWaitTimer)
        clearTimeout(vm._typingProbeTimer)
        vm._backendHealthDisposed = true
        guest.overlay.destroy()
        clearTimeout(vm._activeAckTimer)
        clearTimeout(vm._focusRetryTimer)
        el.remove()
      },
    }
  }

  return {
    hw, doc, gw, swap, makePairedEditor,
    close() { hostDom.window.close(); guestDom.window.close() },
  }
}

test('host and guest wired together settle after one handoff with bounded messages and keep toolbar button focus', async () => {
  const h = createPairedHostGuestHarness()
  try {
    const e1 = h.makePairedEditor({ active: false })
    try {
      e1.setActive(true)
      await new Promise(r => setTimeout(r, 400))
      const setActiveAt400 = e1.sentToGuest.filter(m => m.type === 'set-active').length
      const focusAt400 = e1.sentToGuest.filter(m => m.type === 'focus-editor').length
      assert.ok(setActiveAt400 >= 1 && setActiveAt400 <= 2, `set-active count must be small & bounded, got ${setActiveAt400}`)
      assert.ok(focusAt400 >= 1 && focusAt400 <= 2, `focus-editor count must be small & bounded, got ${focusAt400}`)

      await new Promise(r => setTimeout(r, 650))
      const setActiveAt1050 = e1.sentToGuest.filter(m => m.type === 'set-active').length
      const focusAt1050 = e1.sentToGuest.filter(m => m.type === 'focus-editor').length
      assert.equal(setActiveAt1050, setActiveAt400, `set-active must not keep firing after handoff settled (${setActiveAt400} -> ${setActiveAt1050})`)
      assert.equal(focusAt1050, focusAt400, `focus-editor must not keep firing after handoff settled (${focusAt400} -> ${focusAt1050})`)

      // Moving focus to a toolbar button must stick (never stolen back to editor) and allow Enter/Space
      const btn = h.doc.getElementById('toolbar-btn')
      Object.defineProperty(h.doc, 'activeElement', { value: btn, configurable: true })
      await new Promise(r => setTimeout(r, 100))
      assert.equal(h.doc.activeElement, btn, 'toolbar button focus must not be stolen back by editor')
      const enterOnBtn = e1.hostKey('Enter', btn)
      assert.equal(enterOnBtn.defaultPrevented, false, 'Enter on toolbar button must not be intercepted')
    } finally {
      e1.destroy()
    }

    // First set-active dropped: fallback retries once (bounded) and recovers guest activation
    const eRetry = h.makePairedEditor({ active: false, dropFirstSetActiveOnly: true })
    try {
      eRetry.setActive(true)
      await new Promise(r => setTimeout(r, 300))
      assert.equal(eRetry.guest.isActive(), true, 'bounded fallback retry must activate guest when first set-active is dropped')
      const retrySetActives = eRetry.sentToGuest.filter(m => m.type === 'set-active').length
      assert.ok(retrySetActives >= 2 && retrySetActives <= 3, `dropped set-active retry count must be bounded, got ${retrySetActives}`)
      await new Promise(r => setTimeout(r, 250))
      assert.equal(eRetry.sentToGuest.filter(m => m.type === 'set-active').length, retrySetActives, 'retry must settle with no further set-active')
    } finally {
      eRetry.destroy()
    }
  } finally {
    h.close()
  }
})

for (const stallMs of [1000, 2000]) {
  test(`keys typed while the target editor is stalled for ${stallMs}ms all reach that file in order`, async () => {
    const h = createPairedHostGuestHarness()
    try {
      const e = h.makePairedEditor({ active: false, stallMs })
      try {
        e.setActive(true)
        await new Promise(r => setTimeout(r, 400))
        for (const ch of 'abcdefghijklmnopqrst') { // runs on past the end of the 1 s stall
          e.userKey(ch)
          await new Promise(r => setTimeout(r, 45))
        }
        await new Promise(r => setTimeout(r, Math.max(0, stallMs - 1300) + 400))
        assert.equal(e.written(), 'abcdefghijklmnopqrst', `stall ${stallMs}ms: every key must reach the target file in order, notice=${e.vm.inputError}`)
        assert.equal(e.vm.inputError, '')
        assert.equal(h.doc.activeElement, e.el, 'the editor owns the keyboard again after the stall')
        e.userKey('Z')
        assert.equal(e.written(), 'abcdefghijklmnopqrstZ', 'typing works natively after recovery')
      } finally {
        e.destroy()
      }
    } finally {
      h.close()
    }
  })
}

test('repeated active-acks after a stall hand the keyboard over once, never while buffered keys are still being replayed', async () => {
  const h = createPairedHostGuestHarness()
  try {
    const e = h.makePairedEditor({ active: false, stallMs: 700, execDelay: 80 })
    try {
      const focusedWhileReplaying = []
      const focus = e.el.focus
      e.el.focus = () => { focusedWhileReplaying.push(e.vm._inputHandoff.isReplaying()); focus() }
      e.setActive(true)
      await new Promise(r => setTimeout(r, 200))
      for (const ch of 'abc') e.userKey(ch)
      await new Promise(r => setTimeout(r, 900))
      assert.ok(e.sentToHost.filter(m => m.type === 'active-ack').length >= 2, 'the case needs more than one ack')
      assert.deepEqual(focusedWhileReplaying, [false])
      e.userKey('d')
      assert.equal(e.written(), 'abcd')
    } finally {
      e.destroy()
    }
  } finally {
    h.close()
  }
})

test('a click in the file list asks for the keyboard while the editor has not answered: no key typed meanwhile is dropped', async () => {
  const h = createPairedHostGuestHarness()
  try {
    const e = h.makePairedEditor({ active: false, stallMs: 900, execDelay: 300 })
    try {
      e.setActive(true)
      e.vm.focusEditorIfSafe() // giveKeyboardToShownEditor
      for (const ch of 'abcdefghijklmnopqrst') { // goes on through the stall and the replay
        e.userKey(ch)
        if (ch === 'r') e.vm.focusEditorIfSafe()
        await new Promise(r => setTimeout(r, 60))
      }
      await new Promise(r => setTimeout(r, 1200))
      assert.equal(e.vm.inputError, '')
      assert.equal(e.written(), 'abcdefghijklmnopqrst')
      assert.equal(h.doc.activeElement, e.el)
    } finally {
      e.destroy()
    }
  } finally {
    h.close()
  }
})

test('a target editor that never answers: typed keys are reported on screen, never replayed late, and typing works once it recovers', async () => {
  const h = createPairedHostGuestHarness()
  try {
    const e = h.makePairedEditor({ active: false, stallMs: Infinity })
    try {
      e.setActive(true)
      await new Promise(r => setTimeout(r, 400))
      for (const ch of 'lost') e.userKey(ch)
      await new Promise(r => setTimeout(r, 5400))
      assert.match(e.vm.inputError, /switchDroppedFailed.*"lost"/, 'keys that could not be written must be named on screen')
      e.userKey('Backspace')
      e.userKey('!')
      assert.match(e.vm.inputError, /switchDroppedFailed.*"lost!"/, 'later keys join the notice at once')
      assert.equal(e.toasts.length, 1, 'one toast for the whole stall')
      assert.equal(e.vm._inputHandoff.pendingCount(), 0)
      assert.ok(e.sentToGuest.filter(m => m.type === 'set-active').length <= 8, 'asking the guest again must stay slow and bounded')
      assert.equal(e.el.inert, false, 'the editor must stay clickable')

      e.endStall()
      await new Promise(r => setTimeout(r, 100))
      assert.deepEqual(e.ops, [], 'reported keys (Backspace included) must not touch the file later')
      e.userKey('o')
      e.userKey('k')
      assert.equal(e.written(), 'ok')
    } finally {
      e.destroy()
    }

    // Switching away while it is still stalled: named as not written, nothing lands anywhere
    const s = h.makePairedEditor({ active: false, stallMs: Infinity })
    try {
      s.setActive(true)
      await new Promise(r => setTimeout(r, 400))
      for (const ch of 'gone') s.userKey(ch)
      s.setActive(false)
      assert.match(s.vm.inputError, /switchDroppedSwitched.*"gone"/)
      s.endStall()
      await new Promise(r => setTimeout(r, 100))
      assert.deepEqual(s.ops, [])
    } finally {
      s.destroy()
    }
  } finally {
    h.close()
  }
})

test('clicking the body of a stalled editor: earlier keys are reported instead of landing at the new caret, later keys go in', async () => {
  const h = createPairedHostGuestHarness()
  try {
    const e = h.makePairedEditor({ active: false, dropSetActive: true })
    try {
      e.setActive(true)
      await new Promise(r => setTimeout(r, 200))
      for (const ch of 'abc') e.userKey(ch)
      assert.equal(e.vm._inputHandoff.pendingCount(), 3, 'the host page keeps the keys while the guest has not answered')
      h.swap(h.gw, () => {
        const canvas = h.gw.document.getElementById('qtcanvas')
        canvas.dispatchEvent(new h.gw.MouseEvent('mousedown', { button: 0, bubbles: true }))
        canvas.dispatchEvent(new h.gw.MouseEvent('mouseup', { button: 0, bubbles: true }))
      })
      e.sentToHost.length = 0
      e.fromGuest({ __lo: 'lo-relay', type: 'active-recovered', epoch: 0 })
      e.el.focus()
      await new Promise(r => setTimeout(r, 20))
      assert.match(e.vm.inputError, /switchDroppedFailed.*"abc"/)
      e.userKey('d')
      assert.equal(e.written(), 'd')
    } finally {
      e.destroy()
    }
  } finally {
    h.close()
  }
})

test('an editor recovered by a click is not reported as unresponsive 5 s later, and keys after focusEditor() still go in', async () => {
  const h = createPairedHostGuestHarness()
  try {
    const e = h.makePairedEditor({ active: false, dropSetActive: true })
    try {
      e.setActive(true)
      await new Promise(r => setTimeout(r, 200))
      e.userKey('a')
      h.swap(h.gw, () => {
        const canvas = h.gw.document.getElementById('qtcanvas')
        canvas.dispatchEvent(new h.gw.MouseEvent('mousedown', { button: 0, bubbles: true }))
        canvas.dispatchEvent(new h.gw.MouseEvent('mouseup', { button: 0, bubbles: true }))
      })
      e.fromGuest({ __lo: 'lo-relay', type: 'active-recovered', epoch: 0 })
      e.el.focus()
      await new Promise(r => setTimeout(r, 20))
      assert.match(e.vm.inputError, /switchDroppedFailed.*"a"/)
      const asked = e.sentToGuest.filter(m => m.type === 'set-active').length
      await new Promise(r => setTimeout(r, 5200))
      assert.equal(!!e.vm._guestUnresponsive, false, 'a recovered editor must not be marked unresponsive')
      assert.equal(e.sentToGuest.filter(m => m.type === 'set-active').length, asked, 'a recovered editor is not asked again')
      e.el.blur()
      e.vm.focusEditor() // e.g. after a side panel "Insert"
      assert.equal(h.doc.activeElement, e.el)
      for (const ch of 'xyz') e.userKey(ch)
      await new Promise(r => setTimeout(r, 50))
      assert.equal(e.written(), 'xyz')
      assert.equal(e.toasts.length, 0)
    } finally {
      e.destroy()
    }
  } finally {
    h.close()
  }
})

test('reloadFromBackend while keys wait or replay: they are reported at once, never written into the reloaded document', async () => {
  const h = createPairedHostGuestHarness()
  const reloadable = (e) => {
    Object.assign(e.vm, { appendLog() {}, invalidateBackendSaveHint() {}, initWritingAssistance() {}, scheduleAnchorCheck() {}, loadProvenance() {} })
    e.vm.loadDocument = async () => { await new Promise(r => setTimeout(r, 250)); e.ops.push(['RELOADED', {}]); return true }
  }
  try {
    // still waiting for active-ack; the ack of the old document arrives in the middle of the reload
    const e = h.makePairedEditor({ active: false, stallMs: 300 })
    try {
      reloadable(e)
      e.setActive(true)
      await new Promise(r => setTimeout(r, 150))
      const oldEpoch = e.vm._activeEpoch
      for (const ch of 'old') e.userKey(ch)
      e.userKey('Backspace')
      const reload = e.vm.reloadFromBackend()
      assert.match(e.vm.inputError, /switchDroppedFailed.*"old"/, 'reported as soon as the reload starts')
      assert.equal(e.toasts.length, 1)
      assert.equal(await reload, true)
      e.fromGuest({ __lo: 'lo-relay', type: 'active-ack', active: true, epoch: oldEpoch, focused: false })
      await new Promise(r => setTimeout(r, 300))
      assert.deepEqual(e.ops, [['RELOADED', {}]])
      assert.equal(h.doc.activeElement, e.el, 'the editor owns the keyboard after the reload')
      for (const ch of 'new') e.userKey(ch)
      assert.equal(e.written(), 'new')
    } finally {
      e.destroy()
    }

    // replay already running: the batch in flight went into the old document, the rest is reported
    const p = h.makePairedEditor({ active: false, stallMs: 200, execDelay: 120 })
    try {
      reloadable(p)
      p.setActive(true)
      await new Promise(r => setTimeout(r, 100))
      for (const k of ['a', 'Enter', 'b']) p.userKey(k)
      while (!p.vm._inputHandoff.isReplaying()) await new Promise(r => setTimeout(r, 5))
      await p.vm.reloadFromBackend()
      await new Promise(r => setTimeout(r, 300))
      assert.match(p.vm.inputError, /switchDroppedFailed.*"b"/)
      assert.deepEqual(p.ops.slice(p.ops.findIndex(([a]) => a === 'RELOADED')), [['RELOADED', {}]], 'nothing old lands after the reload')
      p.userKey('c')
      assert.equal(p.written(), 'ac')
    } finally {
      p.destroy()
    }
  } finally {
    h.close()
  }
})

test('an engine remount reports keys buffered before it; keys typed during the reload still land after it', async () => {
  const h = createPairedHostGuestHarness()
  try {
    const e = h.makePairedEditor({ active: false, stallMs: Infinity })
    try {
      e.setActive(true)
      await new Promise(r => setTimeout(r, 150))
      const oldEpoch = e.vm._activeEpoch
      for (const ch of 'old') e.userKey(ch)
      // remountEditor up to the point where the old engine is gone; the guest of this harness plays the new one
      const { executor, webviewEl } = e.vm
      Object.assign(e.vm, { appendLog() {}, startBootTrickle() {}, mountEditor: async () => {} })
      e.vm.webviewEl = null
      const remount = e.vm.remountEditor()
      assert.match(e.vm.inputError, /switchDroppedFailed.*"old"/)
      assert.equal(e.toasts.length, 1)
      e.vm.loadingOverlayVisible = true
      e.vm._watch.loadingOverlayVisible.call(e.vm, true, false)
      await remount
      e.vm.statusKey = 'booting' // no desktop host here, so mounting itself fails
      e.userKey('n')
      Object.assign(e.vm, { executor, webviewEl, statusKey: 'ready', finishDocLoad: async () => {} })
      e.vm.subscribeHostEvents(e.transport)
      e.endStall()
      await e.vm.onEndpointReady()
      e.fromGuest({ __lo: 'lo-relay', type: 'active-ack', active: true, epoch: oldEpoch, focused: false })
      await new Promise(r => setTimeout(r, 30))
      assert.deepEqual(e.ops, [])
      e.vm.ready = true
      e.vm.loadingOverlayVisible = false
      e.vm._watch.loadingOverlayVisible.call(e.vm, false, true)
      await new Promise(r => setTimeout(r, 150))
      assert.equal(e.written(), 'n')
      e.userKey('z')
      assert.equal(e.written(), 'nz')
    } finally {
      e.destroy()
    }
  } finally {
    h.close()
  }
})

// The engine can also be lost before the document was ever shown: the open-time check breaks it and the file is opened
// again without the check, or its page goes away while loading. That is still an ordinary open, so everything typed
// meanwhile is written in order. Once the document was on screen, a lost engine is a crash and nothing is replayed.
for (const [how, opened] of [['check', false], ['page gone', false], ['page gone', true]]) {
  test(`engine lost ${opened ? 'after' : 'before'} the document was shown (${how}): keys typed meanwhile are ${opened ? 'named, not written' : 'written in order'}`, async () => {
    const h = createPairedHostGuestHarness()
    try {
      const e = h.makePairedEditor({ active: false })
      try {
        const { vm } = e
        let loads = 0
        const nothing = async () => {}
        Object.assign(vm, { appendLog() {}, startBootTrickle() {}, mountEditor: nothing, prepareInitialChrome: nothing, fitInitialPaneWidth: nothing,
          initEvidence() {}, initWritingAssistance() {}, countOfficeBaseline() {}, logLoadFailure() {}, currentRevisionView: () => null,
          engineNotice: '', engineDroppedText: '', clickToType: false, engineLoss: null, dirty: false,
          loadDocument: async () => {
            loads++
            if (how === 'check' && loads === 1) throw Object.assign(new Error('unreachable'), { reopenUnchecked: true })
          } })
        const cover = (visible) => {
          vm.loadingOverlayVisible = visible
          vm._watch.loadingOverlayVisible.call(vm, visible, !visible)
        }
        if (!opened) Object.assign(vm, { ready: false, _documentOpened: false, loadingOverlayVisible: true, statusKey: 'loadingDoc' })
        e.setActive(true)
        await new Promise(r => setTimeout(r, 60))
        if (!opened) for (const ch of 'ab') e.userKey(ch)

        const { executor, webviewEl } = vm
        const mounts = webviewEl.parentNode
        const lost = how === 'check' ? vm.finishDocLoad() : vm.onGuestProcessGone('crashed')
        e.el.blur() // the frame is gone, so the page has the keyboard
        if (opened) cover(true)
        await lost
        assert.equal(vm.ready, false)
        assert.equal(vm.executor, null, 'the engine was replaced')
        vm.statusKey = 'booting' // no desktop host here, so mounting itself fails
        for (const ch of 'cd') e.userKey(ch)
        // an answer from the page that is gone must not start the replay
        e.fromGuest({ __lo: 'lo-relay', type: 'active-ack', active: true, epoch: vm._activeEpoch, focused: false })
        await new Promise(r => setTimeout(r, 30))
        assert.deepEqual(e.ops, [])

        mounts.appendChild(webviewEl)
        Object.assign(vm, { executor, webviewEl, statusKey: 'loadingDoc' })
        vm.subscribeHostEvents(e.transport)
        await vm.onEndpointReady()
        assert.equal(vm.ready, true)
        cover(false)
        await new Promise(r => setTimeout(r, 200))
        assert.equal(e.written(), opened ? '' : 'abcd')
        assert.equal(vm.engineDroppedText, opened ? 'cd' : '')
        assert.equal(vm.inputError, '')
        assert.deepEqual(e.toasts, [])
        const put = e.ops.find(([a]) => a === 'restore_view_position')
        assert.equal(put ? put[1].hold : 'not asked', how === 'check' ? 'not asked' : opened, 'typing is held for a click only after a crash')
        if (!opened) assert.doesNotMatch(vm.engineNotice, /engineWordsUnsure|engineUnsavedLost/)
      } finally {
        e.destroy()
      }
    } finally {
      h.close()
    }
  })
}

test('the editor frame is inert while buffered keys are replayed, and closing a waiting file shows a notice', async () => {
  const h = createPairedHostGuestHarness()
  try {
    const e = h.makePairedEditor({ active: false, stallMs: 200, execDelay: 60 })
    try {
      e.setActive(true)
      await new Promise(r => setTimeout(r, 100))
      for (const ch of 'ab') e.userKey(ch)
      while (!e.vm._inputHandoff.isReplaying()) await new Promise(r => setTimeout(r, 5))
      await Promise.resolve()
      assert.equal(e.el.inert, true)
      await new Promise(r => setTimeout(r, 150))
      assert.equal(e.el.inert, false)
      assert.equal(e.written(), 'ab')
    } finally {
      e.destroy()
    }
    const c = h.makePairedEditor({ active: false, stallMs: Infinity })
    try {
      c.setActive(true)
      await new Promise(r => setTimeout(r, 100))
      for (const ch of 'bye') c.userKey(ch)
      c.vm._inputHandoff.deactivate('unmount') // what beforeUnmount does
      assert.equal(c.toasts.length, 1)
      assert.match(c.toasts[0], /switchDroppedSwitched.*"bye"/)
    } finally {
      c.destroy()
    }
  } finally {
    h.close()
  }
})

test('stalled editor, click into its body, then type: the click is handled late, every key typed after it still goes in', async () => {
  const h = createPairedHostGuestHarness()
  try {
    const e = h.makePairedEditor({ active: false, stallMs: 1000 })
    try {
      e.setActive(true)
      await new Promise(r => setTimeout(r, 250))
      e.userClick()
      await new Promise(r => setTimeout(r, 40))
      for (const ch of 'QFJJDGDLLZ') {
        e.userKey(ch)
        await new Promise(r => setTimeout(r, 45))
      }
      await new Promise(r => setTimeout(r, 700))
      assert.equal(e.written(), 'QFJJDGDLLZ', `notice=${e.vm.inputError}`)
      assert.equal(e.vm.inputError, '')
      assert.deepEqual(e.toasts, [])
      e.userKey('k')
      assert.equal(e.written(), 'QFJJDGDLLZk')
    } finally {
      e.destroy()
    }

    // Keys typed before the click were aimed at the old caret: still only reported, and named
    const b = h.makePairedEditor({ active: false, stallMs: 900 })
    try {
      b.setActive(true)
      await new Promise(r => setTimeout(r, 200))
      for (const ch of 'abc') b.userKey(ch)
      await new Promise(r => setTimeout(r, 40))
      b.userClick()
      await new Promise(r => setTimeout(r, 40))
      for (const ch of 'def') b.userKey(ch)
      await new Promise(r => setTimeout(r, 1000))
      assert.equal(b.written(), 'def')
      assert.match(b.vm.inputError, /"abc"/, 'the earlier keys are named, and typing on does not hide the notice at once')
    } finally {
      b.destroy()
    }
  } finally {
    h.close()
  }
})

test('the guest page recovers from a queued click with the time of the click, not the time it was handled', () => {
  const src = EDITOR_MAIN.slice(EDITOR_MAIN.indexOf("let editorActive = q.get('active')"), EDITOR_MAIN.indexOf('// The app locale'))
  const listeners = {}, calls = [], sent = []
  const win = { addEventListener: (t, f) => { (listeners[t] = listeners[t] || []).push(f) } }
  const doc = { addEventListener() {}, hasFocus: () => true, body: {}, documentElement: {}, activeElement: null }
  const state = new Function('window', 'document', 'q', 'hostTransport', 'activeOverlay', src + '\nreturn () => ({ editorActive, editorActivatedAtWallMs })')(
    win, doc, new URLSearchParams('active=0'), { send: m => sent.push(m) }, { setActive: (on, o) => calls.push([on, o]) })
  const at = performance.now() - 400
  listeners.pointerdown[0]({ isTrusted: true, timeStamp: at })
  assert.equal(calls.length, 1)
  assert.ok(Math.abs(calls[0][1].activatedAtWallMs - (performance.timeOrigin + at)) < 1, 'activation time must be the click time')
  assert.ok(Math.abs(state().editorActivatedAtWallMs - (performance.timeOrigin + at)) < 1)
  assert.equal(sent[0].type, 'active-recovered')
})

test('keys reaching a page already switched away are named to the host, never dropped in silence', () => {
  const src = EDITOR_MAIN.slice(EDITOR_MAIN.indexOf("let editorActive = q.get('active')"), EDITOR_MAIN.indexOf('// The app locale'))
  const listeners = {}, sent = []
  const win = { addEventListener: (t, f) => { (listeners[t] = listeners[t] || []).push(f) } }
  const doc = { addEventListener() {}, hasFocus: () => true, body: {}, documentElement: {}, activeElement: null }
  new Function('window', 'document', 'q', 'hostTransport', 'activeOverlay', src)(win, doc, new URLSearchParams('active=0'), { send: m => sent.push(m) }, null)
  const key = (k, init = {}) => { const e = { type: 'keydown', key: k, timeStamp: performance.now(), prevented: false, preventDefault() { this.prevented = true }, stopPropagation() {}, ...init }; listeners.keydown[0](e); return e }
  assert.equal(key('m').prevented, true)
  key('c', { metaKey: true }); key('Shift'); key('Enter')
  assert.deepEqual(sent.map(m => [m.type, m.text, m.late]), [['stale-input', 'm', true]])
})

test('lost-text notices name the characters, add up while typing goes on, and are not wiped by the next successful key', async () => {
  const h = createPairedHostGuestHarness()
  try {
    const e = h.makePairedEditor({ active: false, docKind: 'calc' })
    e.vm.onDocModified = e.vm.announceDocActivity = () => {} // saving is not part of this case
    try {
      e.setActive(true)
      await new Promise(r => setTimeout(r, 200))
      for (const text of ['a', 'b']) e.fromGuest({ __lo: 'lo-relay', type: 'stale-input', text })
      await new Promise(r => setTimeout(r, 10))
      assert.match(e.vm.inputError, /switchDroppedStaleText.*"ab"/)
      e.fromGuest({ __lo: 'lo-relay', type: 'input-committed' })
      e.fromGuest({ __lo: 'lo-relay', type: 'modified' })
      await new Promise(r => setTimeout(r, 10))
      assert.match(e.vm.inputError, /"ab"/, 'the user needs time to read which characters are missing')

      e.vm.inputError = ''
      e.toasts.length = 0
      for (const text of ['x', 'y', 'z']) e.fromGuest({ __lo: 'lo-relay', type: 'input-error', message: 'm', code: 'INPUT_NOT_TAKEN', refused: true, text })
      await new Promise(r => setTimeout(r, 10))
      assert.match(e.vm.inputError, /inputNotTaken.*"xyz"/)
      assert.equal(e.vm.inputErrorTitle, 'editor.notApplied.title')
      assert.equal(e.toasts.length, 1, 'one toast for a run of keys')

      e.vm.inputError = ''
      e.fromGuest({ __lo: 'lo-relay', type: 'input-error', message: 'm', code: 'INPUT_NOT_TAKEN', refused: true, text: ' ' })
      await new Promise(r => setTimeout(r, 10))
      assert.match(e.vm.inputError, /inputNotTaken.*"␣"/, 'a lone space is named too')

      // any other notice still goes away once an edit lands
      e.vm.inputError = 'other'
      e.fromGuest({ __lo: 'lo-relay', type: 'modified' })
      await new Promise(r => setTimeout(r, 10))
      assert.equal(e.vm.inputError, '')
    } finally {
      e.destroy()
    }
  } finally {
    h.close()
  }
})

test('a refused commit reports the text that was not written', async () => {
  const errors = []
  const env = mountOverlayInDom({ commit: () => ({ success: false, code: 'INPUT_NOT_TAKEN', error: 'no' }), onError: (...a) => errors.push(a) })
  try {
    dispatchInput(env.window, env.overlay.element, 'q')
    await new Promise(r => setTimeout(r, 5))
    assert.deepEqual(errors, [['no', 'INPUT_NOT_TAKEN', true, 'q']])
  } finally {
    env.cleanup()
  }
})

test('keys lost in a file the user already left: its banner is hidden, so the toast itself names every character', async () => {
  const h = createPairedHostGuestHarness()
  try {
    const e = h.makePairedEditor({ active: true })
    try {
      e.setActive(false)
      e.toasts.length = 0
      for (const text of ['m', 'n', 'o']) e.fromGuest({ __lo: 'lo-relay', type: 'stale-input', text, late: true })
      await new Promise(r => setTimeout(r, 10))
      assert.match(JSON.stringify(e.toasts.at(-1)), /inputNotTaken.*mno/)
    } finally {
      e.destroy()
    }
  } finally {
    h.close()
  }
})
test('after a toolbar button the keyboard goes back to the document, but never out of a text field', async () => {
  const h = createPairedHostGuestHarness()
  try {
    const e = h.makePairedEditor({ active: true })
    const focus = el => Object.defineProperty(h.doc, 'activeElement', { value: el, configurable: true })
    h.doc.getElementById('toolbar-btn').blur = () => focus(h.doc.body)
    try {
      e.setActive(true)
      await new Promise(r => setTimeout(r, 200))
      for (const el of [h.doc.body, h.doc.getElementById('toolbar-btn')]) {
        focus(el)
        e.vm.returnFocusFromToolbar()
        assert.equal(h.doc.activeElement, e.el)
      }
      for (const id of ['chat', 'find-input']) {
        focus(h.doc.getElementById(id))
        e.vm.returnFocusFromToolbar()
        assert.equal(h.doc.activeElement.id, id)
      }
    } finally {
      e.destroy()
    }
  } finally {
    h.close()
  }
})


// The host page is busy after the click: the keys are handled before the task that gives the keyboard back.
for (const docKind of ['writer', 'calc', 'impress']) {
  test(`${docKind}: keys typed right after a toolbar button, before the keyboard is back, are written or named`, async () => {
    const h = createPairedHostGuestHarness()
    try {
      const e = h.makePairedEditor({ active: true, docKind })
      const focus = el => Object.defineProperty(h.doc, 'activeElement', { value: el, configurable: true })
      const btn = h.doc.getElementById('toolbar-btn')
      btn.blur = () => focus(h.doc.body)
      let returning = false
      e.vm.$refs.toolbar.isReturningFocus = () => returning
      try {
        e.setActive(true)
        await new Promise(r => setTimeout(r, 200))
        for (const el of [btn, h.doc.body]) {
          e.ops.length = 0
          e.vm.inputError = ''
          focus(el)
          returning = true // clicked
          const first = e.hostKey('a', el)
          e.hostKey('b', h.doc.activeElement)
          returning = false
          e.vm.returnFocusFromToolbar()
          assert.equal(first.defaultPrevented, true)
          await new Promise(r => setTimeout(r, 120))
          assert.equal(h.doc.activeElement, e.el, 'the document has the keyboard again')
          e.userKey('c')
          await new Promise(r => setTimeout(r, 20))
          if (docKind === 'writer') {
            assert.equal(e.written(), 'abc')
            assert.equal(e.vm.inputError, '')
          } else {
            assert.equal(e.written(), 'c')
            assert.match(e.vm.inputError, /inputNotTaken.*"ab"/, 'named, and not as a file switch')
          }
          assert.equal(e.vm._inputHandoff.getState().armed, false, 'nothing is held back once the document has the keyboard')
        }
      } finally {
        e.destroy()
      }
    } finally {
      h.close()
    }
  })
}

test('keys typed right after a button of the notices, before the keyboard is back, go in and close the list', async () => {
  const h = createPairedHostGuestHarness()
  try {
    const e = h.makePairedEditor({ active: true }), seen = []
    let returning = false
    e.vm.$refs.noticeRow = { isReturningFocus: () => returning, documentInput: msg => seen.push(msg) }
    try {
      e.setActive(true)
      await new Promise(r => setTimeout(r, 200))
      e.ops.length = seen.length = 0
      Object.defineProperty(h.doc, 'activeElement', { value: h.doc.body, configurable: true })
      returning = true // clicked, and the row let go of its button
      assert.equal(e.hostKey('a', h.doc.body).defaultPrevented, true)
      returning = false
      e.vm.returnFocusFromToolbar()
      await new Promise(r => setTimeout(r, 120))
      assert.equal(h.doc.activeElement, e.el)
      assert.equal(e.written(), 'a')
      assert.deepEqual(seen.filter(m => m.type === 'user-input' && m.edit).length, 1)
    } finally {
      e.destroy()
    }
  } finally {
    h.close()
  }
})

// Keys that were already waiting in the busy page still arrive there after the editor confirmed it has the keyboard.
for (const docKind of ['writer', 'calc', 'impress']) {
  test(`${docKind}: keys still queued in the page when the editor takes the keyboard back are not lost either`, async () => {
    const h = createPairedHostGuestHarness()
    try {
      const e = h.makePairedEditor({ active: true, docKind })
      let returning = false
      e.vm.$refs.toolbar.isReturningFocus = () => returning
      try {
        e.setActive(true)
        await new Promise(r => setTimeout(r, 200))
        e.ops.length = 0
        e.vm.inputError = ''
        Object.defineProperty(h.doc, 'activeElement', { value: h.doc.body, configurable: true })
        returning = true
        e.hostKey('a', h.doc.body)
        returning = false
        for (const k of 'bcd') {
          await new Promise(r => setTimeout(r, 120))
          assert.equal(h.doc.activeElement, e.el)
          assert.equal(e.vm._inputHandoff.getState().armed, false, 'the editor confirmed')
          assert.equal(e.hostKey(k, h.doc.body).defaultPrevented, true, k) // Chromium: still aimed at the page
        }
        await new Promise(r => setTimeout(r, 120))
        if (docKind === 'writer') assert.equal(e.written(), 'abcd')
        else assert.match(e.vm.inputError, /"abcd"/)
        assert.equal(e.vm._inputHandoff.getState().armed, false)
      } finally {
        e.destroy()
      }
    } finally {
      h.close()
    }
  })
}

test('keys after a toolbar button are not taken from a text field, a button elsewhere, a menu or a read-only file', async () => {
  const h = createPairedHostGuestHarness()
  try {
    const e = h.makePairedEditor({ active: true })
    const focus = el => Object.defineProperty(h.doc, 'activeElement', { value: el, configurable: true })
    let returning = true
    e.vm.$refs.toolbar.isReturningFocus = () => returning
    try {
      e.setActive(true)
      await new Promise(r => setTimeout(r, 200))
      for (const id of ['chat', 'find-input', 'chat-send', 'tree']) {
        const el = h.doc.getElementById(id)
        focus(el)
        assert.equal(e.hostKey('a', el).defaultPrevented, false, id)
      }
      focus(h.doc.body)
      assert.equal(e.hostKey('s', h.doc.body).defaultPrevented, true, 'control: this one is taken')
      await new Promise(r => setTimeout(r, 100))
      e.ops.length = 0
      e.vm.formatReadOnly = true
      focus(h.doc.body)
      assert.equal(e.hostKey('a').defaultPrevented, false)
      e.vm.formatReadOnly = false
      returning = false // a menu is open, or no button was clicked
      assert.equal(e.hostKey('a').defaultPrevented, false)
      assert.equal(e.written(), '')
    } finally {
      e.destroy()
    }
  } finally {
    h.close()
  }
})

test('a button outside the toolbar clicked right after a toolbar button keeps the keyboard', async () => {
  const h = createPairedHostGuestHarness()
  try {
    const e = h.makePairedEditor({ active: true })
    const focus = el => Object.defineProperty(h.doc, 'activeElement', { value: el, configurable: true })
    const send = h.doc.getElementById('chat-send')
    send.blur = () => focus(h.doc.body)
    try {
      e.setActive(true)
      await new Promise(r => setTimeout(r, 200))
      focus(send)
      e.vm.returnFocusFromToolbar()
      assert.equal(h.doc.activeElement, send)
      assert.equal(e.vm._inputHandoff.getState().armed, false)
    } finally {
      e.destroy()
    }
  } finally {
    h.close()
  }
})

test('the activation time never goes back while the page stays active, in the page and in the overlay', () => {
  const a0 = EDITOR_MAIN.indexOf("let editorActive = q.get('active')"), s0 = EDITOR_MAIN.indexOf("if (msg.type === 'set-active')")
  const src = EDITOR_MAIN.slice(a0, EDITOR_MAIN.indexOf('// The app locale', a0))
    + PRESS_CANCELLATION
    + '\nreturn { at: () => editorActivatedAtWallMs, onMsg(msg) {' + EDITOR_MAIN.slice(s0, EDITOR_MAIN.indexOf("if (msg.type === 'paint-sync')", s0)) + '} }'
  const listeners = {}
  const win = { addEventListener: (t, f) => { (listeners[t] = listeners[t] || []).push(f) }, focus() {} }
  const doc = { addEventListener() {}, hasFocus: () => true, body: {}, documentElement: {}, activeElement: null }
  const page = new Function('window', 'document', 'q', 'hostTransport', 'activeOverlay', src)(win, doc, new URLSearchParams('active=0'), { send() {} }, null)
  const clicked = performance.now() - 100, clickedWall = performance.timeOrigin + clicked
  listeners.pointerdown[0]({ isTrusted: true, timeStamp: clicked })
  page.onMsg({ type: 'set-active', active: true, epoch: 1, focus: false, activatedAtWallMs: clickedWall - 500 }) // sent before the click, handled after it
  assert.ok(Math.abs(page.at() - clickedWall) < 1, 'keys typed before the click must stay out of the new caret position')
  page.onMsg({ type: 'set-active', active: true, epoch: 2, focus: false, activatedAtWallMs: clickedWall + 50 })
  assert.ok(Math.abs(page.at() - clickedWall - 50) < 1)
  page.onMsg({ type: 'set-active', active: false, epoch: 2 })
  page.onMsg({ type: 'set-active', active: true, epoch: 3, focus: false, activatedAtWallMs: clickedWall + 20 })
  assert.ok(Math.abs(page.at() - clickedWall - 20) < 1, 'a new activation starts from its own time')

  const env = mountOverlayInDom({ initialActive: false })
  try {
    env.overlay.setActive(true, { epoch: 1, activatedAtWallMs: clickedWall })
    env.overlay.setActive(true, { epoch: 1, activatedAtWallMs: clickedWall - 500 })
    dispatchKey(env.window, env.overlay.element, 'Enter', { timeStamp: clicked - 200 })
    assert.deepEqual(env.commands, [], 'a key from before the click is still stale')
    assert.equal(env.staleEvents.length, 1)
  } finally {
    env.cleanup()
  }
})

test('a toolbar command that lands does not wipe the notice naming lost characters', async () => {
  const handler = /<EditorToolbar[\s\S]*?@changed="([^"]+)"/.exec(EDITOR_VUE)[1]
  const close = /class="libre-not-applied-reason"[\s\S]*?@click="([^"]+)"/.exec(EDITOR_VUE)[1]
  const h = createPairedHostGuestHarness()
  try {
    const e = h.makePairedEditor({ active: true })
    e.vm.scheduleAutoSave = () => {}
    const run = (code) => new Function('vm', `with (vm) { return (${code.replace(/;/g, ',')}) }`)(e.vm)
    const changed = () => run(handler)
    try {
      e.vm.inputError = 'other'
      changed()
      assert.equal(e.vm.inputError, '', 'any other notice still goes away')
      e.vm.notifyDroppedHandoffInput({ reason: 'notTaken', text: 'xy' })
      changed()
      assert.match(e.vm.inputError, /"xy"/)
      const f = run(close)
      if (typeof f === 'function') f()
      changed()
      assert.equal(e.vm.inputError, '', 'closed by the user: it stays closed')
      e.vm.notifyDroppedHandoffInput({ reason: 'notTaken', text: 'xy' })
      e.vm._lostInput.at -= 11000
      changed()
      assert.equal(e.vm.inputError, '', 'an old one goes away')
    } finally {
      e.destroy()
    }
  } finally {
    h.close()
  }
})

test('a refused paste names the text, a long one shortened', async () => {
  for (const [text, want] of [['清单', '清单'], ['字'.repeat(60), '字'.repeat(40) + '…']]) {
    const errors = []
    const env = mountOverlayInDom({ sendCommand: () => ({ success: false, code: 'INPUT_NOT_TAKEN', error: 'no' }), onError: (...a) => errors.push(a) })
    try {
      Object.defineProperty(env.window.navigator, 'clipboard', { value: { readText: async () => text }, configurable: true })
      dispatchKey(env.window, env.overlay.element, 'v', { metaKey: true, ctrlKey: true })
      await new Promise(r => setTimeout(r, 10))
      assert.deepEqual(errors, [['no', 'INPUT_NOT_TAKEN', true, want]])
    } finally {
      env.cleanup()
    }
  }
})

test('comment balloon editor, AI rewrite input, and find box keep focus for 20 chars and resist set-active/focus-editor', async () => {
  const h = createPairedHostGuestHarness()
  try {
    const e1 = h.makePairedEditor({ active: false })
    try {
      e1.setActive(true)
      await new Promise(r => setTimeout(r, 150))

      const typeIntoGuestField = async (field, text) => {
        const opsBefore = e1.ops.length
        h.swap(h.gw, () => {
          h.gw.document.body.appendChild(field)
          field.focus()
        })
        assert.equal(h.gw.document.activeElement, field, `${field.className || field.tagName} must acquire focus`)
        await new Promise(r => setTimeout(r, 70))
        assert.equal(h.gw.document.activeElement, field, `${field.className || field.tagName} must retain focus after 70ms (not stolen by overlay)`)
        for (const ch of text) {
          h.swap(h.gw, () => {
            const kd = new h.gw.KeyboardEvent('keydown', { key: ch, bubbles: true, cancelable: true })
            Object.defineProperty(kd, 'timeStamp', { value: performance.now(), configurable: true })
            field.dispatchEvent(kd)
            assert.equal(kd.defaultPrevented, false, `guest field keydown '${ch}' must not be blocked`)
            assert.equal(h.gw.document.activeElement, field, `focus must remain in guest field while typing '${ch}'`)
            field.value += ch
            field.dispatchEvent(new h.gw.InputEvent('input', { data: ch, bubbles: true }))
          })
        }
        assert.equal(field.value, text)
        assert.equal(e1.ops.length, opsBefore, 'typing 20 chars in guest field must not touch document body')
        field.remove()
      }

      const commentBox = h.gw.document.createElement('textarea')
      commentBox.className = 'awd-rb-editor'
      await typeIntoGuestField(commentBox, 'comment-note-1234567')

      const rewriteInput = h.gw.document.createElement('input')
      rewriteInput.className = 'awd-sw-revise-input'
      await typeIntoGuestField(rewriteInput, 'rewrite-req-12345678')

      // Direct set-active & focus-editor (including retry) while a guest sub-control has focus MUST NOT steal focus
      const commentBox2 = h.gw.document.createElement('textarea')
      commentBox2.className = 'awd-rb-editor'
      h.swap(h.gw, () => {
        h.gw.document.body.appendChild(commentBox2)
        commentBox2.focus()
        e1.guest.onMsg({ __lo: 'lo-relay', type: 'set-active', active: true, epoch: e1.vm._activeEpoch, focus: true })
        assert.equal(h.gw.document.activeElement, commentBox2, 'set-active must not steal focus from guest comment textarea')
        e1.guest.onMsg({ __lo: 'lo-relay', type: 'focus-editor', epoch: e1.vm._activeEpoch })
        assert.equal(h.gw.document.activeElement, commentBox2, 'focus-editor must not steal focus from guest comment textarea')
      })
      await new Promise(r => setTimeout(r, 80))
      assert.equal(h.gw.document.activeElement, commentBox2, 'focus-editor retry must not steal focus from guest comment textarea')
      commentBox2.remove()

      // Host find box keeps focus and receives all 20 typed chars with 0 body edits
      const findInput = h.doc.getElementById('find-input')
      const opsBeforeFind = e1.ops.length
      Object.defineProperty(h.doc, 'activeElement', { value: findInput, configurable: true })
      await new Promise(r => setTimeout(r, 70))
      assert.equal(h.doc.activeElement, findInput, 'host find input must retain focus')
      const findText = 'find-query-123456789'
      for (const ch of findText) {
        const ev = e1.hostKey(ch, findInput)
        assert.equal(ev.defaultPrevented, false, `host find input key '${ch}' must not be intercepted`)
        findInput.value += ch
      }
      assert.equal(findInput.value, findText)
      assert.equal(e1.ops.length, opsBeforeFind, 'typing 20 chars in host find input must not touch document body')
    } finally {
      e1.destroy()
    }
  } finally {
    h.close()
  }
})

test('A-B-A switch mid-replay never leaves editor stuck inert and canvas click always recovers', async () => {
  const h = createPairedHostGuestHarness()
  try {
    for (const dropSetActive of [false, true]) {
      const e2 = h.makePairedEditor({ active: false, execDelay: 60, dropSetActive })
      try {
        e2.setActive(true)
        e2.hostKey('x')
        e2.hostKey('y')
        await new Promise(r => setTimeout(r, 15))
        e2.setActive(false)
        await new Promise(r => setTimeout(r, 5))
        e2.setActive(true)
        await new Promise(r => setTimeout(r, 250))
        assert.equal(e2.el.inert, false, `A-B-A (dropSetActive=${dropSetActive}) must never leave editor inert`)
        if (!dropSetActive) {
          assert.equal(e2.guest.isActive(), true, 'A-B-A normal must recover guest active state')
        } else {
          h.swap(h.gw, () => {
            const canvas = h.gw.document.getElementById('qtcanvas')
            canvas.dispatchEvent(new h.gw.MouseEvent('mousedown', { button: 0, bubbles: true }))
            canvas.dispatchEvent(new h.gw.MouseEvent('mouseup', { button: 0, bubbles: true }))
          })
          await new Promise(r => setTimeout(r, 20))
          assert.equal(e2.guest.isActive(), true, 'canvas click must always recover guest active state even when all set-active are dropped')
        }
      } finally {
        e2.destroy()
      }
    }
  } finally {
    h.close()
  }
})

test('failed initial focus retries with bounded count until both guest document.hasFocus() and host webview focus hold', async () => {
  // 1a) Host webview.focus() fails the first time (activeElement stays BODY), succeeds on retry
  {
    const h = createPairedHostGuestHarness()
    try {
      const e = h.makePairedEditor({ active: false })
      try {
        const realFocus = e.el.focus
        let attempts = 0
        e.el.focus = () => { if (++attempts === 1) return; realFocus() }
        Object.defineProperty(h.doc, 'activeElement', { value: h.doc.body, configurable: true })
        e.setActive(true)
        await new Promise(r => setTimeout(r, 350))
        assert.ok(attempts >= 2 && attempts <= 4, `host must retry after failed first webview.focus(), got attempts=${attempts}`)
        assert.equal(h.doc.activeElement, e.el, 'host activeElement must end up on editor frame after retry')
        assert.equal(e.vm._inputHandoff.getState().armed, false, 'handoff disarms only once both host and guest focus hold')
      } finally {
        e.destroy()
      }
    } finally {
      h.close()
    }
  }

  // 1b) Guest document.hasFocus() is false on first focus-editor even though host frame is focused; true on retry
  {
    const h = createPairedHostGuestHarness()
    try {
      const e = h.makePairedEditor({ active: false })
      try {
        let guestFocusReads = 0
        h.gw.document.hasFocus = () => (++guestFocusReads) >= 2
        e.setActive(true)
        await new Promise(r => setTimeout(r, 350))
        const focusAcks = e.sentToHost.filter(m => m.type === 'focus-ack')
        assert.ok(focusAcks.length >= 2, `must retry when first guest focus-ack had document.hasFocus()=false, got ${focusAcks.length} acks`)
        assert.equal(focusAcks[0].focused, false, 'first focus-ack must report focused=false when guest document.hasFocus() is false')
        assert.equal(focusAcks[focusAcks.length - 1].focused, true, 'retry focus-ack must report focused=true once guest hasFocus() is true')
        assert.equal(e.vm._inputHandoff.getState().armed, false)
      } finally {
        e.destroy()
      }
    } finally {
      h.close()
    }
  }
})

test('focus retries stop silently when user moves focus to external controls, guest comment box, or app window is backgrounded', async () => {
  // 2a) User moves focus to chat / find / toolbar / file-tree / dialog while initial focus failed -> stops retry, no alert
  for (const kind of ['chat', 'find-input', 'toolbar-btn', 'tree', 'dialog']) {
    const h = createPairedHostGuestHarness()
    try {
      let targetEl = h.doc.getElementById(kind)
      if (kind === 'dialog') {
        targetEl = h.doc.createElement('div')
        targetEl.setAttribute('role', 'dialog')
        const dlgBtn = h.doc.createElement('button')
        targetEl.appendChild(dlgBtn)
        h.doc.body.appendChild(targetEl)
        targetEl = dlgBtn
      }
      const e = h.makePairedEditor({ active: false })
      try {
        let attempts = 0
        e.el.focus = () => { attempts++ }
        Object.defineProperty(h.doc, 'activeElement', { value: h.doc.body, configurable: true })
        e.setActive(true)
        await new Promise(r => setTimeout(r, 20))
        Object.defineProperty(h.doc, 'activeElement', { value: targetEl, configurable: true })
        await new Promise(r => setTimeout(r, 450))
        assert.equal(h.doc.activeElement, targetEl, `focus must stay on ${kind}`)
        assert.ok(attempts <= 1, `retries must stop once focus is on ${kind}, got attempts=${attempts}`)
        assert.equal(e.toasts.length, 0, `no toast when focus moved to ${kind}`)
        assert.equal(e.vm.inputError, '', `no inputError when focus moved to ${kind}`)
      } finally {
        e.destroy()
      }
    } finally {
      h.close()
    }
  }

  // 2b) User focuses guest comment textarea while initial focus failed -> stops retry, no alert
  {
    const h = createPairedHostGuestHarness()
    try {
      const e = h.makePairedEditor({ active: false })
      try {
        let attempts = 0
        e.el.focus = () => { attempts++ }
        const ta = h.gw.document.createElement('textarea')
        ta.className = 'awd-rb-editor'
        h.gw.document.body.appendChild(ta)
        h.swap(h.gw, () => ta.focus())
        e.setActive(true)
        await new Promise(r => setTimeout(r, 450))
        assert.equal(h.gw.document.activeElement, ta, 'guest comment box must keep focus')
        assert.ok(attempts <= 1, `retries must stop when guest comment box is focused, got attempts=${attempts}`)
        assert.equal(e.toasts.length, 0)
        assert.equal(e.vm.inputError, '')
      } finally {
        e.destroy()
      }
    } finally {
      h.close()
    }
  }

  // 2c) App window is backgrounded (document.hasFocus()=false) -> stops retrying silently and keeps handoff armed;
  //     returning to foreground does NOT steal focus, and the first key on BODY triggers handoff into the document.
  {
    const h = createPairedHostGuestHarness()
    try {
      let winFocused = false
      h.doc.hasFocus = () => winFocused
      const e = h.makePairedEditor({ active: false })
      try {
        Object.defineProperty(h.doc, 'activeElement', { value: h.doc.body, configurable: true })
        e.setActive(true)
        await new Promise(r => setTimeout(r, 350))
        assert.equal(e.focusCalls, 0, 'must not call webview.focus() while app window is in background')
        assert.equal(e.toasts.length, 0, 'must not alert while app window is in background')
        assert.equal(e.vm.inputError, '')
        assert.equal(e.vm._inputHandoff.getState().armed, true, 'handoff stays armed while backgrounded')
        // App returns to foreground: must NOT proactively steal focus
        winFocused = true
        await new Promise(r => setTimeout(r, 150))
        assert.equal(e.focusCalls, 0, 'returning to foreground must not proactively steal focus')
        // First key pressed on host BODY triggers handoff delivery and focuses the editor
        const ev = e.hostKey('k')
        assert.equal(ev.defaultPrevented, true, 'first key on BODY after returning to foreground must be captured')
        await new Promise(r => setTimeout(r, 150))
        assert.ok(e.ops.some(([a, p]) => a === 'insert_at_cursor' && p.text === 'k'), 'first key must be delivered to document')
        assert.equal(e.focusCalls, 1, 'first key triggers handoff focus once')
        assert.equal(h.doc.activeElement, e.el, 'editor frame receives focus after first-key handoff')
      } finally {
        e.destroy()
      }
    } finally {
      h.close()
    }
  }
})

test('when focus retries are exhausted: silent if no keys typed (and later keys still trigger delivery), alerts if queued keys remain, and reload re-arms handoff', async () => {
  // 3a) Retries exhausted with NO queued keys: no toast/error, later key on BODY still delivers to doc, canvas click recovers
  {
    const h = createPairedHostGuestHarness()
    try {
      const e = h.makePairedEditor({ active: false })
      try {
        let attempts = 0
        e.el.focus = () => { attempts++ } // always fails to move activeElement off BODY
        Object.defineProperty(h.doc, 'activeElement', { value: h.doc.body, configurable: true })
        e.setActive(true)
        await new Promise(r => setTimeout(r, 650))
        assert.ok(attempts >= 2 && attempts <= 4, `retries must be bounded (2..4 attempts), got ${attempts}`)
        const settledAttempts = attempts
        await new Promise(r => setTimeout(r, 250))
        assert.equal(attempts, settledAttempts, 'must stop retrying once budget is exhausted')
        assert.equal(e.toasts.length, 0, 'no toast when retries exhausted without any typed keys')
        assert.equal(e.vm.inputError, '', 'no error banner when retries exhausted without any typed keys')

        // Later key on BODY still triggers handoff delivery into document (never silently dropped!)
        const ev = e.hostKey('q')
        assert.equal(ev.defaultPrevented, true, 'key typed on BODY after exhausted retries must still be captured')
        await new Promise(r => setTimeout(r, 80))
        assert.ok(e.ops.some(([a, p]) => a === 'insert_at_cursor' && p.text === 'q'), 'later key on BODY must be delivered to document')

        // Clicking canvas always recovers direct typing
        h.swap(h.gw, () => {
          const canvas = h.gw.document.getElementById('qtcanvas')
          canvas.dispatchEvent(new h.gw.MouseEvent('mousedown', { button: 0, bubbles: true }))
          canvas.dispatchEvent(new h.gw.MouseEvent('mouseup', { button: 0, bubbles: true }))
        })
        await new Promise(r => setTimeout(r, 20))
        assert.equal(e.guest.isActive(), true)
        assert.equal(e.guest.overlay.element.disabled, false)
      } finally {
        e.destroy()
      }
    } finally {
      h.close()
    }
  }

  // 3b) Retries exhausted on non-Writer (Calc) with typed key: explicit notice (never silent)
  {
    const h = createPairedHostGuestHarness()
    try {
      const e = h.makePairedEditor({ active: false, docKind: 'calc' })
      try {
        e.el.focus = () => {} // always fails
        Object.defineProperty(h.doc, 'activeElement', { value: h.doc.body, configurable: true })
        e.setActive(true)
        await new Promise(r => setTimeout(r, 600))
        assert.equal(e.toasts.length, 0, 'no toast before typing')
        e.hostKey('k')
        await new Promise(r => setTimeout(r, 60))
        assert.ok(e.toasts.length >= 1 && e.vm.inputError.length > 0, 'must notify explicitly when typed key cannot enter non-Writer after focus failure')
      } finally {
        e.destroy()
      }
    } finally {
      h.close()
    }
  }

  // 3c) Same tab reload (loadingOverlayVisible false -> true -> false) re-arms handoff & re-focuses editor
  {
    const h = createPairedHostGuestHarness()
    try {
      const e = h.makePairedEditor({ active: false })
      try {
        e.setActive(true)
        await new Promise(r => setTimeout(r, 150))
        assert.equal(h.doc.activeElement, e.el)
        e.vm.ready = false
        e.vm.loadingOverlayVisible = true
        e.vm._watch.loadingOverlayVisible.call(e.vm, true, false)
        assert.equal(e.el.inert, true)
        const ev = e.hostKey('m')
        assert.equal(ev.defaultPrevented, true, 'key typed during same-tab reload must be buffered')
        e.vm.ready = true
        e.vm.loadingOverlayVisible = false
        e.vm._watch.loadingOverlayVisible.call(e.vm, false, true)
        await new Promise(r => setTimeout(r, 150))
        assert.equal(h.doc.activeElement, e.el, 'editor must regain focus after reload finishes')
        assert.ok(e.ops.some(([a, p]) => a === 'insert_at_cursor' && p.text === 'm'), 'key typed during reload must land after reload finishes')
      } finally {
        e.destroy()
      }
    } finally {
      h.close()
    }
  }
})

test('closing semantic panel, comment box, context menu, or find box returns typing to document and ignores hidden/removed controls', async () => {
  const h = createPairedHostGuestHarness()
  try {
    const e = h.makePairedEditor({ active: false })
    try {
      e.setActive(true)
      await new Promise(r => setTimeout(r, 150))

      const typeAndCheck = (text) => {
        const before = e.ops.length
        h.swap(h.gw, () => {
          const inp = e.guest.overlay.element
          for (const ch of text) {
            inp.value = ch
            inp.dispatchEvent(new h.gw.InputEvent('input', { data: ch, bubbles: true }))
          }
        })
        const added = e.ops.slice(before).filter(([a]) => a === 'guest-commit').map(([, t]) => t).join('')
        assert.equal(added, text, `expected '${text}' to commit into document body, got '${added}'`)
      }

      // 1) Semantic writing panel hidden right before overlay.focus() (exact semanticWritingPanel.js:87 order)
      const sheet = h.gw.document.createElement('div')
      sheet.className = 'awd-semantic'
      const sel = h.gw.document.createElement('select')
      sheet.appendChild(sel)
      h.gw.document.body.appendChild(sheet)
      h.swap(h.gw, () => {
        sel.focus()
        assert.equal(h.gw.document.activeElement, sel)
        // Simulate Esc closing the panel: hide panel then immediately call overlay.focus()
        // while activeElement is still the hidden <select>
        sheet.hidden = true
        e.guest.overlay.focus()
        assert.equal(h.gw.document.activeElement, e.guest.overlay.element, 'overlay.focus() after hiding semantic panel must return focus to document input')
      })
      typeAndCheck('xy')
      // Also verify host focus-editor ignores a hidden element still marked activeElement
      h.swap(h.gw, () => {
        sheet.hidden = false
        sel.focus()
        sheet.hidden = true
        e.guest.onMsg({ __lo: 'lo-relay', type: 'focus-editor', epoch: e.vm._activeEpoch })
        assert.equal(h.gw.document.activeElement, e.guest.overlay.element, 'host focus-editor must ignore hidden guest control')
      })
      sheet.remove()

      // 2) Comment balloon editor closed (removed from DOM) -> focus returns to document & typing commits
      const ta = h.gw.document.createElement('textarea')
      ta.className = 'awd-rb-editor'
      h.gw.document.body.appendChild(ta)
      h.swap(h.gw, () => {
        ta.focus()
        ta.remove()
        e.guest.onMsg({ __lo: 'lo-relay', type: 'focus-editor', epoch: e.vm._activeEpoch })
        assert.equal(h.gw.document.activeElement, e.guest.overlay.element, 'closing comment textarea must allow focus return to document')
      })
      typeAndCheck('cm')

      // 3) Context menu / completion revise panel dismissed via Esc -> overlay.focus() returns focus & typing commits
      const menu = h.gw.document.createElement('div')
      menu.setAttribute('role', 'menu')
      const revise = h.gw.document.createElement('input')
      menu.appendChild(revise)
      h.gw.document.body.appendChild(menu)
      h.swap(h.gw, () => {
        revise.focus()
        menu.style.display = 'none'
        e.guest.overlay.focus()
        assert.equal(h.gw.document.activeElement, e.guest.overlay.element, 'dismissing context menu/panel must return focus to document')
      })
      typeAndCheck('mn')
      menu.remove()

      // 4) Host Find box closed (hidden) -> host focusEditorIfSafe() returns focus & typing commits
      const findBox = h.doc.querySelector('.etb-find-box')
      const findInput = h.doc.getElementById('find-input')
      Object.defineProperty(h.doc, 'activeElement', { value: findInput, configurable: true })
      findBox.hidden = true
      e.vm.focusEditorIfSafe()
      await new Promise(r => setTimeout(r, 40))
      assert.equal(h.doc.activeElement, e.el, 'closing host find box must allow focusEditorIfSafe() to return focus to editor')
      typeAndCheck('fd')
      findBox.hidden = false
    } finally {
      e.destroy()
    }
  } finally {
    h.close()
  }
})

test('open failure states (openFailed, loadFailed, bootFailed, noWebGL) discard buffered keys once with notice, ignore keys while failed, and never replay after retry succeeds', async () => {
  const cases = [
    { name: 'openFailed', trigger: (vm) => { vm.statusKey = 'openFailed'; vm.docLoadFailed = true; vm._watch.statusKey?.call(vm, 'openFailed', 'loadingDoc'); vm._watch.docLoadFailed?.call(vm, true, false) } },
    { name: 'loadFailed', trigger: (vm) => { vm.statusKey = 'loadFailed'; vm.docLoadFailed = true; vm._watch.statusKey?.call(vm, 'loadFailed', 'loadingDoc'); vm._watch.docLoadFailed?.call(vm, true, false) } },
    { name: 'bootFailed', trigger: (vm) => { vm.statusKey = 'bootFailed'; vm._watch.statusKey?.call(vm, 'bootFailed', 'booting') } },
    { name: 'noWebGL', trigger: (vm) => { vm.noWebGL = true; vm.docLoadFailed = true; vm._watch.noWebGL?.call(vm, true, false); vm._watch.docLoadFailed?.call(vm, true, false) } },
  ]
  for (const c of cases) {
    const h = createPairedHostGuestHarness()
    try {
      const e = h.makePairedEditor({ active: false })
      try {
        // First open: loading overlay is ALREADY visible from the start
        e.vm.ready = false
        e.vm.loadingOverlayVisible = true
        e.vm.statusKey = c.name === 'bootFailed' ? 'booting' : 'loadingDoc'
        Object.defineProperty(h.doc, 'activeElement', { value: h.doc.body, configurable: true })

        e.setActive(true)
        // Type keys while opening (before failure arrives)
        assert.equal(e.hostKey('a').defaultPrevented, true, `${c.name}: pre-failure key 'a' should buffer`)
        assert.equal(e.hostKey('b').defaultPrevented, true, `${c.name}: pre-failure key 'b' should buffer`)
        assert.equal(e.vm._inputHandoff.pendingCount(), 2)

        // Transition to open failure while loadingOverlayVisible stays true
        c.trigger(e.vm)
        assert.equal(e.vm._inputHandoff.pendingCount(), 0, `${c.name}: buffered keys must be discarded immediately on failure`)
        assert.equal(e.toasts.length, 1, `${c.name}: must notify user exactly once when discarding buffered keys (got ${e.toasts.length})`)
        assert.ok(e.vm.inputError.length > 0, `${c.name}: inputError must be populated`)

        // During failure, keys are NOT captured
        const duringFail = e.hostKey('z')
        assert.equal(duringFail.defaultPrevented, false, `${c.name}: keys during failure state must not be captured`)
        assert.equal(e.vm._inputHandoff.pendingCount(), 0)
        assert.equal(e.toasts.length, 1, `${c.name}: no duplicate notices during failure`)

        // User clicks Retry and open later succeeds -> old pre-failure keys MUST NOT replay
        e.vm.noWebGL = false
        e.vm.docLoadFailed = false
        e.vm.statusKey = 'ready'
        e.vm.ready = true
        e.vm.loadingOverlayVisible = false
        e.vm._watch.loadingOverlayVisible.call(e.vm, false, true)
        await new Promise(r => setTimeout(r, 150))
        assert.equal(e.ops.filter(([a]) => a === 'insert_at_cursor').length, 0, `${c.name}: old keys from before failure must NEVER replay after retry succeeds`)
      } finally {
        e.destroy()
      }
    } finally {
      h.close()
    }
  }
})

test('new editor B takes focus when hidden/inert/standby old frame A still holds focus, while yielding to visible split sibling', () => {
  const dom = new JSDOM('<!doctype html><html><body><div id="wrapA"><iframe id="frA"></iframe></div><div id="wrapB"><iframe id="frB"></iframe></div></body></html>')
  const win = dom.window, doc = win.document
  try {
    const wrapA = doc.getElementById('wrapA')
    const frA = doc.getElementById('frA')
    const frB = doc.getElementById('frB')
    frA.getClientRects = () => [{ width: 400, height: 300 }]
    frB.getClientRects = () => [{ width: 400, height: 300 }]

    // Visible, active sibling frame (split view) -> B MUST yield
    assert.equal(isInteractiveFocusOutsideEditor(frA, frB, { document: doc, window: win, checkModal: false, respectSiblingFrame: true }), true)

    // Old frame marked inert -> B MUST NOT yield
    frA.inert = true
    assert.equal(isInteractiveFocusOutsideEditor(frA, frB, { document: doc, window: win, checkModal: false, respectSiblingFrame: true }), false)
    frA.inert = false

    // Old frame disabled via tabindex=-1 -> B MUST NOT yield
    frA.setAttribute('tabindex', '-1')
    assert.equal(isInteractiveFocusOutsideEditor(frA, frB, { document: doc, window: win, checkModal: false, respectSiblingFrame: true }), false)
    frA.removeAttribute('tabindex')

    // Old frame inside .libre-standby wrapper (even before visibility style flushes) -> B MUST NOT yield
    wrapA.className = 'libre-standby'
    assert.equal(isInteractiveFocusOutsideEditor(frA, frB, { document: doc, window: win, checkModal: false, respectSiblingFrame: true }), false)
    wrapA.className = ''

    // Old frame hidden via display:none or visibility:hidden -> B MUST NOT yield
    wrapA.style.visibility = 'hidden'
    assert.equal(isInteractiveFocusOutsideEditor(frA, frB, { document: doc, window: win, checkModal: false, respectSiblingFrame: true }), false)
    wrapA.style.visibility = ''
    wrapA.style.display = 'none'
    assert.equal(isInteractiveFocusOutsideEditor(frA, frB, { document: doc, window: win, checkModal: false, respectSiblingFrame: true }), false)
  } finally {
    dom.window.close()
  }
})

test('guest ignores stale or inactive focus-editor when old editor was just switched away before focus-editor landed', async () => {
  const h = createPairedHostGuestHarness()
  try {
    const eA = h.makePairedEditor({ active: false })
    try {
      eA.setActive(true)
      await new Promise(r => setTimeout(r, 120))
      const ep1 = eA.vm._activeEpoch
      assert.ok(ep1 > 0)
      assert.equal(eA.guest.isActive(), true)

      // Switch A away right as an in-flight focus-editor(ep1) is about to land
      eA.setActive(false)
      await new Promise(r => setTimeout(r, 30))
      assert.equal(eA.guest.isActive(), false)

      const ackCountBefore = eA.sentToHost.filter(m => m.type === 'focus-ack').length
      h.swap(h.gw, () => {
        eA.guest.onMsg({ __lo: 'lo-relay', type: 'focus-editor', epoch: ep1 })
      })
      assert.equal(eA.guest.isActive(), false, 'stale focus-editor must NEVER reactivate an inactive guest')
      assert.notEqual(h.gw.document.activeElement, eA.guest.overlay.element, 'stale focus-editor must NEVER steal focus to inactive guest overlay')
      const focusAcks = eA.sentToHost.filter(m => m.type === 'focus-ack')
      assert.equal(focusAcks.length, ackCountBefore + 1)
      assert.equal(focusAcks.at(-1).focused, false, 'inactive guest must report focused=false on stale focus-editor')
      assert.equal(focusAcks.at(-1).active, false, 'inactive guest must report active=false on stale focus-editor')

      // Reactivate A on a newer epoch ep2, then deliver an obsolete focus-editor(ep1)
      eA.setActive(true)
      await new Promise(r => setTimeout(r, 120))
      const ep2 = eA.vm._activeEpoch
      assert.ok(ep2 > ep1)
      h.swap(h.gw, () => {
        eA.guest.overlay.element.blur()
        const ackBeforeStale = eA.sentToHost.filter(m => m.type === 'focus-ack').length
        eA.guest.onMsg({ __lo: 'lo-relay', type: 'focus-editor', epoch: ep1 })
        assert.notEqual(h.gw.document.activeElement, eA.guest.overlay.element, 'obsolete epoch focus-editor must not focus overlay')
        const acksAfter = eA.sentToHost.filter(m => m.type === 'focus-ack')
        assert.equal(acksAfter.length, ackBeforeStale + 1)
        assert.equal(acksAfter.at(-1).focused, false, 'obsolete epoch focus-editor must report focused=false')
      })
    } finally {
      eA.destroy()
    }
  } finally {
    h.close()
  }
})

test('split view lastFocusedEditor yields to visible active right pane C even if host activeElement is stale, clears on host mousedown or same-pane deactivation', () => {
  const dom = new JSDOM('<!doctype html><html><body><div id="tabB">B</div><iframe id="frA"></iframe><iframe id="frB"></iframe><iframe id="frC"></iframe></body></html>')
  const win = dom.window, doc = win.document
  try {
    const frA = doc.getElementById('frA')
    const frB = doc.getElementById('frB')
    const frC = doc.getElementById('frC')
    for (const f of [frA, frB, frC]) f.getClientRects = () => [{ width: 400, height: 300 }]

    // User clicked right pane C -> guest reported guest-focused, while host activeElement still reports BODY (or stale frA)
    let cActive = true
    noteEditorKeyboardFocused(frC, () => cActive, win)
    assert.equal(isInteractiveFocusOutsideEditor(doc.body, frB, { document: doc, window: win, checkModal: false, respectSiblingFrame: true }), true, 'B must yield to active visible right pane C')

    // Host mousedown (e.g. clicking tab B) clears lastFocusedEditor -> B takes focus normally
    win.dispatchEvent(new win.MouseEvent('mousedown', { bubbles: true }))
    assert.equal(isInteractiveFocusOutsideEditor(doc.body, frB, { document: doc, window: win, checkModal: false, respectSiblingFrame: true }), false, 'host mousedown must clear lastFocusedEditor so tab click takes focus')

    // Same-pane old editor A was last focused, then deactivated (isStillActive=false / inert) -> B MUST NOT yield
    let aActive = true
    noteEditorKeyboardFocused(frA, () => aActive, win)
    aActive = false
    assert.equal(isInteractiveFocusOutsideEditor(doc.body, frB, { document: doc, window: win, checkModal: false, respectSiblingFrame: true }), false, 'deactivated same-pane A must not block B')
    clearEditorKeyboardFocused(frA)
  } finally {
    clearEditorKeyboardFocused()
    dom.window.close()
  }
})

test('LibreOfficeEditor, editor-main, and project-overview wire active cutoff, fallback recovery, and split-pane focus', () => {
  assert.match(EDITOR_VUE, /set-active/, 'LibreOfficeEditor must sync set-active to guest')
  assert.match(EDITOR_VUE, /\.inert\s*=/, 'LibreOfficeEditor must mark inactive webview/iframe inert')
  assert.match(EDITOR_VUE, /_activeAckTimer/, 'LibreOfficeEditor must have bounded fallback timer if active-ack never arrives')
  assert.match(EDITOR_VUE, /paneFocused/, 'LibreOfficeEditor must support dual-visible split paneFocused')
  assert.match(EDITOR_MAIN, /msg\.type === 'set-active'/, 'editor-main must handle set-active')
  assert.match(EDITOR_MAIN, /active-recovered/, 'editor-main must self-recover on user canvas click')
  assert.match(EDITOR_MAIN, /composition-aborted/, 'editor-main must forward aborted IME composition notice')
  assert.match(OVERVIEW_VUE, /v-for="sp in libreHiddenSpares"[\s\S]*?:active="false"/, 'hidden spares must be marked active=false')
  assert.match(OVERVIEW_VUE, /:pane-focused="!splitMode \|\| focusedPane === 'left'"/, 'left pane must pass paneFocused')
  assert.match(OVERVIEW_VUE, /:pane-focused="splitMode && focusedPane === 'right'"/, 'right pane must pass paneFocused')
})

test('a press that is held back brings the keyboard to the canvas: the first letter is not left to Qt (dev-board#3203)', async () => {
  const env = mountOverlayInDom()
  try {
    await new Promise(r => setTimeout(r, 20)) // the overlay takes the first moment after it is mounted
    env.canvas.focus()
    dispatchKey(env.window, env.canvas, 'w')
    assert.deepEqual([env.qtCanvasKeys, env.commits], [['w'], []], 'without notice the canvas keeps its keys')
    env.overlay.expectKeys()
    dispatchKey(env.window, env.canvas, 'a')
    assert.deepEqual([env.qtCanvasKeys, env.commits], [['w'], ['a']])
    assert.equal(env.window.document.activeElement, env.overlay.element, 'and the next ones land where they belong')
    // coming back from the page around it, the input has the keyboard for a moment before the canvas
    env.canvas.focus(); env.overlay.expectKeys(); env.overlay.element.focus(); env.canvas.focus()
    dispatchKey(env.window, env.canvas, 'b')
    assert.deepEqual([env.qtCanvasKeys, env.commits], [['w'], ['a', 'b']])
    // the engine's own menu keeps the keyboard
    env.canvas.dispatchEvent(new env.window.MouseEvent('contextmenu', { bubbles: true }))
    env.overlay.expectKeys()
    dispatchKey(env.window, env.canvas, 'z')
    assert.deepEqual(env.commits, ['a', 'b'])
  } finally { env.cleanup() }
})

test('a press receipt belongs to one guest key, one successful load and one active interval', async () => {
  const sent = [], missed = [], refused = [], written = []
  const queries = EDITOR_MAIN.slice(EDITOR_MAIN.indexOf('let documentGeneration ='), EDITOR_MAIN.indexOf('let takeMissedPress ='))
  const relay = EDITOR_MAIN.slice(EDITOR_MAIN.indexOf("if (msg.type === 'press-checked'"), EDITOR_MAIN.indexOf("if (msg.type === 'set-active')"))
  const guest = new Function('hostTransport', 'takeMissedPress', 'refuseTyped', 'takeHostKey', queries + `
    const focusGuard = true, editorActive = true
    return { confirmPress, cancelPressQueries, loaded(id) { cancelPressQueries(); documentGeneration = id }, receive(msg) { ${relay} } }
  `)({ send: m => sent.push(m) }, at => missed.push(at), text => refused.push(text), m => written.push(m.text))
  guest.loaded('A')
  const old = guest.confirmPress(1)
  guest.loaded('B')
  guest.receive({ ...sent[0], type: 'press-checked', ordered: true, at: 42 })
  assert.equal((await old).ordered, false)
  for (const bad of [{ ordered: undefined }, { keyAt: -1 }, { documentGeneration: 'A' }, { documentGeneration: undefined }]) {
    const pending = guest.confirmPress(2)
    guest.receive({ ...sent.at(-1), type: 'press-checked', ordered: true, at: 0, ...bad })
    assert.equal((await pending).ordered, false)
  }
  for (const documentGeneration of ['A', undefined]) {
    guest.receive({ type: 'press-missed', at: 12, documentGeneration })
    guest.receive({ type: 'host-key', text: 'x', documentGeneration })
  }
  assert.deepEqual(refused, ['x', 'x'])
  assert.deepEqual(written, [])
  const left = guest.confirmPress(3)
  guest.cancelPressQueries()
  guest.receive({ ...sent.at(-1), type: 'press-checked', at: 99 })
  assert.equal((await left).ordered, false)
  assert.deepEqual(missed, [])
  const first = guest.confirmPress(4), second = guest.confirmPress(5)
  guest.receive({ ...sent.at(-1), type: 'press-checked', ordered: true, at: 0 })
  guest.receive({ ...sent.at(-2), type: 'press-checked', ordered: true, at: 0 })
  assert.ok((await first).ordered && (await second).ordered)
})

test('late rejection and composition abort carry the initiating document, not the new load', async () => {
  let generation = 'old'
  const errors = [], rejects = []
  const env = mountOverlayInDom({
    getDocumentGeneration: () => generation,
    commit: () => new Promise((_, reject) => rejects.push(reject)),
    onError: (...args) => errors.push(args),
  })
  try {
    const input = env.overlay.element
    dispatchInput(env.window, input, 'a')
    input.dispatchEvent(new env.window.Event('compositionstart'))
    input.value = 'zhong'
    generation = 'new'
    env.overlay.setActive(false, { epoch: 2 })
    env.overlay.setActive(true, { epoch: 3 })
    dispatchInput(env.window, input, 'b')
    rejects[1](Error('current'))
    rejects[0](Error('late'))
    await new Promise(r => setTimeout(r, 5))
    assert.deepEqual(errors.map(a => a.slice(3)), [['b', 'new'], ['a', 'old']])
    assert.equal(env.abortedCompositions[0].documentGeneration, 'old')
  } finally { env.cleanup() }
})

test('reload flushes only keys actually observed by the previous overlay and preserves missing origin', () => {
  let generation = 'old'
  const env = mountOverlayInDom({ getDocumentGeneration: () => generation })
  try {
    const input = env.overlay.element
    dispatchKey(env.window, input, 'k')
    env.overlay.documentChanged()
    assert.equal(env.staleEvents[0].documentGeneration, 'old')
    assert.equal(env.staleEvents[0].text, 'k')
    dispatchInput(env.window, input, 'k')
    assert.deepEqual(env.commits, [])
    input.dispatchEvent(new env.window.Event('compositionstart'))
    input.value = 'zhong'
    env.overlay.documentChanged()
    generation = 'new'
    input.dispatchEvent(new env.window.CompositionEvent('compositionend', { data: '中' }))
    assert.deepEqual(env.commits, [])
    assert.equal(env.abortedCompositions[0].documentGeneration, 'old')
    env.overlay.setActive(true, { epoch: 4, activatedAtWallMs: performance.timeOrigin + performance.now() })
    dispatchKey(env.window, input, 'Q', { timeStamp: Math.max(1, performance.now() - 120) })
    assert.equal(env.staleEvents.at(-1).text, 'Q')
    assert.equal(env.staleEvents.at(-1).documentGeneration, undefined)
  } finally { env.cleanup() }
})

test('mask cancellation fences delayed opens and old documents cannot unlock nested masks', () => {
  const handler = EDITOR_MAIN.slice(EDITOR_MAIN.indexOf("if (action === 'editor_mask')"), EDITOR_MAIN.indexOf('// A name-only author update'))
  let misses = 0
  const guest = new Function('inputOrder', PRESS_CANCELLATION + `
    documentGeneration = 'a'
    let editorActive = true
    return { activeMasks, send(params) { const action = 'editor_mask'; ${handler} } }
  `)({ requirePress() { misses++ } })
  const a = { id: 'a1', sequence: 1, documentGeneration: 'a' }
  const b = { ...a, id: 'a2', sequence: 2 }
  const c = { ...a, id: 'a3', sequence: 3 }
  guest.send({ ...a, open: false })
  assert.equal(guest.send({ ...a, open: true }).success, false)
  for (const m of [b, c]) assert.equal(guest.send({ ...m, open: true }).success, true)
  assert.equal(guest.activeMasks.size, 2)
  assert.equal(guest.send({ ...b, open: false, missed: true, documentGeneration: 'old' }).success, false)
  assert.equal(guest.activeMasks.size, 2)
  guest.send({ ...c, open: false })
  assert.equal(guest.activeMasks.size, 1)
  assert.equal(misses, 0)
  guest.send({ ...b, open: false, missed: true })
  assert.equal(guest.activeMasks.size, 0)
  assert.equal(misses, 1)
})

test('M4 only a backdrop press belonging to the new document requires relocation, even on retry', () => {
  const handler = EDITOR_MAIN.slice(EDITOR_MAIN.indexOf("if (action === 'editor_mask')"), EDITOR_MAIN.indexOf('// A name-only author update'))
  const loaded = EDITOR_MAIN.slice(EDITOR_MAIN.indexOf('inputOrder.loaded()'), EDITOR_MAIN.indexOf("impress = res.kind"))
  for (const hit of [null, 'a', 'b']) {
    let misses = 0
    const guest = new Function('inputOrder', PRESS_CANCELLATION + `
      documentGeneration = 'a'
      let editorActive = true, overlay
      return { activeMasks, load(res) { ${loaded} }, send(params) { const action = 'editor_mask'; ${handler} } }
    `)({ loaded() {}, requirePress() { misses++ } })
    const p = { id: 'one', sequence: 1, documentGeneration: 'a' }
    guest.send({ ...p, open: true })
    guest.load({ documentGeneration: 'b' })
    assert.equal(misses, 0)
    assert.equal(guest.activeMasks.size, 1)
    const close = { ...p, open: false, missed: !!hit, missedGeneration: hit }
    assert.equal(guest.send(close).success, true)
    assert.equal(guest.send(close).success, true)
    assert.equal(guest.activeMasks.size, 0)
    assert.equal(misses, hit === 'b' ? 1 : 0)
  }
})

test('M4 unified _documentGeneration never falls back to _inputRecoveryContext and resets transient input state', () => {
  const activateSrc = EDITOR_VUE.match(/    activateDocumentGeneration\([^)]*\) \{[\s\S]*?\n    \},/)[0]
  const genSrc = EDITOR_VUE.match(/    inputDocumentGeneration\(\) \{[^}]+\}/)[0]
  const methods = new Function('return ({' + activateSrc + '\n' + genSrc + '})')()
  const host = { _inputRecoveryContext: 'old', _returnToDocument: { generation: 'old' }, _missedPress: {}, _inputWaiting: { keys: true } }
  assert.equal(methods.inputDocumentGeneration.call(host), null, 'must never inherit _inputRecoveryContext')
  methods.activateDocumentGeneration.call(host, 'active')
  assert.equal(methods.inputDocumentGeneration.call(host), 'active')
  assert.equal(host._returnToDocument, null)
  assert.equal(host._missedPress, null)
  assert.equal(host._inputWaiting, null)
  host._returnToDocument = { generation: 'active' }
  host._missedPress = {}
  host._inputWaiting = { keys: true }
  methods.activateDocumentGeneration.call(host, null)
  assert.equal(methods.inputDocumentGeneration.call(host), null)
  assert.equal(host._returnToDocument, null)
  assert.equal(host._missedPress, null)
  assert.equal(host._inputWaiting, null)
})

test('M4 host relay ignores stale documentGeneration events while preserving active and unattributed notices', async () => {
  const h = createPairedHostGuestHarness()
  try {
    const e = h.makePairedEditor({ active: true })
    try {
      e.vm.activateDocumentGeneration('gen-new')
      e.fromGuest({ __lo: 'lo-relay', type: 'input-waiting', documentGeneration: 'gen-old', keys: true, click: false })
      e.fromGuest({ __lo: 'lo-relay', type: 'input-error', documentGeneration: 'gen-old', code: 'INPUT_NOT_TAKEN', refused: true, text: 'stale' })
      e.fromGuest({ __lo: 'lo-relay', type: 'stale-input', documentGeneration: 'gen-old', late: true, text: 'old-stale' })
      e.fromGuest({ __lo: 'lo-relay', type: 'composition-aborted', documentGeneration: 'gen-old', text: 'old-ime' })
      await new Promise(r => setTimeout(r, 30))
      assert.equal(e.vm._inputWaiting, null, 'stale input-waiting must be dropped')
      assert.equal(e.vm.inputError, '', 'stale input-error/stale-input/composition-aborted must not contaminate active doc')

      e.fromGuest({ __lo: 'lo-relay', type: 'input-waiting', documentGeneration: 'gen-new', keys: true, click: false })
      e.fromGuest({ __lo: 'lo-relay', type: 'input-error', documentGeneration: 'gen-new', code: 'INPUT_NOT_TAKEN', refused: true, text: 'curr' })
      await new Promise(r => setTimeout(r, 30))
      assert.equal(e.vm._inputWaiting?.keys, true, 'active generation input-waiting must be accepted')
      assert.match(e.vm.inputError, /curr/, 'active generation input-error must be shown')

      e.vm.inputError = ''
      e.fromGuest({ __lo: 'lo-relay', type: 'stale-input', late: true, text: 'unattributed' })
      await new Promise(r => setTimeout(r, 30))
      assert.match(e.vm.inputError, /unattributed/, 'unattributed native stale-input must still surface a notice')
    } finally {
      e.destroy()
    }
  } finally {
    h.close()
  }
})
