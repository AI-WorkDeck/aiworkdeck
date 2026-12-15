// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2420: Windows packs carry the VC++ runtime from the REDIST folder of the Build Tools we install, Microsoft-signed and >= 14.40,
// put it on the DLL path at interpreter start, and the DLL gate refuses an empty scan.
const test = require('node:test')
const assert = require('node:assert')
const fs = require('fs')
const os = require('os')
const path = require('path')
const { execFileSync } = require('child_process')
const { bundleMsvcRuntime, findMsvcRedistDir, versionAtLeast, MSVC_RUNTIME_DLLS, MSVC_RUNTIME_DIR } = require('../scripts/prepare-python-service.js')

function tmp(t) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-2420-'))
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }))
  return dir
}
const signed = () => ({ status: 'Valid', subject: 'CN=Microsoft Corporation, O=Microsoft Corporation, L=Redmond, S=Washington, C=US', version: '14.44.35211.0' })

function source(t) {
  const src = tmp(t)
  for (const n of MSVC_RUNTIME_DLLS) fs.writeFileSync(path.join(src, n), n)
  return src
}

test('copies every runtime DLL, writes VERSION.txt (version + sha256) and sitecustomize.py', (t) => {
  const lib = tmp(t)
  const dest = bundleMsvcRuntime(lib, {}, { findRedist: () => source(t), inspect: signed, describeVs: () => '17.14.5 (Microsoft.VisualStudio.Product.Enterprise)' })
  assert.strictEqual(dest, path.join(lib, MSVC_RUNTIME_DIR))
  for (const n of ['msvcp140.dll', 'msvcp140_1.dll', 'msvcp140_atomic_wait.dll', 'vcruntime140_1.dll']) {
    assert.strictEqual(fs.readFileSync(path.join(dest, n), 'utf8'), n, n + ' bundled unmodified')
  }
  const version = fs.readFileSync(path.join(dest, 'VERSION.txt'), 'utf8')
  assert.match(version, /^msvcp140\.dll\t14\.44\.35211\.0\t[0-9a-f]{64}$/m)
  assert.strictEqual(version.trim().split('\n').filter((l) => !l.startsWith('#')).length, MSVC_RUNTIME_DLLS.length)
  assert.match(version, /# visual studio: 17\.14\.5 \(Microsoft\.VisualStudio\.Product\.Enterprise\)/)
  const notice = fs.readFileSync(path.join(dest, 'NOTICE.txt'), 'utf8')
  assert.match(notice, /not part of AI WorkDeck's AGPL-licensed code/)
  assert.match(notice, /unmodified and under their original file names/)
  assert.match(notice, /17\.14\.5/)
  assert.match(notice, /Visual Studio Community \/ Build Tools licence for an open-source project/)
  const site = fs.readFileSync(path.join(lib, 'sitecustomize.py'), 'utf8')
  assert.match(site, /os\.add_dll_directory\(_d\)/)
  assert.match(site, /_ctypes\.WinDLL\(_p\)/, 'the runtime is preloaded')
  assert.match(site, /for _n in \('msvcp140\.dll', 'msvcp140_1\.dll'\):/, 'only the C++ library is preloaded (round 2 b)')
  assert.doesNotMatch(site, /WinDLL[\s\S]*vcruntime140/, 'python.exe loads its own vcruntime140')
  assert.match(site, /if _sys\.platform == 'win32'/, 'a no-op on mac')
})

test('refuses a DLL that is not validly signed by Microsoft', (t) => {
  assert.throws(() => bundleMsvcRuntime(tmp(t), {}, { findRedist: () => source(t), inspect: () => ({ ...signed(), status: 'NotSigned' }), describeVs: () => 'x' }),
    /not a valid Microsoft signature/)
  assert.throws(() => bundleMsvcRuntime(tmp(t), {}, { findRedist: () => source(t), inspect: () => ({ ...signed(), subject: 'CN=Someone, O=Someone' }), describeVs: () => 'x' }),
    /not a valid Microsoft signature/)
})

test('refuses a runtime older than 14.40', (t) => {
  assert.throws(() => bundleMsvcRuntime(tmp(t), {}, { findRedist: () => source(t), inspect: () => ({ ...signed(), version: '14.38.33135.0' }), describeVs: () => 'x' }),
    /older than 14\.40/)
  assert.ok(versionAtLeast('14.40.33810.0', [14, 40]))
  assert.ok(versionAtLeast('14, 44, 35211, 0', [14, 40]))
  assert.ok(!versionAtLeast('14.39.0.0', [14, 40]))
})

test('fails when a runtime file is missing, and refuses to overwrite an existing sitecustomize.py', (t) => {
  const partial = tmp(t)
  fs.writeFileSync(path.join(partial, 'msvcp140.dll'), 'x')
  assert.throws(() => bundleMsvcRuntime(tmp(t), {}, { findRedist: () => partial, inspect: signed, describeVs: () => 'x' }), /VC\+\+ runtime file missing/)
  const lib = tmp(t)
  fs.writeFileSync(path.join(lib, 'sitecustomize.py'), '# theirs')
  assert.throws(() => bundleMsvcRuntime(lib, {}, { findRedist: () => source(t), inspect: signed, describeVs: () => 'x' }), /already ships/)
})

test('takes the newest CRT folder from the pinned Build Tools install, never another Visual Studio (round 2 c)', () => {
  const dirs = {
    'B/VC/Redist/MSVC': ['14.38.33130', '14.40.33807', 'v143', '14.9.0'],
    'B/VC/Redist/MSVC/14.40.33807/x64': ['Microsoft.VC143.CRT', 'Microsoft.VC143.OpenMP', 'Microsoft.VC143.MFC'],
  }
  const readdir = (d) => dirs[d.replace(/\\/g, '/')] || []
  const p = findMsvcRedistDir({ AWD_VS_BUILDTOOLS_PATH: 'B', VCToolsRedistDir: 'Enterprise' }, { readdir })
  assert.strictEqual(p.replace(/\\/g, '/'), 'B/VC/Redist/MSVC/14.40.33807/x64/Microsoft.VC143.CRT')
  assert.throws(() => findMsvcRedistDir({ VCToolsRedistDir: 'Enterprise' }, { readdir }), /AWD_VS_BUILDTOOLS_PATH is not set/)
  const src = fs.readFileSync(path.join(__dirname, '..', 'scripts', 'prepare-python-service.js'), 'utf8')
  assert.doesNotMatch(src.replace(/never "vswhere -latest"/, ''), /-latest/)
})

test('refuses an AWD_MSVC_RUNTIME_DIR override in CI (round 2 a)', (t) => {
  for (const ci of [{ CI: 'true' }, { GITHUB_ACTIONS: 'true' }]) {
    assert.throws(() => bundleMsvcRuntime(tmp(t), { AWD_MSVC_RUNTIME_DIR: source(t), ...ci }, { inspect: signed, describeVs: () => 'x' }),
      /not allowed in CI/)
  }
})

test('the onnxruntime set from the 1.0.9 import tables is covered', () => {
  for (const n of ['msvcp140.dll', 'msvcp140_1.dll', 'vcruntime140.dll', 'vcruntime140_1.dll', 'msvcp140_atomic_wait.dll']) {
    assert.ok(MSVC_RUNTIME_DLLS.includes(n), n)
  }
})

test('the DLL gate refuses an empty or missing lib (review S1)', (t) => {
  const gate = path.join(__dirname, '..', 'scripts', 'check-win-dll-deps.py')
  const empty = tmp(t)
  for (const dir of [empty, path.join(empty, 'nope')]) {
    let code = 0
    try { execFileSync('python3', [gate, dir], { stdio: 'pipe' }) } catch (e) { code = e.status }
    assert.strictEqual(code, 1, dir)
  }
})
