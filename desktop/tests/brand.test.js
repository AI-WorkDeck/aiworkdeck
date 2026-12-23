// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// The desktop shell takes its identity from the brand folder (brand/README.md).
const test = require('node:test')
const assert = require('node:assert/strict')
const { execFileSync } = require('node:child_process')
const fs = require('node:fs')
const os = require('node:os')
const path = require('node:path')

const { readBrand } = require('../main/brand')
const { loadBrand } = require('../../brand/tools/lib/brand.cjs')
const { builderConfig, nsisDefines } = require('../electron-builder.config.cjs')

const DESKTOP = path.join(__dirname, '..')
const ACME = path.join(DESKTOP, '../brand/fixtures/acme')

test('the default brand gives the installer exactly the identity it always had', () => {
  const dir = path.join(DESKTOP, '../brand/aiworkdeck')
  const icon = path.join(dir, 'logo/app-icon-desktop.png')
  assert.deepEqual(builderConfig(loadBrand({ dir })), {
    appId: 'com.aiworkdeck.desktop',
    productName: 'AI WorkDeck',
    copyright: 'Copyright 2026 BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED and AI WorkDeck contributors. Licensed under the GNU AGPL v3.0 or later. Source: https://github.com/AI-WorkDeck/aiworkdeck',
    extraMetadata: { name: 'aiworkdeck-desktop', description: 'AI WorkDeck' },
    mac: { icon },
    win: { icon },
    dmg: { title: 'AI WorkDeck ${version}', background: path.join(dir, 'art/dmg-background.png') },
    nsis: {
      installerSidebar: path.join(dir, 'art/installer-sidebar.bmp'),
      uninstallerSidebar: path.join(dir, 'art/installer-sidebar.bmp'),
      installerHeader: path.join(dir, 'art/installer-header.bmp'),
      shortcutName: 'AI WorkDeck',
    },
  })
  assert.equal(nsisDefines(loadBrand({ dir }).brand), [
    '!define AWD_BRAND_NAME "AI WorkDeck"',
    '!define AWD_FILE_PROGID "com.aiworkdeck.desktop.Document"',
    '!define AWD_UPDATER_CACHE_DIR "aiworkdeck-desktop-updater"',
    '!define AWD_UI_TERMS_URL "https://www.aiworkdeck.com/zh/legal/terms"',
    '!define AWD_UI_PRIVACY_URL "https://www.aiworkdeck.com/zh/legal/privacy"',
    '',
  ].join('\n'))
  // package.json keeps the npm name: Electron takes the userData folder of a source run from it
  assert.equal(require('../package.json').name, 'aiworkdeck-desktop')
})

test('package.json "build" extends the brand part and holds no brand value itself', () => {
  const { build } = require('../package.json')
  assert.equal(build.extends, 'electron-builder.config.cjs')
  assert.doesNotMatch(JSON.stringify(build), /ai\s?workdeck|gong fu/i)
  assert.deepEqual(build.extraResources.at(-1), { from: 'bundled/brand/brand.json', to: 'brand.json' })
})

test('another brand: no default value is left in the installer configuration', () => {
  const loaded = loadBrand({ dir: ACME })
  const config = builderConfig(loaded)
  assert.equal(config.appId, 'example.acmedesk.desktop')
  assert.equal(config.extraMetadata.name, 'acmedesk-desktop')
  assert.equal(config.extraMetadata.author, 'Acme Testing Ltd')
  assert.equal(config.copyright, 'Copyright 2026 Acme Testing Ltd. Licensed under the GNU AGPL v3.0 or later.', 'no source link in this brand, so no sentence about it')
  const text = JSON.stringify(config).replaceAll(JSON.stringify(ACME).slice(1, -1), '') + nsisDefines(loaded.brand)
  assert.doesNotMatch(text, /ai\s?workdeck|gong fu/i)
})

test('the installer opens the legal pages of the main site', () => {
  const { brand } = loadBrand({ dir: ACME })
  assert.match(nsisDefines({ ...brand, sites: { ...brand.sites, default: 'intl' } }), /AWD_UI_TERMS_URL "https:\/\/www\.acmedesk\.test\/en\/legal\/terms"/)
})

test('NSIS defines escape quotes and dollar signs', () => {
  const { brand } = loadBrand({ dir: ACME })
  assert.match(nsisDefines({ ...brand, name: { full: 'A "$B"' } }), /^!define AWD_BRAND_NAME "A \$\\"\$\$B\$\\""$/m)
})

test('a source run follows AWD_BRAND_DIR; an installed app reads only the copy in its resources', (t) => {
  assert.equal(readBrand({ env: {} }).id, 'aiworkdeck')
  assert.equal(readBrand({ env: { AWD_BRAND_DIR: ACME } }).id, 'acme')
  const resourcesPath = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-brand-'))
  t.after(() => fs.rmSync(resourcesPath, { recursive: true, force: true }))
  const installed = { dir: path.join(resourcesPath, 'app.asar', 'main'), resourcesPath, env: { AWD_BRAND_DIR: ACME } }
  assert.throws(() => readBrand(installed), /brand\.json/, 'never falls back to another brand')
  fs.writeFileSync(path.join(resourcesPath, 'brand.json'), '{"id":"packaged"}')
  assert.equal(readBrand(installed).id, 'packaged')
})

test('data folder and ports of a running app come from the brand', () => {
  const script = `const os = require('os'), path = require('path')
    console.log(JSON.stringify([path.relative(os.homedir(), require('./main/awd-home').dataDir({})), require('./main/services/backend-service').DESKTOP_PORT_CHAIN]))`
  const run = (dir) => {
    const env = { ...process.env, AWD_BRAND_DIR: dir }
    delete env.NODE_TEST_CONTEXT
    return JSON.parse(execFileSync(process.execPath, ['-e', script], { cwd: DESKTOP, env, encoding: 'utf8' }))
  }
  assert.deepEqual(run(''), ['.aiworkdeck', [5269, 5369, 5169]])
  assert.deepEqual(run(ACME), ['.acmedesk', [5469, 5569, 5669]])
})
