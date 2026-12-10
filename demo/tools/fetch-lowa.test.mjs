// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// dev-board#1940: on a mainland line the engine flowed at ~160 KB/s and a fixed 240 s per-source cap
// killed both sources mid-download. A source may take as long as it keeps sending data; only silence fails.
// usage: node --test demo/tools/fetch-lowa.test.mjs
process.env.LOWA_FETCH_IDLE_MS = '300' // the downloader's no-data window (60 s by default), shortened for the test
import test from 'node:test'
import assert from 'node:assert'
import http from 'node:http'
import { createRequire } from 'node:module'
import { engineSourceTimeoutMs } from './fetch-lowa.mjs'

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
    res.writeHead(200, { 'Content-Length': '8' })
    let n = 0
    const tick = setInterval(() => { res.write('z'); if (++n === 8) { clearInterval(tick); res.end() } }, 200) // 1.6 s total, gaps < 300 ms
  }, (url) => get(url, {}))
  assert.equal(body.toString(), 'zzzzzzzz')
  assert.ok(Date.now() - t0 > 1000, 'the download really outlasted the idle window')
})

test('a silent source fails after the idle window, not after a long cap', async () => {
  const t0 = Date.now()
  await serve((req, res) => { res.writeHead(200, { 'Content-Length': '1000' }); res.write('z') }, // then silence
    (url) => assert.rejects(get(url, {}), /stalled/))
  assert.ok(Date.now() - t0 < 3000, 'failed within the idle window')
})
