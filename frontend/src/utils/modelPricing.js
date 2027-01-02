// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 模型选择器的价格显示（dev-board#853）。
//
// 口径由后端 GET /api/ai/models 的 priceDisplay 决定，这里只做「怎么写出来」：
//   · basis='charged'：平台通道的实付价，display* 已乘好「官网扣费汇率 × 毛利乘数」，站点币种；
//   · basis='list'   ：厂商美元标价（自备 Key / 本地 / 取不到汇率），display* 等于美元标价。
// 贵贱档位 priceLevel 也由后端按美元综合单价算好下发（两站一致），前端**不许再算一份**——
// 阈值只在 AllowedModels.PRICE_LEVEL_UPPER_BOUNDS 一处。
//
// 零依赖纯函数（不 import Vue / uni / '@/' 别名），node --test 可直接导入；
// 单测在 frontend/tests/project-home/model-pricing.test.mjs。

import { formatMicros } from './turnCost.js'

export const PRICE_LEVEL_COUNT = 4

const CURRENCY_SYMBOLS = { CNY: '¥', USD: '$' }

/**
 * 单价数字的格式：小于 1 保留 2 位有效数字，小于 100 保留 1 位小数，否则取整。
 * 例：0.0301 → '0.030'，0.753 → '0.75'，1.506 → '1.5'，26.28 → '26.3'，131.4 → '131'。
 *
 * 为什么不去掉末尾的 0：下拉里是一列数字，'5.0' 与 '26.3' 同样一位小数，
 * 配合 tabular-nums 才对得齐；'5' 会让这一列参差。
 * 边界：四舍五入后进位到下一段时按下一段的规则写（0.996 → '1.0'，99.96 → '100'）。
 */
export function formatPriceNumber(value) {
  const n = Number(value)
  if (value === null || value === undefined || value === '' || !Number.isFinite(n) || n < 0) return '-'
  if (n === 0) return '0'
  if (n < 1) {
    const s = n.toPrecision(2)
    if (Number(s) < 1) return plain(s)
  }
  if (n < 100) {
    const s = n.toFixed(1)
    if (Number(s) < 100) return s
  }
  return String(Math.round(n))
}

/**
 * 向上取到显示精度：显示的价不能低于实扣（0.252 → 0.26，2.292 → 2.3，dev-board#2835）。
 * 1e-9 抵掉浮点误差，2.4 不会进成 2.5。
 */
function ceilToShown(n) {
  if (!(n > 0)) return n
  const digits = n < 1 ? Math.min(20, 1 - Math.floor(Math.log10(n))) : n < 100 ? 1 : 0
  const p = 10 ** digits
  return Math.ceil(n * p - 1e-9) / p
}

// toPrecision 对很小的数会给出科学计数法（1e-7 → '1.0e-7'），展开成普通小数
function plain(s) {
  if (!/e/i.test(s)) return s
  const n = Number(s)
  const digits = Math.min(20, Math.max(0, 1 - Math.floor(Math.log10(n))))
  return n.toFixed(digits)
}

export function currencySymbol(currency) {
  return CURRENCY_SYMBOLS[currency] || '$'
}

/**
 * 规范化后端的 priceDisplay。旧后端没有这个字段、或字段不合法时退回「美元标价」——
 * 那正是旧后端 inputPricePerM/outputPricePerM 的真实含义，不是猜。
 */
export function normalizePriceDisplay(raw) {
  const r = raw && typeof raw === 'object' ? raw : {}
  const charged = r.basis === 'charged' && (r.currency === 'CNY' || r.currency === 'USD')
    && Number.isFinite(Number(r.factor)) && Number(r.factor) > 0
  return {
    basis: charged ? 'charged' : 'list',
    currency: charged ? r.currency : 'USD',
    // dev-board#2027：国内站目录本身是人民币标价（不经汇率）；缺字段一律按美元标价
    listCurrency: charged && r.listCurrency === 'CNY' ? 'CNY' : 'USD',
    factor: charged ? Number(r.factor) : 1,
    // 脚注要把 factor 拆开说清楚（汇率 × 平台系数），不能把乘积叫「汇率」——
    // 用户会以为官方汇率是 8.1。缺任何一项时脚注退回只报 factor。
    exchangeRate: charged && Number(r.exchangeRate) > 0 ? Number(r.exchangeRate) : null,
    marginMultiplier: charged && Number(r.marginMultiplier) > 0 ? Number(r.marginMultiplier) : null,
    // 套餐按月付、没有单价。后端仍报 byok，另带 plan: true（旧界面不认识 plan 这个渠道）
    channel: r.channel === 'byok' && r.plan === true ? 'plan' : ['platform', 'byok', 'local'].includes(r.channel) ? r.channel : 'unknown',
    rateSource: charged && ['live', 'manual', 'default'].includes(r.rateSource) ? r.rateSource : '',
    rateUpdatedAt: charged && typeof r.rateUpdatedAt === 'string' ? r.rateUpdatedAt : '',
  }
}

/**
 * 某个模型要显示的两个数（已带币种符号）。口径不是 charged 时一律用美元标价字段：
 * 旧后端没有 display*，而标价口径下两者本来相等。
 */
export function modelPriceTexts(model, display) {
  const d = display && display.basis ? display : normalizePriceDisplay(display)
  const sym = currencySymbol(d.currency)
  const pick = (shown, list) => {
    const v = d.basis === 'charged' ? shown : (isNum(shown) ? shown : list)
    if (!isNum(v)) return '-'
    return sym + formatPriceNumber(d.basis === 'charged' && d.currency === 'USD' ? ceilToShown(v) : v)
  }
  return {
    input: pick(model?.displayInputPerM, model?.inputPricePerM),
    output: pick(model?.displayOutputPerM, model?.outputPricePerM),
  }
}

/** 参考价（dev-board#2835）：后端只有公开标价、没有核实过实际主机的价，界面要标出来。缺字段 = 不标。 */
export function isReferencePrice(model) {
  return model?.priceBasis === 'reference'
}

/** 有没有价格可显示：完全没有数字时整栏不显示，不写成 0 或「-」。 */
export function hasModelPrice(model, display) {
  const p = modelPriceTexts(model, display)
  return p.input !== '-' && p.output !== '-'
}

/**
 * 实付价脚注用哪条文案、带哪些参数（basis='charged' 时）。
 * 人民币标价（国内站）只有平台系数，不能写成「美元标价 × 汇率 1.00」（dev-board#2027）。
 * priced：清单带 priceBasis（standard / reference）。美元实付价 + priced 只有国际站官方通道一种情形，那里的价
 * 不再是「标价 × 系数」，改说含多少加价、标了「参考价」的可能更高（dev-board#2835）；律所账户的网关清单没有这个字段，照旧。
 */
export function chargedFormula(d, priced = false) {
  if (d.listCurrency === 'CNY' && d.marginMultiplier) {
    return { key: 'chat.modelPriceChargedSplitCnyList', params: { margin: formatFactor(d.marginMultiplier) } }
  }
  if (priced && d.currency === 'USD' && d.marginMultiplier > 1) {
    return { key: 'chat.modelPriceFeeIncluded', params: { margin: feePercent(d.marginMultiplier) } }
  }
  if (d.exchangeRate && d.marginMultiplier) {
    return {
      key: d.currency === 'CNY' ? 'chat.modelPriceChargedSplitCny' : 'chat.modelPriceChargedSplitUsd',
      params: { rate: formatFactor(d.exchangeRate), margin: formatFactor(d.marginMultiplier) },
    }
  }
  return { key: d.currency === 'CNY' ? 'chat.modelPriceChargedCny' : 'chat.modelPriceChargedUsd', params: { rate: formatFactor(d.factor) } }
}

/** 平台系数 → 加价百分比：1.2 → '20'，1.155 → '15.5'。 */
function feePercent(margin) {
  return String(Math.round((margin - 1) * 1000) / 10)
}

/**
 * 设置页「最近用量」一行的金额（dev-board#2632）：{ amount, exactAmount }，没有金额返回 null。
 * 平台通道（micros + currency）：官网已结算的原样写，估算的带 ≈。自带 Key 是本机美元估算，一律带 ≈。
 */
export function usageCost(row) {
  if (row && row.costSource === 'platform') {
    if (!Number.isInteger(row.micros) || row.micros < 0 || !CURRENCY_SYMBOLS[row.currency]) return null
    // 一部分由订阅额度或点数付时，金额列只写钱包付的那部分，其余由 usageOtherAmount 说明
    const shown = formatMicros(row.paidBy ? row.micros : row.micros - (row.nonWalletMicros || 0), row.currency)
    if (row.state === 'charged') return shown
    return {
      amount: shown.amount.startsWith('<') ? shown.amount : '≈' + shown.amount, // 「≈<$0.01」读不通，旁边已写「平台估算」
      exactAmount: shown.exactAmount && '≈' + shown.exactAmount,
    }
  }
  const cost = row && row.cost
  if (cost === null || cost === undefined || cost === '') return null
  const n = Number(cost)
  return { amount: '≈$' + (Number.isFinite(n) ? n : 0).toFixed(2), exactAmount: '' }
}

/** 钱包之外付的那部分；没有、或整笔都不是钱包付的（来源标签已说明）返回空串。 */
export function usageOtherAmount(row) {
  return row && !row.paidBy && row.nonWalletMicros > 0 ? formatMicros(row.nonWalletMicros, row.currency).amount : ''
}

/** 从右往左的语言里「<$0.01」会显示成「$0.01>」，用方向隔离符包住。 */
export function isolateAmount(amount) {
  return `\u2066${amount}\u2069`
}

/** 后端下发的档位；缺字段或越界返回 0（不分档渲染，而不是自己算一份）。 */
export function priceLevelOf(model) {
  const v = model?.priceLevel
  return Number.isInteger(v) && v >= 1 && v <= PRICE_LEVEL_COUNT ? v : 0
}

/** 汇率更新时间 → 'YYYY-MM-DD'（本地时区）；解析不了返回空串，脚注里就不写这半句。 */
export function formatRateDate(iso) {
  if (!iso || typeof iso !== 'string') return ''
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return ''
  const pad = (x) => String(x).padStart(2, '0')
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`
}

/**
 * 折算系数的显示：两位小数（8.52、1.20）。它是「1 美元标价折多少站点币种」，
 * 用户拿它去对官网账单，位数少了对不上。
 */
export function formatFactor(factor) {
  const n = Number(factor)
  return Number.isFinite(n) && n > 0 ? n.toFixed(2) : ''
}

function isNum(v) {
  return typeof v === 'number' && Number.isFinite(v)
}
