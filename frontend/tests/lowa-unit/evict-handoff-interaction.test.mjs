// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Interaction tests between #2900 (save/confirm before LRU eviction, dev-board#3081)
// and #2908 (tab-switch input isolation & pre-focus handoff, dev-board#3089).
// Verifies that when eviction / final flushSave collides with tab-switch buffered or
// replaying keys, every typed key either lands & saves in its own document or explicitly
// notifies the user that it did not land, and NEVER enters another file.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'
import { JSDOM } from 'jsdom'
import * as barriers from '../../src/utils/checkpointSaveBarrier.js'
import { observeLocalContentBackend } from '../../src/utils/localContentProtocol.js'
import { createRelayExecutor } from '../../src/composables/zetaOfficeRelay.js'
import { exportHasLatestInput } from '../../src/utils/savedInputCheck.js'
import {
  createTabInputHandoff,
  nextInputSwitchEpoch,
  isInteractiveFocusOutsideEditor,
  classifyHandoffKeyEvent,
  nowWallMs,
} from '../../src/utils/editorInputHandoff.js'
import { attachImeOverlay } from '../../src/composables/zetaOfficeImeOverlay.js'

const poolSrc = readFileSync(new URL('../../src/pages/project-overview/librePool.js', import.meta.url), 'utf8')
const editorSrc = readFileSync(new URL('../../src/components/LibreOfficeEditor.vue', import.meta.url), 'utf8')
const workerSrc = readFileSync(new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url), 'utf8')

const editorBody = editorSrc.slice(editorSrc.indexOf('<script>') + 8, editorSrc.indexOf('</script>'))
  .replace(/^import OfficeNavigation .*$/m, 'const OfficeNavigation = {}')
  .replace(/^import .*$/gm, '').replace(/export default \{/, 'return {')
const poolBody = poolSrc
  .replace(/^\s*import[\s\S]*?from\s*'[^']*'\s*$/gm, '')
  .replace(/export const librePoolMethods = \{/, 'return {')

const cut = (src, from, to) => {
  const a = src.indexOf(from), b = src.indexOf(to, a)
  assert.ok(a >= 0 && b > a, from)
  return src.slice(a, b)
}
const drainSrc = cut(workerSrc, 'function drainNativeKeys()', '// Impress text editing and saving')
const editStateSrc = cut(workerSrc, 'function impressTextEditing()', '// A UNO shape reference the worker keeps')
const saveStateSrc = cut(workerSrc, 'function impressSaveStateFor()', '// Slides were added')
const endedSrc = cut(workerSrc, 'function impressEditEnded()', '// Input the engine has not applied yet')
const calcSrc = cut(workerSrc, '// A Calc cell being typed into (not yet committed)', '// What the saved bytes must hold')
const settleSrc = cut(workerSrc, 'function settleInput(', 'let nativeKeyRefreshTimer = 0;')
const kindSrc = cut(workerSrc, '  get_doc_kind(p) {', '  // housekeeping: drop the hidden anchor bookmarks.')

function makeWorker({ kind = 'writer', modified = false, cellEditing = false, insertDelayMs = 0 }) {
  const st = { kind, modified, cellEditing, written: [], savedSnapshots: [] }
  const xModel = {
    isModified() { return st.modified },
    setModified(v) { st.modified = !!v },
  }
  const env = {
    st, xModel, context: {},
    ctrl: { getFrame: () => ({ getComponentWindow: () => ({}) }), getSelection: () => null },
    css: { awt: { Toolkit: { create: () => ({ processEventsToIdle() {} }) } } },
    log() {}, errStr: e => String(e && e.message || e), post() {},
    isCalcDoc: () => st.kind === 'calc',
    isImpressDoc: () => st.kind === 'impress',
    isWriterDoc: () => st.kind === 'writer',
    nativeKeyDoc: () => st.kind === 'calc' || st.kind === 'impress',
    docKindOf: () => st.kind,
    unoCommandStatus: () => ({ enabled: st.cellEditing }),
    postNativeKeys() {},
    releaseUno() {},
  }
  vm.createContext(env)
  const w = vm.runInContext(`(() => {
    let nativeKeysPending = false, impressEditSaved = false, impressEditTyped = false, inputSinceExport = false;
    let docSeq = 1;
    ${calcSrc}
    ${drainSrc}
    ${editStateSrc}
    ${saveStateSrc}
    ${endedSrc}
    ${settleSrc}
    const EXEC = { ${kindSrc} };
    return { EXEC };
  })()`, env)
  return { st, w, insertDelayMs }
}

function makeEditorInstance({ fileId, name, kind = 'writer', active = true, cellEditing = false, insertDelayMs = 0, toasts = [] }) {
  const { st, w } = makeWorker({ kind, cellEditing, insertDelayMs })
  const fakeUni = { $emit() {}, showToast: opts => toasts.push({ fileId, ...opts }) }
  const options = new Function(
    ...Object.keys(barriers),
    'ReviewPanel', 'EditorToolbar', 'EvidenceStaleBar', 'getFileWriteUrl',
    'stampApplication', 'documentStampApplication', 'observeLocalContentBackend',
    'uni', 'setTimeout', 'exportHasLatestInput',
    'createTabInputHandoff', 'nextInputSwitchEpoch', 'isInteractiveFocusOutsideEditor',
    'classifyHandoffKeyEvent', 'nowWallMs',
    editorBody,
  )(
    ...Object.values(barriers),
    null, null, null, id => '/upload/' + id,
    async bytes => bytes, async () => null, observeLocalContentBackend,
    fakeUni, setTimeout, exportHasLatestInput,
    createTabInputHandoff, nextInputSwitchEpoch, isInteractiveFocusOutsideEditor,
    classifyHandoffKeyEvent, nowWallMs,
  )

  const subscribers = new Set()
  const emit = (m) => setTimeout(() => { for (const s of [...subscribers]) s({ __lo: 'lo-relay', ...m }) }, 0)
  // Strict FIFO queue matching the real worker thread
  let chain = Promise.resolve()
  const enqueue = (fn) => { chain = chain.then(fn, fn); return chain }
  let uploads = 0
  const transport = {
    send: (msg) => {
      if (msg.type !== 'exec') return
      enqueue(async () => {
        if (msg.action === 'insert_at_cursor') {
          if (insertDelayMs > 0) await new Promise(r => setTimeout(r, insertDelayMs))
          st.written.push(msg.params.text)
          st.modified = true
          emit({ type: 'result', reqId: msg.reqId, result: { success: true } })
          return
        }
        if (msg.action === 'insert_paragraph') {
          if (insertDelayMs > 0) await new Promise(r => setTimeout(r, insertDelayMs))
          st.written.push('\n')
          st.modified = true
          emit({ type: 'result', reqId: msg.reqId, result: { success: true } })
          return
        }
        if (msg.action === 'get_doc_kind') {
          emit({ type: 'result', reqId: msg.reqId, result: w.EXEC.get_doc_kind(msg.params || {}) })
          return
        }
        if (msg.action === 'export_document') {
          st.savedSnapshots.push(st.written.join(''))
          st.modified = false
          emit({ type: 'result', reqId: msg.reqId, result: { success: true, bytes: [1, 2, 3] } })
          return
        }
        emit({ type: 'result', reqId: msg.reqId, result: { success: true } })
      })
    },
    subscribe: (fn) => { subscribers.add(fn); return () => subscribers.delete(fn) },
  }

  const file = { id: fileId, name, fileSize: 300 * 1024 }
  const ed = {
    ready: true, file, docKind: kind, docLoadFailed: false, statusKey: 'ready',
    dirty: false, saving: false, _dirtySince: 0, active, canWrite: true, formatReadOnly: false,
    paneFocused: true, inputError: '',
    $t: (k, p) => p ? `${k}:${JSON.stringify(p)}` : k,
    $emit() {},
    $nextTick: fn => Promise.resolve().then(fn),
  }
  for (const [k, fn] of Object.entries(options.methods)) ed[k] = fn.bind(ed)
  Object.assign(ed, {
    appendLog() {}, scheduleAnchorCheck() {}, noteViewPosition() {}, scheduleAutoSave() {},
    syncFrameInert() {}, focusEditorIfSafe() {},
    uploadBytes: async () => { uploads++ },
  })
  Object.defineProperty(ed, 'loadingOverlayVisible', { get: () => false })
  ed._inputHandoff = createTabInputHandoff({ onDropped: info => ed.notifyDroppedHandoffInput(info) })
  ed.executor = createRelayExecutor(transport)
  ed.subscribeHostEvents(transport)
  return { ed, st, counts: () => ({ uploads, savedSnapshots: st.savedSnapshots.slice() }), dispose: () => ed.executor.dispose() }
}

function makePool(refs, activeFileIdLeft, toasts) {
  const fakeUni = { showToast: opts => toasts.push({ pool: true, ...opts }) }
  const methods = new Function(...Object.keys(barriers), 'isDesktopHost', 'host', 'uni', poolBody)(
    ...Object.values(barriers), () => true,
    { systemMemory: { totalBytes: 8 * 1024 ** 3, sample: () => ({ availableBytes: 1 * 1024 ** 3, commitUsedBytes: 7, commitLimitBytes: 8 }) }, chrome: { platform: 'win32' } },
    fakeUni)
  const keys = Object.keys(refs)
  const pool = {
    libreLruKeys: keys.slice(),
    libreSpares: [],
    _libreRefs: refs,
    _libreExecMap: {},
    leftFiles: keys.map(k => refs[k].file),
    rightFiles: [],
    activeFileIdLeft,
    activeFileIdRight: null,
    useLibreEditor: () => true,
    $t: (k, p) => p ? `${k}:${JSON.stringify(p)}` : k,
  }
  for (const [k, fn] of Object.entries(methods)) pool[k] = fn.bind(pool)
  return pool
}

test('eviction colliding with mid-replay tab-switch keys saves already-sent batch, drops & notifies remaining, and leaks nothing to target file', async (t) => {
  const toasts = []
  const a = makeEditorInstance({ fileId: 1, name: 'A.docx', active: true, insertDelayMs: 40, toasts })
  const c = makeEditorInstance({ fileId: 3, name: 'C.docx', active: false, toasts })
  const pool = makePool({ 'left:3': c.ed, 'left:1': a.ed }, 3, toasts)
  t.after(() => { pool.clearLibreEvictRetry('left:1'); a.dispose(); c.dispose() })

  // A has buffered two separate batches: text 'ab' + Enter + text 'cd'
  const ep = nextInputSwitchEpoch()
  a.ed._activeEpoch = ep
  a.ed._guestActiveAckedEpoch = ep
  a.ed._inputHandoff.activate({ fileId: 1, epoch: ep, armed: true })
  a.ed._inputHandoff.enqueueCommand({ type: 'text', text: 'a' })
  a.ed._inputHandoff.enqueueCommand({ type: 'text', text: 'b' })
  a.ed._inputHandoff.enqueueCommand({ type: 'enter' })
  a.ed._inputHandoff.enqueueCommand({ type: 'text', text: 'c' })
  a.ed._inputHandoff.enqueueCommand({ type: 'text', text: 'd' })

  // Start replay on A; batch 1 ('ab') enters A's worker FIFO immediately
  const handoffPromise = a.ed.completeActivationHandoff(ep)
  while (!a.ed._inputHandoff.isReplaying()) await new Promise(r => setTimeout(r, 2))

  // Switch away to C & trigger LRU eviction of A mid-replay
  a.ed.active = false
  c.ed.active = true
  const evictPromise = pool.evictLibreInstance('left:1')
  await Promise.all([handoffPromise, evictPromise])

  // Batch 1 ('ab') landed in A and was SAVED before A was evicted; 'cd' was NOT lost silently — user was notified!
  assert.equal(a.st.written.join(''), 'ab', 'only batch already in flight before switch landed in A')
  assert.deepEqual(a.counts().savedSnapshots, ['ab'], 'in-flight batch was saved to backend before eviction')
  assert.equal(pool.libreLruKeys.includes('left:1'), false, 'A evicted only after saving batch 1')
  assert.equal(c.st.written.join(''), '', 'zero keys leaked into target file C')
  assert.ok(toasts.some(x => String(x.title).includes('switchDroppedSwitched') && String(x.title).includes('cd')),
    'remaining un-replayed keys must be reported explicitly to the user: ' + JSON.stringify(toasts))
})

test('eviction colliding with un-replayed buffered keys (waiting for active-ack) drops & notifies explicitly without losing silently', async (t) => {
  const toasts = []
  const a = makeEditorInstance({ fileId: 1, name: 'A.docx', active: true, toasts })
  const c = makeEditorInstance({ fileId: 3, name: 'C.docx', active: false, toasts })
  const pool = makePool({ 'left:3': c.ed, 'left:1': a.ed }, 3, toasts)
  t.after(() => { pool.clearLibreEvictRetry('left:1'); a.dispose(); c.dispose() })

  // Keys buffered for A before active-ack ever arrived; eviction fires synchronously before active prop watcher flips
  const ep = nextInputSwitchEpoch()
  a.ed._activeEpoch = ep
  a.ed._inputHandoff.activate({ fileId: 1, epoch: ep, armed: true })
  a.ed._inputHandoff.enqueueCommand({ type: 'text', text: 'x' })
  a.ed._inputHandoff.enqueueCommand({ type: 'text', text: 'y' })

  await pool.evictLibreInstance('left:1')

  assert.equal(a.st.written.join(''), '', 'un-replayed keys did not write late into A')
  assert.equal(c.st.written.join(''), '', 'un-replayed keys did not write into C')
  assert.equal(a.ed._inputHandoff.pendingCount(), 0, 'buffered queue drained on final flush')
  assert.ok(toasts.some(x => String(x.title).includes('switchDroppedSwitched') && String(x.title).includes('xy')),
    'must explicitly notify user about un-replayed buffered keys: ' + JSON.stringify(toasts))
})

test('final flushSave on an active tab mid-replay waits for replay to finish and saves every replayed key', async (t) => {
  const toasts = []
  const a = makeEditorInstance({ fileId: 1, name: 'A.docx', active: true, insertDelayMs: 30, toasts })
  t.after(() => a.dispose())

  const ep = nextInputSwitchEpoch()
  a.ed._activeEpoch = ep
  a.ed._guestActiveAckedEpoch = ep
  a.ed._inputHandoff.activate({ fileId: 1, epoch: ep, armed: true })
  a.ed._inputHandoff.enqueueCommand({ type: 'text', text: 'hi' })
  a.ed._inputHandoff.enqueueCommand({ type: 'enter' })
  a.ed._inputHandoff.enqueueCommand({ type: 'text', text: 'ok' })

  const handoffPromise = a.ed.completeActivationHandoff(ep)
  while (!a.ed._inputHandoff.isReplaying()) await new Promise(r => setTimeout(r, 2))

  // Closing the active tab calls flushSave({ final: true }) while replay is in progress
  const saved = await a.ed.flushSave({ timeoutMs: 5000, final: true })
  await handoffPromise

  assert.equal(saved, true)
  assert.equal(a.st.written.join(''), 'hi\nok')
  assert.deepEqual(a.counts().savedSnapshots, ['hi\nok'], 'all replayed batches must be saved before flushSave returns true')
  assert.equal(toasts.length, 0, 'no dropped-key toast when every key landed and saved')
})

test('blocked eviction (open Calc cell edit) keeps A mounted and notifies user while A remains isolated from keys typed for B', async (t) => {
  const toasts = []
  const a = makeEditorInstance({ fileId: 1, name: 'Sheet.xlsx', kind: 'calc', active: false, cellEditing: true, toasts })
  const b = makeEditorInstance({ fileId: 2, name: 'Contract.docx', kind: 'writer', active: true, toasts })
  const pool = makePool({ 'left:2': b.ed, 'left:1': a.ed }, 2, toasts)
  t.after(() => { pool.clearLibreEvictRetry('left:1'); a.dispose(); b.dispose() })

  // Evicting A fails because Calc cell edit is still open -> A stays mounted in pool and user gets toast
  await pool.evictLibreInstance('left:1')
  assert.equal(pool.libreLruKeys.includes('left:1'), true, 'blocked eviction must retain A in pool')
  assert.ok(toasts.some(x => x.pool && x.title === 'editor.status.calcCellEditing'), 'eviction block toast shown')

  // Meanwhile user types into B during B's handoff -> must land in B only, never in retained A
  const epB = nextInputSwitchEpoch()
  b.ed._activeEpoch = epB
  b.ed._guestActiveAckedEpoch = epB
  b.ed._inputHandoff.activate({ fileId: 2, epoch: epB, armed: true })
  b.ed._inputHandoff.enqueueCommand({ type: 'text', text: 'forB' })
  await b.ed.completeActivationHandoff(epB)

  assert.equal(b.st.written.join(''), 'forB')
  assert.equal(a.st.written.join(''), '', 'retained A must receive zero keys typed for B')
})

test('pre-deactivation key on overlay input commits and fires onInputCommitted so eviction saves it, while post-deactivation key is blocked', async () => {
  const dom = new JSDOM('<!doctype html><div><canvas id="c"></canvas></div>', { url: 'http://127.0.0.1/' })
  const prevDoc = globalThis.document, prevWin = globalThis.window, prevGcs = globalThis.getComputedStyle, prevNav = globalThis.navigator
  globalThis.document = dom.window.document
  globalThis.window = dom.window
  globalThis.getComputedStyle = dom.window.getComputedStyle
  Object.defineProperty(globalThis, 'navigator', { value: dom.window.navigator, configurable: true })

  const committed = [], inputCommittedEvents = []
  let overlay = null
  try {
    const canvas = dom.window.document.getElementById('c')
    overlay = attachImeOverlay({
      canvas,
      commit: async (text) => { committed.push(text); return { success: true } },
      onInputCommitted: (text) => { inputCommittedEvents.push(text) },
      initialActive: true,
    })
    const switchWall = performance.timeOrigin + performance.now()
    // Deactivate at switchWall
    overlay.setActive(false, { epoch: 2, deactivatedAtWallMs: switchWall })
    // Input event timestamped 2ms BEFORE switchWall still belongs to old file A: MUST commit & fire onInputCommitted
    const preEv = new dom.window.InputEvent('input', { data: 'a', inputType: 'insertText', bubbles: true })
    Object.defineProperty(preEv, 'timeStamp', { value: (switchWall - 2) - performance.timeOrigin, configurable: true })
    overlay.element.dispatchEvent(preEv)
    await new Promise(r => setTimeout(r, 15))
    // Key pressed 20ms AFTER switchWall must be blocked and must NOT commit or fire onInputCommitted
    const postKeyEv = new dom.window.KeyboardEvent('keydown', { key: 'b', bubbles: true, cancelable: true })
    Object.defineProperty(postKeyEv, 'timeStamp', { value: (switchWall + 20) - performance.timeOrigin, configurable: true })
    canvas.dispatchEvent(postKeyEv)
    const postInputEv = new dom.window.InputEvent('input', { data: 'b', inputType: 'insertText', bubbles: true })
    Object.defineProperty(postInputEv, 'timeStamp', { value: (switchWall + 20) - performance.timeOrigin, configurable: true })
    overlay.element.dispatchEvent(postInputEv)
    await new Promise(r => setTimeout(r, 15))

    assert.deepEqual(committed, ['a'], 'pre-deactivation key must actually commit into old file A')
    assert.deepEqual(inputCommittedEvents, ['a'], 'pre-deactivation commit must fire onInputCommitted for eviction save')
    assert.equal(postKeyEv.defaultPrevented, true, 'post-deactivation key must be blocked')
  } finally {
    overlay?.destroy()
    dom.window.close()
    globalThis.document = prevDoc
    globalThis.window = prevWin
    globalThis.getComputedStyle = prevGcs
    Object.defineProperty(globalThis, 'navigator', { value: prevNav, configurable: true })
  }
})

// Reviewer counterexamples P1–P5 & P2b (PR #2921 review) + dev-board#3104 (4 close timings)
const sleep = ms => new Promise(r => setTimeout(r, ms))
const hostKey = k => ({
  key: k,
  target: { tagName: 'BODY' },
  timeStamp: performance.now(),
  prevented: false,
  preventDefault() { this.prevented = true },
  stopPropagation() {},
})
const typeHost = (ed, s) => [...s].map(k => { const e = hostKey(k); ed.handleHostPageKeyDown(e); return e.prevented })
const deadPort = { send() {}, subscribe() { return () => {} } }
const armEditor = (x, { acked = true } = {}) => {
  globalThis.STATUS_OPEN_FAILED = 'openFailed'
  const ep = nextInputSwitchEpoch()
  x.ed._activeEpoch = ep
  x.ed._transportSend = () => {}
  x.ed._backendHealthDisposed = false
  if (acked) x.ed._guestActiveAckedEpoch = ep
  else x.ed._awaitingActiveAck = true
  x.ed._inputHandoff.activate({ fileId: x.ed.file.id, epoch: ep, armed: true, activatedAtWallMs: nowWallMs() - 1 })
  return ep
}

test('P1 stalled editor: close fails, user keeps editing, subsequent typing stays armed and reported', async (t) => {
  const real = globalThis.setTimeout
  globalThis.setTimeout = (f, ms, ...r) => real(f, ms >= 1000 ? ms / 50 : ms, ...r)
  try {
    const toasts = []
    const a = makeEditorInstance({ fileId: 1, name: 'A.docx', toasts })
    t.after(() => { a.ed.stopHandoffWait(); a.dispose() })
    a.ed.executor = createRelayExecutor(deadPort)
    armEditor(a, { acked: false })

    const first = typeHost(a.ed, 'abc')
    assert.ok(first.every(Boolean), 'first batch captured while stalled')
    const saved = await a.ed.flushSave({ final: true })
    assert.equal(saved, false, 'stalled close must not report saved')
    assert.equal(a.ed._inputHandoff.getState().armed, true, 'handoff must remain armed when close fails and user keeps editing')

    const beforeCount = toasts.length
    a.ed.inputError = ''
    const second = typeHost(a.ed, 'def')
    assert.ok(second.every(Boolean), 'keys typed after continuing edit must still be captured')
    await sleep(160) // > 5000/50 = 100ms scaled HANDOFF_WAIT_MS
    const newToasts = toasts.slice(beforeCount).map(x => String(x.title))
    assert.ok(newToasts.some(x => x.includes('def')) || String(a.ed.inputError).includes('def'),
      'second batch must be reported instead of silently dropped: ' + JSON.stringify({ newToasts, inputError: a.ed.inputError }))
  } finally {
    globalThis.setTimeout = real
  }
})

test('P2 refused replay batch in flight on switch+evict shows global toast even when tab leaves foreground', async (t) => {
  const toasts = []
  const a = makeEditorInstance({ fileId: 1, name: 'A.docx', toasts })
  const c = makeEditorInstance({ fileId: 3, name: 'C.docx', active: false, toasts })
  const pool = makePool({ 'left:3': c.ed, 'left:1': a.ed }, 3, toasts)
  t.after(() => { pool.clearLibreEvictRetry?.('left:1'); a.dispose(); c.dispose() })

  const realExec = a.ed.executor.executeCommand
  a.ed.executor.executeCommand = (action, p, o) => action === 'insert_at_cursor'
    ? sleep(40).then(() => ({ success: false, message: 'protected' }))
    : realExec(action, p, o)
  const ep = armEditor(a)
  a.ed._inputHandoff.enqueueCommand({ type: 'text', text: 'lost' })
  const h = a.ed.completeActivationHandoff(ep)
  await sleep(5)
  a.ed.active = false
  a.ed.onActiveStateChanged(false)
  c.ed.active = true
  await Promise.all([h, pool.evictLibreInstance('left:1')])

  assert.ok(toasts.some(x => String(x.title).includes('switchDroppedFailed') && String(x.title).includes('lost')),
    'global toast must notify about refused batch before/during eviction: ' + JSON.stringify(toasts))
  assert.equal(c.st.written.join(''), '')
})

test('P2b refused replay batch in flight when closing active tab shows global toast', async (t) => {
  const toasts = []
  const a = makeEditorInstance({ fileId: 1, name: 'A.docx', toasts })
  t.after(() => a.dispose())

  const realExec = a.ed.executor.executeCommand
  a.ed.executor.executeCommand = (action, p, o) => action === 'insert_at_cursor'
    ? sleep(40).then(() => ({ success: false, message: 'protected' }))
    : realExec(action, p, o)
  const ep = armEditor(a)
  a.ed._inputHandoff.enqueueCommand({ type: 'text', text: 'lost' })
  a.ed.completeActivationHandoff(ep)
  const saved = await a.ed.flushSave({ final: true })

  assert.ok(!saved || toasts.some(x => String(x.title).includes('switchDroppedFailed') && String(x.title).includes('lost')),
    'closing active tab with refused replay must show global toast: ' + JSON.stringify({ saved, toasts }))
})

test('P3 paste waiting on unanswered clipboard permission caps final flushSave at 5s and keeps file open', async (t) => {
  const real = globalThis.setTimeout
  globalThis.setTimeout = (f, ms, ...r) => real(f, ms >= 1000 ? ms / 100 : ms, ...r)
  const oldNav = Object.getOwnPropertyDescriptor(globalThis, 'navigator')
  let answer = null
  Object.defineProperty(globalThis, 'navigator', {
    value: { clipboard: { readText: () => new Promise(r => { answer = r }) } },
    configurable: true,
  })
  try {
    const toasts = []
    const a = makeEditorInstance({ fileId: 1, name: 'A.docx', toasts })
    t.after(() => a.dispose())
    const ep = armEditor(a)
    a.ed._inputHandoff.enqueueCommand({ type: 'paste' })
    a.ed.completeActivationHandoff(ep)
    const saved = await Promise.race([a.ed.flushSave({ final: true }), sleep(500).then(() => 'HUNG')])
    assert.equal(saved, false, 'final flushSave must time out boundedly and refuse close instead of hanging')
    assert.equal(a.ed.latestUnsaved, true, 'must mark latestUnsaved when replay wait times out')
    answer?.('')
    await sleep(20)
  } finally {
    Object.defineProperty(globalThis, 'navigator', oldNav)
    globalThis.setTimeout = real
  }
})

test('P4 editor stalls mid-replay then user closes tab: returns false in ~5s (not 125s) and keeps file open', async (t) => {
  const real = globalThis.setTimeout
  globalThis.setTimeout = (f, ms, ...r) => real(f, ms >= 1000 ? ms / 100 : ms, ...r)
  try {
    const toasts = []
    const a = makeEditorInstance({ fileId: 1, name: 'A.docx', toasts })
    t.after(() => a.dispose())
    a.ed.executor = createRelayExecutor(deadPort)
    const ep = armEditor(a)
    for (const x of [{ type: 'text', text: 'ab' }, { type: 'enter' }, { type: 'text', text: 'cd' }]) {
      a.ed._inputHandoff.enqueueCommand(x)
    }
    a.ed.completeActivationHandoff(ep)
    const t0 = performance.now()
    const saved = await a.ed.flushSave({ final: true })
    const took = performance.now() - t0
    assert.equal(saved, false)
    assert.ok(took < 300, `bounded replay wait should finish near 50ms scaled (~5s real), got ${Math.round(took)}ms`)
    assert.equal(a.ed.latestUnsaved, true)
    assert.equal(a.ed._flushPromise, null)
  } finally {
    globalThis.setTimeout = real
  }
})

test('P5 blocked eviction via real host key path: B receives forB!! while retained A receives nothing', async (t) => {
  const toasts = []
  const a = makeEditorInstance({ fileId: 1, name: 'A.docx', toasts })
  const b = makeEditorInstance({ fileId: 2, name: 'B.docx', active: false, toasts })
  const pool = makePool({ 'left:2': b.ed, 'left:1': a.ed }, 2, toasts)
  t.after(() => {
    clearTimeout(a.ed._saveRetryTimer)
    pool.clearLibreEvictRetry?.('left:1')
    a.dispose()
    b.dispose()
  })
  armEditor(a, { acked: false })
  typeHost(a.ed, 'old')
  a.ed.dirty = true
  a.ed.uploadBytes = async () => { throw new Error('offline') }
  a.ed.active = false
  a.ed.onActiveStateChanged(false)
  b.ed.active = true
  const ep = armEditor(b)
  const ev = pool.evictLibreInstance('left:1')
  for (const k of 'forB') {
    for (const x of [a, b]) x.ed.handleHostPageKeyDown(hostKey(k))
    await sleep(3)
  }
  await ev
  await b.ed.completeActivationHandoff(ep)
  await sleep(60)
  for (const k of '!!') {
    for (const x of [a, b]) x.ed.handleHostPageKeyDown(hostKey(k))
  }
  await sleep(100)
  assert.equal(pool.libreLruKeys.includes('left:1'), true, 'A stays retained on upload failure')
  assert.equal(a.st.written.join(''), '', 'retained A must receive zero keys typed for B')
  assert.equal(b.st.written.join(''), 'forB!!', 'B must receive all keys')
})

// dev-board#3104 (E6): close active tab immediately after typing "hello" across all 4 stall timings
for (const [label, mode, delayMs] of [
  ['waiting-1000ms', 'waiting', 1000],
  ['waiting-2500ms', 'waiting', 2500],
  ['replaying-1000ms', 'replaying', 1000],
  ['replaying-2500ms', 'replaying', 2500],
]) {
  test(`dev-board#3104 E6 close active tab (${label}): hello either saves completely or notifies explicitly, zero leak`, async (t) => {
    const real = globalThis.setTimeout
    globalThis.setTimeout = (f, ms, ...r) => real(f, ms >= 200 ? ms / 20 : ms, ...r)
    try {
      const toasts = []
      const other = makeEditorInstance({ fileId: 9, name: 'Other.docx', active: false, toasts })
      const b = makeEditorInstance({
        fileId: 2,
        name: 'B.docx',
        active: true,
        insertDelayMs: mode === 'replaying' ? delayMs : 0,
        toasts,
      })
      t.after(() => { b.ed.stopHandoffWait(); b.dispose(); other.dispose() })

      const ep = armEditor(b, { acked: false })
      typeHost(b.ed, 'hello')

      let handoffPromise = null
      if (mode === 'replaying') {
        // Ack arrives after 500ms (scaled), replay starts with slow insert (1000ms or 2500ms scaled)
        b.ed._awaitingActiveAck = false
        b.ed._guestActiveAckedEpoch = ep
        handoffPromise = b.ed.completeActivationHandoff(ep)
        while (!b.ed._inputHandoff.isReplaying()) await sleep(1)
      }

      const saved = await b.ed.flushSave({ final: true })
      if (handoffPromise) await handoffPromise

      assert.equal(other.st.written.join(''), '', 'no characters may leak into another file')
      if (mode === 'waiting') {
        // Keys never entered the stalled editor before close -> dropped with explicit toast naming "hello"
        assert.equal(b.st.written.join(''), '')
        assert.ok(
          toasts.some(x => String(x.title).includes('switchDroppedSwitched') && String(x.title).includes('hello')),
          `${label}: must explicitly notify user that "hello" did not enter: ${JSON.stringify(toasts)}`,
        )
      } else {
        // Replay finished inside the 5s cap -> "hello" landed AND saved to disk before close returned true
        assert.equal(saved, true, `${label}: close flushSave should succeed after bounded replay finishes`)
        assert.equal(b.st.written.join(''), 'hello')
        assert.deepEqual(b.counts().savedSnapshots, ['hello'], `${label}: "hello" must be in the saved file`)
      }
    } finally {
      globalThis.setTimeout = real
    }
  })
}

// Buffered keys: an ordinary open or switch writes them once the document is there; after a crash the document and the
// caret they were aimed at are gone, so they are not written and the notice names them.
for (const crashed of [false, true]) {
  test(`keys typed while the document loads are ${crashed ? 'not written after a crash, and named' : 'written after an ordinary open'}`, async (t) => {
    const toasts = []
    const a = makeEditorInstance({ fileId: 1, name: 'A.docx', active: true, toasts })
    t.after(() => a.dispose())
    a.ed._engineLostKeys = crashed
    a.ed.engineDroppedText = ''
    const typeAndHandOver = async (text) => {
      const ep = nextInputSwitchEpoch()
      a.ed._activeEpoch = ep
      a.ed._guestActiveAckedEpoch = ep
      a.ed._inputHandoff.activate({ fileId: 1, epoch: ep, armed: true })
      for (const c of text) a.ed._inputHandoff.enqueueCommand({ type: 'text', text: c })
      await a.ed.completeActivationHandoff(ep)
    }
    await typeAndHandOver('qqhw')
    assert.equal(a.st.written.join(''), crashed ? '' : 'qqhw')
    assert.equal(a.ed.engineDroppedText, crashed ? 'qqhw' : '')
    assert.equal(toasts.length, 0, 'one notice, not a second one')
    await typeAndHandOver('ok') // the next ordinary switch writes again
    assert.equal(a.st.written.join(''), crashed ? 'ok' : 'qqhwok')
  })
}
