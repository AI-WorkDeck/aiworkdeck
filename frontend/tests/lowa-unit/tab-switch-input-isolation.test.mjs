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
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { JSDOM } from 'jsdom'
import { attachImeOverlay } from '../../src/composables/zetaOfficeImeOverlay.js'
import {
  createTabInputHandoff,
  classifyHandoffKeyEvent,
  isInteractiveFocusOutsideEditor,
  eventWallTimeMs,
  isStaleWallEvent,
} from '../../src/utils/editorInputHandoff.js'

const EDITOR_VUE = readFileSync(new URL('../../src/components/LibreOfficeEditor.vue', import.meta.url), 'utf8')
const EDITOR_MAIN = readFileSync(new URL('../../src/zetaoffice/editor-main.js', import.meta.url), 'utf8')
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
    const nowWall = performance.timeOrigin + performance.now()
    // Simulate deactivation happening at nowWall
    env.overlay.setActive(false, { epoch: 1, deactivatedAtWallMs: nowWall })
    assert.equal(env.overlay.element.disabled, true, 'overlay input must be disabled when inactive')

    // A key physically pressed BEFORE the switch (30ms earlier) still belongs to the old file
    const preSwitchTs = Math.max(1, performance.now() - 30)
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
