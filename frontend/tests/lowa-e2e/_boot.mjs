// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// lowa-e2e 共用的启动件：preflight、COOP/COEP 静态服务、无头 Chrome、打开
// editor.html?verify=1 并等到 window.__loExecutor 就绪。run.mjs（键盘链路回归）
// 与 big-doc.mjs（大文档基线组）共用这一份，行为与抽出前的 run.mjs 一致。
//
// Env:  LOWA_ENGINE_DIR   serve the LOWA runtime (soffice.*) from an external
//                         dir instead of dist/zetaoffice/lowa — survives
//                         `npm run build:zetaoffice`, which EMPTIES dist and
//                         deletes the fetched engine.
//       LOWA_DIST_DIR     use an isolated editor build (for example under /tmp).
//       PUPPETEER_EXECUTABLE_PATH  Chrome binary (default: mac Google Chrome).
//       LOWA_E2E_PORT     server port (default 8901).

import http from 'node:http'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

export const here = path.dirname(fileURLToPath(import.meta.url))
export const distDir = process.env.LOWA_DIST_DIR || path.resolve(here, '../../dist/zetaoffice')
export const engineDir = process.env.LOWA_ENGINE_DIR || path.join(distDir, 'lowa')
export const PORT = Number(process.env.LOWA_E2E_PORT || 8901)
export const ORIGIN = 'http://127.0.0.1:' + PORT
export const CHROME = process.env.PUPPETEER_EXECUTABLE_PATH || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome'

// ---------- preflight ----------
// extra: 额外必须存在的 [说明, 路径] 对（big-doc.mjs 用它要求夹具已生成）。
export function preflight(extra = []) {
  for (const [what, p] of [
    ['dist/zetaoffice (npm run build:zetaoffice)', path.join(distDir, 'editor.html')],
    ['LOWA engine (fetch-lowa-assets.js or LOWA_ENGINE_DIR)', path.join(engineDir, 'soffice.js')],
    ['Chrome (PUPPETEER_EXECUTABLE_PATH)', CHROME],
    ...extra,
  ]) {
    if (!fs.existsSync(p)) { console.error('缺少 ' + what + ': ' + p); process.exit(2) }
  }
}

export async function loadPuppeteer() {
  try { return (await import('puppeteer-core')).default }
  catch { console.error('缺少 puppeteer-core：cd frontend && npm i -D puppeteer-core'); process.exit(2) }
}

// ---------- COOP/COEP static server ----------
const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.wasm': 'application/wasm',
  '.data': 'application/octet-stream', '.json': 'application/json',
  '.ttc': 'font/collection', '.ttf': 'font/ttf', '.otf': 'font/otf',
  '.docx': 'application/vnd.openxmlformats-officedocument.wordprocessingml.document',
}

/**
 * @param {object} [opts]
 * @param {(urlPath:string, content:Buffer)=>Buffer} [opts.patchServed] 内存改写
 *        被服务的资产（注入测试专用 worker 动作等）；源码与 dist 不动。
 * @param {Record<string,string>} [opts.extraFiles] 额外路由：url 路径 -> 磁盘文件。
 */
export function findSafeFile(rootDir, relPath) {
  const parts = String(relPath || '').split('/').filter(Boolean)
  if (!parts.length) return null
  let cur = rootDir
  for (const part of parts) {
    let entries
    try { entries = fs.readdirSync(cur) } catch { return null }
    const name = entries.find((n) => n === part)
    if (!name) return null
    cur = path.join(cur, name)
  }
  try {
    return fs.statSync(cur).isFile() ? cur : null
  } catch {
    return null
  }
}

export async function startServer({ patchServed = (u, c) => c, extraFiles = {} } = {}) {
  const encPath = path.join(engineDir, '.encodings.json')
  const encodings = fs.existsSync(encPath) ? JSON.parse(fs.readFileSync(encPath, 'utf8')) : {}
  const server = http.createServer((req, res) => {
    const urlPath = decodeURIComponent(req.url.split('?')[0])
    const fromEngine = urlPath.startsWith('/lowa/')
    const extraEntry = Object.entries(extraFiles).find(([k]) => k === urlPath)
    const fp = extraEntry
      ? (fs.existsSync(extraEntry[1]) && !fs.statSync(extraEntry[1]).isDirectory() ? extraEntry[1] : null)
      : fromEngine
        ? findSafeFile(engineDir, urlPath.slice('/lowa/'.length))
        : findSafeFile(distDir, urlPath === '/' ? 'editor.html' : urlPath)
    if (!fp) { res.writeHead(404); res.end(); return }
    const headers = {
      'Cross-Origin-Opener-Policy': 'same-origin',
      'Cross-Origin-Embedder-Policy': 'require-corp',
      'Cache-Control': 'no-store',
      'Content-Type': MIME[path.extname(fp)] || 'application/octet-stream',
    }
    if (fromEngine && encodings[path.basename(fp)]) headers['Content-Encoding'] = encodings[path.basename(fp)]
    const body = patchServed(urlPath, fs.readFileSync(fp))
    res.writeHead(200, headers)
    res.end(body)
  })
  await new Promise((r) => server.listen(PORT, r))
  console.log('serving ' + distDir + ' (engine: ' + engineDir + ') on ' + ORIGIN)
  return server
}

// ---------- browser ----------
// 额外的 Chrome 参数：args 选项或 LOWA_CHROME_ARGS（空格分隔）。没有 WebGL 的场景（dev-board#2491）
// 用 --disable-gpu 且不带 --enable-unsafe-swiftshader，见 no-webgl.mjs。
// The margin view runs every command it does not know to be a read inside an undo entry of its own, recorded in the
// inline view (office_thread.js, recordInline). A test's debug reads must stay out of that: they would report the
// inline view and add undo entries and 'modified' posts of their own. Pass the served worker source and their names.
export function keepDebugReadsInPlace(source, names) {
  return source.replace("const NOT_RECORDED_ACTIONS = new Set(['undo', ", m => m + names.map(n => `'${n}', `).join(''))
}

export const CHROME_BASE_ARGS = ['--no-sandbox', '--disable-dev-shm-usage', '--use-mock-keychain', '--password-store=basic']
export async function launchBrowser(puppeteer, { headed = false, args } = {}) {
  // 缺省带 --enable-unsafe-swiftshader（dev-board#2491）：引擎画布（Qt5 WASM）离不开 WebGL。Chrome 159 起
  // 没有 GPU 的机器（CI runner、无头 Linux）不再自动用 SwiftShader 软件 WebGL，引擎线程在
  // glGetString 上抛错，随后报 unaligned accesses / out of bounds / 超时。测试页只加载本机引擎，开这个开关无风险。
  // 传了 args 或 LOWA_CHROME_ARGS 就整个换掉这一项（no-webgl.mjs 要的正是没有软件 WebGL 的浏览器）。
  const extra = args || (process.env.LOWA_CHROME_ARGS ? process.env.LOWA_CHROME_ARGS.split(/\s+/).filter(Boolean) : ['--enable-unsafe-swiftshader'])
  // protocolTimeout 600s（默认 180s）：worker 里一条长时间的同步 UNO 操作会连带
  // 冻住页面主线程（em-pthread 代理），page.evaluate 在那期间拿不到回包。dev-board#108
  // 改造前 apply_house_style 在 150 页上要跑几分钟，默认值会把基线直接打成
  // ProtocolError；改造后单条命令已不会冻住主线程这么久（150 页 apply_house_style
  // 约 18s），但保留大预算，让回归时大文档组能量出真实数字而不是死在协议层。
  return puppeteer.launch({ executablePath: CHROME, headless: headed ? false : 'new', protocolTimeout: 600000, args: [...CHROME_BASE_ARGS, ...extra] })
}

// 每次引擎启动的时限（PR #2363 的 CI 里有一次启动卡住 9 分钟，被当成作业超时报出）。用 Node 计时器而不是
// waitForFunction 的 timeout：页面主线程被 worker 冻住时，协议层要等 protocolTimeout（600 s）才回来。
export const BOOT_LIMIT_MS = Number(process.env.LOWA_BOOT_LIMIT_MS || 240000)

/** 打开 editor.html?verify=1 并等引擎就绪（window.__loExecutor）。超过 BOOT_LIMIT_MS 抛错，并打出页面最后的控制台输出。 */
export async function openEditor(browser, { clipboard = true, viewport, query = '', beforeLoad } = {}) {
  if (clipboard) {
    await browser.defaultBrowserContext().overridePermissions(ORIGIN, ['clipboard-read', 'clipboard-write', 'clipboard-sanitized-write'])
  }
  const page = await browser.newPage()
  const consoleTail = []
  const keep = (line) => { consoleTail.push(line.slice(0, 300)); if (consoleTail.length > 40) consoleTail.shift() }
  page.on('console', (m) => keep('[' + m.type() + '] ' + m.text()))
  page.on('pageerror', (e) => keep('[pageerror] ' + (e && e.message)))
  if (viewport) await page.setViewport(viewport)
  if (beforeLoad) await page.evaluateOnNewDocument(beforeLoad)
  const t0 = Date.now()
  await page.goto(ORIGIN + '/editor.html?verify=1&lowa=/lowa/' + (query ? '&' + query : ''), { waitUntil: 'domcontentloaded' })
  console.log('booting engine (~90s)...')
  let timer
  const limit = new Promise((_, reject) => { timer = setTimeout(() => reject(new Error('LOWA engine boot hung: window.__loExecutor not ready after ' + BOOT_LIMIT_MS / 1000 + ' s')), BOOT_LIMIT_MS) })
  try {
    await Promise.race([page.waitForFunction('!!window.__loExecutor', { timeout: 0, polling: 500 }), limit])
  } catch (e) {
    console.log('ENGINE BOOT FAILED after ' + ((Date.now() - t0) / 1000).toFixed(1) + ' s: ' + e.message + '\nlast page console:\n  ' + (consoleTail.join('\n  ') || '(none)'))
    throw e
  } finally { clearTimeout(timer) }
  console.log('engine ready in ' + ((Date.now() - t0) / 1000).toFixed(1) + ' s')
  await watchPage(page, consoleTail)
  return page
}

// ---------- stall watchdog (dev-board#2538) ----------
// A page.evaluate that never returns used to surface only as puppeteer's
// "Runtime.callFunctionOn timed out" after protocolTimeout (600 s), with no word on which call hung or why.
// Every executor action has its own budget of at most 180 s (libreofficeExecutorClient ACTION_BUDGET_MS),
// so an evaluate still open well past that means the page itself stopped: its main thread is blocked, or the
// renderer died. The watchdog logs, once per call that runs longer than LOWA_STALL_MS (default 60 s): the call
// (action name and parameters, or function source), how long it has run, whether the page main thread still
// answers, a renderer crash if there is one, and the page's last console lines. It never touches the engine's worker
// targets (a CDP call to em-pthread_2 kills the renderer, see doc-editor.md). It only reports; the call keeps
// running and fails as before. LOWA_STALL_MS=0 turns it off.
export const STALL_MS = Number(process.env.LOWA_STALL_MS || 60000)
const stamp = () => new Date().toISOString().slice(11, 23)
function describeCall(args) {
  const [fn, ...rest] = args
  const src = typeof fn === 'function' ? fn.toString() : String(fn)
  const action = typeof rest[0] === 'string' ? rest[0] : ''
  const body = src.replace(/\s+/g, ' ').slice(0, 120)
  const params = rest.slice(action ? 1 : 0).map((a) => { try { return JSON.stringify(a) } catch { return String(a) } })
    .map((t) => (t && t.length > 80 ? t.slice(0, 80) + '…(' + t.length + ' chars)' : t)).join(', ')
  return (action ? 'action=' + action + ' ' : '') + (params ? 'params=' + params + ' ' : '') + 'fn=' + body
}
const within = (p, ms) => Promise.race([p, new Promise((_, rej) => setTimeout(() => rej(new Error('no answer in ' + ms + ' ms')), ms).unref())])

// Past this the call has outlived every executor budget: a page still blocked then is stuck, not slow.
const STUCK_MS = Math.max(STALL_MS, 200000)
async function mainThreadAnswers(session) {
  try { await within(session.send('Runtime.evaluate', { expression: '1', returnByValue: true }), 5000); return 'yes' }
  catch (e) { return 'no (' + e.message + ')' }
}

/** Track this page's evaluate calls and report the ones that stall (see above). openEditor calls it. */
export async function watchPage(page, consoleTail = []) {
  if (!(STALL_MS > 0) || page.__lowaWatched) return
  page.__lowaWatched = true
  const inflight = new Map()
  let seq = 0
  let session = null
  // No Debugger here: enabling it makes the engine's wasm about 1.6x slower (measured), and it cannot be enabled
  // later on a blocked page, so the stack of a blocked main thread is not available from CDP.
  try { session = await page.createCDPSession() } catch (e) { console.log('[watchdog] no CDP session: ' + e.message) }
  page.on('error', (e) => console.log('[watchdog ' + stamp() + '] renderer crashed: ' + (e && e.message)))
  page.on('close', () => clearInterval(timer))
  const evaluate = page.evaluate.bind(page)
  page.evaluate = (...args) => {
    const id = ++seq
    const c = { args, t0: Date.now(), level: 0 }   // described only if it stalls (params can be whole documents)
    inflight.set(id, c)
    const p = evaluate(...args)
    p.then(() => {}, () => {}).finally(() => {
      inflight.delete(id)
      if (c.level) console.log('[watchdog ' + stamp() + '] stalled call ended after ' + ((Date.now() - c.t0) / 1000).toFixed(1) + ' s: ' + describeCall(c.args).slice(0, 160))
    })
    return p
  }
  let probing = false
  const timer = setInterval(async () => {
    if (probing) return
    const now = Date.now()
    const due = [...inflight.values()].filter((c) => (c.level < 1 && now - c.t0 > STALL_MS) || (c.level < 2 && now - c.t0 > STUCK_MS))
    if (!due.length) return
    probing = true
    try {
      const answers = session ? await mainThreadAnswers(session) : 'unknown (no CDP session)'
      for (const c of due) {
        const secs = ((now - c.t0) / 1000).toFixed(0)
        const stuck = now - c.t0 > STUCK_MS
        c.level = stuck ? 2 : 1
        console.log('[watchdog ' + stamp() + '] page.evaluate ' + (stuck ? 'STUCK' : 'slow') + ', running for ' + secs + ' s (' + inflight.size + ' in flight): ' + describeCall(c.args))
        console.log('[watchdog]   page main thread answers: ' + answers + (answers === 'yes'
          ? ' (the call waits on the engine worker; the executor gives up within its budget)'
          : stuck ? ' (blocked past every executor budget of at most 180 s: the page is stuck, not slow)'
            : ' (a long engine operation can block it for a while)'))
      }
      console.log('[watchdog]   last page console:\n    ' + (consoleTail.slice(-15).join('\n    ') || '(none)'))
    } finally { probing = false }
  }, 5000)
  timer.unref()
}
