// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 广场价格的币种跟着站点（dev-board#2827 第 9 点）：国际站是美元，站点未知时不写金额。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { currencySymbol } from '../../src/utils/prices.js'
import { getLocaleMeta, SUPPORTED_LOCALES } from '../../src/utils/appLanguage.js'

const source = readFileSync(new URL('../../src/utils/marketPricing.js', import.meta.url), 'utf8')
  .replace(/^import .*$/gm, '').replaceAll('export function', 'function')
const pricing = (site, lang = 'zh-CN') => new Function('activeSite', 'currencySymbol', 't', 'siteBaseUrl', 'getLocaleMeta',
  source + '\nreturn { formatPrice, priceLabel, purchaseUrl }')(() => site, currencySymbol, (k) => k,
  () => (site === 'intl' ? 'https://intl.example' : 'https://cn.example'), () => getLocaleMeta(lang))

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

// 官网的 /plugins 只给 zh 和 en 转到插件页，其他语言是 404；/marketplace/plugins 每种语言都有。
test('the international site opens the purchase page in the language of the user', () => {
  const slugs = { 'en-US': 'en', 'zh-CN': 'zh', 'zh-TW': 'zh-hant', 'ja-JP': 'ja', 'pt-BR': 'pt', 'ar-SA': 'ar' }
  for (const [lang, slug] of Object.entries(slugs)) {
    assert.equal(pricing('intl', lang).purchaseUrl('plugin', 'x'), `https://intl.example/${slug}/marketplace/plugins`)
    assert.equal(pricing('intl', lang).purchaseUrl('skill', 'a b'), `https://intl.example/${slug}/skills/a%20b`)
  }
})

test('the international site opens in English for a language it does not have', () => {
  // 官网 i18n-config.ts 的语言表
  const site = ['zh', 'zh-hant', 'en', 'ja', 'ko', 'th', 'ms', 'id', 'vi', 'fr', 'de', 'es', 'pt', 'it', 'ru', 'el', 'tr', 'nl', 'hi', 'ar']
  for (const lang of SUPPORTED_LOCALES) {
    assert.ok(site.includes(pricing('intl', lang).purchaseUrl('skill', 'x').split('/')[3]), lang)
  }
  assert.equal(pricing('intl', 'xx-XX').purchaseUrl('skill', 'x'), 'https://intl.example/en/skills/x')
})

test('the China site stays on the Chinese pages in every language', () => {
  for (const site of ['cn', '']) for (const lang of SUPPORTED_LOCALES) {
    assert.equal(pricing(site, lang).purchaseUrl('plugin', 'x'), 'https://cn.example/zh/plugins')
    assert.equal(pricing(site, lang).purchaseUrl('skill', 'x'), 'https://cn.example/zh/skills/x')
  }
})
