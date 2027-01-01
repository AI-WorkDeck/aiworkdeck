// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2775: the editor sends what it loaded/saved as baseSha256; a 409 CONTENT_CHANGED_ON_DISK keeps the
// edits in a copy, names it and reloads; a clean editor picks up a disk change when the file tree refreshes.
import * as barriers from '../../src/utils/checkpointSaveBarrier.js'
import { observeLocalContentBackend } from '../../src/utils/localContentProtocol.js'
import { test, afterEach } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createHash } from 'node:crypto'

const SOURCE_URL = process.env.DISK_CONFLICT_EDITOR_SOURCE || new URL('../../src/components/LibreOfficeEditor.vue', import.meta.url)
const source = readFileSync(SOURCE_URL, 'utf8')
const body = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>'))
  .replace(/^import OfficeNavigation .*$/m, 'const OfficeNavigation = {}')
  .replace(/^import .*$/gm, '').replace(/export default \{/, 'return {')
const sha = (s) => createHash('sha256').update(s).digest('hex')
const liveVms = []
afterEach(() => { for (const vm of liveVms.splice(0)) { vm._backendHealthDisposed = true; clearTimeout(vm._saveRetryTimer); clearTimeout(vm._saveTimer) } })

function makeVm(extra = {}) {
  const options = new Function(...Object.keys(barriers), 'ReviewPanel', 'EditorToolbar', 'EvidenceStaleBar', 'getFileWriteUrl', 'getFileBytesUrl',
    'getCloudWriteHeaders', 'stampApplication', 'documentStampApplication', 'observeLocalContentBackend', 'uni', body)(...Object.values(barriers),
    null, null, null, id => '/upload/' + id, id => '/download/' + id, async () => ({}),
    async (bytes) => bytes, async () => null, observeLocalContentBackend, { $emit() {}, $on() {}, $off() {} })
  const vm = {
    ready: true, active: true, file: { id: 7, name: '合同.docx' }, projectId: 3, statusKey: 'ready',
    dirty: true, saving: false, _dirtySince: Date.now(), $t: (k, p) => p ? k + JSON.stringify(p) : k,
    executor: { executeCommand: async (action) => action === 'get_doc_kind' ? { success: true, kind: 'writer', settled: true } : ({ success: true, bytes: [1, 2, 3] }) },
  }
  for (const [k, fn] of Object.entries(options.methods)) vm[k] = fn.bind(vm)
  vm.realUploadBytes = options.methods.uploadBytes.bind(vm)
  Object.assign(vm, { appendLog() {}, scheduleAnchorCheck() {}, noteViewPosition() {}, uploadBytes: async () => {} }, extra)
  liveVms.push(vm)
  return vm
}

test('every save sends the loaded hash as baseSha256 and the answered hash becomes the next base', async () => {
  // The real uploadBytes reads sha256 from the answer (the call site is the same on 0.99 and later releases).
  const urls = []
  const saved = globalThis.XMLHttpRequest
  globalThis.FormData = globalThis.FormData || class { append() {} }
  globalThis.XMLHttpRequest = class {
    open(method, url) { urls.push(url) } setRequestHeader() {}
    send() { this.status = 200; this.response = JSON.stringify({ code: 0, sha256: sha('saved ' + urls.length) }); queueMicrotask(() => this.onload()) }
  }
  try {
    const vm = makeVm(); vm.uploadBytes = vm.realUploadBytes
    vm.officeLossConsent = () => []
    vm._diskBase = { fileId: 7, sha: sha('opened') }
    assert.equal(await vm.saveDocument(), true)
    assert.match(urls[0], new RegExp('[?&]baseSha256=' + sha('opened') + '(&|$)'))
    assert.deepEqual(vm._diskBase, { fileId: 7, sha: sha('saved 1') })
    vm.dirty = true
    assert.equal(await vm.saveDocument(), true)
    assert.match(urls[1], new RegExp('[?&]baseSha256=' + sha('saved 1') + '(&|$)'))
  } finally { globalThis.XMLHttpRequest = saved }
})

test('no base for this file (or an old backend without sha256 in the answer): the save is sent as before', async () => {
  const urls = []
  const vm = makeVm({ uploadBytes: async (url) => { urls.push(url); return '{"code":0}' } })
  vm._diskBase = { fileId: 99, sha: sha('other file') }
  assert.equal(await vm.saveDocument(), true)
  assert.doesNotMatch(urls[0], /baseSha256/)
  assert.deepEqual(vm._diskBase, { fileId: 99, sha: sha('other file') })
})

test('409 CONTENT_CHANGED_ON_DISK with a copy: names the copy, reloads the file, no failure, no retry', async () => {
  let reloads = 0
  const vm = makeVm({
    uploadBytes: async () => { throw Object.assign(new Error('HTTP 409'), { status: 409, contentChanged: true, copy: { fileId: 8, name: '合同 (我的修改).docx' } }) },
    reloadFromBackend: async () => { reloads++; return true },
  })
  vm._diskBase = { fileId: 7, sha: sha('opened') }
  await vm.autoSave()
  assert.equal(reloads, 1)
  assert.equal(vm.diskConflictCopyName, '合同 (我的修改).docx')
  assert.notEqual(vm.statusKey, 'saveFailed'); assert.notEqual(vm.statusKey, 'movedSaveFailed')
  assert.equal(vm._saveRetryKind, null); assert.equal(vm._saveRetryTimer ?? null, null)
})

test('409 CONTENT_CHANGED_ON_DISK without a copy: edits stay, save fails with the reason and the save-as link, no reload', async () => {
  let reloads = 0
  const vm = makeVm({
    uploadBytes: async () => { throw Object.assign(new Error('HTTP 409'), { status: 409, contentChanged: true, copy: null }) },
    reloadFromBackend: async () => { reloads++; return true },
  })
  vm._diskBase = { fileId: 7, sha: sha('opened') }
  await vm.autoSave()
  assert.equal(reloads, 0)
  assert.equal(vm.dirty, true); assert.equal(vm.statusKey, 'saveFailed')
  assert.equal(vm.diskConflictNotKept, true); assert.equal(vm.inputError, 'editor.diskConflict.notKept')
  assert.equal(vm._saveRetryKind, null)
  assert.match(source, /v-if="diskConflictNotKept && statusKey !== 'movedSaveFailed' && !saving" class="libre-save-retry" @tap="saveCopyAs"/)
})

test('uploadBytes turns the 409 answer into contentChanged + copy, and other 409s stay as they were', async () => {
  const answers = [
    { status: 409, body: { code: -1, reason: 'CONTENT_CHANGED_ON_DISK', writeState: 'not_started', currentSha256: sha('add-in'), copy: { fileId: 8, name: 'a (my changes).docx' } } },
    { status: 409, body: { code: -1, reason: 'FILE_MOVED' } },
    { status: 200, body: { code: 0, sha256: sha('x') } },
  ]
  const saved = globalThis.XMLHttpRequest
  globalThis.FormData = globalThis.FormData || class { append() {} }
  globalThis.XMLHttpRequest = class {
    open() {} setRequestHeader() {}
    send() { const a = answers.shift(); this.status = a.status; this.response = JSON.stringify(a.body); queueMicrotask(() => this.onload()) }
  }
  try {
    const vm = makeVm(); vm.uploadBytes = vm.realUploadBytes
    vm.officeLossConsent = () => []
    const first = await vm.uploadBytes('/u', new Uint8Array([1]), 'a.docx').catch(e => e)
    assert.equal(first.contentChanged, true); assert.equal(first.copy.name, 'a (my changes).docx'); assert.equal(first.currentSha256, sha('add-in'))
    assert.equal(first.saveNotPublished, false); assert.equal(first.staleSave, false)
    const second = await vm.uploadBytes('/u', new Uint8Array([1]), 'a.docx').catch(e => e)
    assert.equal(second.contentChanged, false); assert.equal(second.copy, undefined); assert.equal(second.reason, 'FILE_MOVED')
    assert.equal(JSON.parse(await vm.uploadBytes('/u', new Uint8Array([1]), 'a.docx')).sha256, sha('x'))
  } finally { globalThis.XMLHttpRequest = saved }
})

test('a clean editor reloads when the bytes on disk changed; same bytes, unsaved edits or a recent check do nothing', async () => {
  let reloads = 0, downloads = 0, disk = 'opened'
  const vm = makeVm({
    dirty: false,
    fetchArrayBuffer: async () => { downloads++; return new TextEncoder().encode(disk).buffer },
    reloadFromBackend: async () => { reloads++; return true },
  })
  vm._diskBase = { fileId: 7, sha: sha('opened') }
  assert.equal(await vm.checkDiskChanged(), false)
  assert.equal(downloads, 1); assert.equal(reloads, 0)
  disk = 'from add-in'
  assert.equal(await vm.checkDiskChanged(), false, 'checked less than 5 s ago')
  assert.equal(downloads, 1)
  vm._diskCheckedAt = 0
  vm.dirty = true
  assert.equal(await vm.checkDiskChanged(), false)
  assert.equal(downloads, 1, 'unsaved edits: the save path handles it')
  vm.dirty = false
  assert.equal(await vm.checkDiskChanged(), true)
  assert.equal(downloads, 2); assert.equal(reloads, 1)
  // edits that start while the download is in flight win: no reload
  vm._diskCheckedAt = 0
  vm.fetchArrayBuffer = async () => { downloads++; vm.dirty = true; return new TextEncoder().encode('again').buffer }
  assert.equal(await vm.checkDiskChanged(), false)
  assert.equal(reloads, 1)
})

test('contentSha256 answers lowercase hex like the backend', async () => {
  const vm = makeVm()
  assert.equal(await vm.contentSha256(new TextEncoder().encode('abc')), sha('abc'))
})

test('loadDocument hashes the downloaded bytes and only desktop file-tree refreshes trigger the check', () => {
  // Hashing starts before load_document and is not awaited (no extra step in loading).
  assert.match(source, /diskShaP = globalThis\.crypto\.subtle\.digest\('SHA-256', buf \|\| new ArrayBuffer\(0\)\)/)
  assert.doesNotMatch(source, /await diskShaP/)
  assert.equal(source.split('        setDiskBase()\n').length - 1, 1, 'empty-file success point')
  assert.equal(source.split('      setDiskBase()\n').length - 1, 2, 'both load success points')
  // A save that answered meanwhile keeps its newer base; a later load owns the field.
  assert.match(source, /if \(sha && this\._diskBase === null && seq === \(this\._docLoadSeq \|\| 0\) && this\.file\?\.id === fileId\)/)
  assert.match(source, /uni\.\$on\('awd:files-changed', this\._onFilesChanged\)/)
  assert.match(source, /uni\.\$off\('awd:files-changed', this\._onFilesChanged\)/)
  assert.match(source, /isDesktopHost\(\)\) this\.checkDiskChanged\(\)/)
})
