// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// dev-board#2545：load_document 永远不回（引擎偶发挂住）时，用户看到什么、有没有出路。
//
// 真宿主：uni H5 构建真实的 LibreOfficeEditor.vue（同 no-webgl.mjs），iframe 里是真实的 editor.html 与引擎。
// 挂住的办法：页面上预先注入一段脚本，客体页收到「卡住的…」文件的 load_document 时记下 reqId，宿主窗口
// 在捕获阶段吞掉这条 reqId 的结果（引擎其实把文档装好了，只是回包永远到不了宿主）。
//
// 两段：
//   P. 一直挂住（Word / Excel / PPT 各一）：观察 30 s、2 min（Word 再加 5 min）时屏幕上的说明与按钮；
//      断言最晚 2 min 时有可点的出路，点了只重启这一个编辑器。Word、Excel 有只读预览（加载卡片藏着），
//      改动前这两种一个按钮都没有 → 红。
//   T. 两份文档：B 正常打开、有未保存的修改（服务端拒收上传）；A（>1 MB，装载预算 90 s）第一次装载挂住。
//      30 s 后预览条出现「重新加载」，点它：A 重启并打开，B 的引擎没有被动过、修改还在、仍是未保存；
//      全程没有任何写 A 的请求（磁盘上的文件不动）。
//   E. 第一次打开时引擎没了（存基准把它弄坏 / 页面没了，dev-board#3203）：这仍是平常的打开，载入期间打的字按次序
//      写进去，不提示丢字，也不要求先点一下。对照：打开过以后再崩，载入期间打的字不写，提示里列出来。
//
// 用法：npm run build:zetaoffice 之后
//   LOWA_ENGINE_DIR=<引擎目录> node tests/lowa-e2e/load-hang.mjs
//   LOAD_HANG_ONLY=P|T|E 只跑一段，LOAD_HANG_KINDS=docx,pptx 只跑这几种；LOAD_HANG_LONG=0 不等 5 min 那一格；LOAD_HANG_BLOCK_MS=<ms> 另跑一段
//   「客体页主线程被占满」的观察（同源 iframe 与宿主同一主线程，宿主一起冻住；只记录，不断言）。
import assert from 'node:assert/strict'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import http from 'node:http'
import crypto from 'node:crypto'
import { spawn } from 'node:child_process'
import { pathToFileURL } from 'node:url'
import JSZip from 'jszip'
import { preflight, loadPuppeteer, launchBrowser, distDir, engineDir, here, findSafeFile } from './_boot.mjs'

const frontend = path.resolve(here, '../..')
const out = process.env.LOAD_HANG_OUT || fs.mkdtempSync(path.join(os.tmpdir(), 'awd-load-hang-'))
fs.mkdirSync(out, { recursive: true })
const PORT = Number(process.env.LOAD_HANG_PORT || 8943)
const ORIGIN = 'http://127.0.0.1:' + PORT
const ONLY = process.env.LOAD_HANG_ONLY || ''
const LONG = process.env.LOAD_HANG_LONG !== '0'
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))

let failures = 0
async function step(name, fn) {
  try { await fn(); console.log('PASS ' + name) } catch (e) { failures++; console.log('FAIL ' + name + '\n  ' + (e && e.message || e).toString().split('\n').slice(0, 40).join('\n  ')) }
}

preflight()

// ---------- 1. 真宿主组件的 uni H5 构建 ----------
// services/api.js imports ../../../shared/…（仓库根的 shared/）：工作区放在一个同样有 shared/ 的父目录下
// realpath：macOS 的 /var 是 /private/var 的链接，uni 按绝对路径认 main.js，路径不一致就不注入挂载
const harnessRoot = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'awd-load-hang-harness-')))
fs.symlinkSync(path.resolve(frontend, '../shared'), path.join(harnessRoot, 'shared'), 'dir')
const workspace = path.join(harnessRoot, 'ws')
const source = path.join(workspace, 'src'), dist = process.env.LOAD_HANG_SKIP_BUILD || path.join(workspace, 'dist')
fs.mkdirSync(path.join(source, 'pages/host'), { recursive: true })
fs.symlinkSync(path.join(frontend, 'node_modules'), path.join(workspace, 'node_modules'), 'dir')
for (const dir of ['components', 'composables', 'config', 'i18n', 'locales', 'services', 'static', 'styles', 'utils', 'zetaoffice']) {
  fs.symlinkSync(path.join(frontend, 'src', dir), path.join(source, dir), 'dir')
}
// 组件链路里有几处 import 落在 src/pages/ 下（如 project-overview/agentPdfExport.js）：各子目录照链过来，不进 pages.json
for (const dir of fs.readdirSync(path.join(frontend, 'src/pages'))) fs.symlinkSync(path.join(frontend, 'src/pages', dir), path.join(source, 'pages', dir), 'dir')
fs.copyFileSync(path.join(frontend, 'src/uni.scss'), path.join(source, 'uni.scss'))
fs.copyFileSync(path.join(frontend, 'package.json'), path.join(workspace, 'package.json'))
fs.writeFileSync(path.join(workspace, 'index.html'), '<!doctype html><html><head><meta charset="UTF-8"><meta name="viewport" content="width=device-width, initial-scale=1.0"></head><body><div id="app"></div><script type="module" src="/src/main.js"></script></body></html>')
fs.writeFileSync(path.join(source, 'pages.json'), JSON.stringify({ pages: [{ path: 'pages/host/index', style: { navigationStyle: 'custom' } }], globalStyle: { navigationStyle: 'custom', rpxCalcMaxDeviceWidth: 0 } }))
fs.writeFileSync(path.join(source, 'manifest.json'), JSON.stringify({ name: 'Load hang QA', appid: '__UNI__LOAD_HANG_QA', versionName: '1.0.0', h5: { router: { mode: 'hash' } } }))
const appSource = fs.readFileSync(path.join(frontend, 'src/App.vue'), 'utf8')
fs.writeFileSync(path.join(source, 'App.vue'), '<script>export default {}</script>\n' + appSource.slice(appSource.indexOf('<style')))
// main.js 保持 uni 能识别的最简形态（它在 main.js 末尾注入挂载）；语言、主题放进单独模块。
fs.writeFileSync(path.join(source, 'harness-setup.js'), `import { createI18n } from 'vue-i18n'
const modules = import.meta.glob('./locales/*/editor.js', { eager: true })
const messages = {}
for (const [p, m] of Object.entries(modules)) { const loc = p.split('/')[2]; messages[loc] = { editor: m.default || m } }
const q = new URLSearchParams(location.search)
const locale = q.get('locale') || 'zh-CN'
document.documentElement.setAttribute('data-theme', q.get('theme') === 'dark' ? 'dark' : 'light')
document.documentElement.lang = locale
document.documentElement.dir = locale === 'ar-SA' ? 'rtl' : 'ltr'
// 应用自己的 i18n 模块加载时会按存储里的界面语言重设 lang/dir：之后再按本次的语言落一遍
setTimeout(() => { document.documentElement.lang = locale; document.documentElement.dir = locale === 'ar-SA' ? 'rtl' : 'ltr' }, 0)
export const i18n = createI18n({ legacy: true, locale, fallbackLocale: ['en-US', 'zh-CN'], messages, missingWarn: false, fallbackWarn: false })
`)
fs.writeFileSync(path.join(source, 'main.js'), "import { createSSRApp } from 'vue'; import App from './App.vue'; import { i18n } from './harness-setup.js'; import PendingRevisionBar from './components/PendingRevisionBar.vue'; import EditorNoticeRow from './components/EditorNoticeRow.vue'; export function createApp(){const app=createSSRApp(App);app.use(i18n);app.component('PendingRevisionBar',PendingRevisionBar);app.component('EditorNoticeRow',EditorNoticeRow);return {app};}")
fs.writeFileSync(path.join(source, 'pages/host/index.vue'), `<template>
<view class="qa-host">
  <view class="qa-pane"><LibreOfficeEditor ref="a" :file="a" :project-id="1" :can-write="true" :active="true" /></view>
  <view v-if="b" class="qa-pane"><LibreOfficeEditor ref="b" :file="b" :project-id="1" :can-write="true" :active="true" /></view>
</view>
</template>
<script>
import LibreOfficeEditor from '@/components/LibreOfficeEditor.vue'
const q = new URLSearchParams(location.search)
const NAMES = { docx: '卡住的合同.docx', xlsx: '卡住的付款计划.xlsx', pptx: '卡住的汇报.pptx' }
export default {
  components: { LibreOfficeEditor },
  data() {
    const kind = q.get('kind') || 'docx'
    return {
      a: { id: Number(q.get('aid') || 1), name: NAMES[kind], fileType: kind, fileSize: Number(q.get('asize') || 1) },
      b: q.get('two') ? { id: 9, name: '另一份草稿.docx', fileType: 'docx', fileSize: Number(q.get('bsize') || 1) } : null,
    }
  },
  mounted() { window.__eds = this.$refs },
}
</script>
<style>
.qa-host { position: absolute; inset: 0; display: flex; flex-direction: row; background: var(--awd-bg); }
.qa-pane { position: relative; flex: 1; min-width: 0; display: flex; flex-direction: column; }
.qa-pane > * { flex: 1; min-height: 0; }
</style>
`)
fs.writeFileSync(path.join(workspace, 'vite.config.mjs'), `import uni from '@dcloudio/vite-plugin-uni';const at=${JSON.stringify(pathToFileURL(path.resolve(frontend, '../brand/tools/vite-plugin-brand.mjs')).href)};const brand=(await import(at)).default;export default {root:${JSON.stringify(workspace)},base:'./',plugins:[brand(),uni.default?uni.default():uni()],build:{outDir:${JSON.stringify(dist)},emptyOutDir:true}}`)
console.log('host build: ' + dist)
if (!process.env.LOAD_HANG_SKIP_BUILD) {
const buildLog = []
const build = spawn(process.execPath, [path.join(frontend, 'node_modules/@dcloudio/vite-plugin-uni/bin/uni.js'), 'build', '-p', 'h5', '--config', path.join(workspace, 'vite.config.mjs')],
  { cwd: workspace, env: { ...process.env, VITE_API_BASE_URL: ORIGIN, UNI_INPUT_DIR: source, UNI_OUTPUT_DIR: dist, UNI_PLATFORM: 'h5' }, stdio: ['ignore', 'pipe', 'pipe'] })
build.stdout.on('data', (b) => buildLog.push(b.toString())); build.stderr.on('data', (b) => buildLog.push(b.toString()))
const buildCode = await new Promise((r, j) => { build.on('exit', r); build.on('error', j) })
fs.writeFileSync(path.join(out, 'harness-build.log'), buildLog.join(''))
assert.equal(buildCode, 0, 'uni H5 build of the host failed, see ' + path.join(out, 'harness-build.log'))
// node_modules 链在工作区外，uni 给动态 import 的依赖块（docx-preview）起名 '..-node_modules-…'，产物里的
// import 写成了裸模块名。只在这个 harness 里出现（正式构建的 node_modules 在根目录下）：补一张 import map。
const odd = fs.readdirSync(path.join(dist, 'assets')).filter((n) => n.startsWith('..-'))
if (odd.length) {
  const map = JSON.stringify({ imports: Object.fromEntries(odd.map((n) => [n, './assets/' + n])) })
  const indexHtml = path.join(dist, 'index.html')
  fs.writeFileSync(indexHtml, fs.readFileSync(indexHtml, 'utf8').replace('<head>', '<head><script type="importmap">' + map + '</script>'))
}
}


// ---------- 2. 夹具 ----------
async function xlsx() {
  const zip = new JSZip(), ns = 'http://schemas.openxmlformats.org/spreadsheetml/2006/main', rel = 'http://schemas.openxmlformats.org/officeDocument/2006/relationships'
  zip.file('[Content_Types].xml', '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/><Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/></Types>')
  zip.file('_rels/.rels', `<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="${rel}/officeDocument" Target="xl/workbook.xml"/></Relationships>`)
  zip.file('xl/workbook.xml', `<workbook xmlns="${ns}" xmlns:r="${rel}"><sheets><sheet name="付款计划" sheetId="1" r:id="rId1"/></sheets></workbook>`)
  zip.file('xl/_rels/workbook.xml.rels', `<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="${rel}/worksheet" Target="worksheets/sheet1.xml"/></Relationships>`)
  const rows = [['期次', '金额', '日期'], ['首付款', '120000', '2027-01-15'], ['进度款', '240000', '2027-04-30'], ['尾款', '40000', '2027-09-30']]
  zip.file('xl/worksheets/sheet1.xml', `<worksheet xmlns="${ns}"><sheetData>${rows.map((r, i) => `<row r="${i + 1}">${r.map((v, j) => `<c r="${'ABC'[j]}${i + 1}" t="inlineStr"><is><t>${v}</t></is></c>`).join('')}</row>`).join('')}</sheetData></worksheet>`)
  return Buffer.from(await zip.generateAsync({ type: 'uint8array' }))
}
// > 1 MB 的 Word（装载预算 90 s，「卡住」的 30 s 判据先于自动重启到来）：塞一个不被引用的随机字节部件
async function paddedDocx() {
  const zip = await JSZip.loadAsync(fs.readFileSync(path.join(here, 'fixtures/flexmark-table.docx')))
  zip.file('word/media/pad.bin', crypto.randomBytes(1300 * 1024), { compression: 'STORE' })
  return Buffer.from(await zip.generateAsync({ type: 'uint8array', compression: 'DEFLATE' }))
}
const FIXTURES = {
  1: fs.readFileSync(path.join(here, 'fixtures/flexmark-table.docx')),
  2: await xlsx(),
  3: fs.readFileSync(path.join(here, 'fixtures/impress-smoke.pptx')),
  4: await paddedDocx(),
  9: fs.readFileSync(path.join(here, 'fixtures/flexmark-table.docx')),
}
assert.ok(FIXTURES[4].length > 1024 * 1024)

// ---------- 3. 服务 ----------
const MIME = { '.html': 'text/html; charset=utf-8', '.js': 'text/javascript', '.mjs': 'text/javascript', '.css': 'text/css', '.json': 'application/json', '.wasm': 'application/wasm', '.png': 'image/png', '.svg': 'image/svg+xml', '.ttf': 'font/ttf', '.otf': 'font/otf', '.ttc': 'font/collection', '.woff2': 'font/woff2' }
const encPath = path.join(engineDir, '.encodings.json')
const encodings = fs.existsSync(encPath) ? JSON.parse(fs.readFileSync(encPath, 'utf8')) : {}
const requests = []
const server = http.createServer((req, res) => {
  const urlPath = decodeURIComponent(req.url.split('?')[0])
  requests.push({ method: req.method, path: urlPath })
  res.setHeader('Cross-Origin-Opener-Policy', 'same-origin')
  res.setHeader('Cross-Origin-Embedder-Policy', 'require-corp')
  res.setHeader('Cache-Control', 'no-store')
  const dl = urlPath.match(/^\/api\/files\/(\d+)\/download$/)
  if (dl && FIXTURES[dl[1]]) { res.writeHead(200, { 'Content-Type': 'application/octet-stream', 'Content-Length': FIXTURES[dl[1]].length }); res.end(FIXTURES[dl[1]]); return }
  if (urlPath === '/api/desktop/startup-health') { res.writeHead(404); res.end(); return }
  // B 的保存一律拒收：它的修改只在编辑器里（未保存），重启 A 不能把它弄丢
  if (req.method !== 'GET' && /^\/api\/files\/9\//.test(urlPath)) { res.writeHead(500, { 'Content-Type': 'application/json' }); res.end('{"code":500,"success":false,"message":"held for test"}'); return }
  if (urlPath.startsWith('/api/')) { res.writeHead(200, { 'Content-Type': 'application/json' }); res.end('{"code":200,"success":true,"data":null}'); return }
  let fp = null, fromEngine = false
  if (urlPath.startsWith('/zetaoffice/lowa/')) { fromEngine = true; fp = findSafeFile(engineDir, urlPath.slice('/zetaoffice/lowa/'.length)) }
  else if (urlPath.startsWith('/zetaoffice/')) fp = findSafeFile(distDir, urlPath.slice('/zetaoffice/'.length) || 'editor.html')
  else fp = findSafeFile(dist, urlPath === '/' ? 'index.html' : urlPath.slice(1))
  if (!fp) { res.writeHead(404); res.end(); return }
  const headers = { 'Content-Type': MIME[path.extname(fp)] || 'application/octet-stream' }
  if (fromEngine && encodings[path.basename(fp)]) headers['Content-Encoding'] = encodings[path.basename(fp)]
  res.writeHead(200, headers)
  res.end(req.method === 'HEAD' ? undefined : fs.readFileSync(fp))
})
await new Promise((r) => server.listen(PORT, '127.0.0.1', r))
const writesTo = (id) => requests.filter((r) => r.method !== 'GET' && r.method !== 'HEAD' && (r.path.includes('/files/' + id + '/') || r.path.includes('/files/' + id + '?') || r.path.endsWith('/files/' + id)))

// ---------- 4. 挂住 load_document 的回包 ----------
// 在每个 frame 文档最前面执行。客体页（iframe）里：「卡住的…」文件的 load_document 记下 (窗口, reqId)；
// 宿主窗口：捕获阶段吞掉这一对的 result，宿主的 relay 永远等不到它。hangMax 只挂前几次（T 段 = 1）。
function hangHook() {
  if (window === window.top) {
    const q = new URLSearchParams(location.search)
    window.__hangMax = q.has('hangMax') ? Number(q.get('hangMax')) : Infinity
    window.__hangBlockMs = Number(q.get('blockMs') || 0)
    window.__hangCount = 0
    window.__breakOnce = q.has('breakCheck') // the first open-time check answers as if the export had trapped
    window.__breakKey = null
    window.__dropKeys = []
    window.__dropped = 0
    window.addEventListener('message', (e) => {
      const m = e.data
      if (!m || m.__lo !== 'lo-relay' || m.type !== 'result') return
      const bk = window.__breakKey
      if (bk && bk.win === e.source && bk.reqId === m.reqId) { delete m.result.baselineBytes; m.result.baselineError = 'unreachable'; bk.done = true }
      if (window.__dropKeys.some((k) => k.win === e.source && k.reqId === m.reqId)) { window.__dropped++; e.stopImmediatePropagation() }
    }, true)
    return
  }
  window.addEventListener('message', (e) => {
    const m = e.data
    if (!m || m.__lo !== 'lo-relay' || m.type !== 'exec' || m.action !== 'load_document') return
    if (!/^卡住的/.test((m.params && m.params.name) || '')) return
    const top = window.top
    top.__hangCount++
    if (top.__breakOnce && m.params.baseline) { top.__breakOnce = false; top.__breakKey = { win: window, reqId: m.reqId } }
    if (top.__hangCount > top.__hangMax) return
    top.__dropKeys.push({ win: window, reqId: m.reqId })
    if (top.__hangBlockMs) setTimeout(() => { const t = Date.now(); while (Date.now() - t < top.__hangBlockMs) { /* 占满主线程 */ } }, 0)
  }, true)
}

// 屏幕上这个编辑器显示的说明与按钮
function snapshot(which) {
  const vm = window.__eds && window.__eds[which]
  if (!vm) return null
  const root = vm.$el
  const vis = (el) => { if (!el || el.offsetParent === null) return false; const s = getComputedStyle(el); return s.visibility !== 'hidden' && s.display !== 'none' && Number(s.opacity) > 0 }
  const texts = (sel) => [...root.querySelectorAll(sel)].filter(vis).map((e) => e.innerText.trim()).filter(Boolean)
  return {
    statusKey: vm.statusKey, ready: vm.ready, stuck: vm.stuck, previewReady: vm.previewReady, dirty: vm.dirty, docLoadFailed: vm.docLoadFailed,
    overlay: vis(root.querySelector('.libre-loading')),
    strip: texts('.libre-preview-strip .libre-strip-text'),
    card: texts('.libre-loading-card .libre-loading-stage, .libre-loading-card .libre-loading-error, .libre-loading-card .libre-loading-dl, .libre-loading-card .libre-loading-hint'),
    buttons: texts('.libre-loading-retry'),
    hung: window.__hangCount, dropped: window.__dropped,
  }
}
const fmt = (s) => s ? `status=${s.statusKey} ready=${s.ready} stuck=${s.stuck} preview=${s.previewReady} overlay=${s.overlay}\n    strip=${JSON.stringify(s.strip)}\n    card=${JSON.stringify(s.card)}\n    buttons=${JSON.stringify(s.buttons)} hung=${s.hung} dropped=${s.dropped}` : 'null'

async function openHost(browser, query) {
  const page = await browser.newPage()
  await page.setViewport({ width: 1400, height: 760, deviceScaleFactor: 1 })
  const errors = [], logs = []
  page.on('pageerror', (e) => errors.push(e.message))
  page.on('console', (m) => { const t = m.text(); if (/\[libre-editor\]/.test(t)) logs.push(t.slice(0, 400)) })
  await page.evaluateOnNewDocument(hangHook)
  const t0 = Date.now()
  await page.goto(`${ORIGIN}/?${query}#/pages/host/index`, { waitUntil: 'domcontentloaded' })
  await page.waitForFunction(() => window.__eds && window.__eds.a, { timeout: 60000 })
  return { page, errors, logs, t0 }
}
async function waitFor(page, fn, arg, timeout, what) {
  try { await page.waitForFunction(fn, { timeout, polling: 500 }, arg) }
  catch (e) { throw new Error('timed out waiting for ' + what + ': ' + fmt(await page.evaluate(snapshot, 'a').catch(() => null))) }
}
async function clickButton(page, which, selector) {
  const ok = await page.evaluate((w, sel) => {
    // 打不开的卡片上「下载原文件」在前、重启在最后：点最后一个可见的
    const el = [...window.__eds[w].$el.querySelectorAll(sel)].filter((x) => x.offsetParent !== null).pop()
    if (!el) return false
    el.click(); return true
  }, which, selector)
  assert.ok(ok, 'no visible ' + selector)
}

const browser = await launchBrowser(await loadPuppeteer())
try {
  if (!ONLY || ONLY === 'P') {
    const kinds = [{ kind: 'docx', id: 1, long: LONG }, { kind: 'xlsx', id: 2 }, { kind: 'pptx', id: 3 }]
    for (const k of kinds.filter((x) => !process.env.LOAD_HANG_KINDS || process.env.LOAD_HANG_KINDS.split(',').includes(x.kind))) {
      await step(`P. ${k.kind}: load_document never answers -> a visible way out by 2 min, only this editor restarts`, async () => {
        requests.length = 0
        const { page, errors, logs, t0 } = await openHost(browser, `kind=${k.kind}&aid=${k.id}&asize=${FIXTURES[k.id].length}`)
        const marks = k.long ? [30, 120, 300] : [30, 120]
        const seen = {}
        for (const s of marks) {
          await sleep(Math.max(0, t0 + s * 1000 - Date.now()))
          seen[s] = await page.evaluate(snapshot, 'a')
          console.log(`  [${k.kind} ${s}s] ${fmt(seen[s])}`)
          await page.screenshot({ path: path.join(out, `P-${k.kind}-${s}s.png`) })
        }
        const at2 = seen[120]
        assert.ok(at2.hung >= 1 && at2.dropped >= 1, 'the hook really held a load_document reply')
        assert.equal(at2.ready && at2.statusKey !== 'docOpenFailed', false, 'the document never became editable')
        assert.ok(at2.buttons.length > 0, 'at 2 min the user sees a button to get out: ' + fmt(at2))
        // 点它：只重建这一个编辑器（新 iframe），不写文件
        await page.evaluate(() => { window.__prevA = window.__eds.a.webviewEl })
        await clickButton(page, 'a', '.libre-loading-retry')
        await waitFor(page, () => window.__eds.a.webviewEl && window.__eds.a.webviewEl !== window.__prevA && window.__eds.a.statusKey !== 'docOpenFailed', null, 10000, 'engine restart after click')
        assert.deepEqual(writesTo(k.id), [], 'no write to the stuck file')
        assert.ok(logs.some((l) => /doc-load-(stalled|failed)/.test(l)), 'one log line about the stall/failure: ' + logs.join(' | '))
        assert.deepEqual(errors, [])
        await page.close()
      })
    }
  }

  if (!ONLY || ONLY === 'T') {
    await step('T. two documents: Reload on the stuck one keeps the other one\'s unsaved edits and never writes the stuck file', async () => {
      requests.length = 0
      const MARK = '未保存的修改' + Date.now()
      const { page, errors, logs, t0 } = await openHost(browser, `kind=docx&aid=4&asize=${FIXTURES[4].length}&two=1&bsize=${FIXTURES[9].length}&hangMax=1`)
      await waitFor(page, () => window.__eds.b && window.__eds.b.ready && !window.__eds.b.docLoadFailed && window.__eds.b.chromeInitialized, null, 240000, 'document B ready')
      const bFrame = await page.evaluate(() => { window.__bFrame = window.__eds.b.webviewEl; return true })
      assert.ok(bFrame)
      const ins = await page.evaluate((mark) => window.__eds.b.executor.executeCommand('insert_at_cursor', { text: mark }), MARK)
      assert.ok(ins && ins.success, 'edit B: ' + JSON.stringify(ins))
      await waitFor(page, () => window.__eds.b.dirty === true, null, 15000, 'B dirty')
      // A：预览出来、装载挂住；30 s 无进展后预览条给出「重新加载」
      await waitFor(page, () => window.__hangCount >= 1, null, 240000, 'A load_document issued')
      const tLoad = Date.now()
      await waitFor(page, () => { const r = window.__eds.a.$el.querySelector('.libre-strip-reload'); return !!r && r.offsetParent !== null }, null, 60000, 'Reload button on the preview strip of A')
      const stalled = await page.evaluate(snapshot, 'a')
      console.log(`  [T stall ${Math.round((Date.now() - tLoad) / 1000)}s after load_document] ${fmt(stalled)}`)
      await page.screenshot({ path: path.join(out, 'T-stalled.png') })
      assert.equal(stalled.previewReady, true, 'A shows the read-only preview while stuck')
      assert.equal(stalled.statusKey !== 'ready', true)
      await sleep(4000) // 过了自动保存的空闲门：B 的保存被服务端拒收，修改仍只在编辑器里
      const bBefore = await page.evaluate(snapshot, 'b')
      await clickButton(page, 'a', '.libre-strip-reload')
      await waitFor(page, () => window.__eds.a.ready && !window.__eds.a.docLoadFailed && window.__eds.a.statusKey === 'ready', null, 240000, 'A opened after Reload')
      await sleep(3000)
      const a = await page.evaluate(snapshot, 'a')
      const b = await page.evaluate(snapshot, 'b')
      console.log(`  [T after reload] A: ${fmt(a)}\n  B before: ${fmt(bBefore)}\n  B after: ${fmt(b)}`)
      await page.screenshot({ path: path.join(out, 'T-after-reload.png') })
      assert.equal(a.overlay, false, 'A is editable, no loading panel')
      const sameB = await page.evaluate(() => window.__eds.b.webviewEl === window.__bFrame)
      assert.equal(sameB, true, 'B kept its own engine (iframe not rebuilt)')
      const text = await page.evaluate(() => window.__eds.b.executor.executeCommand('get_document_text', {}))
      assert.ok(JSON.stringify(text).includes(MARK), 'B still contains its unsaved edit')
      assert.equal(b.dirty, true, 'B is still unsaved (nothing forced a save of it)')
      assert.deepEqual(writesTo(4), [], 'no write to the stuck file A: ' + JSON.stringify(writesTo(4)))
      assert.ok(logs.some((l) => /doc-load-stalled/.test(l)) && logs.some((l) => /doc-load-reload/.test(l)), 'stall + reload log lines: ' + logs.join(' | '))
      assert.deepEqual(errors, [])
      await page.close()
    })
  }

  if (!ONLY || ONLY === 'E') {
    const opened = () => { const v = window.__eds.a; return v.ready && !v.docLoadFailed && v.statusKey === 'ready' && v.chromeInitialized && !v.memoryRenewing }
    const textOf = (page) => page.evaluate(async () => JSON.stringify(await window.__eds.a.executor.executeCommand('get_document_text', {})))
    const held = (page) => page.evaluate(() => { const v = window.__eds.a, h = v._inputHandoff; return JSON.stringify({ pending: h.pendingCount(), ...h.getState(), focus: document.hasFocus(), at: document.activeElement?.tagName, status: v.statusKey, inputError: v.inputError }) })
    const count = (text, part) => text.split(part).length - 1
    for (const how of ['check', 'page gone']) {
      await step(`E. the engine is lost while the file opens for the first time (${how}): what was typed is written, in order`, async () => {
        const { page, errors, logs } = await openHost(browser, `kind=docx&aid=1&asize=${FIXTURES[1].length}&hangMax=0${how === 'check' ? '&breakCheck=1' : ''}`)
        await page.evaluate(() => { window.__firstFrame = window.__eds.a.webviewEl })
        await page.keyboard.type('qzab', { delay: 40 })
        console.log('  [E] held after the first keys: ' + await held(page))
        await waitFor(page, () => window.__hangCount >= 1, null, 240000, 'first load_document')
        if (how === 'page gone') await page.evaluate(() => { window.__eds.a.onGuestProcessGone('crashed') })
        await page.waitForFunction(() => { const f = window.__eds.a.webviewEl; return f && window.__firstFrame && f !== window.__firstFrame }, { timeout: 60000, polling: 20 })
        assert.equal(await page.evaluate(() => window.__eds.a.ready), false, 'still opening when the rest is typed')
        await page.keyboard.type('cdqz', { delay: 40 })
        console.log('  [E] held after the second keys: ' + await held(page))
        await waitFor(page, opened, null, 240000, 'A opened')
        await page.waitForFunction(() => window.__eds.a._inputHandoff.pendingCount() === 0, { timeout: 30000 })
        await sleep(3000)
        const text = await textOf(page)
        const seen = await page.evaluate(() => { const v = window.__eds.a; return { notice: v.engineNoticeText || '', click: !!v.clickToType, dropped: v.engineDroppedText || '' } })
        await page.screenshot({ path: path.join(out, `E-${how.replace(' ', '-')}.png`) })
        console.log(`  [E ${how}] typed text found ${count(text, 'qzabcdqz')}x, ${JSON.stringify(seen)}`)
        if (how === 'check') assert.ok(await page.evaluate(() => window.__breakKey?.done === true), 'the open-time check was broken once')
        assert.equal(count(text, 'qzabcdqz'), 1, 'typed text is in the document once: ' + text.slice(0, 300))
        assert.equal(count(text, 'qz'), 2, 'nothing of it anywhere else')
        assert.equal(seen.click, false, 'no click asked for')
        assert.equal(seen.dropped, '', 'nothing reported as not written')
        assert.deepEqual(errors, [], logs.join(' | '))
        await page.close()
      })
    }
    await step('E. control: lost after the document was shown, what is typed while it reloads is not written and is named', async () => {
      const { page, errors } = await openHost(browser, `kind=docx&aid=1&asize=${FIXTURES[1].length}&hangMax=0`)
      await waitFor(page, opened, null, 240000, 'A opened')
      await sleep(3000)
      await page.evaluate(() => { window.__firstFrame = window.__eds.a.webviewEl; window.__eds.a.onGuestProcessGone('crashed') })
      await page.waitForFunction(() => window.__eds.a.webviewEl && window.__eds.a.webviewEl !== window.__firstFrame, { timeout: 60000, polling: 20 })
      await page.keyboard.type('qzabcdqz', { delay: 40 })
      console.log('  [E] held after the keys: ' + await held(page))
      await waitFor(page, opened, null, 240000, 'A reopened')
      await sleep(4000)
      const text = await textOf(page)
      const notice = await page.evaluate(() => window.__eds.a.engineNoticeText || '')
      await page.screenshot({ path: path.join(out, 'E-after-shown.png') })
      console.log(`  [E control] typed text found ${count(text, 'qzabcdqz')}x, notice=${JSON.stringify(notice)}`)
      assert.equal(count(text, 'qz'), 0, 'not written: ' + text.slice(0, 300))
      assert.ok(notice.includes('qzabcdqz'), 'the notice names it: ' + notice)
      // the page under the notice stays where it is when the notice goes: a second click of a double-click hits the same line
      const top = () => page.evaluate(() => { const v = window.__eds.a, r = document.getElementById(v.hostId).getBoundingClientRect(); return [r.top, r.height] })
      const withNotice = await top()
      await page.evaluate(() => window.__eds.a.closeEngineNotice())
      await page.waitForFunction(() => !window.__eds.a.engineNoticeText && !document.querySelector('.libre-engine-notice:not(.libre-open-notice)'), { timeout: 5000 })
      await sleep(300)
      console.log(`  [E control] page with the notice ${withNotice}, without ${await top()}`)
      assert.deepEqual(await top(), withNotice, 'the page does not move when the notice goes')
      assert.deepEqual(errors, [])
      await page.close()
    })
  }

  if (process.env.LOAD_HANG_BLOCK_MS) {
    await step('B (observation only): the editor page main thread is blocked', async () => {
      const ms = Number(process.env.LOAD_HANG_BLOCK_MS)
      const { page, t0 } = await openHost(browser, `kind=pptx&aid=3&asize=${FIXTURES[3].length}&blockMs=${ms}`)
      await page.waitForFunction(() => window.__hangCount >= 1, { timeout: 240000, polling: 200 }).catch(() => {})
      const probes = []
      for (let i = 0; i < 6; i++) {
        const s = Date.now()
        const r = await Promise.race([page.evaluate(() => 1).then(() => 'answered'), sleep(5000).then(() => 'no answer in 5 s')])
        probes.push(`${Math.round((Date.now() - t0) / 1000)}s host page: ${r} (${Date.now() - s} ms)`)
        await sleep(10000)
      }
      console.log('  ' + probes.join('\n  '))
      await page.close().catch(() => {})
    })
  }
} finally {
  await browser.close()
  server.close()
}
console.log('screenshots: ' + out)
console.log(failures ? failures + ' FAILED' : 'ALL PASS')
process.exit(failures ? 1 : 0)
