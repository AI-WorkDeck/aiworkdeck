// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// #2657 second block, failure 2: Calc sends no 'modified' while a cell is being typed into, so a clean sheet's Cmd+S
// found nothing to save and kept the old "saved" though the typed formula was not in the file. get_doc_kind {settle}
// now answers CELL_EDIT_NOT_ENDED while a cell is typed into (.uno:InsertSoftHyphen enabled, real engine 18/18: true
// only while typing in a cell), and TEXT_EDIT_UNKNOWN when the engine gives no status, the way Impress does: unknown is
// no longer folded into "not editing". The export's expectation (lastEditedExpectation) keeps the same three states.
// The real calcCellEditState, drainNativeKeys, settleInput, get_doc_kind and lastEditedExpectation run against a mock
// engine. OFFICE_THREAD_SOURCE=<file> runs the same checks on another worker source (negative control).
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
const file = process.env.OFFICE_THREAD_SOURCE || new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url)
const source = fs.readFileSync(file, 'utf8')
const cut = (from, to) => { const a = source.indexOf(from), b = source.indexOf(to, a); assert.ok(a >= 0 && b > a, from); return source.slice(a, b) }
const drainSrc = cut('function drainNativeKeys()', '// Impress text editing and saving')
const cellSrc = cut('// A Calc cell being typed into (not yet committed)', '// What the saved bytes must hold')
const settleSrc = cut('function settleInput(', 'let nativeKeyRefreshTimer = 0;')
const expectSrc = cut('function lastEditedExpectation()', '// One read of every shape')
const kindStart = source.indexOf('  get_doc_kind(p) {')
const kindSrc = source.slice(kindStart, source.indexOf('  // housekeeping: drop the hidden anchor bookmarks.', kindStart))

// status: the soft-hyphen status lookup answer: true / false (enabled), 'none' (no status) or 'throw'.
// opts.onKeys(keys, st): what posting keys does (dev-board#2825: Enter ends the cell edit by setting st.status = false).
function worker(status, opts = {}) {
  const st = { logs: [], status, keys: [], selected: [], posts: [] }
  // opts.range: the user had a range marked (B2:B4), not one cell
  // opts.rule: the selection has a validity rule ('WHOLE'); opts.partRule: only one part of the range has one
  const validation = type => ({ getPropertyValue: name => { assert.equal(name, 'Type'); return type } })
  const parts = { getCount: () => 2, getByIndex: i => ({ getPropertyValue: () => validation(i === 1 && opts.partRule ? 'WHOLE' : 'ANY') }) }
  const sheetRange = { getPropertyValue: name => { assert.equal(name, 'Validation'); return validation(opts.rule || 'ANY') }, getCellFormatRanges: () => parts }
  const selection = opts.range
    ? { name: 'B2:B4', supportsService: n => n === 'com.sun.star.sheet.SheetCellRange', ...sheetRange }
    : { name: 'B3', supportsService: n => n === 'com.sun.star.sheet.SheetCell' || n === 'com.sun.star.sheet.SheetCellRange', ...sheetRange }
  const noSelection = { name: 'empty SheetCellRanges' }
  const ctrl = { getSelection: () => selection, select: s => { st.selected.push(s); return true } }
  // a sheet whose cell reads as empty: what the model holds while the typed text is still in the cell editor
  const cell = { getType: () => 'EMPTY' }
  const xModel = {
    isModified: () => false,
    getSheets: () => ({ getByIndex: () => ({ getCellByPosition: () => cell }) }),
    createInstance: name => { assert.equal(name, 'com.sun.star.sheet.SheetCellRanges'); return noSelection },
  }
  const env = {
    st, xModel, nativeKeyDoc: () => true, isImpressDoc: () => false, isCalcDoc: () => true, context: {},
    css: { awt: { Toolkit: { create: () => ({ processEventsToIdle() {} }) } }, table: { CellContentType: { EMPTY: 'EMPTY' } }, sheet: { ValidationType: { ANY: 'ANY' } } },
    unoEnumVal: v => v, enumEq: (a, b) => a === b, colLetterOf: () => 'A', releaseUno() {},
    unoCommandStatus: name => {
      assert.equal(name, '.uno:InsertSoftHyphen')
      if (st.status === 'throw') throw new Error('status failed')
      if (st.status === 'none') return null
      return { enabled: st.status }
    },
    impressTextEditState: () => false, impressTextEditing: () => false, impressEditEnded() {},
    postNativeKeys: keys => { st.keys.push(...keys.map(k => k.shift ? 'Shift+' + k.key : k.key)); if (opts.onKeys) opts.onKeys(keys, st) },
    ctrl, selection, noSelection, post: (cmd, data) => st.posts.push([cmd, data]), docSeq: 7,
    log: m => st.logs.push(m), errStr: e => String(e && e.message || e), docKindOf: () => 'calc',
  }
  return new Function(...Object.keys(env),
    'let nativeKeysPending = false, impressEditSaved = false, impressEditTyped = false, inputSinceExport = false;\n' +
    'const lastEdited = { model: xModel, kind: "calc", sheet: 0, col: 0, row: 0 };\n' +
    drainSrc + '\n' + cellSrc + '\n' + settleSrc + '\n' + expectSrc +
    '\nreturn { st, selection, noSelection, reportCalcCellEdit, trackCalcEditKeys, expectation: lastEditedExpectation, kinds: {\n' + kindSrc + '\n} };')(...Object.values(env))
}
// The user types into the selected cell (opens the edit): the keys the worker would post, followed by trackCalcEditKeys
// (called by the real postNativeKeys before the keys are applied, when no cell is being edited yet).
function typed(w, text, keys = Array.from(text).map(ch => ({ ch }))) {
  const st = w.st.status; w.st.status = false; w.trackCalcEditKeys(keys); w.st.status = st
  return w
}

test('a cell still being typed into: ordinary settle (Cmd+S) is not settled, CELL_EDIT_NOT_ENDED', () => {
  const res = worker(true).kinds.get_doc_kind({ settle: true })
  assert.equal(res.success, true)
  assert.equal(res.settled, false)
  assert.equal(res.code, 'CELL_EDIT_NOT_ENDED')
})

test('a cell still being typed into: a closing settle is not settled either (close and quit keep the editor)', () => {
  const res = worker(true).kinds.get_doc_kind({ settle: true, endTextEdit: true })
  assert.equal(res.settled, false)
  assert.equal(res.code, 'CELL_EDIT_NOT_ENDED')
})

test('no cell being typed into: settled', () => {
  const res = worker(false).kinds.get_doc_kind({ settle: true })
  assert.equal(res.settled, true)
  assert.equal(res.code, undefined)
})

test('the engine does not say (status lookup throws or gives nothing): unknown, not "not editing"', () => {
  for (const status of ['throw', 'none']) {
    const res = worker(status).kinds.get_doc_kind({ settle: true })
    assert.equal(res.settled, false, status)
    assert.equal(res.code, 'TEXT_EDIT_UNKNOWN', status)
  }
})

test('the export expectation: typing pending, unknown kept distinct', () => {
  assert.deepEqual(worker(true).expectation(), { kind: 'calc', pending: true })
  for (const status of ['throw', 'none']) assert.deepEqual(worker(status).expectation(), { kind: 'calc', unknown: true }, status)
})

// dev-board#2825: an explicit save (Cmd+S, closing the tab, quitting) commits the open cell for the user
test('commitCell: the open cell is committed with Enter and the selection put back; settled', () => {
  const w = typed(worker(true, { onKeys: (keys, st) => { if (keys.some(k => k.key === 'RETURN')) st.status = false } }), '123')
  const res = w.kinds.get_doc_kind({ settle: true, commitCell: true })
  assert.equal(res.settled, true)
  assert.equal(res.committedCell, true)
  assert.deepEqual(w.st.keys, ['RETURN'])
  assert.deepEqual(w.st.selected, [w.selection, w.noSelection],
    'the cell Enter moved off is selected again, then unmarked so the next Enter moves down as usual (r2 fix 3)')
  assert.deepEqual(w.st.posts, [], 'the cell was never reported as being edited, so no change to report')
})

test('commitCell: Enter does not end the edit (a dialog, a refused value): not settled, CELL_EDIT_NOT_ENDED, no reselect', () => {
  const w = typed(worker(true), 'abc')
  const res = w.kinds.get_doc_kind({ settle: true, commitCell: true, endTextEdit: true })
  assert.equal(res.settled, false)
  assert.equal(res.code, 'CELL_EDIT_NOT_ENDED')
  assert.equal(res.committedCell, false)
  assert.deepEqual(w.st.keys, ['RETURN'])
  assert.deepEqual(w.st.selected, [])
})

test('commitCell: unknown after Enter stays unknown (never taken as committed)', () => {
  const w = typed(worker(true, { onKeys: (keys, st) => { st.status = 'none' } }), 'abc')
  const res = w.kinds.get_doc_kind({ settle: true, commitCell: true })
  assert.equal(res.settled, false)
  assert.equal(res.code, 'TEXT_EDIT_UNKNOWN')
  assert.equal(res.committedCell, false)
})

test('commitCell: no cell open, or state unknown: no key is posted', () => {
  for (const status of [false, 'none', 'throw']) {
    const w = worker(status)
    w.kinds.get_doc_kind({ settle: true, commitCell: true })
    assert.deepEqual(w.st.keys, [], String(status))
  }
})

test('without commitCell (autosave, other flushes) the open cell is left alone', () => {
  const w = worker(true)
  const res = w.kinds.get_doc_kind({ settle: true })
  assert.equal(res.code, 'CELL_EDIT_NOT_ENDED')
  assert.deepEqual(w.st.keys, [])
})

test('cell-edit is reported to the host on change only', () => {
  const w = worker(true)
  w.reportCalcCellEdit(); w.reportCalcCellEdit()
  w.st.status = false; w.reportCalcCellEdit(); w.reportCalcCellEdit()
  w.st.status = 'none'; w.reportCalcCellEdit()
  assert.deepEqual(w.st.posts, [['cell-edit', { editing: true, documentSeq: 7 }], ['cell-edit', { editing: false, documentSeq: 7 }]])
})

// dev-board#2825 r2, fix 3: a marked range keeps the range and its active cell
test('commitCell with a range marked: Shift+Enter steps the active cell back, the range is never reselected', () => {
  const w = typed(worker(true, { range: true, onKeys: (keys, st) => { if (keys.some(k => k.key === 'RETURN')) st.status = false } }), '1')
  const res = w.kinds.get_doc_kind({ settle: true, commitCell: true })
  assert.equal(res.settled, true)
  assert.equal(res.committedCell, true)
  assert.deepEqual(w.st.keys, ['RETURN', 'Shift+RETURN'], 'Enter commits and moves inside the range, Shift+Enter moves back')
  assert.deepEqual(w.st.selected, [], 'select() would put the active cell on the range start, so it is not used')
})

// dev-board#2825 r2, review item 5: Enter is never pressed for the user when it could raise a Calc dialog (a broken
// formula's correction query, a validity rule's stop box); dialogs in this build can hold the engine. The cell is left
// as it is: CELL_EDIT_NOT_ENDED, no key posted, and the bar keeps saying to press Enter.
const committing = opts => worker(true, { ...opts, onKeys: (keys, st) => { if (keys.some(k => k.key === 'RETURN')) st.status = false } })
const notCommitted = (w, why) => {
  for (const endTextEdit of [false, true]) { // Cmd+S / retry, and close / quit
    const res = w.kinds.get_doc_kind({ settle: true, commitCell: true, endTextEdit })
    assert.equal(res.settled, false, why)
    assert.equal(res.code, 'CELL_EDIT_NOT_ENDED', why)
    assert.equal(res.committedCell, false, why)
  }
  assert.deepEqual(w.st.keys, [], why + ': no Enter posted')
  assert.deepEqual(w.st.selected, [], why)
  assert.ok(w.st.logs.some(m => /not committed/.test(m)), why + ': ' + w.st.logs.join(' | '))
}

test('commitCell: a formula being typed (=A1+, or + / - not a number) is not committed', () => {
  for (const text of ['=A1+', '=SUM(A1:A3', '+A1', '-B2*2', '=']) notCommitted(typed(committing(), text), text)
})

test('commitCell: a plain number with a sign, text and digits are committed', () => {
  for (const text of ['-5', '+12.5', '-1,234.50', '50%', 'Hello', '123', '测试']) {
    const w = typed(committing(), text)
    assert.equal(w.kinds.get_doc_kind({ settle: true, commitCell: true }).committedCell, true, text)
  }
})

test('commitCell: Backspace is followed, so a formula typed and erased is judged by what is left', () => {
  const B = { key: 'BACKSPACE', ch: '\b' }
  notCommitted(typed(committing(), '', [{ ch: '1' }, B, { ch: '=' }, { ch: 'A' }]), '1, Backspace, =A')
  const w = typed(committing(), '', [{ ch: '=' }, B, { ch: '5' }])
  assert.equal(w.kinds.get_doc_kind({ settle: true, commitCell: true }).committedCell, true, '=, Backspace, 5')
})

test('commitCell: input not seen typed from its first key (double-click, F2, caret moved) is not committed', () => {
  notCommitted(committing(), 'edit opened without a key the worker saw')
  const w = committing(); w.trackCalcEditKeys([{ ch: 'x' }]) // the cell was already being edited when the key came
  notCommitted(w, 'typing into an edit opened by a double-click')
  notCommitted(typed(committing(), '', [{ ch: 'a' }, { key: 'LEFT' }, { ch: '=' }]), 'caret moved inside the edit')
})

test('commitCell: Enter, Tab or Esc end the followed edit, the next keys start a new one', () => {
  const w = typed(committing(), '', [{ ch: '=' }, { ch: '1' }, { key: 'RETURN', ch: '\r' }, { ch: '7' }])
  assert.equal(w.kinds.get_doc_kind({ settle: true, commitCell: true }).committedCell, true, '"=1" was ended by Enter, "7" is open')
  const w2 = typed(committing(), '', [{ ch: '7' }, { key: 'ESCAPE' }, { ch: '=' }])
  notCommitted(w2, 'Esc then =')
})

test('commitCell: a cell with a validity rule is not committed (a refused value stops with a dialog)', () => {
  notCommitted(typed(committing({ rule: 'WHOLE' }), '99'), 'the cell has a rule')
  notCommitted(typed(committing({ range: true, partRule: true }), '99'), 'one part of the marked range has a rule')
})

test('commitCell: the followed input is dropped once the edit ends, and after a commit', () => {
  const w = typed(committing(), '12')
  w.st.status = false; w.reportCalcCellEdit() // the edit ended by a click on another cell
  w.st.status = true // a new edit opened by a double-click: not seen typed
  notCommitted(w, 'old input after the edit ended')
  const w2 = typed(committing(), '12')
  assert.equal(w2.kinds.get_doc_kind({ settle: true, commitCell: true }).committedCell, true)
  w2.st.status = true; w2.st.keys.length = 0; w2.st.selected.length = 0
  notCommitted(w2, 'the input of the committed cell is not reused')
})
