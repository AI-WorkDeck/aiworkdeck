// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'
import { fileURLToPath } from 'node:url'
import { dirname, join } from 'node:path'

import { generateTtsAudio as pluginGenerateTtsAudio } from '../../plugin-app/voice/api.js'
import { createTtsReader } from '../../src/utils/ttsReader.js'

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..', '..', '..')
const apiSrc = readFileSync(join(ROOT, 'frontend/src/services/api.js'), 'utf8')
const paneSrc = readFileSync(join(ROOT, 'frontend/src/components/EasyVoicePane.vue'), 'utf8')
const ttsSvcSrc = readFileSync(join(ROOT, 'backend/src/main/java/com/checkba/service/TtsService.java'), 'utf8')
const sdkSrc = readFileSync(join(ROOT, 'official-plugins/baoqingtian/web/awd-plugin-sdk.js'), 'utf8')

test('generateTtsAudio timeout exceeds backend cold-start read timeout', () => {
  const fnMatch = apiSrc.match(/export function generateTtsAudio[\s\S]*?\n\}/)
  assert.ok(fnMatch, 'generateTtsAudio must exist in api.js')
  const timeoutMatch = fnMatch[0].match(/timeout\s*:\s*(\d+)/)
  assert.ok(timeoutMatch, 'generateTtsAudio must set an explicit timeout above uni default 60s')
  const frontendTimeoutMs = Number(timeoutMatch[1])

  const backendDefault = ttsSvcSrc.match(/DEFAULT_READ_TIMEOUT_MS\s*=\s*([\d_]+)/)
  assert.ok(backendDefault, 'TtsService must declare DEFAULT_READ_TIMEOUT_MS')
  const backendTimeoutMs = Number(backendDefault[1].replaceAll('_', ''))

  assert.ok(backendTimeoutMs >= 180_000, `backend read timeout (${backendTimeoutMs}ms) must cover model cold start (180s)`)
  assert.ok(frontendTimeoutMs > backendTimeoutMs && frontendTimeoutMs <= 300_000,
    `frontend timeout (${frontendTimeoutMs}ms) must exceed backend (${backendTimeoutMs}ms) and stay <= 300000ms`)
})

test('EasyVoicePane renders 4091 local-service-busy message in panel and toast', () => {
  assert.match(paneSrc, /readingErrorText\s*:\s*''/, 'EasyVoicePane data must track readingErrorText')
  assert.match(paneSrc, /readingErrorText\s*\|\|\s*\$t\(/, 'reading-error alert must prefer readingErrorText over generic hint')
  assert.match(paneSrc, /error\.code\s*===\s*4091/, 'onError must recognize code 4091 local service busy')
  assert.match(paneSrc, /state\.status\s*===\s*'playing'[\s\S]{0,120}readingErrorText\s*=\s*''/,
    'readingErrorText must clear once playback starts')
})

test('db#2248: voice plugin SDK bridge forwards timeoutMs > 180s so a 70s 4091 reply reaches ttsReader without 60s SDK cutoff', async () => {
  const timers = []
  const posts = []
  const listeners = []
  let now = 0
  const w = {}
  w.window = w
  w.self = w
  w.parent = { postMessage: (m) => posts.push(m) }
  w.addEventListener = (t, h) => { if (t === 'message') listeners.push(h) }
  w.removeEventListener = () => {}
  w.document = {
    readyState: 'complete',
    addEventListener() {},
    documentElement: { style: { setProperty() {} }, setAttribute() {}, classList: { add() {}, remove() {}, toggle() {} }, dataset: {} },
    querySelector: () => null,
    querySelectorAll: () => [],
    createElement: () => ({ style: {}, appendChild() {} }),
    head: { appendChild() {} },
    body: null,
  }
  w.setTimeout = (h, ms) => { const t = { h, at: now + ms, unref() {} }; timers.push(t); return t }
  w.clearTimeout = (t) => { if (t) t.dead = true }
  w.location = { search: '', href: 'http://x/', origin: 'http://x' }
  w.console = console
  w.navigator = { language: 'zh-CN' }
  vm.createContext(w)
  vm.runInContext(sdkSrc, w)

  const prevWindow = globalThis.window
  globalThis.window = w
  try {
    let receivedError = null
    let receivedAtMs = -1
    const reader = createTtsReader({
      generate: pluginGenerateTtsAudio,
      onChange: () => {},
      onError: (err) => { receivedError = err; receivedAtMs = now },
    })
    const startPromise = reader.start({ text: '第一条测试内容', voice: 'zf_001' })
    const req = posts.find((m) => m.method === 'services.request')
    assert.ok(req, 'voice plugin must issue services.request through awd-plugin-sdk')
    const reqTimer = timers.find((t) => !t.dead)
    assert.ok(reqTimer && reqTimer.at > 180000 && reqTimer.at <= 300000,
      `SDK bridge timeout (${reqTimer?.at}ms) must exceed 180000ms and stay within 300000ms cap`)

    // Host replies at t=70s with 4091 (after the old 60s SDK default would have timed out & cancelled)
    timers.push({
      at: 70000,
      h: () => listeners.forEach((h) => h({
        source: w.parent,
        data: { awd: 1, type: 'result', seq: req.seq, ok: false, error: { code: 4091, message: '语音组件响应较慢' } },
      })),
    })

    for (;;) {
      const next = timers.filter((t) => !t.dead).sort((a, b) => a.at - b.at)[0]
      if (!next || next.at > 250000) break
      next.dead = true
      now = next.at
      next.h()
      await new Promise((r) => setImmediate(r))
      if (receivedError) break
    }
    await startPromise

    assert.ok(receivedError, 'onError must receive the 4091 error from host')
    assert.equal(receivedAtMs, 70000, 'must wait past 60s until host replies at 70s')
    assert.equal(receivedError.code, 4091, `expected 4091, got ${receivedError.code}: ${receivedError.message}`)
    assert.equal(posts.some((m) => m.method === 'services.cancel'), false,
      'must not send services.cancel at 60s before host responds')
  } finally {
    if (prevWindow === undefined) delete globalThis.window
    else globalThis.window = prevWindow
  }
})
