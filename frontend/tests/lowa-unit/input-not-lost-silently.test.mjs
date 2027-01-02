// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#3203: a key or a click the user made that did not reach the document is named in the notice, and the bar
// does not say "saved" over it. The real component methods, a fake engine behind the real relay.
import { test, mock } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import * as loadFailure from '../../src/utils/editorLoadFailure.js'
import { charactersOf, createTypingLedger, keyMayChangeText } from '../../src/utils/unsavedTyping.js'
import { JSDOM } from 'jsdom'
import { createHostPressWatch, eventWall, keyAtControl, onNotice } from '../../src/utils/hostKeyOwner.js'

const source = readFileSync(new URL('../../src/components/LibreOfficeEditor.vue', import.meta.url), 'utf8')
const body = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>'))
  .replace(/^import OfficeNavigation .*$/m, 'const OfficeNavigation = {}')
  .replace(/^import .*$/gm, '').replace(/export default \{/, 'return {')
const scope = { ...loadFailure, charactersOf, createTypingLedger, keyMayChangeText, eventWall, keyAtControl, onNotice, pressMissedDocument: e => !!e.target.mask, documentPressed() {}, ReviewPanel: null, EditorToolbar: null, EvidenceStaleBar: null,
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
  const now = performance.now()
  vm.handleHostPagePointerDown({ button: 0, target: {}, timeStamp: now - 40 })
  key({ timeStamp: now - 10 }); key({ key: 'Enter', timeStamp: performance.now() })
  assert.deepEqual(sent.map(m => m.type + ':' + m.key + ':' + m.text), ['host-key:z:z', 'host-key:Enter:'])
  assert.ok(Math.abs(sent[0].at - sent[0].press - 30) < 15, sent[0].at - sent[0].press + ' ms: when the key and the press before it were made')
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

test('a warning about the old box stays visible beside the letters that never went in', t => {
  const vm = editor(t)
  const refused = text => vm.say({ type: 'input-error', code: 'INPUT_NOT_TAKEN', text })
  refused('x'); vm.say({ type: 'typed-early', text: 'm' }); refused('a'); refused('x')
  assert.match(vm.inputError, /typedEarly.*"m"/)
  assert.match(vm.inputError, /inputNotTaken.*"xax"/)
  assert.match(vm.saveStateText, /earlierSaved/)
  vm.closeInputError(); refused('b')
  assert.doesNotMatch(vm.inputError, /typedEarly|xax/)
})

test('part of what was typed is not in the document: how much and which words, and nothing says saved, also after the rest lands', async t => {
  const vm = editor(t)
  vm.type('able bake cave'); vm.say({ type: 'modified' }); vm.say({ type: 'typed-short', typed: 14, missing: 9, text: 'able bake cave' }); vm.dirty = false
  assert.match(vm.inputError, /typedShort.*"typed":14,"missing":9,"text":"able bake cave"/); assert.match(vm.saveStateText, /earlierSaved/)
  vm.say({ type: 'modified' }); vm.dirty = false
  assert.match(vm.inputError, /typedShort/); assert.match(vm.saveStateText, /earlierSaved/)
})

// ---- the key landed on a control of the workbench
function atControl(t) {
  const vm = editor(t), sent = []
  Object.assign(vm, { isEditorOpenFailed: () => false, _transportSend: m => sent.push(m), _hostPressWatch: { times: () => ({ press: 5, focus: 0 }) }, _keyCounts: { n: 0, beside() { this.n++ }, page() {} } })
  const key = (k, o = {}) => { vm.askWhoseKey({ key: k, timeStamp: performance.now(), target: { tagName: 'UNI-VIEW' }, ...o }); mock.timers.tick(1); return sent.at(-1) }
  return { vm, sent, key, say: (ask, o) => vm.say({ type: 'host-key-owner', ask, ...o }) }
}

test('a letter on the file list: the editor page is asked; written there, lost or meant for the list', t => {
  const { vm, sent, key, say } = atControl(t)
  const m = key('z'); assert.deepEqual([m.type, m.key, m.text, m.press, m.focus, m.box], ['host-key', 'z', 'z', 5, 0, false])
  assert.equal(vm.keysAskedAbout(), true); say(m.ask, { written: true, near: true })
  assert.equal(vm.keysAskedAbout(), false); assert.equal(vm.inputError, ''); assert.equal(vm._typedText, 'z'); assert.equal(vm._keyCounts.n, 1)
  say(key('q').ask, {}); assert.equal(vm.inputError, ''); assert.equal(vm._keyCounts.n, 1); assert.match(vm.saveStateText, /status\.saved/)
  say(key('x').ask, { lost: true, near: true }); assert.match(vm.inputError, /inputNotTaken.*"x"/); assert.match(vm.saveStateText, /earlierSaved/)
  const n = sent.length
  for (const k of ['ArrowDown', 'F2', 'Escape', 'Shift', 'Tab'].slice(0, 4)) key(k)
  key('c', { metaKey: true }); vm.canWrite = false; key('z'); assert.equal(sent.length, n, 'keys that write nothing, and a file that cannot be edited')
})

test('a box, the input method, a shortcut, a key the list acted on: asked without the key, so it can only be told', t => {
  const { vm, key, say } = atControl(t)
  const box = { tagName: 'TEXTAREA' }
  for (const [k, o] of [['z', { target: box }], ['Process', { keyCode: 229 }], ['v', { metaKey: true }], ['Delete', { defaultPrevented: true }], ['Enter', { target: { tagName: 'BUTTON', closest: () => true } }]]) {
    const m = key(k, o); assert.ok(m && !('key' in m) && !('text' in m), k); say(m.ask, {})
  }
  const typed = key('z', { target: box }); assert.equal(typed.box, true); assert.equal(vm.keysAskedAbout(), false, 'saving does not wait for it')
  say(typed.ask, { lost: true }); assert.match(vm.inputError, /inputNotTaken.*"z"/)
  vm.inputError = ''; vm._lostInput = null; const secret = key('s', { target: { tagName: 'INPUT', type: 'password' } })
  say(secret.ask, { lost: true }); assert.equal(vm.inputError, 'click first', 'not what was typed into a password box')
})

test('a letter went past the input method and a phrase begins right behind it: said, once; a phrase later is not', async t => {
  const { vm, key, say } = atControl(t)
  say(key('z').ask, { written: true }); vm.say({ type: 'ime-composing', composing: true })
  assert.match(vm.inputError, /letterBeforePhrase.*"z"/); assert.match(vm.saveStateText, /earlierSaved/)
  vm.say({ type: 'ime-composing', composing: false }); vm.inputError = ''; vm._lostInput = null
  vm.say({ type: 'ime-composing', composing: true }); assert.equal(vm.inputError, ''); vm.say({ type: 'ime-composing', composing: false })
  say(key('z').ask, { written: true }); await vm.later(1600); vm.inputError = ''; vm.say({ type: 'ime-composing', composing: true }); assert.doesNotMatch(vm.inputError, /letterBeforePhrase/)
})

test('four letters lost are four letters named, whichever way each of them was lost', async t => {
  for (const ways of ['cccc', 'pppp', 'cppp', 'ccpp']) { // c: on a control of the workbench, p: refused in the editor page
    const { vm, key, say } = atControl(t)
    for (const [i, c] of [...'zwaz'].entries()) { if (ways[i] === 'c') say(key(c).ask, { lost: true }); else vm.say({ type: 'input-error', code: 'INPUT_NOT_TAKEN', text: c }); await vm.later(90) }
    assert.match(vm.inputError, /inputNotTaken.*"text":"zwaz"/, ways); assert.match(vm.saveStateText, /earlierSaved/, ways)
    vm.say({ type: 'modified' }); vm.dirty = false; assert.match(vm.inputError, /"zwaz"/, ways); assert.match(vm.saveStateText, /earlierSaved/, ways)
    mock.timers.reset()
  }
})

test('a click on the dark part of a dialog, over the document: what is typed then is named, until the document or a control is pressed', t => {
  const { vm, sent, key, say } = atControl(t)
  const at = (target, x = 5) => vm.handleHostPagePointerDown({ button: 0, target, clientX: x, clientY: 5, timeStamp: performance.now() })
  let shown = true
  const mask = { mask: true, getClientRects: () => shown ? [1] : [] }
  vm._onDocumentPage = {}; vm.webviewEl = null; vm.isControl = el => !!el.control
  at(mask); assert.equal(sent.at(-1).type, 'press-missed'); assert.ok(sent.at(-1).at > 0, 'the editor page refuses what comes after this time')
  say(key('q').ask, {}); assert.equal(vm.inputError, '', 'the dialog is still there: its key')
  shown = false; for (const c of 'zwaz') say(key(c).ask, {})
  assert.match(vm.inputError, /"zwaz"/); assert.match(vm.saveStateText, /earlierSaved/)
  vm.closeInputError(); at({ control: true }); assert.equal(sent.at(-1).at, 0); say(key('a').ask, {}); assert.equal(vm.inputError, '', 'a button was pressed: its key')
  at(mask); key('Tab'); say(key('b').ask, {}); assert.equal(vm.inputError, '', 'Tab: the user moved the keyboard there')
  at(mask); vm.say({ type: 'pointer', down: true }); say(key('c').ask, {}); assert.equal(vm.inputError, '', 'the document was pressed')
})

// What is said above the document belongs to it: the row under the toolbar.
test('a button of a notice was clicked: what is typed next is the document\'s, wherever the keyboard was before; a box beside it and Space on the button keep theirs', t => {
  const was = globalThis.document, { window } = new JSDOM(`<div id="list" tabindex="0"></div><div id="ed"><div class="enr"><button>Details</button><input></div></div>`), doc = window.document
  t.after(() => { globalThis.document = was; window.close() }); globalThis.document = doc
  const vm = editor(t), sent = [], [details, box, list] = ['button', 'input', '#list'].map(q => doc.querySelector(q))
  const now = (type, target, o) => ({ type, target, isTrusted: true, timeStamp: performance.now(), preventDefault() { this.defaultPrevented = true }, stopPropagation() {}, ...o })
  const on = {}, watch = createHostPressWatch({ document: doc, addEventListener: (k, f) => { on[k] = f }, removeEventListener() {} }, () => false)
  Object.assign(vm, { $el: doc.getElementById('ed'), webviewEl: null, isEditorOpenFailed: () => false, _transportSend: m => sent.push(m), _hostPressWatch: watch, _inputHandoff: { captureKeyEvent: () => ({ handled: false }), isReplaying: () => false },
    isInteractiveFocusOutsideEditor: el => el !== doc.body })
  const press = el => { const e = now('pointerdown', el, { button: 0 }); on.pointerdown(e); vm.handleHostPagePointerDown(e); el.focus(); on.focus({ target: el }); mock.timers.tick(1) }
  const key = k => { const el = doc.activeElement, e = now('keydown', el, { key: k }); on.keydown(e); vm.handleHostPageKeyDown(e); mock.timers.tick(1); return sent.at(-1) }
  press(list); const before = watch.times().press; assert.ok(before)
  press(details); assert.equal(watch.times().press, before, 'not a press outside the document')
  const space = key(' '); assert.ok(space.ask && !space.key, 'Space: the button\'s'); assert.equal(doc.activeElement, details)
  for (const k of 'ab') { const m = key(k); assert.deepEqual([m.type, m.text, m.ask, m.press], ['host-key', k, undefined, undefined], 'in its turn, without waiting for a click') }
  assert.equal(doc.activeElement, doc.body); assert.equal(vm.inputError, '')
  press(box); const typed = key('c'); assert.ok(typed.ask && typed.box && !typed.text, 'a box keeps its text'); assert.ok(watch.times().press >= before)
  press(details); key('Tab'); list.focus(); assert.ok(key('d').ask, 'the keyboard was taken elsewhere')
  details.focus(); assert.ok(key('e').ask, 'reached with Tab it keeps the keyboard')
  vm.$refs = { noticeRow: { isReturningFocus: () => true } }; let armed = 0; vm.armAfterToolbar = () => { armed++ }; doc.activeElement.blur(); key('f'); assert.equal(armed, 1, 'the row is giving the keyboard back')
})
