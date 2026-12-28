// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// What the brand sells on a site (pricing.json) and the words for it. What pricing.json leaves out is not shown.
// Every price on screen is the website's answer (utils/prices.js), never read from here.
import { IS_DEFAULT_BRAND, offers, planName } from '../config/brand.js'

/** The top-up amounts of a site in cents; empty: the wallet cannot be topped up. */
export const topUpAmounts = (site) => offers(site).topUp?.amounts || []
export const canTopUp = (site) => topUpAmounts(site).length > 0

/** Whether anything at all can be bought on a site. */
export const sellsAnything = (site) => IS_DEFAULT_BRAND || Object.keys(offers(site)).length > 0

export const sellsPlan = (site) => !!offers(site).pro

/** The words for the plan of a site in the language on screen, or null when the site has none. */
export function planOf(site, t, locale) {
  if (!sellsPlan(site)) return null
  const name = IS_DEFAULT_BRAND ? t('admin.proSubscribeTitle') : planName(site, locale)
  return {
    name,
    title: IS_DEFAULT_BRAND ? t('admin.subscriptionTitle') : name,
    cta: IS_DEFAULT_BRAND ? t('prices.proCta') : name,
    offer: IS_DEFAULT_BRAND ? t('prices.proTitle') : name,
    inactiveNote: t('admin.subscriptionInactiveNote', { plan: name }),
    success: t('admin.proSubscribeSuccess', { plan: name }),
  }
}
