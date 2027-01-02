// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// The brand's part of the electron-builder configuration. package.json "build" extends this file, so every
// `electron-builder` call gets it; everything that is the same for all brands stays in package.json.
// Loading it also writes three git-ignored outputs the build reads:
//   bundled/brand/brand.json                  packaged as resources/brand.json, read by main/brand.js
//   build/win/generated/brand.nsh             the NSIS defines of build/installer.nsh
//   bundled/office-addin/manifest-<site>.xml  packaged as resources/office-addin/, installed by main/services/office-addin-service.js
const crypto = require('node:crypto')
const fs = require('node:fs')
const path = require('node:path')
const { execFileSync } = require('node:child_process')
const yaml = require('js-yaml')
const { loadBrand, assetPath } = require('../brand/tools/lib/brand.cjs')
const { appBrand } = require('./main/brand')

// Installer pictures: the brand's own, or drawn in its name and colours (scripts/render-installer-art.mjs)
const DRAWN_ART = path.join(__dirname, 'bundled/brand/art')
const INSTALLER_ART = {
  dmgBackground: 'dmg-background.png',
  installerSidebar: 'installer-sidebar.bmp',
  installerHeader: 'installer-header.bmp',
}
const installerArt = (loaded, key) => assetPath(loaded, `art.${key}`) || path.join(DRAWN_ART, INSTALLER_ART[key])

function drawMissingArt(loaded) {
  const [only, keys] = process.platform === 'darwin' ? ['dmg', ['dmgBackground']] : ['win', ['installerSidebar', 'installerHeader']]
  const missing = keys.filter((key) => !assetPath(loaded, `art.${key}`))
  if (!missing.length) return
  try {
    execFileSync(process.execPath, [path.join(__dirname, 'scripts/render-installer-art.mjs'), '--out', DRAWN_ART, '--only', only], { stdio: 'inherit' })
  } catch (e) {
    throw new Error(`Could not draw the installer pictures. Fix the message above, or add your own: ${missing.map((key) => `assets.art.${key}`).join(', ')} in brand.json (sizes in brand/README.md)`)
  }
}

const REPO = path.join(__dirname, '..')
const foldersIn = (dir) => (fs.existsSync(dir) ? fs.readdirSync(dir, { withFileTypes: true }).filter((e) => e.isDirectory() && !e.name.startsWith('.')).map((e) => path.join(dir, e.name)) : [])

/** The id in a skill folder: "id" of skill.yml, else "name" of SKILL.md, as SkillRegistry reads them. */
function skillId(dir) {
  const [yml, md] = ['skill.yml', 'SKILL.md'].map((name) => path.join(dir, name))
  if (fs.existsSync(yml)) return (yaml.load(fs.readFileSync(yml, 'utf8')) || {}).id
  if (!fs.existsSync(md)) throw new Error(`${dir} is no skill: it has neither SKILL.md nor skill.yml`)
  const header = /^\uFEFF?---[ \t]*\r?\n([\s\S]*?)\r?\n(?:---|\.\.\.)[ \t]*(?:\r?\n|$)/.exec(fs.readFileSync(md, 'utf8'))
  return ((header && yaml.load(header[1])) || {}).name
}

/** Skills the brand installs with the app: <brand folder>/skills/<id>/, next to ours, never in place of one. */
function brandSkills(loaded) {
  const from = path.join(loaded.dir, 'skills')
  const skills = foldersIn(from)
  if (!skills.length) return {}
  const plugins = foldersIn(path.join(REPO, 'official-plugins')).filter((dir) => fs.existsSync(path.join(dir, 'manifest.json')))
  const ours = [...foldersIn(path.join(REPO, 'backend/skills')),
    ...plugins.flatMap((dir) => (JSON.parse(fs.readFileSync(path.join(dir, 'manifest.json'), 'utf8')).skills || []).map((s) => path.join(dir, s)))].map(skillId)
  for (const dir of skills) {
    const folder = path.basename(dir)
    const id = skillId(dir)
    // The backend makes other names into an id by itself, which could then be one of ours
    if (id !== folder || folder.length < 2 || folder.length > 50 || !/^[a-z0-9]+(-[a-z0-9]+)*$/.test(folder)) {
      throw new Error(`Skill ${dir}: the folder and the name in it must be the same, 2 to 50 characters a-z, 0-9 and single hyphens. The name is "${id}"`)
    }
    if (ours.includes(id)) throw new Error(`Skill "${id}" of the brand (${dir}) has the id of a skill that comes with the app. Give it another name`)
  }
  // Under mac and win: electron-builder adds these to the list in package.json, which would replace a list at the top
  return { extraResources: [{ from, to: 'skills', filter: ['**/*', '!**/.*'] }] }
}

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
  // The default brand keeps electron-builder's names, which its download pages and update feed know
  const artifact = (name) => (loaded.isDefault ? {} : { artifactName: `${ids.desktop.artifactBaseName}-${name}.\${ext}` })
  const sidebar = installerArt(loaded, 'installerSidebar')
  const skills = brandSkills(loaded)
  return {
    appId: ids.desktop.appId,
    productName: name.full,
    copyright: `Copyright 2026 ${company.copyrightHolder}. Licensed under the GNU AGPL v3.0 or later.` +
      (source ? ` Source: ${source.url}` : ''),
    extraMetadata: {
      name: ids.desktop.packageName, // Electron's userData folder and the single-instance lock follow it
      description: name.full,
      // Company and publisher in Windows. As an object: electron-builder reads author.name and does not convert text here
      author: { name: loaded.isDefault ? `${name.full} contributors` : company.legalName.en },
    },
    mac: { icon, ...skills },
    // A certificate file (WIN_CSC_LINK) is used by electron-builder itself; otherwise the Azure hook, which skips without its settings
    win: { icon, ...skills, signtoolOptions: { sign: process.env.WIN_CSC_LINK ? null : 'scripts/sign-win.js' } },
    dmg: { ...artifact('${version}-${arch}'), title: `${name.full} \${version}`, background: installerArt(loaded, 'dmgBackground') },
    nsis: {
      ...artifact('Setup-${version}'),
      installerSidebar: sidebar,
      uninstallerSidebar: sidebar,
      installerHeader: installerArt(loaded, 'installerHeader'),
      shortcutName: name.full,
    },
  }
}

// The brand as this package carries it. The workflow can also build the clean edition of a brand (BUILD_PROFILE=clean,
// AWD_BUILD_PROFILE=clean for a local build). The brand's own feed serves its normal edition, which would bring the
// excluded parts back, so that package updates only from CLEAN_UPDATE_MANIFEST_URL, or never.
function packagedBrand(loaded, env = process.env) {
  const brand = appBrand(loaded)
  const clean = String(env.BUILD_PROFILE || env.AWD_BUILD_PROFILE || '').trim().toLowerCase() === 'clean'
  if (!clean || brand.features.buildProfile === 'clean') return brand
  const url = String(env.CLEAN_UPDATE_MANIFEST_URL || '').trim()
  const key = String(env.CLEAN_UPDATE_PUBKEY || '').trim() // Ed25519 SPKI, base64 on one line
  return {
    ...brand,
    features: { ...brand.features, buildProfile: 'clean' },
    update: /^https:\/\/\S+$/.test(url) ? { ...brand.update, enabled: true, manifestUrls: { default: [url] } } : { enabled: false },
    keys: key ? { ...brand.keys, updateNext: null, update: `-----BEGIN PUBLIC KEY-----\n${key}\n-----END PUBLIC KEY-----` } : brand.keys,
  }
}

function write(file, text) {
  fs.mkdirSync(path.dirname(file), { recursive: true })
  const tmp = `${file}.${process.pid}.${crypto.randomBytes(6).toString('hex')}.tmp`
  try {
    fs.writeFileSync(tmp, text)
    for (let attempt = 0; ; attempt++) {
      try {
        fs.renameSync(tmp, file)
        break
      } catch (err) {
        if (process.platform !== 'win32' || (err.code !== 'EPERM' && err.code !== 'EACCES') || attempt >= 10) throw err
        Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, 5 * (attempt + 1))
      }
    }
  } catch (err) {
    try { fs.unlinkSync(tmp) } catch {}
    throw err
  }
}

function buildAndWrite(outDir = __dirname) {
  const loaded = loadBrand()
  const resolved = path.resolve(outDir)
  write(path.join(resolved, 'bundled/brand/brand.json'), JSON.stringify(packagedBrand(loaded), null, 2))
  write(path.join(resolved, 'build/win/generated/brand.nsh'), nsisDefines(loaded.brand))
  execFileSync(
    process.execPath,
    [path.join(__dirname, 'scripts/prepare-office-addin-manifests.mjs'), '--out', path.join(resolved, 'bundled/office-addin'), '--quiet'],
    { stdio: ['ignore', 'ignore', 'inherit'] },
  )
  return {
    ...builderConfig(loaded),
    beforePack: () => {
      if (resolved !== __dirname) {
        throw new Error(`Cannot package with redirected brand output (${resolved}); electron-builder reads desktop/bundled/brand/brand.json and desktop/build/win/generated/brand.nsh.`)
      }
      return drawMissingArt(loaded)
    },
  }
}

module.exports = () => {
  if (process.env.AWD_BRAND_BUILD_OUT_DIR) {
    throw new Error(
      'AWD_BRAND_BUILD_OUT_DIR cannot be set during packaging: desktop/package.json extraResources and ' +
      'desktop/build/installer.nsh always read desktop/bundled/brand/brand.json and desktop/build/win/generated/brand.nsh. ' +
      'Unset AWD_BRAND_BUILD_OUT_DIR before running electron-builder.'
    )
  }
  return buildAndWrite(__dirname)
}
module.exports.loadForOutDir = (outDir) => {
  if (!outDir) throw new Error('loadForOutDir requires an output directory')
  return buildAndWrite(outDir)
}
module.exports.builderConfig = builderConfig
module.exports.nsisDefines = nsisDefines
module.exports.packagedBrand = packagedBrand
