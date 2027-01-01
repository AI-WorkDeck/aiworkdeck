// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2262: the AI summary fallback may say "saved" only when a complete save covers the turn's last write.
// The editor reports its edit generation (editGen) and loaded-document session (editSession) with every save
// upload (read at export) and with every AI write receipt (command results; the doc_stream_end flush receipt).
import { loadWorkerFunctions } from '../lowa-unit/_workerFns.mjs'
const { officeFileExtension } = loadWorkerFunctions(['officeFileExtension'])
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import * as barriers from '../../src/utils/checkpointSaveBarrier.js'
import { observeLocalContentBackend, createLocalContentSave, saveLocalContent } from '../../src/utils/localContentProtocol.js'
import { createSerialQueue } from '../../src/utils/asyncSerialize.js'

const WORKER = readFileSync(new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url), 'utf8')

function sliceFunction(src, name) {
  const at = src.indexOf('\nfunction ' + name + '(')
  assert.ok(at >= 0, 'office_thread.js has no top-level function ' + name)
  let depth = 0
  for (let i = src.indexOf('{', at); i < src.length; i++) {
    if (src[i] === '{') depth++
    else if (src[i] === '}' && --depth === 0) return src.slice(at + 1, i + 1)
  }
  throw new Error('unbalanced ' + name)
}

// The real execCommand + editReceipt + agentMayWrite, with the UNO-facing helpers stubbed.
function workerHarness() {
  const posted = []
  const model = { name: 'doc-1' }
  const deps = {
    self: { crypto: { randomUUID: (() => { let n = 0; return () => 'session-' + (++n) })() } },
    formatReadOnlyModel: null, inputHeldRefuses: () => false, CANCELLED: {}, INFLIGHT: {}, post: (cmd, payload) => posted.push({ cmd, ...payload }),
    releaseRetiredParaRanges() {}, noteRedlinesMayHaveBeenRemoved() {}, setRedlineAuthor() {}, agentAuthor: () => 'AI',
    humanAuthor: 'me', AGENT_UNTRACKED_ACTIONS: new Set(), RESOLVE_REVISION_ACTIONS: new Set(),
    FINAL_TEXT_READ_ACTIONS: new Set(['get_document_text']), FINAL_TEXT_ACTIONS: new Set(), SINGLE_EDIT_ACTIONS: new Set(),
    TEXT_ONLY_CAPABLE_ACTIONS: new Set(), isWriterDoc: () => false, isImpressDoc: () => false, withModifySuspended: fn => fn(),
    keepsSpanningAnswer: () => false, runTracked: fn => fn(), bulkFinalTextPlan: () => null, runRevisionResolution: fn => fn(),
    runAgentCommandInMarginView: (_action, fn) => fn(), tableFail: message => ({ success: false, message }),
    markSlideWriteModified() {}, errStr: e => String(e), docSeq: 1,
    paintWaiting: null, mustRecordInline: () => false, wantsFinalText: () => false, refusedByLawyer: () => null, SLICED_EDITS: new Set(), runsBetweenSlices: () => true,
  }
  const EXEC = {
    stream_flush: () => ({ success: true }),
    stream_insert: () => new Promise(resolve => setTimeout(() => resolve({ success: true }), 0)),
    get_document_text: () => ({ success: true, paragraphs: [] }),
  }
  const src = 'let xModel = model, editGen = 0, editGenModel = null, editSession = "";\n' +
    ['editReceipt', 'agentMayWrite', 'execCommand'].map(n => sliceFunction(WORKER, n)).join('\n') +
    '\nreturn { execCommand, editReceipt, bumpUser() { editGen++ }, swapModel(m) { xModel = m } }'
  const api = new Function('model', 'EXEC', ...Object.keys(deps), src)(model, EXEC, ...Object.values(deps))
  const run = (action, params) => {
    const reqId = 'r' + posted.length
    api.execCommand(reqId, action, params)
    return new Promise(resolve => {
      const poll = () => { const hit = posted.find(p => p.reqId === reqId); hit ? resolve(hit.result) : setTimeout(poll, 0) }
      poll()
    })
  }
  return { ...api, run }
}

test('every AI write result carries the session and a generation that advanced past the write (async writes too)', async () => {
  const w = workerHarness()
  const before = w.editReceipt()
  const insert = await w.run('stream_insert', { text: 'x', __agent: true })
  assert.equal(insert.editSession, before.editSession)
  assert.ok(insert.editGen > before.editGen, 'the write advanced the generation')
  const flush = await w.run('stream_flush', { __agent: true })
  assert.ok(flush.editGen > insert.editGen)
  const read = await w.run('get_document_text', { __agent: true })
  assert.equal(read.editGen, flush.editGen, 'a read reports the generation without advancing it')
  const user = await w.run('stream_flush', {})
  assert.equal(user.editGen, undefined, 'only AI command results carry the receipt')
})

test('a newly loaded document gets a new edit session, so an old number never matches', async () => {
  const w = workerHarness()
  const first = await w.run('stream_flush', { __agent: true })
  w.swapModel({ name: 'reloaded' })
  const second = await w.run('stream_flush', { __agent: true })
  assert.notEqual(second.editSession, first.editSession)
})

test('export_document reads the generation before storing and returns it with the bytes', () => {
  const exportMethod = WORKER.slice(WORKER.indexOf('  export_document(p) {'), WORKER.indexOf('  // 导出当前文档为 PDF 字节'))
  let gen = 4
  const order = []
  const deps = {
    officeFileExtension, formatReadOnlyModel: null, inputHeldRefuses: () => false, IMPORT_FILTERS: {}, zetajs: { unoObject: (_types, object) => object }, css: { io: { XOutputStream: {} } },
    mkProp: (name, value) => ({ name, value }),
    xModel: { isModified: () => true, storeToURL(_url, props) {
      gen++ // an edit that is not in these bytes must not raise the reported generation
      props.find(p => p.name === 'OutputStream').value.writeBytes(new Uint8Array([1]))
    } },
    withInlineMarkupForExport: fn => fn(), withoutAiAnchors: fn => fn(), repairMoveRangeBookmarks() {}, log() {}, post() {},
    editReceipt: () => { order.push('receipt'); return { editSession: 'doc-session', editGen: gen } },
    isWriterDoc: () => true, layoutHidesChanges: () => false, standInScriptFonts: {}, statedDocx: null, exportFeatures: (p, edit) => p.officeCountedAt ? { comments: 0, at: edit.editGen } : undefined,
    // keys typed just before the save land first and belong to these bytes (0.98.0 walk C1)
    drainNativeKeys() { order.push('drain'); gen++ },
    // a text edit that an earlier export read part-way may end here and report a change: also in these bytes
    impressSaveStart() { order.push('impress'); gen++; return null }, impressSaveDone() { order.push('checked') },
  }
  const run = new Function(...Object.keys(deps), `let exportInFlight = false, saveSeq = 0; const noteAiAuthor = () => {}; return {${exportMethod}}`)(...Object.values(deps)).export_document
  const result = run({ name: 'a.docx' })
  assert.equal('officeFeatures' in result, false, 'an ordinary save does not count (dev-board#3142)')
  assert.equal(result.editSession, 'doc-session')
  assert.equal(result.editGen, 6, 'the drained keys and an ended text edit are in these bytes; the edit during storeToURL is not')
  assert.deepEqual(order, ['drain', 'impress', 'receipt', 'checked'], 'drain posted keys and settle the text edit, then read the generation, store, check')
  assert.deepEqual(run({ name: 'a.docx', officeCountedAt: {} }).officeFeatures, { comments: 0, at: 9 }, 'asked for: what the model held at this save')
})

// ---- host: LibreOfficeEditor save upload ----
const EDITOR = readFileSync(new URL('../../src/components/LibreOfficeEditor.vue', import.meta.url), 'utf8')
const editorBody = EDITOR.slice(EDITOR.indexOf('<script>') + 8, EDITOR.indexOf('</script>'))
  .replace(/^import OfficeNavigation .*$/m, 'const OfficeNavigation = {}')
  .replace(/^import .*$/gm, '').replace(/export default \{/, 'return {')

test('the save upload carries editSession and editGen next to saveSession and saveSeq', async () => {
  const urls = []
  const options = new Function(...Object.keys(barriers), 'ReviewPanel', 'EditorToolbar', 'EvidenceStaleBar', 'getFileWriteUrl',
    'stampApplication', 'documentStampApplication', 'observeLocalContentBackend', 'uni', editorBody)(...Object.values(barriers),
    null, null, null, id => '/upload/' + id, async bytes => bytes, async () => null, observeLocalContentBackend, { $emit() {} })
  const vm = { ready: true, file: { id: 7, name: 'a.docx' }, statusKey: 'ready', dirty: true, saving: false, _dirtySince: Date.now(), $t: k => k }
  for (const [k, fn] of Object.entries(options.methods)) vm[k] = fn.bind(vm)
  Object.assign(vm, {
    appendLog() {}, scheduleAnchorCheck() {}, noteViewPosition() {},
    executor: { executeCommand: async () => ({ success: true, bytes: [1, 2], editSession: 'doc-session', editGen: 12 }) },
    uploadBytes: async url => { urls.push(new URL(url, 'http://x').searchParams) },
  })
  assert.equal(await vm.saveDocument(), true)
  vm.executor.executeCommand = async () => ({ success: true, bytes: [3] }) // an editor without generations
  assert.equal(await vm.saveDocument(), true)
  assert.equal(urls[0].get('editSession'), 'doc-session')
  assert.equal(urls[0].get('editGen'), '12')
  assert.ok(urls[0].get('saveSession'))
  assert.equal(urls[0].get('saveSeq'), '1')
  assert.equal(urls[1].get('editGen'), null, 'no generation is invented when the export has none')
  assert.equal(urls[1].get('saveSeq'), '2')
})

test('the local content protocol sends the same fields as headers', async () => {
  const metadata = { url: 'http://localhost:8767/api/local-core/projects/1/files/2/content', uid: 'uid-2', actorId: '7', sha256: 'a'.repeat(64), size: 1 }
  const pending = await createLocalContentSave(metadata, new Uint8Array([1]), { editSession: 'doc-session', editGen: 9 })
  let headers
  await saveLocalContent(pending, { send: async request => { headers = request.headers; throw new Error('stop') } }).catch(() => {})
  assert.equal(headers['X-AWD-Edit-Session'], 'doc-session')
  assert.equal(headers['X-AWD-Edit-Gen'], '9')
  const plain = await createLocalContentSave(metadata, new Uint8Array([1]))
  await saveLocalContent(plain, { send: async request => { headers = request.headers; throw new Error('stop') } }).catch(() => {})
  assert.equal(headers['X-AWD-Edit-Gen'], undefined)
})

// ---- host: doc_stream_end flush receipt ----
const ACTIONS = readFileSync(new URL('../../src/pages/project-overview/agentClientActions.js', import.meta.url), 'utf8')
function streamVm(executeCommand, sent) {
  const body = ACTIONS.replace(/^import .*$/gm, '').replace(/^export function /m, 'function ')
    .replace(/export const agentClientActionMethods = \{/, 'return {')
  const methods = new Function('sendEditorResult', 'getFileDetail', 'createSerialQueue', 'uni',
    'DOC_MUTATED_EVENT', 'DOC_MUTATED_DEBOUNCE_MS', 'isDocMutatingAction', body)(
    async (...args) => { sent.push(args) }, async () => null, createSerialQueue, { showToast() {}, $emit() {} },
    'awd:doc-mutated', 0, () => true)
  const vm = { projectId: 1, libreOfficeActive: true, libreOfficeExecutor: { executeCommand },
    _docStreamTargetFileId: 'file-A', resolveLibreExecutorFileId: () => 'file-A', $t: k => k }
  for (const [k, fn] of Object.entries(methods)) vm[k] = fn.bind(vm)
  return vm
}
const settle = () => new Promise(resolve => setTimeout(resolve, 0))

test('doc_stream_end answers the backend receipt with the flush result generation', async () => {
  const sent = []
  const vm = streamVm(async cmd => cmd === 'stream_flush' ? { success: true, editSession: 'doc-session', editGen: 31 } : { success: true }, sent)
  vm._docStreamWroteAny = true
  assert.equal(await vm.handleDocStreamEnd({ status: 'finished', wrote: true, receiptId: 'rcpt-1', conversationId: 'conv-1' }), null)
  await settle()
  assert.deepEqual(sent, [['conv-1', 'rcpt-1', true, { editSession: 'doc-session', editGen: 31 }, null]])
})

test('a failed flush answers the receipt as failed, and an old backend without receiptId gets nothing', async () => {
  const sent = []
  const vm = streamVm(async cmd => cmd === 'stream_flush' ? { success: false, error: 'boom' } : { success: true }, sent)
  vm._docStreamWroteAny = true
  // the reason is the localized worker text: raw 'boom' only when it matches the UI language; this vm has no
  // UI locale, so the localized fallback for a failed flush is what the user sees and what the receipt carries
  const reason = await vm.handleDocStreamEnd({ status: 'finished', wrote: true, receiptId: 'rcpt-2', conversationId: 'conv-1' })
  assert.equal(reason, 'stream_flush 失败')
  vm._docStreamWroteAny = true
  await vm.handleDocStreamEnd({ status: 'finished', wrote: true })
  await settle()
  assert.deepEqual(sent, [['conv-1', 'rcpt-2', false, null, reason]])
})
