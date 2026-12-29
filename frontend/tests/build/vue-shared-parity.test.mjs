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
import { patchUniCompilerShared } from '../../scripts/patch-uni-compiler-shared.mjs'
import { createRequire } from 'node:module'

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
test('lockfile isolates compiler shared 3.4.21 from the pinned runtime shared 3.5.44', () => {
  const pkg = JSON.parse(fs.readFileSync(path.join(root, 'package.json')))
  assert.equal(pkg.dependencies['@vue/shared'], '3.5.44')
  const lock = JSON.parse(fs.readFileSync(path.join(root, 'package-lock.json')))
  const copies = Object.entries(lock.packages).filter(([name]) => name.endsWith('/@vue/shared'))
  assert.ok(copies.length)
  for (const [name, pkg] of copies) {
    const compilerPrivate = /\/@vue\/compiler-(?:core|dom|sfc|ssr)\/node_modules\/@vue\/shared$/.test(name)
    assert.equal(pkg.version, compilerPrivate ? '3.4.21' : '3.5.44', name)
  }
})

for (const cli of [false, true]) {
  test(`runtime and compiler resolution, keyboard modifiers and Escape (uni aliases: ${cli})`, () => {
    // Separate processes keep compiler caches from hiding the CLI's global alias regression.
    const probe = spawnSync(process.execPath, ['-e', `
      const assert=require('node:assert/strict'),fs=require('node:fs'),path=require('node:path');
      const {createRequire}=require('node:module');
      const packages=JSON.parse(fs.readFileSync('package-lock.json')).packages;
      const compilerPaths=Object.keys(packages).filter(p=>/\\/@vue\\/compiler-(?:core|dom|sfc|ssr)$/.test(p));
      if (${cli}) {
        const {initModuleAlias}=require('@dcloudio/uni-cli-shared/dist/hbx/alias');
        initModuleAlias();
        initModuleAlias();
        for(const name of ['core','sfc']) compilerPaths.push('node_modules/@dcloudio/uni-cli-shared/lib/@vue/compiler-'+name);
      }
      const sharedAt=p=>createRequire(path.resolve(p,'package.json'))('@vue/shared');
      const versionAt=p=>JSON.parse(fs.readFileSync(path.join(p,'package.json'))).version;
      const assertRuntime=p=>{
        const shared=sharedAt(p),object={};
        shared.def(object,'slot',1);
        assert.equal(Object.getOwnPropertyDescriptor(object,'slot').writable,false,p);
        const resolved=createRequire(path.resolve(p,'package.json')).resolve('@vue/shared');
        assert.equal(versionAt(path.dirname(resolved)),'3.5.44',p);
      };
      assertRuntime('.');
      for(const p of Object.keys(packages).filter(p=>/node_modules\\/@dcloudio\\/[^/]+$/.test(p))) assertRuntime(p);
      for(const p of compilerPaths) {
        const version=versionAt(p);
        assert.equal(sharedAt(p).makeMap('onkeyup,onkeydown,onkeypress',true)('onKeydown'),version==='3.4.21',p);
        const resolved=createRequire(path.resolve(p,'package.json')).resolve('@vue/shared');
        assert.equal(versionAt(path.dirname(resolved)),version,p);
      }
      const template='<button @keydown.enter="enter" @keydown.space="space" />';
      const compiler=require('@vue/compiler-dom');
      const code=compiler.compile(template,{mode:'function',prefixIdentifiers:true}).code;
      assert.match(code,/_withKeys\\([^\\n]+\\["enter"\\]/);
      assert.match(code,/_withKeys\\([^\\n]+\\["space"\\]/);
      const Vue=require('@dcloudio/uni-h5-vue/dist/vue.runtime.cjs.js');
      let enter=0,space=0;
      const render=new Function('Vue',code)(Vue);
      const handlers=render({enter:()=>enter++,space:()=>space++},[]).props.onKeydown;
      for(const handler of handlers) handler({key:'Escape'});
      assert.deepEqual([enter,space],[0,0]);
      for(const key of ['Enter',' ']) for(const handler of handlers) handler({key});
      assert.deepEqual([enter,space],[1,1]);
      // With aliases this loads uni's vendored SFC/core compiler, including its makeMap calls.
      const sfc=require('@vue/compiler-sfc').compileTemplate({source:template,filename:'keyboard.vue',id:'keyboard'});
      assert.deepEqual(sfc.errors,[]);
      assert.match(sfc.code,/_withKeys\\([^\\n]+\\["enter"\\]/);
      assert.match(sfc.code,/_withKeys\\([^\\n]+\\["space"\\]/);
      if (${cli}) {
        const {resolveBuiltIn}=require('@dcloudio/uni-cli-shared');
        for(const id of ['@vue/shared/dist/shared.esm-bundler.js',path.join('@vue/shared','dist/shared.esm-bundler.js')]) {
          const file=resolveBuiltIn(id);
          assert.match(fs.readFileSync(file,'utf8'),/@vue\\/shared v3\\.5\\.44/);
          console.log(file);
        }
      }
    `], { cwd: root, encoding: 'utf8' })
    assert.equal(probe.status, 0, probe.stderr + probe.stdout)
  })
}

test('uni compiler alias patch is idempotent and rejects changed upstream anchors', t => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'uni-compiler-alias-'))
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }))
  const file = path.join(dir, 'alias.js')
  fs.copyFileSync(createRequire(import.meta.url).resolve('@dcloudio/uni-cli-shared/dist/hbx/alias.js'), file)
  const patched = fs.readFileSync(file, 'utf8')
  patchUniCompilerShared(file)
  assert.equal(fs.readFileSync(file, 'utf8'), patched)
  fs.writeFileSync(file, 'function initModuleAlias() {}')
  assert.throws(() => patchUniCompilerShared(file), /Review upstream/)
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
  ['computed descriptor key', fixture.code.replace('writable,value', '[writable]:writable,value'), /four-parameter/],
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
