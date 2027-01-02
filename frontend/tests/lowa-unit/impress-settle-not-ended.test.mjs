// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// #2657 R2/B2: get_doc_kind {settle} answers settled:true only when the engine positively applied the posted input and,
// for a closing settle (endTextEdit), positively reported that no PPT text is being edited any more. A drain that
// throws, or an edit state the engine does not report (status lookup throws or gives nothing), is not settled: the
// host would save and close on it.
// The real drainNativeKeys, impressTextEditing (and its state helper) and settleInput run against a mock engine.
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
const kindStart = source.indexOf('  get_doc_kind(p) {')
const kindSrc = source.slice(kindStart, source.indexOf('  // housekeeping: drop the hidden anchor bookmarks.', kindStart))

// status: what the soft-hyphen status lookup does on each call, in order (the last one repeats):
//   true / false (enabled), 'none' (no status), 'throw'. A true after an applied Esc reads false (escEnds).
// drainFails: which drains (1-based, counted over the whole settle) throw.
function worker(opts) {
  const st = { input: !!opts.input, calls: 0, keys: [], ended: 0, logs: [], drains: 0, escApplied: false }
  const { status = [false], escEnds = true, drainFails = [], nativeDoc = true, typed = false } = opts
  const answer = () => status[Math.min(st.calls++, status.length - 1)]
  const env = {
    st, xModel: { isModified: () => false }, nativeKeyDoc: () => nativeDoc, isImpressDoc: () => true, isCalcDoc: () => false, context: {},
    css: { awt: { Toolkit: { create: () => ({ processEventsToIdle() {
      st.drains++
      if (drainFails.includes(st.drains)) throw new Error('drain failed')
      if (st.keys.at(-1) === 'ESCAPE' && escEnds) st.escApplied = true
    } }) } } },
    unoCommandStatus: name => {
      assert.equal(name, '.uno:InsertSoftHyphen')
      let a = answer()
      if (a === true && st.escApplied) a = false
      if (a === 'throw') throw new Error('status failed')
      if (a === 'none') return null
      return { enabled: a }
    },
    log: m => st.logs.push(m), errStr: e => String(e && e.message || e),
    docKindOf: () => 'impress',
  }
  const exec = new Function(...Object.keys(env),
    'let nativeKeysPending = false, impressEditSaved = false, impressEditTyped = ' + typed + ', inputSinceExport = !!st.input;\n' +
    'function impressEditEnded() { st.ended++; impressEditSaved = false; }\n' + drainSrc + '\n' + editingSrc +
    '\nfunction postNativeKeys(keys) { st.keys.push(...keys.map(k => k.key)); nativeKeysPending = true; drainNativeKeys(); }\n' +
    settleSrc + '\nreturn {\n' + kindSrc + '\n};')(...Object.values(env))
  return { st, exec }
}
function settle(opts, params) {
  const { st, exec } = worker(opts)
  return { st, res: exec.get_doc_kind(params) }
}

test('healthy close, no text being edited: settled, no Esc', () => {
  const { st, res } = settle({ status: [false] }, { settle: true, endTextEdit: true })
  assert.equal(res.success, true); assert.equal(res.settled, true)
  assert.deepEqual(st.keys, [])
})

test('Esc ends a text edit that was typed into: settled, and the end of the edit is reported', () => {
  const { st, res } = settle({ status: [true], typed: true }, { settle: true, endTextEdit: true })
  assert.deepEqual(st.keys, ['ESCAPE'])
  assert.equal(res.settled, true)
  assert.equal(st.ended, 1, 'the end of the edit is reported so the closing save writes it')
})

test('the text edit is still going on after Esc: not settled, TEXT_EDIT_NOT_ENDED', () => {
  const { st, res } = settle({ status: [true], escEnds: false }, { settle: true, endTextEdit: true })
  assert.deepEqual(st.keys, ['ESCAPE'])
  assert.equal(res.settled, false)
  assert.equal(res.code, 'TEXT_EDIT_NOT_ENDED')
})

test('an ordinary settle (no endTextEdit) does not press Esc and is settled', () => {
  const { st, res } = settle({ status: [true], escEnds: false }, { settle: true })
  assert.deepEqual(st.keys, []); assert.equal(res.settled, true)
})

test('B2: the drain throws: the posted input is not known to be applied, not settled', () => {
  const { st, res } = settle({ status: [false], drainFails: [1] }, { settle: true })
  assert.equal(st.drains, 1)
  assert.equal(res.settled, false)
  assert.equal(res.code, 'INPUT_NOT_APPLIED')
})

test('B2: a drain that fails once is retried by the next settle, which then settles', () => {
  // one worker: the first get_doc_kind's drain throws, the second one's works
  const { exec, st } = worker({ status: [false], drainFails: [1] })
  assert.equal(exec.get_doc_kind({ settle: true }).settled, false)
  assert.equal(exec.get_doc_kind({ settle: true }).settled, true)
  assert.equal(st.drains, 2)
})

test('B2: the edit state cannot be read before Esc (status lookup throws): not settled', () => {
  const { st, res } = settle({ status: ['throw'] }, { settle: true, endTextEdit: true })
  assert.deepEqual(st.keys, [], 'no Esc on an unknown state')
  assert.equal(res.settled, false)
  assert.equal(res.code, 'TEXT_EDIT_UNKNOWN')
})

test('B2: the engine gives no status before Esc: not settled', () => {
  const { res } = settle({ status: ['none'] }, { settle: true, endTextEdit: true })
  assert.equal(res.settled, false)
  assert.equal(res.code, 'TEXT_EDIT_UNKNOWN')
})

test('B2: the edit state cannot be read after Esc: not settled (unknown is not a confirmed end)', () => {
  const { st, res } = settle({ status: [true, 'none'], escEnds: false }, { settle: true, endTextEdit: true })
  assert.deepEqual(st.keys, ['ESCAPE'])
  assert.equal(res.settled, false)
  assert.equal(res.code, 'TEXT_EDIT_UNKNOWN')
})

test('B2: the Esc itself is not applied (its drain throws): not settled', () => {
  // the settle's own drain works; the drain inside postNativeKeys (the Esc) throws; the state then still reads editing
  // or not, but the Esc is pending: not a confirmed end
  const { st, res } = settle({ status: [true, false], drainFails: [2] }, { settle: true, endTextEdit: true })
  assert.deepEqual(st.keys, ['ESCAPE'])
  assert.equal(res.settled, false)
  assert.equal(res.code, 'INPUT_NOT_APPLIED')
})

// finding 4: one click into a text box (no key typed), then close. Ending that edit must not report a change: on an
// encrypted or pre-97 file (read-only) the change would make the close warn about an edit that was never made.
test('finding 4: Esc ends a text edit nothing was typed into: settled, no change reported', () => {
  const { st, res } = settle({ status: [true] }, { settle: true, endTextEdit: true })
  assert.deepEqual(st.keys, ['ESCAPE'])
  assert.equal(res.settled, true)
  assert.equal(st.ended, 0, 'a click is not an edit')
})

test('finding 4: after an edit typed into was ended by a closing settle, a later click-only edit reports nothing', () => {
  const { st, exec } = worker({ status: [true], typed: true })
  assert.equal(exec.get_doc_kind({ settle: true, endTextEdit: true }).settled, true)
  assert.equal(st.ended, 1)
  st.escApplied = false; st.keys.push('click') // the next click enters a text edit again
  assert.equal(exec.get_doc_kind({ settle: true, endTextEdit: true }).settled, true)
  assert.deepEqual(st.keys, ['ESCAPE', 'click', 'ESCAPE'], 'the second edit was ended too')
  assert.equal(st.ended, 1, 'the second edit had no keys')
})

// The real postNativeKeys: a key that may change text marks the edit typed; navigation and Esc do not.
const postSrc = cut('function postNativeKeys(keys) {', '// 全屏标志在引擎处理完投递的 Esc 之后')
const navSrc = (source.match(/^const NATIVE_TEXT_NEUTRAL_KEYS = [^\n]*;$/m) || [''])[0]
function typedAfter(keys) {
  const env = {
    css: { awt: { Toolkit: { create: () => ({ keyPress() {}, keyRelease() {} }) }, Key: new Proxy({}, { get: () => 1 }), KeyModifier: { SHIFT: 1 },
      KeyEvent: function () {} } },
    context: {}, ctrl: { getFrame: () => ({ getComponentWindow: () => ({}), getContainerWindow: () => ({ isActive: () => true }) }) }, isImpressDoc: () => true, isCalcDoc: () => false,
    slideShowViewState: null, xModel: { isModified: () => false, setModified() {} }, impressTextEditState: () => true,
    noteImpressTyping() {}, noteCalcTyping() {}, drainNativeKeys() {}, scheduleNativeKeySelectionRefresh() {}, Module: { resumeMainLoop() {} },
  }
  return new Function(...Object.keys(env), 'let keyRobot = null, nativeKeysPending = false, inputSinceExport = false, impressEditTyped = false, impressQuietKeys = 0;\n' + navSrc + '\n' + postSrc +
    '\nreturn function (keys) { postNativeKeys(keys); return impressEditTyped; };')(...Object.values(env))(keys)
}
test('finding 4: postNativeKeys marks the PPT edit typed only for keys that may change text', () => {
  assert.equal(typedAfter([{ ch: 'a' }]), true)
  assert.equal(typedAfter([{ key: 'BACKSPACE', ch: '\b' }]), true)
  assert.equal(typedAfter([{ key: 'RETURN', ch: '\r' }]), true)
  assert.equal(typedAfter([{ key: 'ESCAPE' }]), false)
  assert.equal(typedAfter([{ key: 'LEFT' }, { key: 'HOME', shift: true }, { key: 'PAGEDOWN' }]), false)
})

// finding 6: impressEditEnded asked "still editing?" through impressTextEditing, which folds "the engine did not say"
// into "not editing". An unknown state then cleared impressEditSaved and reported a change while the edit may still
// be going on: the save that follows reads the text part-way again, and the real end of the edit reports nothing.
// Unknown keeps the flag (checked again on the next selection change, save or settle) and reports nothing yet.
const endedSrc = cut('function impressEditEnded()', 'function reportImpressChange()')
function editEnded(statuses) {
  const st = { calls: 0, reported: 0 }
  const env = {
    st, isImpressDoc: () => true, impressSaveStateFor() {}, reportImpressChange: () => { st.reported++ },
    unoCommandStatus: () => { const a = statuses[Math.min(st.calls++, statuses.length - 1)]; if (a === 'throw') throw new Error('x'); return a === 'none' ? null : { enabled: a } },
  }
  const f = new Function(...Object.keys(env), 'let impressEditSaved = true;\n' + editingSrc + '\n' + endedSrc +
    '\nreturn { end() { impressEditEnded(); return impressEditSaved; } };')(...Object.values(env))
  return { st, f }
}
test('finding 6: the edit state unknown: the flag stays, no change reported yet; a later "not editing" reports it once', () => {
  for (const unknown of ['throw', 'none']) {
    const { st, f } = editEnded([unknown, false])
    assert.equal(f.end(), true, unknown + ': still waiting for the end of the edit')
    assert.equal(st.reported, 0)
    assert.equal(f.end(), false)
    assert.equal(st.reported, 1)
  }
})
test('finding 6: still editing keeps the flag; not editing reports once', () => {
  const { st, f } = editEnded([true, false])
  assert.equal(f.end(), true); assert.equal(st.reported, 0)
  assert.equal(f.end(), false); assert.equal(st.reported, 1)
})

test('settle reports whether input arrived since the last save (changed)', () => {
  const quiet = worker({ status: [false] })
  assert.equal(quiet.exec.get_doc_kind({ settle: true }).changed, false)
  const t2 = worker({ status: [false], input: true })
  assert.equal(t2.exec.get_doc_kind({ settle: true }).changed, true)
})
