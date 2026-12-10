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
const { createAsrDescriptor } = require('../main/services/asr-service.js')
const { assertServiceIncluded } = require('../scripts/prepare-python-service.js')
const pkg = require('../package.json')
const { createUpdateService } = require('../main/services/update-service.js')

function withProfile({ env, stamp }, fn) {
  const savedEnv = process.env.AWD_BUILD_PROFILE
  const savedStamp = pkg.awdBuildProfile
  if (env === undefined) delete process.env.AWD_BUILD_PROFILE; else process.env.AWD_BUILD_PROFILE = env
  if (stamp === undefined) delete pkg.awdBuildProfile; else pkg.awdBuildProfile = stamp
  try { return fn() } finally {
    if (savedEnv === undefined) delete process.env.AWD_BUILD_PROFILE; else process.env.AWD_BUILD_PROFILE = savedEnv
    if (savedStamp === undefined) delete pkg.awdBuildProfile; else pkg.awdBuildProfile = savedStamp
  }
}

const ctx = (packaged) => ({ packaged, ports: { backend: 5269 }, resourcesPath: '/nonexistent/res', projectRoot: '/nonexistent/src' })

test('the excluded set is the one the licence policy gives the clean profile', () => {
  const policy = JSON.parse(fs.readFileSync(path.join(__dirname, '../../legal/licence-policy.json'), 'utf8'))
  assert.deepEqual([...profile.CLEAN_EXCLUDED_SERVICES].sort(), [...policy.profiles.clean.excludeServices].sort())
})

test('standard by default; the source tree never carries the stamp', () => {
  assert.equal(pkg.awdBuildProfile, undefined)
  withProfile({}, () => {
    assert.equal(profile.profileName(), 'standard')
    assert.equal(profile.isServiceExcluded('pptx-service'), false)
  })
})

test('the package stamp wins over the environment: a clean installer cannot be flipped back', () => {
  withProfile({ stamp: 'clean', env: 'standard' }, () => assert.equal(profile.isClean(), true))
  withProfile({ stamp: undefined, env: 'CLEAN' }, () => assert.equal(profile.isClean(), true))
})

test('clean excludes pptx-service and kokoro-service only', () => {
  withProfile({ stamp: 'clean' }, () => {
    for (const s of ['pptx-service', 'kokoro-service']) assert.equal(profile.isServiceExcluded(s), true, s)
    for (const s of ['mineru-service', 'asr-service', 'backend']) assert.equal(profile.isServiceExcluded(s), false, s)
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

test('desktop-build.yml: a manual run can ask for the clean profile and stamps the installer and the jar', () => {
  // Windows CI checks out CRLF
  const wf = fs.readFileSync(path.join(__dirname, '../../.github/workflows/desktop-build.yml'), 'utf8').replace(/\r\n/g, '\n')
  assert.match(wf, /build_profile:[\s\S]*options: \[standard, clean\]/)
  assert.match(wf, /^env:\n  BUILD_PROFILE: \$\{\{ inputs\.build_profile \|\| 'standard' \}\}/m)
  const builder = wf.split('\n').filter(l => /npx electron-builder\b/.test(l) && !l.trim().startsWith('#'))
  assert.ok(builder.length >= 3)
  for (const l of builder) assert.match(l, /-c\.extraMetadata\.awdBuildProfile=(\$\{BUILD_PROFILE:-standard\}|\$env:BUILD_PROFILE)/, l.trim())
  const mvn = wf.split('\n').filter(l => /mvn -B -q .*backend\/pom\.xml package/.test(l))
  assert.equal(mvn.length, 2)
  for (const l of mvn) assert.match(l, /mvn -B -q \$CLEAN_FLAG /, l.trim())
  assert.equal((wf.match(/CLEAN_FLAG=-Dawd\.clean=true/g) || []).length, 2)
  // The stamp input must not be named like the variable the app reads: the unit-test steps of the same job would then run in the clean profile (run 47379270516)
  assert.ok(!/AWD_BUILD_PROFILE/.test(wf))
})

test('a clean build never updates itself from the public feed (it would bring the excluded sidecars back)', async () => {
  const os = require('node:os')
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-clean-upd-'))
  fs.writeFileSync(path.join(dir, 'site.json'), JSON.stringify({ site: 'cn', chosenBy: 'user' }))
  const savedUrl = process.env.CHECKBA_UPDATE_MANIFEST_URL
  delete process.env.CHECKBA_UPDATE_MANIFEST_URL
  try {
    const ctxFor = () => ({ packaged: true, dataDir: dir, appVersion: '0.92.1', env: {} })
    withProfile({ stamp: 'clean' }, () => {
      const svc = createUpdateService(ctxFor(), {})
      assert.equal(svc.getState().disabled, true)
    })
    withProfile({}, () => {
      const svc = createUpdateService(ctxFor(), {})
      assert.notEqual(svc.getState().disabled, true, 'standard builds keep updating')
    })
    withProfile({ stamp: 'clean' }, () => {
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
  assert.equal(withProfile({ env: undefined, stamp: undefined }, () => profile.guardSpellcheckDictionaryDownloads(std)), false)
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
