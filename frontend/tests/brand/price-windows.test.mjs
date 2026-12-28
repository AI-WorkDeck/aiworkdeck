// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// The top-up and plan windows of another brand: exact prices, whole minor units to the order, its own offers per site.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'

process.env.AWD_BRAND_DIR = fileURLToPath(new URL('../../../brand/fixtures/acme', import.meta.url))
const { app, read, settle } = await import('../_lib/purchase-window.mjs')

test('a top-up of 10.50 or 1.99 is shown and ordered as it is (price review 7)', async (t) => {
  for (const [site, shown, cents] of [['cn', /¥10\.5¥70/, 1050], ['intl', /\$1\.99\$16\$44/, 199]]) {
    const a = app(t, 'components/RechargeDialog.vue')
    a.asked[0].site(site); await settle()
    assert.match(a.text(), shown)
    a.click('.awd-btn-primary'); await settle()
    assert.deepEqual(a.orders, [cents])
  }
})

test('an amount typed in becomes whole minor units without rounding', () => {
  const body = read('components/RechargeDialog.vue').match(/parseCustomCents\(raw\) \{([\s\S]*?)\n    \},/)[1]
  const parse = (raw) => new Function('MAX_YUAN', 'raw', body)(10000, raw)
  for (const [raw, cents] of [['1.99', 199], ['10.5', 1050], ['1.15', 115], ['0.29', 29], ['50', 5000], ['10000', 1000000]]) assert.equal(parse(raw), cents, raw)
  for (const raw of ['0', '0.00', '10000.01', '1.999', '-1', '1e3', '']) assert.equal(parse(raw), null, raw)
})

test('the plan window has the name of the brand and the price the website gives', async (t) => {
  const balance = { billingLine: 'standard', subscription: { introOffer: { eligible: true, priceCents: 1200, standardPriceCents: 8800, totalMonths: 3 } } }
  const a = app(t, 'components/ProSubscribeDialog.vue', { createAccountSubscriptionOrder: () => new Promise(() => {}), getAccountBalance: async () => balance })
  await settle()
  assert.equal(a.text(), '')
  a.asked[0].site('cn'); await settle()
  assert.match(a.text(), /AcmePlus.*¥12.*¥88/)
})

test('the top-up button stays while the site is not known, and goes only where nothing is sold', () => {
  const source = readFileSync(new URL('../../src/components/admin/AdminPane.vue', import.meta.url), 'utf8')
  const body = source.match(/\n    topUpOffered\(\) \{([\s\S]*?)\n    \},/)[1]
  const offered = (siteInUse) => new Function('canTopUp', body).call({ siteInUse }, (site) => site === 'cn')
  assert.deepEqual(['', 'cn', 'intl'].map(offered), [true, true, false])
})

test('a brand without member levels does not ask for them (price review 11)', () => {
  const source = readFileSync(new URL('../../src/components/admin/AdminPane.vue', import.meta.url), 'utf8')
  const body = source.match(/\n    (async loadWallet\([^)]*\) \{[\s\S]*?\n    \}),/)[1]
  const run = async (showTiers) => {
    let asked = 0
    const { loadWallet } = new Function('getAccountBalance', 'getAccountMembership', 'getPlatformPrices', 'getCloudAccountGeneration', `return { ${body} }`)(async () => ({ connected: true }), async () => { asked++; return {} }, async () => ({}), () => 0)
    await loadWallet.call({ showTiers, walletData: {} })
    return asked
  }
  return Promise.all([run(true), run(false)]).then((counts) => assert.deepEqual(counts, [1, 0]))
})
