// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 启动期 Chromium 特性开关（必须在 app ready 之前设）。
//
// PdfInk2（dev-board#1969）：内置 PDF 查看器的批注/签名墨迹工具。画上去的笔迹只存在于当前
// 查看器里，宿主没有把它写回项目文件的通路，关标签也不提示——律师在这里「签了字」再打开就没了。
// 宁可不给这个工具，也不让它静默丢数据；接通保存之前不要重新打开。
//
// WebRtcHideLocalIpsWithMdns：页面里只要建一个 RTCPeerConnection（人机验证页的 Cloudflare 挑战
// 脚本就会建），网络服务进程（AI WorkDeck Helper）就起 mDNS 应答器，在所有网卡上绑 UDP *:5353，
// macOS 防火墙随即弹「AI WorkDeck Helper 想接受传入连接」。本机界面不用 WebRTC；关掉它之后
// 本机 IP 不再靠 mDNS 隐藏，改由 webrtc-policy.js 的 IP 处理策略兜住（两者必须一起改）。
const DISABLED_FEATURES = ['PdfInk2', 'WebRtcHideLocalIpsWithMdns']

function applyChromiumSwitches(app) {
  app.commandLine.appendSwitch('disable-features', DISABLED_FEATURES.join(','))
}

module.exports = { DISABLED_FEATURES, applyChromiumSwitches }
