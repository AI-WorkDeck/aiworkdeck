// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// No purchase window, price or currency before the site in use is known, and both follow a later change. 0.97.2 took
// the mainland site as a stand-in: an international customer read "¥50" and the order was for $50.
import test from 'node:test'
import assert from 'node:assert/strict'
import { app, read, settle } from '../_lib/purchase-window.mjs'

test('top-up: nothing is shown before the site is known, then its own amounts', async (t) => {
  const a = app(t, 'components/RechargeDialog.vue')
  await settle()
  assert.equal(a.text(), '')
  a.asked[0].site('intl'); await settle()
  assert.match(a.text(), /\$10\$20\$50/)
  assert.doesNotMatch(a.text(), /¥|ProUpsell/)
  a.click('.awd-btn-primary'); await settle()
  assert.deepEqual(a.orders, [1000])
})

test('top-up: the open window follows a change of the site and drops the order made before', async (t) => {
  let answer
  const a = app(t, 'components/RechargeDialog.vue', { createAccountRecharge: () => new Promise((resolve) => { answer = resolve }) })
  a.asked[0].site('cn'); await settle()
  assert.match(a.text(), /¥50¥100¥300/)
  a.click('.awd-btn-primary'); await settle()
  a.site.resetSiteLinks(); await settle()
  assert.equal(a.text(), '', 'no price between the two sites')
  a.asked.at(-1).site('intl'); await settle()
  answer({ amount: 5000, present: 'redirect', redirectUrl: 'https://pay.example' }); await settle()
  assert.match(a.text(), /\$10\$20\$50/)
  assert.doesNotMatch(a.text(), /¥|rechargeRedirectHint/)
})

test('top-up: when the site cannot be read, it says so and closes; the next try works', async (t) => {
  const a = app(t, 'components/RechargeDialog.vue')
  a.asked[0].fail(); await settle()
  assert.equal(a.text(), '')
  assert.deepEqual(a.toasts, ['admin.rechargeCreateFailed'])
  assert.deepEqual(a.closed, [false])
  a.visible.value = true; await settle()
  a.asked[1].site('intl'); await settle()
  assert.match(a.text(), /\$10\$20\$50/)
})

test('plan: no price and no order before the site is known, none on the international site', async (t) => {
  const a = app(t, 'components/ProSubscribeDialog.vue')
  await settle()
  assert.equal(a.text(), '')
  assert.deepEqual(a.orders, [])
  a.asked[0].site('intl'); await settle()
  assert.match(a.text(), /proSubscribeIntlNote/)
  assert.doesNotMatch(a.text(), /¥/)
  assert.deepEqual(a.orders, [])
  a.site.resetSiteLinks(); a.asked.at(-1).site('cn'); await settle()
  assert.match(a.text(), /¥9\.90/)
  assert.deepEqual(a.orders, ['plan'])
})

test('an answer from before the switch does not bring the old site back', async (t) => {
  const a = app(t, 'components/RechargeDialog.vue')
  a.site.resetSiteLinks()
  a.asked[1].site('intl'); await settle()
  a.asked[0].site('cn'); await settle()
  assert.match(a.text(), /\$10\$20\$50/)
  assert.equal(a.site.siteLinks().current, 'intl')
})

test('a site the backend does not list is not guessed', async (t) => {
  const a = app(t, 'components/RechargeDialog.vue')
  a.asked[0].site('elsewhere'); await settle()
  assert.equal(a.text(), '')
  assert.deepEqual(a.toasts, ['admin.rechargeCreateFailed'])
})

test('no screen takes a price or currency from the stand-in site', () => {
  for (const file of ['components/RechargeDialog.vue', 'components/ProSubscribeDialog.vue', 'components/UnlockHint.vue', 'components/admin/AdminPane.vue', 'pages/project-overview/stagingArea.js']) {
    assert.doesNotMatch(read(file), /siteLinks\(\)\.current/, file)
  }
  assert.match(read('components/account/AccountLoginDialog.vue'), /siteStatus\.current === 'cn' && (mode === 'login'|planOf)/)
})
