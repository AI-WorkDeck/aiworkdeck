// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// The brand this app was built for (brand/README.md).
import { features, id, mark, sites, tokens } from '#brand'

/** false: the brand has light colours only, so there is no dark choice and a dark system changes nothing. */
export const DARK_MODE = features.darkMode !== false

/** What a plugin panel gets with its context: the names, the mark and the value of every [[token]] in one language,
 * with the addresses of the site in use. */
export function panelBrand(locale, site) {
  const table = tokens[site] || tokens[sites.default]
  const texts = table[locale] || table['en-US'] || Object.values(table)[0]
  return { id, name: texts.brand, shortName: texts['brand.short'], mark, texts }
}
