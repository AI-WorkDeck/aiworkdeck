// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
/** 本次构建的品牌（brand/README.md）。名称、地址、公司与源码链接都从这里取，不写在代码里。 */
import { features, id, ids, sites, source, tokens } from '#brand'
import { resolveDeep } from '../../../brand/tools/lib/tokens.mjs'

const NAMES = tokens[sites.default]

/** 品牌启用的站点，默认站点在前。 */
export const BRAND_SITES = Object.keys(tokens).map((site) => sites[site])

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

/** 把一本字典里的 [[brand]]、[[company]] 等令牌换成品牌的值；品牌自带许可说明时用它替换那一行。 */
export function brandDictionary(code, dictionary) {
  const out = resolveDeep(dictionary, NAMES[offeredLocale([code])])
  const notice = source?.noticeText
  return notice && out.legalLicenseTrademark
    ? { ...out, legalLicenseTrademark: code.startsWith('zh') ? notice.zh : notice.en } : out
}

/** 源码地址；品牌没有这一项时为空，告示里的链接与相关文字一并不显示。 */
export const SOURCE_URL = source?.url || ''

/** WPS 临时文件名的开头。 */
export const TEMP_FILE_PREFIX = `${ids.office?.wpsAddinName || id}-`
