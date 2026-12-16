// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Non-visible native Chromium acceptance, synthetic HTTP only, no user profile or paid calls.
const { app, BrowserWindow, BrowserView } = require('electron')
const fs = require('node:fs')
const os = require('node:os')
const path = require('node:path')
const http = require('node:http')
const assert = require('node:assert/strict')
const access = require('../main/services/backend-access-token')
const root = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-local-auth-'))
for (const name of ['home', 'appData', 'userData', 'sessionData', 'logs', 'crashDumps', 'temp']) {
  fs.mkdirSync(path.join(root, name)); app.setPath(name, path.join(root, name))
}
const timeout = setTimeout(() => app.exit(2), 90000)
const windows = []
const servers = []
const observations = []
function syntheticPdf() {
  const stream = 'BT /F1 18 Tf 40 100 Td (Synthetic isolation) Tj ET'
  const objects = ['<< /Type /Catalog /Pages 2 0 R >>', '<< /Type /Pages /Kids [3 0 R] /Count 1 >>',
    '<< /Type /Page /Parent 2 0 R /MediaBox [0 0 300 200] /Resources << /Font << /F1 5 0 R >> >> /Contents 4 0 R >>',
    `<< /Length ${stream.length} >>\nstream\n${stream}\nendstream`, '<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>']
  let pdf = '%PDF-1.4\n'; const offsets = []
  objects.forEach((value, i) => { offsets.push(pdf.length); pdf += `${i + 1} 0 obj\n${value}\nendobj\n` })
  const xref = pdf.length
  pdf += `xref\n0 6\n0000000000 65535 f \n${offsets.map(n => String(n).padStart(10, '0') + ' 00000 n \n').join('')}`
  return Buffer.from(pdf + `trailer\n<< /Size 6 /Root 1 0 R >>\nstartxref\n${xref}\n%%EOF\n`)
}
async function serve(handler) {
  const server = http.createServer(handler); servers.push(server)
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve))
  return server.address().port
}
app.whenReady().then(async () => {
  app.dock?.hide()
  let backendPort, devOrigin, appRoot = root
  backendPort = await serve((req, res) => {
    const authorized = req.headers['x-awd-local-token'] === access.LAUNCH_TOKEN
    observations.push({ path: req.url, authorized, method: req.method })
    res.setHeader('Access-Control-Allow-Origin', '*')
    res.setHeader('Access-Control-Allow-Headers', 'Content-Type')
    res.setHeader('Content-Type', req.url.startsWith('/api/plugin-web/') ? 'text/html' : 'application/json')
    if (req.method === 'OPTIONS') { res.end(); return }
    res.statusCode = authorized ? 200 : 403
    if (authorized && req.url === '/api/files/1/download') {
      res.setHeader('Content-Type', 'application/pdf'); res.setHeader('Content-Disposition', 'inline')
      res.end(syntheticPdf()); return
    }
    if (req.url === '/api/plugin-web/test/index.html') {
      res.end(`<script>Promise.all([fetch('/api/projects/my').then(r=>r.status),fetch('/api/plugin-web/test/asset.js').then(r=>r.status)]).then(results=>parent.postMessage({kind:'plugin',results},'*'))</script>`)
    } else res.end(JSON.stringify({ canary: authorized ? 'synthetic-only' : null }))
  })
  const foreignPort = await serve((req, res) => {
    res.setHeader('Content-Type', ['/worker.js', '/dedicated.js'].includes(req.url) ? 'application/javascript' : 'text/html')
    if (req.url === '/dedicated.js') {
      res.end(`fetch('http://127.0.0.1:${backendPort}/api/worker').then(r=>r.status).then(status=>postMessage(status))`)
    } else if (req.url === '/worker.js') {
      res.end(`self.addEventListener('message',e=>{e.waitUntil(fetch('http://127.0.0.1:${backendPort}/api/worker').then(r=>r.status).then(status=>e.source.postMessage(status)))})`)
    } else res.end(`<script>fetch('http://127.0.0.1:${backendPort}/api/foreign').then(r=>r.status).then(status=>{let parentBlocked=false;try{parent.document.body.innerHTML}catch(e){parentBlocked=true}parent.postMessage({kind:'foreign',status,parentBlocked},'*')})</script>`)
  })
  const entry = path.join(root, 'index.html')
  fs.writeFileSync(entry, `<html><body><script>window.results={};window.addEventListener('message',e=>{results[e.data.kind]=e.data})</script><iframe src="http://127.0.0.1:${foreignPort}/"></iframe><iframe sandbox="allow-scripts" src="http://127.0.0.1:${backendPort}/api/plugin-web/test/index.html"></iframe></body></html>`)
  const window = new BrowserWindow({ show: false, webPreferences: { sandbox: true, contextIsolation: true, webSecurity: true } })
  windows.push(window)
  access.installBackendTokenInjection(window.webContents.session, {
    isBackendReady: () => true, getPort: () => backendPort, getMainWebContents: () => window.webContents,
    getAppContext: () => ({ appRoot, devOrigin })
  })
  await window.loadFile(entry)
  const workerRows = []
  async function blockedWorkers(label) {
    const result = await window.webContents.executeJavaScript(`(async()=>{
      const rows=[];
      for(const kind of ['classic','module','blob','blob-module','shared','shared-module']) {
        const code=kind.startsWith('shared') ? "onconnect=e=>{fetch('http://127.0.0.1:${backendPort}/api/worker').then(r=>e.ports[0].postMessage(r.status))}" : "fetch('http://127.0.0.1:${backendPort}/api/worker').then(r=>postMessage(r.status))";
        const blob=kind.includes('blob')||kind.startsWith('shared');
        const url=blob?URL.createObjectURL(new Blob([code],{type:'text/javascript'})):new URL('dedicated.js',location.href).href;
        const blocked=await new Promise(resolve=>{let worker;try{worker=kind.startsWith('shared')?new SharedWorker(url,{type:kind.endsWith('module')?'module':'classic'}):new Worker(url,{type:kind.endsWith('module')?'module':'classic'});const port=worker.port||worker;port.onmessage=()=>resolve(false);worker.onerror=()=>resolve(true);port.start?.();setTimeout(()=>resolve(false),3000)}catch{resolve(true)}});
        rows.push({kind,blocked});if(blob)URL.revokeObjectURL(url);
      }
      return rows;
    })()`);
    assert.ok(result.every(row => row.blocked), label + JSON.stringify(result));
    workerRows.push({label, attempts:result});
  }
  await blockedWorkers('file-startup')
  const fileWorkerBlocked = await window.webContents.executeJavaScript(`new Promise(resolve=>{try{const code="fetch('http://127.0.0.1:${backendPort}/api/worker').then(r=>postMessage(r.status))";const worker=new Worker(URL.createObjectURL(new Blob([code],{type:'text/javascript'})));worker.onmessage=()=>{worker.terminate();resolve(false)};worker.onerror=()=>{worker.terminate();resolve(true)}}catch{resolve(true)}})`)
  assert.equal(fileWorkerBlocked, true, 'file application blob worker must be blocked by CSP')
  const ownStatus = await window.webContents.executeJavaScript(`fetch('http://127.0.0.1:${backendPort}/api/own',{method:'POST',body:'synthetic'}).then(r=>r.status)`)
  assert.equal(ownStatus, 200)
  for (let n = 0; n < 100; n++) {
    const done = await window.webContents.executeJavaScript('Boolean(results.foreign && results.plugin)')
    if (done) break
    await new Promise(resolve => setTimeout(resolve, 50))
  }
  const results = await window.webContents.executeJavaScript('results')
  assert.deepEqual(results.plugin?.results, [403, 200])
  assert.equal(results.foreign?.status, 403)
  assert.equal(results.foreign?.parentBlocked, true)
  const foreignFrame = window.webContents.mainFrame.frames.find(frame => frame.url === `http://127.0.0.1:${foreignPort}/`)
  assert.ok(foreignFrame)
  for (const type of ['classic', 'module']) {
    const status = await foreignFrame.executeJavaScript(`new Promise((resolve,reject)=>{const worker=new Worker('/dedicated.js',{type:${JSON.stringify(type)}});worker.onmessage=e=>{worker.terminate();resolve(e.data)};worker.onerror=reject})`)
    assert.equal(status,403,'A foreign iframe worker must not inherit the main credential')
  }
  const pane = new BrowserView({ webPreferences: { sandbox: true, contextIsolation: true } })
  windows.push({ destroy: () => pane.webContents.close() })
  await pane.webContents.loadURL(`http://127.0.0.1:${foreignPort}/`)
  assert.equal(await pane.webContents.executeJavaScript(`fetch('http://127.0.0.1:${backendPort}/api/pane').then(r=>r.status)`), 403)
  const workerStatus = await pane.webContents.executeJavaScript(`(async()=>{await navigator.serviceWorker.register('/worker.js');await navigator.serviceWorker.ready;return new Promise(resolve=>{navigator.serviceWorker.addEventListener('message',e=>resolve(e.data),{once:true});navigator.serviceWorker.ready.then(r=>r.active.postMessage('probe'))})})()`)
  assert.equal(workerStatus, 403)
  await window.webContents.executeJavaScript(`{const f=document.createElement('iframe');f.src='http://127.0.0.1:${backendPort}/api/files/1/download';document.body.append(f)}`)
  let pdfLoaded = false
  for (let n = 0; n < 100 && !pdfLoaded; n++) {
    await new Promise(resolve => setTimeout(resolve, 50))
    for (const frame of window.webContents.mainFrame.framesInSubtree) {
      if (!frame.url.startsWith(access.PDF_VIEWER_ORIGIN)) continue
      try { pdfLoaded = await frame.executeJavaScript("Boolean(document.querySelector('pdf-viewer')?.shadowRoot?.querySelector('viewer-toolbar'))") } catch {}
    }
  }
  assert.equal(pdfLoaded, true, 'The built-in PDF viewer must actually initialize')
  const pdfRequests = observations.filter(row => row.path === '/api/files/1/download')
  assert.equal(pdfRequests.length > 0 && pdfRequests.every(row => row.authorized), true)
  assert.equal(await window.webContents.executeJavaScript(`typeof window.LAUNCH_TOKEN`), 'undefined')
  assert.equal(observations.filter(row => ['/api/foreign', '/api/pane', '/api/worker', '/api/projects/my'].includes(row.path)).some(row => row.authorized), false)
  // Workers created by the trusted main application must also receive no launch credential.
  devOrigin = `http://127.0.0.1:${foreignPort}`
  await window.loadURL(devOrigin)
  const mainWorker = await window.webContents.executeJavaScript(`navigator.serviceWorker.register('/worker.js').then(()=>false,()=>true)`)
  assert.equal(mainWorker, true, "trusted main service worker must be blocked by CSP")
  const dedicatedWorker = await window.webContents.executeJavaScript(`new Promise(resolve=>{try{const worker=new Worker('/dedicated.js');worker.onmessage=e=>{worker.terminate();resolve(false)};worker.onerror=()=>{worker.terminate();resolve(true)}}catch{resolve(true)}})`)
  assert.equal(dedicatedWorker, true, "trusted main dedicated worker must be blocked by CSP")
  await blockedWorkers('dev-startup')
  await window.loadURL(devOrigin); await blockedWorkers('dev-reload')
  await window.loadFile(entry); await blockedWorkers('file-reload')
  // The editor uses its own production partition; its worker/SAB runtime remains active.
  const { installZetaOfficeIsolation } = require('../main/zetaoffice-session')
  const partition = installZetaOfficeIsolation('persist:synthetic-editor')
  const editor = new BrowserWindow({ show:false, webPreferences:{partition,sandbox:true,contextIsolation:true,webSecurity:true} })
  windows.push(editor); await editor.loadURL(devOrigin)
  const editorWorker = await editor.webContents.executeJavaScript(`(async()=>{const memory=new WebAssembly.Memory({initial:1,maximum:1,shared:true});const url=URL.createObjectURL(new Blob(['onmessage=e=>{Atomics.store(new Int32Array(e.data),0,42);postMessage(42)}'],{type:'text/javascript'}));const worker=new Worker(url);const result=await new Promise((resolve,reject)=>{worker.onmessage=e=>resolve(e.data);worker.onerror=reject;worker.postMessage(memory.buffer)});worker.terminate();URL.revokeObjectURL(url);return {isolated:crossOriginIsolated,value:result,shared:Atomics.load(new Int32Array(memory.buffer),0)}})()`);
  assert.deepEqual(editorWorker,{isolated:true,value:42,shared:42});
  assert.equal(await editor.webContents.executeJavaScript(`fetch('http://127.0.0.1:${backendPort}/api/worker').then(r=>r.status).catch(()=>403)`),403);
  assert.equal(observations.some(row=>row.path==='/api/worker'&&row.authorized),false);
  console.log(JSON.stringify({ passed: true, workerRows, editorWorker, platform: process.platform, electron: process.versions.electron,
    hiddenWindows: true, fileWorkerBlocked, profileIsolated: app.getPath('userData').startsWith(root), mainWrite: ownStatus,
    pluginAsset: 200, pluginDirectApi: 403, pdfViewerLoaded: pdfLoaded, foreignFrame: 403, parentSopEnforced: true, browserPane: 403, serviceWorker: workerStatus, trustedMainServiceWorkerBlocked: mainWorker, dedicatedWorkerBlocked: dedicatedWorker,
    boundary: 'Native Electron network injection against a synthetic listener; Java filter/gateway verified separately' }))
}).then(async () => {
  for (const win of windows.reverse()) win.destroy()
  for (const server of servers) { server.closeAllConnections(); await new Promise(resolve => server.close(resolve)) }
  clearTimeout(timeout); app.exit(0)
}).catch(async error => {
  console.error(error.message)
  for (const win of windows.reverse()) { try { win.destroy() } catch {} }
  for (const server of servers) { server.closeAllConnections(); server.close() }
  clearTimeout(timeout); app.exit(1)
})
