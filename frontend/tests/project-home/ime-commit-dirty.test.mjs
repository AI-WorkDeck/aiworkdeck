// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 0.98.1 (PPT, IME): text committed through an input method (Chinese, Japanese にほんご→日本語, Korean 한국어 all end in
// compositionend → doCommit → insert_at_cursor) goes to the engine as native keys, which report no 'modified'; the
// host's 'modified' relay is also throttled (500 ms, leading edge, no trailing send). The host then thought the deck
// was clean and closing the tab or quitting saved nothing. Fixed two ways, both checked here with the real component
// methods, the real relay executor and the real host-event subscription (only the guest page is faked):
//  1. the guest page sends an unthrottled 'input-committed' after every successful commit, and the host marks the
//     document unsaved at once;
//  2. the engine's settle answer carries changed:true when input arrived since the last export, and flushSave saves
//     on that even when the host had seen no change.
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
    ready: true, file: { id: 7, name: 'Deck.pptx' }, statusKey: 'ready', dirty: false, saving: false, _dirtySince: 0,
    appendLog() {}, scheduleAnchorCheck() {}, $t: k => k, $emit() {},
  }
  for (const [k, fn] of Object.entries(options.methods)) vm[k] = fn.bind(vm)
  Object.defineProperty(vm, 'saveStateText', { get: () => options.computed.saveStateText.call(vm) })
  Object.defineProperty(vm, 'loadingOverlayVisible', { get: () => false })
  Object.assign(vm, { appendLog() {}, scheduleAnchorCheck() {}, uploadBytes: async () => {}, noteViewPosition() {}, scheduleAutoSave() {} }, extra)
  vm._hostTransportForTest = { emitToHost: emit }
  vm.executor = createRelayExecutor(transport)
  vm.subscribeHostEvents(transport)
  return vm
}
const result = (msg, r) => ({ type: 'result', reqId: msg.reqId, result: r })
const isSettle = msg => msg.action === 'get_doc_kind' && msg.params && msg.params.settle


const SAVE_KINDS = c => c !== 'get_engine_heap'

test('an input-method commit marks the deck unsaved at once, without waiting for a throttled modified', async () => {
  const vm = makeVm((msg, emit) => emit(result(msg, { success: true, kind: 'impress', settled: true })))
  assert.equal(vm.dirty, false)
  // the guest page after compositionend committed 「日本語」 (typed as にほんご) through insert_at_cursor
  vm._hostTransportForTest.emitToHost({ type: 'input-committed' })
  await new Promise(r => setTimeout(r, 5))
  assert.equal(vm.dirty, true)
})

test('closing the tab: the engine says input arrived (changed) though the host saw nothing → the deck is saved', async () => {
  const calls = []
  const vm = makeVm((msg, emit) => {
    calls.push(msg.action + (isSettle(msg) ? ':settle' : ''))
    if (isSettle(msg)) emit(result(msg, { success: true, kind: 'impress', settled: true, changed: true }))
    else emit(result(msg, { success: true, bytes: [1, 2, 3] }))
  })
  assert.equal(vm.dirty, false)
  assert.equal(await vm.flushSave({ final: true }), true)
  assert.deepEqual(calls.filter(SAVE_KINDS), ['get_doc_kind:settle', 'export_document'])
  assert.equal(vm.dirty, false)
})

test('an ordinary flush (version commit, AI save, archive export) also saves on changed', async () => {
  const calls = []
  const vm = makeVm((msg, emit) => {
    calls.push(msg.action + (isSettle(msg) ? ':settle' : ''))
    if (isSettle(msg)) emit(result(msg, { success: true, kind: 'impress', settled: true, changed: true }))
    else emit(result(msg, { success: true, bytes: [1, 2, 3] }))
  })
  assert.equal(await vm.flushSave(), true)
  assert.deepEqual(calls.filter(SAVE_KINDS), ['get_doc_kind:settle', 'export_document'])
})

test('changed:false (or missing) still means nothing to save: no export', async () => {
  const calls = []
  const vm = makeVm((msg, emit) => { calls.push(msg.action); emit(result(msg, { success: true, kind: 'impress', settled: true, changed: false })) })
  assert.equal(await vm.flushSave({ final: true }), true)
  assert.deepEqual(calls, ['get_doc_kind'])
})

test('changed but the export fails: the close is stopped (false) and the deck stays unsaved', async () => {
  const vm = makeVm((msg, emit) => {
    if (isSettle(msg)) emit(result(msg, { success: true, kind: 'impress', settled: true, changed: true }))
    else if (msg.action === 'export_document') emit(result(msg, { success: false, error: 'export failed' }))
    else emit(result(msg, { success: true }))
  })
  assert.equal(await vm.flushSave({ final: true }), false)
  assert.equal(vm.dirty, true)
})

test('a Korean commit (한국어) followed straight by closing: saved even if the engine says nothing about it', async () => {
  const calls = []
  const vm = makeVm((msg, emit) => {
    calls.push(msg.action + (isSettle(msg) ? ':settle' : ''))
    if (isSettle(msg)) emit(result(msg, { success: true, kind: 'impress', settled: true }))
    else emit(result(msg, { success: true, bytes: [1, 2, 3] }))
  })
  vm._hostTransportForTest.emitToHost({ type: 'input-committed' })
  await new Promise(r => setTimeout(r, 5))
  assert.equal(await vm.flushSave({ final: true }), true)
  assert.deepEqual(calls.filter(SAVE_KINDS), ['get_doc_kind:settle', 'export_document'])
})

// 1d coverage (behaviour already present on 16cd40b46, not a new fix): an export that returns no bytes is a failed
// save, so the close is stopped and the deck stays unsaved instead of closing as if it had been written.
test('changed but the export returns 0 bytes: the close is stopped (false) and the deck stays unsaved', async () => {
  const vm = makeVm((msg, emit) => {
    if (isSettle(msg)) emit(result(msg, { success: true, kind: 'impress', settled: true, changed: true }))
    else if (msg.action === 'export_document') emit(result(msg, { success: true, bytes: [] }))
    else emit(result(msg, { success: true }))
  })
  assert.equal(await vm.flushSave({ final: true }), false)
  assert.equal(vm.dirty, true)
})

test('Calc cell edit: an IME commit marks the sheet dirty without clearing calcCellEditing', async () => {
  const vm = makeVm(
    (msg, emit) => emit(result(msg, { success: true, kind: 'calc', settled: true })),
    { file: { id: 7, name: 'Book.xlsx' }, docKind: 'calc', calcCellEditing: true },
  )
  assert.equal(vm.dirty, false)
  assert.equal(vm.calcCellEditing, true)
  vm._hostTransportForTest.emitToHost({ type: 'input-committed' })
  await new Promise(r => setTimeout(r, 5))
  assert.equal(vm.dirty, true, 'IME commit marks the sheet unsaved at once')
  assert.equal(vm.calcCellEditing, true, 'IME text commit does not commit the Calc cell')
  vm._hostTransportForTest.emitToHost({ type: 'modified' })
  await new Promise(r => setTimeout(r, 5))
  assert.equal(vm.calcCellEditing, false, 'engine modified (cell committed) still clears calcCellEditing')
})
