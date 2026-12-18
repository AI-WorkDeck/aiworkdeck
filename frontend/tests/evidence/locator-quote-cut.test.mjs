// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 「在原文中打开」Word 引文定位（dev-board#2513，表格审阅走查 #8）：
//   - 选区停在词中间（「…prior written con|sent」）：宿主把引文截成 200 字、把句首兜底截成 40 字，
//     都按字数截，英文会截在词中间；
//   - 引文贴着视口上沿、条款标题被滚出去；
//   - 定位造的选区被当成用户选区，挂进 AI 对话框成了「已选中 "…"（120字）」胶囊。
// 这里把 LibreOfficeEditor.vue 的 consumeLocator / isLocatorSelection 抠出来真跑（同 consume-locator-readonly）。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const SRC = readFileSync(new URL('../../src/components/LibreOfficeEditor.vue', import.meta.url), 'utf8')
const AsyncFunction = Object.getPrototypeOf(async function () {}).constructor

function pick(name, isAsync) {
  const m = SRC.match(new RegExp('\\n    ' + (isAsync ? 'async ' : '') + name + '\\(([^)]*)\\) \\{\\n([\\s\\S]*?)\\n    \\},'))
  assert.ok(m, 'LibreOfficeEditor.vue 里找不到方法 ' + name)
  return isAsync ? new AsyncFunction(m[1], m[2]) : new Function(m[1], m[2])
}
const consumeLocator = pick('consumeLocator', true)

function makeVm(locator, respond = () => ({ success: true, found: true })) {
  const calls = []
  const vm = {
    file: { id: 42, pendingLocator: locator },
    ready: true,
    _consumingLocator: false,
    executor: { executeCommand: async (action, params) => { calls.push([action, params]); return respond(action, params) } },
    $emit: () => {},
    appendLog: () => {},
  }
  return { vm, calls, run: () => consumeLocator.call(vm) }
}

const WORD = /[\p{L}\p{N}]/u
// keyword 是 quote 的前缀；截断处两边都是字母/数字 = 截在词中间
function cutMidWord(quote, keyword) {
  if (keyword === quote || !quote.startsWith(keyword)) return false
  return WORD.test(keyword.slice(-1)) && WORD.test(quote[keyword.length])
}

const CLAUSE = 'Neither Party may assign or transfer any of its rights or obligations under this Agreement without the prior written consent of the other Party, such consent not to be unreasonably withheld or delayed, and any purported assignment in breach of this Clause shall be void and of no effect whatsoever between the Parties.'

test('英文长引文：先按整句查（不截成 200 字），任何一条查询词都不截在词中间', async () => {
  assert.ok(CLAUSE.length > 200 && CLAUSE.length < 500)
  const t = makeVm({ type: 'docx', quote: CLAUSE }, () => ({ success: true, found: false }))
  await t.run()
  const keys = t.calls.map(([, p]) => p.keyword)
  assert.equal(keys[0], CLAUSE, '第一条查询就是整句引文')
  for (const k of keys) assert.ok(!cutMidWord(CLAUSE, k), '查询词截在了词中间: …' + k.slice(-20))
})

test('无句号的英文引文：句首兜底按词截，不截成「…limitation of l」', async () => {
  const long = 'Clause twelve covers the limitation of liability for indirect losses arising'
  const t = makeVm({ type: 'docx', quote: long }, (a, p) => ({ success: true, found: p.keyword.length <= 40 }))
  await t.run()
  const keys = t.calls.map(([, p]) => p.keyword)
  assert.deepEqual(keys, [long, 'Clause twelve covers the limitation of'])
})

test('超过 500 字的引文：按词截；中文按字截（逐字截本来就是合法边界）', async () => {
  const en = (CLAUSE + ' ').repeat(3).trim()
  const t = makeVm({ type: 'docx', quote: en }, () => ({ success: true, found: false }))
  await t.run()
  const first = t.calls[0][1].keyword
  assert.ok(first.length <= 500 && first.length > 400, String(first.length))
  assert.ok(!cutMidWord(en, first), first.slice(-20))
  const zh = '甲方控股股东的变更应视同转让'.repeat(50)
  const z = makeVm({ type: 'docx', quote: zh }, () => ({ success: true, found: false }))
  await z.run()
  assert.equal(z.calls[0][1].keyword, zh.slice(0, 500))
})

test('查询带上 extendToWordEnd（上游截在词中间时补到词尾）与 contextAbove（上方留出标题）', async () => {
  // 表格审阅插件的定位句在后端被截成 120 字：「…without the prior written con」
  const cut = CLAUSE.slice(0, 120)
  const t = makeVm({ type: 'docx', quote: cut })
  await t.run()
  assert.equal(t.calls.length, 1)
  const p = t.calls[0][1]
  assert.equal(p.keyword, cut)
  assert.equal(p.extendToWordEnd, true)
  assert.equal(p.contextAbove, true)
  assert.equal(p.fromStart, true)
})

test('定位造的选区记下来，不当成用户选区；用户换了选区就作废', async () => {
  const selected = CLAUSE.slice(0, 124)
  const t = makeVm({ type: 'docx', quote: CLAUSE.slice(0, 120) }, () => ({ success: true, found: true, text: selected }))
  await t.run()
  const isLocatorSelection = pick('isLocatorSelection', false).bind(t.vm)
  assert.equal(isLocatorSelection(selected), true)
  assert.equal(isLocatorSelection('  ' + selected.replace(/ /g, '\n') + ' '), true, '空白差异不算换了选区')
  assert.equal(isLocatorSelection('prior written consent'), false, '用户自己选了别的')
  assert.equal(isLocatorSelection(selected), false, '用户之后再选回同一段，就是用户的选区')
  // 没找到：什么都不记
  const miss = makeVm({ type: 'docx', quote: 'nowhere' }, () => ({ success: true, found: false }))
  await miss.run()
  assert.equal(pick('isLocatorSelection', false).bind(miss.vm)('nowhere'), false)
})
