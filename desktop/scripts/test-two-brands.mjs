#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Runs two packaged macOS apps of different brands at the same time, as one user, and checks that they share nothing:
//   node desktop/scripts/test-two-brands.mjs "<first>.app" "<second>.app" <evidence folder>
// Each signs in to a small account server of its own, opens its own matter, and is started a second time. What each app
// should use comes from the released 0.97.2 (default brand) or the brand's source folder, not from the package.
// Both get one temporary home folder; the real user's data is not touched. The apps open visible windows.
import assert from 'node:assert/strict'
import { execFileSync, spawn } from 'node:child_process'
import fs from 'node:fs'
import http from 'node:http'
import os from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { ownedBy, stopOwned } from './owned-process.mjs'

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

const readJson = (...parts) => JSON.parse(fs.readFileSync(path.join(path.dirname(fileURLToPath(import.meta.url)), ...parts), 'utf8'))
/** What this app must use, from outside the package. */
function expected(id) {
  if (id === 'aiworkdeck') { // brand-ok: the default brand, whose values come from its released package
    const { dataDir, ports, profileName, bundle } = readJson('../tests/fixtures/released-0.97.2.json')
    return { dataDir, ports, profileName, names: [path.basename(bundle, '.app')] }
  }
  const { name, ids } = readJson('../../brand/fixtures', id, 'brand.json')
  return { dataDir: ids.dataDirName, ports: ids.ports, profileName: ids.desktop.packageName, names: [name.full, ...Object.values(name.locales).map((l) => l.full).filter(Boolean)] }
}

/** Stands in for the brand's account server and knows one user. */
async function accountServer(id) {
  const user = { username: `user-of-${id}`, accountId: `account-of-${id}`, displayName: `User of ${id}` }
  const key = `awdk_test_${id}`
  const server = http.createServer((req, res) => {
    const mine = req.headers.authorization === `Bearer ${key}`
    if (req.headers.authorization && !mine) strangers.push(`${id}: ${req.url}`)
    const known = mine && req.url.split('?')[0] === '/api/account/me'
    res.writeHead(known ? 200 : mine ? 404 : 401, { 'Content-Type': 'application/json' })
    res.end(JSON.stringify(known ? user : { error: 'not_here' }))
  })
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve))
  return { user, key, server, url: `http://127.0.0.1:${server.address().port}` }
}
const strangers = [] // a key of one brand that reached the server of the other

function start(bundle, n, run, account) {
  const contents = path.join(path.resolve(bundle), 'Contents')
  const { id } = JSON.parse(fs.readFileSync(path.join(contents, 'Resources/brand.json'), 'utf8'))
  const [renderer, inspector] = [19610 + n * 2, 19611 + n * 2]
  const log = fs.openSync(path.join(out, `${id}-${run}.log`), 'w')
  const java = [`-Duser.home=${home}`, `-Dai.account.base-url=${account.url}`, ...['cn', 'intl'].map((site) => `-Dai.account.sites.${site}.base-url=${account.url}`)]
  const child = spawn(path.join(contents, 'MacOS', path.basename(bundle, '.app')),
    [`--remote-debugging-port=${renderer}`, `--inspect=127.0.0.1:${inspector}`, '--use-mock-keychain', '--password-store=basic'], {
      env: { PATH: '/usr/bin:/bin:/usr/sbin:/sbin', TMPDIR: process.env.TMPDIR, LANG: 'zh_CN.UTF-8', HOME: home, CFFIXED_USER_HOME: home,
        JAVA_TOOL_OPTIONS: java.join(' '), AWD_DISABLE_UPDATES: '1', PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD: '1' },
      stdio: ['ignore', log, log],
    })
  return {
    id, child, bundle, account, want: expected(id), backend: null,
    running: () => child.exitCode === null && child.signalCode === null,
    main: (code) => evaluate(inspector, (t) => t.type === 'node', `(async () => { const electron = process.mainModule.require('electron'); ${code} })()`),
    page: (code) => evaluate(renderer, (t) => t.type === 'page' && /index\.html/.test(t.url), `(async () => { ${code} })()`),
  }
}
const api = (app, route, body) => app.page(`const r = await fetch(window.checkbaDesktop.apiBaseUrl + ${JSON.stringify(route)}, ${body
  ? `{ method: 'POST', headers: { 'Content-Type': 'application/json' }, body: ${JSON.stringify(JSON.stringify(body))} }` : '{}'}); return { status: r.status, text: await r.text() }`)
const listening = (port) => { try { return execFileSync('/usr/sbin/lsof', ['-nP', `-iTCP:${port}`, '-sTCP:LISTEN', '-t'], { encoding: 'utf8' }).trim() } catch { return '' } }

const data = async (app, route, body) => {
  const { status, text } = await api(app, route, body)
  if (status !== 200 || JSON.parse(text).code !== 0) throw new Error(`${app.id}: ${route} answered ${status} ${text.slice(0, 300)}`)
  return JSON.parse(text).data
}

/** Waits for window and backend and checks where the app keeps its things. */
async function ready(app) {
  const { id, want } = app
  await until(() => app.page('return !!window.checkbaDesktop?.apiBaseUrl && document.readyState === "complete"'), `${id}: window`, 180)
  await until(async () => (await api(app, '/api/desktop/health')).status === 200, `${id}: backend`, 240)
  app.port = Number(new URL(await app.page('return window.checkbaDesktop.apiBaseUrl')).port)
  app.backend = listening(app.port).split('\n').map((pid) => ownedBy(Number(pid), app.child.pid)).find(Boolean) || null
  check(!!app.backend, `${id}: the backend on port ${app.port} was started by this app`)
  check(app.port === want.ports[0], `${id}: backend on the first port of its own chain (${app.port})`)
  const folders = await app.main("return [electron.app.getPath('home'), electron.app.getPath('userData')]")
  const [realHome, profile] = folders.map((f) => fs.realpathSync(f)) // macOS writes /var/... or /private/var/...
  assert.equal(realHome, home, 'the app must use the temporary home folder')
  check(profile === path.join(home, 'Library/Application Support', want.profileName), `${id}: own profile folder ${path.basename(profile)}`)
  check(fs.existsSync(path.join(home, want.dataDir, 'logs')), `${id}: own data folder ~/${want.dataDir}`)
  const [label, about] = await app.main('const m = electron.Menu.getApplicationMenu().items[0]; return [m.label, m.submenu.items[0].label]')
  check(want.names.includes(label) && about.includes(label), `${id}: the menu says "${label}" and "${about}"`)
}

/** Signed in as its own user, and only its own matter in the list. */
async function keepsItsOwn(app, other, when) {
  const { connected, username } = await data(app, '/api/account/status')
  check(connected === true && username === app.account.user.username, `${app.id}: signed in as ${username} ${when}`)
  const { status, text } = await api(app, '/api/projects/my')
  check(status === 200 && text.includes(`Matter of ${app.id}`) && !text.includes(`Matter of ${other.id}`), `${app.id}: lists its own matter only ${when}`)
}

async function quit(app) {
  await app.main('setTimeout(() => electron.app.quit(), 200)')
  await until(() => !app.running(), `${app.id}: quits`, 90)
  await until(() => !listening(app.port), `${app.id}: its backend stops`, 60)
}

const all = []
const servers = []
try {
  const ids = [first, second].map((b) => JSON.parse(fs.readFileSync(path.join(b, 'Contents/Resources/brand.json'), 'utf8')).id)
  assert.notEqual(ids[0], ids[1], 'two different brands are needed')
  for (const id of ids) servers.push(await accountServer(id))
  const launch = (run) => {
    const pair = [first, second].map((bundle, n) => start(bundle, n, run, servers[n]))
    all.push(...pair)
    return pair
  }

  let [a, b] = launch(1)
  for (const app of [a, b]) {
    await ready(app)
    await data(app, '/api/account/connect', { key: app.account.key })
    const matter = path.join(home, 'Documents', `Matter of ${app.id}`)
    fs.mkdirSync(matter)
    fs.writeFileSync(path.join(matter, 'note.txt'), app.id)
    await data(app, '/api/projects/open-local', { localRoot: matter })
  }
  for (const [app, other] of [[a, b], [b, a]]) {
    await keepsItsOwn(app, other, 'while both run')
    const png = await app.main('const w = electron.BrowserWindow.getAllWindows().find((x) => x.isVisible()); return (await w.webContents.capturePage()).toPNG().toString("base64")')
    fs.writeFileSync(path.join(out, `${app.id}.png`), Buffer.from(png, 'base64'))
  }
  await quit(a)
  await sleep(3000)
  check(b.running(), `${b.id}: keeps running after ${a.id} quit`)
  await keepsItsOwn(b, a, `after ${a.id} quit`)
  await quit(b)

  ;[a, b] = launch(2)
  for (const app of [a, b]) await ready(app)
  for (const [app, other] of [[a, b], [b, a]]) await keepsItsOwn(app, other, 'after a new start')
  check(!strangers.length, `no key reached the account server of the other brand ${strangers.join(', ')}`)
  await quit(b)
  await quit(a)
} catch (e) {
  check(false, e.message)
} finally {
  for (const app of all) {
    if (app.running()) app.child.kill('SIGKILL')
    if (app.backend) stopOwned(app.backend)
  }
  for (const { server } of servers) server.close()
  for (const { id, want } of all.slice(0, 2)) {
    const logs = path.join(home, want.dataDir, 'logs')
    if (fs.existsSync(logs)) fs.cpSync(logs, path.join(out, `${id}-logs`), { recursive: true })
  }
  fs.writeFileSync(path.join(out, 'result.txt'), `${results.join('\n')}\n`)
  fs.rmSync(home, { recursive: true, force: true })
}
process.exit(results.some((r) => r.startsWith('FAIL')) ? 1 : 0)
