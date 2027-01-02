// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#3081: before an editor is evicted, either save it or confirm with the engine that it has no new input;
// if its state cannot be confirmed, keep it and notify the user.
// Covers:
//  1. office_thread.js get_doc_kind({ settle: true }) checks xModel.isModified() for Calc / Writer / Impress, fails
//     closed (MODIFIED_UNKNOWN) when unreadable, and stays changed:false on genuinely clean documents.
//  2. office_thread.js load_document retarget posts 'doc-loaded' so editor-main.js resets modify throttle state.
//  3. editor-main.js relayModified delivers a trailing 'modified' within the 500 ms window instead of dropping it,
//     and cancels any pending trailing timer on save-snapshot or doc-loaded.
//  4. zetaOfficeImeOverlay.js reports onInputCommitted before awaiting reposition('commit') (so Calc does not wait for
//     a useless get_cursor_rect round trip), and routes plain printable keys on #qtcanvas through commit() + focus().
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import vm from 'node:vm'
import { attachImeOverlay } from '../../src/composables/zetaOfficeImeOverlay.js'

const workerSrc = fs.readFileSync(new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url), 'utf8')
const editorMainSrc = fs.readFileSync(new URL('../../src/zetaoffice/editor-main.js', import.meta.url), 'utf8')
const cut = (src, from, to) => {
  const a = src.indexOf(from), b = src.indexOf(to, a)
  assert.ok(a >= 0 && b > a, 'anchor not found: ' + from)
  return src.slice(a, b)
}

const drainSrc = cut(workerSrc, 'function drainNativeKeys()', '// Impress text editing and saving')
const editStateSrc = cut(workerSrc, 'function impressTextEditing()', '// A UNO shape reference the worker keeps')
const saveStateSrc = cut(workerSrc, 'function impressSaveStateFor()', '// Slides were added')
const endedSrc = cut(workerSrc, 'function impressEditEnded()', '// Input the engine has not applied yet')
const calcStateSrc = cut(workerSrc, 'function calcCellEditState()', '// dev-board#2825: an explicit save')
const calcTrackSrc = cut(workerSrc, 'let calcEditInput = null;', '// LibreOffice takes input starting with =')
const calcReportSrc = cut(workerSrc, 'let calcCellEditReported = false, calcCellEditModel = null;', '// What the saved bytes must hold')
const settleSrc = cut(workerSrc, 'function settleInput(', 'let nativeKeyRefreshTimer = 0;')
const kindSrc = cut(workerSrc, '  get_doc_kind(p) {', '  // housekeeping: drop the hidden anchor bookmarks.')
const loadSrc = cut(workerSrc, '  load_document(p) {', '  // [Track E] export the current document')

function makeWorker({ kind, modified = false, modifiedThrows = false, missingIsModified = false, inputSinceExport = false, loads = [] } = {}) {
  const posts = []
  const makeModel = (k, mod = false) => {
    const m = {
      kind: k,
      modified: mod,
      getCurrentController: () => ctrl,
      close() { m.closed = true },
    }
    if (!missingIsModified) {
      m.isModified = () => {
        if (modifiedThrows) throw new Error('isModified failed')
        return m.modified
      }
      m.setModified = v => { m.modified = !!v }
    }
    return m
  }
  const ctrl = { getFrame: () => ({ getComponentWindow: () => ({}) }) }
  const initialModel = makeModel(kind, modified)
  const env = {
    console,
    context: {},
    css: {
      awt: { Toolkit: { create: () => ({ processEventsToIdle() {} }) } },
      ucb: { SimpleFileAccess: { create: () => ({ exists: () => false, kill() {}, writeFile() {} }) } },
      io: { SequenceInputStream: { createStreamFromSequence: () => ({ closeInput() {} }) } },
    },
    Module: { resumeMainLoop() {} },
    IMPORT_FILTERS: { docx: 'MS Word 2007 XML', xlsx: 'Calc MS Excel 2007 XML', pptx: 'Impress MS PowerPoint 2007 XML' },
    mkProp: (n, v) => ({ Name: n, Value: v }),
    log() {},
    errStr: e => String(e && e.message || e),
    post: (cmd, data) => posts.push({ cmd, data }),
    isCalcDoc: () => w.model.kind === 'calc',
    isImpressDoc: () => w.model.kind === 'impress',
    isWriterDoc: () => w.model.kind === 'writer',
    nativeKeyDoc: () => w.model.kind === 'calc' || w.model.kind === 'impress',
    docKindOf: () => w.model.kind,
    unoCommandStatus: () => ({ enabled: false }),
    noteImpressTyping() {},
    noteCalcTyping() {},
    scheduleNativeKeySelectionRefresh() {},
    officeFileExtension: (name) => ((String(name || '').match(/\.([A-Za-z0-9]+)$/) || [])[1] || 'docx').toLowerCase(),
    embeddedOfficeReadOnlyReason: () => '',
    loadOfficeComponent: () => { const k = loads.shift(); return k ? makeModel(k, true) : null },
    installReviewCommentInterceptor() {},
    installContextMenuInterceptor() {},
    ensureFullScreen() {},
    installKeyHandler() {},
    installSelectionListener() {},
    installModifyListener() {},
    paintViewFrame() {},
    dropAiAnchors() {},
    resetRevisionView() {},
    restoreSlideShowView() {},
    bootDoc() {},
    docxMissingWordDefaults: () => null,
    applyWordDefaults() {},
    recordStatedDocx() {},
    initialModel,
    ctrl,
  }
  vm.createContext(env)
  const w = vm.runInContext(`(() => {
    let xModel = initialModel, keyRobot = null, nativeKeysPending = false, inputSinceExport = ${inputSinceExport ? 'true' : 'false'};
    let impressEditSaved = false, impressEditTyped = false, impressQuietKeys = 0, humanAuthor = '', standInScriptFonts = {}, statedDocx = null, slideShowViewState = null, docSeq = 0;
    const impressTypedPages = new Set();
    let impressTypedModel = xModel, impressTypedAll = false, editGen = 0;
    let formatReadOnlyModel = null, formatReadOnlyReason = '';
    const inputHeldRefuses = () => false;
    const inputHeldModel = null, setInputHeld = () => { throw Error('nothing is held here') };
    ${calcStateSrc}
    ${calcTrackSrc}
    ${calcReportSrc}
    ${drainSrc}
    ${editStateSrc}
    ${saveStateSrc}
    ${endedSrc}
    ${settleSrc}
    const EXEC = {
    ${kindSrc}
    ${loadSrc}
    };
    return { EXEC, get model() { return xModel } };
  })()`, env)
  return { w, posts }
}

for (const kind of ['calc', 'writer', 'impress']) {
  test(`settle reports changed:true when ${kind} xModel.isModified() is true even with inputSinceExport=false`, () => {
    const { w } = makeWorker({ kind, modified: true, inputSinceExport: false })
    const res = w.EXEC.get_doc_kind({ settle: true, endTextEdit: true, commitCell: kind === 'calc' })
    assert.equal(res.success, true)
    assert.equal(res.settled, true)
    assert.equal(res.changed, true, `${kind}: model modification must be reported even when input bypassed postNativeKeys`)
  })

  test(`settle reports changed:false on genuinely untouched ${kind} document`, () => {
    const { w } = makeWorker({ kind, modified: false, inputSinceExport: false })
    const res = w.EXEC.get_doc_kind({ settle: true, endTextEdit: true, commitCell: kind === 'calc' })
    assert.equal(res.success, true)
    assert.equal(res.settled, true)
    assert.equal(res.changed, false, `${kind}: clean document must not trigger an extra save`)
  })

  test(`settle fails closed (MODIFIED_UNKNOWN) when ${kind} xModel.isModified() throws or is missing`, () => {
    for (const opts of [{ modifiedThrows: true }, { missingIsModified: true }]) {
      const { w } = makeWorker({ kind, ...opts })
      const res = w.EXEC.get_doc_kind({ settle: true, endTextEdit: true, commitCell: kind === 'calc' })
      assert.equal(res.success, true)
      assert.equal(res.settled, false, `${kind}: unreadable modified state must not settle`)
      assert.equal(res.code, 'MODIFIED_UNKNOWN')
    }
  })
}

test('load_document retarget posts doc-loaded so guest resets modify throttle state', () => {
  const { w, posts } = makeWorker({ kind: 'calc', loads: ['calc'] })
  const res = w.EXEC.load_document({ name: 'Book.xlsx', bytes: [1, 2, 3] })
  assert.equal(res.success, true)
  assert.ok(posts.some(p => p.cmd === 'doc-loaded'), 'retarget must post doc-loaded')
})

test('load_document still succeeds even if posting doc-loaded throws', () => {
  const { w } = makeWorker({ kind: 'calc', loads: ['calc'] })
  const origModel = w.model
  // Build a worker whose post() throws on doc-loaded
  const posts = []
  const env = {
    console, context: {},
    css: {
      awt: { Toolkit: { create: () => ({ processEventsToIdle() {} }) } },
      ucb: { SimpleFileAccess: { create: () => ({ exists: () => false, kill() {}, writeFile() {} }) } },
      io: { SequenceInputStream: { createStreamFromSequence: () => ({ closeInput() {} }) } },
    },
    IMPORT_FILTERS: { xlsx: 'Calc MS Excel 2007 XML' },
    mkProp: (n, v) => ({ Name: n, Value: v }),
    log() {}, errStr: e => String(e && e.message || e),
    post: (cmd) => { posts.push(cmd); if (cmd === 'doc-loaded') throw new Error('port closed') },
    isCalcDoc: () => true, isImpressDoc: () => false, isWriterDoc: () => false,
    nativeKeyDoc: () => true, docKindOf: () => 'calc',
    officeFileExtension: () => 'xlsx', embeddedOfficeReadOnlyReason: () => '',
    loadOfficeComponent: () => ({ kind: 'calc', isModified: () => false, setModified() {}, getCurrentController: () => ({}), close() {} }),
    installReviewCommentInterceptor() {}, installContextMenuInterceptor() {}, ensureFullScreen() {},
    installKeyHandler() {}, installSelectionListener() {}, installModifyListener() {},
    paintViewFrame() {}, dropAiAnchors() {}, resetRevisionView() {}, restoreSlideShowView() {},
    bootDoc() {}, docxMissingWordDefaults: () => null, applyWordDefaults() {}, recordStatedDocx() {},
  }
  vm.createContext(env)
  const w2 = vm.runInContext(`(() => {
    let xModel = { kind: 'calc', isModified: () => false, setModified() {}, getCurrentController: () => ({}), close() {} };
    let ctrl = {}, docSeq = 0, inputSinceExport = true, humanAuthor = '', standInScriptFonts = {}, statedDocx = null, slideShowViewState = null;
    let formatReadOnlyModel = null, formatReadOnlyReason = '';
    const inputHeldRefuses = () => false;
    const inputHeldModel = null, setInputHeld = () => { throw Error('nothing is held here') };
    const EXEC = { ${loadSrc} };
    return { EXEC, get model() { return xModel }, get inputSinceExport() { return inputSinceExport } };
  })()`, env)
  const prev = w2.model
  const res = w2.EXEC.load_document({ name: 'Book.xlsx', bytes: [1, 2, 3] })
  assert.equal(res.success, true, 'post failure must not fail load_document')
  assert.notEqual(w2.model, prev)
  assert.equal(w2.inputSinceExport, false)
  assert.ok(posts.includes('doc-loaded'))
  assert.ok(origModel)
})

function makeRelayHarness() {
  const fn = cut(editorMainSrc, 'function relayModified(d) {', '// Only real input resets the save idle window')
  const messages = []
  let now = 1000
  let seq = 0
  const timers = new Map()
  const fakeSetTimeout = (cb, ms) => {
    const id = ++seq
    timers.set(id, { cb, due: now + ms })
    return id
  }
  const fakeClearTimeout = (id) => { timers.delete(id) }
  const relay = new Function('hostTransport', 'Date', 'setTimeout', 'clearTimeout', `
    let lastModifiedRelay = 0;
    const reviewBalloons = null, reviewHover = null, commentShading = null, inlineReview = null;
    ${fn}
    return relayModified
  `)({ send: msg => messages.push(msg) }, { now: () => now }, fakeSetTimeout, fakeClearTimeout)
  const advance = (ms) => {
    const target = now + ms
    for (;;) {
      const next = [...timers.entries()].sort((a, b) => a[1].due - b[1].due)[0]
      if (!next || next[1].due > target) break
      const [id, entry] = next
      now = entry.due
      timers.delete(id)
      entry.cb()
    }
    now = target
  }
  return { relay, messages, timers, advance, setNow: v => { now = v } }
}

test('relayModified delivers a trailing modified within 500 ms instead of dropping it', () => {
  const { relay, messages, advance } = makeRelayHarness()
  relay({ cmd: 'modified' })
  assert.deepEqual(messages.map(m => m.type), ['modified'])
  advance(100)
  relay({ cmd: 'modified' })
  relay({ cmd: 'modified' })
  assert.deepEqual(messages.map(m => m.type), ['modified'], 'coalesced while inside 500 ms window')
  advance(399)
  assert.deepEqual(messages.map(m => m.type), ['modified'])
  advance(1)
  assert.deepEqual(messages.map(m => m.type), ['modified', 'modified'], 'trailing modified must be sent at window end')
})

test('relayModified cancels pending trailing timer on save-snapshot and doc-loaded', () => {
  for (const resetCmd of [{ cmd: 'save-snapshot', saveSnapshotId: 9 }, { cmd: 'doc-loaded' }]) {
    const { relay, messages, timers, advance } = makeRelayHarness()
    relay({ cmd: 'modified' })
    advance(100)
    relay({ cmd: 'modified' })
    assert.equal(timers.size, 1, 'trailing timer armed')
    relay(resetCmd)
    assert.equal(timers.size, 0, `${resetCmd.cmd} must cancel stale trailing timer`)
    advance(1000)
    assert.equal(messages.filter(m => m.type === 'modified').length, 1, 'stale trailing modified must not fire after reset')
    // Next edit right after reset is relayed immediately (throttle window cleared)
    relay({ cmd: 'modified' })
    assert.equal(messages.filter(m => m.type === 'modified').length, 2, `${resetCmd.cmd} must reset lastModifiedRelay`)
  }
})

// Lightweight DOM stub so zetaOfficeImeOverlay.js runs cleanly in pure Node without jsdom.
function makeOverlayDom() {
  const mkNode = (tag) => {
    const listeners = new Map()
    const node = {
      tagName: tag.toUpperCase(),
      style: {},
      value: '',
      textContent: '',
      attrs: {},
      children: [],
      parentElement: null,
      clientWidth: 800,
      offsetWidth: 100,
      offsetHeight: 20,
      setAttribute(k, v) { this.attrs[k] = String(v) },
      appendChild(child) { child.parentElement = this; this.children.push(child); return child },
      remove() { if (this.parentElement) this.parentElement.children = this.parentElement.children.filter(c => c !== this) },
      getBoundingClientRect: () => ({ left: 0, top: 0, width: 800, height: 600 }),
      focus() { doc.activeElement = this },
      addEventListener(type, fn, capture = false) {
        const key = type + ':' + (capture ? '1' : '0')
        if (!listeners.has(key)) listeners.set(key, [])
        listeners.get(key).push(fn)
      },
      removeEventListener(type, fn, capture = false) {
        const key = type + ':' + (capture ? '1' : '0')
        if (!listeners.has(key)) return
        listeners.set(key, listeners.get(key).filter(f => f !== fn))
      },
      dispatch(type, event, capture = false) {
        const key = type + ':' + (capture ? '1' : '0')
        for (const fn of [...(listeners.get(key) || [])]) fn(event)
      },
    }
    return node
  }
  const view = mkNode('window')
  const doc = mkNode('document')
  const body = mkNode('body')
  const host = mkNode('div')
  const canvas = mkNode('canvas')
  doc.body = body
  doc.documentElement = body
  doc.defaultView = view
  doc.activeElement = canvas
  doc.createElement = (tag) => mkNode(tag)
  body.appendChild(host)
  host.appendChild(canvas)
  canvas.ownerDocument = doc
  const saved = {
    document: Object.getOwnPropertyDescriptor(globalThis, 'document'),
    getComputedStyle: Object.getOwnPropertyDescriptor(globalThis, 'getComputedStyle'),
    navigator: Object.getOwnPropertyDescriptor(globalThis, 'navigator'),
  }
  Object.defineProperty(globalThis, 'document', { configurable: true, value: doc })
  Object.defineProperty(globalThis, 'getComputedStyle', { configurable: true, value: () => ({ position: 'relative' }) })
  Object.defineProperty(globalThis, 'navigator', { configurable: true, value: { platform: 'Win32' } })
  const restore = () => {
    for (const [k, d] of Object.entries(saved)) {
      if (d) Object.defineProperty(globalThis, k, d)
      else delete globalThis[k]
    }
  }
  return { doc, canvas, restore }
}

test('doCommit fires onInputCommitted before reposition(commit) resolves', async (t) => {
  const { canvas, restore } = makeOverlayDom()
  t.after(restore)
  const order = []
  let resolveCursorRect
  let cursorCalls = 0
  const overlay = attachImeOverlay({
    canvas,
    commit: async (text) => { order.push('commit:' + text); return { success: true } },
    getCursorRaw: () => {
      cursorCalls++
      if (cursorCalls === 1) return Promise.resolve(null) // initial reposition on attach
      order.push('get_cursor_rect:start')
      return new Promise(resolve => { resolveCursorRect = () => { order.push('get_cursor_rect:end'); resolve(null) } })
    },
    onInputCommitted: (text) => order.push('input-committed:' + text),
    onCommitted: (text) => order.push('onCommitted:' + text),
  })
  t.after(() => overlay.destroy())
  await new Promise(r => setTimeout(r, 0))
  order.length = 0
  overlay.element.value = 'E1'
  overlay.element.dispatch('input', { data: 'E1', inputType: 'insertText' })
  await new Promise(r => setTimeout(r, 10))
  assert.deepEqual(order, ['commit:E1', 'input-committed:E1', 'get_cursor_rect:start'],
    'dirty notification must not wait for get_cursor_rect round trip')
  resolveCursorRect()
  await new Promise(r => setTimeout(r, 10))
  assert.deepEqual(order, ['commit:E1', 'input-committed:E1', 'get_cursor_rect:start', 'get_cursor_rect:end', 'onCommitted:E1'])
})

test('focus on #qtcanvas: plain printable keys are routed through commit and focus returns to overlay input', async (t) => {
  const { doc, canvas, restore } = makeOverlayDom()
  t.after(restore)
  const committed = []
  const inputNotified = []
  const overlay = attachImeOverlay({
    canvas,
    commit: async (text) => { committed.push(text); return { success: true } },
    onInputCommitted: (text) => inputNotified.push(text),
  })
  t.after(() => overlay.destroy())

  // Simulate focus staying on #qtcanvas (e.g. right after click before mouseup setTimeout or Qt focus steal)
  doc.activeElement = canvas
  const ev = {
    target: canvas,
    key: '7',
    keyCode: 55,
    isComposing: false,
    ctrlKey: false,
    metaKey: false,
    altKey: false,
    shiftKey: false,
    defaultPrevented: false,
    stopped: false,
    preventDefault() { this.defaultPrevented = true },
    stopPropagation() { this.stopped = true },
  }
  doc.dispatch('keydown', ev, true)
  await new Promise(r => setTimeout(r, 10))
  assert.equal(ev.defaultPrevented, true, 'printable key on canvas must be intercepted')
  assert.equal(ev.stopped, true, 'printable key on canvas must not double-fire into Qt')
  assert.equal(doc.activeElement, overlay.element, 'focus must return to the IME overlay input')
  assert.deepEqual(committed, ['7'])
  assert.deepEqual(inputNotified, ['7'])
})

test('focus on #qtcanvas: IME composing, Dead keys, shortcuts, and Escape are not hijacked by printable-key fallback', async (t) => {
  const { doc, canvas, restore } = makeOverlayDom()
  t.after(restore)
  const committed = []
  const overlay = attachImeOverlay({
    canvas,
    commit: async (text) => { committed.push(text); return { success: true } },
  })
  t.after(() => overlay.destroy())

  const cases = [
    { key: 'a', isComposing: true, keyCode: 229 },
    { key: 'Process', isComposing: false, keyCode: 229 },
    { key: 'Dead', isComposing: false, keyCode: 229 },
    { key: 'a', altKey: true, keyCode: 65 },
    { key: 'q', ctrlKey: true, keyCode: 81 },
    { key: 'Escape', isComposing: false, keyCode: 27 },
  ]
  for (const props of cases) {
    doc.activeElement = canvas
    const ev = {
      target: canvas,
      ctrlKey: false, metaKey: false, altKey: false, shiftKey: false, isComposing: false,
      defaultPrevented: false, stopped: false,
      preventDefault() { this.defaultPrevented = true },
      stopPropagation() { this.stopped = true },
      ...props,
    }
    doc.dispatch('keydown', ev, true)
    assert.equal(ev.defaultPrevented, false, JSON.stringify(props) + ' must not be hijacked')
  }
  await new Promise(r => setTimeout(r, 10))
  assert.deepEqual(committed, [])
})

test('editor-main wires onInputCommitted to send input-committed immediately', () => {
  assert.match(editorMainSrc, /onInputCommitted:\s*\(text\)\s*=>\s*\{\s*if\s*\(text\)\s*hostTransport\.send\(\{\s*__lo:\s*'lo-relay',\s*type:\s*'input-committed'\s*\}\)\s*\}/)
})

function makeKeyEvent(target, props) {
  return {
    target,
    ctrlKey: false, metaKey: false, altKey: false, shiftKey: false, isComposing: false,
    defaultPrevented: false, stopped: false,
    preventDefault() { this.defaultPrevented = true },
    stopPropagation() { this.stopped = true },
    ...props,
  }
}

test('right-click menu open on #qtcanvas: letters (Word t/x/a/l and Excel p) pass through to engine and never commit', async (t) => {
  const { doc, canvas, restore } = makeOverlayDom()
  t.after(restore)
  const committed = []
  const overlay = attachImeOverlay({
    canvas,
    commit: async (text) => { committed.push(text); return { success: true } },
  })
  t.after(() => overlay.destroy())
  await new Promise(r => setTimeout(r, 10))

  // Secondary click (button 2) opens native context menu; focus stays on #qtcanvas
  doc.activeElement = canvas
  canvas.dispatch('mousedown', { target: canvas, button: 2, ctrlKey: false, clientX: 120, clientY: 120 })
  doc.dispatch('contextmenu', { target: canvas, button: 2 }, true)
  canvas.dispatch('mouseup', { target: canvas, button: 2, ctrlKey: false, clientX: 120, clientY: 120 })
  await new Promise(r => setTimeout(r, 10))

  for (const [key, keyCode] of [['t', 84], ['x', 88], ['a', 65], ['l', 76], ['p', 80]]) {
    const ev = makeKeyEvent(canvas, { key, keyCode })
    doc.dispatch('keydown', ev, true)
    assert.equal(ev.defaultPrevented, false, `right-click menu letter '${key}' must not be intercepted`)
    assert.equal(ev.stopped, false, `right-click menu letter '${key}' must reach Qt`)
    assert.equal(doc.activeElement, canvas, `focus must stay on #qtcanvas for menu letter '${key}'`)
  }
  await new Promise(r => setTimeout(r, 10))
  assert.deepEqual(committed, [], 'no letters may be written to Word body or Excel cell while right-click menu is open')
})

test('macOS Ctrl+click context menu open on #qtcanvas: letters pass through to engine', async (t) => {
  const { doc, canvas, restore } = makeOverlayDom()
  t.after(restore)
  Object.defineProperty(globalThis, 'navigator', { configurable: true, value: { platform: 'MacIntel' } })
  const committed = []
  const overlay = attachImeOverlay({
    canvas,
    commit: async (text) => { committed.push(text); return { success: true } },
  })
  t.after(() => overlay.destroy())
  await new Promise(r => setTimeout(r, 10))

  doc.activeElement = canvas
  canvas.dispatch('mousedown', { target: canvas, button: 0, ctrlKey: true, clientX: 100, clientY: 100 })
  canvas.dispatch('mouseup', { target: canvas, button: 0, ctrlKey: true, clientX: 100, clientY: 100 })
  const ev = makeKeyEvent(canvas, { key: 'p', keyCode: 80 })
  doc.dispatch('keydown', ev, true)
  assert.equal(ev.defaultPrevented, false)
  assert.equal(doc.activeElement, canvas)
  await new Promise(r => setTimeout(r, 10))
  assert.deepEqual(committed, [])
})

test('keyboard menu (ContextMenu, Shift+F10, F10, Alt) and native dropdown/dialog on #qtcanvas: letters pass through', async (t) => {
  const { doc, canvas, restore } = makeOverlayDom()
  t.after(restore)
  const committed = []
  const overlay = attachImeOverlay({
    canvas,
    commit: async (text) => { committed.push(text); return { success: true } },
  })
  t.after(() => overlay.destroy())
  await new Promise(r => setTimeout(r, 10))

  const openers = [
    { key: 'ContextMenu', keyCode: 93 },
    { key: 'F10', keyCode: 121, shiftKey: true },
    { key: 'F10', keyCode: 121 },
    { key: 'f', keyCode: 70, altKey: true },
  ]
  for (const opener of openers) {
    overlay.element.dispatch('keydown', makeKeyEvent(overlay.element, opener))
    doc.activeElement = canvas
    const ev = makeKeyEvent(canvas, { key: 'p', keyCode: 80 })
    doc.dispatch('keydown', ev, true)
    assert.equal(ev.defaultPrevented, false, `letter after ${JSON.stringify(opener)} must not be intercepted`)
  }

  // Native dropdown / dialog after left-click handoff finishes: focus remains on #qtcanvas
  canvas.dispatch('mousedown', { target: canvas, button: 0, ctrlKey: false, clientX: 80, clientY: 80 })
  canvas.dispatch('mouseup', { target: canvas, button: 0, ctrlKey: false, clientX: 80, clientY: 80 })
  await new Promise(r => setTimeout(r, 15))
  doc.activeElement = canvas // Qt dialog/dropdown keeps or retakes canvas focus
  const dialogKey = makeKeyEvent(canvas, { key: 'p', keyCode: 80 })
  doc.dispatch('keydown', dialogKey, true)
  assert.equal(dialogKey.defaultPrevented, false, 'dialog/dropdown letter after click handoff must pass through')

  // Clicking a menu item inside an already-open right-click menu (may open a native dialog)
  canvas.dispatch('mousedown', { target: canvas, button: 2, ctrlKey: false, clientX: 90, clientY: 90 })
  canvas.dispatch('mouseup', { target: canvas, button: 2, ctrlKey: false, clientX: 90, clientY: 90 })
  canvas.dispatch('mousedown', { target: canvas, button: 0, ctrlKey: false, clientX: 110, clientY: 140 })
  doc.activeElement = canvas
  const menuItemKey = makeKeyEvent(canvas, { key: 'a', keyCode: 65 })
  doc.dispatch('keydown', menuItemKey, true)
  assert.equal(menuItemKey.defaultPrevented, false, 'left-click inside open menu must not arm printable hijack')

  await new Promise(r => setTimeout(r, 10))
  assert.deepEqual(committed, [])
})

test('a letter right after the left click that closed the right-button menu is for the document, not for the canvas', async (t) => {
  const { doc, canvas, restore } = makeOverlayDom()
  t.after(restore)
  const committed = []
  const overlay = attachImeOverlay({ canvas, commit: async (text) => { committed.push(text); return { success: true } } })
  t.after(() => overlay.destroy())
  await new Promise(r => setTimeout(r, 10))
  doc.activeElement = canvas
  for (const type of ['mousedown', 'mouseup']) canvas.dispatch(type, { target: canvas, button: 2, ctrlKey: false, clientX: 90, clientY: 90 })
  for (const type of ['mousedown', 'mouseup']) canvas.dispatch(type, { target: canvas, button: 0, ctrlKey: false, clientX: 30, clientY: 140 })
  const key = makeKeyEvent(canvas, { key: 'z', keyCode: 90 })
  doc.dispatch('keydown', key, true)
  assert.equal(key.stopped, true, 'the engine does not get it')
  assert.equal(doc.activeElement, overlay.element)
  await new Promise(r => setTimeout(r, 10))
  assert.deepEqual(committed, ['z'])
})

test('normal left-click focus handoff still intercepts rapid printable key and preserves Chinese IME composition', async (t) => {
  const { doc, canvas, restore } = makeOverlayDom()
  t.after(restore)
  const committed = []
  const inputNotified = []
  const overlay = attachImeOverlay({
    canvas,
    commit: async (text) => { committed.push(text); return { success: true } },
    onInputCommitted: (text) => inputNotified.push(text),
  })
  t.after(() => overlay.destroy())
  await new Promise(r => setTimeout(r, 10))

  // Left-click on document/cell, then type immediately before mouseup setTimeout(0) hands focus to overlay
  doc.activeElement = canvas
  canvas.dispatch('mousedown', { target: canvas, button: 0, ctrlKey: false, clientX: 120, clientY: 120 })
  const rapidKey = makeKeyEvent(canvas, { key: 'E', keyCode: 69 })
  doc.dispatch('keydown', rapidKey, true)
  assert.equal(rapidKey.defaultPrevented, true, 'rapid printable key during left-click handoff must be captured')
  assert.equal(rapidKey.stopped, true)
  assert.equal(doc.activeElement, overlay.element)
  canvas.dispatch('mouseup', { target: canvas, button: 0, ctrlKey: false, clientX: 120, clientY: 120 })
  await new Promise(r => setTimeout(r, 10))
  assert.deepEqual(committed, ['E'])
  assert.deepEqual(inputNotified, ['E'])

  // Chinese IME right after left-click: Process(229) during handoff is not turned into English; composition commits cleanly
  doc.activeElement = canvas
  canvas.dispatch('mousedown', { target: canvas, button: 0, ctrlKey: false, clientX: 130, clientY: 130 })
  const imeProcess = makeKeyEvent(canvas, { key: 'Process', keyCode: 229 })
  doc.dispatch('keydown', imeProcess, true)
  assert.equal(imeProcess.defaultPrevented, false, 'IME Process(229) during handoff must not be intercepted')
  canvas.dispatch('mouseup', { target: canvas, button: 0, ctrlKey: false, clientX: 130, clientY: 130 })
  await new Promise(r => setTimeout(r, 10))
  assert.equal(doc.activeElement, overlay.element)
  overlay.element.dispatch('compositionstart', {})
  overlay.element.dispatch('compositionend', { data: '你好' })
  await new Promise(r => setTimeout(r, 10))
  assert.deepEqual(committed, ['E', '你好'])
})

test('after right-click menu closed by Escape (without clicking body), Ctrl+S/C/V/B/Z, Backspace, Enter, and Arrows still work like 0.99.0', async (t) => {
  const { doc, canvas, restore } = makeOverlayDom()
  t.after(restore)
  let clipboardText = 'pasted'
  Object.defineProperty(globalThis, 'navigator', {
    configurable: true,
    value: {
      platform: 'Win32',
      clipboard: {
        writeText: async (text) => { clipboardText = text },
        readText: async () => clipboardText,
      },
    },
  })
  const committed = []
  const commands = []
  let enters = 0
  let saves = 0
  const overlay = attachImeOverlay({
    canvas,
    commit: async (text) => { committed.push(text); return { success: true } },
    onEnter: async () => { enters++; return { success: true } },
    onSaveRequested: () => { saves++ },
    sendCommand: async (action, params) => {
      commands.push([action, params])
      if (action === 'get_selection') return { success: true, text: '选中文字' }
      return { success: true }
    },
  })
  t.after(() => overlay.destroy())
  await new Promise(r => setTimeout(r, 10))

  // Open right-click menu on #qtcanvas, then close with Escape (focus stays on #qtcanvas)
  doc.activeElement = canvas
  canvas.dispatch('mousedown', { target: canvas, button: 2, ctrlKey: false, clientX: 120, clientY: 120 })
  doc.dispatch('contextmenu', { target: canvas, button: 2 }, true)
  canvas.dispatch('mouseup', { target: canvas, button: 2, ctrlKey: false, clientX: 120, clientY: 120 })
  const esc = makeKeyEvent(canvas, { key: 'Escape', keyCode: 27 })
  doc.dispatch('keydown', esc, true)
  assert.equal(esc.defaultPrevented, false, 'Escape on canvas still bubbles to close native menu')

  const ctrlKeys = [
    ['s', 'KeyS', 83],
    ['c', 'KeyC', 67],
    ['v', 'KeyV', 86],
    ['b', 'KeyB', 66],
    ['z', 'KeyZ', 90],
  ]
  for (const [key, code, keyCode] of ctrlKeys) {
    const ev = makeKeyEvent(canvas, { key, code, keyCode, ctrlKey: true })
    doc.dispatch('keydown', ev, true)
    assert.equal(ev.defaultPrevented, true, `Ctrl+${key.toUpperCase()} after menu+Esc must be handled by overlay`)
    assert.equal(ev.stopped, true, `Ctrl+${key.toUpperCase()} after menu+Esc must not leak letter into Qt`)
  }
  const bs = makeKeyEvent(canvas, { key: 'Backspace', keyCode: 8 })
  doc.dispatch('keydown', bs, true)
  assert.equal(bs.defaultPrevented, true, 'Backspace after menu+Esc must delete via worker')
  const ent = makeKeyEvent(canvas, { key: 'Enter', keyCode: 13 })
  doc.dispatch('keydown', ent, true)
  assert.equal(ent.defaultPrevented, true, 'Enter after menu+Esc must insert paragraph via overlay')
  const arrow = makeKeyEvent(canvas, { key: 'ArrowDown', keyCode: 40 })
  doc.dispatch('keydown', arrow, true)
  assert.equal(arrow.defaultPrevented, true, 'ArrowDown after menu+Esc must move cursor via worker')

  await new Promise(r => setTimeout(r, 20))
  assert.equal(saves, 1, 'Ctrl+S must trigger onSaveRequested')
  assert.equal(enters, 1, 'Enter must trigger onEnter')
  assert.deepEqual(committed, [], 'no shortcut letter may be committed as text')
  assert.ok(commands.some(([a, p]) => a === 'get_selection' && p.clipboard === true), 'Ctrl+C reads selection')
  assert.ok(commands.some(([a, p]) => a === 'replace_selection' && p.clipboard === true), 'Ctrl+V pastes')
  assert.ok(commands.some(([a, p]) => a === 'ui_command' && p.name === 'bold'), 'Ctrl+B toggles bold')
  assert.ok(commands.some(([a]) => a === 'undo'), 'Ctrl+Z triggers undo')
  assert.ok(commands.some(([a]) => a === 'delete_backward'), 'Backspace triggers delete_backward')
  assert.ok(commands.some(([a, p]) => a === 'move_cursor' && p.dir === 'down'), 'ArrowDown triggers move_cursor')
})

test('shortcuts and Backspace keep working after every other menu close path (Enter, mnemonic letter, F10/Alt toggle, window blur/focus)', async (t) => {
  const { doc, canvas, restore } = makeOverlayDom()
  t.after(restore)
  const committed = []
  const commands = []
  let saves = 0
  const overlay = attachImeOverlay({
    canvas,
    commit: async (text) => { committed.push(text); return { success: true } },
    onEnter: async () => ({ success: true }),
    onSaveRequested: () => { saves++ },
    sendCommand: async (action, params) => { commands.push([action, params]); return { success: true } },
  })
  t.after(() => overlay.destroy())
  await new Promise(r => setTimeout(r, 10))

  const openRightClick = () => {
    doc.activeElement = canvas
    canvas.dispatch('mousedown', { target: canvas, button: 2, ctrlKey: false, clientX: 100, clientY: 100 })
    canvas.dispatch('mouseup', { target: canvas, button: 2, ctrlKey: false, clientX: 100, clientY: 100 })
  }
  const verifyShortcutsWork = (label) => {
    const prevSaves = saves
    const prevCmds = commands.length
    const sEv = makeKeyEvent(canvas, { key: 's', code: 'KeyS', keyCode: 83, ctrlKey: true })
    doc.dispatch('keydown', sEv, true)
    assert.equal(sEv.defaultPrevented, true, `${label}: Ctrl+S must be handled`)
    assert.equal(saves, prevSaves + 1, `${label}: Ctrl+S must fire save-request`)
    const bsEv = makeKeyEvent(canvas, { key: 'Backspace', keyCode: 8 })
    doc.dispatch('keydown', bsEv, true)
    assert.equal(bsEv.defaultPrevented, true, `${label}: Backspace must be handled`)
    assert.equal(commands.length, prevCmds + 1, `${label}: Backspace must forward delete_backward`)
  }

  // 1. Right-click -> Enter selects an item
  openRightClick()
  doc.dispatch('keydown', makeKeyEvent(canvas, { key: 'Enter', keyCode: 13 }), true)
  verifyShortcutsWork('after menu+Enter')

  // 2. Right-click -> mnemonic letter selects an item (letter itself is NOT committed!)
  openRightClick()
  const pEv = makeKeyEvent(canvas, { key: 'p', keyCode: 80 })
  doc.dispatch('keydown', pEv, true)
  assert.equal(pEv.defaultPrevented, false, 'mnemonic letter in open menu must pass to Qt')
  verifyShortcutsWork('after menu+mnemonic')

  // 3. F10 opens top menu -> F10 closes it
  doc.activeElement = canvas
  doc.dispatch('keydown', makeKeyEvent(canvas, { key: 'F10', keyCode: 121 }), true)
  doc.dispatch('keydown', makeKeyEvent(canvas, { key: 'F10', keyCode: 121 }), true)
  verifyShortcutsWork('after F10 toggle')

  // 4. Alt opens top menu -> Alt closes it
  doc.activeElement = canvas
  doc.dispatch('keydown', makeKeyEvent(canvas, { key: 'Alt', keyCode: 18, altKey: true }), true)
  doc.dispatch('keydown', makeKeyEvent(canvas, { key: 'Alt', keyCode: 18, altKey: false }), true)
  verifyShortcutsWork('after Alt toggle')

  // 5. Right-click -> switch to another window and return (blur + focus)
  openRightClick()
  doc.defaultView.dispatch('blur', {})
  doc.defaultView.dispatch('focus', {})
  verifyShortcutsWork('after window blur+focus')

  await new Promise(r => setTimeout(r, 10))
  assert.deepEqual(committed, [], 'none of the menu close paths may commit stray letters')
})
