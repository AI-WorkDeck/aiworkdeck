// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
const test = require('node:test')
const assert = require('node:assert')
const fs = require('node:fs')
const os = require('node:os')
const path = require('node:path')
const { buildWindowsPower } = require('../scripts/build-windows-power')

function run(t, options) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'windows-power-'))
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }))
  const log = []
  const build = (arch) => { const file = path.join(dir, 'out.node'); fs.writeFileSync(file, arch); return file }
  return { dir, log, done: buildWindowsPower(path.join(dir, 'resources'), { build, verify: () => {}, required: true,
    sign: async (file) => { log.push(fs.readFileSync(file, 'utf8')); return true }, ...options }) }
}

test('both architectures are packaged and signed', async (t) => {
  const { dir, log, done } = run(t)
  assert.strictEqual((await done).length, 2)
  assert.deepStrictEqual(log, ['x64', 'arm64'])
  for (const arch of log) {
    assert.strictEqual(fs.readFileSync(path.join(dir, 'resources', 'windows-power', arch, 'orca_windows_power.node'), 'utf8'), arch)
  }
})

test('a failed build or check stops CI and leaves a local package without the component', async (t) => {
  const failing = { build: (arch) => { throw new Error(`no compiler for ${arch}`) } }
  await assert.rejects(run(t, failing).done, /no compiler/)
  await assert.rejects(run(t, { verify: () => { throw new Error('does not load') }, arches: [process.arch] }).done, /does not load/)
  t.mock.method(console, 'warn', () => {})
  const local = run(t, { ...failing, required: false })
  assert.deepStrictEqual(await local.done, [])
  assert.deepStrictEqual(local.log, [])
  assert.strictEqual(fs.existsSync(path.join(local.dir, 'resources', 'windows-power')), false)
})
