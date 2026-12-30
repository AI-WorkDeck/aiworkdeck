// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Test only (dev-board#3089). Every click and key under test comes from osin.swift (CGEvent). The debugging
// ports are used to read state and to do set-up steps that a script does in the product (open a file by code).
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import readline from 'node:readline'
import { spawn, execFileSync } from 'node:child_process'
import puppeteer from 'puppeteer-core'
import JSZip from 'jszip'

if (process.env.GITHUB_ACTIONS !== 'true' || process.env.RUNNER_ENVIRONMENT !== 'github-hosted') throw Error('disposable GitHub runner only')
export const sleep = ms => new Promise(r => setTimeout(r, ms))
export const OUT = path.resolve(process.env.OUT), APP = process.env.APP, DOCS = process.env.DOCS
fs.mkdirSync(OUT, { recursive: true })
export const R = { variant: process.env.VARIANT, items: process.env.ITEMS, started: new Date().toISOString(), rounds: [], notes: [] }
export const save = () => fs.writeFileSync(path.join(OUT, 'result.json'), JSON.stringify(R, null, 1))
export const log = m => console.log(new Date().toISOString().slice(11, 23), typeof m === 'string' ? m : JSON.stringify(m))
export async function until(fn, label, seconds = 60, every = 200) {
  const end = Date.now() + seconds * 1000; let last
  while (Date.now() < end) { try { const v = await fn(); if (v) return v } catch (e) { last = e.message } await sleep(every) }
  throw Error(`timeout ${seconds}s: ${label}${last ? ' / ' + last : ''}`)
}
export const sh = (f, a = [], o = {}) => execFileSync(f, a, { encoding: 'utf8', timeout: 60000, ...o }).trim()
let shots = 0
export const shot = name => { const f = `${String(++shots).padStart(3, '0')}-${name}.png`; try { sh('/usr/sbin/screencapture', ['-x', path.join(OUT, f)]) } catch (e) { R.notes.push('screencapture ' + e.message.slice(0, 200)) } return f }

let osp; const waiting = []
export function os_(line) {
  if (!osp) {
    osp = spawn(process.env.OSIN, [], { stdio: ['pipe', 'pipe', 'inherit'] })
    readline.createInterface({ input: osp.stdout }).on('line', l => { fs.appendFileSync(path.join(OUT, 'osin.log'), l + '\n'); waiting.shift()(JSON.parse(l)) })
  }
  return new Promise(ok => { waiting.push(ok); osp.stdin.write(line + '\n') })
}
export const osEnd = () => osp?.stdin.end()

const P = { api: 19576, cdp: 19577, inspector: 19579 }
let child, browser; export let page
export async function main(expression, timeout = 30000) {
  const t = (await (await fetch(`http://127.0.0.1:${P.inspector}/json/list`, { signal: AbortSignal.timeout(3000) })).json()).find(t => t.type === 'node')
  const u = new URL(t.webSocketDebuggerUrl); u.hostname = '127.0.0.1'; u.port = P.inspector
  return new Promise((ok, no) => {
    const ws = new WebSocket(u), timer = setTimeout(() => { ws.close(); no(Error('main rpc timeout')) }, timeout)
    ws.onopen = () => ws.send(JSON.stringify({ id: 1, method: 'Runtime.evaluate', params: { expression, awaitPromise: true, returnByValue: true } }))
    ws.onmessage = e => { const m = JSON.parse(e.data); if (m.id !== 1) return; clearTimeout(timer); ws.close(); m.error || m.result?.exceptionDetails ? no(Error(JSON.stringify(m).slice(0, 600))) : ok(m.result.result.value) }
    ws.onerror = () => { clearTimeout(timer); no(Error('main rpc socket')) }
  })
}
let launches = 0
export async function launch() {
  const out = fs.openSync(path.join(OUT, `app-${++launches}.log`), 'w')
  child = spawn(path.join(APP, 'Contents/MacOS/AI WorkDeck'), ['--lang=zh-CN', `--remote-debugging-port=${P.cdp}`, `--inspect=127.0.0.1:${P.inspector}`], {
    stdio: ['ignore', out, out], env: { PATH: process.env.PATH, HOME: os.homedir(), TMPDIR: process.env.TMPDIR, LANG: 'zh_CN.UTF-8', AWD_DISABLE_UPDATES: '1', CHECKBA_BACKEND_PORT: String(P.api) } })
  child.exited = new Promise(r => child.once('exit', c => { child.done = true; r(c) }))
  await until(() => main('1'), 'main inspector', 180, 500)
  const v = await until(async () => (await fetch(`http://127.0.0.1:${P.cdp}/json/version`)).json(), 'cdp', 90, 500)
  browser = await puppeteer.connect({ browserWSEndpoint: v.webSocketDebuggerUrl, defaultViewport: null, protocolTimeout: 180000, targetFilter: t => t.type() !== 'webview' })
  page = await until(async () => (await browser.pages()).find(p => p.url().includes('/h5/index.html')), 'page', 240, 500)
  await until(() => page.evaluate(() => !!window.checkbaDesktop && document.readyState === 'complete' && !!document.querySelector('.page-project-overview')), 'workbench', 240, 500)
  await main(`(() => { const { BrowserWindow, screen } = process.mainModule.require('electron'); const a = screen.getPrimaryDisplay().workArea; BrowserWindow.getAllWindows()[0].setBounds({ x: a.x, y: a.y, width: Math.min(a.width, 1500), height: a.height }); return true })()`)
  await sleep(3000); await notices()
}
export const text = () => page.evaluate(() => document.body.innerText)
// Screen point of an element, as fractions of its box.
export async function at(fn, arg, fx = 0.5, fy = 0.5) {
  const b = await page.evaluate(fn, arg); if (!b) throw Error('not on screen: ' + String(fn).slice(0, 160) + ' ' + JSON.stringify(arg))
  const w = await main(`(() => { const w = process.mainModule.require('electron').BrowserWindow.getAllWindows().find(w => w.isVisible()); return { ...w.getContentBounds(), z: w.webContents.getZoomFactor() } })()`)
  return { x: Math.round(w.x + (b.x + b.w * fx) * w.z), y: Math.round(w.y + (b.y + b.h * fy) * w.z) }
}
export const byText = s => { const e = [...document.querySelectorAll('body *')].find(e => e.getClientRects().length && [...e.childNodes].some(n => n.nodeType === 3 && n.textContent.trim() === s)); if (!e) return null; const r = e.getBoundingClientRect(); return { x: r.x, y: r.y, w: r.width, h: r.height } }
export const bySel = s => { const e = [...document.querySelectorAll(s)].find(e => e.getClientRects().length); if (!e) return null; const r = e.getBoundingClientRect(); return { x: r.x, y: r.y, w: r.width, h: r.height } }
export const tabBox = ([n, pane]) => { const e = [...document.querySelectorAll(`.tabs-pane-${pane} .tab-item`)].find(e => e.getClientRects().length && e.querySelector('.tab-name')?.textContent.trim() === n); if (!e) return null; const r = (e.querySelector('.tab-name')).getBoundingClientRect(); return { x: r.x, y: r.y, w: r.width, h: r.height } }
export const clickAt = async p => os_(`click ${p.x} ${p.y}`)
export const clickText = async s => clickAt(await at(byText, s))
export async function notices() {
  for (let i = 0; i < 3 && (await text()).includes('工作记录已默认开启'); i++) { await clickText('确定'); await sleep(1000) }
  if ((await text()).includes('用什么名字署名')) { await clickAt(await at(bySel, '.libre-author-prompt-input input')); await sleep(300); await os_('type 60 tester'); await sleep(300); await clickText('保存'); await sleep(2000) }
}
export async function openProject(dir) {
  await main(`(() => { process.mainModule.require('electron').dialog.showOpenDialog = async () => ({ canceled: false, filePaths: [${JSON.stringify(dir)}] }); return true })()`)
  await clickText('打开文件夹…')
  await until(() => page.evaluate(() => !!window.__checkbaActiveOverviewVm?.projectId), 'project opens', 90)
  await sleep(3000); await notices()
}
export async function quit() {
  const current = child
  await main(`setTimeout(()=>process.mainModule.require('electron').app.quit(),100),true`)
  for (let i = 0; i < 80 && !current.done; i++) { try { const p = await Promise.race([at(bySel, '[data-exit-skip]').catch(() => null), sleep(3000)]); if (p) { await clickAt(p); break } } catch { break } await sleep(500) }
  const code = await Promise.race([current.exited, sleep(90000).then(() => 'timeout')])
  try { browser.disconnect() } catch {}
  if (code === 'timeout') { current.kill('SIGKILL'); throw Error('app did not quit') }
  return code
}
export const killApp = () => { if (child && !child.done) child.kill('SIGKILL') }

// What is in a file: one string with the text of the document, sheets or slides.
export async function disk(f) {
  const b = fs.readFileSync(path.join(DOCS, f)); if (/\.txt$/.test(f)) return b.toString()
  const z = await JSZip.loadAsync(b); let s = ''
  for (const n of Object.keys(z.files).sort()) if (/^(word\/document|ppt\/slides\/slide\d+|xl\/sharedStrings|xl\/worksheets\/sheet\d+)\.xml$/.test(n)) s += (await z.file(n).async('string')).replace(/<w:del [\s\S]*?<\/w:del>/g, '').replace(/<\/(w:p|a:p|si|row)>/g, '\n').replace(/<w:tab\/>/g, '\t')
  return s.replace(/<[^>]*>/g, '')
}
export async function diskSettled(f) { return until(() => disk(f), 'read ' + f, 10) }
const inst = f => `Object.entries(window.__checkbaActiveOverviewVm?._libreRefs || {}).filter(e => e[1] && e[1].file?.name === ${JSON.stringify(f)}).sort((a, b) => (b[1].active !== false) - (a[1].active !== false)).map(e => e[1])[0]`
export const state = f => page.evaluate(`(() => { const e = ${inst(f)}; return e ? { ready: !!e.ready, status: e.statusKey, dirty: !!e.dirty, saving: !!e.saving, active: e.active, overlay: !!e.loadingOverlayVisible, notice: e.inputError ? (e.inputErrorTitle || '') + ' ' + e.inputError : '' } : null })()`)
export const activeName = () => page.evaluate(() => window.__checkbaActiveOverviewVm?.activeFileLeft?.name)
export const exec = (f, a, p = {}) => page.evaluate(`${inst(f)}.executor.executeCommand(${JSON.stringify(a)}, ${JSON.stringify(p)})`)
export const ready = (f, s = 240) => until(async () => { const v = await state(f); return v && v.ready && v.status === 'ready' && !v.overlay }, 'editor ready ' + f, s)
// Open or show a file by code, the way the assistant's open-file step does (vm.openFile).
export async function openByCode(f, wait = true) {
  const t = await page.evaluate(async n => {
    const vm = window.__checkbaActiveOverviewVm; let x = (vm.leftFiles || []).find(f => f.name === n)
    if (!x) { const walk = l => { for (const i of l || []) { if (i.name === n) return i; const c = walk(i.children); if (c) return c } }; for (const k of Object.keys(vm.$data)) { if (Array.isArray(vm[k]) && (x = walk(vm[k]))) break } }
    if (!x) return null; const t = Date.now(); vm.openFile(x); return t
  }, f)
  if (!t) throw Error('file not listed: ' + f)
  if (wait) { await until(async () => await activeName() === f, 'tab ' + f, 60); if (/\.(docx|xlsx|pptx)$/.test(f)) { await ready(f); await sleep(1500); await notices() } }
  return t
}
// Read-only listeners: which page got each key, whether the browser marks it trusted, what had focus, and every notice text shown.
export async function watch() {
  const hook = who => `(() => { if (window.__ev) { window.__ev.length = 0; return } window.__ev = []; const id = e => !e ? '' : e.dataset && 'loIme' in e.dataset ? 'ime' : (e.id || e.className || e.tagName || 'window') + ''; for (const t of ['keydown', 'mousedown', 'focusin', 'blur', 'compositionend']) window.addEventListener(t, e => { if (window.__ev.length < 600) window.__ev.push([Date.now(), '${who}', t, e.key || e.data || '', e.isTrusted, id(e.target).slice(0, 40), id(document.activeElement).slice(0, 40)]) }, true) })()`
  await page.evaluate(hook('main')); await page.evaluate(() => {
    if (!window.__msgs) { window.__msgs = []; new MutationObserver(() => { for (const e of document.querySelectorAll('.libre-not-applied, uni-toast, .uni-toast, [role=alert]')) { if (!e.getClientRects().length) continue; const s = e.innerText.trim(); if (s && window.__msgs.at(-1)?.[1] !== s) window.__msgs.push([Date.now(), s.slice(0, 400)]) } }).observe(document.body, { childList: true, subtree: true, characterData: true, attributes: true }) } window.__msgs.length = 0
  })
  await page.evaluate(`Promise.all(Object.values(window.__checkbaActiveOverviewVm?._libreRefs || {}).filter(e => e?.webviewEl?.executeJavaScript).map(e => e.webviewEl.executeJavaScript(${JSON.stringify(hook('WHO'))}.replace("'WHO'", JSON.stringify(e.file?.name || 'spare'))).catch(() => {})))`)
}
export async function seen() {
  const ev = await page.evaluate(`(async () => { const a = [...(window.__ev || [])]; for (const e of Object.values(window.__checkbaActiveOverviewVm?._libreRefs || {})) if (e?.webviewEl?.executeJavaScript) a.push(...(await e.webviewEl.executeJavaScript('window.__ev || []').catch(() => []))); return a.sort((x, y) => x[0] - y[0]) })()`)
  return { ev, msgs: await page.evaluate(() => window.__msgs || []) }
}
export const webviewBox = f => `(() => { const e = ${inst(f)}; const r = e && e.webviewEl.getBoundingClientRect(); return r && r.width ? { x: r.x, y: r.y, w: r.width, h: r.height } : null })()`
export async function bodyPoint(f, fx = 0.45, dy = 160) {
  const b = await page.evaluate(webviewBox(f)); if (!b) throw Error('no editor on screen for ' + f)
  const w = await main(`(() => { const w = process.mainModule.require('electron').BrowserWindow.getAllWindows().find(w => w.isVisible()); return { ...w.getContentBounds(), z: w.webContents.getZoomFactor() } })()`)
  return { x: Math.round(w.x + (b.x + b.w * fx) * w.z), y: Math.round(w.y + (b.y + Math.min(dy, b.h * 0.6)) * w.z) }
}
