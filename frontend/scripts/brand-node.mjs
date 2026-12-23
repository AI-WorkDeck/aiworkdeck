// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// What `#brand` is in plain Node (tests, scripts), see "imports" in package.json. A Vite build gets it from
// brand/tools/vite-plugin-brand.mjs instead.
import { loadBrand, resolveBrand } from '../../brand/tools/lib/brand.mjs'
import { markDataUrl } from '../../brand/tools/vite-plugin-brand.mjs'

const loaded = loadBrand()
export const { copy, features, id, ids, isDefault, name, pricing, sites, source, theme, tokens, update, upstreamNotice } = resolveBrand(loaded)
export const mark = markDataUrl(loaded)
export const lockups = { main: { light: './static/logo_full_v2.png' } }
export const colours = loaded.palette.roles
