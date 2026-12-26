// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 修订颗粒度（dev-board#365）：worker 的字符级最小 diff 必须是「删 X 插 Y」的散点片段，
// 不许把整句/整段吞成一块删除重写。用例直接抠 office_thread.js 的纯函数在 node 里跑，
// 真引擎上的修订形态由 lowa-e2e 组 11 兜底。
//   cd frontend && npm run test:lowa-unit
import test from 'node:test'
import assert from 'node:assert/strict'
import { loadWorkerFunctions } from './_workerFns.mjs'

const { minimalEdits, wordEdits, replaceAllIsSingleBlock } = loadWorkerFunctions(['myersEdits', 'numericCharAt', 'numericTokenEdits', 'wordUnits', 'wordPhraseEdits', 'minimalEdits', 'wordEdits', 'replaceAllIsSingleBlock'])

// 按 worker 的应用口径（从右到左、旧串坐标）把编辑脚本套回旧串，必须得到新串。
function applyEdits(oldStr, edits) {
  let s = oldStr
  for (const e of edits) s = s.slice(0, e.start) + e.insText + s.slice(e.start + e.delLen)
  return s
}
function assertDescending(edits) {
  for (let k = 0; k + 1 < edits.length; k++) assert.ok(edits[k].start > edits[k + 1].start, '编辑脚本必须按 start 降序（右到左应用）')
}
// 一段像样的合同正文，足够长（> 500 字）——旧实现的 DP 上限就是在这个长度上把整段吞掉的。
const CLAUSE = '乙方应当按照本合同约定的时间、地点和方式向甲方交付货物，并保证所交付货物的品种、规格、数量、质量符合本合同附件一的要求；'
const LONG_BODY = CLAUSE.repeat(12)
assert.ok(LONG_BODY.length > 600)

test('我爱你 → 我恨你：只删「爱」插「恨」，一条替换型片段', () => {
  const edits = minimalEdits('我爱你', '我恨你')
  assert.deepEqual(edits, [{ start: 1, delLen: 1, insText: '恨' }])
  assert.equal(applyEdits('我爱你', edits), '我恨你')
})

test('一句里三处散点改动 → 三组片段，各自只删一个字', () => {
  const oldS = '甲方应于三日内向乙方支付全部价款。'
  const newS = '乙方应于五日内向甲方支付全部价款。'
  const edits = minimalEdits(oldS, newS)
  assertDescending(edits)
  assert.equal(edits.length, 3, JSON.stringify(edits))
  assert.deepEqual(edits.map((e) => oldS.substr(e.start, e.delLen)), ['乙', '三', '甲'])
  assert.deepEqual(edits.map((e) => e.insText), ['甲', '五', '乙'])
  assert.equal(applyEdits(oldS, edits), newS)
})

test('长段落（> 500 字）首尾各一处一字之差 → 两条片段，绝不把中间整段吞掉', () => {
  const oldS = '甲方' + LONG_BODY + '三十日内付清。'
  const newS = '买方' + LONG_BODY + '六十日内付清。'
  const edits = minimalEdits(oldS, newS)
  assertDescending(edits)
  assert.equal(edits.length, 2, '整段被吞成一块：' + JSON.stringify(edits.map((e) => ({ start: e.start, delLen: e.delLen, ins: e.insText.length }))))
  // 数字整词（Q23）：三十 → 六十 整体替换，不是「删三 插六」留下「十」
  assert.deepEqual(edits.map((e) => oldS.substr(e.start, e.delLen)), ['三十', '甲'])
  assert.deepEqual(edits.map((e) => e.insText), ['六十', '买'])
  assert.equal(applyEdits(oldS, edits), newS)
})

test('长段落中部两处改动（离两端都远）→ 仍是两条小片段（数字整词）', () => {
  const oldS = LONG_BODY.slice(0, 400) + '三十日' + LONG_BODY.slice(0, 300) + '甲方' + LONG_BODY.slice(0, 200)
  const newS = LONG_BODY.slice(0, 400) + '六十日' + LONG_BODY.slice(0, 300) + '买方' + LONG_BODY.slice(0, 200)
  const edits = minimalEdits(oldS, newS)
  assert.equal(edits.length, 2, JSON.stringify(edits))
  assert.deepEqual(edits.map((e) => [oldS.substr(e.start, e.delLen), e.insText]), [['甲', '买'], ['三十', '六十']], JSON.stringify(edits))
  assert.equal(applyEdits(oldS, edits), newS)
})

test('纯插入（验收后 → 验收合格后）：一条只插不删的片段', () => {
  assert.deepEqual(minimalEdits('验收后', '验收合格后'), [{ start: 2, delLen: 0, insText: '合格' }])
})

test('纯删除：一条只删不插的片段', () => {
  assert.deepEqual(minimalEdits('验收合格后', '验收后'), [{ start: 2, delLen: 2, insText: '' }])
})

test('无差异 → 空脚本（不留任何修订痕迹）', () => {
  assert.deepEqual(minimalEdits('一模一样', '一模一样'), [])
})

test('两处改动只隔一个巧合相同字 → 并成一条，避免碎片化', () => {
  // 「方」是夹在两处改动中间的唯一相同字，单独留它只会让修订看着支离破碎
  const edits = minimalEdits('甲方三', '乙方五')
  assert.deepEqual(edits, [{ start: 0, delLen: 3, insText: '乙方五' }])
})

test('两处改动隔着两个以上相同字 → 保持两条，不把整句吞掉', () => {
  const edits = minimalEdits('甲方应于三日', '乙方应于五日')
  assert.equal(edits.length, 2, JSON.stringify(edits))
})

test('整段完全重写（无共同字）→ 一条覆盖全段的片段，可用不炸', () => {
  const edits = minimalEdits('ABCDEFG', 'xyz')
  assert.deepEqual(edits, [{ start: 0, delLen: 7, insText: 'xyz' }])
})

test('超长且面目全非（超过差异上限）→ 退化成一块整体替换，不抛、不卡', () => {
  const a = [], b = []
  for (let i = 0; i < 3000; i++) { a.push(String.fromCharCode(0x4e00 + (i * 7919) % 20000)); b.push(String.fromCharCode(0x4e00 + (i * 104729 + 13) % 20000)) }
  const oldS = a.join(''), newS = b.join('')
  const t0 = Date.now()
  const edits = minimalEdits(oldS, newS)
  assert.ok(Date.now() - t0 < 3000, '耗时 ' + (Date.now() - t0) + 'ms')
  assert.ok(edits.length >= 1)
  assert.equal(applyEdits(oldS, edits), newS)
})

test('随机小改动：脚本套回旧串恒等于新串（右到左应用不串位）', () => {
  let seed = 42
  const rnd = (n) => { seed = (seed * 1103515245 + 12345) & 0x7fffffff; return seed % n }
  for (let round = 0; round < 60; round++) {
    const base = LONG_BODY.slice(0, 200 + rnd(400)).split('')
    const mutated = base.slice()
    const k = 1 + rnd(5)
    for (let i = 0; i < k; i++) {
      const pos = rnd(mutated.length)
      const op = rnd(3)
      if (op === 0) mutated.splice(pos, 1)
      else if (op === 1) mutated.splice(pos, 0, '新')
      else mutated[pos] = '改'
    }
    const oldS = base.join(''), newS = mutated.join('')
    const edits = minimalEdits(oldS, newS)
    assertDescending(edits)
    assert.equal(applyEdits(oldS, edits), newS)
    // 散点小改动不许被吞成一大块：单条片段的删除长度不该超过改动数的十倍
    for (const e of edits) assert.ok(e.delLen <= k * 10, '片段过大：' + JSON.stringify(e) + ' k=' + k)
  }
})

test('find_replace 原生 replaceAll 只在差异是单块时启用；多处散点改动要走逐命中字符级路径', () => {
  assert.equal(replaceAllIsSingleBlock('我爱你', '我恨你'), true)
  assert.equal(replaceAllIsSingleBlock('甲方', '买方'), true)
  assert.equal(replaceAllIsSingleBlock('验收后', '验收合格后'), true)
  assert.equal(replaceAllIsSingleBlock('甲方应于三日内向乙方支付', '乙方应于五日内向甲方支付'), false)
  assert.equal(replaceAllIsSingleBlock('甲方应当在收到货物后三日内向乙方支付全部价款', '买方应当在收到货物后十日内向卖方支付全部价款'), false)
  // Inside an English word: hit by hit, so that each word is checked for bold, links, notes (dev-board#2866)
  assert.equal(replaceAllIsSingleBlock('Buyer', 'Buyers'), false)
  assert.equal(replaceAllIsSingleBlock('shall pay', 'shall not pay'), true)
})

// Q23: figures are redlined as whole tokens (70% → 30% used to read as 7̶30%).
test('Q23 百分比：70% → 30% 删「70%」插「30%」，不是删 7 插 3', () => {
  const oldS = '付合同总价的70%作为预付款；验收合格后支付20%；剩余10%。'
  const newS = '付合同总价的30%作为预付款；验收合格后支付40%；剩余30%。'
  const edits = minimalEdits(oldS, newS)
  assertDescending(edits)
  assert.deepEqual(edits.map((e) => [oldS.substr(e.start, e.delLen), e.insText]), [['10%', '30%'], ['20%', '40%'], ['70%', '30%']])
  assert.equal(applyEdits(oldS, edits), newS)
})

test('Q23 金额、日期、小数、纯插入的数字', () => {
  const cases = [
    ['总价¥860,000元', '总价¥960,000元', [['860,000', '960,000']]],
    ['违约金为0.5%', '违约金为0.75%', [['0.5%', '0.75%']]],
    ['不超过100元', '不超过1000元', [['100', '1000']]],
    ['人民币捌拾陆万元', '人民币玖拾陆万元', [['捌拾陆万', '玖拾陆万']]],
    ['第三条', '第四条', [['三', '四']]],
  ]
  for (const [o, n, want] of cases) {
    const edits = minimalEdits(o, n)
    assert.equal(applyEdits(o, edits), n, o + ' → ' + n)
    if (want.length) assert.deepEqual(edits.map((e) => [o.substr(e.start, e.delLen), e.insText]), want, o + ' → ' + n + ' ' + JSON.stringify(edits))
  }
  // 日期：年与月是两个数字词，各自整体替换
  const d = minimalEdits('自2026年12月1日起', '自2027年1月1日起')
  assert.deepEqual(d.map((e) => ['自2026年12月1日起'.substr(e.start, e.delLen), e.insText]), [['12', '1'], ['2026', '2027']])
})

test('Q23 French/German amounts: a no-break or thin space between digits is a group separator (dev-board#1957)', () => {
  const cases = [
    ['prix de 1\u202f000,50\u00a0€ HT', 'prix de 1\u202f250,75\u00a0€ HT', [['1\u202f000,50', '1\u202f250,75']]],
    ['soit 12\u00a0500,00 €', 'soit 13\u00a0500,00 €', [['12\u00a0500,00', '13\u00a0500,00']]],
    ['total 2\u2009000 €', 'total 3\u2009000 €', [['2\u2009000', '3\u2009000']]],
    ['Preis 1.000,50\u00a0€', 'Preis 1.250,75\u00a0€', [['1.000,50', '1.250,75']]],
  ]
  for (const [o, n, want] of cases) {
    const edits = minimalEdits(o, n)
    assert.equal(applyEdits(o, edits), n, o + ' → ' + n)
    assert.deepEqual(edits.map((e) => [o.substr(e.start, e.delLen), e.insText]), want, JSON.stringify(o) + ' ' + JSON.stringify(edits))
  }
  // The no-break space between a figure and its unit (€, %) is not inside the number.
  const u = minimalEdits('de 1\u00a0% par jour', 'de 2\u00a0% par jour')
  assert.deepEqual(u.map((e) => ['de 1\u00a0% par jour'.substr(e.start, e.delLen), e.insText]), [['1', '2']])
})

test('Q23 非数字文字仍按字符最小粒度，句末中文逗号不当成千分位', () => {
  assert.deepEqual(minimalEdits('我爱你', '我恨你'), [{ start: 1, delLen: 1, insText: '恨' }])
  const o = '支付30，乙方确认', n = '支付30，甲方确认'
  assert.deepEqual(minimalEdits(o, n).map((e) => [o.substr(e.start, e.delLen), e.insText]), [['乙', '甲']])
})

// dev-board#2866: languages with spaces between words are redlined by whole words.
const pieces = (o, n) => {
  const edits = wordEdits(o, n)
  assertDescending(edits)
  assert.equal(applyEdits(o, edits), n, o + ' → ' + n)
  return edits.map((e) => [o.substr(e.start, e.delLen), e.insText]).reverse()
}
test('a changed word is struck and inserted whole, never letter by letter', () => {
  assert.deepEqual(pieces('Either party may terminate this Agreement.', 'Seller may terminate this Agreement.'), [['Either party', 'Seller']])
  assert.deepEqual(pieces('The Purchaser shall pay.', 'The Purchasers shall pay.'), [['Purchaser', 'Purchasers']])
  assert.deepEqual(pieces("the Buyer's cost", "the Seller's cost"), [["Buyer's", "Seller's"]])
  assert.deepEqual(pieces('on the 10th day', 'on the 15th day'), [['10th', '15th']])
  assert.deepEqual(pieces('le vendeur décide', 'le vendeur a décidé'), [['décide', 'a décidé']])
  assert.deepEqual(pieces('Der Käufer trägt die Kosten', 'Der Verkäufer trägt die Kosten'), [['Käufer', 'Verkäufer']])
  assert.deepEqual(pieces('Покупатель оплачивает товар', 'Продавец оплачивает товар'), [['Покупатель', 'Продавец']])
  assert.deepEqual(pieces('يدفع المشتري الثمن', 'يدفع البائع الثمن'), [['المشتري', 'البائع']])
  assert.deepEqual(pieces('매수인은 대금을 지급한다', '매도인은 대금을 지급한다'), [['매수인은', '매도인은']])
})
test('single words changed in a sentence stay separate, and what is between them is not touched', () => {
  assert.deepEqual(pieces('Buyer shall pay Seller within thirty (30) days.', 'Purchaser shall pay Vendor within sixty (60) days.'),
    [['Buyer', 'Purchaser'], ['Seller', 'Vendor'], ['thirty', 'sixty'], ['30', '60']])
  assert.deepEqual(pieces('the car stops', 'the red car stops'), [['', 'red ']])
  assert.deepEqual(pieces('the cat', 'the car cat'), [['', 'car ']])
  assert.deepEqual(pieces('a fee of USD 860,000 is due', 'a fee of USD 960,000 is due'), [['860,000', '960,000']])
})
test('a rewritten phrase is one replacement; the part of the sentence that was kept is not in it', () => {
  assert.deepEqual(pieces('Seller may, in its sole and absolute discretion, terminate this Agreement at any time.',
    'Seller may, upon thirty days written notice to Buyer, terminate this Agreement at any time.'),
  [['in its sole and absolute discretion', 'upon thirty days written notice to Buyer']])
  assert.deepEqual(pieces('We will start kicking off the new project soon.', 'We will start by commencing work on the large project soon.'),
    [['kicking off', 'by commencing work on'], ['new', 'large']])
})
test('Chinese and Japanese text stays by character, also next to English words', () => {
  assert.deepEqual(pieces('甲方向Apple公司付款', '乙方向Google公司付款'), [['甲', '乙'], ['Apple', 'Google']])
  assert.deepEqual(pieces('Apple、Google', 'Meta、Amazon'), [['Apple、Google', 'Meta、Amazon']])
  assert.deepEqual(pieces('買主は代金を支払う', '売主は代金を支払う'), [['買', '売']])
  assert.deepEqual(pieces('ผู้ซื้อชำระเงิน', 'ผู้ขายชำระเงิน').length, 1)
})
test('random English edits: no word is ever split, and the result is the new text', () => {
  let seed = 7
  const rnd = (n) => { seed = (seed * 1103515245 + 12345) & 0x7fffffff; return (seed >> 8) % n }
  const vocab = 'the of party Buyer Seller shall may not pay deliver goods within 30 days notice, (a) 10th third-party § 1,000 its'.split(' ')
  for (let round = 0; round < 400; round++) {
    const base = Array.from({ length: 5 + rnd(40) }, () => vocab[rnd(vocab.length)]), changed = base.slice()
    for (let i = 1 + rnd(6); i > 0; i--) changed.splice(rnd(changed.length + 1), rnd(3), ...Array.from({ length: rnd(3) }, () => vocab[rnd(vocab.length)]))
    const o = base.join(' '), n = changed.join(' ')
    pieces(o, n)
    let shift = 0
    for (const e of wordEdits(o, n).reverse()) {
      const inWord = (s, i) => /^[A-Za-z]{2}$/.test(s.slice(i - 1, i + 1))
      for (const i of [e.start, e.start + e.delLen]) assert.ok(!inWord(o, i), 'splits a word: ' + JSON.stringify([o, n, e]))
      for (const i of [e.start + shift, e.start + shift + e.insText.length]) assert.ok(!inWord(n, i), 'splits a new word: ' + JSON.stringify([o, n, e]))
      shift += e.insText.length - e.delLen
    }
  }
})
