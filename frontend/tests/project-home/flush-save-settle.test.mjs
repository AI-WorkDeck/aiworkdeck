// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// #2657 (0.98.0 Windows walk, Excel: type in a cell, click another cell, Ctrl+S → saved once, once only on the next
// save): the engine reports a change one hop after it happens, so Cmd+S, closing the tab or quitting right after the
// click found the editor clean and saved nothing. flushSave first asks the engine to settle (get_doc_kind settle) and
// only takes "clean" from a successful answer. Real component methods, the real relay executor (zetaOfficeRelay) and
// the component's real host-event subscription; only the guest page is faked: it answers like editor-main.js does,
// 'modified' first and the command result after it, on the same channel.
import * as checkpointBarriers from '../../src/utils/checkpointSaveBarrier.js'
import { saveWithin } from '../../src/utils/engineWatch.js'
const barriers = { ...checkpointBarriers, saveWithin }
import { observeLocalContentBackend } from '../../src/utils/localContentProtocol.js'
import { createRelayExecutor } from '../../src/composables/zetaOfficeRelay.js'
import { after, test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { confirmOfficeDraft } from '../../src/utils/officeLossDecision.js'
import { exportHasLatestInput } from '../../src/utils/savedInputCheck.js'
import { createTypingLedger, keyMayChangeText, charactersOf } from '../../src/utils/unsavedTyping.js'
import { createInputRecorder } from '../../src/utils/officeInputRecovery.js'
import { storedZip } from '../_lib/stored-zip.mjs'

const source = readFileSync(process.env.LIBRE_EDITOR_SOURCE || new URL('../../src/components/LibreOfficeEditor.vue', import.meta.url), 'utf8')
const body = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>'))
  .replace(/^import OfficeNavigation .*$/m, 'const OfficeNavigation = {}')
  .replace(/^import .*$/gm, '').replace(/export default \{/, 'return {')

// No editor here is ever closed: stop asking the engine about typed keys, or the process never ends.
const vms = []
after(() => { for (const vm of vms) { clearTimeout(vm._typingProbeTimer); vm._typing = null } })

// guest(msg, emit): the fake editor page; emit(m) delivers a lo-relay message to the host asynchronously, in order.
function makeVm(guest, extra = {}) {
  const options = new Function(...Object.keys(barriers), 'ReviewPanel', 'EditorToolbar', 'EvidenceStaleBar', 'getFileWriteUrl',
    'stampApplication', 'documentStampApplication', 'observeLocalContentBackend', 'uni', 'setTimeout', 'exportHasLatestInput', 'confirmOfficeDraft', 'createTypingLedger', body)(...Object.values(barriers),
    null, null, null, id => '/upload/' + id, async (bytes) => bytes, async () => null, observeLocalContentBackend, { $emit() {} }, setTimeout, exportHasLatestInput, confirmOfficeDraft, createTypingLedger)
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
  Object.defineProperty(vm, 'saveStateText', { get: () => options.computed.saveStateText.call(vm) })
  Object.defineProperty(vm, 'saveBarQuiet', { get: () => options.computed.saveBarQuiet.call(vm) })
  Object.defineProperty(vm, 'loadingOverlayVisible', { get: () => false })
  Object.assign(vm, { appendLog() {}, scheduleAnchorCheck() {}, uploadBytes: async () => {}, noteViewPosition() {}, scheduleAutoSave() {} }, extra)
  vm.executor = createRelayExecutor(transport)
  vm.subscribeHostEvents(transport)
  vms.push(vm)
  vm.__emit = emit // a guest message not tied to a command (an IME event)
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

test('already dirty (ordinary save), not ready, failed to load, or the native engine: no settle question', async () => {
  for (const extra of [{ dirty: true }, { ready: false }, { docLoadFailed: true }, { _nativeSurface: {} }]) {
    const calls = []
    const vm = makeVm((msg, emit) => { calls.push(msg.action); emit(result(msg, { success: true, bytes: [1] })) }, extra)
    await vm.flushSave()
    assert.equal(calls.includes('get_doc_kind'), false, JSON.stringify(Object.keys(extra)))
  }
})

// ---- round 3 (#2657 R1-R3, owner floor) ----

test('R1: closing or quitting while already dirty still ends the PPT text edit before the save', async () => {
  const calls = []
  const vm = makeVm((msg, emit) => {
    calls.push(msg.action + (isSettle(msg) ? ':settle:' + msg.params.endTextEdit : ''))
    emit(result(msg, isSettle(msg) ? { success: true, kind: 'impress', settled: true } : { success: true, bytes: [1, 2, 3] }))
  }, { dirty: true })
  assert.equal(await vm.flushSave({ final: true }), true)
  assert.deepEqual(calls.filter(c => c !== 'get_engine_heap'), ['get_doc_kind:settle:true', 'export_document'])
})

test('R1: a composition that does not commit is not saved-and-done, even on a dirty editor', async () => {
  for (const final of [true, false]) {
    let exports = 0
    const vm = makeVm((msg, emit) => {
      if (msg.action === 'export_document') exports++
      emit(result(msg, isSettle(msg) ? { success: true, settled: true } : { success: true, bytes: [1] }))
    }, { dirty: true, _imeComposing: true })
    assert.equal(await vm.flushSave({ final }), false, 'final=' + final)
    assert.equal(exports, 1, 'what the engine has is still saved')
    assert.equal(vm.saveStateText, 'editor.status.latestUnsaved')
  }
})

test('R1: a dirty save waits for a composition to commit before exporting', async () => {
  const order = []
  const vm = makeVm((msg, emit) => {
    if (msg.action === 'export_document') order.push('export composing=' + vm._imeComposing)
    emit(result(msg, { success: true, bytes: [1] }))
  }, { dirty: true, _imeComposing: true })
  setTimeout(() => { order.push('committed'); vm._imeComposing = false }, 200)
  assert.equal(await vm.flushSave(), true)
  assert.deepEqual(order, ['committed', 'export composing=false'])
})

test('R1: a final flush joining an ordinary one in flight gets its own final settle', async () => {
  const ends = []
  const vm = makeVm((msg, emit) => {
    if (isSettle(msg)) ends.push(msg.params.endTextEdit)
    setTimeout(() => emit(result(msg, { success: true, kind: 'impress', settled: true })), 30)
  })
  const [a, b] = await Promise.all([vm.flushSave(), vm.flushSave({ final: true })])
  assert.deepEqual([a, b], [true, true])
  assert.deepEqual(ends, [false, true])
  // two ordinary callers still share one flush
  ends.length = 0
  await Promise.all([vm.flushSave(), vm.flushSave()])
  assert.deepEqual(ends, [false])
})

test('R2: the engine says the text edit did not end: the close keeps the document and says it is not saved', async () => {
  let exports = 0
  const vm = makeVm((msg, emit) => {
    if (msg.action === 'export_document') exports++
    emit(result(msg, isSettle(msg) ? { success: true, kind: 'impress', settled: false, code: 'TEXT_EDIT_NOT_ENDED' } : { success: true, bytes: [1] }))
  }, { savedThisSession: true })
  // the real closeFile owner (fileOpenTabs.js) with this real editor instance
  const src = readFileSync(new URL('../../src/pages/project-overview/fileOpenTabs.js', import.meta.url), 'utf8')
    .replace(/^\s*import[\s\S]*?from\s*'[^']*'\s*$/gm, '').replace('export const fileOpenTabsMethods = {', 'return {')
  const modals = []
  const methods = new Function(...Object.keys(barriers), 'uni', 'activityTracker', src)(...Object.values(barriers),
    { showModal: o => { modals.push(o); o.success({ confirm: false }) }, showToast() {} }, { stopActivity() {} })
  const host = { leftFiles: [{ id: 7 }], rightFiles: [], activeFileIdLeft: 7, pdfKeepAliveKeys: [], _libreRefs: { 'left:7': vm },
    useLibreEditor: () => true, isBrowserTab: () => false, $t: k => k, lastActiveIdsByMode: { left: {} }, saveActiveIdsByMode() {} }
  host.evictPdfKeepAlive = methods.evictPdfKeepAlive.bind(host)
  await methods.closeFile.call(host, 7, 'left')
  assert.equal(host.leftFiles.length, 1, 'the tab stays')
  assert.equal(modals.length, 1, 'the user is asked (keep editing / discard)')
  assert.equal(exports, 0)
  assert.equal(vm.saveStateText, 'editor.status.latestUnsaved')
})

test('R3/finding 1: Cmd+S on a clean editor with an engine that does not answer: false, but no failure state; no export, no retry loop', async () => {
  let exports = 0, sends = 0
  const vm = makeVm((msg) => { sends++; if (msg.action === 'export_document') exports++ /* never answers */ }, { savedThisSession: true })
  assert.equal(vm.saveStateText, 'editor.status.saved')
  const t0 = Date.now()
  assert.equal(await vm.retrySave(), false)
  assert.ok(Date.now() - t0 >= 4900)
  assert.equal(!!vm.latestUnsaved, false, 'a harmless timeout on a clean editor is not "latest not saved"')
  assert.equal(vm.statusKey, 'ready', 'checkpoint restore is not blocked by it')
  assert.equal(exports, 0)
  assert.equal(vm._saveRetryTimer || null, null, 'no automatic retry')
  await new Promise(r => setTimeout(r, 50))
  assert.equal(sends, 1)
})

test('F5: after a closing flush whose settle timed out, a settled retry with nothing unsaved clears "not saved"', async () => {
  let settles = 0, exports = 0
  const vm = makeVm((msg, emit) => {
    if (msg.action === 'export_document') exports++
    if (isSettle(msg) && ++settles === 1) return // the first settle never answers (relay times out)
    emit(result(msg, isSettle(msg) ? { success: true, kind: 'impress', settled: true } : { success: true, bytes: [1] }))
  }, { savedThisSession: true })
  assert.equal(await vm.flushSave({ final: true }), false)
  assert.equal(vm.saveStateText, 'editor.status.latestUnsaved')
  assert.equal(await vm.retrySave(), true)
  assert.equal(vm.latestUnsaved, false)
  assert.equal(vm.statusKey, 'ready', 'checkpoint restore is no longer blocked by saveFailed')
  assert.equal(vm.saveStateText, 'editor.status.saved')
  assert.equal(exports, 0)
})

test('F5: a retry that settles but still has a failed upload keeps the failure', async () => {
  let settles = 0
  const vm = makeVm((msg, emit) => {
    if (isSettle(msg) && ++settles === 1) return
    if (isSettle(msg)) { emit({ type: 'modified' }); emit(result(msg, { success: true, kind: 'calc', settled: true })) }
    else emit(result(msg, { success: false, message: 'boom' }))
  }, { savedThisSession: true })
  assert.equal(await vm.retrySave(), false)
  assert.equal(await vm.retrySave(), false)
  assert.equal(vm.statusKey, 'saveFailed')
  assert.equal(vm.dirty, true)
})

test('B1/finding 1: a clean Cmd+S settle timeout does not refuse checkpoint restore', async () => {
  let settles = 0, exports = 0
  const vm = makeVm((msg, emit) => {
    if (msg.action === 'export_document') exports++
    if (isSettle(msg) && ++settles === 1) return // the first settle never answers (relay times out)
    emit(result(msg, isSettle(msg) ? { success: true, kind: 'writer', settled: true } : { success: true, bytes: [1] }))
  }, { savedThisSession: true })
  assert.equal(await vm.retrySave(), false)
  assert.equal(vm.statusKey, 'ready')
  assert.equal(await vm.prepareCheckpointRestore('r-timeout'), true, 'nothing was dirty and no upload happened')
  assert.equal(exports, 0)
})

test('finding 1: an LRU-style flush with a wait budget on a clean editor times out: not marked failed, not reloadFailed by a checkpoint restore', async () => {
  const vm = makeVm(() => { /* never answers */ }, { savedThisSession: true })
  assert.equal(await vm.flushSave({ timeoutMs: 200 }), false)
  await new Promise(r => setTimeout(r, 5200)) // let the settle itself time out behind the budget
  assert.equal(vm.statusKey, 'ready')
  assert.equal(!!vm.latestUnsaved, false)
  assert.equal(await vm.prepareCheckpointRestore('r-after-evict'), true)
  assert.equal(vm.statusKey === 'reloadFailed', false)
})

test('finding 1: a closing flush whose settle times out still says the latest is not saved', async () => {
  const vm = makeVm(() => { /* never answers */ }, { savedThisSession: true })
  assert.equal(await vm.flushSave({ final: true }), false)
  assert.equal(vm.latestUnsaved, true)
  assert.equal(vm.statusKey, 'saveFailed')
  assert.equal(await vm.prepareCheckpointRestore('r-after-close-timeout'), false)
})

test('finding 1: a dirty editor whose composition does not commit still says the latest is not saved', async () => {
  const vm = makeVm((msg, emit) => emit(result(msg, msg.action === 'export_document' ? { success: true, bytes: [1] } : { success: true, settled: true })),
    { dirty: true, _imeComposing: true })
  assert.equal(await vm.flushSave(), false)
  assert.equal(vm.latestUnsaved, true)
  assert.equal(vm.statusKey, 'saveFailed')
})

test('B1: an upload that failed stays protected: a settled retry does not let checkpoint restore through', async () => {
  let settles = 0
  const vm = makeVm((msg, emit) => {
    if (isSettle(msg) && ++settles === 1) return
    if (isSettle(msg)) { emit({ type: 'modified' }); emit(result(msg, { success: true, kind: 'calc', settled: true })) }
    else emit(result(msg, { success: false, message: 'boom' }))
  }, { savedThisSession: true })
  assert.equal(await vm.retrySave(), false)
  assert.equal(await vm.retrySave(), false)
  assert.equal(await vm.prepareCheckpointRestore('r-failed-upload'), false)
})

// #2657 block 2 (owner rule): "saved" only when the latest input is read back from the saved bytes.
const pptx = text => storedZip({ 'ppt/slides/slide1.xml': '<p:sld><p:cSld><p:spTree><p:sp><p:txBody><a:p><a:r><a:t>' + text + '</a:t></a:r></a:p></p:txBody></p:sp></p:spTree></p:cSld></p:sld>' })
const hello = { kind: 'impress', slide: 0, texts: ['Hello'] }
const exporting = (answers) => {
  let n = 0
  const guest = (msg, emit) => emit(result(msg, msg.action === 'export_document'
    ? { success: true, ...answers[Math.min(n++, answers.length - 1)] } : { success: true, kind: 'impress', settled: true }))
  guest.exports = () => n
  return guest
}

test('owner floor: the export lacks the text typed last: one more export; it holds it now: saved', async () => {
  const guest = exporting([{ bytes: pptx('Hel'), verify: hello }, { bytes: pptx('Hello'), verify: hello }])
  const vm = makeVm(guest, { dirty: true })
  assert.equal(await vm.flushSave(), true)
  assert.equal(guest.exports(), 2)
  assert.equal(vm.saveStateText, 'editor.status.saved')
})

test('owner floor: still missing after the second export: not reported saved, stays dirty, no third export', async () => {
  const guest = exporting([{ bytes: pptx('Hel'), verify: hello }])
  const vm = makeVm(guest, { dirty: true })
  assert.equal(await vm.flushSave(), false)
  assert.equal(guest.exports(), 2)
  assert.equal(vm.dirty, true)
  assert.equal(vm.saveStateText, 'editor.status.latestUnsaved')
  await new Promise(r => setTimeout(r, 50))
  assert.equal(guest.exports(), 2, 'no export loop')
})

test('F2: after a missing first export, a second export with nothing to check is not taken as saved', async () => {
  const guest = exporting([{ bytes: pptx('Hel'), verify: hello }, { bytes: pptx('Hello') }])
  const vm = makeVm(guest, { dirty: true })
  assert.equal(await vm.flushSave(), false)
  assert.equal(vm.saveStateText, 'editor.status.latestUnsaved')
})

test('F2: after a missing first export, a second export that cannot be read is not taken as saved', async () => {
  const guest = exporting([{ bytes: pptx('Hel'), verify: hello }, { bytes: [1, 2, 3], verify: hello }])
  const vm = makeVm(guest, { dirty: true })
  assert.equal(await vm.flushSave(), false)
  assert.equal(vm.dirty, true)
  assert.equal(vm.saveStateText, 'editor.status.latestUnsaved')
})

test('F2: an export that cannot be read back: "could not confirm it was saved", never saved', async () => {
  for (const answer of [{ bytes: [1, 2, 3], verify: hello }, { bytes: pptx('Hello'), verify: { kind: 'impress', unknown: true } }]) {
    const vm = makeVm(exporting([answer]), { dirty: true })
    assert.equal(await vm.flushSave(), false)
    assert.equal(vm.dirty, true)
    assert.equal(vm.saveStateText, 'editor.status.saveUnconfirmed')
  }
})

test('F2: a missing part the bytes must have (no slide part): not saved', async () => {
  const vm = makeVm(exporting([{ bytes: storedZip({ 'ppt/presentation.xml': '<p:presentation/>' }), verify: hello }]), { dirty: true })
  assert.equal(await vm.flushSave(), false)
  assert.equal(vm.saveStateText, 'editor.status.latestUnsaved')
})

test('F1: pending input publishes confirmed model edits and keeps autosave waiting', async () => {
  let uploads = 0
  const guest = exporting([{ bytes: pptx('Hel'), verify: { kind: 'impress', pending: true } }])
  const vm = makeVm(guest, { dirty: true, _dirtySince: Date.now(), uploadBytes: async (_url, _bytes, _name, options) => { assert.equal(options?.inputPending, undefined); uploads++ } })
  await vm.autoSave()
  assert.equal(uploads, 1)
  assert.equal(guest.exports(), 1, 'pending is not "missing": no second export')
  assert.equal(vm.dirty, true)
  assert.notEqual(vm.statusKey, 'saveFailed')
  assert.ok(!vm._savePaused, 'the end of the edit is saved by the next autosave')
  assert.notEqual(vm.saveStateText, 'editor.status.saved')
  assert.notEqual(vm.saveStateText, 'editor.status.saveUnconfirmed')
})

test('a later positive read clears the warning', async () => {
  const guest = exporting([{ bytes: pptx('Hel'), verify: hello }, { bytes: pptx('Hel'), verify: hello }, { bytes: pptx('Hello'), verify: hello }])
  const vm = makeVm(guest, { dirty: true })
  assert.equal(await vm.flushSave(), false)
  assert.equal(vm.saveStateText, 'editor.status.latestUnsaved')
  assert.equal(await vm.flushSave(), true)
  assert.equal(vm.latestUnsaved, false)
  assert.equal(vm.saveStateText, 'editor.status.saved')
})

test('F5 does not clear an unresolved content mismatch: a settled flush with nothing dirty keeps "not saved"', async () => {
  const guest = exporting([{ bytes: pptx('Hel'), verify: hello }])
  const vm = makeVm(guest, { dirty: true })
  assert.equal(await vm.flushSave(), false)
  vm.dirty = false
  vm._savePaused = false
  assert.equal(await vm.flushSave(), true, 'nothing to save')
  assert.equal(vm.latestUnsaved, true)
  assert.equal(vm.saveStateText, 'editor.status.latestUnsaved')
})

test('finding 5: "version busy" and "service recovered" are not hidden by "latest change unsaved"', () => {
  const vm = makeVm(() => {}, { statusKey: 'saveFailed', latestUnsaved: true, saveUnconfirmed: true })
  vm.versionSaveBusy = true
  assert.equal(vm.saveStateText, 'editor.status.versionSaveBusy')
  vm.versionSaveBusy = false
  vm.backendSaveRetryReady = () => true
  assert.equal(vm.saveStateText, 'workbench.backendHealth.saveRetryReady')
  vm.backendSaveRetryReady = () => false
  assert.equal(vm.saveStateText, 'editor.status.latestUnsaved')
})

test('finding 3: keys the engine could not apply before the export: not saved even though the bytes read back; one more export', async () => {
  const guest = exporting([{ bytes: pptx('Hello'), verify: hello, inputNotApplied: true }, { bytes: pptx('Hello'), verify: hello }])
  const vm = makeVm(guest, { dirty: true })
  assert.equal(await vm.flushSave(), true)
  assert.equal(guest.exports(), 2)
  assert.equal(vm.saveStateText, 'editor.status.saved')
})

test('finding 3: still not applied on the second export (nothing to read back either): not saved, stays dirty', async () => {
  const guest = exporting([{ bytes: pptx('Hello'), inputNotApplied: true }])
  const vm = makeVm(guest, { dirty: true })
  assert.equal(await vm.flushSave(), false)
  assert.equal(guest.exports(), 2)
  assert.equal(vm.dirty, true)
  assert.equal(vm.saveStateText, 'editor.status.latestUnsaved')
})

// finding 7: the guest reports compositionstart and compositionend; when the end is lost (guest reloaded or the box lost
// focus mid-composition) the host stayed "composing" for good: every settle waited 1.5 s and failed, so no Cmd+S or
// close could confirm a save again. A composition with no IME event for 15 s is taken as ended.
test('finding 7: a composition whose end was lost long ago does not block settle and save forever', async () => {
  const calls = []
  const vm = makeVm((msg, emit) => { calls.push(msg.action); emit(result(msg, msg.action === 'export_document' ? { success: true, bytes: [1] } : { success: true, settled: true })) },
    { _imeComposing: true, _imeComposingAt: Date.now() - 60000 })
  assert.equal(await vm.flushSave(), true)
  assert.deepEqual(calls, ['get_doc_kind'])
  assert.equal(vm._imeComposing, false, 'the lost end is recovered')
  vm.dirty = true; vm._imeComposing = true; vm._imeComposingAt = Date.now() - 60000
  assert.equal(await vm.flushSave(), true)
  assert.equal(!!vm.latestUnsaved, false)
})

test('finding 7: a composition with a recent IME event still blocks settle', async () => {
  const calls = []
  const vm = makeVm((msg, emit) => { calls.push(msg.action); emit(result(msg, { success: true, settled: true })) },
    { _imeComposing: true, _imeComposingAt: Date.now() - 2000 })
  assert.equal(await vm.flushSave(), false)
  assert.deepEqual(calls, [])
  assert.equal(vm._imeComposing, true)
})

test('finding 7: the guest reporting a composition update keeps it alive; its end ends it', async () => {
  const vm = makeVm(() => {})
  const listeners = []
  vm.subscribeHostEvents({ send() {}, subscribe: (fn) => { listeners.push(fn); return () => {} } })
  for (const fn of listeners) fn({ __lo: 'lo-relay', type: 'ime-composing', composing: true })
  assert.equal(vm._imeComposing, true)
  assert.ok(Date.now() - vm._imeComposingAt < 1000, 'each composing report refreshes the time')
  for (const fn of listeners) fn({ __lo: 'lo-relay', type: 'ime-composing', composing: false })
  assert.equal(vm._imeComposing, false)
})

test('finding 7: editor-main relays compositionupdate as still composing', () => {
  const main = readFileSync(new URL('../../src/zetaoffice/editor-main.js', import.meta.url), 'utf8')
  assert.match(main, /addEventListener\('compositionupdate', \(\) => hostTransport\.send\(\{ __lo: 'lo-relay', type: 'ime-composing', composing: true \}\)\)/)
})

// ---- #2657 second block, failure 2: Calc, a cell still being typed into ----
// Calc sends no 'modified' while a cell is typed into, so a clean sheet's Cmd+S found nothing to save and kept the old
// "saved" though the typed formula was not in the file. The worker's settle now answers CELL_EDIT_NOT_ENDED
// (.uno:InsertSoftHyphen enabled, real engine 18/18) or TEXT_EDIT_UNKNOWN (no status).
const cellTyping = (code, opts = {}) => {
  const guest = (msg, emit) => {
    guest.emit = emit
    if (msg.action === 'export_document') guest.exports++
    if (isSettle(msg) && guest.typing) return emit(result(msg, { success: true, kind: 'calc', settled: false, code }))
    emit(result(msg, isSettle(msg) ? { success: true, kind: 'calc', settled: true } : { success: true, bytes: [1], ...(opts.exportAnswer || {}) }))
  }
  guest.exports = 0
  guest.typing = true
  return guest
}

test('failure 2: clean sheet, a cell still being typed in, Cmd+S: not saved, the "press Enter" hint, nothing exported', async () => {
  const guest = cellTyping('CELL_EDIT_NOT_ENDED')
  const vm = makeVm(guest, { savedThisSession: true })
  assert.equal(vm.saveStateText, 'editor.status.saved')
  assert.equal(await vm.retrySave(), false)
  assert.equal(guest.exports, 0)
  assert.equal(vm.saveStateText, 'editor.status.calcCellEditing')
  assert.equal(vm.statusKey, 'ready', 'not a save failure: nothing was exported, checkpoint restore not blocked by it')
})

test('failure 2: Enter commits the cell (the engine reports the change): the hint goes, the save goes through', async () => {
  const guest = cellTyping('CELL_EDIT_NOT_ENDED')
  const uploads = []
  const vm = makeVm(guest, { savedThisSession: true, uploadBytes: async () => { uploads.push(1) } })
  assert.equal(await vm.retrySave(), false)
  guest.typing = false
  // the guest page relays the engine's 'modified' after Enter
  guest.emit({ type: 'modified' })
  await new Promise(r => setTimeout(r, 10))
  assert.equal(vm.calcCellEditing, false)
  assert.equal(vm.dirty, true)
  assert.equal(await vm.flushSave(), true)
  assert.equal(guest.exports, 1)
  assert.equal(vm.saveStateText, 'editor.status.saved')
})

test('failure 2: a later settled Cmd+S (the edit was cancelled with Esc) clears the hint', async () => {
  const guest = cellTyping('CELL_EDIT_NOT_ENDED')
  const vm = makeVm(guest, { savedThisSession: true })
  assert.equal(await vm.retrySave(), false)
  guest.typing = false
  assert.equal(await vm.retrySave(), true)
  assert.equal(vm.saveStateText, 'editor.status.saved')
})

test('failure 2: closing the tab with a cell still being typed in keeps the tab and asks (not silently lost)', async () => {
  const guest = cellTyping('CELL_EDIT_NOT_ENDED')
  const vm = makeVm(guest, { savedThisSession: true })
  const src = readFileSync(new URL('../../src/pages/project-overview/fileOpenTabs.js', import.meta.url), 'utf8')
    .replace(/^\s*import[\s\S]*?from\s*'[^']*'\s*$/gm, '').replace('export const fileOpenTabsMethods = {', 'return {')
  const modals = []
  const methods = new Function(...Object.keys(barriers), 'uni', 'activityTracker', src)(...Object.values(barriers),
    { showModal: o => { modals.push(o); o.success({ confirm: false }) }, showToast() {} }, { stopActivity() {} })
  const host = { leftFiles: [{ id: 7 }], rightFiles: [], activeFileIdLeft: 7, pdfKeepAliveKeys: [], _libreRefs: { 'left:7': vm },
    useLibreEditor: () => true, isBrowserTab: () => false, $t: k => k, lastActiveIdsByMode: { left: {} }, saveActiveIdsByMode() {} }
  host.evictPdfKeepAlive = methods.evictPdfKeepAlive.bind(host)
  await methods.closeFile.call(host, 7, 'left')
  assert.equal(host.leftFiles.length, 1, 'the tab stays')
  assert.equal(modals.length, 1, 'the user is asked (keep editing / discard)')
  assert.equal(guest.exports, 0)
  assert.equal(vm.saveStateText, 'editor.status.calcCellEditing')
  assert.equal(vm.latestUnsaved, true)
})

test('failure 2: quitting (the quit flush of every editor) counts a clean sheet with a cell being typed in as failed', async () => {
  const { flushDirtyEditors } = await import('../../src/pages/project-overview/flushDirtyEditors.js')
  const vm = makeVm(cellTyping('CELL_EDIT_NOT_ENDED'), { savedThisSession: true })
  const r = await flushDirtyEditors({ 'left:7': vm }, [], { timeoutMs: 0, final: true })
  assert.deepEqual(r, { flushed: 0, failed: 1 })
})

test('failure 2: the engine cannot say whether a cell is being typed in (TEXT_EDIT_UNKNOWN): never saved; a settled retry clears it', async () => {
  const guest = cellTyping('TEXT_EDIT_UNKNOWN')
  const vm = makeVm(guest, { savedThisSession: true })
  assert.equal(await vm.retrySave(), false)
  assert.equal(guest.exports, 0)
  assert.notEqual(vm.saveStateText, 'editor.status.saved')
  assert.equal(vm.saveStateText, 'editor.status.latestUnsaved')
  guest.typing = false
  assert.equal(await vm.retrySave(), true)
  assert.equal(vm.saveStateText, 'editor.status.saved')
})

test('failure 2: a dirty sheet saved while a cell is still being typed in (verify pending): stays dirty, the hint, not saved', async () => {
  const guest = cellTyping('CELL_EDIT_NOT_ENDED', { exportAnswer: { verify: { kind: 'calc', pending: true } } })
  guest.typing = false
  const vm = makeVm(guest, { dirty: true, _dirtySince: Date.now(), savedThisSession: true })
  assert.equal(await vm.flushSave(), false)
  assert.equal(guest.exports, 1)
  assert.equal(vm.dirty, true)
  assert.equal(vm.saveStateText, 'editor.status.calcCellEditing')
})

test('publishing confirmed edits keeps pending literal input and opens no loss dialog', async () => {
  const guest = exporting([{ bytes: pptx('Hel'), verify: { kind: 'impress', pending: true } }])
  let uploads = 0, completed = 0
  const recorder = createInputRecorder({ write: async operation => { if (operation.action === 'complete') completed++ }, fileName: 'Book.xlsx' })
  recorder.event({ kind: 'text', text: '第四格未提交', location: { cell: 'A4' } })
  const vm = makeVm(guest, { dirty: true, _dirtySince: Date.now(), _inputRecorder: recorder,
    uploadBytes: async (_url, _bytes, _name, options) => { assert.equal(options?.inputPending, undefined); uploads++ },
    handleOfficeContentLoss: () => assert.fail('pending input is not a content-loss question') })
  await vm.autoSave(); await recorder.settled()
  assert.equal(uploads, 1); assert.equal(vm.dirty, true); assert.equal(vm._savedOnce, true)
  assert.equal(completed, 0, 'publication without the pending input must not clear its record')
  assert.notEqual(vm.statusKey, 'saveFailed'); assert.ok(!vm._savePaused)
})

// ---- dev-board#2825: an explicit save commits the cell still being typed into ----
// Cmd+S, the retry link, closing the tab and quitting ask the engine to commit the open cell (commitCell), the way Enter
// does; an autosave or any other flush never does. Not while an input method is composing.
const cellCommit = (opts = {}) => {
  const guest = (msg, emit) => {
    guest.emit = emit
    guest.params.push(msg.action + (isSettle(msg) ? ':' + JSON.stringify(msg.params) : ''))
    if (msg.action === 'export_document') { guest.exports++; return emit(result(msg, { success: true, bytes: [1], verify: guest.typing ? { kind: 'calc', pending: true } : null })) }
    if (!isSettle(msg)) return emit(result(msg, { success: true }))
    if (guest.typing && msg.params.commitCell && !opts.commitFails) {
      guest.typing = false
      if (!opts.noModified) emit({ type: 'modified' })
      return emit(result(msg, { success: true, kind: 'calc', settled: true, committedCell: true }))
    }
    if (guest.typing) return emit(result(msg, { success: true, kind: 'calc', settled: false, code: 'CELL_EDIT_NOT_ENDED', committedCell: false }))
    emit(result(msg, { success: true, kind: 'calc', settled: true, committedCell: false }))
  }
  guest.exports = 0
  guest.typing = true
  guest.params = []
  return guest
}
const settleParams = guest => guest.params.filter(p => p.startsWith('get_doc_kind:')).map(p => JSON.parse(p.slice('get_doc_kind:'.length)))

function attachEditorMainInput(vm) {
  const main = readFileSync(new URL('../../src/zetaoffice/editor-main.js', import.meta.url), 'utf8')
  const start = main.indexOf('// Only real input resets the save idle window; toolbar reads and thumbnails do not.')
  const end = main.indexOf('// Mouse button state for the host\'s autosave', start)
  assert.ok(start >= 0 && end > start, 'extract the real editor-main interaction listener')
  const listeners = {}
  const document = { addEventListener: (type, fn) => { listeners[type] = fn } }
  const hostTransport = { send: msg => vm.__emit(msg) }
  new Function('document', 'hostTransport', 'Date', 'keyMayChangeText', 'charactersOf', main.slice(start, end))(document, hostTransport, { now: () => 1000 }, keyMayChangeText, charactersOf)
  return listeners
}

test('2825: Cmd+S on a clean sheet with a cell being typed in commits it and saves; the bar says saved', async () => {
  const guest = cellCommit()
  const vm = makeVm(guest, { docKind: 'calc', savedThisSession: true })
  assert.equal(await vm.retrySave({ commitCell: true }), true)
  assert.deepEqual(settleParams(guest), [{ settle: true, endTextEdit: false, commitCell: true }])
  assert.equal(guest.exports, 1)
  assert.equal(vm.dirty, false)
  assert.equal(vm.calcCellEditing, false)
  assert.equal(vm.saveStateText, 'editor.status.saved')
})

test('2825: the commit is saved even when the engine\'s own change report does not reach the host in time', async () => {
  const guest = cellCommit({ noModified: true })
  const vm = makeVm(guest, { docKind: 'calc', savedThisSession: true })
  assert.equal(await vm.retrySave({ commitCell: true }), true)
  assert.equal(guest.exports, 1)
})

test('2825: Cmd+S on a dirty sheet also settles with commitCell, so the open cell is in the save', async () => {
  const guest = cellCommit()
  const vm = makeVm(guest, { docKind: 'calc', dirty: true, _dirtySince: Date.now(), savedThisSession: true })
  assert.equal(await vm.retrySave({ commitCell: true }), true)
  assert.deepEqual(settleParams(guest), [{ settle: true, endTextEdit: false, commitCell: true }])
  assert.equal(guest.exports, 1)
  assert.equal(vm.saveStateText, 'editor.status.saved')
})

test('2825: closing the tab and quitting commit the open cell (final flush) and save', async () => {
  for (const final of [true]) {
    const guest = cellCommit()
    const vm = makeVm(guest, { docKind: 'calc', savedThisSession: true })
    assert.equal(await vm.flushSave({ final }), true)
    assert.deepEqual(settleParams(guest), [{ settle: true, endTextEdit: true, commitCell: true }])
    assert.equal(guest.exports, 1)
  }
  const { flushDirtyEditors } = await import('../../src/pages/project-overview/flushDirtyEditors.js')
  const guest = cellCommit()
  const vm = makeVm(guest, { docKind: 'calc', savedThisSession: true })
  assert.deepEqual(await flushDirtyEditors({ 'left:7': vm }, [], { timeoutMs: 0, final: true }), { flushed: 1, failed: 0 })
  assert.equal(guest.exports, 1)
})

test('2825: an ordinary flush (page hidden, AI prep, eviction) does not commit the user\'s cell', async () => {
  const guest = cellCommit()
  const vm = makeVm(guest, { docKind: 'calc', savedThisSession: true })
  assert.equal(await vm.flushSave(), false)
  assert.deepEqual(settleParams(guest), [{ settle: true, endTextEdit: false }])
  assert.equal(guest.exports, 0)
  assert.equal(vm.saveStateText, 'editor.status.calcCellEditing')
})

test('2825: the commit does not take (a dialog, a refused value): not saved, the "press Enter" hint', async () => {
  const guest = cellCommit({ commitFails: true })
  const vm = makeVm(guest, { docKind: 'calc', savedThisSession: true })
  assert.equal(await vm.retrySave({ commitCell: true }), false)
  assert.equal(guest.exports, 0)
  assert.equal(vm.saveStateText, 'editor.status.calcCellEditing')
  assert.equal(await vm.flushSave({ final: true }), false, 'close and quit keep the editor')
  assert.equal(vm.latestUnsaved, true)
})

test('2825: an IME composition still open: the cell is not committed (no half-typed pinyin), not saved, the hint', async () => {
  const guest = cellCommit()
  const vm = makeVm(guest, { docKind: 'calc', savedThisSession: true, _imeComposing: true, _imeComposingAt: Date.now() })
  assert.equal(await vm.flushSave({ final: true }), false)
  assert.deepEqual(settleParams(guest), [], 'the engine is not asked to commit while composing')
  assert.equal(guest.exports, 0)
  assert.equal(vm.saveStateText, 'editor.status.calcCellEditing')
  assert.equal(vm.latestUnsaved, true)
  // the phrase is chosen; the next close commits the cell and saves
  vm._imeComposing = false
  assert.equal(await vm.flushSave({ final: true }), true)
  assert.equal(guest.exports, 1)
})

// r3 fix 1: the mouse click on the tab close blurs the box first; the composition ends with the pinyin not picked, the
// overlay forwards it as plain text, and the end reaches the host before the close. A composition that ended just
// before the save (IME_END_COMMIT_GUARD_MS) is never committed by that save: the hint, the tab stays.
test('2825 r3: a composition that ended just before the close (blur with pinyin not picked): the cell is not committed', async () => {
  const guest = cellCommit()
  const vm = makeVm(guest, { docKind: 'calc', savedThisSession: true })
  const tick = () => new Promise(r => setTimeout(r, 10))
  vm.__emit({ type: 'ime-composing', composing: true }); await tick()
  vm.__emit({ type: 'ime-composing', composing: false }); await tick()
  assert.equal(await vm.flushSave({ final: true }), false)
  assert.deepEqual(settleParams(guest), [{ settle: true, endTextEdit: true }], 'no commitCell right after a composition ended')
  assert.equal(guest.exports, 0)
  assert.equal(vm.saveStateText, 'editor.status.calcCellEditing')
  assert.equal(vm.latestUnsaved, true)
  assert.equal(await vm.retrySave({ commitCell: true }), false, 'Cmd+S within the window does not commit either')
  // the window has passed (the user saw the cell and saves again): the cell is committed and saved
  vm._imeEndedAt = Date.now() - 2000
  assert.equal(await vm.flushSave({ final: true }), true)
  assert.equal(guest.exports, 1)
})

test('2825 r3: a composition that ended long before the save does not stop the commit', async () => {
  const guest = cellCommit()
  const vm = makeVm(guest, { docKind: 'calc', savedThisSession: true, _imeEndedAt: Date.now() - 5000 })
  assert.equal(await vm.retrySave({ commitCell: true }), true)
  assert.deepEqual(settleParams(guest), [{ settle: true, endTextEdit: false, commitCell: true }])
})
test('2825: the engine reports a cell being typed into: the bar never says saved until it ends (autosave has nothing to save)', async () => {
  const guest = cellCommit()
  guest.typing = false
  const vm = makeVm(guest, { docKind: 'calc', savedThisSession: true })
  assert.equal(await vm.flushSave(), true)
  assert.equal(vm.saveStateText, 'editor.status.saved')
  const tick = () => new Promise(r => setTimeout(r, 10))
  guest.emit({ type: 'cell-edit', editing: true }); await tick()
  assert.equal(vm.saveStateText, 'editor.status.calcCellEditing')
  // a change reported while the cell is still open (an earlier edit, an AI write): the hint stays
  guest.emit({ type: 'modified' }); await tick()
  assert.equal(vm.calcCellEditing, true)
  guest.emit({ type: 'cell-edit', editing: false }); await tick()
  assert.equal(vm.calcCellEditing, false)
})

test('2825: Word and PPT explicit saves send the same settle as before (no commitCell, dirty ones not settled)', async () => {
  for (const docKind of ['writer', 'impress']) {
    const params = []
    const vm = makeVm((msg, emit) => { if (isSettle(msg)) params.push(msg.params); emit(result(msg, isSettle(msg) ? { success: true, kind: docKind, settled: true } : { success: true, bytes: [1] })) }, { docKind })
    await vm.retrySave({ commitCell: true })
    await vm.flushSave({ final: true })
    assert.deepEqual(params, [{ settle: true, endTextEdit: false }, { settle: true, endTextEdit: true }], docKind)
    const dirtyParams = []
    const vm2 = makeVm((msg, emit) => { if (isSettle(msg)) dirtyParams.push(msg.params); emit(result(msg, isSettle(msg) ? { success: true, kind: docKind, settled: true } : { success: true, bytes: [1] })) }, { docKind, dirty: true, _dirtySince: Date.now() })
    await vm2.retrySave({ commitCell: true })
    assert.deepEqual(dirtyParams, [], docKind + ': a dirty explicit save is not settled, as before')
  }
})

test('2825 r2: a composition open when the save starts ends during the wait: the cell is still not committed', async () => {
  const guest = cellCommit()
  const vm = makeVm(guest, { docKind: 'calc', savedThisSession: true, _imeComposing: true, _imeComposingAt: Date.now() })
  // the phrase commits 200 ms into the wait: it starts a new entry in the cell; Enter under it would replace the cell
  setTimeout(() => vm.__emit({ type: 'ime-composing', composing: false }), 200)
  assert.equal(await vm.retrySave({ commitCell: true }), false)
  assert.equal(settleParams(guest).some(p => p.commitCell), false, 'commitCell is never sent for a save that started while composing')
  assert.equal(guest.exports, 0)
  assert.equal(vm.calcCellEditing, true)
  assert.equal(vm.saveStateText, 'editor.status.calcCellEditing')
  // the next Cmd+S (no composition, and not right after one ended: IME_END_COMMIT_GUARD_MS) commits and saves
  vm._imeEndedAt = Date.now() - 2000
  assert.equal(await vm.retrySave({ commitCell: true }), true)
  assert.equal(guest.exports, 1)
})

test('2825 r2: a new composition that starts and ends while the save waits: not committed either', async () => {
  const guest = cellCommit()
  const vm = makeVm(guest, { docKind: 'calc', savedThisSession: true, _imeComposing: true, _imeComposingAt: Date.now() })
  setTimeout(() => vm.__emit({ type: 'ime-composing', composing: false }), 100)
  setTimeout(() => vm.__emit({ type: 'ime-composing', composing: true }), 130)
  setTimeout(() => vm.__emit({ type: 'ime-composing', composing: false }), 180)
  assert.equal(await vm.flushSave({ final: true }), false)
  assert.equal(settleParams(guest).some(p => p.commitCell), false)
  assert.equal(vm.latestUnsaved, true)
})

test('2825 r2: Word and PPT: an explicit save during an ordinary flush joins it, as before (no second flush)', async () => {
  for (const docKind of ['writer', 'impress']) {
    let settles = 0
    let release
    const vm = makeVm((msg, emit) => {
      if (!isSettle(msg)) return emit(result(msg, { success: true, bytes: [1] }))
      settles++
      if (settles === 1) release = () => emit(result(msg, { success: true, kind: docKind, settled: true }))
      else emit(result(msg, { success: true, kind: docKind, settled: true }))
    }, { docKind })
    const first = vm.flushSave()
    await new Promise(r => setTimeout(r, 20))
    const second = vm.retrySave({ commitCell: true })
    await new Promise(r => setTimeout(r, 20))
    release()
    assert.equal(await first, true)
    assert.equal(await second, true)
    assert.equal(settles, 1, docKind + ': one settle; the explicit save rode on the running flush')
  }
})

test('2825 r2: Word and PPT: Cmd+S while an autosave export runs still returns at once, as before', async () => {
  for (const docKind of ['writer', 'impress']) {
    const calls = []
    const vm = makeVm((msg, emit) => { calls.push(msg.action); emit(result(msg, { success: true, kind: docKind, settled: true, bytes: [1] })) }, { docKind, saving: true })
    assert.equal(await vm.retrySave({ commitCell: true }), false)
    assert.deepEqual(calls, [], docKind)
  }
})

test('2825 r2: Excel: Cmd+S while an autosave export runs is not lost: after that save the cell is committed and saved', async () => {
  const guest = cellCommit()
  const vm = makeVm(guest, { docKind: 'calc', savedThisSession: true, saving: true })
  const asked = vm.retrySave({ commitCell: true })
  await new Promise(r => setTimeout(r, 150))
  assert.deepEqual(settleParams(guest), [], 'waits for the running export')
  vm.saving = false // the autosave export finishes
  assert.equal(await asked, true)
  assert.deepEqual(settleParams(guest), [{ settle: true, endTextEdit: false, commitCell: true }])
  assert.equal(guest.exports, 1)
  assert.equal(vm.saveStateText, 'editor.status.saved')
})

// dev-board#2825 r2, finding 8: every path that has to send commitCell, end to end through the relay
test('2825 r2: Cmd+S from the editor page (save-request) commits the open cell and saves', async () => {
  const guest = cellCommit()
  const vm = makeVm(guest, { docKind: 'calc', savedThisSession: true })
  vm.__emit({ type: 'save-request' })
  for (let i = 0; i < 50 && guest.exports === 0; i++) await new Promise(r => setTimeout(r, 10))
  assert.deepEqual(settleParams(guest), [{ settle: true, endTextEdit: false, commitCell: true }])
  assert.equal(guest.exports, 1)
})

test('2825 r2: the retry link commits the open cell (the template calls retrySave with commitCell)', () => {
  const link = source.match(/<text[^>]*class="libre-save-retry"[^>]*>/)
  assert.ok(link, 'the retry link is in the template')
  assert.match(link[0], /@tap="retrySave\(\{ commitCell: true, keepTyping: true \}\)"/)
})

test('the retry link asks the engine to go on with the committed cell when the user types on; Cmd+S and closing do not', async () => {
  for (const [save, keep] of [[vm => vm.retrySave({ commitCell: true, keepTyping: true }), true], [vm => vm.retrySave({ commitCell: true }), false], [vm => vm.flushSave({ final: true }), false]]) {
    const guest = cellCommit()
    assert.equal(await save(makeVm(guest, { docKind: 'calc', savedThisSession: true })), true)
    const [asked] = settleParams(guest)
    assert.equal(asked.commitCell, true)
    assert.equal(asked.keepTyping, keep ? true : undefined)
  }
  const guest = cellCommit()
  await makeVm(guest, { docKind: 'impress', savedThisSession: true }).retrySave({ commitCell: true, keepTyping: true })
  assert.ok(settleParams(guest).every(p => !('keepTyping' in p)), 'Word and PPT are asked as before')
})

test('2825 r2: Excel: Cmd+S during an ordinary flush (no commit) runs its own committing flush after it', async () => {
  let settles = 0, release
  const guest = cellCommit()
  const inner = guest
  const vm = makeVm((msg, emit) => {
    if (isSettle(msg) && ++settles === 1) { release = () => inner(msg, emit); return }
    inner(msg, emit)
  }, { docKind: 'calc', savedThisSession: true })
  const ordinary = vm.flushSave()
  await new Promise(r => setTimeout(r, 20))
  const explicit = vm.retrySave({ commitCell: true })
  await new Promise(r => setTimeout(r, 20))
  release()
  assert.equal(await ordinary, false, 'the ordinary flush leaves the cell alone')
  assert.equal(await explicit, true)
  assert.deepEqual(settleParams(guest), [{ settle: true, endTextEdit: false }, { settle: true, endTextEdit: false, commitCell: true }])
  assert.equal(guest.exports, 1)
})

test('2825: a cell-edit report from a document this editor has since replaced is ignored; the current one and an unnumbered one are taken', async () => {
  const guest = cellCommit()
  guest.typing = false
  const vm = makeVm(guest, { docKind: 'calc', calcCellEditing: false })
  const tick = () => new Promise(r => setTimeout(r, 10))
  vm._calcDocSeq = 3 // load_document answered documentSeq 3
  vm.__emit({ type: 'cell-edit', editing: true, documentSeq: 2 }); await tick()
  assert.equal(vm.calcCellEditing, false, 'the previous document\'s open cell must not hold the new one')
  vm.__emit({ type: 'cell-edit', editing: true, documentSeq: 3 }); await tick()
  assert.equal(vm.calcCellEditing, true)
  vm.__emit({ type: 'cell-edit', editing: false, documentSeq: 2 }); await tick()
  assert.equal(vm.calcCellEditing, true, 'nor end it')
  vm.__emit({ type: 'cell-edit', editing: false }); await tick()
  assert.equal(vm.calcCellEditing, false)
})

test('2825: an engine remount clears the open-cell state (the edit ended with no key or click)', async () => {
  const guest = cellCommit()
  guest.typing = false
  const vm = makeVm(guest, { docKind: 'calc', startBootTrickle() {}, mountEditor: async () => {} })
  const tick = () => new Promise(r => setTimeout(r, 10))
  vm._calcDocSeq = 5
  vm.__emit({ type: 'cell-edit', editing: true, documentSeq: 5 }); await tick()
  assert.equal(vm.calcCellEditing, true)
  await vm.remountEditor()
  assert.equal(vm.calcCellEditing, false)
  assert.equal(vm._calcCellEditLive, false)
  assert.equal(vm._calcDocSeq, null, 'the new worker counts documents from 0 again')
})

test('2825 r3: Cmd+S while an autosave exports: the user types during the wait, so Enter is not pressed for this save', async () => {
  const guest = cellCommit()
  const vm = makeVm(guest, { docKind: 'calc', savedThisSession: true, saving: true })
  const p = vm.retrySave({ commitCell: true })
  // the user keeps typing into the cell while the save waits for the autosave export: Enter now would land mid-word
  setTimeout(() => vm.__emit({ type: 'user-input' }), 50)
  setTimeout(() => { vm.saving = false }, 150)
  assert.equal(await p, false)
  assert.equal(settleParams(guest).some(prm => prm.commitCell), false, 'commitCell is not sent after input during the wait')
  assert.equal(guest.exports, 0)
  assert.equal(vm.saveStateText, 'editor.status.calcCellEditing')
  // the next Cmd+S (no input since it) commits and saves
  assert.equal(await vm.retrySave({ commitCell: true }), true)
  assert.equal(guest.exports, 1)
})

test('2825 r3: Cmd+S while an autosave exports, no input during the wait: the cell is committed after it', async () => {
  const guest = cellCommit()
  const vm = makeVm(guest, { docKind: 'calc', savedThisSession: true, saving: true })
  const p = vm.retrySave({ commitCell: true })
  setTimeout(() => { vm.saving = false }, 150)
  assert.equal(await p, true)
  assert.deepEqual(settleParams(guest), [{ settle: true, endTextEdit: false, commitCell: true }])
  assert.equal(guest.exports, 1)
})

test('2825 r3: input reported before the save request (the Cmd+S keydown itself) does not stop the commit', async () => {
  const guest = cellCommit()
  const vm = makeVm(guest, { docKind: 'calc', savedThisSession: true })
  vm.__emit({ type: 'user-input' })
  vm.__emit({ type: 'save-request' })
  for (let i = 0; i < 50 && guest.exports === 0; i++) await new Promise(r => setTimeout(r, 10))
  assert.deepEqual(settleParams(guest), [{ settle: true, endTextEdit: false, commitCell: true }])
  assert.equal(guest.exports, 1)
})

test('2825 review: a new cell edit during upload stays marked after the flush', async () => {
  const guest = cellCommit()
  let uploadStarted
  let releaseUpload
  const started = new Promise(r => { uploadStarted = r })
  const released = new Promise(r => { releaseUpload = r })
  const vm = makeVm(guest, {
    docKind: 'calc',
    savedThisSession: true,
    uploadBytes: async () => { uploadStarted(); await released },
  })
  const saving = vm.retrySave({ commitCell: true })
  await started
  guest.typing = true
  guest.emit({ type: 'cell-edit', editing: true })
  await new Promise(r => setTimeout(r, 20))
  assert.equal(vm._calcCellEditLive, true)
  releaseUpload()
  assert.equal(await saving, true)
  assert.equal(vm.calcCellEditing, true)
  assert.notEqual(vm.saveStateText, 'editor.status.saved')
  assert.equal(vm.saveStateText, 'editor.status.calcCellEditing')
})

test('2825 merge fix: a new cell edit during a final upload blocks close and quit', async () => {
  const { flushDirtyEditors } = await import('../../src/pages/project-overview/flushDirtyEditors.js')
  const guest = cellCommit()
  let uploadStarted
  let releaseUpload
  const started = new Promise(r => { uploadStarted = r })
  const released = new Promise(r => { releaseUpload = r })
  const vm = makeVm(guest, {
    docKind: 'calc',
    savedThisSession: true,
    uploadBytes: async () => { uploadStarted(); await released },
  })
  const saving = vm.flushSave({ final: true })
  const quitting = flushDirtyEditors({ 'left:7': vm }, [], { timeoutMs: 0, final: true })
  await started
  guest.typing = true
  guest.emit({ type: 'cell-edit', editing: true })
  await new Promise(r => setTimeout(r, 20))
  assert.equal(vm.dirty, false)
  releaseUpload()
  assert.equal(await saving, false)
  assert.deepEqual(await quitting, { flushed: 0, failed: 1 })
  assert.equal(vm.latestUnsaved, true)
  assert.equal(vm.calcCellEditing, true)
  assert.equal(vm.saveStateText, 'editor.status.calcCellEditing')
})

test('2825 merge fix: user-input inside the sub-60ms report window is not saved by a final flush', async () => {
  for (const final of [false, true]) {
    const guest = cellCommit()
    let uploadStarted
    let releaseUpload
    const started = new Promise(r => { uploadStarted = r })
    const released = new Promise(r => { releaseUpload = r })
    const vm = makeVm(guest, {
      docKind: 'calc',
      savedThisSession: true,
      uploadBytes: async () => { uploadStarted(); await released },
    })
    const saving = final ? vm.flushSave({ final: true }) : vm.retrySave({ commitCell: true })
    await started
    vm.__emit({ type: 'user-input' })
    if (!final) guest.emit({ type: 'cell-edit', editing: true })
    await new Promise(r => setTimeout(r, 20))
    assert.equal(vm.dirty, false)
    assert.equal(!!vm._calcCellEditLive, !final, final ? 'no cell-edit or input-committed report has arrived yet' : 'a real cell edit is now open')
    releaseUpload()
    assert.equal(await saving, !final, final ? 'close stays pending' : 'the completed upload keeps its ordinary return contract')
    assert.equal(vm.calcCellEditing, true)
    assert.notEqual(vm.saveStateText, 'editor.status.saved')
    if (final) assert.equal(vm.latestUnsaved, true)
  }
})

test('2825 merge fix: autosave does not show saved inside the sub-60ms report window', async () => {
  const guest = cellCommit()
  guest.typing = false
  let uploadStarted
  let releaseUpload
  const started = new Promise(r => { uploadStarted = r })
  const released = new Promise(r => { releaseUpload = r })
  const vm = makeVm(guest, {
    docKind: 'calc',
    dirty: true,
    _dirtySince: Date.now() - 20000,
    savedThisSession: true,
    uploadBytes: async () => { uploadStarted(); await released },
  })
  const saving = vm.autoSave()
  await started
  vm.__emit({ type: 'user-input' })
  guest.emit({ type: 'cell-edit', editing: true })
  await new Promise(r => setTimeout(r, 20))
  assert.equal(vm.dirty, false)
  assert.equal(!!vm._calcCellEditLive, true)
  releaseUpload()
  await saving
  assert.equal(vm.calcCellEditing, true)
  assert.notEqual(vm.saveStateText, 'editor.status.saved')
})

test('2825 merge fix: a dirty Calc close that cannot settle asks before discard and does not reschedule an empty save', async () => {
  const guest = cellCommit({ commitFails: true })
  const modals = []
  const toasts = []
  let uploads = 0
  let scheduled = 0
  const vm = makeVm(guest, {
    docKind: 'calc',
    savedThisSession: true,
    uploadBytes: async () => { uploads++ },
    scheduleAutoSave: () => { scheduled++ },
  })
  Object.defineProperty(vm, 'isError', { get: () => vm.statusKey.endsWith('Failed') })
  vm.__emit({ type: 'cell-edit', editing: true })
  vm.__emit({ type: 'input-committed' })
  await new Promise(r => setTimeout(r, 20))
  assert.equal(vm.dirty, true)
  scheduled = 0
  const src = readFileSync(new URL('../../src/pages/project-overview/fileOpenTabs.js', import.meta.url), 'utf8')
    .replace(/^\s*import[\s\S]*?from\s*'[^']*'\s*$/gm, '').replace('export const fileOpenTabsMethods = {', 'return {')
  const methods = new Function(...Object.keys(barriers), 'uni', 'activityTracker', src)(...Object.values(barriers),
    { showModal: o => { modals.push(o); o.success({ confirm: false }) }, showToast: o => { toasts.push(o) } }, { stopActivity() {} })
  const host = { leftFiles: [{ id: 7 }], rightFiles: [], activeFileIdLeft: 7, pdfKeepAliveKeys: [], _libreRefs: { 'left:7': vm },
    useLibreEditor: () => true, isBrowserTab: () => false, $t: k => k, lastActiveIdsByMode: { left: {} }, saveActiveIdsByMode() {} }
  host.evictPdfKeepAlive = methods.evictPdfKeepAlive.bind(host)
  await methods.closeFile.call(host, 7, 'left')
  assert.equal(host.leftFiles.length, 1)
  assert.equal(modals.length, 1, 'keep editing / discard, not only the new-changes toast')
  assert.equal(toasts.length, 0)
  assert.equal(guest.exports, 1, 'changes already in the model are still exported')
  assert.equal(uploads, 1, 'those changes are still uploaded')
  assert.equal(scheduled, 0, 'the final unsettled flush does not schedule another unchanged upload')
  assert.equal(vm.latestUnsaved, true)
  assert.equal(vm.calcCellEditing, true)
  assert.equal(vm.dirty, true)
})

test('2825 review: real editor-main throttling still counts a second input within 100 ms before committing', async () => {
  const guest = cellCommit()
  const vm = makeVm(guest, { docKind: 'calc', savedThisSession: true, saving: true })
  const main = readFileSync(new URL('../../src/zetaoffice/editor-main.js', import.meta.url), 'utf8')
  const start = main.indexOf('// Only real input resets the save idle window; toolbar reads and thumbnails do not.')
  const end = main.indexOf('// Mouse button state for the host\'s autosave', start)
  assert.ok(start >= 0 && end > start, 'extract the real editor-main interaction listener')
  const listeners = {}
  const document = { addEventListener: (type, fn) => { listeners[type] = fn } }
  let now = 1000
  const sent = []
  const hostTransport = { send: msg => { sent.push(msg); vm.__emit(msg) } }
  new Function('document', 'hostTransport', 'Date', 'keyMayChangeText', 'charactersOf', main.slice(start, end))(document, hostTransport, { now: () => now }, keyMayChangeText, charactersOf)
  assert.equal(typeof listeners.keydown, 'function')
  listeners.keydown({ isTrusted: true })
  await new Promise(r => setTimeout(r, 10))
  const saving = vm.retrySave({ commitCell: true })
  now += 50
  listeners.keydown({ isTrusted: true })
  await new Promise(r => setTimeout(r, 20))
  setTimeout(() => { vm.saving = false }, 150)
  assert.equal(await saving, false)
  assert.equal(sent.filter(msg => msg.type === 'interaction').length, 1, 'the second activity report is throttled')
  assert.equal(settleParams(guest).some(params => params.commitCell), false)
  assert.equal(guest.exports, 0)
  assert.equal(vm.saveStateText, 'editor.status.calcCellEditing')
})

test('2825 review: a first, still-open cell edit is not hidden by the quiet save bar', () => {
  const vm = makeVm(() => {}, {
    docKind: 'calc',
    savedThisSession: false,
    calcCellEditing: true,
    dirty: false,
  })
  assert.equal(vm.saveStateText, 'editor.status.calcCellEditing')
  assert.equal(vm.saveBarQuiet, false)
})

for (const eventType of ['wheel', 'pointerdown', 'keydown']) {
  test(`2825 r4: autosave upload ${eventType} without cell-edit does not stick the cell-editing hint`, async () => {
    const guest = cellCommit()
    guest.typing = false
    let uploadStarted
    let releaseUpload
    const started = new Promise(r => { uploadStarted = r })
    const released = new Promise(r => { releaseUpload = r })
    const vm = makeVm(guest, {
      docKind: 'calc',
      dirty: true,
      _dirtySince: Date.now() - 20000,
      savedThisSession: true,
      uploadBytes: async () => { uploadStarted(); await released },
    })
    const listeners = attachEditorMainInput(vm)
    const saving = vm.autoSave()
    await started
    listeners[eventType]({ isTrusted: true })
    await new Promise(r => setTimeout(r, 20))
    releaseUpload()
    await saving
    assert.equal(!!vm._calcCellEditLive, false)
    assert.equal(vm.calcCellEditing, false)
    assert.notEqual(vm.saveStateText, 'editor.status.calcCellEditing')
    vm.__emit({ type: 'selection' })
    await new Promise(r => setTimeout(r, 20))
    assert.equal(vm.calcCellEditing, false)
    if (vm.dirty) {
      vm._dirtySince = Date.now() - 20000
      await vm.autoSave()
    }
    assert.equal(vm.calcCellEditing, false)
    assert.equal(vm.saveStateText, 'editor.status.saved')
  })
}

test('2825 r4: Cmd+S upload wheel without cell-edit does not stick the cell-editing hint', async () => {
  const guest = cellCommit()
  guest.typing = false
  let uploadStarted
  let releaseUpload
  const started = new Promise(r => { uploadStarted = r })
  const released = new Promise(r => { releaseUpload = r })
  const vm = makeVm(guest, {
    docKind: 'calc',
    dirty: true,
    savedThisSession: true,
    uploadBytes: async () => { uploadStarted(); await released },
  })
  const listeners = attachEditorMainInput(vm)
  const saving = vm.retrySave({ commitCell: true })
  await started
  listeners.wheel({ isTrusted: true })
  await new Promise(r => setTimeout(r, 20))
  releaseUpload()
  assert.equal(await saving, true)
  assert.equal(!!vm._calcCellEditLive, false)
  assert.equal(vm.calcCellEditing, false)
  assert.notEqual(vm.saveStateText, 'editor.status.calcCellEditing')
  if (vm.dirty) {
    vm._dirtySince = Date.now() - 20000
    await vm.autoSave()
  }
  assert.equal(vm.calcCellEditing, false)
  assert.equal(vm.saveStateText, 'editor.status.saved')
})

test('2825 r4: autosave upload with a real cell edit stays unsaved and saves after Enter', async () => {
  const guest = cellCommit()
  guest.typing = false
  let uploadStarted
  let releaseUpload
  const started = new Promise(r => { uploadStarted = r })
  const released = new Promise(r => { releaseUpload = r })
  const vm = makeVm(guest, {
    docKind: 'calc',
    dirty: true,
    _dirtySince: Date.now() - 20000,
    savedThisSession: true,
    uploadBytes: async () => { uploadStarted(); await released },
  })
  const saving = vm.autoSave()
  await started
  guest.typing = true
  vm.__emit({ type: 'user-input' })
  guest.emit({ type: 'cell-edit', editing: true })
  await new Promise(r => setTimeout(r, 20))
  releaseUpload()
  await saving
  assert.equal(vm.calcCellEditing, true)
  assert.notEqual(vm.saveStateText, 'editor.status.saved')
  guest.typing = false
  guest.emit({ type: 'cell-edit', editing: false })
  guest.emit({ type: 'modified' })
  await new Promise(r => setTimeout(r, 20))
  vm._dirtySince = Date.now() - 20000
  await vm.autoSave()
  assert.equal(guest.exports, 2)
  assert.equal(vm.dirty, false)
  assert.equal(vm.calcCellEditing, false)
  assert.equal(vm.saveStateText, 'editor.status.saved')
})

test('2825 r4: autosave upload with delayed cell-edit stays unsaved and saves after Enter', async () => {
  const guest = cellCommit()
  guest.typing = false
  let uploadStarted
  let releaseUpload
  const started = new Promise(r => { uploadStarted = r })
  const released = new Promise(r => { releaseUpload = r })
  const vm = makeVm(guest, {
    docKind: 'calc',
    dirty: true,
    _dirtySince: Date.now() - 20000,
    savedThisSession: true,
    uploadBytes: async () => { uploadStarted(); await released },
  })
  const listeners = attachEditorMainInput(vm)
  const saving = vm.autoSave()
  await started
  listeners.keydown({ isTrusted: true })
  await new Promise(r => setTimeout(r, 20))
  releaseUpload()
  await saving
  assert.equal(vm.dirty, true, 'keyboard input arrived during the upload, before its cell-edit report')
  assert.notEqual(vm.saveStateText, 'editor.status.saved')
  guest.typing = true
  guest.emit({ type: 'cell-edit', editing: true })
  await new Promise(r => setTimeout(r, 20))
  assert.equal(vm.calcCellEditing, true)
  assert.notEqual(vm.saveStateText, 'editor.status.saved')
  guest.typing = false
  guest.emit({ type: 'cell-edit', editing: false })
  guest.emit({ type: 'modified' })
  await new Promise(r => setTimeout(r, 20))
  vm._dirtySince = Date.now() - 20000
  await vm.autoSave()
  assert.equal(guest.exports, 2)
  assert.equal(vm.dirty, false)
  assert.equal(vm.calcCellEditing, false)
  assert.equal(vm.saveStateText, 'editor.status.saved')
})

test('2825 r4: Cmd+S upload with delayed cell-edit stays unsaved and saves after Enter', async () => {
  const guest = cellCommit()
  guest.typing = false
  let uploadStarted
  let releaseUpload
  const started = new Promise(r => { uploadStarted = r })
  const released = new Promise(r => { releaseUpload = r })
  const vm = makeVm(guest, {
    docKind: 'calc',
    dirty: true,
    savedThisSession: true,
    uploadBytes: async () => { uploadStarted(); await released },
  })
  const saving = vm.retrySave({ commitCell: true })
  await started
  vm.__emit({ type: 'user-input' })
  await new Promise(r => setTimeout(r, 20))
  releaseUpload()
  assert.equal(await saving, true)
  assert.notEqual(vm.saveStateText, 'editor.status.saved')
  guest.typing = true
  guest.emit({ type: 'cell-edit', editing: true })
  await new Promise(r => setTimeout(r, 20))
  assert.equal(vm.calcCellEditing, true)
  assert.notEqual(vm.saveStateText, 'editor.status.saved')
  guest.typing = false
  guest.emit({ type: 'cell-edit', editing: false })
  guest.emit({ type: 'modified' })
  await new Promise(r => setTimeout(r, 20))
  vm._dirtySince = Date.now() - 20000
  await vm.autoSave()
  assert.equal(guest.exports, 2)
  assert.equal(vm.dirty, false)
  assert.equal(vm.calcCellEditing, false)
  assert.equal(vm.saveStateText, 'editor.status.saved')
})

test('2825 r4: Enter during a dirty final pending upload restores autosave after Keep Editing', async () => {
  const guest = cellCommit({ commitFails: true })
  let uploadStarted
  let releaseUpload
  let scheduled = 0
  const started = new Promise(r => { uploadStarted = r })
  const released = new Promise(r => { releaseUpload = r })
  const vm = makeVm(guest, {
    docKind: 'calc',
    savedThisSession: true,
    uploadBytes: async () => { uploadStarted(); await released },
    scheduleAutoSave: () => { if (!vm._flushPromise) scheduled++ },
  })
  Object.defineProperty(vm, 'isError', { get: () => vm.statusKey.endsWith('Failed') })
  vm.__emit({ type: 'cell-edit', editing: true })
  vm.__emit({ type: 'input-committed' })
  await new Promise(r => setTimeout(r, 20))
  scheduled = 0
  const src = readFileSync(new URL('../../src/pages/project-overview/fileOpenTabs.js', import.meta.url), 'utf8')
    .replace(/^\s*import[\s\S]*?from\s*'[^']*'\s*$/gm, '').replace('export const fileOpenTabsMethods = {', 'return {')
  const modals = []
  const methods = new Function(...Object.keys(barriers), 'uni', 'activityTracker', src)(...Object.values(barriers),
    { showModal: o => { modals.push(o); o.success({ confirm: false }) }, showToast() {} }, { stopActivity() {} })
  const host = { leftFiles: [{ id: 7 }], rightFiles: [], activeFileIdLeft: 7, pdfKeepAliveKeys: [], _libreRefs: { 'left:7': vm },
    useLibreEditor: () => true, isBrowserTab: () => false, $t: k => k, lastActiveIdsByMode: { left: {} }, saveActiveIdsByMode() {} }
  host.evictPdfKeepAlive = methods.evictPdfKeepAlive.bind(host)
  const closing = methods.closeFile.call(host, 7, 'left')
  await started
  guest.typing = false
  guest.emit({ type: 'cell-edit', editing: false })
  guest.emit({ type: 'modified' })
  await new Promise(r => setTimeout(r, 20))
  releaseUpload()
  await closing
  assert.equal(host.leftFiles.length, 1)
  assert.equal(modals.length, 1, 'Keep Editing still asks before discard')
  assert.equal(vm.dirty, true)
  assert.equal(!!vm._calcCellEditLive, false)
  assert.equal(vm.calcCellEditing, false)
  assert.equal(vm.latestUnsaved, true)
  assert.equal(scheduled, 1, 'the committed cell gets an autosave after the final flush settles')
})

// ---- dev-board#3203: letters typed behind a click the engine has not confirmed wait in the editor page. The real queue
// and the real settle step of editor-main.js; the engine is one port that answers in order.
const pageSource = readFileSync(process.env.EDITOR_MAIN_SOURCE || new URL('../../src/zetaoffice/editor-main.js', import.meta.url), 'utf8')
const settleStep = new Function('overlay', 'inputOrder', 'ask', 'return async (action, params) => {' + pageSource.split('const runCommand = async (action, params, callOpts) => {')[1].split("    if (action === 'load_document'")[0] + '  return ask(action, params) }')
const wait = ms => new Promise(r => setTimeout(r, ms))
// late: the click reaches the engine that long after it was made; busy: the engine answers nothing for that long
for (const [name, { late = 0, busy = 0, opts, saved }] of Object.entries({
  'confirmed, closing': { opts: { final: true }, saved: true },
  'click 600 ms late, closing': { late: 600, opts: { final: true }, saved: true },
  'click 600 ms late, saving': { late: 600, opts: { timeoutMs: 10000 }, saved: true },
  'click 600 ms late, saving with earlier changes': { late: 600, opts: { timeoutMs: 10000 }, saved: true, dirty: true },
  'engine busy 800 ms, closing': { busy: 800, opts: { final: true }, saved: true },
  'engine busy 800 ms, saving': { busy: 800, opts: { timeoutMs: 10000 }, saved: true },
  'the click never comes, closing': { late: 1e9, opts: { final: true }, saved: false },
  'the click never comes, saving': { late: 1e9, opts: { timeoutMs: 10000 }, saved: false },
})) test('typed behind a click, ' + name + ': in the file, or the file stays open', async () => {
  const { createInputOrder } = await import('../../src/composables/zetaOfficeInputOrder.js')
  const on = {}, win = { addEventListener: (t, f) => { (on[t] ||= []).push(f) }, removeEventListener() {} }
  const canvas = { ownerDocument: { defaultView: win }, addEventListener: (t, f) => { (on[t] ||= []).push(f) }, removeEventListener() {} }
  const mouse = type => { for (const f of on[type] || []) f({ type, target: canvas, isTrusted: true, button: 0, buttons: 1, clientX: 5, clientY: 5, detail: 1, timeStamp: performance.now(), preventDefault() {}, stopImmediatePropagation() {} }) }
  let port = Promise.resolve(), text = '', inFile = null, changed = false, clicks = 0, emit
  const engine = (action, p = {}) => (port = port.then(async () => {
    await wait(2)
    if (action === 'get_click_seen') return { success: true, count: clicks, missing: p.count > clicks ? 1 : 0, selected: false }
    if (action === 'insert_at_cursor') { text += p.text; changed = true; emit({ type: 'modified' }); return { success: true } }
    if (action === 'get_doc_kind') return { success: true, kind: 'writer', settled: true, changed }
    if (action === 'export_document') { inFile = text; changed = false; return { success: true, bytes: [1] } }
    return { success: true }
  }))
  const order = createInputOrder({ canvas, clickSeen: (count, points) => engine('get_click_seen', { count, points }), onWaiting: w => emit({ type: 'input-waiting', ...w }), onRefused: t => emit({ type: 'input-error', code: 'INPUT_NOT_TAKEN', refused: true, text: t }) })
  const run = settleStep({ typedIn: async () => {} }, order, engine)
  const vm = makeVm(async (msg, em) => { em(result(msg, await run(msg.action, msg.params))) }, { file: { id: 7, name: 'a.docx' }, docKind: 'writer', canWrite: true })
  emit = vm.__emit
  if (busy) port = wait(busy)
  mouse('mousedown'); mouse('mouseup'); const timer = setTimeout(() => { clicks = 1 }, late)
  await wait(late || busy ? 20 : 60)
  for (const c of 'abc') { order.run(() => engine('insert_at_cursor', { text: c }), { action: 'insert_at_cursor', text: c }); await wait(5) }
  const done = await vm.flushSave(opts)
  if (saved) assert.deepEqual([done, inFile], [true, 'abc'])
  else { assert.equal(done, false, 'not reported as saved'); assert.equal(inFile, null) }
  clearTimeout(timer); order.destroy()
})
