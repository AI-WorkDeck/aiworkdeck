// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 两个案件并排、两边都开着编辑器而内存不够时：收起律师没在用的那份，点它或 AI 要改它就恢复。
// 前半用 LibreOfficeEditor 的真方法，后半用 librePool 的真方法；引擎、盘和系统内存是假的。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const read = path => readFileSync(new URL('../../src/' + path, import.meta.url), 'utf8')
const source = read('components/LibreOfficeEditor.vue')
const script = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>'))
  .replace(/^import [\s\S]*?from\s*'[^']*'\s*$/gm, '').replace(/^import .*$/gm, '').replace(/export default \{/, 'return {')
const names = [...source.matchAll(/^import (?:(\w+)|\{([^}]*)\})/gm)].flatMap(m => m[1] ? [m[1]] : m[2].split(',').map(n => n.trim().split(/\s+as\s+/).pop()).filter(Boolean))
const stubs = { getFileBytesUrl: id => '/files/' + id }
const options = new Function(...names, script)(...names.map(n => stubs[n] || null))

function editor(extra = {}) {
  const log = []
  const engine = { dispose: () => log.push('engine gone'), executeCommand: async action => { log.push(action); return { success: true, paragraph: 3, offset: 0 } } }
  const vm = {
    resting: false, restPainted: false, restWaiting: false, ready: true, executor: engine, file: { id: 7, name: '续约稿.docx' },
    docLoadFailed: false, memoryRenewing: false, calcCellEditing: false, dirty: false, saving: false, previewReady: false,
    $refs: {}, $nextTick: async () => {}, $emit: (name, value) => log.push(name + (value === engine ? ':engine' : '')),
    flushSave: async options => { log.push('save' + (options.final && options.allowQuestion === false ? ':final,no question' : '')); return true },
    fetchDocumentBytes: async url => { log.push('read ' + url); return new ArrayBuffer(4) },
    currentRevisionView: () => 'all', appendLog() {}, tryDocxPreview: async () => { log.push('paint') },
    teardownEngine() { this.ready = false; this.executor = null; log.push('teardown') },
    remountEditor: async () => { log.push('boot') },
  }
  for (const name of ['restBlocked', 'aiBusy', 'rest', 'paintResting', 'wake', 'prepareCheckpointRestore', 'failCheckpointRestore', 'reloadFromBackend']) {
    assert.equal(typeof options.methods[name], 'function', name)
    vm[name] = options.methods[name].bind(vm)
  }
  return Object.assign(vm, { log }, extra)
}

test('收起：先存好、记下位置、取回存好的内容，再关引擎，原位画只读画面', async () => {
  const vm = editor()
  assert.equal(await vm.rest(), true)
  assert.deepEqual(vm.log, ['save:final,no question', 'get_view_position', 'read /files/7', 'close:engine', 'teardown', 'paint'])
  assert.equal(vm.resting, true)
  assert.equal(vm.restPainted, true)
  assert.equal(vm._engineRenewal.position.paragraph, 3)
})

test('存不上就不收：引擎还在，什么都没动', async () => {
  for (const flushSave of [async () => false, async () => 'timeout']) {
    const vm = editor({ flushSave })
    assert.equal(await vm.rest(), false)
    assert.equal(vm.resting, false)
    assert.ok(vm.executor && vm.ready)
    assert.deepEqual(vm.log, [])
  }
})

test('存好了却取不回来，也不收', async () => {
  const vm = editor({ fetchDocumentBytes: async () => { throw new Error('offline') } })
  assert.equal(await vm.rest(), false)
  assert.ok(vm.executor)
  assert.ok(!vm.log.includes('teardown'))
})

test('律师刚碰过、AI 正在改、正在输入、有打开密码、原生引擎：都不收', async () => {
  for (const busy of [
    { _lastInteractionAt: Date.now() - 50000 }, { _cmdBusy: 1 }, { _lastCmdAt: Date.now() - 7000 }, { _imeComposing: true },
    { calcCellEditing: true }, { _docCrypto: {} }, { _nativeSurface: {} }, { _checkpointRestoreId: 'r' }, { docLoadFailed: true },
  ]) {
    const vm = editor(busy)
    assert.equal(await vm.rest(), false, Object.keys(busy)[0])
    assert.deepEqual(vm.log, [], Object.keys(busy)[0])
  }
  assert.equal(await editor({ _lastInteractionAt: Date.now() - 61000, _lastCmdAt: Date.now() - 9000 }).rest(), true)
})

test('存盘途中律师或 AI 又动了这份：不收', async () => {
  for (const touch of [vm => { vm._lastInteractionAt = Date.now() }, vm => { vm._lastCmdAt = Date.now() }, vm => { vm.dirty = true }]) {
    const vm = editor()
    vm.fetchDocumentBytes = async () => { touch(vm); return new ArrayBuffer(4) }
    assert.equal(await vm.rest(), false)
    assert.ok(vm.executor)
  }
})

test('只读画面停在收起前光标那一段；表格里的段落不算在内', async () => {
  const seen = []
  const box = { querySelectorAll: selector => { seen.push(selector); return [0, 1, 2, 3].map(n => ({ scrollIntoView: () => seen.push(n) })) } }
  const vm = editor({ $refs: { docxPreviewHost: box } })
  await vm.rest()
  assert.deepEqual(seen, ['article > p', 3])
})

test('恢复：律师点的接上键盘，AI 要改的不抢键盘；不拿打开时的旧内容', async () => {
  for (const focus of [true, false]) {
    const vm = editor({ _bytesPromise: Promise.resolve('打开时的旧内容') })
    await vm.rest()
    vm.restWaiting = true
    await vm.wake({ focus })
    assert.equal(vm._wakeQuiet, !focus)
    assert.equal(vm._bytesPromise, null)
    assert.equal(vm.resting, false)
    assert.equal(vm.restWaiting, false)
    await vm.wake({ focus: true })
    assert.equal(vm.log.filter(x => x === 'boot').length, 1, '已经在恢复，不再起一次')
  }
})

test('收起着时退回版本：不用等引擎，只把画面换成新内容', async () => {
  const vm = editor()
  await vm.rest()
  vm.log.length = 0
  assert.equal(await vm.prepareCheckpointRestore('r1'), true)
  assert.equal(await vm.reloadFromBackend('r1'), true)
  assert.deepEqual(vm.log, ['read /files/7', 'paint'])
  vm.failCheckpointRestore('r1')
  assert.equal(vm.docLoadFailed, false)
  assert.equal(vm.resting, true)
})

// ---- 收哪一份、什么时候恢复 ----
const GiB = 1024 ** 3
const TIGHT = { availableBytes: GiB, commitUsedBytes: 8 * GiB, commitLimitBytes: 10 * GiB }
const ROOMY = { availableBytes: 4 * GiB, commitUsedBytes: 4 * GiB, commitLimitBytes: 10 * GiB }
const settle = () => new Promise(resolve => setImmediate(resolve))

function pool({ sample = TIGHT, platform = 'win32', total = 8 * GiB } = {}) {
  const state = { sample, now: 0 }
  const timers = new Map()
  let seq = 0
  const body = read('pages/project-overview/librePool.js').replace(/^\s*import[\s\S]*?from\s*'[^']*'\s*$/gm, '')
    .replace(/export const librePoolMethods = \{/, 'return {')
  const methods = new Function('isDesktopHost', 'host', 'setTimeout', 'clearTimeout', 'Date', body)(() => true,
    { systemMemory: { totalBytes: total, sample: () => state.sample }, chrome: { platform } },
    (fn, ms) => { timers.set(++seq, { fn, ms }); return seq }, id => timers.delete(id), { now: () => state.now })
  const vm = {
    libreLruKeys: [], libreSpares: [], _libreRefs: {}, _libreExecMap: {}, pdfKeepAliveKeys: [], leftFiles: [], rightFiles: [],
    splitMode: true, focusedPane: 'left', activeFileIdLeft: null, activeFileIdRight: null, useLibreEditor: () => true,
  }
  for (const [key, fn] of Object.entries(methods)) vm[key] = fn.bind(vm)
  const fire = async ms => {
    for (const [id, timer] of [...timers]) if (timer.ms === ms) { timers.delete(id); state.now += ms; timer.fn() }
    for (let i = 0; i < 5; i++) await settle()
  }
  const open = (pane, id, matter = null) => {
    const Side = pane === 'left' ? 'Left' : 'Right'
    const file = { id, fileSize: 300 * 1024, ...(matter ? { workspaceProjectId: matter, matterName: '别的案件' } : {}) }
    const inst = {
      file, ready: true, resting: false, restWaiting: false, busy: false, calls: [],
      flushSave: async () => true, aiBusy() { return this.busy },
      async rest() { if (this.busy) return false; this.calls.push('rest'); this.resting = true; this.ready = false; return true },
      async wake(options) { this.calls.push(options.focus ? 'wake:focus' : 'wake'); this.resting = false; this.restWaiting = false },
    }
    vm[pane + 'Files'].push(file)
    vm['activeFile' + Side] = file
    vm['activeFileId' + Side] = id
    vm._libreRefs[pane + ':' + id] = inst
    vm.onActiveOfficeFileChanged(pane, file)
    return inst
  }
  return { vm, state, timers, fire, open }
}

test('分屏两份都开着、内存紧：只收没在用的那一格，另一格不动', async () => {
  for (const [front, kept, gone] of [['left', 0, 1], ['right', 1, 0]]) {
    const { vm, fire, open } = pool()
    const both = [open('left', 1), open('right', 2, '9')]
    vm.focusedPane = front
    await fire(30000)
    assert.deepEqual(both[gone].calls, ['rest'])
    assert.deepEqual(both[kept].calls, [])
  }
})

test('内存够、不是 Windows、或内存在 12GB 以上：一份都不收', async () => {
  for (const setup of [{ sample: ROOMY }, { platform: 'darwin' }, { total: 16 * GiB }]) {
    const { fire, open } = pool(setup)
    const both = [open('left', 1), open('right', 2, '9')]
    await fire(30000)
    await fire(30000)
    assert.deepEqual(both.map(inst => inst.calls), [[], []])
  }
})

test('后台还有别的引擎时先让后台的走，看得见的两份不动', async () => {
  const { vm, state, fire, open } = pool({ sample: ROOMY })
  open('left', 3)
  const both = [open('left', 1), open('right', 2, '9')]
  state.sample = TIGHT
  await fire(30000)
  assert.ok(!vm.libreLruKeys.includes('left:3'))
  assert.deepEqual(both.map(inst => inst.calls), [[], []])
})

test('律师点到收起的那一格：马上恢复、接上键盘，不看内存', async () => {
  const { vm, open } = pool()
  open('left', 1)
  const right = open('right', 2, '9')
  await right.rest()
  vm.wakeLibreInFront()
  assert.deepEqual(right.calls, ['rest'], '焦点不在那一格，不动它')
  vm.focusedPane = 'right'
  vm.wakeLibreInFront()
  assert.deepEqual(right.calls, ['rest', 'wake:focus'])
})

test('AI 要改收起的那份：不抢键盘，只恢复自己案件的', async () => {
  const { vm, open } = pool({ sample: ROOMY })
  const left = open('left', 1), right = open('right', 2, '9')
  await right.rest()
  await vm.wakeRestingLibre()
  assert.deepEqual(right.calls, ['rest'], '打开着的这个案件的 AI 不动别的案件那份')
  await vm.wakeRestingLibre(null, '9')
  assert.deepEqual(right.calls, ['rest', 'wake'])
  assert.deepEqual(left.calls, [], '内存够就两份都开')
})

test('两边的 AI 都要改：等另一边改完再换，只等一次', async () => {
  const { vm, fire, open } = pool()
  const left = open('left', 1), right = open('right', 2, '9')
  await right.rest()
  left.busy = true
  const waking = vm.wakeRestingLibre(2, '9')
  vm.wakeRestingLibre(2, '9')
  await settle()
  assert.equal(right.restWaiting, true)
  await fire(500)
  assert.deepEqual(right.calls, ['rest'])
  left.busy = false
  await fire(500)
  await waking
  assert.deepEqual(left.calls, ['rest'])
  assert.deepEqual(right.calls, ['rest', 'wake'])
})

test('另一边一直不停：最多等 20 秒就照常恢复，另一边也不收', async () => {
  const { vm, state, fire, open } = pool()
  const left = open('left', 1), right = open('right', 2, '9')
  await right.rest()
  left.busy = true
  const waking = vm.wakeRestingLibre(2, '9')
  await settle()
  const from = state.now
  while (right.restWaiting && state.now - from < 60000) await fire(500)
  await waking
  assert.equal(state.now - from, 20000)
  assert.deepEqual(left.calls, [])
  assert.deepEqual(right.calls, ['rest', 'wake'])
})
