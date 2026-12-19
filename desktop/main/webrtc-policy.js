// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// WebRTC 的 IP 处理策略。Chromium 默认会为 ICE 在每块网卡上绑 UDP 端口；这些端口开在网络服务
// 进程（AI WorkDeck Helper）里，macOS 防火墙会弹「想接受传入连接」。chromium-features.js 关掉了
// mDNS 隐藏本机 IP，这里同时防止本机 IP 暴露给第三方脚本（人机验证、风控指纹）。
// - 本应用自己的界面（主窗口、编辑器与人机验证 webview 等）：不走非代理 UDP。注意这挡不住 ICE 收集时
//   在 0.0.0.0/:: 上绑的通配 UDP；那一步靠 preload 在每个框架拿掉 RTCPeerConnection（见 preload.js）；
// - 浏览器面板：用户自己浏览的网页可能要视频会议/在线庭审，保留 WebRTC，只走默认路由的公网网卡，
//   不暴露局域网地址。
const APP_CONTENT_POLICY = 'disable_non_proxied_udp'
const BROWSER_PANEL_POLICY = 'default_public_interface_only'

function setPolicy(contents, policy) {
  try {
    contents.setWebRTCIPHandlingPolicy(policy)
  } catch (e) {
    // 已销毁的 webContents
  }
}

function installWebRtcPolicy(app) {
  app.on('web-contents-created', (_event, contents) => setPolicy(contents, APP_CONTENT_POLICY))
}

function applyBrowserPanelPolicy(contents) {
  setPolicy(contents, BROWSER_PANEL_POLICY)
}

module.exports = { APP_CONTENT_POLICY, BROWSER_PANEL_POLICY, installWebRtcPolicy, applyBrowserPanelPolicy }
