// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// #2657 block 2: after an export the worker tells the host what the saved bytes must hold for the place typed into
// last (lastEditedExpectation). Pending input, an emptied cell, a formula and an unreadable model each need their own
// answer: none of them may come back as "nothing to check".
// OFFICE_THREAD_SOURCE=<file> runs the same checks on another worker source (negative control).
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
const file = process.env.OFFICE_THREAD_SOURCE || new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url)
const source = fs.readFileSync(file, 'utf8')
const start = source.indexOf('let lastEdited = null;')
const end = source.indexOf("// One read of every shape's text on the given slides.")
assert.ok(start > 0 && end > start, 'lastEditedExpectation found in the worker source')
const src = source.slice(start, end)

const T = { EMPTY: 0, VALUE: 1, TEXT: 2, FORMULA: 3 }
function harness({ kind = 'calc', editing = false, cellEditing = false, cell = null, texts = [], throws = false } = {}) {
  const model = { id: 'doc' }
  const st = { logs: [], released: 0 }
  const env = {
    xModel: model, ctrl: {},
    isImpressDoc: () => kind === 'impress', isCalcDoc: () => kind === 'calc',
    impressTextEditing: () => editing,
    readSlideShapeTexts: () => texts,
    unoCommandStatus: cmd => (cmd === '.uno:InsertSoftHyphen' ? { enabled: cellEditing } : null),
    unoEnumVal: v => v, enumEq: (a, b) => a === b,
    css: { table: { CellContentType: T }, sheet: { FormulaResult: { VALUE: 1, STRING: 2 } } },
    colLetterOf: c => String.fromCharCode(65 + c),
    releaseUno: () => { st.released++ }, log: m => st.logs.push(m), errStr: e => String(e && e.message || e),
  }
  const sheet = {
    getCellByPosition: () => { if (throws) throw new Error('disposed'); return cell },
    getName: () => 'S1',
  }
  env.xModel.getSheets = () => ({ getByIndex: () => sheet, getElementNames: () => ['S1'] })
  const api = new Function(...Object.keys(env),
    'let impressEditSaved = false;\n' + src +
    '\nreturn { set(v) { lastEdited = v }, expect: lastEditedExpectation, saved: () => impressEditSaved };')(...Object.values(env))
  return { st, api, model }
}
const calcCell = (type, extra = {}) => ({
  getType: () => type, getValue: () => extra.value ?? 0, getString: () => extra.text ?? '',
  getFormula: () => extra.formula ?? '', getError: () => extra.error ?? 0,
  getPropertyValue: n => (n === 'FormulaResultType' ? (extra.resultType ?? 1) : null),
})

test('nothing typed: nothing to check', () => {
  const { api } = harness()
  assert.equal(api.expect(), null)
})

test('typed into another document (the model was replaced): nothing to check', () => {
  const { api } = harness({ cell: calcCell(T.TEXT, { text: 'x' }) })
  api.set({ model: { other: true }, kind: 'calc', sheet: 0, col: 0, row: 0 })
  assert.equal(api.expect(), null)
})

test('PPT text still being edited: pending, never "nothing to check"', () => {
  const h = harness({ kind: 'impress', editing: true }); h.api.set({ model: h.model, kind: 'impress', slide: 0 })
  assert.deepEqual(h.api.expect(), { kind: 'impress', pending: true })
})

test('PPT text deleted from every shape: an empty list to compare, not "nothing to check"', () => {
  const h = harness({ kind: 'impress', texts: ['', ''] })
  h.api.set({ model: h.model, kind: 'impress', slide: 2 })
  assert.deepEqual(h.api.expect(), { kind: 'impress', slide: 2, texts: [] })
})

test('PPT shape texts are kept one entry a shape (whitespace-only text is still text)', () => {
  const h = harness({ kind: 'impress', texts: ['Title', '', ' '] })
  h.api.set({ model: h.model, kind: 'impress', slide: 0 })
  assert.deepEqual(h.api.expect(), { kind: 'impress', slide: 0, texts: ['Title', ' '] })
})

test('Calc cell still being typed into: pending', () => {
  const h = harness({ cellEditing: true, cell: calcCell(T.TEXT, { text: 'old' }) })
  h.api.set({ model: h.model, kind: 'calc', sheet: 0, col: 1, row: 4 })
  assert.deepEqual(h.api.expect(), { kind: 'calc', pending: true })
})

test('Calc cell cleared: empty, so the saved cell must be empty too', () => {
  const h = harness({ cell: calcCell(T.EMPTY) })
  h.api.set({ model: h.model, kind: 'calc', sheet: 0, col: 1, row: 4 })
  assert.deepEqual(h.api.expect(), { kind: 'calc', sheet: 0, cell: 'B5', empty: true })
})

test('Calc number: the value', () => {
  const h = harness({ cell: calcCell(T.VALUE, { value: 42 }) })
  h.api.set({ model: h.model, kind: 'calc', sheet: 0, col: 0, row: 0 })
  assert.deepEqual(h.api.expect(), { kind: 'calc', sheet: 0, cell: 'A1', value: 42 })
})

test('Calc formula with a number result: the formula and its value', () => {
  const h = harness({ cell: calcCell(T.FORMULA, { formula: '=SUM(A1:A2)', value: 7, resultType: 1 }) })
  h.api.set({ model: h.model, kind: 'calc', sheet: 0, col: 2, row: 0 })
  assert.deepEqual(h.api.expect(), { kind: 'calc', sheet: 0, cell: 'C1', formula: '=SUM(A1:A2)', value: 7 })
})

test('Calc formula with a text result: the formula and its text', () => {
  const h = harness({ cell: calcCell(T.FORMULA, { formula: '=A1&"x"', text: 'ax', resultType: 2 }) })
  h.api.set({ model: h.model, kind: 'calc', sheet: 0, col: 2, row: 0 })
  assert.deepEqual(h.api.expect(), { kind: 'calc', sheet: 0, cell: 'C1', formula: '=A1&"x"', text: 'ax' })
})

test('Calc model cannot be read: unknown, never "nothing to check"', () => {
  const h = harness({ throws: true })
  h.api.set({ model: h.model, kind: 'calc', sheet: 0, col: 0, row: 0 })
  assert.deepEqual(h.api.expect(), { kind: 'calc', unknown: true })
})
