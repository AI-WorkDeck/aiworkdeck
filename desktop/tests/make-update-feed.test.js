// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// From build results to an installed app of another brand that updates itself from the folder on the server.
const test = require('node:test')
const assert = require('node:assert/strict')
const { spawnSync, execFileSync, spawn } = require('node:child_process')
const crypto = require('node:crypto')
const fs = require('node:fs')
const http = require('node:http')
const os = require('node:os')
const path = require('node:path')
const zlib = require('node:zlib')

const { writeFrontend } = require('../../frontend/tests/build/vue-shared-fixture.cjs')

const DESKTOP = path.join(__dirname, '..')
const VERSION = '0.98.0-acme.2'

const asar = require('@electron/asar')
const BASE = 'https://www.acmedesk.example/update/desktop/'
const installerName = (platform, version) => (platform === 'mac-arm64' ? `Acme-Desk-${version}-arm64.dmg` : `Acme-Desk-Setup-${version}.exe`)
const sha = (file) => crypto.createHash('sha256').update(fs.readFileSync(file)).digest('hex')

/** A jar as two builds make it: the same entries, other times. */
function jar(entries, time = Math.floor(Math.random() * 40000)) {
  const [files, directory] = [[], []]
  let at = 0
  for (const [name, text] of Object.entries(entries)) {
    const [n, data] = [Buffer.from(name), Buffer.from(text)]
    const common = Buffer.alloc(26)
    common.writeUInt16LE(20, 0)
    common.writeUInt16LE(time, 6)
    common.writeUInt32LE(zlib.crc32(data), 10)
    for (const o of [14, 18]) common.writeUInt32LE(data.length, o)
    common.writeUInt16LE(n.length, 22)
    const tail = Buffer.alloc(14)
    tail.writeUInt32LE(at, 10)
    files.push(Buffer.from('PK\x03\x04'), common, n, data)
    directory.push(Buffer.from('PK\x01\x02\x14\0'), common, tail, n)
    at += 30 + n.length + data.length
  }
  const end = Buffer.alloc(18)
  for (const o of [4, 6]) end.writeUInt16LE(Object.keys(entries).length, o)
  end.writeUInt32LE(Buffer.concat(directory).length, 8)
  end.writeUInt32LE(at, 12)
  return Buffer.concat([...files, ...directory, Buffer.from('PK\x05\x06'), end])
}
const javaClass = (text) => Buffer.concat([Buffer.from('cafebabe00000041', 'hex'), Buffer.from(text)])
const signedProgram = () => Buffer.concat([Buffer.from('cffaedfe', 'hex'), crypto.randomBytes(20)])

/** A brand folder with a key of its own, and results of both platforms as build-app.sh leaves them. */
async function workshop(t, { features = {} } = {}) {
  const root = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'awd-feed-')))
  t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const key = crypto.generateKeyPairSync('ed25519')
  const brandDir = path.join(root, 'brand')
  fs.cpSync(path.join(DESKTOP, '../brand/fixtures/acme'), brandDir, { recursive: true })
  fs.writeFileSync(path.join(brandDir, 'keys/update.pub.pem'), key.publicKey.export({ type: 'spki', format: 'pem' }))
  const brandFile = path.join(brandDir, 'brand.json')
  const brandJson = JSON.parse(fs.readFileSync(brandFile, 'utf8'))
  fs.writeFileSync(brandFile, JSON.stringify({ ...brandJson, features: { ...brandJson.features, ...features } }))
  const env = { ...process.env, AWD_BRAND_DIR: brandDir, UPDATE_SIGNING_KEY: key.privateKey.export({ type: 'pkcs8', format: 'pem' }) }
  for (const k of ['CHECKBA_UPDATE_MANIFEST_URL', 'BUILD_PROFILE', 'AWD_BUILD_PROFILE']) delete env[k]

  /** One platform's results with a real app.asar, described by build-record.mjs. */
  async function build(platform, version, { into = 'results', shell = 'shell', jar: appJar = 'new jar', marker = 'true', source = 'c1', files = {}, installer = true, before = () => {} } = {}) {
    const mac = platform === 'mac-arm64'
    const dir = path.join(root, into, `${platform}-${version}`)
    const resources = path.join(dir, mac ? 'mac-arm64/Acme Desk.app/Contents/Resources' : 'win-unpacked/resources')
    const src = fs.mkdtempSync(path.join(root, 'src-'))
    fs.mkdirSync(path.join(src, 'main'), { recursive: true })
    fs.mkdirSync(resources, { recursive: true })
    fs.writeFileSync(path.join(src, 'main/main.js'), shell)
    const packageJson = JSON.stringify({ name: 'acmedesk-desktop', version, ...(marker && { awdReleaseBuild: marker }) })
    fs.writeFileSync(path.join(src, 'package.json'), packageJson)
    // createPackage() lists files with glob, which the overrides in package.json make unusable for it
    await asar.createPackageFromFiles(src, path.join(resources, 'app.asar'), ['main', 'main/main.js', 'package.json'].map((f) => path.join(src, f)))
    // It returns before its last bytes are on disk
    while (!fs.readFileSync(path.join(resources, 'app.asar')).includes(packageJson)) await new Promise((resolve) => setTimeout(resolve, 5))
    execFileSync(process.execPath, ['-e', "const c=require('./electron-builder.config.cjs'),{loadBrand}=require('../brand/tools/lib/brand.cjs');require('fs').writeFileSync(process.argv[1],JSON.stringify(c.packagedBrand(loadBrand())))", path.join(resources, 'brand.json')], { cwd: DESKTOP, env })
    // What the installed app holds besides the shell: the first group travels in an update, the second does not
    for (const [name, text] of Object.entries({
      'backend/app.jar': appJar, 'frontend/dist/build/h5/index.html': 'new page', 'frontend/dist/zetaoffice/editor.html': 'editor',
      'backend/lib/poi-5.jar': jar({ 'a/A.class': javaClass('a'), 'lib/a.dylib': signedProgram(), 'inner.zip': jar({ 'b.txt': 'b' }) }),
      'backend/lib/plugin-api-1.4.0.jar': jar({ 'p/Files.class': javaClass('v1'), 'META-INF/MANIFEST.MF': 'm' }),
      'jre/release': '21', 'python/lib/site.py': 'py', 'official-plugins/search/manifest.json': '{}', 'mcp-stdio-bridge/bridge.mjs': 'bridge', 'frontend/dist/zetaoffice/cjk.ttc': 'font',
      'frontend/dist/zetaoffice/lowa/soffice.wasm': 'engine', 'skills/a/skill.yml': 'skill', ...files,
    })) {
      fs.mkdirSync(path.dirname(path.join(resources, name)), { recursive: true })
      fs.writeFileSync(path.join(resources, name), text)
    }
    if (installer) fs.writeFileSync(path.join(dir, installerName(platform, version)), `${platform} ${version}`)
    before(dir)
    const parts = fs.mkdtempSync(path.join(root, 'parts-'))
    for (const d of ['h5', 'zetaoffice']) fs.mkdirSync(path.join(parts, d), { recursive: true })
    fs.writeFileSync(path.join(parts, 'app.jar'), appJar)
    writeFrontend(path.join(parts, 'h5'))
    fs.writeFileSync(path.join(parts, 'zetaoffice/editor.html'), 'editor')
    execFileSync('tar', ['-czf', path.join(dir, 'update-parts.tar.gz'), '-C', parts, 'app.jar', 'h5', 'zetaoffice'])
    const { buildRecord } = await import('../scripts/build-record.mjs')
    fs.writeFileSync(path.join(dir, `build-${platform}.json`), JSON.stringify(buildRecord(dir, platform, { engine: 'https://engine.example/r1/', source, brandDir })))
    return dir
  }
  const both = async (version, options) => { for (const p of ['mac-arm64', 'win-x64']) await build(p, version, options) }
  const make = (version, out, { results = 'results', args = ['--first'], env: more = {} } = {}) =>
    spawnSync(process.execPath, [path.join(DESKTOP, 'scripts/make-update-feed.mjs'), path.join(root, results), version, path.join(root, out), ...args], { env: { ...env, ...more }, encoding: 'utf8' })
  return { root, env, build, both, make, manifest: (out) => JSON.parse(fs.readFileSync(path.join(root, out, 'manifest.json'), 'utf8')) }
}

/** The update service of an installed app; a local server stands in for the brand's host. */
async function checkForUpdate(t, { root, env }, out, appVersion, [platform, arch] = ['darwin', 'arm64']) {
  const served = path.resolve(root, out)
  const server = http.createServer((req, res) => {
    const file = path.resolve(served, `.${decodeURIComponent(req.url)}`)
    if (!file.startsWith(served + path.sep) || !fs.existsSync(file)) { res.writeHead(404).end(); return }
    res.end(fs.readFileSync(file))
  })
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve))
  t.after(() => server.close())
  const data = fs.mkdtempSync(path.join(root, 'data-'))
  fs.writeFileSync(path.join(data, 'site.json'), '{"site":"cn"}')
  const script = `
    const https = require('https'), http = require('http'), { spawnSync } = require('child_process')
    https.get = (u, o, cb) => { if (!String(u).startsWith('${BASE}')) throw new Error('foreign address ' + u); return http.get(String(u).replace('${BASE}', 'http://127.0.0.1:${server.address().port}/'), o, cb) }
    const { createUpdateService } = require('./main/services/update-service')
    const overlay = require('./main/services/overlay')
    const ctx = { packaged: true, dataDir: ${JSON.stringify(data)}, appVersion: '${appVersion}', platform: '${platform}', arch: '${arch}', env: {}, argv: [] }
    const extractTar = async (a, d) => { if (spawnSync('tar', ['-xzf', a, '-C', d]).status) throw new Error('tar') }
    createUpdateService(ctx, { extractTar, fetchRetryDelaysMs: [] }).check({ interactive: true }).then((s) => { const dir = overlay.componentDir(ctx, 'backend-app'); console.log(JSON.stringify({ phase: s.phase, error: s.error, major: s.majorAvailable && s.majorAvailable.major, version: s.effectiveVersion, jar: dir && require('fs').readFileSync(dir + '/app.jar', 'utf8') })) })`
  return JSON.parse(await new Promise((resolve, reject) => {
    const child = spawn(process.execPath, ['-e', script], { cwd: DESKTOP, env, stdio: ['ignore', 'pipe', 'inherit'] })
    let all = ''
    child.stdout.on('data', (d) => { all += d })
    child.on('error', reject)
    child.on('close', () => resolve(all))
  }))
}

const changeJson = (file, change) => { const json = JSON.parse(fs.readFileSync(file, 'utf8')); change(json); fs.writeFileSync(file, JSON.stringify(json)) }
const unix = { skip: process.platform === 'win32' }

test('a licensee makes its update folder, and an older app of the brand takes the update from it', unix, async (t) => {
  const w = await workshop(t)
  const mac = await w.build('mac-arm64', VERSION)
  assert.match(w.make(VERSION, 'www').stderr, /no build record of win-x64/)
  const win = await w.build('win-x64', VERSION)
  const other = crypto.generateKeyPairSync('ed25519').privateKey.export({ type: 'pkcs8', format: 'pem' })
  assert.match(w.make(VERSION, 'www', { env: { UPDATE_SIGNING_KEY: other } }).stderr, /does not belong to update\.publicKey/)
  const made = w.make(VERSION, 'www')
  assert.equal(made.status, 0, made.stderr)
  assert.match(made.stdout, /ready for https:\/\/www\.acmedesk\.example\/update\/desktop\//)
  const files = [path.join(mac, installerName('mac-arm64', VERSION)), path.join(win, installerName('win-x64', VERSION))]
  assert.deepEqual(JSON.parse(fs.readFileSync(path.join(w.root, 'www/installers/latest.json'), 'utf8')), { tag: `v${VERSION}`,
    assets: files.map((f) => ({ name: path.basename(f).replaceAll(' ', '.'), size: fs.statSync(f).size })) })

  // Every address in the signed manifest is a file in the folder, with the bytes it promises
  const manifest = w.manifest('www')
  assert.equal(manifest.brand, 'acme')
  assert.equal(manifest.profile, undefined, 'a standard manifest keeps the format every client knows')
  const { components, installers } = manifest.channels['0.98']
  const offered = [...components, ...Object.values(installers)]
  assert.equal(offered.length, 5)
  for (const { urls, sha256 } of offered) {
    assert.equal(urls.length, 1)
    assert.ok(urls[0].startsWith(BASE), urls[0])
    assert.equal(sha(path.join(w.root, 'www', decodeURIComponent(urls[0].slice(BASE.length)))), sha256)
  }
  assert.deepEqual(await checkForUpdate(t, w, 'www', '0.98.0-acme.1'), { phase: 'ready', error: null, major: null, version: VERSION, jar: 'new jar' })
})

// Blind walk: macOS runners were not to be had
test('a release for one system: the other one gets no update, and gets one again when a release has both', unix, async (t) => {
  const w = await workshop(t)
  const [MAC, WIN] = [['darwin', 'arm64'], ['win32', 'x64']]
  const nothing = { phase: 'idle', error: null, major: null, version: '0.98.0-acme.0', jar: null }
  await w.build('win-x64', '0.98.0-acme.1', { into: 'r1' })
  const hint = w.make('0.98.0-acme.1', 'o1', { results: 'r1' })
  assert.match(hint.stderr, /no build record of mac-arm64.*--platforms win-x64\. Users of mac-arm64 then get no update/)
  assert.match(w.make('0.98.0-acme.1', 'o1', { results: 'r1', args: ['--first', '--platforms', 'linux'] }).stderr, /--platforms takes mac-arm64 or win-x64/)
  const only = w.make('0.98.0-acme.1', 'o1', { results: 'r1', args: ['--first', '--platforms', 'win-x64'] })
  assert.equal(only.status, 0, only.stderr)
  assert.match(only.stdout, /NOTE: this release is not for mac-arm64\. Mac users get no update/)
  assert.deepEqual(Object.keys(w.manifest('o1').channels['0.98'].installers), ['win32'])
  assert.deepEqual(JSON.parse(fs.readFileSync(path.join(w.root, 'o1/installers/latest.json'), 'utf8')).assets.map((a) => a.name), [installerName('win-x64', '0.98.0-acme.1')])
  assert.deepEqual(await checkForUpdate(t, w, 'o1', '0.98.0-acme.0', MAC), nothing)
  assert.equal((await checkForUpdate(t, w, 'o1', '0.98.0-acme.0', WIN)).version, '0.98.0-acme.1')
  assert.deepEqual(await checkForUpdate(t, w, 'o1', '0.97.0-acme.1', MAC), { ...nothing, version: '0.97.0-acme.1' }, 'no hint at a higher X.Y without an installer for it')
  assert.equal((await checkForUpdate(t, w, 'o1', '0.97.0-acme.1', WIN)).major, '0.98.0-acme.1')

  const next = async (n, platforms, options = {}) => {
    for (const p of platforms) await w.build(p, `0.98.0-acme.${n}`, { into: `r${n}`, jar: `jar ${n}`, ...options })
    return w.make(`0.98.0-acme.${n}`, `o${n}`, { results: `r${n}`, args: ['--online', path.join(w.root, `o${Math.min(n, 4) - 1}/manifest.json`), ...(platforms.length === 1 ? ['--platforms', platforms[0]] : [])] })
  }
  const together = await next(2, ['mac-arm64', 'win-x64'])
  assert.equal(together.status, 0, together.stderr)
  fs.cpSync(path.join(w.root, 'o1/assets'), path.join(w.root, 'o2/assets'), { recursive: true }) // the server keeps them
  assert.equal((await checkForUpdate(t, w, 'o2', '0.98.0-acme.0', MAC)).jar, 'jar 2')
  // Left out once more: what the installed Mac apps have is kept and compared with the release after it
  assert.equal((await next(3, ['win-x64'])).status, 0)
  assert.deepEqual(w.manifest('o3').channels['0.98'].installed['mac-arm64'], w.manifest('o2').channels['0.98'].installed['mac-arm64'])
  assert.match((await next(4, ['mac-arm64', 'win-x64'], { files: { 'skills/a/skill.yml': 'changed' } })).stderr, /Installed mac-arm64 apps of 0\.98 would not get .*skills/)
  assert.equal((await next(5, ['mac-arm64', 'win-x64'])).status, 0)
})

test('the default brand is never published for one system only', () => {
  const env = { ...process.env }
  delete env.AWD_BRAND_DIR
  const r = spawnSync(process.execPath, [path.join(DESKTOP, 'scripts/make-update-feed.mjs'), 'x', '0.99.0', 'y', '--platforms', 'win-x64'], { env, encoding: 'utf8' })
  assert.notEqual(r.status, 0)
  assert.match(r.stderr, /AI WorkDeck needs both platforms/)
})

test('the record names the engine, not the server or folder it came from', async () => {
  const { engineName } = await import('../scripts/build-record.mjs')
  for (const base of ['https://www.aiworkdeck.com/lowa-engine/24.2.8-zh-r16/', 'https://files.example/e/24.2.8-zh-r16', 'file:///D:/my%20engine/24.2.8-zh-r16']) assert.equal(engineName(base), '24.2.8-zh-r16')
  assert.equal(engineName(undefined), undefined)
})

// Review 4
test('a clean edition writes its profile into the feed, and its app takes the update', unix, async (t) => {
  const w = await workshop(t, { features: { buildProfile: 'clean' } })
  await w.build('mac-arm64', VERSION)
  await w.build('win-x64', VERSION)
  assert.equal(w.make(VERSION, 'www').status, 0)
  assert.equal(w.manifest('www').profile, 'clean')
  assert.deepEqual(await checkForUpdate(t, w, 'www', '0.98.0-acme.1'), { phase: 'ready', error: null, major: null, version: VERSION, jar: 'new jar' })
})

// Review 3
test('results of another version, or of two different builds, never become a feed', unix, async (t) => {
  const w = await workshop(t)
  await w.build('mac-arm64', '0.98.0-acme.10')
  await w.build('win-x64', '0.98.0-acme.10')
  const refused = (version, reason) => { const r = w.make(version, 'www'); assert.notEqual(r.status, 0); assert.match(r.stderr, reason); assert.ok(!fs.existsSync(path.join(w.root, 'www/manifest.json'))) }
  refused('0.98.0-acme.1', /no build record of mac-arm64 for 0\.98\.0-acme\.1.*0\.98\.0-acme\.10/)
  await w.build('mac-arm64', '0.98.0-acme.1')
  await w.build('win-x64', '0.98.0-acme.1', { source: 'c2' })
  refused('0.98.0-acme.1', /not from the same build: source/)
  const win = await w.build('win-x64', '0.98.0-acme.1')
  fs.writeFileSync(path.join(win, installerName('win-x64', '0.98.0-acme.1')), 'something else')
  refused('0.98.0-acme.1', /is not the file its build record describes/)
  await w.build('win-x64', '0.98.0-acme.1')
  const copy = path.join(w.root, 'results/copy')
  fs.cpSync(win, copy, { recursive: true })
  refused('0.98.0-acme.1', /2 build records of win-x64/)
  fs.rmSync(copy, { recursive: true })
  assert.equal(w.make('0.98.0-acme.1', 'www').status, 0)
  assert.match(w.manifest('www').channels['0.98'].installers.win32.urls[0], /0\.98\.0-acme\.1\.exe$/)
})

// Review 5
test('a development build is refused; the record reads the marker from the app itself', unix, async (t) => {
  const w = await workshop(t)
  await w.build('mac-arm64', VERSION, { marker: null })
  await w.build('win-x64', VERSION, { marker: null })
  assert.match(w.make(VERSION, 'www').stderr, /development build/)
})

// Review 2 and its recheck: every platform is compared with what its own installed apps have
test('a change that an update inside the app cannot carry needs a higher X.Y, on each platform', unix, async (t) => {
  const w = await workshop(t)
  await w.both('0.98.0-acme.1')
  assert.equal(w.make('0.98.0-acme.1', 'www').status, 0)
  const online = path.join(w.root, 'www/manifest.json')
  let n = 1
  const next = async (options, only) => {
    const version = `0.98.0-acme.${++n}`
    for (const p of ['mac-arm64', 'win-x64']) await w.build(p, version, { into: `r${n}`, ...(!only || only === p ? options : {}) })
    return w.make(version, `out${n}`, { results: `r${n}`, args: ['--online', online] })
  }
  const same = await next({ jar: 'newer jar', files: { 'frontend/dist/build/h5/index.html': 'newer page', 'frontend/dist/zetaoffice/editor.html': 'newer editor' } })
  assert.equal(same.status, 0, same.stderr)
  const refused = async (what, options, only) => {
    const r = await next(options, only)
    assert.notEqual(r.status, 0, what)
    assert.match(r.stderr, new RegExp(`Installed ${only || 'mac-arm64'} apps of 0\\.98 would not get .*${what}.*higher X\\.Y`))
    assert.ok(!fs.existsSync(path.join(w.root, `out${n}/manifest.json`)))
  }
  await refused('app.asar', { shell: 'changed shell' })
  await refused('app.asar', { shell: 'changed shell' }, 'win-x64')
  await refused('backend', { files: { 'backend/lib/new-1.jar': 'x' } }, 'win-x64')
  await refused('backend', { files: { 'backend/lib/plugin-api-1.4.0.jar': jar({ 'p/Files.class': javaClass('v2'), 'META-INF/MANIFEST.MF': 'm' }) } })
  await refused('backend', { files: { 'backend/lib/plugin-api-1.4.0.jar': jar({ 'p/Renamed.class': javaClass('v1'), 'META-INF/MANIFEST.MF': 'm' }) } })
  await refused('backend', { files: { 'backend/lib/poi-5.jar': jar({ 'a/A.class': javaClass('a'), 'lib/a.dylib': signedProgram(), 'inner.zip': jar({ 'b.txt': 'changed' }) }) } })
  await refused('mcp-stdio-bridge', { files: { 'mcp-stdio-bridge/bridge.mjs': 'changed' } })
  await refused('frontend', { files: { 'frontend/dist/zetaoffice/cjk-new.ttf': 'font' } })
  await refused('frontend', { files: { 'frontend/dist/zetaoffice/lowa/soffice.wasm': 'other engine' } }, 'win-x64')
  await refused('skills', { files: { 'skills/a/skill.yml': 'changed' } })
  await refused('something-new', { files: { 'something-new/file': 'x' } })
  await w.both('0.99.0-acme.1', { into: 'major', shell: 'changed shell' })
  assert.equal(w.make('0.99.0-acme.1', 'major-out', { results: 'major', args: ['--online', online] }).status, 0)
  // The brand in the shell counts as well
  changeJson(path.join(w.env.AWD_BRAND_DIR, 'palette.json'), (p) => { p.roles.light.border = '#123456' })
  await refused('brand.json', {})
})

test('a record that lacks a part of one platform is refused before anything is signed', unix, async (t) => {
  const w = await workshop(t)
  const refused = async (platform, change, reason) => {
    await w.both(VERSION)
    changeJson(path.join(w.root, `results/${platform}-${VERSION}/build-${platform}.json`), change)
    const r = w.make(VERSION, 'www')
    assert.notEqual(r.status, 0, String(reason))
    assert.match(r.stderr, reason)
    assert.ok(!fs.existsSync(path.join(w.root, 'www')))
  }
  await refused('win-x64', (r) => { r.installed = {} }, /win-x64 .*lacks .*Electron.*app\.asar.*backend.*jre.*python/)
  await refused('mac-arm64', (r) => { delete r.installed.jre }, /mac-arm64 .*lacks installed jre\./)
  await refused('win-x64', (r) => { r.installed.backend = 'x' }, /win-x64 .*lacks installed backend\./)
})

test('without the published feed there is no new one; a first release is said with --first', unix, async (t) => {
  const w = await workshop(t)
  await w.both(VERSION)
  const missing = w.make(VERSION, 'www', { args: ['--online', path.join(w.root, 'mispelled.json')] })
  assert.notEqual(missing.status, 0)
  assert.match(missing.stderr, /mispelled\.json.*--first/s)
  assert.ok(!fs.existsSync(path.join(w.root, 'www')))
})

test('the published feed must be of this brand and edition, signed, and older than the new version', unix, async (t) => {
  const w = await workshop(t)
  await w.both('0.98.0-acme.1')
  assert.equal(w.make('0.98.0-acme.1', 'www').status, 0)
  const online = path.join(w.root, 'www/manifest.json')
  const refused = async (version, reason, feed = online) => {
    const into = `r-${version}`
    await w.both(version, { into })
    const r = w.make(version, `out-${version}`, { results: into, args: ['--online', feed] })
    assert.notEqual(r.status, 0, version)
    assert.match(r.stderr, reason)
  }
  await refused('0.98.0-acme.0', /0\.98\.0-acme\.1 is already published/)
  await refused('0.98.0-acme.1', /0\.98\.0-acme\.1 is already published/)
  await refused('0.97.0-acme.9', /0\.98\.0-acme\.1 is already published/)
  const edited = path.join(w.root, 'edited.json')
  const rewrite = (change, sign = true) => {
    const text = JSON.stringify(change(JSON.parse(fs.readFileSync(online, 'utf8'))))
    fs.writeFileSync(edited, text)
    fs.writeFileSync(`${edited}.sig`, sign ? crypto.sign(null, Buffer.from(text), w.env.UPDATE_SIGNING_KEY).toString('base64') : fs.readFileSync(`${online}.sig`))
  }
  rewrite((m) => ({ ...m, channels: {} }), false)
  await refused('0.98.0-acme.2', /signature/, edited)
  rewrite((m) => ({ ...m, brand: 'onesite' }))
  await refused('0.98.0-acme.3', /brand "onesite"/, edited)
  // The standard edition's history must not enter the feed of the clean edition
  changeJson(path.join(w.env.AWD_BRAND_DIR, 'brand.json'), (b) => { b.features.buildProfile = 'clean' })
  await refused('0.99.0-acme.1', /standard edition/)
})

// Recheck of review 3
test('a feed needs records that are complete and agree with the files and the brand folder of now', unix, async (t) => {
  const w = await workshop(t)
  const refused = (reason) => { const r = w.make(VERSION, 'www'); assert.notEqual(r.status, 0, String(reason)); assert.match(r.stderr, reason); assert.ok(!fs.existsSync(path.join(w.root, 'www/manifest.json'))) }
  await w.both(VERSION, { source: null })
  refused(/source/)
  await w.both(VERSION)
  fs.appendFileSync(path.join(w.root, `results/win-x64-${VERSION}/update-parts.tar.gz`), 'x')
  refused(/not the file its build record describes/)
  await w.both(VERSION)
  const record = path.join(w.root, `results/win-x64-${VERSION}/build-win-x64.json`)
  for (const key of Object.keys(JSON.parse(fs.readFileSync(record, 'utf8'))).filter((k) => k !== 'platform' && k !== 'version')) {
    const whole = fs.readFileSync(record)
    changeJson(record, (r) => { delete r[key] })
    refused(new RegExp(key))
    fs.writeFileSync(record, whole)
  }
  changeJson(path.join(w.env.AWD_BRAND_DIR, 'brand.json'), (b) => { b.update.manifestUrls.default = [BASE.replace('/update/desktop/', '/new/') + 'manifest.json'] })
  refused(/brand folder.*brand\.json/)
})

test('the record names only the installer of this build', unix, async (t) => {
  const w = await workshop(t)
  const old = (name) => (dir) => fs.writeFileSync(path.join(dir, name), 'old')
  await assert.rejects(w.build('win-x64', '0.98.0-acme.2', { installer: false, before: old('Earlier-Desk-Setup-0.98.0-acme.2.exe') }), /Earlier-Desk-Setup/)
  await assert.rejects(w.build('mac-arm64', '0.98.0-acme.2', { before: old('Acme-Desk-0.98.0-acme.1-arm64.dmg') }), /acme\.1-arm64/)
  await w.both('0.98.0-acme.3', { installer: false })
  assert.match(w.make('0.98.0-acme.3', 'www').stderr, /installer/)
})

test('the source is a commit without changes; anything else is no source', unix, async (t) => {
  const { sourceCommit } = await import('../scripts/build-record.mjs')
  const root = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'awd-source-')))
  t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const git = (...a) => execFileSync('git', ['-c', 'user.name=t', '-c', 'user.email=t@example.com', ...a], { cwd: root, encoding: 'utf8' }).trim()
  const brandDir = path.join(root, 'my-brand')
  fs.mkdirSync(path.join(root, 'sub'))
  fs.mkdirSync(brandDir)
  fs.writeFileSync(path.join(root, 'sub/a.txt'), 'a')
  assert.throws(() => sourceCommit(root, brandDir), /git clone/)
  git('init', '-q'); git('add', '.'); git('commit', '-qm', 'one')
  assert.equal(sourceCommit(root, brandDir), git('rev-parse', 'HEAD'))
  fs.writeFileSync(path.join(brandDir, 'brand.json'), '{}') // the record compares the brand folder itself
  assert.equal(sourceCommit(root, brandDir), git('rev-parse', 'HEAD'))
  assert.throws(() => sourceCommit(path.join(root, 'sub'), brandDir), /git clone/, 'an unpacked archive inside another repository')
  fs.writeFileSync(path.join(root, 'new.txt'), '')
  assert.throws(() => sourceCommit(root, brandDir), /new\.txt/)
})

test('build-app.sh packs into an empty folder and stops when the record fails', () => {
  const lines = fs.readFileSync(path.join(DESKTOP, 'scripts/build-app.sh'), 'utf8').split('\n')
  const at = (text) => { const i = lines.findIndex((l) => l.includes(text)); assert.notEqual(i, -1, text); return i }
  assert.ok(at('rm -rf "$out"') < at('package() {'))
  assert.match(lines[at('build-record.mjs "release/')], /^\(cd desktop && /, 'inside echo "$(...)" a failure is lost')
})

// 0.99.2 is published in channel 0.100 (release-channel.js). Installed 0.99.2-<brand> apps are of X.Y 0.99 and read
// channel 0.100 as a full installer, so a later 0.99.2-<brand>.N or 0.100.0-<brand>.1 may change the shell, and
// nothing installed there is a patch base. Only once 0.100.0-<brand>.1 is in the channel do the patch limits come back.
test('a brand on 0.99.2 goes on to 0.99.2-<brand>.2 and 0.100.0 as full installers; the patch limits start at 0.100.0', unix, async (t) => {
  const w = await workshop(t)
  await w.both('0.99.2-acme.1', { into: 'a1' })
  const first = w.make('0.99.2-acme.1', 'o1', { results: 'a1' })
  assert.equal(first.status, 0, first.stderr)
  assert.equal(w.manifest('o1').channels['0.100'].latest, '0.99.2-acme.1')
  assert.equal(w.manifest('o1').channels['0.99'], undefined)

  const step = async (version, n, options = {}, platforms = ['mac-arm64', 'win-x64'], from = n - 1) => {
    for (const p of platforms) await w.build(p, version, { into: `a${n}`, ...options })
    return w.make(version, `o${n}`, { results: `a${n}`, args: ['--online', path.join(w.root, `o${from}/manifest.json`), ...(platforms.length === 1 ? ['--platforms', platforms[0]] : [])] })
  }
  const shell = await step('0.99.2-acme.2', 2, { shell: 'changed shell', jar: 'jar 2' })
  assert.equal(shell.status, 0, shell.stderr)
  assert.equal(w.manifest('o2').channels['0.100'].latest, '0.99.2-acme.2')
  assert.deepEqual(await checkForUpdate(t, w, 'o2', '0.99.2-acme.1'), { phase: 'idle', error: null, major: '0.99.2-acme.2', version: '0.99.2-acme.1', jar: null })

  // 0.100.0 for one system first: the Mac apps of 0.99.2 are not carried into channel 0.100 as installed 0.100 apps
  const win = await step('0.100.0-acme.1', 3, { shell: 'shell 0.100', jar: 'jar 3', files: { 'skills/a/skill.yml': 'changed' } }, ['win-x64'])
  assert.equal(win.status, 0, win.stderr)
  assert.deepEqual(Object.keys(w.manifest('o3').channels['0.100'].installed), ['win-x64'])
  assert.equal((await checkForUpdate(t, w, 'o3', '0.99.2-acme.2', ['win32', 'x64'])).major, '0.100.0-acme.1')

  // From 0.100.0 on, installed 0.100 apps take a later 0.100.0-<brand> as a patch, so the limits apply again
  const refused = await step('0.100.0-acme.2', 4, { shell: 'another shell', jar: 'jar 3' }, ['win-x64'])
  assert.notEqual(refused.status, 0)
  assert.match(refused.stderr, /Installed win-x64 apps of 0\.100 would not get .*app\.asar.*since 0\.100\.0-acme\.1/)
  const patch = await step('0.100.0-acme.2', 5, { shell: 'shell 0.100', jar: 'jar 5', files: { 'skills/a/skill.yml': 'changed' } }, ['win-x64'], 3)
  assert.equal(patch.status, 0, patch.stderr)
  fs.cpSync(path.join(w.root, 'o3/assets'), path.join(w.root, 'o5/assets'), { recursive: true }) // the server keeps them
  assert.equal((await checkForUpdate(t, w, 'o5', '0.100.0-acme.1', ['win32', 'x64'])).jar, 'jar 5')
})
