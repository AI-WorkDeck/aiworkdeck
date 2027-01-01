// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#3203: a key or a click the user made that did not reach the document is named in the notice, and the bar
// does not say "saved" over it. The real component methods, a fake engine behind the real relay.
import { test, mock } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import * as loadFailure from '../../src/utils/editorLoadFailure.js'
import { createTypingLedger } from '../../src/utils/unsavedTyping.js'

const source = readFileSync(new URL('../../src/components/LibreOfficeEditor.vue', import.meta.url), 'utf8')
const body = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>'))
  .replace(/^import OfficeNavigation .*$/m, 'const OfficeNavigation = {}')
  .replace(/^import .*$/gm, '').replace(/export default \{/, 'return {')
const scope = { ...loadFailure, createTypingLedger, ReviewPanel: null, EditorToolbar: null, EvidenceStaleBar: null,
  editNotAppliedNotice: () => ({ title: 'not applied', reason: 'click first' }),
  uni: { $emit() {}, showToast() {} }, host: { zetaoffice: { getEditor: async () => ({}) } } }
const options = new Function(...Object.keys(scope), body)(...Object.values(scope))
const flush = async () => { for (let i = 0; i < 20; i++) await Promise.resolve() }

function editor(t, answer = { success: true, settled: true, changed: false }) {
  mock.timers.enable({ apis: ['setTimeout', 'Date'], now: 1e6 }); t.after(() => mock.timers.reset())
  const vm = { ready: true, file: { id: 7, name: 'a.docx', fileType: 'docx' }, active: true, canWrite: true, docKind: 'writer', statusKey: 'ready',
    dirty: false, saving: false, engineNotice: '', inputError: '', inputErrorTitle: '', savedThisSession: true, engineDroppedText: '', clickToType: false, typingUnsure: false,
    asked: 0, focused: 0, $emit() {}, $t: (k, p) => k + (p ? JSON.stringify(p) : ''), $te: () => true, $i18n: { locale: 'en-US' }, $refs: {} }
  for (const [k, fn] of Object.entries(options.methods)) vm[k] = fn.bind(vm)
  for (const k of ['saveStateText', 'loadingOverlayVisible', 'localContentSaveText']) Object.defineProperty(vm, k, { configurable: true, get: () => options.computed[k].call(vm) })
  Object.defineProperty(vm, 'loadingOverlayVisible', { value: false })
  const subs = new Set()
  Object.assign(vm, { answer, isEditorInputActive: () => true, focusEditorIfSafe: () => { vm.focused++ }, syncFrameInert() {}, onDocModified() { vm.dirty = true }, announceDocActivity() {} })
  vm.subscribeHostEvents({ subscribe: fn => { subs.add(fn); return () => subs.delete(fn) }, send() {} })
  vm.say = m => { for (const s of [...subs]) s({ __lo: 'lo-relay', ...m }) }
  vm.executor = { executeCommand: async () => { vm.asked++; return vm.answer } }
  vm.later = async ms => { mock.timers.tick(ms); await flush() }
  vm.type = text => { for (const c of text) vm.say({ type: 'user-input', edit: true, text: c }) }
  return vm
}

test('characters reached the page and the document is as it was: they are named, and nothing says saved', async t => {
  const vm = editor(t)
  assert.match(vm.saveStateText, /status\.saved/)
  vm.type('zjaz'); await vm.later(1100)
  assert.match(vm.inputError, /inputNotTaken.*zjaz/)
  assert.match(vm.saveStateText, /earlierSaved/)
})

test('characters the engine took, a key that changes nothing, a shortcut: no notice', async t => {
  for (const act of [vm => { vm.type('ab'); vm.say({ type: 'modified' }); vm.dirty = false }, vm => vm.say({ type: 'user-input', edit: true }),
    vm => { vm.docKind = 'calc'; vm.type('7'); vm.say({ type: 'cell-edit', editing: true }); vm.say({ type: 'cell-edit', editing: false }) }]) {
    const vm = editor(t); act(vm); await vm.later(1100)
    assert.equal(vm.asked, 1); assert.equal(vm.inputError, ''); assert.match(vm.saveStateText, /status\.saved/)
    mock.timers.reset()
  }
})

test('keys still waiting behind a click are not called lost, and nothing says saved until they are written', async t => {
  const vm = editor(t)
  vm.type('ab'); vm.say({ type: 'input-waiting', keys: true, click: false }); await vm.later(1100)
  assert.equal(vm.inputError, ''); assert.equal(vm.asked, 0); assert.match(vm.saveStateText, /earlierSaved/)
  vm.say({ type: 'input-waiting', keys: false, click: false }); vm.say({ type: 'modified' }); vm.dirty = false
  assert.match(vm.saveStateText, /status\.saved/)
})

test('the engine does not say what became of the keys: nothing says saved, and it is asked again', async t => {
  const vm = editor(t, { success: false })
  vm.type('a'); await vm.later(1100)
  assert.equal(vm.inputError, ''); assert.match(vm.saveStateText, /earlierSaved/)
  vm.answer = { success: true, settled: true, changed: false }; await vm.later(2100)
  assert.match(vm.inputError, /inputNotTaken.*"a"/)
})

test('a refusal without characters stays when an older change lands right after it', async t => {
  const vm = editor(t)
  vm.say({ type: 'input-error', code: 'INPUT_NOT_TAKEN', refused: true }); vm.say({ type: 'modified' })
  assert.equal(vm.inputError, 'click first')
  vm.say({ type: 'input-error', code: 'INPUT_NOT_TAKEN', text: 'q' })
  const named = vm.inputError
  vm.say({ type: 'input-error', code: 'INPUT_NOT_TAKEN', refused: true })
  assert.match(named, /"q"/); assert.equal(vm.inputError, named, 'not over the one naming characters')
})

test('a click the editor dropped asks for another one', async t => {
  const vm = editor(t); vm.say({ type: 'click-lost' })
  assert.match(vm.inputError, /clickLost/); assert.match(vm.saveStateText, /earlierSaved/)
})

test('the keyboard is on the page around the document: the character is handed to the editor page with its time, or named; boxes, shortcuts and read-only files are left alone', t => {
  const was = globalThis.document
  t.after(() => { globalThis.document = was })
  const page = { body: {}, documentElement: {} }; page.activeElement = page.body; globalThis.document = page
  const vm = editor(t)
  vm._inputHandoff = { captureKeyEvent: () => ({ handled: false }), isReplaying: () => false }
  vm.isEditorOpenFailed = () => false; vm.isInteractiveFocusOutsideEditor = el => !!el.box
  const key = (o) => vm.handleHostPageKeyDown({ key: 'z', target: page.body, preventDefault() {}, stopPropagation() {}, ...o })
  for (const o of [{ target: { box: true } }, { metaKey: true }, { key: 'Shift' }, { isComposing: true }, { target: {} }]) key(o)
  vm.canWrite = false; key({}); vm.canWrite = true; key({ key: 'Enter' })
  assert.equal(vm.inputError, ''); assert.equal(vm.focused, 0)
  const sent = []; vm._transportSend = m => sent.push(m)
  vm.handleHostPagePointerDown({ button: 0, target: {}, timeStamp: performance.now() - 40 })
  key({ timeStamp: performance.now() - 10 }); key({ key: 'Enter', timeStamp: performance.now() })
  assert.deepEqual(sent.map(m => m.type + ':' + m.key + ':' + m.text), ['host-key:z:z', 'host-key:Enter:'])
  assert.ok(Math.abs(sent[0].at - sent[0].press - 30) < 15, 'when the key and the press before it were made')
  assert.equal(vm.inputError, ''); assert.equal(vm.focused, 2)
  vm._transportSend = () => { throw new Error('closed') }; key({ timeStamp: performance.now() })
  assert.match(vm.inputError, /inputNotTaken.*"z"/)
})

test('a press that lands beside the document frame asks for another click; one on the page elsewhere does not', async t => {
  const vm = editor(t), box = { parentElement: { wrap: true } }
  vm.webviewEl = { parentElement: box }
  vm.handleHostPagePointerDown({ button: 0, target: {} }); vm.handleHostPagePointerDown({ button: 2, target: box })
  assert.equal(vm.inputError, '')
  vm.handleHostPagePointerDown({ button: 0, target: box }); await vm.later(1)
  assert.match(vm.inputError, /clickLost/); assert.equal(vm.focused, 1)
})

test('written before a click that was made first: the characters are named and nothing says saved, also after the next change lands', async t => {
  const vm = editor(t)
  vm.type('z'); vm.say({ type: 'typed-early', text: 'z' }); vm.say({ type: 'modified' }); vm.dirty = false
  assert.match(vm.inputError, /typedEarly.*"z"/); assert.match(vm.saveStateText, /earlierSaved/)
})

test('part of what was typed is not in the document: how much and which words, and nothing says saved, also after the rest lands', async t => {
  const vm = editor(t)
  vm.type('able bake cave'); vm.say({ type: 'modified' }); vm.say({ type: 'typed-short', typed: 14, missing: 9, text: 'able bake cave' }); vm.dirty = false
  assert.match(vm.inputError, /typedShort.*"typed":14,"missing":9,"text":"able bake cave"/); assert.match(vm.saveStateText, /earlierSaved/)
  vm.say({ type: 'modified' }); vm.dirty = false
  assert.match(vm.inputError, /typedShort/); assert.match(vm.saveStateText, /earlierSaved/)
})
