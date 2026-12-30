// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2128: CI always sets LOWA_BASE_URL, and a custom base used to force a
// fresh 42 MB runtime download on every run (8-16 min), so the restored cache never
// helped; and a connection that went silent mid-body hung until the job was killed.
process.env.LOWA_FETCH_IDLE_MS = '300'
const test = require('node:test')
const assert = require('node:assert')
const http = require('node:http')
const { createHash } = require('node:crypto')
const { runtimeReusable, get } = require('../scripts/fetch-lowa-assets')

const stamp = (base) => ({ base: createHash('sha256').update(base).digest('hex') })
const R11 = 'https://www.aiworkdeck.com/lowa-engine/24.2.8-zh-r11/'

test('a runtime stamped with the same versioned https base is reused', () => {
  assert.equal(runtimeReusable(stamp(R11), R11), true)
})

test('a different engine version, a missing stamp or a local file:// build always re-fetches', () => {
  assert.equal(runtimeReusable(stamp('https://www.aiworkdeck.com/lowa-engine/24.2.8-zhcn-r10/'), R11), false)
  assert.equal(runtimeReusable(null, R11), false)
  assert.equal(runtimeReusable({}, R11), false)
  assert.equal(runtimeReusable(stamp('file:///tmp/lowa/'), 'file:///tmp/lowa/'), false)
})

test('a connection that stalls mid-body fails the attempt instead of hanging', async () => {
  const server = http.createServer((req, res) => {
    res.writeHead(200, { 'Content-Length': '1000' })
    res.write('x'.repeat(10)) // then silence
  })
  await new Promise((r) => server.listen(0, '127.0.0.1', r))
  const t0 = Date.now()
  try {
    await assert.rejects(get('http://127.0.0.1:' + server.address().port + '/soffice.wasm', {}), /stalled|aborted|truncated/)
    assert.ok(Date.now() - t0 < 5000, 'fails within the idle window, not the job timeout')
  } finally {
    server.closeAllConnections(); server.close()
  }
})

test('a slow but flowing download is not cut off', async () => {
  const server = http.createServer((req, res) => {
    res.writeHead(200, { 'Content-Length': '5' })
    let n = 0
    const tick = setInterval(() => { res.write('y'); if (++n === 5) { clearInterval(tick); res.end() } }, 150) // total 750 ms > idle 300 ms
  })
  await new Promise((r) => server.listen(0, '127.0.0.1', r))
  try {
    const { body } = await get('http://127.0.0.1:' + server.address().port + '/soffice.data', {})
    assert.equal(body.toString(), 'yyyyy')
  } finally {
    server.closeAllConnections(); server.close()
  }
})
