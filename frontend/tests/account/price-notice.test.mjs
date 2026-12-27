// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 首次花余额之前告知单价（dev-board#2827 第 6 点）。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createPriceNotice } from '../../src/utils/priceNotice.js'

const read = (path) => readFileSync(new URL('../../src/' + path, import.meta.url), 'utf8')

const PRICES = { services: [
  { service: 'pkulaw', op: '*', cents: 60 },
  { service: 'qichacha', op: '*', cents: 30 }, { service: 'qichacha', op: 'eci_info', cents: 100 },
  { service: 'ocr', op: 'recognize', cents: 9 },
] }
const platform = (service, extra) => ({ service, provider: 'platform', ownConnection: false, ...extra })

function fixture(over = {}) {
  const dialogs = [], told = new Set(over.told || [])
  const notice = createPriceNotice({
    getServices: async () => ({ platformAvailable: true, accountConnected: true, services: [platform('pkulaw'), platform('qichacha'), platform('ocr')] }),
    getPrices: async () => PRICES,
    getSite: async () => 'cn',
    showDialog: async (opts) => { dialogs.push(opts); return { confirm: true } },
    t: (key, p) => p ? `${key}(${p.price})` : key,
    wasTold: (key) => told.has(key),
    markTold: (key) => told.add(key),
    timeoutMs: 30,
    ...over,
  })
  return { ...notice, dialogs, told }
}

test('the first use names the price of each service, and only the first use', async () => {
  const f = fixture()
  assert.equal(await f.tellPrice(['law', 'company'], { ask: true }), true)
  assert.equal(f.dialogs.length, 1)
  assert.equal(f.dialogs[0].title, 'prices.listTitle')
  assert.equal(f.dialogs[0].content, 'prices.law  prices.perCall(¥0.6)\nprices.company  prices.perCall(prices.from(¥0.3))')
  assert.equal(await f.tellPrice(['law'], { ask: true }), true)
  assert.equal(await f.tellPrice(['company']), true)
  assert.equal(f.dialogs.length, 1)
})

test('a cancelled question spends nothing and is asked again next time', async () => {
  const f = fixture({ showDialog: async () => { f.dialogs.push({}); return { confirm: false } } })
  assert.equal(await f.tellPrice(['ocr'], { ask: true }), false)
  assert.equal(await f.tellPrice(['ocr'], { ask: true }), false)
  assert.equal(f.dialogs.length, 2)
})

test('telling without a question has no cancel button and goes on', async () => {
  const f = fixture()
  assert.equal(await f.tellPrice(['law']), true)
  assert.equal(f.dialogs[0].showCancel, false)
})

test('two tools starting together tell the price once', async () => {
  const f = fixture()
  await Promise.all([f.tellPrice(['law']), f.tellPrice(['law'])])
  assert.equal(f.dialogs.length, 1)
})

test('no price where the balance is not used', async () => {
  const services = (rows, extra) => ({ getServices: async () => ({ platformAvailable: true, accountConnected: true, services: rows, ...extra }) })
  for (const over of [
    services([platform('pkulaw', { provider: 'byok' })]),
    services([platform('pkulaw', { ownConnection: true })]),
    services([platform('pkulaw')], { accountConnected: false }),
    services([platform('pkulaw')], { platformAvailable: false }),
    { getServices: async () => { throw new Error('403') } },
  ]) {
    const f = fixture(over)
    assert.equal(await f.tellPrice(['law'], { ask: true }), true)
    assert.equal(await f.priceLines(['law']), '')
    assert.equal(f.dialogs.length, 0)
  }
})

test('no answer from the website: no number, nothing blocked, told later', async () => {
  for (const over of [
    { getPrices: async () => ({ services: [] }) },
    { getPrices: () => new Promise(() => {}) },
    { getSite: async () => '' },
  ]) {
    const f = fixture(over)
    assert.equal(await f.tellPrice(['law'], { ask: true }), true)
    assert.equal(f.dialogs.length, 0)
    assert.equal(f.told.size, 0)
    assert.equal(await f.priceLines(['ocr']), '')
  }
})

test('the dollar site says that amounts are rounded, and is remembered on its own', async () => {
  const f = fixture({ getSite: async () => 'intl', told: ['cn:law'] })
  await f.tellPrice(['law'])
  assert.equal(f.dialogs[0].content, 'prices.law  prices.perCall($0.60)\nprices.rounded')
  assert.deepEqual([...f.told], ['cn:law', 'intl:law'])
})

test('a line for windows that already ask', async () => {
  const f = fixture()
  assert.equal(await f.priceLines(['ocr']), 'prices.ocr  prices.perPage(¥0.09)')
  assert.equal(f.dialogs.length, 0)
})

test('every paid entry says the price before it spends', () => {
  const pane = read('components/InsightPane.vue')
  assert.match(pane, /tellPrice\(\['law', 'company'\], \{ ask: true \}\)[\s\S]{0,200}parseDocInsight\(/)
  assert.match(pane, /tellPrice\(\[e\.kind === 'COMPANY' \? 'company' : 'law'\], \{ ask: true \}\)[\s\S]{0,400}refreshDocInsightEntity\(/)
  assert.match(read('pages/project-overview/ocrActions.js'), /tellPrice\(\['ocr'\], \{ ask: true \}\)[\s\S]{0,900}await ocrRecognize\(/)
  assert.equal(read('pages/project-overview/explorerOcr.js').split("priceLines(['ocr'])").length - 1, 2)
  const chat = read('components/ChatInterface.vue')
  assert.match(chat, /action\.action === 'tool_started'/)
  assert.match(chat, /priceLines\(\['ocr'\]\)/)
  for (const card of ['OcrConsentCard', 'OcrRoutingCard']) assert.match(read(`components/${card}.vue`), /v-if="price"/)
})
