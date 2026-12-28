// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Runs the main-process modules of an unpacked app (node installed-probe.cjs <resources folder>, with app.asar as a
// folder in it) with a stand-in for Electron, and prints what they use. released-0.97.2.json was read the same way.
const Module = require('node:module')
const fs = require('node:fs')
const path = require('node:path')

const resources = path.resolve(process.argv[2])
const root = path.join(resources, 'app.asar')
process.resourcesPath = resources
for (const key of Object.keys(process.env)) if (/^(AWD|CHECKBA)_/.test(key) && key !== 'AWD_BRAND_DIR') delete process.env[key]
const pkg = JSON.parse(fs.readFileSync(path.join(root, 'package.json'), 'utf8'))
const profileName = pkg.productName || pkg.name // Electron's rule for the userData folder
const app = { isPackaged: true, getName: () => profileName, getVersion: () => pkg.version, getLocale: () => 'en-US', getPath: (n) => (n === 'home' ? '/HOME' : '/HOME/none'), on() {}, whenReady: () => new Promise(() => {}) }
const load = Module._load
Module._load = (request, ...rest) => (request === 'electron' ? { app, ipcMain: { on() {}, handle() {} } } : load(request, ...rest))
const main = (file) => require(path.join(root, 'main', file))

const update = main('services/update-service')
const now = Date.parse('2026-12-23T00:00:00Z')
const pairs = JSON.parse(fs.readFileSync(path.join(__dirname, 'released-0.97.2.json'), 'utf8')).compare
console.log(JSON.stringify({
  packageName: pkg.name,
  productName: pkg.productName || null,
  profileName,
  dataDir: path.relative('/HOME', main('awd-home').dataDir({})),
  ports: main('services/backend-service').DESKTOP_PORT_CHAIN,
  update: { cn: update.manifestUrls('cn', now), intl: update.manifestUrls('intl', now), none: update.manifestUrls(null, now), publicKey: update.UPDATE_PUBKEY_PEM.replace(/\r\n/g, '\n') },
  releaseBuild: String(pkg.awdReleaseBuild),
  modelMarker: main('services/model-inventory').MARKER,
  compare: pairs.map(([a, b]) => [a, b, main('services/overlay').compareVersions(a, b)]),
}))
