// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2775 plan B: the open-time text check. The engine exports the file it just opened (the baseline), the host
// puts back what it reworded for the engine, runs the same file check as a save, and the backend compares it with the
// file on disk. A save waits for that answer; anything but a definite answer is 'none', never 'clean'.
import * as barriers from '../../src/utils/checkpointSaveBarrier.js'
import { observeLocalContentBackend, createLocalContentSave, saveLocalContent } from '../../src/utils/localContentProtocol.js'
import { createRelayExecutor } from '../../src/composables/zetaOfficeRelay.js'
import { withEngineShape } from '../../src/utils/docxEngineShape.js'
import { INVALID_DOCX, refusedWithCopy } from '../../src/utils/docxSaveGuard.js'
import { docx } from '../lowa-e2e/fixtures/untouched-text-docx.mjs'
import { test, afterEach, mock } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import JSZip from 'jszip'

const source = readFileSync(new URL('../../src/components/LibreOfficeEditor.vue', import.meta.url), 'utf8')
const body = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>'))
  .replace(/^import OfficeNavigation .*$/m, 'const OfficeNavigation = {}')
  .replace(/^import .*$/gm, '').replace(/export default \{/, 'return {')
const options = new Function(...Object.keys(barriers), 'ReviewPanel', 'EditorToolbar', 'EvidenceStaleBar', 'getFileWriteUrl', 'getFileBytesUrl',
  'getCloudWriteHeaders', 'stampApplication', 'documentStampApplication', 'observeLocalContentBackend', 'uni', body)(...Object.values(barriers),
  null, null, null, id => '/api/files/' + id + '/upload', id => '/download/' + id, async () => ({}),
  async (bytes) => bytes, async () => null, observeLocalContentBackend, { $emit() {}, $on() {}, $off() {} })

const W = 'http://schemas.openxmlformats.org/wordprocessingml/2006/main'
const GOOD = `<w:document xmlns:w="${W}"><w:body><w:p><w:r><w:t>1. The buyer pays 100.</w:t></w:r></w:p></w:body></w:document>`
const BROKEN = GOOD.replace('</w:document>', '')
async function pack(xml) {
  const zip = new JSZip()
  zip.file('[Content_Types].xml', '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="xml" ContentType="application/xml"/><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/></Types>')
  zip.file('word/document.xml', xml)
  return zip.generateAsync({ type: 'uint8array' })
}
const SHA = 'c'.repeat(64)
const deferred = () => { let resolve; const promise = new Promise(r => { resolve = r }); return { promise, resolve } }

const live = []
afterEach(() => { for (const vm of live.splice(0)) { vm._backendHealthDisposed = true; clearTimeout(vm._saveRetryTimer); clearTimeout(vm._saveTimer); vm.executor?.dispose?.() } })

function makeVm({ upload = () => JSON.stringify({ code: 0 }) } = {}) {
  let receive
  const executor = createRelayExecutor({ subscribe: fn => { receive = fn; return () => {} }, send: async msg => {
    const result = msg.action === 'get_doc_kind' ? { success: true, kind: 'writer', settled: true }
      : msg.action === 'export_document' ? { success: true, bytes: await pack(GOOD) } : { success: true }
    queueMicrotask(() => receive({ __lo: 'lo-relay', type: 'result', reqId: msg.reqId, result }))
  } })
  const uploads = []
  const vm = {
    ready: true, active: true, file: { id: 7, name: '合同.docx', fileType: 'docx' }, projectId: 3, statusKey: 'ready',
    dirty: true, saving: false, _dirtySince: Date.now(), $t: (k, p) => p ? k + JSON.stringify(p) : k, executor,
    inputError: '', diskConflictCopyName: '', textLossCopyName: '', textLossDifferences: [], diskConflictNotKept: false, localSaveReason: null,
    openNotice: null, openNoticeClosed: false, waitingVerdict: false, revisionsNotShown: false,
  }
  for (const [k, fn] of Object.entries(options.methods)) vm[k] = fn.bind(vm)
  Object.assign(vm, { appendLog() {}, scheduleAnchorCheck() {}, noteViewPosition() {}, $emit() {},
    uploadBytes: async (url) => { uploads.push(url); return upload() } })
  vm._diskBase = { fileId: 7, sha: 'a'.repeat(64) }
  live.push(vm)
  return { vm, uploads }
}
const lines = vm => options.computed.openNoticeLines.call({ ...vm, openNoticeHoldsCopy: options.computed.openNoticeHoldsCopy.call(vm) })
const bar = vm => options.computed.saveStateText.call(vm)

// ---- the verdict

test('a clean or lossy answer is taken as it is; the request goes to text-baseline with the sha of the downloaded bytes', async () => {
  const { vm } = makeVm()
  const asked = []
  vm.postBaseline = async (url, bytes, name) => { asked.push({ url, size: bytes.length, name }); return { code: 0, data: { verdict: 'lossy', kinds: ['picture', 'comment', 'weird'], examples: ['a', 'b', 'c', 'd'] } } }
  const res = { via: 'file', baselineBytes: await pack(GOOD) }
  const v = await vm.checkBaseline(res, { fileId: 7, name: '合同.docx', shaOfDisk: Promise.resolve(SHA) })
  assert.deepEqual(asked, [{ url: '/api/files/7/text-baseline?sha=' + SHA, size: res.baselineBytes.length, name: '合同.docx' }])
  assert.equal(v.verdict, 'lossy'); assert.deepEqual(v.kinds, ['picture', 'comment'], 'kinds the editor cannot name are dropped')
  assert.equal(v.sha, SHA); assert.equal(v.examples.length, 3)
  vm.postBaseline = async () => ({ verdict: 'clean', kinds: ['text'] })
  const clean = await vm.checkBaseline(res, { fileId: 7, shaOfDisk: SHA })
  assert.deepEqual([clean.verdict, clean.kinds, clean.sha], ['clean', [], SHA])
})

test('anything but a definite answer is none, never clean', async () => {
  const { vm } = makeVm()
  const res = { via: 'file', baselineBytes: await pack(GOOD) }
  const cases = [
    ['no sha of the file on disk', res, null, async () => ({ verdict: 'clean' })],
    ['the sha could not be read', res, Promise.reject(new Error('read')), async () => ({ verdict: 'clean' })],
    ['opened as a stream', { ...res, via: 'stream' }, SHA, async () => ({ verdict: 'clean' })],
    ['no baseline taken', { via: 'file', baselineError: 'baseline export failed' }, SHA, async () => ({ verdict: 'clean' })],
    ['the request fails (409 DISK_CHANGED, timeout, network)', res, SHA, async () => { throw new Error('text baseline HTTP 409') }],
    ['an answer the editor does not know', res, SHA, async () => ({ verdict: 'maybe' })],
    ['no answer', res, SHA, async () => null],
  ]
  for (const [name, r, sha, post] of cases) {
    vm.postBaseline = post
    assert.equal((await vm.checkBaseline(r, { fileId: 7, shaOfDisk: sha })).verdict, 'none', name)
  }
})

test('a password-protected file is unchecked; a file that is no Word file has no check at all', async () => {
  const { vm } = makeVm()
  vm.checkBaseline = () => { throw new Error('never asked') }
  const entry = vm.startBaselineVerdict('unchecked', { fileId: 7, diskShaP: Promise.resolve(SHA) })
  assert.deepEqual(await entry.promise, { verdict: 'unchecked', kinds: [], sha: SHA })
  assert.equal(vm.startBaselineVerdict(null, { fileId: 7 }), null)
  assert.deepEqual(await vm.awaitBaselineVerdict(7), { entry: null, verdict: null })
})

test('the verdict is shown only for the file it belongs to', async () => {
  const { vm } = makeVm()
  const later = deferred()
  vm.checkBaseline = () => later.promise
  vm.startBaselineVerdict({ via: 'file' }, { fileId: 7 })
  vm.file = { id: 9, name: 'other.docx', fileType: 'docx' }
  later.resolve({ verdict: 'lossy', kinds: ['text'], sha: SHA })
  await vm._baselineVerdict.promise
  assert.equal(vm.openNotice, null)
})

// ---- the save gate (B2)

test('a save waits for the check: the bar says the file is being checked, then the upload names the verdict', async () => {
  const { vm, uploads } = makeVm()
  const later = deferred()
  vm.checkBaseline = () => later.promise
  vm.startBaselineVerdict({ via: 'file' }, { fileId: 7 })
  vm.dirty = false; vm._dirtySince = 0
  const saving = vm.saveDocument()
  await new Promise(r => setTimeout(r, 10))
  assert.equal(vm.waitingVerdict, true); assert.equal(vm.dirty, true, 'marked unsaved while waiting')
  assert.equal(bar(vm), 'editor.status.checkingFile')
  assert.equal(uploads.length, 0, 'nothing is exported or uploaded before the answer')
  later.resolve({ verdict: 'clean', kinds: [], sha: SHA })
  assert.equal(await saving, true)
  assert.equal(vm.waitingVerdict, false)
  assert.equal(uploads.length, 1)
  assert.match(uploads[0], new RegExp('&textBaseline=clean&baselineSha=' + SHA + '$'))
  assert.equal(await vm.saveDocument(), true, 'the settled verdict is used again without waiting')
  assert.match(uploads[1], /&textBaseline=clean&/)
})

test('a lossy or none verdict is passed on as it is; no check, no parameter', async () => {
  for (const verdict of ['lossy', 'none', 'unchecked']) {
    const { vm, uploads } = makeVm()
    vm._baselineVerdict = { fileId: 7, settled: { verdict, kinds: [], sha: verdict === 'none' ? null : SHA } }
    assert.equal(await vm.saveDocument(), true)
    assert.match(uploads[0], new RegExp('&textBaseline=' + verdict + (verdict === 'none' ? '$' : '&baselineSha=')))
  }
  const { vm, uploads } = makeVm()
  vm._baselineVerdict = null
  assert.equal(await vm.saveDocument(), true)
  assert.doesNotMatch(uploads[0], /textBaseline|baselineSha/)
})

test('an edited formula the engine could not read in full goes to a copy, on a clean verdict too', async () => {
  for (const [formulasLost, mode] of [[true, 'lossy'], [undefined, 'clean']]) {
    const { vm, uploads } = makeVm(), run = vm.executor.executeCommand
    vm.executor.executeCommand = async (action, ...rest) => ({ ...await run(action, ...rest), ...(action === 'export_document' ? { formulasLost } : {}) })
    vm._baselineVerdict = { fileId: 7, settled: { verdict: 'clean', kinds: [], sha: SHA }, promise: Promise.resolve({ verdict: 'clean', kinds: [], sha: SHA }) }
    await vm.saveDocument()
    assert.equal(uploads.length, 1); assert.ok(uploads[0].includes('textBaseline=' + mode), uploads[0])
  }
})

test('a later save, Cmd+S or a close joins the waiting save instead of overtaking it', async () => {
  const { vm, uploads } = makeVm()
  const later = deferred()
  vm._baselineVerdict = { fileId: 7, settled: null, promise: later.promise }
  vm.settleEngineInput = async () => true
  vm.waitImeCommitted = async () => true
  const first = vm.saveDocument()
  await new Promise(r => setTimeout(r, 10))
  const flushed = vm.flushSave({ final: true })
  await new Promise(r => setTimeout(r, 10))
  assert.equal(uploads.length, 0)
  later.resolve({ verdict: 'clean', kinds: [], sha: SHA })
  assert.equal(await first, true)
  assert.equal(await flushed, true)
  assert.equal(uploads.every(url => /textBaseline=clean/.test(url)), true)
  assert.equal(vm.dirty, false)
})

test('the file changes while the save waits: nothing is uploaded', async () => {
  const { vm, uploads } = makeVm()
  const later = deferred()
  vm._baselineVerdict = { fileId: 7, settled: null, promise: later.promise }
  const saving = vm.saveDocument()
  await new Promise(r => setTimeout(r, 10))
  vm.file = { id: 9, name: 'other.docx', fileType: 'docx' }
  later.resolve({ verdict: 'clean', kinds: [], sha: SHA })
  assert.equal(await saving, false)
  assert.equal(uploads.length, 0)
})

test('the gate never waits longer than 65 s and then saves as none', async () => {
  const { vm } = makeVm()
  mock.timers.enable({ apis: ['setTimeout'] })
  try {
    vm._baselineVerdict = { fileId: 7, settled: null, promise: new Promise(() => {}) }
    const waiting = vm.awaitBaselineVerdict(7)
    mock.timers.tick(64999)
    assert.equal(vm.waitingVerdict, true)
    mock.timers.tick(1)
    const { verdict } = await waiting
    assert.deepEqual(verdict, { verdict: 'none', kinds: [], sha: null })
    assert.equal(vm.waitingVerdict, false)
  } finally { mock.timers.reset() }
})

// ---- the one notice (B10) and the copy message (B11)

test('the open notice: only the check, only #3136, both, clean, closed, picture', () => {
  const { vm } = makeVm()
  assert.deepEqual(lines(vm), [], 'nothing to say')
  vm.revisionsNotShown = true
  assert.deepEqual(lines(vm), ['editor.revisionsNotShown'], '#3136 alone keeps its own sentence')
  vm.revisionsNotShown = false
  vm.openNotice = { kinds: ['text', 'picture'], copyName: '' }
  assert.deepEqual(lines(vm), ['editor.openLoss.kinds{"kinds":"editor.openLoss.kind.texteditor.openLoss.joinereditor.openLoss.kind.picture"}',
    'editor.openLoss.originalKept'])
  vm.revisionsNotShown = true
  assert.deepEqual(lines(vm), ['editor.openLoss.kinds{"kinds":"editor.openLoss.kind.texteditor.openLoss.joinereditor.openLoss.kind.picture"}',
    'editor.openLoss.deletedMayShow', 'editor.openLoss.originalKept'], 'both: one notice, not two')
  vm.revisionsNotShown = false
  vm.openNotice = { kinds: ['revision'], copyName: '' }
  assert.equal(lines(vm).includes('editor.openLoss.deletedMayShow'), true)
  vm.openNotice = null
  assert.deepEqual(lines(vm), [], 'clean: nothing')
  vm.openNotice = { kinds: ['comment'], copyName: '' }; vm.revisionsNotShown = true
  vm.closeOpenNotice()
  assert.deepEqual(lines(vm), [], 'closed for this load')
  assert.equal(vm.revisionsNotShown, false)
})

test('a save kept in a copy is named inside the open notice, and cleared by a later save to the file itself', async () => {
  let answer = JSON.stringify({ code: 0, textLoss: { first: true, copy: { fileId: 8, name: '合同 (副本).docx' }, differences: [] } })
  const { vm } = makeVm({ upload: () => answer })
  vm.openNotice = { kinds: ['link'], copyName: '' }
  vm._baselineVerdict = { fileId: 7, settled: { verdict: 'lossy', kinds: ['link'], sha: SHA } }
  assert.equal(await vm.saveDocument(), false)
  assert.equal(options.computed.openNoticeHoldsCopy.call(vm), true, 'the separate copy banner is held back')
  assert.equal(lines(vm)[0], 'editor.openLoss.copy{"name":"合同 (副本).docx"}')
  answer = JSON.stringify({ code: 0 })
  vm.dirty = true
  assert.equal(await vm.saveDocument(), true)
  assert.equal(vm.textLossCopyName, ''); assert.equal(vm.openNotice.copyName, '')
  assert.equal(lines(vm).some(l => l.startsWith('editor.openLoss.copy')), false)
})

test('a new load or file switch drops the earlier notice and its closed state', () => {
  const { vm } = makeVm()
  vm.openNotice = { kinds: ['text'], copyName: '' }; vm.openNoticeClosed = true
  vm.startBaselineVerdict(null, { fileId: 7 })
  assert.equal(vm.openNotice, null); assert.equal(vm.openNoticeClosed, false)
})

test('save, save-as copy, the password copy and the baseline all go through toSaveBytes', () => {
  const method = name => { const s = source.indexOf('\n    async ' + name + '('); return source.slice(s, source.indexOf('\n    },', s)) }
  for (const name of ['saveDocument', 'saveCopyAs', 'saveProtectedCopy', 'checkBaseline']) {
    assert.match(method(name), /this\.toSaveBytes\(/, name)
    assert.doesNotMatch(method(name), /this\.stampGeneratorMetadata\(/, name)
  }
})

// ---- the engine side of the host: shape restore, file check, local protocol

test('withEngineShape puts back what the load reworded into the baseline as well', async () => {
  const held = {}
  const shaped = withEngineShape({ dispose() {}, async executeCommand(action, params) {
    if (action === 'load_document') { held.sent = params.bytes; return { success: true, via: 'file', baselineBytes: params.bytes, baselineRevisionMarks: [] } }
    return { success: true }
  } })
  const odd = '<w:p><w:pPr><w:sectPr/></w:pPr><w:r><w:t>一</w:t></w:r></w:p><w:p><w:r><w:t>二</w:t></w:r></w:p><w:sectPr><w:type w:val="oddPage"/></w:sectPr>'
  const file = await docx(odd)
  const res = await shaped.executeCommand('load_document', { bytes: file })
  assert.notEqual(held.sent, file, 'the engine got the reworded file')
  assert.equal('baselineRevisionMarks' in res, false)
  const xml = await (await JSZip.loadAsync(res.baselineBytes)).file('word/document.xml').async('string')
  assert.match(xml, /oddPage/)
  assert.doesNotMatch(xml, /_awd(?:sec|frame|rev|end)_/)
})

test('the relay runs the save file check on the baseline: a broken one is dropped, a good one passes', async () => {
  let receive, next
  const executor = createRelayExecutor({ subscribe: fn => { receive = fn; return () => {} }, send: msg => {
    const result = next
    queueMicrotask(() => receive({ __lo: 'lo-relay', type: 'result', reqId: msg.reqId, result }))
  } })
  try {
    const opened = await pack(GOOD)
    next = { success: true, via: 'file', baselineBytes: await pack(GOOD) }
    const good = await executor.executeCommand('load_document', { bytes: opened })
    assert.ok(good.baselineBytes?.length); assert.equal(good.baselineError, undefined)
    next = { success: true, via: 'file', baselineBytes: await pack(BROKEN), baselineRevisionMarks: [] }
    const broken = await executor.executeCommand('load_document', { bytes: opened })
    assert.equal(broken.success, true, 'the file still opens')
    assert.equal(broken.baselineBytes, undefined); assert.equal(broken.baselineError, INVALID_DOCX)
    next = { success: true, via: 'file' }
    assert.equal((await executor.executeCommand('load_document', { bytes: opened })).baselineError, undefined)
  } finally { executor.dispose() }
})

test('the local content protocol sends the verdict as headers, and nothing without one', async () => {
  const url = 'http://127.0.0.1:8765/api/local-core/projects/1/files/2/content'
  const metadata = { url, uid: 'u', actorId: '7', sha256: 'a'.repeat(64), size: 3 }
  const sent = []
  const send = async request => { sent.push(request.headers); throw new Error('stop') }
  await saveLocalContent(await createLocalContentSave(metadata, new Uint8Array([1]), null, { mode: 'clean', sha: SHA }), { send }).catch(() => {})
  await saveLocalContent(await createLocalContentSave(metadata, new Uint8Array([1]), null, { mode: 'none', sha: null }), { send }).catch(() => {})
  await saveLocalContent(await createLocalContentSave(metadata, new Uint8Array([1])), { send }).catch(() => {})
  assert.equal(sent[0]['X-AWD-Text-Baseline'], 'clean'); assert.equal(sent[0]['X-AWD-Baseline-Sha'], SHA)
  assert.equal(sent[1]['X-AWD-Text-Baseline'], 'none'); assert.equal('X-AWD-Baseline-Sha' in sent[1], false)
  assert.equal('X-AWD-Text-Baseline' in sent[2], false)
})

// The files of the #3013 cases (untouched-text-docx.mjs) lose something when the engine opens them. Whatever the user
// then does, here F9 (it reports through the same 'modified' as typing), the save waits for the verdict, names it,
// and a copy-only answer leaves the edits unsaved with the user told; the file itself is never reported saved.
test('a file the engine changes on open: the edit after it waits for the lossy verdict and ends in a copy only', async () => {
  const { vm, uploads } = makeVm({ upload: () => JSON.stringify({ code: 0, textLoss: { first: true, copy: { fileId: 8, name: '合同 (副本).docx' }, differences: [] } }) })
  const later = deferred()
  vm.checkBaseline = () => later.promise
  vm.startBaselineVerdict({ via: 'file' }, { fileId: 7 })
  vm.dirty = false; vm._dirtySince = 0
  vm.scheduleAutoSave = () => {}
  vm.onDocModified() // what F9's field update posts
  assert.equal(vm.dirty, true)
  const saving = vm.flushSave()
  await new Promise(r => setTimeout(r, 10))
  assert.equal(uploads.length, 0, 'the save waits for the verdict')
  assert.equal(bar(vm), 'editor.status.checkingFile')
  later.resolve({ verdict: 'lossy', kinds: ['text', 'revision'], sha: SHA })
  assert.equal(await saving, false, 'not reported saved')
  assert.equal(uploads.length, 1)
  assert.match(uploads[0], new RegExp('^/api/files/7/upload.*&textBaseline=lossy&baselineSha=' + SHA + '$'))
  assert.equal(vm.dirty, true, 'the edits stay unsaved')
  assert.equal(vm.textLossCopyName, '合同 (副本).docx')
  const said = lines(vm)
  assert.ok(said.some(l => l.startsWith('editor.openLoss.kinds')), 'the user is told what the open lost')
  assert.equal(said[0], 'editor.openLoss.copy{"name":"合同 (副本).docx"}', 'and where the save went')
})

// Review of the combined tree: a notice closed before the lossy answer must not hide it, and a save to a copy after
// the open notice was closed must still name the copy and what the file loses, never "0 places".
test('the #3136 notice closed before the lossy answer: the answer shows the open notice again', async () => {
  const { vm } = makeVm()
  const later = deferred()
  vm.checkBaseline = () => later.promise
  vm.startBaselineVerdict({ via: 'file' }, { fileId: 7 })
  vm.revisionsNotShown = true
  assert.deepEqual(lines(vm), ['editor.revisionsNotShown'])
  vm.closeOpenNotice()
  assert.deepEqual(lines(vm), [])
  later.resolve({ verdict: 'lossy', kinds: ['link'], sha: SHA })
  await vm._baselineVerdict.promise
  assert.equal(vm.openNoticeClosed, false)
  assert.equal(lines(vm)[0], 'editor.openLoss.kinds{"kinds":"editor.openLoss.kind.link"}')
  // a clean or none answer does not reopen a notice the user closed
  const { vm: other } = makeVm()
  const quiet = deferred()
  other.checkBaseline = () => quiet.promise
  other.startBaselineVerdict({ via: 'file' }, { fileId: 7 })
  other.revisionsNotShown = true
  other.closeOpenNotice()
  quiet.resolve({ verdict: 'none', kinds: [], sha: SHA })
  await other._baselineVerdict.promise
  assert.deepEqual(lines(other), [])
})

test('the open notice closed, then a save goes to a copy: one message naming the copy and the kinds, never 0 places', async () => {
  for (const differences of [[{ story: 'open', before: '', after: '', kind: 'open' }], []]) {
    const { vm } = makeVm({ upload: () => JSON.stringify({ code: 0, textLoss: { first: true, copy: { fileId: 8, name: '合同 (副本).docx' }, differences } }) })
    vm.openNotice = { kinds: ['comment', 'link'], copyName: '' }
    vm._baselineVerdict = { fileId: 7, settled: { verdict: 'lossy', kinds: ['comment', 'link'], sha: SHA } }
    vm.closeOpenNotice()
    assert.equal(await vm.saveDocument(), false)
    assert.equal(options.computed.openNoticeHoldsCopy.call(vm), false, 'the copy banner is the one notice for this save')
    assert.deepEqual(lines(vm), [])
    const said = vm.textLossMessage()
    assert.equal(said, 'editor.textLoss.copySavedOpen' + JSON.stringify({ name: '合同 (副本).docx',
      kinds: 'editor.openLoss.kind.comment' + 'editor.openLoss.joiner' + 'editor.openLoss.kind.link' }))
    assert.deepEqual(vm.textLossLines(), [], 'the marker is no place to list')
  }
  // lossy with no kind the editor can name: still names the copy, still no count
  const { vm } = makeVm({ upload: () => JSON.stringify({ code: 0, textLoss: { first: true, copy: { fileId: 8, name: 'c.docx' }, differences: [{ story: 'open', kind: 'open' }] } }) })
  vm._baselineVerdict = { fileId: 7, settled: { verdict: 'lossy', kinds: [], sha: SHA } }
  assert.equal(await vm.saveDocument(), false)
  assert.equal(vm.textLossMessage(), 'editor.textLoss.copySavedOpenUnnamed{"name":"c.docx"}')
  // real places from a none-mode compare keep their count message
  const { vm: compared } = makeVm({ upload: () => JSON.stringify({ code: 0, textLoss: { first: true, copy: { fileId: 8, name: 'c.docx' }, differences: [{ story: 'body', before: 'a', after: '' }] } }) })
  assert.equal(await compared.saveDocument(), false)
  assert.equal(compared.textLossMessage(), 'editor.textLoss.copySaved{"name":"c.docx","count":1}')
  assert.match(source, /<text class="libre-not-applied-reason" user-select>\{\{ textLossMessage\(\) \}\}<\/text>/, 'the banner shows this message')
})

test('a loss the editor has no name for, as in the sections: told on opening, and again when the save goes to a copy', async () => {
  const upload = () => JSON.stringify({ code: 0, textLoss: { first: true, copy: { fileId: 8, name: 'c.docx' }, differences: [{ story: 'open', kind: 'open' }] } })
  const open = async () => {
    const { vm } = makeVm({ upload })
    vm.toSaveBytes = async bytes => bytes
    vm.postBaseline = async () => ({ verdict: 'lossy', kinds: ['section'] })
    vm.startBaselineVerdict({ via: 'file', baselineBytes: new Uint8Array([80, 75, 3, 4]) }, { fileId: 7, diskShaP: Promise.resolve(SHA) })
    await vm._baselineVerdict.promise
    return vm
  }
  const vm = await open()
  assert.deepEqual(lines(vm), ['editor.openLoss.unverified', 'editor.openLoss.originalKept'])
  assert.equal(await vm.saveDocument(), false)
  assert.equal(options.computed.openNoticeHoldsCopy.call(vm), true)
  assert.deepEqual(lines(vm), ['editor.openLoss.copy{"name":"c.docx"}', 'editor.openLoss.unverified', 'editor.openLoss.originalKept'])
  // the open notice closed first: the copy has a banner of its own
  const closed = await open()
  closed.closeOpenNotice()
  assert.equal(await closed.saveDocument(), false)
  assert.equal(options.computed.openNoticeHoldsCopy.call(closed), false)
  assert.equal(closed.textLossMessage(), 'editor.textLoss.copySavedOpenUnnamed{"name":"c.docx"}')
  // whatever the notice holds, one of the two shows the copy
  for (const kinds of [[], ['section'], ['section', 'text']]) {
    closed.openNotice = { kinds, copyName: '' }; closed.openNoticeClosed = false
    assert.ok(lines(closed).includes('editor.openLoss.copy{"name":"c.docx"}'))
  }
  // a check that could not judge never claims the copy
  closed.openNotice = { kinds: [], unverified: true }
  assert.equal(options.computed.openNoticeHoldsCopy.call(closed), false)
})

test('a table of contents that loses its chapter numbers: the open notice and the copy message both say so', async () => {
  const { vm } = makeVm({ upload: () => JSON.stringify({ code: 0, textLoss: { first: true, copy: { fileId: 8, name: 'c.docx' },
    differences: [{ story: 'body', before: 'TOC \\s', after: '', kind: 'toc' }] } }) })
  vm.openNotice = { kinds: ['toc'], copyName: '' }
  assert.equal(lines(vm)[0], 'editor.openLoss.kinds{"kinds":"editor.openLoss.kind.toc"}')
  assert.equal(await vm.saveDocument(), false)
  assert.deepEqual(vm.textLossLines(), ['editor.textLoss.excerptGone{"place":"editor.textLoss.place.body","before":"editor.openLoss.kind.toc"}'])
})

test('a loss without excerpts is named by its kind: a graphic that moved, mail merge settings, a date control', async () => {
  const { vm } = makeVm({ upload: () => JSON.stringify({ code: 0, textLoss: { first: true, copy: { fileId: 8, name: 'c.docx' },
    differences: [{ story: 'header', before: '', after: '', kind: 'picture' }, { story: 'settings', before: '', after: '', kind: 'mailMerge' }, { story: 'body', before: '', after: '', kind: 'date' }, { story: 'body', before: '', after: '', kind: 'control' }, { story: 'body', before: '', after: '', kind: 'chart' }, { story: 'body', before: '', after: '', kind: 'frame' }, { story: 'body', before: '', after: '', kind: 'wordArt' }] } }) })
  vm.openNotice = { kinds: ['mailMerge'], copyName: '' }
  assert.equal(lines(vm)[0], 'editor.openLoss.kinds{"kinds":"editor.openLoss.kind.mailMerge"}')
  assert.equal(await vm.saveDocument(), false)
  assert.deepEqual(vm.textLossLines(), ['editor.textLoss.excerptGone{"place":"editor.textLoss.place.header","before":"editor.openLoss.kind.picture"}',
    'editor.textLoss.excerptGone{"place":"editor.textLoss.place.other","before":"editor.openLoss.kind.mailMerge"}',
    'editor.textLoss.excerptGone{"place":"editor.textLoss.place.body","before":"editor.openLoss.kind.date"}',
    'editor.textLoss.excerptGone{"place":"editor.textLoss.place.body","before":"editor.openLoss.kind.control"}',
    'editor.textLoss.excerptGone{"place":"editor.textLoss.place.body","before":"editor.openLoss.kind.chart"}',
    'editor.textLoss.excerptGone{"place":"editor.textLoss.place.body","before":"editor.openLoss.kind.frame"}',
    'editor.textLoss.excerptGone{"place":"editor.textLoss.place.body","before":"editor.openLoss.kind.wordArt"}'])
})

// ---- a copy that Word may not open

const WARNING = 'editor.openLoss.copyMayNotOpen', WARNING_ONLY = 'editor.openLoss.copyMayNotOpenOnly'
const keptWith = kinds => () => JSON.stringify({ code: 0, textLoss: { first: true, copy: { fileId: 8, name: 'c.docx' },
  differences: kinds.map(kind => ({ story: kind === 'open' ? 'open' : 'body', before: '', after: '', kind })) } })

test('a copy that Word may not open says so, in the open notice and in the copy message; one that Word opens does not', async () => {
  const mayNotOpen = { control: 'a content control with something it may not hold', chart: 'a chart without its type', date: 'a date Word cannot read', commentRef: 'the mark of a comment that is not there' }
  const opens = ['mailMerge', 'frame', 'wordArt', 'text', 'revision', 'comment', 'link', 'picture', 'toc']
  for (const kind of [...Object.keys(mayNotOpen), ...opens]) {
    const says = kind in mayNotOpen ? [WARNING] : []
    const warned = list => list.filter(line => line.startsWith(WARNING))
    // found when the file was opened
    const { vm } = makeVm({ upload: keptWith(['open']) })
    vm.openNotice = { kinds: [kind], copyName: '' }
    vm._baselineVerdict = { fileId: 7, settled: { verdict: 'lossy', kinds: [kind], sha: SHA } }
    assert.deepEqual(warned(lines(vm)), [], kind + ': no copy yet')
    assert.equal(await vm.saveDocument(), false)
    assert.deepEqual(warned(lines(vm)), says, kind)
    vm.closeOpenNotice()
    assert.deepEqual([vm.copyMayNotOpenText()].filter(Boolean), says, kind + ': the banner')
    // found at a save without an answer from the open check
    const { vm: later } = makeVm({ upload: keptWith(['text', kind]) })
    assert.equal(await later.saveDocument(), false)
    assert.deepEqual([later.copyMayNotOpenText()].filter(Boolean), says, kind + ': at a save')
  }
  assert.match(source, /<text v-if="copyMayNotOpenText\(\)" [^>]*>\{\{ copyMayNotOpenText\(\) \}\}<\/text>/, 'the banner shows it')
})

test('after a save that had already written the original, the copy is not said to have left it unchanged', async () => {
  const { vm } = makeVm({ upload: keptWith(['open']) })
  vm.openNotice = { kinds: ['control'], copyName: '', savedBefore: true }
  vm._baselineVerdict = { fileId: 7, wroteFile: true, settled: { verdict: 'lossy', kinds: ['control'], sha: SHA } }
  assert.equal(await vm.saveDocument(), false)
  assert.equal(lines(vm).at(-1), WARNING_ONLY)
  vm.closeOpenNotice()
  assert.equal(vm.copyMayNotOpenText(), WARNING_ONLY)
})

test('the mark of a comment that is not there is named as comments, once', () => {
  const { vm } = makeVm()
  vm.openNotice = { kinds: ['comment', 'commentRef'], copyName: '' }
  assert.equal(lines(vm)[0], 'editor.openLoss.kinds{"kinds":"editor.openLoss.kind.comment"}')
  vm.textLossDifferences = [{ story: 'body', before: '', after: '', kind: 'commentRef' }]
  assert.deepEqual(vm.textLossLines(), ['editor.textLoss.excerptGone{"place":"editor.textLoss.place.body","before":"editor.openLoss.kind.comment"}'])
})

test('a refused save: only a reason in the table adds the sentence, and only with a copy', async t => {
  const good = { bytes: await docx(GOOD) }, asked = []
  globalThis.showDialog = async question => { asked.push(question.content); return {} }
  t.after(() => { delete globalThis.showDialog })
  for (const reason of ['hugeDrawing', 'other', undefined]) {
    const answer = await refusedWithCopy(good, { checked: true, reason })
    assert.equal(answer.reason, reason); assert.ok(answer.copy)
    for (const save of ['saveDocument', 'saveCopyAs', 'flushSave']) {
      const { vm } = makeVm()
      Object.defineProperty(vm, 'localContentSaveText', { get: options.computed.localContentSaveText })
      asked.length = 0
      vm.executor = { executeCommand: async () => answer }
      vm.saveInvalidDocxCopy = async () => true
      await vm[save]()
      const said = options.computed.localContentSaveText.call(vm)
      assert.match(said, /^editor\.invalidDocxCopied/, save)
      assert.equal(said.endsWith(' ' + WARNING), reason === 'hugeDrawing', save + ' ' + reason)
      assert.deepEqual(asked, save === 'saveDocument' ? [said] : [], 'the question says the same')
      vm.noteInvalidDocxSave(null, null, false, reason)
      assert.match(options.computed.localContentSaveText.call(vm), /^editor\.invalidDocxNoCopy\{[^}]*\}$/)
    }
  }
})

test('every language has both sentences, and names Word in them', async () => {
  const { readdirSync } = await import('node:fs'), dir = new URL('../../src/locales/', import.meta.url), seen = new Set()
  for (const locale of readdirSync(dir).filter(name => /^[a-z]{2}-[A-Z]{2}$/.test(name))) {
    const { openLoss } = (await import(new URL(locale + '/editor.js', dir).href)).default
    assert.match(openLoss.copyMayNotOpenOnly, /Word/, locale)
    assert.ok(openLoss.copyMayNotOpen.startsWith(openLoss.copyMayNotOpenOnly.slice(0, -1)) && openLoss.copyMayNotOpen.length > openLoss.copyMayNotOpenOnly.length, locale)
    seen.add(openLoss.copyMayNotOpen)
  }
  assert.equal(seen.size, 20)
  const { openLoss } = (await import(new URL('zh-CN/editor.js', dir).href)).default
  assert.equal(openLoss.copyMayNotOpen, '这份副本用 Word 可能打不开，原文件没有改动。')
})
