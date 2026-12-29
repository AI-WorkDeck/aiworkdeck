// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Settings, account part: every sum carries ¥ or $, the Pro prices stand together, and nothing is shown that the
// website did not answer (dev-board#2827). Runs the real template with the real computed values and the real texts.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { compileTemplate } from 'vue/compiler-sfc'
import * as Vue from 'vue'
import * as SSR from 'vue/server-renderer'
import * as prices from '../../src/utils/prices.js'
import * as offers from '../../src/utils/offers.js'

const texts = async (locale) => Object.fromEntries(await Promise.all(['admin', 'platform', 'prices'].map(async (ns) => [ns, (await import(`../../src/locales/${locale}/${ns}.js`)).default])))
const zh = await texts('zh-CN'), en = await texts('en-US')
const read = (path) => readFileSync(new URL('../../src/' + path, import.meta.url), 'utf8')
const source = read('components/admin/AdminPane.vue')
const section = source.slice(source.indexOf('<!-- 会员钱包卡'), source.indexOf(`<SettingsSection :title="$t('admin.accountTitle')"`))
const code = compileTemplate({ source: section, filename: 'AdminPane.vue', id: 'money', ssr: true, ssrCssVars: [] }).code
  .replace(/^import \{([\s\S]*?)\} from "vue"$/m, 'const {$1} = Vue').replace(/^import \{([\s\S]*?)\} from "vue\/server-renderer"$/m, 'const {$1} = SSR').replace(/\bas\b/g, ':').replace('export function ssrRender', 'function ssrRender')
const ssrRender = new Function('Vue', 'SSR', code + ';return ssrRender')(Vue, SSR)

/** One computed value or method of the page, as it is in the file. */
function member(name) {
  const start = source.search(new RegExp(`^    ${name}\\(`, 'm'))
  if (start < 0) return {}
  const body = source.slice(start, source.indexOf('\n    },', start) + 6)
  const deps = { ...prices, ...offers }
  return new Function(...Object.keys(deps), `return { ${body} }`)(...Object.values(deps))
}
const words = (all) => (key, params = {}) => {
  const text = key.split('.').reduce((at, part) => at && at[part], all)
  assert.equal(typeof text, 'string', `no text for ${key}`)
  return text.replace(/\{(\w+)\}/g, (_, name) => { assert.ok(name in params, `${key} needs ${name}`); return params[name] })
}
const page = (site, data) => ({
  siteInUse: site, account: { connected: true }, walletCircleFirm: null, walletBqtQingtian: null, walletBqtMember: null, isBqtBilling: false, redeemBusy: false, showTiers: true, codesOffered: true,
  redeemCodeInput: '', tierRulesOpen: true, membershipTiers: [], membershipData: null, tierBonusPermille: 0, membershipTierName: 'Gold', nextTierName: '', tierProgressPercent: 0,
  walletData: { loaded: true, available: true, balanceCents: 2000, subscription: data.subscription || null }, prices: { services: [], offers: {} }, ...data,
})
const computed = { ...member('isCnSite'), ...member('walletCurrencySymbol'), ...member('walletBalanceText'), ...member('subscription'), ...member('pro'), ...member('proContents'), ...member('plan'), ...member('topUpOffered') }
/** Vue's own output only: a tag becomes a space, a comment nothing */
const textOf = (html) => html.split('<').map((part, i) => (i === 0 ? part : (part.startsWith('!--') ? '' : ' ') + part.slice(part.indexOf('>') + 1))).join('')
async function show(site, all, data = {}) {
  const app = Vue.createSSRApp({ ssrRender, data: () => page(site, data), computed, methods: { ...member('subscriptionAmount'), hasWeeklyLimit: prices.hasWeeklyLimit, formatUsageTime: (v) => v, tierDisplayName: (t) => t.key } })
  app.component('SettingsSection', { props: ['title', 'description'], render() { return Vue.h('section', [this.title, '|', this.description, '|', this.$slots.default?.()]) } })
  app.config.globalProperties.$t = words(all)
  app.config.globalProperties.$i18n = { locale: all === zh ? 'zh-CN' : 'en-US' }
  app.config.warnHandler = () => {}
  return textOf(await SSR.renderToString(app)).replace(/[\u2066\u2069]/g, '').replace(/\s+/g, ' ')
}
const offer = (over = {}) => ({ active: false, introOffer: { eligible: true, priceCents: 990, standardPriceCents: 14900, totalMonths: 3, ...over } })
const CN = { services: [], offers: { monthlyLimitCents: 74500, weeklyLimitCents: 20000, cloudStorageBytes: 3221225472 } }

test('no plan yet: both prices together, what is in it, and no automatic renewal', async () => {
  const cn = await show('cn', zh, { subscription: offer(), prices: CN })
  assert.match(cn, /每次 30 天，前 3 次 ¥9\.9，之后 ¥149。/)
  assert.match(cn, /¥745 的 AI 用量，每周最多 ¥200/)
  assert.match(cn, /3 GB 云空间/)
  assert.match(cn, /不自动扣款/)
  assert.match(cn, /看看个人 Pro/)
  const intl = await show('intl', en, { subscription: offer({ priceCents: 199, standardPriceCents: 1900 }), prices: { services: [], offers: { monthlyLimitCents: 10000, weeklyLimitCents: 2700, cloudStorageBytes: 3221225472 } } })
  assert.match(intl, /30 days at a time, \$1\.99 the first 3 times, then \$19\./)
  assert.match(intl, /\$100 of AI use, up to \$27 a week/)
  assert.doesNotMatch(intl, /¥/)
})

test('no plan yet: who used up the first price reads the normal price only', async () => {
  const text = await show('cn', zh, { subscription: offer({ eligible: false }), prices: CN })
  assert.match(text, /¥149 \/ 30 天/)
  assert.doesNotMatch(text, /9\.9/)
})

test('no plan yet: what the website does not answer is not shown', async () => {
  const text = await show('cn', zh, { subscription: { active: false }, prices: null })
  assert.match(text, /当前未开通个人 Pro 订阅/)
  assert.doesNotMatch(text, /¥(?!20\.00)|AI 用量，每周|云空间/)
})

test('a running plan: used and included in the currency of the site', async () => {
  const plan = { active: true, monthlyUsedCents: 12345, monthlyLimitCents: 74500, weeklyUsedCents: 0, weeklyLimitCents: 20000, weeklyEnd: 'W', periodEnd: 'P' }
  const text = await show('cn', zh, { subscription: plan })
  assert.match(text, /本周期：¥123\.45 \/ ¥745/)
  assert.match(text, /本周：¥0 \/ ¥200/)
  assert.match(await show('intl', en, { subscription: { ...plan, monthlyLimitCents: null } }), /This period: \$123\.45 \/ —/)
  const noWeek = await show('intl', en, { subscription: { ...plan, monthlyUsedCents: 500, monthlyLimitCents: 2000, weeklyLimitCents: 2000 } })
  assert.match(noWeek, /This period: \$5 \/ \$20/)
  assert.doesNotMatch(noWeek, /This week/)
})

test('levels: shown in percent, and not at all when the account has none', async () => {
  const membershipData = { growthPoints: 5, tier: { key: 'gold' } }
  const text = await show('cn', zh, { membershipData, tierBonusPermille: 15, membershipTiers: [{ key: 'gold', threshold: 1, bonusPermille: 15 }] })
  assert.match(text, /赠 1\.5%/)
  assert.doesNotMatch(text, /‰/)
  const none = await show('cn', zh)
  assert.match(none, /¥20\.00/)
  assert.doesNotMatch(none, /成长值|等级/)
})

test('spending: sums carry the currency, and nothing is shown before the site is known', () => {
  const vm = (site) => ({ siteInUse: site, $t: words(zh), platformRemote: { pendingHoldCents: 120, balanceCents: 450, usage: { totalCents: 1230, month: '2026-12' } }, platformState: { budget: { lowBalanceCents: 1000 } } })
  const run = (name, site) => member(name)[name].call(vm(site))
  assert.match(run('pendingHoldNotice', 'cn'), /有 ¥1\.2 正被/)
  assert.match(run('lowBalanceNotice', 'cn'), /余额 ¥4\.5，已低于你设定的 ¥10/)
  assert.match(run('usageTotalText', 'intl'), /合计 \$12\.30/)
  for (const name of ['pendingHoldNotice', 'lowBalanceNotice', 'usageTotalText']) assert.equal(run(name, ''), '', name)
})

test('a redeemed code says how much money came in', async () => {
  const toasts = []
  const start = source.indexOf('    async onRedeemCode() {')
  const method = source.slice(start, source.indexOf('\n    },', start) + 6)
  const redeem = (answer) => new Function('redeemAccountCode', 'uni', 'errorText', ...Object.keys(prices), `return { ${method} }`)(async () => answer, { $emit() {}, showToast: (o) => toasts.push(o.title) }, (e) => String(e), ...Object.values(prices)).onRedeemCode
  const vm = { redeemCodeInput: 'X', siteInUse: 'cn', $t: words(zh), loadAccount: async () => {}, loadWallet: async () => {}, loadUserInfo: async () => {} }
  await redeem({ kind: 'gift', amountCents: 5000 }).call({ ...vm })
  await redeem({ kind: 'circle_firm', firmName: 'F', suffix: 's', amountCents: 1050 }).call({ ...vm })
  assert.equal(toasts[0], '兑换成功，已入账 ¥50')
  assert.match(toasts[1], /¥10\.5/)
})

test('no page asks for a text that is gone', () => {
  for (const path of ['components/admin/AdminPane.vue', 'components/account/AccountLoginDialog.vue']) {
    assert.doesNotMatch(read(path), /promoLine|proIntroBanner|platform\.usageCredits|platform\.budgetUnit|InactiveNoteCn|SubscribeBtnCn|promoActive|PROMO_END/, path)
  }
})
