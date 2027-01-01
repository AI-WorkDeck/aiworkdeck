// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2775 with #2732 installed: one save goes through the file check (malformed XML, at export, in the relay)
// and then the text check (text nobody edited, at upload, in the backend). One save shows one prompt; a blocked save
// leaves the edits marked unsaved so switching, closing or quitting asks first.
import * as barriers from '../../src/utils/checkpointSaveBarrier.js'
import { saveWithin } from '../../src/utils/engineWatch.js'
import { observeLocalContentBackend } from '../../src/utils/localContentProtocol.js'
import { createRelayExecutor } from '../../src/composables/zetaOfficeRelay.js'
import { test, afterEach } from 'node:test'
import assert from 'node:assert/strict'
import { readdirSync, readFileSync } from 'node:fs'
import JSZip from 'jszip'
import { flushDirtyEditors } from '../../src/pages/project-overview/flushDirtyEditors.js'

const source = readFileSync(new URL('../../src/components/LibreOfficeEditor.vue', import.meta.url), 'utf8')
const body = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>'))
  .replace(/^import OfficeNavigation .*$/m, 'const OfficeNavigation = {}')
  .replace(/^import .*$/gm, '').replace(/export default \{/, 'return {')
const emitted = []
const options = new Function(...Object.keys(barriers), 'ReviewPanel', 'EditorToolbar', 'EvidenceStaleBar', 'getFileWriteUrl', 'getFileBytesUrl',
  'getCloudWriteHeaders', 'stampApplication', 'documentStampApplication', 'observeLocalContentBackend', 'uni', body)(...Object.values(barriers),
  null, null, null, id => '/upload/' + id, id => '/download/' + id, async () => ({}),
  async (bytes) => bytes, async () => null, observeLocalContentBackend, { $emit(name, payload) { emitted.push(name) }, $on() {}, $off() {} })

// The real closeFile (fileOpenTabs.js): its @/ imports are not loadable in node, so they become no-op stubs; closeFile
// itself only reaches the instance registry, flushSave and uni's dialogs.
const tabsSource = readFileSync(new URL('../../src/pages/project-overview/fileOpenTabs.js', import.meta.url), 'utf8')
const tabsBody = tabsSource
  .replace(/^import \{([^}]*)\} from .*$/gm, (_, names) => 'const {' + names.replace(/ as /g, ': ') + '} = __stubs')
  .replace(/^import .*$/gm, '').replace('export const fileOpenTabsMethods = {', 'return {')
const dialogs = []
const tabsUni = { showModal: (o) => { dialogs.push('modal'); o.success({ confirm: false }) }, showToast: () => dialogs.push('toast') }
const tabMethods = new Function('__stubs', 'uni', tabsBody)(new Proxy({ saveWithin }, { get: (own, name) => own[name] || (() => {}) }), tabsUni)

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
      : msg.action === 'export_document' ? { success: true, bytes: await docx(exportXml()) } : { success: true }
    queueMicrotask(() => receive({ __lo: 'lo-relay', type: 'result', reqId: msg.reqId, result }))
  } })
  const uploads = []
  const vm = {
    ready: true, active: true, file: { id: 7, name: '合同.docx', fileType: 'docx' }, projectId: 3, statusKey: 'ready',
    dirty: true, saving: false, _dirtySince: Date.now(), $t: (k, p) => p ? k + JSON.stringify(p) : k, executor,
    inputError: '', diskConflictCopyName: '', textLossCopyName: '', diskConflictNotKept: false, localSaveReason: null,
    savedCopyName: '',
  }
  for (const [k, fn] of Object.entries(options.methods)) vm[k] = fn.bind(vm)
  Object.assign(vm, { appendLog() {}, scheduleAnchorCheck() {}, noteViewPosition() {}, $emit() {},
    // textGuard is the last argument (master also passes the office intent before it; v0.99.0 does not)
    uploadBytes: async (...args) => { uploads.push(args.length > 4 ? args[4] : undefined); return upload() } })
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
// The file check's prompt, as 0.99.2 words it when the refused save left no copy.
const FILE_CHECK = 'editor.invalidDocxNoCopy{"reason":"editor.invalidDocxSave"}'

test('only the file check fires: the upload never happens, one prompt, the edits stay unsaved', async () => {
  const { vm, uploads } = makeVm({ exportXml: () => BROKEN, upload: fine })
  assert.equal(await vm.saveDocument(), false)
  assert.equal(uploads.length, 0, 'the text check is never reached')
  assert.deepEqual(prompts(vm), [FILE_CHECK])
  assert.equal(vm.dirty, true); assert.equal(vm.statusKey, 'saveFailed')
  assert.equal(await vm.saveDocument(), false, 'a later save is blocked again, never reported as saved')
  assert.equal(vm.dirty, true)
})

test('only the text check fires and keeps a copy: one prompt that names the copy, the file itself is not saved', async () => {
  const { vm, uploads } = makeVm({ exportXml: () => GOOD, upload: copied })
  assert.equal(await vm.saveDocument(), false)
  assert.equal(uploads.length, 1); assert.equal(uploads[0], undefined, 'no session edit list goes with the upload (plan B)')
  assert.deepEqual(prompts(vm), ['editor.textLoss.copySaved'])
  assert.equal(vm.textLossCopyName, '合同 (副本).docx')
})

test('only the text check fires and no copy could be made: one prompt in the save bar, edits stay unsaved', async () => {
  const { vm } = makeVm({ exportXml: () => GOOD, upload: refused })
  assert.equal(await vm.saveDocument(), false)
  assert.deepEqual(prompts(vm), ['editor.textLoss.notKept'])
  assert.equal(vm.dirty, true); assert.equal(vm.statusKey, 'saveFailed'); assert.equal(vm.diskConflictNotKept, true)
  assert.equal(vm._saveRetryKind, 'copy', 'nothing was written anywhere: the caller tries again')
  assert.equal(await vm.saveDocument(), false); assert.equal(vm.dirty, true)
})

test('both would fire on the same save: the file check comes first and is the only prompt', async () => {
  const { vm, uploads } = makeVm({ exportXml: () => BROKEN, upload: refused })
  assert.equal(await vm.saveDocument(), false)
  assert.equal(uploads.length, 0)
  assert.deepEqual(prompts(vm), [FILE_CHECK])
  assert.equal(vm.dirty, true)
})

test('a later save that hits the other check replaces the earlier prompt, never adds a second one', async () => {
  let xml = GOOD, answer = copied
  const { vm } = makeVm({ exportXml: () => xml, upload: () => answer() })
  assert.equal(await vm.saveDocument(), false)
  assert.deepEqual(prompts(vm), ['editor.textLoss.copySaved'])
  xml = BROKEN; vm.dirty = true
  assert.equal(await vm.saveDocument(), false)
  assert.deepEqual(prompts(vm), [FILE_CHECK])
  xml = GOOD; answer = refused
  assert.equal(await vm.saveDocument(), false)
  assert.deepEqual(prompts(vm), ['editor.textLoss.notKept'])
  answer = fine
  assert.equal(await vm.saveDocument(), true)
  assert.deepEqual(prompts(vm), [])
})

// closeFile, LRU eviction and quitting all go through flushSave and keep the tab when it answers false
for (const [name, exportXml, upload] of [['file check', () => BROKEN, fine], ['text check without a copy', () => GOOD, refused],
  ['text check with a copy', () => GOOD, copied]]) {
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

// B6: a save the text check kept in a copy did not save the file. The edits stay unsaved: no "saved" signal, the
// recovery record is kept, autosave goes on to the same copy, and closing, quitting or switching ask first. Driven through the
// real callers: closeFile (fileOpenTabs.js) and flushDirtyEditors, not flushSave alone.
function withRecorder(vm) {
  const record = { saved: 0 }
  vm._inputRecorder = { snapshot: () => 1, saved() { record.saved++ }, event() {}, close() {} }
  vm.settleEngineInput = async () => true
  vm.waitImeCommitted = async () => true
  return record
}

test('closing the tab after a save kept in a copy asks first and keeps the tab', async () => {
  const { vm } = makeVm({ exportXml: () => GOOD, upload: copied })
  const record = withRecorder(vm)
  const file = vm.file
  // the rest of closeFile (tab bookkeeping after the tab is gone) runs against no-op page methods
  const page = new Proxy({ leftFiles: [file], rightFiles: [], activeFileIdLeft: 7, _libreRefs: { 'left:7': vm },
    lastActiveIdsByMode: { left: {}, right: {} }, useLibreEditor: () => true, $t: k => k }, { get: (t, k) => k in t ? t[k] : () => {} })
  emitted.length = 0; dialogs.length = 0
  await tabMethods.closeFile.call(page, 7, 'left')
  assert.deepEqual(dialogs, ['modal'], 'the unsaved-close question, not a silent close')
  assert.deepEqual(page.leftFiles, [file], 'the tab stays (keep editing)')
  assert.equal(vm.dirty, true); assert.equal(vm._savePaused, false); assert.equal(vm.statusKey, 'ready')
  assert.equal(emitted.includes('awd:file-saved'), false, 'no saved signal for the file')
  assert.equal(record.saved, 0, 'the input-recovery record is not cleared')
  assert.deepEqual(prompts(vm), ['editor.textLoss.copySaved'])
  await vm.autoSave()
  assert.equal(record.saved, 0); assert.equal(vm.dirty, true, 'the file itself is still not saved')
})

test('leaving the workbench or quitting after a save kept in a copy reports the editor as not saved', async () => {
  const { vm } = makeVm({ exportXml: () => GOOD, upload: copied })
  withRecorder(vm)
  const result = await flushDirtyEditors({ 'left:7': vm }, [], { final: true })
  assert.deepEqual(result, { flushed: 0, failed: 1, copyOnly: true })
  assert.equal(vm.dirty, true)
})

test('a lost response retried: the copy answer says first:false, the copy is still named once, edits stay unsaved', async () => {
  const again = () => JSON.stringify({ code: 0, textLoss: { first: false, copy: { fileId: 8, name: '合同 (副本).docx' }, differences: [] } })
  const { vm } = makeVm({ exportXml: () => GOOD, upload: again })
  withRecorder(vm)
  emitted.length = 0
  assert.equal(await vm.saveDocument(), false)
  assert.deepEqual(prompts(vm), ['editor.textLoss.copySaved'])
  assert.equal(vm.textLossCopyName, '合同 (副本).docx')
  assert.equal(vm.dirty, true); assert.equal(emitted.includes('awd:file-saved'), false)
  vm.textLossCopyName = ''   // the user closes the message
  assert.equal(await vm.saveDocument(), false)
  assert.deepEqual(prompts(vm), [], 'the same copy is not announced twice')
})

test('a copy renamed between saves: the message shows its current name', async () => {
  let name = '合同 (副本).docx', first = true
  const { vm } = makeVm({ exportXml: () => GOOD, upload: () => JSON.stringify({ code: 0, textLoss: { first, copy: { fileId: 8, name }, differences: [] } }) })
  assert.equal(await vm.saveDocument(), false)
  assert.equal(vm.textLossCopyName, '合同 (副本).docx')
  name = '合同-我的修改.docx'; first = false
  assert.equal(await vm.saveDocument(), false)
  assert.equal(vm.textLossCopyName, '合同-我的修改.docx')
  assert.deepEqual(prompts(vm), ['editor.textLoss.copySaved'])
})

test('uploadBytes sends no textGuard field and reads only TEXT_LOSS_NOT_KEPT as a text-check refusal', async () => {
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
    const first = await options.methods.uploadBytes.call(vm, '/u', new Uint8Array([1]), 'a.docx').catch(e => e)
    assert.equal(first.textLossRefused, true)
    assert.deepEqual(fields, ['file'], 'the file is the only field: no session edit list (plan B)')
    fields.length = 0
    const second = await options.methods.uploadBytes.call(vm, '/u', new Uint8Array([1]), 'a.docx').catch(e => e)
    assert.equal(second.textLossRefused, false)
    assert.deepEqual(fields, ['file'])
  } finally { [globalThis.XMLHttpRequest, globalThis.FormData] = saved }
})

test('the copy notice lists where the copy differs from the original, one line each, and never calls the copy clean', async () => {
  const { vm } = makeVm({ exportXml: () => GOOD, upload: fine })
  const reply = JSON.stringify({ code: 0, textLoss: { first: true, copy: { fileId: 8, name: '合同 (副本).docx' }, differences: [
    { story: 'body', before: 'Governing law is Singapore.', after: '' },
    { story: 'footnotes', before: 'Source A.', after: 'Source A. Source A.' },
    { story: 'noteCount', before: 'unreferenced 0', after: 'unreferenced 4' },
  ] } })
  assert.equal(vm.noteTextLossCopy(reply, 7), true)
  assert.equal(vm.textLossCopyName, '合同 (副本).docx')
  assert.equal(vm.textLossDifferences.length, 3, 'three listed: the notice says "at least 3"')
  assert.deepEqual(vm.textLossLines(), [
    'editor.textLoss.excerptGone{"place":"editor.textLoss.place.body","before":"Governing law is Singapore."}',
    'editor.textLoss.excerpt{"place":"editor.textLoss.place.footnotes","before":"Source A.","after":"Source A. Source A."}',
    'editor.textLoss.notesChanged',
  ])
  // a later save of the same session to the same copy says nothing new
  assert.equal(vm.noteTextLossCopy(JSON.stringify({ code: 0, textLoss: { first: false, copy: { fileId: 8, name: '合同 (副本).docx' }, differences: [{ story: 'body', before: 'x' }] } }), 7), true)
  assert.equal(vm.textLossDifferences.length, 3)
  for (const locale of ['en-US', 'zh-CN']) {
    const { default: messages } = await import(`../../src/locales/${locale}/editor.js`)
    const text = messages.textLoss.copySaved + messages.textLoss.copySavedMore
    assert.ok(!/clean|干净/.test(text), locale)
    assert.ok(text.includes('{name}') && text.includes('{count}'), locale)
  }
})

test('dropped Word move marks (no excerpt) are named as a revision, not an empty quote (dev-board#3201)', () => {
  const { vm } = makeVm({ exportXml: () => GOOD, upload: fine })
  const reply = JSON.stringify({ code: 0, textLoss: { first: true, copy: { fileId: 8, name: '合同 (副本).docx' }, differences: [
    { story: 'body', before: '', after: '', kind: 'revision' },
  ] } })
  assert.equal(vm.noteTextLossCopy(reply, 7), true)
  assert.deepEqual(vm.textLossLines(), [
    'editor.textLoss.excerptGone{"place":"editor.textLoss.place.body","before":"editor.openLoss.kind.revision"}',
  ])
})

// The save-to-copy path is a normal save as far as the user's text goes: every later edit reaches the same copy at the
// usual autosave time, and the bar says where the text is, or that it is not there yet.
const COPY = '合同 (副本).docx'
const bar = vm => options.computed.saveStateText.call(vm)
const later = (first = false) => JSON.stringify({ code: 0, textLoss: { first, copy: { fileId: 8, name: COPY }, differences: [] } })
function editable(upload) {
  const made = makeVm({ exportXml: () => GOOD, upload })
  withRecorder(made.vm)
  Object.assign(made.vm, { editedThisSession: true, loadingOverlayVisible: false, docLoadFailed: false, saveRetryDelaySec: 0 })
  Object.defineProperty(made.vm, 'localContentSaveText', { get() { return options.computed.localContentSaveText.call(this) } })
  made.vm.type = () => { made.vm.dirty = true; made.vm._dirtySince = Date.now(); options.methods.onDocModified.call(made.vm); made.vm._lastInteractionAt = 0 /* the typing pause is over */ }
  return made
}

test('autosave goes on after the first save to a copy, and stops only while the copy holds everything', async () => {
  let first = true
  const { vm, uploads } = editable(() => { const a = later(first); first = false; return a })
  await vm.autoSave()
  assert.equal(uploads.length, 1)
  assert.equal(vm.savedCopyName, COPY)
  assert.equal(bar(vm), 'editor.status.savedToCopy' + JSON.stringify({ name: COPY }))
  assert.equal(vm.dirty, true, 'the file itself was not saved')
  await vm.autoSave()
  assert.equal(uploads.length, 1, 'nothing new: the copy is not written again')
  for (let n = 2; n <= 4; n++) {
    vm.type()
    assert.equal(vm.savedCopyName, '')
    assert.equal(bar(vm), 'editor.status.pendingSave', 'typed since: not said to be saved')
    assert.ok(vm._saveTimer, 'the ordinary autosave is scheduled')
    await vm.autoSave()
    assert.equal(uploads.length, n, 'every later edit is written')
    assert.equal(vm.savedCopyName, COPY)
  }
})

test('typing while the copy is being written: another autosave follows and the bar does not say saved', async () => {
  const made = editable(() => { if (made.uploads.length === 1) made.vm.type(); return later() })
  const { vm, uploads } = made
  await vm.autoSave()
  assert.equal(vm.savedCopyName, '')
  assert.equal(bar(vm), 'editor.status.pendingSave')
  assert.ok(vm._saveTimer)
  await vm.autoSave()
  assert.equal(uploads.length, 2); assert.equal(vm.savedCopyName, COPY)
})

test('a copy that could not be written is said so and tried again; the text then reaches the copy', async () => {
  let answer = refused
  const { vm, uploads } = editable(() => answer())
  vm.saveRetryAllowed = () => true
  await vm.autoSave()
  assert.equal(vm.savedCopyName, '')
  assert.ok(vm._saveRetryTimer, 'a retry is scheduled')
  assert.equal(bar(vm), 'editor.textLoss.notKept editor.status.saveRetryScheduled' + JSON.stringify({ seconds: vm.saveRetryDelaySec }))
  answer = later
  clearTimeout(vm._saveRetryTimer)
  await vm.autoRetrySave()
  assert.equal(uploads.length, 2); assert.equal(vm.savedCopyName, COPY)
  assert.equal(bar(vm), 'editor.status.savedToCopy' + JSON.stringify({ name: COPY }))
})

test('closing after more typing writes the last text to the copy first, then asks with the copy named', async () => {
  const { vm, uploads } = editable(later)
  await vm.autoSave()
  vm.type()
  const asked = []
  const show = tabsUni.showModal
  tabsUni.showModal = o => { asked.push([uploads.length, o.title, o.content, o.confirmText]); o.success({ confirm: false }) }
  const page = new Proxy({ leftFiles: [vm.file], rightFiles: [], activeFileIdLeft: 7, _libreRefs: { 'left:7': vm },
    lastActiveIdsByMode: { left: {}, right: {} }, useLibreEditor: () => true, $t: vm.$t }, { get: (t, k) => k in t ? t[k] : () => {} })
  try { await tabMethods.closeFile.call(page, 7, 'left') } finally { tabsUni.showModal = show }
  assert.deepEqual(asked, [[2, 'editor.copyCloseTitle', 'editor.copyCloseBody' + JSON.stringify({ name: COPY }), 'common.close']])
  assert.equal(await vm.flushSave({ final: true }), false, 'still not saved to the file itself')
  assert.equal(uploads.length, 2, 'the copy already holds everything')
})

test('the latest input is not confirmed at a final flush: never said to be in the copy', async () => {
  const { vm } = editable(later)
  await vm.autoSave()
  vm.settleEngineInput = async () => false
  assert.equal(await vm.flushSave({ final: true }), false)
  assert.equal(vm.savedCopyName, ''); assert.equal(vm.statusKey, 'saveFailed')
  const result = await flushDirtyEditors({ 'left:7': vm }, [], { final: true })
  assert.deepEqual(result, { flushed: 0, failed: 1 }, 'an ordinary failed save, not "in the copy"')
})

test('a second copy because the first was changed elsewhere: both are named', async () => {
  const { vm } = editable(() => JSON.stringify({ code: 0, textLoss: { first: true, previous: COPY, copy: { fileId: 9, name: '合同 (副本) (1).docx' }, differences: [] } }))
  await vm.autoSave()
  assert.equal(vm.textLossPreviousName, COPY)
  assert.equal(vm.savedCopyName, '合同 (副本) (1).docx')
})

// The engine dies and the file is opened again: what was typed next belongs to that new load, not to the old copy.
function crashable(vm) {
  vm.remountEditor = async () => { vm.executor.dispose(); vm.executor = null }
  return () => {
    let receive
    vm.executor = createRelayExecutor({ subscribe: fn => { receive = fn; return () => {} }, send: async msg => {
      const result = msg.action === 'get_doc_kind' ? { success: true, kind: 'writer', settled: true }
        : msg.action === 'export_document' ? { success: true, bytes: await docx(GOOD) } : { success: true }
      queueMicrotask(() => receive({ __lo: 'lo-relay', type: 'result', reqId: msg.reqId, result }))
    } })
  }
}
const second = () => JSON.stringify({ code: 0, textLoss: { first: true, copy: { fileId: 9, name: '合同 (副本) (1).docx' }, differences: [] } })

test('the engine crashes after a save to a copy: the reloaded file is not said to be saved, the next edit is saved and its own copy named', async () => {
  let answer = later
  const { vm, uploads } = editable(() => answer())
  const restart = crashable(vm)
  await vm.autoSave()
  assert.equal(vm.savedCopyName, COPY)
  await vm.onGuestProcessGone('crashed')
  assert.deepEqual([vm.dirty, vm.savedCopyName, vm.textLossCopyName], [false, '', ''])
  assert.deepEqual([vm._engineRenewal.copyName, vm._engineRenewal.unsaved], [COPY, false], 'the recovery notice says where the edits are')
  restart(); answer = second
  vm.type()
  assert.equal(bar(vm), 'editor.status.pendingSave')
  await vm.autoSave()
  assert.equal(uploads.length, 2)
  assert.equal(vm.textLossCopyName, '合同 (副本) (1).docx'); assert.equal(vm.savedCopyName, '合同 (副本) (1).docx')
})

// #3071 review A: an upload that ends after the crash writes nothing into the reopened document's state.
const noCopy = () => { throw Object.assign(new Error('HTTP 409'), { status: 409, contentChanged: true, copy: { name: COPY } }) }
const down = () => { throw Object.assign(new Error('HTTP 503'), { status: 503, backendUnavailable: true }) }
const ends = { 'saved to a copy': [() => later(true), true], 'saved to the file': [fine, false], 'kept as a copy (changed on disk)': [noCopy, true],
  'refused, no copy made': [refused, false], 'server unreachable': [down, false] }
for (const [how, [outcome, named]] of Object.entries(ends)) {
  test('the engine crashes while a save is on its way, which then ends: ' + how, async () => {
    for (const shown of [false, true]) for (const typed of [false, true]) {
      let release, answer = () => new Promise((resolve, reject) => { release = () => { try { resolve(outcome()) } catch (e) { reject(e) } } })
      const { vm, uploads } = editable(() => answer())
      vm.engineNotice = ''
      const restart = crashable(vm)
      const saving = vm.autoSave()
      while (!release) await new Promise(resolve => setImmediate(resolve))
      await vm.onGuestProcessGone('crashed')
      const renewal = vm._engineRenewal
      assert.deepEqual([renewal.unsaved, renewal.unsure], [false, true], 'not known yet whether the last edits were written')
      restart(); vm.statusKey = 'ready'
      if (shown) { vm._engineRenewal = null; vm.engineNotice = 'recovered' } // the recovery notice is already on screen
      if (typed) vm.type()
      const session = vm._lastSavedAt
      release(); await saving
      assert.equal(vm.statusKey, 'ready', 'the reopened document did not fail to save')
      assert.equal(bar(vm), typed ? 'editor.status.pendingSave' : bar(Object.assign(Object.create(vm), { dirty: false })))
      assert.deepEqual([vm.savedCopyName, vm.textLossCopyName, vm.diskConflictCopyName, vm.inputError], ['', '', '', ''], 'nothing is said about the text on screen')
      assert.deepEqual([vm.dirty, !!vm._savePaused, vm.localSaveReason, vm.diskConflictNotKept, vm.saving], [typed, false, null, false, false])
      assert.equal(vm._lastSavedAt, session)
      const line = 'editor.engineCopyKept' + JSON.stringify({ name: COPY })
      if (shown) assert.equal(vm.engineNotice, named ? 'recovered ' + line : 'recovered')
      else assert.equal(renewal.copyName, named ? COPY : '', 'the recovery notice names the copy that holds the earlier edits')
      answer = second
      if (!typed) vm.type()
      assert.ok(vm._saveTimer, 'the ordinary autosave is scheduled')
      await vm.autoSave()
      assert.equal(uploads.length, 2); assert.equal(vm.savedCopyName, '合同 (副本) (1).docx')
    }
  })
}

test('the engine crashes while the document is being exported: the next edit is saved as usual', async () => {
  const { vm, uploads } = editable(second)
  const restart = crashable(vm)
  let stop
  vm.executor = { dispose() { stop(Object.assign(new Error('disposed'), { code: 'EDITOR_DISPOSED' })) },
    executeCommand: () => new Promise((_, reject) => { stop = reject }) }
  const saving = vm.autoSave()
  while (!stop) await new Promise(resolve => setImmediate(resolve))
  await vm.onGuestProcessGone('crashed'); await saving
  assert.deepEqual([vm.dirty, !!vm._savePaused, uploads.length], [false, false, 0])
  restart(); vm.statusKey = 'ready'
  vm.type()
  assert.ok(vm._saveTimer, 'the ordinary autosave is scheduled')
  await vm.autoSave()
  assert.equal(uploads.length, 1); assert.equal(vm.savedCopyName, '合同 (副本) (1).docx')
})

// #3071 review B
test('the engine crashes after no copy could be made: the failure is over and the next edit is saved as usual', async () => {
  let answer = refused
  const { vm, uploads } = editable(() => answer())
  vm.saveRetryAllowed = () => true
  const restart = crashable(vm)
  await vm.autoSave()
  assert.deepEqual([vm._savePaused, vm.localSaveReason, !!vm._saveRetryTimer], [true, 'TEXT_LOSS_NOT_KEPT', true])
  await vm.onGuestProcessGone('crashed')
  assert.equal(vm._engineRenewal.unsaved, true, 'the recovery notice says the edits are gone')
  assert.deepEqual([vm._savePaused, vm.localSaveReason, vm.diskConflictNotKept, vm._saveRetryKind, vm._saveRetryTimer, vm.saveRetryDelaySec],
    [false, null, false, null, null, 0])
  restart(); vm.statusKey = 'ready'; answer = second
  vm.type()
  assert.equal(bar(vm), 'editor.status.pendingSave')
  assert.ok(vm._saveTimer, 'the ordinary autosave is scheduled')
  await vm.autoSave()
  assert.equal(uploads.length, 2); assert.equal(vm.savedCopyName, '合同 (副本) (1).docx')
})

// A late "saved" must not become the reopened document's base: its next save would write over these edits unseen.
test('the engine crashes while a save is on its way: its hash does not become the base of the reopened document', async () => {
  for (const crash of [false, true]) {
    const { vm } = editable(fine)
    const restart = crashable(vm)
    vm.uploadBytes = options.methods.uploadBytes
    vm._diskBase = { fileId: 7, sha: 'before' }
    let xhr
    const real = globalThis.XMLHttpRequest
    globalThis.XMLHttpRequest = class { constructor() { xhr = this } open() {} setRequestHeader() {} send() {} }
    try {
      const sent = vm.uploadBytes('/upload/7', new Uint8Array([1]), 'a.docx')
      while (!xhr) await new Promise(resolve => setImmediate(resolve))
      if (crash) { await vm.onGuestProcessGone('crashed'); restart() }
      Object.assign(xhr, { status: 200, response: JSON.stringify({ code: 0, sha256: 'after' }) }); xhr.onload()
      await sent
      assert.equal(vm._diskBase.sha, crash ? 'before' : 'after')
    } finally { globalThis.XMLHttpRequest = real }
  }
})

test('a save that reaches the file itself ends the copy state', async () => {
  let answer = later
  const { vm } = editable(() => answer())
  await vm.autoSave()
  answer = fine
  vm.type()
  await vm.autoSave()
  assert.equal(vm.dirty, false)
  assert.deepEqual([vm.savedCopyName, vm.textLossCopyName, vm.textLossPreviousName], ['', '', ''])
})

test('all 20 languages name the copy wherever the text says where the edits are', async () => {
  const dir = new URL('../../src/locales/', import.meta.url)
  const locales = readdirSync(dir).filter(d => /^[a-z]{2}-[A-Z]{2}$/.test(d))
  assert.equal(locales.length, 20)
  for (const locale of locales) {
    const m = (await import(new URL(`${locale}/editor.js`, dir).href)).default
    for (const text of [m.status.savedToCopy, m.copyCloseBody, m.engineCopyKept, m.openLoss.copy]) assert.equal(text.split('{name}').length, 2, locale)
    assert.equal(m.textLoss.previousLeft.split('{previous}').length, 2, locale)
    assert.ok(m.copyCloseTitle && m.copyOnlyLeave, locale)
  }
})

// The buttons the save bar shows when nothing is being saved (the template's v-if chain).
function barButtons(vm) {
  const out = []
  if (vm.statusKey === 'saveFailed' || vm.statusKey === 'movedSaveFailed') out.push('retry')
  if (vm.statusKey === 'movedSaveFailed') out.push('saveCopyAs')
  if (vm.diskConflictNotKept && vm.statusKey !== 'movedSaveFailed') out.push('saveCopyAs')
  if (vm.invalidDocxCopied && vm.localSaveReason === 'DOCX_INVALID_XML') out.push('saveCopy')
  return out
}

test('a refused save, then a file check that kept a copy: the bar offers that copy only, not "Save as…" as well', async () => {
  const { vm } = makeVm({ exportXml: () => GOOD, upload: refused })
  assert.equal(await vm.saveDocument(), false)
  assert.deepEqual(barButtons(vm), ['retry', 'saveCopyAs'])
  vm.noteInvalidDocxSave(null, await docx(GOOD))
  assert.deepEqual(barButtons(vm), ['retry', 'saveCopy'])
  assert.deepEqual(prompts(vm), [options.computed.localContentSaveText.call(vm)], 'one prompt')
})

test('a save kept in a copy clears an earlier save\'s prompt, as a save to the file itself does', async () => {
  const { vm } = makeVm({ exportXml: () => GOOD, upload: copied })
  Object.assign(vm, { officeLossWaiting: true, officeRecoveryError: 'earlier', invalidDocxCopied: true, _invalidDocxCopy: { bytes: new Uint8Array(1) } })
  assert.equal(await vm.saveDocument(), false)
  assert.deepEqual([vm.officeLossWaiting, vm.officeRecoveryError, vm.invalidDocxCopied, vm._invalidDocxCopy], [false, '', false, null])
  assert.deepEqual(prompts(vm), ['editor.textLoss.copySaved'])
})
