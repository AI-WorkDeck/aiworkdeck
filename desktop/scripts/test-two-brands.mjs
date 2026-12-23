#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Runs two packaged macOS apps of different brands at the same time, as one user, and checks that they share nothing:
//   node desktop/scripts/test-two-brands.mjs "<first>.app" "<second>.app" <evidence folder>
// Both get one temporary home folder; the real user's data is not touched. The apps open visible windows.
import assert from 'node:assert/strict'
import { execFileSync, spawn } from 'node:child_process'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'

const [first, second, outArg] = process.argv.slice(2)
if (!first || !second || !outArg || process.platform !== 'darwin') {
  console.error('usage (macOS): node test-two-brands.mjs "<first>.app" "<second>.app" <evidence folder>')
  process.exit(2)
}
const out = path.resolve(outArg)
fs.mkdirSync(out, { recursive: true })
const home = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'awd-two-brands-')))
for (const dir of ['Library/Application Support', 'Documents', 'Desktop']) fs.mkdirSync(path.join(home, dir), { recursive: true })

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms))
const results = []
function check(value, label) {
  results.push(`${value ? 'PASS' : 'FAIL'}  ${label}`)
  console.log(results.at(-1))
}
async function until(fn, label, seconds) {
  let last
  for (const end = Date.now() + seconds * 1000; Date.now() < end; await sleep(500)) {
    try { const value = await fn(); if (value) return value } catch (e) { last = e.message }
  }
  throw new Error(`timed out: ${label}${last ? ` (${last})` : ''}`)
}

/** Runs an expression in a debugger target: the main process or the workbench page. */
async function evaluate(port, isTarget, expression) {
  const targets = await (await fetch(`http://127.0.0.1:${port}/json/list`, { signal: AbortSignal.timeout(3000) })).json()
  const target = targets.find(isTarget)
  assert(target, 'debugger target not there yet')
  const ws = new WebSocket(target.webSocketDebuggerUrl)
  try {
    return await new Promise((resolve, reject) => {
      const timer = setTimeout(() => reject(new Error('no answer')), 60000)
      ws.onerror = () => reject(new Error('debugger connection failed'))
      ws.onopen = () => ws.send(JSON.stringify({ id: 1, method: 'Runtime.evaluate', params: { expression, awaitPromise: true, returnByValue: true } }))
      ws.onmessage = ({ data }) => {
        const { id, result, error } = JSON.parse(data)
        if (id !== 1) return
        clearTimeout(timer)
        if (error || result.exceptionDetails) reject(new Error(JSON.stringify(error || result.exceptionDetails).slice(0, 500)))
        else resolve(result.result.value)
      }
    })
  } finally { ws.close() }
}

function start(bundle, n) {
  const contents = path.join(path.resolve(bundle), 'Contents')
  const brand = JSON.parse(fs.readFileSync(path.join(contents, 'Resources/brand.json'), 'utf8'))
  const [renderer, inspector] = [19610 + n * 2, 19611 + n * 2]
  const log = fs.openSync(path.join(out, `${brand.id}.log`), 'w')
  const child = spawn(path.join(contents, 'MacOS', path.basename(bundle, '.app')),
    [`--remote-debugging-port=${renderer}`, `--inspect=127.0.0.1:${inspector}`, '--use-mock-keychain', '--password-store=basic'], {
      env: { PATH: '/usr/bin:/bin:/usr/sbin:/sbin', TMPDIR: process.env.TMPDIR, LANG: 'zh_CN.UTF-8', HOME: home, CFFIXED_USER_HOME: home,
        JAVA_TOOL_OPTIONS: `-Duser.home=${home}`, AWD_DISABLE_UPDATES: '1', PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD: '1' },
      stdio: ['ignore', log, log],
    })
  return {
    brand, child, bundle,
    running: () => child.exitCode === null && child.signalCode === null,
    main: (code) => evaluate(inspector, (t) => t.type === 'node', `(async () => { const electron = process.mainModule.require('electron'); ${code} })()`),
    page: (code) => evaluate(renderer, (t) => t.type === 'page' && /index\.html/.test(t.url), `(async () => { ${code} })()`),
  }
}
const api = (app, route, body) => app.page(`const r = await fetch(window.checkbaDesktop.apiBaseUrl + ${JSON.stringify(route)}, ${body
  ? `{ method: 'POST', headers: { 'Content-Type': 'application/json' }, body: ${JSON.stringify(JSON.stringify(body))} }` : '{}'}); return { status: r.status, text: await r.text() }`)
const listening = (port) => { try { return execFileSync('/usr/sbin/lsof', ['-nP', `-iTCP:${port}`, '-sTCP:LISTEN', '-t'], { encoding: 'utf8' }).trim() } catch { return '' } }

const apps = []
try {
  apps.push(start(first, 0), start(second, 1))
  const [a, b] = apps
  assert.notEqual(a.brand.id, b.brand.id, 'two different brands are needed')

  for (const app of apps) {
    const { id, ids, name } = app.brand
    await until(() => app.page('return !!window.checkbaDesktop?.apiBaseUrl && document.readyState === "complete"'), `${id}: window`, 180)
    await until(async () => (await api(app, '/api/desktop/health')).status === 200, `${id}: backend`, 240)
    app.port = Number(new URL(await app.page('return window.checkbaDesktop.apiBaseUrl')).port)
    app.info = await app.main("return { name: electron.app.getName(), userData: electron.app.getPath('userData'), home: electron.app.getPath('home') }")
    // macOS writes the same folder as /var/... or /private/var/...
    assert.equal(fs.realpathSync(app.info.home), home, 'the app must use the temporary home folder')
    check(app.port === ids.ports[0], `${id}: backend on the first port of its own chain (${app.port})`)
    check(fs.realpathSync(app.info.userData) === path.join(home, 'Library/Application Support', ids.desktop.packageName), `${id}: own profile folder ${path.basename(app.info.userData)}`)

    app.matter = path.join(home, 'Documents', `Matter of ${id}`)
    fs.mkdirSync(app.matter)
    fs.writeFileSync(path.join(app.matter, 'note.txt'), id)
    const opened = await api(app, '/api/projects/open-local', { localRoot: app.matter })
    check(opened.status === 200 && JSON.parse(opened.text).code === 0, `${id}: opens its own matter`)
    check(fs.existsSync(path.join(home, ids.dataDirName, 'logs')), `${id}: own data folder ~/${ids.dataDirName}`)
    check((await app.main('return electron.Menu.getApplicationMenu()?.items[0]?.label')).length > 0, `${id}: ${name.full} has its menu`)
  }

  for (const [app, other] of [[a, b], [b, a]]) {
    const projects = (await api(app, '/api/projects')).text
    check(projects.includes(`Matter of ${app.brand.id}`) && !projects.includes(`Matter of ${other.brand.id}`), `${app.brand.id}: lists its own matter only`)
    const png = await app.main('const w = electron.BrowserWindow.getAllWindows().find((x) => x.isVisible()); return (await w.webContents.capturePage()).toPNG().toString("base64")')
    fs.writeFileSync(path.join(out, `${app.brand.id}.png`), Buffer.from(png, 'base64'))
  }
  const folders = fs.readdirSync(home).filter((f) => f.startsWith('.') && fs.statSync(path.join(home, f)).isDirectory()).sort()
  console.log(`      folders in the home folder: ${folders.join(' ')}`)

  await a.main('setTimeout(() => electron.app.quit(), 200)')
  await until(() => !a.running(), `${a.brand.id}: quits`, 90)
  await until(() => !listening(a.port), `${a.brand.id}: its backend stops`, 60)
  await sleep(3000)
  check(b.running() && (await api(b, '/api/desktop/health')).status === 200, `${b.brand.id}: keeps running after ${a.brand.id} quit`)
  await b.main('setTimeout(() => electron.app.quit(), 200)')
  await until(() => !b.running(), `${b.brand.id}: quits`, 90)
} catch (e) {
  check(false, e.message)
} finally {
  for (const app of apps) if (app.running()) app.child.kill('SIGKILL')
  for (const app of apps) if (app.port) for (const pid of listening(app.port).split('\n').filter(Boolean)) process.kill(Number(pid), 'SIGKILL')
  for (const { brand } of apps) {
    const logs = path.join(home, brand.ids.dataDirName, 'logs')
    if (fs.existsSync(logs)) fs.cpSync(logs, path.join(out, `${brand.id}-logs`), { recursive: true })
  }
  fs.writeFileSync(path.join(out, 'result.txt'), `${results.join('\n')}\n`)
  fs.rmSync(home, { recursive: true, force: true })
}
process.exit(results.some((r) => r.startsWith('FAIL')) ? 1 : 0)
