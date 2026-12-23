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
  const { loadBrand, resolveBrand } = require('../../brand/tools/lib/brand.cjs')
  return resolveBrand(loadBrand({ env }))
}

module.exports = { brand: readBrand(), readBrand, installed: isInstalled(__dirname) }
