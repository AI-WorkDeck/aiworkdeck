// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 真 Electron 核对：页面建一个 RTCPeerConnection（Cloudflare 人机验证挑战页就会建）之后，
// 本应用的任何进程都不能在非回环地址上开监听/UDP 端口。默认 Chromium 会让网络服务进程
// （AI WorkDeck Helper）为 mDNS 在所有网卡上绑 UDP *:5353，macOS 防火墙就弹「想接受传入连接」。
// 按 main.js 的同一组启动开关（chromium-features.js + webrtc-policy.js）运行；
// 对照：PROBE_CONTROL=1 不应用开关，应能看到非回环端口（证明探针本身有效）。
// 只用本地合成页面，不设 ICE 服务器，不发任何外网请求；窗口不显示。
const { app, BrowserWindow } = require('electron')
const { execFileSync } = require('node:child_process')
const fs = require('node:fs')
const os = require('node:os')
const path = require('node:path')

const control = process.env.PROBE_CONTROL === '1'
if (!control) {
  require('../main/chromium-features').applyChromiumSwitches(app)
  require('../main/webrtc-policy').installWebRtcPolicy(app)
}
const root = fs.mkdtempSync(path.join(process.env.RUNNER_TEMP || os.tmpdir(), 'awd-webrtc-no-listen-'))
app.setPath('userData', path.join(root, 'userData'))

function isLoopback(addr) {
  return /^(127\.|\[?::1\]?$|localhost$)/.test(addr)
}

// 本应用全部进程（主进程、网络服务、GPU、渲染）上的非回环监听/UDP 端口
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

const deadline = setTimeout(() => { console.error('webrtc-no-listen: timed out'); app.exit(1) }, 60000)
app.whenReady().then(async () => {
  const page = path.join(root, 'page.html')
  fs.writeFileSync(page, '<!doctype html><title>webrtc-no-listen</title><p>synthetic</p>')
  const w = new BrowserWindow({ show: false })
  await w.loadFile(page)
  const before = exposedSockets()
  await w.webContents.executeJavaScript(`(async () => {
    window._pc = new RTCPeerConnection({ iceServers: [] })
    window._pc.createDataChannel('probe')
    await window._pc.createOffer()
  })()`)
  let exposed = []
  for (let i = 0; i < 6; i++) { // 端口在网络服务进程里异步打开，等最多 3 秒
    await new Promise((r) => setTimeout(r, 500))
    exposed = exposedSockets()
    if (exposed.length) break
  }
  clearTimeout(deadline)
  console.log(JSON.stringify({ control, platform: process.platform, before: before.length, exposed }, null, 1))
  app.exit((exposed.length > 0) === control ? 0 : 1)
})
