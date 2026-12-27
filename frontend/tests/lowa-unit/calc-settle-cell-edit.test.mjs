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
function worker(status) {
  const st = { logs: [] }
  // a sheet whose cell reads as empty: what the model holds while the typed text is still in the cell editor
  const cell = { getType: () => 'EMPTY' }
  const xModel = { getSheets: () => ({ getByIndex: () => ({ getCellByPosition: () => cell }) }) }
  const env = {
    st, xModel, nativeKeyDoc: () => true, isImpressDoc: () => false, isCalcDoc: () => true, context: {},
    css: { awt: { Toolkit: { create: () => ({ processEventsToIdle() {} }) } }, table: { CellContentType: { EMPTY: 'EMPTY' } } },
    unoEnumVal: v => v, enumEq: (a, b) => a === b, colLetterOf: () => 'A', releaseUno() {},
    unoCommandStatus: name => {
      assert.equal(name, '.uno:InsertSoftHyphen')
      if (status === 'throw') throw new Error('status failed')
      if (status === 'none') return null
      return { enabled: status }
    },
    impressTextEditState: () => false, impressTextEditing: () => false, impressEditEnded() {}, postNativeKeys() {},
    log: m => st.logs.push(m), errStr: e => String(e && e.message || e), docKindOf: () => 'calc',
  }
  return new Function(...Object.keys(env),
    'let nativeKeysPending = false, impressEditSaved = false, impressEditTyped = false, inputSinceExport = false;\n' +
    'const lastEdited = { model: xModel, kind: "calc", sheet: 0, col: 0, row: 0 };\n' +
    drainSrc + '\n' + cellSrc + '\n' + settleSrc + '\n' + expectSrc +
    '\nreturn { expectation: lastEditedExpectation, kinds: {\n' + kindSrc + '\n} };')(...Object.values(env))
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
