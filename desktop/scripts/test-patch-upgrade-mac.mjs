// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Disposable GitHub macOS runner only. Same-major PATCH update (0.X.Y -> 0.X.Z) through the LIVE
// production feed: the installed signed baseline stays on disk unchanged, the updater downloads the
// signed manifest's components into ~/.aiworkdeck/overlay/<major>/ and they take effect on the next
// start ("Installer 0.X.Y + patch 0.X.Z"). Never sets AWD_HOME or --user-data-dir (both disable updates).
// Records five items: update prompt, patched version after restart, data retained, second reopen,
// Word/Excel edit + product autosave + reopen. Not covered: live AI replies (no model key on the runner).
// Needs puppeteer-core and jszip resolvable from this directory (the workflow installs them on the runner).
import assert from 'node:assert/strict'
import { createHash, createPublicKey, randomUUID, verify } from 'node:crypto'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { execFileSync, spawn, spawnSync } from 'node:child_process'
import JSZip from 'jszip'
import puppeteer from 'puppeteer-core'
import { downloadBuild as downloadVerifiedBuild } from './download-upgrade-build.mjs'

const run = (file, args = [], options = {}) => execFileSync(file, args, { encoding: 'utf8', timeout: 120000, ...options }).trim()
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms))
const exists = fs.existsSync
const bundleId = 'com.aiworkdeck.desktop'
const expectedTeam = '8WKHZVR2W8'
const versions = { baseline: process.env.BASELINE_VERSION, candidate: process.env.CANDIDATE_VERSION }
assert(/^\d+\.\d+\.\d+$/.test(versions.baseline || '') && /^\d+\.\d+\.\d+$/.test(versions.candidate || ''), 'Explicit semantic versions required')
assert(Number(versions.candidate.split('.')[2]) > Number(versions.baseline.split('.')[2]), 'Candidate must be a newer patch')
const major = versions.baseline.split('.').slice(0, 2).join('.')
assert(versions.candidate.startsWith(major + '.'), 'A patch update stays within one major version')
const ports = { api: 19566, renderer: 19567, inspector: 19569 }
const feedMode = process.env.FEED
assert(['intl', 'cn'].includes(feedMode), 'Patch smoke runs against the live intl or cn feed only')
const MIRROR_MANIFEST = 'https://www.aiworkdeck.com/update/desktop/manifest.json'
const GITHUB_MANIFEST = 'https://github.com/AI-WorkDeck/aiworkdeck/releases/latest/download/manifest.json'
// Baseline manifestUrls(site): cn = mirror then GitHub; intl = GitHub then mirror (from 2026-12-19 +08:00).
const liveManifests = { intl: [GITHUB_MANIFEST, MIRROR_MANIFEST], cn: [MIRROR_MANIFEST, GITHUB_MANIFEST] }
const item = (title) => ({ title, result: 'NOT_RUN', files: [], notes: [] })
const evidence = {
  result: 'FAIL', kind: 'patch', feed: feedMode, versions, assertions: [], startedAt: new Date().toISOString(),
  items: {
    1: item('Update prompt appears'),
    2: item('After restart the app reports the patch version'),
    3: item('Project and files created before the update survive with unchanged hashes'),
    4: item('Second quit and reopen: still the patch version'),
    5: item('Word/Excel edit, product autosave, reopen shows the change on disk')
  }
}
const out = path.resolve('evidence/mac-upgrade')
const save = (name, data) => fs.writeFileSync(path.join(out, name), typeof data === 'string' ? data : JSON.stringify(data, null, 2) + '\n')
const note = (n, file) => { evidence.items[n].files.push(file) }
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
function spawnSyncReport(command, args) {
  const result = spawnSync(command, args, { encoding: 'utf8', timeout: 120000 })
  const text = (result.stdout || '') + (result.stderr || '')
  if (result.status !== 0) throw Error(`${command} failed: ${text}`)
  return text
}
function signature(app, version, label) {
  run('/usr/bin/codesign', ['--verify', '--deep', '--strict', app])
  const report = spawnSyncReport('/usr/bin/codesign', ['-dv', '--verbose=4', app])
  save(`${label}-codesign.txt`, report)
  check(report.includes(`TeamIdentifier=${expectedTeam}`) && report.includes('Authority=Developer ID Application: Beijing Jingwei Zi Yi Technology Co Ltd'), `${label}: expected Developer ID publisher`)
  check(plist(app, 'CFBundleIdentifier') === bundleId && plist(app, 'CFBundleShortVersionString') === version, `${label}: bundle identity/version ${version}`)
  const assessment = spawnSyncReport('/usr/sbin/spctl', ['--assess', '--type', 'execute', '--verbose=4', app])
  save(`${label}-gatekeeper.txt`, assessment)
  check(assessment.includes('accepted') && assessment.includes('Notarized Developer ID'), `${label}: Gatekeeper accepts notarized app`)
}
async function downloadBuild(kind, root) {
  const dmg = await downloadVerifiedBuild(kind, 'darwin-arm64', root, out)
  evidence[kind] = { dmgName: path.basename(dmg), sha256: await hash(dmg), size: fs.statSync(dmg).size }
  return dmg
}

async function rpc(port, expression, main = false, timeout = 30000) {
  const targets = await (await fetch(`http://127.0.0.1:${port}/json/list`, { signal: AbortSignal.timeout(3000) })).json()
  const target = main ? targets.find(t => t.type === 'node') : targets.find(t => t.type === 'page' && /^file:.*index\.html/.test(t.url))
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
// Per-launch backend credential (dev-board#2446): read from main into memory only; never logged or saved.
const launchTokens = new Map()
async function launchToken() {
  if (!launchTokens.has(child)) {
    const token = await main("(()=>{const m=process.mainModule;const r=m.require('module').createRequire(m.filename);let p;try{p=r.resolve('./services/backend-access-token')}catch{return null}return r(p).LAUNCH_TOKEN})()")
    assert(token === null || /^[0-9a-f]{64}$/.test(token), 'Unexpected launch credential shape')
    launchTokens.set(child, token)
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
async function screenshot(name, n) {
  const encoded = await main(`(async()=>{const w=process.mainModule.require('electron').BrowserWindow.getAllWindows().find(w=>w.isVisible()&&/index\\.html/.test(w.webContents.getURL()));if(!w)throw Error('No visible native window');return (await w.webContents.capturePage()).toPNG().toString('base64')})()`)
  fs.writeFileSync(path.join(out, `${name}.png`), Buffer.from(encoded, 'base64'))
  if (n) note(n, `${name}.png`)
}
const NETWORK_OBSERVER = `(()=>{if(globalThis.__awdNet)return 'present';const r=process.mainModule.require;const log=[];const bare=v=>String(v).replace(/[?#].*$/,'');for(const name of ['https','http']){const mod=r(name);const orig=mod.get;mod.get=function(...a){const e={url:bare(typeof a[0]==='string'?a[0]:(a[0]&&a[0].href)||a[0]),start:new Date().toISOString()};log.push(e);const req=orig.apply(this,a);req.on('response',res=>{e.status=res.statusCode;e.length=res.headers['content-length']||null;if(res.headers.location)e.location=bare(res.headers.location);res.on('end',()=>{e.end=new Date().toISOString()})});req.on('error',err=>{e.error=String(err&&err.message||err);e.end=new Date().toISOString()});return req}}globalThis.__awdNet=log;return 'installed'})()`
async function aboutWindow(name) {
  const result = await main(`(async()=>{const m=process.mainModule;const r=m.require('module').createRequire(m.filename);const {BrowserWindow}=m.require('electron');const parent=BrowserWindow.getAllWindows().find(w=>w.isVisible()&&/index\\.html/.test(w.webContents.getURL()));const win=r('./about-window').showAboutWindow(parent);if(win.webContents.isLoading())await new Promise(res=>win.webContents.once('did-finish-load',res));await new Promise(res=>setTimeout(res,1000));const text=await win.webContents.executeJavaScript('document.body.innerText');const png=(await win.webContents.capturePage()).toPNG().toString('base64');win.close();return {text,png}})()`)
  fs.writeFileSync(path.join(out, `${name}.png`), Buffer.from(result.png, 'base64'))
  save(`${name}.txt`, result.text)
  return result.text
}

assert(process.platform === 'darwin' && process.arch === 'arm64' && process.env.GITHUB_ACTIONS === 'true' && process.env.RUNNER_ENVIRONMENT === 'github-hosted' && process.env.RUNNER_TEMP && process.env.GITHUB_REPOSITORY === 'AI-WorkDeck/aiworkdeck', 'Requires a disposable ARM64 GitHub-hosted Mac runner; never run in a user profile')
assert(!process.env.AWD_HOME, 'AWD_HOME disables updates; the runner account must be the real profile')
fs.mkdirSync(out, { recursive: true })
const root = fs.realpathSync(fs.mkdtempSync(path.join(process.env.RUNNER_TEMP, 'awd-patch-upgrade-')))
const dataDir = path.join(os.homedir(), '.aiworkdeck')
const overlayRoot = path.join(dataDir, 'overlay', major)
const app = path.join(root, 'apps/AI WorkDeck.app')
const builtinJar = path.join(app, 'Contents/Resources/backend/app.jar')
const overlayJar = path.join(overlayRoot, 'backend-app', versions.candidate, 'app.jar')
let child, browser, page
let launchIndex = 0
const mounts = new Set()

function launch() {
  const log = fs.openSync(path.join(out, `launch-${++launchIndex}.log`), 'w')
  // No CHECKBA_UPDATE_* override, no AWD_HOME, no --user-data-dir: site.json alone selects the live feed.
  const env = { PATH: process.env.PATH, HOME: os.homedir(), TMPDIR: process.env.TMPDIR, LANG: 'en_US.UTF-8', CHECKBA_BACKEND_PORT: String(ports.api) }
  child = spawn(path.join(app, 'Contents/MacOS/AI WorkDeck'), [`--remote-debugging-port=${ports.renderer}`, `--inspect=127.0.0.1:${ports.inspector}`, '--disable-backgrounding-occluded-windows', '--disable-renderer-backgrounding', '--disable-background-timer-throttling'], { env, stdio: ['ignore', log, log] })
  fs.closeSync(log)
}
async function ready(expectedEffective, jarFile) {
  const jar = fs.statSync(jarFile)
  await until(async () => (await api('/admin/wizard')).build === `${jar.size}-${Math.round(jar.mtimeMs)}`, `backend runs ${jarFile}`, 240)
  check(true, `Backend build fingerprint matches ${path.relative(os.homedir(), jarFile).startsWith('..') ? 'bundled app.jar' : '~/' + path.relative(os.homedir(), jarFile)}`)
  await until(() => main("process.mainModule.require('electron').BrowserWindow.getAllWindows().some(w=>/index\\.html/.test(w.webContents.getURL())&&!w.webContents.isLoadingMainFrame())"), 'native main document loaded', 180)
  await until(() => renderer('!!window.checkbaDesktop?.update && !!document.querySelector(".page-project-overview") && document.readyState === "complete"'), 'installed workbench renderer', 180)
  // checkba:update-status answers a fallback {disabled:true, effectiveVersion: app.getVersion()} until main.js
  // creates updateService (after the main window loads, alongside startOptional). Record that early answer, then
  // wait for the real service snapshot instead of judging the fallback.
  const earlyStatus = await renderer('window.checkbaDesktop.update.status()')
  const statusWaitStart = Date.now()
  let status = earlyStatus
  try {
    status = await until(async () => { const s = await renderer('window.checkbaDesktop.update.status()'); return s && !s.disabled && s.effectiveVersion === expectedEffective ? s : false }, `update service reports effective ${expectedEffective}`, 240)
  } catch { status = await renderer('window.checkbaDesktop.update.status()') }
  const overlayEffective = await main("(()=>{const m=process.mainModule;const r=m.require('module').createRequire(m.filename);const {app}=m.require('electron');return r('./services/overlay').effectiveVersion({packaged:app.isPackaged,dataDir:r('./awd-home').dataDir(),appVersion:app.getVersion()})})()")
  const identity = await main(`(()=>{const {app,BrowserWindow}=process.mainModule.require('electron');const w=BrowserWindow.getAllWindows().find(w=>w.isVisible()&&/index\\.html/.test(w.webContents.getURL()));return {pid:process.pid,execPath:process.execPath,shellVersion:app.getVersion(),visible:!!w,rendererEntry:w?decodeURIComponent(new URL(w.webContents.getURL()).pathname):null}})()`)
  identity.updateStatus = { appVersion: status.appVersion, effectiveVersion: status.effectiveVersion, phase: status.phase, available: status.available, error: status.error || null }
  identity.earlyUpdateStatus = { appVersion: earlyStatus.appVersion, effectiveVersion: earlyStatus.effectiveVersion, phase: earlyStatus.phase, disabled: !!earlyStatus.disabled }
  identity.updateStatusWaitSeconds = Math.round((Date.now() - statusWaitStart) / 1000)
  identity.mainProcessOverlayEffectiveVersion = overlayEffective
  identity.bundleVersion = plist(app, 'CFBundleShortVersionString')
  save(`launch-${launchIndex}-identity.json`, identity)
  check(identity.pid === child.pid && identity.execPath === path.join(app, 'Contents/MacOS/AI WorkDeck') && identity.visible, 'Running app identity and visible native window')
  check(identity.shellVersion === versions.baseline && identity.bundleVersion === versions.baseline && status.appVersion === versions.baseline, `Installed shell stays ${versions.baseline}`)
  check(overlayEffective === expectedEffective, `Main-process overlay.effectiveVersion is ${expectedEffective}`)
  check(!status.disabled && status.effectiveVersion === expectedEffective, `Updater reports effective version ${expectedEffective}`)
  return identity
}
async function quit() {
  const current = child
  if (browser) { try { browser.disconnect() } catch {} browser = null; page = null }
  check(await main("setTimeout(()=>process.mainModule.require('electron').app.quit(), 250); true"), 'Requested ordinary app.quit through real lifecycle')
  await until(() => current.exitCode !== null || current.signalCode !== null, 'normal app exit', 120)
  check(current.exitCode === 0 && current.signalCode === null, 'Ordinary quit exits zero without signal')
  await until(() => !run('/bin/ps', ['-axo', 'command=']).split('\n').some(line => line.includes(`${app}/Contents/MacOS/`) || line.includes('com.checkba.CheckbaApplication')), 'app and backend processes gone after quit', 60)
  check(true, 'No app or backend process remains after quit')
}
async function mounted(dmg, label) {
  const dir = path.join(root, `${label}-mount`); fs.mkdirSync(dir)
  run('/usr/bin/hdiutil', ['attach', dmg, '-readonly', '-nobrowse', '-mountpoint', dir], { timeout: 180000 }); mounts.add(dir)
  const apps = fs.readdirSync(dir).filter(name => name.endsWith('.app'))
  check(apps.length === 1, `${label}: one app in readonly DMG`)
  return { dir, app: path.join(dir, apps[0]) }
}
function detach(dir) { run('/usr/bin/hdiutil', ['detach', dir]); mounts.delete(dir) }
async function settingsUpdates(name, n) {
  await renderer("window.__checkbaActiveOverviewVm.openSettingsTab({ nav: 'updates' }), true")
  const text = await until(async () => {
    const t = await renderer('document.body.innerText')
    return /\+\s*patch|补丁/i.test(t) && t.includes(versions.candidate) ? t : false
  }, 'Settings > Updates shows installer + patch', 60)
  await sleep(1000)
  const line = text.split('\n').find(l => l.includes(versions.candidate) && l.includes(versions.baseline)) || null
  save(`${name}.txt`, text); note(n, `${name}.txt`)
  await screenshot(name, n)
  return line
}

// ---- Word / Excel through the real LOWA editor (same driver as frontend/tests/desktop-e2e/electron-upgrade.mjs) ----
async function connectPuppeteer() {
  const version = await (await fetch(`http://127.0.0.1:${ports.renderer}/json/version`)).json()
  browser = await puppeteer.connect({ browserWSEndpoint: version.webSocketDebuggerUrl, defaultViewport: null })
  page = await until(async () => (await browser.pages()).find(p => /^file:.*index\.html/.test(p.url())), 'puppeteer workbench page', 60)
  await page.waitForFunction(() => !!window.__checkbaActiveOverviewVm, { timeout: 120000 })
  await main(`(()=>{const w=process.mainModule.require('electron').BrowserWindow.getAllWindows().find(w=>w.isVisible()&&/index\\.html/.test(w.webContents.getURL()));w.setContentSize(1440,1000);w.focus();return true})()`)
  const dismiss = await page.$('.ocd-mask .ocd-actions .ocd-btn:not(.primary)')
  if (dismiss) await dismiss.click()
}
async function editorExec(name, action, params = {}) {
  const result = await page.evaluate(async (name, action, params) => {
    const editor = Object.values(window.__checkbaActiveOverviewVm._libreRefs || {}).find(e => e.file?.name === name)
    return editor.executor.executeCommand(action, params)
  }, name, action, params)
  assert.equal(result.success, true, `${action}: ${JSON.stringify(result)}`)
  return result
}
async function openInEditor(file) {
  const name = path.basename(file)
  await main(`process.mainModule.require('electron').app.emit('open-file',{preventDefault(){}},${JSON.stringify(file)})`)
  await page.waitForFunction(n => window.__checkbaActiveOverviewVm?.activeFileLeft?.name === n, { timeout: 60000 }, name)
  await page.waitForFunction(n => Object.values(window.__checkbaActiveOverviewVm?._libreRefs || {}).some(e => e.file?.name === n && e.ready && e.statusKey === 'ready' && !e.docLoadFailed), { timeout: 180000 }, name)
  assert.equal(await page.evaluate(() => !!document.querySelector('.awd-login-mask')), false, 'Local document must not be obscured by an account dialog')
  const webContentsId = await page.evaluate(n => Object.values(window.__checkbaActiveOverviewVm._libreRefs).find(e => e.file?.name === n).webviewEl.getWebContentsId(), name)
  const targetId = await main(`process.mainModule.require('electron').webContents.fromId(${webContentsId}).getOrCreateDevToolsTargetId()`)
  const target = await until(() => browser.targets().filter(t => t.type() === 'webview').find(t => t._targetId === targetId), `editor webview target for ${name}`, 60)
  const guest = await target.page()
  const cdp = await guest.createCDPSession()
  await cdp.send('Emulation.setFocusEmulationEnabled', { enabled: true })
  guest.__focus = cdp
  return guest
}
async function closeInEditor(file) {
  const name = path.basename(file)
  await page.evaluate(async n => { const vm = window.__checkbaActiveOverviewVm; const f = vm.leftFiles.find(f => f.name === n); await vm.closeFile(f.id, 'left') }, name)
  await page.waitForFunction(n => !window.__checkbaActiveOverviewVm.leftFiles.some(f => f.name === n), { timeout: 60000 }, name)
}
async function savedXml(ext, file) {
  const zip = await JSZip.loadAsync(fs.readFileSync(file))
  const names = Object.keys(zip.files).filter(n => ext === 'docx' ? n === 'word/document.xml' : /^xl\/(worksheets\/sheet\d+|sharedStrings)\.xml$/.test(n))
  return (await Promise.all(names.map(n => zip.file(n).async('string')))).join('\n')
}
const stripXmlTags = s => { let o = '', inTag = false; for (const c of s) { if (c === '<') inTag = true; else if (c === '>') inTag = false; else if (!inTag) o += c } return o }
async function editOffice(ext, file) {
  const name = path.basename(file)
  const record = { file: name, before: await hash(file) }
  const guest = await openInEditor(file)
  await sleep(2000) // ready precedes the first composited canvas frame
  await screenshot(`5-${ext}-opened`, 5)
  if (ext === 'docx') await editorExec(name, 'goto', { type: 'end' })
  if (ext === 'xlsx') {
    const before = (await editorExec(name, 'get_ui_state')).calc.cellName
    await guest.click('#qtcanvas')
    await until(async () => { const c = (await editorExec(name, 'get_ui_state')).calc.cellName; return c && c !== before }, 'Calc canvas takes focus', 10)
    await editorExec(name, 'sheet_select_range', { range: 'B2' })
    assert.equal((await editorExec(name, 'get_ui_state')).calc.cellName, 'B2')
  }
  const marker = `PATCHEDIT${ext.toUpperCase()}${Date.now().toString(36).toUpperCase()}`
  record.marker = marker
  await page.evaluate(n => Object.values(window.__checkbaActiveOverviewVm._libreRefs).find(e => e.file?.name === n).webviewEl.focus(), name)
  await guest.focus('[data-lo-ime]')
  await guest.__focus.send('Input.imeSetComposition', { text: marker, selectionStart: marker.length, selectionEnd: marker.length })
  await guest.__focus.send('Input.insertText', { text: marker })
  await sleep(1500)
  if (ext === 'xlsx') {
    await guest.keyboard.press('Enter')
    let content = null
    try { await until(async () => { content = await editorExec(name, 'sheet_read_range', { range: 'B2' }); return JSON.stringify(content).includes(marker) }, 'typed cell in model', 30) }
    finally { save(`5-${ext}-model-after-input.json`, content); note(5, `5-${ext}-model-after-input.json`) }
  }
  // Product autosave only: no save command, no flush. Poll the file on disk.
  const started = Date.now()
  await until(async () => stripXmlTags(await savedXml(ext, file)).includes(marker), `${ext} product autosave reaches disk`, 120)
  record.autosaveMs = Date.now() - started
  record.saveRoute = 'product autosave (no save command issued)'
  const xml = await savedXml(ext, file)
  if (ext === 'docx') check(xml.includes('ORIGINAL WORD CONTENT') && xml.includes('Preserved second paragraph.') && /<w:b\b/.test(xml), 'docx autosave keeps original text and bold run')
  if (ext === 'xlsx') check(xml.includes('ORIGINAL CELL') && xml.includes('B1*2'), 'xlsx autosave keeps original cell and formula')
  record.afterSave = await hash(file)
  check(record.afterSave !== record.before, `${ext} bytes on disk changed by autosave`)
  await screenshot(`5-${ext}-edited`, 5)
  await closeInEditor(file)
  check(stripXmlTags(await savedXml(ext, file)).includes(marker), `${ext} on disk still contains the edit after closing`)
  await openInEditor(file)
  const reread = ext === 'docx' ? await editorExec(name, 'get_document_text') : await editorExec(name, 'sheet_read_range', { range: 'A1:C2' })
  save(`5-${ext}-reopened.json`, reread); note(5, `5-${ext}-reopened.json`)
  check(JSON.stringify(reread).includes(marker), `Reopened ${ext} shows the edit`)
  if (ext === 'xlsx') {
    assert.deepEqual(reread.rows[0], ['ORIGINAL CELL', 21, 42])
    check(reread.formulas.some(f => f.cell === 'C1' && f.formula === '=B1*2'), 'Reopened xlsx keeps row 1 values and C1 formula')
  }
  await sleep(2000)
  await screenshot(`5-${ext}-reopened`, 5)
  await closeInEditor(file)
  record.final = await hash(file)
  return record
}
function packageZip(part, contentType, content) {
  const rel = 'http://schemas.openxmlformats.org/officeDocument/2006/relationships'
  const zip = new JSZip()
  zip.file('[Content_Types].xml', `<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/${part}" ContentType="${contentType}"/></Types>`)
  zip.file('_rels/.rels', `<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="r1" Type="${rel}/officeDocument" Target="${part}"/></Relationships>`)
  zip.file(part, content)
  return zip
}
async function writeOfficeFixtures(dir) {
  const rel = 'http://schemas.openxmlformats.org/officeDocument/2006/relationships'
  const ns = 'http://schemas.openxmlformats.org/spreadsheetml/2006/main'
  const docx = path.join(dir, 'patch-smoke.docx'), xlsx = path.join(dir, 'patch-smoke.xlsx')
  const doc = packageZip('word/document.xml', 'application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml', '<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body><w:p><w:r><w:rPr><w:b/></w:rPr><w:t>ORIGINAL WORD CONTENT</w:t></w:r></w:p><w:p><w:r><w:t>Preserved second paragraph.</w:t></w:r></w:p><w:sectPr/></w:body></w:document>')
  fs.writeFileSync(docx, await doc.generateAsync({ type: 'nodebuffer' }))
  const book = packageZip('xl/workbook.xml', 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml', `<workbook xmlns="${ns}" xmlns:r="${rel}"><sheets><sheet name="Sheet1" sheetId="1" r:id="r1"/></sheets></workbook>`)
  book.file('[Content_Types].xml', (await book.file('[Content_Types].xml').async('string')).replace('</Types>', '<Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/></Types>'))
  book.file('xl/_rels/workbook.xml.rels', `<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="r1" Type="${rel}/worksheet" Target="worksheets/sheet1.xml"/></Relationships>`)
  book.file('xl/worksheets/sheet1.xml', `<worksheet xmlns="${ns}"><sheetData><row r="1"><c r="A1" t="inlineStr"><is><t>ORIGINAL CELL</t></is></c><c r="B1"><v>21</v></c><c r="C1"><f>B1*2</f><v>42</v></c></row></sheetData></worksheet>`)
  fs.writeFileSync(xlsx, await book.generateAsync({ type: 'nodebuffer' }))
  return { docx, xlsx }
}

try {
  // ---- clean disposable account ----
  check(!exists(dataDir) && !exists(path.join(os.homedir(), 'Library/Caches', bundleId)), 'Clean disposable account has no prior app data')
  check(!exists('/Applications/AI WorkDeck.app'), 'No production app installed')
  check(!run('/bin/ps', ['-axo', 'command=']).split('\n').some(line => line.includes('/AI WorkDeck.app/Contents/MacOS/')), 'No same-bundle app already running')

  // ---- signed baseline (installed) and signed candidate (provenance only) ----
  const baseline = await downloadBuild('baseline', root)
  const candidate = await downloadBuild('candidate', root)
  const old = await mounted(baseline, 'baseline')
  signature(old.app, versions.baseline, 'baseline')
  fs.mkdirSync(path.dirname(app))
  run('/usr/bin/ditto', [old.app, app], { timeout: 180000 }); detach(old.dir)
  const shellHashes = { asar: await hash(path.join(app, 'Contents/Resources/app.asar')), jar: await hash(builtinJar) }
  const newer = await mounted(candidate, 'candidate')
  signature(newer.app, versions.candidate, 'candidate')
  evidence.candidateBundle = { jarSha256: await hash(path.join(newer.app, 'Contents/Resources/backend/app.jar')) }
  detach(newer.dir)

  fs.mkdirSync(dataDir, { recursive: true })
  fs.writeFileSync(path.join(dataDir, 'site.json'), JSON.stringify({ site: feedMode, chosenAt: new Date().toISOString(), chosenBy: 'user' }))
  save('live-feed.json', { site: feedMode, expectedManifestUrls: liveManifests[feedMode], clientEnvOverrides: [] })

  // ---- launch 1: baseline ----
  launch()
  evidence.networkObserver = { result: await until(() => main(NETWORK_OBSERVER), 'main-process network observer', 30), at: new Date().toISOString() }
  check(evidence.networkObserver.result === 'installed', 'Network observer installed once in the baseline main process')
  const id1 = await ready(versions.baseline, builtinJar)
  await screenshot('00-baseline-launched')

  // ---- user data created BEFORE the update takes effect ----
  const marker = `MAC_PATCH_${randomUUID()}`
  const projectDir = path.join(root, 'synthetic-project'); fs.mkdirSync(projectDir)
  fs.writeFileSync(path.join(projectDir, 'retained-document.txt'), marker)
  const retained = await writeOfficeFixtures(projectDir)
  const project = (await api('/projects/open-local', { localRoot: projectDir, name: marker })).data
  check(project.projectId > 0, 'Baseline creates a persisted synthetic project through backend API')
  const files = await until(async () => { const f = await api(`/projects/${project.projectId}/files`); return f.length >= 3 && f }, 'baseline indexes the three project files', 60)
  const before = {}
  for (const name of ['retained-document.txt', 'patch-smoke.docx', 'patch-smoke.xlsx']) {
    const f = files.find(x => x.name === name)
    check(!!f?.id, `Baseline indexes ${name}`)
    before[name] = { id: f.id, sha256: await hash(path.join(projectDir, name)) }
  }
  check(await renderer(`localStorage.setItem('awd-upgrade-fixture',${JSON.stringify(marker)});localStorage.getItem('awd-upgrade-fixture')`) === marker, 'Baseline persists renderer preference')
  evidence.dataBefore = { projectId: project.projectId, projectName: marker, files: before, createdAt: new Date().toISOString() }
  // A conversation record without a model key: the issuance endpoint only mints an id; messages are what persist.
  try {
    const conv = await api('/agent/conversations', { projectId: project.projectId })
    const listed = await api(`/ai/conversations?projectId=${project.projectId}`)
    evidence.conversation = { conversationId: conv.conversationId || null, listedBefore: Array.isArray(listed) && listed.some(c => c.conversationId === conv.conversationId) }
  } catch (error) { evidence.conversation = { error: error.message } }
  save('3-data-before-update.json', { ...evidence.dataBefore, conversation: evidence.conversation }); note(3, '3-data-before-update.json')

  // ---- the real updater against the live feed ----
  const checkStarted = new Date().toISOString()
  let state
  try { state = await renderer('window.checkbaDesktop.update.check()', 30 * 60 * 1000) } finally {
    try { save('client-network.json', { checkStarted, checkEnded: new Date().toISOString(), requests: await main('globalThis.__awdNet') }) } catch (error) { evidence.diagnosticErrors = [error.message] }
  }
  save('prepared-update.json', state)
  check(state.phase === 'ready' && state.available?.version === versions.candidate && !state.available.kind, `Baseline updater downloaded and activated patch ${versions.candidate} (no installer)`)
  const requests = await main('globalThis.__awdNet')
  const hops = new Set(requests.map(r => r.location).filter(Boolean))
  const finalOf = url => { let e = requests.find(r => r.url === url); for (let i = 0; e?.location && i < 6; i++) e = requests.find(r => r.url === e.location); return e }
  const okUrl = url => { const e = finalOf(url); return e?.status === 200 && !!e.end && !e.error }
  const tried = [...new Set(requests.filter(r => !hops.has(r.url) && /\/manifest\.json$/.test(r.url)).map(r => r.url))]
  check(tried.length > 0 && tried.every((url, i) => url === liveManifests[feedMode][i]), `Client fetched the live ${feedMode} manifest URL(s) in site order: ${tried.join(', ')}`)
  const used = tried.filter(okUrl).pop()
  check(!!used && okUrl(used + '.sig'), `Client fetched manifest and signature from ${used}`)
  const pem = run('git', ['show', `${process.env.BASELINE_SHA}:desktop/main/services/update-service.js`]).match(/-----BEGIN PUBLIC KEY-----[\s\S]+?-----END PUBLIC KEY-----/)[0]
  const bytes = Buffer.from(await (await fetch(used, { signal: AbortSignal.timeout(60000) })).arrayBuffer())
  const sig = Buffer.from((await (await fetch(used + '.sig', { signal: AbortSignal.timeout(60000) })).text()).trim(), 'base64')
  fs.writeFileSync(path.join(out, 'live-manifest.json'), bytes); fs.writeFileSync(path.join(out, 'live-manifest.json.sig'), sig.toString('base64') + '\n')
  check(verify(null, bytes, createPublicKey(pem), sig), 'Live manifest verifies with the baseline built-in production key')
  const manifest = JSON.parse(bytes)
  const channel = manifest.channels?.[major]
  check(manifest.latestMajor === major && channel?.latest === versions.candidate, `Live manifest: latestMajor ${manifest.latestMajor}, channel ${major} latest ${channel?.latest}`)
  check(channel.installers?.['darwin-arm64']?.sha256 === evidence.candidate.sha256, 'Live manifest darwin-arm64 installer is the candidate release DMG (same SHA-256)')
  evidence.liveFeed = { manifestUrl: used, manifestsTried: tried, latestMajor: manifest.latestMajor, components: [] }
  for (const comp of channel.components || []) {
    const attempts = requests.filter(r => (comp.urls || []).includes(r.url))
    evidence.liveFeed.components.push({ name: comp.name, version: comp.version, sha256: comp.sha256, size: comp.size, attempts })
    check(comp.version === versions.candidate && attempts.some(r => okUrl(r.url)), `Client downloaded component ${comp.name} ${comp.version} via ${attempts.map(r => r.url).join(', ')}`)
  }
  const current = JSON.parse(fs.readFileSync(path.join(overlayRoot, 'current.json'), 'utf8'))
  save('overlay-current-after-download.json', current)
  check(current.version === versions.candidate && (channel.components || []).every(c => current.components?.[c.name]?.version === c.version && exists(path.join(overlayRoot, c.name, c.version))), `Overlay ${major} activated ${versions.candidate} with all components on disk`)
  check(exists(overlayJar), 'Patched backend app.jar is in the overlay')
  evidence.overlayJarSha256 = await hash(overlayJar)
  evidence.overlayJarMatchesCandidateBundle = evidence.overlayJarSha256 === evidence.candidateBundle.jarSha256
  check(plist(app, 'CFBundleShortVersionString') === versions.baseline && await hash(builtinJar) === shellHashes.jar, 'Patch does not touch the signed app bundle')

  // ---- item 1: update prompt ----
  try {
    const prompt = await until(() => renderer(`(()=>{const e=document.querySelector('.desktop-update .update-trigger.ready');return e&&e.offsetParent!==null?{text:e.innerText,title:e.getAttribute('title')||e.getAttribute('aria-label')}:null})()`), 'update prompt in the workbench', 120)
    save('1-update-prompt.json', { ...prompt, at: new Date().toISOString(), status: state }); note(1, '1-update-prompt.json')
    await screenshot('1-update-prompt', 1)
    evidence.items[1].result = 'PASS'
    evidence.items[1].notes.push(`Prompt text: ${JSON.stringify(prompt.text)}`)
  } catch (error) { evidence.items[1].result = 'FAIL'; evidence.items[1].notes.push(error.message); throw error }

  // ---- restart: ordinary quit and manual reopen (the prompt's own button relaunches via `open -n` without the debug port) ----
  await quit()
  launch()
  const id2 = await ready(versions.candidate, overlayJar)
  check(id2.rendererEntry && id2.rendererEntry.endsWith(`/overlay/${major}/frontend-h5/${versions.candidate}/index.html`), `Workbench loads the patched frontend from the overlay`)
  check(await launchToken() !== null, 'Patched backend calls carry the per-launch credential')
  note(2, `launch-${launchIndex}-identity.json`)
  await screenshot('2-after-restart', 2)
  const settingsLine = await settingsUpdates('2-settings-updates', 2)
  evidence.items[2].notes.push(`Settings line: ${JSON.stringify(settingsLine)}`)
  try {
    const about = await aboutWindow('2-about-window'); note(2, '2-about-window.png'); note(2, '2-about-window.txt')
    evidence.items[2].notes.push(`About window shows ${about.includes(versions.candidate) ? versions.candidate : about.includes(versions.baseline) ? versions.baseline + ' (shell version only)' : 'neither version'}`)
  } catch (error) { evidence.items[2].notes.push(`About window not captured: ${error.message}`) }
  evidence.items[2].result = 'PASS'

  // ---- item 3: data retained ----
  try {
    const projects = await api('/projects/my')
    check(projects.some(p => p.id === project.projectId && p.name === marker), 'Patched backend preserves project ID and name')
    const afterFiles = await api(`/projects/${project.projectId}/files`)
    const after = {}
    for (const [name, b] of Object.entries(before)) {
      const f = afterFiles.find(x => x.name === name)
      after[name] = { id: f?.id ?? null, sha256: await hash(path.join(projectDir, name)) }
      check(f?.id === b.id && after[name].sha256 === b.sha256, `${name}: same file ID and SHA-256 after the update`)
    }
    check(await renderer("localStorage.getItem('awd-upgrade-fixture')") === marker, 'Renderer preference survives the update')
    let conv = { result: '未验证', reason: '' }
    if (evidence.conversation?.listedBefore) {
      const listed = await api(`/ai/conversations?projectId=${project.projectId}`)
      conv = listed.some(c => c.conversationId === evidence.conversation.conversationId) ? { result: 'PASS' } : { result: 'FAIL', reason: 'issued conversation missing after update' }
      if (conv.result === 'FAIL') throw Error(conv.reason)
    } else {
      conv.reason = 'Without a model key no message is sent, and a conversation is only listed once it has messages; the issuance endpoint returned ' + (evidence.conversation?.conversationId ? 'an id that is not listed' : JSON.stringify(evidence.conversation))
    }
    evidence.conversation.afterUpdate = conv
    save('3-data-after-update.json', { projectId: project.projectId, files: after, conversation: conv }); note(3, '3-data-after-update.json')
    evidence.items[3].result = 'PASS'
    evidence.items[3].notes.push(`Conversation record: ${conv.result}${conv.reason ? ' - ' + conv.reason : ''}`)
  } catch (error) { evidence.items[3].result = 'FAIL'; evidence.items[3].notes.push(error.message); throw error }

  // ---- item 5: Word / Excel editing on the patched build ----
  const officeDir = path.join(root, 'office-edit'); fs.mkdirSync(officeDir)
  const office = await writeOfficeFixtures(officeDir)
  evidence.office = {}
  const officeErrors = []
  try {
    await connectPuppeteer()
    for (const ext of ['docx', 'xlsx']) {
      try { evidence.office[ext] = await editOffice(ext, office[ext]) } catch (error) {
        officeErrors.push(`${ext}: ${error.message}`)
        evidence.office[ext] = { error: error.stack }
        try { await screenshot(`5-${ext}-failure`, 5) } catch {}
      }
    }
  } catch (error) { officeErrors.push(`editor driver: ${error.message}`) }
  save('5-office-edits.json', evidence.office); note(5, '5-office-edits.json')
  evidence.items[5].result = officeErrors.length ? 'FAIL' : 'PASS'
  evidence.items[5].notes.push(...officeErrors)
  if (!officeErrors.length) evidence.items[5].notes.push('Save path: product autosave only; no save command was sent. Files were outside any project and opened via the macOS open-file event.')
  if (browser) { try { browser.disconnect() } catch {} browser = null; page = null }

  // ---- item 4: second quit and reopen ----
  await quit()
  launch()
  await ready(versions.candidate, overlayJar)
  note(4, `launch-${launchIndex}-identity.json`)
  await screenshot('4-second-reopen', 4)
  await settingsUpdates('4-settings-updates', 4)
  const finalCurrent = JSON.parse(fs.readFileSync(path.join(overlayRoot, 'current.json'), 'utf8'))
  save('4-overlay-current.json', finalCurrent); note(4, '4-overlay-current.json')
  check(finalCurrent.version === versions.candidate && !finalCurrent.bootFailures, 'Overlay still active with no recorded boot failure')
  for (const [name, b] of Object.entries(before)) check(await hash(path.join(projectDir, name)) === b.sha256, `${name} unchanged after second reopen`)
  evidence.items[4].result = 'PASS'
  await quit()

  evidence.result = Object.values(evidence.items).every(i => i.result === 'PASS') ? 'PASS' : 'FAIL'
  if (evidence.result !== 'PASS') process.exitCode = 1
} catch (error) {
  evidence.error = error.stack
  console.error(error)
  process.exitCode = 1
} finally {
  evidence.diagnosticErrors ||= []
  evidence.cleanupErrors = []
  const cleanupFailure = error => { evidence.cleanupErrors.push(error.message); evidence.result = 'FAIL'; process.exitCode = 1; console.error(error) }
  setTimeout(() => {
    cleanupFailure(Error('Cleanup deadline exceeded'))
    if (child?.exitCode === null && child.signalCode === null) { try { child.kill('SIGKILL') } catch {} }
    try { save('result.json', evidence) } finally { process.exit(1) }
  }, 300000).unref()
  if (evidence.result !== 'PASS' && child?.exitCode === null) { try { await screenshot('failure') } catch (error) { evidence.diagnosticErrors.push(error.message) } }
  try {
    const logs = path.join(dataDir, 'logs')
    if (exists(logs)) for (const name of fs.readdirSync(logs)) {
      const file = path.join(logs, name)
      if (fs.statSync(file).isFile() && /\.(log|json)$/.test(name)) fs.copyFileSync(file, path.join(out, `desktop-${name}`))
    }
    if (exists(path.join(overlayRoot, 'current.json'))) fs.copyFileSync(path.join(overlayRoot, 'current.json'), path.join(out, 'overlay-current-final.json'))
  } catch (error) { evidence.diagnosticErrors.push(error.message) }
  try { save('processes.txt', run('/bin/ps', ['-axo', 'pid,ppid,command'], { timeout: 5000 })) } catch (error) { evidence.diagnosticErrors.push(error.message) }
  save('result.json', evidence)
  if (browser) { try { browser.disconnect() } catch {} }
  if (child?.exitCode === null && child.signalCode === null) {
    try { await quit() } catch (error) { cleanupFailure(error) }
  }
  for (const signal of ['SIGTERM', 'SIGKILL']) {
    if (!child || child.exitCode !== null || child.signalCode !== null) break
    cleanupFailure(Error(`app requires ${signal} during cleanup`))
    try { child.kill(signal); await until(() => child.exitCode !== null || child.signalCode !== null, `app exit after ${signal}`, 15) } catch (error) { cleanupFailure(error) }
  }
  for (const dir of mounts) { try { run('/usr/bin/hdiutil', ['detach', dir], { timeout: 10000 }); mounts.delete(dir) } catch (error) { cleanupFailure(error) } }
  evidence.finishedAt = new Date().toISOString()
  save('result.json', evidence)
}
