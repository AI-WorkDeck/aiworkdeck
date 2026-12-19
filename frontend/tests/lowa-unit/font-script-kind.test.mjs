// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2519: which script the toolbar font box follows (pure part of get_ui_state).
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'

const worker = fs.readFileSync(new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url), 'utf8')
const from = worker.indexOf('const SCRIPT_KIND = '), to = worker.indexOf('const SCRIPT_READ_CHARS', from)
assert.ok(from >= 0 && to > from, 'script helpers exist in office_thread.js')
const { scriptKindAt } = new Function(worker.slice(from, to) + '\nreturn { strongScriptRuns, scriptKindAt };')()

// Stand-in for the engine BreakIterator: 1 LATIN, 2 ASIAN, 3 COMPLEX, 4 WEAK.
const typeAt = (s, i) => /[\u4e00-\u9fff]/.test(s[i]) ? 2 : /[A-Za-z]/.test(s[i]) ? 1 : /[\u0600-\u06ff]/.test(s[i]) ? 3 : 4
const endAt = (s, i, t) => { let j = i + 1; while (j < s.length && typeAt(s, j) === t) j++; return j }
const beginAt = (s, i, t) => { let j = i; while (j > 0 && typeAt(s, j - 1) === t) j--; return j }
let calls = 0
const counted = (s, i) => { calls++; return typeAt(s, i) }
const kind = (sel, before, after) => scriptKindAt(sel, before, after, counted, endAt, beginAt)

test('caret: the script of the nearest strong character before it', () => {
  assert.equal(kind('', '本合同 ', 'Party A'), 'asian')
  assert.equal(kind('', 'Party A ', '甲方'), 'latin')
  assert.equal(kind('', 'Party A 甲方', ''), 'asian')
})

test('caret at paragraph start or after weak characters only: the next strong character', () => {
  assert.equal(kind('', '', '甲方'), 'asian')
  assert.equal(kind('', '2025 ', 'Contract'), 'latin')
})

test('empty paragraph: unknown', () => {
  assert.equal(kind('', '', ''), '')
})

test('selection: one script, or mixed', () => {
  assert.equal(kind('甲方乙方', 'Party ', ''), 'asian')
  assert.equal(kind('Party', '甲方', ''), 'latin')
  assert.equal(kind('甲方 Party', '', ''), 'mixed')
  assert.equal(kind('عقد', '', ''), 'complex')
})

test('selection of weak characters only follows the text around it', () => {
  assert.equal(kind('2025', '签订于', '年'), 'asian')
  assert.equal(kind('2025', 'signed on ', ''), 'latin')
})

test('caret: reads only what it needs, from the end of the text before', () => {
  let readAfter = false
  calls = 0
  assert.equal(kind('', '本合同'.repeat(100) + ' 2025 ', () => { readAfter = true; return 'Party' }), 'asian')
  assert.equal(readAfter, false, 'text after the caret is not read when the text before decides')
  assert.ok(calls <= 3, `engine calls: ${calls}`)
})
