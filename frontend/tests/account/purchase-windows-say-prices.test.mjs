// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// The top-up and the Pro window show the website's numbers, and none when it does not answer (dev-board#2827).
import test from 'node:test'
import assert from 'node:assert/strict'
import { app, INTRO_OFFER, read, settle } from '../_lib/purchase-window.mjs'

const prices = {
  services: [{ service: 'pkulaw', op: '*', unit: 'call', cents: 60 }, { service: 'ocr', op: 'recognize', unit: 'page', cents: 6 }],
  offers: { contractReviewCents: 443, monthlyLimitCents: 74500, weeklyLimitCents: 20000, cloudStorageBytes: 3221225472 },
}
const balance = (o = {}) => ({ billingLine: 'standard', subscription: { introOffer: { ...INTRO_OFFER, ...o } } })
const api = (more = {}) => ({ getPlatformPrices: async () => prices, getAccountBalance: async () => balance(), ...more })
const USED_UP = { ...INTRO_OFFER, eligible: false, usedMonths: 3, recommendedSkuId: 'pro_monthly', recommendedAmountCents: 14900 }
const open = async (t, component, site, more) => {
  const a = app(t, component, api(more))
  a.asked[0].site(site); await settle()
  return a
}

test('top-up, China: ¥10 is on offer, with what it buys and what each service costs', async (t) => {
  const a = await open(t, 'components/RechargeDialog.vue', 'cn')
  assert.match(a.text(), /¥10¥50¥100¥300/)
  assert.match(a.text(), /prices\.contracts¥5010/)
  assert.match(a.text(), /prices\.laws¥5080/)
  a.click('.recharge-preset'); await settle()
  assert.match(a.text(), /prices\.contracts¥102/)
  assert.match(a.text(), /prices\.laws¥1016/)
  assert.match(a.text(), /prices\.law.*¥0\.6/)
  assert.match(a.text(), /prices\.ocr.*¥0\.06/)
  assert.match(a.text(), /prices\.proTerms¥9\.9¥1493/)
  assert.doesNotMatch(a.text(), /prices\.rounded/)
})

test('top-up, international: dollars, no contract line, no Pro line', async (t) => {
  const a = await open(t, 'components/RechargeDialog.vue', 'intl')
  assert.match(a.text(), /\$10\$20\$50/)
  assert.match(a.text(), /prices\.laws\$1016/)
  assert.match(a.text(), /prices\.rounded/)
  assert.doesNotMatch(a.text(), /¥|prices\.contracts/)
})

test('top-up: without an answer there is no price, and topping up still works', async (t) => {
  const down = async () => { throw new Error('down') }
  const a = await open(t, 'components/RechargeDialog.vue', 'cn', { getPlatformPrices: down, getAccountBalance: down })
  assert.doesNotMatch(a.text(), /prices\.(laws|contracts|listTitle|proTerms)/)
  a.click('.awd-btn-primary'); await settle()
  assert.deepEqual(a.orders, [5000])
})

test('Pro, China: both prices, what is included, no automatic payment', async (t) => {
  const a = await open(t, 'components/ProSubscribeDialog.vue', 'cn')
  assert.match(a.text(), /prices\.proTerms¥9\.9¥1493/)
  assert.match(a.text(), /prices\.aiUse¥745¥200/)
  assert.match(a.text(), /prices\.storage.*3GB/)
  assert.match(a.text(), /prices\.noRenewal/)
  assert.deepEqual(a.orders, ['plan'])
})

test('Pro: whoever used up the intro price no longer sees it', async (t) => {
  const a = await open(t, 'components/ProSubscribeDialog.vue', 'cn', {
    getAccountBalance: async () => balance(USED_UP),
    createAccountSubscriptionOrder: async () => ({ skuId: 'pro_monthly', amount: 14900, introOffer: USED_UP, present: 'redirect', redirectUrl: 'https://pay.example' }),
  })
  assert.match(a.text(), /prices\.proPrice¥149/)
  assert.doesNotMatch(a.text(), /9\.9|proTerms/)
})

test('Pro: the order may find the intro price just used up; the window then drops it', async (t) => {
  const a = await open(t, 'components/ProSubscribeDialog.vue', 'cn', {
    createAccountSubscriptionOrder: async () => ({ skuId: 'pro_monthly', amount: 14900, introOffer: USED_UP, present: 'redirect', redirectUrl: 'https://pay.example' }),
  })
  assert.match(a.text(), /prices\.proPrice¥149/)
  assert.doesNotMatch(a.text(), /9\.9/)
})

test('Pro, international: dollar prices together, bought on the website', async (t) => {
  const a = await open(t, 'components/ProSubscribeDialog.vue', 'intl', {
    getAccountBalance: async () => balance({ priceCents: 199, standardPriceCents: 1999, recommendedAmountCents: 199 }),
    getPlatformPrices: async () => ({ services: [], offers: { monthlyLimitCents: 10000, weeklyLimitCents: 2700 } }),
  })
  assert.match(a.text(), /\$1\.99.*\$19\.99/)
  assert.match(a.text(), /prices\.aiUse\$100\$27/)
  assert.doesNotMatch(a.text(), /¥|prices\.storage/)
  assert.deepEqual(a.orders, [])
})

test('Pro: no answer, no price', async (t) => {
  const down = async () => { throw new Error('down') }
  const a = await open(t, 'components/ProSubscribeDialog.vue', 'cn', {
    getPlatformPrices: down, getAccountBalance: down, createAccountSubscriptionOrder: async () => { throw new Error('no price') },
  })
  assert.doesNotMatch(a.text(), /¥|proTerms|proPrice/)
})

// Without fresh the local service may answer from its 60-second memory, also when the website is down.
test('a price is asked of the website, not of the 60-second memory', async (t) => {
  const getAccountBalance = async (opts) => (opts && opts.fresh ? { connected: true, available: false } : balance())
  for (const component of ['components/RechargeDialog.vue', 'components/ProSubscribeDialog.vue']) {
    const a = await open(t, component, 'cn', {
      getAccountBalance, createAccountSubscriptionOrder: async () => { throw new Error('no price') },
    })
    assert.doesNotMatch(a.text(), /proTerms|proPrice/, component)
  }
  assert.match(read('components/admin/AdminPane.vue'), /this\.loadWallet\(true\) \/\/ 会员钱包卡/)
})

test('neither window carries a Pro price of its own', () => {
  for (const file of ['components/RechargeDialog.vue', 'components/ProSubscribeDialog.vue', 'utils/prices.js']) {
    assert.doesNotMatch(read(file), /\b990\b|14900|149\.00/, file)
  }
})
