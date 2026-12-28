// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
/** 本次构建的品牌（brand/README.md）。名称、地址、公司与源码链接都从这里取，不写在代码里。 */
import { features, id, ids, isDefault, pricing, sites, source, tokens, upstreamNotice } from '#brand'
import { resolveDeep } from '../../../brand/tools/lib/tokens.mjs'

const NAMES = tokens[sites.default]

/** 品牌启用的站点，默认站点在前。 */
export const BRAND_SITES = Object.keys(tokens).map((site) => sites[site])

/** 品牌在某个站点是否卖这一项（'topUp' 充值 / 'pro' 套餐）。与后端 BrandConfig.sells 同一条规则。 */
export function sells(siteId, block) {
  const item = pricing?.[siteId]?.[block]
  return block === 'pro' ? item?.monthly > 0 : Object.keys(item || {}).length > 0
}

/** 品牌提供的界面语言。 */
export const BRAND_LOCALES = features.locales

/** 按给定的语言顺序取第一种品牌提供的语言；都没有就用品牌的第一种。 */
export function offeredLocale(codes) {
  return codes.find((code) => BRAND_LOCALES.includes(code)) || BRAND_LOCALES[0]
}

/** 某种语言下的产品名。 */
export function brandNameIn(code) {
  return NAMES[offeredLocale([code])].brand
}

/**
 * 把一本字典里的 [[brand]]、[[company]] 等令牌换成品牌的值。别的品牌的许可告示（brand/README.md）：版权行只写公司，
 * 不主张商标，原项目那一行逐字显示；品牌自带的许可说明排在它前面。
 */
export function brandDictionary(code, dictionary) {
  const names = NAMES[offeredLocale([code])]
  const out = resolveDeep(dictionary, names)
  if (isDefault) return out
  // Our consent notice names the AI provider of our site; the operator of another brand has its own.
  if (out.consentNoticeBodyNeutral) out.consentNoticeBody = out.consentNoticeBodyNeutral
  if (!out.legalLicenseTrademark) return out
  const own = source?.noticeText?.[code.startsWith('zh') ? 'zh' : 'en']
  return {
    ...out,
    legalCopyright: `© ${out.legalCopyright.match(/\d{4}/)[0]} ${names.company}`,
    legalLicenseTrademark: own ? `${own} ${upstreamNotice}` : upstreamNotice,
    legalSummary: out.legalSummary.split(' · ').slice(0, -1).join(' · '),
  }
}

/** 告示里有没有「商标说明」：只有默认品牌有。 */
export const HAS_TRADEMARK_NOTICE = isDefault

/** 源码地址；品牌没有这一项时为空，告示里的链接与相关文字一并不显示。 */
export const SOURCE_URL = source?.url || ''

/** WPS 临时文件名的开头。 */
export const TEMP_FILE_PREFIX = `${ids.office?.wpsAddinName || id}-`
