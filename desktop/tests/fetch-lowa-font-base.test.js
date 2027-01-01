// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
const test = require('node:test')
const assert = require('node:assert')
const http = require('node:http')
const crypto = require('node:crypto')

// dev-board#1940: LOWA_FONT_BASE (a copy of the fonts, if one is configured) is tried first for every pinned font.
// Only bytes matching the pin are used; a 404 or a wrong sha returns null so the caller falls back to upstream.

const good = Buffer.alloc(4096, 7)
const bad = Buffer.alloc(4096, 9)
const routes = { '/fonts/test-good.ttf': good, '/fonts/test-bad.ttf': bad }
const hits = []
const server = http.createServer((req, res) => {
  hits.push(req.url)
  const body = routes[req.url]
  if (!body) { res.writeHead(404); return res.end() }
  res.writeHead(200, { 'Content-Length': body.length })
  res.end(body)
})

let mod
test.before(async () => {
  await new Promise((r) => server.listen(0, '127.0.0.1', r))
  process.env.LOWA_FONT_BASE = 'http://127.0.0.1:' + server.address().port + '/fonts' // no trailing slash on purpose
  delete require.cache[require.resolve('../scripts/fetch-lowa-assets')]
  mod = require('../scripts/fetch-lowa-assets')
  const sha = crypto.createHash('sha256').update(good).digest('hex')
  for (const dest of ['test-good.ttf', 'test-bad.ttf', 'test-missing.ttf']) mod.FONT_PINS[dest] = { sha256: sha }
})
test.after(() => {
  delete process.env.LOWA_FONT_BASE
  delete require.cache[require.resolve('../scripts/fetch-lowa-assets')]
  server.close()
})

test('font base copy with the pinned sha is used', async () => {
  const body = await mod.fetchFontCopy({ dest: 'test-good.ttf', url: 'https://upstream.invalid/x.ttf' })
  assert.ok(body && body.equals(good))
  assert.ok(hits.includes('/fonts/test-good.ttf'), 'joins base and dest with one slash')
})

test('font base copy with the wrong sha falls back (null)', async () => {
  assert.strictEqual(await mod.fetchFontCopy({ dest: 'test-bad.ttf', url: 'https://upstream.invalid/x.ttf' }), null)
})

test('font base 404 falls back (null) after one attempt', async () => {
  const before = hits.length
  assert.strictEqual(await mod.fetchFontCopy({ dest: 'test-missing.ttf', url: 'https://upstream.invalid/x.ttf' }), null)
  assert.deepStrictEqual(hits.slice(before), ['/fonts/test-missing.ttf'])
})

test('unpinned asset never touches the font base', async () => {
  const before = hits.length
  assert.strictEqual(await mod.fetchFontCopy({ dest: 'lowa/soffice.wasm', url: 'https://upstream.invalid/x' }), null)
  assert.strictEqual(hits.length, before)
})
