// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#3078: a local service and the processes it opened end when the app is killed. Real processes throughout.
const test = require('node:test')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const os = require('node:os')
const path = require('node:path')
const { spawn, spawnSync } = require('node:child_process')
const { guardedPythonEnv } = require('../main/services/pysvc-runtime')
const { createServiceManager, findFreePort } = require('../main/services/service-manager')

const PYTHON = (process.platform === 'win32' ? ['python', 'python3'] : ['python3', 'python'])
  .find((c) => spawnSync(c, ['-c', 'import sys; sys.exit(sys.version_info < (3, 8))']).status === 0)
if (!PYTHON && process.env.CI) throw new Error('Python is needed for these tests')

// Like MinerU: the service opens a worker through multiprocessing, which imports the main module again.
const SERVICE = `
import json, multiprocessing as mp, os, sys, time
from http.server import BaseHTTPRequestHandler, HTTPServer

def work(q):
    q.put({
        'worker': os.getpid(),
        'sawParent': 'AWD_PARENT_PID' in os.environ,
        'guardLoaded': 'sitecustomize' in sys.modules,
        'downstreamDir': os.environ.get('AWD_TEST_DOWNSTREAM_DIR', '')
    })
    time.sleep(600)

if __name__ == '__main__':
    q = mp.get_context('spawn').Queue()
    mp.get_context('spawn').Process(target=work, args=(q,)).start()
    info = q.get()
    info['service'] = os.getpid()
    info['serviceDownstreamDir'] = os.environ.get('AWD_TEST_DOWNSTREAM_DIR', '')
    body = json.dumps(info).encode()
    class H(BaseHTTPRequestHandler):
        def do_GET(self):
            self.send_response(200); self.end_headers(); self.wfile.write(body)
        def log_message(self, *a): pass
    HTTPServer(('127.0.0.1', int(os.environ['PORT'])), H).serve_forever()
`

// Mirrors prepare-python-service.js lib/sitecustomize.py: resolves a sibling dir via __file__.
const DOWNSTREAM_SITE = `
import os as _os
_d = _os.path.join(_os.path.dirname(_os.path.abspath(__file__)), '_awd_msvcrt')
if _os.path.isdir(_d):
    _os.environ['AWD_TEST_DOWNSTREAM_DIR'] = _d
`

const alive = (pid) => { try { process.kill(pid, 0); return true } catch (_) { return false } }
async function gone(pids, ms = 8000) {
  for (const end = Date.now() + ms; Date.now() < end;) {
    if (!pids.some(alive)) return true
    await new Promise((r) => setTimeout(r, 100))
  }
  return false
}
function tempDir(t) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-guard-'))
  t.after(() => fs.rmSync(dir, { recursive: true, force: true, maxRetries: 10 }))
  fs.writeFileSync(path.join(dir, 'service.py'), SERVICE)
  return dir
}
function fakePackLib(dir) {
  const libDir = path.join(dir, 'pack-lib')
  const crtDir = path.join(libDir, '_awd_msvcrt')
  fs.mkdirSync(crtDir, { recursive: true })
  fs.writeFileSync(path.join(libDir, 'sitecustomize.py'), DOWNSTREAM_SITE)
  return { libDir, crtDir }
}
async function infoAt(t, port) {
  for (const end = Date.now() + 20000; ;) {
    try {
      const info = await (await fetch(`http://127.0.0.1:${port}`)).json()
      const pids = [Number(info.service), Number(info.worker)]
      t.after(() => pids.filter(alive).forEach((p) => process.kill(p, 'SIGKILL')))
      assert.equal(info.sawParent, false, 'only the service itself follows the app')
      assert.equal(info.guardLoaded, true)
      return { ...info, pids }
    } catch (e) {
      if (e.code === 'ERR_ASSERTION' || Date.now() > end) throw e
      await new Promise((r) => setTimeout(r, 100))
    }
  }
}

test('the app is killed: the service and its worker end by themselves', { skip: !PYTHON }, async (t) => {
  const dir = tempDir(t)
  const port = await findFreePort()
  const app = spawn(process.execPath, ['-e', `
    const { guardedPythonEnv } = require(${JSON.stringify(require.resolve('../main/services/pysvc-runtime'))})
    const env = { ...process.env, PORT: '${port}', ...guardedPythonEnv({ dataDir: ${JSON.stringify(dir)} }, 'none') }
    require('child_process').spawn(${JSON.stringify(PYTHON)}, [${JSON.stringify(path.join(dir, 'service.py'))}], { env, stdio: 'inherit' })
    setInterval(() => {}, 1000)`], { stdio: 'inherit' })
  t.after(() => app.kill('SIGKILL'))
  const { pids } = await infoAt(t, port)
  await new Promise((r) => setTimeout(r, 2500))
  assert.ok(pids.every(alive), 'nothing ends while the app is there')
  app.kill('SIGKILL')
  assert.ok(await gone(pids), `still running: ${pids.filter(alive)}`)
})

test('downstream lib/sitecustomize.py chain-loads with its own __file__ in both service and spawned worker alongside the guard', { skip: !PYTHON }, async (t) => {
  const dir = tempDir(t)
  const { libDir, crtDir } = fakePackLib(dir)
  const port = await findFreePort()
  const app = spawn(process.execPath, ['-e', `
    const { guardedPythonEnv } = require(${JSON.stringify(require.resolve('../main/services/pysvc-runtime'))})
    const env = { ...process.env, PORT: '${port}', ...guardedPythonEnv({ dataDir: ${JSON.stringify(dir)} }, ${JSON.stringify(libDir)}) }
    require('child_process').spawn(${JSON.stringify(PYTHON)}, [${JSON.stringify(path.join(dir, 'service.py'))}], { env, stdio: 'inherit' })
    setInterval(() => {}, 1000)`], { stdio: 'inherit' })
  t.after(() => app.kill('SIGKILL'))
  const info = await infoAt(t, port)
  const norm = (p) => fs.realpathSync(p)
  assert.equal(norm(info.serviceDownstreamDir), norm(crtDir), 'service must run downstream lib/sitecustomize.py with its own __file__')
  assert.equal(norm(info.downstreamDir), norm(crtDir), 'spawned worker must also run downstream lib/sitecustomize.py with its own __file__')
  app.kill('SIGKILL')
  assert.ok(await gone(info.pids), `still running: ${info.pids.filter(alive)}`)
})

test('forceKillAll ends the worker of a service too', { skip: !PYTHON }, async (t) => {
  const dir = tempDir(t)
  const { libDir, crtDir } = fakePackLib(dir)
  const mgr = createServiceManager({ packaged: false, dataDir: dir, projectRoot: __dirname })
  t.after(() => mgr.forceKillAll())
  mgr.register({ name: 's', logName: 's', port: findFreePort, startTimeoutMs: () => 20000,
    commands: (ctx) => [{ cmd: PYTHON, args: [path.join(dir, 'service.py')], cwd: dir,
      env: { ...process.env, PORT: String(ctx.ports.s), ...guardedPythonEnv(ctx, libDir) } }] })
  await mgr.allocatePorts()
  assert.equal((await mgr.start('s')).ok, true)
  const info = await infoAt(t, mgr.ports.s)
  assert.equal(fs.realpathSync(info.downstreamDir), fs.realpathSync(crtDir))
  mgr.forceKillAll()
  assert.ok(await gone(info.pids), `still running: ${info.pids.filter(alive)}`)
})

test('stopAll ends the worker of a service too (POSIX process group and Windows job)', { skip: !PYTHON }, async (t) => {
  const dir = tempDir(t)
  const { libDir } = fakePackLib(dir)
  const mgr = createServiceManager({ packaged: false, dataDir: dir, projectRoot: __dirname })
  t.after(() => mgr.forceKillAll())
  mgr.register({ name: 's', logName: 's', port: findFreePort, startTimeoutMs: () => 20000,
    commands: (ctx) => [{ cmd: PYTHON, args: [path.join(dir, 'service.py')], cwd: dir,
      env: { ...process.env, PORT: String(ctx.ports.s), ...guardedPythonEnv(ctx, libDir) } }] })
  await mgr.allocatePorts()
  assert.equal((await mgr.start('s')).ok, true)
  const { pids } = await infoAt(t, mgr.ports.s)
  await mgr.stopAll()
  assert.ok(await gone(pids), `still running after stopAll: ${pids.filter(alive)}`)
})

test('all four services are guarded, and a data directory that cannot be written does not stop them', (t) => {
  for (const s of ['mineru', 'kokoro', 'pptx', 'asr']) {
    const src = fs.readFileSync(path.join(__dirname, `../main/services/${s}-service.js`), 'utf8')
    assert.match(src, /\.\.\.guardedPythonEnv\(ctx, libDir\(ctx\)\)/, s)
    assert.doesNotMatch(src, /PYTHONPATH:/, s)
  }
  const dir = tempDir(t)
  assert.deepEqual(guardedPythonEnv({ dataDir: dir }, '/lib'),
    { PYTHONPATH: path.join(dir, 'pysvc-guard') + path.delimiter + '/lib', AWD_PARENT_PID: String(process.pid) })
  assert.deepEqual(guardedPythonEnv({ dataDir: path.join(dir, 'service.py') }, '/lib'), { PYTHONPATH: '/lib' })
})
