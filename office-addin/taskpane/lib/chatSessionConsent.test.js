// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
/**
 * 云后端要跨境单独同意时（dev-board#2650）：
 *   node --test office-addin/taskpane/lib/chatSessionConsent.test.js
 */
import test from 'node:test'
import assert from 'node:assert/strict'

const store = new Map()
globalThis.localStorage = {
  getItem: (k) => (store.has(k) ? store.get(k) : null),
  setItem: (k, v) => { store.set(k, String(v)) },
  removeItem: (k) => { store.delete(k) }
}
globalThis.Office = { context: { document: { url: 'file:///C:/cases/主合同.docx' } } }
globalThis.Word = {
  run: async (cb) => cb({ document: { body: { load() {}, text: '' } }, sync: async () => {} })
}

const { activateSession, send, messages, banner, input, sendFailed, streaming, consentRequired, acceptConsent } = await import('./chatSession.js')
const { crossBorderConsent, postDictate } = await import('./api.js')
const { t } = await import('./i18n.js')

const REFUSAL = { code: 1, kind: 'CONFLICT', reason: 'cross_border_consent_required', message: '服务端写给旧窗格的话' }
const SETTINGS = { serverUrl: 'https://cloud.example', token: 'awdt_t' }

function reply(body, status = 200) {
  return {
    ok: status < 400, status, headers: { get: () => 'application/json' },
    json: async () => body, clone() { return this }, text: async () => JSON.stringify(body)
  }
}

function backend({ agreed = false, saveFails = false } = {}) {
  const calls = { chat: [], consent: [] }
  const state = { agreed, sse: null }
  globalThis.fetch = async (url, options = {}) => {
    url = String(url)
    if (url.includes('/api/ai/history')) return reply([])
    if (url.endsWith('/api/agent/conversations')) return reply({ conversationId: 'conv-x' })
    if (url.includes('/api/agent/connect/')) {
      return { ok: true, status: 200, body: { getReader: () => ({ read: () => new Promise((resolve) => { state.sse = resolve }) }) } }
    }
    if (url.endsWith('/api/ai/cross-border-consent')) {
      calls.consent.push(options.method)
      if (saveFails) return reply({}, 500)
      if (options.method === 'POST') state.agreed = true
      return reply({ required: !state.agreed, applies: true, consentAt: state.agreed ? '2026-12-23T12:00:00Z' : '' })
    }
    if (url.endsWith('/api/agent/chat')) {
      calls.chat.push(JSON.parse(options.body).message)
      return reply(state.agreed ? { status: 'ok' } : REFUSAL)
    }
    if (url.endsWith('/api/voice/dictate')) return reply(REFUSAL)
    throw new Error(`未预期的请求: ${url}`)
  }
  return { calls, state }
}

// 留着的 SSE 连接有心跳计时器，不关掉进程不会退出
test.after(() => activateSession({ settings: { serverUrl: '', token: '' }, projectId: '' }))

test('没有同意：不再空等，出同意卡，写好的话留在输入框，没有另一条报错横幅', async () => {
  store.clear()
  const { calls } = backend()
  await activateSession({ settings: SETTINGS, projectId: 'p1' })
  input.value = '看一下第三条'
  await send()
  assert.deepEqual(calls.chat, ['看一下第三条'])
  assert.equal(consentRequired.value, true)
  assert.equal(input.value, '看一下第三条')
  assert.equal(messages.value.length, 0)
  assert.equal(streaming.value, false)
  assert.equal(banner.value, '')
  assert.equal(sendFailed.value, false)
})

test('同意后：先记下，再把同一句话发出去', async () => {
  store.clear()
  const { calls } = backend()
  await activateSession({ settings: SETTINGS, projectId: 'p2' })
  input.value = '看一下第三条'
  await send()
  assert.equal(await acceptConsent(), true)
  assert.deepEqual(calls.consent, ['POST'])
  assert.deepEqual(calls.chat, ['看一下第三条', '看一下第三条'])
  assert.equal(consentRequired.value, false)
  assert.equal(input.value, '')
  assert.equal(messages.value[0].text, '看一下第三条')
})

test('没记上：卡片还在，话不发出去', async () => {
  store.clear()
  const { calls } = backend({ saveFails: true })
  await activateSession({ settings: SETTINGS, projectId: 'p3' })
  input.value = '看一下第三条'
  await send()
  assert.equal(await acceptConsent(), false)
  assert.equal(consentRequired.value, true)
  assert.equal(calls.chat.length, 1)
  assert.equal(input.value, '看一下第三条')
})

test('换账户或项目：上一个人的同意卡不留下', async () => {
  store.clear()
  backend()
  await activateSession({ settings: SETTINGS, projectId: 'p4' })
  input.value = 'x'
  await send()
  assert.equal(consentRequired.value, true)
  await activateSession({ settings: { ...SETTINGS, token: 'awdt_other' }, projectId: 'p4' })
  assert.equal(consentRequired.value, false)
})

test('任务跑到一半撤回：气泡说清楚，同时出卡', async () => {
  store.clear()
  const { state } = backend({ agreed: true })
  await activateSession({ settings: SETTINGS, projectId: 'p5' })
  input.value = '改完全文'
  await send()
  state.sse({ done: false, value: new TextEncoder().encode(`event: error\ndata: ${JSON.stringify(REFUSAL)}\n\n`) })
  await new Promise((r) => setTimeout(r, 20))
  assert.equal(consentRequired.value, true)
  assert.equal(messages.value.at(-1).error, t('consentCardTitle'))
  assert.equal(streaming.value, false)
})

test('听写被拒带着原因；旧后端没有这个端点时不出入口', async () => {
  backend()
  await assert.rejects(postDictate(SETTINGS, { audioBase64: 'AA==', format: 'wav', durationMs: 900 }),
    (e) => e.reason === 'cross_border_consent_required')
  globalThis.fetch = async () => reply({}, 404)
  assert.equal(await crossBorderConsent(SETTINGS), null)
  globalThis.fetch = async () => reply({ required: false, consentAt: '' })
  assert.equal(await crossBorderConsent(SETTINGS), null)
})
