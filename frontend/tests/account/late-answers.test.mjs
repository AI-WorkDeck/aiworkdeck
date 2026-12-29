// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// A balance, membership or price answer that arrives late belongs to the site, account and window it was asked for:
// it must not put old numbers on the new screen (dev-board#2827).
import test from 'node:test'
import assert from 'node:assert/strict'
import { app, INTRO_OFFER, read, settle } from '../_lib/purchase-window.mjs'

const later = () => { let resolve, reject; const promise = new Promise((a, b) => { resolve = a; reject = b }); return { promise, resolve, reject } }
const balance = (o = {}) => ({ billingLine: 'standard', subscription: { introOffer: { ...INTRO_OFFER, ...o } } })
const USED_UP = { eligible: false, usedMonths: 3 }
const offers = (cents) => ({ services: [], offers: { monthlyLimitCents: cents, weeklyLimitCents: cents } })
const reopen = async (a) => { a.visible.value = false; await settle(); a.visible.value = true; await settle() }
/** Answers the n-th call with what the test decides later. */
const queue = () => { const calls = []; return { calls, ask: () => { const c = later(); calls.push(c); return c.promise } } }

test('top-up: the answers of an earlier opening do not come back', async (t) => {
  const b = queue(), p = queue()
  const a = app(t, 'components/RechargeDialog.vue', { getAccountBalance: b.ask, getPlatformPrices: p.ask })
  a.asked[0].site('cn'); await settle()
  const old = [b.calls.at(-1), p.calls.at(-1)]
  await reopen(a)
  b.calls.at(-1).resolve(balance(USED_UP)); p.calls.at(-1).resolve(offers(20000)); await settle()
  const shown = a.text()
  assert.match(shown, /¥149/)
  old[0].resolve(balance()); old[1].resolve(offers(74500)); await settle()
  assert.equal(a.text(), shown)
})

test('top-up: the answer for the account before is dropped, also in the same opening', async (t) => {
  let account = 0
  const b = queue(), p = queue()
  const a = app(t, 'components/RechargeDialog.vue', { getAccountBalance: b.ask, getPlatformPrices: p.ask, getCloudAccountGeneration: () => account })
  a.asked[0].site('cn'); await settle()
  const before = a.text()
  account = 1
  b.calls.at(-1).resolve(balance()); p.calls.at(-1).resolve(offers(74500)); await settle()
  assert.equal(a.text(), before)
})

test('top-up: an account billed elsewhere does not block the next account from topping up', async (t) => {
  const b = queue()
  const a = app(t, 'components/RechargeDialog.vue', { getAccountBalance: b.ask })
  a.asked[0].site('cn'); await settle()
  b.calls.at(-1).resolve({ billingLine: 'bqt' }); await settle()
  await reopen(a)
  b.calls.at(-1).reject(new Error('down')); await settle()
  a.click('.awd-btn-primary'); await settle()
  assert.deepEqual(a.orders, [5000])
})

test('top-up: an order from an earlier opening does not take over the new one', async (t) => {
  const o = queue()
  const a = app(t, 'components/RechargeDialog.vue', { createAccountRecharge: o.ask })
  a.asked[0].site('cn'); await settle()
  a.click('.awd-btn-primary'); await settle()
  await reopen(a)
  o.calls[0].resolve({ amount: 5000, present: 'redirect', redirectUrl: 'https://pay.example' }); await settle()
  assert.doesNotMatch(a.text(), /rechargeRedirectHint/)
  a.click('.awd-btn-primary'); await settle()
  o.calls[0].reject(new Error('late')); await settle()
  assert.equal(o.calls.length, 2)
  o.calls[1].resolve({ amount: 5000, present: 'redirect', redirectUrl: 'https://pay.example' }); await settle()
  assert.match(a.text(), /rechargeRedirectHint/)
})

test('Pro: the answers of an earlier opening do not come back, and one opening makes one order', async (t) => {
  const b = queue(), p = queue()
  const a = app(t, 'components/ProSubscribeDialog.vue', {
    getAccountBalance: b.ask, getPlatformPrices: p.ask,
    createAccountSubscriptionOrder: async () => { a.orders.push('plan'); return { skuId: 'pro_monthly', amount: 14900, present: 'redirect', redirectUrl: 'https://pay.example' } },
  })
  a.asked[0].site('cn'); await settle()
  const old = [b.calls.at(-1), p.calls.at(-1)]
  await reopen(a)
  b.calls.at(-1).resolve(balance(USED_UP)); p.calls.at(-1).resolve(offers(20000)); await settle()
  const shown = a.text()
  assert.match(shown, /prices\.proPrice¥149/)
  old[0].resolve(balance()); old[1].resolve(offers(74500)); await settle()
  assert.equal(a.text(), shown)
  assert.deepEqual(a.orders, ['plan'])
})

test('Pro: closed and opened again while the site is still being read: one order', async (t) => {
  const a = app(t, 'components/ProSubscribeDialog.vue')
  await reopen(a)
  a.asked[0].site('cn'); await settle()
  assert.deepEqual(a.orders, ['plan'])
})

test('Pro: the account changed while its balance was read: the window asks again before it orders', async (t) => {
  let account = 0
  const b = queue()
  const a = app(t, 'components/ProSubscribeDialog.vue', { getAccountBalance: b.ask, getCloudAccountGeneration: () => account })
  a.asked[0].site('cn'); await settle()
  account = 1
  b.calls.at(-1).resolve(balance()); await settle()
  assert.deepEqual(a.orders, [])
  assert.doesNotMatch(a.text(), /9\.9/)
  b.calls.at(-1).resolve({ billingLine: 'bqt' }); await settle()
  assert.deepEqual(a.orders, [])
})

test('Pro: a late order failure of an earlier opening is not shown in the new one', async (t) => {
  const o = queue()
  const a = app(t, 'components/ProSubscribeDialog.vue', { createAccountSubscriptionOrder: o.ask })
  a.asked[0].site('cn'); await settle()
  await reopen(a)
  assert.equal(o.calls.length, 2)
  o.calls[0].reject(new Error('OLD-ORDER')); await settle()
  assert.doesNotMatch(a.text(), /OLD-ORDER/)
  o.calls[1].resolve({ skuId: 'pro_monthly', amount: 14900, present: 'redirect', redirectUrl: 'https://pay.example' }); await settle()
  assert.match(a.text(), /rechargeRedirectHint/)
})

/** One method of a page as it is in the file, with its imports made up. */
function method(file, name, deps) {
  const source = read(file), start = source.search(new RegExp(`^    (async )?${name}\\(`, 'm'))
  assert.ok(start > 0, name)
  return new Function(...Object.keys(deps), `return { ${source.slice(start, source.indexOf('\n    },', start) + 6)} }`)(...Object.values(deps))[name]
}
const EMPTY = { loaded: false, available: true, balanceCents: null }

function settings() {
  const b = queue(), p = queue(), m = queue(), state = { account: 0 }
  const deps = { getAccountBalance: b.ask, getPlatformPrices: p.ask, getAccountMembership: m.ask, getCloudAccountGeneration: () => state.account }
  const page = { siteInUse: 'cn', showTiers: true, prices: null, walletData: { ...EMPTY }, membershipData: null }
  page.loadWallet = method('components/admin/AdminPane.vue', 'loadWallet', deps)
  return { b, p, m, state, page }
}
const answer = (s, i, cents) => { s.p.calls[i].resolve(offers(cents)); s.b.calls[i].resolve({ connected: true, balanceCents: cents }) }

for (const [what, change] of [
  ['the site', (s) => { s.page.siteInUse = 'intl' }],
  ['the account', (s) => { s.state.account++ }],
]) {
  test(`settings: answers from before a change of ${what} are dropped, failures too`, async () => {
    for (const fails of [false, true]) {
      const s = settings()
      s.page.loadWallet(true); await settle()
      change(s)
      const now = { prices: offers(1), walletData: { loaded: true, balanceCents: 1 }, membershipData: { tier: 'now' } }
      Object.assign(s.page, now)
      if (fails) { s.p.calls[0].reject(new Error('late')); s.b.calls[0].reject(new Error('late')) } else answer(s, 0, 74500)
      await settle()
      s.m.calls.forEach((c) => c.resolve({ tier: 'old' })); await settle()
      assert.deepEqual({ prices: s.page.prices, walletData: s.page.walletData, membershipData: s.page.membershipData }, now)
    }
  })
}

test('settings: a late membership answer of the account before is dropped', async () => {
  const s = settings()
  s.page.loadWallet(); await settle()
  answer(s, 0, 100); await settle()
  s.state.account++; s.page.membershipData = null
  s.m.calls[0].resolve({ tier: 'old' }); await settle()
  assert.equal(s.page.membershipData, null)
})

test('settings: of two reads the newer one stays, whichever answers last', async () => {
  const s = settings()
  s.page.loadWallet(); s.page.loadWallet(true); await settle()
  answer(s, 1, 200); await settle(); answer(s, 0, 100); await settle()
  assert.equal(s.page.walletData.balanceCents, 200)
  assert.equal(s.page.prices.offers.monthlyLimitCents, 200)
})

test('settings: the site becoming known while the answer is on its way is not a change', async () => {
  const s = settings()
  s.page.siteInUse = ''
  s.page.loadWallet(true); await settle()
  s.page.siteInUse = 'cn'
  answer(s, 0, 100); await settle()
  assert.equal(s.page.walletData.balanceCents, 100)
})

test('settings: switching the site also clears the membership of the old one', () => {
  const source = read('components/admin/AdminPane.vue')
  assert.match(source.slice(source.indexOf('async onSwitchSite('), source.indexOf('async loadAccount()')), /this\.membershipData = null/)
})

test('settings: a balance the website did not name is a dash, not 0.00', () => {
  const text = method('components/admin/AdminPane.vue', 'walletBalanceText', {})
  const show = (balanceCents) => text.call({ siteInUse: 'cn', walletCurrencySymbol: '¥', walletData: { loaded: true, available: true, balanceCents } })
  for (const missing of [undefined, null, '', 'x', NaN]) assert.equal(show(missing), '—', String(missing))
  assert.equal(show(0), '¥0.00')
  assert.equal(show(1234), '¥12.34')
})

test('workbench: the balance of the account before does not come back', async () => {
  const b = queue(); let account = 0
  const load = method('pages/project-overview/project-overview.vue', 'loadWalletBalance', { isDesktopHost: () => true, getAccountBalance: b.ask, getCloudAccountGeneration: () => account })
  const page = { wallet: 'now', load }
  page.load(); account = 1
  b.calls[0].resolve({ connected: true, balanceCents: 100 }); await settle()
  assert.equal(page.wallet, 'now')
  page.load(); page.load(true)
  b.calls[2].resolve({ connected: true, balanceCents: 300 }); await settle()
  b.calls[1].reject(new Error('late')); await settle()
  assert.equal(page.wallet.balanceCents, 300)
})
