// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 广场价格的币种跟着站点（dev-board#2827 第 9 点）：国际站是美元，站点未知时不写金额。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { currencySymbol } from '../../src/utils/prices.js'

const source = readFileSync(new URL('../../src/utils/marketPricing.js', import.meta.url), 'utf8')
  .replace(/^import .*$/gm, '').replaceAll('export function', 'function')
const pricing = (site) => new Function('activeSite', 'currencySymbol', 't', 'siteBaseUrl',
  source + '\nreturn { formatPrice, priceLabel }')(() => site, currencySymbol, (k) => k, () => '')

test('the marketplace writes the currency of the site', () => {
  assert.equal(pricing('cn').formatPrice(1990), '¥19.90')
  assert.equal(pricing('intl').formatPrice(1990), '$19.90')
  assert.equal(pricing('intl').priceLabel({ priceCents: 500 }), '$5.00')
})

test('no amount while the site is unknown', () => {
  assert.equal(pricing('').formatPrice(1990), '')
  assert.equal(pricing('').priceLabel({ priceCents: 1990 }), '')
  assert.equal(pricing('').priceLabel({ priceCents: 0 }), 'market.free')
})

test('the buy button of the detail page falls back to the word without a price', () => {
  const detail = readFileSync(new URL('../../src/components/MarketDetailPane.vue', import.meta.url), 'utf8')
  assert.match(detail, /priceText \? \$t\('market\.buyWithPrice', \{ price: priceText \}\) : \$t\('market\.buy'\)/)
})
