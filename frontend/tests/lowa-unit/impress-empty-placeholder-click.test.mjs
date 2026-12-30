// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// #2657 second block, failure 3: a click into an EMPTY PPT placeholder, then close. LibreOffice marks the document
// modified when that edit handles a navigation key or ends on Esc (r16: 2 modified events on the closing settle's Esc,
// 4 more for arrows), so a writable file was saved again on close and a read-only one asked about unsaved changes.
// The real postNativeKeys, modify listener, drainNativeKeys, edit-state helpers and settleInput / get_doc_kind run
// against a mock engine that marks the document modified the way r16 did. A 'modified' post is what makes the host
// dirty (save on close, or the unsaved-changes prompt on a read-only file).
// OFFICE_THREAD_SOURCE=<file> runs the same checks on another worker source (negative control).
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
const file = process.env.OFFICE_THREAD_SOURCE || new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url)
const source = fs.readFileSync(file, 'utf8')
const cut = (from, to) => { const a = source.indexOf(from), b = source.indexOf(to, a); assert.ok(a >= 0 && b > a, from); return source.slice(a, b) }
const drainSrc = cut('function drainNativeKeys()', '// Impress text editing and saving')
const editingSrc = cut('function impressTextEditing()', '// A UNO shape reference the worker keeps')
const settleSrc = cut('function settleInput(', 'let nativeKeyRefreshTimer = 0;')
// the fixed worker declares its counter right above postNativeKeys; an older one has none
const postSrc = cut(source.includes('let impressQuietKeys') ? 'let impressQuietKeys' : 'function postNativeKeys(keys) {', '// 全屏标志在引擎处理完投递的 Esc 之后')
const listenerSrc = cut('function installModifyListener(model) {', '// 真机实测（150 页夹具）')
const navSrc = (source.match(/^const NATIVE_TEXT_NEUTRAL_KEYS = [^\n]*;$/m) || [''])[0]
const kindStart = source.indexOf('  get_doc_kind(p) {')
const kindSrc = source.slice(kindStart, source.indexOf('  // housekeeping: drop the hidden anchor bookmarks.', kindStart))
assert.ok(navSrc, 'NATIVE_TEXT_NEUTRAL_KEYS')

// The mock engine. editing: a text edit is open; text: the text in the box being edited; empty placeholder: a neutral
// key or Esc marks the document modified (twice, as measured); a typed character inserts and marks it modified; Esc
// ends the edit. Without a text edit, an arrow moves the selected shape (a real change).
function engine({ editing = true, text = '', modified = false } = {}) {
  const st = { editing, text, modified, posts: 0, queue: [], listener: null, ended: 0, moved: 0 }
  const fire = () => { if (st.listener) st.listener.modified({}) }
  const setMod = v => { st.modified = v; fire() }
  const model = {
    isModified: () => st.modified, setModified: v => setMod(!!v),
    addModifyListener: l => { st.listener = l },
  }
  const apply = k => {
    if (!st.editing) { if (/^(LEFT|RIGHT|UP|DOWN)$/.test(k.key || '')) { st.moved++; setMod(true) } return }
    if (k.key === 'ESCAPE') { if (st.text === '') { setMod(true); setMod(true) } st.editing = false; return }
    if (k.key && !k.ch) { if (st.text === '') setMod(true); return } // navigation in an empty placeholder
    st.text += k.ch; setMod(true)
  }
  const env = {
    st, xModel: model, context: {},
    ctrl: { getFrame: () => ({ getComponentWindow: () => ({}), getContainerWindow: () => ({ isActive: () => true }) }) }, slideShowViewState: null,
    css: {
      util: { XModifyListener: 'XModifyListener' },
      awt: {
        Toolkit: { create: () => ({
          keyPress: ev => st.queue.push(ev.k), keyRelease() {},
          processEventsToIdle() { while (st.queue.length) apply(st.queue.shift()) },
        }) },
        Key: new Proxy({}, { get: (_, n) => n }), KeyModifier: { SHIFT: 1 },
        KeyEvent: function (o) { this.k = { key: o.KeyCode || null, ch: o.KeyCode ? null : o.KeyChar } },
      },
    },
    zetajs: { unoObject: (_, impl) => impl },
    unoCommandStatus: name => { assert.equal(name, '.uno:InsertSoftHyphen'); return { enabled: st.editing } },
    isImpressDoc: () => true, isCalcDoc: () => false, nativeKeyDoc: () => true, docKindOf: () => 'impress',
    noteImpressTyping() {}, noteCalcTyping() {}, scheduleNativeKeySelectionRefresh() {}, Module: { resumeMainLoop() {} },
    invalidateParaIndex() {}, onlyReadsInFlight: () => true, indexStillMatchesBody: () => false,
    post: kind => { if (kind === 'modified') st.posts++ }, log() {}, errStr: e => String(e && e.message || e),
  }
  // KeyEvent maps KeyCode through css.awt.Key[name] = name, so a key name comes back as itself
  const api = new Function(...Object.keys(env),
    'let keyRobot = null, nativeKeysPending = false, impressEditSaved = false, impressEditTyped = false, inputSinceExport = false;\n' +
    'let exportInFlight = false, viewChangeInFlight = false, editGen = 0, modifyListener = null;\n' +
    'function impressEditEnded() { st.ended++; impressEditSaved = false; }\n' +
    navSrc + '\n' + drainSrc + '\n' + editingSrc + '\n' + postSrc + '\n' + settleSrc + '\n' + listenerSrc +
    '\ninstallModifyListener(xModel);\nconst EXEC = {\n' + kindSrc + '\n};\n' +
    'return { keys: k => postNativeKeys(k), close: () => EXEC.get_doc_kind({ settle: true, endTextEdit: true }) };')(...Object.values(env))
  return { st, api }
}
const NAV = [{ key: 'LEFT' }, { key: 'RIGHT' }, { key: 'HOME' }, { key: 'END' }]

test('click into an empty placeholder, then close: no change reported, document not modified, settled', () => {
  const { st, api } = engine()
  const res = api.close()
  assert.equal(res.settled, true)
  assert.equal(st.editing, false, 'the closing settle ended the edit')
  assert.equal(st.posts, 0, 'nothing for the host to save or warn about')
  assert.equal(st.modified, false)
  assert.equal(st.ended, 0)
})

test('click, arrows / Home / End, then close: no change reported, document not modified', () => {
  const { st, api } = engine()
  api.keys(NAV.slice(0, 2)); api.keys([NAV[2]]); api.keys([NAV[3]])
  assert.equal(st.posts, 0, 'navigation in an empty placeholder is not an edit')
  assert.equal(api.close().settled, true)
  assert.equal(st.posts, 0); assert.equal(st.modified, false)
})

test('real typing into an empty placeholder is reported (saved on close; read-only file prompts)', () => {
  const { st, api } = engine()
  api.keys([{ ch: 'H' }, { ch: 'i' }])
  assert.ok(st.posts > 0, 'typing makes the host dirty')
  assert.equal(st.modified, true)
  const before = st.posts
  assert.equal(api.close().settled, true)
  assert.equal(st.text, 'Hi')
  assert.equal(st.modified, true, 'the typed text is not taken back to clean')
  assert.equal(st.ended, 1, 'the end of the typed edit is reported so the closing save writes it')
  assert.ok(st.posts >= before)
})

test('typing then arrows in the same edit: arrows are not made quiet', () => {
  const { st, api } = engine()
  api.keys([{ ch: 'A' }])
  st.text = '' // the engine marks it modified again on navigation (worst case): must still be reported
  st.modified = false
  api.keys([{ key: 'LEFT' }])
  assert.ok(st.posts >= 2, 'a typed edit reports every change')
  assert.equal(st.modified, true)
})

test('arrows with a shape selected (no text edit) move it: reported', () => {
  const { st, api } = engine({ editing: false })
  api.keys([{ key: 'LEFT' }])
  assert.equal(st.moved, 1)
  assert.equal(st.posts, 1); assert.equal(st.modified, true)
})

test('a document already changed before the click stays changed and keeps reporting', () => {
  const { st, api } = engine({ modified: true })
  api.keys([{ key: 'LEFT' }])
  assert.equal(api.close().settled, true)
  assert.equal(st.modified, true, 'an earlier unsaved change is never cleared')
  assert.ok(st.posts > 0)
})
