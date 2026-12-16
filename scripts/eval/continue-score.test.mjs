// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { dupOf, scoreDraft, summarize } from './continue-score.mjs'

const FULL = '一、仲裁申请。劳动者应当在知道权利被侵害之日起一年内提出仲裁申请。二、证据准备。需要准备劳动合同、工资流水和考勤记录等材料。'
const PARTIAL = FULL.slice(0, 40)
const GOOD = '起一年内提出仲裁申请。二、证据准备。需要准备劳动合同、工资流水和考勤记录等材料。'
const ok = { raw: { dup: false }, shown: { dup: false } }
const dup = { raw: { dup: true }, shown: { dup: true } }

// dev-board#2295: a thinking provider returned content "" and the eval scored it as "restarted"
test('空稿不算重复：草稿为空时 restarted 不能恒真', () => {
  assert.equal(dupOf('', '', '任意续写内容，这里有足够长的一句话。').restarted, false)
  assert.equal(dupOf('', '', '').dup, false)
})
test('空草稿、空续写记为错误行，不计重复', () => {
  assert.deepEqual(scoreDraft('', '', ''), { error: 'empty draft' })
  assert.deepEqual(scoreDraft(FULL, PARTIAL, '  \n'), { error: 'empty continuation' })
})
test('正常接续不算重复；从头重写算重复', () => {
  assert.equal(scoreDraft(FULL, PARTIAL, GOOD).raw.dup, false)
  assert.equal(scoreDraft(FULL, PARTIAL, FULL).raw.restarted, true)
})
test('重复率只按有效行算；空回复超过 20% 判 INVALID', () => {
  const err = { error: 'empty draft' }
  const pass = summarize([...Array(10).fill(ok), err, err]) // 2/12 empty = 17%: still scored
  assert.equal(pass.verdict, 'PASS'); assert.equal(pass.scored, 10); assert.equal(pass.shown, 0)
  assert.equal(summarize([...Array(8).fill(ok), dup, dup, err, err]).verdict, 'FAIL') // 2/10 = 20% is not < 15%
  // dev-board#2439: the nightly's 36 drafts against 15 %: 5 duplicates pass, 6 fail
  assert.equal(summarize([...Array(31).fill(ok), ...Array(5).fill(dup)]).verdict, 'PASS') // 13.9%
  assert.equal(summarize([...Array(30).fill(ok), ...Array(6).fill(dup)]).verdict, 'FAIL') // 16.7%
  assert.equal(summarize([...Array(9).fill(ok), err, err, err]).verdict, 'INVALID') // 3/12 = 25% empty
  assert.equal(summarize([]).verdict, 'INVALID')
})

// X39 nightly 12-16, paid run case 1: the letter's lawyer line appears in the header and again in the signature
test('a placeholder line repeated in the closing signature is not a duplicate', () => {
  const partial = '**致：** [公司名称]\n**承办律师：** [律师姓名]\n\n一、事实\n贵司于2026年3月签订合同，至今拖欠货款三十二万元，经多次催告仍未支付，'
  const cont = '已构成违约。\n\n特此函告。\n\n[律师事务所名称]（盖章）\n承办律师：[律师姓名]\n联系电话：[电话]'
  const r = dupOf(partial + cont, partial, cont)
  assert.equal(r.repeated, 0)
  assert.equal(r.dup, false)
})

test('a repeated content sentence still counts next to a placeholder line', () => {
  const partial = '**承办律师：** [律师姓名]\n\n贵司于2026年3月签订合同，至今拖欠货款三十二万元，经多次催告仍未支付。\n二、'
  const cont = '法律依据\n贵司于2026年3月签订合同，至今拖欠货款三十二万元，经多次催告仍未支付。\n承办律师：[律师姓名]'
  const r = dupOf(partial + cont, partial, cont)
  assert.equal(r.repeated, 1, 'the content sentence, not the placeholder line')
  assert.equal(r.dup, true)
})


// #2364 review (P1): only a standalone signature field is skipped. A whole obligation with a blank inside it is content.
for (const slot of ['[付款期限]', '＿＿日', '___日', '十日']) {
  test(`a repeated obligation with ${slot} inside the sentence is still a duplicate`, () => {
    const sentence = `乙方应在${slot}内支付全部货款并承担逾期付款责任。`
    const partial = `本协议由双方在平等自愿的基础上签署。\n${sentence}\n甲方应配合办理相关手续，`
    const cont = `并及时提供必要材料。\n${sentence}\n双方另行约定争议解决方式。`
    const r = scoreDraft(partial + cont, partial, cont)
    assert.equal(r.raw.repeated, 1)
    assert.equal(r.shown.dup, true)
  })
}
test('a label-only field with extra text after the blank is content, not a signature field', () => {
  const partial = '前言部分内容，双方协商一致。\n付款期限：[付款期限]内一次性付清全部货款。\n其他事项，'
  const cont = '另行约定。\n付款期限：[付款期限]内一次性付清全部货款。'
  assert.equal(dupOf(partial + cont, partial, cont).dup, true)
})
