// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2491：没有 WebGL 时不启动引擎，带 EDITOR_NO_WEBGL 失败。引擎请求的是 "webgl"（WebGL 1，
// emscripten GL.createContext），探针只用临时 canvas，绝不碰 #qtcanvas。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { hasEngineWebGL, EDITOR_NO_WEBGL } from '../../src/composables/zetaOfficeWebGL.js'
import { bootZetaOffice } from '../../src/composables/zetaOfficeBoot.js'

function probeCanvas(ctx) {
  const asked = []
  return { asked, make: () => ({ getContext(kind) { asked.push(kind); return typeof ctx === 'function' ? ctx(kind) : ctx } }) }
}

test('hasEngineWebGL asks for the context the engine requests ("webgl") and releases it', () => {
  let lost = 0
  const gl = { getExtension: (n) => (n === 'WEBGL_lose_context' ? { loseContext: () => { lost++ } } : null) }
  const c = probeCanvas((k) => (k === 'webgl' ? gl : null))
  assert.equal(hasEngineWebGL(c.make), true)
  assert.deepEqual(c.asked, ['webgl'])
  assert.equal(lost, 1)
})

test('hasEngineWebGL is false when the browser gives no WebGL, throws, or has no canvas', () => {
  assert.equal(hasEngineWebGL(probeCanvas(null).make), false)
  assert.equal(hasEngineWebGL(probeCanvas(() => { throw new Error('blocked') }).make), false)
  assert.equal(hasEngineWebGL(() => null), false)
  assert.equal(hasEngineWebGL(() => { throw new Error('no document') }), false)
})

test('bootZetaOffice does not start the engine without WebGL and fails with EDITOR_NO_WEBGL', async () => {
  const realFetch = globalThis.fetch
  let fetched = 0
  globalThis.fetch = async () => { fetched++; throw new Error('must not fetch') }
  const qtcanvas = { id: 'qtcanvas', getContext() { throw new Error('the engine canvas must not be probed') } }
  const logs = []
  try {
    await assert.rejects(
      bootZetaOffice({ canvas: qtcanvas, createProbeCanvas: probeCanvas(null).make, fontUrls: ['/cjk.ttc'], onLog: (m) => logs.push(m) }),
      (e) => e.code === EDITOR_NO_WEBGL && e.code === 'EDITOR_NO_WEBGL')
  } finally { globalThis.fetch = realFetch }
  assert.equal(fetched, 0, 'no font or engine download starts')
  assert.ok(logs.some((m) => /WebGL unavailable/.test(m)))
})

test('bootZetaOffice proceeds past the check when WebGL is present', async () => {
  const realFetch = globalThis.fetch
  let fetched = 0
  globalThis.fetch = async () => { fetched++; throw new Error('stop here') }
  try {
    // 过了 WebGL 检查就开始拉字体（这里让它失败即可，只证明没被挡住）
    const p = bootZetaOffice({ canvas: { id: 'qtcanvas' }, createProbeCanvas: probeCanvas({}).make, fontUrls: ['/cjk.ttc'] })
    await Promise.race([p.catch(() => {}), new Promise((r) => setTimeout(r, 50))])
  } finally { globalThis.fetch = realFetch }
  assert.ok(fetched >= 1)
})
