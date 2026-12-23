// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
const test = require('node:test')
const assert = require('node:assert')
const fs = require('node:fs')
const os = require('node:os')
const path = require('node:path')
const { checkMagic } = require('../scripts/fetch-lowa-assets')

// dev-board#74 稳定性审计：checkMagic 对 wasm/font 只查开头几个字节的形状，
// 没有像同一函数里的 'js'/'blob' 那样加最小体积下限。截断的下载（连接中途断开）
// 只要恰好保留了正确的 magic 字节，就会被当成有效文件收下并缓存，
// 桌面端首次打开文档时引擎会因为文件不完整而崩溃或白屏，且这一坏就是永坏
// （cachedOk 复验用的是同一套宽松规则）。

function wasmHeader(size) {
  const buf = Buffer.alloc(size, 0)
  buf[0] = 0x00; buf[1] = 0x61; buf[2] = 0x73; buf[3] = 0x6d // \0asm
  return buf
}

function fontHeader(size) {
  const buf = Buffer.alloc(size, 0)
  buf.write('OTTO', 0, 'latin1')
  return buf
}

test('wasm: 64 字节的截断文件（magic 正确）必须被拒', () => {
  assert.throws(() => checkMagic(wasmHeader(64), 'wasm', 'lowa/soffice.wasm'), /validation failed/)
})

test('font: 64 字节的截断文件（OTTO 开头）必须被拒', () => {
  assert.throws(() => checkMagic(fontHeader(64), 'font', 'cjk.ttc'), /validation failed/)
})

test('wasm: 正常大小（>=1KB）且 magic 正确的文件仍然通过', () => {
  assert.doesNotThrow(() => checkMagic(wasmHeader(4096), 'wasm', 'lowa/soffice.wasm'))
})

test('font: 正常大小（>=1KB）且 magic 正确的文件仍然通过', () => {
  assert.doesNotThrow(() => checkMagic(fontHeader(4096), 'font', 'cjk.ttc'))
})

test('wasm: magic 错误时不论大小都被拒（既有行为不受影响）', () => {
  const buf = Buffer.alloc(4096, 0)
  assert.throws(() => checkMagic(buf, 'wasm', 'lowa/soffice.wasm'), /validation failed/)
})

// dev-board#1939 A1: Windows keeps the 1 GB engine (r11) when the pin is the 2 GB r12.
// V8 on Windows commits the whole fixed wasm memory per renderer; mac/linux commit lazily.
test('engineBaseFor: Windows maps an r12 pin to its r11 sibling; mac/linux keep r12', () => {
  const { engineBaseFor } = require('../scripts/fetch-lowa-assets')
  const r12 = 'https://www.aiworkdeck.com/lowa-engine/24.2.8-zh-r12/'
  const r11 = 'https://www.aiworkdeck.com/lowa-engine/24.2.8-zh-r11/'
  assert.strictEqual(engineBaseFor(r12, 'win32'), r11)
  assert.strictEqual(engineBaseFor('https://www.workdeck.ai/lowa-engine/24.2.8-zh-r12/', 'win32'), 'https://www.workdeck.ai/lowa-engine/24.2.8-zh-r11/')
  assert.strictEqual(engineBaseFor(r12, 'darwin'), r12)
  assert.strictEqual(engineBaseFor(r12, 'linux'), r12)
  // r14 and later ship their own 1 GB relink: Windows takes "-1g" (dev-board#2210)
  const r14 = 'https://www.aiworkdeck.com/lowa-engine/24.2.8-zh-r14/'
  assert.strictEqual(engineBaseFor(r14, 'win32'), 'https://www.aiworkdeck.com/lowa-engine/24.2.8-zh-r14-1g/')
  assert.strictEqual(engineBaseFor('https://www.workdeck.ai/lowa-engine/24.2.8-zh-r21/', 'win32'), 'https://www.workdeck.ai/lowa-engine/24.2.8-zh-r21-1g/')
  assert.strictEqual(engineBaseFor(r14, 'darwin'), r14)
  assert.strictEqual(engineBaseFor(r14, 'linux'), r14)
  assert.strictEqual(engineBaseFor('https://www.aiworkdeck.com/lowa-engine/24.2.8-zh-r14-1g/', 'win32'), 'https://www.aiworkdeck.com/lowa-engine/24.2.8-zh-r14-1g/')
  // anything that is not an r12 pin is left alone on every platform
  assert.strictEqual(engineBaseFor(r11, 'win32'), r11)
  assert.strictEqual(engineBaseFor('https://cdn.zetaoffice.net/zetaoffice_latest/', 'win32'), 'https://cdn.zetaoffice.net/zetaoffice_latest/')
  assert.strictEqual(engineBaseFor('file:///tmp/lowa-out/', 'win32'), 'file:///tmp/lowa-out/')
})

test('build-app.sh takes the engine that desktop-build.yml ships, and stops without one', { skip: process.platform === 'win32' }, () => {
  const { spawnSync } = require('node:child_process')
  const root = path.join(__dirname, '../..')
  const script = fs.readFileSync(path.join(root, 'desktop/scripts/build-app.sh'), 'utf8').replace(/\r\n/g, '\n')
  const start = script.indexOf('if [ -z "${LOWA_BASE_URL:-}" ]; then')
  const end = script.indexOf('node desktop/scripts/fetch-lowa-assets.js')
  assert.ok(start > 0 && end > start)
  const run = (cwd, env = {}) => spawnSync('bash', ['-c', `set -euo pipefail\n${script.slice(start, end)}\nprintf %s "$LOWA_BASE_URL"`], { cwd, env: { PATH: process.env.PATH, ...env }, encoding: 'utf8' })
  const shipped = require('js-yaml').load(fs.readFileSync(path.join(root, '.github/workflows/desktop-build.yml'), 'utf8'))
    .jobs.build.steps.map((s) => s.env && s.env.LOWA_BASE_URL).find(Boolean)
  assert.match(shipped, /\/lowa-engine\/[^/]+\/$/)
  assert.strictEqual(run(root).stdout, shipped)
  assert.strictEqual(run(root, { LOWA_BASE_URL: 'https://example.com/e/' }).stdout, 'https://example.com/e/')
  assert.strictEqual(run(root, { LOWA_BASE_URL: '/my copy/24.2.8-zh-r16' }).stdout, 'file:///my%20copy/24.2.8-zh-r16')
  const licensee = fs.readFileSync(path.join(root, '.github/workflows/brand-desktop.yml'), 'utf8')
  assert.match(licensee, /LOWA_BASE_URL: \$\{\{ inputs\.engine_url \}\}/)
  const empty = run(os.tmpdir())
  assert.notStrictEqual(empty.status, 0)
})

test('a plain copy of the engine from a server keeps its brotli files, a raw one stays raw', async (t) => {
  const { fetchUrl } = require('../scripts/fetch-lowa-assets')
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-engine-'))
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }))
  const file = path.join(dir, 'soffice.wasm')
  const url = require('node:url').pathToFileURL(file).href
  fs.writeFileSync(file, wasmHeader(4096))
  assert.strictEqual((await fetchUrl(url)).encoding, null)
  fs.writeFileSync(file, require('node:zlib').brotliCompressSync(wasmHeader(4096)))
  assert.strictEqual((await fetchUrl(url)).encoding, 'br')
})
