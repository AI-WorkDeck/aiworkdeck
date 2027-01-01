// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// dev-board#2491：浏览器没有 WebGL（Chrome 159 起无 GPU 的机器不再给软件 WebGL）时，编辑器页不启动
// 引擎、向宿主报 EDITOR_NO_WEBGL；宿主显示只读预览 + 一行说明，且不发任何保存请求。
//
// Chrome 用 --disable-gpu 且不带 --enable-unsafe-swiftshader（本机 Chrome 159 实测这样就没有
// webgl/webgl2；开头先探一次，有 WebGL 就直接失败，免得空跑）。可用 NO_WEBGL_CHROME_ARGS 覆盖。
//
// 两段：
//   A. 只开 editor.html（客体页本身）：收到 boot-failed{code:'EDITOR_NO_WEBGL'}，引擎文件一个都没请求。
//   B. 真宿主：用 uni H5 构建真实的 LibreOfficeEditor.vue（同 tests/toolbar/office-navigation-browser.mjs
//      的做法），iframe 里是真实的 editor.html。Word/Excel/PPT 各开一次，核对说明行、预览/卡片，
//      再在上面打字、按 Cmd/Ctrl+S，断言没有任何写文件的请求。截图：浅色、深色、阿拉伯语（RTL）。
//
// 用法：npm run build:zetaoffice 之后
//   LOWA_ENGINE_DIR=<引擎目录> node tests/lowa-e2e/no-webgl.mjs
//   截图目录 NO_WEBGL_OUT（默认临时目录，结束时打印）。
import assert from 'node:assert/strict'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import http from 'node:http'
import { spawn } from 'node:child_process'
import { createRequire } from 'node:module'
import JSZip from 'jszip'
import { preflight, loadPuppeteer, launchBrowser, distDir, engineDir, here, findSafeFile } from './_boot.mjs'

const require = createRequire(import.meta.url)
const frontend = path.resolve(here, '../..')
const out = process.env.NO_WEBGL_OUT || fs.mkdtempSync(path.join(os.tmpdir(), 'awd-no-webgl-'))
fs.mkdirSync(out, { recursive: true })
const PORT = Number(process.env.NO_WEBGL_PORT || 8941)
const ORIGIN = 'http://127.0.0.1:' + PORT
const CHROME_ARGS = process.env.NO_WEBGL_CHROME_ARGS ? process.env.NO_WEBGL_CHROME_ARGS.split(/\s+/).filter(Boolean) : ['--disable-gpu']

let failures = 0
async function step(name, fn) {
  try { await fn(); console.log('PASS ' + name) } catch (e) { failures++; console.log('FAIL ' + name + '\n  ' + (e && e.message || e).toString().split('\n').slice(0, 40).join('\n  ')) }
}

preflight()

// ---------- 1. 真宿主组件的 uni H5 构建 ----------
// services/api.js imports ../../../shared/…（仓库根的 shared/）：工作区放在一个同样有 shared/ 的父目录下
// realpath：macOS 的 /var 是 /private/var 的链接，uni 按绝对路径认 main.js，路径不一致就不注入挂载
const harnessRoot = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'awd-no-webgl-harness-')))
fs.symlinkSync(path.resolve(frontend, '../shared'), path.join(harnessRoot, 'shared'), 'dir')
const workspace = path.join(harnessRoot, 'ws')
const source = path.join(workspace, 'src'), dist = process.env.NO_WEBGL_SKIP_BUILD || path.join(workspace, 'dist')
fs.mkdirSync(path.join(source, 'pages/host'), { recursive: true })
fs.symlinkSync(path.join(frontend, 'node_modules'), path.join(workspace, 'node_modules'), 'dir')
for (const dir of ['components', 'composables', 'config', 'i18n', 'locales', 'services', 'static', 'utils', 'zetaoffice']) {
  fs.symlinkSync(path.join(frontend, 'src', dir), path.join(source, dir), 'dir')
}
// 组件链路里有几处 import 落在 src/pages/ 下（如 project-overview/agentPdfExport.js）：各子目录照链过来，不进 pages.json
for (const dir of fs.readdirSync(path.join(frontend, 'src/pages'))) fs.symlinkSync(path.join(frontend, 'src/pages', dir), path.join(source, 'pages', dir), 'dir')
fs.copyFileSync(path.join(frontend, 'src/uni.scss'), path.join(source, 'uni.scss'))
fs.copyFileSync(path.join(frontend, 'package.json'), path.join(workspace, 'package.json'))
fs.writeFileSync(path.join(workspace, 'index.html'), '<!doctype html><html><head><meta charset="UTF-8"><meta name="viewport" content="width=device-width, initial-scale=1.0"></head><body><div id="app"></div><script type="module" src="/src/main.js"></script></body></html>')
fs.writeFileSync(path.join(source, 'pages.json'), JSON.stringify({ pages: [{ path: 'pages/host/index', style: { navigationStyle: 'custom' } }], globalStyle: { navigationStyle: 'custom', rpxCalcMaxDeviceWidth: 0 } }))
fs.writeFileSync(path.join(source, 'manifest.json'), JSON.stringify({ name: 'No WebGL QA', appid: '__UNI__NO_WEBGL_QA', versionName: '1.0.0', h5: { router: { mode: 'hash' } } }))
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
<view class="qa-host"><LibreOfficeEditor :file="file" :project-id="1" :can-write="true" :active="true" /></view>
</template>
<script>
import LibreOfficeEditor from '@/components/LibreOfficeEditor.vue'
const q = new URLSearchParams(location.search)
const kind = q.get('kind') || 'docx'
const FILES = { docx: { id: 1, name: '服务合同.docx', fileType: 'docx' }, xlsx: { id: 2, name: '付款计划.xlsx', fileType: 'xlsx' }, pptx: { id: 3, name: '项目汇报.pptx', fileType: 'pptx' } }
export default { components: { LibreOfficeEditor }, data() { return { file: Object.assign({ fileSize: Number(q.get('size') || 1) }, FILES[kind]) } } }
</script>
<style>
.qa-host { position: fixed; inset: 0; display: flex; flex-direction: column; background: var(--awd-bg); }
.qa-host > * { flex: 1; min-height: 0; }
</style>
`)
fs.writeFileSync(path.join(workspace, 'vite.config.mjs'), `import uni from '@dcloudio/vite-plugin-uni';export default {root:${JSON.stringify(workspace)},base:'./',plugins:[uni.default?uni.default():uni()],build:{outDir:${JSON.stringify(dist)},emptyOutDir:true}}`)
console.log('host build: ' + dist)
if (!process.env.NO_WEBGL_SKIP_BUILD) {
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
const FIXTURES = {
  1: fs.readFileSync(path.join(here, 'fixtures/flexmark-table.docx')),
  2: await xlsx(),
  3: fs.readFileSync(path.join(here, 'fixtures/impress-smoke.pptx')),
}

// ---------- 3. 服务：宿主构建、/zetaoffice/（编辑器页 + 引擎）、假后端（记下每个请求） ----------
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
  // 没有桌面的本地内容协议（与 Web 服务器版一样），文件走普通下载
  if (urlPath === '/api/desktop/startup-health') { res.writeHead(404); res.end(); return }
  if (urlPath.startsWith('/api/')) {
    // 不在 harness 范围内的后端接口：空成功。写文件的请求在断言里查。
    res.writeHead(200, { 'Content-Type': 'application/json' }); res.end('{"code":200,"success":true,"data":null}'); return
  }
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
const engineRequests = () => requests.filter((r) => /soffice\.(js|wasm|data)|office_thread\.js|zeta\.js|cjk/.test(r.path))
const writeRequests = () => requests.filter((r) => r.method !== 'GET' && r.method !== 'HEAD' && /^\/api\/(files|projects\/\d+\/files|content)/.test(r.path))

const EXPECT = {
  'zh-CN': (await import('../../src/locales/zh-CN/editor.js')).default.status.noWebGLFailed,
  'en-US': (await import('../../src/locales/en-US/editor.js')).default.status.noWebGLFailed,
  'ar-SA': (await import('../../src/locales/ar-SA/editor.js')).default.status.noWebGLFailed,
}

const browser = await launchBrowser(await loadPuppeteer(), { args: CHROME_ARGS })
try {
  await step('this browser has no WebGL (precondition)', async () => {
    const page = await browser.newPage()
    await page.goto(ORIGIN + '/zetaoffice/editor.html?probeOnly=1', { waitUntil: 'domcontentloaded' }).catch(() => {})
    const gl = await page.evaluate(() => ({ webgl: !!document.createElement('canvas').getContext('webgl'), webgl2: !!document.createElement('canvas').getContext('webgl2') }))
    await page.close()
    assert.deepEqual(gl, { webgl: false, webgl2: false }, 'Chrome args ' + CHROME_ARGS.join(' ') + ' still give WebGL')
  })

  await step('A. editor page reports EDITOR_NO_WEBGL and never starts the engine', async () => {
    requests.length = 0
    const page = await browser.newPage()
    await page.evaluateOnNewDocument(() => {
      window.__relay = []
      window.addEventListener('message', (e) => { if (e.data && e.data.__lo === 'lo-relay') window.__relay.push(e.data) })
    })
    await page.goto(ORIGIN + '/zetaoffice/editor.html?verify=1&lowa=/zetaoffice/lowa/&initialDocument=1', { waitUntil: 'domcontentloaded' })
    await page.waitForFunction(() => window.__relay.some((m) => m.type === 'boot-failed'), { timeout: 20000 })
    await new Promise((r) => setTimeout(r, 3000))
    const st = await page.evaluate(() => ({ relay: window.__relay, executor: !!window.__loExecutor, crossOriginIsolated }))
    await page.close()
    assert.equal(st.crossOriginIsolated, true)
    const failed = st.relay.filter((m) => m.type === 'boot-failed')
    assert.equal(failed.length, 1)
    assert.equal(failed[0].code, 'EDITOR_NO_WEBGL')
    assert.ok(!st.relay.some((m) => m.type === 'ready' || m.type === 'engine-failed'), JSON.stringify(st.relay.map((m) => m.type)))
    assert.equal(st.executor, false)
    assert.deepEqual(engineRequests(), [], 'no engine or font file was requested')
  })

  const cases = [
    { kind: 'docx', theme: 'light', locale: 'zh-CN', expect: 'preview' },
    { kind: 'docx', theme: 'dark', locale: 'zh-CN', expect: 'preview' },
    { kind: 'docx', theme: 'light', locale: 'ar-SA', expect: 'preview' },
    { kind: 'docx', theme: 'light', locale: 'en-US', expect: 'preview' },
    { kind: 'xlsx', theme: 'light', locale: 'zh-CN', expect: 'preview' },
    { kind: 'pptx', theme: 'light', locale: 'zh-CN', expect: 'card' }, // 没有上次打开时缓存的幻灯片页 → 卡片
    { kind: 'pptx', theme: 'dark', locale: 'ar-SA', expect: 'card' },
  ]
  for (const c of cases.filter((x) => !process.env.NO_WEBGL_ONLY || `${x.kind}-${x.theme}-${x.locale}` === process.env.NO_WEBGL_ONLY)) {
    await step(`B. ${c.kind} ${c.theme} ${c.locale}: ${c.expect} with the one line, no save`, async () => {
      requests.length = 0
      const page = await browser.newPage()
      await page.setViewport({ width: 1100, height: 720, deviceScaleFactor: 1 })
      await page.emulateMediaFeatures([{ name: 'prefers-color-scheme', value: c.theme }])
      const errors = []
      page.on('pageerror', (e) => errors.push(e.message))
      const logs = []
      page.on('console', (m) => logs.push(m.text().slice(0, 300)))
      const size = FIXTURES[{ docx: 1, xlsx: 2, pptx: 3 }[c.kind]].length
      await page.goto(`${ORIGIN}/?kind=${c.kind}&theme=${c.theme}&locale=${c.locale}&size=${size}#/pages/host/index`, { waitUntil: 'domcontentloaded' })
      const selector = c.expect === 'preview' ? '.libre-preview-strip.libre-strip-no-webgl .libre-strip-text' : '.libre-no-webgl-text'
      try {
        await page.waitForFunction((sel) => { const el = document.querySelector(sel); return el && el.offsetParent !== null && el.textContent.trim() }, { timeout: 60000 }, selector)
      } catch (e) {
        await page.screenshot({ path: path.join(out, `timeout-${c.kind}-${c.theme}-${c.locale}.png`) }).catch(() => {})
        const probe = await page.evaluate(async () => {
          let inst = document.querySelector('.libre-editor-wrapper')?.__vueParentComponent
          while (inst && !(inst.proxy && 'docLoadFailed' in inst.proxy)) inst = inst.parent
          const p = inst?.proxy; if (!p) return 'no vm'
          const buf = await p._bytesPromise
          try { await p.tryDocxPreview(buf, true); return 'ok ' + (buf && buf.byteLength) + ' ready=' + p.previewReady } catch (e) { return 'ERR ' + (e && e.stack || e).toString().slice(0, 600) }
        }).catch((e) => 'eval ' + e.message)
        logs.push('probe: ' + probe)
        const html = await page.evaluate(() => (document.querySelector('.libre-loading') || document.body).outerHTML.slice(0, 1500)).catch(() => '')
        throw new Error(e.message + '\nrequests: ' + requests.filter((r) => !/assets|locales/.test(r.path)).map((r) => r.method + ' ' + r.path).join(', ') + '\nDOM: ' + html + '\nconsole:\n' + logs.slice(-15).join('\n') + '\nerrors: ' + errors.join(' | '))
      }
      await new Promise((r) => setTimeout(r, 800)) // 预览排版完成
      const st = await page.evaluate((sel) => {
        const visible = (el) => !!el && el.offsetParent !== null && getComputedStyle(el).visibility !== 'hidden'
        const strip = document.querySelector('.libre-preview-strip')
        const host = document.querySelector('.libre-preview-host')
        return {
          line: document.querySelector(sel).textContent.trim(),
          // 页面上只出现这一行说明：没有诊断码、没有进度条、没有转圈
          bodyText: document.querySelector('.libre-loading').innerText,
          progress: [...document.querySelectorAll('.libre-strip-track, .libre-progress-track, .libre-loading-retry, .libre-loading-error')].filter(visible).length,
          previewChildren: host ? host.children.length : 0,
          previewTop: host && visible(host) ? Math.round(host.getBoundingClientRect().top) : null,
          stripBottom: strip && visible(strip) ? Math.round(strip.getBoundingClientRect().bottom) : null,
          dir: document.documentElement.dir,
        }
      }, selector)
      assert.equal(st.line, EXPECT[c.locale])
      assert.ok(!/EDITOR_NO_WEBGL|WebGL/.test(st.bodyText), 'no raw code or technical term on screen: ' + st.bodyText)
      assert.equal(st.progress, 0, 'no progress bar, retry button or error text')
      if (c.expect === 'preview') {
        assert.ok(st.previewChildren > 0, 'the read-only preview rendered')
        assert.ok(Math.abs(st.previewTop - st.stripBottom) <= 1, `preview starts right under the notice (${st.previewTop} vs ${st.stripBottom})`)
      }
      assert.equal(st.dir, c.locale === 'ar-SA' ? 'rtl' : 'ltr')
      await page.screenshot({ path: path.join(out, `no-webgl-${c.kind}-${c.theme}-${c.locale}.png`) })
      // 用户试着编辑、按保存：什么都不能写回文件
      await page.mouse.click(550, 400)
      await page.keyboard.type('abc')
      await page.keyboard.down(process.platform === 'darwin' ? 'Meta' : 'Control'); await page.keyboard.press('s'); await page.keyboard.up(process.platform === 'darwin' ? 'Meta' : 'Control')
      await new Promise((r) => setTimeout(r, 4000)) // 超过自动保存的 1.5 s 空闲门
      assert.deepEqual(writeRequests(), [], 'no save request')
      assert.deepEqual(engineRequests(), [], 'no engine or font file was requested')
      const vm = await page.evaluate(() => {
        const el = document.querySelector('.libre-editor-wrapper')
        let inst = el && el.__vueParentComponent
        while (inst && !(inst.proxy && 'docLoadFailed' in inst.proxy)) inst = inst.parent
        const p = inst && inst.proxy
        return p ? { statusKey: p.statusKey, docLoadFailed: p.docLoadFailed, dirty: p.dirty, ready: p.ready } : null
      })
      assert.deepEqual(vm, { statusKey: 'noWebGLFailed', docLoadFailed: true, dirty: false, ready: false })
      assert.deepEqual(errors, [])
      await page.close()
    })
  }
} finally {
  await browser.close()
  server.close()
}
console.log('screenshots: ' + out)
console.log(failures ? failures + ' FAILED' : 'ALL PASS')
process.exit(failures ? 1 : 0)
