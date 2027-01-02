// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Real LibreOfficeEditor + LOWA, isolated HTTP file storage; no account or real backend.
import assert from 'node:assert/strict'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import http from 'node:http'
import { spawn } from 'node:child_process'
import JSZip from 'jszip'
import { preflight, loadPuppeteer, launchBrowser, distDir, engineDir, here, findSafeFile } from './_boot.mjs'

const frontend = path.resolve(here, '../..')
const out = process.env.EMBEDDED_OFFICE_OUT || fs.mkdtempSync(path.join(os.tmpdir(), 'awd-embedded-office-'))
fs.mkdirSync(out, { recursive: true })
const PORT = Number(process.env.EMBEDDED_OFFICE_PORT || 8941)
const ORIGIN = 'http://127.0.0.1:' + PORT
const CHROME_ARGS = process.env.EMBEDDED_OFFICE_CHROME_ARGS ? process.env.EMBEDDED_OFFICE_CHROME_ARGS.split(/\s+/).filter(Boolean) : ['--enable-unsafe-swiftshader']

let failures = 0
async function step(name, fn) {
  try { await fn(); console.log('PASS ' + name) } catch (e) { failures++; console.log('FAIL ' + name + '\n  ' + (e && e.message || e).toString().split('\n').slice(0, 40).join('\n  ')) }
}

preflight()

// ---------- 1. 真宿主组件的 uni H5 构建 ----------
// services/api.js imports ../../../shared/…（仓库根的 shared/）：工作区放在一个同样有 shared/ 的父目录下
// realpath：macOS 的 /var 是 /private/var 的链接，uni 按绝对路径认 main.js，路径不一致就不注入挂载
const harnessRoot = fs.realpathSync(fs.mkdtempSync(path.join(out, 'host-')))
fs.symlinkSync(path.resolve(frontend, '../shared'), path.join(harnessRoot, 'shared'), 'dir')
const workspace = path.join(harnessRoot, 'ws')
const source = path.join(workspace, 'src'), dist = process.env.EMBEDDED_OFFICE_SKIP_BUILD || path.join(workspace, 'dist')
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
fs.writeFileSync(path.join(source, 'manifest.json'), JSON.stringify({ name: 'Embedded Office QA', appid: '__UNI__EMBEDDED_OFFICE_QA', versionName: '1.0.0', h5: { router: { mode: 'hash' } } }))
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
fs.writeFileSync(path.join(source, 'pages/host/index.vue'), `<template><view class="qa-host"><LibreOfficeEditor ref="editor" :file="file" :project-id="1" :can-write="true" :active="true" /></view></template>
<script>
import LibreOfficeEditor from '@/components/LibreOfficeEditor.vue'
const q = new URLSearchParams(location.search)
export default { components: { LibreOfficeEditor }, data() { return { file: { id: 1, name: q.get('name'), fileType: q.get('type'), fileSize: Number(q.get('size')) } } }, mounted() { window.__editor = this.$refs.editor } }
</script>
<style>.qa-host { position:fixed; inset:0; display:flex; flex-direction:column; background:var(--awd-bg) } .qa-host > * { flex:1; min-height:0 }</style>`)
fs.writeFileSync(path.join(workspace, 'vite.config.mjs'), `import uni from '@dcloudio/vite-plugin-uni';export default {root:${JSON.stringify(workspace)},base:'./',plugins:[uni.default?uni.default():uni()],build:{outDir:${JSON.stringify(dist)},emptyOutDir:true}}`)
console.log('host build: ' + dist)
if (!process.env.EMBEDDED_OFFICE_SKIP_BUILD) {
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

// The backend boundary persists each actual multipart upload, then serves those
// bytes on reload. No forced flush or manual save stands in for first autosave.
const fixtures = path.join(here,'fixtures/embedded-office')
let bytes, uploads=[], currentName=''
const MIME={'.html':'text/html','.js':'text/javascript','.css':'text/css','.json':'application/json','.wasm':'application/wasm','.png':'image/png','.svg':'image/svg+xml','.ttf':'font/ttf','.woff2':'font/woff2'}
const server=http.createServer(async(req,res)=>{
 const urlPath=decodeURIComponent(req.url.split('?')[0]);res.setHeader('Cross-Origin-Opener-Policy','same-origin');res.setHeader('Cross-Origin-Embedder-Policy','require-corp');res.setHeader('Cache-Control','no-store')
 const json=d=>{res.writeHead(200,{'Content-Type':'application/json'});res.end(JSON.stringify({code:200,success:true,data:d}))}
 if(/\/files\/1\/download$/.test(urlPath)){res.writeHead(200,{'Content-Type':'application/octet-stream','Content-Length':bytes.length});res.end(bytes);return}
 if(req.method==='POST'&&urlPath.includes('/files/1/upload')){
  const chunks=[];for await(const chunk of req)chunks.push(chunk)
  const form=await new Request(ORIGIN+req.url,{method:'POST',headers:req.headers,body:Buffer.concat(chunks)}).formData()
  const file=[...form.values()].find(v=>v&&typeof v.arrayBuffer==='function');assert.ok(file,'actual multipart file upload')
  bytes=Buffer.from(await file.arrayBuffer());uploads.push({at:Date.now(),size:bytes.length});fs.writeFileSync(path.join(out,currentName+'.saved'),bytes);json({id:1});return
 }
 if(urlPath==='/api/desktop/startup-health'){res.writeHead(404);res.end();return}
 if(urlPath==='/api/auth/me'){json({id:900001,displayName:'Synthetic Editor',name:'Synthetic Editor'});return}
 if(urlPath.startsWith('/api/')){json(null);return}
 let fp
 if(urlPath.startsWith('/zetaoffice/lowa/'))fp=findSafeFile(engineDir,urlPath.slice('/zetaoffice/lowa/'.length))
 else if(urlPath.startsWith('/zetaoffice/'))fp=findSafeFile(distDir,urlPath.slice('/zetaoffice/'.length)||'editor.html')
 else fp=findSafeFile(dist,urlPath==='/'?'index.html':urlPath.slice(1))
 if(!fp){res.writeHead(404);res.end();return}res.writeHead(200,{'Content-Type':MIME[path.extname(fp)]||'application/octet-stream'});res.end(fs.readFileSync(fp))
})
await new Promise(r=>server.listen(PORT,'127.0.0.1',r))
const browser=await launchBrowser(await loadPuppeteer(),{args:CHROME_ARGS}), rows=[]
async function payloads(b){const zip=await JSZip.loadAsync(b);const result=[];for(const name of Object.keys(zip.files).filter(n=>/\/embeddings\/[^/]+$/.test(n)))result.push(Buffer.from(await zip.file(name).async('nodebuffer')).toString('base64'));return result}
async function waitFor(fn,ms=30000){const end=Date.now()+ms;while(Date.now()<end){if(await fn())return;await new Promise(r=>setTimeout(r,100))}throw Error('condition did not settle')}
const selected=(process.env.EMBEDDED_OFFICE_CASES||'xlsx-body.docx,docx-body.docx,renamed.docx.bak,docx-footnote.docx,macro-container.docm,cross.pptx,docx-custom-notes-space.docx,xlsx-custom-notes-space.docx,cross.xlsx,format.pptm,xlsx-grouped-textbox.docx').split(',')
try{for(const name of selected){await step(name,async()=>{
 currentName=name;bytes=fs.readFileSync(path.join(fixtures,name));uploads=[];const original=Buffer.from(bytes),before=await payloads(bytes),page=await browser.newPage(),logs=[]
 page.on('console',m=>logs.push(m.text()));page.on('pageerror',e=>logs.push('PAGEERROR '+e.message));const row={name,rounds:[]};rows.push(row)
 try{
  const type=name==='renamed.docx.bak'?'docx':name.split('.').pop();const openAt=Date.now()
  await page.goto(ORIGIN+'/?name='+encodeURIComponent(name)+'&type='+type+'&size='+bytes.length+'#/pages/host/index',{waitUntil:'domcontentloaded'})
  await page.waitForFunction(()=>window.__editor?.ready&&!window.__editor.loadingOverlayVisible,{timeout:90000});row.openMs=Date.now()-openAt
  row.readOnly=await page.evaluate(()=>window.__editor.formatReadOnly)
  const expectedReadOnly=/(footnote|endnote|custom-notes|grouped-textbox|no-preview)/.test(name)||['cross.xlsx','cross-xlsx.xlsx','cross-pptx.xlsx','macro-container.docm'].includes(name)||name.startsWith('format.')
  assert.equal(row.readOnly,expectedReadOnly,'only the unsupported cases open read-only')
  await page.screenshot({path:path.join(out,name+'.opened.png')})
  assert.equal(uploads.length,0,'opening alone does not overwrite the original')
  if(row.readOnly){
   const readText=()=>page.evaluate(async()=>{const ed=window.__editor;return ed.docKind==='writer'?(await ed.executor.executeCommand('get_document_text')).paragraphs.map(p=>p.text):null})
   const readings=await page.evaluate(async()=>{
    const ed=window.__editor, results=[]
    const run=async(action,params={})=>{const result=await ed.executor.executeCommand(action,params);results.push({action,params,result});return result}
    for(const name of ['select_all','page_down','page_up','line_start','line_end','line_start_sel','line_end_sel','word_left','word_right','word_left_sel','word_right_sel','escape'])await run('ui_command',{name})
    if(ed.docKind==='calc')await run('sheet_select_range',{range:'A1'})
    for(const action of ['get_ui_state','get_selection','office_get_navigation','get_context_menu_context'])await run(action)
    await run('set_zoom',{percent:110})
    for(const direction of ['next','previous'])await run('find_navigate',{keyword:'Synthetic',direction})
    if(ed.docKind==='writer'){await run('list_comments');await run('list_revisions')}
    if(ed.docKind==='calc'){
      const nav=await run('office_get_navigation')
      await run('sheet_select_range',{range:'A1'});await run('sheet_search',{query:'Synthetic'})
      if(nav.items?.[0])await run('sheet_manage_sheets',{action:'activate',name:nav.items[0].name||nav.items[0].label})
      await run('tab_key',{})
    }
    if(ed.docKind==='impress')for(const operation of ['start','state','next','previous','end'])await run('slide_show_control',{operation})
    return results
   })
   for(const r of readings)assert.notEqual(r.result.code,'FORMAT_READ_ONLY','reading refused: '+r.action)
   for(const r of readings.filter(r=>r.action==='slide_show_control'||r.action==='sheet_manage_sheets'))assert.equal(r.result.success,true,JSON.stringify(r))
   row.readings=readings
   const textBefore=await readText()
   const frame=page.frames().find(f=>f.url().includes('/zetaoffice/editor.html'))
   await frame.evaluate(()=>document.querySelector('input[data-lo-ime]').focus())
   await page.keyboard.down('Meta');await page.keyboard.press('KeyA');await page.keyboard.up('Meta')
   await page.waitForFunction(()=>!window.__editor.inputError)
   if(await page.evaluate(()=>window.__editor.docKind==='writer'))assert.ok((await page.evaluate(()=>window.__editor.executor.executeCommand('get_selection'))).text,'Cmd+A selects text in the actual host')
   await (await page.createCDPSession()).send('Input.insertText',{text:'Z'})
   await new Promise(r=>setTimeout(r,3000))
   assert.deepEqual(await readText(),textBefore,'native read-only mode rejects typed text')
   assert.equal(await page.evaluate(()=>window.__editor.inputError),'','refused input leaves only the localized read-only line')
   const result=await page.evaluate(async()=>{const ed=window.__editor;return {message:ed.saveStateText,save:await ed.saveDocument(),ai:await ed.executor.executeCommand('insert_at_cursor',{text:'Z',__agent:true}),export:await ed.executor.executeCommand('export_document',{name:ed.file.name})}})
   assert.equal(result.save,false);assert.equal(result.ai.code,'FORMAT_READ_ONLY');assert.equal(result.export.code,'FORMAT_READ_ONLY');assert.ok(result.ai.message);assert.equal(uploads.length,0);assert.deepEqual(bytes,original);row.protection=result
   if(name.includes('custom-notes')){await page.evaluate(()=>window.__editor.reloadFromBackend());await page.waitForFunction(()=>window.__editor.ready&&!window.__editor.loadingOverlayVisible);assert.equal(await page.evaluate(()=>window.__editor.formatReadOnly),true);assert.equal(uploads.length,0);assert.deepEqual(await payloads(bytes),before,'second open cannot lose the first/second-save regression payload')}
  }else{
   for(let i=0;i<5;i++){
    const frame=page.frames().find(f=>f.url().includes('/zetaoffice/editor.html'));assert.ok(frame)
    await frame.evaluate(()=>document.querySelector('input[data-lo-ime]').focus())
    const count=uploads.length,t=Date.now()
    if(name.endsWith('.pptx')) {
      const edit=await page.evaluate(i=>window.__editor.executor.executeCommand('slide_add_text_box',{slideNumber:1,text:'Z',top:400+i*10}),i)
      assert.equal(edit.success,true)
    } else await (await page.createCDPSession()).send('Input.insertText',{text:'Z'})
    await waitFor(()=>uploads.length>count);await page.waitForFunction(()=>!window.__editor.saving&&!window.__editor.dirty)
    const after=await payloads(bytes);assert.ok(before.every(b=>after.includes(b)),'original embedded payloads survive normal autosave')
    const zip=await JSZip.loadAsync(bytes);assert.ok(zip.file('[Content_Types].xml'),'saved OOXML package, not an OpenDocument default')
    if(zip.file('word/document.xml')) assert.match(await zip.file('word/document.xml').async('string'),/>[^<]*Z[^<]*</,'typed letter is stored')
    row.rounds.push({autosaveMs:uploads.at(-1).at-t,payloads:after.length})
    await page.evaluate(()=>window.__editor.reloadFromBackend());await page.waitForFunction(()=>window.__editor.ready&&!window.__editor.loadingOverlayVisible)
   }
   await page.screenshot({path:path.join(out,name+'.reopened.png')})
  }
  row.ok=true
 }finally{fs.writeFileSync(path.join(out,name+'.browser.log'),logs.join('\n'));await page.close();fs.writeFileSync(path.join(out,'results.json'),JSON.stringify(rows,null,2))}
})}}finally{await browser.close();server.closeAllConnections();await new Promise(r=>server.close(r))}
console.log('Evidence: '+out);process.exit(failures?1:0)
