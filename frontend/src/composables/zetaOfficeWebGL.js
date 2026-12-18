// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// WebGL 前置检查（dev-board#2491）。LOWA 引擎（Qt5 WASM）只经 WebGL 画画：emscripten 的
// GL.createContext 调的是 canvas.getContext("webgl", …)（WebGL 1）。Chrome 159 起，没有
// GPU 的机器（虚拟机、远程桌面、关了硬件加速）不再给页面软件 WebGL，引擎线程在
// _glGetString 里抛异常：Word 画布空白，PPT 编辑把引擎弄崩。所以引擎启动前先探一下，
// 没有 WebGL 就不启动，向宿主报 EDITOR_NO_WEBGL。
//
// 探针用一块临时 canvas，绝不碰 #qtcanvas：在它上面 getContext 会占住那块画布，引擎
// 之后就拿不到（也不能再 transferControlToOffscreen）。探完立即释放上下文。

export const EDITOR_NO_WEBGL = 'EDITOR_NO_WEBGL'

/**
 * 引擎要的 WebGL（"webgl"，WebGL 1）在这个页面里拿不拿得到。
 * @param {() => {getContext: Function} | null} [createCanvas] 测试注入；缺省建一块 DOM canvas。
 */
export function hasEngineWebGL(createCanvas) {
  let canvas = null
  try {
    canvas = createCanvas ? createCanvas() : (typeof document !== 'undefined' ? document.createElement('canvas') : null)
  } catch (e) { return false }
  if (!canvas || typeof canvas.getContext !== 'function') return false
  let gl = null
  try { gl = canvas.getContext('webgl') } catch (e) { gl = null }
  if (!gl) return false
  try { const lose = gl.getExtension && gl.getExtension('WEBGL_lose_context'); if (lose) lose.loseContext() } catch (e) { /* 释放失败无害 */ }
  return true
}

/** 没有 WebGL 时 bootZetaOffice 抛出的错误（带 code，客体页据此报给宿主）。 */
export function noWebGLError() {
  const e = new Error('WebGL is unavailable in this browser; the document engine was not started')
  e.code = EDITOR_NO_WEBGL
  return e
}
