// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2775 with #2732 installed: one save goes through the file check (malformed XML, at export, in the relay)
// and then the text check (text nobody edited, at upload, in the backend). One save shows one prompt; a blocked save
// leaves the edits marked unsaved so switching, closing or quitting asks first.
import * as barriers from '../../src/utils/checkpointSaveBarrier.js'
import { observeLocalContentBackend } from '../../src/utils/localContentProtocol.js'
import { createRelayExecutor } from '../../src/composables/zetaOfficeRelay.js'
import { test, afterEach } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import JSZip from 'jszip'

const source = readFileSync(new URL('../../src/components/LibreOfficeEditor.vue', import.meta.url), 'utf8')
const body = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>'))
  .replace(/^import OfficeNavigation .*$/m, 'const OfficeNavigation = {}')
  .replace(/^import .*$/gm, '').replace(/export default \{/, 'return {')
const options = new Function(...Object.keys(barriers), 'ReviewPanel', 'EditorToolbar', 'EvidenceStaleBar', 'getFileWriteUrl', 'getFileBytesUrl',
  'getCloudWriteHeaders', 'stampApplication', 'documentStampApplication', 'observeLocalContentBackend', 'uni', body)(...Object.values(barriers),
  null, null, null, id => '/upload/' + id, id => '/download/' + id, async () => ({}),
  async (bytes) => bytes, async () => null, observeLocalContentBackend, { $emit() {}, $on() {}, $off() {} })

const W = 'http://schemas.openxmlformats.org/wordprocessingml/2006/main'
const GOOD = `<w:document xmlns:w="${W}"><w:body><w:p><w:r><w:t>1. The buyer pays 100.</w:t></w:r></w:p></w:body></w:document>`
const BROKEN = `<w:document xmlns:w="${W}"><w:body><w:p><w:r><w:t>1. The buyer pays 100.</w:t></w:r></w:p></w:body>`
async function docx(xml) {
  const zip = new JSZip()
  zip.file('[Content_Types].xml', '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="xml" ContentType="application/xml"/><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/></Types>')
  zip.file('word/document.xml', xml)
  return zip.generateAsync({ type: 'uint8array' })
}

const live = []
afterEach(() => { for (const vm of live.splice(0)) { vm._backendHealthDisposed = true; clearTimeout(vm._saveRetryTimer); clearTimeout(vm._saveTimer); vm.executor.dispose() } })

// export: what the engine hands over (the relay then runs #2732's check); upload: the backend's answer (the text check)
function makeVm({ exportXml, upload }) {
  let receive
  const executor = createRelayExecutor({ subscribe: fn => { receive = fn; return () => {} }, send: async msg => {
    const result = msg.action === 'get_doc_kind' ? { success: true, kind: 'writer', settled: true }
      : msg.action === 'export_document' ? { success: true, bytes: await docx(exportXml()), textGuard: { touched: [] } } : { success: true }
    queueMicrotask(() => receive({ __lo: 'lo-relay', type: 'result', reqId: msg.reqId, result }))
  } })
  const uploads = []
  const vm = {
    ready: true, active: true, file: { id: 7, name: '合同.docx', fileType: 'docx' }, projectId: 3, statusKey: 'ready',
    dirty: true, saving: false, _dirtySince: Date.now(), $t: (k, p) => p ? k + JSON.stringify(p) : k, executor,
    inputError: '', diskConflictCopyName: '', textLossCopyName: '', diskConflictNotKept: false, localSaveReason: null,
  }
  for (const [k, fn] of Object.entries(options.methods)) vm[k] = fn.bind(vm)
  Object.assign(vm, { appendLog() {}, scheduleAnchorCheck() {}, noteViewPosition() {}, $emit() {},
    // textGuard is the last argument (master also passes the office intent before it; v0.99.0 does not)
    uploadBytes: async (...args) => { uploads.push(args.length > 3 ? args[args.length - 1] : undefined); return upload() } })
  vm._diskBase = { fileId: 7, sha: 'a'.repeat(64) }
  live.push(vm)
  return { vm, uploads }
}

// Everything that can say something about this save: the banner over the canvas (one v-if chain) and the save bar's
// own message (the plain status words "saved" / "save failed" are not a message).
function prompts(vm) {
  const out = []
  if (vm.inputError) out.push(vm.inputError)
  else if (vm.diskConflictCopyName) out.push('editor.diskConflict.copySaved')
  else if (vm.textLossCopyName) out.push('editor.textLoss.copySaved')
  const bar = options.computed.localContentSaveText.call(vm)
  if (bar) out.push(bar)
  return out
}

const copied = () => JSON.stringify({ code: 0, textLoss: { first: true, copy: { fileId: 8, name: '合同 (副本).docx' }, differences: [{ before: 'The buyer pays 100.' }] } })
const refused = () => { throw Object.assign(new Error('HTTP 409'), { status: 409, textLossRefused: true, reason: 'TEXT_LOSS_NOT_KEPT' }) }
const fine = () => JSON.stringify({ code: 0 })

test('only the file check fires: the upload never happens, one prompt, the edits stay unsaved', async () => {
  const { vm, uploads } = makeVm({ exportXml: () => BROKEN, upload: fine })
  assert.equal(await vm.saveDocument(), false)
  assert.equal(uploads.length, 0, 'the text check is never reached')
  assert.deepEqual(prompts(vm), ['editor.invalidDocxSave'])
  assert.equal(vm.dirty, true); assert.equal(vm.statusKey, 'saveFailed')
  assert.equal(await vm.saveDocument(), false, 'a later save is blocked again, never reported as saved')
  assert.equal(vm.dirty, true)
})

test('only the text check fires and keeps a copy: one prompt that names the copy', async () => {
  const { vm, uploads } = makeVm({ exportXml: () => GOOD, upload: copied })
  assert.equal(await vm.saveDocument(), true)
  assert.equal(uploads.length, 1); assert.equal(typeof uploads[0], 'string', 'the session edits go with the upload')
  assert.deepEqual(prompts(vm), ['editor.textLoss.copySaved'])
  assert.equal(vm.textLossCopyName, '合同 (副本).docx')
})

test('only the text check fires and no copy could be made: one prompt in the save bar, edits stay unsaved', async () => {
  const { vm } = makeVm({ exportXml: () => GOOD, upload: refused })
  assert.equal(await vm.saveDocument(), false)
  assert.deepEqual(prompts(vm), ['editor.textLoss.notKept'])
  assert.equal(vm.dirty, true); assert.equal(vm.statusKey, 'saveFailed'); assert.equal(vm.diskConflictNotKept, true)
  assert.equal(vm._saveRetryKind, null)
  assert.equal(await vm.saveDocument(), false); assert.equal(vm.dirty, true)
})

test('both would fire on the same save: the file check comes first and is the only prompt', async () => {
  const { vm, uploads } = makeVm({ exportXml: () => BROKEN, upload: refused })
  assert.equal(await vm.saveDocument(), false)
  assert.equal(uploads.length, 0)
  assert.deepEqual(prompts(vm), ['editor.invalidDocxSave'])
  assert.equal(vm.dirty, true)
})

test('a later save that hits the other check replaces the earlier prompt, never adds a second one', async () => {
  let xml = GOOD, answer = copied
  const { vm } = makeVm({ exportXml: () => xml, upload: () => answer() })
  assert.equal(await vm.saveDocument(), true)
  assert.deepEqual(prompts(vm), ['editor.textLoss.copySaved'])
  xml = BROKEN; vm.dirty = true
  assert.equal(await vm.saveDocument(), false)
  assert.deepEqual(prompts(vm), ['editor.invalidDocxSave'])
  xml = GOOD; answer = refused
  assert.equal(await vm.saveDocument(), false)
  assert.deepEqual(prompts(vm), ['editor.textLoss.notKept'])
  answer = fine
  assert.equal(await vm.saveDocument(), true)
  assert.deepEqual(prompts(vm), [])
})

// closeFile, LRU eviction and quitting all go through flushSave and keep the tab when it answers false
for (const [name, exportXml, upload] of [['file check', () => BROKEN, fine], ['text check without a copy', () => GOOD, refused]]) {
  test('after a save stopped by the ' + name + ', the close/switch/quit flush answers false and the edits stay dirty', async () => {
    const { vm } = makeVm({ exportXml, upload })
    vm.settleEngineInput = async () => true
    vm.waitImeCommitted = async () => true
    await vm.autoSave()
    assert.equal(vm.dirty, true)
    assert.equal(await vm.flushSave({ final: true }), false)
    assert.equal(vm.dirty, true)
    assert.equal(prompts(vm).length, 1)
  })
}

test('uploadBytes sends textGuard before the file and reads only TEXT_LOSS_NOT_KEPT as a text-check refusal', async () => {
  const answers = [
    { status: 409, body: { code: -1, reason: 'TEXT_LOSS_NOT_KEPT', writeState: 'not_started' } },
    { status: 409, body: { code: -1, reason: 'FILE_MOVED' } },
  ]
  const fields = []
  const saved = [globalThis.XMLHttpRequest, globalThis.FormData]
  globalThis.FormData = class { append(name) { fields.push(name) } }
  globalThis.XMLHttpRequest = class {
    open() {} setRequestHeader() {}
    send() { const a = answers.shift(); this.status = a.status; this.response = JSON.stringify(a.body); queueMicrotask(() => this.onload()) }
  }
  try {
    const { vm } = makeVm({ exportXml: () => GOOD, upload: fine })
    vm.officeLossConsent = () => []
    const withIntent = /officeIntent/.test(String(options.methods.uploadBytes))   // master's signature; v0.99.0 has none
    const guardArgs = withIntent ? [{}, '{"touched":[]}'] : ['{"touched":[]}']
    const first = await options.methods.uploadBytes.call(vm, '/u', new Uint8Array([1]), 'a.docx', ...guardArgs).catch(e => e)
    assert.equal(first.textLossRefused, true)
    assert.ok(fields.indexOf('textGuard') >= 0 && fields.indexOf('textGuard') < fields.indexOf('file'), fields.join(','))
    fields.length = 0
    const second = await options.methods.uploadBytes.call(vm, '/u', new Uint8Array([1]), 'a.docx').catch(e => e)
    assert.equal(second.textLossRefused, false)
    assert.equal(fields.includes('textGuard'), false, 'no guard data, no field: an old editor saves as before')
  } finally { [globalThis.XMLHttpRequest, globalThis.FormData] = saved }
})
