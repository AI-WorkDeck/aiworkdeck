// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// `#brand` for plain Node (tests and build scripts). In a build, brand/tools/vite-plugin-brand.mjs provides it instead.
import fs from 'node:fs'
import { assetPath, loadBrand, resolveBrand } from '../brand/tools/lib/brand.mjs'
import { resizePng } from '../brand/tools/icons.mjs'

export const loaded = loadBrand()
// The same names as the plugin's module: one export per field.
export const { id, ids, isDefault, features, pricing, sites, source, tokens, upstreamNotice } = resolveBrand(loaded)

/** For names that go into XML, HTML or a script: tokens and names may hold quotes, & and <. */
export const escapeXml = (text) => String(text).replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[c])
export const escapeJs = (text) => String(text).replace(/[\\'"`$<\n\r]/g, (c) => `\\x${c.charCodeAt(0).toString(16).padStart(2, '0')}`)
/** The token values of one language, escaped for the file they go into. */
export const escaped = (values, escape) => Object.fromEntries(Object.entries(values).map(([k, v]) => [k, typeof v === 'string' ? escape(v) : v]))

export const ICON_SIZES = [16, 32, 64, 80]

/** The ribbon icon in one size, as PNG. The default brand keeps its four drawn files; another brand's picture is scaled. */
export function officeIcon(size) {
  if (loaded.isDefault) return fs.readFileSync(new URL(`./assets/icon-${size}.png`, import.meta.url))
  const master = assetPath(loaded, 'appIcon.office')
  if (!master) throw new Error(`brand "${loaded.id}" has no assets.appIcon.office; the Office add-in needs it`)
  return resizePng(master, size)
}
