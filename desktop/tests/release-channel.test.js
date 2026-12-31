// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 0.99.2 ships as a full installer in update channel 0.100 (release-channel.js). The release pipeline
// (build-patch-assets.js, then finalize-update-manifest.js) must write it there and never into channel 0.99.
const test = require('node:test')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const os = require('node:os')
const path = require('node:path')
const crypto = require('node:crypto')
const { spawnSync } = require('node:child_process')
const { writeFrontend } = require('../../frontend/tests/build/vue-shared-fixture.cjs')
const { FULL_INSTALLER_RELEASES, channelOf, isFullInstallerRelease, fullInstallerBefore, assertChannels } = require('../scripts/release-channel')
const { finalize } = require('../scripts/finalize-update-manifest')

const { privateKey } = crypto.generateKeyPairSync('ed25519')
const keyPem = privateKey.export({ type: 'pkcs8', format: 'pem' })
const pubPem = crypto.createPublicKey(privateKey).export({ type: 'spki', format: 'pem' })

test('channelOf: 0.99.2 is the one registered full-installer release, in channel 0.100', () => {
  assert.deepEqual({ ...FULL_INSTALLER_RELEASES }, { '0.99.2': '0.100' })
  assert.equal(channelOf('0.99.2'), '0.100')
  assert.equal(isFullInstallerRelease('0.99.2'), true)
  for (const [v, c] of [['0.99.0', '0.99'], ['0.99.1', '0.99'], ['0.99.3', '0.99'], ['0.100.0', '0.100'], ['0.100.1', '0.100'], ['0.98.2', '0.98'], ['1.99.2', '1.99']]) {
    assert.equal(channelOf(v), c, v)
    assert.equal(isFullInstallerRelease(v), false, v)
  }
  assert.equal(channelOf('latest'), null)
})

test('the CLI answers what patch-gate.sh asks', () => {
  const cli = (...a) => spawnSync(process.execPath, [path.join(__dirname, '../scripts/release-channel.js'), ...a], { encoding: 'utf8' })
  assert.equal(cli('channel', '0.99.2').stdout.trim(), '0.100')
  assert.equal(cli('channel', '0.99.3').stdout.trim(), '0.99')
  assert.equal(cli('full', '0.99.2').status, 0)
  assert.equal(cli('full', '0.99.3').status, 1)
  assert.equal(cli('full', '0.100.0').status, 1)
})

test('assertChannels refuses channel 0.99 at or above 0.99.2, and any release outside its channel', () => {
  const good = { latestMajor: '0.100', channels: { '0.99': { latest: '0.99.1' }, '0.100': { latest: '0.99.2' } } }
  assert.equal(assertChannels(good), good)
  assert.throws(() => assertChannels({ latestMajor: '0.99', channels: { '0.99': { latest: '0.99.2' } } }), /0\.99\.2/)
  assert.throws(() => assertChannels({ latestMajor: '0.99', channels: { '0.99': { latest: '0.99.3' } } }), /channel 0\.99 must stay below/)
  assert.throws(() => assertChannels({ latestMajor: '0.100', channels: { '0.100': { latest: '0.99.1' } } }), /belongs in channel 0\.99/)
  assert.throws(() => assertChannels({ latestMajor: '0.99', channels: { '0.99': { latest: '0.99.1' }, '0.100': { latest: '0.99.2' } } }), /latestMajor 0\.99 is below/)
  // 0.100.0 later uses the same channel
  assertChannels({ latestMajor: '0.100', channels: { '0.99': { latest: '0.99.1' }, '0.100': { latest: '0.100.0' } } })
})

const PREV = {
  schema: 1,
  generatedAt: '2026-12-01T00:00:00.000Z',
  latestMajor: '0.99',
  majorDownloadPage: 'https://www.aiworkdeck.com',
  telemetryUrl: 'https://example.invalid/t',
  channels: {
    '0.98': { latest: '0.98.3', components: [] },
    '0.99': { latest: '0.99.1', notes: 'n', components: [{ name: 'backend-app', version: '0.99.1', sha256: 'b'.repeat(64), size: 1, contentHash: 'c'.repeat(64), urls: ['https://example.invalid/patch-backend-app-0.99.1.tar.gz'] }] }
  }
}

function buildPatch(t, version, prev = PREV) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-release-channel-'))
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }))
  fs.writeFileSync(path.join(dir, 'app.jar'), `jar ${version}`)
  fs.mkdirSync(path.join(dir, 'zeta')); fs.writeFileSync(path.join(dir, 'zeta/editor.html'), '<html></html>')
  writeFrontend(path.join(dir, 'h5'))
  fs.writeFileSync(path.join(dir, 'prev.json'), JSON.stringify(prev))
  fs.writeFileSync(path.join(dir, 'prev.json.sig'), crypto.sign(null, Buffer.from(JSON.stringify(prev)), privateKey).toString('base64'))
  // The build checks prev.json with the brand's update key: give the child process the key of this test.
  const preload = path.join(dir, 'test-key.cjs')
  fs.writeFileSync(preload, `require(${JSON.stringify(require.resolve('../main/brand'))}).brand.keys.update = ${JSON.stringify(pubPem)}`)
  const r = spawnSync(process.execPath, ['--require', preload, path.join(__dirname, '../scripts/build-patch-assets.js'), '--version', version,
    '--backend', path.join(dir, 'app.jar'), '--h5', path.join(dir, 'h5'), '--zeta', path.join(dir, 'zeta'),
    '--prev', path.join(dir, 'prev.json'), '--out', path.join(dir, 'patch')], { env: { ...process.env, UPDATE_SIGNING_KEY: keyPem }, encoding: 'utf8' })
  return { dir, ...r }
}

test('0.99.2 feed: latestMajor 0.100, channel 0.100 offers the 0.99.2 installers, channel 0.99 stays at 0.99.1 (both signed views)', async (t) => {
  const { dir, status, stderr, stdout } = buildPatch(t, '0.99.2')
  assert.equal(status, 0, stderr)
  assert.match(stdout, /0\.99\.2 ships as a full installer in channel 0\.100/)
  fs.writeFileSync(path.join(dir, 'AI WorkDeck-0.99.2-arm64.dmg'), 'dmg')
  fs.writeFileSync(path.join(dir, 'AI WorkDeck Setup 0.99.2.exe'), 'exe')
  await finalize(dir, '0.99.2', keyPem)
  const publicKey = crypto.createPublicKey(privateKey)
  for (const name of ['manifest.json', 'manifest-cn.json']) {
    const file = path.join(dir, 'patch', name)
    const bytes = fs.readFileSync(file)
    assert.ok(crypto.verify(null, bytes, publicKey, Buffer.from(fs.readFileSync(file + '.sig', 'utf8').trim(), 'base64')), name)
    const m = JSON.parse(bytes)
    assert.equal(m.latestMajor, '0.100', name)
    assert.equal(m.channels['0.100'].latest, '0.99.2', name)
    assert.deepEqual(Object.keys(m.channels['0.100'].installers).sort(), ['darwin-arm64', 'win32'], name)
    for (const i of Object.values(m.channels['0.100'].installers)) assert.equal(i.version, '0.99.2', name)
    assert.deepEqual(m.channels['0.99'].latest, '0.99.1', name)
    assert.deepEqual(m.channels['0.99'].components.map((c) => c.urls.length), [1], name)
    assert.equal(m.channels['0.99'].installers, undefined, name)
    assert.deepEqual(m.channels['0.98'], PREV.channels['0.98'], name)
    assert.equal(m.telemetryUrl, PREV.telemetryUrl, name)
  }
})

test('an unregistered 0.99.3 is refused as a channel 0.99 patch (register it to ship it; release-channel-later.test.js)', (t) => {
  const prev = JSON.parse(JSON.stringify(PREV))
  prev.latestMajor = '0.100'
  prev.channels['0.100'] = { latest: '0.99.2', components: [] }
  const { status, stderr } = buildPatch(t, '0.99.3', prev)
  assert.equal(status, 1)
  assert.match(stderr, /channels\["0\.99"\]\.latest is 0\.99\.3/)
})

test('0.100.0 later goes into the same channel 0.100; channel 0.99 is kept', (t) => {
  const prev = JSON.parse(JSON.stringify(PREV))
  prev.latestMajor = '0.100'
  prev.channels['0.100'] = { latest: '0.99.2', components: [] }
  const { dir, status, stderr } = buildPatch(t, '0.100.0', prev)
  assert.equal(status, 0, stderr)
  const m = JSON.parse(fs.readFileSync(path.join(dir, 'patch/manifest.json')))
  assert.equal(m.latestMajor, '0.100')
  assert.equal(m.channels['0.100'].latest, '0.100.0')
  assert.equal(m.channels['0.99'].latest, '0.99.1')
})

test('finalize refuses a 0.99.2 manifest in the old shape (channel 0.99 at 0.99.2)', async (t) => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-release-channel-'))
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }))
  fs.mkdirSync(path.join(dir, 'patch'))
  const bytes = Buffer.from(JSON.stringify({ schema: 1, latestMajor: '0.100', channels: { '0.99': { latest: '0.99.2', components: [] }, '0.100': { latest: '0.99.2', components: [] } } }))
  fs.writeFileSync(path.join(dir, 'patch/manifest.json'), bytes)
  fs.writeFileSync(path.join(dir, 'patch/manifest.json.sig'), crypto.sign(null, bytes, privateKey).toString('base64'))
  fs.writeFileSync(path.join(dir, 'AI WorkDeck-0.99.2-arm64.dmg'), 'dmg')
  fs.writeFileSync(path.join(dir, 'AI WorkDeck Setup 0.99.2.exe'), 'exe')
  await assert.rejects(finalize(dir, '0.99.2', keyPem), /channels\["0\.99"\]\.latest is 0\.99\.2/)
  assert.ok(!fs.existsSync(path.join(dir, 'patch/manifest-cn.json')), 'nothing written')
})

test('fullInstallerBefore: an unregistered 0.99.x above 0.99.2 names 0.99.2, everything else names nothing', () => {
  assert.equal(fullInstallerBefore('0.99.3'), '0.99.2')
  assert.equal(fullInstallerBefore('0.99.10'), '0.99.2')
  for (const v of ['0.99.0', '0.99.1', '0.99.2', '0.100.0', '0.100.1', '0.98.5', 'nope']) assert.equal(fullInstallerBefore(v), null, v)
  const r = spawnSync(process.execPath, [path.join(__dirname, '../scripts/release-channel.js'), 'after-full', '0.99.3'], { encoding: 'utf8' })
  assert.equal(r.status, 0, r.stderr)
  assert.equal(r.stdout.trim(), '0.99.2')
  assert.equal(spawnSync(process.execPath, [path.join(__dirname, '../scripts/release-channel.js'), 'after-full', '0.99.1']).status, 1)
})
