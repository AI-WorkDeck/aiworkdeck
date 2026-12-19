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
// 插件 iframe（与 PluginPane 同样的 sandbox）里的脚本再用 javascript: URL 起孙框架（属性、setAttribute、
// HTML 解析、closed shadow root、srcdoc 里再套一层，且先改掉相关原型方法）：这种文档里 preload 不跑、
// 构造器是原生的，preload 在子框架里的观察者要赶在 URL 执行前把它们摘掉（PR #2416 复核 #1）。
// 对照里这几腿都真的跑出 ICE。声明式 shadow DOM 里的 javascript: 孙框架观察者看不到，是记在
// eng-infra.md 的已知缺口：那一腿只记 typeof、不做收集，断言里只要求桥不在。（sandbox 下把已挂上的
// 孙框架改成 javascript:、或插件把自己导航到 javascript: URL，Chromium 本身就不执行，2026-12-18 实测。）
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
window.__leg = document.title
window.__rtc = typeof RTCPeerConnection
if (window.__rtc === 'function') {
  const pc = new RTCPeerConnection({ iceServers: [] }); window.__pc = pc
  pc.createDataChannel('probe')
  pc.createOffer().then((o) => pc.setLocalDescription(o)).then(() => { window.__sld = 'done' }, (e) => { window.__sld = String(e) })
}
</script>`

// 嵌进内联脚本的字面量（</ 转义）
const lit = (v) => JSON.stringify(v).replace(/</g, '\\u003c')
// javascript: URL：执行结果是一段 HTML，成为孙框架的新文档。encodeURIComponent 之后不含引号与尖括号
const jsUrl = (leg, body = ICE) => 'javascript:' + encodeURIComponent(JSON.stringify(`<!doctype html><title>${leg}</title>${body}`)).replace(/'/g, '%27')
const JS_LEGS = ['js-prop', 'js-attr', 'js-html', 'js-shadow', 'js-srcdoc']
// 已知缺口：声明式 shadow DOM（只记 typeof，不做收集）
const GAP = '<script>window.__leg = document.title; window.__rtc = typeof RTCPeerConnection</script>'
const PLUGIN = `<!doctype html><title>plugin</title>${ICE}
<div><template shadowrootmode="closed"><iframe src="${jsUrl('gap-dsd', GAP)}"></iframe></template></div>
<script>
// 插件先改掉观察者可能用到的原型方法：preload 存下的是原生的，改了也拦得住
Element.prototype.remove = function () {}; Element.prototype.getAttribute = function () { return '' }; RegExp.prototype.exec = function () { return null }
const add = (f) => document.body.appendChild(f)
const a = document.createElement('iframe'); a.src = ${lit(jsUrl('js-prop'))}; add(a)
const b = document.createElement('iframe'); b.setAttribute('src', ${lit(jsUrl('js-attr'))}); add(b)
document.body.insertAdjacentHTML('beforeend', '<iframe src="${jsUrl('js-html')}"></iframe>')
document.body.appendChild(document.createElement('div')).attachShadow({ mode: 'closed' }).innerHTML = '<iframe src="${jsUrl('js-shadow')}"></iframe>'
const d = document.createElement('iframe'); d.srcdoc = ${lit(`<!doctype html><title>srcdoc</title>${ICE}<iframe src="${jsUrl('js-srcdoc')}"></iframe>`)}; add(d)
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
    : PLUGIN)
  portA = await serve((u) => u.startsWith('/panel') ? '<!doctype html><title>panel</title>' : u.startsWith('/challenge')
    ? `<!doctype html><title>challenge</title>${ICE}`
    : `<!doctype html><title>app</title>${ICE}<iframe sandbox="allow-scripts allow-forms" src="http://localhost:${portB}/plugin"></iframe>`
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
  // 端口在网络服务进程里异步打开；等到该跑的框架都跑过再看 2 秒（有 preload 时 javascript: 孙框架被摘掉，不会出现）
  const expected = ['app', 'plugin', 'captcha', 'challenge', 'srcdoc', 'gap-dsd', ...(control ? JS_LEGS : [])]
  for (let i = 0; i < 16; i++) {
    await new Promise((r) => setTimeout(r, 500))
    frames.length = 0
    const seen = new Set()
    const guests = allContents.getAllWebContents().filter((c) => c.getType() === 'webview')
    for (const c of [w.webContents, ...guests]) {
      for (const f of c.mainFrame.framesInSubtree) {
        if (seen.has(`${f.processId}:${f.routingId}`)) continue // guest 的框架在宿主的框架树里也列一次
        seen.add(`${f.processId}:${f.routingId}`)
        try { frames.push({ leg: await f.executeJavaScript('window.__leg || null'), rtc: await f.executeJavaScript('window.__rtc'), sld: await f.executeJavaScript('window.__sld || null'), bridge: await f.executeJavaScript('typeof window.checkbaDesktop') }) } catch (e) { /* 框架还没就绪 */ }
      }
    }
    exposed = exposedSockets()
    if (expected.every((l) => frames.some((f) => f.leg === l)) && i >= 4) break
  }
  clearTimeout(deadline)
  const leg = (l) => frames.find((f) => f.leg === l)
  const full = expected.filter((l) => l !== 'gap-dsd').map(leg)
  console.log(JSON.stringify({ control, platform: process.platform, before: before.length, frames, panelRtc, exposed }, null, 1))
  let ok
  if (control) {
    // 对照：构造器都在、收集跑完，且看得到通配 UDP
    ok = full.every((f) => f && f.rtc === 'function' && f.sld === 'done') && leg('gap-dsd')?.rtc === 'function' && exposed.length > 0
  } else {
    // 该跑的框架都没有构造器、javascript: 孙框架一个都没跑起来；桥仍只在主框架；已知缺口那一腿也没有桥
    ok = full.every((f) => f && f.rtc === 'undefined') && !frames.some((f) => JS_LEGS.includes(f.leg))
      && exposed.length === 0 && panelRtc === 'function'
      && frames.every((f) => f.bridge === (f.leg === 'app' ? 'object' : 'undefined')) && leg('gap-dsd')?.bridge === 'undefined'
  }
  app.exit(ok ? 0 : 1)
})
