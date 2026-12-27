// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 广场付费项的展示口径（商业化改造 PR-D）。
// 左栏列表 MarketSidebarPanel 与中栏详情 MarketDetailPane 两处共用，避免状态判定与文案各写一套。
//
// 契约：官网 registry 列表带 priceCents（分，0 = 免费）与 pricingModel。
// 官网旧格式没有这两个字段——后端已归一为 0 / 'once'，这里再兜一次底：
// **字段缺失一律按免费**，绝不能因为跑在旧后端/旧 registry 上就把免费项锁住。

import { activeSite, siteBaseUrl } from '@/utils/siteLinks.js'
import { currencySymbol } from '@/utils/prices.js'
import { getLocaleMeta } from '@/utils/appLanguage.js'
import { t } from '@/i18n'

// 售价上限（最小币种单位）= 100,000 元 / 美元，与后端 MarketPurchaseGate.MAX_PRICE_CENTS 同口径。
// 超上限必是注册表畸形值（如 long 被截成 int），按未知处理——展示一个假价格比展示「免费」更糟。
const MAX_PRICE_CENTS = 100000 * 100

/** 售价（分）。缺失、非数字、负数、超上限一律 0 = 免费。 */
export function priceCentsOf(item) {
  const n = Number(item && item.priceCents)
  return Number.isFinite(n) && n > 0 && n <= MAX_PRICE_CENTS ? Math.round(n) : 0
}

export function isPaid(item) {
  return priceCentsOf(item) > 0
}

/** 两位小数的金额，币种跟着站点（注册表的 priceCents 是本站币种的最小单位）。站点还没查到时没有币种，也就不写金额：''。 */
export function formatPrice(cents) {
  const symbol = currencySymbol(activeSite())
  return symbol && symbol + (Number(cents) / 100).toFixed(2)
}

/** 价格标签：免费项「免费」，已购项「已购买」，其余是金额（站点未知时为 ''）。 */
export function priceLabel(item) {
  const cents = priceCentsOf(item)
  if (!cents) return t('market.free')
  if (item && item.purchased) return t('market.purchased')
  return formatPrice(cents)
}

/**
 * 条目的付费状态，决定按钮形态：
 * - 'free'         免费项 —— 安装流程一字不变，不多一步
 * - 'purchased'    付费项已购 —— 与免费项同样直接安装
 * - 'buy'          付费项未购、账户已连接 —— 去官网商品页购买
 * - 'need-account' 付费项未购、账户未连接 —— 先去设置连接账户
 */
export function paidState(item, accountConnected) {
  if (!isPaid(item)) return 'free'
  if (item && item.purchased) return 'purchased'
  return accountConnected ? 'buy' : 'need-account'
}

/** 该状态下能否直接走安装（免费 / 已购）。 */
export function canInstall(state) {
  return state === 'free' || state === 'purchased'
}

/**
 * 官网商品页。
 *
 * Skill 有 /{语言}/skills/{id} 独立详情页（页内带购买按钮）；插件去列表页（购买按钮在卡片上）。
 * 国内站固定 /zh/；国际站用用户的语言，官网没有的语言用英文。
 * 国际站的插件页写 /marketplace/plugins：官网的 /plugins 只给 zh、en 转过去，其他语言是 404。
 *
 * 站点前缀在调用时才取（三处调用点都在点击回调里），不做成模块常量——
 * siteLinks 首帧可能还是兜底值，固化下来就再也纠正不回来了。
 */
export function purchaseUrl(kind, id) {
  const base = siteBaseUrl()
  const skill = `skills/${encodeURIComponent(id)}`
  if (activeSite() !== 'intl') return `${base}/zh/${kind === 'plugin' ? 'plugins' : skill}`
  return `${base}/${getLocaleMeta().slug || 'en'}/${kind === 'plugin' ? 'marketplace/plugins' : skill}`
}
