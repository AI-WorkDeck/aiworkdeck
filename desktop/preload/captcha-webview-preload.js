// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// captcha-webview-preload.js —— 国际站人机验证托管页（官网 /captcha-embed）跑在
// <webview> 里时的消息桥（dev-board#863）。
//
// 为什么不是 iframe：主窗口 webPreferences.webSecurity=false，这种 WebContents 里嵌的
// Cloudflare Turnstile 挑战帧会被 Chromium 以「bad IPC message, reason 1」杀掉渲染进程，
// 控件卡死（错误码 300030），永远拿不到 token（2026-09-23 真桌面壳实测；同一页面放进
// webSecurity 开着的 WebContents，6 秒出 token）。<webview> 是独立的 guest WebContents，
// web security 默认开着，所以托管页改挂在这里。
//
// 托管页的契约不变：它往 `window.parent` postMessage。在 webview 里它是顶层页，
// window.parent 就是它自己，所以消息投到它自己的 window 上——这里在同一个 window 上
// 截住，经 sendToHost 交给宿主；宿主发来的 reset / get-token 再 postMessage 回这个
// window（托管页只认 `e.source === window.parent`，在顶层页上恰好成立）。
//
// contextIsolation 开着，页面拿不到 ipcRenderer：只有这里能往宿主发消息，
// 被跳走的页面也伪造不了（宿主另按 origin 再判一次）。

const { contextBridge, ipcRenderer } = require('electron')

// Turnstile 的挑战帧（challenges.cloudflare.com 子框架）会建 RTCPeerConnection 并做 ICE 收集，
// 网络服务进程随即在 0.0.0.0/:: 上绑 UDP，macOS 防火墙弹「AI WorkDeck Helper 想接受传入连接」
// （dev-board#2506 复核，真 Turnstile 实测；拿掉之后照样出 token）。这个 webview 开了
// nodeIntegrationInSubFrames（navigation-guard.js），本文件在每个框架的页面脚本之前跑：
// 每个框架都拿掉构造器，下面的消息桥只给顶层托管页。
contextBridge.executeInMainWorld({ args: [process.isMainFrame !== true], func: (subFrame) => {
  delete window.RTCPeerConnection; delete window.webkitRTCPeerConnection
  if (!subFrame) return // 主框架是本应用自己的页面，不跑第三方脚本
  // 子框架（插件 iframe、Turnstile 挑战帧）：页面脚本用 javascript: URL 起的孙框架
  // （<iframe src="javascript:...">）里 preload 不跑，新文档又有原生构造器（PR #2416 复核 #1）。
  // 这种 URL 排到下一个任务才执行，观察者的微任务先到：src 是 javascript: 的 <iframe>/<frame>
  // 直接摘下 DOM，排着的执行随之取消。尽力而为：声明式 shadow DOM（<template shadowrootmode>）里的
  // 看不到。用到的原生方法先存下，页面脚本改原型改不到这里。见 eng-infra.md「启动不在网卡上开端口」。
  try {
    const apply = Reflect.apply
    const getAttribute = Element.prototype.getAttribute
    const remove = Element.prototype.remove
    const nativeAttachShadow = Element.prototype.attachShadow
    const length = Object.getOwnPropertyDescriptor(NodeList.prototype, 'length').get
    const exec = RegExp.prototype.exec
    const observe = MutationObserver.prototype.observe
    const fragmentQuery = DocumentFragment.prototype.querySelectorAll
    // URL 解析器会去掉开头的控制字符/空格、忽略中间的 Tab/换行
    const js = new RegExp('^[\\u0000-\\u0020]*' + 'javascript:'.split('').join('[\\t\\n\\r]*'), 'i')
    const roots = []
    const sweep = () => {
      for (let r = 0; r < roots.length; r++) {
        const frames = apply(roots[r][1], roots[r][0], ['iframe[src],frame[src]'])
        for (let i = apply(length, frames, []) - 1; i >= 0; i--) {
          if (apply(exec, js, [apply(getAttribute, frames[i], ['src'])]) !== null) apply(remove, frames[i], [])
        }
      }
    }
    const mo = new MutationObserver(sweep)
    const watch = (root, query) => {
      roots[roots.length] = [root, query]
      apply(observe, mo, [root, { childList: true, subtree: true, attributes: true, attributeFilter: ['src'] }])
    }
    watch(document, Document.prototype.querySelectorAll)
    Element.prototype.attachShadow = function attachShadow(init) {
      const root = apply(nativeAttachShadow, this, [init])
      watch(root, fragmentQuery)
      return root
    }
  } catch (_) { /* 尽力而为：构造器已经拿掉 */ }
} })
if (process.isMainFrame !== true) return // 拿不到时按子框架处理（不装桥）

const CHANNEL = 'awd-captcha'
const SOURCE = 'awd-captcha'
// 页面 → 父：只转这几种；父 → 页面：只收这两种（见 frontend/src/utils/captchaEmbedCore.js）
const TO_HOST = new Set(['ready', 'token', 'error', 'size', 'disabled'])
const TO_PAGE = new Set(['reset', 'get-token'])

window.addEventListener('message', (e) => {
  // 只认页面投给自己的：Cloudflare 子框架也往这个 window 发消息，source 是它们自己
  if (e.source !== window) return
  if (e.origin !== window.location.origin) return
  const d = e.data
  if (!d || typeof d !== 'object' || d.source !== SOURCE || !TO_HOST.has(d.type)) return
  let data
  try { data = JSON.parse(JSON.stringify(d)) } catch (err) { return }
  ipcRenderer.sendToHost(CHANNEL, { origin: window.location.origin, data })
})

ipcRenderer.on(CHANNEL, (_evt, msg) => {
  if (!msg || typeof msg !== 'object' || msg.source !== SOURCE || !TO_PAGE.has(msg.type)) return
  window.postMessage({ source: SOURCE, type: msg.type }, window.location.origin)
})
