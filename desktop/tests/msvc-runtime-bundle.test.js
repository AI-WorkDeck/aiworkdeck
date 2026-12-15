// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2420: Windows packs carry the VC++ runtime and put it on the DLL path at interpreter start.
const test = require('node:test')
const assert = require('node:assert')
const fs = require('fs')
const os = require('os')
const path = require('path')
const { bundleMsvcRuntime, MSVC_RUNTIME_DLLS, MSVC_RUNTIME_DIR } = require('../scripts/prepare-python-service.js')

function tmp(t) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-2420-'))
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }))
  return dir
}

test('copies every runtime DLL next to the pack libraries and writes sitecustomize.py', (t) => {
  const src = tmp(t)
  for (const n of MSVC_RUNTIME_DLLS) fs.writeFileSync(path.join(src, n), n)
  const lib = tmp(t)
  const dest = bundleMsvcRuntime(lib, { AWD_MSVC_RUNTIME_DIR: src })
  assert.strictEqual(dest, path.join(lib, MSVC_RUNTIME_DIR))
  for (const n of ['msvcp140.dll', 'msvcp140_1.dll', 'msvcp140_atomic_wait.dll', 'vcruntime140_1.dll']) {
    assert.strictEqual(fs.readFileSync(path.join(dest, n), 'utf8'), n, n + ' bundled unmodified')
  }
  const site = fs.readFileSync(path.join(lib, 'sitecustomize.py'), 'utf8')
  assert.match(site, /os\.add_dll_directory\(_d\)/)
  assert.match(site, new RegExp(`'${MSVC_RUNTIME_DIR}'`))
  assert.match(site, /if _sys\.platform == 'win32'/, 'a no-op on mac')
})

test('fails the build when the build machine lacks a runtime file', (t) => {
  const src = tmp(t)
  fs.writeFileSync(path.join(src, 'msvcp140.dll'), 'x')
  assert.throws(() => bundleMsvcRuntime(tmp(t), { AWD_MSVC_RUNTIME_DIR: src }), /VC\+\+ runtime file missing/)
})

test('refuses to overwrite a sitecustomize.py a dependency already ships', (t) => {
  const src = tmp(t)
  for (const n of MSVC_RUNTIME_DLLS) fs.writeFileSync(path.join(src, n), n)
  const lib = tmp(t)
  fs.writeFileSync(path.join(lib, 'sitecustomize.py'), '# theirs')
  assert.throws(() => bundleMsvcRuntime(lib, { AWD_MSVC_RUNTIME_DIR: src }), /already ships/)
})

test('the onnxruntime set from the 1.0.9 import tables is covered', () => {
  for (const n of ['msvcp140.dll', 'msvcp140_1.dll', 'vcruntime140.dll', 'vcruntime140_1.dll', 'msvcp140_atomic_wait.dll']) {
    assert.ok(MSVC_RUNTIME_DLLS.includes(n), n)
  }
})
