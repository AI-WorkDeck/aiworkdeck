// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { setTimeout as sleep } from 'node:timers/promises'
import { fileURLToPath } from 'node:url'

const here = path.dirname(fileURLToPath(import.meta.url))
const script = path.join(here, 'with-test-home.py')
const pom = fs.readFileSync(path.join(here, '../../backend/pom.xml'), 'utf8')
const version = pom.match(/<artifactId>playwright<\/artifactId>\s*<version>([\w.-]+)</)[1]
const skip = process.platform === 'win32' ? 'macOS and Linux only' : false

// A stand-in for java: records each install and lays the browser out the way Playwright does.
const FAKE_JAVA = `#!/bin/sh
echo "$@" >> "$FAKE_LOG"
[ -n "$FAKE_FAIL" ] && exit 1
mkdir -p "$PLAYWRIGHT_BROWSERS_PATH/chromium-1"
[ -n "$FAKE_HANG" ] && { touch "$PLAYWRIGHT_BROWSERS_PATH/chromium-1/half"; echo $$ > "$FAKE_HANG"; exec sleep 60; }
sleep 1
touch "$PLAYWRIGHT_BROWSERS_PATH/chromium-1/INSTALLATION_COMPLETE"
`

function setup(t) {
  const dir = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'wth-')))
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }))
  const homes = path.join(dir, 'homes')
  const browsers = path.join(dir, 'browsers')
  fs.mkdirSync(homes)
  fs.mkdirSync(path.join(dir, 'jdk/bin'), { recursive: true })
  fs.writeFileSync(path.join(dir, 'jdk/bin/java'), FAKE_JAVA, { mode: 0o755 })
  for (const a of ['playwright', 'driver', 'driver-bundle']) {
    const folder = path.join(dir, 'm2/com/microsoft/playwright', a, version)
    fs.mkdirSync(folder, { recursive: true })
    fs.writeFileSync(path.join(folder, `${a}-${version}.jar`), '')
  }
  const log = path.join(dir, 'java.log')
  const env = {
    ...process.env, AWD_TEST_HOME_ROOT: homes, AWD_TEST_BROWSERS_DIR: browsers,
    AWD_TEST_M2_REPO: path.join(dir, 'm2'), JAVA_HOME: path.join(dir, 'jdk'), FAKE_LOG: log,
  }
  delete env.PLAYWRIGHT_BROWSERS_PATH
  delete env.PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD
  return {
    dir, homes, browsers, env,
    installs: () => (fs.existsSync(log) ? fs.readFileSync(log, 'utf8').trim().split('\n').length : 0),
  }
}

function start(env, ...command) {
  const child = spawn('python3', [script, '--', ...command], { env })
  child.out = ''
  child.err = ''
  child.stdout.on('data', d => { child.out += d })
  child.stderr.on('data', d => { child.err += d })
  child.done = new Promise(resolve => child.on('close', code => resolve({ code, out: child.out, err: child.err })))
  return child
}
const run = (env, ...command) => start(env, ...command).done
const PRINT = 'echo "$HOME|$AWD_HOME|$TMPDIR|$PLAYWRIGHT_BROWSERS_PATH|$PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD"'

async function until(check) {
  for (let i = 0; i < 150; i++) {
    if (check()) return
    await sleep(100)
  }
  assert.fail('timed out')
}
const alive = pid => { try { process.kill(pid, 0); return true } catch { return false } }

test('the second run reuses the browsers and each run gets its own home, removed afterwards', { skip }, async t => {
  const s = setup(t)
  const first = await run(s.env, 'sh', '-c', PRINT)
  const second = await run(s.env, 'sh', '-c', PRINT)
  assert.equal(first.code, 0, first.err)
  assert.equal(s.installs(), 1)
  const [a, b] = [first, second].map(r => r.out.trim().split('|'))
  assert.notEqual(a[0], b[0])
  assert.ok(a[0].startsWith(s.homes))
  assert.equal(a[1], path.join(a[0], '.awd-home'))
  assert.equal(a[2], path.join(a[0], 'tmp'))
  assert.equal(a[3], b[3])
  assert.ok(path.basename(a[3]).startsWith(`java-${version}-`))
  assert.equal(a[4], '1')
  assert.deepEqual(fs.readdirSync(s.homes), [])
})

test('two first runs at once download only once, and other versions stay', { skip }, async t => {
  const s = setup(t)
  const other = path.join(s.browsers, 'java-0.0.1-other/chromium-0')
  fs.mkdirSync(other, { recursive: true })
  const results = await Promise.all([run(s.env, 'sh', '-c', PRINT), run(s.env, 'sh', '-c', PRINT)])
  for (const r of results) assert.equal(r.code, 0, r.err)
  assert.equal(s.installs(), 1)
  assert.ok(fs.existsSync(other))
  assert.ok(!fs.readdirSync(s.browsers).some(n => n.endsWith('.partial')))
})

test('a leftover partial download is replaced, and a failed one is never published', { skip }, async t => {
  const s = setup(t)
  const failed = await run({ ...s.env, FAKE_FAIL: '1' }, 'sh', '-c', PRINT)
  assert.equal(failed.code, 0)
  assert.equal(failed.out.trim().split('|')[3], '')
  const lock = fs.readdirSync(s.browsers).find(n => n.endsWith('.lock'))
  assert.deepEqual(fs.readdirSync(s.browsers), [lock])
  fs.mkdirSync(path.join(s.browsers, lock.replace(/lock$/, 'partial'), 'browsers/chromium-9'), { recursive: true })
  const good = await run(s.env, 'sh', '-c', PRINT)
  assert.deepEqual(fs.readdirSync(good.out.trim().split('|')[3]), ['chromium-1'])
})

test('a download killed halfway is completed by the next run', { skip }, async t => {
  const s = setup(t)
  const pidFile = path.join(s.dir, 'java.pid')
  const child = start({ ...s.env, FAKE_HANG: pidFile }, 'true')
  await until(() => fs.existsSync(pidFile) && fs.readFileSync(pidFile, 'utf8').trim())
  child.kill('SIGKILL')
  process.kill(Number(fs.readFileSync(pidFile, 'utf8')), 'SIGKILL')
  await child.done
  assert.ok(!fs.readdirSync(s.browsers).some(n => n.startsWith('java-')), 'half a download is never published')
  const next = await run(s.env, 'sh', '-c', PRINT)
  const folder = next.out.trim().split('|')[3]
  assert.deepEqual(fs.readdirSync(path.join(folder, 'chromium-1')), ['INSTALLATION_COMPLETE'])
  assert.equal(s.installs(), 2)
  assert.ok(!fs.readdirSync(s.browsers).some(n => n.endsWith('.partial')))
})

for (const [signal, code] of [['SIGTERM', 143], ['SIGHUP', 129], ['SIGINT', 130]]) {
  test(`${signal} during the first download stops it and leaves the lock free`, { skip }, async t => {
    const s = setup(t)
    const pidFile = path.join(s.dir, 'java.pid')
    const child = start({ ...s.env, FAKE_HANG: pidFile }, 'sh', '-c', PRINT)
    await until(() => fs.existsSync(pidFile) && fs.readFileSync(pidFile, 'utf8').trim())
    const waiting = start(s.env, 'sh', '-c', PRINT)
    await until(() => waiting.err.includes('waiting'))
    waiting.kill(signal)
    assert.equal((await waiting.done).code, code, 'a run waiting for the lock stops too')
    child.kill(signal)
    const stopped = await child.done
    assert.equal(stopped.code, code, stopped.err)
    assert.equal(stopped.out, '', 'the command is not started')
    assert.ok(!alive(Number(fs.readFileSync(pidFile, 'utf8'))))
    assert.ok(!fs.readdirSync(s.browsers).some(n => n.endsWith('.partial')))
    const next = await run(s.env, 'sh', '-c', PRINT)
    assert.equal(next.code, 0, next.err)
    assert.doesNotMatch(next.err, /waiting/)
    assert.equal(s.installs(), 2)
  })
}

test('without a shared folder no browser variable is set', { skip }, async t => {
  const s = setup(t)
  const r = await run({ ...s.env, AWD_TEST_BROWSERS_DIR: '' }, 'sh', '-c', PRINT)
  assert.deepEqual(r.out.trim().split('|').slice(3), ['', ''])
  assert.equal(s.installs(), 0)
})

test('failure keeps the exit code and still removes the home, even with read-only folders', { skip }, async t => {
  const s = setup(t)
  const r = await run(s.env, 'sh', '-c',
    'cd "$HOME"; mkdir -p 1/2/3/4/5/6/7; touch 1/2/f; for d in 1/2/3/4/5/6/7 1/2/3/4/5/6 1/2/3/4/5 1/2/3/4 1/2/3 1/2 1; do chmod 0 $d; done; exit 7')
  assert.equal(r.code, 7, r.err)
  assert.deepEqual(fs.readdirSync(s.homes), [])
  assert.equal((await run(s.env, 'no-such-command-here')).code, 127)
  assert.deepEqual(fs.readdirSync(s.homes), [])
})

test('SIGTERM stops the command and its children, then removes the home', { skip }, async t => {
  const s = setup(t)
  const child = start(s.env, 'sh', '-c', 'sleep 60 & echo $!; wait')
  await until(() => child.out.trim())
  child.kill('SIGTERM')
  assert.equal((await child.done).code, 143)
  await until(() => !alive(Number(child.out)))
  assert.deepEqual(fs.readdirSync(s.homes), [])
})

test('a home left by kill -9 goes on the next start, but only once its processes are gone', { skip }, async t => {
  const s = setup(t)
  const child = start(s.env, 'sh', '-c', 'echo $$; exec sleep 60')
  await until(() => child.out.trim())
  child.kill('SIGKILL')
  const [left] = fs.readdirSync(s.homes)
  await run(s.env, 'true')
  assert.deepEqual(fs.readdirSync(s.homes), [left], 'its command is still running')
  const pid = Number(child.out)
  process.kill(pid, 'SIGKILL')
  await until(() => !alive(pid))
  const next = await run(s.env, 'true')
  assert.match(next.err, /removed a home left by a killed run/)
  assert.deepEqual(fs.readdirSync(s.homes), [])
})

test('cleanup ignores everything without a valid marker of ours and never follows links', { skip }, async t => {
  const s = setup(t)
  const marker = '.awd-test-home.json'
  const write = (name, body) => {
    fs.mkdirSync(path.join(s.homes, name, 'home'), { recursive: true })
    if (body !== undefined) fs.writeFileSync(path.join(s.homes, name, marker), body)
  }
  const ours = folder => JSON.stringify({ tool: 'aiworkdeck-with-test-home', path: folder, pid: 1, pgid: null })
  write('h-unmarked')
  write('h-garbled', '{')
  write('h-copied', ours(path.join(s.homes, 'elsewhere')))
  const outside = path.join(s.dir, 'outside')
  fs.mkdirSync(path.join(outside, 'home'), { recursive: true })
  fs.writeFileSync(path.join(outside, marker), ours(path.join(s.homes, 'h-link')))
  fs.symlinkSync(outside, path.join(s.homes, 'h-link'))
  // A real leftover that contains a link to a folder outside.
  write('h-ours', ours(path.join(s.homes, 'h-ours')))
  fs.symlinkSync(outside, path.join(s.homes, 'h-ours/home/link'))
  await run(s.env, 'true')
  assert.deepEqual(fs.readdirSync(s.homes).sort(), ['h-copied', 'h-garbled', 'h-link', 'h-unmarked'])
  assert.ok(fs.existsSync(path.join(outside, 'home')))
})

test('cleanup keeps a home whose recorded process group is alive or not a positive number', { skip }, async t => {
  const s = setup(t)
  const other = spawn('sleep', ['60'], { detached: true, stdio: 'ignore' })
  t.after(() => other.kill('SIGKILL'))
  const gone = spawn('true', [], { detached: true, stdio: 'ignore' })
  await new Promise(resolve => gone.on('close', resolve))
  const plant = (name, pgid) => {
    const folder = path.join(s.homes, name)
    fs.mkdirSync(path.join(folder, 'home'), { recursive: true })
    fs.writeFileSync(path.join(folder, '.awd-test-home.json'),
      JSON.stringify({ tool: 'aiworkdeck-with-test-home', path: folder, pid: 1, pgid }))
  }
  // No lock is held on any of these.
  plant('alive', other.pid)
  plant('negative', -gone.pid)
  plant('text', String(gone.pid))
  plant('zero', 0)
  plant('bool', true)
  plant('gone', gone.pid)
  await run(s.env, 'true')
  assert.deepEqual(fs.readdirSync(s.homes).sort(), ['alive', 'bool', 'negative', 'text', 'zero'])
  assert.ok(alive(other.pid))
})
