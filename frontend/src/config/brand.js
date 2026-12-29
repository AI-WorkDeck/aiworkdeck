// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// The brand this app was built for (brand/README.md). Texts do not need this file: the locale files name the product
// with [[brand]], and `common.productName` is the bare name.
import { colours, copy, features, id, ids, isDefault, lockups, mark, name, pricing, sites, source, theme, tokens, update, upstreamNotice } from '#brand'

export const BRAND_ID = id
export const IS_DEFAULT_BRAND = isDefault

/** false: the brand has light colours only, so there is no dark choice and a dark system changes nothing. */
export const DARK_MODE = features.darkMode !== false
export const LIGHT_COLOURS = colours.light
/** false: the brand has no frosted glass, so there is no setting for it. */
export const GLASS = !!theme.glass

const number = (hex) => parseInt(hex.slice(1), 16)
const dark = colours.dark || colours.light
/** What the document engine paints itself around the page. The paper stays white in light mode for every brand. */
export const EDITOR_COLOURS = {
  lightCanvas: number(colours.light.canvas), darkCanvas: number(dark.canvas), darkPaper: number(dark.surface),
  darkFrame: number(dark.bg), darkBorder: number(dark.border),
}

const TONES = { document: 'doc', mail: 'bamboo', chat: 'bamboo', data: 'gold', recorder: 'coral', phone: 'coral', camera: 'bamboo', pdf: 'doc', law: 'research', folder: 'bamboo' }
/** Sources of work on the sign-in panel, from copy.json; intlKey when one has another text on the international site. */
export const SIGN_IN_SOURCES = copy.sources.map((s) => ({ key: s.key, tone: TONES[s.key] || 'bamboo', ...(s.intl ? { intlKey: `${s.key}Intl` } : {}) }))
/** The logo with the name: { main: { light, dark? }, 'en-US': ... }, addresses of the pictures. */
export const LOCKUPS = lockups

/** What a site sells and for how much (pricing.json), see utils/offers.js. */
export const offers = (site) => pricing?.[site] || {}
export const planName = (site, locale) => {
  const { name } = offers(site).pro || {}
  return name ? (locale === 'zh-TW' && name['zh-Hant']) || (locale.startsWith('zh') ? name.zh : name.en) : ''
}
/** The line about the original project, which every other brand shows with its own copyright; '' in our own product. */
export const UPSTREAM_NOTICE = isDefault ? '' : upstreamNotice
/** Member levels and growth points of the wallet. */
export const MEMBERSHIP_TIERS = !!features.membershipTiers

/** Optional line under the name, in one language only; '' when there is none. */
export const secondLine = (locale) => name.locales[locale]?.secondLine || ''
/** Background of the sign-in panel, undefined when the brand has none. */
export const SIGN_IN_GRADIENT = theme.gradients?.signIn

/** Author of tracked changes and comments the AI writes into documents. */
export const AI_AUTHOR = ids.documentAiAuthor

/** Public source repository, '' when the brand names none: hide the link and its text then. */
export const SOURCE_URL = source?.url || ''

const home = sites[sites.default]
export const DEFAULT_SITE = { id: sites.default, origin: home.web.origin, accountPage: home.hosts.accountPage || home.web.origin }
/** The website for the Help menu: the short address when the site has one. */
export const WEBSITE = home.web.aliases?.[0] || home.web.origin
export const DOWNLOAD_PAGE = update.majorDownloadPage || home.web.origin
/** Host of the Office add-in download of a site; an unknown site gets the default one. */
export const cloudBackend = (siteId) => (sites[siteId]?.enabled ? sites[siteId] : home).hosts.cloudBackend
export const ADDIN_FILE = `${ids.desktop.artifactBaseName}-Office-Addin`
/** Whether this brand ships a Microsoft Office add-in (ids.office is optional in brand-schema.json, dev-board#71). */
export const HAS_OFFICE_ADDIN = Boolean(ids && ids.office && ids.office.addinId)

/** Codes a user can type in for credit or a feature. */
export const CODES = features.trialCodes !== false

/** Whether a site asks for the separate consent to processing abroad, until the backend has answered. */
export const asksCrossBorderConsent = (siteId) => (sites[siteId] || home).legal.crossBorderConsent !== false

/** Whether the default site, which the backend downloads from, has a place for optional components. */
export const HAS_PACKS = !!home.hosts.packs?.length

/** Whether the default site has a case library, which the client assistants are published to. */
export const HAS_CASE_LIBRARY = !!home.hosts.caseLibrary

/** What a plugin panel gets with its context: the names, the mark and the value of every [[token]] in one language,
 * with the addresses of the site in use. */
export function panelBrand(locale, site) {
  const table = tokens[site] || tokens[sites.default]
  const texts = table[locale] || table['en-US'] || Object.values(table)[0]
  // Another brand may sell no top-up: then the insight panel does not send people to one.
  const own = isDefault ? {} : { offers: { topUp: !!offers(site).topUp } }
  return { id, name: texts.brand, shortName: texts['brand.short'], mark, texts, ...own }
}
