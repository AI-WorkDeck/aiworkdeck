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

test('pre-deactivation canvas key in zetaOfficeImeOverlay fires onInputCommitted so eviction saves it, while post-deactivation key is blocked', async () => {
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
    // Simulate left-click handoff armed right before switching away
    canvas.dispatchEvent(new dom.window.MouseEvent('mousedown', { button: 0, bubbles: true }))
    // Deactivate at switchWall
    overlay.setActive(false, { epoch: 2, deactivatedAtWallMs: switchWall })
    // Key pressed 2ms BEFORE switchWall still belongs to old file A and triggers onInputCommitted
    const preEv = new dom.window.KeyboardEvent('keydown', { key: 'a', bubbles: true, cancelable: true })
    Object.defineProperty(preEv, 'timeStamp', { value: (switchWall - 2) - performance.timeOrigin, configurable: true })
    canvas.dispatchEvent(preEv)
    // Wait a tick for async commit promise
    await new Promise(r => setTimeout(r, 10))
    // Key pressed 20ms AFTER switchWall must be blocked and must NOT fire onInputCommitted
    const postEv = new dom.window.KeyboardEvent('keydown', { key: 'b', bubbles: true, cancelable: true })
    Object.defineProperty(postEv, 'timeStamp', { value: (switchWall + 20) - performance.timeOrigin, configurable: true })
    canvas.dispatchEvent(postEv)
    await new Promise(r => setTimeout(r, 10))

    assert.equal(postEv.defaultPrevented, true, 'post-deactivation key must be blocked')
    assert.deepEqual(committed.filter(x => x === 'b'), [], 'post-deactivation key must never commit')
    assert.deepEqual(inputCommittedEvents.filter(x => x === 'b'), [], 'post-deactivation key must never fire onInputCommitted')
  } finally {
    overlay?.destroy()
    dom.window.close()
    globalThis.document = prevDoc
    globalThis.window = prevWin
    globalThis.getComputedStyle = prevGcs
    Object.defineProperty(globalThis, 'navigator', { value: prevNav, configurable: true })
  }
})
