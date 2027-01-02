// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#3178: the engine stopped answering without a crash signal. The bar said "not saved" for minutes, the file
// could not be closed and quitting was cancelled. Rule: it is noticed and recovered like a crash; an engine that is
// working on a long file is left alone. The real component methods, a fake engine behind the real relay.
import * as barriers from '../../src/utils/checkpointSaveBarrier.js'
import { observeLocalContentBackend } from '../../src/utils/localContentProtocol.js'
import { createRelayExecutor } from '../../src/composables/zetaOfficeRelay.js'
import { exportHasLatestInput } from '../../src/utils/savedInputCheck.js'
import * as loadFailure from '../../src/utils/editorLoadFailure.js'
import * as typing from '../../src/utils/unsavedTyping.js'
const { createTypingLedger } = typing
import { test, after } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
const watch = await import('../../src/utils/engineWatch.js').catch(() => ({}))

const source = readFileSync(new URL('../../src/components/LibreOfficeEditor.vue', import.meta.url), 'utf8')
const body = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>'))
  .replace(/^import OfficeNavigation .*$/m, 'const OfficeNavigation = {}')
  .replace(/^import .*$/gm, '').replace(/export default \{/, 'return {')
const mounted = []
after(() => { for (const vm of mounted) vm.executor?.dispose() }) // a command left unanswered keeps its own timer for minutes
let clock = 0, late
const at = () => clock
const scope = { ...barriers, ...loadFailure, ...watch, createEngineWatch: () => watch.createEngineWatch({ now: at }), observeLocalContentBackend, exportHasLatestInput, createTypingLedger, createRelayExecutor: o => { late = o.onLateResult; return createRelayExecutor(o) },
  EDITOR_NO_WEBGL: 'EDITOR_NO_WEBGL', ReviewPanel: null, EditorToolbar: null, EvidenceStaleBar: null, getFileWriteUrl: id => '/upload/' + id,
  stampApplication: async b => b, documentStampApplication: async () => null, confirmOfficeDraft: async () => true,
  uni: { $emit() {}, showToast() {} }, host: { zetaoffice: { getEditor: async () => { if (scope.failMount) throw new Error('no page'); return {} } } } }
const options = new Function(...Object.keys(scope), body)(...Object.values(scope))

const settle = (ms = 5) => new Promise(r => setTimeout(r, ms))
function editor(answer = () => ({ success: true }), extra = {}) {
  const vm = { ready: true, file: { id: 7, name: 'a.docx', fileType: 'docx', fileSize: 9 }, projectId: 1, active: true, canWrite: true, docKind: 'writer', statusKey: 'ready',
    dirty: false, saving: false, engineNotice: '', chromeInitialized: true, engineLoss: null, stuck: false, bootPct: 0, bootCap: 0, bootStageKey: '', dlLoaded: 0,
    gone: [], remounts: 0, asked: [], $emit() {}, $t: k => k, $refs: {} }
  for (const [k, fn] of Object.entries(options.methods)) vm[k] = fn.bind(vm)
  for (const k of ['isError', 'openFailed', 'readFailed']) if (options.computed[k]) Object.defineProperty(vm, k, { get: () => options.computed[k].call(vm) })
  const subs = new Set()
  const transport = { subscribe: fn => { subs.add(fn); return () => subs.delete(fn) },
    send: msg => { if (msg.type !== 'exec') return; vm.asked.push(msg.action); const r = answer(msg, vm); if (r !== undefined) setTimeout(() => vm.say({ type: 'result', reqId: msg.reqId, result: r }), 0) } }
  vm.transport = transport
  vm.say = m => { for (const s of [...subs]) s({ __lo: 'lo-relay', ...m }) }
  Object.assign(vm, { log: [], appendLog(m) { vm.log.push(m) }, scheduleAutoSave() {}, announceDocActivity() {}, probeTyping: async () => {} }, extra)
  mounted.push(vm)
  vm.wireExecutor(transport, 'test'); vm.statusKey = 'ready'; vm.late = late
  vm.subscribeHostEvents(transport)
  const gone = vm.onGuestProcessGone
  if (!extra.realRecovery) vm.onGuestProcessGone = async reason => { vm.gone.push(reason); vm.ready = false }
  else vm.onGuestProcessGone = async (reason, how) => { vm.gone.push(reason); await gone(reason, how) }
  return vm
}
// lets s seconds pass the way they do in the app: a look every second
async function pass(vm, s, each = () => {}) {
  for (let i = 0; i < s; i++) { clock += 1000; vm.watchEngine(); await settle(1); await each(i) }
}
const key = vm => vm.say({ type: 'user-input', edit: true })
const guestTimedOut = { success: false, code: 'EDITOR_RESULT_TIMEOUT', outcomeUnknown: true }

test('a key is typed and the engine never answers again: noticed once, after five minutes, not before', async () => {
  const vm = editor(() => undefined)
  key(vm)
  await pass(vm, 295)
  assert.deepEqual(vm.gone, [])
  await pass(vm, 60)
  assert.equal(vm.gone.length, 1)
})

test('the page saying "timed out" is not the engine answering', async () => {
  const vm = editor(() => guestTimedOut)
  key(vm)
  await pass(vm, 310)
  assert.equal(vm.gone.length, 1)
})

// Found in the real engine: the relay gives up on a question, and the page's own "timed out" for it comes in after that.
test('the page saying "timed out" late is not a sign of life either', async () => {
  const vm = editor(() => undefined, { _fileWorkMs: 2000 })
  key(vm)
  vm.executor.executeCommand('export_document', {})
  await pass(vm, 310, async i => {
    vm.late('get_ui_state', guestTimedOut)
  })
  assert.equal(vm.gone.length, 1)
})

// What a command in hand buys shows in the question before closing; the five minutes are longer than nearly all of them.
test('a small question on a stopped engine does not buy it three minutes', async () => {
  for (const action of ['get_selection', 'get_cursor_context', 'get_formatting']) {
    const vm = editor(() => undefined, { _fileWorkMs: 2000 })
    key(vm)
    vm.executor.executeCommand(action, {})
    await pass(vm, 25)
    assert.equal(vm.engineSilentForClose(), true, action)
  }
})

test('reading the whole text: the full time at first, then by how long it took on this file', async () => {
  let stopped = true
  const first = editor(() => undefined)
  first.executor.executeCommand('get_document_text', {})
  await pass(first, 115)
  assert.equal(first.engineSilentForClose(), false)
  const vm = editor(() => stopped ? undefined : { success: true, text: 'a' }, { _fileWorkMs: 2000 })
  stopped = false
  await vm.executor.executeCommand('get_document_text', {})
  stopped = true
  vm.executor.executeCommand('get_document_text', {})
  await pass(vm, 25)
  assert.equal(vm.engineSilentForClose(), true)
})

test('a long command that was answered leaves no long wait to what was asked after it', async () => {
  const vm = editor(msg => msg.action === 'sheet_sort_range' ? { success: true } : undefined, { _fileWorkMs: 2000 })
  const done = vm.executor.executeCommand('sheet_sort_range', {})
  key(vm)
  await done
  await pass(vm, 25)
  assert.equal(vm.engineSilentForClose(), true)
})

test('an engine that answers is left alone, and an idle one is not even asked', async () => {
  const vm = editor()
  await pass(vm, 600)
  assert.deepEqual(vm.asked, [])
  key(vm)
  await pass(vm, 600)
  assert.deepEqual(vm.gone, [])
  assert.ok(vm.asked.length <= 2, 'asked ' + vm.asked.length)
})

test('one question is on its way at a time', async () => {
  const vm = editor(() => undefined)
  key(vm)
  await pass(vm, 50)
  assert.equal(vm.asked.length, 1)
})

test('a key typed after a command was sent is not covered by its answer', async () => {
  let reply
  const vm = editor((msg, v) => { if (msg.action !== 'list_styles') return undefined; reply = () => v.say({ type: 'result', reqId: msg.reqId, result: { success: true } }) })
  vm.executor.executeCommand('list_styles', {})
  key(vm); reply()
  await pass(vm, 310)
  assert.equal(vm.gone.length, 1)
})

test('working signs keep it alive: progress, reported changes', async () => {
  for (const sign of [{ type: 'progress', reqId: 'x', done: 1, total: 9 }, { type: 'modified' }]) {
    const vm = editor(() => undefined)
    key(vm)
    await pass(vm, 400, () => vm.say(sign))
    assert.deepEqual(vm.gone, [], sign.type)
  }
})

test('keys pressed on a stopped engine: the page still reports the caret, and that hides nothing', async () => {
  const vm = editor(() => undefined)
  await pass(vm, 310, () => { key(vm); vm.say({ type: 'selection' }) })
  assert.equal(vm.gone.length, 1)
})

test('the question before closing says when the file on disk was saved, and that words may be missing', () => {
  const vm = editor()
  assert.equal(vm.unsavedCloseDetail(), 'editor.engineReopenDisk editor.engineWordsUnsure')
  Object.assign(vm, { _savedContentAt: 5, dirty: true })
  assert.equal(vm.unsavedCloseDetail(), 'editor.engineReopenAt')
})

test('a long command may use its whole budget and more; then it counts as stopped', async () => {
  const vm = editor(() => undefined)
  vm.executor.executeCommand('compare_docx_files', {})
  await pass(vm, 355)
  assert.deepEqual(vm.gone, [])
  await pass(vm, 10)
  assert.equal(vm.gone.length, 1)
})

test('a file that is slow to open or export is given in proportion', async () => {
  {
    const vm = editor(() => undefined, { _fileWorkMs: 80000 })
    key(vm)
    await pass(vm, 315)
    assert.deepEqual(vm.gone, [])
    await pass(vm, 10)
    assert.equal(vm.gone.length, 1)
  }
})

// Measured: typing right after opening a contract full of changes, while the page reads the whole text for the writing
// aids. The host does not see those reads, only that the engine was silent for 42 seconds and then answered.
test('once silent for a while and then answering: from then on this file is given four times that', async () => {
  let up = false
  const vm = editor(() => (up ? { success: true } : undefined))
  key(vm)
  await pass(vm, 100) // asked after two, so 98 seconds without an answer
  up = true
  vm.say({ type: 'modified' }); vm._engineAsked = false
  await vm.executor.executeCommand('get_ui_state', {}, { background: true })
  up = false
  key(vm)
  await pass(vm, 385)
  assert.deepEqual(vm.gone, [])
  await pass(vm, 10)
  assert.equal(vm.gone.length, 1)
})

// An arrow key or a click has no answer of its own. The time until something is asked is the user reading, not this
// file keeping the engine busy; it used to count, and closing a one-page file then waited 40 to 70 seconds.
const closesAt = async vm => { key(vm); for (let s = 1; s <= 120; s++) { clock += 1000; vm._engineWatch.tick(); if (vm.engineSilentForClose()) return s } }
const arrow = vm => vm.say({ type: 'user-input' })
test('an arrow key, then reading: the time before the question is not the time this file takes', async () => {
  for (const wait of [1000, 1480, 30000]) { // on time; a slowed-down page; a computer that slept
    let up = true
    const vm = editor(() => (up ? { success: true } : undefined), { _fileWorkMs: 1000 })
    for (let i = 0; i < 3; i++) {
      arrow(vm); clock += 980; vm.watchEngine(); clock += wait; vm.watchEngine(); await settle()
      await pass(vm, 10)
    }
    assert.ok(vm.asked.length >= 3, 'asked ' + vm.asked)
    arrow(vm); vm.watchEngine()
    assert.equal(vm._fileWorkMs, 1000)
    up = false
    assert.equal(await closesAt(vm), 20)
  }
})
test('an arrow key, two seconds of reading, then a letter or a command answered at once: not counted either', async () => {
  for (const next of [vm => { key(vm); vm.say({ type: 'modified' }) }, vm => vm.executor.executeCommand('get_selection', {})]) {
    const vm = editor(undefined, { _fileWorkMs: 1000 })
    arrow(vm); clock += 1000; vm.watchEngine(); clock += 900; vm._engineWatch.tick()
    await next(vm); await settle()
    arrow(vm); vm.watchEngine()
    assert.equal(vm._fileWorkMs, 1000)
  }
})
test('a question nobody answered, then a sign of life: reading after that is not counted', async () => {
  let reply = guestTimedOut
  const vm = editor(() => reply, { _fileWorkMs: 1000 })
  arrow(vm); await pass(vm, 2)
  vm.say({ type: 'modified' }); reply = { success: true }
  arrow(vm); await pass(vm, 15)
  arrow(vm); vm.watchEngine()
  assert.equal(vm._fileWorkMs, 1000)
})
test('a key pressed just before the look is not a second of silence', async () => {
  const vm = editor(() => undefined)
  clock += 900; arrow(vm); clock += 100; vm.watchEngine()
  assert.equal(vm._engineWatch.silentMs(), 100)
})

test('autosave waiting on a stopped engine does not hide it once an export was timed', async () => {
  const vm = editor(() => undefined, { _fileWorkMs: 900 })
  vm.executor.executeCommand('export_document', {})
  await pass(vm, 25)
  assert.equal(vm.engineSilentForClose(), true)
  await pass(vm, 285)
  assert.equal(vm.gone.length, 1)
})

test('only an answered load or export tells how slow the file is', async () => {
  let ok = false
  const vm = editor(() => ok ? { success: true } : guestTimedOut)
  const real = Date.now; let t = real(); Date.now = () => t
  try {
    for (const [answered, want] of [[false, 0], [true, 7000]]) {
      ok = answered
      const p = vm.executor.executeCommand('export_document', {}); t += 7000; await p
      assert.equal(vm._fileWorkMs || 0, want)
    }
  } finally { Date.now = real }
})

test('opening again after a stop is given longer than a first opening, and the second try longer still', () => {
  const { reopenBudgetMs, loadBudgetMs } = loadFailure
  assert.equal(reopenBudgetMs(9000, 0), loadBudgetMs(9000))
  assert.equal(reopenBudgetMs(9000, 0, true), 90000)
  assert.equal(reopenBudgetMs(9000, 20000), 80000)
  assert.equal(reopenBudgetMs(9e6, 20000, true), 180000)
})

test('the computer slept: the night does not count', async () => {
  const vm = editor(() => undefined)
  key(vm)
  await pass(vm, 10)
  clock += 8 * 3600e3
  await pass(vm, 20)
  assert.deepEqual(vm.gone, [])
})

test('not watched while the file is still opening, failed to open, or runs in the native window', async () => {
  for (const o of [{ ready: false }, { docLoadFailed: true }, { _nativeSurface: {} }]) {
    const vm = editor(() => undefined, o)
    key(vm)
    await pass(vm, 310)
    assert.deepEqual(vm.gone, [], JSON.stringify(o))
  }
})

test('noticed: same as a crash, and says the last words may be missing', async () => {
  const vm = editor(() => undefined, { realRecovery: true, remountEditor: async () => { vm.remounts++; vm.ready = false } })
  key(vm)
  await pass(vm, 310)
  assert.equal(vm.remounts, 1)
  assert.equal(vm.engineLoss.unsure, true)
})

test('reopening stops moving: started again once by itself, then left to the user', async () => {
  const real = Date.now
  let t = real()
  Date.now = () => t
  try {
    const vm = editor(() => undefined, { ready: false, statusKey: 'loadingDoc', engineLoss: { unsaved: false, unsure: true, at: 0 }, remountEditor: async () => { vm.remounts++; vm._stageChangedAt = t } })
    vm._stageChangedAt = t
    const look = async s => { for (let i = 0; i < s; i += 5) { t += 5000; vm.watchEngine(); await settle() } }
    await look(55); assert.equal(vm.remounts, 0)
    vm.dlLoaded = 5; await look(55); assert.equal(vm.remounts, 0, 'the file is still coming in')
    await look(10); assert.equal(vm.remounts, 1)
    await look(600); assert.equal(vm.remounts, 1)
  } finally { Date.now = real }
})

test('reopening fails outright: tried once more, then the panel', async () => {
  const vm = editor(() => undefined, { ready: false, statusKey: 'booting', engineLoss: { unsaved: true, unsure: false, at: 0 }, remountEditor: async () => { vm.remounts++; vm.statusKey = 'booting' } })
  vm._endpointUp = false
  vm.onBootFailed('no engine')
  assert.equal(vm.remounts, 1)
  assert.notEqual(vm.statusKey, 'bootFailed')
  vm.onBootFailed('no engine')
  assert.equal(vm.remounts, 1)
  assert.equal(vm.statusKey, 'bootFailed')
  assert.equal(vm.stuck, true)
})

test('a first opening that fails is not retried by itself', async () => {
  const vm = editor(() => undefined, { ready: false, statusKey: 'booting', remountEditor: async () => { vm.remounts++ } })
  vm._endpointUp = false
  vm.onBootFailed('no engine')
  assert.equal(vm.remounts, 0)
  assert.equal(vm.statusKey, 'bootFailed')
})

test('closing: a stopped engine is asked about in twenty seconds, a slow file later, a healthy one not at all', async () => {
  const silentAfter = async (extra, s) => { const vm = editor(() => undefined, extra); key(vm); await pass(vm, s); return !!vm.engineSilentForClose() }
  assert.equal(await silentAfter({}, 15), false)
  assert.equal(await silentAfter({}, 20), true)
  assert.equal(await silentAfter({ _fileWorkMs: 9000 }, 30), false)
  assert.equal(await silentAfter({ _fileWorkMs: 9000 }, 40), true)
  const vm = editor()
  key(vm); await pass(vm, 60)
  assert.equal(!!vm.engineSilentForClose(), false)
})

test('saveWithin: the result when it comes, a stop when the engine is silent or the time is up', async () => {
  const { saveWithin } = watch
  assert.deepEqual(await saveWithin({ flushSave: async () => true }, {}), { saved: true, failed: false, timedOut: false })
  assert.deepEqual(await saveWithin({ flushSave: async () => false }, {}), { saved: false, failed: false, timedOut: false })
  assert.deepEqual(await saveWithin({ flushSave: async () => { throw new Error('x') } }, {}), { saved: false, failed: true, timedOut: false })
  const hang = () => new Promise(() => {})
  assert.equal((await saveWithin({ flushSave: hang }, {}, { maxMs: 20 })).timedOut, true)
  let silent = false; setTimeout(() => { silent = true }, 20)
  assert.equal((await saveWithin({ flushSave: hang, engineSilentForClose: () => silent }, {}, { pollMs: 5 })).timedOut, true)
})

// Found in the real engine: 1092 keys in 125 seconds, not one autosave. Past the 15 s limit every key set the timer
// again to 200 ms, and keys closer together than that kept putting it off.
test('typing without a pause: the file is exported and sent when the limit is reached', async t => {
  t.mock.timers.enable({ apis: ['setTimeout', 'Date'], now: 1e6 })
  for (const [lastExportMs, gapMs, most] of [[100, 115, 20], [100, 30, 20], [500, 115, 25], [1473, 115, 65]]) {
    const sent = []
    const started = Date.now()
    const vm = editor(undefined, { scheduleAutoSave: undefined, _lastExportMs: lastExportMs })
    vm.scheduleAutoSave = options.methods.scheduleAutoSave.bind(vm)
    vm.saveDocument = async () => { sent.push((Date.now() - started) / 1000); return true }
    for (let ms = 0; ms < 130000; ms += gapMs) {
      vm.onDocModified()
      t.mock.timers.tick(gapMs)
      await null; await null; await null
    }
    assert.ok(sent.length >= 2 && sent[0] <= most, `export ${lastExportMs} ms, a key every ${gapMs} ms: saved at ${sent}`)
    for (let i = 1; i < sent.length; i++) assert.ok(sent[i] - sent[i - 1] >= Math.min(10, lastExportMs / 25), 'not more often than the limit: ' + sent)
  }
})

// The text on the panel and on the strip above the preview. "The network or a firewall may be blocking the engine
// files" is only for files that did not arrive.
test('the engine stops while starting: no word about the network; a file that did not arrive: said', () => {
  const start = (msg, engineLoss = null) => {
    const vm = editor(() => undefined, { ready: false, statusKey: 'booting', engineLoss, _lossRetried: true })
    vm._endpointUp = false
    vm.say(msg)
    return options.computed.bootFailText.call(vm)
  }
  for (const loss of [null, { unsaved: false, unsure: true, at: 0 }]) {
    assert.equal(start({ type: 'engine-failed' }, loss), 'editor.status.bootFailed')
    assert.equal(start({ type: 'boot-failed', message: 'uno_main rejected: x' }, loss), 'editor.status.bootFailed')
    assert.equal(start({ type: 'engine-failed', resource: true }, loss), 'editor.bootFailedHint')
    assert.equal(start({ type: 'boot-failed', message: 'failed to load soffice.js from /lowa/', resource: true }, loss), 'editor.bootFailedHint')
  }
  assert.equal(source.includes("$t('editor.bootFailedHint', { reason: bootFailReason })"), false, 'the template shows bootFailText')
  assert.equal(source.split('{{ bootFailText }}').length, 3)
})

// dev-board#3178: words may be missing and the user has not had it on screen yet. Whoever closes the editor asks.
const loss = { unsaved: false, unsure: true, copyName: '', at: 0, since: 0, slow: false }
const look = vm => { const now = options.computed.lossOnScreen.call(vm); if (now) options.watch.lossOnScreen.call(vm, now) }
test('words that may be missing: untold from the stop until it is on screen in front of the user', async () => {
  const vm = editor(() => ({ success: true }), { realRecovery: true, dirty: false, remountEditor: async () => {}, currentRevisionView: () => null, loadingOverlayVisible: true })
  vm.noteTyping(); clearTimeout(vm._typingProbeTimer)
  await vm.onGuestProcessGone('gone')
  vm.ready = false; vm.engineLossText = ''; look(vm)
  assert.match(vm.untoldLoss(), /editor\.engineReopenDisk.*editor\.engineWordsUnsure/, 'the first seconds of opening again')
  vm.active = false; vm.ready = true
  await vm.afterEngineRenewed()
  vm.loadingOverlayVisible = false; look(vm)
  assert.match(vm.untoldLoss(), /editor\.engineWordsUnsure/, 'recovered behind another tab')
  vm.active = true; look(vm)
  assert.equal(vm.untoldLoss(), '')
})
test('nothing missing: nothing to tell', async () => {
  const vm = editor(() => ({ success: true }), { realRecovery: true, dirty: false, remountEditor: async () => {}, currentRevisionView: () => null })
  await vm.onGuestProcessGone('gone')
  assert.equal(vm.untoldLoss(), '')
})
test('a second stop is told again, with what the first one lost', async () => {
  const vm = editor(() => ({ success: true }), { realRecovery: true, dirty: true, remountEditor: async () => {}, currentRevisionView: () => null })
  await vm.onGuestProcessGone('gone')
  vm.lossTold()
  assert.equal(vm.untoldLoss(), '')
  await vm.onGuestProcessGone('gone again')
  assert.match(vm.untoldLoss(), /editor\.engineUnsavedLost/)
})

// dev-board#3178: a stuck engine, and for a minute the bar went on saying "saved" while nothing typed arrived. Three
// seconds without an answer: not "saved". Ten: told to stop. That goes when the words are in the file, not before.
const SHOWN = ['saveStateText', 'localContentSaveText', 'loadingOverlayVisible']
function typist(answer, extra = {}) {
  const vm = editor(answer, { savedThisSession: true, inputError: '', noticeWordsGone: false, scheduleAnchorCheck() {}, scheduleProvenanceReload() {}, noteViewPosition() {}, scheduleEngineHeapCheck() {},
    currentRevisionView: () => null, recentLostInputNotice: () => null, $t: (k, p) => k + (p ? JSON.stringify(p) : ''), probeTyping: undefined, ...extra })
  vm.probeTyping = options.methods.probeTyping.bind(vm)
  for (const k of SHOWN) Object.defineProperty(vm, k, { get: () => options.computed[k].call(vm) })
  vm.type = (text, characters = 1) => { for (const c of text) { vm.say({ type: 'user-input', edit: true, characters }); clearTimeout(vm._typingProbeTimer) } }
  return vm
}
const bar = vm => vm.saveStateText.replace('editor.status.', '')
test('the engine stops: "saved" goes after three seconds, after ten the user is told; slow only: it goes by itself once the words are saved', async () => {
  let up = false
  const vm = typist(() => (up ? { success: true } : undefined))
  assert.equal(bar(vm), 'saved')
  vm.type('a')
  await pass(vm, 2); assert.equal(bar(vm), 'pendingSave')
  await pass(vm, 1); assert.equal(bar(vm), 'processing'); assert.equal(!!vm.engineSilent, false)
  await pass(vm, 6); assert.equal(bar(vm), 'processing'); assert.equal(!!vm.engineSilent, false)
  await pass(vm, 1); assert.equal(bar(vm), 'notResponding'); assert.equal(vm.engineSilent, true)
  up = true
  const seq = vm._typing.seq()
  vm.say({ type: 'modified' }); vm._engineAsked = false; vm.dirty = true
  await pass(vm, 3)
  assert.equal(vm.engineSilent, true, 'applied, not saved yet'); assert.equal(bar(vm), 'pendingSave')
  vm.dirty = false; vm.saving = true; await pass(vm, 1)
  assert.equal(vm.engineSilent, true); assert.equal(bar(vm), 'saving')
  vm.saving = false; vm._typing.confirm(seq); vm.noteTypedNotSaved(); await pass(vm, 1)
  assert.equal(vm.engineSilent, false); assert.equal(bar(vm), 'saved')
})
// Measured on a 150-page contract with 4200 changes: three minutes without an answer, then everything arrived. Opening it
// again at one minute lost the words (0.99.0 had no such rule).
test('three minutes without an answer, then it comes back: not opened again, the words are saved, and both sentences go together', async () => {
  let up = false
  const vm = typist(() => (up ? { success: true } : undefined), { realRecovery: true, remountEditor: async () => { vm.remounts++; vm.ready = false } })
  const told = () => options.computed.engineSilentText.call(vm)
  vm.type('abcde')
  await pass(vm, 58); assert.equal(vm.engineSilent, true); assert.equal(told(), 'editor.engineSilent')
  await pass(vm, 3); assert.equal(told(), 'editor.engineSilent editor.engineSilentClose')
  await pass(vm, 119); assert.equal(vm.remounts, 0); assert.equal(bar(vm), 'notResponding')
  up = true
  const seq = vm._typing.seq()
  vm.say({ type: 'modified' }); vm._engineAsked = false; vm.dirty = true
  await pass(vm, 3); assert.equal(told(), 'editor.engineSilent editor.engineSilentClose', 'not saved yet')
  vm.dirty = false; vm._typing.confirm(seq); vm.noteTypedNotSaved(); await pass(vm, 1)
  assert.equal(vm.engineSilent, false); assert.equal(vm.engineSilentLong, false); assert.equal(bar(vm), 'saved')
  assert.equal(vm.remounts, 0); assert.equal(vm.engineNotice, '')
  // from then on this file is known to be slow; the user is still told within a minute, not after twice three minutes
  up = false; vm._engineAsked = false; vm.type('f'); await pass(vm, 61)
  assert.equal(vm.engineSilent, true)
})
test('it never comes back: opened again at five minutes, and what may be missing is said', async () => {
  const vm = typist(() => undefined, { realRecovery: true, saving: true, remountEditor: async () => { vm.remounts++; vm.ready = false } })
  vm.type('abc') // a save was on its way: nobody can say whether the words are in it
  await pass(vm, 298); assert.equal(vm.remounts, 0)
  await pass(vm, 4); assert.equal(vm.remounts, 1); assert.equal(vm.engineSilentLong, false)
  vm.saving = false; vm.ready = true; vm.statusKey = 'ready'
  await vm.afterEngineRenewed()
  assert.match(vm.engineNotice, /editor\.engineWordsUnsure/)
})
test('the engine process is gone: opened again at once, no matter how long silence is waited for', async () => {
  for (const crash of ['page', 'engine']) {
    const on = {}
    const vm = typist(() => undefined, { realRecovery: true, _endpointUp: true, remountEditor: async () => { vm.remounts++; vm.ready = false } })
    vm.type('abc'); await pass(vm, 1)
    const before = clock
    if (crash === 'engine') vm.say({ type: 'engine-failed' })
    else {
      const wv = { addEventListener: (name, fn) => { on[name] = fn }, setAttribute() {}, style: {} }
      Object.assign(globalThis, { document: { createElement: () => wv }, webviewTransport: () => vm.transport })
      try { vm.createWebview({}) } finally { delete globalThis.document; delete globalThis.webviewTransport }
      vm.webviewEl = wv
      on['render-process-gone']({ details: { reason: 'crashed' } })
    }
    assert.equal(vm.remounts, 1, crash); assert.equal(clock, before, 'in the same moment')
  }
})
test('it answers again and what was typed is not in the text: the notice stays and says to check, nothing says saved', async () => {
  let up = false
  const vm = typist(msg => (!up ? undefined : msg.action === 'get_doc_kind' ? { success: true, settled: true, changed: false } : { success: true }))
  vm.type('abc'); await pass(vm, 12)
  assert.equal(vm.engineSilent, true)
  up = true; vm._engineAsked = false; vm._typingProbed = null
  await pass(vm, 6)
  assert.equal(vm.engineSilent, true); assert.equal(vm.engineWordsMissing, true); assert.equal(bar(vm), 'wordsNotSaved')
  await pass(vm, 60); assert.equal(bar(vm), 'wordsNotSaved')
})
test('opened again by itself: the notice starts with how many characters are missing, and the bar says so', async () => {
  for (const [keys, want] of [
    [vm => vm.type('mnopq'), 'engineWordsLostCount{"count":5}'],
    [vm => { vm.type('z', 0); vm.type('mnopq') }, 'engineWordsLostCount{"count":5}'], // the undo it stopped on
    [vm => { vm.type('mn'); vm.type('\b', null); vm.type('q') }, 'engineWordsLost']]) {
    const vm = typist(() => undefined, { realRecovery: true, remountEditor: async () => { vm.remounts++; vm.ready = false } })
    keys(vm); await pass(vm, 301)
    assert.equal(vm.remounts, 1)
    vm.ready = true; vm.statusKey = 'ready'
    assert.equal(bar(vm), 'wordsNotSaved', 'open again, the notice is not up yet')
    await vm.afterEngineRenewed()
    assert.ok(vm.engineNotice.startsWith('editor.' + want), vm.engineNotice)
    assert.doesNotMatch(vm.engineNotice, /engineWordsUnsure/)
    assert.equal(bar(vm), 'wordsNotSaved')
  }
})
test('it stops during the export of a save: nothing was sent yet, so the words are named as missing, not as perhaps missing', async () => {
  for (const [exporting, want] of [[{ changes: true }, true], [null, false]]) { // null: the upload was on its way
    const vm = typist(() => undefined, { realRecovery: true, remountEditor: async () => { vm.remounts++; vm.ready = false } })
    vm.type('abc'); vm.saving = true; vm._exporting = exporting
    await pass(vm, 301)
    assert.equal(vm.remounts, 1)
    vm.saving = false; vm.ready = true; vm.statusKey = 'ready'
    await vm.afterEngineRenewed()
    assert.equal(vm.engineNotice.startsWith('editor.engineWordsLostCount{"count":3}'), want, vm.engineNotice)
    assert.equal(/engineUnsavedLost/.test(vm.engineNotice), want)
    assert.equal(/engineWordsUnsure/.test(vm.engineNotice), !want)
    assert.equal(bar(vm), want ? 'wordsNotSaved' : 'noPendingChanges')
  }
})
test('a slow file, a long command in hand, a file that cannot be edited: not told that the editor does not respond', async () => {
  const slow = typist(() => undefined, { _fileWorkMs: 20000 })
  slow.type('a'); await pass(slow, 38)
  assert.equal(!!slow.engineSilent, false); assert.equal(bar(slow), 'processing')
  await pass(slow, 4); assert.equal(slow.engineSilent, true)
  const long = typist(() => undefined)
  long.executor.executeCommand('sheet_sort_range', {}); await pass(long, 60)
  assert.equal(!!long.engineSilent, false); assert.equal(bar(long), 'processing')
  const read = typist(() => undefined, { canWrite: false })
  read.say({ type: 'user-input' }); await pass(read, 30)
  assert.equal(!!read.engineSilent, false); assert.equal(!!read.engineWaiting, false)
})
test('the last save went to a copy: "saved to the copy" is not said either while the engine does not answer', async () => {
  const vm = typist(() => undefined, { dirty: true, savedCopyName: 'b.docx' })
  assert.match(bar(vm), /^savedToCopy/)
  vm.type('a'); await pass(vm, 4)
  assert.equal(bar(vm), 'pendingSave')
})
test('how many characters a key puts in', () => {
  const n = (key, o = {}) => typing.charactersOf({ key, keyCode: 0, ...o })
  for (const k of ['a', '中', ' ', '😀']) assert.equal(n(k), 1, k)
  for (const k of ['z', 'Z', 'y', 'b']) assert.equal(n(k, { metaKey: true }), 0, k)
  for (const [k, o] of [['Enter'], ['Backspace'], ['Process', { keyCode: 229 }], ['v', { ctrlKey: true }], ['a', { isComposing: true }]]) assert.equal(n(k, o), null, k)
})

// The whole page process stopped: it cannot even report its keys. The desktop shell says that there was one.
const desk = (answer, extra) => typist(answer, { webviewEl: { getWebContentsId: () => 7 }, ...extra })
test('the page itself stopped and keys are typed: not "saved" after three seconds, told after ten, a minute and five minutes as ever', async () => {
  const vm = desk(() => undefined, { realRecovery: true, remountEditor: async () => { vm.remounts++; vm.ready = false } })
  await pass(vm, 30); assert.equal(bar(vm), 'saved', 'nobody typed')
  vm.onEditorKey(7)
  await pass(vm, 2); assert.equal(bar(vm), 'saved')
  await pass(vm, 1); assert.equal(bar(vm), 'processing')
  await pass(vm, 6); assert.equal(!!vm.engineSilent, false)
  await pass(vm, 1); assert.equal(vm.engineSilent, true); assert.equal(bar(vm), 'notResponding')
  await pass(vm, 50); assert.equal(vm.engineSilentLong, true)
  await pass(vm, 238); assert.equal(vm.remounts, 0)
  await pass(vm, 4); assert.equal(vm.remounts, 1)
  vm.ready = true; vm.statusKey = 'ready'
  await vm.afterEngineRenewed()
  assert.match(vm.engineNotice, /editor\.engineWordsUnsure/); assert.notEqual(bar(vm), 'saved')
})
test('the page runs: typing for a minute shows nothing, whether or not the page reports the key', async () => {
  for (const reported of [true, false]) {
    const vm = desk(() => ({ success: true }))
    await pass(vm, 60, () => { vm.onEditorKey(7); if (reported) vm.say({ type: 'user-input' }); assert.equal(!!vm.engineSilent, false); assert.equal(!!vm.engineWaiting, false) })
    await pass(vm, 4); assert.equal(bar(vm), 'saved'); assert.equal(vm._keysUnseen, false); assert.deepEqual(vm.gone, [])
  }
})
test('a key in another editor, or before the page is there, is not a key in this one', async () => {
  const vm = desk(() => undefined)
  vm.onEditorKey(8)
  vm.webviewEl = { getWebContentsId() { throw new Error('not attached') } }; vm.onEditorKey(7)
  vm.webviewEl = null; vm.onEditorKey(7); vm.onEditorKey(undefined)
  await pass(vm, 30)
  assert.equal(bar(vm), 'saved'); assert.deepEqual(vm.asked, [])
})
test('the page goes on: its keys come in and are saved, the notice goes; they never come, and it says to check', async () => {
  for (const arrive of [true, false]) {
    let up = false
    const vm = desk(() => (up ? { success: true } : undefined))
    vm.onEditorKey(7); await pass(vm, 12); assert.equal(vm.engineSilent, true)
    up = true; vm._engineAsked = false
    await pass(vm, 1)
    if (arrive) { vm.type('a'); vm.dirty = true }
    await pass(vm, 5); assert.equal(vm.engineSilent, true)
    assert.equal(bar(vm), arrive ? 'pendingSave' : 'wordsNotSaved')
    if (!arrive) continue
    vm.dirty = false; vm._typing.confirm(vm._typing.seq()); vm.noteTypedNotSaved(); await pass(vm, 1)
    assert.equal(vm.engineSilent, false); assert.equal(bar(vm), 'saved')
  }
})
test('the page reported three characters, then stopped with more typed: it says words are missing, not "three"', async () => {
  const vm = desk(() => undefined, { realRecovery: true, remountEditor: async () => { vm.remounts++; vm.ready = false } })
  vm.type('abc'); vm.onEditorKey(7); await pass(vm, 301)
  assert.equal(vm.remounts, 1); vm.ready = true; vm.statusKey = 'ready'
  await vm.afterEngineRenewed()
  assert.ok(vm.engineNotice.startsWith('editor.engineWordsLost'), vm.engineNotice); assert.doesNotMatch(vm.engineNotice, /Count/)
})
