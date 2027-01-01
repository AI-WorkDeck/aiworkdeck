// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#3186: a Word file whose open-time check broke the user's engine is checked again in a second, hidden engine
// borrowed from the workbench. A check that cannot be done (no engine to spare, low memory, the second engine fails,
// a password) tells the user; the save writes the file and the backend keeps the file as opened ("恢复原件").
import * as barriers from '../../src/utils/checkpointSaveBarrier.js'
import { observeLocalContentBackend, createLocalContentSave, saveLocalContent } from '../../src/utils/localContentProtocol.js'
import { createRelayExecutor } from '../../src/composables/zetaOfficeRelay.js'
import { withEngineShape } from '../../src/utils/docxEngineShape.js'
import { INVALID_DOCX } from '../../src/utils/docxSaveGuard.js'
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


const ENGINE_BYTES = new Uint8Array([80, 75, 3, 4, 1, 2, 3])
async function loaded() { return { success: true, via: 'file', baselineBytes: await pack(GOOD) } }

// a hidden engine as the workbench lends it: counts what is borrowed and given back
function lend(vm, { reply = loaded, hold = null, none = false } = {}) {
  const pool = { borrowed: 0, returned: 0, runs: [] }
  vm.borrowHiddenEngine = async () => {
    if (none) return null
    pool.borrowed++
    const handle = { run: async (action, params, opts) => { pool.runs.push({ action, params, opts }); if (hold) await hold.promise; return reply() } }
    return handle
  }
  vm.returnHiddenEngine = () => { pool.returned++ }
  return pool
}
const recheck = (key) => ({ recheck: { bytes: ENGINE_BYTES.slice(), key } })
const tick = () => new Promise(r => setTimeout(r, 5))

test('the second engine checks the bytes as opened; its lossy answer is shown and the save goes as lossy', async () => {
  const { vm, uploads } = makeVm()
  const pool = lend(vm)
  const asked = []
  vm.postBaseline = async (url, bytes, name, opened) => { asked.push({ url, opened }); return { verdict: 'lossy', kinds: ['picture'] } }
  const entry = vm.startBaselineVerdict(recheck('k-lossy'), { fileId: 7, name: '合同.docx', diskShaP: Promise.resolve(SHA) })
  const v = await entry.promise
  assert.equal(v.verdict, 'lossy')
  assert.deepEqual(pool.runs.map(r => [r.action, r.params.baseline, r.opts.timeoutMs]), [['load_document', true, 180000]])
  assert.deepEqual([...asked[0].opened], [...ENGINE_BYTES], 'the bytes as opened go with the request')
  assert.match(asked[0].url, new RegExp('text-baseline\\?sha=' + SHA))
  assert.deepEqual([pool.borrowed, pool.returned], [1, 1], 'the engine is given back')
  assert.deepEqual(vm.openNotice, { kinds: ['picture'], copyName: '', savedBefore: false })
  assert.ok(lines(vm).includes('editor.openLoss.originalKept'))
  assert.equal(await vm.saveDocument(), true)
  assert.match(uploads[0], /&textBaseline=lossy&baselineSha=/)
})

test('a clean answer from the second engine: no notice, the save goes as clean', async () => {
  const { vm, uploads } = makeVm()
  lend(vm)
  vm.postBaseline = async () => ({ verdict: 'clean', kinds: [] })
  await vm.startBaselineVerdict(recheck('k-clean'), { fileId: 7, diskShaP: SHA }).promise
  assert.equal(vm.openNotice, null)
  assert.deepEqual(lines(vm), [])
  await vm.saveDocument()
  assert.match(uploads[0], /&textBaseline=clean&/)
})

test('could not check: no engine to spare (low memory), no lender, the second engine fails or traps: notice and unchecked', async () => {
  const cases = [
    ['no engine to spare (8 GB)', vm => lend(vm, { none: true })],
    ['no lender in this host', () => null],
    ['the second engine fails', vm => lend(vm, { reply: async () => ({ success: false, code: 'EDITOR_RESULT_TIMEOUT' }) })],
    ['the second engine traps in the export', vm => lend(vm, { reply: async () => ({ success: true, baselineError: 'RuntimeError: call stack exhausted' }) })],
    ['the backend has no answer', vm => { lend(vm); vm.postBaseline = async () => { throw new Error('text baseline HTTP 409') } }],
  ]
  let n = 0
  for (const [name, setup] of cases) {
    const { vm, uploads } = makeVm()
    setup(vm)
    vm.postBaseline ||= async () => { throw new Error('not asked') }
    const v = await vm.startBaselineVerdict(recheck('k-fail-' + n++), { fileId: 7, diskShaP: SHA }).promise
    assert.deepEqual([v.verdict, v.sha], ['unchecked', SHA], name)
    assert.deepEqual(lines(vm), ['editor.openLoss.unverified', 'editor.openLoss.unverifiedKept'], name)
    await vm.saveDocument()
    assert.match(uploads[0], new RegExp('&textBaseline=unchecked&baselineSha=' + SHA + '$'), name)
  }
})

test('a second engine that failed on these bytes is not borrowed again for them', async () => {
  const { vm } = makeVm()
  const pool = lend(vm, { reply: async () => ({ success: false, code: 'EDITOR_ENGINE_FAILED' }) })
  await vm.startBaselineVerdict(recheck('k-once'), { fileId: 7, diskShaP: SHA }).promise
  await vm.startBaselineVerdict(recheck('k-once'), { fileId: 7, diskShaP: SHA }).promise
  assert.equal(pool.borrowed, 1)
  await vm.startBaselineVerdict(recheck('k-once-changed'), { fileId: 7, diskShaP: SHA }).promise
  assert.equal(pool.borrowed, 2, 'changed bytes are tried')
})

test('a password-protected Word file shows the same could-not-check lines', async () => {
  const { vm } = makeVm()
  await vm.startBaselineVerdict('unchecked', { fileId: 7, diskShaP: SHA }).promise
  assert.deepEqual(lines(vm), ['editor.openLoss.unverified', 'editor.openLoss.unverifiedKept'])
  vm.revisionsNotShown = true
  assert.deepEqual(lines(vm), ['editor.openLoss.unverified', 'editor.openLoss.unverifiedKept', 'editor.revisionsNotShown'])
})

test('past the 65 s gate the save writes the file as unchecked; a later lossy answer says so and the next save goes as lossy', async () => {
  const { vm, uploads } = makeVm()
  const hold = deferred()
  const pool = lend(vm, { hold })
  vm.postBaseline = async () => ({ verdict: 'lossy', kinds: ['comment'] })
  vm.startBaselineVerdict(recheck('k-late'), { fileId: 7, diskShaP: SHA })
  await tick()
  mock.timers.enable({ apis: ['setTimeout'] })
  let saving
  try {
    saving = vm.saveDocument()
    await Promise.resolve(); await Promise.resolve()
    assert.equal(vm.waitingVerdict, true)
    assert.equal(bar(vm), 'editor.status.checkingFile', 'the bar says the file is being checked while the save waits')
    mock.timers.tick(64999)
    assert.equal(vm.waitingVerdict, true)
    mock.timers.tick(1)
  } finally { mock.timers.reset() }
  assert.equal(await saving, true)
  assert.match(uploads[0], /&textBaseline=unchecked$/, 'the first save writes the file (unchecked needs no sha)')
  assert.equal(vm._baselineVerdict.wroteFile, true)
  hold.resolve()
  await vm._baselineVerdict.promise
  assert.deepEqual(vm.openNotice, { kinds: ['comment'], copyName: '', savedBefore: true })
  assert.ok(lines(vm).includes('editor.openLoss.savedBeforeCheck'))
  assert.ok(!lines(vm).includes('editor.openLoss.originalKept'))
  vm.dirty = true
  await vm.saveDocument()
  assert.match(uploads[1], /&textBaseline=lossy&/, 'every later save goes to the copy')
  assert.equal(pool.returned, 1)
})

test('the gate with no second check still saves as none', async () => {
  const { vm } = makeVm()
  mock.timers.enable({ apis: ['setTimeout'] })
  try {
    vm._baselineVerdict = { fileId: 7, settled: null, promise: new Promise(() => {}) }
    const waiting = vm.awaitBaselineVerdict(7)
    mock.timers.tick(65000)
    assert.deepEqual((await waiting).verdict, { verdict: 'none', kinds: [], sha: null })
  } finally { mock.timers.reset() }
})

test('closing or switching the file while the second engine works gives it back at once', async () => {
  // the editor's file watcher and beforeUnmount both drop the check
  assert.match(String(options.beforeUnmount), /this\.dropBaselineVerdict\(\)/)
  assert.match(String(options.watch.file.handler || options.watch.file), /this\.dropBaselineVerdict\(\)/)
  for (const how of ['another load', 'drop (file switch, close)']) {
    const { vm } = makeVm()
    const hold = deferred()
    const pool = lend(vm, { hold })
    vm.postBaseline = async () => { throw new Error('not asked after a drop') }
    const entry = vm.startBaselineVerdict(recheck('k-drop-' + how), { fileId: 7, diskShaP: SHA })
    await tick()
    assert.deepEqual([pool.borrowed, pool.returned], [1, 0], how)
    if (how === 'another load') vm.startBaselineVerdict(null, { fileId: 7 })
    else vm.dropBaselineVerdict()
    assert.equal(pool.returned, 1, how + ': given back before the second engine answers')
    hold.resolve()
    const v = await entry.promise
    assert.equal(v.verdict, 'unchecked', how)
    assert.equal(pool.returned, 1, how + ': given back once')
    assert.equal(vm.openNotice, null, how + ': nothing shown for a dropped check')
  }
})

test('dropped while still waiting for an engine: the lender is told to stop', async () => {
  const { vm } = makeVm()
  let cancelled = null
  vm.borrowHiddenEngine = async ({ isCancelled }) => { await tick(); cancelled = isCancelled(); return null }
  vm.returnHiddenEngine = () => {}
  vm.startBaselineVerdict(recheck('k-wait'), { fileId: 7, diskShaP: SHA })
  vm.dropBaselineVerdict()
  await tick(); await tick()
  assert.equal(cancelled, true)
})

// dev-board#3186 review (must-fix 1): the user's engine crashes while a save waits for the second check
function crashable(vm) {
  vm.currentRevisionView = () => null
  vm.remountEditor = async () => { // the reopened engine: a new executor
    vm.remounted = (vm.remounted || 0) + 1
    let receive
    vm.executor = createRelayExecutor({ subscribe: fn => { receive = fn; return () => {} }, send: async msg => {
      const result = msg.action === 'export_document' ? { success: true, bytes: await pack(GOOD) } : { success: true, kind: 'writer', settled: true }
      queueMicrotask(() => receive({ __lo: 'lo-relay', type: 'result', reqId: msg.reqId, result }))
    } })
  }
  vm.scheduleAutoSave = () => { vm.autoSaveScheduled = (vm.autoSaveScheduled || 0) + 1 }
}

test('the engine crashes while a save waits for the second check: the engine is given back and the save lets go at once', async () => {
  for (const storm of [false, true]) {
    const { vm } = makeVm()
    crashable(vm)
    const hold = deferred()
    const pool = lend(vm, { hold })
    vm.postBaseline = async () => ({ verdict: 'clean', kinds: [] })
    if (storm) vm._guestGoneAt = Date.now() - 1000 // a second crash within 10 s: no restart
    vm.startBaselineVerdict(recheck('k-crash-' + storm), { fileId: 7, diskShaP: SHA })
    await tick()
    vm._dirtySince = Date.now() - 20000
    const saving = vm.autoSave()
    await tick()
    assert.deepEqual([vm.saving, vm.waitingVerdict, pool.returned], [true, true, 0], 'storm=' + storm)
    const gone = vm.onGuestProcessGone('crashed')
    assert.equal(pool.returned, 1, 'storm=' + storm + ': the second engine is given back before the restart')
    await gone
    await tick()
    assert.equal(vm.waitingVerdict, false, 'storm=' + storm + ': the bar no longer says the file is being checked')
    assert.equal(vm.saving, false, 'storm=' + storm + ': the old save let go without the check answering')
    await saving
    if (!storm) {
      vm.dirty = true
      vm._dirtySince = Date.now()
      const before = vm._baselineVerdict
      assert.equal(before, null, 'the dropped check is gone')
      assert.equal(await vm.saveDocument(), true, 'Cmd+S after the restart is not held by the old wait')
    }
    hold.resolve()
    await tick()
    assert.equal(pool.returned, 1, 'storm=' + storm + ': given back once')
  }
})

test('an old wait that ends after the restart does not mark what was typed since as saved', async () => {
  const { vm, uploads } = makeVm()
  crashable(vm)
  const hold = deferred()
  lend(vm, { hold })
  vm.postBaseline = async () => ({ verdict: 'clean', kinds: [] })
  vm.startBaselineVerdict(recheck('k-stale'), { fileId: 7, diskShaP: SHA })
  await tick()
  vm.savedThisSession = true
  vm._dirtySince = Date.now() - 20000
  const saving = vm.autoSave()
  await tick()
  assert.equal(vm.waitingVerdict, true)
  const gone = vm.onGuestProcessGone('crashed')
  // typed into the reopened document before the old wait has ended
  const typedAt = Date.now()
  vm.dirty = true
  vm._dirtySince = typedAt
  await gone
  hold.resolve()
  await saving
  await tick()
  assert.equal(vm.dirty, true, 'what was typed after the restart is still unsaved')
  assert.equal(vm._dirtySince, typedAt)
  assert.equal(vm.waitingVerdict, false)
  assert.equal(vm.saving, false)
  assert.notEqual(bar(vm), 'editor.status.saved', 'the bar does not say saved')
  vm._dirtySince = Date.now() - 20000
  await vm.autoSave()
  assert.equal(uploads.length, 1, 'autosave still writes what was typed')
  assert.equal(vm.dirty, false)
})
