// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 首启防火墙弹窗「AI WorkDeck Helper 想接受传入连接」：页面一建 RTCPeerConnection，网络服务进程
// 就为 mDNS 在所有网卡上绑 UDP *:5353。启动开关关掉 mDNS，本应用自己的 webContents 不走非代理
// UDP，浏览器面板保留 WebRTC 但只走公网默认网卡。真 Electron 核对见 webrtc-no-listen.electron.cjs。
const test = require('node:test')
const assert = require('node:assert')
const fs = require('node:fs')
const path = require('node:path')
const { EventEmitter } = require('node:events')

test('启动开关关掉 WebRTC mDNS 应答器（它在所有网卡上绑 UDP 5353）', () => {
  const { applyChromiumSwitches } = require('../main/chromium-features')
  const calls = []
  applyChromiumSwitches({ commandLine: { appendSwitch: (k, v) => calls.push([k, v]) } })
  const disable = calls.filter(([k]) => k === 'disable-features')
  assert.equal(disable.length, 1)
  assert.ok(disable[0][1].split(',').includes('WebRtcHideLocalIpsWithMdns'))
})

test('每个新建的 webContents 默认不走非代理 UDP；浏览器面板改为只走公网默认网卡', () => {
  const { installWebRtcPolicy, applyBrowserPanelPolicy } = require('../main/webrtc-policy')
  const app = new EventEmitter()
  installWebRtcPolicy(app)
  const contents = { policy: null, setWebRTCIPHandlingPolicy(p) { this.policy = p } }
  app.emit('web-contents-created', {}, contents)
  assert.equal(contents.policy, 'disable_non_proxied_udp')
  applyBrowserPanelPolicy(contents)
  assert.equal(contents.policy, 'default_public_interface_only')
  // 已销毁的 webContents 抛错不影响启动
  app.emit('web-contents-created', {}, { setWebRTCIPHandlingPolicy() { throw new Error('destroyed') } })
})

test('main.js 在 ready 之前装策略，浏览器面板 view 建好就改成面板策略', () => {
  const src = fs.readFileSync(path.join(__dirname, '../main/main.js'), 'utf8')
  const install = src.indexOf('webrtcPolicy.installWebRtcPolicy(app)')
  assert.ok(install > 0, 'main.js 没有装 WebRTC 策略')
  const ready = src.search(/^app\.whenReady\(\)|^app\.on\('ready'/m)
  assert.ok(ready < 0 || install < ready, '必须在 ready 之前')
  const make = src.indexOf('function makeBrowserView(')
  const next = src.indexOf('\nfunction ', make + 1)
  const body = src.slice(make, next)
  assert.ok(/new BrowserView\(/.test(body))
  assert.ok(body.includes('webrtcPolicy.applyBrowserPanelPolicy(view.webContents)'), '浏览器面板没有改用面板策略')
})

test('主窗口与人机验证 webview 的 preload 在每个框架拿掉 RTCPeerConnection，桥只给主框架（ICE 收集会绑通配 UDP）', () => {
  const main = fs.readFileSync(path.join(__dirname, '../main/main.js'), 'utf8')
  const win = main.slice(main.indexOf('mainWindow = new BrowserWindow('), main.indexOf("webviewTag: true", main.indexOf('mainWindow = new BrowserWindow(')))
  assert.ok(win.includes("preload: path.join(__dirname, '../preload/preload.js')"))
  assert.ok(/nodeIntegrationInSubFrames: true/.test(win), '主窗口要让 preload 进子框架（插件 iframe）')
  for (const f of ['preload.js', 'captcha-webview-preload.js']) {
    const src = fs.readFileSync(path.join(__dirname, '../preload', f), 'utf8')
    const strip = src.indexOf('delete window.RTCPeerConnection; delete window.webkitRTCPeerConnection')
    // 拿不到 isMainFrame 时按子框架处理：只认 === true（PR #2416 复核 #2）
    assert.ok(!/isMainFrame (!==|===) false/.test(src), f + '：isMainFrame 判断要 fail-closed')
    const guard = Math.max(src.indexOf('if (process.isMainFrame !== true) return'), src.indexOf('const inMainFrame = process.isMainFrame === true'))
    assert.ok(strip > 0 && guard > strip, f + '：先拿掉构造器，再判断是不是主框架')
    const firstBridge = Math.min(...['exposeInMainWorld(', 'addEventListener(', 'ipcRenderer.on(', 'sendToHost('].map((k) => { const i = src.indexOf(k); return i < 0 ? Infinity : i }))
    assert.ok(guard < firstBridge, f + '：子框架里不许装桥')
    // 顶层的桥都要过主框架判断
    for (const m of src.matchAll(/^contextBridge\.exposeInMainWorld\(|^if \(inMainFrame\) contextBridge\.exposeInMainWorld\(/gm)) {
      assert.ok(m[0].startsWith('if (inMainFrame)') || src.includes('if (process.isMainFrame !== true) return'), f + '：主窗口的桥没过主框架判断')
    }
  }
})

test('两个 preload 在子框架里拦 javascript: 孙框架，主世界脚本一字不差（PR #2416 复核 #1）', () => {
  const block = (f) => {
    const src = fs.readFileSync(path.join(__dirname, '../preload', f), 'utf8')
    const start = src.indexOf('contextBridge.executeInMainWorld({ args: [process.isMainFrame !== true]')
    assert.ok(start > 0, f + '：主世界脚本要拿到「是不是子框架」')
    return src.slice(start, src.indexOf('\n} })', start))
  }
  const a = block('preload.js')
  assert.strictEqual(block('captcha-webview-preload.js'), a)
  assert.ok(a.includes('new MutationObserver(sweep)') && a.includes("'iframe[src],frame[src]'") && a.includes('Element.prototype.attachShadow = function'))
})
