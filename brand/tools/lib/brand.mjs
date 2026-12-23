// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// ES module face of brand.cjs. Browser code imports tokens.mjs instead: this file needs Node.
import kit from './brand.cjs'

export const {
  KIT_DIR, DEFAULT_BRAND_ID, DEFAULT_BRAND_DIR, SCHEMA_VERSION, SITE_IDS, UPSTREAM_NOTICE, LOCALES,
  brandDir, loadBrand, resolveBrand, tokenValues, enabledSites, assetPath, lockupPath, missingUnlocks, publicKeys, canonicalLocale,
  TOKEN_RE, resolveTokens, resolveDeep, listTokens,
  isTodo, leaves, getPath, hashTree,
} = kit
