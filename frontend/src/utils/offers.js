// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// What the brand sells on a site (pricing.json) and the words for it. What pricing.json leaves out is not shown.
import { IS_DEFAULT_BRAND, offers, planName } from '../config/brand.js'


/** 5000 -> 50, 1050 -> 10.50: never rounded. */
export const exactAmount = (cents) => (cents % 100 ? (cents / 100).toFixed(2) : String(cents / 100))
/** With the currency of the site. Our own texts say ¥9.9. */
const money = (site, cents) => (site === 'cn' ? '¥' : '$') + (IS_DEFAULT_BRAND ? cents / 100 : exactAmount(cents))

/** The top-up amounts of a site in cents; empty: the wallet cannot be topped up. */
export const topUpAmounts = (site) => offers(site).topUp?.amounts || []
export const canTopUp = (site) => topUpAmounts(site).length > 0

/**
 * Whether a free limit ("feature:clipboard.unlimited") can be lifted for Credits. Where a brand has no price for it the
 * limit does not exist; the backend decides that, and here nothing is said about it. Our own limits never go away.
 */
export const canUnlock = (site, sku) => IS_DEFAULT_BRAND || offers(site).unlocks?.[sku.replace('feature:', '')] > 0

/** Whether anything at all can be bought on a site. */
export const sellsAnything = (site) => IS_DEFAULT_BRAND || Object.keys(offers(site)).length > 0

/** The prices of the plan of a site as pricing.json has them, or null. */
export const planPrices = (site) => offers(site).pro || null

/** The plan of a site in the language on screen, or null when the site has none. */
export function planOf(site, t, locale) {
  const plan = planPrices(site)
  if (!plan) return null
  const name = IS_DEFAULT_BRAND ? t('admin.proSubscribeTitle') : planName(site, locale)
  const price = money(site, plan.monthly)
  const now = money(site, plan.intro ?? plan.monthly)
  const words = { plan: name, price, intro: now, credits: plan.credits.monthly / 100, weekly: plan.credits.weekly / 100 }
  // Without a limit on the clipboard or the file stage the plan has nothing to unlock.
  const unlocks = ['clipboard.unlimited', 'stage.unlimited'].some((sku) => canUnlock(site, sku))
  const standard = t('admin.proSubscribeStandardNote', words)
  const offer = plan.intro ? t('admin.rechargeProUpsellText', words) : `${name} · ${standard}`
  return {
    name,
    title: IS_DEFAULT_BRAND ? t('admin.subscriptionTitle') : name,
    button: IS_DEFAULT_BRAND ? t('onboarding.hint.subscribeProBtn', words) : `${name} ${now}`,
    // Our line also promises free Credits on sign-up, which is a setting of the server and not of the brand.
    banner: !plan.intro ? '' : IS_DEFAULT_BRAND ? t('onboarding.unlock.proIntroBanner', words) : offer,
    offer,
    introNote: t('admin.proSubscribeIntroNote', words),
    standardNote: standard,
    inactiveNote: t('admin.subscriptionInactiveNote', words),
    inactiveOffer: t(plan.intro && unlocks ? 'admin.subscriptionInactiveNoteCn' : 'admin.subscriptionInactiveNote', words),
    subscribe: t('admin.subscriptionSubscribeBtnCn', words),
    success: t('admin.proSubscribeSuccess', words),
    credits: t('admin.proSubscribeBenefit1', words),
    unlocks: unlocks ? t('admin.proSubscribeBenefit3') : '',
    subtitle: unlocks ? t('admin.proSubscribeSubtitle') : '',
  }
}
