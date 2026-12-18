// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
const test = require('node:test')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const os = require('node:os')
const path = require('node:path')
const { EventEmitter } = require('node:events')
const { spawn } = require('node:child_process')

const {
  MAC_WAIT_AND_OPEN_SCRIPT,
  macAppBundlePath,
  filterRelaunchArgs,
  forwardedRelaunchEnv,
  buildMacOpenArgs,
  relaunchApp,
} = require('../main/relaunch')
const { createFullUpdate } = require('../main/services/full-update')

test('macAppBundlePath resolves .app bundle root and rejects non-bundle paths', () => {
  assert.equal(
    macAppBundlePath('/Applications/AI WorkDeck.app/Contents/MacOS/AI WorkDeck'),
    '/Applications/AI WorkDeck.app'
  )
  assert.equal(
    macAppBundlePath('/Users/alice/My Apps/AI WorkDeck.app/Contents/MacOS/AI WorkDeck'),
    '/Users/alice/My Apps/AI WorkDeck.app'
  )
  assert.equal(macAppBundlePath('/usr/local/bin/electron'), null)
  assert.equal(macAppBundlePath('/Applications/NotAnApp/Contents/MacOS/AI WorkDeck'), null)
  assert.equal(macAppBundlePath('/Applications/.app/Contents/MacOS/AI WorkDeck'), null)
  assert.equal(macAppBundlePath(''), null)
})

test('filterRelaunchArgs drops macOS LaunchServices -psn and internal relaunch/type flags', () => {
  assert.deepEqual(
    filterRelaunchArgs([
      '/Applications/AI WorkDeck.app/Contents/MacOS/AI WorkDeck',
      '-psn_0_123456',
      '--relaunch',
      '--type=relauncher',
      '--user-data-dir=/tmp/awd-isolated',
      '--enable-logging',
      '',
    ]),
    ['--user-data-dir=/tmp/awd-isolated', '--enable-logging']
  )
})

test('forwardedRelaunchEnv only forwards allowlisted isolation env vars and rejects NUL bytes', () => {
  assert.deepEqual(
    forwardedRelaunchEnv({
      AWD_HOME: '/tmp/isolated home',
      CHECKBA_BACKEND_PORT: '15269',
      AWD_DISABLE_UPDATES: '1',
      SECRET_API_KEY: 'must-not-leak',
      PATH: '/usr/bin',
      AWD_EDITOR_ENGINE: 'bad\0value',
    }),
    [
      ['AWD_HOME', '/tmp/isolated home'],
      ['AWD_DISABLE_UPDATES', '1'],
      ['CHECKBA_BACKEND_PORT', '15269'],
    ]
  )
})

test('relaunchApp uses detached macOS open -n waiter for packaged .app bundles instead of app.relaunch()', () => {
  const spawns = []
  const logs = []
  let nativeRelaunchCalls = 0
  let unrefCalls = 0
  const app = {
    isPackaged: true,
    relaunch: () => { nativeRelaunchCalls++ },
  }
  const fakeChild = new EventEmitter()
  fakeChild.unref = () => { unrefCalls++ }

  const result = relaunchApp(app, {
    platform: 'darwin',
    execPath: '/Applications/AI WorkDeck.app/Contents/MacOS/AI WorkDeck',
    pid: 89497,
    argv: [
      '/Applications/AI WorkDeck.app/Contents/MacOS/AI WorkDeck',
      '-psn_0_987654',
      '--user-data-dir=/tmp/profile',
    ],
    env: { AWD_HOME: '/tmp/awd-test', UNRELATED_SECRET: 'nope' },
    existsSync: (p) => p === '/Applications/AI WorkDeck.app',
    spawn: (cmd, args, opts) => {
      spawns.push({ cmd, args, opts })
      return fakeChild
    },
    log: (type, data) => logs.push({ type, data }),
  })

  assert.equal(result.method, 'macos-open')
  assert.equal(nativeRelaunchCalls, 0, 'packaged macOS must not use Electron app.relaunch()')
  assert.equal(unrefCalls, 1)
  assert.equal(spawns.length, 1)
  assert.equal(spawns[0].cmd, '/bin/sh')
  assert.deepEqual(spawns[0].opts, { detached: true, stdio: 'ignore' })
  assert.deepEqual(spawns[0].args, [
    '-c',
    MAC_WAIT_AND_OPEN_SCRIPT,
    '_',
    '89497',
    '-n',
    '--env',
    'AWD_HOME=/tmp/awd-test',
    '/Applications/AI WorkDeck.app',
    '--args',
    '--user-data-dir=/tmp/profile',
  ])
  assert.equal(logs[0].type, 'relaunch-scheduled')
  assert.equal(logs[0].data.method, 'macos-open')
})

test('relaunchApp falls back to app.relaunch() when spawn throws, unpackaged, or non-macOS', () => {
  for (const [label, opts] of [
    ['spawn error on packaged macOS', {
      platform: 'darwin',
      isPackaged: true,
      execPath: '/Applications/AI WorkDeck.app/Contents/MacOS/AI WorkDeck',
      pid: 1234,
      existsSync: () => true,
      spawn: () => { throw new Error('EAGAIN') },
    }],
    ['unpackaged macOS dev', {
      platform: 'darwin',
      isPackaged: false,
      execPath: '/Applications/Electron.app/Contents/MacOS/Electron',
      pid: 1234,
      existsSync: () => true,
    }],
    ['Windows packaged', {
      platform: 'win32',
      isPackaged: true,
      execPath: 'C:\\Program Files\\AI WorkDeck\\AI WorkDeck.exe',
      pid: 1234,
    }],
    ['Linux packaged', {
      platform: 'linux',
      isPackaged: true,
      execPath: '/opt/AI WorkDeck/aiworkdeck',
      pid: 1234,
    }],
  ]) {
    let calls = 0
    const res = relaunchApp({ relaunch: () => { calls++ } }, opts)
    assert.equal(res.method, 'electron-relaunch', label)
    assert.equal(calls, 1, label)
  }
})

test('macOS wait script waits for old PID exit and ignores SIGTERM before launching', { skip: process.platform !== 'darwin' }, async (t) => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-relaunch-test-'))
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }))
  const marker = path.join(dir, 'launched.txt')
  const probeScript = MAC_WAIT_AND_OPEN_SCRIPT.replace(
    'exec /usr/bin/open "$@"',
    'printf "%s\\n" "$@" > "$MARKER_FILE"'
  )

  // Spawn a real short-lived process representing the exiting Electron PID.
  const oldProc = spawn(process.execPath, ['-e', 'setTimeout(() => process.exit(0), 250)'], { stdio: 'ignore' })
  assert.ok(oldProc.pid > 0)

  const waiter = spawn('/bin/sh', ['-c', probeScript, '_', String(oldProc.pid), '-n', '/Applications/AI WorkDeck.app'], {
    detached: true,
    stdio: 'ignore',
    env: { ...process.env, MARKER_FILE: marker },
  })
  const waiterDone = new Promise((resolve, reject) => {
    waiter.once('error', reject)
    waiter.once('exit', resolve)
  })

  // Simulate loginwindow sending SIGTERM to subordinates while oldProc is still exiting.
  await new Promise((r) => setTimeout(r, 60))
  assert.equal(fs.existsSync(marker), false, 'waiter must not launch before old PID exits')
  try { process.kill(waiter.pid, 'SIGTERM') } catch (_) { /* ignore */ }

  const exitCode = await waiterDone
  assert.equal(exitCode, 0)
  assert.equal(fs.existsSync(marker), true, 'waiter must survive SIGTERM and launch after old PID exits')
  const argsWritten = fs.readFileSync(marker, 'utf8').trim().split('\n')
  assert.deepEqual(argsWritten, ['-n', '/Applications/AI WorkDeck.app'])
  assert.deepEqual(buildMacOpenArgs('/Applications/AI WorkDeck.app'), ['-n', '/Applications/AI WorkDeck.app'])
})

test('full-update macOS quitAndInstall async failure uses injected relaunch helper before exit(0)', async (t) => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-full-relaunch-'))
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }))
  const native = new EventEmitter()
  const events = []
  native.setFeedURL = () => {}
  native.checkForUpdates = () => native.emit('update-downloaded')
  native.quitAndInstall = () => setImmediate(() => native.emit('error', new Error('ShipIt failed')))
  fs.writeFileSync(path.join(dir, 'update.dmg'), 'synthetic dmg')
  const app = {
    relaunch: () => events.push('raw-relaunch'),
    exit: (code) => events.push(`exit:${code}`),
  }
  const updater = createFullUpdate({
    app,
    platform: 'darwin',
    dataDir: dir,
    autoUpdater: native,
    relaunch: () => events.push('safe-relaunch'),
  }, async (cmd, args) => {
    if (cmd.endsWith('hdiutil') && args[0] === 'attach') fs.mkdirSync(path.join(args.at(-1), 'AI WorkDeck.app'))
    if (cmd.endsWith('plutil')) return { stdout: '0.96.0' }
    if (cmd.endsWith('ditto')) fs.writeFileSync(args.at(-1), 'zip')
    return { stdout: '' }
  })
  await updater.prepare(path.join(dir, 'update.dmg'), '0.96.0')
  assert.equal(await updater.installOnQuit(true), true)
  await new Promise((r) => setImmediate(r))
  assert.deepEqual(events, ['safe-relaunch', 'exit:0'])
})
