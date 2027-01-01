// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#3203: four numbers per opened document, written when typing stops. The record carries no key and no name.
import { test, mock } from 'node:test'
import assert from 'node:assert/strict'
import { createEditorKeyCounts, keyCountsOn } from '../../src/utils/editorKeyCounts.js'

const flush = async () => { for (let i = 0; i < 10; i++) await Promise.resolve() }
function counter(t, ask) {
  mock.timers.enable({ apis: ['setTimeout', 'Date'], now: 1000 }); t.after(() => mock.timers.reset())
  const lines = [], keys = createEditorKeyCounts({ write: l => lines.push(l), ask })
  return { lines, keys, later: async ms => { mock.timers.tick(ms); await flush() } }
}

test('off unless the build turns it on', () => assert.equal(keyCountsOn(), false))

test('one line with the totals when typing stops, a new segment for the next document', async t => {
  const { lines, keys, later } = counter(t, async () => ({ n: 2, first: 1, last: 2 }))
  keys.page(); await later(500); keys.editor(); keys.editor(); keys.beside(); await later(1900); assert.equal(lines.length, 0)
  await later(200)
  assert.deepEqual(lines, [{ open: lines[0].open, page: { n: 1, first: 1000, last: 1000 }, editor: { n: 2, first: 1500, last: 1500 }, beside: { n: 1, first: 1500, last: 1500 }, engine: { n: 2, first: 1, last: 2 } }])
  keys.end(); assert.equal(lines.length, 1, 'nothing new to write')
  keys.editor(); await later(2000)
  assert.equal(lines[1].editor.n, 1); assert.notEqual(lines[1].open, lines[0].open)
})

test('the engine does not answer: written at once without its number, and again when it does', async t => {
  let engine = null
  const { lines, keys, later } = counter(t, async () => engine)
  keys.editor(); await later(2000); assert.equal(lines[0].engine, null)
  await later(5000); assert.equal(lines.length, 1, 'not the same line again')
  engine = { n: 1, first: 1, last: 1 }; await later(5000); assert.equal(lines[1].engine.n, 1)
  await later(60000); assert.equal(lines.length, 2)
})

test('the document is closed, or the engine is gone, before typing stopped: what was counted is written', async t => {
  const { lines, keys, later } = counter(t, async () => null)
  keys.editor(); keys.end(); await later(9000)
  assert.equal(lines.length, 1); assert.equal(lines[0].editor.n, 1); assert.equal(lines[0].engine, null)
})
