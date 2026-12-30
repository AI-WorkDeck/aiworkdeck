// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// An installed AI WorkDeck must find its data, profile, port and updates again after an update. The expected values were
// read from the released 0.97.2 package (fixtures/released-0.97.2.json), never from the brand folder.
const test = require('node:test')
const assert = require('node:assert/strict')
const { execFileSync } = require('node:child_process')
const fs = require('node:fs')
const os = require('node:os')
const path = require('node:path')

const DESKTOP = path.join(__dirname, '..')
const { _source, version, bundleId, bundle, installers, ...released } = require('./fixtures/released-0.97.2.json')

/** Lays out what electron-builder packages: main/, the files of "files", package.json with extraMetadata, brand.json. */
function installedApp(t, { change = (brand) => brand } = {}) {
  const { build, devDependencies, scripts, ...pkg } = JSON.parse(fs.readFileSync(path.join(DESKTOP, 'package.json'), 'utf8'))
  const resources = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-installed-'))
  const buildOut = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-installed-build-'))
  t.after(() => {
    fs.rmSync(resources, { recursive: true, force: true })
    fs.rmSync(buildOut, { recursive: true, force: true })
  })
  const app = path.join(resources, 'app.asar')
  fs.cpSync(path.join(DESKTOP, 'main'), path.join(app, 'main'), { recursive: true })
  for (const { from, to, filter } of build.files.filter((f) => f.from)) {
    fs.mkdirSync(path.join(app, to), { recursive: true })
    for (const file of filter) fs.copyFileSync(path.join(DESKTOP, from, file), path.join(app, to, file))
  }
  const env = { ...process.env, AWD_BRAND_DIR: '' }
  for (const key of ['BUILD_PROFILE', 'AWD_BUILD_PROFILE', 'CLEAN_UPDATE_MANIFEST_URL', 'AWD_BRAND_BUILD_OUT_DIR', 'NODE_TEST_CONTEXT']) delete env[key]
  // The configuration as electron-builder loads it, written into an isolated directory so parallel tests never race
  const config = JSON.parse(execFileSync(process.execPath, ['-e', `console.log(JSON.stringify(require('./${build.extends}').loadForOutDir(process.argv[1])))`, buildOut], { cwd: DESKTOP, env, encoding: 'utf8' }))
  const { from, to } = build.extraResources.find((r) => r.to === 'brand.json')
  const brand = JSON.parse(fs.readFileSync(path.join(buildOut, from), 'utf8'))
  fs.writeFileSync(path.join(resources, to), JSON.stringify(change(brand)))
  // desktop-build.yml adds the release marker on the command line
  fs.writeFileSync(path.join(app, 'package.json'), JSON.stringify({ ...pkg, ...config.extraMetadata, awdReleaseBuild: 'true' }))
  // AWD_BRAND_DIR of the user's computer must not matter
  const values = JSON.parse(execFileSync(process.execPath, [path.join(__dirname, 'fixtures/installed-probe.cjs'), resources],
    { env: { ...env, AWD_BRAND_DIR: path.join(DESKTOP, '../brand/fixtures/acme') }, encoding: 'utf8' }))
  return { config, values }
}

test('the packaged app uses the data folder, profile, ports, feed, key and version order of 0.97.2', (t) => {
  const { config, values } = installedApp(t)
  assert.equal(config.appId, bundleId)
  assert.equal(`${config.productName}.app`, bundle)
  assert.deepEqual(values, released)
})

test('the recorded values of the snapshot comparison are the released ones', () => {
  const golden = (name) => JSON.parse(fs.readFileSync(path.join(DESKTOP, '../brand/fixtures/golden/desktop', name), 'utf8'))
  const { dataDir, ports, update } = released
  for (const recorded of [golden('app.json').packaged, golden('packaged.json').brand]) {
    assert.deepEqual(recorded, { dataDir, ports, manifestUrls: { default: update.cn, intl: update.intl }, publicKey: update.publicKey, buildProfile: 'standard' })
  }
})

test('the comparison reads the packaged brand.json: any changed value is noticed', (t) => {
  const changes = {
    'data folder': (b) => ({ ...b, ids: { ...b.ids, dataDirName: '.changed' } }),
    port: (b) => ({ ...b, ids: { ...b.ids, ports: [5270, 5369, 5169] } }),
    feed: (b) => ({ ...b, update: { ...b.update, manifestUrls: { default: ['https://changed.example/manifest.json'] } } }),
    key: (b) => ({ ...b, keys: { ...b.keys, update: 'changed' } }),
  }
  for (const [name, change] of Object.entries(changes)) assert.notDeepEqual(installedApp(t, { change }).values, released, name)
})
