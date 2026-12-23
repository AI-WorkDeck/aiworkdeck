// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
const fs = require('fs')
const path = require('path')

const isInstalled = (dir) => dir.split(path.sep).includes('app.asar')

/**
 * The brand of this app (brand/README.md): resolveBrand() of the brand folder.
 * An installed app reads the copy electron-builder.config.cjs put into its resources, so AWD_BRAND_DIR cannot
 * change it afterwards. A source tree reads the folder itself (AWD_BRAND_DIR, else the default brand).
 */
function readBrand({ dir = __dirname, resourcesPath = process.resourcesPath, env = process.env } = {}) {
  if (isInstalled(dir)) {
    return JSON.parse(fs.readFileSync(path.join(resourcesPath, 'brand.json'), 'utf8'))
  }
  const { loadBrand } = require('../../brand/tools/lib/brand.cjs')
  return appBrand(loadBrand({ env }))
}

/** What the app needs of a loaded brand folder; also what electron-builder.config.cjs packages. */
function appBrand(loaded) {
  const { resolveBrand } = require('../../brand/tools/lib/brand.cjs')
  const { light, dark = light } = loaded.palette.roles
  // Prices belong to the web UI and the backend, which an update inside the app replaces; it cannot replace this file
  const { pricing, ...brand } = resolveBrand(loaded)
  return { ...brand, palette: { light, dark } }
}

const installed = isInstalled(__dirname)
const { resolveTokens } = require(installed ? './brand-kit/tokens.cjs' : '../../brand/tools/lib/tokens.cjs')
const brand = readBrand()

/** A text with the brand's tokens ([[brand]], [[company]], ...) filled in for a language the brand offers. */
function brandText(text, locale) {
  return resolveTokens(text, brand.tokens[brand.sites.default][offeredLocale(locale)])
}

/** The language itself when the brand offers it, else English or Chinese, one of which every brand has. */
function offeredLocale(locale) {
  const { locales } = brand.features
  return [locale, 'en-US', 'zh-CN'].find((code) => locales.includes(code))
}

/** The app icon for windows of a source run; an installed app has its icon in the executable. */
function appIconPath() {
  if (installed) return undefined
  const { loadBrand, assetPath } = require('../../brand/tools/lib/brand.cjs')
  return assetPath(loadBrand(), 'appIcon.desktop')
}

/** Palette roles as CSS variables for the pages the main process draws itself: "--awd-text: <colour>; ..." */
function paletteCss(mode, roles) {
  return roles.map((role) => `--awd-${role}: ${brand.palette[mode][role]};`).join(' ')
}

/** [r, g, b, alpha] of a palette colour: "#RRGGBB", "rgb(...)" or "rgba(...)". */
function channels(colour) {
  if (colour.startsWith('#')) return [...[1, 3, 5].map((i) => parseInt(colour.slice(i, i + 2), 16)), 1]
  const [r, g, b, alpha = 1] = colour.match(/[\d.]+/g).map(Number)
  return [r, g, b, alpha]
}

/** A palette role with transparency, on top of the transparency it may have already. */
function rgba(mode, role, alpha) {
  const [r, g, b, own] = channels(brand.palette[mode][role])
  return `rgba(${r}, ${g}, ${b}, ${own * alpha})`
}

module.exports = { brand, readBrand, appBrand, paletteCss, channels, rgba, installed, brandText, offeredLocale, appIconPath }
