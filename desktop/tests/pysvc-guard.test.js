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
import multiprocessing as mp, os, sys, time
from http.server import BaseHTTPRequestHandler, HTTPServer

def work(q):
    q.put((os.getpid(), 'AWD_PARENT_PID' in os.environ, 'sitecustomize' in sys.modules))
    time.sleep(600)

if __name__ == '__main__':
    q = mp.get_context('spawn').Queue()
    mp.get_context('spawn').Process(target=work, args=(q,)).start()
    body = ' '.join(map(str, (os.getpid(), *q.get()))).encode()
    class H(BaseHTTPRequestHandler):
        def do_GET(self):
            self.send_response(200); self.end_headers(); self.wfile.write(body)
        def log_message(self, *a): pass
    HTTPServer(('127.0.0.1', int(os.environ['PORT'])), H).serve_forever()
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
async function pidsAt(t, port) {
  for (const end = Date.now() + 20000; ;) {
    try {
      const [service, worker, sawParent, guardLoaded] = (await (await fetch(`http://127.0.0.1:${port}`)).text()).split(' ')
      const pids = [Number(service), Number(worker)]
      t.after(() => pids.filter(alive).forEach((p) => process.kill(p, 'SIGKILL')))
      assert.equal(sawParent, 'False', 'only the service itself follows the app')
      assert.equal(guardLoaded, 'True')
      return pids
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
  const pids = await pidsAt(t, port)
  await new Promise((r) => setTimeout(r, 2500))
  assert.ok(pids.every(alive), 'nothing ends while the app is there')
  app.kill('SIGKILL')
  assert.ok(await gone(pids), `still running: ${pids.filter(alive)}`)
})

test('forceKillAll ends the worker of a service too', { skip: !PYTHON }, async (t) => {
  const dir = tempDir(t)
  const mgr = createServiceManager({ packaged: false, dataDir: dir, projectRoot: __dirname })
  t.after(() => mgr.forceKillAll())
  mgr.register({ name: 's', logName: 's', port: findFreePort, startTimeoutMs: () => 20000,
    commands: (ctx) => [{ cmd: PYTHON, args: [path.join(dir, 'service.py')], cwd: dir,
      env: { ...process.env, PORT: String(ctx.ports.s), ...guardedPythonEnv(ctx, 'none') } }] })
  await mgr.allocatePorts()
  assert.equal((await mgr.start('s')).ok, true)
  const pids = await pidsAt(t, mgr.ports.s)
  mgr.forceKillAll()
  assert.ok(await gone(pids), `still running: ${pids.filter(alive)}`)
})

test('all four services are guarded, and a data directory that cannot be written does not stop them', (t) => {
  for (const s of ['mineru', 'kokoro', 'pptx', 'asr']) {
    const src = fs.readFileSync(path.join(__dirname, `../main/services/${s}-service.js`), 'utf8')
    assert.match(src, /\.\.\.guardedPythonEnv\(ctx, libDir\(ctx\)\)/, s)
    assert.doesNotMatch(src, /PYTHONPATH:/, s)
  }
  const dir = tempDir(t)
  assert.deepEqual(guardedPythonEnv({ dataDir: dir }, '/lib'),
    { PYTHONPATH: '/lib' + path.delimiter + path.join(dir, 'pysvc-guard'), AWD_PARENT_PID: String(process.pid) })
  assert.deepEqual(guardedPythonEnv({ dataDir: path.join(dir, 'service.py') }, '/lib'), { PYTHONPATH: '/lib' })
})
