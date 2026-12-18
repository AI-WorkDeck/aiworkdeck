// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Disposable GitHub macOS runner only. Genuine signed bundles and native Squirrel;
// FEED=test (default): the ephemeral manifest signer is a fixture, NOT production feed trust evidence.
// FEED=intl|cn: no fixture and no key/manifest override; the installed baseline picks the live feed
// for that site from site.json and verifies it with its built-in key.
// This verifies installation/data persistence, NOT live AI or LOWA recovery.
import assert from 'node:assert/strict'
import { createHash, createPublicKey, randomUUID, verify } from 'node:crypto'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { execFileSync, spawn, spawnSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'
import { downloadBuild as downloadVerifiedBuild } from './download-upgrade-build.mjs'
import { validateVersions } from './test-full-upgrade-mac-feed.mjs'

const run = (file, args = [], options = {}) => execFileSync(file, args, { encoding: 'utf8', timeout: 120000, ...options }).trim()
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms))
const exists = fs.existsSync
const bundleId = 'com.aiworkdeck.desktop'
const expectedTeam = '8WKHZVR2W8'
const versions = { baseline: process.env.BASELINE_VERSION, candidate: process.env.CANDIDATE_VERSION }
validateVersions(versions.baseline, versions.candidate)
const ports = { api: 19566, renderer: 19567, inspector: 19569 }
const feedMode = process.env.FEED || 'test'
assert(['test', 'intl', 'cn'].includes(feedMode), 'FEED must be test, intl or cn')
const live = feedMode !== 'test'
// Same order as the baseline client's manifestUrls(site); asserted against what it actually fetched.
const MIRROR_MANIFEST = 'https://www.aiworkdeck.com/update/desktop/manifest.json'
const GITHUB_MANIFEST = 'https://github.com/AI-WorkDeck/aiworkdeck/releases/latest/download/manifest.json'
const liveManifests = { intl: [GITHUB_MANIFEST], cn: [MIRROR_MANIFEST, GITHUB_MANIFEST] }
const evidence = { result: 'FAIL', feed: feedMode, productionManifestTrustTested: false, liveAiRecoveryTested: false, assertions: [] }
const out = path.resolve('evidence/mac-upgrade')
const save = (name, data) => fs.writeFileSync(path.join(out, name), typeof data === 'string' ? data : JSON.stringify(data, null, 2) + '\n')
function check(value, label) { assert(value, label); evidence.assertions.push(label); console.log(`PASS: ${label}`) }
async function hash(file) { const h = createHash('sha256'); for await (const b of fs.createReadStream(file)) h.update(b); return h.digest('hex') }
async function until(fn, label, seconds = 180) {
  const end = Date.now() + seconds * 1000
  let last
  while (Date.now() < end) {
    try { const result = await fn(); if (result) return result } catch (error) { last = error.message }
    await sleep(500)
  }
  throw Error(`Timed out: ${label}${last ? ` (${last})` : ''}`)
}
const plist = (app, key) => run('/usr/bin/plutil', ['-extract', key, 'raw', '-o', '-', path.join(app, 'Contents/Info.plist')])
function signature(app, version, label) {
  run('/usr/bin/codesign', ['--verify', '--deep', '--strict', app])
  // codesign writes its identity report to stderr.
  const report = spawnSyncReport('/usr/bin/codesign', ['-dv', '--verbose=4', app])
  save(`${label}-codesign.txt`, report)
  check(report.includes(`TeamIdentifier=${expectedTeam}`) && report.includes('Authority=Developer ID Application: Beijing Jingwei Zi Yi Technology Co Ltd'), `${label}: expected Developer ID publisher`)
  check(plist(app, 'CFBundleIdentifier') === bundleId && plist(app, 'CFBundleShortVersionString') === version, `${label}: bundle identity/version`)
  const assessment = spawnSyncReport('/usr/sbin/spctl', ['--assess', '--type', 'execute', '--verbose=4', app])
  save(`${label}-gatekeeper.txt`, assessment)
  check(assessment.includes('accepted') && assessment.includes('Notarized Developer ID'), `${label}: Gatekeeper accepts notarized app`)
}
function spawnSyncReport(command, args) {
  // Keep stdout and stderr together without a shell or interpolated command text.
  const result = spawnSync(command, args, { encoding: 'utf8', timeout: 120000 })
  const text = (result.stdout || '') + (result.stderr || '')
  if (result.status !== 0) throw Error(`${command} failed: ${text}`)
  return text
}
async function downloadBuild(kind, root) {
  const dmg = await downloadVerifiedBuild(kind, 'darwin-arm64', root, out)
  evidence[kind] = { dmgName: path.basename(dmg), sha256: await hash(dmg), size: fs.statSync(dmg).size }
  return dmg
}

async function rpc(port, expression, main = false, timeout = 30000) {
  const targets = await (await fetch(`http://127.0.0.1:${port}/json/list`, { signal: AbortSignal.timeout(3000) })).json()
  const target = main ? targets.find(t => t.type === 'node') : targets.find(t => t.type === 'page' && /index\.html/.test(t.url))
  assert(target, main ? 'Main inspector unavailable' : 'Installed workbench renderer unavailable')
  const url = new URL(target.webSocketDebuggerUrl)
  assert(url.hostname === '127.0.0.1' && Number(url.port) === port, 'Foreign debugger target')
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(url)
    const timer = setTimeout(() => { ws.close(); reject(Error('Debugger request timed out')) }, timeout)
    ws.onopen = () => ws.send(JSON.stringify({ id: 1, method: 'Runtime.evaluate', params: { expression, awaitPromise: true, returnByValue: true } }))
    ws.onmessage = event => {
      const response = JSON.parse(event.data)
      if (response.id !== 1) return
      clearTimeout(timer); ws.close()
      if (response.error || response.result.exceptionDetails) reject(Error(JSON.stringify(response)))
      else resolve(response.result.result.value)
    }
    ws.onerror = () => { clearTimeout(timer); reject(Error('Debugger socket failed')) }
  })
}
const renderer = (expression, timeout) => rpc(ports.renderer, expression, false, timeout)
const main = expression => rpc(ports.inspector, expression, true)
// Since dev-board#2446 the backend admits only requests carrying the shell's per-launch
// credential. Builds with that module expose it in main; older baselines have none and
// need none. Read once per launched process; never log or save the value.
const launchTokens = new Map()
async function launchToken() {
  if (!launchTokens.has(child)) {
    const token = await main("(()=>{const m=process.mainModule;const r=m.require('module').createRequire(m.filename);let p;try{p=r.resolve('./services/backend-access-token')}catch{return null}return r(p).LAUNCH_TOKEN})()")
    assert(token === null || /^[0-9a-f]{64}$/.test(token), 'Unexpected launch credential shape')
    launchTokens.set(child, token)
    evidence.launchCredential = { ...evidence.launchCredential, [`launch-${launchIndex}`]: token !== null }
  }
  return launchTokens.get(child)
}
async function api(route, body) {
  const token = await launchToken()
  const response = await fetch(`http://127.0.0.1:${ports.api}/api${route}`, {
    method: body === undefined ? 'GET' : 'POST', headers: { 'Content-Type': 'application/json', ...(token ? { 'X-AWD-Local-Token': token } : {}) },
    body: body === undefined ? undefined : JSON.stringify(body), signal: AbortSignal.timeout(30000)
  })
  assert(response.ok, `HTTP ${response.status}: ${route}`)
  return response.json()
}
async function screenshot(name) {
  const encoded = await main(`(async()=>{const w=process.mainModule.require('electron').BrowserWindow.getAllWindows().find(w=>w.isVisible());if(!w)throw Error('No visible native window');return (await w.webContents.capturePage()).toPNG().toString('base64')})()`)
  fs.writeFileSync(path.join(out, `${name}.png`), Buffer.from(encoded, 'base64'))
}

// Live feeds only: wrap the main process http(s).get to record what the real updater fetched
// (URL without query, status, redirect target, timing). Calls through unchanged; query strings
// (signed CDN tokens) are dropped.
const NETWORK_OBSERVER = `(()=>{if(globalThis.__awdNet)return 'present';const r=process.mainModule.require;const log=[];const bare=v=>String(v).replace(/[?#].*$/,'');for(const name of ['https','http']){const mod=r(name);const orig=mod.get;mod.get=function(...a){const e={url:bare(typeof a[0]==='string'?a[0]:(a[0]&&a[0].href)||a[0]),start:new Date().toISOString()};log.push(e);const req=orig.apply(this,a);req.on('response',res=>{e.status=res.statusCode;e.length=res.headers['content-length']||null;if(res.headers.location)e.location=bare(res.headers.location);res.on('end',()=>{e.end=new Date().toISOString()})});req.on('error',err=>{e.error=String(err&&err.message||err);e.end=new Date().toISOString()});return req}}globalThis.__awdNet=log;return 'installed'})()`
async function aboutWindow(name) {
  const result = await main(`(async()=>{const m=process.mainModule;const r=m.require('module').createRequire(m.filename);const {BrowserWindow}=m.require('electron');const parent=BrowserWindow.getAllWindows().find(w=>w.isVisible()&&/index\\.html/.test(w.webContents.getURL()));const win=r('./about-window').showAboutWindow(parent);if(win.webContents.isLoading())await new Promise(res=>win.webContents.once('did-finish-load',res));await new Promise(res=>setTimeout(res,1000));const text=await win.webContents.executeJavaScript('document.body.innerText');const png=(await win.webContents.capturePage()).toPNG().toString('base64');win.close();return {text,png}})()`)
  fs.writeFileSync(path.join(out, `${name}.png`), Buffer.from(result.png, 'base64'))
  save(`${name}.txt`, result.text)
  return result.text
}

assert(process.platform === 'darwin' && process.arch === 'arm64' && process.env.GITHUB_ACTIONS === 'true' && process.env.RUNNER_ENVIRONMENT === 'github-hosted' && process.env.RUNNER_TEMP && process.env.GITHUB_REPOSITORY === 'AI-WorkDeck/aiworkdeck', 'Requires a disposable ARM64 GitHub-hosted Mac runner; never run in a user profile')
fs.mkdirSync(out, { recursive: true })
const root = fs.realpathSync(fs.mkdtempSync(path.join(process.env.RUNNER_TEMP, 'awd-native-upgrade-')))
const dataDir = path.join(os.homedir(), '.aiworkdeck')
const shipDir = path.join(os.homedir(), 'Library/Caches', `${bundleId}.ShipIt`)
const app = path.join(root, 'apps/AI WorkDeck.app')
let child, feed
let launchIndex = 0
const mounts = new Set()
async function ready(version) {
  const jar = fs.statSync(path.join(app, 'Contents/Resources/backend/app.jar'))
  await until(async () => (await api('/admin/wizard')).build === `${jar.size}-${Math.round(jar.mtimeMs)}`, 'bundled backend JAR identity', 240)
  // Observe navigation from main before asking CDP to create a renderer context.
  await until(() => main("process.mainModule.require('electron').BrowserWindow.getAllWindows().some(w=>/index\\.html/.test(w.webContents.getURL())&&!w.webContents.isLoadingMainFrame())"), 'native main document loaded', 180)
  await until(() => renderer('!!window.checkbaDesktop?.update && !!document.querySelector(".page-project-overview") && document.readyState === "complete"'), 'installed workbench renderer', 180)
  check((await renderer('window.checkbaDesktop.update.status()')).appVersion === version, `Running shell version ${version}`)
  const identity = await main(`({pid:process.pid,execPath:process.execPath,version:process.mainModule.require('electron').app.getVersion(),visible:process.mainModule.require('electron').BrowserWindow.getAllWindows().some(w=>w.isVisible())})`)
  check(identity.pid === child.pid && identity.execPath === path.join(app, 'Contents/MacOS/AI WorkDeck') && identity.version === version && identity.visible, 'Running app identity and visible native window')
  save(`launch-${launchIndex}-identity.json`, identity)
}
function launch(config) {
  const log = fs.openSync(path.join(out, `launch-${++launchIndex}.log`), 'w')
  const env = { PATH: process.env.PATH, HOME: os.homedir(), TMPDIR: process.env.TMPDIR, LANG: 'en_US.UTF-8', CHECKBA_BACKEND_PORT: String(ports.api), ...config.env }
  child = spawn(path.join(app, 'Contents/MacOS/AI WorkDeck'), [`--remote-debugging-port=${ports.renderer}`, `--inspect=127.0.0.1:${ports.inspector}`], { env, stdio: ['ignore', log, log] })
  fs.closeSync(log)
}
async function quit() {
  const current = child
  check(await main("setTimeout(()=>process.mainModule.require('electron').app.quit(), 250); true"), 'Requested ordinary app.quit through real lifecycle')
  await until(() => current.exitCode !== null || current.signalCode !== null, 'normal app exit', 120)
  check(current.exitCode === 0 && current.signalCode === null, 'Ordinary quit exits zero without signal')
}
async function mounted(dmg, label) {
  const dir = path.join(root, `${label}-mount`); fs.mkdirSync(dir)
  run('/usr/bin/hdiutil', ['attach', dmg, '-readonly', '-nobrowse', '-mountpoint', dir], { timeout: 180000 }); mounts.add(dir)
  const apps = fs.readdirSync(dir).filter(name => name.endsWith('.app'))
  check(apps.length === 1, `${label}: one app in readonly DMG`)
  return { dir, app: path.join(dir, apps[0]) }
}
function detach(dir) { run('/usr/bin/hdiutil', ['detach', dir]); mounts.delete(dir) }

try {
  check(!exists(dataDir) && !exists(shipDir) && !exists(path.join(os.homedir(), 'Library/Caches', bundleId)), 'Clean disposable account has no prior app/ShipIt data')
  check(!exists('/Applications/AI WorkDeck.app'), 'No production app installed')
  check(!run('/bin/ps', ['-axo', 'command=']).split('\n').some(line => line.includes('/AI WorkDeck.app/Contents/MacOS/')), 'No same-bundle app already running')
  run('/bin/launchctl', ['print', `gui/${process.getuid()}`])
  save('gui-session.json', { uid: process.getuid(), guiDomainAvailable: true })
  const existingJob = spawnSync('/bin/launchctl', ['print', `gui/${process.getuid()}/${bundleId}.ShipIt`], { encoding: 'utf8' })
  check(existingJob.status !== 0, 'No preexisting ShipIt user job')
  const baseline = await downloadBuild('baseline', root)
  const candidate = await downloadBuild('candidate', root)
  const old = await mounted(baseline, 'baseline')
  signature(old.app, versions.baseline, 'baseline')
  fs.mkdirSync(path.dirname(app))
  run('/usr/bin/ditto', [old.app, app], { timeout: 180000 }); detach(old.dir)
  const newer = await mounted(candidate, 'candidate')
  signature(newer.app, versions.candidate, 'candidate')
  const candidateAsar = await hash(path.join(newer.app, 'Contents/Resources/app.asar'))
  const candidateJar = await hash(path.join(newer.app, 'Contents/Resources/backend/app.jar'))
  detach(newer.dir)
  let config
  if (live) {
    // No fixture feed, no CHECKBA_UPDATE_* override: the site choice alone selects the live feed.
    config = { env: {} }
    fs.mkdirSync(dataDir, { recursive: true })
    fs.writeFileSync(path.join(dataDir, 'site.json'), JSON.stringify({ site: feedMode, chosenAt: new Date().toISOString(), chosenBy: 'user' }))
    save('live-feed.json', { site: feedMode, expectedManifestUrls: liveManifests[feedMode], clientEnvOverrides: Object.keys(config.env) })
  } else {
    const fixtureDir = path.join(root, 'feed')
    const feedLog = fs.openSync(path.join(out, 'feed.log'), 'w')
    feed = spawn(process.execPath, [path.join(path.dirname(fileURLToPath(import.meta.url)), 'test-full-upgrade-mac-feed.mjs'), '--dmg', candidate, '--sha256', evidence.candidate.sha256, '--out', fixtureDir, '--baseline-version', versions.baseline, '--candidate-version', versions.candidate], { stdio: ['ignore', feedLog, feedLog] })
    fs.closeSync(feedLog)
    config = await until(() => exists(path.join(fixtureDir, 'config.json')) && JSON.parse(fs.readFileSync(path.join(fixtureDir, 'config.json'))), 'test feed ready', 90)
    save('fixture-feed.json', config)
  }
  launch(config)
  if (live) {
    // Must be in place before the updater's first automatic check (10 s after start).
    evidence.networkObserver = { result: await until(() => main(NETWORK_OBSERVER), 'main-process network observer', 30), at: new Date().toISOString() }
    check(evidence.networkObserver.result === 'installed', 'Network observer installed once in the baseline main process')
  }
  await ready(versions.baseline); await screenshot('01-baseline')
  const marker = `MAC_UPGRADE_${randomUUID()}`
  const projectDir = path.join(root, 'synthetic-project'); fs.mkdirSync(projectDir)
  const document = path.join(projectDir, 'retained-document.txt'); fs.writeFileSync(document, marker)
  const project = (await api('/projects/open-local', { localRoot: projectDir, name: marker })).data
  check(project.projectId > 0, 'Baseline creates a persisted synthetic project through backend API')
  const files = await api(`/projects/${project.projectId}/files`)
  const file = files.find(f => f.name === path.basename(document))
  check(!!file?.id, 'Baseline indexes synthetic document')
  const documentHash = await hash(document)
  check(await renderer(`localStorage.setItem('awd-upgrade-fixture',${JSON.stringify(marker)});localStorage.getItem('awd-upgrade-fixture')`) === marker, 'Baseline persists renderer preference')
  evidence.project = { projectId: project.projectId, fileId: file.id, marker, documentHash }
  const checkStarted = new Date().toISOString()
  let state
  try { state = await renderer('window.checkbaDesktop.update.check()', (live ? 30 : 12) * 60 * 1000) } finally {
    if (live) { try { save('client-network.json', { checkStarted, checkEnded: new Date().toISOString(), requests: await main('globalThis.__awdNet') }) } catch (error) { evidence.diagnosticErrors = [error.message] } }
  }
  save('prepared-update.json', state)
  if (live) {
    const requests = await main('globalThis.__awdNet')
    // GitHub answers with 302 chains; a redirect hop is not a separate attempt.
    const hops = new Set(requests.map(r => r.location).filter(Boolean))
    const finalOf = url => { let e = requests.find(r => r.url === url); for (let i = 0; e?.location && i < 6; i++) e = requests.find(r => r.url === e.location); return e }
    const okUrl = url => { const e = finalOf(url); return e?.status === 200 && !!e.end && !e.error }
    const tried = [...new Set(requests.filter(r => !hops.has(r.url) && /\/manifest\.json$/.test(r.url)).map(r => r.url))]
    check(tried.length > 0 && tried.every((url, i) => url === liveManifests[feedMode][i]), `Client fetched the live ${feedMode} manifest URL(s) in site order: ${tried.join(', ')}`)
    const used = tried.filter(okUrl).pop()
    check(!!used && okUrl(used + '.sig'), `Client fetched manifest and signature from ${used}`)
    // Independently verify the same live manifest with the key built into the baseline source.
    const pem = run('git', ['show', `${process.env.BASELINE_SHA}:desktop/main/services/update-service.js`]).match(/-----BEGIN PUBLIC KEY-----[\s\S]+?-----END PUBLIC KEY-----/)[0]
    const bytes = Buffer.from(await (await fetch(used, { signal: AbortSignal.timeout(60000) })).arrayBuffer())
    const sig = Buffer.from((await (await fetch(used + '.sig', { signal: AbortSignal.timeout(60000) })).text()).trim(), 'base64')
    fs.writeFileSync(path.join(out, 'live-manifest.json'), bytes); fs.writeFileSync(path.join(out, 'live-manifest.json.sig'), sig.toString('base64') + '\n')
    check(verify(null, bytes, createPublicKey(pem), sig), 'Live manifest verifies with the baseline built-in production key')
    const manifest = JSON.parse(bytes)
    const major = versions.candidate.split('.').slice(0, 2).join('.')
    const installer = manifest.channels?.[major]?.installers?.['darwin-arm64']
    check(manifest.latestMajor === major && installer?.version === versions.candidate && installer.sha256 === evidence.candidate.sha256, `Live manifest latestMajor ${manifest.latestMajor} offers candidate ${installer?.version} with the release DMG SHA-256`)
    const download = requests.filter(r => installer.urls.includes(r.url))
    evidence.liveFeed = { manifestUrl: used, manifestsTried: tried, latestMajor: manifest.latestMajor, installerUrls: installer.urls, installerSha256: installer.sha256, installerSize: installer.size, downloadAttempts: download }
    check(download.some(r => okUrl(r.url)), `Client downloaded the installer via ${download.map(r => r.url).join(', ')}`)
    const prepared = path.join(dataDir, 'updates/installer/update.dmg')
    evidence.liveFeed.preparedDmgSha256 = exists(prepared) ? await hash(prepared) : null
  }
  check(state.phase === 'ready' && state.available?.kind === 'installer' && state.available.version === versions.candidate, 'Real baseline updater downloaded, verified and natively prepared candidate')
  const shipStateFile = path.join(shipDir, 'ShipItState.plist')
  const shipState = JSON.parse(fs.readFileSync(shipStateFile, 'utf8'))
  save('ShipItState-before-quit.json', shipState)
  check(fs.realpathSync(fileURLToPath(shipState.targetBundleURL)) === app && shipState.launchAfterInstallation === false, 'Native ShipIt targets test app and disables automatic relaunch')
  save('ShipIt-user-job.txt', run('/bin/launchctl', ['print', `gui/${process.getuid()}/${bundleId}.ShipIt`]))
  check(plist(app, 'CFBundleShortVersionString') === versions.baseline, 'ShipIt waits while baseline runs')
  await screenshot('02-native-update-ready')
  await quit()
  const installation = await until(async () => {
    const log = path.join(shipDir, 'ShipIt_stderr.log')
    const diagnostics = exists(log) ? fs.readFileSync(log, 'utf8') : ''
    if (diagnostics.includes('Too many attempts to install, aborting update')) return { error: diagnostics }
    if (exists(path.join(app, 'Contents/Resources/app.asar')) && plist(app, 'CFBundleShortVersionString') === versions.candidate && await hash(path.join(app, 'Contents/Resources/app.asar')) === candidateAsar && await hash(path.join(app, 'Contents/Resources/backend/app.jar')) === candidateJar) return { ok: true }
    return false
  }, 'ShipIt installs exact candidate bundle', 600)
  check(installation.ok, `ShipIt installed candidate${installation.error ? ': ' + installation.error : ''}`)
  signature(app, versions.candidate, 'installed')
  await sleep(4000)
  check(!run('/bin/ps', ['-axo', 'command=']).split('\n').some(line => line.includes(`${app}/Contents/MacOS/`)), 'Ordinary quit installed candidate without relaunch')
  launch(config); await ready(versions.candidate)
  check(await launchToken() !== null, 'Candidate backend calls carry the per-launch credential from the main process')
  const projects = await api('/projects/my')
  check(projects.some(p => p.id === project.projectId && p.name === marker), 'Reopened backend preserves project ID and name')
  const afterFiles = await api(`/projects/${project.projectId}/files`)
  check(afterFiles.some(f => f.id === file.id && f.name === file.name), 'Reopened backend preserves document ID and name')
  check(await hash(document) === documentHash, 'Document bytes survive native upgrade')
  check(await renderer("localStorage.getItem('awd-upgrade-fixture')") === marker, 'Renderer preference survives upgrade and manual reopen')
  await screenshot('03-candidate-reopened')
  try {
    const about = await aboutWindow('04-about-window')
    evidence.aboutWindowShowsCandidate = about.includes(versions.candidate)
  } catch (error) { evidence.aboutWindowError = error.message }
  evidence.candidateAppVersion = await main("process.mainModule.require('electron').app.getVersion()")
  // POLISH D21: the installed candidate's backend must start with the bundled CDS archive, and
  // the JVM must accept it at the install location (a rejected archive only logs [cds] warnings).
  const javaCmds = run('/bin/ps', ['-axo', 'command=']).split('\n').filter(line => line.includes('com.checkba.CheckbaApplication'))
  check(javaCmds.length === 1 && javaCmds[0].includes('-XX:SharedArchiveFile=') && javaCmds[0].includes('lib.jsa') && javaCmds[0].includes('.awd-backend/lib/*'), 'Installed backend starts with the bundled CDS archive via .awd-backend')
  const backendLog = path.join(dataDir, 'logs', 'backend.log')
  const cdsWarnings = exists(backendLog) ? fs.readFileSync(backendLog, 'utf8').split('\n').filter(line => line.includes('[cds]')) : null
  evidence.cdsWarnings = (cdsWarnings || []).slice(0, 20)
  check(cdsWarnings !== null && cdsWarnings.length === 0, 'Installed backend log has no [cds] warnings (archive valid at install location)')
  await quit()
  evidence.productionManifestTrustTested = live
  evidence.result = 'PASS'
} catch (error) {
  evidence.error = error.stack
  console.error(error)
  process.exitCode = 1
} finally {
  // Evidence first; only this disposable runner and owned child are eligible for cleanup.
  evidence.diagnosticErrors = []
  evidence.cleanupErrors = []
  evidence.cleanup = { startedAt: new Date().toISOString(), signals: [], children: {} }
  const cleanupFailure = error => {
    evidence.cleanupErrors.push(error.message)
    evidence.result = 'FAIL'
    process.exitCode = 1
    console.error(error)
  }
  // Leave this unref'ed timer armed after cleanup: a lingering debugger socket
  // must fail the standalone test, rather than keep the runner alive indefinitely.
  setTimeout(() => {
    cleanupFailure(Error('Cleanup deadline exceeded or resources remain after cleanup'))
    evidence.cleanup.activeResources = process.getActiveResourcesInfo()
    for (const [label, current] of [['app', child], ['feed', feed]]) {
      if (current) evidence.cleanup.children[label] = { pid: current.pid, exitCode: current.exitCode, signalCode: current.signalCode }
      if (current?.exitCode === null && current.signalCode === null) {
        try { current.kill('SIGKILL') } catch (error) { cleanupFailure(error) }
      }
    }
    try {
      try { save('processes-after-cleanup.txt', run('/bin/ps', ['-axo', 'pid,ppid,command'], { timeout: 5000 })) } catch (error) { cleanupFailure(error) }
      save('result.json', evidence)
    } finally { process.exit(1) }
  }, 300000).unref()
  if (evidence.result !== 'PASS') { try { await screenshot('failure') } catch (error) { evidence.diagnosticErrors.push(error.message) } }
  for (const [label, dir] of [['shipit', shipDir], ['desktop', path.join(dataDir, 'logs')]]) {
    try {
      if (exists(dir)) for (const name of fs.readdirSync(dir)) {
        const file = path.join(dir, name)
        if (fs.statSync(file).isFile() && /\.(log|plist)$/.test(name)) fs.copyFileSync(file, path.join(out, `${label}-${name}`))
      }
    } catch (error) { evidence.diagnosticErrors.push(error.message) }
  }
  try { save('processes.txt', run('/bin/ps', ['-axo', 'pid,ppid,command'], { timeout: 5000 })) } catch (error) { evidence.diagnosticErrors.push(error.message) }
  save('result.json', evidence) // Preserve the original failure even if the runner cancels cleanup.
  if (child?.exitCode === null && child.signalCode === null) {
    try { await quit() } catch (error) { cleanupFailure(error) }
  }
  for (const [label, current] of [['app', child], ['feed', feed]]) {
    if (!current) continue
    for (const signal of ['SIGTERM', 'SIGKILL']) {
      if (current.exitCode !== null || current.signalCode !== null) break
      if (label === 'app' || signal === 'SIGKILL') cleanupFailure(Error(`${label} requires ${signal} during failure cleanup`))
      evidence.cleanup.signals.push({ label, pid: current.pid, signal })
      try {
        current.kill(signal)
        await until(() => current.exitCode !== null || current.signalCode !== null, `${label} exit after ${signal}`, 15)
      } catch (error) { cleanupFailure(error) }
    }
    evidence.cleanup.children[label] = { pid: current.pid, exitCode: current.exitCode, signalCode: current.signalCode }
  }
  for (const dir of mounts) {
    try { run('/usr/bin/hdiutil', ['detach', dir], { timeout: 10000 }); mounts.delete(dir) } catch (error) { cleanupFailure(error) }
  }
  evidence.cleanup.completedAt = new Date().toISOString()
  evidence.cleanup.activeResources = process.getActiveResourcesInfo()
  try { save('processes-after-cleanup.txt', run('/bin/ps', ['-axo', 'pid,ppid,command'], { timeout: 5000 })) } catch (error) { evidence.diagnosticErrors.push(error.message) }
  save('result.json', evidence)
}
