// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 真 Electron 核对：本应用自己的界面（主窗口、插件 iframe、人机验证 webview 与其中的挑战子框架）
// 里的脚本做完整的 WebRTC ICE 收集（new RTCPeerConnection → createOffer → setLocalDescription，
// Cloudflare Turnstile 的挑战帧就会这么做）之后，本应用的任何进程都不能在非回环地址上开
// 监听/UDP 端口（含 0.0.0.0 / :: 通配）。否则网络服务进程（AI WorkDeck Helper）的 UDP 端口
// 让 macOS 防火墙弹「想接受传入连接」。
// 按 main.js 的同一组启动开关（chromium-features.js + webrtc-policy.js）、主窗口同样的 preload 与
// nodeIntegrationInSubFrames、navigation-guard.js 的 webview 挂载规则运行。
// 对照：PROBE_CONTROL=1 保留启动开关与 IP 策略，但不挂 preload（即只有策略、没拿掉构造器）：
// 应能看到通配 UDP 端口，证明探针本身有效（npm run test:webrtc-no-listen 两条都跑）。
// 同时核对浏览器面板（无 preload）仍保留 WebRTC。
// 只用本机回环合成页面，不设 ICE 服务器，不发任何外网请求；窗口不显示。
const { app, BrowserWindow, webContents: allContents } = require('electron')
const { execFileSync } = require('node:child_process')
const fs = require('node:fs')
const http = require('node:http')
const os = require('node:os')
const path = require('node:path')
const { pathToFileURL } = require('node:url')

const control = process.env.PROBE_CONTROL === '1'
require('../main/chromium-features').applyChromiumSwitches(app)
const webrtcPolicy = require('../main/webrtc-policy')
webrtcPolicy.installWebRtcPolicy(app)
const root = fs.mkdtempSync(path.join(process.env.RUNNER_TEMP || os.tmpdir(), 'awd-webrtc-no-listen-'))
app.setPath('userData', path.join(root, 'userData'))
const preloadDir = path.join(__dirname, '../preload')

function isLoopback(addr) {
  return /^(127\.|\[?::1\]?$|localhost$)/.test(addr)
}

// 本应用全部进程（主进程、网络服务、GPU、渲染）上的非回环监听/UDP 端口（含 *:port 通配）
function exposedSockets() {
  const pids = app.getAppMetrics().map((m) => String(m.pid))
  if (process.platform === 'win32') {
    const out = execFileSync('netstat', ['-ano'], { encoding: 'utf8' })
    return out.split(/\r?\n/).map((l) => l.trim().split(/\s+/)).filter((c) => {
      if (c[0] === 'UDP') return pids.includes(c[3]) && !isLoopback(c[1].replace(/:\d+$/, ''))
      if (c[0] === 'TCP') return c[3] === 'LISTENING' && pids.includes(c[4]) && !isLoopback(c[1].replace(/:\d+$/, ''))
      return false
    }).map((c) => c.join(' '))
  }
  let out = ''
  try {
    out = execFileSync('lsof', ['-nP', '-a', '-p', pids.join(','), '-i'], { encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'] })
  } catch (e) {
    out = String((e && e.stdout) || '') // 没有任何网络句柄时 lsof 退出码为 1
  }
  return out.split('\n').slice(1).filter((l) => {
    const name = l.trim().split(/\s+/).slice(8).join(' ')
    if (!name || name.includes('->')) return false // 已连接的客户端套接字不算
    if (!/\bUDP\b/.test(l) && !name.includes('(LISTEN)')) return false
    const local = name.replace(/\s*\(LISTEN\)$/, '').replace(/:\d+$|:\*$/, '')
    return !isLoopback(local)
  })
}

// 每个框架都试一次完整的 ICE 收集，结果记在 window 上供主进程逐框架读取
const ICE = `<script>
window.__rtc = typeof RTCPeerConnection
if (window.__rtc === 'function') {
  const pc = new RTCPeerConnection({ iceServers: [] }); window.__pc = pc
  pc.createDataChannel('probe')
  pc.createOffer().then((o) => pc.setLocalDescription(o)).then(() => { window.__sld = 'done' }, (e) => { window.__sld = String(e) })
}
</script>`

function serve(handler) {
  return new Promise((resolve) => {
    const s = http.createServer((req, res) => { res.setHeader('content-type', 'text/html; charset=utf-8'); res.end(handler(req.url)) })
    s.listen(0, '127.0.0.1', () => resolve(s.address().port))
  })
}

const deadline = setTimeout(() => { console.error('webrtc-no-listen: timed out'); app.exit(1) }, 60000)
app.whenReady().then(async () => {
  // 两个回环源：主窗口页在 127.0.0.1，「插件 iframe」与「人机验证托管页」在 localhost（跨源），
  // 托管页里的「挑战子框架」又回到 127.0.0.1（跨源，对应 challenges.cloudflare.com）
  let portA = 0
  const portB = await serve((u) => u.startsWith('/captcha')
    ? `<!doctype html><title>captcha</title>${ICE}<iframe src="http://127.0.0.1:${portA}/challenge"></iframe>`
    : `<!doctype html><title>plugin</title>${ICE}`)
  portA = await serve((u) => u.startsWith('/panel') ? '<!doctype html><title>panel</title>' : u.startsWith('/challenge')
    ? `<!doctype html><title>challenge</title>${ICE}`
    : `<!doctype html><title>app</title>${ICE}<iframe src="http://localhost:${portB}/plugin"></iframe>`
      + `<webview src="http://localhost:${portB}/captcha"${control ? '' : ` preload="${pathToFileURL(path.join(preloadDir, 'captcha-webview-preload.js')).href}"`}></webview>`)

  const w = new BrowserWindow({
    show: false,
    webPreferences: control
      ? { sandbox: true, contextIsolation: true, webviewTag: true }
      : { preload: path.join(preloadDir, 'preload.js'), sandbox: true, contextIsolation: true, nodeIntegrationInSubFrames: true, webviewTag: true },
  })
  if (!control) {
    require('../main/navigation-guard').installMainWindowGuards(w.webContents, {
      appRoot: root, devOrigin: '', preloadDir, openExternal() {}, sendInternal() {}, sendOpenTab() {},
    })
  }
  const before = exposedSockets()
  await w.loadURL(`http://127.0.0.1:${portA}/app`)

  // 浏览器面板：没有 preload，用户网页的 WebRTC 保留（只核对构造器在，不做收集）
  const panel = new BrowserWindow({ show: false })
  webrtcPolicy.applyBrowserPanelPolicy(panel.webContents)
  await panel.loadURL(`http://127.0.0.1:${portA}/panel`)
  const panelRtc = await panel.webContents.executeJavaScript('typeof RTCPeerConnection')

  const frames = []
  let exposed = []
  for (let i = 0; i < 16; i++) { // 端口在网络服务进程里异步打开；等到四个框架都跑过再看 2 秒
    await new Promise((r) => setTimeout(r, 500))
    frames.length = 0
    const seen = new Set()
    const guests = allContents.getAllWebContents().filter((c) => c.getType() === 'webview')
    for (const c of [w.webContents, ...guests]) {
      for (const f of c.mainFrame.framesInSubtree) {
        if (seen.has(`${f.processId}:${f.routingId}`)) continue // guest 的框架在宿主的框架树里也列一次
        seen.add(`${f.processId}:${f.routingId}`)
        try { frames.push({ url: f.url, rtc: await f.executeJavaScript('window.__rtc'), sld: await f.executeJavaScript('window.__sld || null'), bridge: await f.executeJavaScript('typeof window.checkbaDesktop') }) } catch (e) { /* 框架还没就绪 */ }
      }
    }
    exposed = exposedSockets()
    if (frames.filter((f) => f.rtc).length >= 4 && i >= 4) break
  }
  clearTimeout(deadline)
  const ran = frames.filter((f) => f.rtc)
  console.log(JSON.stringify({ control, platform: process.platform, before: before.length, frames, panelRtc, exposed }, null, 1))
  let ok
  if (control) {
    // 对照：构造器都在、收集跑完，且看得到通配 UDP
    ok = ran.length >= 4 && ran.every((f) => f.rtc === 'function' && f.sld === 'done') && exposed.length > 0
  } else {
    // 主窗口的桥仍只在主框架（preload 在子框架里拿掉构造器就返回）
    const bridges = ran.map((f) => f.bridge)
    ok = ran.length >= 4 && ran.every((f) => f.rtc === 'undefined') && exposed.length === 0 && panelRtc === 'function'
      && bridges[0] === 'object' && bridges.slice(1).every((b) => b === 'undefined')
  }
  app.exit(ok ? 0 : 1)
})
