// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2537：空白文档里的第一条消息。空正文不是「按哈希取缓存」的请求——
// 带上 SHA-256('') 的话，后端会去缓存里找一份从未存过的空正文，回 409，重发同一形状再 409。
import test from 'node:test'
import assert from 'node:assert/strict'
import { webcrypto } from 'node:crypto'
if (!globalThis.crypto?.subtle) Object.defineProperty(globalThis, 'crypto', { value: webcrypto, configurable: true })
const store = new Map()
globalThis.localStorage = {
  getItem: k => store.get(k) ?? null,
  setItem: (k, v) => store.set(k, String(v)),
  removeItem: k => store.delete(k)
}
globalThis.Office = { context: { document: { url: 'file:///test/empty-doc.docx' } } }
globalThis.Word = {
  run: async cb => cb({ document: { body: { load() {}, text: '' } }, sync: async () => {} })
}
const { activateSession, send, messages, stop, banner } = await import('./chatSession.js')
const { hashContent } = await import('./hostBridge.js')
const SETTINGS = { serverUrl: 'https://cloud.example', token: 'test-token' }
const json = (body, status = 200) => ({ ok: status === 200, status, json: async () => body })

test('hashContent gives no hash for empty content (nothing to look up)', async () => {
  assert.equal(await hashContent(''), '')
  assert.equal(await hashContent(undefined), '')
  assert.match(await hashContent('甲'), /^[0-9a-f]{64}$/)
})

test('first message on an empty Word document is sent once, as an empty body without a hash', async () => {
  const originalFetch = globalThis.fetch
  const requests = []
  globalThis.fetch = async (url, options = {}) => {
    if (url.includes('/api/ai/history')) return json([])
    if (url.endsWith('/api/agent/conversations')) return json({ conversationId: 'empty-doc' })
    if (url.includes('/api/agent/connect/')) {
      return { ok: true, status: 200, body: { getReader: () => ({ read: () => new Promise(() => {}) }) } }
    }
    if (url.endsWith('/api/agent/chat')) {
      const body = JSON.parse(options.body)
      requests.push(body)
      // 与后端（修复前）同一判据：没有非空正文、却带了哈希 → 按哈希取缓存，未命中即 409
      const ctx = body.activeContext || {}
      if (!ctx.inlineContent && ctx.inlineContentHash) {
        return json({ code: 'INLINE_CONTENT_CACHE_MISS', retryWithInlineContent: true }, 409)
      }
      return json({ status: 'ok' })
    }
    if (url.includes('/api/agent/cancel/')) return json({ cancelled: false })
    throw new Error('Unexpected request: ' + url)
  }
  try {
    await activateSession({ settings: SETTINGS, projectId: '2537' })
    await send('帮我起草一份律师函')
    assert.equal(requests.length, 1, 'exactly one POST /chat, no cache-miss retry')
    assert.equal(requests[0].activeContext.inlineContent, '')
    assert.equal(requests[0].activeContext.inlineContentHash, undefined)
    assert.equal(banner.value, '')
    assert.equal(messages.value.filter(m => m.role === 'user' && m.text === '帮我起草一份律师函').length, 1)
  } finally {
    await stop()
    globalThis.fetch = originalFetch
  }
})
