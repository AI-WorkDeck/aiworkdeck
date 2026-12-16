// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import vm from 'node:vm'
import crypto from 'node:crypto'

const source = fs.readFileSync(new URL('../../frontend/tests/desktop-e2e/electron-upgrade.mjs', import.meta.url), 'utf8')
const launchCode = source.slice(source.indexOf('const java ='), source.indexOf('\nasync function open(ext)'))

function fixture({ baseline = true } = {}) {
  const run = path.resolve('synthetic-run'), home = path.join(run, 'home')
  const oldExecutable = path.resolve('baseline-electron'), candidate = path.resolve('candidate-electron')
  const launches = [], records = new Map()
  let current, observed
  const binaryHash = executable => crypto.createHash('sha256').update(executable).digest('hex')
  const page = { url: () => 'file:///synthetic/h5/index.html', waitForFunction: async () => {} }
  const browser = { pages: async () => [page], disconnect() {} }
  const fakeFs = {
    realpathSync: value => path.resolve(value),
    readFileSync: () => JSON.stringify(observed),
    writeFileSync(file, value) { if (file === path.join(run, 'command.json') && JSON.parse(value).quit) current.exitCode = 0 }
  }
  const context = vm.createContext({
    assert, path, fs: fakeFs, process: { env: { AWD_ELECTRON_BINARY: candidate, ...(baseline ? { AWD_BASELINE_ELECTRON: oldExecutable } : {}) } },
    installedMode: false, root: path.resolve('synthetic-repo'), run, home, backendPort: 5269, cdpPort: 9222,
    wrapper: path.join(run, 'main.cjs'), commandFile: path.join(run, 'command.json'), env: {}, log: 0,
    productionBefore: {}, originalHashes: {}, console: { log() {} },
    spawn(executable, args) {
      launches.push({ executable, args })
      current = { pid: 100 + launches.length, exitCode: null, signalCode: null, kill() { current.signalCode = 'SIGTERM' } }
      observed = { execPath: executable, executableSha256: binaryHash(executable), pid: current.pid, ready: false,
        versions: { electron: executable === oldExecutable ? '31.0.0' : '32.0.0', chrome: '128.0.0.0', node: '20.0.0' }, paths: { home, userData: path.join(run, 'userData') } }
      return current
    },
    execFileSync: () => String(current.pid),
    fetch: async () => ({ json: async () => ({ webSocketDebuggerUrl: 'ws://synthetic' }) }),
    puppeteer: { connect: async () => browser },
    until: async fn => { const value = await fn(); assert.ok(value); return value }, sleep: async () => {},
    write: (name, value) => records.set(name, value), hash: binaryHash
  })
  vm.runInContext(launchCode + '\nglobalThis.driver = { start, quit, evidence };', context)
  return { ...context.driver, oldExecutable, candidate, launches, records, changeObserved: change => Object.assign(observed, change) }
}

test('configured baseline runs first, exits, then candidate reports its own executable and runtime', async () => {
  const f = fixture()
  const baseline = await f.start(f.oldExecutable, 'baseline')
  assert.equal(baseline.versions.electron, '31.0.0', 'baseline must not silently be the candidate')
  assert.equal(f.launches[0].executable, f.oldExecutable)
  await f.quit()
  const candidate = await f.start(f.candidate, 'candidate')
  assert.equal(candidate.versions.electron, '32.0.0')
  assert.notEqual(candidate.pid, baseline.pid)
  assert.deepEqual(f.launches.map(x => x.executable), [f.oldExecutable, f.candidate])
  for (const [phase, executable] of [['baseline', f.oldExecutable], ['candidate', f.candidate]]) {
    const identity = f.evidence.runtimeIdentities[phase]
    assert.equal(identity.execPath, executable)
    assert.equal(identity.requestedExecutable, executable)
    assert.equal(identity.pid, f.records.get(`${phase}-paths.json`).pid)
    assert.match(identity.executableSha256, /^[a-f0-9]{64}$/)
  }
  await f.quit()
})

test('without a baseline, candidate is the first and only launch', async () => {
  const f = fixture({ baseline: false })
  const actual = await f.start(f.candidate, 'candidate')
  assert.equal(actual.versions.electron, '32.0.0')
  assert.equal(f.launches.length, 1)
  assert.equal(f.evidence.runtimeIdentities.candidate.execPath, f.candidate)
  await f.quit()
})

test('phase acceptance rejects a reused different executable or stale/mismatched runtime evidence', async () => {
  const reused = fixture()
  await assert.rejects(reused.start(reused.candidate, 'candidate'), /requested executable/)
  await reused.quit()
  for (const change of [{ pid: 999 }, { execPath: path.resolve('wrong-electron') }, { executableSha256: 'wrong' }, { versions: { electron: '', chrome: '128.0.0.0', node: '20.0.0' } }]) {
    const f = fixture()
    f.changeObserved(change)
    await assert.rejects(f.start(f.oldExecutable, 'baseline'))
    assert.equal(f.evidence.runtimeIdentities?.baseline, undefined)
    await f.quit()
  }
})

test('generated wrapper records actual process executable, hash, PID and runtime versions', () => {
  const record = source.split('\n').find(line => line.startsWith("fs.writeFileSync(path.join(run,'paths.json')"))
  assert.ok(record)
  const bytes = Buffer.from('synthetic executable bytes'), versions = { electron: '31.0.0', chrome: '128.0.0.0', node: '20.0.0' }
  const executable = path.resolve('actual-electron'), run = path.resolve('synthetic-run')
  let saved
  vm.runInNewContext(record, {
    path, run, require: name => { assert.equal(name, 'node:crypto'); return crypto },
    process: { execPath: executable, pid: 71, versions },
    app: { isReady: () => false, getPath: key => path.join(run, key) },
    fs: { realpathSync: value => value, readFileSync: value => { assert.equal(value, executable); return bytes }, writeFileSync: (_file, value) => { saved = JSON.parse(value) } }
  })
  assert.equal(saved.execPath, executable)
  assert.equal(saved.executableSha256, crypto.createHash('sha256').update(bytes).digest('hex'))
  assert.equal(saved.pid, 71)
  assert.deepEqual(saved.versions, versions)
  assert.equal(saved.ready, false)
})
