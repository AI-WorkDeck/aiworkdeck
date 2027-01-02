// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { loadWorkerFunctions } from './_workerFns.mjs'
const { officeFileExtension } = loadWorkerFunctions(['officeFileExtension'])
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import vm from 'node:vm'
const worker = fs.readFileSync(new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url), 'utf8')
const boot = worker.slice(worker.indexOf('function bootDoc('), worker.indexOf('// ---- probe 1:'))
const load = worker.slice(worker.indexOf('  load_document(p) {'), worker.indexOf('  // [Track E] export the current document'))
const exec = worker.slice(worker.indexOf('function execCommand('), worker.indexOf('// ---- message loop'))

function harness(kind = 'writer', appTheme) {
  const calls = [], messages = []
  let failLoad = false
  const model = { getCurrentController: () => ({}), setPropertyValue() {}, setModified() {}, close() { calls.push('close') } }
  const desktop = { loadComponentFromURL(url) { calls.push(url); return failLoad ? null : model } }
  const state = {
    performance, nativeKeysPending: false, documentGeneration: '', latestLoadAttempt: 0,
    noteTheme: (mode) => calls.push('theme:' + mode),
    self: appTheme ? { __awdAppTheme: appTheme } : {},
    paintWaiting: null, mustRecordInline: () => false, SLICED_EDITS: new Set(), runsBetweenSlices: () => true, formatReadOnlyModel: null, inputHeldRefuses: () => false, noteTyped() {}, setTimeout: () => 0, clearTimeout() {}, inputHeldModel: null, setInputHeld: () => { throw Error('nothing is held here') }, formatReadOnlyReason: '', officeFileExtension, embeddedOfficeReadOnlyReason: () => '', xModel: null, ctrl: null, context: null, desktop: null, docSeq: 0, slideShowViewState: null, humanAuthor: '', standInScriptFonts: {}, statedDocx: null,
    zetajs: { getUnoComponentContext: () => ({}) },
    css: { frame: { Desktop: { create: () => desktop } },
      ucb: { SimpleFileAccess: { create: () => ({ exists: () => false, writeFile() {} }) } },
      io: { SequenceInputStream: { createStreamFromSequence: () => ({ closeInput() {} }) } } },
    loadOfficeComponent: (...args) => desktop.loadComponentFromURL(...args),
    post: (cmd, data) => messages.push({ cmd, ...data }), log() {}, errStr: String,
    HOUSE_DEFAULT_PROFILE: {}, readConfigLocale: () => ({}), IMPORT_FILTERS: { docx: 'docx' },
    docKindOf: () => state.xModel ? kind : 'unknown', isWriterDoc: () => kind === 'writer',
    installReviewCommentInterceptor() {}, installContextMenuInterceptor() {}, ensureFullScreen() {},
    installKeyHandler() {}, installModifyListener() {}, installSelectionListener() {}, dropAiAnchors() {}, resetRevisionView() {}, paintViewFrame() {},
    mkProp: (Name, Value) => ({ Name, Value }), CANCELLED: {}, INFLIGHT: {},
    RESOLVE_REVISION_ACTIONS: new Set(), FINAL_TEXT_ACTIONS: new Set(), wantsFinalText: () => false, setRedlineAuthor() {}, AI_AUTHOR: 'QA',
    officeModelFeatures: () => null, editReceipt: () => ({ editSession: 's', editGen: 1 }), noteRedlinesMayHaveBeenRemoved() {}, isImpressDoc: () => kind === 'impress', releaseRetiredParaRanges() {}, bulkFinalTextPlan: () => null,
  }
  vm.createContext(state)
  vm.runInContext(boot + '\nconst EXEC = {' + load + ' get_ui_state(){return {success:true}}, set_app_theme(p){noteTheme(p.mode); return {success:true}}, set_host_context_menu(){return {success:true}}, set_style_profile(){return {success:true}}};\n' + exec, state)
  return { state, calls, messages, fail(value) { failLoad = value }, command(action, params) {
    if (action === 'load_document' && (params.bytes !== undefined || params.blank))
      params = { ...params, __loadAttempt: state.latestLoadAttempt + 1, documentGeneration: crypto.randomUUID() }
    state.execCommand('test', action, params); return messages.at(-1)?.result
  } }
}

test('a cold file starts its desktop without constructing a disposable blank model', () => {
  const h = harness(); h.state.bootDoc(true)
  assert.ok(h.state.desktop)
  assert.equal(h.state.xModel, null)
  assert.deepEqual(h.calls, [])
  assert.equal(h.messages.some(m => m.cmd === 'ui_ready'), false)
  assert.equal(h.command('get_ui_state').code, 'DOCUMENT_NOT_READY')
})

for (const kind of ['writer', 'calc', 'impress']) {
  test(`${kind}: first real model reveals UI, later loads do not repeat boot readiness`, () => {
    const h = harness(kind); h.state.bootDoc(true)
    assert.equal(h.command('load_document', { bytes: [1], name: 'real.docx' }).kind, kind)
    assert.equal(h.calls.some(url => url === 'private:factory/swriter'), false)
    assert.equal(h.messages.filter(m => m.cmd === 'ui_ready').length, 1)
    assert.equal(h.command('get_ui_state').success, true)
    assert.equal(h.command('load_document', { bytes: [1] }).success, true)
    assert.equal(h.messages.filter(m => m.cmd === 'ui_ready').length, 1)
  })
}

test('first-load rejection leaves UI unready and a retry can load the real file', () => {
  const h = harness(); h.state.bootDoc(true); h.fail(true)
  assert.equal(h.command('load_document', { bytes: [1] }).code, 'DOC_REJECTED')
  assert.equal(h.state.xModel, null)
  assert.equal(h.messages.some(m => m.cmd === 'ui_ready'), false)
  assert.equal(h.command('get_ui_state').code, 'DOCUMENT_NOT_READY')
  h.fail(false)
  assert.equal(h.command('load_document', { bytes: [1] }).success, true)
  assert.equal(h.messages.filter(m => m.cmd === 'ui_ready').length, 1)
})

test('a deliberate empty document and a spare retain blank Writer initialization', () => {
  const spare = harness(); spare.state.bootDoc()
  assert.deepEqual(spare.calls, ['private:factory/swriter'])
  assert.equal(spare.messages.filter(m => m.cmd === 'ui_ready').length, 1)
  const h = harness(); h.state.bootDoc(true)
  assert.equal(h.command('load_document', { bytes: [], authorName: '作者' }).empty, true)
  assert.deepEqual(h.calls, ['private:factory/swriter'])
  assert.equal(h.state.humanAuthor, '作者')
  assert.equal(h.command('load_document', { authorName: '新作者' }).success, true)
  assert.equal(h.calls.length, 1, 'author-only update must never replace an existing model')
})

test('author-only updates before first import and after rejection never construct a blank model', () => {
  const h = harness(); h.state.bootDoc(true)
  assert.equal(h.command('load_document', { authorName: 'First author' }).success, true)
  assert.equal(h.state.xModel, null)
  assert.deepEqual(h.calls, [])
  h.fail(true)
  assert.equal(h.command('load_document', { bytes: [1] }).code, 'DOC_REJECTED')
  const attempts = h.calls.length
  assert.equal(h.command('load_document', { authorName: 'Resolved author' }).success, true)
  assert.equal(h.state.xModel, null)
  assert.equal(h.calls.length, attempts)
  assert.equal(h.messages.some(m => m.cmd === 'ui_ready'), false)
})

test('engine-wide configuration is accepted before the first document', () => {
  const h = harness(); h.state.bootDoc(true)
  for (const action of ['set_app_theme', 'set_host_context_menu', 'set_style_profile'])
    assert.equal(h.command(action, {}).success, true, action)
  assert.equal(h.state.xModel, null)
  assert.deepEqual(h.calls.filter(c => !c.startsWith('theme:')), [])
})

// dev-board#2363：宿主主题在第一个文档开窗前就写进引擎，不先露 LO 默认灰底。
test('the host theme from boot is applied before the first model opens', () => {
  for (const theme of ['light', 'dark']) {
    const blank = harness('writer', theme); blank.state.bootDoc(false)
    assert.deepEqual(blank.calls.slice(0, 2), ['theme:' + theme, 'private:factory/swriter'])
    const cold = harness('writer', theme); cold.state.bootDoc(true)
    assert.deepEqual(cold.calls, ['theme:' + theme])
  }
  const none = harness(); none.state.bootDoc(true)
  assert.deepEqual(none.calls, [])
})

function startWriter() {
  const h = harness()
  h.state.bootDoc(true)
  const actions = vm.runInContext('EXEC', h.state)
  const send = params => h.state.execCommand(String(params.__loadAttempt), 'load_document', params)
  const result = attempt => h.messages.find(m => m.cmd === 'result' && m.reqId === String(attempt))?.result
  return { ...h, actions, send, result }
}

const request = n => ({ __loadAttempt: n, documentGeneration: crypto.randomUUID(), name: 'first.docx', bytes: [1], baseline: true })
const settled = () => new Promise(resolve => setImmediate(resolve))

test('generation: Writer joins baseline bytes to the original load, synchronously or asynchronously', async () => {
  const { state, actions, send, result } = startWriter()
  const a = request(1), b = request(2)
  actions.export_document = () => ({ success: true, bytes: [7] })
  send(a)
  assert.equal(result(1).documentGeneration, a.documentGeneration)
  assert.deepEqual(result(1).baselineBytes, [7])
  actions.export_document = async () => ({ success: true, bytes: [8] })
  send(b)
  assert.equal(result(2), undefined)
  assert.equal(state.documentGeneration, a.documentGeneration)
  await settled()
  assert.equal(result(2).documentGeneration, b.documentGeneration)
  assert.deepEqual(result(2).baselineBytes, [8])
  assert.equal(state.documentGeneration, b.documentGeneration)
})

test('generation: a rejected or throwing load leaves the previous generation intact', async () => {
  const { state, actions, send, result } = startWriter()
  state.documentGeneration = 'previous'
  for (const [i, fail] of [
    () => ({ success: false }), async () => ({ success: false }),
    () => { throw Error('sync') }, async () => { throw Error('async') },
  ].entries()) {
    actions.load_document = fail
    send(request(i + 1))
    await settled()
    assert.equal(result(i + 1).success, false)
    assert.equal(result(i + 1).documentGeneration, undefined)
    assert.equal(state.documentGeneration, 'previous')
  }
})

test('generation: an earlier baseline cannot activate during another load or after a switch', async () => {
  for (const oldFirst of [true, false]) {
    const { state, actions, send, result } = startWriter()
    const a = request(1), b = request(2), finish = []
    actions.export_document = () => new Promise(resolve => finish.push(() => resolve({ success: true, bytes: [1] })))
    send(a)
    send(b)
    if (!oldFirst) { finish[1](); await settled() }
    finish[0]()
    await settled()
    assert.equal(result(1).superseded, true)
    assert.equal(result(1).success, false)
    assert.equal(state.documentGeneration, oldFirst ? '' : b.documentGeneration)
    if (oldFirst) { finish[1](); await settled() }
    assert.equal(result(2).documentGeneration, b.documentGeneration)
    assert.equal(state.documentGeneration, b.documentGeneration)
  }
})

test('generation: a changed request identity cannot authorize a pending load', async () => {
  const { state, actions, send, result } = startWriter()
  const a = request(1)
  actions.export_document = async () => ({ success: true, bytes: [1] })
  send(a)
  a.documentGeneration = crypto.randomUUID()
  await settled()
  assert.equal(result(1).superseded, true)
  assert.equal(state.documentGeneration, '')
})

test('generation: a failed baseline export is reported separately from a successful load', async () => {
  const { state, actions, send, result } = startWriter()
  const a = request(1)
  actions.export_document = async () => { throw Error('compression failed') }
  send(a)
  await settled()
  assert.equal(result(1).success, true)
  assert.match(result(1).baselineError, /compression failed/)
  assert.equal(result(1).documentGeneration, a.documentGeneration)
  assert.equal(state.documentGeneration, a.documentGeneration)
})

test('generation: a newer failed request still supersedes a pending baseline', async () => {
  const { state, actions, send, result } = startWriter()
  state.documentGeneration = 'previous'
  actions.export_document = async () => ({ success: true, bytes: [1] })
  send(request(1))
  actions.load_document = () => ({ success: false })
  send(request(2))
  await settled()
  assert.equal(result(2).success, false)
  assert.equal(result(1).superseded, true)
  assert.equal(state.documentGeneration, 'previous')
})
