// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#853：模型选择器的价格显示（实付价 / 标价口径、数字格式、贵贱档位）。
//
// 判据在 src/utils/modelPricing.js；接线（两处下拉都换成共享组件、组件真的读这些函数）
// 用文件末尾的 source 断言守——判据对了而没接上去是最典型的静默失效。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'
import { parse } from '@vue/compiler-sfc'
import {
  formatPriceNumber,
  formatFactor,
  formatRateDate,
  modelPriceTexts,
  normalizePriceDisplay,
  priceLevelOf,
  chargedFormula,
  hasModelPrice,
  isReferencePrice,
  isolateAmount,
  usageCost,
  usageOtherAmount,
} from '../../src/utils/modelPricing.js'

test('数字格式：小于 1 两位有效数字，小于 100 一位小数，否则取整', () => {
  assert.equal(formatPriceNumber(0.0301), '0.030')
  assert.equal(formatPriceNumber(0.753), '0.75')
  assert.equal(formatPriceNumber(0.08596), '0.086')
  assert.equal(formatPriceNumber(1.506), '1.5')
  assert.equal(formatPriceNumber(5), '5.0', '不去末尾 0：一列数字才对得齐')
  assert.equal(formatPriceNumber(26.28), '26.3')
  assert.equal(formatPriceNumber(99.94), '99.9')
  assert.equal(formatPriceNumber(131.4), '131')
  assert.equal(formatPriceNumber(1234.5), '1235')
})

test('数字格式：进位跨段时按下一段写，不出现 1.0 位于 <1 段、100.0 位于 <100 段', () => {
  assert.equal(formatPriceNumber(0.996), '1.0')
  assert.equal(formatPriceNumber(99.96), '100')
})

test('数字格式：异常值不抛、不显示成 0', () => {
  assert.equal(formatPriceNumber(0), '0')
  for (const bad of [null, undefined, '', NaN, -1, Infinity, 'abc']) {
    assert.equal(formatPriceNumber(bad), '-', String(bad))
  }
  assert.equal(formatPriceNumber(1e-7), '0.00000010', '极小值不许写成科学计数法')
})

test('口径规范化：旧后端缺 priceDisplay 时就是美元标价', () => {
  assert.deepEqual(normalizePriceDisplay(undefined), {
    basis: 'list', currency: 'USD', listCurrency: 'USD', factor: 1, exchangeRate: null, marginMultiplier: null,
    channel: 'unknown', rateSource: '', rateUpdatedAt: '',
  })
  const charged = normalizePriceDisplay({ basis: 'charged', currency: 'CNY', factor: 8.52, channel: 'platform', rateSource: 'live', rateUpdatedAt: '2026-09-23T02:00:00Z' })
  assert.equal(charged.basis, 'charged')
  assert.equal(charged.currency, 'CNY')
  // 脚注要拆开写「汇率 × 平台系数」，乘积不能冒充汇率：两项都得透传
  const split = normalizePriceDisplay({ basis: 'charged', currency: 'CNY', factor: 8.1, exchangeRate: 6.7468, marginMultiplier: 1.2 })
  assert.equal(split.exchangeRate, 6.7468)
  assert.equal(split.marginMultiplier, 1.2)
  assert.equal(normalizePriceDisplay({ basis: 'list', exchangeRate: 7, marginMultiplier: 1.2 }).exchangeRate, null)
  // 不认识的币种 / 非正 factor：不许按实付价显示
  assert.equal(normalizePriceDisplay({ basis: 'charged', currency: 'EUR', factor: 8 }).basis, 'list')
  assert.equal(normalizePriceDisplay({ basis: 'charged', currency: 'CNY', factor: 0 }).basis, 'list')
})

test('两个数：实付价读 display*，标价读美元字段，旧后端缺 display* 也能显示', () => {
  const m = { inputPricePerM: 3, outputPricePerM: 15, displayInputPerM: 25.56, displayOutputPerM: 127.8 }
  assert.deepEqual(modelPriceTexts(m, { basis: 'charged', currency: 'CNY', factor: 8.52 }), { input: '¥25.6', output: '¥128' })
  assert.deepEqual(modelPriceTexts({ ...m, displayInputPerM: 3, displayOutputPerM: 15 }, { basis: 'list' }), { input: '$3.0', output: '$15.0' })
  assert.deepEqual(modelPriceTexts({ inputPricePerM: 0.03, outputPricePerM: 0.13 }, undefined), { input: '$0.030', output: '$0.13' })
  // 实付价口径下缺 display* 说明后端出错：显示 '-'，不拿美元数冒充人民币
  assert.deepEqual(modelPriceTexts({ inputPricePerM: 3, outputPricePerM: 15 }, { basis: 'charged', currency: 'CNY', factor: 8.52 }), { input: '-', output: '-' })
})

// 国际站官方通道现有的 15 个模型，[美元基价]，实付 = 基价 × 1.2（dev-board#2835）
const INTL_BASE = {
  'deepseek/deepseek-v4-pro': [1.91, 3.83], 'deepseek/deepseek-v4-flash': [0.21, 0.56], 'moonshotai/kimi-k3': [3.3, 16.5],
  'x-ai/grok-4.3': [1.25, 2.5], 'z-ai/glm-5.2': [0.62, 2.42], 'moonshotai/kimi-k2.6': [0.65, 3.41],
  'moonshotai/kimi-k3.1-pro': [0.3, 8], 'minimax/minimax-m3': [0.3, 1.2], 'anthropic/claude-sonnet-5': [2, 10],
  'anthropic/claude-sonnet-5.5': [2, 10], 'anthropic/claude-haiku-4.5': [1, 5], 'google/gemini-3.6-flash': [0.75, 3.75],
  'openai/gpt-5.6-terra': [2, 12], 'x-ai/grok-4.5': [2, 6],
  'anthropic/claude-opus-5.5': [4, 20],
}

test('美元实付价向上取到显示精度：显示的数不低于实扣；人民币与标价的写法不变', () => {
  const usd = { basis: 'charged', currency: 'USD', factor: 1.2 }
  const text = (v, d = usd) => modelPriceTexts({ displayInputPerM: v, displayOutputPerM: v }, d).input
  const shown = (v) => Number(text(v).slice(1))
  for (const [id, prices] of Object.entries(INTL_BASE)) {
    for (const base of prices) {
      const exact = Math.round(base * 1.2 * 1e6) / 1e6
      assert.ok(shown(exact) >= exact, `${id}: ${text(exact)} < ${exact}`)
    }
  }
  for (let i = 1; i <= 200000; i += 7) {   // 0.001 … 200，不多进一格
    const v = i / 1000, step = v < 0.1 ? 0.001 : v < 1 ? 0.01 : v < 100 ? 0.1 : 1
    assert.ok(shown(v) >= v && shown(v) - v < step, `${v} → ${text(v)}`)
  }
  for (const [v, want] of [[0.252, '$0.26'], [0.672, '$0.68'], [2.292, '$2.3'], [3.96, '$4.0'], [0.744, '$0.75'], [2.904, '$3.0'],
    [2.4, '$2.4'], [0.36, '$0.36'], [14.4, '$14.4'], [0.996, '$1.0'], [99.96, '$100'], [0.0301, '$0.031'], [0, '$0']]) assert.equal(text(v), want)
  assert.equal(text(0.252, { basis: 'charged', currency: 'CNY', factor: 8.1 }), '¥0.25')
  assert.equal(text(0.252, { basis: 'list' }), '$0.25')
})

test('参考价与核实价：数字都显示，只有参考价带标记；完全没有数字才不显示', () => {
  const usd = { basis: 'charged', currency: 'USD', factor: 1.2 }
  const reference = { displayInputPerM: 0.12, displayOutputPerM: 0.24, priceBasis: 'reference' }
  assert.equal(hasModelPrice(reference, usd), true)
  assert.equal(isReferencePrice(reference), true)
  assert.equal(isReferencePrice({ displayInputPerM: 3.6, displayOutputPerM: 18, priceBasis: 'standard' }), false)
  for (const m of [{}, null, undefined]) assert.equal(isReferencePrice(m), false, '国内站 / 旧后端没有这个字段：不标')
  for (const d of [usd, { basis: 'list' }, undefined]) {
    assert.equal(hasModelPrice({ id: 'x/unknown' }, d), false)
    assert.equal(hasModelPrice({ inputPricePerM: null, outputPricePerM: null, displayInputPerM: null, displayOutputPerM: null }, d), false)
  }
  assert.equal(hasModelPrice({ displayInputPerM: 0, displayOutputPerM: 0 }, usd), true)
  const dropdown = readFileSync(new URL('../../src/components/ModelSelectorDropdown.vue', import.meta.url), 'utf8')
  assert.match(dropdown, /v-if="hasModelPrice\(m, display\)" class="model-option-price"/)
  assert.match(dropdown, /v-if="isReferencePrice\(m\)" class="model-reference-tag" :title="\$t\('chat\.modelPriceReferenceHint'\)"/)
  const admin = readFileSync(new URL('../../src/components/admin/AdminPane.vue', import.meta.url), 'utf8')
  assert.match(admin, /isReferencePrice\(m\) \? ' · ' \+ this\.\$t\('chat\.modelPriceReference'\)/)
})

test('参考价的标记与提示：20 个语种都有，且不是照抄英文', async () => {
  const root = new URL('../../src/locales/', import.meta.url)
  const codes = readdirSync(root, { withFileTypes: true }).filter(d => d.isDirectory()).map(d => d.name)
  assert.equal(codes.length, 20)
  const en = (await import(new URL('en-US/chat.js', root))).default
  for (const code of codes) {
    const words = (await import(new URL(`${code}/chat.js`, root))).default
    for (const key of ['modelPriceReference', 'modelPriceReferenceHint']) {
      assert.ok(words[key], `${code} 缺 ${key}`)
      if (code !== 'en-US') assert.notEqual(words[key], en[key], `${code} ${key}`)
    }
  }
})

test('档位：只认后端下发的 1..4，缺字段不自己算', () => {
  assert.equal(priceLevelOf({ priceLevel: 1 }), 1)
  assert.equal(priceLevelOf({ priceLevel: 4 }), 4)
  for (const bad of [0, 5, 2.5, '3', null, undefined]) {
    assert.equal(priceLevelOf({ priceLevel: bad }), 0, String(bad))
  }
  assert.equal(priceLevelOf({ inputPricePerM: 3, outputPricePerM: 15 }), 0)
})

test('汇率与日期的显示', () => {
  assert.equal(formatFactor(8.52), '8.52')
  assert.equal(formatFactor(1.2), '1.20')
  assert.equal(formatFactor(0), '')
  assert.match(formatRateDate('2026-09-23T02:00:00Z'), /^2026-09-2[23]$/)
  assert.equal(formatRateDate('not-a-date'), '')
  assert.equal(formatRateDate(null), '')
})

test('接线：两处下拉都用共享组件，ChatInterface 里不再有第二份价格格式化', () => {
  const chat = readFileSync(new URL('../../src/components/ChatInterface.vue', import.meta.url), 'utf8')
  // 模型选择收进右上角「⋯」菜单（dev-board#2460）：空态与对话中共用菜单里这一处共享组件
  assert.equal((chat.match(/<ModelSelectorDropdown\b/g) || []).length, 0, 'ChatInterface 不再自带模型下拉')
  const menu = readFileSync(new URL('../../src/components/chat/ChatMoreMenu.vue', import.meta.url), 'utf8')
  assert.equal((menu.match(/<ModelSelectorDropdown\b/g) || []).length, 1)
  assert.doesNotMatch(menu, /priceLabel|formatPrice\s*=/, '价格格式化只许在 modelPricing.js 一处')
  assert.doesNotMatch(chat, /priceLabel|formatPrice\s*=/, '价格格式化只许在 modelPricing.js 一处')
  const dropdown = readFileSync(new URL('../../src/components/ModelSelectorDropdown.vue', import.meta.url), 'utf8')
  for (const fn of ['modelPriceTexts', 'priceLevelOf', 'normalizePriceDisplay']) {
    assert.match(dropdown, new RegExp(fn), `下拉组件没用 ${fn}`)
  }
  assert.match(dropdown, /tabular-nums/, '价格列必须是等宽数字')
})

test('文案：两套语言键成对', async () => {
  const zh = (await import('../../src/locales/zh-CN/chat.js')).default
  const en = (await import('../../src/locales/en-US/chat.js')).default
  const keys = Object.keys(zh).filter(k => k.startsWith('modelPrice'))
  assert.ok(keys.length >= 8, `价格文案键太少: ${keys}`)
  for (const k of keys) assert.ok(typeof en[k] === 'string' && en[k], `en-US 缺 ${k}`)
})

// BUG-43（v0.49.0 真机测试 C5 观察）：自备 Key 档的脚注只写「由你自己的 OpenRouter 账户按此计费」，
// 看着像官方版在按美元收钱。自备 Key 是旧配置（官方口径是从账户余额结算，见 admin.legacyProviderBody），
// 美元标价对这档用户仍是事实、不能折成人民币（那是报一个他不会付的价），但脚注要说清是旧设置、
// 以及切回官方通道后从账户余额扣费。
test('自备 Key 档脚注：点明是旧的自备 Key 设置，并说明官方通道从账户余额扣费', async () => {
  const zh = (await import('../../src/locales/zh-CN/chat.js')).default
  const en = (await import('../../src/locales/en-US/chat.js')).default
  assert.match(zh.modelPriceListByok, /旧的自备 Key/)
  assert.match(zh.modelPriceListByok, /账户余额/)
  assert.match(en.modelPriceListByok, /legacy own-key/i)
  assert.match(en.modelPriceListByok, /account balance/)
})

// dev-board#2027：国内站目录本身就是人民币标价，后端为兼容旧版仍下发 exchangeRate=1。
// 脚注不许再写「厂商美元标价 × 汇率 1.00」——那看着像少收了 7 倍。
test('国内站人民币标价：脚注写「厂商人民币标价 × 平台系数」，不出现汇率 1.00', async () => {
  const cny = normalizePriceDisplay({ basis: 'charged', currency: 'CNY', listCurrency: 'CNY', factor: 1.2, exchangeRate: 1, marginMultiplier: 1.2 })
  assert.equal(cny.listCurrency, 'CNY')
  assert.deepEqual(chargedFormula(cny), { key: 'chat.modelPriceChargedSplitCnyList', params: { margin: '1.20' } })
  // 国际/美元标价照旧拆成「汇率 × 平台系数」
  const usdList = normalizePriceDisplay({ basis: 'charged', currency: 'CNY', factor: 8.1, exchangeRate: 6.7468, marginMultiplier: 1.2 })
  assert.equal(usdList.listCurrency, 'USD')
  assert.deepEqual(chargedFormula(usdList), { key: 'chat.modelPriceChargedSplitCny', params: { rate: '6.75', margin: '1.20' } })
  assert.deepEqual(chargedFormula(normalizePriceDisplay({ basis: 'charged', currency: 'USD', factor: 1.2 })),
    { key: 'chat.modelPriceChargedUsd', params: { rate: '1.20' } })
  const zh = (await import('../../src/locales/zh-CN/chat.js')).default
  const en = (await import('../../src/locales/en-US/chat.js')).default
  assert.match(zh.modelPriceChargedSplitCnyList, /人民币标价/)
  assert.doesNotMatch(en.modelPriceChargedSplitCnyList, /USD|exchange rate/)
  const dropdown = readFileSync(new URL('../../src/components/ModelSelectorDropdown.vue', import.meta.url), 'utf8')
  assert.match(dropdown, /chargedFormula\(/, '下拉脚注要走 chargedFormula')
})

// dev-board#2835：国际站官方通道的脚注。其余情形的文案一字不动，自备 Key 尤其不能说「含我们的加价」。
test('脚注：只有国际站官方通道说「已含平台加收」，其余情形照旧', async () => {
  const vueSource = readFileSync(new URL('../../src/components/ModelSelectorDropdown.vue', import.meta.url), 'utf8')
  const script = parse(vueSource).descriptor.script.content.replace(/^import[\s\S]*?from '.*'$/gm, '').replace('export default', 'return')
  const pricing = await import('../../src/utils/modelPricing.js')
  const names = [...Object.keys(pricing), 'requireAccount']
  const basisLine = new Function(...names, script)(...names.map(n => pricing[n])).computed.basisLine
  /** 脚注真正用到的文案键（组件自己的 basisLine，不是只测纯函数） */
  const shown = (display, model = {}) => {
    const used = []
    basisLine.call({
      display: normalizePriceDisplay(display), groups: [{ models: [{ id: 'a/b', ...model }] }],
      $t: (k, params) => { used.push(params && 'margin' in params ? `${k}|${params.margin}` : k); return k },
    })
    return used.map(k => k.replace('chat.modelPrice', '')).filter(k => /^(Charged|List|Fee)/.test(k))
  }
  const usd = { basis: 'charged', channel: 'platform', currency: 'USD', factor: 1.2, exchangeRate: 1, marginMultiplier: 1.2, rateSource: 'live' }
  const list = { basis: 'list', currency: 'USD', factor: 1 }
  // 国际站官方通道：有无「参考价」的模型都说这一句，不跟汇率来源
  assert.deepEqual(shown(usd, { priceBasis: 'reference' }), ['FeeIncluded|20'])
  assert.deepEqual(shown(usd, { priceBasis: 'standard' }), ['FeeIncluded|20'])
  assert.deepEqual(shown({ ...usd, factor: 1.155, marginMultiplier: 1.155 }, { priceBasis: 'standard' }), ['FeeIncluded|15.5'])
  // 国际站律所账户（网关清单，没有 priceBasis）
  assert.deepEqual(shown({ ...usd, rateSource: null }), ['ChargedSplitUsd|1.20'])
  // 自备 Key、本机模型、取不到加价
  assert.deepEqual(shown({ ...list, channel: 'byok' }), ['ListByok'])
  assert.deepEqual(shown({ ...list, channel: 'byok' }, { priceBasis: 'reference' }), ['ListByok'])
  assert.deepEqual(shown({ ...list, channel: 'local' }), ['ListLocal'])
  assert.deepEqual(shown({ ...list, channel: 'platform' }, { priceBasis: 'reference' }), ['ListPlatform'])
  // 国内站
  assert.deepEqual(shown({ ...usd, currency: 'CNY', listCurrency: 'CNY', rateSource: null }), ['ChargedSplitCnyList|1.20'])
  assert.deepEqual(shown({ ...usd, currency: 'CNY', factor: 8.1, exchangeRate: 6.75, rateSource: null }, { priceBasis: 'reference' }), ['ChargedSplitCny|1.20'])
})

test('脚注文案：20 种语言都用自己的「参考价」标记原词和 {margin}', async () => {
  const dir = new URL('../../src/locales/', import.meta.url)
  const locales = readdirSync(dir).filter(l => /^[a-z]{2}-[A-Z]{2}$/.test(l))
  assert.equal(locales.length, 20)
  for (const l of locales) {
    const m = (await import(new URL(`${l}/chat.js`, dir))).default
    assert.ok(m.modelPriceFeeIncluded.includes('{margin}'), l)
    assert.ok(m.modelPriceFeeIncluded.includes(m.modelPriceReference), `${l}: ${m.modelPriceReference}`)
    assert.doesNotMatch(m.modelPriceFeeIncluded, /20|%\{/, l)
  }
})

// dev-board#2632：已结算的写官网实扣额，估算的带 ≈，没有金额的不顶成 0，也不逐行进位到 0.01。
test('用量明细：实扣额原样写，估算带 ≈，没有金额返回 null', () => {
  const row = { costSource: 'platform', currency: 'USD' }
  assert.deepEqual(usageCost({ ...row, state: 'charged', micros: 36800 }), { amount: '$0.04', exactAmount: '$0.0368' })
  assert.deepEqual(usageCost({ ...row, state: 'estimate', micros: 3480 }), { amount: '<$0.01', exactAmount: '≈$0.0035' })
  assert.deepEqual(usageCost({ ...row, state: 'charged', micros: 170000, currency: 'CNY' }), { amount: '¥0.17', exactAmount: '' })
  assert.deepEqual(usageCost({ ...row, state: 'charged', micros: 0 }), { amount: '$0.00', exactAmount: '' })
  assert.equal(usageCost({ ...row, state: 'settling', micros: null }), null)
  assert.equal(usageCost({ costSource: 'platform', cost: 0.0042 }), null, '没有加价的厂商价不许显示成扣费')
  assert.deepEqual(usageCost({ costSource: 'estimate', cost: 0.012 }), { amount: '≈$0.01', exactAmount: '' })
  assert.equal(usageCost({ costSource: 'estimate', cost: null }), null)
})

test('用量明细：每种状态各有说法，只有刚结束的写「待结算」', () => {
  const admin = readFileSync(new URL('../../src/components/admin/AdminPane.vue', import.meta.url), 'utf8')
  const body = name => {
    const from = admin.indexOf(`    ${name}(row) {`)
    return admin.slice(from + `    ${name}(row) `.length, admin.indexOf('\n    },', from) + 6)
  }
  const $t = (key, p) => (p ? `${key}:${p.amount}` : key)
  const call = (name, row) => new Function('usageCost', 'usageOtherAmount', 'isolateAmount', 'row', body(name)).call(
    { $t, usageSourceLabel: r => call('usageSourceLabel', r) }, usageCost, usageOtherAmount, isolateAmount, row)
  const row = { costSource: 'platform', currency: 'USD', micros: 20000, nonWalletMicros: 0, paidBy: null }
  const iso = s => `\u2066${s}\u2069`
  const shown = r => [call('usageCostText', r), call('usageNotes', r)]
  assert.deepEqual(shown({ ...row, state: 'charged' }), [iso('$0.02'), ' · admin.usagePlatform'])
  assert.deepEqual(shown({ ...row, state: 'estimate' }), [iso('≈$0.02'), ' · admin.usagePlatformEstimate'])
  assert.deepEqual(shown({ ...row, state: 'settling', micros: null }), ['admin.pendingSettlement', ''])
  assert.deepEqual(shown({ ...row, state: 'unavailable', micros: null }), ['admin.usageNoAmount', ''])
  // 整笔由订阅额度付 + 不含演示文稿：两件事都要写
  assert.deepEqual(shown({ ...row, state: 'charged', paidBy: 'subscription', nonWalletMicros: 20000, partial: true }),
    [iso('$0.02'), ' · admin.usagePaidSubscription · admin.usageNoPresentation'])
  // ¥1.00 里 ¥0.60 是订阅额度：金额列只写钱包付的 ¥0.40
  assert.deepEqual(shown({ ...row, currency: 'CNY', state: 'charged', micros: 1000000, nonWalletMicros: 600000 }),
    [iso('¥0.40'), ` · admin.usagePlatform · admin.usagePlusOther:${iso('¥0.60')}`])
  assert.equal(call('usageCostText', { costSource: 'estimate', cost: null }), '—')
})

test('用量明细：迟到的回包不覆盖新账户，只有停在账户页时才为「待结算」再读', async () => {
  const admin = readFileSync(new URL('../../src/components/admin/AdminPane.vue', import.meta.url), 'utf8')
  const from = admin.indexOf('    async loadAccountUsage(again) {')
  const body = admin.slice(from + '    async loadAccountUsage(again) '.length, admin.indexOf('\n    },', from) + 6)
  const replies = []
  let timer = null, delay = 0
  const pane = {
    activeNav: 'account', accountUsage: null,
    get accountUsageRows() { return this.accountUsage?.rows || [] },
    loadAccountUsage(again) {
      return new Function('getAccountUsage', 'setTimeout', 'clearTimeout', 'again', `return (async function () ${body}).call(this)`)
        .call(this, () => new Promise(r => replies.push(r)), (fn, ms) => { timer = fn; delay = ms; return 1 }, () => { timer = null }, again)
    },
  }
  const a = pane.loadAccountUsage(), b = pane.loadAccountUsage()
  replies[1]({ owner: 'B', rows: [{ state: 'settling' }] }); await b
  replies[0]({ owner: 'A', rows: [] }); await a
  assert.equal(pane.accountUsage.owner, 'B')
  assert.ok(timer)
  const again = timer
  pane.activeNav = 'ai'; again()
  assert.equal(replies.length, 2, '离开账户页就不再读')
  pane.activeNav = 'account'; again()
  assert.equal(replies.length, 3)
  replies[2]({ owner: 'B', rows: [{ state: 'unavailable' }] }); await new Promise(r => setImmediate(r))
  assert.equal(timer, null)
  // 官网的回答没到齐：4 秒后补读一次，只补一次
  pane.loadAccountUsage()
  replies[3]({ rows: [{ state: 'estimate' }], local: { chargesOnTheWay: true } }); await new Promise(r => setImmediate(r))
  assert.equal(delay, 4000)
  timer()
  replies[4]({ rows: [{ state: 'estimate' }], local: { chargesOnTheWay: true } }); await new Promise(r => setImmediate(r))
  assert.equal(timer, null)
})

test('用量明细：重读账户状态时先清掉上一个账户的用量', async () => {
  const admin = readFileSync(new URL('../../src/components/admin/AdminPane.vue', import.meta.url), 'utf8')
  const method = (head, ...names) => {
    const from = admin.indexOf(`    ${head} {`)
    return new Function(...names, `return (async function () ${admin.slice(from + `    ${head} `.length, admin.indexOf('\n    },', from) + 6)}).call(this)`)
  }
  const pane = {
    account: { connected: true, keyMasked: 'awdk_****1234' }, accountUsage: { owner: 'A' },
    clearAccountUsage() { method('clearAccountUsage()', 'clearTimeout').call(this, () => {}) },
    loadAccountUsage() {}, loadTeamLine() {}, loadAccountProfile() {},
  }
  const load = () => method('async loadAccount()', 'getAccountStatus').call(pane, async () => ({ connected: true, keyMasked: 'awdk_****1234' })) // 末四位相同的另一把 Key
  await load()
  assert.equal(pane.accountUsage, null)
})
