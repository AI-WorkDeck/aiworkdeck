// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// A later 0.99.x release can still ship once it is registered in FULL_INSTALLER_RELEASES (release-channel.js), the same
// way as 0.99.2. This test registers 0.99.3 for itself only, runs the real pipeline (build-patch-assets.js, then
// finalize-update-manifest.js) 0.99.2 -> 0.99.3 -> 0.100.0, and points real update-service clients at each signed
// manifest:
//   - with 0.99.3 published, 0.99.0, 0.99.0 patched to 0.99.1, and 0.99.2 all take the 0.99.3 full installer;
//   - 0.99.3 itself is up to date;
//   - once 0.100.0 is published, 0.99.3 takes the 0.100.0 full installer.
const test = require('node:test')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const os = require('node:os')
const path = require('node:path')
const http = require('node:http')
const crypto = require('node:crypto')
const { spawnSync } = require('node:child_process')
const { writeFrontend } = require('../../frontend/tests/build/vue-shared-fixture.cjs')

const RELEASE_CHANNEL = require.resolve('../scripts/release-channel')
const EXTRA = { '0.99.3': '0.100' }

// Register 0.99.3 in this process and in the build-patch-assets.js child (via --require), before anything loads the rules.
const work = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-release-later-'))
const preload = path.join(work, 'register-0.99.3.cjs')
fs.writeFileSync(preload, `
const rc = require(${JSON.stringify(RELEASE_CHANNEL)})
const table = Object.freeze({ ...rc.FULL_INSTALLER_RELEASES, ...${JSON.stringify(EXTRA)} })
require.cache[${JSON.stringify(RELEASE_CHANNEL)}].exports = { ...rc, FULL_INSTALLER_RELEASES: table, ...rc.createReleaseChannel(table) }
`)
require(preload)

const { channelOf, assertChannels } = require('../scripts/release-channel')
const { finalize } = require('../scripts/finalize-update-manifest')
const overlay = require('../main/services/overlay')
const { createUpdateService } = require('../main/services/update-service')

const { publicKey, privateKey } = crypto.generateKeyPairSync('ed25519')
const keyPem = privateKey.export({ type: 'pkcs8', format: 'pem' })
const pubPem = publicKey.export({ type: 'spki', format: 'pem' })
// The build checks prev.json with the brand's update key: give the child process the key of this test.
fs.appendFileSync(preload, `require(${JSON.stringify(require.resolve('../main/brand'))}).brand.keys.update = ${JSON.stringify(pubPem)}\n`)

test.after(() => fs.rmSync(work, { recursive: true, force: true }))

// Live shape before 0.99.2: channel 0.99 at 0.99.1 with its patch.
const BEFORE_0992 = {
  schema: 1,
  generatedAt: '2026-12-01T00:00:00.000Z',
  latestMajor: '0.99',
  majorDownloadPage: 'https://www.aiworkdeck.com',
  channels: {
    '0.99': { latest: '0.99.1', notes: 'n', components: [{ name: 'backend-app', version: '0.99.1', sha256: 'b'.repeat(64), size: 1, contentHash: 'c'.repeat(64), urls: ['https://example.invalid/patch-backend-app-0.99.1.tar.gz'] }] }
  }
}

// One release through the real pipeline; returns the signed manifest.json it writes.
async function release(version, prev) {
  const dir = fs.mkdtempSync(path.join(work, `rel-${version}-`))
  fs.writeFileSync(path.join(dir, 'app.jar'), `jar ${version}`)
  fs.mkdirSync(path.join(dir, 'zeta')); fs.writeFileSync(path.join(dir, 'zeta/editor.html'), '<html></html>')
  writeFrontend(path.join(dir, 'h5'))
  fs.writeFileSync(path.join(dir, 'prev.json'), JSON.stringify(prev))
  fs.writeFileSync(path.join(dir, 'prev.json.sig'), crypto.sign(null, Buffer.from(JSON.stringify(prev)), privateKey).toString('base64'))
  const r = spawnSync(process.execPath, ['--require', preload, path.join(__dirname, '../scripts/build-patch-assets.js'), '--version', version,
    '--backend', path.join(dir, 'app.jar'), '--h5', path.join(dir, 'h5'), '--zeta', path.join(dir, 'zeta'),
    '--prev', path.join(dir, 'prev.json'), '--out', path.join(dir, 'patch')], { env: { ...process.env, UPDATE_SIGNING_KEY: keyPem }, encoding: 'utf8' })
  assert.equal(r.status, 0, `${version}: ${r.stderr}`)
  fs.writeFileSync(path.join(dir, `AI WorkDeck-${version}-arm64.dmg`), `dmg ${version}`)
  fs.writeFileSync(path.join(dir, `AI WorkDeck Setup ${version}.exe`), `exe ${version}`)
  await finalize(dir, version, keyPem)
  for (const name of ['manifest.json', 'manifest-cn.json']) {
    const bytes = fs.readFileSync(path.join(dir, 'patch', name))
    assert.ok(crypto.verify(null, bytes, publicKey, Buffer.from(fs.readFileSync(path.join(dir, 'patch', name + '.sig'), 'utf8').trim(), 'base64')), name)
    assertChannels(JSON.parse(bytes))
  }
  return { dir, manifest: JSON.parse(fs.readFileSync(path.join(dir, 'patch/manifest.json'))) }
}

// Serve the pipeline's manifest to a client, with the installer URLs pointed at this server, re-signed with the same key.
async function check(t, manifest, { appVersion, patchedTo, platform = 'darwin' }) {
  const root = fs.mkdtempSync(path.join(work, 'client-'))
  const ctx = { packaged: true, dataDir: root, appVersion, platform, arch: 'arm64' }
  if (patchedTo) {
    const jar = path.join(root, 'stage-jar'); fs.mkdirSync(jar); fs.writeFileSync(path.join(jar, 'app.jar'), 'x')
    overlay.activate(ctx, patchedTo, { 'backend-app': jar })
    assert.equal(overlay.effectiveVersion(ctx), patchedTo)
  }
  const routes = {}
  const server = http.createServer((req, res) => { const b = routes[req.url]; if (!b) { res.writeHead(404).end(); return } res.writeHead(200); res.end(b) })
  await new Promise((r) => server.listen(0, '127.0.0.1', r))
  t.after(() => server.close())
  const origin = `http://127.0.0.1:${server.address().port}`
  const m = JSON.parse(JSON.stringify(manifest))
  for (const channel of Object.values(m.channels)) {
    for (const [plat, i] of Object.entries(channel.installers || {})) {
      const body = Buffer.from(`installer ${plat} ${i.version}`)
      routes[`/${plat}-${i.version}`] = body
      Object.assign(i, { size: body.length, sha256: crypto.createHash('sha256').update(body).digest('hex'), urls: [`${origin}/${plat}-${i.version}`] })
    }
  }
  const bytes = Buffer.from(JSON.stringify(m))
  routes['/manifest.json'] = bytes
  routes['/manifest.json.sig'] = Buffer.from(crypto.sign(null, bytes, privateKey).toString('base64'))
  const keyFile = path.join(root, 'pub.pem'); fs.writeFileSync(keyFile, pubPem)
  process.env.CHECKBA_UPDATE_MANIFEST_URL = origin + '/manifest.json'
  process.env.CHECKBA_UPDATE_PUBKEY_FILE = keyFile
  t.after(() => { delete process.env.CHECKBA_UPDATE_MANIFEST_URL; delete process.env.CHECKBA_UPDATE_PUBKEY_FILE })
  const events = []
  let prepared = null
  const svc = createUpdateService(ctx, { extractTar: async () => { throw new Error('patch path') }, retryDelaysMs: [], fetchRetryDelaysMs: [],
    prepareInstaller: async (file, version) => { prepared = version }, onEvent: (e) => events.push(e.type) })
  const state = await svc.check()
  delete process.env.CHECKBA_UPDATE_MANIFEST_URL
  delete process.env.CHECKBA_UPDATE_PUBKEY_FILE
  return { state, prepared, events }
}

test('0.99.3, once registered, ships through channel 0.100 to every 0.99 app, then takes 0.100.0 the same way', async (t) => {
  assert.equal(channelOf('0.99.3'), '0.100')

  const r0992 = await release('0.99.2', BEFORE_0992)
  assert.equal(r0992.manifest.channels['0.100'].latest, '0.99.2')

  const r0993 = await release('0.99.3', r0992.manifest)
  const m0993 = r0993.manifest
  assert.equal(m0993.latestMajor, '0.100')
  assert.equal(m0993.channels['0.100'].latest, '0.99.3')
  for (const i of Object.values(m0993.channels['0.100'].installers)) assert.equal(i.version, '0.99.3')
  assert.deepEqual(Object.keys(m0993.channels['0.100'].installers).sort(), ['darwin-arm64', 'win32'])
  assert.equal(m0993.channels['0.99'].latest, '0.99.1', 'channel 0.99 is never written with 0.99.3')
  assert.equal(m0993.channels['0.99'].installers, undefined)

  for (const platform of ['darwin', 'win32']) {
    for (const client of [{ appVersion: '0.99.0' }, { appVersion: '0.99.0', patchedTo: '0.99.1' }, { appVersion: '0.99.2' }]) {
      const label = `${platform} ${client.appVersion}${client.patchedTo ? '+' + client.patchedTo : ''}`
      const { state, prepared } = await check(t, m0993, { ...client, platform })
      assert.equal(prepared, '0.99.3', label)
      assert.deepEqual(state.available, { version: '0.99.3', kind: 'installer' }, label)
    }
    const latest = await check(t, m0993, { appVersion: '0.99.3', platform })
    assert.equal(latest.prepared, null, `${platform} 0.99.3`)
    assert.equal(latest.state.available, null, `${platform} 0.99.3`)
    assert.equal(latest.state.majorAvailable, null, `${platform} 0.99.3`)
    assert.ok(latest.events.includes('up-to-date'), latest.events.join(','))
  }

  const r0100 = await release('0.100.0', m0993)
  const m0100 = r0100.manifest
  assert.equal(m0100.latestMajor, '0.100')
  assert.equal(m0100.channels['0.100'].latest, '0.100.0')
  assert.equal(m0100.channels['0.99'].latest, '0.99.1')
  for (const platform of ['darwin', 'win32']) {
    const { state, prepared } = await check(t, m0100, { appVersion: '0.99.3', platform })
    assert.equal(prepared, '0.100.0', `${platform} 0.99.3`)
    assert.deepEqual(state.available, { version: '0.100.0', kind: 'installer' }, `${platform} 0.99.3`)
  }
})

test('the shipped table does not register 0.99.3: outside this test it stays in channel 0.99 and is refused', () => {
  const cli = (...a) => spawnSync(process.execPath, [RELEASE_CHANNEL, ...a], { encoding: 'utf8' })
  assert.equal(cli('channel', '0.99.3').stdout.trim(), '0.99')
  assert.equal(cli('full', '0.99.3').status, 1)
  const shipped = require('../scripts/release-channel').createReleaseChannel({ '0.99.2': '0.100' })
  assert.throws(() => shipped.assertChannels({ latestMajor: '0.100', channels: { '0.99': { latest: '0.99.1' }, '0.100': { latest: '0.99.3' } } }), /belongs in channel 0\.99/)
})
