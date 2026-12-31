// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#3186, low-memory path through the real pool: the editor borrows its second engine from the real
// librePool.js with host.systemMemory forced to a small machine (useConservativeLibrePool on). No hidden engine is
// started, the file is marked "unchecked" with the notice, and the save carries textBaseline=unchecked.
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

const poolSrc = readFileSync(new URL('../../src/pages/project-overview/librePool.js', import.meta.url), 'utf8')
const GiB = 1024 ** 3
function realPool(totalBytes, platform, sample) {
  const b = poolSrc.replace(/^\s*import[\s\S]*?from\s*'[^']*'\s*$/gm, '').replace(/export const librePoolMethods = \{/, 'return {')
  const hostObj = { systemMemory: { totalBytes, ...(sample ? { sample } : {}) }, ...(platform ? { chrome: { platform } } : {}) }
  const methods = new Function('isDesktopHost', 'host', 'setTimeout', 'clearTimeout', b)(() => true, hostObj, setTimeout, clearTimeout)
  const pool = { libreLruKeys: [], libreSpares: [], _libreRefs: {}, _libreExecMap: {}, pdfKeepAliveKeys: [], leftFiles: [], rightFiles: [],
    splitMode: false, activeFileIdLeft: null, activeFileIdRight: null, useLibreEditor: () => true }
  for (const [k, fn] of Object.entries(methods)) pool[k] = fn.bind(pool)
  pool.acquired = 0
  pool.acquireLibreHiddenInstance = async () => { pool.acquired++; return { run: async () => ({ success: true, via: 'file', baselineBytes: await pack(GOOD) }) } }
  return pool
}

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

const recheck = (key) => ({ recheck: { bytes: ENGINE_BYTES.slice(), key } })
const tick = () => new Promise(r => setTimeout(r, 5))

for (const [name, total, platform, sample] of [
  ['8 GiB machine', 8 * GiB],
  ['Windows 11 GiB with a live memory sample', 11 * GiB, 'win32', () => ({ availableBytes: 4 * GiB })],
]) {
  test(name + ': no hidden engine, the file is marked unchecked with the notice', async () => {
    const pool = realPool(total, platform, sample)
    const spares = JSON.stringify(pool.libreSpares)
    const { vm, uploads } = makeVm()
    vm.borrowHiddenEngine = pool.borrowLibreRecheckEngine
    vm.returnHiddenEngine = pool.returnLibreRecheckEngine
    vm.postBaseline = async () => { throw new Error('the backend is not asked without a second check') }
    const v = await vm.startBaselineVerdict(recheck('k-low-' + total), { fileId: 7, diskShaP: SHA }).promise
    assert.equal(pool.acquired, 0, 'no hidden engine borrowed')
    assert.equal(JSON.stringify(pool.libreSpares), spares, 'pool untouched')
    assert.deepEqual([v.verdict, v.sha], ['unchecked', SHA])
    assert.deepEqual(lines(vm), ['editor.openLoss.unverified', 'editor.openLoss.unverifiedKept'])
    await vm.saveDocument()
    assert.match(uploads[0], new RegExp('&textBaseline=unchecked&baselineSha=' + SHA + '$'))
  })
}

test('48 GiB machine (control): the same file borrows a hidden engine and gives it back', async () => {
  const pool = realPool(48 * GiB)
  const { vm } = makeVm()
  vm.borrowHiddenEngine = pool.borrowLibreRecheckEngine
  let returned = 0
  vm.returnHiddenEngine = h => { returned++; pool.returnLibreRecheckEngine(h) }
  vm.postBaseline = async () => ({ verdict: 'clean', kinds: [] })
  const v = await vm.startBaselineVerdict(recheck('k-big'), { fileId: 7, diskShaP: SHA }).promise
  assert.equal(pool.acquired, 1)
  assert.equal(returned, 1)
  assert.equal(v.verdict, 'clean')
})
