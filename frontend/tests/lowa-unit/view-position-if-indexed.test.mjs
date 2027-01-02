// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2193: the host notes the caret position after every save so a crash recovery can put it back.
// That note must never rebuild the paragraph index (~450 ms at 1,500 paragraphs): with ifIndexed the worker
// answers only when the index is live or parked for this view at the current revision.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
const source = readFileSync(new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url), 'utf8')
const ready = source.slice(source.indexOf('function paraIndexReady('), source.indexOf('// fn(index) 只许做读操作'))
const method = source.slice(source.indexOf('  get_view_position(p) {'), source.indexOf('  restore_view_position(p) {'))

function worker({ live = false, parked = null, owed = false, writer = true } = {}) {
  const xModel = {}, located = []
  const paraIndex = { ranges: live ? [] : null, model: live ? xModel : null }
  const parkedParaIndexes = new Map()
  if (parked) parkedParaIndexes.set('k', { model: parked.otherModel ? {} : xModel, revision: parked.revision, ranges: [] })
  const fns = new Function('xModel', 'paraIndex', 'parkedParaIndexes', 'inlineReflowOwed', 'isWriterDoc', 'locateRange', 'ctrl', `
    const reviewRevision = 5; function paraViewKey() { return 'k' } function caretPlace() { return null } function isCalcDoc() { return false } function isImpressDoc() { return false }
    ${ready}
    const EXEC = { ${method} };
    return { paraIndexReady, get: (p) => EXEC.get_view_position(p) }`)(
    xModel, paraIndex, parkedParaIndexes, owed ? xModel : null, () => writer,
    (r) => { located.push(r); return { paraKey: 12, start: 4 } }, { getViewCursor: () => ({}) })
  return { ...fns, located }
}

test('ready only when getParaIndex would not enumerate', () => {
  assert.equal(worker({ live: true }).paraIndexReady(), true, 'live index')
  assert.equal(worker({ parked: { revision: 5 } }).paraIndexReady(), true, 'parked for this view, current revision')
  assert.equal(worker({ parked: { revision: 4 } }).paraIndexReady(), false, 'parked but the text changed since')
  assert.equal(worker({ parked: { revision: 5, otherModel: true } }).paraIndexReady(), false, 'parked for another document')
  assert.equal(worker({ parked: { revision: 5 }, owed: true }).paraIndexReady(), false, 'an owed inline reflow would run first')
  assert.equal(worker().paraIndexReady(), false, 'no index')
})

test('ifIndexed: no index -> indexed:false without locating; with one -> the usual position', () => {
  const cold = worker()
  assert.deepEqual(cold.get({ ifIndexed: true }), { success: true, indexed: false })
  assert.equal(cold.located.length, 0, 'never locates (that would rebuild the index)')
  assert.deepEqual(worker({ live: true }).get({ ifIndexed: true }), { success: true, paragraph: 12, offset: 4 })
  assert.deepEqual(cold.get(), { success: true, paragraph: 12, offset: 4 }, 'renew paths still ask without the flag')
  assert.deepEqual(worker({ writer: false }).get({ ifIndexed: true }), { success: true }, 'Calc/Impress positions never need the index')
})
