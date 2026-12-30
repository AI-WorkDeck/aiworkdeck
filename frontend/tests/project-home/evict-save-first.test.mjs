// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#3081: end-to-end eviction safety combining real librePool.evictLibreInstance,
// real LibreOfficeEditor.vue flushSave/settleEngineInput/runFlush, and real office_thread.js get_doc_kind.
// Release-owner rule: before an editor is evicted, either save it or positively confirm no new content;
// when state cannot be confirmed (unreadable, timeout, error), do not evict and notify the user.
import * as barriers from '../../src/utils/checkpointSaveBarrier.js'
import { observeLocalContentBackend } from '../../src/utils/localContentProtocol.js'
import { createRelayExecutor } from '../../src/composables/zetaOfficeRelay.js'
import { exportHasLatestInput } from '../../src/utils/savedInputCheck.js'
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'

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

function makeWorker({ kind, modified = false, modifiedThrows = false, inputSinceExport = false, cellEditing = false }) {
  const st = { kind, modified, modifiedThrows, cellEditing }
  const xModel = {
    isModified() { if (st.modifiedThrows) throw new Error('isModified failed'); return st.modified },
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
    let nativeKeysPending = false, impressEditSaved = false, impressEditTyped = false, inputSinceExport = ${inputSinceExport ? 'true' : 'false'};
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
  return { st, w }
}

function makeEditorAndPool({ kind, name, modified = false, modifiedThrows = false, inputSinceExport = false, cellEditing = false, settleError = null, uploadFails = false }) {
  const { st, w } = makeWorker({ kind, modified, modifiedThrows, inputSinceExport, cellEditing })
  const options = new Function(...Object.keys(barriers), 'ReviewPanel', 'EditorToolbar', 'EvidenceStaleBar', 'getFileWriteUrl',
    'stampApplication', 'documentStampApplication', 'observeLocalContentBackend', 'uni', 'setTimeout', 'exportHasLatestInput', editorBody)(
    ...Object.values(barriers), null, null, null, id => '/upload/' + id, async bytes => bytes, async () => null,
    observeLocalContentBackend, { $emit() {} }, setTimeout, exportHasLatestInput)
  const subscribers = new Set()
  const emit = (m) => setTimeout(() => { for (const s of [...subscribers]) s({ __lo: 'lo-relay', ...m }) }, 0)
  let exports = 0, uploads = 0
  const transport = {
    send: (msg) => {
      if (msg.type !== 'exec') return
      if (msg.action === 'get_doc_kind') {
        if (settleError === 'throw') throw new Error('relay send error')
        if (settleError === 'fail') return emit({ type: 'result', reqId: msg.reqId, result: { success: false, message: 'engine error' } })
        return emit({ type: 'result', reqId: msg.reqId, result: w.EXEC.get_doc_kind(msg.params || {}) })
      }
      if (msg.action === 'export_document') {
        exports++
        st.modified = false
        return emit({ type: 'result', reqId: msg.reqId, result: { success: true, bytes: [1, 2, 3] } })
      }
      emit({ type: 'result', reqId: msg.reqId, result: { success: true } })
    },
    subscribe: (fn) => { subscribers.add(fn); return () => subscribers.delete(fn) },
  }
  const file = { id: 1, name, fileSize: 300 * 1024 }
  const ed = {
    ready: true, file, docKind: kind, docLoadFailed: false, statusKey: 'ready', dirty: false, saving: false, _dirtySince: 0,
    $t: k => k, $emit() {},
  }
  for (const [k, fn] of Object.entries(options.methods)) ed[k] = fn.bind(ed)
  Object.assign(ed, {
    appendLog() {}, scheduleAnchorCheck() {}, noteViewPosition() {}, scheduleAutoSave() {},
    uploadBytes: async () => { if (uploadFails) throw new Error('upload failed'); uploads++ },
  })
  Object.defineProperty(ed, 'saveStateText', { get: () => options.computed.saveStateText.call(ed) })
  Object.defineProperty(ed, 'loadingOverlayVisible', { get: () => false })
  ed.executor = createRelayExecutor(transport)
  ed.subscribeHostEvents(transport)

  const toasts = []
  const fakeUni = { showToast: opts => toasts.push(opts) }
  const methods = new Function(...Object.keys(barriers), 'isDesktopHost', 'host', 'uni', poolBody)(
    ...Object.values(barriers), () => true,
    { systemMemory: { totalBytes: 8 * 1024 ** 3, sample: () => ({ availableBytes: 1 * 1024 ** 3, commitUsedBytes: 7, commitLimitBytes: 8 }) }, chrome: { platform: 'win32' } },
    fakeUni)
  const pool = {
    libreLruKeys: ['left:2', 'left:1'],
    libreSpares: [],
    _libreRefs: { 'left:1': ed, 'left:2': { file: { id: 2, name: 'Other.docx', fileSize: 300 * 1024 }, ready: true, flushSave: async () => true } },
    _libreExecMap: {},
    leftFiles: [file, { id: 2, name: 'Other.docx', fileSize: 300 * 1024 }],
    rightFiles: [],
    activeFileIdLeft: 2,
    activeFileIdRight: null,
    useLibreEditor: () => true,
    $t: (k, p) => p ? `${k}:${JSON.stringify(p)}` : k,
  }
  for (const [k, fn] of Object.entries(methods)) pool[k] = fn.bind(pool)
  return { pool, ed, st, toasts, counts: () => ({ exports, uploads }), cleanup: () => { pool.clearLibreEvictRetry('left:1'); ed.executor.dispose() } }
}

for (const [kind, name] of [['calc', 'Sheet.xlsx'], ['writer', 'Contract.docx'], ['impress', 'Deck.pptx']]) {
  test(`evict saves ${kind} before unloading when engine has unsaved modification despite dirty=false and inputSinceExport=false`, async (t) => {
    const h = makeEditorAndPool({ kind, name, modified: true, inputSinceExport: false })
    t.after(h.cleanup)
    await h.pool.evictLibreInstance('left:1')
    assert.deepEqual(h.counts(), { exports: 1, uploads: 1 }, `${kind}: must export and upload before evicting`)
    assert.equal(h.pool.libreLruKeys.includes('left:1'), false, `${kind}: evicted only after save succeeded`)
    assert.equal(h.toasts.length, 0)
  })

  test(`evict does NOT save or mark dirty a genuinely clean ${kind} file`, async (t) => {
    const h = makeEditorAndPool({ kind, name, modified: false, inputSinceExport: false })
    t.after(h.cleanup)
    await h.pool.evictLibreInstance('left:1')
    assert.deepEqual(h.counts(), { exports: 0, uploads: 0 }, `${kind}: clean file must not be saved again`)
    assert.equal(h.ed.dirty, false, `${kind}: clean file must not be marked dirty`)
    assert.equal(h.pool.libreLruKeys.includes('left:1'), false, `${kind}: clean file can be evicted`)
    assert.equal(h.toasts.length, 0)
  })
}

test('evict refuses to unload and notifies user once when xModel.isModified() is unreadable', async (t) => {
  const h = makeEditorAndPool({ kind: 'calc', name: 'Sheet.xlsx', modifiedThrows: true })
  t.after(h.cleanup)
  await h.pool.evictLibreInstance('left:1')
  assert.equal(h.pool.libreLruKeys.includes('left:1'), true, 'must not evict when modified state cannot be read')
  assert.equal(h.ed.latestUnsaved, true, 'editor bar marks latest unsaved')
  assert.equal(h.ed.statusKey, 'saveFailed')
  assert.equal(h.toasts.length, 1, 'user must be notified on first eviction block')
  // A second failed retry does not spam toasts
  await h.pool.evictLibreInstance('left:1')
  assert.equal(h.toasts.length, 1, 'toast is deduplicated across retries')
})

test('evict refuses to unload and notifies user when settle errors or fails', async (t) => {
  for (const settleError of ['throw', 'fail']) {
    const h = makeEditorAndPool({ kind: 'calc', name: 'Sheet.xlsx', settleError })
    t.after(h.cleanup)
    await h.pool.evictLibreInstance('left:1')
    assert.equal(h.pool.libreLruKeys.includes('left:1'), true, `${settleError}: must keep editor`)
    assert.equal(h.ed.latestUnsaved, true, `${settleError}: marks latestUnsaved`)
    assert.equal(h.toasts.length, 1, `${settleError}: user notified`)
  }
})

test('evict refuses to unload and notifies user when an unseen canvas Calc cell edit is still open', async (t) => {
  const h = makeEditorAndPool({ kind: 'calc', name: 'Sheet.xlsx', cellEditing: true })
  t.after(h.cleanup)
  await h.pool.evictLibreInstance('left:1')
  assert.equal(h.pool.libreLruKeys.includes('left:1'), true, 'open cell edit not seen typed must block eviction')
  assert.equal(h.ed.calcCellEditing, true)
  assert.equal(h.toasts.length, 1)
  assert.equal(h.toasts[0].title, 'editor.status.calcCellEditing')
})

test('evict refuses to unload and notifies user when upload fails after detecting engine modification', async (t) => {
  const h = makeEditorAndPool({ kind: 'calc', name: 'Sheet.xlsx', modified: true, uploadFails: true })
  t.after(h.cleanup)
  await h.pool.evictLibreInstance('left:1')
  assert.equal(h.counts().exports, 1)
  assert.equal(h.pool.libreLruKeys.includes('left:1'), true, 'failed upload must keep the editor')
  assert.equal(h.ed.dirty, true)
  assert.equal(h.toasts.length, 1)
})

test('final flushSave timeout marks latestUnsaved and returns false so evict does not unload', async (t) => {
  const h = makeEditorAndPool({ kind: 'calc', name: 'Sheet.xlsx', modified: false })
  t.after(h.cleanup)
  // Hang get_doc_kind beyond the short flushSave timeout budget
  h.ed.executor.executeCommand = () => new Promise(() => {})
  assert.equal(await h.ed.flushSave({ timeoutMs: 30, final: true }), false)
  assert.equal(h.ed.latestUnsaved, true)
  assert.equal(h.ed.statusKey, 'saveFailed')
})
