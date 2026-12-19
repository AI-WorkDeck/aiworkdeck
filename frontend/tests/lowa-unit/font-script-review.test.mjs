// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2519 review of PR 2424: line breaks/tabs are not a script, a selection that was not
// read in full is unknown, and Calc numbers are read.
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'

const worker = fs.readFileSync(process.env.FONT_SCRIPT_WORKER || new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url), 'utf8')
const from = worker.indexOf('const SCRIPT_KIND = '), to = worker.indexOf('// 中文字号名 → 磅值映射', from)
assert.ok(from >= 0 && to > from, 'script helpers exist in office_thread.js')

// Same classes the real engine BreakIterator (LOWA r11) returns, probed 2026-12-19:
// ' ' U+00A0 U+2029 -> 4 WEAK; '\t' '\r' '\n' U+000B, ASCII digits, ',' -> 1 LATIN; CJK, '（', U+3000 -> 2 ASIAN.
const typeOf = (c) => /[\u4e00-\u9fff\u3000-\u303f\uff00-\uffef]/.test(c) ? 2
  : /[\u0600-\u06ff]/.test(c) ? 3 : /[ \u00a0\u2029]/.test(c) ? 4 : 1
const bi = {
  getScriptType: (s, i) => typeOf(s[i]),
  endOfScript: (s, i, t) => { let j = i + 1; while (j < s.length && typeOf(s[j]) === t) j++; return j },
  beginOfScript: (s, i, t) => { let j = i; while (j > 0 && typeOf(s[j - 1]) === t) j--; return j },
}
const api = new Function('scriptBreakIterator', 'releaseUno', 'shapeText',
  worker.slice(from, to) + '\nreturn { scriptKindAt, engineScriptKind, calcScriptKind, impressScriptKind };')(() => bi, () => {}, () => '')
const kind = (sel, before = '', after = '') => api.engineScriptKind(sel, before, after)

// Fake UNO text: cursor moves are all-or-nothing, as in Impress shapes and Calc cells on the engine.
function fakeText(str) {
  return {
    createTextCursor() {
      let anchor = 0, pos = 0
      const move = (to, expand) => { pos = to; if (!expand) anchor = to }
      return {
        gotoStart(x) { move(0, x) }, gotoEnd(x) { move(str.length, x) },
        goRight(n, x) { if (pos + n > str.length) return false; move(pos + n, x); return true },
        goLeft(n, x) { if (pos - n < 0) return false; move(pos - n, x); return true },
        getString() { return str.slice(Math.min(anchor, pos), Math.max(anchor, pos)) },
      }
    },
    getString() { return str },
  }
}

test('a tab before the caret does not make Chinese text Latin', () => {
  assert.equal(kind('', '附件清单\t', '甲方盖章'), 'asian')
  assert.equal(kind('', '甲方\r\n', ''), 'asian')
})

test('a selection over several Chinese lines or paragraphs is Chinese, not mixed', () => {
  assert.equal(kind('本合同由甲乙双方签订。\n附件清单\t甲方盖章'), 'asian')
  assert.equal(kind('第一行中文标题\r\n第二行中文副标题'), 'asian')
  assert.equal(kind('第一行\u2029第二行'), 'asian')
})

test('Calc: several Chinese cells are Chinese', () => {
  const selInfo = { rowCount: 2, colCount: 1, cell: null, selRange: { getDataArray: () => [['注册资本'], ['实缴资本']] } }
  assert.equal(api.calcScriptKind(selInfo), 'asian')
})

test('Calc: number cells are read (digits are drawn with the Western font)', () => {
  const selInfo = { rowCount: 2, colCount: 2, cell: null, selRange: { getDataArray: () => [['注册资本', 1000], ['实缴资本', 800]] } }
  assert.equal(api.calcScriptKind(selInfo), 'mixed')
})

test('Calc: more cells than are read is unknown, not the script of the first cell', () => {
  let read = false
  const selInfo = { rowCount: 210, colCount: 1, cell: fakeText('注册资本'), selRange: { getDataArray: () => { read = true; return [] } } }
  assert.equal(api.calcScriptKind(selInfo), '')
  assert.equal(read, false, 'an oversize range is not read at all')
})

test('a long selection that was only sampled is unknown unless the sample is already mixed', () => {
  assert.equal(kind({ text: '甲'.repeat(400) + ' ' + '乙'.repeat(400), partial: true }), '')
  assert.equal(kind({ text: '甲'.repeat(400) + ' ' + 'Party', partial: true }), 'mixed')
  assert.equal(kind({ text: '甲'.repeat(10), partial: false }), 'asian')
})

test('PPT: a text box longer than the two read ends is unknown', () => {
  const middle = '甲'.repeat(476) + 'Important English Clause' + '乙'.repeat(476)
  assert.equal(api.impressScriptKind({ getText: () => fakeText(middle) }, null), '')
  assert.equal(api.impressScriptKind({ getText: () => fakeText('甲'.repeat(700)) }, null), 'asian', 'up to 800 chars is read in full')
  assert.equal(api.impressScriptKind({ getText: () => fakeText('第一行中文标题\n第二行中文副标题') }, null), 'asian')
})

test('Calc: number cells are read even where line breaks are already weak (isolates the number read)', () => {
  const weakBreaks = (c) => /[\r\n\t]/.test(c) ? 4 : typeOf(c)
  const bi2 = {
    getScriptType: (s, i) => weakBreaks(s[i]),
    endOfScript: (s, i, t) => { let j = i + 1; while (j < s.length && weakBreaks(s[j]) === t) j++; return j },
    beginOfScript: (s, i, t) => { let j = i; while (j > 0 && weakBreaks(s[j - 1]) === t) j--; return j },
  }
  const api2 = new Function('scriptBreakIterator', 'releaseUno', 'shapeText',
    worker.slice(from, to) + '\nreturn { calcScriptKind };')(() => bi2, () => {}, () => '')
  const selInfo = { rowCount: 1, colCount: 2, cell: null, selRange: { getDataArray: () => [['注册资本', 1000]] } }
  assert.equal(api2.calcScriptKind(selInfo), 'mixed')
})
