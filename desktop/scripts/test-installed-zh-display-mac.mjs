// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Disposable GitHub macOS runner only. Installed-app check for dev-board#2375 on a genuine signed build:
// a Chinese .docx without Word defaults shows like Chinese Windows Word (等线 11 pt, 8 pt after, 1.16 lines),
// a typed edit reaches disk through the product's own autosave, and the saved file gains no defaults the
// original did not state. The reference pitch comes from the same engine's hidden source-app run (12-16).
import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { execFileSync, spawn, spawnSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'
import { downloadBuild as downloadVerifiedBuild } from './download-upgrade-build.mjs'

const run = (file, args = [], options = {}) => execFileSync(file, args, { encoding: 'utf8', timeout: 120000, ...options }).trim()
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms))
const version = process.env.CANDIDATE_VERSION
const ports = { api: 19576, renderer: 19577, inspector: 19579 }
const FIXTURE = 'a-noDocDefaults-zh.docx'
// Hidden source app at 2f35bb412 (q-2375c-c23-20261216): paragraph pitch 26.5 pt, glyph box 15.93 pt, 2 pages.
const EXPECT = { pitch: 26.5, glyph: 15.93, pages: 2, tolerance: 0.3 }
const evidence = { result: 'FAIL', version, assertions: [], measurements: {} }
const out = path.resolve('evidence/installed-zh-display')
// Values pasted into code that runs in the page or the main process: JSON plus escapes for characters that
// JSON leaves as-is but that can end a script context (CodeQL js/bad-code-sanitization).
const JS_UNSAFE = { '<': '\\u003C', '>': '\\u003E', '/': '\\u002F', '\\': '\\\\', '\u2028': '\\u2028', '\u2029': '\\u2029' }
const jsLiteral = v => JSON.stringify(v).replace(/[<>\/\u2028\u2029]/g, c => JS_UNSAFE[c])
const save = (name, data) => fs.writeFileSync(path.join(out, name), typeof data === 'string' || Buffer.isBuffer(data) ? data : JSON.stringify(data, null, 2) + '\n')
function check(value, label) { evidence.assertions.push({ label, pass: !!value }); console.log(`${value ? 'PASS' : 'FAIL'}: ${label}`); assert(value, label) }
const sha = file => createHash('sha256').update(fs.readFileSync(file)).digest('hex')
async function until(fn, label, seconds = 180) {
  const end = Date.now() + seconds * 1000
  let last
  while (Date.now() < end) {
    try { const result = await fn(); if (result) return result } catch (error) { last = error.message }
    await sleep(500)
  }
  throw Error(`Timed out: ${label}${last ? ` (${last})` : ''}`)
}

// One CDP session per target; Input events go to the workbench page and reach the editor webview like a user's.
async function session(port, main) {
  const targets = await (await fetch(`http://127.0.0.1:${port}/json/list`, { signal: AbortSignal.timeout(3000) })).json()
  const target = main ? targets.find(t => t.type === 'node') : targets.find(t => t.type === 'page' && /index\.html/.test(t.url))
  assert(target, main ? 'Main inspector unavailable' : 'Installed workbench renderer unavailable')
  const url = new URL(target.webSocketDebuggerUrl)
  assert(url.hostname === '127.0.0.1' && Number(url.port) === port, 'Foreign debugger target')
  const ws = new WebSocket(url)
  await new Promise((resolve, reject) => { ws.onopen = resolve; ws.onerror = () => reject(Error('Debugger socket failed')) })
  let id = 0
  const pending = new Map()
  ws.onmessage = event => {
    const m = JSON.parse(event.data)
    const p = pending.get(m.id); if (!p) return
    pending.delete(m.id)
    if (m.error || m.result?.exceptionDetails) p.reject(Error(JSON.stringify(m.error || m.result.exceptionDetails).slice(0, 800)))
    else p.resolve(m.result)
  }
  const send = (method, params = {}, timeout = 60000) => new Promise((resolve, reject) => {
    const n = ++id
    const timer = setTimeout(() => { pending.delete(n); reject(Error(`${method} timed out`)) }, timeout)
    pending.set(n, { resolve: v => { clearTimeout(timer); resolve(v) }, reject: e => { clearTimeout(timer); reject(e) } })
    ws.send(JSON.stringify({ id: n, method, params }))
  })
  const evaluate = async (expression, timeout) => (await send('Runtime.evaluate', { expression, awaitPromise: true, returnByValue: true }, timeout)).result.value
  return { send, evaluate, close: () => ws.close() }
}
let page, mainS
const text = () => page.evaluate('document.body.innerText')
async function click(x, y) {
  for (const type of ['mouseMoved', 'mousePressed', 'mouseReleased']) await page.send('Input.dispatchMouseEvent', { type, x, y, button: 'left', clickCount: 1 })
}
async function clickText(s) {
  const hit = await page.evaluate(`(() => { const els = [...document.querySelectorAll('body *')].filter(e => e.getClientRects().length && [...e.childNodes].some(n => n.nodeType === 3 && n.textContent.trim() === ${jsLiteral(s)})); const e = els[0]; if (!e) return null; const r = e.getBoundingClientRect(); return { x: r.x + r.width / 2, y: r.y + r.height / 2 } })()`)
  if (!hit) throw Error(`clickText: "${s}" not found`)
  await click(hit.x, hit.y)
}
async function screenshot(name) {
  const encoded = await mainS.evaluate(`(async()=>{const w=process.mainModule.require('electron').BrowserWindow.getAllWindows().find(w=>w.isVisible());if(!w)throw Error('No visible native window');return (await w.webContents.capturePage()).toPNG().toString('base64')})()`)
  save(`${name}.png`, Buffer.from(encoded, 'base64'))
}
const editorExpr = `Object.values(window.__checkbaActiveOverviewVm?._libreRefs || {}).find(e => e.file?.name === ${jsLiteral(FIXTURE)})`

// What the user sees: the toolbar's font and size boxes, plus the live editor's own PDF export of the screen layout.
async function measure(label) {
  const wv = await page.evaluate(`(() => { const w = [...document.querySelectorAll('webview')].find(e => e.getClientRects().length && e.getBoundingClientRect().width > 300); if (!w) return null; const q = w.getBoundingClientRect(); return { x: q.x + q.width / 2, y: q.y + q.height * 0.35 } })()`)
  assert(wv, 'Editor webview not visible')
  // Wait until the editor is editable: the read-only "rendering" banner is gone and the toolbar shows a font.
  // The toolbar first shows placeholders (段落样式 / 字体 / —) until the engine reports the cursor's format.
  await until(() => page.evaluate(`!document.body.innerText.includes('正在渲染文档') && [...document.querySelectorAll('.etb-field.w110 .etb-field-t')].some(e => e.getClientRects().length && e.textContent.trim() && !['字体', 'Font'].includes(e.textContent.trim())) && !['', '—', '-'].includes((document.querySelector('.etb-step-v')?.textContent || '').trim())`), 'editable editor toolbar with the cursor format', 240)
  await click(wv.x, wv.y); await sleep(1500)
  const pick = sel => `([...document.querySelectorAll('${sel}')].find(e => e.getClientRects().length) || {}).textContent?.trim() || ''`
  // The toolbar has two dropdown fields: paragraph style (正文) then font name.
  const fields = await page.evaluate(`[...document.querySelectorAll('.etb-field .etb-field-t')].filter(e => e.getClientRects().length).map(e => e.textContent.trim())`)
  const toolbar = { style: fields[0], font: fields[1], size: await page.evaluate(pick('.etb-step-v')) }
  const pdf = await page.evaluate(`(async () => { const r = await (${editorExpr}).executor.executeCommand('export_pdf', {}); return r && r.bytes ? Array.from(r.bytes) : null })()`, 120000)
  assert(Array.isArray(pdf), 'export_pdf returned no bytes')
  const pdfFile = path.join(out, `${label}.pdf`); fs.writeFileSync(pdfFile, Buffer.from(pdf))
  const pages = Number((run('pdfinfo', [pdfFile]).match(/Pages:\s+(\d+)/) || [])[1])
  const boxes = [...run('pdftotext', ['-bbox', '-f', '1', '-l', '1', pdfFile, '-']).matchAll(/yMin="([\d.]+)" xMax="[\d.]+" yMax="([\d.]+)">第</g)].map(m => [Number(m[1]), Number(m[2])])
  assert(boxes.length >= 6, `Expected at least 6 article lines on page 1, got ${boxes.length}`)
  const pitches = boxes.slice(1, 6).map((b, i) => +(b[0] - boxes[i][0]).toFixed(2))
  const glyph = +(boxes[0][1] - boxes[0][0]).toFixed(2)
  const fonts = run('pdffonts', [pdfFile]).split('\n').slice(2).map(l => l.split(/\s+/)[0])
  const m = { toolbar, pages, pitches, glyph, fonts }
  evidence.measurements[label] = m; console.log(label, JSON.stringify(m))
  await screenshot(label)
  check(toolbar.font === '等线' && toolbar.size === '11', `${label}: toolbar shows 等线 and 11 (saw ${JSON.stringify(toolbar)})`)
  check(pitches.every(p => Math.abs(p - EXPECT.pitch) <= EXPECT.tolerance), `${label}: paragraph pitch ${EXPECT.pitch} pt (11 pt, 8 pt after, 1.16 lines) (saw ${pitches})`)
  check(Math.abs(glyph - EXPECT.glyph) <= EXPECT.tolerance, `${label}: glyph box ${EXPECT.glyph} pt (saw ${glyph})`)
  check(pages === EXPECT.pages, `${label}: ${EXPECT.pages} pages (saw ${pages})`)
}
async function dismissNotices() {
  for (let i = 0; i < 3; i++) {
    if (!(await text()).includes('工作记录已默认开启')) return
    await clickText('确定'); await sleep(1000)
  }
}
// The narrow runner window can start with the explorer closed: open it from the 文件 rail item.
async function showFixture() {
  await dismissNotices()
  if (!(await fixtureVisible())) { await clickText('文件'); await sleep(1500) }
  await until(fixtureVisible, 'project explorer lists the fixture', 60)
}
const fixtureVisible = () => page.evaluate(`[...document.querySelectorAll('body *')].some(e => e.getClientRects().length && [...e.childNodes].some(n => n.nodeType === 3 && n.textContent.trim() === ${jsLiteral(FIXTURE)}))`)
async function openFixture() {
  await showFixture()
  await clickText(FIXTURE)
  await until(() => page.evaluate(`!!(${editorExpr})?.executor`), 'editor ready', 240)
  await sleep(7000)
  await answerAuthorPrompt()
}
// The editor asks once for the name used on tracked changes; answer it like a user so it does not hold focus.
async function answerAuthorPrompt() {
  if (!(await text()).includes('用什么名字署名')) return
  const r = await page.evaluate(`(() => { const e = [...document.querySelectorAll('.libre-author-prompt-input input')].find(x => x.getClientRects().length); if (!e) return null; const b = e.getBoundingClientRect(); return { x: b.x + b.width / 2, y: b.y + b.height / 2 } })()`)
  if (!r) return
  await click(r.x, r.y); await sleep(300); await page.send('Input.insertText', { text: '王律师' }); await sleep(300); await clickText('保存'); await sleep(2500)
  evidence.authorPrompt = true
}
async function clickIntoText() {
  const wv = await page.evaluate(`(() => { const w = [...document.querySelectorAll('webview')].find(e => e.getClientRects().length && e.getBoundingClientRect().width > 300); if (!w) return null; const q = w.getBoundingClientRect(); return { x: q.x + q.width / 2, y: q.y + q.height * 0.35 } })()`)
  await click(wv.x, wv.y); await sleep(800)
}

let child
const app = () => evidence.app
function launch(n) {
  const log = fs.openSync(path.join(out, `launch-${n}.log`), 'w')
  const env = { PATH: process.env.PATH, HOME: os.homedir(), TMPDIR: process.env.TMPDIR, LANG: 'zh_CN.UTF-8', AWD_DISABLE_UPDATES: '1', CHECKBA_BACKEND_PORT: String(ports.api) }
  child = spawn(path.join(app(), 'Contents/MacOS/AI WorkDeck'), ['--lang=zh-CN', `--remote-debugging-port=${ports.renderer}`, `--inspect=127.0.0.1:${ports.inspector}`], { env, stdio: ['ignore', log, log] })
  fs.closeSync(log)
}
async function ready() {
  mainS = await until(() => session(ports.inspector, true), 'main inspector', 180)
  await until(() => mainS.evaluate("process.mainModule.require('electron').BrowserWindow.getAllWindows().some(w=>/index\\.html/.test(w.webContents.getURL())&&!w.webContents.isLoadingMainFrame())"), 'native main document loaded', 240)
  page = await until(() => session(ports.renderer, false), 'renderer', 60)
  await until(() => page.evaluate('!!window.checkbaDesktop?.update && document.readyState === "complete" && !!document.querySelector(".page-project-overview")'), 'installed workbench renderer', 240)
  const status = await page.evaluate('window.checkbaDesktop.update.status()')
  check(status.appVersion === version, `Running installed app version ${version}`)
  await mainS.evaluate("process.mainModule.require('electron').BrowserWindow.getAllWindows().forEach(w=>w.setBounds({x:0,y:0,width:1440,height:900}))")
  await sleep(3000)
  await dismissNotices()
}
// Ordinary quit. With edits since the last version record the app asks what to do with them (ProjectExitDialog);
// answer 「直接退出」 (data-exit-skip) like a user who keeps the saved file without recording a version.
async function quit(label) {
  const current = child
  await mainS.evaluate("setTimeout(()=>process.mainModule.require('electron').app.quit(), 250); true")
  const exited = () => current.exitCode !== null || current.signalCode !== null
  const end = Date.now() + 60000
  while (!exited() && Date.now() < end) {
    let skip = null
    try { skip = await page.evaluate(`(() => { const b = [...document.querySelectorAll('[data-exit-skip]')].find(e => e.getClientRects().length); if (!b) return null; const r = b.getBoundingClientRect(); return { x: r.x + r.width / 2, y: r.y + r.height / 2, text: b.textContent.trim(), dialog: b.closest('section')?.innerText || '' } })()`, 5000) } catch { break }
    if (skip) {
      await sleep(1500)
      try { await screenshot(`${label}-exit-dialog`) } catch {}
      evidence[`${label}ExitDialog`] = skip.dialog
      await click(skip.x, skip.y)
      break
    }
    await sleep(1000)
  }
  try { page.close(); mainS.close() } catch {}
  await until(exited, 'normal app exit', 120)
  check(current.exitCode === 0 && current.signalCode === null, `${label}: ordinary quit exits zero`)
}

assert(process.platform === 'darwin' && process.arch === 'arm64' && process.env.GITHUB_ACTIONS === 'true' && process.env.RUNNER_ENVIRONMENT === 'github-hosted' && process.env.RUNNER_TEMP, 'Requires a disposable ARM64 GitHub-hosted Mac runner; never run in a user profile')
fs.mkdirSync(out, { recursive: true })
const root = fs.realpathSync(fs.mkdtempSync(path.join(process.env.RUNNER_TEMP, 'awd-zh-display-')))
const mounts = new Set()
try {
  check(!fs.existsSync(path.join(os.homedir(), '.aiworkdeck')), 'Clean disposable account has no prior app data')
  const dmg = await downloadVerifiedBuild('candidate', 'darwin-arm64', root, out)
  evidence.dmg = { name: path.basename(dmg), sha256: sha(dmg), size: fs.statSync(dmg).size }
  const mount = path.join(root, 'mount'); fs.mkdirSync(mount)
  run('/usr/bin/hdiutil', ['attach', dmg, '-readonly', '-nobrowse', '-mountpoint', mount], { timeout: 180000 }); mounts.add(mount)
  const bundle = fs.readdirSync(mount).find(n => n.endsWith('.app'))
  evidence.app = path.join(root, 'apps', bundle); fs.mkdirSync(path.dirname(app()))
  run('/usr/bin/ditto', [path.join(mount, bundle), app()], { timeout: 180000 })
  run('/usr/bin/hdiutil', ['detach', mount]); mounts.delete(mount)
  run('/usr/bin/codesign', ['--verify', '--deep', '--strict', app()])
  const gk = spawnSync('/usr/sbin/spctl', ['--assess', '--type', 'execute', '--verbose=4', app()], { encoding: 'utf8' })
  save('gatekeeper.txt', (gk.stdout || '') + (gk.stderr || ''))
  check(((gk.stdout || '') + (gk.stderr || '')).includes('accepted'), 'Gatekeeper accepts the signed app')

  const project = path.join(root, '测试 项目'); fs.mkdirSync(project)
  const doc = path.join(project, FIXTURE)
  fs.copyFileSync(path.join(path.dirname(fileURLToPath(import.meta.url)), '../tests/fixtures/installed-zh-display', FIXTURE), doc)
  const original = sha(doc)
  launch(1); await ready(); await screenshot('01-welcome')
  // The folder picker is native; answer it with the project folder, then use the product's own button.
  await mainS.evaluate(`(() => { const { dialog } = process.mainModule.require('electron'); dialog.showOpenDialog = async () => ({ canceled: false, filePaths: [${jsLiteral(project)}] }); return true })()`)
  await clickText('打开文件夹…')
  await until(async () => (await text()).includes('测试 项目'), 'project opens', 60)
  await sleep(2000)
  await openFixture()
  await measure('02-opened')
  await dismissNotices()
  // One typed character at the end of a paragraph, then wait for the product's autosave (no manual save).
  await answerAuthorPrompt()
  await clickIntoText()
  await page.send('Input.dispatchKeyEvent', { type: 'keyDown', key: 'End', code: 'End', windowsVirtualKeyCode: 35 })
  await page.send('Input.dispatchKeyEvent', { type: 'keyUp', key: 'End', code: 'End', windowsVirtualKeyCode: 35 })
  await page.send('Input.insertText', { text: '改' })
  const t0 = Date.now()
  await sleep(1500); await screenshot('03a-typed')
  await until(() => sha(doc) !== original, 'autosave rewrites the file on disk', 240)
  await sleep(2000)
  evidence.autosaveSeconds = +((Date.now() - t0) / 1000).toFixed(1)
  fs.copyFileSync(doc, path.join(out, 'saved.docx'))
  await screenshot('03-edited')
  const docXml = run('/usr/bin/unzip', ['-p', doc, 'word/document.xml'])
  check(docXml.includes('改'), 'Typed character is in the saved document.xml')
  const styles = run('/usr/bin/unzip', ['-p', doc, 'word/styles.xml'])
  const normal = (styles.match(/<w:style [^>]*w:styleId="Normal"[\s\S]*?<\/w:style>/) || [''])[0]
  save('saved-styles.xml', styles)
  check(!/<w:docDefaults[\s>]/.test(styles), 'Saved styles.xml adds no docDefaults (original had none)')
  check(!/<w:(sz|szCs|rFonts|spacing)\b/.test(normal), 'Saved Normal style adds no size, font or spacing')
  check(!run('/usr/bin/unzip', ['-Z1', doc]).split('\n').some(n => n.startsWith('word/theme/')), 'Saved file adds no theme part')
  const savedHash = sha(doc)
  await quit('first')
  check(sha(doc) === savedHash, 'Quit does not rewrite the autosaved file')
  launch(2); await ready()
  // The app starts on the welcome tab with no project (by design); reopen the project from 最近.
  await until(async () => (await text()).includes('测试 项目') && !(await text()).includes('本地服务启动中'), 'recent projects list the test project', 180)
  await screenshot('04a-welcome-after-restart')
  await clickText('测试 项目')
  await until(async () => (await text()).includes('资源管理器') || (await text()).includes(FIXTURE), 'project reopens', 60)
  await openFixture()
  await measure('04-reopened')
  check((await text()).includes(FIXTURE), 'Project and file are back after restart')
  await quit('second')
  evidence.result = 'PASS'
} catch (error) {
  evidence.error = error.stack
  console.error(error)
  process.exitCode = 1
  try { await screenshot('failure') } catch {}
} finally {
  if (child && child.exitCode === null && child.signalCode === null) { try { child.kill('SIGTERM'); await until(() => child.exitCode !== null || child.signalCode !== null, 'app exit', 20) } catch { child.kill('SIGKILL') } }
  for (const dir of mounts) { try { run('/usr/bin/hdiutil', ['detach', dir, '-force']) } catch {} }
  for (const name of ['backend.log', 'desktop.log']) {
    const f = path.join(os.homedir(), '.aiworkdeck/logs', name); if (fs.existsSync(f)) fs.copyFileSync(f, path.join(out, name))
  }
  save('result.json', evidence)
  setTimeout(() => process.exit(process.exitCode || 0), 2000).unref()
}
