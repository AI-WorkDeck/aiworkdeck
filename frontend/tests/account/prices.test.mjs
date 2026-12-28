// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// The app says the same prices as the website's price page (dev-board#2827). Every number comes from the website's answer.
import test from 'node:test'
import assert from 'node:assert/strict'
import { amount, priceRows, topUpCounts, proPrices, proIncludes, hasWeeklyLimit } from '../../src/utils/prices.js'

const cn = {
  services: [
    { service: 'pkulaw', op: '*', unit: 'call', cents: 60 },
    { service: 'ocr', op: 'recognize', unit: 'page', cents: 6 },
    { service: 'ocr', op: '*', unit: 'page', cents: 9 },
    { service: 'asr', op: 'transcribe', unit: 'minute', cents: 1.65 },
    { service: 'qichacha', op: '*', unit: 'call', cents: 24 },
    { service: 'qichacha', op: 'eci_info', unit: 'call', cents: 48 },
  ],
  offers: { contractReviewCents: 443, monthlyLimitCents: 74500, weeklyLimitCents: 20000, cloudStorageBytes: 3221225472 },
}

test('amounts are written the way the price page writes them', () => {
  assert.equal(amount(990, 'cn'), '¥9.9')
  assert.equal(amount(14900, 'cn'), '¥149')
  assert.equal(amount(199, 'intl'), '$1.99')
  assert.equal(amount(1990, 'intl'), '$19.90')
  assert.equal(amount(2700, 'intl'), '$27')
})

test('one row for each service on sale, exact action before the general one', () => {
  assert.deepEqual(priceRows(cn, 'cn'), [
    { label: 'law', unit: 'perCall', price: '¥0.6', from: false },
    { label: 'ocr', unit: 'perPage', price: '¥0.06', from: false },
    { label: 'asr', unit: 'perHour', price: '¥0.99', from: false },
    { label: 'company', unit: 'perCall', price: '¥0.24', from: true },
  ])
  assert.deepEqual(priceRows({ services: [{ service: 'pkulaw', op: '*', unit: 'call', cents: 10 }] }, 'intl'),
    [{ label: 'law', unit: 'perCall', price: '$0.10', from: false }])
})

test('no answer from the website, no price', () => {
  for (const none of [null, undefined, {}, { services: [], offers: {} }]) {
    assert.deepEqual(priceRows(none, 'cn'), [])
    assert.deepEqual(topUpCounts(none, 'cn', 1000), [])
    assert.deepEqual(proIncludes(none, 'cn'), { aiUse: null, storage: '' })
  }
  assert.equal(proPrices(null, 'cn'), null)
  assert.equal(proPrices({ subscription: null }, 'cn'), null)
})

test('what an amount is good for: whole counts, grown from the ¥10 example as on the price page', () => {
  assert.deepEqual(topUpCounts(cn, 'cn', 1000), [
    { text: 'contracts', amount: '¥10', count: 2 }, { text: 'laws', amount: '¥10', count: 16 }])
  assert.deepEqual(topUpCounts(cn, 'cn', 5000), [
    { text: 'contracts', amount: '¥50', count: 10 }, { text: 'laws', amount: '¥50', count: 80 }])
  assert.deepEqual(topUpCounts(cn, 'cn', 100), [{ text: 'laws', amount: '¥1', count: 1 }])
  const intl = { services: [{ service: 'pkulaw', op: '*', unit: 'call', cents: 8 }], offers: {} }
  assert.deepEqual(topUpCounts(intl, 'intl', 1000), [{ text: 'laws', amount: '$10', count: 120 }])
})

test('the contract line is for the China site only', () => {
  assert.deepEqual(topUpCounts(cn, 'intl', 1000).map((l) => l.text), ['laws'])
})

const offer = (o) => ({ subscription: { introOffer: { priceCents: 990, standardPriceCents: 14900, totalMonths: 3, usedMonths: 0, eligible: true, recommendedSkuId: 'pro_monthly_intro', recommendedAmountCents: 990, ...o } } })

test('Pro: both prices stay together until the intro price is used up', () => {
  assert.deepEqual(proPrices(offer({}), 'cn'), { intro: '¥9.9', standard: '¥149', months: 3 })
  assert.deepEqual(proPrices(offer({ usedMonths: 2 }), 'cn'), { intro: '¥9.9', standard: '¥149', months: 3 })
  assert.deepEqual(proPrices(offer({ eligible: false, usedMonths: 3 }), 'cn'), { intro: '', standard: '¥149', months: 0 })
  assert.deepEqual(proPrices(offer({ priceCents: 199, standardPriceCents: 1999 }), 'intl'), { intro: '$1.99', standard: '$19.99', months: 3 })
  assert.equal(proPrices(offer({ standardPriceCents: null }), 'cn'), null, 'the intro price never stands alone')
  assert.deepEqual(proPrices(offer({ priceCents: 0 }), 'cn'), { intro: '', standard: '¥149', months: 0 })
})

test('Pro: the AI line needs both of its numbers', () => {
  const got = proIncludes(cn, 'cn')
  assert.deepEqual(got.aiUse, { monthly: '¥745', weekly: '¥200' })
  assert.match(got.storage, /3 GB/)
  assert.equal(proIncludes({ offers: { monthlyLimitCents: 74500 } }, 'cn').aiUse, null)
})

test('Pro: no weekly limit is shown when it is not below the limit of the period', () => {
  assert.deepEqual(proIncludes({ offers: { monthlyLimitCents: 2000, weeklyLimitCents: 2000 } }, 'intl').aiUse, { monthly: '$20', weekly: '' })
  assert.deepEqual(proIncludes({ offers: { monthlyLimitCents: 10000, weeklyLimitCents: 2700 } }, 'intl').aiUse, { monthly: '$100', weekly: '$27' })
  assert.equal(hasWeeklyLimit(2000, 2000), false)
  assert.equal(hasWeeklyLimit(10000, 2700), true)
  assert.equal(hasWeeklyLimit(74500, 20000), true)
  // a missing 30-day number does not hide a weekly limit that is known
  for (const none of [undefined, null, 0]) assert.equal(hasWeeklyLimit(none, 2700), true)
})
