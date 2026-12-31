// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#74 稳定性审计：loadPrevManifest 原先把"拉不到上一版 manifest"一律
// 吞成 null 并打印一条"首个补丁版本属正常"的告警。CI 每次 tag 构建都用
// --prev https://www.aiworkdeck.com/update/desktop/manifest.json，只要遇上一次网络
// 抖动 / 15s 超时 / nginx reload 期间的 5xx，生成的 manifest 就只剩当前大版本一条
// 通道（channels 从 {} 起算，latestMajor/majorDownloadPage/telemetryUrl 也回落默认
// 值），随后被 update-mirror-sync.sh 原子替换到线上，旧大版本用户静默失去增量更新。
//
// 口径：首个版本不传 --prev。传了就必须拿到清单和它的 .sig，并用品牌的更新公钥验过；404、签名缺失或不对、
// 品牌或档位不符都立刻停，网络失败重试后停。

const test = require('node:test')
const assert = require('node:assert')
const fs = require('fs')
const os = require('os')
const path = require('path')
const http = require('http')
const crypto = require('crypto')
const { spawnSync } = require('node:child_process')
const { writeFrontend, code: frontendCode } = require('../../frontend/tests/build/vue-shared-fixture.cjs')

const { loadPrevManifest, checkOrigins, buildManifest, releaseUrls, releaseNotesUrl } = require('../scripts/build-patch-assets')

const own = crypto.generateKeyPairSync('ed25519')
const FAST = { attempts: 3, retryDelayMs: 5, publicKey: own.publicKey }
const sign = (bytes, key = own.privateKey) => crypto.sign(null, Buffer.from(bytes), key).toString('base64') + '\n'

test('patch CLI rejects an old frontend before writing assets', t => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'patch-frontend-gate-'))
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }))
  writeFrontend(dir, frontendCode.replace('@vue/shared v3.5.44', '@vue/shared v3.4.21'))
  const out = path.join(dir, 'output')
  const result = spawnSync(process.execPath, [path.resolve(__dirname, '../scripts/build-patch-assets.js'),
    '--version', '0.99.0', '--backend', 'unused.jar', '--h5', dir, '--zeta', dir, '--out', out], { encoding: 'utf8' })
  assert.strictEqual(result.status, 1)
  assert.match(result.stderr, /expected @vue\/shared 3.5.44/)
  assert.ok(!fs.existsSync(out))
})

// 起一个可编程的本地 http server，模拟镜像站的各种响应
function startServer(handler) {
  return new Promise((resolve) => {
    const srv = http.createServer(handler)
    srv.listen(0, '127.0.0.1', () => resolve({ srv, url: `http://127.0.0.1:${srv.address().port}/manifest.json` }))
  })
}

function localDir(t) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'patch-prev-'))
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }))
  return dir
}

const PREV = {
  schema: 1,
  latestMajor: '0.22',
  majorDownloadPage: 'https://www.aiworkdeck.com/start',
  telemetryUrl: 'https://addin.aiworkdeck.com/api/update/telemetry',
  channels: { '0.20': { latest: '0.20.3', components: [] }, '0.22': { latest: '0.22.0', components: [] } }
}

test('镜像 500：重试后抛错炸构建，绝不吞成 null', async (t) => {
  let hits = 0
  const { srv, url } = await startServer((req, res) => { hits++; res.writeHead(500); res.end('bad gateway') })
  t.after(() => srv.close())
  await assert.rejects(() => loadPrevManifest(url, FAST), /拉取失败，已重试 3 次/)
  assert.strictEqual(hits, 3, '应当重试满 3 次')
})

/** Serves one manifest and its signature. */
async function serve(t, manifest, sig = sign(manifest)) {
  const seen = []
  const { srv, url } = await startServer((req, res) => {
    seen.push(req.url)
    const body = req.url.endsWith('.sig') ? sig : manifest
    res.writeHead(body === null ? 404 : 200); res.end(body === null ? 'not found' : body)
  })
  t.after(() => srv.close())
  return { url, seen }
}

test('签名对：原样返回，channels/latestMajor 等字段完整', async (t) => {
  const { url, seen } = await serve(t, JSON.stringify(PREV))
  assert.deepStrictEqual(await loadPrevManifest(url, FAST), PREV)
  assert.deepStrictEqual(seen, ['/manifest.json', '/manifest.json.sig'])
})

test('清单被改一个字：立刻停，不重试', async (t) => {
  const text = JSON.stringify(PREV)
  const { url, seen } = await serve(t, text.replace('0.22.0', '0.22.1'), sign(text))
  await assert.rejects(() => loadPrevManifest(url, FAST), /签名不对/)
  assert.strictEqual(seen.length, 2)
})

test('别的钥匙签的、签名是空的或乱码：立刻停', async (t) => {
  const text = JSON.stringify(PREV)
  for (const sig of [sign(text, crypto.generateKeyPairSync('ed25519').privateKey), '', '<html>blocked</html>']) {
    const { url } = await serve(t, text, sig)
    await assert.rejects(() => loadPrevManifest(url, FAST), /签名不对/)
  }
})

test('签名文件缺（404 / 本地没有）：立刻停，不当成首个版本', async (t) => {
  const { url, seen } = await serve(t, JSON.stringify(PREV), null)
  await assert.rejects(() => loadPrevManifest(url, FAST), /manifest\.json\.sig 不存在/)
  assert.strictEqual(seen.length, 2)
  const fp = path.join(localDir(t), 'manifest.json')
  fs.writeFileSync(fp, JSON.stringify(PREV))
  await assert.rejects(() => loadPrevManifest(fp, FAST), /manifest\.json\.sig 不存在/)
})

test('不给公钥时用品牌的更新公钥', async (t) => {
  const { url } = await serve(t, JSON.stringify(PREV))
  await assert.rejects(() => loadPrevManifest(url, { ...FAST, publicKey: undefined }), /签名不对/)
})

test('传了 --prev 但清单不存在（404 / 本地没有）：停，首个版本不传 --prev', async (t) => {
  const { url, seen } = await serve(t, null, null)
  await assert.rejects(() => loadPrevManifest(url, FAST), /manifest\.json 不存在.*不传 --prev/)
  assert.strictEqual(seen.length, 1)
  await assert.rejects(() => loadPrevManifest(path.join(localDir(t), 'manifest.json'), FAST), /不存在/)
})

test('未传 --prev：返回 null（首个版本）', async () => {
  assert.strictEqual(await loadPrevManifest(undefined, FAST), null)
})

test('WAF 返回 200 + HTML：停', async (t) => {
  const { url } = await serve(t, '<html>blocked</html>', '<html>blocked</html>')
  await assert.rejects(() => loadPrevManifest(url, FAST), /签名不对/)
})

test('签名对但 schema、品牌或档位不符：立刻停', async (t) => {
  for (const [change, options, message] of [
    [{ schema: 2 }, {}, /schema 不是 1/],
    [{ brand: 'acme' }, {}, /品牌/],
    [{ profile: 'clean' }, {}, /档位/],
    [{}, { profile: 'clean' }, /档位/],
  ]) {
    const { url, seen } = await serve(t, JSON.stringify({ ...PREV, ...change }))
    await assert.rejects(() => loadPrevManifest(url, { ...FAST, ...options }), message)
    assert.strictEqual(seen.length, 2)
  }
  const { url } = await serve(t, JSON.stringify({ ...PREV, profile: 'clean' }))
  assert.strictEqual((await loadPrevManifest(url, { ...FAST, profile: 'clean' })).profile, 'clean')
})

test('第一次抖动、第二次成功：清单和签名都能重试救回', async (t) => {
  for (const flaky of ['/manifest.json', '/manifest.json.sig']) {
    let failed = false
    const { srv, url } = await startServer((req, res) => {
      if (req.url === flaky && !failed) { failed = true; res.writeHead(502); res.end('bad gateway'); return }
      const text = JSON.stringify(PREV)
      res.end(req.url.endsWith('.sig') ? sign(text) : text)
    })
    t.after(() => srv.close())
    assert.deepStrictEqual(await loadPrevManifest(url, FAST), PREV)
  }
})

test('签名一直取不到（5xx）：重试后停', async (t) => {
  const { srv, url } = await startServer((req, res) => {
    res.writeHead(req.url.endsWith('.sig') ? 503 : 200); res.end(JSON.stringify(PREV))
  })
  t.after(() => srv.close())
  await assert.rejects(() => loadPrevManifest(url, FAST), /拉取失败，已重试 3 次/)
})

test('本地路径：签名对才能读回上一版', async (t) => {
  const fp = path.join(localDir(t), 'manifest.json')
  fs.writeFileSync(fp, JSON.stringify(PREV))
  fs.writeFileSync(`${fp}.sig`, sign(JSON.stringify(PREV)))
  assert.deepStrictEqual(await loadPrevManifest(fp, FAST), PREV)
})

test('验签程序报错（公钥读不了）：停', async (t) => {
  const { url } = await serve(t, JSON.stringify(PREV))
  await assert.rejects(() => loadPrevManifest(url, { ...FAST, publicKey: 'not a key' }))
})

test('核对来历：本版对本次产出，旧版对上一版，三个组件各一个，其余都停', (t) => {
  const dir = localDir(t)
  const component = (name, version, text) => {
    const file = `patch-${name}-${version}.tar.gz`
    return { name, version, sha256: crypto.createHash('sha256').update(text).digest('hex'), size: text.length, contentHash: 'c', urls: releaseUrls('assets', version, file) }
  }
  fs.writeFileSync(path.join(dir, 'patch-backend-app-0.99.1.tar.gz'), 'new jar')
  const kept = component('frontend-h5', '0.99.0', 'old page'), wrapper = component('zetaoffice-wrapper', '0.99.0', 'old editor')
  const prev = { channels: { '0.98': { latest: '0.98.1', components: [component('backend-app', '0.98.1', 'x')] }, 0.99: { latest: '0.99.0', components: [component('backend-app', '0.99.0', 'old jar'), kept, wrapper] } } }
  const check = (change = () => {}, before = prev) => {
    const manifest = structuredClone({ channels: { ...prev.channels, 0.99: { latest: '0.99.1', components: [component('backend-app', '0.99.1', 'new jar'), kept, wrapper] } } })
    change(manifest.channels)
    checkOrigins(manifest, { version: '0.99.1', major: '0.99', dir, prev: before })
  }
  check()
  const refused = (change, message) => assert.throws(() => check(change), message)
  refused((c) => { c['0.99'].components[0].sha256 = '0'.repeat(64) }, /和本次产出的/)
  refused((c) => { c['0.99'].components[0].size++ }, /和本次产出的/)
  refused((c) => { c['0.99'].components[0].urls.push('https://files.example/a.tar.gz') }, /和本次产出的/)
  refused((c) => { c['0.99'].components[1].urls[0] = 'https://files.example/a.tar.gz' }, /frontend-h5 0\.99\.0 既不是本次产出，也不在上一版里/)
  refused((c) => { c['0.99'].components.push(component('extra', '0.99.1', 'x')) }, /extra 0\.99\.1 既不是本次产出/)
  refused((c) => { c['0.99'].components.push(c['0.99'].components[0]) }, /backend-app 0\.99\.1 既不是本次产出/)
  refused((c) => { c['0.99'].components.shift() }, /patch-backend-app-0\.99\.1\.tar\.gz 不在清单里/)
  refused((c) => { c['0.99'].components.pop() }, /各一个，实际是 backend-app、frontend-h5$/)
  refused((c) => { c['0.99'].components.push(kept) }, /各一个/)
  refused((c) => { c['0.99'].components.push(prev.channels['0.99'].components[0]) }, /各一个/)
  refused((c) => { c['0.98'].components[0].sha256 = '0'.repeat(64) }, /0\.98 通道和上一版不一致/)
  refused((c) => { c['0.97'] = c['0.98'] }, /0\.97 通道和上一版不一致/)
  refused((c) => { delete c['0.98'] }, /0\.98 通道和上一版不一致/)
  assert.throws(() => check(undefined, null), /0\.98 通道和上一版不一致/)
  for (const [key, latest] of [['0.99', '0.99.1'], ['0.99', '0.99.2'], ['0.98', '0.99.1'], ['0.100', '0.100.0']]) {
    assert.throws(() => check(undefined, { channels: { ...prev.channels, [key]: { ...prev.channels[key], latest } } }), /0\.99\.1 必须更高/)
  }
})

test('组件以外的内容只由版本号和上一版决定；latestMajor 不降', () => {
  const generatedAt = '2026-12-31T00:00:00.000Z'
  const next = buildManifest({ version: '0.20.4', components: ['c'], prev: PREV, generatedAt })
  assert.deepStrictEqual(next, { ...PREV, generatedAt, channels: { ...PREV.channels, '0.20': { latest: '0.20.4', notes: 'https://github.com/AI-WorkDeck/aiworkdeck/releases/tag/v0.20.4', components: ['c'] } } })
  assert.strictEqual(buildManifest({ version: '0.23.0', components: [], prev: PREV, generatedAt }).latestMajor, '0.23')
  const first = buildManifest({ version: '0.1.0', components: [], prev: null, generatedAt })
  assert.deepStrictEqual([first.latestMajor, first.majorDownloadPage, Object.keys(first.channels)], ['0.1', 'https://www.aiworkdeck.com', ['0.1']])
})

test('仓库里固定的上一版清单：哈希和签名都对', async () => {
  const dir = path.join(__dirname, '../scripts/prev-manifest')
  const sums = fs.readFileSync(path.join(dir, 'SHA256SUMS'), 'utf8').trim().split('\n').map((line) => line.split('  '))
  assert.deepStrictEqual(sums.map(([, name]) => name), ['manifest.json', 'manifest.json.sig'])
  for (const [hash, name] of sums) assert.strictEqual(crypto.createHash('sha256').update(fs.readFileSync(path.join(dir, name))).digest('hex'), hash)
  assert.ok((await loadPrevManifest(path.join(dir, 'manifest.json'))).channels)
})

test('整条命令：上一版签名不对就退出，不产出新清单', (t) => {
  const dir = localDir(t)
  fs.mkdirSync(path.join(dir, 'zeta'))
  fs.writeFileSync(path.join(dir, 'zeta/editor.html'), 'editor')
  fs.writeFileSync(path.join(dir, 'app.jar'), 'jar')
  writeFrontend(path.join(dir, 'h5'))
  fs.writeFileSync(path.join(dir, 'prev.json'), JSON.stringify(PREV))
  fs.writeFileSync(path.join(dir, 'prev.json.sig'), sign(JSON.stringify(PREV))) // not the key of the brand
  const out = path.join(dir, 'out')
  const result = spawnSync(process.execPath, [path.resolve(__dirname, '../scripts/build-patch-assets.js'), '--version', '0.99.0',
    '--backend', path.join(dir, 'app.jar'), '--h5', path.join(dir, 'h5'), '--zeta', path.join(dir, 'zeta'), '--prev', path.join(dir, 'prev.json'), '--out', out],
  { encoding: 'utf8' })
  assert.strictEqual(result.status, 1)
  assert.match(result.stderr, /签名不对/)
  assert.ok(!fs.existsSync(path.join(out, 'manifest.json')))
})

test('补丁组件收敛为三个，pysvc-src 已废除（服务源码修复走 pack 新版本 + 24h 自动追新）', () => {
  const src = fs.readFileSync(path.join(__dirname, '../scripts/build-patch-assets.js'), 'utf8')
  assert.ok(!src.includes('pysvc-src'), 'build-patch-assets.js 仍在产 pysvc-src')
  assert.ok(!src.includes('--pysvc'), '仍接受 --pysvc 参数')
  const gate = fs.readFileSync(path.join(__dirname, '../scripts/patch-gate.sh'), 'utf8')
  assert.ok(!gate.includes('pysvc-src'), 'patch-gate 文案仍提 pysvc-src')
  assert.match(gate, /lock 改动走 pack 发版/, 'requirements.lock 那条的处置要改写成「走 pack 发版」')
})

test('release files are published where the brand serves its manifest', (t) => {
  assert.deepStrictEqual(releaseUrls('assets', '0.98.1', 'patch-frontend-h5-0.98.1.tar.gz'), [
    'https://www.aiworkdeck.com/update/desktop/assets/patch-frontend-h5-0.98.1.tar.gz',
    'https://github.com/AI-WorkDeck/aiworkdeck/releases/download/v0.98.1/patch-frontend-h5-0.98.1.tar.gz',
  ])
  assert.strictEqual(releaseNotesUrl('0.98.1'), 'https://github.com/AI-WorkDeck/aiworkdeck/releases/tag/v0.98.1')
  const { brand } = require('../main/brand')
  const { update } = brand
  t.after(() => { brand.update = update })
  brand.update = { manifestUrls: { default: ['https://www.acmedesk.example/update/desktop/manifest.json'] } }
  assert.deepStrictEqual(releaseUrls('installers', '0.98.0-acme.2', 'Acme.Desk.exe'), ['https://www.acmedesk.example/update/desktop/installers/Acme.Desk.exe'])
  assert.strictEqual(releaseNotesUrl('0.98.0-acme.2'), undefined)
})
