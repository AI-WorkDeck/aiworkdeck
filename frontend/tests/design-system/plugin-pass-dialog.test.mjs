// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// AI Firm pass purchase dialog (owner, 12-08: "ugly"). uni-h5 rewrites a literal <button> into the styled
// uni-button (block, 18px, line-height 2.56, auto side margins): that produced unequal plan cards, a blob
// badge and a split footer. Plan titles come from the duration (20 locales), savings are computed.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'

const SRC = readFileSync(new URL('../../src/components/PluginSubscribeDialog.vue', import.meta.url), 'utf8')
// Strip HTML comments until none are left (a single pass can leave a re-formed '<!--').
const stripComments = (s) => { let prev; do { prev = s; s = s.replace(/<!--[\s\S]*?-->/g, '') } while (s !== prev); return s }
const template = stripComments(SRC.slice(0, SRC.indexOf('<script>')))
const script = SRC.slice(SRC.indexOf('<script>') + 8, SRC.indexOf('</script>'))
  .replace(/^import[\s\S]*?from\s*'[^']*'\s*$/gm, '').replace(/export default/, 'return')
const options = new Function('getPluginBillingPlans', 'createPluginSubscriptionOrder', 'getPluginBillingOrderStatus',
  'getAccountStatus', 'openExternalUrlChecked', 'refreshEntitlements', 'requireAccount', script)()

test('no literal <button> in the template; plan cards are radios; footer is [Close] [Pay]', () => {
  assert.doesNotMatch(template, /<button[\s>]/)
  assert.match(template, /role="radiogroup"/)
  assert.match(template, /role="radio"[\s\S]*:aria-checked=/)
  const footer = template.slice(template.indexOf('class="awd-footer"'))
  assert.ok(footer.indexOf("$t('common.close')") < footer.indexOf('confirmSubscribe'), 'Close comes before the primary action')
  assert.match(SRC, /\.awd-footer \{[^}]*justify-content: flex-end/)
  assert.match(SRC, /\.psub-plans \{[^}]*grid-template-columns: repeat\(2, minmax\(0, 1fr\)\)/)
  assert.match(SRC, /\.psub-plan-badge \{[^}]*inset-inline-end/)
})

test('per-day price and savings are computed against the dearest per-day plan', () => {
  const plans = [
    { skuId: 'm', days: 30, amountCents: 29900, currency: 'CNY' },
    { skuId: 'q', days: 90, amountCents: 79900, currency: 'CNY' },
  ]
  const vm = { plans, formatMoney: options.methods.formatMoney }
  vm.basePerDayCents = options.computed.basePerDayCents.call(vm)
  assert.equal(options.methods.perDayLabel.call(vm, plans[0]), '¥9.97')
  assert.equal(options.methods.savingsPercent.call(vm, plans[0]), 0)
  assert.equal(options.methods.savingsPercent.call(vm, plans[1]), 11)
  assert.equal(options.methods.perDayLabel.call(vm, { days: 0, amountCents: 1 }), '')
})

test('every locale has the new keys with their placeholders, no bullets, no internal "Plan B" label', async () => {
  const dir = new URL('../../src/locales/', import.meta.url)
  const locales = readdirSync(dir).filter((d) => /^[a-z]{2}-[A-Z]{2}$/.test(d))
  assert.equal(locales.length, 20)
  for (const loc of locales) {
    const m = (await import(new URL(`${loc}/pluginPlatform.js`, dir))).default
    assert.match(m.planDuration, /\{days\}/, loc)
    assert.match(m.planPerDay, /\{amount\}/, loc)
    assert.match(m.planSavings, /\{percent\}/, loc)
    assert.equal(m.daysPass, undefined, loc)
    for (const k of ['planRuleMaxThree', 'planRuleUnlock', 'planRulePrepaid']) assert.doesNotMatch(m[k], /^•/, `${loc}.${k}`)
    assert.doesNotMatch(m.planRulesTitle, /[(（]/, loc)
  }
})
