// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// dev-board#1940: on a mainland line the engine flowed at ~160 KB/s and a fixed 240 s per-source cap
// killed both sources mid-download. A source may take as long as it keeps sending data; only silence fails.
// usage: node --test demo/tools/fetch-lowa.test.mjs
// The downloader's no-data window (60 s by default), shortened for the test. Every timing below keeps a wide margin
// against it (chunks every window/8, the silent case judged against window + 5 s): a loaded CI runner once stretched a
// 200 ms gap past a 300 ms window (master 1cc4f9adf, Demo run 48549861237).
const IDLE = 2000
process.env.LOWA_FETCH_IDLE_MS = String(IDLE)
import test from 'node:test'
import assert from 'node:assert'
import http from 'node:http'
import { createRequire } from 'node:module'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { createHash } from 'node:crypto'
import {
  buildEngineSources,
  engineSourceTimeoutMs,
  verifyEngineDir,
} from './fetch-lowa.mjs'

const { get } = createRequire(import.meta.url)('../../desktop/scripts/fetch-lowa-assets.js')

async function serve(handler, fn) {
  const server = http.createServer(handler)
  await new Promise((r) => server.listen(0, '127.0.0.1', r))
  try { return await fn('http://127.0.0.1:' + server.address().port + '/lowa/soffice.wasm') }
  finally { server.closeAllConnections(); server.close() }
}

test('no total time cap per source unless DEMO_ENGINE_TIMEOUT asks for one', () => {
  assert.equal(engineSourceTimeoutMs({}), undefined)
  assert.equal(engineSourceTimeoutMs({ DEMO_ENGINE_TIMEOUT: '' }), undefined)
  assert.equal(engineSourceTimeoutMs({ DEMO_ENGINE_TIMEOUT: '600' }), 600000)
})

test('a slow but steady source succeeds even when it takes several idle windows', async () => {
  const t0 = Date.now()
  const { body } = await serve((req, res) => {
    res.writeHead(200, { 'Content-Length': '12' })
    let n = 0
    const tick = setInterval(() => { res.write('z'); if (++n === 12) { clearInterval(tick); res.end() } }, IDLE / 8) // 3 s total
  }, (url) => get(url, {}))
  assert.equal(body.toString(), 'z'.repeat(12))
  assert.ok(Date.now() - t0 > IDLE, 'the download really outlasted the idle window')
})

test('a silent source fails after the idle window, not after a long cap', async () => {
  const t0 = Date.now()
  await serve((req, res) => { res.writeHead(200, { 'Content-Length': '1000' }); res.write('z') }, // then silence
    (url) => assert.rejects(get(url, {}), /stalled: no data for 2 s/))
  const took = Date.now() - t0
  assert.ok(took >= IDLE - 50 && took < IDLE + 5000, `failed after the idle window, not after a long cap (${took} ms)`)
})

test('engine sources: the pinned host, then the intl mirror; LOWA_BASE_URL goes first when set', () => {
  const sources = buildEngineSources({
    pin: 'https://www.aiworkdeck.com/lowa-engine/24.2.8-zh-r16-1g/',
    pinPath: 'lowa-engine/24.2.8-zh-r16-1g',
    env: {},
  })
  assert.deepEqual(sources, [
    'https://www.aiworkdeck.com/lowa-engine/24.2.8-zh-r16-1g/',
    'https://www.workdeck.ai/lowa-engine/24.2.8-zh-r16-1g/',
  ])
  assert.deepEqual(buildEngineSources({ pin: 'https://a/x/', pinPath: 'x', env: { LOWA_BASE_URL: 'https://b/x/' } }),
    ['https://b/x/', 'https://a/x/', 'https://www.workdeck.ai/x/'])
})

// dev-board#2971: every run asked the bucket for 13 fonts and the engine, none of which it holds.
test('the downloader does not name the awd-gf-demo-image bucket as a source', () => {
  const src = fs.readFileSync(new URL('./fetch-lowa.mjs', import.meta.url), 'utf8')
  assert.doesNotMatch(src, /https?:\/\/awd-gf-demo-image/)
  assert.doesNotMatch(src, /LOWA_FONT_BASE:/)
})

test('verifyEngineDir 仅采信仓库清单，拒绝篡改文件（即便同目录放了伪造 .sha256）', (t) => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-fetch-lowa-'))
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }))
  const sha = (b) => createHash('sha256').update(b).digest('hex')
  const good = {
    'soffice.js': Buffer.from('good-js'),
    'soffice.wasm': Buffer.from('good-wasm'),
    'soffice.data': Buffer.from('good-data'),
    'soffice.data.js.metadata': Buffer.from('{}'),
    '.encodings.json': Buffer.from('{"soffice.wasm":"br","soffice.data":"br"}\n'),
  }
  const pinPath = 'lowa-engine/test-1g'
  const pins = { [pinPath]: Object.fromEntries(Object.entries(good).map(([k, v]) => [k, sha(v)])) }
  for (const [k, v] of Object.entries(good)) fs.writeFileSync(path.join(dir, k), v)
  assert.doesNotThrow(() => verifyEngineDir({ lowaDir: dir, pinPath, pins, strict: true }))

  // 篡改 soffice.wasm 并放伪造 .sha256：仍必须校验失败
  const evil = Buffer.from('tampered-wasm')
  fs.writeFileSync(path.join(dir, 'soffice.wasm'), evil)
  fs.writeFileSync(path.join(dir, 'soffice.wasm.sha256'), `${sha(evil)}  soffice.wasm\n`)
  assert.throws(() => verifyEngineDir({ lowaDir: dir, pinPath, pins, strict: true }), /checksum mismatch for soffice\.wasm/)
})
