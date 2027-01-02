// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#3203, in the real Electron: from the editor (a webview) into a field of a plugin page (an iframe of another
// origin) while one of the two pages is busy, then four letters. Without our preload Chromium now and then gives the
// plugin page the keys but not the focus, and the letters are gone; with it they must all be in the field, every time.
// Made-up pages on the loopback address, no window shown.
const { app, BrowserWindow } = require('electron')
const fs = require('node:fs')
const http = require('node:http')
const os = require('node:os')
const path = require('node:path')
require('../main/chromium-features').applyChromiumSwitches(app)
app.setPath('userData', fs.mkdtempSync(path.join(process.env.RUNNER_TEMP || os.tmpdir(), 'awd-plugin-field-')))
app.dock?.hide()
const TRIES = +process.env.TRIES || 60
const sleep = ms => new Promise(r => setTimeout(r, ms))
const PLUGIN = '<body style="margin:0"><input id="i" style="margin:20px;width:150px">'
const EDITOR = '<body style="margin:0"><canvas id="c" width="600" height="600"></canvas><input id="ime" style="position:absolute;left:5px;top:5px;width:5px"><script>c.onmousedown = e => { e.preventDefault(); ime.focus() }</script>'
const hostPage = port => `<body style="margin:0"><iframe sandbox="allow-scripts allow-forms" src="http://localhost:${port}/plugin" style="position:absolute;left:0;top:50px;width:250px;height:600px;border:0"></iframe><webview src="http://127.0.0.1:${port}/editor" style="position:absolute;left:300px;top:50px;width:600px;height:600px"></webview>`
const watchdog = setTimeout(() => { console.error('timed out'); app.exit(1) }, 480000)

async function run(port, preload) {
  const win = new BrowserWindow({ width: 1000, height: 700, show: false, webPreferences: { webviewTag: true, sandbox: true, contextIsolation: true, nodeIntegrationInSubFrames: true, ...(preload ? { preload } : {}) } })
  const host = win.webContents
  const editorReady = new Promise(r => host.once('did-attach-webview', (_, guest) => guest.once('did-finish-load', () => r(guest))))
  await host.loadURL(`http://127.0.0.1:${port}/host`)
  const editor = await editorReady, plugin = host.mainFrame.frames.find(f => /\/plugin$/.test(f.url))
  host.debugger.attach('1.3'); host.focus(); await sleep(1500)
  const click = async (x, y) => { for (const type of ['mouseMoved', 'mousePressed', 'mouseReleased']) await host.debugger.sendCommand('Input.dispatchMouseEvent', { type, x, y, button: type === 'mouseMoved' ? 'none' : 'left', buttons: type === 'mousePressed' ? 1 : 0, clickCount: type === 'mouseMoved' ? 0 : 1 }) }
  const busy = 'setTimeout(() => { const t = performance.now(); while (performance.now() - t < 150); }, 5)'
  const began = Date.now(); let lost = 0
  for (let i = 0; i < TRIES; i++) {
    if (i && i % 20 === 0) console.log(`${preload ? 'with' : 'without'} the preload: ${i} tries, ${Math.round((Date.now() - began) / 1000)} s`)
    await plugin.executeJavaScript('i.value = ""'); await click(600, 300); await sleep(150)
    for (const page of i % 2 ? [host] : [editor, plugin]) page.executeJavaScript(busy)
    await sleep(8); await click(80, 80); await sleep([0, 30, 200][i % 3])
    for (const key of 'zebu') {
      for (const type of ['keyDown', 'keyUp']) await host.debugger.sendCommand('Input.dispatchKeyEvent', { type, key, code: 'Key' + key.toUpperCase(), windowsVirtualKeyCode: key.toUpperCase().charCodeAt(0), ...(type === 'keyDown' ? { text: key } : {}) })
      await sleep(25)
    }
    await sleep(60)
    const now = await plugin.executeJavaScript('i.value + " focus:" + document.hasFocus() + " at:" + document.activeElement.tagName')
    if (!now.startsWith('zebu ')) { lost++; console.log(`${preload ? 'with' : 'without'} the preload, try ${i}: "${now}", host at ${await host.executeJavaScript('document.activeElement.tagName')}`) }
  }
  win.destroy()
  console.log(`${preload ? 'with' : 'without'} the preload: letters missing ${lost} of ${TRIES} times, ${Math.round((Date.now() - began) / 1000)} s`)
  return lost
}

app.on('window-all-closed', () => {})
app.whenReady().then(async () => {
  const server = http.createServer((q, r) => { r.setHeader('content-type', 'text/html'); r.end(q.url === '/host' ? hostPage(server.address().port) : q.url === '/editor' ? EDITOR : q.url === '/plugin' ? PLUGIN : '') })
  await new Promise(r => server.listen(0, r))
  const port = server.address().port
  const without = await run(port), fixed = await run(port, path.join(__dirname, '../preload/preload.js'))
  if (!without) console.log('the fault did not show on this machine')
  clearTimeout(watchdog); app.exit(fixed ? 1 : 0)
}).catch(e => { console.error(e); app.exit(1) })
