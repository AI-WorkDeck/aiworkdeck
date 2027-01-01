// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Totals of a table that did not follow the user's change (dev-board#3118): what the host shows of what a save tells.
// What the engine tells: tests/lowa-e2e/docx-field-text.mjs, 'totals that did not follow'.
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'

const vue = fs.readFileSync(new URL('../../src/components/LibreOfficeEditor.vue', import.meta.url), 'utf8')
const from = vue.indexOf('    noteStaleTotals(totals, session) {'), body = vue.slice(from, vue.indexOf('\n    },\n', from) + 6)
const { noteStaleTotals } = new Function(`return ({${body}})`)()
const total = (value, table = 1) => ({ table, shown: '300', value })
const run = (...saves) => {
  const vm = { staleTotals: [], _totalsTold: null }
  return saves.map(([totals, session = 'a', close]) => { noteStaleTotals.call(vm, totals, session); const seen = vm.staleTotals; if (close) vm.staleTotals = []; return seen })
}

test('told once per opening, with the numbers of the latest save, and withdrawn when they are right', () => {
  assert.deepEqual(run([[]], [[total('600')]], [[total('700')]], [[]], [[total('800')]]), [[], [total('600')], [total('700')], [], []])
})

test('closed stays closed', () => assert.deepEqual(run([[total('600')], 'a', true], [[total('700')]]), [[total('600')], []]))

test('a file without formulas, or a check that did not work, changes nothing', () => {
  assert.deepEqual(run([undefined], [[total('600')]], [undefined]), [[], [total('600')], [total('600')]])
})

test('the same file in a new engine: the notice stays, as that engine takes the totals for the file\'s own', () => {
  assert.deepEqual(run([[total('600')]], [[], 'b'], [[total('900')], 'b']), [[total('600')], [total('600')], [total('600')]])
})

test('only a confirmed save tells, and another document starts anew', () => {
  assert.match(vue, /this\._savedOnce = true\n +this\.noteStaleTotals\(res\.staleTotals, res\.editSession\)/)
  assert.equal(vue.split(/this\.revisionsNotShown = false\n +this\.staleTotals = \[\]\n +this\._totalsTold = null\n/).length, 3)
})

test('names at most three totals, and none that is not certain or in no table of the body', () => {
  const at = vue.indexOf('    staleTotalsNamed() {'), code = vue.slice(at, vue.indexOf('\n    },\n', at) + 6)
  const { staleTotalsNamed } = new Function(`return ({${code}})`)()
  const named = staleTotals => staleTotalsNamed.call({ staleTotals })
  assert.deepEqual(named([total(''), total('600', 0), total('1'), total('2'), total('3'), total('4')]), [total('1'), total('2'), total('3')])
})
