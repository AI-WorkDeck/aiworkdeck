// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#3097: the edits of a text with soft line breaks (bold clause title and body in one paragraph), and which
// format new text belongs to. The real engine is covered by lowa-e2e/soft-break-redline.mjs.
import test from 'node:test'
import assert from 'node:assert/strict'
import { loadWorkerFunctions, WORKER } from './_workerFns.mjs'
import fs from 'node:fs'

const src = fs.readFileSync(WORKER, 'utf8')
const from = src.indexOf('const MINIMAL_EDITS_MAX_D ='), to = src.indexOf('// —— 最小修订比对', from)
const { lineEdits, wordEdits } = new Function(src.slice(from, to) + '\nreturn { lineEdits, wordEdits }')()
const { splitByFormat } = loadWorkerFunctions(['splitByFormat'])

const apply = (text, edits) => edits.reduce((s, e) => s.slice(0, e.start) + e.insText + s.slice(e.start + e.delLen), text)
const shown = (text, edits) => edits.reduce((s, e) => s.slice(0, e.start) + (e.delLen ? '[-' + s.substr(e.start, e.delLen) + '-]' : '') +
  (e.insText ? '[+' + e.insText + '+]' : '') + s.slice(e.start + e.delLen), text)

test('a title and a body in one paragraph: only the changed words, never across the break', () => {
  for (const [old, want] of [
    ['第二条 费用\n总额为300,000元。甲方应在3日内付款。', '第二条 费用\n总额为300,000元。甲方应在[-3-][+15+]日内付款。'],
    ['第二条 费用\n服务费为三万元。', '第二条 [-费用-][+价款+]\n[-服务费-][+报酬+]为三万元。'],
    ['2. Fees\nThe Buyer shall pay.', '2. Fees\nThe [-Buyer-][+Seller+] shall pay.'],
    ['标题\n一\n二\n三', '标题\n一\n[-二\n-]三'],
    ['标题\n一', '标题\n一[+\n二+]']
  ]) {
    const text = want.replace(/\[-[^\]]*-\]/g, '').replace(/\[\+([^\]]*)\+\]/g, '$1')
    const edits = lineEdits(old, text)
    assert.equal(shown(old, edits), want)
    assert.equal(apply(old, edits), text)
  }
})

test('a line that keeps next to nothing is replaced whole, the title stays', () => {
  const old = '第六条 争议解决\n因本协议引起的争议，双方应协商解决；协商不成的，提交乙方所在地人民法院诉讼解决。'
  const text = '第六条 争议解决\n凡与本合同有关的一切纠纷，均应提交北京仲裁委员会，按照申请仲裁时该会现行有效的规则进行仲裁，裁决是终局的。'
  const edits = lineEdits(old, text)
  assert.equal(edits.length, 1)
  assert.equal(edits[0].start, '第六条 争议解决\n'.length)
  assert.equal(apply(old, edits), text)
})

test('a sentence that stays is in no edit, whatever changes around it', () => {
  for (const [old, want] of [
    ['付款前乙方应开具发票。甲方应在三日内付款。验收后甲方应付清尾款。', '[-付款前乙方应开具发票-][+服务费为三万元+]。甲方应在三日内付款。[-验收后甲方应付清尾款。-]'],
    ['税费由乙方承担。甲方应在三日内验收。乙方应交付底稿。', '[-税费由乙方承担-][+甲方应在三日内付款+]。甲方应在三日内验收。[-乙方应交付底稿。-]'],
    ['标题\n因本协议引起的争议，由乙方所在地人民法院管辖。本条单独有效。', '标题\n[-因本协议引起的争议，由乙方所在地人民法院管辖。-][+凡与合同有关的纠纷，均提交北京仲裁委员会仲裁。+]本条单独有效。'],
    ['The Buyer shall pay. No interest is due. The Seller delivers.', 'The Buyer shall pay. No interest is due.[- The Seller delivers.-]']
  ]) {
    const text = want.replace(/\[-[^\]]*-\]/g, '').replace(/\[\+([^\]]*)\+\]/g, '$1')
    assert.equal(shown(old, lineEdits(old, text)), want)
  }
})

test('without a line break it is wordEdits', () => {
  for (const [a, b] of [['甲方应付三万元', '乙方应付五万元'], ['Buyer shall pay Seller', 'Seller shall pay Buyer'], ['相同', '相同']]) {
    assert.deepEqual(lineEdits(a, b), wordEdits(a, b))
  }
})

test('any text of lines comes out right, right to left and apart from each other', () => {
  let seed = 7
  const pick = (n) => (seed = (seed * 48271) % 2147483647) % n
  const line = () => Array.from({ length: pick(7) }, () => ['甲', '乙', '方', ' ', 'pay', '3', '，'][pick(7)]).join('')
  const lines = () => Array.from({ length: 1 + pick(5) }, line)
  for (let n = 0; n < 20000; n++) {
    const a = lines(), b = pick(2) ? lines() : a.map((x) => pick(3) ? x : line()).filter(() => pick(6))
    const old = a.join('\n'), text = b.join('\n'), edits = lineEdits(old, text)
    assert.equal(apply(old, edits), text, JSON.stringify([old, text]))
    for (let k = 1; k < edits.length; k++) assert.ok(edits[k].start + edits[k].delLen <= edits[k - 1].start, JSON.stringify([old, text]))
  }
})

test('new text over a title and a body is shared out where the title ended', () => {
  assert.deepEqual(splitByFormat(['费用：', '报酬'], '价款：总价'), [3, 2])
  assert.deepEqual(splitByFormat(['费用\n', '服务费'], '价款\n报酬'), [3, 2])
  assert.deepEqual(splitByFormat(['三十', '日内交付'], '六十日内'), [0, 4])
  assert.deepEqual(splitByFormat(['费用：', '报酬'], ''), [0, 0])
})

test('formats written out before the text is struck go back when the text is not written', () => {
  const { pinCharFormat, writeCharFormat } = loadWorkerFunctions(['pinCharFormat', 'writeCharFormat', 'setPropsBatch'], {
    xModel: { on: true, setPropertyValue(_, on) { this.on = on; log.push(on) } },
    recordChangesState: (m) => m.on, log() {}, errStr: String
  })
  const log = [], own = {}
  const range = { // refuses the whole batch over one property, as the engine does
    setPropertyValues(names, values) { if (names.includes('CharColor')) throw new Error('refused'); names.forEach((n, k) => { own[n] = values[k] }) },
    setPropertyValue(name, value) { if (name === 'CharColor') throw new Error('refused'); own[name] = value },
    setPropertyToDefault(name) { delete own[name] }
  }
  const pins = [{ range, props: [{ name: 'CharWeight', value: 100 }, { name: 'CharStyleName', value: '' }] }]
  pinCharFormat(pins)
  assert.deepEqual(own, { CharWeight: 100 })
  pinCharFormat(pins, true)
  assert.deepEqual(own, {})
  assert.deepEqual(log, [false, true, false, true])
  writeCharFormat(range, [{ name: 'CharColor', value: 1 }, { name: 'CharHeight', value: 11 }])
  assert.deepEqual(own, { CharHeight: 11 }, 'one refused property does not hold up the others')
})
