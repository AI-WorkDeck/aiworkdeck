// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// LOWA engine benchmark (dev-board#1939): the baseline that engine slimming is
// measured against. Run with Electron, no visible window:
//
//   npx electron scripts/bench-lowa.js            (from desktop/; Linux CI: under xvfb-run)
//
// Measures, per run, in a fresh in-memory session (empty HTTP and code cache):
//   bootMs        loadURL -> window.__loExecutor ready (engine cold boot)
//   openMs        load_document of fixtures/contracts/bench-contract.docx (median of 3)
//   rendererMiB   working set of the engine's renderer process after boot / after open
//                 (app.getAppMetrics, the same source as measure-editor-memory.js)
//   spare*        a second, warmed blank engine next to the document one, as the app's warm
//                 spare (librePool.js): its idle memory, warm_engine time, first open on it;
//                 coldFirstOpenMs = boot + first open on an engine that never loaded a document
//   app*MiB       whole-app working set with one engine vs with the spare as well
// Writes JSON to AWD_BENCH_OUTPUT (default $TMPDIR/awd-lowa-bench.json) and compares the
// medians with lowa-bench-baseline.json for this platform: over the warning ratio prints a
// warning (a ::warning:: annotation on GitHub Actions). It never fails on a slow number;
// it fails only when the engine does not boot or open.
//
// Env: AWD_EDITOR_DIR (default frontend/dist/zetaoffice), AWD_BENCH_RUNS (default 3),
//      AWD_BENCH_OUTPUT, AWD_BENCH_DOCX (other fixture; the baseline then does not apply).
const { app, BrowserWindow, session } = require('electron')
const fs = require('node:fs')
const path = require('node:path')
const os = require('node:os')
const http = require('node:http')

const root = path.resolve(process.env.AWD_EDITOR_DIR || path.join(__dirname, '../../frontend/dist/zetaoffice'))
const docx = path.resolve(process.env.AWD_BENCH_DOCX || path.join(__dirname, '../../fixtures/contracts/bench-contract.docx'))
const output = path.resolve(process.env.AWD_BENCH_OUTPUT || path.join(os.tmpdir(), 'awd-lowa-bench.json'))
const runs = Math.max(1, Number(process.env.AWD_BENCH_RUNS || 3))
const baselineFile = path.join(__dirname, 'lowa-bench-baseline.json')
const platformKey = process.platform + '-' + process.arch

app.setPath('userData', fs.mkdtempSync(path.join(os.tmpdir(), 'awd-bench-')))
app.dock?.hide()
app.on('window-all-closed', () => {})
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms))
const median = xs => { const s = [...xs].sort((a, b) => a - b); return s.length % 2 ? s[(s.length - 1) / 2] : (s[s.length / 2 - 1] + s[s.length / 2]) / 2 }
const mib = kib => Math.round(kib / 1024)

function serve() {
  const encFile = path.join(root, 'lowa/.encodings.json')
  const encodings = fs.existsSync(encFile) ? JSON.parse(fs.readFileSync(encFile, 'utf8')) : {}
  const types = { '.html': 'text/html', '.js': 'application/javascript', '.wasm': 'application/wasm', '.css': 'text/css', '.json': 'application/json' }
  const server = http.createServer((req, res) => {
    const urlPath = decodeURIComponent(new URL(req.url, 'http://localhost').pathname)
    const file = path.resolve(root, '.' + (urlPath === '/' ? '/editor.html' : urlPath))
    if (!file.startsWith(root + path.sep) || !fs.existsSync(file) || !fs.statSync(file).isFile()) { res.writeHead(404); res.end(); return }
    const headers = { 'Cross-Origin-Opener-Policy': 'same-origin', 'Cross-Origin-Embedder-Policy': 'require-corp', 'Content-Type': types[path.extname(file)] || 'application/octet-stream' }
    if (urlPath.startsWith('/lowa/') && encodings[path.basename(file)]) headers['Content-Encoding'] = encodings[path.basename(file)]
    res.writeHead(200, headers)
    fs.createReadStream(file).pipe(res)
  })
  return new Promise(resolve => server.listen(0, '127.0.0.1', () => resolve(server)))
}

const rendererKiB = pid => app.getAppMetrics().find(p => p.pid === pid)?.memory.workingSetSize ?? null

const totalKiB = () => app.getAppMetrics().reduce((n, p) => n + p.memory.workingSetSize, 0)

/** A hidden window in a fresh in-memory session, booted to a ready engine. */
async function bootEngine(origin, tag) {
  const win = new BrowserWindow({ show: false, width: 1280, height: 850,
    webPreferences: { backgroundThrottling: false, session: session.fromPartition('bench-' + tag + '-' + Date.now()) } })
  let gone = null
  win.webContents.on('render-process-gone', (_e, d) => { gone = d; console.error('engine renderer gone: ' + JSON.stringify(d)) })
  win.webContents.on('console-message', (e) => { if (e.level === 'error' || e.level === 'warning') console.error('[page] ' + e.message) })
  const t0 = performance.now()
  await win.loadURL(origin + '/editor.html?verify=1&lowa=/lowa/')
  const deadline = Date.now() + 240000
  const ready = () => win.webContents.executeJavaScript('!!window.__loExecutor').catch(e => { if (gone) throw e; return false })
  while (!(await ready())) {
    if (Date.now() > deadline) { win.destroy(); throw new Error('LOWA did not become ready in 240 seconds') }
    await sleep(50)
  }
  return { win, bootMs: Math.round(performance.now() - t0), pid: win.webContents.getOSProcessId() }
}

async function command(win, action, payload) {
  const r = await win.webContents.executeJavaScript(`(async () => {
    const t = performance.now();
    const r = await window.__loExecutor.executeCommand(${JSON.stringify(action)}, ${payload});
    return { ok: r.success === true, ms: performance.now() - t, error: r.error || r.message };
  })()`)
  if (!r.ok) throw new Error(action + ' failed: ' + r.error)
  return Math.round(r.ms)
}

// One run. Document engine: boot, open the fixture 3 times (opens[0] is the first open on an
// engine that never loaded a document = what a cold-booted editor pays). Then, with that engine
// still open, a spare as the app keeps it (librePool.js): boot, warm_engine, idle; its memory is
// the cost of keeping a spare, and its first open is what opening a document on a warm spare costs.
async function oneRun(origin, i, bytes) {
  const load = `{ name: ${JSON.stringify(path.basename(docx))}, bytes: ${JSON.stringify(Array.from(bytes))} }`
  const doc = await bootEngine(origin, 'doc-' + i)
  let spare = null
  try {
    await sleep(3000)
    const bootKiB = rendererKiB(doc.pid)
    const opens = []
    for (let k = 0; k < 3; k++) opens.push(await command(doc.win, 'load_document', load))
    await sleep(3000)
    const openKiB = rendererKiB(doc.pid)
    const oneEngineKiB = totalKiB()
    spare = await bootEngine(origin, 'spare-' + i)
    const warmMs = await command(spare.win, 'warm_engine', '{}')
    await sleep(3000)
    const spareKiB = rendererKiB(spare.pid)
    const withSpareKiB = totalKiB()
    const spareOpenMs = await command(spare.win, 'load_document', load)
    const row = { bootMs: doc.bootMs, openMs: median(opens), opens, rendererBootMiB: mib(bootKiB), rendererOpenMiB: mib(openKiB),
      coldFirstOpenMs: doc.bootMs + opens[0], spareBootMs: spare.bootMs, warmMs, spareFirstOpenMs: spareOpenMs,
      spareIdleMiB: mib(spareKiB), appOneEngineMiB: mib(oneEngineKiB), appWithSpareMiB: mib(withSpareKiB) }
    console.log(JSON.stringify({ run: i + 1, ...row }))
    return row
  } finally {
    doc.win.destroy()
    if (spare) spare.win.destroy()
  }
}

app.whenReady().then(async () => {
  for (const f of [path.join(root, 'editor.html'), path.join(root, 'lowa/soffice.js'), docx]) {
    if (!fs.existsSync(f)) throw new Error('Missing: ' + f)
  }
  const bytes = fs.readFileSync(docx)
  const server = await serve()
  const origin = 'http://127.0.0.1:' + server.address().port
  const rows = []
  try {
    for (let i = 0; i < runs; i++) rows.push(await oneRun(origin, i, bytes))
  } finally { server.close() }
  const pick = k => median(rows.map(r => r[k]))
  const report = {
    schema: 1, date: new Date().toISOString(), platform: platformKey, electron: process.versions.electron,
    cpus: os.cpus().length, cpuModel: os.cpus()[0]?.model, totalMemMiB: Math.round(os.totalmem() / 1048576), loadavg: os.loadavg(),
    engine: fs.statSync(path.join(root, 'lowa/soffice.wasm'), { throwIfNoEntry: false })?.size ?? null,
    fixture: path.basename(docx), runs: rows,
    median: Object.fromEntries(Object.keys(rows[0]).filter(k => k !== 'opens').map(k => [k, pick(k)])),
  }
  const baseline = JSON.parse(fs.readFileSync(baselineFile, 'utf8'))
  const base = process.env.AWD_BENCH_DOCX ? null : baseline.platforms[platformKey]
  report.warnings = []
  if (base) {
    for (const [k, v] of Object.entries(report.median)) {
      if (base[k] && v > base[k] * baseline.warnRatio) report.warnings.push(`${k} ${v} is over ${baseline.warnRatio}x the ${platformKey} baseline ${base[k]}`)
    }
  } else report.warnings.push('no baseline for ' + platformKey + (process.env.AWD_BENCH_DOCX ? ' with a custom fixture' : ''))
  fs.writeFileSync(output, JSON.stringify(report, null, 2) + '\n')
  console.log('median ' + JSON.stringify(report.median))
  for (const w of report.warnings) console.log((process.env.GITHUB_ACTIONS ? '::warning title=LOWA bench::' : 'WARNING ') + w)
  console.log('Report: ' + output)
}).catch(error => {
  console.error(error)
  process.exitCode = 1
}).finally(() => app.exit(process.exitCode || 0))
