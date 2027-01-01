// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import * as checkpointBarriers from '../../src/utils/checkpointSaveBarrier.js'
// LibreOfficeEditor 的纯函数依赖一并注入（ownBlankDraft：dev-board#1910 自己的空白稿不开修订）
import * as ownBlankDraft from '../../src/utils/ownBlankDraft.js'
const barriers = { ...checkpointBarriers, ...ownBlankDraft }
// dev-board#1018：AI 生成 docx 后自动开新标签，加载页停在 95%「正在打开文档」几分钟。
//
// 三处病灶，逐条锁住：
//   ① load_document 一律 180s 墙钟预算、超时自愈再 180s——小文档也要干等六七分钟；
//      改成按字节数分级（≤1MB 30s / ≤10MB 90s / 更大 180s）。
//   ② 第二次超时 / 引擎明确拒收只落一句泛泛的 loadFailed；改成「文档无法打开」终态
//      （docOpenFailed）+ 诊断码，拒收的文件不做无意义的重启重装。
//   ③ 「一直卡着？点此重试」在 load_document 在途时再追加一条命令，排在挂住那条后面
//      越点越卡；改成重建引擎，且在途那条超时回来不许把新引擎 boot 期间的状态落成失败。
//
// 同 libre-editor-retry-reentrancy：把 .vue 的 <script> 抠出来 new Function 求值，真跑方法。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import {
  classifyLoadFailure, shouldSelfHealLoadFailure, loadBudgetMs, openFailureOf, STATUS_OPEN_FAILED,
  DIAG_DOC_REJECTED, DIAG_LOAD_TIMEOUT, DIAG_DOC_ENCRYPTED, isEncryptedOoxml,
} from '../../src/utils/editorLoadFailure.js'
import { createAuthorNameResolver } from '../../src/utils/editorAuthor.js'
import { isNameTaken } from '../../src/utils/reviewTask.js'

const SRC = readFileSync(new URL('../../src/components/LibreOfficeEditor.vue', import.meta.url), 'utf8')

function loadOptions() {
  const body = SRC.slice(SRC.indexOf('<script>') + 8, SRC.indexOf('</script>'))
    .replace(/^import OfficeNavigation .*$/m, 'const OfficeNavigation = {}')
    .replace(/^import .*$/gm, '')
    .replace(/import\('@\/utils\/officeEncryption\.js'\)/g, '__officeEncryption()')
    .replace(/import\('@\/utils\/legacyOfficeDecrypt\.js'\)/g, '__legacyDecrypt()')
    .replace(/export default \{/, 'return {')
  const factory = new Function('__officeEncryption', '__legacyDecrypt', 'errorText', 'createFile', 'getProjectFiles', 'isNameTaken', 'getFileWriteUrl', ...Object.keys(barriers),
    'getFileBytesUrl', 'getCurrentUser', 'createRelayExecutor',
    'webviewTransport', 'iframeTransport', 'ReviewPanel', 'EditorToolbar', 'EvidenceStaleBar',
    'getAuthHeaders', 'host', 'classifyLoadFailure', 'shouldSelfHealLoadFailure',
    'createAuthorNameResolver', 'loadBudgetMs', 'openFailureOf', 'STATUS_OPEN_FAILED', 'DIAG_DOC_REJECTED', 'DIAG_DOC_ENCRYPTED', 'isEncryptedOoxml', body)
  return factory(() => import('../../src/utils/officeEncryption.js'), () => import('../../src/utils/legacyOfficeDecrypt.js'),
    (e) => e.message, (...args) => HARNESS.createFile(...args), (...args) => HARNESS.getProjectFiles(...args), isNameTaken, (id) => '/upload/' + id, ...Object.values(barriers), (id) => '/download/' + id, () => ({ name: '测试用户' }),
    null, null, null, null, null, null, null,
    { zetaoffice: { getEditor: async () => ({ kind: 'iframe', url: 'about:blank' }) } },
    classifyLoadFailure, shouldSelfHealLoadFailure, createAuthorNameResolver,
    loadBudgetMs, openFailureOf, STATUS_OPEN_FAILED, DIAG_DOC_REJECTED, DIAG_DOC_ENCRYPTED, isEncryptedOoxml)
}
const HARNESS = { createFile: async () => { throw new Error('createFile not stubbed') }, getProjectFiles: async () => [] }
const OPTIONS = loadOptions()
const METHODS = OPTIONS.methods
const tick = () => new Promise((r) => setTimeout(r, 0))
function deferred() {
  let resolve
  const promise = new Promise((r) => { resolve = r })
  return { promise, resolve }
}
const TIMEOUT = { success: false, message: 'Editor result timed out', code: 'EDITOR_RESULT_TIMEOUT', outcomeUnknown: true }

// 引擎已空白就绪、正要装真文档的组件状态。executor.executeCommand 由各用例接管。
function makeVm(exec, fileSize = 4096) {
  const vm = {
    file: { id: 7, name: 'AI生成报告.docx', fileType: 'docx', fileSize },
    ready: false, statusKey: 'loadingDoc', docKind: 'writer', docLoadFailed: false,
    bootPct: 75, bootCap: 95, bootStageKey: 'openingDoc', dlLoaded: 0, dlTotal: 0, stuck: false,
    openFailCode: '',
    _endpointUp: true,
    emitted: [], calls: [], remounts: 0,
    $emit(ev, arg) { this.emitted.push([ev, arg]) },
    appendLog() {}, startBootTrickle() {}, logLoadFailure() {}, logLoadEvent() {}, initEvidence() {},
    fetchDocumentBytes: async () => new ArrayBuffer(fileSize),
    executor: { executeCommand: (action, params, opts) => {
      vm.calls.push({ action, params, opts })
      if (action === 'set_chrome') return Promise.resolve({ success: true, applied: { menubar: false, statusbar: false, toolbars: { standardbar: false } } })
      return exec(action, params, opts)
    } },
  }
  for (const name of ['finishDocLoad', 'prepareInitialChrome', 'loadDocument', 'retryLoad', 'bootMilestone', 'initWritingAssistance', 'loadWaitBudgetMs', 'countOfficeBaseline', 'startBaselineVerdict', 'dropBaselineVerdict', 'recheckBaseline', 'checkBaseline']) if (METHODS[name]) vm[name] = METHODS[name].bind(vm)
  // remountEditor 用真实现（它负责让在途链路作废），只把建元素那一步桩掉。
  // 新引擎的 executor 由 mountEditor 接线；这里复用同一个桩（各用例可改它的 executeCommand）。
  const execStub = vm.executor
  vm.mountEditor = () => { vm.executor = execStub }
  vm.remountEditor = function () { vm.remounts++; return METHODS.remountEditor.call(vm) }
  return vm
}

test('装载预算按字节数分级：≤1MB 30s、≤10MB 90s、更大 180s；未知按最大档', () => {
  assert.equal(loadBudgetMs(0), 30000)
  assert.equal(loadBudgetMs(9618), 30000)
  assert.equal(loadBudgetMs(1024 * 1024), 30000)
  assert.equal(loadBudgetMs(1024 * 1024 + 1), 90000)
  assert.equal(loadBudgetMs(10 * 1024 * 1024), 90000)
  assert.equal(loadBudgetMs(10 * 1024 * 1024 + 1), 180000)
  assert.equal(loadBudgetMs(undefined), 180000)
  assert.equal(loadBudgetMs(-1), 180000)
})

test('load_document 带着按字节数分级的预算发出，而不是一律 180s', async () => {
  const vm = makeVm(async () => ({ success: true, kind: 'writer' }), 9618)
  await vm.finishDocLoad()
  const load = vm.calls.find((c) => c.action === 'load_document')
  assert.equal(load.opts && load.opts.timeoutMs, 30000)
  assert.equal(vm.statusKey, 'ready')
})

test('「一直卡着」的 30s 计时从 load_document 真正发出时起算', async () => {
  const hang = deferred()
  const vm = makeVm(() => hang.promise)
  vm._stageChangedAt = Date.now() - 60000   // openingDoc 阶段早在空白就绪时就进入了
  vm.stuck = true
  const p = vm.finishDocLoad()
  await tick(); await tick()
  assert.ok(Date.now() - vm._stageChangedAt < 1000, '计时起点必须重置到命令发出那一刻')
  assert.equal(vm.stuck, false)
  hang.resolve({ success: true, kind: 'writer' })
  await p
})

test('引擎明确拒收（DOC_REJECTED）：直接落「文档无法打开」+ 诊断码，不重启重装', async () => {
  const vm = makeVm(async () => ({ success: false, code: 'DOC_REJECTED', message: 'load_document failed: file: loadComponentFromURL returned null' }))
  await vm.finishDocLoad()
  assert.equal(vm.remounts, 0)
  assert.equal(vm.statusKey, STATUS_OPEN_FAILED)
  assert.equal(vm.openFailCode, DIAG_DOC_REJECTED)
  assert.equal(vm.docLoadFailed, true, '保存闸必须落下：画布上是空白原型')
  assert.equal(OPTIONS.computed.loadingOverlayVisible.call({ statusKey: STATUS_OPEN_FAILED, ready: true, isError: true }), true,
    '失败原因与出路只有加载面板能放，终态下面板必须留着')
})

test('普通拒收仍是 DOC_REJECTED；CFB 头但不是加密包的 xlsx 落 DOC_ENCRYPTED 等用户输密码，不交给引擎', async () => {
  const cfb = new Uint8Array([0xd0, 0xcf, 0x11, 0xe0, 0xa1, 0xb1, 0x1a, 0xe1, 0, 0, 0, 0]).buffer
  for (const [bytes, want, engineCalls] of [[cfb, DIAG_DOC_ENCRYPTED, 0], [new ArrayBuffer(16), DIAG_DOC_REJECTED, 1]]) {
    const vm = makeVm(async () => ({ success: false, code: 'DOC_REJECTED', message: 'load_document failed' }))
    vm.file = { id: 7, name: '员工信息.xlsx', fileType: 'xlsx', fileSize: 16 }
    vm._bytesPromise = Promise.resolve(bytes)
    await vm.finishDocLoad()
    assert.equal(vm.statusKey, STATUS_OPEN_FAILED)
    assert.equal(vm.openFailCode, want)
    assert.equal(vm.calls.filter(c => c.action === 'load_document').length, engineCalls)
  }
})

test('设了打开密码（O14）：输对密码后引擎拿到明文；保存按原密码重新加密；重载沿用密钥；明文文件清掉密钥', async () => {
  const { decryptOoxml } = await import('../../src/utils/officeEncryption.js')
  const encrypted = new Uint8Array(readFileSync(new URL('../lowa-e2e/fixtures/encrypted/case-ledger.xlsx', import.meta.url)))
  const plain = new Uint8Array(readFileSync(new URL('../../../scripts/eval/fixtures/case-ledger.xlsx', import.meta.url)))
  // 引擎在装载途中会发 modified（真机实测）：模拟它，刚解开的文档不得被标脏
  const vm = makeVm(async (action, params) => {
    if (action === 'load_document' && params.bytes && !vm.__modifiedOnce) { vm.__modifiedOnce = true; vm.onDocModified() }
    return action === 'load_document' ? { success: true, kind: 'calc' } : { success: true }
  })
  vm.file = { id: 7, name: '案件台账.xlsx', fileType: 'xlsx', fileSize: encrypted.length }
  vm.dirty = false
  for (const name of ['onDocModified', 'scheduleAutoSave']) vm[name] = METHODS[name].bind(vm)
  vm.scheduleAnchorCheck = () => {}
  vm.passwordInput = ''
  vm.passwordState = ''
  vm.passwordAttempts = 0
  for (const name of ['submitPassword', 'sealForStorage', 'scheduleSlidePreviewCapture']) vm[name] = METHODS[name].bind(vm)
  vm._bytesPromise = Promise.resolve(encrypted.slice().buffer)
  const loads = () => vm.calls.filter(c => c.action === 'load_document' && c.params.bytes)

  await vm.finishDocLoad()
  assert.equal(vm.openFailCode, DIAG_DOC_ENCRYPTED)
  assert.equal(vm.docLoadFailed, true, '没解开之前保存闸关着')
  assert.equal(loads().length, 0, '密文不交给引擎')

  vm.passwordInput = 'awd-0415'
  await vm.submitPassword()
  assert.equal(vm.passwordState, 'wrong')
  assert.equal(vm.passwordInput, '', '输错清空，直接重输')
  assert.equal(vm.openFailCode, DIAG_DOC_ENCRYPTED)

  // 回车时 v-model 还没跟上（只到 'awd-0'）：以输入框随 confirm 事件带来的值为准
  vm.passwordInput = 'awd-0'
  await vm.submitPassword({ detail: { value: 'awd-0414' } })
  for (let i = 0; i < 50 && vm.statusKey !== 'ready'; i++) await tick()
  assert.equal(vm.statusKey, 'ready')
  assert.equal(vm.docLoadFailed, false)
  assert.equal(vm.passwordInput, '', '密码提交后不留在组件里')
  assert.equal(vm.dirty, false, '装载途中的 modified 不得把刚打开的文档标脏')
  assert.deepEqual(new Uint8Array(loads().at(-1).params.bytes), plain, '引擎拿到的是解开的明文')

  const sealed = await vm.sealForStorage(plain, 7)
  assert.equal(isEncryptedOoxml(sealed, 'a.xlsx'), true, '保存出去仍是加密文件')
  assert.deepEqual((await decryptOoxml(sealed, 'awd-0414')).plain, plain, '原密码能打开保存后的文件')
  await assert.rejects(vm.sealForStorage(plain, 8), '换了文件 id 绝不按别的文件的密钥写，也不写明文')

  // 保存后的重载 / 引擎重启：用内存里的文件密钥直接解，不再问密码
  vm._bytesPromise = Promise.resolve(sealed.slice().buffer)
  await vm.finishDocLoad()
  assert.equal(vm.openFailCode, '')
  assert.deepEqual(new Uint8Array(loads().at(-1).params.bytes), plain)
  assert.ok(vm._docCrypto, '重载后仍按密码保存')

  // 文件在别处去掉了密码：明文装载后清掉密钥，之后保存写明文（与磁盘上的文件一致）
  vm._bytesPromise = Promise.resolve(plain.slice().buffer)
  await vm.finishDocLoad()
  assert.equal(vm._docCrypto, null)
  assert.equal(await vm.sealForStorage(plain, 7), plain)
})

test('第一次超时自愈重装一次；第二次超时落「文档无法打开」+ EDITOR_LOAD_TIMEOUT', async () => {
  const vm = makeVm(async () => TIMEOUT)
  await vm.finishDocLoad()
  assert.equal(vm.remounts, 1, '第一次超时重启引擎')
  assert.notEqual(vm.statusKey, STATUS_OPEN_FAILED)
  // 新引擎就绪 → onEndpointReady → finishDocLoad
  vm._endpointUp = true
  await vm.finishDocLoad()
  assert.equal(vm.remounts, 1, '只自愈一次')
  assert.equal(vm.statusKey, STATUS_OPEN_FAILED)
  assert.equal(vm.openFailCode, DIAG_LOAD_TIMEOUT)
})

test('load_document 在途时点重试：重建引擎，不再追加第二条 load_document', async () => {
  const hang = deferred()
  const vm = makeVm(() => hang.promise)
  const p = vm.finishDocLoad()
  await tick(); await tick()
  assert.equal(vm.calls.filter((c) => c.action === 'load_document').length, 1)
  vm.retryLoad()
  await tick(); await tick()
  assert.equal(vm.remounts, 1, '必须走 remountEditor')
  assert.equal(vm.calls.filter((c) => c.action === 'load_document').length, 1, '不许再往挂住的队列后面排一条')
  // 挂住的那条在新引擎 boot 期间以超时收场：不许把状态落成失败、不许发 ready
  hang.resolve(TIMEOUT)
  await p
  assert.equal(vm.statusKey, 'booting')
  assert.equal(vm.ready, false)
  assert.equal(vm.emitted.filter(([e]) => e === 'ready').length, 0)
  assert.equal(vm.remounts, 1, '作废的那条不许再触发一次自愈重启')
})

test('重建后的新链路仍超时：用户那次重试算作自愈，直接落终态（不无限重启）', async () => {
  const hang = deferred()
  const vm = makeVm(() => hang.promise)
  vm.finishDocLoad()
  await tick(); await tick()
  vm.retryLoad()
  await tick()
  hang.resolve(TIMEOUT)
  vm.executor.executeCommand = async () => TIMEOUT
  vm._endpointUp = true
  await vm.finishDocLoad()
  assert.equal(vm.remounts, 1)
  assert.equal(vm.statusKey, STATUS_OPEN_FAILED)
  assert.equal(vm.openFailCode, DIAG_LOAD_TIMEOUT)
})

test('「文档无法打开」终态上的重试：重建引擎并清掉诊断码', async () => {
  const vm = makeVm(async () => ({ success: false, code: 'DOC_REJECTED', message: 'x' }))
  await vm.finishDocLoad()
  vm.retryLoad()
  assert.equal(vm.remounts, 1)
  assert.equal(vm.openFailCode, '')
})

test('没有装载在途（下载卡住）时的重试保持原语义：重走装载，不重建引擎', async () => {
  const hung = deferred()
  const vm = makeVm(async () => ({ success: true, kind: 'writer' }))
  vm._bytesPromise = hung.promise
  vm.finishDocLoad()
  await tick()
  vm.retryLoad()
  await tick(); await tick()
  assert.equal(vm.remounts, 0)
  assert.equal(vm.statusKey, 'ready')
})

test('openFailureOf：普通 relay 超时（未自愈过）不落终态；非拒收的引擎失败不落终态', () => {
  assert.equal(openFailureOf(Object.assign(new Error('t'), { code: 'EDITOR_RESULT_TIMEOUT' }), false), null)
  assert.equal(openFailureOf(new Error('HTTP 404'), true), null)
  assert.deepEqual(openFailureOf(Object.assign(new Error('x'), { code: 'DOC_REJECTED' }), false), { statusKey: STATUS_OPEN_FAILED, code: DIAG_DOC_REJECTED })
})

test('宿主等待预算：引擎未就绪多算一段冷启动', () => {
  const vm = makeVm(async () => ({ success: true }), 9618)
  assert.equal(vm.loadWaitBudgetMs(), 30000)
  vm._endpointUp = false
  assert.equal(vm.loadWaitBudgetMs(), 120000)
})

test('带密码的旧格式（O14b）：输对密码后引擎拿到解开的 .xls，只读不保存；另存为同密码的 .xlsx 副本并交接会话', async () => {
  const { decryptLegacyOffice } = await import('../../src/utils/legacyOfficeDecrypt.js')
  const { decryptOoxml, takeHandedOffSession } = await import('../../src/utils/officeEncryption.js')
  const encrypted = new Uint8Array(readFileSync(new URL('../lowa-e2e/fixtures/encrypted/legacy/rc4cryptoapi_password.xls', import.meta.url)))
  const plainXls = await decryptLegacyOffice(encrypted, 'a.xls', 'Password1234_')
  const exportedXlsx = new Uint8Array(readFileSync(new URL('../../../scripts/eval/fixtures/case-ledger.xlsx', import.meta.url)))
  const vm = makeVm(async (action, params) => action === 'load_document' ? { success: true, kind: 'calc' }
    : action === 'export_document' ? { success: true, bytes: exportedXlsx, name: params.name } : { success: true })
  vm.file = { id: 21, parentId: 5, name: '旧台账.xls', fileType: 'xls', fileSize: encrypted.length }
  Object.assign(vm, { passwordInput: '', passwordState: '', passwordAttempts: 0, legacyProtected: '', legacyCopyBusy: false, projectId: 3, dirty: false,
    $t: (k, p) => k + (p ? JSON.stringify(p) : ''), stampGeneratorMetadata: async (u8) => u8 })
  for (const name of ['submitPassword', 'sealForStorage', 'scheduleAutoSave', 'saveDocument', 'saveProtectedCopy', 'toSaveBytes', 'awaitBaselineVerdict', 'createCopyFile']) if (METHODS[name]) vm[name] = METHODS[name].bind(vm)
  vm._bytesPromise = Promise.resolve(encrypted.slice().buffer)
  const loads = () => vm.calls.filter(c => c.action === 'load_document' && c.params.bytes)

  await vm.finishDocLoad()
  assert.equal(vm.openFailCode, DIAG_DOC_ENCRYPTED)
  assert.equal(loads().length, 0, '密文不交给引擎')
  await vm.submitPassword({ detail: { value: 'wrong' } })
  assert.equal(vm.passwordState, 'wrong')
  await vm.submitPassword({ detail: { value: 'Password1234_' } })
  for (let i = 0; i < 50 && vm.statusKey !== 'ready'; i++) await tick()
  assert.equal(vm.statusKey, 'ready')
  assert.deepEqual(new Uint8Array(loads().at(-1).params.bytes), plainXls, '引擎拿到解开的旧格式')
  assert.equal(vm.legacyProtected, 'xlsx')

  // 只读：不排自动保存、saveDocument 直接拒绝、sealForStorage 绝不放行
  vm._dirtySince = Date.now()
  vm.scheduleAutoSave()
  assert.equal(vm._saveTimer, undefined)
  assert.equal(await vm.saveDocument(), false)
  assert.equal(vm.calls.some(c => c.action === 'export_document'), false, '原 .xls 一个字节都不写')
  await assert.rejects(vm.sealForStorage(exportedXlsx, 21))

  // 另存副本：同目录、.xlsx、内容是同密码的加密包；会话交给副本，原标签不再算未保存
  const uploads = [], created = []
  HARNESS.createFile = async (projectId, parentId, name, fileType) => {
    created.push({ projectId, parentId, name, fileType })
    if (created.length === 1) throw new Error('A file with this name already exists')
    return { id: 99, name }
  }
  vm.uploadBytes = async (url, bytes, name) => { uploads.push({ url, bytes, name }) }
  globalThis.uni = { showToast() {}, $emit: (ev, p) => { (globalThis.__emits ||= []).push([ev, p]) } }
  vm.dirty = true
  assert.equal(await vm.saveProtectedCopy(), true)
  assert.deepEqual(created.map(c => c.name), ['旧台账.xlsx', '旧台账 (1).xlsx'], '同名已存在就换名，不覆盖')
  assert.equal(created[0].parentId, 5)
  assert.equal(uploads.length, 1)
  assert.equal(uploads[0].url, '/upload/99')
  assert.deepEqual((await decryptOoxml(uploads[0].bytes, 'Password1234_')).plain, exportedXlsx, '副本用原密码能打开')
  assert.equal(vm.dirty, false)
  assert.ok(takeHandedOffSession(99), '副本的编辑器拿到会话，不再问密码')
  assert.equal(takeHandedOffSession(99), null, '会话只交一次')
  assert.deepEqual(globalThis.__emits.at(-1), ['awd:open-evidence-target', { fileId: 99 }])
})

// ---- dev-board#3198：新建副本的请求得了 502（可能已经建好）时，不多建、也不丢律师的字 ----
// 旧 Word / Excel / PPT 走同一个「另存副本」。folder 模拟服务器上的文件夹，creates 记它真收到几次新建。
function copyScene(ext) {
  const folder = [{ id: 1, name: '旧稿 - 附件.' + ext }], creates = [], replies = [], uploads = [], toasts = []
  const answer = (status) => Object.assign(new Error('HTTP ' + status), { status }, status === 502 ? { maybeProcessed: true } : status === 503 ? { maintenance: {} } : null)
  // 一次新建的回答：'made-502' = 建好了但回答丢了；'plain-502' = 同上，错误上只有状态码；数字 = 没建成；没有 = 正常
  HARNESS.createFile = async (projectId, parentId, name) => {
    creates.push(name)
    const reply = replies.shift()
    if (typeof reply === 'number') throw answer(reply)
    const row = { id: 100 + creates.length, name, isFolder: false }
    folder.push(row)
    if (reply === 'made-502') throw answer(502)
    if (reply === 'plain-502') throw Object.assign(new Error('x'), { status: 502 })
    return row
  }
  HARNESS.getProjectFiles = async () => folder.map(x => ({ ...x }))
  globalThis.uni = { showToast: ({ title }) => toasts.push(title), $emit() {} }
  const vm = { file: { id: 21, parentId: 5, name: '旧稿.' + ext.slice(0, 3) }, projectId: 3, legacyProtected: ext, legacyImport: true, legacyCopyBusy: false,
    dirty: true, $t: (k) => k, $emit() {}, appendLog() {}, stampGeneratorMetadata: async (u8) => u8, uploadFails: 0,
    executor: { executeCommand: async () => ({ success: true, bytes: new Uint8Array([1, 2, 3]) }) },
    uploadBytes: async (url) => { if (vm.uploadFails) throw answer(vm.uploadFails); uploads.push(url) } }
  for (const name of ['saveProtectedCopy', 'toSaveBytes', 'createCopyFile']) if (METHODS[name]) vm[name] = METHODS[name].bind(vm)
  return { vm, folder, creates, replies, uploads, toasts, save: () => vm.saveProtectedCopy() }
}

// 认不准这一份是不是这次建的，就绝不往里写：同名的、开头一样的都可能是别人刚建的。
test('另存副本得了 502：不认领、不再建、不上传，照实说不确定，字还在', async () => {
  for (const ext of ['docx', 'xlsx', 'pptx']) for (const reply of ['made-502', 502, 'plain-502']) {
    const c = copyScene(ext), at = `${ext} ${reply}`
    c.replies.push(reply)
    assert.equal(await c.save(), false, at)
    assert.deepEqual(c.creates, ['旧稿.' + ext], at + '：只建一次')
    assert.deepEqual(c.uploads, [], at + '：什么都不传')
    assert.equal(c.vm.dirty, true, at + '：还是未保存')
    assert.deepEqual(c.toasts, ['editor.legacyProtected.copyUnsure'], at)
  }
})

test('另存副本得了 502、别人同时新建了同名或名字相近的文件：绝不写进去，再点也不写', async () => {
  for (const ext of ['docx', 'xlsx', 'pptx']) for (const other of ['旧稿.' + ext, '旧稿 (1).' + ext, '旧稿 - 无关.' + ext]) {
    const c = copyScene(ext), at = other
    const create = HARNESS.createFile
    HARNESS.createFile = async (...args) => { c.folder.push({ id: 999, name: other, isFolder: false }); return create(...args) }
    c.replies.push(502)
    assert.equal(await c.save(), false, at)
    assert.deepEqual([c.creates.length, c.uploads, c.vm.dirty], [1, [], true], at)
    HARNESS.createFile = create
    // 看过文件夹以后再点，是律师自己的决定：另建一份，仍不碰别人的
    assert.equal(await c.save(), true, at)
    assert.deepEqual(c.uploads, ['/upload/102'], at)
  }
})

test('另存副本遇到维护中或别的错误：只发一次就停，恢复后再点能存上', async () => {
  for (const status of [503, 500]) {
    const c = copyScene('xlsx')
    c.replies.push(status)
    assert.equal(await c.save(), false)
    assert.equal(c.creates.length, 1, String(status))
    assert.equal(c.vm.dirty, true)
    assert.equal(await c.save(), true)
    assert.deepEqual(c.folder.map(x => x.name), ['旧稿 - 附件.xlsx', '旧稿.xlsx'])
  }
})

test('副本建好了、内容没传上去：再点还用那一份；那份被删了就重新建', async () => {
  const c = copyScene('docx')
  c.vm.uploadFails = 503
  assert.equal(await c.save(), false)
  c.vm.uploadFails = 0
  assert.equal(await c.save(), true)
  assert.deepEqual([c.creates.length, c.uploads], [1, ['/upload/101']])

  const gone = copyScene('docx')
  gone.vm.uploadFails = 503
  await gone.save()
  gone.folder.splice(1)
  gone.vm.uploadFails = 0
  assert.equal(await gone.save(), true)
  assert.deepEqual(gone.uploads, ['/upload/102'])
})

// ---- dev-board#2545：只读预览显示时，卡住/打不开也要有出路 ----
// 预览一出来，加载卡片（「一直卡着？点此重试」所在处）整块藏起；以前预览条上只有进度和文字，
// 装载永远不回时用户只能干等或关标签。现在预览条在「卡住」与「打不开」两态都给「重新加载」。
test('预览条上的「重新加载」：卡住或判定打不开时出现，其余情况不出现', () => {
  const visible = (s) => OPTIONS.computed.stripReloadVisible.call({
    previewReady: true, noWebGL: false, chromeInitFailed: false, stuck: false, openFailed: false, openFailCode: '', ...s })
  assert.equal(visible({}), false, '正常加载中不出按钮')
  assert.equal(visible({ stuck: true }), true, '同一阶段 30s 无进展：给出路')
  assert.equal(visible({ openFailed: true, openFailCode: 'EDITOR_LOAD_TIMEOUT' }), true, '重启重装后仍无响应：给出路')
  assert.equal(visible({ openFailed: true, openFailCode: 'DOC_ENCRYPTED', stuck: true }), false, '等密码的文件不给重启')
  assert.equal(visible({ previewReady: false, stuck: true }), false, '没有预览时出路在加载卡片上，不重复')
  assert.equal(visible({ noWebGL: true, stuck: true }), false, '没有 WebGL：重启没有意义')
  // 模板接线：按钮真的绑在这个判据和 retryLoad 上
  assert.match(SRC, /<view v-if="stripReloadVisible" class="libre-loading-retry libre-strip-reload" @click="retryLoad">/)
})

test('卡住满 30s：亮出出路并打一行带文件类型/大小/耗时的日志（只打一次）', (t) => {
  t.mock.timers.enable({ apis: ['setInterval', 'Date'], now: 1_000_000 })
  const logs = []
  t.mock.method(console, 'log', (...a) => { logs.push(a) })
  const vm = makeVm(() => new Promise(() => {}), 2 * 1024 * 1024)
  vm.isError = false
  vm.startBootTrickle = METHODS.startBootTrickle.bind(vm)
  vm.logLoadEvent = METHODS.logLoadEvent.bind(vm)
  vm._loadStartedAt = 1_000_000
  vm._loadInFlight = {}
  vm._stageChangedAt = 1_000_000
  vm.startBootTrickle()
  t.mock.timers.tick(29_600)
  assert.equal(vm.stuck, false, '30s 之内不打扰')
  t.mock.timers.tick(800)
  assert.equal(vm.stuck, true)
  t.mock.timers.tick(4_000)
  const stalled = logs.filter((a) => a[0] === '[libre-editor] doc-load-stalled')
  assert.equal(stalled.length, 1)
  const rec = JSON.parse(stalled[0][1])
  assert.equal(rec.fileType, 'docx')
  assert.equal(rec.fileSize, 2 * 1024 * 1024)
  assert.equal(rec.loadInFlight, true)
  assert.ok(rec.elapsedMs >= 30_000, 'elapsedMs=' + rec.elapsedMs)
  clearInterval(vm._bootTimer)
})

test('装载在途时点「重新加载」：只重建本实例的引擎、记一行日志，不导出不保存', async (t) => {
  const logs = []
  t.mock.method(console, 'log', (...a) => { logs.push(a) })
  const hang = deferred()
  const vm = makeVm(() => hang.promise)
  vm.logLoadEvent = METHODS.logLoadEvent.bind(vm)
  vm.finishDocLoad()
  await tick(); await tick()
  vm.stuck = true
  vm.retryLoad()
  await tick()
  assert.equal(vm.remounts, 1)
  assert.equal(logs.filter((a) => a[0] === '[libre-editor] doc-load-reload').length, 1)
  assert.equal(vm.calls.filter((c) => c.action === 'export_document').length, 0, '卡住的文档一个字节都不导出')
  assert.equal(vm.stuck, false)
})

// dev-board#2775: the open-time text check exports the file right after loading it. On some files that export hangs the
// engine or breaks it; the file must still open, once, without the check, and every other file keeps its check.
const loads = (vm) => vm.calls.filter(c => c.action === 'load_document').map(c => !!c.params.baseline)
const fileWith = (vm, id, text) => { vm.file = { id, name: 'a.docx', fileType: 'docx', fileSize: text.length }; vm.fetchDocumentBytes = async () => new TextEncoder().encode(text).buffer }
function checkVm(id, text, answer) {
  const vm = makeVm((action, params) => action === 'load_document' ? answer(params, vm) : { success: true })
  for (const name of ['startBaselineVerdict', 'dropBaselineVerdict', 'recheckBaseline', 'awaitBaselineVerdict', 'onGuestProcessGone', 'currentRevisionView', 'forgetTextLossCopy', 'dropSaveStateOfLostEngine']) vm[name] = METHODS[name].bind(vm)
  vm.checkBaseline = async () => ({ verdict: 'clean', kinds: [], sha: 'x' })
  vm.afterEngineRenewed = () => {}
  vm.$refs = {}
  fileWith(vm, id, text)
  return vm
}
const settle = async () => { for (let i = 0; i < 20; i++) await tick() }

test('the open-time check hangs: one restart, then the file opens without it, is unchecked, and never hangs again', async () => {
  const hang = params => params.baseline ? TIMEOUT : { success: true, kind: 'writer' }
  const vm = checkVm(101, 'hang', hang)
  await vm.finishDocLoad(); await settle()
  assert.equal(vm.remounts, 1)
  await vm.finishDocLoad()
  assert.deepEqual(loads(vm), [true, false])
  assert.equal(vm.docLoadFailed, false); assert.equal(vm.statusKey, 'ready')
  const { verdict } = await vm.awaitBaselineVerdict(101)
  assert.equal(verdict.verdict, 'unchecked', 'saved as before the check existed, no false "loses content"')
  // closed and opened again (a new editor), and a second load in the same one
  const again = checkVm(101, 'hang', hang)
  await again.finishDocLoad(); await again.finishDocLoad()
  assert.deepEqual(loads(again), [false, false]); assert.equal(again.remounts, 0)
  // another file with the same bytes, and the same file with other bytes, are checked
  for (const [id, text] of [[102, 'hang'], [101, 'changed']]) {
    const other = checkVm(id, text, async () => ({ success: true, kind: 'writer' }))
    await other.finishDocLoad()
    assert.deepEqual(loads(other), [true]); assert.equal((await other.awaitBaselineVerdict(id)).verdict.verdict, 'clean')
  }
})

test('the load answers but the export broke the engine: restart and open without the check', async () => {
  const vm = checkVm(111, 'trap', params => ({ success: true, kind: 'writer', ...(params.baseline ? { baselineError: 'Maximum call stack size exceeded' } : {}) }))
  vm._loadSelfHealed = true // also right after a "try again"
  await vm.finishDocLoad(); await settle()
  assert.equal(vm.remounts, 1); assert.equal(vm.docLoadFailed, false)
  await vm.finishDocLoad()
  assert.deepEqual(loads(vm), [true, false]); assert.equal(vm.statusKey, 'ready')
})

test('the engine process dies in the check: one restart, then without it', async () => {
  const vm = checkVm(121, 'crash', params => params.baseline ? new Promise(resolve => { vm.executor.dispose = () => resolve({ success: false, code: 'EDITOR_DISPOSED' }) }) : { success: true, kind: 'writer' })
  const first = vm.finishDocLoad(); await settle()
  await vm.onGuestProcessGone('crashed'); await first; await settle()
  assert.equal(vm.remounts, 1)
  await vm.finishDocLoad()
  assert.deepEqual(loads(vm), [true, false]); assert.equal(vm.statusKey, 'ready')
})

test('any real answer keeps the check: an export the engine refuses, a rejected file, a tab closed after a moment', async () => {
  const answers = [{ success: true, kind: 'writer', baselineError: 'com.sun.star.task.ErrorCodeIOException' },
    { success: true, kind: 'writer', baselineError: 'DOCX_INVALID_XML' }, { success: false, code: 'DOC_REJECTED', message: 'no' }, { success: false, code: 'EDITOR_DISPOSED', message: 'closed' }]
  for (const [i, answer] of answers.entries()) {
    const vm = checkVm(131 + i, 'ok', async () => answer)
    await vm.finishDocLoad(); await settle()
    assert.equal(vm.remounts, 0, JSON.stringify(answer))
    await vm.finishDocLoad()
    assert.deepEqual(loads(vm), [true, true], JSON.stringify(answer))
  }
})
