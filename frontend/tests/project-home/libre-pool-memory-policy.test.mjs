// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const src = readFileSync(new URL('../../src/pages/project-overview/librePool.js', import.meta.url), 'utf8')
const GiB = 1024 ** 3
function vmFor(totalBytes, timers = { setTimeout, clearTimeout }, platform, sample) {
  const body = src.replace(/^\s*import[\s\S]*?from\s*'[^']*'\s*$/gm, '')
    .replace(/export const librePoolMethods = \{/, 'return {')
  const methods = new Function('isDesktopHost', 'host', 'setTimeout', 'clearTimeout', body)(() => true, totalBytes === undefined ? {} : { systemMemory: { totalBytes, ...(sample ? { sample } : {}) }, ...(platform ? { chrome: { platform } } : {}) }, timers.setTimeout, timers.clearTimeout)
  const vm = {
    libreLruKeys: [], libreSpares: [], _libreRefs: {}, _libreExecMap: {},
    pdfKeepAliveKeys: [],
    leftFiles: [], rightFiles: [], splitMode: false, activeFileIdLeft: null, activeFileIdRight: null,
    useLibreEditor: () => true,
  }
  for (const [key, fn] of Object.entries(methods)) vm[key] = fn.bind(vm)
  return vm
}
function add(vm, pane, id, flushSave = async () => true) {
  if (pane === 'right') vm.splitMode = true
  const file = { id, fileSize: 300 * 1024 }
  vm[pane + 'Files'].push(file)
  vm['activeFile' + (pane === 'left' ? 'Left' : 'Right')] = file
  vm._libreRefs[pane + ':' + id] = { file, ready: true, flushSave }
  vm['activeFileId' + (pane === 'left' ? 'Left' : 'Right')] = id
  vm.onActiveOfficeFileChanged(pane, file)
  return file
}
const settle = () => new Promise(resolve => setImmediate(resolve))
// Two ready background documents: the warm spare is only replenished while the user works on
// two or more documents (dev-board#1939), so the timing mechanics below run in that state.
function multiDoc(vm) {
  for (const id of [98, 99]) {
    const file = { id, fileSize: 300 * 1024 }
    vm.leftFiles.push(file)
    vm.libreLruKeys.push('left:' + id)
    vm._libreRefs['left:' + id] = { file, ready: true, flushSave: async () => true }
  }
}

function warmupVm(total = 16 * GiB) {
  const pending = new Map()
  let seq = 0
  let now = 0
  const vm = vmFor(total, {
    setTimeout(fn, ms) { const id = ++seq; pending.set(id, { fn, ms, due: now + ms }); return id },
    clearTimeout(id) { pending.delete(id) },
  })
  const advance = ms => {
    const end = now + ms
    for (;;) {
      const next = [...pending.entries()].sort((a, b) => a[1].due - b[1].due)[0]
      if (!next || next[1].due > end) break
      const [id, timer] = next
      now = timer.due
      pending.delete(id)
      timer.fn()
    }
    now = end
  }
  const tick = () => {
    assert.equal(pending.size, 1)
    const { ms, due } = pending.values().next().value
    assert.equal(ms, 2000)
    advance(due - now)
  }
  return { vm, pending, tick, advance }
}

test('foreground ready restarts the full warmup delay before another engine can boot', () => {
  const { vm, pending, advance } = warmupVm()
  add(vm, 'left', 1)
  vm._libreRefs['left:1'].ready = false
  multiDoc(vm)
  vm.scheduleLibreSpare()
  advance(1800)
  vm._libreRefs['left:1'].ready = true
  vm.onLibreReady({ executeCommand() {} }, 'left', 1)
  assert.equal(pending.size, 1)
  advance(200)
  assert.equal(vm.libreSpares.length, 0, 'the original empty-workbench deadline must be cancelled')
  advance(1799)
  assert.equal(vm.libreSpares.length, 0)
  advance(1)
  assert.equal(vm.libreSpares.length, 1)
})

test('warmup yields to every loading document and resumes when all are ready', () => {
  const { vm, pending, tick } = warmupVm()
  add(vm, 'left', 1)
  add(vm, 'right', 2)
  vm._libreRefs['left:1'].ready = false
  vm._libreRefs['right:2'].ready = false
  multiDoc(vm)
  vm.scheduleLibreSpare()
  tick()
  assert.equal(vm.libreSpares.length, 0)
  vm._libreRefs['left:1'].ready = true
  tick()
  assert.equal(vm.libreSpares.length, 0)
  vm._libreRefs['right:2'].ready = true
  tick()
  assert.equal(vm.libreSpares.length, 1)
  assert.equal(pending.size, 0)
})

for (const statusKey of ['bootFailed', 'loadFailed', 'desktopOnly', 'unsupported']) {
  test(`warmup resumes after a document reaches ${statusKey}`, () => {
    const { vm, tick } = warmupVm()
    add(vm, 'left', 1)
    vm._libreRefs['left:1'].ready = false
    multiDoc(vm)
    vm.scheduleLibreSpare()
    tick()
    assert.equal(vm.libreSpares.length, 0)
    vm._libreRefs['left:1'].statusKey = statusKey
    tick()
    assert.equal(vm.libreSpares.length, 1)
  })
}

test('warmup waits for a pending mount and resumes after its tab closes, ignoring a stale ref', () => {
  const { vm, tick } = warmupVm()
  add(vm, 'left', 1)
  delete vm._libreRefs['left:1']
  multiDoc(vm)
  vm.scheduleLibreSpare()
  tick()
  assert.equal(vm.libreSpares.length, 0)
  vm.leftFiles = []
  vm.activeFileIdLeft = null
  vm._libreRefs['left:1'] = { file: { id: 1 }, ready: false }
  tick()
  assert.equal(vm.libreSpares.length, 1)
})

test('a closed right pane and inactive unmounted tabs do not block warmup', () => {
  const { vm, tick } = warmupVm()
  add(vm, 'right', 1)
  vm._libreRefs['right:1'].ready = false
  vm.leftFiles = [{ id: 2 }]
  multiDoc(vm)
  vm.scheduleLibreSpare()
  tick()
  assert.equal(vm.libreSpares.length, 0)
  vm.splitMode = false
  tick()
  assert.equal(vm.libreSpares.length, 1)
})

test('an existing blank spare survives a loading document without another timer', () => {
  const { vm, pending, tick } = warmupVm()
  multiDoc(vm)
  vm.initLibreSpare()
  const spare = vm.libreSpares[0]
  add(vm, 'right', 1)
  vm._libreRefs['right:1'].ready = false
  vm.scheduleLibreSpare()
  tick()
  assert.deepEqual(vm.libreSpares, [spare])
  assert.equal(pending.size, 0)
})

test('a deferred warmup stops when its overview becomes inactive', () => {
  const { vm, pending, tick } = warmupVm()
  add(vm, 'left', 1)
  vm._libreRefs['left:1'].ready = false
  multiDoc(vm)
  vm.scheduleLibreSpare()
  tick()
  assert.equal(vm.libreSpares.length, 0)
  vm.isActiveOverviewInstance = () => false
  tick()
  assert.equal(vm.libreSpares.length, 0)
  assert.equal(pending.size, 0)
})

for (const total of [8 * GiB, 7.7 * GiB, undefined, 0, NaN]) {
  test(`8 GiB or unknown memory keeps first-open prewarming but never adds a spare beside a document (${total})`, () => {
    const vm = vmFor(total)
    vm.initLibreSpare()
    assert.equal(vm.libreSpares.length, 1)
    const spare = vm.libreSpares[0]
    add(vm, 'left', 1)
    assert.equal(spare.file.id, 1)
    vm.onLibreSpareReady(spare, { executeCommand() {} })
    assert.equal(vm._libreSpareTimer, undefined)
    vm.initLibreSpare()
    assert.equal(vm.libreSpares.length, 1)
  })
}
test('known 16 GiB device retains prewarming', () => {
  const vm = vmFor(16 * GiB)
  vm.initLibreSpare()
  vm.initLibreSpare()
  assert.equal(vm.libreSpares.length, 1)
})
test('8 GiB keeps active document and one recent background document; adopted entries leave too', async () => {
  const vm = vmFor(8 * GiB)
  const first = add(vm, 'left', 1)
  vm.libreSpares.push({ key: 1, file: first })
  add(vm, 'left', 2)
  add(vm, 'left', 3)
  await settle()
  assert.deepEqual(vm.libreLruKeys, ['left:3', 'left:2'])
  assert.equal(vm.libreSpares.length, 0)
})
// dev-board#2218: Windows below 12 GiB keeps one engine; macOS and Linux keep the budget above.
// A live shell (sample() present) with no room; a shell without sample() is covered below (inert, = 0.94.3).
const winVm = total => vmFor(total, undefined, 'win32', () => null)
for (const total of [8 * GiB, 11.9 * GiB]) {
  test(`Windows below 12 GiB (${total / GiB} GiB) only the active document keeps an engine; adopted entries leave too (dev-board#2218)`, async () => {
    const vm = winVm(total)
    const first = add(vm, 'left', 1)
    vm.libreSpares.push({ key: 1, file: first })
    add(vm, 'left', 2)
    add(vm, 'left', 3)
    await settle()
    assert.deepEqual(vm.libreLruKeys, ['left:3'])
    assert.equal(vm.libreSpares.length, 0)
  })
}
test('Windows at 12 GiB keeps background documents as before (dev-board#2218 boundary)', async () => {
  const vm = winVm(12 * GiB)
  add(vm, 'left', 1)
  add(vm, 'left', 2)
  add(vm, 'left', 3)
  await settle()
  assert.deepEqual(vm.libreLruKeys, ['left:3', 'left:2', 'left:1'])
})
// dev-board#2218 adaptive: with room, Windows below 12 GiB keeps the previous document's engine too.
const ROOMY = { availableBytes: 3 * GiB, commitUsedBytes: 5 * GiB, commitLimitBytes: 10 * GiB }
function fakeTimers() {
  const pending = new Map()
  let seq = 0
  return {
    pending,
    timers: { setTimeout(fn, ms) { const id = ++seq; pending.set(id, { fn, ms }); return id }, clearTimeout(id) { pending.delete(id) } },
    fire(ms) { for (const [id, t] of [...pending]) if (t.ms === ms) { pending.delete(id); t.fn() } },
  }
}
test('Windows below 12 GiB with room keeps the previous document warm; the oldest still goes (dev-board#2218 adaptive)', async () => {
  const vm = vmFor(8 * GiB, fakeTimers().timers, 'win32', () => ROOMY)
  for (const id of [1, 2, 3]) add(vm, 'left', id)
  await settle()
  assert.deepEqual(vm.libreLruKeys, ['left:3', 'left:2'])
  vm.activeFileIdLeft = 2
  vm.onActiveOfficeFileChanged('left', vm.leftFiles[1])
  await settle()
  assert.deepEqual(vm.libreLruKeys, ['left:2', 'left:3'], 'flipping between two contracts keeps both engines')
})
for (const [why, sample] of [
  ['under 2 GiB available', { ...ROOMY, availableBytes: 1.9 * GiB }],
  ['commit above 75%', { ...ROOMY, commitUsedBytes: 7.6 * GiB }],
  ['no live sample (older shell)', null],
  ['an empty sample', { availableBytes: null, commitUsedBytes: null, commitLimitBytes: null }],
]) {
  test(`Windows below 12 GiB keeps one engine with ${why} (dev-board#2218 adaptive)`, async () => {
    const t = fakeTimers()
    const vm = vmFor(8 * GiB, t.timers, 'win32', () => sample)
    for (const id of [1, 2, 3]) add(vm, 'left', id)
    await settle()
    assert.deepEqual(vm.libreLruKeys, ['left:3'])
    assert.ok(![...t.pending.values()].some(p => p.ms === 30000), 'no pressure check without room')
  })
}
for (const [total, kept] of [[8 * GiB, ['left:3', 'left:2']], [11.9 * GiB, ['left:3', 'left:2', 'left:1']]]) {
  test(`a shell without systemMemory.sample (0.94.x patch shell, v0.94.1 preload) leaves the pool as 0.94.3 on Windows ${total / GiB} GiB: no one-engine budget, no pressure check (dev-board#2218)`, async () => {
    const t = fakeTimers()
    const vm = vmFor(total, t.timers, 'win32')
    for (const id of [1, 2, 3]) add(vm, 'left', id)
    await settle()
    assert.deepEqual(vm.libreLruKeys, kept)
    assert.ok(![...t.pending.values()].some(p => p.ms === 30000), 'no pressure check without a sample')
  })
}
test('Windows below 12 GiB evicts the warm previous engine once memory gets tight, then stops checking (dev-board#2218 adaptive)', async () => {
  let sample = ROOMY
  const t = fakeTimers()
  const vm = vmFor(8 * GiB, t.timers, 'win32', () => sample)
  const saves = []
  add(vm, 'left', 1, async () => { saves.push(1); return true })
  add(vm, 'left', 2)
  await settle()
  assert.deepEqual(vm.libreLruKeys, ['left:2', 'left:1'])
  assert.ok([...t.pending.values()].some(p => p.ms === 30000), 'pressure check armed while a background engine is resident')
  t.fire(30000)
  await settle()
  assert.deepEqual(vm.libreLruKeys, ['left:2', 'left:1'], 'still roomy: nothing evicted')
  sample = { ...ROOMY, commitUsedBytes: 8 * GiB }
  t.fire(30000)
  await settle()
  assert.deepEqual(vm.libreLruKeys, ['left:2'])
  assert.deepEqual(saves, [1], 'the document being evicted is saved first')
  assert.ok(![...t.pending.values()].some(p => p.ms === 30000), 'no background engine left: no more checks')
})
test('a failed save under pressure is not retried every 30 s; the bounded evict retry takes over (dev-board#2218 adaptive)', async () => {
  let sample = ROOMY
  const t = fakeTimers()
  const vm = vmFor(8 * GiB, t.timers, 'win32', () => sample)
  let saves = 0
  add(vm, 'left', 1, async () => { saves++; return false })
  add(vm, 'left', 2)
  await settle()
  sample = { ...ROOMY, availableBytes: GiB }
  t.fire(30000)
  await settle()
  assert.equal(saves, 1)
  assert.deepEqual(vm.libreLruKeys, ['left:2', 'left:1'], 'unsaved copy kept')
  assert.ok(![...t.pending.values()].some(p => p.ms === 30000), 'pressure check stopped')
  assert.ok([...t.pending.values()].some(p => p.ms === 5000), 'bounded evict retry scheduled')
})
// Review of #2245, finding 2: the check must not stop for good while memory is still tight.
test('memory recovered during the save keeps the engine, and the check re-arms (dev-board#2218 adaptive)', async () => {
  let sample = ROOMY
  const t = fakeTimers()
  const vm = vmFor(8 * GiB, t.timers, 'win32', () => sample)
  add(vm, 'left', 1, async () => { sample = ROOMY; return true })
  add(vm, 'left', 2)
  await settle()
  sample = { ...ROOMY, availableBytes: GiB }
  t.fire(30000)
  await settle()
  assert.deepEqual(vm.libreLruKeys, ['left:2', 'left:1'], 'room came back during the save: kept')
  assert.ok([...t.pending.values()].some(p => p.ms === 30000), 'pressure check re-armed')
  vm._libreRefs['left:1'].flushSave = async () => true
  sample = { ...ROOMY, availableBytes: GiB }
  t.fire(30000)
  await settle()
  assert.deepEqual(vm.libreLruKeys, ['left:2'], 'evicted once memory is tight again')
})
test('after the bounded evict retries run out, the 30 s check takes over, one save attempt per tick (dev-board#2218 adaptive)', async () => {
  let sample = ROOMY
  const t = fakeTimers()
  const vm = vmFor(8 * GiB, t.timers, 'win32', () => sample)
  let saves = 0
  let ok = false
  add(vm, 'left', 1, async () => { saves++; return ok })
  add(vm, 'left', 2)
  await settle()
  sample = { ...ROOMY, availableBytes: GiB }
  t.fire(30000)
  await settle()
  for (const ms of [5000, 10000, 15000]) {
    assert.ok(![...t.pending.values()].some(p => p.ms === 30000), 'retry owns the key: no 30 s check at ' + ms)
    t.fire(ms)
    await settle()
  }
  assert.equal(saves, 4, 'first attempt + 3 bounded retries')
  assert.deepEqual(vm.libreLruKeys, ['left:2', 'left:1'], 'unsaved copy kept')
  assert.equal([...t.pending.values()].filter(p => p.ms === 30000).length, 1, 'retries exhausted: the 30 s check re-armed')
  t.fire(30000)
  await settle()
  assert.equal(saves, 5, 'one save attempt per tick')
  ok = true
  t.fire(30000)
  await settle()
  assert.deepEqual(vm.libreLruKeys, ['left:2'], 'evicted once the save works')
  assert.ok(![...t.pending.values()].some(p => p.ms === 30000), 'no background engine left: no more checks')
})
test('re-activating the background document while its pressure-eviction save is in flight keeps it (dev-board#2218 adaptive)', async () => {
  let sample = ROOMY
  const t = fakeTimers()
  const vm = vmFor(8 * GiB, t.timers, 'win32', () => sample)
  let release
  const first = add(vm, 'left', 1, () => new Promise(r => { release = r }))
  add(vm, 'left', 2)
  await settle()
  sample = { ...ROOMY, availableBytes: GiB }
  t.fire(30000)
  await settle()
  assert.equal(typeof release, 'function', 'eviction save in flight')
  vm.activeFileIdLeft = 1
  vm.onActiveOfficeFileChanged('left', first)
  release(true)
  await settle()
  await settle()
  assert.ok(vm.libreLruKeys.includes('left:1'), 're-activated document keeps its engine')
  assert.equal(vm.libreLruKeys[0], 'left:1')
})
// Review of #2245, finding 4: closing the split unloads the right pane; its LRU key must not keep a check alive.
test('a right-pane key with split view off does not arm the pressure check (dev-board#2218 adaptive)', async () => {
  const t = fakeTimers()
  const vm = vmFor(8 * GiB, t.timers, 'win32', () => ROOMY)
  add(vm, 'right', 7)
  add(vm, 'left', 1)
  await settle()
  vm.splitMode = false
  vm.scheduleLibrePressureCheck()
  assert.ok(![...t.pending.values()].some(p => p.ms === 30000))
})
test('pressure checks never run outside Windows below 12 GiB (dev-board#2218 adaptive)', async () => {
  for (const [platform, total] of [['darwin', 8 * GiB], ['win32', 16 * GiB]]) {
    const t = fakeTimers()
    const vm = vmFor(total, t.timers, platform, () => ROOMY)
    for (const id of [1, 2]) add(vm, 'left', id)
    await settle()
    assert.ok(![...t.pending.values()].some(p => p.ms === 30000), platform + ' ' + total)
  }
})
for (const platform of ['darwin', 'linux']) {
  test(`${platform} at 8 GiB keeps the active and one background engine; 11.9 GiB keeps all (dev-board#2218 Windows only)`, async () => {
    const small = vmFor(8 * GiB, undefined, platform)
    const large = vmFor(11.9 * GiB, undefined, platform)
    for (const vm of [small, large]) for (const id of [1, 2, 3]) add(vm, 'left', id)
    await settle()
    assert.deepEqual(small.libreLruKeys, ['left:3', 'left:2'])
    assert.deepEqual(large.libreLruKeys, ['left:3', 'left:2', 'left:1'])
  })
}
test('Windows below 12 GiB switching back saves the document being left before its engine goes (dev-board#2218)', async () => {
  const vm = winVm(8 * GiB)
  const order = []
  const a = add(vm, 'left', 1, async () => { order.push('save 1'); return true })
  add(vm, 'left', 2, async () => { order.push('save 2'); return true })
  await settle()
  assert.deepEqual(order, ['save 1'])
  assert.deepEqual(vm.libreLruKeys, ['left:2'])
  vm.activeFileIdLeft = a.id
  vm._libreRefs['left:1'] = { file: a, ready: true, flushSave: async () => true }
  vm.onActiveOfficeFileChanged('left', a)
  await settle()
  assert.deepEqual(order, ['save 1', 'save 2'])
  assert.deepEqual(vm.libreLruKeys, ['left:1'])
})
test('Windows below 12 GiB split view keeps both active documents and drops the background one (dev-board#2218)', async () => {
  const vm = winVm(8 * GiB)
  add(vm, 'right', 1)
  add(vm, 'left', 2)
  add(vm, 'left', 3)
  await settle()
  assert.deepEqual(vm.libreLruKeys, ['left:3', 'right:1'])
  clearTimeout(vm._librePressureTimer)
})
test('Windows below 12 GiB: a failed save keeps the only unsaved copy (dev-board#2218)', async () => {
  const vm = winVm(8 * GiB)
  add(vm, 'left', 1, async () => false)
  add(vm, 'left', 2)
  await settle()
  assert.ok(vm.libreLruKeys.includes('left:1'))
})
test('two active split documents reserve both slots even when an inactive document is more recent', async () => {
  const vm = vmFor(8 * GiB)
  add(vm, 'right', 1)
  add(vm, 'left', 2)
  add(vm, 'left', 3)
  await settle()
  assert.deepEqual(vm.libreLruKeys, ['left:3', 'right:1'])
})
test('failed save retains the only unsaved copy even above the instance budget', async () => {
  const vm = vmFor(8 * GiB)
  let saves = 0
  add(vm, 'left', 1, async () => { saves++; return false })
  add(vm, 'left', 2)
  add(vm, 'left', 3)
  await settle()
  assert.ok(saves > 0)
  assert.ok(vm.libreLruKeys.includes('left:1'))
})
test('activation during pending save cancels eviction', async () => {
  const vm = vmFor(8 * GiB)
  let finishSave
  const first = add(vm, 'left', 1, () => new Promise(resolve => { finishSave = resolve }))
  add(vm, 'left', 2)
  add(vm, 'left', 3)
  assert.equal(typeof finishSave, 'function')
  vm.activeFileIdLeft = 1
  vm.onActiveOfficeFileChanged('left', first)
  finishSave(true)
  await settle()
  assert.ok(vm.libreLruKeys.includes('left:1'))
})
test('low memory policy leaves hidden merge engines untouched and permits their release', async () => {
  const vm = vmFor(8 * GiB)
  const pending = vm.acquireLibreHiddenInstance({ timeoutMs: 500 })
  const sp = vm.libreSpares[0]
  assert.equal(sp.hidden, true)
  vm.onLibreSpareReady(sp, { executeCommand: async () => ({ success: true }) })
  const handle = await pending
  assert.ok(handle)
  vm.initLibreSpare()
  assert.equal(vm.libreSpares.length, 2)
  add(vm, 'left', 1)
  assert.equal(sp.file, null, 'hidden merge instance must never be adopted')
  vm.releaseLibreHiddenInstance(handle)
  assert.equal(vm.libreSpares.length, 1)
})

test('closing another document while a save is pending keeps the newly affordable cached instance', async () => {
  const vm = vmFor(8 * GiB)
  let finishSave
  add(vm, 'left', 1, () => new Promise(resolve => { finishSave = resolve }))
  add(vm, 'left', 2)
  add(vm, 'left', 3)
  assert.equal(typeof finishSave, 'function')
  vm.leftFiles = vm.leftFiles.filter(file => file.id !== 2)
  vm.libreLruKeys = vm.libreLruKeys.filter(key => key !== 'left:2')
  finishSave(true)
  await settle()
  assert.deepEqual(vm.libreLruKeys, ['left:3', 'left:1'])
})

test('closing split view does not spend a resident-engine slot on the unmounted right pane', async () => {
  const vm = vmFor(8 * GiB)
  add(vm, 'right', 1)
  const a = add(vm, 'left', 2)
  vm.splitMode = false
  delete vm._libreRefs['right:1']
  const b = add(vm, 'left', 3)
  await settle()
  assert.ok(vm.libreLruKeys.includes('left:2'))
  for (const file of [a, b]) {
    vm.activeFileIdLeft = file.id
    vm.onActiveOfficeFileChanged('left', file)
    await settle()
    assert.ok(vm.libreLruKeys.includes('left:2'))
    assert.ok(vm.libreLruKeys.includes('left:3'))
  }
})

test('reopening split view reapplies the budget without changing the remembered right document', async () => {
  const page = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
  const watch = page.match(/    splitMode\(\) \{([\s\S]*?)\n    activeToolKey/)[1].replace(/\},\s*$/, '')
  const onSplitMode = new Function(watch)
  const vm = vmFor(8 * GiB)
  vm.pushMenuState = () => {}
  vm.$nextTick = fn => fn()
  vm.rebindTabsWheel = () => {}
  add(vm, 'right', 1)
  add(vm, 'left', 2)
  vm.splitMode = false
  onSplitMode.call(vm)
  delete vm._libreRefs['right:1']
  add(vm, 'left', 3)
  await settle()
  assert.ok(vm.libreLruKeys.includes('left:2'))
  vm.splitMode = true
  onSplitMode.call(vm)
  await settle()
  assert.ok(vm.libreLruKeys.includes('left:3'))
  assert.ok(vm.libreLruKeys.includes('right:1'))
  assert.ok(!vm.libreLruKeys.includes('left:2'))
})

test('a document opened before the warmup timer prevents a second blank engine', () => {
  const vm = vmFor(8 * GiB)
  vm.scheduleLibreSpare()
  assert.ok(vm._libreSpareTimer)
  clearTimeout(vm._libreSpareTimer)
  add(vm, 'left', 1)
  vm.initLibreSpare()
  assert.equal(vm.libreSpares.length, 0)
})
test('closing all documents schedules first-open prewarming again; reopening before it fires cancels the extra instance', () => {
  const vm = vmFor(8 * GiB)
  const first = add(vm, 'left', 1)
  vm.libreSpares.push({ key: 1, file: first })
  vm.leftFiles = []
  vm.activeFileIdLeft = null
  vm.pruneClosedLibreSpares()
  assert.ok(vm._libreSpareTimer)
  clearTimeout(vm._libreSpareTimer)
  assert.equal(vm.libreSpares.length, 0)
  add(vm, 'left', 2)
  vm.initLibreSpare()
  assert.equal(vm.libreSpares.length, 0)
  vm.leftFiles = []
  vm.activeFileIdLeft = null
  vm.pruneClosedLibreSpares()
  clearTimeout(vm._libreSpareTimer)
  vm.initLibreSpare()
  assert.equal(vm.libreSpares.length, 1)
  assert.equal(vm.libreSpares[0].file, null)
})

test('opening the first document directly in the right pane retires the unusable left warm spare', () => {
  const vm = vmFor(8 * GiB)
  vm.initLibreSpare()
  vm.libreSpares.push({ key: 99, file: null, hidden: true })
  add(vm, 'right', 1)
  assert.equal(vm.libreSpares.length, 1)
  assert.equal(vm.libreSpares[0].hidden, true)
})

test('closing the sole Office pane restores prewarming beside a non-Office left tab', () => {
  const page = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
  const watch = page.match(/    splitMode\(\) \{([\s\S]*?)\n    activeToolKey/)[1].replace(/\},\s*$/, '')
  const vm = vmFor(8 * GiB)
  vm.pushMenuState = () => {}
  vm.$nextTick = fn => fn()
  vm.rebindTabsWheel = () => {}
  vm.useLibreEditor = file => file.fileSize != null
  vm.leftFiles = [{ id: 'home' }]
  vm.activeFileIdLeft = 'home'
  vm.initLibreSpare()
  add(vm, 'right', 1)
  assert.equal(vm.libreSpares.length, 0)
  vm.splitMode = false
  delete vm._libreRefs['right:1']
  new Function(watch).call(vm)
  assert.ok(vm._libreSpareTimer, 'closing the only Office pane must schedule first-open prewarming')
  clearTimeout(vm._libreSpareTimer)
  vm.initLibreSpare()
  assert.equal(vm.libreSpares.length, 1)
  assert.equal(vm.libreSpares[0].file, null)
})

test('acquiring a hidden merge instance under 8 GiB evicts inactive background instances first (#1269 E-3)', async () => {
  const vm = vmFor(8 * GiB)
  add(vm, 'left', 1)
  add(vm, 'left', 2)
  await settle()
  assert.deepEqual(vm.libreLruKeys, ['left:2', 'left:1'])
  const pending = vm.acquireLibreHiddenInstance({ timeoutMs: 500 })
  await settle()
  assert.deepEqual(vm.libreLruKeys, ['left:2'], 'inactive background instance should be evicted to free WASM memory before merge')
  const sp = vm.libreSpares.find(s => s.hidden)
  vm.onLibreSpareReady(sp, { executeCommand: async () => ({ success: true }) })
  const handle = await pending
  vm.releaseLibreHiddenInstance(handle)
})

test('failed eviction schedules a bounded retry that evicts once save succeeds (#1269 E-2)', async () => {
  const vm = vmFor(8 * GiB)
  let allowSave = false
  add(vm, 'left', 1, async () => allowSave)
  add(vm, 'left', 2)
  add(vm, 'left', 3)
  await settle()
  assert.ok(vm.libreLruKeys.includes('left:1'), 'retained while save fails')
  assert.equal(vm._libreEvictRetryCounts['left:1'], 1, 'retry scheduled')
  clearTimeout(vm._libreEvictRetryTimers['left:1'])
  allowSave = true
  await vm.evictLibreInstance('left:1')
  assert.ok(!vm.libreLruKeys.includes('left:1'), 'evicted once subsequent save succeeds')
  assert.equal(vm._libreEvictRetryCounts['left:1'], undefined, 'retry state cleared')
})


for (const total of [12 * GiB, 16 * GiB, 31.9 * GiB]) {
  test(`below 32 GiB (${total / GiB} GiB) one open document keeps no blank spare; a second document brings it back (dev-board#1939)`, () => {
    const { vm, pending, advance } = warmupVm(total)
    vm.initLibreSpare()
    const spare = vm.libreSpares[0]
    add(vm, 'left', 1)
    assert.equal(spare.file.id, 1, 'the first document adopts the warm spare')
    vm.onLibreSpareReady(spare, { executeCommand() {} })
    assert.equal(pending.size, 0, 'no replacement spare while only one document is open')
    vm.initLibreSpare()
    assert.equal(vm.libreSpares.length, 1)
    add(vm, 'left', 2)
    vm.onLibreReady({ executeCommand() {} }, 'left', 2)
    advance(2000)
    assert.equal(vm.libreSpares.filter(sp => !sp.file).length, 1, 'two documents: the spare is replenished')
    vm.leftFiles = vm.leftFiles.filter(f => f.id !== 2)
    vm.libreLruKeys = vm.libreLruKeys.filter(k => k !== 'left:2')
    vm.isLibreKeyOpen = k => vm.libreLruKeys.includes(k)
    vm.pruneClosedLibreSpares()
    assert.deepEqual(vm.libreSpares.map(sp => sp.file && sp.file.id), [1], 'back to one document: the blank spare is dropped')
  })
}

for (const total of [32 * GiB, 64 * GiB]) {
  test(`32 GiB or more (${total / GiB} GiB): the spare is replenished in the background once the first document is ready and idle`, () => {
  const { vm, pending, advance } = warmupVm(total)
  vm.initLibreSpare()
  const spare = vm.libreSpares[0]
  add(vm, 'left', 1)
  vm.onLibreSpareReady(spare, { executeCommand() {} })
  assert.equal(pending.size, 1, 'a delayed replacement is scheduled, not started at once')
  assert.equal(vm.libreSpares.length, 1)
  advance(2000)
  assert.equal(vm.libreSpares.filter(sp => !sp.file).length, 1, 'one blank spare beside the single document')
})
}

test('below 32 GiB a first document opened in the right pane drops the blank left spare', () => {
  const vm = vmFor(12 * GiB)
  vm.initLibreSpare()
  assert.equal(vm.libreSpares.length, 1)
  add(vm, 'right', 1)
  assert.equal(vm.libreSpares.length, 0)
})
