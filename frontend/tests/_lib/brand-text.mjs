// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Locale files name the brand with tokens ([[brand]], ...) that the build replaces. Tests that check what a user
// reads resolve them with the default brand, as the build does.
import { DEFAULT_BRAND_DIR, loadBrand, resolveDeep, tokenValues } from '../../../brand/tools/lib/brand.mjs'

const brand = loadBrand({ dir: DEFAULT_BRAND_DIR, env: {} })
export const brandText = (value, locale = 'zh-CN') => resolveDeep(value, tokenValues(brand, locale))
