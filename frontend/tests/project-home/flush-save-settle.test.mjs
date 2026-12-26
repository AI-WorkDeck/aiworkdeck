// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// #2657 (0.98.0 Windows walk, Excel: type in a cell, click another cell, Ctrl+S → saved once, once only on the next
// save): the engine reports a change one hop after it happens, so Cmd+S, closing the tab or quitting right after the
// click found the editor clean and saved nothing. flushSave first asks the engine to settle (get_doc_kind settle) and
// only takes "clean" from a successful answer. Real component methods, the real relay executor (zetaOfficeRelay) and
// the component's real host-event subscription; only the guest page is faked: it answers like editor-main.js does,
// 'modified' first and the command result after it, on the same channel.
import * as barriers from '../../src/utils/checkpointSaveBarrier.js'
import { observeLocalContentBackend } from '../../src/utils/localContentProtocol.js'
import { createRelayExecutor } from '../../src/composables/zetaOfficeRelay.js'
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const source = readFileSync(process.env.LIBRE_EDITOR_SOURCE || new URL('../../src/components/LibreOfficeEditor.vue', import.meta.url), 'utf8')
const body = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>'))
  .replace(/^import OfficeNavigation .*$/m, 'const OfficeNavigation = {}')
  .replace(/^import .*$/gm, '').replace(/export default \{/, 'return {')

// guest(msg, emit): the fake editor page; emit(m) delivers a lo-relay message to the host asynchronously, in order.
function makeVm(guest, extra = {}) {
  const options = new Function(...Object.keys(barriers), 'ReviewPanel', 'EditorToolbar', 'EvidenceStaleBar', 'getFileWriteUrl',
    'stampApplication', 'documentStampApplication', 'observeLocalContentBackend', 'uni', 'setTimeout', body)(...Object.values(barriers),
    null, null, null, id => '/upload/' + id, async (bytes) => bytes, async () => null, observeLocalContentBackend, { $emit() {} }, setTimeout)
  const subscribers = new Set()
  const queue = []
  let draining = false
  const emit = (m) => { queue.push({ __lo: 'lo-relay', ...m }); if (!draining) { draining = true; setTimeout(flush, 0) } }
  const flush = () => { while (queue.length) { const m = queue.shift(); for (const s of [...subscribers]) s(m) } draining = false }
  const transport = { send: (msg) => { if (msg.type === 'exec') guest(msg, emit) }, subscribe: (fn) => { subscribers.add(fn); return () => subscribers.delete(fn) } }
  const vm = {
    ready: true, file: { id: 7, name: 'Book.xlsx' }, statusKey: 'ready', dirty: false, saving: false, _dirtySince: 0,
    appendLog() {}, scheduleAnchorCheck() {}, $t: k => k, $emit() {},
  }
  for (const [k, fn] of Object.entries(options.methods)) vm[k] = fn.bind(vm)
  Object.assign(vm, { appendLog() {}, scheduleAnchorCheck() {}, uploadBytes: async () => {}, noteViewPosition() {}, scheduleAutoSave() {} }, extra)
  vm.executor = createRelayExecutor(transport)
  vm.subscribeHostEvents(transport)
  return vm
}
const result = (msg, r) => ({ type: 'result', reqId: msg.reqId, result: r })
const isSettle = msg => msg.action === 'get_doc_kind' && msg.params && msg.params.settle

test('a change the engine reports while settling (sent before the answer) is saved by that flush', async () => {
  const calls = []
  const vm = makeVm((msg, emit) => {
    calls.push(msg.action + (isSettle(msg) ? ':settle' : ''))
    if (isSettle(msg)) { emit({ type: 'modified' }); emit(result(msg, { success: true, kind: 'calc', settled: true })) }
    else emit(result(msg, { success: true, bytes: [1, 2, 3] }))
  })
  assert.equal(await vm.flushSave(), true)
  assert.deepEqual(calls.filter(c => c !== 'get_engine_heap'), ['get_doc_kind:settle', 'export_document'])
  assert.equal(vm.dirty, false)
})

test('nothing changed: one question to the engine, no export', async () => {
  const calls = []
  const vm = makeVm((msg, emit) => { calls.push(msg.action); emit(result(msg, { success: true, kind: 'calc', settled: true })) })
  assert.equal(await vm.flushSave(), true)
  assert.deepEqual(calls, ['get_doc_kind'])
})

test('closing or quitting asks the engine to end a PPT text edit; an ordinary save does not', async () => {
  const params = []
  const vm = makeVm((msg, emit) => { params.push(msg.params); emit(result(msg, { success: true, kind: 'impress', settled: true })) })
  await vm.flushSave()
  await vm.flushSave({ final: true })
  assert.deepEqual(params.map(p => p.endTextEdit), [false, true])
})

test('an engine without the settle answer (older worker) is not taken as settled', async () => {
  const vm = makeVm((msg, emit) => emit(result(msg, { success: true, kind: 'calc' })))
  assert.equal(await vm.flushSave(), false, 'no settled:true in the answer: clean is not proven')
})

test('a failed answer or an error: the flush does not report success, nothing is exported', async () => {
  for (const answer of [{ success: false, message: 'boom' }, { success: false, code: 'EDITOR_RESULT_TIMEOUT', outcomeUnknown: true }]) {
    let exports = 0
    const vm = makeVm((msg, emit) => { if (msg.action === 'export_document') exports++; emit(result(msg, answer)) })
    assert.equal(await vm.flushSave(), false, JSON.stringify(answer))
    assert.equal(exports, 0)
  }
  const vm = makeVm(() => { throw new Error('send failed') })
  assert.equal(await vm.flushSave(), false, 'a send that throws')
})

test('no answer within the wait: not clean; the change that arrives late makes the next flush save it', async () => {
  let pendingSettle = null, exports = 0
  const vm = makeVm((msg, emit) => {
    if (isSettle(msg) && !pendingSettle) { pendingSettle = () => { emit({ type: 'modified' }); emit(result(msg, { success: true, settled: true })) }; return }
    if (msg.action === 'export_document') exports++
    emit(result(msg, isSettle(msg) ? { success: true, settled: true } : { success: true, bytes: [1] }))
  })
  const t0 = Date.now()
  assert.equal(await vm.flushSave(), false)
  assert.ok(Date.now() - t0 >= 4900, 'waited for the engine')
  pendingSettle()
  await new Promise(r => setTimeout(r, 20))
  assert.equal(vm.dirty, true, 'the late change reached the host')
  assert.equal(await vm.flushSave(), true)
  assert.equal(exports, 1)
})

test('an IME composition still open: waits for it, and is not clean while it stays open', async () => {
  const calls = []
  const vm = makeVm((msg, emit) => { calls.push(msg.action); emit(result(msg, { success: true, settled: true })) }, { _imeComposing: true })
  assert.equal(await vm.flushSave(), false)
  assert.deepEqual(calls, [], 'the engine is not asked while the composition is open')
  setTimeout(() => { vm._imeComposing = false }, 200)
  assert.equal(await vm.flushSave(), true)
  assert.deepEqual(calls, ['get_doc_kind'])
})

test('already dirty, not ready, failed to load, or the native engine: no settle question', async () => {
  for (const extra of [{ dirty: true }, { ready: false }, { docLoadFailed: true }, { _nativeSurface: {} }]) {
    const calls = []
    const vm = makeVm((msg, emit) => { calls.push(msg.action); emit(result(msg, { success: true, bytes: [1] })) }, extra)
    await vm.flushSave()
    assert.equal(calls.includes('get_doc_kind'), false, JSON.stringify(Object.keys(extra)))
  }
})
