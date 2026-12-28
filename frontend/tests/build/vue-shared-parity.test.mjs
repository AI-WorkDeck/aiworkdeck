// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import assert from 'node:assert/strict'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { spawnSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'
import test from 'node:test'
import gate from '../../scripts/check-vue-shared.cjs'
import fixture from './vue-shared-fixture.cjs'
import { vueSharedGate } from '../../scripts/vue-shared-gate.mjs'

const root = fileURLToPath(new URL('../../', import.meta.url))
test('Vite gate targets browser H5 builds and propagates invalid output failures', t => {
  const keys = ['UNI_PLATFORM', 'UNI_SSR_CLIENT', 'UNI_SSR_SERVER']
  const saved = keys.map(k => process.env[k])
  t.after(() => keys.forEach((k, i) => saved[i] === undefined ? delete process.env[k] : process.env[k] = saved[i]))
  keys.forEach(k => delete process.env[k])
  const plugin = vueSharedGate()
  assert.ok(plugin.apply({}, { command: 'build' }))
  assert.equal(plugin.apply({}, { command: 'serve' }), false)
  assert.equal(plugin.apply({ build: { ssr: true } }, { command: 'build' }), false)
  process.env.UNI_PLATFORM = 'mp-weixin'
  assert.equal(plugin.apply({}, { command: 'build' }), false)
  process.env.UNI_PLATFORM = 'h5'
  assert.ok(plugin.apply({}, { command: 'build' }))
  process.env.UNI_SSR_CLIENT = 'true'
  assert.equal(plugin.apply({}, { command: 'build' }), false)
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'vue-shared-vite-'))
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }))
  plugin.configResolved({ root: dir, build: { outDir: '.' } })
  assert.throws(() => plugin.writeBundle(), /missing index.html/)
  fixture.writeFrontend(dir)
  assert.doesNotThrow(() => plugin.writeBundle())
})
test('lockfile pins every shared copy and uni CLI resolves the pinned version', () => {
  const pkg = JSON.parse(fs.readFileSync(path.join(root, 'package.json')))
  assert.equal(pkg.overrides['@vue/shared'], '3.5.44')
  const lock = JSON.parse(fs.readFileSync(path.join(root, 'package-lock.json')))
  const versions = Object.entries(lock.packages).filter(([name]) => name.endsWith('/@vue/shared')).map(([, pkg]) => pkg.version)
  assert.ok(versions.length)
  assert.ok(versions.every(v => v === '3.5.44'), versions.join(', '))
  // The real CLI installs module-alias before resolveBuiltIn. Omitting it hid the Mac bug.
  const probe = spawnSync(process.execPath, ['-e', `
    require('@dcloudio/uni-cli-shared/dist/alias');
    const {resolveBuiltIn}=require('@dcloudio/uni-cli-shared');
    const fs=require('node:fs'),path=require('node:path');
    for(const id of ['@vue/shared/dist/shared.esm-bundler.js',path.join('@vue/shared','dist/shared.esm-bundler.js')]) {
      const file=resolveBuiltIn(id);
      if(!fs.readFileSync(file,'utf8').includes('@vue/shared v3.5.44')) process.exit(1);
      console.log(file);
    }
  `], { cwd: root, encoding: 'utf8' })
  assert.equal(probe.status, 0, probe.stderr + probe.stdout)
})

test('gate accepts readable and minified four-parameter writable slots', () => {
  assert.deepEqual(gate.inspectVueSharedCode(fixture.code), { shared: 1, runtimes: 1 })
  assert.deepEqual(gate.inspectVueSharedCode(fixture.code.replaceAll('false', '!1').replaceAll('true', '!0')), { shared: 1, runtimes: 1 })
})

const invalid = [
  ['old 3.4.21', fixture.code.replace('@vue/shared v3.5.44', '@vue/shared v3.4.21'), /expected @vue\/shared/],
  ['three-argument slot call', fixture.code.replace('type,true)', 'type)'), /fourth argument true/],
  ['false slot flag', fixture.code.replace('type,true)', 'type,false)'), /fourth argument true/],
  ['old three-parameter helper under a new banner', fixture.code.replace(',writable=false', '').replace('writable,value', 'value'), /four-parameter/],
  ['non-writable descriptor', fixture.code.replace('writable,value', 'writable:false,value'), /four-parameter/],
  ['missing runtime', fixture.code.replace('@dcloudio/uni-h5-vue', 'other-runtime'), /missing shared\/runtime/],
  ['missing shared banner', fixture.code.replace('@vue/shared', 'other-shared'), /no co-located/],
  ['slot only in a comment', fixture.code.replace('mark(children,"_",type,true)', '/* mark(children,"_",type,true) */'), /found 0/],
]
for (const [name, code, message] of invalid) {
  test(`CLI rejects ${name} with nonzero exit`, t => {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'vue-shared-gate-'))
    t.after(() => fs.rmSync(dir, { recursive: true, force: true }))
    fixture.writeFrontend(dir, code)
    const result = spawnSync(process.execPath, [path.join(root, 'scripts/check-vue-shared.cjs'), dir], { encoding: 'utf8' })
    assert.equal(result.status, 1, result.stdout + result.stderr)
    assert.match(result.stderr, message)
  })
}

test('gate rejects missing output and any old shared chunk beside a good runtime', t => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'vue-shared-gate-'))
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }))
  assert.throws(() => gate.checkVueSharedDist(dir), /missing index.html/)
  fixture.writeFrontend(dir)
  assert.deepEqual(gate.checkVueSharedDist(dir), { shared: 1, runtimes: 1 })
  fs.writeFileSync(path.join(dir, 'assets/stale.js'), '/** @vue/shared v3.4.21 */')
  assert.throws(() => gate.checkVueSharedDist(dir), /expected @vue\/shared/)
})
