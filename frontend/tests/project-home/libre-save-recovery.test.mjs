// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { tellLoss } from '../../src/utils/untoldLoss.js'
import JSZip from 'jszip'
import { createRelayExecutor } from '../../src/composables/zetaOfficeRelay.js'
import { flushDirtyEditors } from '../../src/pages/project-overview/flushDirtyEditors.js'
import { createDesktopQuitGuard } from '../../src/utils/desktopQuitGuard.js'
import * as checkpointBarriers from '../../src/utils/checkpointSaveBarrier.js'
import { saveWithin } from '../../src/utils/engineWatch.js'
const barriers = { ...checkpointBarriers, saveWithin }
import { observeLocalContentBackend } from '../../src/utils/localContentProtocol.js'
// A6/C10：运行真实组件保存方法，控制导出/上传的在途顺序。
import { test, afterEach } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const source = readFileSync(new URL('../../src/components/LibreOfficeEditor.vue', import.meta.url), 'utf8')
const body = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>'))
  .replace(/^import OfficeNavigation .*$/m, 'const OfficeNavigation = {}')
  .replace(/^import .*$/gm, '').replace(/export default \{/, 'return {')
function makeVm(extra = {}, events = [], wait = setTimeout) {
  // stampApplication / documentStampApplication 是 B4 的打标链路，这里喂成「开关关着」，
  // 保存行为与打标前完全一致；打标本身另有 libre-save-generator-stamp.test.mjs。
  const options = new Function(...Object.keys(barriers), 'ReviewPanel', 'EditorToolbar', 'EvidenceStaleBar', 'getFileWriteUrl',
    'stampApplication', 'documentStampApplication', 'observeLocalContentBackend', 'uni', 'setTimeout', body)(...Object.values(barriers),
    null, null, null, id => '/upload/' + id,
    async (bytes) => bytes, async () => null, observeLocalContentBackend, { $emit: (...args) => events.push(args) }, wait)
  const vm = {
    ready: true, file: { id: 7, name: '证据清单.docx' }, statusKey: 'ready',
    dirty: true, saving: false, _dirtySince: Date.now(),
    appendLog() {}, scheduleAnchorCheck() {}, $t: k => k,
    // get_doc_kind settle answers like the real worker (#2657: flushSave takes clean only from settled:true)
    executor: { executeCommand: async (action) => action === 'get_doc_kind' ? { success: true, kind: 'writer', settled: true } : ({ success: true, bytes: [1, 2, 3] }) },
    uploadBytes: async () => {},
  }
  for (const [k, fn] of Object.entries(options.methods)) vm[k] = fn.bind(vm)
  // noteViewPosition (db#2193, tested in engine-heap-ceiling) would send one more command after a save
  Object.assign(vm, { appendLog() {}, scheduleAnchorCheck() {}, uploadBytes: async () => {}, noteViewPosition() {} }, extra)
  vm.saveText = () => options.computed.localContentSaveText.call(vm)
  liveVms.push(vm)
  return vm
}
// 失败后的退避重试定时器不能跨用例存活（B7）：每个用例结束即按卸载语义收掉。
const liveVms = []
afterEach(() => { for (const vm of liveVms.splice(0)) { vm._backendHealthDisposed = true; clearTimeout(vm._saveRetryTimer); clearTimeout(vm._saveTimer) } })
const deferred = () => { let resolve, reject; const promise = new Promise((a, b) => { resolve = a; reject = b }); return { promise, resolve, reject } }
const tick = () => new Promise(resolve => setTimeout(resolve, 0))

test('invalid DOCX never uploads, restores dirty after snapshot acknowledgement and blocks closing', async () => {
  let uploads = 0
  const vm = makeVm({
    executor: { executeCommand: async (action, params) => {
      vm.onSaveSnapshot({ saveSnapshotId: params.saveSnapshotId })
      return { success: false, code: 'DOCX_INVALID_XML', message: 'DOCX_INVALID_XML' }
    } },
    uploadBytes: async () => { uploads++ },
  })
  assert.equal(await vm.flushSave(), false)
  assert.equal(uploads, 0); assert.equal(vm.dirty, true)
  assert.equal(vm.statusKey, 'saveFailed'); assert.equal(vm.localSaveReason, 'DOCX_INVALID_XML')
  assert.equal(vm._savePaused, true); assert.equal(vm._saveRetryKind, null)
  assert.equal(await vm.saveCopyAs(), false)
  assert.equal(vm._copyExporting, false); assert.equal(uploads, 0)
  vm.legacyImport = true; vm.legacyProtected = 'docx'
  assert.equal(await vm.saveProtectedCopy(), false)
  assert.equal(vm.legacyCopyBusy, false); assert.equal(uploads, 0)
  vm.legacyImport = false; vm.legacyProtected = null
  vm.executor.executeCommand = async () => ({ success: true, bytes: [1, 2, 3] })
  assert.equal(await vm.retrySave(), true)
  assert.equal(vm.localSaveReason, null); assert.equal(vm.dirty, false)
})

test('a refused save with a copy offers it in the bar, asks once when the user saves, and never uploads it', async () => {
  const asked = [], copies = []
  let uploads = 0
  globalThis.showDialog = async options => { asked.push(options); return { confirm: true } }
  try {
    const copy = new Uint8Array([4, 5])
    const vm = makeVm({
      executor: { executeCommand: async () => ({ success: false, code: 'DOCX_INVALID_XML', message: 'DOCX_INVALID_XML', copy }) },
      uploadBytes: async () => { uploads++ },
      sealForStorage: async bytes => [...bytes, 9],
      saveOfficeRecoveryCopy: async record => { copies.push(record); return true },
    })
    await vm.autoSave(); await tick()
    assert.deepEqual([asked.length, vm.invalidDocxCopied], [0, true], 'while typing only the bar tells')
    assert.equal(await vm.retrySave(), false); await tick()
    assert.deepEqual(asked.map(o => [o.showCancel, o.confirmText]), [[undefined, 'editor.officeRecovery.saveCopy']])
    assert.deepEqual(copies, [{ fileName: '证据清单.docx', bytes: [4, 5, 9] }], 'sealed as the file was')
    assert.equal(vm.invalidDocxCopied, true); assert.equal(vm.dirty, true); assert.equal(vm.statusKey, 'saveFailed')
    await vm.retrySave(); await tick()
    assert.equal(asked.length, 1, 'once per document')
    await vm.saveInvalidDocxCopy()
    assert.equal(await vm.saveCopyAs(), true)
    assert.equal(copies.length, 3)
    assert.equal(uploads, 0)
  } finally { delete globalThis.showDialog }
})

test('a copy with an empty picture frame is said to perhaps not open in Word, by every way to save (dev-board#3237)', async () => {
  const copy = new Uint8Array([1]), asked = [], warning = ' editor.openLoss.copyMayNotOpen'
  globalThis.showDialog = async options => { asked.push(options.content); return {} }
  try {
    for (const reason of ['emptyPicture', undefined]) for (const save of ['autoSave', 'retrySave', 'flushSave', 'saveCopyAs', 'saveProtectedCopy']) {
      const vm = makeVm({ executor: { executeCommand: async () => ({ success: false, code: 'DOCX_INVALID_XML', message: 'DOCX_INVALID_XML', copy, reason }) }, $t: key => key, saveOfficeRecoveryCopy: async () => true })
      Object.defineProperty(vm, 'localContentSaveText', { get: vm.saveText })
      if (save === 'saveProtectedCopy') Object.assign(vm, { legacyImport: true, legacyProtected: 'docx' })
      asked.length = 0
      await vm[save](); await tick()
      assert.equal(vm.saveText().endsWith(warning), !!reason, save + ': ' + vm.saveText())
      for (const said of asked) assert.equal(said.endsWith(warning), !!reason, save)
    }
  } finally { delete globalThis.showDialog }
  const { readdirSync } = await import('node:fs'), locales = new URL('../../src/locales/', import.meta.url)
  for (const locale of readdirSync(locales).filter(name => /^[a-z]{2}-[A-Z]{2}$/.test(name))) {
    assert.match((await import(new URL(locale + '/editor.js', locales).href)).default.openLoss.copyMayNotOpen, /Word/, locale)
  }
})

test('a refused save without a copy says to copy the new text out, also when leaving', async () => {
  const answer = { success: false, code: 'DOCX_INVALID_XML', message: 'DOCX_INVALID_XML' }
  const vm = makeVm({ executor: { executeCommand: async () => answer }, $t: (key, params) => key + (params?.reason ? ':' + params.reason : '') })
  assert.equal(await vm.flushSave(), false)
  assert.equal(vm.saveText(), 'editor.invalidDocxNoCopy:editor.invalidDocxSave')
  answer.link = { link: 'a', paragraph: 'b' }
  await vm.flushSave()
  assert.equal(vm.saveText(), 'editor.invalidDocxNoCopy:editor.invalidDocxLink')
  answer.copy = new Uint8Array([1])
  await vm.flushSave()
  assert.equal(vm.saveText(), 'editor.invalidDocxCopied:editor.invalidDocxLink')
  const page = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
  assert.equal(page.split('content: refused.localContentSaveText || ').length, 3)
})

test('every language says the new text is not in the file and to copy it first', async () => {
  const { readdirSync } = await import('node:fs'), locales = new URL('../../src/locales/', import.meta.url), seen = new Set()
  for (const locale of readdirSync(locales).filter(name => /^[a-z]{2}-[A-Z]{2}$/.test(name))) {
    const { default: messages } = await import(new URL(locale + '/editor.js', locales).href)
    assert.match(messages.invalidDocxNoCopy || '', /^\{reason\}.{15,}/, locale)
    assert.match(messages.invalidDocxCopied || '', /^\{reason\}.*\{action\}.{8,}/, locale)
    seen.add(messages.invalidDocxNoCopy)
  }
  assert.equal(seen.size, 20)
})

test('不能确认可安全重试的保存失败留脏并暂停自动重试；继续输入也不重新排队，手动重试恢复', async () => {
  let exports = 0
  const vm = makeVm({
    executor: { executeCommand: async () => { exports++; return { success: true, bytes: [1] } } },
    uploadBytes: async () => { throw new Error('offline') },
  })
  await vm.autoSave()
  assert.equal(vm.dirty, true)
  assert.equal(vm.statusKey, 'saveFailed')
  assert.equal(vm._savePaused, true)
  vm.onDocModified()
  await vm.autoSave()
  assert.equal(exports, 1, '失败后的自动保存不得继续把导出堆到 worker 上')
  vm.uploadBytes = async () => {}
  assert.equal(await vm.retrySave(), true)
  assert.equal(vm.statusKey, 'ready')
  assert.equal(vm.dirty, false)
  assert.equal(vm._savePaused, false)
})

test('关闭等待有上限：保存仍在途就返回 false，迟到成功仍能落盘且不并发重试', async () => {
  const gate = deferred()
  let uploads = 0
  const vm = makeVm({ uploadBytes: async () => { uploads++; await gate.promise } })
  const pending = vm.autoSave()
  await tick()
  assert.equal(await vm.flushSave({ timeoutMs: 5 }), false)
  assert.equal(vm.saving, true)
  assert.equal(await vm.flushSave({ timeoutMs: 5 }), false)
  assert.equal(uploads, 1)
  gate.resolve()
  await pending
  await vm._flushPromise
  assert.equal(vm.saving, false)
  assert.equal(vm.dirty, false)
})

test('明确放弃后，迟到的导出不得上传；已经在途的上传会被取消', async () => {
  const gate = deferred()
  let uploads = 0, aborted = 0
  const vm = makeVm({
    executor: { executeCommand: () => gate.promise },
    uploadBytes: async () => { uploads++ },
    _saveXhr: { abort: () => { aborted++ } },
  })
  const pending = vm.autoSave()
  vm.discardPendingSave()
  gate.resolve({ success: true, bytes: [1] })
  await pending
  vm.onDocModified()
  await vm.autoSave()
  assert.equal(uploads, 0)
  assert.equal(aborted, 1)
  assert.equal(vm.saving, false)
})

test('关闭保存失败不得清掉 dirty，重试时保存当前完整内容', async () => {
  const vm = makeVm({ uploadBytes: async () => { throw new Error('offline') } })
  assert.equal(await vm.flushSave(), false)
  assert.equal(vm.dirty, true)
  vm.uploadBytes = async () => {}
  assert.equal(await vm.retrySave(), true)
  assert.equal(vm.dirty, false)
})

// The worker takes its snapshot after queued IME commits, not when the host enqueues export.
for (const laterEdit of [false, true]) {
  test(`导出前排队的输入算入本次保存，导出后的新输入仍留脏：${laterEdit}`, async () => {
    const gate = deferred()
    let event, token
    const vm = makeVm({
      executor: { executeCommand: async (action, params) => {
        token = params.saveSnapshotId
        vm.onDocModified() // queued IME commit completes after flush starts
        event({ __lo: 'lo-relay', type: 'save-snapshot', saveSnapshotId: token })
        assert.equal(vm.dirty, false, 'worker snapshot includes the earlier input')
        if (laterEdit) vm.onDocModified()
        // A duplicate acknowledgement must not erase input after the snapshot.
        event({ __lo: 'lo-relay', type: 'save-snapshot', saveSnapshotId: token })
        return { success: true, bytes: [1, 2, 3] }
      } },
      uploadBytes: async () => gate.promise,
    })
    vm.subscribeHostEvents({ subscribe(fn) { event = fn; return () => {} } })
    const pending = vm.flushSave()
    await tick()
    assert.ok(Number.isSafeInteger(token) && token > 0)
    gate.resolve()
    assert.equal(await pending, !laterEdit)
    assert.equal(vm.dirty, laterEdit)
    clearTimeout(vm._saveTimer)
  })
}

test('外部导出、错误保存编号和已结束的保存回调不得清掉输入', async () => {
  const gate = deferred()
  let event, token
  const vm = makeVm({ executor: { executeCommand: async (action, params) => {
    token = params.saveSnapshotId
    vm.onDocModified()
    event({ __lo: 'lo-relay', type: 'save-snapshot', saveSnapshotId: token + 1 })
    assert.equal(vm.dirty, true)
    await gate.promise
    return { success: false, message: 'export failed' }
  } } })
  vm.subscribeHostEvents({ subscribe(fn) { event = fn; return () => {} } })
  const pending = vm.flushSave()
  await tick(); gate.resolve()
  assert.equal(await pending, false)
  event({ __lo: 'lo-relay', type: 'save-snapshot', saveSnapshotId: token })
  assert.equal(vm.dirty, true)
  clearTimeout(vm._saveTimer)
})

for (const changed of ['file', 'project', 'context', 'checkpoint', 'reload', 'discard']) {
  test(`导出快照回调不影响已变化的保存上下文：${changed}`, async () => {
    const gate = deferred()
    let event, token
    const vm = makeVm({ projectId: 900,
      executor: { executeCommand: async (action, params) => {
        token = params.saveSnapshotId
        await gate.promise
        return { success: false }
      } },
    })
    vm.subscribeHostEvents({ subscribe(fn) { event = fn; return () => {} } })
    const pending = vm.flushSave()
    await tick()
    vm.onDocModified()
    if (changed === 'file') vm.file = { id: 8 }
    if (changed === 'project') vm.projectId = 901
    if (changed === 'context') vm._backendSaveContext = 1
    if (changed === 'checkpoint') vm._checkpointInvalidated = true
    if (changed === 'reload') vm._reloading = true
    if (changed === 'discard') vm._saveDiscarded = true
    event({ __lo: 'lo-relay', type: 'save-snapshot', saveSnapshotId: token })
    assert.equal(vm.dirty, true)
    gate.resolve(); assert.equal(await pending, false)
    clearTimeout(vm._saveTimer)
  })
}

test('导出快照已确认但上传失败仍保留输入待重试', async () => {
  let event
  const vm = makeVm({
    executor: { executeCommand: async (action, params) => {
      event({ __lo: 'lo-relay', type: 'save-snapshot', saveSnapshotId: params.saveSnapshotId })
      return { success: true, bytes: [1] }
    } },
    uploadBytes: async () => { throw new Error('offline') },
  })
  vm.subscribeHostEvents({ subscribe(fn) { event = fn; return () => {} } })
  assert.equal(await vm.flushSave(), false)
  assert.equal(vm.dirty, true)
  assert.equal(vm._savePaused, true)
})

test('上传请求具备超时和中止终态，不会永远保持 saving', async () => {
  let xhr
  class Xhr {
    constructor() { xhr = this }
    open() {} setRequestHeader() {} send() {}
  }
  const opts = new Function(...Object.keys(barriers), 'ReviewPanel', 'EditorToolbar', 'EvidenceStaleBar', 'getCloudWriteHeaders', 'XMLHttpRequest', body)(...Object.values(barriers), null, null, null, async () => ({}), Xhr)
  const vm = { $t: k => k, officeLossConsent: opts.methods.officeLossConsent }
  const pending = opts.methods.uploadBytes.call(vm, '/upload/7', new Uint8Array([1]), 'a.docx')
  await Promise.resolve() // cloud authorization completes before opening the upload
  assert.equal(xhr.timeout, 60000)
  xhr.ontimeout()
  await assert.rejects(pending, /saveTimeout/)
  xhr.onloadend()
  assert.equal(vm._saveXhr, null)
})

function makeCloseVm(confirm) {
  const s = readFileSync(new URL('../../src/pages/project-overview/fileOpenTabs.js', import.meta.url), 'utf8')
    .replace(/^\s*import[\s\S]*?from\s*'[^']*'\s*$/gm, '')
    .replace('export const fileOpenTabsMethods = {', 'return {')
  const modals = [], toasts = []
  const uni = globalThis.uni = {
    showModal: opts => { modals.push(opts); opts.success({ confirm }) },
    showToast: opts => toasts.push(opts),
  }
  const methods = new Function(...Object.keys(barriers), 'uni', 'activityTracker', 'tellLoss', s)(...Object.values(barriers), uni, { stopActivity() {} }, tellLoss)
  let flushed = 0, discarded = 0
  const inst = { ready: true, isError: true, dirty: true, file: { id: 7 },
    flushSave: async () => { flushed++; return false },
    discardPendingSave: () => { discarded++ },
  }
  const vm = { leftFiles: [{ id: 7 }], rightFiles: [], activeFileIdLeft: 7,
    pdfKeepAliveKeys: [],
    _libreRefs: { 'left:7': inst }, useLibreEditor: () => true,
    isBrowserTab: () => false, $t: k => k, lastActiveIdsByMode: { left: {} },
    saveActiveIdsByMode() {},
  }
  vm.evictPdfKeepAlive = methods.evictPdfKeepAlive.bind(vm)
  return { vm, close: methods.closeFile.bind(vm), modals, toasts,
    counts: () => ({ flushed, discarded }) }
}

test('保存失败状态也必须尝试落盘；取消放弃时文档留在标签页', async () => {
  const { vm, close, modals, counts } = makeCloseVm(false)
  await close(7, 'left')
  assert.equal(vm.leftFiles.length, 1)
  assert.equal(modals.length, 1)
  assert.deepEqual(counts(), { flushed: 1, discarded: 0 })
})

test('the question could not be put on screen (dev-board#3178): the file stays, and the words that may be missing are still to be told', async () => {
  for (const dirty of [true, false]) {
    const { vm, close, modals } = makeCloseVm(true)
    globalThis.uni.showModal = opts => { modals.push(opts); opts.fail() }
    let untold = 'last words may be missing'
    Object.assign(vm._libreRefs['left:7'], { dirty, flushSave: async () => !dirty, untoldLoss: () => untold, lossTold: () => { untold = '' } })
    await close(7, 'left')
    assert.equal(modals.length, 1)
    assert.equal(vm.leftFiles.length, 1)
    assert.notEqual(untold, '')
  }
})

test('words may be missing and were not shown yet (dev-board#3178): closing says so, whether it is still opening again or not', async () => {
  for (const ready of [false, true]) for (const leave of [false, true]) {
    const { vm, close, modals } = makeCloseVm(leave)
    let untold = 'on disk: 12:03, last words may be missing'
    Object.assign(vm._libreRefs['left:7'], { ready, isError: false, dirty: false, saving: false, flushSave: async () => true,
      untoldLoss: () => untold, lossTold: () => { untold = '' } })
    await close(7, 'left')
    assert.equal(modals.length, 1)
    assert.match(modals[0].content, /last words may be missing/)
    assert.equal(vm.leftFiles.length, leave ? 0 : 1)
    assert.equal(untold, '', 'asked once')
  }
})
test('no words missing, or already shown: a file that is opening again closes without a question', async () => {
  const { vm, close, modals } = makeCloseVm(false)
  Object.assign(vm._libreRefs['left:7'], { ready: false, dirty: false, untoldLoss: () => '' })
  await close(7, 'left')
  assert.equal(modals.length, 0)
  assert.equal(vm.leftFiles.length, 0)
})

test('the engine does not answer (dev-board#3178): closing asks, says what is on disk, and the file can be closed', async () => {
  for (const leave of [false, true]) {
    const { vm, close, modals, toasts, counts } = makeCloseVm(leave)
    Object.assign(vm._libreRefs['left:7'], { isError: false, dirty: false, saving: false, flushSave: () => new Promise(() => {}),
      engineSilentForClose: () => true, unsavedCloseDetail: () => 'on disk: 12:03' })
    await close(7, 'left')
    assert.equal(modals.length, 1)
    assert.match(modals[0].content, /on disk: 12:03/)
    assert.equal(toasts.length, 0)
    assert.equal(vm.leftFiles.length, leave ? 0 : 1)
    assert.equal(counts().discarded, leave ? 1 : 0)
  }
})

test('只有明确选择放弃才取消在途保存并关闭标签', async () => {
  const { vm, close, counts } = makeCloseVm(true)
  await close(7, 'left')
  assert.equal(vm.leftFiles.length, 0)
  assert.deepEqual(counts(), { flushed: 1, discarded: 1 })
})

test('关闭等待期间继续输入：保留标签后新改动必须重新进入自动保存队列', async () => {
  const gate = deferred()
  let uploads = 0
  const vm = makeVm({ uploadBytes: async () => { uploads++; if (uploads === 1) await gate.promise } })
  const pending = vm.flushSave()
  await tick()
  vm.onDocModified()
  assert.equal(vm.dirty, true)
  assert.equal(vm._saveTimer, undefined, 'flush 期间暂不并发排自动保存')
  gate.resolve()
  assert.equal(await pending, false, '关标签者必须知道仍有后来输入没保存')
  assert.ok(vm._saveTimer, '解除 flush 闸后必须给后来输入补排保存，不能一直 dirty + ready')
  clearTimeout(vm._saveTimer)
  vm._lastInteractionAt = Date.now() - 1501 // Exercise the scheduled idle retry after the later edit.
  await vm.autoSave()
  assert.equal(uploads, 2)
  assert.equal(vm.dirty, false)
})

for (const outcome of ['false', 'dirty', 'saving', 'throws', 'saved']) {
  test(`关闭文本标签 ${outcome}：未保存时保留正文并提示重试`, async () => {
    const { vm, close, toasts } = makeCloseVm(false)
    const inst = vm._libreRefs['left:7']
    vm.useLibreEditor = () => false
    vm.isPlainTextFile = () => true
    vm._plainTextRefs = { left: inst }
    inst.flushSave = async () => {
      if (outcome === 'throws') throw new Error('offline')
      if (outcome === 'saved' || outcome === 'saving') inst.dirty = false
      if (outcome === 'saving') inst.saving = true
      return outcome === 'false' ? false : undefined
    }
    await close(7, 'left')
    assert.equal(vm.leftFiles.length, outcome === 'saved' ? 0 : 1)
    assert.equal(toasts.length, outcome === 'saved' ? 0 : 1)
  })
}


test('Office 慢保存超过十秒仍保持等待，真正落盘后才关闭', async t => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  const { vm, close, modals } = makeCloseVm(false)
  const gate = deferred()
  const inst = makeVm({ uploadBytes: () => gate.promise })
  vm._libreRefs['left:7'] = inst
  const saving = inst.autoSave()
  for (let i = 0; i < 10; i++) await Promise.resolve()
  const closing = close(7, 'left')
  t.mock.timers.tick(11000)
  for (let i = 0; i < 10; i++) await Promise.resolve()
  assert.equal(inst.saving, true)
  assert.equal(vm.leftFiles.length, 1)
  assert.equal(modals.length, 0, '仍在保存不能弹失败/放弃对话框')
  gate.resolve()
  await saving
  t.mock.timers.tick(100)
  await closing
  assert.equal(vm.leftFiles.length, 0)
  assert.equal(inst.dirty, false)
})

test('Office 保存期间重复关闭只等同一次保存，不弹多个放弃对话框', async () => {
  const { vm, close, modals } = makeCloseVm(false)
  const inst = vm._libreRefs['left:7']
  const gate = deferred()
  let calls = 0
  inst.flushSave = async () => {
    calls++
    inst.dirty = false
    inst.saving = true
    await gate.promise
    inst.saving = false
    inst.dirty = true
    return false
  }
  const first = close(7, 'left')
  const second = close(7, 'left')
  gate.resolve()
  await Promise.all([first, second])
  assert.equal(calls, 1)
  assert.equal(modals.length, 1)
  assert.equal(vm.leftFiles.length, 1)
})

for (const state of ['dirty', 'saving']) {
  test(`Office flush 成功回执之后仍然 ${state} 时保留标签`, async () => {
    const { vm, close, modals, toasts } = makeCloseVm(false)
    const inst = vm._libreRefs['left:7']
    inst.isError = false
    inst.flushSave = async () => {
      inst.dirty = state === 'dirty'
      inst.saving = state === 'saving'
      return true
    }
    await close(7, 'left')
    assert.equal(vm.leftFiles.length, 1)
    assert.equal(modals.length, 0, '保存期间新输入不伪装成保存失败')
    assert.equal(toasts.length, 1)
  })
}

test('保存状态固定展示待保存、保存中、已保存及失败；不再使用保存浮动胶囊', () => {
  const options = new Function(...Object.keys(barriers), 'ReviewPanel', 'EditorToolbar', 'EvidenceStaleBar', body)(...Object.values(barriers), null, null, null)
  const vm = { ready: true, file: { id: 7, fileSize: 100 }, statusKey: 'ready', dirty: true, saving: false, $t: k => k }
  vm.backendSaveRetryReady = options.methods.backendSaveRetryReady.bind(vm)
  const state = () => options.computed.saveStateText.call(vm)
  assert.equal(state(), 'editor.status.pendingSave')
  vm.saving = true
  assert.equal(state(), 'editor.status.saving')
  vm.dirty = false
  vm.saving = false
  vm.savedThisSession = true // 保存路径确认落盘后置位（film round 2 #11：没存过不说已保存）
  assert.equal(state(), 'editor.status.saved')
  vm.statusKey = 'saveFailed'
  vm.dirty = true
  assert.equal(state(), 'editor.status.saveFailed')
  vm.backendHealthState = { state: 'healthy', ok: true }
  vm.backendHealthRecoverySeq = 1
  vm.backendFailedUpload = { fileId: 7, projectId: undefined, recoverySeq: 0 }
  assert.equal(state(), 'workbench.backendHealth.saveRetryReady', '服务恢复也必须明确文稿尚未保存')
  vm.backendFailedUpload = null
  vm.saving = true
  assert.equal(state(), 'editor.status.saving', '重试期间不能继续说保存失败')
  vm.saving = false
  vm.statusKey = 'ready'
  vm.dirty = false
  vm.file.fileSize = 0
  vm.savedThisSession = false
  assert.equal(state(), 'editor.status.noPendingChanges', '新建空模板尚未上传，不谎称已落盘')
  vm.savedThisSession = true
  assert.equal(state(), 'editor.status.saved')
  vm.docLoadFailed = true
  assert.equal(state(), '', '装载失败不显示已保存')
  assert.match(source, /class="libre-save-state"/)
  assert.match(source, /v-if="saveStateText" class="libre-save-bar"/)
  for (const statusKey of ['saving', 'saveFailed', 'movedSaveFailed']) {
    assert.equal(options.computed.displayStatus.call({ statusKey, saveStateText: 'status', $t: k => k }), '')
  }
})

for (const recoveryFirst of [false, true]) {
  test(`本地服务恢复${recoveryFirst ? '先于' : '晚于'}上传失败：有保存序号围栏兜底，恢复后自动补存当前内容`, async () => {
    const gate = deferred(); let uploads = 0
    const timers = []
    const vm = makeVm({ backendHealthRecoverySeq: 0, backendHealthState: null, backendFailedUpload: null, scheduleProvenanceReload() {},
      uploadBytes: () => { uploads++; return uploads === 1 ? gate.promise : Promise.resolve() } }, [],
      (fn, ms) => ms >= 5000 ? (timers.push({ fn, ms }), 'retry') : setTimeout(fn, ms))
    vm.onBackendHealth( { state: 'degraded', ok: false, updatedAt: 1 })
    const pending = vm.autoSave()
    await tick()
    if (recoveryFirst) vm.onBackendHealth({ state: 'healthy', ok: true, updatedAt: 2 })
    gate.reject(Object.assign(new Error('network'), { backendUnavailable: true }))
    await pending
    assert.equal(vm.dirty, true)
    assert.equal(vm._savePaused, true)
    if (recoveryFirst) {
      // 失败晚于恢复事件：没有新的健康事件可等，按退避第一档补存。
      assert.equal(vm.backendSaveRetryReady(), true)
      assert.equal(uploads, 1)
      assert.deepEqual(timers.map(t => t.ms), [5000])
      timers.shift().fn()
    } else {
      vm.onBackendHealth({ state: 'healthy', ok: true, updatedAt: 2 })
    }
    for (let i = 0; i < 5; i++) await tick()
    assert.equal(uploads, 2, '服务恢复后自动补存，不再等用户点重试')
    assert.equal(vm.dirty, false)
    assert.equal(vm.statusKey, 'ready')
    assert.equal(vm.backendSaveRetryReady(), false)
  })
}

test('服务恢复不会替只能手动的失败或已放弃的文稿自动补写', async () => {
  let uploads = 0
  const vm = makeVm({ backendHealthRecoverySeq: 0, backendHealthState: null, backendFailedUpload: null,
    uploadBytes: async () => { uploads++; throw Object.assign(new Error('network'), { backendUnavailable: true }) } })
  vm.onBackendHealth({ state: 'failed', ok: false, updatedAt: 1 })
  await vm.autoSave()
  vm.discardPendingSave()
  vm.onBackendHealth({ state: 'healthy', ok: true, updatedAt: 2 })
  await tick()
  assert.equal(uploads, 1)
})

test('服务恢复不替引擎错误或404/409/权限错误声称可恢复；旧文件/重载/销毁不留恢复提示', async () => {
  for (const error of [new Error('export timeout'), Object.assign(new Error('HTTP 404'), { status: 404 }), Object.assign(new Error('HTTP 409'), { status: 409 }), Object.assign(new Error('HTTP 403'), { status: 403 })]) {
    const vm = makeVm({ backendHealthRecoverySeq: 0, backendHealthState: null, backendFailedUpload: null, uploadBytes: async () => { throw error } })
    vm.onBackendHealth({ state: 'degraded', ok: false, updatedAt: 1 })
    await vm.autoSave()
    vm.onBackendHealth({ state: 'healthy', ok: true, updatedAt: 2 })
    assert.equal(vm.backendSaveRetryReady(), false)
  }
  const vm = makeVm({ backendHealthRecoverySeq: 1, backendHealthState: { state: 'healthy', ok: true }, backendFailedUpload: { fileId: 7, projectId: undefined, recoverySeq: 0 } })
  assert.equal(vm.backendSaveRetryReady(), true)
  vm.file = { id: 8 }
  assert.equal(vm.backendSaveRetryReady(), false)
  vm.file = { id: 7 }; vm._reloading = true
  assert.equal(vm.backendSaveRetryReady(), false)
  vm._reloading = false; vm._backendHealthDisposed = true
  assert.equal(vm.backendSaveRetryReady(), false)
})

test('仅上传网络/超时/5xx有恢复资格，取消及4xx没有', async () => {
  for (const outcome of ['error', 'timeout', 'abort', 500, 503, 404, 409, 403]) {
    let xhr
    class Xhr { constructor() { xhr = this } open() {} setRequestHeader() {} send() {} }
    const opts = new Function(...Object.keys(barriers), 'ReviewPanel', 'EditorToolbar', 'EvidenceStaleBar', 'getCloudWriteHeaders', 'XMLHttpRequest', body)(...Object.values(barriers), null, null, null, async () => ({}), Xhr)
    const pending = opts.methods.uploadBytes.call({ $t: k => k, officeLossConsent: opts.methods.officeLossConsent }, '/upload/7', new Uint8Array([1]), 'a.docx')
    await Promise.resolve()
    if (typeof outcome === 'number') { xhr.status = outcome; xhr.onload() } else xhr['on' + outcome]()
    await assert.rejects(pending, e => Boolean(e.backendUnavailable) === (outcome === 'error' || outcome === 'timeout' || outcome >= 500))
  }
})

test('编辑器健康监听忽略迟到初始响应，卸载清理订阅且迟到事件不能触发保存', async () => {
  const gate = deferred(); let handler, unsubscribed = 0
  const backend = { getHealth: () => gate.promise, onHealthChanged: fn => { handler = fn; return () => unsubscribed++ } }
  const opts = new Function(...Object.keys(barriers), 'ReviewPanel', 'EditorToolbar', 'EvidenceStaleBar', 'host', 'uni', 'DOC_EDIT_FAILED_EVENT', body)(...Object.values(barriers), null, null, null, { backend }, { $off() {} }, 'awd:doc-edit-failed')
  const vm = makeVm({ backendHealthRecoverySeq: 0, backendHealthState: null, backendFailedUpload: null })
  const watching = opts.methods.watchBackendHealth.call(vm)
  handler({ state: 'failed', ok: false, updatedAt: 2 })
  gate.resolve({ state: 'healthy', ok: true, updatedAt: 1 }); await watching
  assert.equal(vm.backendHealthState.state, 'failed')
  opts.beforeUnmount.call(vm)
  handler({ state: 'healthy', ok: true, updatedAt: 3 })
  assert.equal(vm.backendHealthState.state, 'failed')
  assert.equal(unsubscribed, 1)
  assert.equal(vm.backendFailedUpload, null)
})

test('重载或身份换代后迟到的上传失败不能重新挂恢复提示，引擎错误也不冒充上传错误', async () => {
  const gate = deferred()
  const vm = makeVm({ backendHealthRecoverySeq: 0, backendHealthState: null, backendFailedUpload: null, uploadBytes: () => gate.promise })
  vm.onBackendHealth({ state: 'failed', ok: false, updatedAt: 1 })
  const pending = vm.autoSave(); await tick()
  vm.invalidateBackendSaveHint()
  vm.onBackendHealth({ state: 'healthy', ok: true, updatedAt: 2 })
  gate.reject(Object.assign(new Error('network'), { backendUnavailable: true })); await pending
  assert.equal(vm.backendFailedUpload, null)
  const engine = makeVm({ backendHealthRecoverySeq: 0, backendHealthState: null, backendFailedUpload: null,
    executor: { executeCommand: async () => { throw Object.assign(new Error('engine'), { backendUnavailable: true }) } } })
  await engine.autoSave()
  assert.equal(engine.backendFailedUpload, null)
})

test('版本忙碌只信任明确的未开始写入回执，其他HTTP错误保持未知结果', async () => {
  const confirmed = { code: -1, reason: 'VERSION_BUSY', writeState: 'not_started' }
  for (const [status, response, expected] of [
    [423, confirmed, true], [423, { code: -1, reason: 'VERSION_BUSY' }, false],
    [423, { ...confirmed, code: 0 }, false], [423, { ...confirmed, reason: 'OTHER' }, false],
    [500, confirmed, false], [404, confirmed, false], [423, 'invalid json', false],
  ]) {
    let xhr
    class Xhr { constructor() { xhr = this } open() {} setRequestHeader() {} send() {} }
    const opts = new Function(...Object.keys(barriers), 'ReviewPanel', 'EditorToolbar', 'EvidenceStaleBar', 'getCloudWriteHeaders', 'XMLHttpRequest', body)(...Object.values(barriers), null, null, null, async () => ({}), Xhr)
    const pending = opts.methods.uploadBytes.call({ $t: k => k, officeLossConsent: opts.methods.officeLossConsent }, '/upload/7', new Uint8Array([1]), 'a.docx')
    await Promise.resolve()
    xhr.status = status
    xhr.response = typeof response === 'string' ? response : JSON.stringify(response)
    xhr.onload()
    await assert.rejects(pending, error => error.saveNotPublished === expected)
  }
})

test('持续版本忙碌只重试同一份导出三次，仍失败则留脏并允许手动重试', async () => {
  let uploads = 0, exports = 0, busy = true
  const payloads = []
  const vm = makeVm({ projectId: 'known-version-busy',
    executor: { executeCommand: async () => { exports++; return { success: true, bytes: [1, 2, 3] } } },
    uploadBytes: async (url, bytes) => {
      uploads++; payloads.push(bytes)
      if (busy) throw Object.assign(new Error('HTTP 423'), { saveNotPublished: true })
    },
  }, [], (fn, ms) => ms === 1000 ? setTimeout(fn, 0) : setTimeout(fn, ms))
  await vm.autoSave()
  assert.equal(uploads, 4)
  assert.equal(exports, 1)
  assert.ok(payloads.every(bytes => bytes === payloads[0]))
  assert.equal(vm.dirty, true)
  assert.equal(vm._savePaused, true)
  assert.equal(vm.statusKey, 'saveFailed')
  assert.equal(vm.versionSaveBusy, true)
  busy = false
  assert.equal(await vm.retrySave(), true)
  assert.equal(vm.dirty, false)
  assert.equal(vm.versionSaveBusy, false)
  const barrier = barriers.beginCheckpointSaveBarrier(vm.projectId, vm.file.id, 'after-busy-retry')
  assert.equal(await barrier.drained, true, 'known unpublished saves must not leave an uncertain writer')
  barriers.endCheckpointSaveBarrier(vm.projectId, vm.file.id, 'after-busy-retry')
})

test('暂时版本忙碌恢复后自动保存，等待期间新输入留脏并在下一次保存处理', async () => {
  let exports = 0, uploads = 0, resume
  const bytes = []
  const vm = makeVm({ projectId: 'transient-version-busy',
    executor: { executeCommand: async () => { exports++; return { success: true, bytes: [exports] } } },
    uploadBytes: async (url, data) => {
      uploads++; bytes.push([...data])
      if (uploads === 1) throw Object.assign(new Error('HTTP 423'), { saveNotPublished: true })
    },
    scheduleAutoSave() {},
  }, [], (fn, ms) => ms === 1000 ? (resume = fn) : setTimeout(fn, ms))
  const saving = vm.autoSave(); await tick()
  assert.equal(vm.saving, true)
  assert.notEqual(vm.statusKey, 'saveFailed')
  vm.dirty = true
  resume(); await saving
  assert.deepEqual(bytes, [[1], [1]])
  assert.equal(exports, 1)
  assert.equal(vm.dirty, true)
  assert.equal(vm._savePaused, false)
  await vm.autoSave()
  assert.deepEqual(bytes, [[1], [1], [2]])
})

for (const change of ['file', 'project', 'context', 'reload', 'discard', 'checkpoint', 'generation']) {
  test(`版本忙碌重试前重新核对保存身份和屏障：${change}`, async () => {
    let uploads = 0, resume, barrier
    const projectId = 'busy-abort-' + change
    const vm = makeVm({ projectId,
      uploadBytes: async () => { uploads++; throw Object.assign(new Error('HTTP 423'), { saveNotPublished: true }) },
    }, [], (fn, ms) => ms === 1000 ? (resume = fn) : setTimeout(fn, ms))
    const saving = vm.saveDocument(); await tick()
    if (change === 'file') vm.file = { id: 8 }
    if (change === 'project') vm.projectId = 'another'
    if (change === 'context') vm._backendSaveContext = 1
    if (change === 'reload') vm._reloading = true
    if (change === 'discard') vm._saveDiscarded = true
    if (change === 'checkpoint' || change === 'generation') {
      barrier = barriers.beginCheckpointSaveBarrier(projectId, 7, 'test-restore')
      if (change === 'generation') barriers.endCheckpointSaveBarrier(projectId, 7, 'test-restore')
    }
    resume(); assert.equal(await saving, false)
    assert.equal(uploads, 1)
    if (barrier) {
      assert.equal(await barrier.drained, true)
      barriers.endCheckpointSaveBarrier(projectId, 7, 'test-restore')
    }
  })
}

test('版本忙碌后第二次上传失去响应仍保留未知写入屏障，不能继续重试', async () => {
  let uploads = 0
  const vm = makeVm({ projectId: 'busy-then-unknown', uploadBytes: async () => {
    uploads++
    if (uploads === 1) throw Object.assign(new Error('HTTP 423'), { saveNotPublished: true })
    throw new Error('connection lost after upload')
  } }, [], (fn, ms) => ms === 1000 ? setTimeout(fn, 0) : setTimeout(fn, ms))
  await vm.autoSave()
  assert.equal(uploads, 2)
  assert.equal(vm._savePaused, true)
  assert.equal(vm.versionSaveBusy, false)
  const barrier = barriers.beginCheckpointSaveBarrier(vm.projectId, 7, 'keep-second-unknown')
  assert.equal(await barrier.drained, false)
  barriers.endCheckpointSaveBarrier(vm.projectId, 7, 'keep-second-unknown')
})

test('版本忙碌的安全回执不能抹掉更早一次网络上传的未知结果', async () => {
  const vm = makeVm({ projectId: 'prior-uncertain-before-busy', uploadBytes: async () => { throw new Error('offline') } }, [], (fn, ms) => ms === 1000 ? setTimeout(fn, 0) : setTimeout(fn, ms))
  await vm.autoSave()
  vm.uploadBytes = async () => { throw Object.assign(new Error('HTTP 423'), { saveNotPublished: true }) }
  assert.equal(await vm.retrySave(), false)
  const barrier = barriers.beginCheckpointSaveBarrier(vm.projectId, vm.file.id, 'keep-uncertain')
  assert.equal(await barrier.drained, false)
  barriers.endCheckpointSaveBarrier(vm.projectId, vm.file.id, 'keep-uncertain')
})

for (const outcome of ['saved', 'failed', 'discarded', 'reloading', 'project-changed', 'file-changed', 'context-changed']) {
  test(`文件保存事件等待上传确认，${outcome} 只通知有效的当前文件`, async () => {
    const gate = deferred(), events = []
    const vm = makeVm({ projectId: 1487, scheduleProvenanceReload() {}, uploadBytes: () => gate.promise }, events)
    const saved = vm.saveDocument()
    await tick()
    assert.deepEqual(events, [], '不能在上传确认前刷新为已保存')
    if (outcome === 'discarded') vm._saveDiscarded = true
    if (outcome === 'reloading') vm._reloading = true
    if (outcome === 'project-changed') vm.projectId = 1488
    if (outcome === 'file-changed') vm.file = { id: 8 }
    if (outcome === 'context-changed') vm._backendSaveContext = 1
    if (outcome === 'failed') gate.reject(new Error('offline'))
    else gate.resolve()
    await saved
    assert.deepEqual(events, outcome === 'saved' ? [['awd:file-saved', { projectId: 1487, fileId: 7 }]] : [])
  })
}

// B7 保存序号围栏：每次上传带本编辑器会话 id 与单调递增序号，后端据此拒绝迟到的旧上传。
test('上传带编辑器会话与单调序号；版本忙碌的同一份导出复用同一序号', async () => {
  const urls = []
  let busy = 1
  const vm = makeVm({ projectId: 'save-seq', file: { id: 7, name: 'a.docx', fileSize: 10 },
    uploadBytes: async (url) => {
      urls.push(url)
      if (busy-- > 0) throw Object.assign(new Error('HTTP 423'), { saveNotPublished: true })
    },
  }, [], (fn, ms) => ms === 1000 ? setTimeout(fn, 0) : setTimeout(fn, ms))
  assert.equal(await vm.saveDocument(), true)
  vm.dirty = true
  assert.equal(await vm.saveDocument(), true)
  const params = urls.map(url => new URL(url, 'http://x').searchParams)
  assert.equal(params[0].get('mustExist'), '1')
  const session = params[0].get('saveSession')
  assert.ok(session && session.length >= 8)
  assert.ok(params.every(p => p.get('saveSession') === session), '同一编辑器实例使用同一会话 id')
  const seqs = params.map(p => Number(p.get('saveSeq')))
  assert.equal(seqs[0], seqs[1], '版本忙碌重试同一份字节，序号不变')
  assert.ok(seqs[2] > seqs[1], '新导出的保存序号必须更大')
  const other = makeVm()
  let otherUrl
  other.uploadBytes = async url => { otherUrl = url }
  await other.saveDocument()
  assert.notEqual(new URL(otherUrl, 'http://x').searchParams.get('saveSession'), session)
})

test('后端 409 STALE_SAVE 表示更新的保存已落盘，不按「文件被移动」失败处理', async () => {
  let xhr
  class Xhr { constructor() { xhr = this } open() {} setRequestHeader() {} send() {} }
  const opts = new Function(...Object.keys(barriers), 'ReviewPanel', 'EditorToolbar', 'EvidenceStaleBar', 'getCloudWriteHeaders', 'XMLHttpRequest', body)(...Object.values(barriers), null, null, null, async () => ({}), Xhr)
  const pending = opts.methods.uploadBytes.call({ $t: k => k, officeLossConsent: opts.methods.officeLossConsent }, '/upload/7', new Uint8Array([1]), 'a.docx')
  await Promise.resolve()
  xhr.status = 409; xhr.response = JSON.stringify({ code: -1, reason: 'STALE_SAVE' }); xhr.onload()
  await assert.rejects(pending, e => e.staleSave === true)
  const vm = makeVm({ uploadBytes: async () => { throw Object.assign(new Error('HTTP 409'), { status: 409, staleSave: true }) } })
  assert.equal(await vm.saveDocument(), true)
  assert.notEqual(vm.statusKey, 'movedSaveFailed')
  assert.equal(vm.statusKey, 'ready')
})

// B7 自动保存失败后按有界退避重新排队，而不是整场会话永久暂停。
const offline = () => Object.assign(new Error('网络错误 / network error'), { backendUnavailable: true })
function retryClock() {
  const timers = []
  const wait = (fn, ms) => {
    if (ms >= 5000) { timers.push({ fn, ms }); return 'retry-' + timers.length }
    return setTimeout(fn, ms === 1000 ? 0 : ms)
  }
  return { timers, wait, async fire() { const t = timers.shift(); t.fn(); for (let i = 0; i < 5; i++) await tick() } }
}

test('上传结果不明（网络/超时/5xx）后按 5s→15s→30s→60s 封顶退避自动重试，每次导出当前最新内容', async () => {
  const clock = retryClock()
  let exports = 0, failing = true
  const uploaded = []
  const vm = makeVm({ projectId: 'retry-backoff', scheduleProvenanceReload() {},
    executor: { executeCommand: async () => { exports++; return { success: true, bytes: [exports] } } },
    uploadBytes: async (url, bytes) => { uploaded.push({ seq: Number(new URL(url, 'http://x').searchParams.get('saveSeq')), bytes: [...bytes] }); if (failing) throw offline() },
  }, [], clock.wait)
  await vm.autoSave()
  assert.equal(vm.dirty, true)
  assert.equal(vm.statusKey, 'saveFailed')
  assert.equal(vm._savePaused, true, '退避期间仍不按打字防抖反复导出')
  assert.deepEqual(clock.timers.map(t => t.ms), [5000])
  assert.equal(vm.saveRetryDelaySec, 5)
  vm.onDocModified()
  await vm.autoSave()
  assert.equal(exports, 1, '继续打字不会绕过退避再导出')
  for (const expected of [15000, 30000, 60000, 60000]) {
    await clock.fire()
    assert.deepEqual(clock.timers.map(t => t.ms), [expected])
  }
  assert.equal(exports, 5)
  failing = false
  await clock.fire()
  assert.equal(exports, 6)
  assert.equal(vm.statusKey, 'ready')
  assert.equal(vm.dirty, false)
  assert.equal(vm._savePaused, false)
  assert.equal(vm.saveRetryDelaySec, 0)
  assert.deepEqual(clock.timers, [])
  assert.deepEqual(uploaded.at(-1).bytes, [6], '重试导出的是当前文档，不是失败那一笔的旧字节')
  assert.ok(uploaded.every((u, i) => i === 0 || u.seq > uploaded[i - 1].seq), '每次重试都是更大的保存序号')
  // 成功后退避归零：下一次失败重新从 5 秒开始。
  failing = true; vm.dirty = true; vm._lastInteractionAt = 0
  await vm.autoSave()
  assert.deepEqual(clock.timers.map(t => t.ms), [5000])
})

test('版本忙碌（未开始写入）连续重试仍失败后，同样转入退避自动重试', async () => {
  const clock = retryClock()
  let busy = true
  const vm = makeVm({ projectId: 'retry-busy', uploadBytes: async () => {
    if (busy) throw Object.assign(new Error('HTTP 423'), { status: 423, saveNotPublished: true })
  } }, [], clock.wait)
  await vm.autoSave()
  assert.equal(vm.versionSaveBusy, true)
  assert.deepEqual(clock.timers.map(t => t.ms), [5000])
  busy = false
  await clock.fire()
  assert.equal(vm.statusKey, 'ready')
  assert.equal(vm.dirty, false)
})

test('引擎导出超时：先等在途导出结清（探针回应）才再导出，绝不叠加第二笔导出', async () => {
  const clock = retryClock()
  const calls = []
  let probeOk = false
  const vm = makeVm({ projectId: 'retry-export-timeout', executor: { executeCommand: async (action) => {
    calls.push(action)
    if (action === 'get_doc_kind') return probeOk ? { success: true, kind: 'writer' } : { success: false, code: 'EDITOR_RESULT_TIMEOUT' }
    if (calls.filter(a => a === 'export_document').length === 1) return { success: false, code: 'EDITOR_RESULT_TIMEOUT', message: 'timeout' }
    return { success: true, bytes: [2] }
  } } }, [], clock.wait)
  await vm.autoSave()
  assert.equal(vm.statusKey, 'saveFailed')
  assert.deepEqual(clock.timers.map(t => t.ms), [5000])
  await clock.fire()
  assert.deepEqual(calls, ['export_document', 'get_doc_kind'], '引擎仍忙时只发探针，不再排导出')
  assert.deepEqual(clock.timers.map(t => t.ms), [15000])
  probeOk = true
  await clock.fire()
  assert.deepEqual(calls, ['export_document', 'get_doc_kind', 'get_doc_kind', 'export_document'])
  assert.equal(vm.statusKey, 'ready')
  assert.equal(vm.dirty, false)
})

for (const [label, setup] of [
  ['409 文件被移动', vm => { vm.uploadBytes = async () => { throw Object.assign(new Error('HTTP 409'), { status: 409 }) } }],
  ['404 文件出索引', vm => { vm.uploadBytes = async () => { throw Object.assign(new Error('HTTP 404'), { status: 404 }) } }],
  ['403 无权限', vm => { vm.uploadBytes = async () => { throw Object.assign(new Error('HTTP 403'), { status: 403 }) } }],
  ['401 未登录', vm => { vm.uploadBytes = async () => { throw Object.assign(new Error('HTTP 401'), { status: 401 }) } }],
  ['引擎导出报错', vm => { vm.executor = { executeCommand: async () => ({ success: false, message: 'export failed' }) } }],
  ['文档未成功加载', vm => { vm.docLoadFailed = true }],
  ['检查点已失效', vm => { vm._checkpointInvalidated = true }],
  ['检查点恢复屏障', vm => { barriers.beginCheckpointSaveBarrier(vm.projectId, vm.file.id, 'manual-only') }],
]) {
  test(`不自动重试、只留手动入口：${label}`, async () => {
    const clock = retryClock()
    const vm = makeVm({ projectId: 'manual-only-' + label }, [], clock.wait)
    setup(vm)
    await vm.autoSave()
    assert.equal(vm._savePaused, true)
    assert.deepEqual(clock.timers, [], label + ' 不得排自动重试')
    assert.equal(vm.saveRetryDelaySec || 0, 0)
    barriers.endCheckpointSaveBarrier(vm.projectId, vm.file.id, 'manual-only')
  })
}

test('退避等待中明确放弃或卸载：定时器作废，不会再上传', async () => {
  const clock = retryClock()
  let uploads = 0
  const vm = makeVm({ projectId: 'retry-discard', uploadBytes: async () => { uploads++; throw offline() } }, [], clock.wait)
  await vm.autoSave()
  assert.equal(clock.timers.length, 1)
  vm.discardPendingSave()
  await clock.fire()
  assert.equal(uploads, 1)
  const other = makeVm({ projectId: 'retry-reload', uploadBytes: async () => { uploads++; throw offline() } }, [], clock.wait)
  await other.autoSave()
  other._reloading = true
  await clock.fire()
  assert.equal(uploads, 2, '重载窗口期的退避定时器不得导出旧文档')
})

test('保存状态区分「x 秒后自动重试」与只能手动重试', () => {
  const options = new Function(...Object.keys(barriers), 'ReviewPanel', 'EditorToolbar', 'EvidenceStaleBar', body)(...Object.values(barriers), null, null, null)
  const vm = { ready: true, file: { id: 7, fileSize: 100 }, statusKey: 'saveFailed', dirty: true, saving: false, saveRetryDelaySec: 15, $t: (k, p) => p ? k + ':' + JSON.stringify(p) : k }
  vm.backendSaveRetryReady = options.methods.backendSaveRetryReady.bind(vm)
  const state = () => options.computed.saveStateText.call(vm)
  assert.equal(state(), 'editor.status.saveRetryScheduled:{"seconds":15}')
  vm.saveRetryDelaySec = 0
  assert.equal(state(), 'editor.status.saveFailed')
  vm.statusKey = 'movedSaveFailed'; vm.saveRetryDelaySec = 15
  assert.equal(state(), 'editor.status.movedSaveFailed')
})

test('Cmd/Ctrl+S（save-request）在退避等待或只能手动的暂停中都立即保存当前内容', async () => {
  const clock = retryClock()
  let failing = true, uploads = 0
  const vm = makeVm({ projectId: 'save-shortcut', scheduleProvenanceReload() {}, uploadBytes: async () => { uploads++; if (failing) throw offline() } }, [], clock.wait)
  let event
  vm.subscribeHostEvents({ subscribe(fn) { event = fn; return () => {} } })
  await vm.autoSave()
  assert.equal(clock.timers.length, 1)
  failing = false
  event({ __lo: 'lo-relay', type: 'save-request' })
  for (let i = 0; i < 5; i++) await tick()
  assert.equal(uploads, 2, '快捷键不等退避到点')
  assert.equal(vm.statusKey, 'ready')
  assert.equal(vm.dirty, false)
  const manual = makeVm({ projectId: 'save-shortcut-manual', uploadBytes: async () => { uploads++; throw Object.assign(new Error('HTTP 403'), { status: 403 }) } }, [], clock.wait)
  manual.subscribeHostEvents({ subscribe(fn) { event = fn; return () => {} } })
  await manual.autoSave()
  assert.equal(manual._savePaused, true)
  manual.uploadBytes = async () => { uploads++ }
  event({ __lo: 'lo-relay', type: 'save-request' })
  for (let i = 0; i < 5; i++) await tick()
  assert.equal(uploads, 4)
  assert.equal(manual.dirty, false)
})

test('用户输入停顿：脏龄 <10s 让路，>=10s 强制保存；AI 命令在飞时上限仍是 60s', async () => {
  let exports = 0
  const mk = (age, extra) => makeVm({
    _dirtySince: Date.now() - age, ...extra,
    executor: { executeCommand: async () => { exports++; return { success: true, bytes: [1] } } },
  })
  const typing = { _lastInteractionAt: Date.now() }
  const young = mk(5000, typing)
  await young.autoSave()
  assert.equal(exports, 0)
  assert.equal(young.dirty, true)
  clearTimeout(young._saveTimer)
  const old = mk(11000, typing)
  await old.autoSave()
  assert.equal(exports, 1)
  assert.equal(old.dirty, false)
  const storm = mk(30000, { _cmdBusy: 1 })
  await storm.autoSave()
  assert.equal(exports, 1, 'AI 修订风暴中 30s 仍让路，不把全文导出塞进风暴')
  assert.equal(storm.dirty, true)
  clearTimeout(storm._saveTimer)
  const stale = mk(61000, { _cmdBusy: 1 })
  await stale.autoSave()
  assert.equal(exports, 2)
})

// dev-board#3178: typing on without a pause, the words since the last save were not on disk for over a minute.
test('typing without a pause: at the ceiling the file is exported and uploaded, and again after the next ceiling', async () => {
  const real = Date.now
  let t = real()
  const timers = new Map(); let id = 0
  const wait = (fn, ms) => { if (!(ms >= 100)) return setTimeout(fn, ms); timers.set(++id, { fn, at: t + ms }); return id }
  Date.now = () => t
  try {
    // a quick file: scheduleAutoSave itself waits up to 15 s of unbroken typing, longer than its ceiling
    for (const [exportMs, ceiling] of [[300, 15000], [1473, 58920]]) {
      timers.clear()
      const uploads = [], began = t
      let typed = 0
      const vm = makeVm({ projectId: 'no-pause-' + exportMs, dirty: false, _dirtySince: 0, _lastExportMs: exportMs, navigationContentKey: 0, scheduleProvenanceReload() {},
        executor: { executeCommand: async action => { if (action !== 'export_document') return { success: true, kind: 'writer', settled: true }; const now = typed; t += exportMs; return { success: true, bytes: [now & 255, now >> 8] } } },
        uploadBytes: async (url, bytes) => { uploads.push({ at: t - began, typed: bytes[0] + bytes[1] * 256, asOf: typed }) } }, [], wait)
      while (t - began < ceiling * 2 + 8000) {
        t += 250
        for (const [k, timer] of [...timers]) if (timer.at <= t && timers.delete(k)) { if (k === vm._saveTimer) timer.fn(); for (let i = 0; i < 6; i++) await tick() }
        typed++; vm.onDocModified()
      }
      assert.equal(uploads.length, 2, exportMs + ' ms export: ' + JSON.stringify(uploads))
      assert.ok(uploads[0].at >= ceiling && uploads[0].at <= ceiling + 2500 + exportMs, 'first upload at ' + uploads[0].at)
      for (const u of uploads) assert.equal(u.typed, u.asOf, 'the words typed so far are in the upload')
    }
  } finally { Date.now = real }
})

test('大文档：强制保存上限至少是上次导出耗时的 4 倍（导出冻住输入，不能每 10s 冻一次）', async () => {
  let exports = 0
  const mk = (age) => makeVm({
    _dirtySince: Date.now() - age, _lastInteractionAt: Date.now(), _lastExportMs: 15000,
    executor: { executeCommand: async () => { exports++; return { success: true, bytes: [1] } } },
  })
  const vm = mk(30000)
  await vm.autoSave()
  assert.equal(exports, 0, '上次导出 15s 时，30s 脏龄仍让路')
  clearTimeout(vm._saveTimer)
  await mk(61000).autoSave()
  assert.equal(exports, 1)
})

test('状态诚实：导出到服务端确认前 saving 恒为 true（saveStateText 先判 saving），确认后才落到已保存', async () => {
  const gate = deferred()
  const vm = makeVm({ uploadBytes: () => gate.promise })
  const saving = vm.autoSave(); await tick(); await tick()
  assert.equal(vm.saving, true, '上传未确认前必须处于 saving')
  gate.resolve()
  await saving
  assert.equal(vm.saving, false)
  assert.equal(vm.dirty, false)
  const st = source.slice(source.indexOf('saveStateText() {'))
  assert.ok(st.indexOf("if (this.saving)") < st.indexOf("if (this.dirty)"))
})

test('pagehide / visibilitychange(hidden) 注册并在卸载时移除，脏时 flushSave', () => {
  assert.match(source, /addEventListener\('pagehide', this\._onPageHide\)/)
  assert.match(source, /addEventListener\('visibilitychange', this\._onVisibilityChange\)/)
  assert.match(source, /removeEventListener\('pagehide', this\._onPageHide\)/)
  assert.match(source, /removeEventListener\('visibilitychange', this\._onVisibilityChange\)/)
  // 只对正常可存的实例补存：手动重试态、未就绪、装载失败、重载中都不碰
  assert.match(source, /if \(this\.dirty && !this\._saveDiscarded && !this\._savePaused && this\.ready && !this\.docLoadFailed && !this\._reloading\) this\.flushSave\(\)/)
})


test('DOCX refusal retries only after the next edit, using normal autosave delays and clearing the message', async t => {
  t.mock.timers.enable({ apis: ['setTimeout', 'Date'], now: 100000 })
  let exports = 0, uploads = 0
  const vm = makeVm({
    executor: { executeCommand: async () => {
      exports++
      return exports === 1 ? { success: false, code: 'DOCX_INVALID_XML', message: 'DOCX_INVALID_XML' } : { success: true, bytes: [1] }
    } }, uploadBytes: async () => { uploads++ },
  })
  assert.equal(await vm.flushSave(), false)
  t.mock.timers.tick(120000)
  await Promise.resolve()
  assert.equal(exports, 1, 'no retry without a new edit')
  vm.onDocModified()
  assert.equal(vm._savePaused, false)
  const dirtySince = vm._dirtySince
  t.mock.timers.tick(1000)
  vm.onDocModified()
  assert.equal(vm._dirtySince, dirtySince, 'later typing must not reset the maximum wait')
  t.mock.timers.tick(2499)
  assert.equal(exports, 1)
  t.mock.timers.tick(1)
  for (let i = 0; i < 20; i++) await Promise.resolve()
  assert.equal(exports, 2); assert.equal(uploads, 1)
  assert.equal(vm.dirty, false); assert.equal(vm.localSaveReason, null)
  assert.equal(vm.statusKey, 'ready')
})

for (const confirm of [false, true]) test('DOCX refusal asks before tab close; explicit discard only: ' + confirm, async () => {
  const editor = makeVm({ executor: { executeCommand: async () => ({ success: false, code: 'DOCX_INVALID_XML', message: 'DOCX_INVALID_XML' }) } })
  assert.equal(await editor.flushSave(), false)
  const { vm, close, modals } = makeCloseVm(confirm)
  vm._libreRefs['left:7'] = editor
  await close(7, 'left')
  assert.equal(modals.length, 1)
  assert.equal(modals[0].cancelText, 'editor.keepEditing')
  assert.equal(vm.leftFiles.length, confirm ? 0 : 1)
  assert.equal(Boolean(editor._saveDiscarded), confirm)
})

for (const name of ['leaveWorkbench', 'flushBeforeLeaving']) test('DOCX refusal presents a project-close dialog and retains the editor: ' + name, async () => {
  const page = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
  const from = page.indexOf('    async ' + name + '(')
  const end = page.indexOf(name === 'leaveWorkbench' ? '    goAllProjects()' : '    async deleteWorkspaceProject(', from)
  const modals = []
  let navigated = false
  const methods = new Function('flushDirtyEditors', 'uni', 'return {' + page.slice(from, end) + '}')(flushDirtyEditors, {
    showModal: options => modals.push(options),
    reLaunch: () => { navigated = true },
    showToast: () => { throw Error('short toast must not replace the DOCX refusal dialog') },
  })
  const editor = makeVm({ executor: { executeCommand: async () => ({ success: false, code: 'DOCX_INVALID_XML', message: 'DOCX_INVALID_XML' }) } })
  assert.equal(await editor.flushSave(), false)
  assert.equal(await methods[name].call({ _libreRefs: { a: editor }, $t: k => k }, '/elsewhere'), false)
  assert.equal(navigated, false); assert.equal(editor.dirty, true)
  assert.equal(modals.length, 1); assert.equal(modals[0].content, 'editor.invalidDocxSave')
  assert.equal(modals[0].confirmText, 'editor.keepEditing')
})

test('DOCX refusal aborts app quit with a visible failure and keeps the editor', async () => {
  const editor = makeVm({ executor: { executeCommand: async () => ({ success: false, code: 'DOCX_INVALID_XML', message: 'DOCX_INVALID_XML' }) } })
  let aborted = 0
  const guard = createDesktopQuitGuard({ prepare: async () => ({ ready: true }), abort: async () => { aborted++; return {} },
    flush: () => flushDirtyEditors({ a: editor }, {}), progress: async () => true, errorText: k => k,
  })
  const result = await guard.prepare()
  assert.equal(result.ok, false); assert.equal(result.error, 'saveFailed')
  assert.equal(aborted, 1); assert.equal(editor.dirty, true)
  const app = readFileSync(new URL('../../src/App.vue', import.meta.url), 'utf8')
  assert.match(app, /showModal\(\{[^}]*content: result.error/s)
})


test('native Close Project menu uses the same save barrier as leaving the workbench', async () => {
  const source = readFileSync(new URL('../../src/utils/appMenuBridge.js', import.meta.url), 'utf8')
  const from = source.indexOf('async function runAppCommand('), end = source.indexOf('async function handleAction(', from)
  const events = [], launches = [], state = { page: 'workbench' }
  const run = new Function('state', 'uni', 'COMMAND_EVENT', source.slice(from, end) + '; return runAppCommand')(state, {
    $emit: (...args) => events.push(args), reLaunch: options => launches.push(options),
  }, 'menu')
  await run('closeProject')
  assert.deepEqual(events, [['menu', { verb: 'closeProject' }]])
  assert.equal(launches.length, 0)
  const menu = readFileSync(new URL('../../src/pages/project-overview/menuCommands.js', import.meta.url), 'utf8')
    .replace(/^import .*$/gm, '').replace('export const menuCommandsMethods =', 'return')
  const methods = new Function(menu)()
  let target
  await methods.runMenuCommand.call({ $nextTick() {}, leaveWorkbench: async url => { target = url; return false } }, events[0][1])
  assert.equal(target, '/pages/project-list/project-list')
  state.page = 'welcome'
  await run('closeProject')
  assert.equal(launches.length, 1)
})


for (const name of ['Contract.修订稿', 'Contract', 'Contract.DOCX', 'Contract.docx.bak']) {
  test('normal save and Save As refuse malformed DOCX under the actual name: ' + name, async () => {
    const zip = new JSZip().file('[Content_Types].xml', '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"/>').file('word/document.xml', '<document/>')
    const good = await zip.generateAsync({ type: 'uint8array' })
    const bad = await zip.file('word/document.xml', '<broken>').generateAsync({ type: 'uint8array' })
    let receive, uploads = 0, disk = good
    const relay = createRelayExecutor({ subscribe: fn => { receive = fn; return () => {} }, send: msg => {
      queueMicrotask(() => receive({ __lo: 'lo-relay', type: 'result', reqId: msg.reqId,
        result: msg.action === 'export_document' ? { success: true, bytes: bad } : { success: true } }))
    } })
    try {
      await relay.executeCommand('load_document', { bytes: good, name })
      const vm = makeVm({ file: { id: 7, name, fileType: 'docx' }, executor: relay, uploadBytes: async (_url, bytes) => { uploads++; disk = bytes } })
      assert.equal(await vm.flushSave(), false)
      assert.equal(await vm.saveCopyAs(), false)
      assert.equal(uploads, 0); assert.equal(disk, good)
      assert.equal(vm.dirty, true); assert.equal(vm.localSaveReason, 'DOCX_INVALID_XML')
    } finally { relay.dispose() }
  })
}

test('a server loss refusal keeps the source save blocked and hands the exact export to recovery', async () => {
  const draft = { id: 'durable-export', findings: [{ kind: 'smartArt', count: 4, fingerprint: 'a'.repeat(64) }] }
  let recovered = null
  const vm = makeVm({ projectId: 289187, file: { id: 289187, name: 'synthetic.docx' },
    uploadBytes: async () => { throw Object.assign(new Error('OFFICE_CONTENT_LOSS'), {
      status: 409, reason: 'OFFICE_CONTENT_LOSS', saveNotPublished: true, officeDraft: draft }) },
    handleOfficeContentLoss: async (bytes, received) => { recovered = { bytes: [...bytes], received }; vm.officeLossWaiting = true; return false },
  })
  assert.equal(await vm.saveDocument({ trackSnapshot: true }), false)
  assert.deepEqual(recovered, { bytes: [1, 2, 3], received: draft })
  assert.equal(vm.statusKey, 'ready')
  assert.equal(vm._saveRetryKind, null)
  const barrier = barriers.beginCheckpointSaveBarrier(vm.projectId, vm.file.id, 'loss-refusal')
  assert.equal(await barrier.drained, true, 'a verified refusal leaves no uncertain upload')
  barriers.endCheckpointSaveBarrier(vm.projectId, vm.file.id, 'loss-refusal')
})

test('autosave keeps updating pending recovery drafts without treating them as saved source bytes', async () => {
  const vm = makeVm({ officeLossWaiting: true, saveDocument: async () => false,
    scheduleAutoSave() { this.scheduled = true } })
  await vm.autoSave()
  assert.equal(vm.dirty, true)
  assert.notEqual(vm._savePaused, true)
  vm.onDocModified()
  assert.equal(vm.scheduled, true)
})
