// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// `#brand` for plain Node (tests). In a build, brand/tools/vite-plugin-brand.mjs provides it instead.
import { loadBrand, resolveBrand } from '../brand/tools/lib/brand.mjs'

export const { sites, tokens } = resolveBrand(loadBrand())
