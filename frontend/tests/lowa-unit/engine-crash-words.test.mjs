// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#3196: the engine stopped right after a few words were typed; the file was opened again without the last
// one, the notice only named the time of the save and the bar still said "saved". The key had reached the host, but
// the engine reports a change only after it has applied it, so the host took the document for clean.
// Rule: unless the last typed words are known to be in the file, the notice says so and nothing says "saved"; when
// they are, nothing more is said. The real component methods and computeds, a fake engine behind the real relay.
import * as barriers from '../../src/utils/checkpointSaveBarrier.js'
import { observeLocalContentBackend } from '../../src/utils/localContentProtocol.js'
import { createRelayExecutor } from '../../src/composables/zetaOfficeRelay.js'
import { exportHasLatestInput } from '../../src/utils/savedInputCheck.js'
import * as loadFailure from '../../src/utils/editorLoadFailure.js'
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
const typing = await import('../../src/utils/unsavedTyping.js').catch(() => ({}))

const source = readFileSync(new URL('../../src/components/LibreOfficeEditor.vue', import.meta.url), 'utf8')
const template = source.slice(0, source.indexOf('<script>'))
const body = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>'))
  .replace(/^import OfficeNavigation .*$/m, 'const OfficeNavigation = {}')
  .replace(/^import .*$/gm, '').replace(/export default \{/, 'return {')
const scope = { ...barriers, ...loadFailure, observeLocalContentBackend, exportHasLatestInput, createTypingLedger: typing.createTypingLedger,
  ReviewPanel: null, EditorToolbar: null, EvidenceStaleBar: null, getFileWriteUrl: id => '/upload/' + id,
  stampApplication: async b => b, documentStampApplication: async () => null, confirmOfficeDraft: async () => true,
  uni: { $emit() {}, showToast() {} }, host: { zetaoffice: { getEditor: async () => ({}) } } }
const options = new Function(...Object.keys(scope), body)(...Object.values(scope))
const COMPUTED = ['saveStateText', 'saveBarQuiet', 'openFailed', 'readFailed', 'loadingOverlayVisible', 'engineLossText', 'isError', 'localContentSaveText']

const wait = ms => new Promise(r => setTimeout(r, ms))
// answer(msg) -> the engine's answer to a command, or undefined to leave it hanging
function editor(answer = () => undefined, extra = {}) {
  const vm = { ready: true, file: { id: 7, name: 'a.docx', fileType: 'docx', fileSize: 9 }, projectId: 1, active: true, canWrite: true, docKind: 'writer', statusKey: 'ready',
    dirty: false, saving: false, engineNotice: '', inputError: '', savedThisSession: false, chromeInitialized: true, engineLoss: null,
    remounts: 0, uploads: 0, $emit() {}, $t: (k, p) => k + (p ? JSON.stringify(p) : '') + '。', $refs: {} }
  for (const [k, fn] of Object.entries(options.methods)) vm[k] = fn.bind(vm)
  for (const k of COMPUTED) if (options.computed[k]) Object.defineProperty(vm, k, { get: () => options.computed[k].call(vm) })
  const subs = new Set()
  const transport = { subscribe: fn => { subs.add(fn); return () => subs.delete(fn) },
    send: msg => { if (msg.type !== 'exec') return; const r = answer(msg, vm); if (r !== undefined) setTimeout(() => vm.say({ type: 'result', reqId: msg.reqId, result: r }), 0) } }
  Object.assign(vm, { log: [], appendLog(m) { vm.log.push(m) }, scheduleAnchorCheck() {}, scheduleSlidePreviewCapture() {}, scheduleProvenanceReload() {}, countOfficeBaseline() {},
    noteViewPosition() {}, scheduleEngineHeapCheck() {}, scheduleAutoSave() {}, armSaveRetry() {}, currentRevisionView: () => null, recentLostInputNotice: () => null,
    uploadBytes: async () => { vm.uploads++ }, remountEditor: async () => { vm.remounts++; vm.ready = false; vm._endpointUp = false; vm.statusKey = 'booting' } }, extra)
  vm.say = m => { for (const s of [...subs]) s({ __lo: 'lo-relay', ...m }) }
  vm.executor = createRelayExecutor(transport)
  vm.subscribeHostEvents(transport)
  vm.stop = () => { clearTimeout(vm._typingProbeTimer); vm._typing = null }
  // the file is open again: what finishDocLoad does after a load that worked
  vm.reopened = async () => { vm.executor = createRelayExecutor(transport); vm.ready = true; vm.statusKey = 'ready'; await vm.afterEngineRenewed() }
  return vm
}
const engine = (o = {}) => msg => msg.action === 'export_document' ? { success: true, bytes: [1, 2, 3], ...o.export }
  : msg.action === 'get_doc_kind' ? { success: true, kind: 'writer', settled: true, changed: false, ...o.settle } : { success: true }
const key = (vm, edit = true) => vm.say({ type: 'user-input', ...(edit ? { edit: true } : {}) })
// types a word the engine reports, and saves it
async function typedAndSaved(vm) { key(vm); vm.say({ type: 'modified' }); await vm.autoSaveNow() }
function ready(answer = engine(), extra) {
  const vm = editor(answer, extra)
  vm.autoSaveNow = async () => { vm._lastInteractionAt = 0; await vm.autoSave() }
  return vm
}
const MAYBE = /engineWordsUnsure/, LOST = /engineUnsavedLost/
const said = vm => MAYBE.test(vm.engineNotice) || LOST.test(vm.engineNotice)

test('a word typed after the last save, the engine stops before it reports the change: the notice says it may be missing, nothing says saved', async () => {
  const vm = ready()
  await typedAndSaved(vm)
  assert.match(vm.saveStateText, /status\.saved/)
  key(vm)
  await vm.onGuestProcessGone('crashed')
  await vm.reopened()
  assert.match(vm.engineNotice, /engineRecoveredAt/)
  assert.match(vm.engineNotice, MAYBE)
  assert.doesNotMatch(vm.saveStateText, /status\.saved/)
})

test('typing on and saving below that notice: still no "saved" beside it until the notice is closed', async () => {
  for (const before of [vm => key(vm), vm => { key(vm); vm.say({ type: 'modified' }) }]) {
    const vm = ready()
    await typedAndSaved(vm)
    before(vm)
    await vm.onGuestProcessGone('crashed')
    await vm.reopened()
    assert.equal(said(vm), true)
    const uploads = vm.uploads
    await typedAndSaved(vm)
    assert.equal(vm.uploads, uploads + 1)
    assert.match(vm.saveStateText, LOST.test(vm.engineNotice) ? /status\.wordsNotSaved/ : /status\.noPendingChanges/)
    vm.engineNotice = ''
    assert.match(vm.saveStateText, /status\.saved/)
  }
})

test('everything typed is saved: no extra sentence, the bar keeps "saved"', async () => {
  const vm = ready()
  await typedAndSaved(vm)
  await vm.onGuestProcessGone('crashed')
  await vm.reopened()
  assert.match(vm.engineNotice, /engineRecoveredAt/)
  assert.equal(said(vm), false)
  assert.match(vm.saveStateText, /status\.saved/)
})

test('arrows, clicks and the wheel after the save change nothing: no extra sentence', async () => {
  const vm = ready()
  await typedAndSaved(vm)
  for (let i = 0; i < 3; i++) key(vm, false)
  await vm.onGuestProcessGone('crashed')
  await vm.reopened()
  assert.equal(said(vm), false)
})

test('a key that changed nothing (Backspace at the start): asked once, the engine says unchanged, no extra sentence', async () => {
  const vm = ready()
  await typedAndSaved(vm)
  key(vm)
  await wait(1200)
  await vm.onGuestProcessGone('crashed')
  await vm.reopened()
  assert.equal(said(vm), false)
})

test('the engine cannot say, answers "changed", or never answers: it stays "may be missing"', async () => {
  for (const settle of [{ settled: false }, { changed: true }, { changed: undefined }, null]) {
    const vm = ready(msg => msg.action === 'get_doc_kind' && !settle ? undefined : engine({ settle: settle || {} })(msg))
    await typedAndSaved(vm)
    key(vm)
    await wait(1100)
    await vm.onGuestProcessGone('crashed')
    await vm.reopened()
    assert.equal(said(vm), true, JSON.stringify(settle))
  }
})

test('typed while the save was on its way: that save does not vouch for it', async () => {
  let vm
  vm = ready(engine(), { uploadBytes: async () => { key(vm) } })
  await typedAndSaved(vm)
  await vm.onGuestProcessGone('crashed')
  await vm.reopened()
  assert.equal(said(vm), true)
})

test('the engine stops while it exports for a save: those changes are not in the file, and the notice says so', async () => {
  for (const at of ['export', 'upload']) {
    let hang = false
    const vm = ready(msg => (hang && at === 'export' && msg.action === 'export_document' ? undefined : engine()(msg)),
      { uploadBytes: () => (hang ? new Promise(() => {}) : undefined) })
    await typedAndSaved(vm)
    hang = true
    key(vm); vm.say({ type: 'modified' }); void vm.autoSaveNow()
    await wait(50)
    assert.equal(vm.dirty, false); assert.equal(vm.saving, true)
    await vm.onGuestProcessGone('crashed')
    await vm.reopened()
    assert.match(vm.engineNotice, at === 'export' ? LOST : MAYBE, at)
  }
})

test('a phrase still being composed, or a cell still being typed into: may be missing', async () => {
  for (const extra of [{ _imeComposing: true }, { _calcCellEditLive: true }]) {
    const vm = ready(engine(), extra)
    await vm.onGuestProcessGone('crashed')
    await vm.reopened()
    assert.equal(said(vm), true, JSON.stringify(extra))
  }
})

test('nothing typed at all, or a file that cannot be edited: no extra sentence', async () => {
  for (const extra of [{}, { canWrite: false }, { formatReadOnly: true }]) {
    const vm = ready(engine(), extra)
    if (Object.keys(extra).length) key(vm)
    await vm.onGuestProcessGone('crashed')
    await vm.reopened()
    assert.equal(said(vm), false, JSON.stringify(extra))
  }
})

test('unsaved changes the host knew about: the existing sentence, and nothing says saved', async () => {
  const vm = ready()
  await typedAndSaved(vm)
  vm.say({ type: 'modified' })
  await vm.onGuestProcessGone('crashed')
  await vm.reopened()
  assert.match(vm.engineNotice, LOST)
  assert.doesNotMatch(vm.saveStateText, /status\.saved/)
})

test('it stops again while the file is being opened again: what was lost the first time is still said', async () => {
  for (const known of [true, false]) {
    const vm = ready()
    await typedAndSaved(vm)
    if (known) vm.say({ type: 'modified' }); else key(vm)
    await vm.onGuestProcessGone('crashed')
    vm._guestGoneAt = Date.now() - 20000
    await vm.onGuestProcessGone('crashed')
    assert.equal(vm.remounts, 2)
    await vm.reopened()
    assert.match(vm.engineNotice, known ? LOST : MAYBE)
  }
})

test('it stops again after the file was opened: the sentence still on screen is not dropped; once closed it is', async () => {
  for (const closed of [false, true]) {
    const vm = ready()
    key(vm)
    await vm.onGuestProcessGone('crashed')
    await vm.reopened()
    assert.equal(said(vm), true)
    if (closed) vm.engineNotice = ''
    vm._guestGoneAt = Date.now() - 20000
    await vm.onGuestProcessGone('crashed')
    await vm.reopened()
    assert.equal(said(vm), !closed)
  }
})

test('it stops again after new words were typed and saved below that sentence: nothing is missing now, so it is not said again', async () => {
  const vm = ready()
  await typedAndSaved(vm)
  key(vm); vm.say({ type: 'modified' })
  await vm.onGuestProcessGone('crashed')
  await vm.reopened()
  assert.match(vm.engineNotice, LOST)
  await typedAndSaved(vm)
  assert.match(vm.engineNotice, LOST, 'the sentence itself stays until it is closed')
  vm._guestGoneAt = 0
  await vm.onGuestProcessGone('crashed')
  await vm.reopened()
  assert.match(vm.engineNotice, /engineRecoveredAt/)
  assert.equal(said(vm), false)
})

test('it stops twice within 10 s: not started a third time, but the panel says what is on disk and offers a retry that works', async () => {
  const vm = ready()
  await typedAndSaved(vm)
  key(vm)
  await vm.onGuestProcessGone('crashed')
  await vm.onGuestProcessGone('crashed')
  assert.equal(vm.remounts, 1)
  assert.equal(vm.loadingOverlayVisible, true)
  assert.equal(vm.stuck, true)
  assert.match(vm.engineLossText, /engineReopenAt\{"time":"[^"]+"\}/)
  assert.match(vm.engineLossText, MAYBE)
  assert.match(vm.engineLossText, /engineReopenClose/)
  vm.retryLoad()
  assert.equal(vm.remounts, 2)
})

test('opening it again fails: every failure panel says the time of the content on disk, the words and that it can be closed', async () => {
  for (const failed of [{ docLoadFailed: true, statusKey: loadFailure.STATUS_OPEN_FAILED, ready: true }, { docLoadFailed: true, statusKey: loadFailure.STATUS_DOWNLOAD_FAILED, ready: true },
    { stuck: true }, { statusKey: 'initFailed', stuck: true }]) {
    const vm = ready()
    await typedAndSaved(vm)
    key(vm)
    await vm.onGuestProcessGone('crashed')
    assert.equal(vm.engineLossText, '', 'still opening: nothing yet')
    Object.assign(vm, failed)
    assert.equal(vm.loadingOverlayVisible, true, JSON.stringify(failed))
    assert.match(vm.engineLossText, /engineReopenAt.*engineWordsUnsure.*engineReopenClose/)
  }
  // nothing was lost: the time and the way out, no frightening sentence
  const calm = ready()
  await typedAndSaved(calm)
  await calm.onGuestProcessGone('crashed')
  calm.stuck = true
  assert.match(calm.engineLossText, /engineReopenAt.*engineReopenClose/)
  assert.doesNotMatch(calm.engineLossText, /engineWordsUnsure|engineUnsavedLost/)
  // never saved here: no time is invented
  const never = ready()
  key(never)
  await never.onGuestProcessGone('crashed')
  never.stuck = true
  assert.match(never.engineLossText, /engineReopenDisk.*engineWordsUnsure/)
  // an ordinary first open that is slow or fails says none of this
  const first = ready()
  first.stuck = true
  assert.equal(first.engineLossText, '')
  assert.equal(template.split('{{ engineLossText }}').length - 1, 4, 'preview strip, cannot-open card, read-failed card, loading card')
})

test('words typed for a minute without a save, then opening again takes several tries: said after 30 s, not only when one step stalls', async () => {
  const vm = ready()
  await typedAndSaved(vm)
  for (let i = 0; i < 7; i++) { key(vm); vm.say({ type: 'modified' }) }
  await vm.onGuestProcessGone('crashed')
  vm.startBootTrickle()
  try {
    await wait(500)
    assert.equal(vm.engineLossText, '', 'a normal recovery takes a few seconds: nothing yet')
    vm.engineLoss.since -= 31000
    // each step moves on (engine starting, load timed out, engine started once more), so no single step counts as stalled
    vm.bootMilestone(86, 95, 'openingDoc')
    await wait(500)
    assert.equal(vm.stuck, false)
    assert.match(vm.engineLossText, /engineReopenAt.*engineUnsavedLost.*engineReopenClose/)
  } finally { clearInterval(vm._bootTimer) }
  await vm.reopened()
  assert.match(vm.engineNotice, LOST)
  assert.equal(vm.engineLossText, '')
})

test('after it opened again the panel text is gone', async () => {
  const vm = ready()
  key(vm)
  await vm.onGuestProcessGone('crashed')
  await vm.reopened()
  vm.stuck = true
  assert.equal(vm.engineLossText, '')
})

test('the time named is when the content on disk was read out of the editor, not when its upload ended', async () => {
  let t0
  const vm = ready(engine(), { uploadBytes: async () => { t0 = Date.now(); await wait(60) } })
  await typedAndSaved(vm)
  await vm.onGuestProcessGone('crashed')
  assert.ok(vm._engineRenewal.lastSavedAt <= t0, 'content time')
})

test('the engine stops while a save is on its way: may be missing; the save ending later neither marks the reopened file unsaved nor saved', async () => {
  for (const fails of [false, true]) {
    let end
    const vm = ready(engine(), { uploadBytes: () => new Promise((ok, no) => { end = () => fails ? no(Object.assign(new Error('x'), { backendUnavailable: true })) : ok() }) })
    key(vm); vm.say({ type: 'modified' })
    const saving = vm.autoSaveNow()
    while (!end) await wait(5)
    await vm.onGuestProcessGone('crashed')
    end(); await saving
    assert.equal(vm.statusKey, 'booting', 'fails=' + fails)
    await vm.reopened()
    assert.equal(said(vm), true)
    assert.equal(vm.dirty, false)
    assert.equal(!!vm._savePaused, false, 'autosave goes on for what is typed next')
    assert.doesNotMatch(vm.saveStateText, /status\.saved/)
  }
})

test('the engine dies during the export itself: the reopened file is not marked unsaved, autosave is not paused', async () => {
  const vm = ready(msg => msg.action === 'export_document' ? undefined : engine()(msg))
  key(vm); vm.say({ type: 'modified' })
  const saving = vm.autoSaveNow()
  await wait(5)
  await vm.onGuestProcessGone('crashed')
  await saving
  await vm.reopened()
  assert.equal(said(vm), true)
  assert.equal(vm.dirty, false)
  assert.equal(!!vm._savePaused, false)
})

test('a failed save before the engine stopped: its paused autosave does not stay with the reopened file', async () => {
  const vm = ready(engine(), { uploadBytes: async () => { throw new Error('x') } })
  await typedAndSaved(vm)
  assert.equal(vm._savePaused, true)
  await vm.onGuestProcessGone('crashed')
  await vm.reopened()
  assert.match(vm.engineNotice, LOST)
  assert.equal(!!vm._savePaused, false)
})

test('which keys may change the text', () => {
  const may = (key, o = {}) => typing.keyMayChangeText({ key, keyCode: 0, ...o })
  for (const k of ['a', '中', ' ', 'Enter', 'Tab', 'Backspace', 'Delete', 'Process', 'Unidentified', 'Dead']) assert.equal(may(k), true, k)
  for (const k of ['ArrowLeft', 'ArrowDown', 'Home', 'End', 'PageUp', 'Escape', 'Shift', 'Control', 'Alt', 'Meta', 'CapsLock', 'F5', 'F12']) assert.equal(may(k), false, k)
  assert.equal(may('ArrowLeft', { shiftKey: true }), false)
  for (const m of ['ctrlKey', 'metaKey']) {
    for (const k of ['c', 'C', 'a', 's', 'f']) assert.equal(may(k, { [m]: true }), false, m + k)
    for (const k of ['v', 'x', 'z', 'y', 'Backspace', 'Enter']) assert.equal(may(k, { [m]: true }), true, m + k)
  }
  assert.equal(may('c', { ctrlKey: true, altKey: true }), true, 'AltGr types a character')
  assert.equal(may('ArrowDown', { isComposing: true }), true, 'an input method takes it')
  assert.equal(may('ArrowDown', { keyCode: 229 }), true)
})

test('the editor page marks those keys, and only keys', () => {
  const page = readFileSync(new URL('../../src/zetaoffice/editor-main.js', import.meta.url), 'utf8')
  assert.match(page, /type: 'user-input', \.\.\.\(event === 'keydown' && keyMayChangeText\(e\) \? \{ edit: true, characters: charactersOf\(e\) \} : \{\}\)/)
})

// dev-board#2775 + #3196: the last save went to a copy, the file itself was not written
test('words kept in a copy are named with the copy and not called missing; a word typed after that save is', async () => {
  const kept = JSON.stringify({ code: 0, textLoss: { copy: { fileId: 9, name: 'b.docx' }, differences: [] } })
  for (const more of [false, true]) {
    const vm = ready(engine(), { uploadBytes: async () => kept })
    await typedAndSaved(vm)
    assert.equal(vm.savedCopyName, 'b.docx')
    if (more) key(vm)
    await vm.onGuestProcessGone('crashed')
    vm.engineLoss.slow = true
    assert.match(vm.engineLossText, /engineCopyKept\{"name":"b\.docx"\}/, 'also when opening it again takes long or fails')
    await vm.reopened()
    assert.match(vm.engineNotice, /engineCopyKept\{"name":"b\.docx"\}/)
    assert.equal(said(vm), more)
  }
})

// dev-board#3141: the page sees a key before the engine reports the change (up to a second in a long contract)
test('a word typed after the last save, to the file or to a copy: nothing says saved from the key on, until a save that holds it', async () => {
  for (const copy of [false, true]) {
    const SAVED = copy ? /status\.savedToCopy\{"name":"b\.docx"\}/ : /status\.saved。/
    const vm = ready(engine(), { uploadBytes: async () => copy ? JSON.stringify({ code: 0, textLoss: { copy: { fileId: 9, name: 'b.docx' }, differences: [] } }) : undefined })
    await typedAndSaved(vm)
    assert.match(vm.saveStateText, SAVED)
    key(vm)
    assert.match(vm.saveStateText, /status\.pendingSave/, 'before the engine reports it, copy=' + copy)
    vm.say({ type: 'modified' })
    assert.match(vm.saveStateText, /status\.pendingSave/)
    let during
    const upload = vm.uploadBytes
    vm.uploadBytes = async () => { key(vm); during = vm.saveStateText; return upload() }
    await vm.autoSaveNow()
    assert.match(during, /status\.saving/)
    assert.match(vm.saveStateText, /status\.pendingSave/, 'typed while that save was on its way, copy=' + copy)
    vm.uploadBytes = upload
    vm.say({ type: 'modified' }); await vm.autoSaveNow()
    assert.match(vm.saveStateText, SAVED)
    // a key that changed nothing: back to saved, without another save
    key(vm); await wait(1200)
    assert.match(vm.saveStateText, SAVED, 'Backspace at the start, copy=' + copy)
    assert.equal(!!vm._typing.unsure(), false)
    vm.stop()
  }
})

test('the engine says "changed" but never reports it: marked unsaved on the second answer in a Word file, so it is saved; not in a slide still being typed into', async () => {
  for (const docKind of ['writer', 'impress']) {
    const vm = ready(engine({ settle: { changed: true } }), { docKind })
    await typedAndSaved(vm)
    key(vm); await wait(1200)
    assert.equal(vm.dirty, false)
    assert.match(vm.saveStateText, /status\.pendingSave/)
    await wait(2200)
    assert.equal(vm.dirty, docKind === 'writer')
    assert.match(vm.saveStateText, /status\.pendingSave/)
    vm.stop()
  }
})

test('caret keys, selecting, copy, select all, save, Esc, switching the input method, a phrase begun and cancelled: none leaves the status at unsaved', async (t) => {
  const k = (key, more = {}) => ({ key, ...more }), cmd = [{ ctrlKey: true }, { metaKey: true }]
  const quiet = { // the status never moves
    caret: ['ArrowLeft', 'ArrowRight', 'ArrowUp', 'ArrowDown', 'Home', 'End', 'PageUp', 'PageDown'].flatMap(x => [k(x), k(x, { metaKey: true }), k(x, { altKey: true })]),
    selecting: [k('ArrowRight', { shiftKey: true }), k('End', { shiftKey: true }), k('ArrowDown', { shiftKey: true, metaKey: true }), 'pointer'],
    shortcuts: cmd.flatMap(c => ['a', 'c', 's', 'A', 'C', 'S'].map(x => k(x, c))),
    esc: [k('Escape')],
    inputMethod: [k('CapsLock'), k('Shift', { shiftKey: true }), k('Control', { ctrlKey: true }), k('Meta', { metaKey: true })],
  }
  const taken = k('Process', { keyCode: 229 })
  const asked = { // may have typed: the engine is asked, and the status comes back
    inputMethod: [k(' ', { ctrlKey: true }), k(' ', { metaKey: true }), k(' ', { altKey: true }), k('Unidentified', { keyCode: 229 })],
    cancelled: [taken, 'open', taken, 'open', k('Escape', { isComposing: true, keyCode: 229 }), 'close'],
  }
  for (const docKind of ['writer', 'calc', 'impress']) for (const copy of docKind === 'writer' ? [false, true] : [false]) {
    const SAVED = copy ? /status\.savedToCopy/ : /status\.saved。/
    const vm = ready(engine(), { docKind, uploadBytes: async () => copy ? JSON.stringify({ code: 0, textLoss: { copy: { fileId: 9, name: 'b.docx' }, differences: [] } }) : undefined })
    t.after(vm.stop)
    const send = e => e === 'open' || e === 'close' ? vm.say({ type: 'ime-composing', composing: e === 'open' }) : key(vm, e !== 'pointer' && typing.keyMayChangeText(e))
    await typedAndSaved(vm)
    for (const [what, keys] of Object.entries(quiet)) for (const e of keys) { send(e); assert.match(vm.saveStateText, SAVED, `${docKind} copy=${copy} ${what} ${JSON.stringify(e)}`) }
    for (const [what, keys] of Object.entries(asked)) {
      for (const e of keys) send(e)
      assert.match(vm.saveStateText, /status\.pendingSave/, 'not known yet: ' + what)
      await wait(1200)
      assert.match(vm.saveStateText, SAVED, `${docKind} copy=${copy} ${what}`)
    }
    // the end of the cancelled phrase never arrives (the input method was switched or lost the page)
    send(taken); send('open'); await wait(1200)
    assert.match(vm.saveStateText, /status\.pendingSave/, 'still composing')
    vm._imeComposingAt -= 60000; await wait(1200)
    assert.match(vm.saveStateText, SAVED, `${docKind} copy=${copy} lost end`)
  }
})

test('a phrase left open for 20 s is still open after the status asked about its keys: no new engine under it, and its end still counts', async (t) => {
  for (const docKind of ['writer', 'calc', 'impress']) {
    const vm = ready(engine(), { docKind, _endpointUp: true })
    t.after(vm.stop)
    await typedAndSaved(vm)
    key(vm); vm.say({ type: 'ime-composing', composing: true }); await wait(1100)
    vm._imeComposingAt -= 20000; await wait(2200)
    assert.match(vm.saveStateText, /status\.saved。/, docKind + ': asked and answered')
    assert.equal(vm._imeComposing, true, docKind)
    vm._lastInteractionAt = 0; vm._lastCmdAt = 0; vm._engineRenewDue = true
    vm.tryRenewEngine(); await wait(20); clearTimeout(vm._renewTimer)
    assert.equal(vm.remounts, 0, docKind + ': the engine stays while the phrase is open')
    vm._imeEndedAt = 0; vm.say({ type: 'ime-composing', composing: false })
    assert.ok(vm._imeEndedAt, docKind + ': the end of the phrase is noted')
    vm._lastInteractionAt = 0; vm._lastCmdAt = 0; vm._imeEndedAt = 0
    vm.tryRenewEngine(); await wait(20); clearTimeout(vm._renewTimer)
    assert.equal(vm.remounts, 1, docKind + ': exchanged once it has ended')
  }
})

// A save nobody at the keyboard asked for (an AI comparison saves the open file first) asks about the phrase too.
for (const docKind of ['writer', 'calc', 'impress']) for (const dirty of [true, false])
  test(`a background save leaves a phrase open for 20 s open: no new engine under it (${docKind}, ${dirty ? 'changed' : 'unchanged'})`, async (t) => {
    const vm = ready(engine(), { docKind, _endpointUp: true })
    t.after(vm.stop)
    await typedAndSaved(vm); await wait(1300)
    key(vm); vm.say({ type: 'ime-composing', composing: true }); vm.dirty = dirty
    vm._imeComposingAt -= 20000
    const uploads = vm.uploads
    assert.equal(await vm.flushSave({ timeoutMs: 10000 }), true)
    assert.equal(vm.uploads, uploads + (dirty ? 1 : 0))
    vm._lastInteractionAt = 0; vm._lastCmdAt = 0; vm._engineRenewDue = true
    vm.tryRenewEngine(); await wait(20); clearTimeout(vm._renewTimer)
    assert.equal(vm.remounts, 0, 'the engine stays while the phrase is open')
    vm.say({ type: 'ime-composing', composing: false })
    vm._lastInteractionAt = 0; vm._lastCmdAt = 0; vm._imeEndedAt = 0
    vm.tryRenewEngine(); await wait(20); clearTimeout(vm._renewTimer)
    assert.equal(vm.remounts, 1, 'exchanged once it has ended')
  })

// The engine page reports an abort as 'engine-failed' and then keeps back its own 'boot-failed': while the engine is
// still starting, that message is the only one the host gets.
test('the engine stops while it is being started again: the panel says so at once, and its retry starts a new engine', async () => {
  for (const after of [2000, 11000]) { // a slow start is not started over and over either
    const vm = ready(engine(), { _endpointUp: true })
    await typedAndSaved(vm)
    key(vm)
    vm.say({ type: 'engine-failed' })
    await wait(0)
    assert.equal(vm.remounts, 1)
    vm._guestGoneAt = Date.now() - after
    vm.say({ type: 'engine-failed' })
    await wait(0)
    assert.equal(vm.remounts, 2, 'once more by itself (dev-board#3178)')
    assert.equal(vm.statusKey, 'booting')
    vm.say({ type: 'engine-failed' })
    await wait(0)
    assert.equal(vm.remounts, 2)
    assert.equal(vm.statusKey, 'bootFailed')
    assert.equal(vm.stuck, true)
    assert.match(vm.engineLossText, /engineReopenAt/)
    assert.match(vm.engineLossText, MAYBE)
    vm.retryLoad()
    clearInterval(vm._bootTimer)
    assert.equal(vm.remounts, 3, 'the button starts a new engine')
    await vm.reopened()
    assert.match(vm.engineNotice, /engineRecoveredAt/)
    assert.match(vm.engineNotice, MAYBE, 'still said once it is open')
  }
})

test('the engine stops while a file is first being opened: the start-up failure panel, with a retry that starts a new engine', async () => {
  const vm = ready(engine(), { _endpointUp: false, ready: false, statusKey: 'booting' })
  vm.say({ type: 'engine-failed' })
  assert.equal(vm.statusKey, 'bootFailed')
  assert.equal(vm.stuck, true)
  assert.equal(vm.engineLossText, '', 'nothing was typed: no word about lost text')
  vm.retryLoad()
  clearInterval(vm._bootTimer)
  assert.equal(vm.remounts, 1)
})

test('the file was replaced on disk and loaded again: a later stop names neither the time of the old save nor words typed before it', async () => {
  const parts = { loadDocument: async () => true, rehideChromeAfterRetarget: async () => {}, invalidateBackendSaveHint() {}, initWritingAssistance() {}, loadProvenance() {} }
  for (const notice of ['none', 'closed', 'open']) {
    const vm = ready(engine(), { ...parts })
    await typedAndSaved(vm)
    key(vm)
    if (notice !== 'none') { await vm.onGuestProcessGone('crashed'); await vm.reopened(); vm._guestGoneAt = 0; key(vm) }
    const shown = vm.engineNotice
    if (notice === 'closed') vm.engineNotice = ''
    assert.equal(await vm.reloadFromBackend(), true)
    if (notice === 'open') assert.equal(vm.engineNotice, shown, 'a notice the user has not closed is not taken away')
    await vm.onGuestProcessGone('crashed')
    await vm.reopened()
    assert.match(vm.engineNotice, /engineRecoveredDisk/, notice)
    // words lost at the first stop are still missing after an AI edit of the file: said until the user closes it
    assert.equal(said(vm), notice === 'open', notice)
  }
  // loading it again failed: the old document is still on screen, so what was typed into it is still owed
  const vm = ready(engine(), { ...parts, loadDocument: async () => false })
  await typedAndSaved(vm)
  key(vm)
  assert.equal(await vm.reloadFromBackend(), false)
  await vm.onGuestProcessGone('crashed')
  await vm.reopened()
  assert.match(vm.engineNotice, MAYBE)
})

test('the engine stops during an upload the server then settles as cancelled: the file is not held as "still being written"', async () => {
  for (const settled of [true, false]) {
    let fail
    const projectId = settled ? 41 : 42, operationId = 'op-1'
    const vm = ready(engine(), { projectId, _localContentPending: { fileId: 7, projectId, generation: 0, saveContext: 0, operationId },
      uploadPendingLocalContent: () => new Promise((_, no) => { fail = () => no(Object.assign(new Error('done'), settled ? { operationFinished: true, operationId } : {})) }) })
    const saving = vm.saveDocument()
    while (!fail) await wait(1)
    await vm.onGuestProcessGone('crashed')
    fail()
    await saving
    assert.deepEqual(barriers.pendingDocumentSaveFileIds(projectId), settled ? [] : ['7'], 'an unknown outcome still holds it')
  }
})
