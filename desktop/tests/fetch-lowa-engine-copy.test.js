// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
const test = require('node:test')
const assert = require('node:assert')
const http = require('node:http')
const zlib = require('node:zlib')
const crypto = require('node:crypto')
const fs = require('node:fs')
const path = require('node:path')

// dev-board#2971: LOWA_ENGINE_COPY (the GitHub release lowa-engine-<version>) is tried first for the engine files.
// Only bytes matching demo/lowa-engine.sha256.json are used; anything else returns null = fetch from LOWA_BASE_URL.

const SCRIPT = require.resolve('../scripts/fetch-lowa-assets')
const sha = (b) => crypto.createHash('sha256').update(b).digest('hex')
const wasm = zlib.brotliCompressSync(Buffer.concat([Buffer.from('\0asm'), Buffer.alloc(8192)]))
const routes = { '/copy-v1/soffice.wasm': wasm, '/copy-v1/soffice.data': Buffer.from('damaged') }
const hits = []
const server = http.createServer((req, res) => {
  hits.push(req.url)
  if (req.url === '/busy') { res.writeHead(503); return res.end() }
  const body = routes[req.url]
  if (!body) { res.writeHead(404); return res.end() }
  res.writeHead(200, { 'Content-Length': body.length }) // like a release: no content-encoding
  res.end(body)
})
const asset = (file) => ({ dest: 'lowa/' + file, serve: 'lowa', url: 'https://upstream.invalid/' + file })

let origin
function load(version, copy = origin + '/copy-') {
  process.env.LOWA_BASE_URL = 'https://upstream.invalid/' + version + '/'
  if (copy) process.env.LOWA_ENGINE_COPY = copy
  else delete process.env.LOWA_ENGINE_COPY
  delete require.cache[SCRIPT]
  const mod = require(SCRIPT)
  for (const v of ['v1', 'untagged']) {
    mod.ENGINE_PINS['lowa-engine/' + v] = { 'soffice.wasm': sha(wasm), 'soffice.data': sha(wasm), 'soffice.data.js.metadata': sha(wasm) }
  }
  return mod
}
async function request(mod, file) {
  const before = hits.length
  const got = await mod.fetchEngineCopy(asset(file))
  return { got, hits: hits.slice(before) }
}
test.before(async () => {
  await new Promise((r) => server.listen(0, '127.0.0.1', r))
  origin = 'http://127.0.0.1:' + server.address().port
})
test.after(() => {
  delete process.env.LOWA_BASE_URL
  delete process.env.LOWA_ENGINE_COPY
  delete require.cache[SCRIPT]
  server.close()
})

test('a matching file is used, and its brotli is recognised without a content-encoding', async () => {
  const r = await request(load('v1'), 'soffice.wasm')
  assert.ok(r.got.bytes.equals(wasm))
  assert.strictEqual(r.got.enc, 'br')
  assert.deepStrictEqual(r.hits, ['/copy-v1/soffice.wasm'])
})

test('a damaged file, a missing file and a missing release each fall back after one attempt', async () => {
  for (const [version, file] of [['v1', 'soffice.data'], ['v1', 'soffice.data.js.metadata'], ['untagged', 'soffice.wasm']]) {
    const r = await request(load(version), file)
    assert.strictEqual(r.got, null)
    assert.deepStrictEqual(r.hits, ['/copy-' + version + '/' + file])
  }
})

test('no request without a pinned sha256, for fonts, or when LOWA_ENGINE_COPY is unset', async () => {
  assert.deepStrictEqual(await request(load('unlisted'), 'soffice.wasm'), { got: null, hits: [] })
  const before = hits.length
  assert.strictEqual(await load('v1').fetchEngineCopy({ dest: 'cjk.ttc', serve: 'static', url: 'x' }), null)
  assert.strictEqual(hits.length, before)
  assert.deepStrictEqual(await request(load('v1', null), 'soffice.wasm'), { got: null, hits: [] })
})

test('a file the server does not have is asked for once; a passing error is still retried', async () => {
  const mod = load('v1')
  const before = hits.length
  await assert.rejects(mod.fetchUrlWithRetry(origin + '/absent', {}), /HTTP 404/)
  assert.deepStrictEqual(hits.slice(before), ['/absent'])
  await assert.rejects(mod.fetchUrlWithRetry(origin + '/busy', {}, 2), /HTTP 503/)
  assert.deepStrictEqual(hits.slice(before), ['/absent', '/busy', '/busy'])
})

test('the engine the installers use is listed for both memory sizes, so the copy can be checked', () => {
  const root = path.join(__dirname, '../..')
  const pins = JSON.parse(fs.readFileSync(path.join(root, 'demo/lowa-engine.sha256.json'), 'utf8'))
  const base = fs.readFileSync(path.join(root, '.github/workflows/desktop-build.yml'), 'utf8').match(/LOWA_BASE_URL: *(\S+)/)[1]
  const { engineBaseFor } = load('v1')
  for (const platform of ['linux', 'win32']) {
    const key = new URL(engineBaseFor(base, platform)).pathname.replace(/^\/|\/$/g, '')
    assert.ok(pins[key], key + ' is missing from demo/lowa-engine.sha256.json')
  }
})
