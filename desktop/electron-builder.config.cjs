// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// The brand's part of the electron-builder configuration. package.json "build" extends this file, so every
// `electron-builder` call gets it; everything that is the same for all brands stays in package.json.
// Loading it also writes two git-ignored files the build reads:
//   bundled/brand/brand.json       packaged as resources/brand.json, read by main/brand.js
//   build/win/generated/brand.nsh  the NSIS defines of build/installer.nsh
const fs = require('node:fs')
const path = require('node:path')
const { loadBrand, resolveBrand, assetPath } = require('../brand/tools/lib/brand.cjs')

const nsisString = (text) => String(text).replace(/\$/g, '$$$$').replace(/"/g, '$\\"')

function nsisDefines({ name, ids, sites }) {
  // The legal pages of the main site in its main language
  const legal = `${sites[sites.default].web.origin}/${sites.default === 'intl' ? 'en' : 'zh'}/legal`
  const defines = {
    AWD_BRAND_NAME: name.full,
    AWD_FILE_PROGID: ids.desktop.winProgId,
    AWD_UPDATER_CACHE_DIR: `${ids.desktop.packageName}-updater`, // electron-builder: <package name>-updater
    AWD_UI_TERMS_URL: `${legal}/terms`,
    AWD_UI_PRIVACY_URL: `${legal}/privacy`,
  }
  return Object.entries(defines).map(([key, value]) => `!define ${key} "${nsisString(value)}"\n`).join('')
}

function builderConfig(loaded) {
  const { name, ids, company, source } = loaded.brand
  const icon = assetPath(loaded, 'appIcon.desktop')
  const sidebar = assetPath(loaded, 'art.installerSidebar')
  return {
    appId: ids.desktop.appId,
    productName: name.full,
    copyright: `Copyright 2026 ${company.copyrightHolder}. Licensed under the GNU AGPL v3.0 or later.` +
      (source ? ` Source: ${source.url}` : ''),
    extraMetadata: {
      name: ids.desktop.packageName, // Electron's userData folder and the single-instance lock follow it
      description: name.full,
      ...(loaded.isDefault ? {} : { author: company.legalName.en }), // Windows "Company" property
    },
    mac: { icon },
    win: { icon },
    dmg: { title: `${name.full} \${version}`, background: assetPath(loaded, 'art.dmgBackground') },
    nsis: {
      installerSidebar: sidebar,
      uninstallerSidebar: sidebar,
      installerHeader: assetPath(loaded, 'art.installerHeader'),
      shortcutName: name.full,
    },
  }
}

// The brand as this package carries it. The workflow can also build the clean edition of a brand (BUILD_PROFILE=clean,
// AWD_BUILD_PROFILE=clean for a local build). The brand's own feed serves its normal edition, which would bring the
// excluded parts back, so that package updates only from CLEAN_UPDATE_MANIFEST_URL, or never.
function packagedBrand(loaded, env = process.env) {
  const brand = resolveBrand(loaded)
  const clean = String(env.BUILD_PROFILE || env.AWD_BUILD_PROFILE || '').trim().toLowerCase() === 'clean'
  if (!clean || brand.features.buildProfile === 'clean') return brand
  const url = String(env.CLEAN_UPDATE_MANIFEST_URL || '').trim()
  const key = String(env.CLEAN_UPDATE_PUBKEY || '').trim() // Ed25519 SPKI, base64 on one line
  return {
    ...brand,
    features: { ...brand.features, buildProfile: 'clean' },
    update: /^https:\/\/\S+$/.test(url) ? { ...brand.update, enabled: true, manifestUrls: { default: [url] } } : { enabled: false },
    keys: key ? { ...brand.keys, update: `-----BEGIN PUBLIC KEY-----\n${key}\n-----END PUBLIC KEY-----` } : brand.keys,
  }
}

function write(file, text) {
  fs.mkdirSync(path.dirname(file), { recursive: true })
  fs.writeFileSync(file, text)
}

module.exports = () => {
  const loaded = loadBrand()
  write(path.join(__dirname, 'bundled/brand/brand.json'), JSON.stringify(packagedBrand(loaded), null, 2))
  write(path.join(__dirname, 'build/win/generated/brand.nsh'), nsisDefines(loaded.brand))
  return builderConfig(loaded)
}
module.exports.builderConfig = builderConfig
module.exports.nsisDefines = nsisDefines
module.exports.packagedBrand = packagedBrand
