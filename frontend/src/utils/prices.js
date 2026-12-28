// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 界面上的价格，算法和写法与官网价格页（lib/service-prices.ts）一致（dev-board#2827）。
// 每个数字都来自官网当次的回答（getPlatformPrices / getAccountBalance）；没有回答就没有价格，不留旧数、不写死。
// 没有 '@/' 导入，node 测试直接引用。

const EXAMPLE_CENTS = 1000 // 价格页按 ¥10 / $10 举例，其他金额由它按比例算

/** 站点还不知道就没有币种，不猜 */
export const currencySymbol = (site) => ({ cn: '¥', intl: '$' })[site] || ''

/** ¥9.9、¥149、$1.99、$27 */
export function amount(cents, site) {
  const text = cents % 100 === 0 ? String(cents / 100) : (cents / 100).toFixed(2)
  return site === 'cn' ? '¥' + (text.includes('.') ? text.replace(/0+$/, '') : text) : '$' + text
}

const unitPrice = (cents, site) => {
  const whole = Math.max(1, Math.round(cents))
  return site === 'cn' ? amount(whole, site) : '$' + (whole / 100).toFixed(2)
}

/** 与官网 findPricing 一致：先找精确 op，再找通配 */
function centsOf(prices, service, op = '*') {
  const rows = ((prices && prices.services) || []).filter((r) => r.service === service && r.cents > 0)
  const row = rows.find((r) => r.op === op) || rows.find((r) => r.op === '*')
  return row ? row.cents : 0
}

/** 「每项多少钱」：[{ label, unit, price, from }]，label / unit 是 prices 命名空间的词条，from = 「起」 */
export function priceRows(prices, site) {
  const company = centsOf(prices, 'qichacha')
  return [
    { label: 'law', unit: 'perCall', cents: centsOf(prices, 'pkulaw') },
    { label: 'ocr', unit: 'perPage', cents: centsOf(prices, 'ocr', 'recognize') },
    { label: 'asr', unit: 'perHour', cents: centsOf(prices, 'asr', 'transcribe') * 60 },
    { label: 'company', unit: 'perCall', cents: company, from: centsOf(prices, 'qichacha', 'eci_info') > company },
  ].filter((r) => r.cents > 0).map(({ label, unit, cents, from }) => ({ label, unit, price: unitPrice(cents, site), from: !!from }))
}

/** 这笔钱大约够做什么：[{ text, amount, count }]；算出来不足 1 的不列。审合同那条只有中国站有 */
export function topUpCounts(prices, site, cents) {
  const review = site === 'cn' ? ((prices && prices.offers) || {}).contractReviewCents : 0
  const law = centsOf(prices, 'pkulaw')
  const laws = law > 0 ? Math.floor(EXAMPLE_CENTS / law) : 0
  return [
    { text: 'contracts', example: review > 0 ? Math.floor(EXAMPLE_CENTS / review) : 0 },
    { text: 'laws', example: laws >= 100 ? laws - (laws % 10) : laws },
  ].map(({ text, example }) => ({ text, amount: amount(cents, site), count: Math.floor(example * cents / EXAMPLE_CENTS) }))
    .filter((line) => line.count > 0)
}

/** 个人 Pro 的价格。首次价还能用时两个价格一起给；用完了只给之后的价格；官网没给就是 null */
export function proPrices(balance, site) {
  const offer = balance && balance.subscription && balance.subscription.introOffer
  if (!offer || !(offer.standardPriceCents > 0)) return null
  const intro = offer.eligible === true && offer.priceCents > 0 && offer.totalMonths > 0
  return {
    intro: intro ? amount(offer.priceCents, site) : '',
    standard: amount(offer.standardPriceCents, site),
    months: intro ? offer.totalMonths : 0,
  }
}

/** 每周上限不小于一期的总量，就等于没有每周上限（国际站从 2026-12-29 的决定起，dev-board#2991）：不显示每周那一行 */
export const hasWeeklyLimit = (monthlyCents, weeklyCents) => weeklyCents > 0 && !(monthlyCents > 0 && weeklyCents >= monthlyCents)

/** 个人 Pro 含什么：AI 用量两个数都有才算有，没有每周上限时 weekly 为空；storage 用 Unicode 隔离符包住，阿拉伯语里数字和单位不会倒过来 */
export function proIncludes(prices, site) {
  const { monthlyLimitCents: month, weeklyLimitCents: week, cloudStorageBytes: bytes } = (prices && prices.offers) || {}
  return {
    aiUse: month > 0 && week > 0 ? { monthly: amount(month, site), weekly: hasWeeklyLimit(month, week) ? amount(week, site) : '' } : null,
    storage: bytes > 0 ? `\u2066${Number((bytes / 1024 ** 3).toFixed(1))} GB\u2069` : '',
  }
}
