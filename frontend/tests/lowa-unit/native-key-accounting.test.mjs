// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// #2738: a settle (get_doc_kind {settle}) reports `changed` from `inputSinceExport`, and the host saves on it.
// F1: in Calc with no cell being edited and in Impress with no text being edited, Tab, Shift+Tab and Return only move
// the selection; they must not count as input. Characters, Backspace and Delete, and Return committing a cell edit, do.
// F2: the flag belongs to the model: a successful model swap (load_document retarget) clears it; an author-only update,
// 0 bytes and a failed swap keep it.
// The real drainNativeKeys, impressTextEditState, postNativeKeys, settleInput, get_doc_kind and load_document (with its
// retarget) from office_thread.js run in node:vm against a mock engine. OFFICE_THREAD_SOURCE=<file> runs the same
// checks on another worker source (negative control).
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import vm from 'node:vm'
import * as barriers from '../../src/utils/checkpointSaveBarrier.js'
import { observeLocalContentBackend } from '../../src/utils/localContentProtocol.js'
import { createRelayExecutor } from '../../src/composables/zetaOfficeRelay.js'

const file = process.env.OFFICE_THREAD_SOURCE || new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url)
const source = fs.readFileSync(file, 'utf8')
const cut = (from, to) => { const a = source.indexOf(from), b = source.indexOf(to, a); assert.ok(a >= 0 && b > a, from); return source.slice(a, b) }
const drainSrc = cut('function drainNativeKeys()', '// Impress text editing and saving')
const editStateSrc = cut('function impressTextEditing()', '// A UNO shape reference the worker keeps')
const saveStateSrc = cut('function impressSaveStateFor()', '// Slides were added')
const endedSrc = cut('function impressEditEnded()', '// Input the engine has not applied yet')
const calcStateSrc = cut('function calcCellEditState()', '// dev-board#2825: an explicit save')
const calcTrackSrc = cut('let calcEditInput = null;', '// LibreOffice takes input starting with =')
const calcReportSrc = cut('let calcCellEditReported = false, calcCellEditModel = null;', '// What the saved bytes must hold')
const settleSrc = cut('function settleInput(', 'let nativeKeyRefreshTimer = 0;')
const postSrc = cut('function postNativeKeys(keys) {', '// 全屏标志在引擎处理完')
const kindSrc = cut('  get_doc_kind(p) {', '  // housekeeping: drop the hidden anchor bookmarks.')
const clipSrc = cut('function calcClipboardSelection()', '// Impress 当前幻灯片')
const replaceSrc = cut('  replace_selection(p) {', '  // [verified] model-native search')
const loadSrc = cut('  load_document(p) {', '  // [Track E] export the current document')

// A model of the engine: Calc cells (a cell edit holds typed text until Return/Tab commits it) and Impress text.
function engine(kind, opts = {}) {
  const st = { kind, cellEditing: !!opts.cellEditing, textEditing: !!opts.textEditing, posted: [], applied: [] }
  const model = (k) => {
    const m = { kind: k, modified: false, isModified() { return this.modified }, setModified(v) { this.modified = !!v },
      getCurrentController() { return ctrl }, close() { m.closed = true } }
    return m
  }
  // An engine window that never had the focus throws typed keys away (dev-board#3089); a dialog of the engine in front
  // is the active top window instead.
  st.windowActive = opts.windowActive !== false
  st.dialog = opts.dialog || null
  st.fronted = 0
  const container = { isActive: () => st.windowActive, toFront() { st.fronted++; st.windowActive = true } }
  const ctrl = { getFrame: () => ({ getComponentWindow: () => ({}), getContainerWindow: () => container }) }
  st.model = model(kind)
  st.newModel = (k) => { st.cellEditing = false; return model(k) }
  const apply = (k) => {
    if (!st.windowActive) return
    st.applied.push(k.key || k.ch)
    if (!k.key && opts.refuses) return
    if (st.kind === 'calc') {
      if (!k.key) { st.cellEditing = true; return } // typed text stays in the cell edit until committed
      if (k.key === 'RETURN' || k.key === 'TAB') { if (st.cellEditing) { st.cellEditing = false; st.model.modified = true } return }
      if (k.key === 'BACKSPACE' || k.key === 'DELETE') { if (!st.cellEditing) st.model.modified = true; return }
      if (k.key === 'ESCAPE') st.cellEditing = false
      return
    }
    // impress: while text is edited the typed text lives in the edit view (the model is not marked)
    if (!k.key) st.textEditing = true
    if (k.key === 'ESCAPE') { st.textEditing = false; return }
    if (k.key === 'RETURN' && !st.textEditing) { st.textEditing = true; return } // Return on a selected shape enters its text
    // Tab with no text being edited selects the next object
  }
  const toolkit = { getActiveTopWindow: () => st.dialog || (st.windowActive ? container : null), keyPress(ev) { st.posted.push(ev) }, keyRelease() {},
    processEventsToIdle() { for (const ev of st.posted.splice(0)) apply(ev.k) } }
  return { st, ctrl, toolkit }
}

const KEYS = { RETURN: 1, TAB: 2, BACKSPACE: 3, DELETE: 4, ESCAPE: 5, LEFT: 6 }
function worker(kind, opts = {}) {
  const { st, ctrl, toolkit } = engine(kind, opts)
  const loads = opts.loads || []
  const env = {
    st, console,
    context: {},
    css: { awt: { Toolkit: { create: () => toolkit }, KeyEvent: function (o) { const key = Object.keys(KEYS).find(n => KEYS[n] === o.KeyCode); this.k = key ? { key } : { ch: o.KeyChar } }, Key: KEYS,
      KeyModifier: { SHIFT: 1 } },
      ucb: { SimpleFileAccess: { create: () => ({ exists: () => false, kill() {}, writeFile() {} }) } },
      io: { SequenceInputStream: { createStreamFromSequence: () => ({ closeInput() {} }) } } },
    Module: { resumeMainLoop() {} },
    desktop: { loadComponentFromURL: () => { const r = loads.shift(); return r ? st.newModel(r) : null } },
    IMPORT_FILTERS: {}, mkProp: (n, v) => ({ Name: n, Value: v }),
    releaseUno() {}, log() {}, errStr: e => String(e && e.message || e), post() {},
    isCalcDoc: () => st.model.kind === 'calc', isImpressDoc: () => st.model.kind === 'impress', isWriterDoc: () => false,
    nativeKeyDoc: () => st.model.kind === 'calc' || st.model.kind === 'impress',
    docKindOf: () => st.model.kind,
    unoCommandStatus: (name) => { assert.equal(name, '.uno:InsertSoftHyphen'); return opts.noStatus ? null : { enabled: st.model.kind === 'calc' ? st.cellEditing : st.textEditing } },
    noteImpressTyping() { st.noted = (st.noted || 0) + 1 }, noteCalcTyping() { st.noted = (st.noted || 0) + 1 }, scheduleNativeKeySelectionRefresh() {},
    officeFileExtension: (name) => ((String(name || '').match(/\.([A-Za-z0-9]+)$/) || [])[1] || 'docx').toLowerCase(),
    embeddedOfficeReadOnlyReason: () => '',
    loadOfficeComponent: () => { const r = loads.shift(); return r ? st.newModel(r) : null },
    installReviewCommentInterceptor() {}, installContextMenuInterceptor() {}, ensureFullScreen() {}, installKeyHandler() {},
    installSelectionListener() {}, installModifyListener() {}, paintViewFrame() {}, dropAiAnchors() {}, resetRevisionView() {},
    restoreSlideShowView() {}, bootDoc() {}, docxMissingWordDefaults: () => null, applyWordDefaults() {}, recordStatedDocx() {},
    docxHasStyles: () => true,
  }
  vm.createContext(env)
  const script = `(() => {
    let xModel = st.model, ctrl = null, keyRobot = null, nativeKeysPending = false, inputSinceExport = ${opts.input ? 'true' : 'false'};
    let impressEditSaved = false, impressEditTyped = false, impressQuietKeys = 0, humanAuthor = '', standInScriptFonts = {}, statedDocx = null, slideShowViewState = null, docSeq = 0;
    const impressTypedPages = new Set();
    let impressTypedModel = xModel, impressTypedAll = false, editGen = 0;
    let formatReadOnlyModel = null, formatReadOnlyReason = '';
    const NATIVE_TEXT_NEUTRAL_KEYS = new Set(['LEFT', 'RIGHT', 'UP', 'DOWN', 'HOME', 'END', 'PAGEUP', 'PAGEDOWN', 'ESCAPE']);
    ${calcStateSrc}
    ${calcTrackSrc}
    ${calcReportSrc}
    ${drainSrc}
    ${editStateSrc}
    ${saveStateSrc}
    ${endedSrc}
    ${settleSrc}
    ${postSrc}
    ${clipSrc}
    const activeCalcSelection = () => null, colLetterOf = c => String.fromCharCode(65 + c);
    const EXEC = {
    ${kindSrc}
    ${replaceSrc}
    ${loadSrc}
    };
    return { EXEC, postNativeKeys, noteCalcResume, dropCalcResumeElsewhere, setCtrl(c) { ctrl = c }, getCtrl: () => ctrl, editInput: () => calcEditInput, get model() { return xModel } };
  })()`
  // (byte arrays are passed as plain Arrays: a Uint8Array from this realm fails the worker's instanceof checks)
  const w = vm.runInContext(script, env)
  w.setCtrl(ctrl)
  const settle = () => w.EXEC.get_doc_kind({ settle: true })
  return { st, w, settle }
}

test('Calc, no cell being edited: Tab, Shift+Tab and Return only move the selection, changed:false', () => {
  const { st, w, settle } = worker('calc')
  w.postNativeKeys([{ key: 'TAB', ch: '\t' }])
  w.postNativeKeys([{ key: 'TAB', ch: '\t', shift: true }])
  w.postNativeKeys([{ key: 'RETURN', ch: '\r' }])
  assert.deepEqual(st.applied, ['TAB', 'TAB', 'RETURN'], 'the keys reached the engine')
  const r = settle()
  assert.equal(r.settled, true)
  assert.equal(r.changed, false)
})

test('Calc typing into a cell: changed:true', () => {
  const { w, settle } = worker('calc')
  for (const ch of 'abc') w.postNativeKeys([{ ch }])
  assert.equal(settle().changed, true)
})

test('Calc, a cell edit begun before the last save: Return commits it, changed:true', () => {
  const { st, w, settle } = worker('calc', { cellEditing: true })
  w.postNativeKeys([{ key: 'RETURN', ch: '\r' }])
  assert.equal(st.model.modified, true)
  assert.equal(settle().changed, true)
})

test('Calc Delete and Backspace with no cell edit clear the cell: changed:true', () => {
  for (const key of ['DELETE', 'BACKSPACE']) {
    const { w, settle } = worker('calc')
    w.postNativeKeys([{ key, ch: key === 'DELETE' ? '\x7f' : '\b' }])
    assert.equal(settle().changed, true, key)
  }
})

test('Impress text key: changed:true', () => {
  const { w, settle } = worker('impress', { textEditing: true })
  w.postNativeKeys([{ ch: 'H' }])
  assert.equal(settle().changed, true)
})

test('Impress Return and Tab inside a text edit insert: changed:true', () => {
  for (const key of ['RETURN', 'TAB']) {
    const { w, settle } = worker('impress', { textEditing: true })
    w.postNativeKeys([{ key, ch: key === 'RETURN' ? '\r' : '\t' }])
    assert.equal(settle().changed, true, key)
  }
})

test('Impress with no text being edited: Tab to the next object and Return on a selected shape, changed:false', () => {
  const { st, w, settle } = worker('impress')
  w.postNativeKeys([{ key: 'TAB', ch: '\t' }])
  w.postNativeKeys([{ key: 'RETURN', ch: '\r' }])
  assert.equal(st.textEditing, true, 'Return entered the shape text')
  assert.equal(settle().changed, false)
})

for (const kind of ['calc', 'impress']) {
  test(`${kind}: typing into an engine window that never had the focus activates it first, the key goes in`, () => {
    const { st, w } = worker(kind, { windowActive: false })
    assert.equal(w.postNativeKeys([{ ch: 'a' }]).success, true)
    assert.equal(w.postNativeKeys([{ ch: 'b' }]).success, true)
    assert.deepEqual(st.applied, ['a', 'b'])
    assert.equal(st.fronted, 1, 'only once, not for every key')
  })
  test(`${kind}: characters the engine did not take are answered as not written`, () => {
    const { st, w } = worker(kind, { refuses: true })
    const r = w.postNativeKeys([{ ch: 'a' }])
    assert.equal(r.success, false)
    assert.equal(r.code, 'INPUT_NOT_TAKEN')
    assert.equal(w.postNativeKeys([{ key: 'LEFT' }]).success, true, 'navigation keys are not judged')
    assert.ok(st.applied.includes('LEFT'))
  })
  test(`${kind}: an unknown edit state is not reported as lost`, () => {
    const { w } = worker(kind, { refuses: true, noStatus: true })
    assert.equal(w.postNativeKeys([{ ch: 'a' }]).success, true)
  })
  test(`${kind}: a dialog of the engine in front is not pushed behind the document`, () => {
    const { st, w } = worker(kind, { windowActive: false, dialog: {} })
    assert.equal(w.postNativeKeys([{ ch: 'a' }]).code, 'INPUT_NOT_TAKEN')
    assert.equal(st.fronted, 0)
  })
}

for (const kind of ['calc', 'impress']) {
  test(`${kind}: refused characters neither mark the file as changed nor move the place typed into last`, () => {
    const { st, w, settle } = worker(kind, { refuses: true })
    assert.equal(w.postNativeKeys([{ ch: 'a' }]).code, 'INPUT_NOT_TAKEN')
    assert.equal(st.noted, undefined)
    assert.equal(settle().changed, false)

    const earlier = worker(kind, { refuses: true, input: true }) // unsaved input from before stays unsaved
    earlier.w.postNativeKeys([{ ch: 'a' }])
    assert.equal(earlier.settle().changed, true)

    const taken = worker(kind)
    taken.w.postNativeKeys([{ ch: 'a' }])
    assert.equal(taken.st.noted, 1)
    assert.equal(taken.settle().changed, true)
  })
}

test('Impress: several refused lines are answered as not written too; written ones and a lone Return are not', () => {
  const lines = [{ ch: 'a' }, { key: 'RETURN', ch: '\r' }, { ch: 'b' }]
  assert.equal(worker('impress', { refuses: true }).w.postNativeKeys([{ ch: 'a' }, { key: 'TAB', ch: '\t' }]).code, 'INPUT_NOT_TAKEN')
  assert.equal(worker('impress').w.postNativeKeys(lines).success, true)
  assert.equal(worker('impress').w.postNativeKeys([{ key: 'TAB', ch: '\t' }]).success, true)
  assert.equal(worker('calc').w.postNativeKeys([...lines, { key: 'RETURN', ch: '\r' }]).success, true, 'Calc: a Return ends the cell edit')
})

test('a model swap (load_document retarget) after earlier input: changed:false', () => {
  const { st, w, settle } = worker('calc', { loads: ['calc'] })
  w.postNativeKeys([{ ch: 'x' }])
  const first = st.model
  const r = w.EXEC.load_document({ name: 'b.xlsx', bytes: [1, 2, 3] })
  assert.equal(r.success, true, JSON.stringify(r))
  assert.notEqual(w.model, first, 'the model was swapped')
  assert.equal(settle().changed, false)
})

test('no model swap keeps the flag: author-only update, 0 bytes, rejected file', () => {
  const cases = [
    ['author only', { authorName: 'A' }],
    ['0 bytes', { name: 'b.xlsx', bytes: [] }],
    ['rejected', { name: 'b.xlsx', bytes: [1] }],
  ]
  for (const [label, p] of cases) {
    const { st, w, settle } = worker('calc', { loads: [] })
    w.postNativeKeys([{ ch: 'x' }])
    const first = st.model
    const r = w.EXEC.load_document(p)
    if (label === 'rejected') assert.equal(r.code, 'DOC_REJECTED', JSON.stringify(r))
    if (label === '0 bytes') assert.equal(r.empty, true)
    assert.equal(w.model, first, label + ': model kept')
    assert.equal(settle().changed, true, label)
  }
})

// Release-owner checks: the real host flushSave (LibreOfficeEditor.vue, as in tests/project-home/ime-commit-dirty) on
// top of the real worker code above. The fake guest page answers get_doc_kind from the real worker; an export is
// counted and uploaded (a rewrite of the file). LIBRE_EDITOR_SOURCE=<file> swaps the component source.
const editorSource = fs.readFileSync(process.env.LIBRE_EDITOR_SOURCE || new URL('../../src/components/LibreOfficeEditor.vue', import.meta.url), 'utf8')
const editorBody = editorSource.slice(editorSource.indexOf('<script>') + 8, editorSource.indexOf('</script>'))
  .replace(/^import OfficeNavigation .*$/m, 'const OfficeNavigation = {}')
  .replace(/^import .*$/gm, '').replace(/export default \{/, 'return {')
function host(w) {
  const calls = [], uploads = [], settleResults = []
  const options = new Function(...Object.keys(barriers), 'ReviewPanel', 'EditorToolbar', 'EvidenceStaleBar', 'getFileWriteUrl',
    'stampApplication', 'documentStampApplication', 'observeLocalContentBackend', 'uni', 'setTimeout', editorBody)(...Object.values(barriers),
    null, null, null, id => '/upload/' + id, async (bytes) => bytes, async () => null, observeLocalContentBackend, { $emit() {} }, setTimeout)
  const subscribers = new Set()
  const emit = (m) => setTimeout(() => { for (const s of [...subscribers]) s({ __lo: 'lo-relay', ...m }) }, 0)
  const guest = (msg) => {
    calls.push(msg.action)
    let r
    if (msg.action === 'get_doc_kind') { r = w.EXEC.get_doc_kind(msg.params || {}); settleResults.push(r) }
    else if (msg.action === 'export_document') r = { success: true, bytes: [1, 2, 3] }
    else r = { success: true }
    emit({ type: 'result', reqId: msg.reqId, result: r })
  }
  const transport = { send: (msg) => { if (msg.type === 'exec') guest(msg) }, subscribe: (fn) => { subscribers.add(fn); return () => subscribers.delete(fn) } }
  const v = { ready: true, file: { id: 7, name: 'Book.xlsx', fileSize: 3 }, statusKey: 'ready', dirty: false, saving: false, _dirtySince: 0, $t: k => k, $emit() {} }
  for (const [k, fn] of Object.entries(options.methods)) v[k] = fn.bind(v)
  Object.defineProperty(v, 'saveStateText', { get: () => options.computed.saveStateText.call(v) })
  Object.defineProperty(v, 'loadingOverlayVisible', { get: () => false })
  Object.assign(v, { appendLog() {}, scheduleAnchorCheck() {}, uploadBytes: async (...a) => { uploads.push(a) }, noteViewPosition() {}, scheduleAutoSave() {} })
  v.executor = createRelayExecutor(transport)
  v.subscribeHostEvents(transport)
  return { v, calls, uploads, settleResults }
}
const saveCalls = c => c !== 'get_engine_heap'

test('Calc, no cell edit: Tab, Shift+Tab, Return once each, then close the tab: unchanged, not rewritten, close goes through', async () => {
  const { w } = worker('calc')
  // what tab_key and insert_paragraph do in Calc (nativeKeyDoc)
  w.postNativeKeys([{ key: 'TAB', ch: '\t' }])
  w.postNativeKeys([{ key: 'TAB', ch: '\t', shift: true }])
  w.postNativeKeys([{ key: 'RETURN', ch: '\r' }])
  const { v, calls, uploads } = host(w)
  assert.equal(await v.flushSave({ final: true }), true, 'the close is not blocked')
  assert.deepEqual(calls.filter(saveCalls), ['get_doc_kind'], 'settle only, no export')
  assert.equal(uploads.length, 0, 'the file is not rewritten')
  assert.equal(v.dirty, false)
})

test('in-place reload (load_document retarget) of an untouched file after earlier input, then close: no save', async () => {
  const { w, st } = worker('calc', { loads: ['calc'] })
  w.postNativeKeys([{ ch: 'x' }]) // typed into the model that is then discarded
  const first = st.model
  assert.equal(w.EXEC.load_document({ name: 'Book.xlsx', bytes: [1, 2, 3] }).success, true)
  assert.notEqual(w.model, first)
  const { v, calls, uploads } = host(w)
  assert.equal(await v.flushSave({ final: true }), true, 'the close is not blocked')
  assert.deepEqual(calls.filter(saveCalls), ['get_doc_kind'], 'settle only, no export')
  assert.equal(uploads.length, 0, 'the reloaded file is not rewritten')
})

test('Impress, no text edit: Return enters the shape text, then final close (endTextEdit:true): unchanged, no export', async () => {
  const { st, w } = worker('impress')
  w.postNativeKeys([{ key: 'RETURN', ch: '\r' }])
  assert.equal(st.textEditing, true, 'Return entered the shape text')
  const { v, calls, uploads, settleResults } = host(w)
  assert.equal(await v.flushSave({ final: true }), true, 'the close is not blocked')
  assert.equal(st.textEditing, false, 'the closing settle ended the text edit via Esc')
  assert.equal(settleResults.length, 1)
  assert.equal(settleResults[0].settled, true)
  assert.equal(settleResults[0].changed, false, 'non-editing Return must not be promoted to an edit on closing Esc')
  assert.equal(st.model.modified, false, 'impressEditEnded/reportImpressChange must not mark the model modified')
  assert.deepEqual(calls.filter(saveCalls), ['get_doc_kind'], 'settle only, no export')
  assert.equal(uploads.length, 0, 'the file is not rewritten')
  assert.equal(v.dirty, false)
})

// The retry link committed the cell being typed into: typing on must go on with its text, not replace what was saved.
// view data: zoom; active sheet; tab bar; then a sheet each, starting with the cursor's column/row.
function afterRetry(text, content, percent, before) {
  const opts = {}, { st, w } = worker('calc', opts)
  const at = { format: percent ? 11 : 0, place: '$Sheet.$B$3', view: '100/60/0;0;tw:270;1/2/0/0/0/0/2/0/0/0/0', content }
  w.setCtrl({
    getFrame: () => ({ getComponentWindow: () => ({}), getContainerWindow: () => ({ isActive: () => true }) }),
    getViewData: () => at.view, getSelection: () => ({ getPropertyValue: () => at.place }),
    getActiveSheet: () => ({ getCellByPosition: (col, row) => { assert.deepEqual([col, row], at.view.split(';')[3].split('/').slice(0, 2).map(Number)); return { getFormula: () => at.content, getPropertyValue: () => at.format, setPropertyValue: (n, key) => { assert.equal(n, 'NumberFormat'); at.format = key } } } }),
  })
  w.model.getNumberFormats = () => ({ getByKey: key => ({ getPropertyValue: () => key ? 129 : 17 }) })
  w.noteCalcResume(text, before)
  const type = (...keys) => { st.applied.length = 0; const r = w.postNativeKeys(keys.map(k => k.length > 1 ? { key: k } : { ch: k })); return [st.applied.join(' '), r.code] }
  return { st, w, at, opts, type }
}
test('Calc, typing on after the retry link: the text typed before goes in front, once, as it was typed', () => {
  const a = afterRetry('1.0', '1')
  assert.deepEqual(a.type('5'), ['1 . 0 5', undefined])
  assert.deepEqual(a.type('6'), ['6', undefined])
  assert.deepEqual(afterRetry('abc', 'abc').type('BACKSPACE'), ['a b c BACKSPACE', undefined])
})
test('Calc, typing on after the retry link in a cell the commit made a percent cell: the % the engine adds is taken out', () => {
  const typed = (...a) => { const t = afterRetry(...a), all = [], push = t.st.applied.push; t.st.applied.push = function (k) { all.push(k); return push.call(this, k) }; t.type('0'); return all.join(' ') }
  assert.equal(typed('5%', '5%', true, { percent: false, format: 0 }), '5 % DELETE 0')
  assert.equal(typed('5%', '5%', true, { percent: true, format: 11 }), '5 % 0') // it was one before: typed in one go it ends the same
  assert.equal(typed('5', '5%', true, { percent: true, format: 11 }), '5 0')
  const a = afterRetry('5%', '5%', true, { percent: false, format: 0 })
  a.opts.refuses = true
  assert.equal(a.type('0')[1], 'INPUT_NOT_TAKEN')
  assert.ok(!a.st.applied.includes('DELETE'), 'no Delete on a closed cell: it would clear it')
  a.opts.refuses = false
  assert.equal(a.type('0')[1], undefined)
  assert.equal(a.st.applied.join(' '), '5 % DELETE 0')
})
test('Calc, the retry link pressed again in such a cell: the engine\'s % is taken out once more', () => {
  const a = afterRetry('5%', '5%', true, { percent: false, format: 0 })
  a.type('0')
  assert.equal(a.w.editInput().text + ' ' + a.w.editInput().plain, '5%0 0')
  a.type('RETURN'); a.at.content = '5%0'
  a.w.noteCalcResume('5%0', { percent: true, format: 11 }, 0)
  a.type('7')
  assert.equal(a.w.editInput().text, '5%07')
  assert.equal(a.st.applied.join(' '), '5 % 0 DELETE 7')
  a.type('RETURN', 'x')
  assert.equal(a.w.editInput().plain, null, 'not carried into the next cell')
})
test('Calc, the typed % taken back after the retry link: the cell has its old number format again, Esc brings 50% back', () => {
  const start = () => afterRetry('50%', '50%', true, { percent: false, format: 0 })
  let a = start(); a.type('5'); assert.equal(a.at.format, 11, 'the % is still there')
  a = start(); a.type('BACKSPACE'); assert.equal(a.at.format, 0); assert.equal(a.w.editInput().text, '50')
  a.type('ESCAPE'); assert.equal(a.at.format, 11)
  a = start(); a.type('BACKSPACE'); a.type('RETURN'); assert.equal(a.at.format, 0)
  a = afterRetry('50%', '50%', true, { percent: true, format: 11 }); a.type('BACKSPACE'); assert.equal(a.at.format, 11, 'a percent cell before: left as it is')
})
test('Calc, after the retry link: a first letter the engine refuses does not lose the text typed before', () => {
  const a = afterRetry('abc', 'abc')
  a.opts.refuses = true
  assert.equal(a.type('d')[1], 'INPUT_NOT_TAKEN')
  a.opts.refuses = false
  assert.deepEqual(a.type('e'), ['a b c e', undefined])
})
test('Calc, a paste right after the retry link goes on in the cell; several rows or columns are refused, once', () => {
  const paste = (a, text) => { a.st.applied.length = 0; const r = a.w.EXEC.replace_selection({ text, clipboard: true }); return [a.st.applied.join(' '), r.code || r.success] }
  const ready = () => { const a = afterRetry('abc', 'abc'), cells = []
    a.w.EXEC.sheet_write_cells = args => { cells.push(args.rows); return { success: true } }
    a.w.model.getSheets = () => ({ getByIndex: () => ({ getName: () => 'Sheet' }) })
    const sel = a.w.getCtrl().getSelection
    a.w.getCtrl().getSelection = () => Object.assign(sel(), { getRangeAddress: () => ({ Sheet: 0, StartColumn: 1, EndColumn: 1, StartRow: 2, EndRow: 2 }) })
    return Object.assign(a, { cells }) }
  let a = ready()
  assert.deepEqual(paste(a, 'de\n'), ['a b c d e', true]); assert.equal(a.cells.length, 0)
  for (const text of ['x\ty', 'x\ny']) {
    a = ready()
    assert.deepEqual(paste(a, text), ['', 'INPUT_NOT_TAKEN']); assert.equal(a.cells.length, 0)
    assert.deepEqual(paste(a, text), ['', true]); assert.equal(a.cells.length, 1)
  }
  a = ready(); a.at.content = 'x'
  assert.deepEqual(paste(a, 'de'), ['', true]); assert.equal(a.cells.length, 1)
})
test('Calc, after the retry link: another key, another cell, other content or a cell being edited starts as always', () => {
  const other = [(a) => a.type('LEFT'), (a) => { a.at.place = '$Sheet.$D$6'; a.at.view = a.at.view.replace('1/2', '3/5') },
    (a) => { a.at.content = 'x' }, (a) => { a.st.cellEditing = true },
    (a) => { const was = a.at.place; a.at.place = '$Sheet.$D$6'; a.w.dropCalcResumeElsewhere(); a.at.place = was }]
  for (const change of other) { const a = afterRetry('abc', 'abc'); change(a); assert.deepEqual(a.type('d'), ['d', undefined], String(change)) }
})
