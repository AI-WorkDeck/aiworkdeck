// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
const test = require('node:test')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')

test('makensis gets 30 minutes instead of 4 when build-app.sh or CI packs, and nothing else changes', async (t) => {
  const real = globalThis.setTimeout
  t.after(() => { globalThis.setTimeout = real })
  const limits = []
  globalThis.setTimeout = (callback, ms, ...rest) => { limits.push(ms); return real(callback, ms, ...rest) }
  const watched = globalThis.setTimeout
  const util = require('builder-util')
  const run = () => util.spawnAndWriteWithOutput(process.execPath, ['-e', "process.stdin.pipe(process.stdout)"], 'script')
  assert.equal((await run()).stdout, 'script')
  assert.ok(limits.includes(4 * 60 * 1000), 'electron-builder has another limit now: is makensis-limit.cjs still needed?')
  limits.length = 0
  require('../scripts/makensis-limit.cjs')
  assert.equal((await run()).stdout, 'script')
  assert.ok(limits.includes(30 * 60 * 1000) && !limits.includes(4 * 60 * 1000), String(limits))
  assert.equal(globalThis.setTimeout, watched)
  const nsis = fs.readFileSync(path.join(__dirname, '../node_modules/app-builder-lib/out/targets/nsis/NsisTarget.js'), 'utf8')
  assert.match(nsis, /\(0, builder_util_1\.spawnAndWriteWithOutput\)\(makensis\.path/, 'read from the module at each call')
  assert.match(fs.readFileSync(path.join(__dirname, '../scripts/build-app.sh'), 'utf8'), /-r \.\/scripts\/makensis-limit\.cjs/)
  const ci = fs.readFileSync(path.join(__dirname, '../../.github/workflows/desktop-build.yml'), 'utf8')
  const step = ci.split('- name: Package installers (Windows)')[1].split('- name: ')[0]
  assert.match(step, /run: node -r \.\/scripts\/makensis-limit\.cjs node_modules\/electron-builder\/cli\.js /)
})
