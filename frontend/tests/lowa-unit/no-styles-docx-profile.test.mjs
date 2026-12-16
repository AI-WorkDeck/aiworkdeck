// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2357：没有样式部件的外来 docx 按正文定缺省字号——汉字占「字母 + 汉字」一半及以上用中文 Windows Word
// 的 11 磅等线、段后 8 磅、1.16 倍行距（owner 12-16 决定，dev-board#2375，G-9 实测），否则（含空文件）用英文版
// Microsoft 365 Word 的 12 磅 Aptos、段后 8 磅、1.16 倍行距。只影响屏幕，存盘不写（#2352）。
import test from 'node:test'
import assert from 'node:assert/strict'
import { loadWorkerFunctions } from './_workerFns.mjs'

const { noStylesDocxProfile } = loadWorkerFunctions(['noStylesDocxProfile'])
const pick = (t) => { const p = noStylesDocxProfile(t); return [p.lang, p.pt, p.latin, p.asian] }

test('Chinese text gets Chinese Windows Word defaults: 11 pt DengXian (等线), 8 pt after, 1.16 lines', () => {
  const p = noStylesDocxProfile('甲方应在收到货物后七日内完成验收。')
  assert.deepEqual([p.lang, p.pt, p.latin, p.asian, p.afterMm, p.linePct], ['zh', 11, '等线', '等线', 282, 116])
})

test('English text gets English Microsoft 365 Word defaults: 12 pt Aptos, 8 pt after, 1.16 lines', () => {
  const p = noStylesDocxProfile('The Buyer shall inspect the goods within seven days.')
  assert.deepEqual([p.lang, p.pt, p.latin, p.asian, p.afterMm, p.linePct], ['en', 12, 'Aptos', 'DengXian', 282, 116])
})

test('mixed text: Chinese characters at half or more of the letters decide Chinese, less decides English', () => {
  assert.equal(noStylesDocxProfile('合同abc').lang, 'en') // 2 汉字 / 5
  assert.equal(noStylesDocxProfile('合同条款ab').lang, 'zh') // 4 / 6
  assert.equal(noStylesDocxProfile('合同ab').lang, 'zh') // 2 / 4，正好一半
  assert.equal(noStylesDocxProfile('第1条 甲方 Party A shall pay.').lang, 'en')
  assert.equal(noStylesDocxProfile('第1条 甲方应于签约后付款，Party A。').lang, 'zh')
})

test('digits, punctuation and spaces do not count; an empty file gets the English defaults', () => {
  assert.equal(noStylesDocxProfile('').lang, 'en')
  assert.equal(noStylesDocxProfile('  1. 2023-01-01 ，。！ ').lang, 'en')
  assert.equal(noStylesDocxProfile('合同 2023-01-01 ¥100,000.00').lang, 'zh')
})

test('Japanese kana and Korean hangul are letters but not Chinese characters', () => {
  assert.equal(noStylesDocxProfile('けいやくしょ契約').lang, 'en') // 2 汉字 / 8
  assert.equal(noStylesDocxProfile('계약서').lang, 'en')
})
