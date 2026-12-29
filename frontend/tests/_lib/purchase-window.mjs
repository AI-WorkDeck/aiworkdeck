// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Opens the real top-up or plan window with the real site module on a made-up backend.
import assert from 'node:assert/strict'
import { existsSync, readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import * as bqt from '../../src/utils/bqtBilling.js'
const prices = existsSync(new URL('../../src/utils/prices.js', import.meta.url)) ? await import('../../src/utils/prices.js') : {}

const require = createRequire(import.meta.url)
const { JSDOM } = require('jsdom'), { parse } = require('@vue/compiler-sfc')
const dom = new JSDOM('<!doctype html><body></body>', { url: 'http://localhost' })
for (const key of ['window', 'document', 'Document', 'Element', 'Node', 'HTMLElement', 'SVGElement']) globalThis[key] = dom.window[key]
const Vue = require('vue/dist/vue.cjs.js')
export const read = (path) => readFileSync(new URL(`../../src/${path}`, import.meta.url), 'utf8')
const offers = existsSync(new URL('../../src/utils/offers.js', import.meta.url)) ? await import('../../src/utils/offers.js') : {}
export const settle = async () => { for (let i = 0; i < 6; i++) { await new Promise((r) => setImmediate(r)); await Vue.nextTick() } }

/** Every import of a source as a constant from `deps`, then its body. */
function evaluate(source, deps, tail = '') {
  const names = [...source.matchAll(/^import \{([^}]*)\} from .*$/gm)].flatMap((m) => m[1].split(',').map((n) => n.trim()).filter(Boolean))
  for (const name of names) assert.ok(name in deps, `the test does not know ${name}`)
  return new Function(...names, 'uni', source.replace(/^import .*$/gm, '').replace(/^export default/m, 'return').replace(/^export /gm, '') + tail)(...names.map((n) => deps[n]), deps.uni)
}

const SITES = [{ id: 'cn', baseUrl: 'https://cn.example' }, { id: 'intl', baseUrl: 'https://intl.example' }]
export const INTRO_OFFER = { eligible: true, priceCents: 990, standardPriceCents: 14900, totalMonths: 3, usedMonths: 0, recommendedSkuId: 'pro_monthly_intro', recommendedAmountCents: 990 }
export function app(t, component, api = {}) {
  const asked = [], toasts = [], orders = [], closed = []
  const deps = {
    ...Vue, ...bqt, ...prices, ...offers, t: (key) => key, errorText: (e, text) => text, DEFAULT_SITE: { id: 'cn', origin: '', accountPage: '' },
    getSiteStatus: () => new Promise((resolve, reject) => asked.push({ site: (current) => resolve({ current, sites: SITES }), fail: () => reject(new Error('starting')) })),
    getAccountBalance: async () => ({ billingLine: 'standard' }), getCloudAccountGeneration: () => 0, getRechargeStatus: async () => ({}), getPlatformPrices: async () => ({ services: [], offers: {} }),
    createAccountRecharge: async (cents) => { orders.push(cents); return { amount: cents, present: 'redirect', redirectUrl: 'https://pay.example', outTradeNo: '' } },
    createAccountSubscriptionOrder: async () => { orders.push('plan'); return { skuId: 'pro_monthly_intro', amount: 990, introOffer: INTRO_OFFER, present: 'redirect', redirectUrl: 'https://pay.example', outTradeNo: '' } },
    openExternalUrl: () => {}, refreshEntitlements: async () => {}, uni: { showToast: (o) => toasts.push(o.title), $emit() {} }, ...api,
  }
  const site = evaluate(read('utils/siteLinks.js'), deps, '\nreturn { loadSiteLinks, siteLinks, accountPageUrl, resetSiteLinks, ...(typeof activeSite === "undefined" ? {} : { activeSite }) }')
  Object.assign(deps, site)
  const { descriptor } = parse(read(component))
  const dialog = { ...evaluate(descriptor.script.content, deps), template: descriptor.template.content }
  const host = document.createElement('div'), visible = Vue.ref(true)
  document.body.append(host)
  const vue = Vue.createApp({ render: () => Vue.h(dialog, { visible: visible.value, 'onUpdate:visible': (v) => { visible.value = v; closed.push(v) } }) })
  vue.config.globalProperties.$t = (key, words) => key + (words ? ' ' + Object.values(words).join(' ') : '')
  vue.config.globalProperties.$i18n = { locale: 'en-US' }
  vue.directive('awd-modal', {})
  vue.mount(host)
  t.after(() => { vue.unmount(); host.remove() })
  return { asked, toasts, orders, closed, site, visible, text: () => host.textContent.replace(/\s+/g, ''), click: (sel) => host.querySelector(sel).click() }
}
