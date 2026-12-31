// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
const test = require('node:test')
const assert = require('node:assert')
const fs = require('fs')
const os = require('os')
const path = require('path')
const http = require('http')
const crypto = require('crypto')
const { spawnSync } = require('child_process')
const { writeFrontend } = require('../../frontend/tests/build/vue-shared-fixture.cjs')
const overlay = require('../main/services/overlay')
const { createUpdateService, fetchUrl } = require('../main/services/update-service')

// 端到端（本地 HTTP 伪造更新服务器）：manifest 验签 → 组件下载 → sha256 →
// 解压 → 激活 → 状态机；以及验签失败 / 哈希不符 / 降级拒绝三条失败路径。

const { publicKey, privateKey } = crypto.generateKeyPairSync('ed25519')

function makeTarGz(files, workRoot) {
  const src = fs.mkdtempSync(path.join(workRoot, 'tar-src-'))
  for (const [rel, content] of Object.entries(files)) {
    const fp = path.join(src, rel)
    fs.mkdirSync(path.dirname(fp), { recursive: true })
    fs.writeFileSync(fp, content)
  }
  const out = path.join(workRoot, `asset-${Math.random().toString(36).slice(2)}.tar.gz`)
  const r = spawnSync('tar', ['-czf', out, '-C', src, '.'])
  assert.strictEqual(r.status, 0, 'tar available in test env')
  return fs.readFileSync(out)
}

function extractTar(archive, destDir) {
  return new Promise((resolve, reject) => {
    const r = spawnSync('tar', ['-xzf', archive, '-C', destDir])
    r.status === 0 ? resolve() : reject(new Error('tar extract failed'))
  })
}

// 起一个一次性更新服务器，routes: { '/manifest.json': fn|buffer, ... }
function serve(routes) {
  return new Promise((resolve) => {
    const s = http.createServer((req, res) => {
      const reqUrl = req.url || ''
      const entry = Object.entries(routes).find(([k]) => k === reqUrl)
      if (!entry) {
        res.writeHead(404).end()
        return
      }
      const body = entry[1]
      res.writeHead(200)
      res.end(typeof body === 'function' ? body() : body)
    })
    s.listen(0, '127.0.0.1', () => resolve({ server: s, origin: `http://127.0.0.1:${s.address().port}` }))
  })
}

function signedManifestRoutes(manifest, extraRoutes = {}, signWith = privateKey) {
  const bytes = Buffer.from(JSON.stringify(manifest))
  const sig = crypto.sign(null, bytes, signWith).toString('base64')
  return { '/manifest.json': bytes, '/manifest.json.sig': Buffer.from(sig), ...extraRoutes }
}

function testEnv(t, origin, pubkeyPem) {
  const keyFile = path.join(os.tmpdir(), `upd-pub-${process.pid}-${Math.random().toString(36).slice(2)}.pem`)
  fs.writeFileSync(keyFile, pubkeyPem)
  process.env.CHECKBA_UPDATE_MANIFEST_URL = origin + '/manifest.json'
  process.env.CHECKBA_UPDATE_PUBKEY_FILE = keyFile
  t.after(() => {
    delete process.env.CHECKBA_UPDATE_MANIFEST_URL
    delete process.env.CHECKBA_UPDATE_PUBKEY_FILE
    fs.rmSync(keyFile, { force: true })
  })
}

const pubPem = publicKey.export({ type: 'spki', format: 'pem' })

test('补丁端到端：验签+下载+校验+激活，事件序正确', async (t) => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'upd-'))
  t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const ctx = { packaged: true, dataDir: root, appVersion: '0.11.0' }

  const jarTar = makeTarGz({ 'app.jar': 'patched-jar-bytes' }, root)
  const h5Tar = makeTarGz({ 'index.html': '<html>v2</html>', 'static/x.js': 'js' }, root)
  // 先起服务器拿到 origin（组件 urls 要写真实端口），再挂真正的路由表
  const { server, origin } = await serve({})
  t.after(() => server.close())
  server.removeAllListeners('request')
  const manifest = {
    schema: 1,
    latestMajor: '0.11',
    channels: {
      '0.11': {
        latest: '0.11.2',
        components: [
          { name: 'backend-app', version: '0.11.2', sha256: crypto.createHash('sha256').update(jarTar).digest('hex'), size: jarTar.length, urls: [origin + '/backend.tar.gz'] },
          { name: 'frontend-h5', version: '0.11.2', sha256: crypto.createHash('sha256').update(h5Tar).digest('hex'), size: h5Tar.length, urls: [origin + '/h5.tar.gz'] }
        ]
      }
    }
  }
  const routes = signedManifestRoutes(manifest, { '/backend.tar.gz': jarTar, '/h5.tar.gz': h5Tar })
  server.on('request', (req, res) => {
    const body = routes[req.url]
    if (body === undefined) return void res.writeHead(404).end()
    res.writeHead(200).end(typeof body === 'function' ? body() : body)
  })

  testEnv(t, origin, pubPem)
  const events = []
  const svc = createUpdateService(ctx, { extractTar, onEvent: (e) => events.push(e.type) })
  const state = await svc.check()

  assert.strictEqual(state.phase, 'ready')
  assert.deepStrictEqual(state.available, { version: '0.11.2' })
  assert.strictEqual(overlay.effectiveVersion(ctx), '0.11.2')
  const jarDir = overlay.componentDir(ctx, 'backend-app')
  assert.strictEqual(fs.readFileSync(path.join(jarDir, 'app.jar'), 'utf8'), 'patched-jar-bytes')
  const h5Dir = overlay.componentDir(ctx, 'frontend-h5')
  assert.strictEqual(fs.readFileSync(path.join(h5Dir, 'static', 'x.js'), 'utf8'), 'js')
  assert.ok(events.includes('checking') && events.includes('downloading') && events.includes('ready'))
  // staging 清理干净
  assert.ok(!fs.existsSync(overlay.stagingDir(ctx)))
})

test('验签失败：错误密钥签名的 manifest 被整体拒绝', async (t) => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'upd-'))
  t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const ctx = { packaged: true, dataDir: root, appVersion: '0.11.0' }
  const evil = crypto.generateKeyPairSync('ed25519')
  const { server, origin } = await serve(signedManifestRoutes(
    { schema: 1, latestMajor: '0.11', channels: { '0.11': { latest: '0.11.9', components: [] } } },
    {},
    evil.privateKey // 攻击者自己的私钥
  ))
  t.after(() => server.close())
  testEnv(t, origin, pubPem)

  const svc = createUpdateService(ctx, { extractTar })
  const state = await svc.check()
  assert.strictEqual(state.phase, 'idle', 'background: nothing to install, no 「更新未完成」 (db#2160)')
  assert.match(state.error, /验签失败/)
  assert.strictEqual(overlay.effectiveVersion(ctx), '0.11.0') // 分毫未动
  const retry = await svc.check({ interactive: true })
  assert.strictEqual(retry.phase, 'error')
  assert.match(retry.error, /验签失败/)
})

test('组件哈希不符：丢弃整批不激活', async (t) => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'upd-'))
  t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const ctx = { packaged: true, dataDir: root, appVersion: '0.11.0' }
  const tarBytes = makeTarGz({ 'app.jar': 'tampered' }, root)
  let origin
  const routes = () => signedManifestRoutes({
    schema: 1,
    channels: { '0.11': { latest: '0.11.1', components: [
      { name: 'backend-app', version: '0.11.1', sha256: 'deadbeef'.repeat(8), size: tarBytes.length, urls: [origin + '/a.tar.gz'] }
    ] } }
  }, { '/a.tar.gz': tarBytes })
  const { server, origin: o } = await serve({})
  origin = o
  server.removeAllListeners('request')
  const table = routes()
  server.on('request', (req, res) => {
    const body = table[req.url]
    if (body === undefined) return void res.writeHead(404).end()
    res.writeHead(200).end(body)
  })
  t.after(() => server.close())
  testEnv(t, origin, pubPem)

  const svc = createUpdateService(ctx, { extractTar })
  const state = await svc.check()
  assert.strictEqual(state.phase, 'error')
  assert.match(state.error, /sha256 校验失败/)
  assert.strictEqual(overlay.readCurrent(ctx), null)
})

test('降级与已最新：不高于生效版本的清单不触发下载', async (t) => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'upd-'))
  t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const ctx = { packaged: true, dataDir: root, appVersion: '0.11.5' }
  const { server, origin } = await serve(signedManifestRoutes({
    schema: 1,
    latestMajor: '0.11',
    channels: { '0.11': { latest: '0.11.3', components: [{ name: 'backend-app', version: '0.11.3', sha256: 'x', size: 1, urls: ['http://127.0.0.1:1/nope'] }] } }
  }))
  t.after(() => server.close())
  testEnv(t, origin, pubPem)

  const svc = createUpdateService(ctx, { extractTar })
  const state = await svc.check()
  assert.strictEqual(state.phase, 'idle') // up-to-date，未尝试拉取任何 asset
  assert.strictEqual(state.available, null)
})

test('大版本：latestMajor 更高时给出全量下载引导，不下补丁', async (t) => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'upd-'))
  t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const ctx = { packaged: true, dataDir: root, appVersion: '0.11.0' }
  const { server, origin } = await serve(signedManifestRoutes({
    schema: 1,
    latestMajor: '0.12',
    majorDownloadPage: 'https://www.aiworkdeck.com/download',
    channels: {}
  }))
  t.after(() => server.close())
  testEnv(t, origin, pubPem)

  const events = []
  const svc = createUpdateService(ctx, { extractTar, onEvent: (e) => events.push(e.type) })
  const state = await svc.check()
  assert.deepStrictEqual(state.majorAvailable, { major: '0.12', page: 'https://www.aiworkdeck.com/download' })
  assert.ok(events.includes('major-available'))
  assert.ok(!events.includes('up-to-date'), '存在新大版本时不应再广播 up-to-date')
  assert.strictEqual(overlay.readCurrent(ctx), null)
})

test('大版本：latestMajor 频道含具体补丁版本时展示具体版本号（如 0.61.2）且不发 up-to-date', async (t) => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'upd-'))
  t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const ctx = { packaged: true, dataDir: root, appVersion: '0.60.0' }
  const { server, origin } = await serve(signedManifestRoutes({
    schema: 1,
    latestMajor: '0.61',
    majorDownloadPage: 'https://www.aiworkdeck.com',
    channels: {
      '0.60': { latest: '0.60.0', components: [] },
      '0.61': { latest: '0.61.2', components: [] },
    }
  }))
  t.after(() => server.close())
  testEnv(t, origin, pubPem)

  const events = []
  const snapshots = []
  const svc = createUpdateService(ctx, { extractTar, onEvent: (e) => { events.push(e.type); snapshots.push(e.state) } })
  const state = await svc.check()
  assert.deepStrictEqual(state.majorAvailable, { major: '0.61.2', page: 'https://www.aiworkdeck.com' })
  assert.ok(events.includes('major-available'))
  assert.ok(!events.includes('up-to-date'))
  assert.equal(snapshots.at(-1).phase, 'idle', 'manual download fallback must not leave live subscribers stuck checking')
  assert.equal(snapshots.at(-1).majorAvailable.major, '0.61.2')
})

// 0.99.2 ships in channel 0.100 (desktop/scripts/release-channel.js) so 0.99.0/0.99.1 get it as a full installer.
// 0.99.2 itself reads latestMajor 0.100 > its own 0.99; a channel whose release is not newer than the app is not a
// major version to offer, and the 0.99 channel (0.99.1) is not newer either: up to date, no prompt.
function feed0992(channel0100) {
  return {
    schema: 1,
    latestMajor: '0.100',
    majorDownloadPage: 'https://www.aiworkdeck.com',
    channels: {
      '0.99': { latest: '0.99.1', components: [] },
      '0.100': channel0100
    }
  }
}

for (const [label, channel0100] of [
  ['without installers', { latest: '0.99.2', components: [] }],
  ['with its own 0.99.2 installer', { latest: '0.99.2', components: [], installers: { 'darwin-arm64': { version: '0.99.2', size: 4, sha256: 'a'.repeat(64), urls: ['http://127.0.0.1:1/x.dmg'] } } }]
]) {
  test(`0.99.2 reading channel 0.100 at 0.99.2 (${label}): no major-version prompt, up to date`, async (t) => {
    const root = fs.mkdtempSync(path.join(os.tmpdir(), 'upd-'))
    t.after(() => fs.rmSync(root, { recursive: true, force: true }))
    const ctx = { packaged: true, dataDir: root, appVersion: '0.99.2', platform: 'darwin', arch: 'arm64' }
    const { server, origin } = await serve(signedManifestRoutes(feed0992(channel0100)))
    t.after(() => server.close())
    testEnv(t, origin, pubPem)
    const events = []
    let prepared = false
    const svc = createUpdateService(ctx, { extractTar, retryDelaysMs: [], fetchRetryDelaysMs: [], prepareInstaller: async () => { prepared = true }, onEvent: (e) => events.push(e.type) })
    const state = await svc.check()
    assert.strictEqual(state.majorAvailable, null)
    assert.strictEqual(state.available, null)
    assert.strictEqual(state.phase, 'idle')
    assert.strictEqual(prepared, false)
    assert.ok(!events.includes('major-available'), events.join(','))
    assert.ok(events.includes('up-to-date'), events.join(','))
    assert.strictEqual(overlay.readCurrent(ctx), null)
  })
}

test('0.99.2 reading channel 0.100 at 0.100.0: major-version prompt (manual page without an installer)', async (t) => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'upd-'))
  t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const ctx = { packaged: true, dataDir: root, appVersion: '0.99.2', platform: 'darwin', arch: 'arm64' }
  const { server, origin } = await serve(signedManifestRoutes(feed0992({ latest: '0.100.0', components: [] })))
  t.after(() => server.close())
  testEnv(t, origin, pubPem)
  const events = []
  const svc = createUpdateService(ctx, { extractTar, retryDelaysMs: [], fetchRetryDelaysMs: [], onEvent: (e) => events.push(e.type) })
  const state = await svc.check()
  assert.deepStrictEqual(state.majorAvailable, { major: '0.100.0', page: 'https://www.aiworkdeck.com' })
  assert.ok(events.includes('major-available'))
  assert.ok(!events.includes('up-to-date'))
})

test('0.99.2 reading channel 0.100 at 0.100.0 with an installer: downloads and prepares the 0.100.0 installer', async (t) => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'upd-'))
  t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const dmg = Buffer.from('dmg-0.100.0')
  const { server, origin } = await serve({})
  t.after(() => server.close())
  server.removeAllListeners('request')
  const routes = signedManifestRoutes(feed0992({ latest: '0.100.0', components: [], installers: { 'darwin-arm64': {
    version: '0.100.0', size: dmg.length, sha256: crypto.createHash('sha256').update(dmg).digest('hex'), urls: [origin + '/i.dmg'] } } }), { '/i.dmg': dmg })
  server.on('request', (req, res) => { const b = routes[req.url]; if (!b) { res.writeHead(404).end(); return } res.writeHead(200); res.end(b) })
  testEnv(t, origin, pubPem)
  let prepared = null
  const svc = createUpdateService({ packaged: true, dataDir: root, appVersion: '0.99.2', platform: 'darwin', arch: 'arm64' },
    { extractTar, retryDelaysMs: [], fetchRetryDelaysMs: [], prepareInstaller: async (file, version) => { prepared = version } })
  const state = await svc.check()
  assert.strictEqual(prepared, '0.100.0')
  assert.deepStrictEqual(state.available, { version: '0.100.0', kind: 'installer' })
  assert.strictEqual(state.majorAvailable, null)
})

test('0.99.0 (and 0.99.0 patched to 0.99.1) reading the 0.99.2 feed: takes the 0.100 channel full installer, not a patch', async (t) => {
  for (const patched of [false, true]) {
    const root = fs.mkdtempSync(path.join(os.tmpdir(), 'upd-'))
    t.after(() => fs.rmSync(root, { recursive: true, force: true }))
    const ctx = { packaged: true, dataDir: root, appVersion: '0.99.0', platform: 'darwin', arch: 'arm64' }
    if (patched) {
      const dir = path.join(root, 'stage-jar'); fs.mkdirSync(dir); fs.writeFileSync(path.join(dir, 'app.jar'), 'x')
      overlay.activate(ctx, '0.99.1', { 'backend-app': dir })
      assert.strictEqual(overlay.effectiveVersion(ctx), '0.99.1')
    }
    const dmg = Buffer.from('dmg-0.99.2')
    const { server, origin } = await serve({})
    t.after(() => server.close())
    server.removeAllListeners('request')
    const requests = []
    const routes = signedManifestRoutes(feed0992({ latest: '0.99.2', components: [], installers: { 'darwin-arm64': {
      version: '0.99.2', size: dmg.length, sha256: crypto.createHash('sha256').update(dmg).digest('hex'), urls: [origin + '/i.dmg'] } } }), { '/i.dmg': dmg })
    server.on('request', (req, res) => { requests.push(req.url); const b = routes[req.url]; if (!b) { res.writeHead(404).end(); return } res.writeHead(200); res.end(b) })
    testEnv(t, origin, pubPem)
    let prepared = null
    const svc = createUpdateService(ctx, { extractTar: async () => { throw new Error('patch path') }, retryDelaysMs: [], fetchRetryDelaysMs: [],
      prepareInstaller: async (file, version) => { prepared = version } })
    const state = await svc.check()
    assert.strictEqual(prepared, '0.99.2', `patched=${patched}`)
    assert.deepStrictEqual(state.available, { version: '0.99.2', kind: 'installer' })
    assert.deepStrictEqual(requests, ['/manifest.json', '/manifest.json.sig', '/i.dmg'])
    delete process.env.CHECKBA_UPDATE_MANIFEST_URL
    delete process.env.CHECKBA_UPDATE_PUBKEY_FILE
  }
})

test('多镜像回退：组件首个 URL 失败时 fetchFirst 落到第二个 URL，流程仍走完', async (t) => {
  // dev-board#74 稳定性审计：fetchFirst 按 urls 顺序回退的逻辑写了但从没被测过——
  // 全文件所有用例的 urls 都是单元素数组，把 fetchFirst 改成直接
  // `return fetchUrl(urls[0], opts)`（砍掉回退），既有六个用例照样全绿。
  // 这里给组件配两个 url：第一个是必死地址（127.0.0.1:1，特权端口，本机不可能有
  // 监听，会立刻 ECONNREFUSED 而不是超时挂起），第二个是真正的测试服务器，
  // 断言整条「验签+下载+校验+激活」事件序仍然正确完成——证明用的是回退后的
  // 第二个 URL，不是第一个失败就直接放弃。
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'upd-'))
  t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const ctx = { packaged: true, dataDir: root, appVersion: '0.11.0' }

  const jarTar = makeTarGz({ 'app.jar': 'patched-jar-bytes' }, root)
  const { server, origin } = await serve({})
  t.after(() => server.close())
  server.removeAllListeners('request')
  const manifest = {
    schema: 1,
    channels: {
      '0.11': {
        latest: '0.11.2',
        components: [
          {
            name: 'backend-app',
            version: '0.11.2',
            sha256: crypto.createHash('sha256').update(jarTar).digest('hex'),
            size: jarTar.length,
            urls: ['http://127.0.0.1:1/dead', origin + '/backend.tar.gz']
          }
        ]
      }
    }
  }
  const routes = signedManifestRoutes(manifest, { '/backend.tar.gz': jarTar })
  server.on('request', (req, res) => {
    const body = routes[req.url]
    if (body === undefined) return void res.writeHead(404).end()
    res.writeHead(200).end(typeof body === 'function' ? body() : body)
  })

  testEnv(t, origin, pubPem)
  const events = []
  const svc = createUpdateService(ctx, { extractTar, onEvent: (e) => events.push(e.type) })
  const state = await svc.check()

  assert.strictEqual(state.phase, 'ready')
  assert.deepStrictEqual(state.available, { version: '0.11.2' })
  assert.strictEqual(overlay.effectiveVersion(ctx), '0.11.2')
  const jarDir = overlay.componentDir(ctx, 'backend-app')
  assert.strictEqual(fs.readFileSync(path.join(jarDir, 'app.jar'), 'utf8'), 'patched-jar-bytes')
  assert.ok(events.includes('checking') && events.includes('downloading') && events.includes('ready'))
  assert.ok(!fs.existsSync(overlay.stagingDir(ctx)))
})

test('组件级去重：本机已有同版本组件时跳过下载仍推进指针', async (t) => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'upd-'))
  t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const ctx = { packaged: true, dataDir: root, appVersion: '0.11.0' }
  // 先装到 0.11.1（组件版本 0.11.1）
  const st = path.join(overlay.stagingDir(ctx), 'backend-app')
  fs.mkdirSync(st, { recursive: true })
  fs.writeFileSync(path.join(st, 'app.jar'), 'v1')
  overlay.activate(ctx, '0.11.1', { 'backend-app': st })

  // 0.11.2 清单：backend-app 沿用 0.11.1（内容未变），无需任何下载
  const { server, origin } = await serve(signedManifestRoutes({
    schema: 1,
    channels: { '0.11': { latest: '0.11.2', components: [
      { name: 'backend-app', version: '0.11.1', sha256: 'irrelevant', size: 1, urls: ['http://127.0.0.1:1/unreachable'] }
    ] } }
  }))
  t.after(() => server.close())
  testEnv(t, origin, pubPem)

  const svc = createUpdateService(ctx, { extractTar })
  const state = await svc.check()
  assert.strictEqual(state.phase, 'ready')
  assert.strictEqual(overlay.effectiveVersion(ctx), '0.11.2')
  assert.strictEqual(overlay.readCurrent(ctx).components['backend-app'].version, '0.11.1')
})

// dev-board#74 稳定性审计：fetchUrl 在任何失败路径上都不关闭已创建的 WriteStream。
// 中途断连 / 超时 / 超过 maxBytes 三条路都只 reject(e) 或 req.destroy(e)，
// out 的 fd 一直挂着；而 fetchFirst 失败后会用同一个 toFile 换下个镜像重试，
// 于是每次镜像回退、每个 6 小时检查周期都漏一个 fd。
// 口径：失败时必须 out.destroy()，断言点是 WriteStream 真的 emit 了 'close'（fd 已关）。
function waitClosed(stream, ms = 2000) {
  return new Promise((resolve, reject) => {
    if (stream.closed) return resolve()
    const t = setTimeout(() => reject(new Error('WriteStream 未在超时内 close，fd 泄漏')), ms)
    stream.once('close', () => { clearTimeout(t); resolve() })
  })
}

// 把 fs.createWriteStream 换成会记账的版本，拿到 fetchUrl 内部创建的那个流
function spyWriteStreams(t) {
  const created = []
  const orig = fs.createWriteStream
  fs.createWriteStream = function (...args) {
    const s = orig.apply(fs, args)
    created.push(s)
    return s
  }
  t.after(() => { fs.createWriteStream = orig })
  return created
}

test('下载中途断连：WriteStream 被销毁，不泄漏文件描述符', async (t) => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'upd-fd-'))
  t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  // 先发头 + 半截 body，再直接掐 socket
  const server = http.createServer((req, res) => {
    res.writeHead(200, { 'Content-Length': '10000' })
    res.write('partial-body')
    setTimeout(() => res.socket.destroy(), 20)
  })
  await new Promise((r) => server.listen(0, '127.0.0.1', r))
  t.after(() => server.close())
  const url = `http://127.0.0.1:${server.address().port}/x.tar.gz`

  const created = spyWriteStreams(t)
  await assert.rejects(() => fetchUrl(url, { toFile: path.join(root, 'x.tar.gz'), timeoutMs: 5000 }))
  assert.strictEqual(created.length, 1, 'fetchUrl 应当只建了一个 WriteStream')
  await waitClosed(created[0])
})

test('超过 maxBytes 上限：WriteStream 被销毁，不泄漏文件描述符', async (t) => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'upd-fd-'))
  t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const big = Buffer.alloc(64 * 1024, 0x41)
  const server = http.createServer((req, res) => {
    res.writeHead(200)
    const tick = setInterval(() => { if (!res.write(big)) { /* 背压交给 res */ } }, 5)
    res.on('close', () => clearInterval(tick))
  })
  await new Promise((r) => server.listen(0, '127.0.0.1', r))
  t.after(() => server.close())
  const url = `http://127.0.0.1:${server.address().port}/huge.tar.gz`

  const created = spyWriteStreams(t)
  await assert.rejects(
    () => fetchUrl(url, { toFile: path.join(root, 'huge.tar.gz'), maxBytes: 32 * 1024, timeoutMs: 5000 }),
    /大小上限/
  )
  assert.strictEqual(created.length, 1)
  await waitClosed(created[0])
})

async function fullFixture(t, { hash, prepareError, onEvent, beforePrepare } = {}) {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'full-upd-'))
  t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const routes = {}
  const { server, origin } = await serve(routes)
  t.after(() => server.close())
  const asset = Buffer.from('synthetic signed installer')
  Object.assign(routes, signedManifestRoutes({ schema: 1, latestMajor: '0.12', channels: {
    '0.12': { latest: '0.12.2', installers: { 'darwin-arm64': { version: '0.12.2', size: asset.length,
      sha256: hash || crypto.createHash('sha256').update(asset).digest('hex'), urls: [origin + '/installer.dmg'] } } }
  } }, { '/installer.dmg': asset }))
  testEnv(t, origin, pubPem)
  const prepared = []
  const svc = createUpdateService({ packaged: true, dataDir: root, appVersion: '0.11.0', platform: 'darwin', arch: 'arm64' }, {
    onEvent,
    prepareInstaller: async (file, version, onStage) => { if (beforePrepare) await beforePrepare(onStage); prepared.push({ bytes: fs.readFileSync(file), version }); if (prepareError) throw new Error(prepareError) }
  })
  return { svc, prepared, asset, ctx: { packaged: true, dataDir: root, appVersion: '0.11.0', platform: 'darwin', arch: 'arm64' } }
}

test('完整更新：签名清单和安装包哈希通过且原生准备完成才 ready，重复检查仍 ready', async (t) => {
  const { svc, prepared, asset } = await fullFixture(t)
  const state = await svc.check()
  assert.equal(state.phase, 'ready')
  assert.deepEqual(state.available, { version: '0.12.2', kind: 'installer' })
  assert.equal(state.majorAvailable, null)
  assert.equal(prepared.length, 1)
  assert.deepEqual(prepared[0], { bytes: asset, version: '0.12.2' })
  assert.equal((await svc.check()).phase, 'ready')
  assert.equal(prepared.length, 1)
})

test('完整更新：安装包哈希失败不调用原生准备器', async (t) => {
  const { svc, prepared } = await fullFixture(t, { hash: 'a'.repeat(64) })
  const state = await svc.check()
  assert.equal(state.phase, 'error')
  assert.equal(state.available, null)
  assert.equal(prepared.length, 0)
})

test('完整更新：原生签名或准备失败不误报ready，保留手动下载入口', async (t) => {
  const { svc } = await fullFixture(t, { prepareError: 'code signature mismatch' })
  const state = await svc.check()
  assert.equal(state.phase, 'error')
  assert.equal(state.available, null)
  assert.match(state.error, /code signature mismatch/)
  assert.equal(state.majorAvailable.major, '0.12.2')
})

test('大文件写盘不再同时累积内存chunks，背压路径仍返回正确哈希', async (t) => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'upd-stream-'))
  t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const data = Buffer.alloc(2 * 1024 * 1024, 0x61)
  const { server, origin } = await serve({ '/large': data })
  t.after(() => server.close())
  // Evaluate the real fetch function with an Array constructor proxy that counts
  // retained response buffers; toFile must never push any response body chunks.
  const vm = require('vm')
  const source = fs.readFileSync(path.join(__dirname, '../main/services/update-service.js'), 'utf8')
  const section = source.slice(source.indexOf('function fetchUrl('), source.indexOf('// 按 urls 顺序尝试'))
  const context = vm.createContext({ URL, http, https: require('https'), crypto, fs, Buffer, MAX_COMPONENT_BYTES: data.length, FETCH_TIMEOUT_MS: 5000 })
  vm.runInContext('globalThis.retained = 0; const originalPush = Array.prototype.push; Array.prototype.push = function(...items) { if (items.some(x => Buffer.isBuffer(x))) globalThis.retained += items.reduce((n,x) => n + x.length, 0); return originalPush.apply(this, items) }', context)
  vm.runInContext(section, context)
  const target = path.join(root, 'large.bin')
  const result = await context.fetchUrl(origin + '/large', { toFile: target })
  assert.equal(context.retained, 0, 'toFile不得同时把完整安装包缓存在chunks')
  assert.equal(result.size, data.length)
  assert.equal(result.sha256, crypto.createHash('sha256').update(data).digest('hex'))
  assert.deepEqual(fs.readFileSync(target), data)
})

test('main.js实际启动接线把完整包交给prepare，成功后才向renderer发ready', async (t) => {
  const { ctx, asset } = await fullFixture(t)
  const calls = [], events = []
  const main = fs.readFileSync(path.join(__dirname, '../main/main.js'), 'utf8')
  const begin = main.indexOf("        const { createUpdateService } = require('./services/update-service')")
  const end = main.indexOf('        updateService.start()', begin) + '        updateService.start()'.length
  assert.ok(begin > 0 && end > begin)
  const context = require('vm').createContext({
    app: {}, overlayCtx: () => ctx,
    mainWindow: { webContents: { send: (_name, event) => events.push(event.type) } },
    require: (name) => {
      if (name === './services/update-service') return { createUpdateService }
      if (name === './services/pysvc-runtime') return { extractTar }
      if (name === './services/full-update') return { createFullUpdate: () => ({ lastError: () => null,
        prepare: async (file, version) => calls.push({ bytes: fs.readFileSync(file), version }) }) }
      if (name === 'electron') return { autoUpdater: {}, Notification: { isSupported: () => false } }
      if (name === './app-language') return { t: (x) => x.en }
      throw new Error('Unexpected module ' + name)
    }
  })
  require('vm').runInContext(`let updateService, fullUpdate; ${main.slice(begin, end)}; globalThis.service = updateService`, context)
  t.after(() => context.service.stop())
  assert.equal((await context.service.check()).phase, 'ready')
  assert.deepEqual(calls, [{ bytes: asset, version: '0.12.2' }])
  assert.ok(events.includes('ready'))
})


test('完整更新：下载完成后持续广播 preparing，原生准备结束前不可重启', async (t) => {
  const events = []
  let entered, release
  const enteredPromise = new Promise(resolve => { entered = resolve })
  const prepareGate = new Promise(resolve => { release = resolve })
  const { svc } = await fullFixture(t, {
    onEvent: event => events.push(event),
    beforePrepare: async () => { entered(); await prepareGate },
  })
  const checking = svc.check()
  await enteredPromise
  try {
    assert.equal(svc.getState().phase, 'preparing')
    assert.equal(svc.getState().available, null)
    assert.equal(events.at(-1).state.phase, 'preparing')
    assert.equal(events.at(-1).state.progress, null)
  } finally { release() }
  assert.equal((await checking).phase, 'ready')
  assert.equal(events.at(-1).state.phase, 'ready')
})

// 问题 90：隔离实例（AWD_DISABLE_UPDATES=1 或非默认 --user-data-dir）点「重启更新」后，ShipIt 不带原进程的
// env 与启动参数重启，变成用真实数据目录起来的默认实例。隔离实例一律不检查、不下载、不出「重启更新」。
test('隔离实例不做应用内更新：不联网检查，状态带 disabled', async (t) => {
  const { updatesDisabledReason } = require('../main/services/update-service')
  assert.equal(updatesDisabledReason({ AWD_DISABLE_UPDATES: '1' }, []), 'AWD_DISABLE_UPDATES')
  assert.equal(updatesDisabledReason({}, ['/Applications/AI WorkDeck.app/Contents/MacOS/AI WorkDeck', '--user-data-dir=/tmp/x']), 'user-data-dir')
  assert.equal(updatesDisabledReason({}, ['electron', '--user-data-dir', '/tmp/x']), 'user-data-dir')
  assert.equal(updatesDisabledReason({ AWD_DISABLE_UPDATES: '0' }, ['electron', '.']), null)

  let hits = 0
  const srv = http.createServer((_req, res) => { hits++; res.writeHead(404).end() })
  await new Promise((r) => srv.listen(0, '127.0.0.1', r))
  t.after(() => srv.close())
  testEnv(t, `http://127.0.0.1:${srv.address().port}`, pubPem)
  const dataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'upd-disabled-'))
  t.after(() => fs.rmSync(dataDir, { recursive: true, force: true }))
  const svc = createUpdateService({ packaged: true, dataDir, appVersion: '0.12.0', env: { AWD_DISABLE_UPDATES: '1' }, argv: [] })
  svc.start()
  t.after(() => svc.stop())
  const state = await svc.check()
  assert.equal(state.disabled, true)
  assert.equal(state.phase, 'idle')
  assert.equal(hits, 0)
})

// 问题 92：准备阶段（挂载 / 打包 / 校验）随 preparing 事件广播，界面据此分阶段提示。
test('完整更新：准备阶段随 preparing 广播 stage，ready 后清空', async (t) => {
  const events = []
  let seen = null
  const { svc } = await fullFixture(t, {
    onEvent: (event) => events.push(event),
    beforePrepare: async (onStage) => {
      onStage('mount')
      onStage('package')
      seen = svc.getState()
    },
  })
  const state = await svc.check()
  assert.equal(seen.phase, 'preparing')
  assert.equal(seen.progress.stage, 'package')
  assert.deepEqual(events.filter((e) => e.type === 'preparing').map((e) => e.state.progress ? e.state.progress.stage : null), [null, 'mount', 'package'])
  assert.equal(state.phase, 'ready')
  assert.equal(state.progress, null)
  const main = fs.readFileSync(path.join(__dirname, '../main/main.js'), 'utf8')
  assert.match(main, /prepareInstaller: \(file, version, onStage\) => fullUpdate\.prepare\(file, version, onStage\)/)
})

// 0.91.0：没选站前不查更新；国际站先从 GitHub 取 manifest，取不到才回落大陆镜像（dev-board#2482）
test('update checks wait for a site choice and intl tries GitHub before the mainland mirror', async () => {
  const os = require('os')
  const { chosenSite, manifestUrls, createUpdateService, INTL_MAINLAND_FALLBACK_FROM } = require('../main/services/update-service')
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-site-'))
  assert.strictEqual(chosenSite(dir), null)
  const saved = process.env.CHECKBA_UPDATE_MANIFEST_URL
  delete process.env.CHECKBA_UPDATE_MANIFEST_URL
  try {
    // no site yet: check() returns without starting a request
    const svc = createUpdateService({ packaged: true, dataDir: dir, appVersion: '0.91.0' }, {})
    const snap = await svc.check()
    assert.notStrictEqual(snap.phase, 'checking')
    fs.writeFileSync(path.join(dir, 'site.json'), JSON.stringify({ site: 'intl', chosenBy: 'user' }))
    assert.strictEqual(chosenSite(dir), 'intl')
    assert.deepStrictEqual(manifestUrls('intl', INTL_MAINLAND_FALLBACK_FROM), [
      'https://github.com/AI-WorkDeck/aiworkdeck/releases/latest/download/manifest.json',
      'https://www.aiworkdeck.com/update/desktop/manifest.json'
    ])
    // cn 顺序不变：官网镜像优先，GitHub 兜底
    assert.deepStrictEqual(manifestUrls('cn'), [
      'https://www.aiworkdeck.com/update/desktop/manifest.json',
      'https://github.com/AI-WorkDeck/aiworkdeck/releases/latest/download/manifest.json'
    ])
  } finally {
    if (saved !== undefined) process.env.CHECKBA_UPDATE_MANIFEST_URL = saved
  }
})

// D40（Q，0.91.3 Neo 实测）：国际站清单只有 GitHub 一个地址，首查网络超时后要等 6 小时下一轮。
// 清单网络失败后应在几分钟内自己再查（最多两次）；验签失败不重试（换个时间也不会变成真的）。
test('D40：清单网络失败后自动短间隔重试，成功即停', async (t) => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'upd-'))
  t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const ctx = { packaged: true, dataDir: root, appVersion: '0.11.0' }
  const good = signedManifestRoutes({ schema: 1, latestMajor: '0.11', channels: { '0.11': { latest: '0.11.0', components: [] } } })
  let hits = 0
  const routes = { ...good, '/manifest.json': () => { hits++; if (hits === 1) throw new Error('simulated stall'); return good['/manifest.json'] } }
  const s = http.createServer((req, res) => {
    const body = routes[req.url]
    if (!body) { res.writeHead(404).end(); return }
    try { const b = typeof body === 'function' ? body() : body; res.writeHead(200); res.end(b) } catch (e) { req.socket.destroy() }
  })
  await new Promise(r => s.listen(0, '127.0.0.1', r))
  t.after(() => s.close())
  testEnv(t, `http://127.0.0.1:${s.address().port}`, pubPem)

  const events = []
  // fetchRetryDelaysMs: [] - this test is about the retry between checks, not the one inside a check (db#2389)
  const svc = createUpdateService(ctx, { extractTar, retryDelaysMs: [30, 30], fetchRetryDelaysMs: [], onEvent: (e) => events.push(e.type) })
  t.after(() => svc.stop())
  const first = await svc.check()
  assert.strictEqual(first.phase, 'idle', 'a background check that cannot reach the manifest is not an incomplete update (db#2160)')
  assert.ok(first.error, 'the failure is still recorded')
  await new Promise(r => setTimeout(r, 400))
  assert.strictEqual(hits, 2, 'retried once by itself, then stopped after success')
  assert.ok(events.includes('up-to-date'), events.join(','))
})

test('D40：验签失败不触发短间隔重试', async (t) => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'upd-'))
  t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const ctx = { packaged: true, dataDir: root, appVersion: '0.11.0' }
  const evil = crypto.generateKeyPairSync('ed25519')
  let hits = 0
  const routes = signedManifestRoutes({ schema: 1, latestMajor: '0.11', channels: { '0.11': { latest: '0.11.9', components: [] } } }, {}, evil.privateKey)
  const bytes = routes['/manifest.json']
  routes['/manifest.json'] = () => { hits++; return bytes }
  const { server, origin } = await serve(routes)
  t.after(() => server.close())
  testEnv(t, origin, pubPem)
  const svc = createUpdateService(ctx, { extractTar, retryDelaysMs: [30, 30] })
  t.after(() => svc.stop())
  const state = await svc.check()
  assert.match(state.error, /验签失败/)
  await new Promise(r => setTimeout(r, 300))
  assert.strictEqual(hits, 1, 'a bad signature is not retried early')
})

// 0.94.0: the cn mirror sent installers at ~13 KB/s. A steady trickle never trips the 30 s socket idle timeout,
// so the client never moved on to GitHub. A source with a fallback after it must give way when it is too slow.
function dripRoute(body, everyMs) {
  return (req, res) => {
    res.writeHead(200, { 'content-length': body.length })
    let i = 0
    const timer = setInterval(() => {
      if (res.destroyed) return clearInterval(timer)
      res.write(body.subarray(i, i + 1))
      if (++i >= body.length) { clearInterval(timer); res.end() }
    }, everyMs)
    res.on('close', () => clearInterval(timer))
  }
}

function slowFallbackServer(t, routes) {
  const hits = []
  const s = http.createServer((req, res) => {
    hits.push(req.url)
    const body = new Map(Object.entries(routes)).get(req.url)
    if (body === undefined) return void res.writeHead(404).end()
    if (typeof body === 'function') return body(req, res)
    res.writeHead(200).end(body)
  })
  return new Promise(resolve => s.listen(0, '127.0.0.1', () => {
    t.after(() => { s.closeAllConnections(); s.close() })
    resolve({ origin: `http://127.0.0.1:${s.address().port}`, hits })
  }))
}

function fastRateRule(t) {
  const { FALLBACK_RATE } = require('../main/services/update-service')
  const saved = { ...FALLBACK_RATE }
  Object.assign(FALLBACK_RATE, { minBytesPerSec: 20, rateWindowMs: 300 })
  t.after(() => Object.assign(FALLBACK_RATE, saved))
}

test('完整更新：慢镜像（持续细流）低于最低速率时换下一个地址，哈希照验', async (t) => {
  fastRateRule(t)
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'full-slow-'))
  t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const asset = Buffer.from('synthetic signed installer, a slow mirror must not hold it hostage')
  const routes = {}
  const { origin, hits } = await slowFallbackServer(t, routes)
  Object.assign(routes, signedManifestRoutes({ schema: 1, latestMajor: '0.12', channels: {
    '0.12': { latest: '0.12.2', installers: { 'darwin-arm64': { version: '0.12.2', size: asset.length,
      sha256: crypto.createHash('sha256').update(asset).digest('hex'), urls: [origin + '/mirror.dmg', origin + '/github.dmg'] } } }
  } }, { '/mirror.dmg': dripRoute(asset, 100), '/github.dmg': asset }))
  testEnv(t, origin, pubPem)
  const prepared = []
  const svc = createUpdateService({ packaged: true, dataDir: root, appVersion: '0.11.0', platform: 'darwin', arch: 'arm64' }, {
    prepareInstaller: async (file, version) => { prepared.push({ bytes: fs.readFileSync(file), version }) }
  })
  const started = Date.now()
  const state = await svc.check()
  assert.equal(state.phase, 'ready', state.error)
  assert.ok(hits.includes('/github.dmg'), 'fell back to the next URL')
  assert.deepEqual(prepared, [{ bytes: asset, version: '0.12.2' }])
  assert.ok(Date.now() - started < 3000, 'did not wait for the trickle to finish')
})

test('补丁：慢镜像低于最低速率时换下一个地址，sha256 照验', async (t) => {
  fastRateRule(t)
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'upd-slow-'))
  t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const ctx = { packaged: true, dataDir: root, appVersion: '0.11.0' }
  const jarTar = makeTarGz({ 'app.jar': 'patched-jar-bytes' }, root)
  const routes = {}
  const { origin, hits } = await slowFallbackServer(t, routes)
  Object.assign(routes, signedManifestRoutes({ schema: 1, latestMajor: '0.11', channels: { '0.11': { latest: '0.11.2', components: [
    { name: 'backend-app', version: '0.11.2', sha256: crypto.createHash('sha256').update(jarTar).digest('hex'), size: jarTar.length,
      urls: [origin + '/mirror.tar.gz', origin + '/github.tar.gz'] }
  ] } } }, { '/mirror.tar.gz': dripRoute(jarTar, 100), '/github.tar.gz': jarTar }))
  testEnv(t, origin, pubPem)
  const svc = createUpdateService(ctx, { extractTar })
  const state = await svc.check()
  assert.equal(state.phase, 'ready', state.error)
  assert.ok(hits.includes('/github.tar.gz'), 'fell back to the next URL')
  assert.strictEqual(fs.readFileSync(path.join(overlay.componentDir(ctx, 'backend-app'), 'app.jar'), 'utf8'), 'patched-jar-bytes')
})

test('最后一个地址不受最低速率约束：慢线路也能下完', async (t) => {
  fastRateRule(t)
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'full-slow-last-'))
  t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const asset = Buffer.from('slow but only source')
  const routes = {}
  const { origin } = await slowFallbackServer(t, routes)
  Object.assign(routes, signedManifestRoutes({ schema: 1, latestMajor: '0.12', channels: {
    '0.12': { latest: '0.12.2', installers: { 'darwin-arm64': { version: '0.12.2', size: asset.length,
      sha256: crypto.createHash('sha256').update(asset).digest('hex'), urls: [origin + '/only.dmg'] } } }
  } }, { '/only.dmg': dripRoute(asset, 60) }))
  testEnv(t, origin, pubPem)
  const prepared = []
  const svc = createUpdateService({ packaged: true, dataDir: root, appVersion: '0.11.0', platform: 'darwin', arch: 'arm64' }, {
    prepareInstaller: async (file, version) => { prepared.push({ bytes: fs.readFileSync(file), version }) }
  })
  const state = await svc.check()
  assert.equal(state.phase, 'ready', state.error)
  assert.deepEqual(prepared, [{ bytes: asset, version: '0.12.2' }])
})

test('慢镜像被丢弃后，后面的地址连不上：回到慢镜像不设下限下完（大陆用户 GitHub 不通）', async (t) => {
  fastRateRule(t)
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'full-slow-back-'))
  t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const asset = Buffer.from('slow mirror is still better than none')
  const refused = await new Promise(resolve => { const s = http.createServer(); s.listen(0, '127.0.0.1', () => { const port = s.address().port; s.close(() => resolve(`http://127.0.0.1:${port}/github.dmg`)) }) })
  const routes = {}
  const { origin, hits } = await slowFallbackServer(t, routes)
  Object.assign(routes, signedManifestRoutes({ schema: 1, latestMajor: '0.12', channels: {
    '0.12': { latest: '0.12.2', installers: { 'darwin-arm64': { version: '0.12.2', size: asset.length,
      sha256: crypto.createHash('sha256').update(asset).digest('hex'), urls: [origin + '/slower.dmg', origin + '/mirror.dmg', refused] } } }
  } }, { '/slower.dmg': dripRoute(asset, 400), '/mirror.dmg': dripRoute(asset, 100) }))
  testEnv(t, origin, pubPem)
  const prepared = []
  const svc = createUpdateService({ packaged: true, dataDir: root, appVersion: '0.11.0', platform: 'darwin', arch: 'arm64' }, {
    prepareInstaller: async (file, version) => { prepared.push({ bytes: fs.readFileSync(file), version }) }
  })
  const state = await svc.check()
  assert.equal(state.phase, 'ready', state.error)
  assert.deepEqual(prepared, [{ bytes: asset, version: '0.12.2' }])
  // both mirrors were dropped by the floor; the faster one is retried first and completes
  assert.deepEqual(hits.filter(h => h.endsWith('.dmg')), ['/slower.dmg', '/mirror.dmg', '/mirror.dmg'])
})

// db#2160: right after a successful update the relaunched app's check failed (GitHub unreachable from the mainland)
// and the top bar said 「更新未完成」 with nothing pending.
test('db#2160: a background check that cannot reach the manifest stays quiet; Retry still reports it', async (t) => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'upd-'))
  t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const { server, origin } = await serve({})            // every URL 404s: the manifest is unreachable
  t.after(() => server.close())
  testEnv(t, origin, pubPem)
  const events = []
  const svc = createUpdateService({ packaged: true, dataDir: root, appVersion: '0.94.1' }, { extractTar, retryDelaysMs: [], onEvent: (e) => events.push(e.state.phase) })
  t.after(() => svc.stop())
  const background = await svc.check()
  assert.strictEqual(background.phase, 'idle')
  assert.strictEqual(background.available, null)
  assert.ok(!events.includes('error'), 'no error phase is ever broadcast: ' + events.join(','))
  const retry = await svc.check({ interactive: true })
  assert.strictEqual(retry.phase, 'error', 'the user asked: a failed check is shown')
  assert.ok(retry.error)
})

test('db#2160: a failed installer download is still an incomplete update', async (t) => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'upd-'))
  t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const routes = signedManifestRoutes({ schema: 1, latestMajor: '0.95', channels: { '0.95': { latest: '0.95.0', installers: { 'darwin-arm64': {
    version: '0.95.0', size: 4, sha256: 'a'.repeat(64), urls: ['/missing.dmg'] } } } } })
  const { server, origin } = await serve(routes)
  t.after(() => server.close())
  testEnv(t, origin, pubPem)
  const svc = createUpdateService({ packaged: true, dataDir: root, appVersion: '0.94.1', platform: 'darwin', arch: 'arm64' }, {
    extractTar, retryDelaysMs: [], prepareInstaller: async () => {} })
  t.after(() => svc.stop())
  const state = await svc.check()
  assert.strictEqual(state.phase, 'error')
})

// db#2161: the ~500 MB full installer stayed in updates/installer after the update was installed.
test('db#2161: start() removes a leftover full installer unless a Windows install helper is still running', async (t) => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'upd-'))
  t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const dir = path.join(root, 'updates', 'installer')
  const put = (name) => { fs.mkdirSync(dir, { recursive: true }); fs.writeFileSync(path.join(dir, name), 'installer-bytes') }
  const ctx = { packaged: true, dataDir: root, appVersion: '0.94.1', env: { AWD_DISABLE_UPDATES: '1' }, argv: [] }

  put('update.dmg'); put('update.exe')
  let svc = createUpdateService(ctx, {}); svc.start(); svc.stop()
  assert.ok(!fs.existsSync(path.join(dir, 'update.dmg')) && !fs.existsSync(path.join(dir, 'update.exe')), 'leftovers removed')
  assert.match(fs.readFileSync(path.join(root, 'logs', 'update.log'), 'utf8'), /installer-removed/)

  put('update.exe')
  fs.writeFileSync(path.join(dir, 'installing.json'), JSON.stringify({ helperPid: process.pid }))   // a live helper
  svc = createUpdateService(ctx, {}); svc.start(); svc.stop()
  assert.ok(fs.existsSync(path.join(dir, 'update.exe')), 'kept while the install helper runs')

  fs.writeFileSync(path.join(dir, 'installing.json'), JSON.stringify({ helperPid: 2 ** 22 + 12345 }))  // no such process
  svc = createUpdateService(ctx, {}); svc.start(); svc.stop()
  assert.ok(!fs.existsSync(path.join(dir, 'update.exe')), 'removed once the helper is gone')
})

test('db#2160: three background manifest rejections in a row set verifyBlocked (calm Settings note); a good check clears it', async (t) => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'upd-'))
  t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const evil = crypto.generateKeyPairSync('ed25519')
  const manifest = { schema: 1, latestMajor: '0.94', channels: { '0.94': { latest: '0.94.1', components: [] } } }
  const bad = signedManifestRoutes(manifest, {}, evil.privateKey)
  const good = signedManifestRoutes(manifest)
  let current = bad
  const routes = { '/manifest.json': () => current['/manifest.json'], '/manifest.json.sig': () => current['/manifest.json.sig'] }
  const { server, origin } = await serve(routes)
  t.after(() => server.close())
  testEnv(t, origin, pubPem)
  const phases = []
  const svc = createUpdateService({ packaged: true, dataDir: root, appVersion: '0.94.1' }, { extractTar, retryDelaysMs: [], onEvent: (e) => phases.push(e.state.phase) })
  t.after(() => svc.stop())
  let state
  for (let i = 1; i <= 3; i++) {
    state = await svc.check()
    assert.strictEqual(state.phase, 'idle', 'never 「更新未完成」')
    assert.strictEqual(state.verifyBlocked, i >= 3, `after ${i} rejection(s)`)
  }
  assert.ok(!phases.includes('error'))
  current = good
  state = await svc.check()
  assert.strictEqual(state.verifyBlocked, false, 'a verified manifest clears the note')
  assert.strictEqual(state.error, null)
})

// The update channel belongs to the brand (brand/README.md): its own addresses, key and manifests.
const { brand } = require('../main/brand')
const { loadBrand, resolveBrand } = require('../../brand/tools/lib/brand.cjs')
const acme = () => resolveBrand(loadBrand({ dir: path.join(__dirname, '../../brand/fixtures/acme') }))

/** Runs the rest of the test as another brand, or with some of the brand's values changed. */
function asBrand(t, values) {
  const saved = { ...brand }
  const savedEnv = process.env.AWD_BUILD_PROFILE
  delete process.env.AWD_BUILD_PROFILE
  Object.assign(brand, values)
  t.after(() => {
    for (const k of Object.keys(brand)) if (!(k in saved)) delete brand[k]
    Object.assign(brand, saved)
    if (savedEnv !== undefined) process.env.AWD_BUILD_PROFILE = savedEnv
  })
}

function withoutUrlOverride(t) {
  const saved = process.env.CHECKBA_UPDATE_MANIFEST_URL
  delete process.env.CHECKBA_UPDATE_MANIFEST_URL
  t.after(() => { if (saved !== undefined) process.env.CHECKBA_UPDATE_MANIFEST_URL = saved })
}

test('the default brand checks the same two addresses with the same key as before', (t) => {
  withoutUrlOverride(t)
  const { manifestUrls, UPDATE_PUBKEY_PEM } = require('../main/services/update-service')
  const mirror = 'https://www.aiworkdeck.com/update/desktop/manifest.json'
  const github = 'https://github.com/AI-WorkDeck/aiworkdeck/releases/latest/download/manifest.json'
  for (const site of ['cn', null]) assert.deepStrictEqual(manifestUrls(site), [mirror, github])
  assert.deepStrictEqual(manifestUrls('intl', Date.parse('2026-12-23T00:00:00Z')), [github, mirror])
  assert.equal(UPDATE_PUBKEY_PEM.replace(/\r\n/g, '\n'), '-----BEGIN PUBLIC KEY-----\nMCowBQYDK2VwAyEARzNmFaY6rOsiGPnduwi+O09OROxpYidwiQNLUXksFMs=\n-----END PUBLIC KEY-----')
})

test('another brand checks only its own feed; one without a feed makes no request at all', async (t) => {
  withoutUrlOverride(t)
  const { manifestUrls, updatesDisabledReason } = require('../main/services/update-service')
  asBrand(t, acme())
  for (const site of ['cn', 'intl', null]) assert.deepStrictEqual(manifestUrls(site), ['https://www.acmedesk.example/update/desktop/manifest.json'])
  assert.equal(updatesDisabledReason({}, ['app']), null)

  brand.update = { enabled: false }
  for (const site of ['cn', 'intl', null]) assert.deepStrictEqual(manifestUrls(site), [])
  assert.equal(updatesDisabledReason({}, ['app']), 'no-update-feed')
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'upd-'))
  t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  fs.writeFileSync(path.join(root, 'site.json'), '{"site":"cn"}')
  const requests = []
  for (const mod of [require('http'), require('https')]) {
    for (const fn of ['get', 'request']) t.mock.method(mod, fn, (...args) => { requests.push(args[0]); throw new Error('no network in this test') })
  }
  const svc = createUpdateService({ packaged: true, dataDir: root, appVersion: '0.98.0', env: {}, argv: ['app'] }, { extractTar })
  svc.start()
  const state = await svc.check({ interactive: true })
  svc.stop()
  assert.equal(state.disabled, true)
  assert.deepStrictEqual(requests, [])
})

/** One check of a signed manifest, by the running brand. */
async function manifestCheck(t, { fields = {}, signWith = privateKey, keyFile = true, routes, appVersion = '0.11.0' }) {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'upd-'))
  t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const manifest = { schema: 1, latestMajor: '0.11', channels: { '0.11': { latest: '0.11.0', components: [] } }, ...fields }
  const { server, origin } = await serve(routes || signedManifestRoutes(manifest, {}, signWith))
  t.after(() => server.close())
  testEnv(t, origin, pubPem)
  if (!keyFile) delete process.env.CHECKBA_UPDATE_PUBKEY_FILE
  const svc = createUpdateService({ packaged: true, dataDir: root, appVersion }, { extractTar })
  const s = await svc.check({ interactive: true })
  return { ...s, overlayDir: path.join(root, 'overlay') }
}

test('a manifest of another brand is refused, whoever signed it', async (t) => {
  let s = await manifestCheck(t, {})
  assert.notEqual(s.phase, 'error', String(s.error))
  s = await manifestCheck(t, { fields: { brand: 'aiworkdeck' } })
  assert.notEqual(s.phase, 'error', String(s.error))
  s = await manifestCheck(t, { fields: { brand: 'acme' } })
  assert.match(String(s.error), /manifest brand acme != aiworkdeck/)

  asBrand(t, acme())
  s = await manifestCheck(t, {})
  assert.match(String(s.error), /manifest brand \(none\) != acme/, 'a default manifest carries no brand')
  s = await manifestCheck(t, { fields: { brand: 'acme' } })
  assert.notEqual(s.phase, 'error', String(s.error))
  s = await manifestCheck(t, { fields: { brand: 'acme' }, keyFile: false })
  assert.match(String(s.error), /验签失败/, 'signed with a key that is not this brand\'s')
})

test('a clean build rejects a signed standard manifest; standard rejects a clean one', async (t) => {
  let s = await manifestCheck(t, { fields: { profile: 'clean' } })
  assert.match(String(s.error), /profile clean != standard/)
  asBrand(t, { features: { ...brand.features, buildProfile: 'clean' } })
  s = await manifestCheck(t, {})
  assert.match(String(s.error), /profile standard != clean/)
  s = await manifestCheck(t, { fields: { profile: 'clean' } })
  assert.notEqual(s.phase, 'error', String(s.error))
})

// The lists as CI writes them, not hand-made ones: clean (build-clean-feed) against public (build-patch-assets).
const testKeyPem = privateKey.export({ type: 'pkcs8', format: 'pem' })
const listRoutes = (dir) => ({
  '/manifest.json': fs.readFileSync(path.join(dir, 'manifest.json')),
  '/manifest.json.sig': fs.readFileSync(path.join(dir, 'manifest.json.sig'))
})
function tmpDir(t) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'feed-'))
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }))
  return dir
}

test('clean list from CI: says only that 0.98.0 is the latest; clean build takes it, public build rejects it', async (t) => {
  const { buildCleanFeed } = require('../scripts/build-clean-feed')
  const out = tmpDir(t)
  buildCleanFeed({ version: '0.98.0', outDir: out, signingKey: testKeyPem, publicKeyPem: pubPem })
  const list = JSON.parse(fs.readFileSync(path.join(out, 'manifest.json'), 'utf8'))
  delete list.generatedAt
  assert.deepStrictEqual(list, {
    schema: 1,
    profile: 'clean',
    latestMajor: '0.98',
    majorDownloadPage: 'https://www.aiworkdeck.com/about',
    channels: { '0.98': { latest: '0.98.0', components: [] } }
  })

  asBrand(t, { features: { ...brand.features, buildProfile: 'clean' } })
  let s = await manifestCheck(t, { routes: listRoutes(out) })
  assert.notEqual(s.phase, 'error', String(s.error))
  brand.features = { ...brand.features, buildProfile: 'standard' }
  s = await manifestCheck(t, { routes: listRoutes(out) })
  assert.equal(s.phase, 'error')
  assert.match(String(s.error), /profile clean != standard/)
})

// Review of 47417f7f (dev-board#1941): a clean list for 0.98.1 made a clean 0.98.0 client take the same-major patch
// path, activate an empty component set and report 0.98.1 as installed. The list is an announcement only, so the
// generator writes only X.Y.0 lists, and no list it can write makes a same-major client activate anything.
test('clean list never makes a clean client of the same major activate a patch (0.98.0 -> 0.98.1)', async (t) => {
  const { buildCleanFeed } = require('../scripts/build-clean-feed')
  asBrand(t, { features: { ...brand.features, buildProfile: 'clean' } })
  for (const version of ['0.98.0', '0.98.1']) {
    const out = tmpDir(t)
    try {
      buildCleanFeed({ version, outDir: out, signingKey: testKeyPem, publicKeyPem: pubPem })
    } catch (e) {
      assert.equal(version, '0.98.1', `the generator refused ${version}: ${e.message}`)
      assert.match(e.message, /X\.Y\.0/)
      assert.ok(!fs.existsSync(path.join(out, 'manifest.json')), 'a refused list is not written')
      continue
    }
    const s = await manifestCheck(t, { routes: listRoutes(out), appVersion: '0.98.0' })
    assert.notEqual(s.phase, 'error', String(s.error))
    assert.notEqual(s.phase, 'ready', `list ${version}: nothing to install, the client must not report an update ready`)
    assert.equal(s.effectiveVersion, '0.98.0', `list ${version}: the client must stay on its own version`)
    assert.ok(!fs.existsSync(path.join(s.overlayDir, '0.98', 'current.json')), `list ${version}: no overlay activated`)
  }
})

test('public list from CI: clean build rejects it', async (t) => {
  const dir = tmpDir(t)
  for (const [rel, text] of [['app.jar', 'jar'], ['zeta/editor.html', '<html></html>']]) {
    fs.mkdirSync(path.dirname(path.join(dir, rel)), { recursive: true })
    fs.writeFileSync(path.join(dir, rel), text)
  }
  writeFrontend(path.join(dir, 'h5'))
  const built = spawnSync(process.execPath, [path.join(__dirname, '../scripts/build-patch-assets.js'),
    '--version', '0.98.0', '--backend', path.join(dir, 'app.jar'), '--h5', path.join(dir, 'h5'),
    '--zeta', path.join(dir, 'zeta'), '--out', path.join(dir, 'out')],
  { encoding: 'utf8' })
  assert.equal(built.status, 0, built.stderr)
  const list = path.join(dir, 'out/manifest.json')
  assert.ok(!fs.existsSync(list + '.sig'), 'the build does not sign')
  fs.writeFileSync(list + '.sig', crypto.sign(null, fs.readFileSync(list), privateKey).toString('base64'))

  asBrand(t, { features: { ...brand.features, buildProfile: 'clean' } })
  const s = await manifestCheck(t, { routes: listRoutes(path.join(dir, 'out')) })
  assert.equal(s.phase, 'error')
  assert.match(String(s.error), /profile standard != clean/)
})

test('clean list is not written when the key does not match the key in the app', (t) => {
  const { buildCleanFeed } = require('../scripts/build-clean-feed')
  const out = path.join(tmpDir(t), 'feed')
  assert.throws(() => buildCleanFeed({ version: '0.98.0', outDir: out, signingKey: testKeyPem }), /不匹配/)
  assert.ok(!fs.existsSync(out))
})

test('the manifest is verified with the key of the packaged brand', async (t) => {
  const own = crypto.generateKeyPairSync('ed25519')
  asBrand(t, { keys: { ...brand.keys, update: own.publicKey.export({ type: 'spki', format: 'pem' }) } })
  let s = await manifestCheck(t, { signWith: own.privateKey, keyFile: false })
  assert.notEqual(s.phase, 'error', String(s.error))
  s = await manifestCheck(t, { keyFile: false })
  assert.match(String(s.error), /验签失败/)
})

// A licensee numbers its builds of our X.Y.Z as X.Y.Z-<brand id>.<n>, passed at build time.
test('licensee versions order by build number; every other suffix stays invalid', (t) => {
  const script = `const o = require('./main/services/overlay')
    const c = (a, b) => o.compareVersions(a, b)
    console.log(JSON.stringify([
      c('0.98.0-acme.2', '0.98.0-acme.1'), c('0.98.0-acme.10', '0.98.0-acme.9'), c('0.98.1-acme.1', '0.98.0-acme.2'),
      c('0.98.0-acme.1', '0.98.0'), c('0.98.1', '0.98.0-acme.7'),
      c('0.98.0-rc.1', '0.98.0'), c('0.98.0-other.9', '0.98.0-acme.1'), c('0.98.0-acme', '0.98.0'),
      o.majorOf('0.98.0-acme.2'), o.majorOf('0.98.0-rc.1'),
    ]))`
  const run = (dir) => JSON.parse(require('child_process').execFileSync(process.execPath, ['-e', script], {
    cwd: path.join(__dirname, '..'), env: { ...process.env, AWD_BRAND_DIR: dir }, encoding: 'utf8' }))
  assert.deepStrictEqual(run(path.join(__dirname, '../../brand/fixtures/acme')), [1, 1, 1, 1, 1, -1, -1, -1, '0.98', null])
  assert.deepStrictEqual(run(''), [0, 0, 0, -1, 1, -1, 0, -1, null, null], 'the default brand knows no suffix of another brand')
  // validate refuses such an id; if it gets this far, a release candidate still stays older
  const rcBrand = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-rc-brand-'))
  t.after(() => fs.rmSync(rcBrand, { recursive: true, force: true }))
  fs.cpSync(path.join(__dirname, '../../brand/fixtures/acme'), rcBrand, { recursive: true })
  fs.writeFileSync(path.join(rcBrand, 'brand.json'), JSON.stringify({ ...JSON.parse(fs.readFileSync(path.join(rcBrand, 'brand.json'), 'utf8')), id: 'rc' }))
  assert.equal(run(rcBrand)[5], -1)
  for (const [a, b, want] of [['0.98.0', '0.97.9', 1], ['0.98.0', '0.98.0', 0], ['0.9.10', '0.9.9', 1], ['1.0.0', '0.99.99', 1]]) assert.equal(overlay.compareVersions(a, b), want)
})

// dev-board#2389: from Beijing the GitHub manifest resets the first connection or two. One check tries again after
// short pauses before it fails; only network failures are retried, never a rejected signature or a 4xx.
function flakyManifestServer(t, { resets, manifest, signWith = privateKey, status = 200 }) {
  const good = signedManifestRoutes(manifest || { schema: 1, latestMajor: '0.94', channels: { '0.94': { latest: '0.94.1', components: [] } } }, {}, signWith)
  const hits = { manifest: 0 }
  const s = http.createServer((req, res) => {
    if (req.url === '/manifest.json') {
      hits.manifest++
      if (hits.manifest <= resets) { req.socket.destroy(); return }
      if (status !== 200) { res.writeHead(status).end(); return }
    }
    const body = good[req.url]
    if (!body) { res.writeHead(404).end(); return }
    res.writeHead(200); res.end(body)
  })
  return new Promise(resolve => s.listen(0, '127.0.0.1', () => {
    t.after(() => s.close())
    testEnv(t, `http://127.0.0.1:${s.address().port}`, pubPem)
    resolve(hits)
  }))
}

function quietService(t, hooks = {}) {
  asBrand(t, {})   // a standard build, whatever stamp an earlier test left on the shared package.json object
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'upd-'))
  t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const svc = createUpdateService({ packaged: true, dataDir: root, appVersion: '0.94.1' }, { extractTar, retryDelaysMs: [], fetchRetryDelaysMs: [20, 40], ...hooks })
  t.after(() => svc.stop())
  return { svc, root }
}

test('db#2389: two connection resets on the manifest are ridden out inside one check', async (t) => {
  const hits = await flakyManifestServer(t, { resets: 2 })
  const { svc, root } = quietService(t)
  const r = await svc.check({ interactive: true })
  assert.strictEqual(r.error, null, 'the user asked and the third try worked: no error shown')
  assert.notStrictEqual(r.phase, 'error')
  assert.ok(r.checkedAt, 'the check completed')
  assert.strictEqual(hits.manifest, 3)
  const log = fs.readFileSync(path.join(root, 'logs', 'update.log'), 'utf8')
  assert.strictEqual((log.match(/"manifest-retry"/g) || []).length, 2, log)
})

test('db#2389: a manifest that keeps resetting fails after the retries, and a manual check shows it', async (t) => {
  const hits = await flakyManifestServer(t, { resets: 99 })
  const { svc } = quietService(t)
  const r = await svc.check({ interactive: true })
  assert.strictEqual(r.phase, 'error')
  assert.ok(r.error)
  assert.strictEqual(hits.manifest, 3, 'one try plus two retries, no more')
})

test('db#2389: a rejected signature or a 404 is not retried inside the check', async (t) => {
  const other = crypto.generateKeyPairSync('ed25519').privateKey
  const bad = await flakyManifestServer(t, { resets: 0, signWith: other })
  let r = await quietService(t).svc.check({ interactive: true })
  assert.strictEqual(r.phase, 'error')
  assert.strictEqual(bad.manifest, 1, 'signature rejected: no retry')
  const missing = await flakyManifestServer(t, { resets: 0, status: 404 })
  r = await quietService(t).svc.check({ interactive: true })
  assert.strictEqual(r.phase, 'error')
  assert.strictEqual(missing.manifest, 1, '404: no retry')
})

// dev-board#2482: an intl install on a mainland-China network: GitHub resets the connection, so the check must fall
// through to the mainland copy of the same signed manifest (same built-in key) instead of never updating.
test('db#2482: intl falls back to the mainland manifest when GitHub resets the connection', async (t) => {
  const https = require('https')
  asBrand(t, {})   // standard build
  const good = signedManifestRoutes({ schema: 1, latestMajor: '0.94', channels: { '0.94': { latest: '0.94.1', components: [] } } })
  const hits = []
  const s = http.createServer((req, res) => {
    hits.push(req.url)
    if (req.url.startsWith('/github/')) { req.socket.destroy(); return }   // ECONNRESET on the client side
    const body = good[req.url.replace(/^\/mainland/, '')]
    if (!body) { res.writeHead(404).end(); return }
    res.writeHead(200); res.end(body)
  })
  await new Promise(r => s.listen(0, '127.0.0.1', r))
  t.after(() => s.close())
  const origin = `http://127.0.0.1:${s.address().port}`
  // Route the real default hosts to the local server; nothing leaves the machine.
  t.mock.method(https, 'get', (u, opts, cb) => {
    const url = new URL(u)
    const tail = url.pathname.split('/').pop()
    const prefix = url.host === 'github.com' ? '/github/' : url.host === 'www.aiworkdeck.com' ? '/mainland/' : null
    if (!prefix) throw new Error(`unexpected host in test: ${url.host}`)
    return http.get(new URL(origin + prefix + tail), opts, cb)
  })
  const saved = process.env.CHECKBA_UPDATE_MANIFEST_URL
  delete process.env.CHECKBA_UPDATE_MANIFEST_URL
  const keyFile = path.join(os.tmpdir(), `upd-pub-${process.pid}-${Math.random().toString(36).slice(2)}.pem`)
  fs.writeFileSync(keyFile, pubPem)
  process.env.CHECKBA_UPDATE_PUBKEY_FILE = keyFile
  t.after(() => {
    if (saved !== undefined) process.env.CHECKBA_UPDATE_MANIFEST_URL = saved
    delete process.env.CHECKBA_UPDATE_PUBKEY_FILE
    fs.rmSync(keyFile, { force: true })
  })
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'upd-'))
  t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  fs.writeFileSync(path.join(root, 'site.json'), JSON.stringify({ site: 'intl', chosenBy: 'user' }))
  const svc = createUpdateService({ packaged: true, dataDir: root, appVersion: '0.94.1', now: () => require('../main/services/update-service').INTL_MAINLAND_FALLBACK_FROM }, { extractTar, retryDelaysMs: [], fetchRetryDelaysMs: [] })
  t.after(() => svc.stop())
  const r = await svc.check({ interactive: true })
  assert.strictEqual(r.error, null, String(r.error))
  assert.notStrictEqual(r.phase, 'error')
  assert.ok(r.checkedAt, 'the check completed')
  assert.deepStrictEqual(hits, ['/github/manifest.json', '/mainland/manifest.json', '/mainland/manifest.json.sig'], 'GitHub first, then the mainland copy')
})

test('db#2482: the intl mainland fallback starts at INTL_MAINLAND_FALLBACK_FROM; before it intl uses GitHub only', () => {
  const { manifestUrls, INTL_MAINLAND_FALLBACK_FROM } = require('../main/services/update-service')
  const saved = process.env.CHECKBA_UPDATE_MANIFEST_URL
  delete process.env.CHECKBA_UPDATE_MANIFEST_URL
  try {
    const gh = 'https://github.com/AI-WorkDeck/aiworkdeck/releases/latest/download/manifest.json'
    const cn = 'https://www.aiworkdeck.com/update/desktop/manifest.json'
    assert.ok(Number.isFinite(INTL_MAINLAND_FALLBACK_FROM))
    assert.deepStrictEqual(manifestUrls('intl', INTL_MAINLAND_FALLBACK_FROM - 1), [gh])
    assert.deepStrictEqual(manifestUrls('intl', INTL_MAINLAND_FALLBACK_FROM), [gh, cn])
    // cn never depends on the gate
    assert.deepStrictEqual(manifestUrls('cn', INTL_MAINLAND_FALLBACK_FROM - 1), [cn, gh])
  } finally {
    if (saved !== undefined) process.env.CHECKBA_UPDATE_MANIFEST_URL = saved
  }
})
