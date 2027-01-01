// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Clean Enterprise Build（dev-board#1941）：一个开关把第三方 AGPL/GPL 的 Python 侧车拿掉。
const test = require('node:test')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')

const profile = require('../main/services/build-profile.js')
const backend = require('../main/services/backend-service.js')
const { createPptxDescriptor } = require('../main/services/pptx-service.js')
const { createKokoroDescriptor } = require('../main/services/kokoro-service.js')
const { createMineruDescriptor } = require('../main/services/mineru-service.js')
const { createAsrDescriptor } = require('../main/services/asr-service.js')
const { assertServiceIncluded } = require('../scripts/prepare-python-service.js')
const { brand } = require('../main/brand')
const { packagedBrand } = require('../electron-builder.config.cjs')
const { loadBrand } = require('../../brand/tools/lib/brand.cjs')
const { createUpdateService } = require('../main/services/update-service.js')

// stamp: the profile the packaged brand.json carries; env: AWD_BUILD_PROFILE of a source run
function withProfile({ env, stamp = 'standard', features = {}, update }, fn) {
  const savedEnv = process.env.AWD_BUILD_PROFILE
  const saved = { features: brand.features, update: brand.update }
  if (env === undefined) delete process.env.AWD_BUILD_PROFILE; else process.env.AWD_BUILD_PROFILE = env
  Object.assign(brand, { features: { ...brand.features, buildProfile: stamp, ...features } }, update && { update })
  try { return fn() } finally {
    if (savedEnv === undefined) delete process.env.AWD_BUILD_PROFILE; else process.env.AWD_BUILD_PROFILE = savedEnv
    Object.assign(brand, saved)
  }
}

const ctx = (packaged) => ({ packaged, ports: { backend: 5269 }, resourcesPath: '/nonexistent/res', projectRoot: '/nonexistent/src' })

test('the excluded set is the one the licence policy gives the clean profile', () => {
  const policy = JSON.parse(fs.readFileSync(path.join(__dirname, '../../legal/licence-policy.json'), 'utf8'))
  assert.deepEqual([...profile.CLEAN_EXCLUDED_SERVICES].sort(), [...policy.profiles.clean.excludeServices].sort())
})

test('standard by default', () => {
  assert.equal(brand.features.buildProfile, 'standard')
  withProfile({}, () => {
    assert.equal(profile.profileName(), 'standard')
    assert.equal(profile.isServiceExcluded('pptx-service'), false)
  })
})

test('a clean installer cannot be flipped back by the environment; a source run can ask for clean', () => {
  withProfile({ stamp: 'clean', env: 'standard' }, () => assert.equal(profile.isClean(), true))
  withProfile({ env: 'CLEAN' }, () => assert.equal(profile.isClean(), true))
})

test('clean excludes pptx-service and kokoro-service only', () => {
  withProfile({ stamp: 'clean' }, () => {
    for (const s of ['pptx-service', 'kokoro-service']) assert.equal(profile.isServiceExcluded(s), true, s)
    for (const s of ['mineru-service', 'asr-service', 'backend']) assert.equal(profile.isServiceExcluded(s), false, s)
  })
})

test('a brand can leave out more services than the profile does', () => {
  withProfile({ features: { excludeServices: ['mineru-service', 'asr-service'] } }, () => {
    assert.deepEqual(['pptx-service', 'kokoro-service', 'mineru-service', 'asr-service'].filter(profile.isServiceExcluded), ['mineru-service', 'asr-service'])
    assert.equal(createAsrDescriptor().enabled(ctx(false)), false)
    assert.equal(createMineruDescriptor({ isInstalled: () => true }).enabled(ctx(false)), false)
  })
})

test('service descriptors refuse to start excluded services even when their pack is on disk', () => {
  const models = { isInstalled: () => true }
  withProfile({}, () => {
    assert.equal(createPptxDescriptor().enabled(ctx(false)), true, 'dev run keeps the standard behaviour')
    assert.equal(createKokoroDescriptor(models).enabled(ctx(false)), true)
  })
  withProfile({ stamp: 'clean' }, () => {
    assert.equal(createPptxDescriptor().enabled(ctx(false)), false)
    assert.equal(createKokoroDescriptor(models).enabled(ctx(false)), false)
    assert.equal(createAsrDescriptor().enabled(ctx(false)), true, 'asr-service stays in the clean build')
  })
})

test('the backend learns the profile from the shell, packaged or not', () => {
  withProfile({}, () => assert.equal(backend.spawnEnv(ctx(true)).AWD_BUILD_PROFILE, 'standard'))
  withProfile({ stamp: 'clean' }, () => {
    assert.equal(backend.spawnEnv(ctx(true)).AWD_BUILD_PROFILE, 'clean')
  })
  withProfile({ stamp: 'clean', env: 'standard' }, () => {
    assert.equal(backend.spawnEnv(ctx(true)).AWD_BUILD_PROFILE, 'clean', 'a leftover env value cannot override the stamp')
  })
})

test('prepare-python-service refuses an excluded service under AWD_BUILD_PROFILE=clean', () => {
  assert.throws(() => assertServiceIncluded('pptx-service', { AWD_BUILD_PROFILE: 'clean' }), /not part of the clean build profile/)
  assert.throws(() => assertServiceIncluded('kokoro-service', { AWD_BUILD_PROFILE: 'Clean' }), /kokoro-service/)
  assert.doesNotThrow(() => assertServiceIncluded('mineru-service', { AWD_BUILD_PROFILE: 'clean' }))
  assert.doesNotThrow(() => assertServiceIncluded('pptx-service', {}))
})

test('the CLI exits non-zero for pptx-service in the clean profile', () => {
  const { spawnSync } = require('node:child_process')
  const r = spawnSync(process.execPath, [path.join(__dirname, '../scripts/prepare-python-service.js'),
    '--service', 'pptx-service', '--requirements', '/nonexistent', '--out', '/nonexistent-out'],
  { env: { ...process.env, AWD_BUILD_PROFILE: 'clean' }, encoding: 'utf8' })
  assert.equal(r.status, 1)
  assert.match(r.stderr, /not part of the clean build profile/)
})

test('desktop-build.yml: a manual run can ask for the clean profile; the builder config and the jar follow it', () => {
  // Windows CI checks out CRLF
  const wf = fs.readFileSync(path.join(__dirname, '../../.github/workflows/desktop-build.yml'), 'utf8').replace(/\r\n/g, '\n')
  assert.match(wf, /build_profile:[\s\S]*options: \[standard, clean\]/)
  assert.match(wf, /^env:\n  BUILD_PROFILE: \$\{\{ inputs\.build_profile \|\| 'standard' \}\}/m)
  const builder = wf.split('\n').filter(l => /\belectron-builder(\/cli\.js)? --/.test(l) && !l.trim().startsWith('#'))
  assert.ok(builder.length >= 3)
  assert.deepEqual(Object.keys(require('js-yaml').load(wf).env).sort(), ['BUILD_PROFILE', 'CLEAN_UPDATE_MANIFEST_URL', 'CLEAN_UPDATE_PUBKEY'], 'job-wide, so every electron-builder step has them')
  const mvn = wf.split('\n').filter(l => /mvn -B -q .*backend\/pom\.xml package/.test(l))
  assert.equal(mvn.length, 2)
  for (const l of mvn) assert.match(l, /mvn -B -q \$CLEAN_FLAG /, l.trim())
  assert.equal((wf.match(/CLEAN_FLAG=-Dawd\.clean=true/g) || []).length, 2)
  // The stamp input must not be named like the variable the app reads: the unit-test steps of the same job would then run in the clean profile (run 47379270516)
  assert.ok(!/AWD_BUILD_PROFILE/.test(wf))
})

// A3 (d), dev-board#1941: a clean package updates only from its own feed, never from the feed of the standard edition.
test('packaged brand.json: a clean build gets its own feed and key, or no feed at all', () => {
  const loaded = loadBrand({ env: {} })
  const url = 'https://www.aiworkdeck.com/update/desktop-clean/manifest.json'
  assert.equal(packagedBrand(loaded, { BUILD_PROFILE: 'standard', CLEAN_UPDATE_MANIFEST_URL: url }).update, loaded.brand.update, 'means nothing to a standard build')
  for (const env of [{ BUILD_PROFILE: 'clean' }, { AWD_BUILD_PROFILE: 'clean' }, { BUILD_PROFILE: 'clean', CLEAN_UPDATE_MANIFEST_URL: 'http://insecure.example/manifest.json' }]) {
    const packaged = packagedBrand(loaded, env)
    assert.equal(packaged.features.buildProfile, 'clean')
    assert.deepEqual(packaged.update, { enabled: false }, JSON.stringify(env))
  }
  const packaged = packagedBrand(loaded, { BUILD_PROFILE: 'clean', CLEAN_UPDATE_MANIFEST_URL: url, CLEAN_UPDATE_PUBKEY: 'AAAA' })
  assert.deepEqual(packaged.update.manifestUrls, { default: [url] })
  assert.match(packaged.keys.update, /^-----BEGIN PUBLIC KEY-----\nAAAA\n/)
  assert.equal(packaged.keys.updateNext, null, 'a feed with a key of its own is not signed by our spare key either')
  assert.deepEqual(packagedBrand(loaded, { BUILD_PROFILE: 'clean', CLEAN_UPDATE_MANIFEST_URL: url }).keys, packagedBrand(loaded, {}).keys)
  const cleanBrand = { ...loaded, brand: { ...loaded.brand, features: { ...loaded.brand.features, buildProfile: 'clean' } } }
  assert.equal(packagedBrand(cleanBrand, { BUILD_PROFILE: 'clean' }).update, loaded.brand.update, 'the feed of a clean brand already serves clean packages')
})

test('a clean build never updates itself from the public feed (it would bring the excluded sidecars back)', async () => {
  const os = require('node:os')
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-clean-upd-'))
  fs.writeFileSync(path.join(dir, 'site.json'), JSON.stringify({ site: 'cn', chosenBy: 'user' }))
  const savedUrl = process.env.CHECKBA_UPDATE_MANIFEST_URL
  delete process.env.CHECKBA_UPDATE_MANIFEST_URL
  try {
    const ctxFor = () => ({ packaged: true, dataDir: dir, appVersion: '0.92.1', env: {} })
    withProfile({ stamp: 'clean', update: { enabled: false } }, () => {
      const svc = createUpdateService(ctxFor(), {})
      assert.equal(svc.getState().disabled, true)
    })
    withProfile({ env: 'clean' }, () => {
      const svc = createUpdateService(ctxFor(), {})
      assert.equal(svc.getState().disabled, true, 'a source run in the clean profile')
    })
    withProfile({}, () => {
      const svc = createUpdateService(ctxFor(), {})
      assert.notEqual(svc.getState().disabled, true, 'standard builds keep updating')
    })
    withProfile({ stamp: 'clean', update: { enabled: false } }, () => {
      const svc = createUpdateService({ ...ctxFor(), env: { CHECKBA_UPDATE_MANIFEST_URL: 'https://updates.example.invalid/manifest.json' } }, {})
      assert.notEqual(svc.getState().disabled, true, 'an enterprise feed set explicitly is honoured')
    })
  } finally {
    if (savedUrl !== undefined) process.env.CHECKBA_UPDATE_MANIFEST_URL = savedUrl
  }
})

test('the backend gets the mineru-service address (local scanned OCR does not go through pptx-service in the clean build)', () => {
  const c = { ...ctx(true), ports: { backend: 5269, 'mineru-service': 41234 } }
  withProfile({ stamp: 'clean' }, () => assert.equal(backend.spawnEnv(c).EXTERNAL_MINERU_SERVICE_BASE_URL, 'http://127.0.0.1:41234'))
  withProfile({}, () => assert.equal(backend.spawnEnv(c).EXTERNAL_MINERU_SERVICE_BASE_URL, 'http://127.0.0.1:41234'))
  assert.equal(backend.spawnEnv(ctx(true)).EXTERNAL_MINERU_SERVICE_BASE_URL, undefined)
})

test('clean: spellcheck dictionaries never download from the public CDN, in every session (dev-board#2225)', async () => {
  const { EventEmitter } = require('node:events')
  const fakeApp = () => { const a = new EventEmitter(); a.whenReady = () => new Promise(() => {}); return a }
  const fakeSession = () => ({ urls: [], setSpellCheckerDictionaryDownloadURL(u) { this.urls.push(u) } })

  const std = fakeApp()
  assert.equal(withProfile({ env: undefined }, () => profile.guardSpellcheckDictionaryDownloads(std)), false)
  assert.equal(std.listenerCount('session-created'), 0, 'standard build keeps Chromium defaults')

  const clean = fakeApp()
  assert.equal(withProfile({ env: undefined, stamp: 'clean' }, () => profile.guardSpellcheckDictionaryDownloads(clean)), true)
  const browserPanel = fakeSession()
  clean.emit('session-created', browserPanel)
  assert.deepEqual(browserPanel.urls, [profile.CLEAN_SPELLCHECK_DICTIONARY_URL])
  assert.match(profile.CLEAN_SPELLCHECK_DICTIONARY_URL, /^http:\/\/127\.0\.0\.1:\d+\/$/, 'loopback only, never a public host')
  // a session without the API (macOS uses the system checker) does not break startup
  assert.doesNotThrow(() => clean.emit('session-created', {}))
})

test('main.js installs the spellcheck guard before app ready', () => {
  const main = fs.readFileSync(path.join(__dirname, '../main/main.js'), 'utf8')
  const guard = main.indexOf('guardSpellcheckDictionaryDownloads(app)')
  assert.ok(guard > 0, 'main.js calls the guard')
  assert.ok(guard < main.indexOf('\napp.whenReady().then('), 'before the first whenReady, so no session is created first')
})
