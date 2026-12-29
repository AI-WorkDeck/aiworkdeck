// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// QA rc-0.94.0 N1: an AI send failed with "Could not connect to the AI WorkDeck server" (the backend's account call
// timed out before it stored anything) and Retry on the error card never reached the backend. Retry runs the
// regenerate chain, whose first step is a server rollback; with nothing stored there is nothing to roll back (403/400),
// the chain stops, and nothing is resent.
// Fix: when the server answered but did not accept the send, the user bubble is marked sendRejected, and the resend
// skips the server rollback (local trim + resend only, so the question is not shown twice).
// A dropped connection is ambiguous (the server may have stored it), so it keeps the rollback path.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { nextTick } from 'vue'
import { buildAgentStreamFactory } from '../_lib/agent-stream-factory.mjs'
import { needsServerRollback } from '../../src/utils/agentRunControl.js'

async function flush() {
  for (let i = 0; i < 5; i++) {
    await new Promise((resolve) => setImmediate(resolve))
    await nextTick()
  }
}

function harness(chat) {
  globalThis.window = { addEventListener: () => {} }
  globalThis.document = { visibilityState: 'visible', addEventListener: () => {} }
  globalThis.fetch = async (url, init) => {
    if (String(url).includes('/api/agent/connect/')) {
      return { ok: true, status: 200, body: { getReader: () => ({ read: () => new Promise(() => {}) }) } }
    }
    if (String(url).includes('/api/agent/chat')) return chat(init)
    return { ok: true, status: 200, json: async () => [] }
  }
  return buildAgentStreamFactory({ promptAccountAction: () => {} })
}

const userBubble = (s) => s.bubbles.value.find((b) => b.role === 'USER')

test('server answered but refused the send (account call timed out) → user bubble marked sendRejected', async () => {
  const s = harness(() => ({
    ok: true, status: 200,
    json: async () => ({ code: 1, kind: 'NETWORK', message: 'Could not connect to the AI WorkDeck server' }),
  }))
  try {
    await s.sendMessage({ prompt: '把合同的期限加进日程', projectId: 1 })
    await flush()
    assert.equal(userBubble(s)?.sendRejected, true)
    // confirmRollback refuses to resend a bubble without an activeContext snapshot (null = no document is fine)
    assert.notEqual(userBubble(s)?.activeContext, undefined)
    assert.ok(s.bubbles.value.find((b) => b.role === 'ASSISTANT')?.errorNotice, 'error card shown')
  } finally { s.resetSSE() }
})

test('accepted send is not marked', async () => {
  const s = harness(() => ({
    ok: true, status: 200,
    json: async () => ({ data: { status: 'accepted', messageId: 'm-1', state: 'applied', submissionMode: 'steer' } }),
  }))
  try {
    await s.sendMessage({ prompt: '你好', projectId: 1 })
    await flush()
    assert.notEqual(userBubble(s)?.sendRejected, true)
  } finally { s.resetSSE() }
})

// dev-board#2588: owner decision — the client never sends its time zone. Do not add it back.
test('the chat request body carries nothing about the time zone', async () => {
  let body = null
  const s = harness((init) => {
    body = JSON.parse(init.body)
    return { ok: true, status: 200, json: async () => ({ data: { status: 'accepted', messageId: 'm-1', state: 'applied', submissionMode: 'steer' } }) }
  })
  try {
    await s.sendMessage({ prompt: '你好', projectId: 1 })
    await flush()
    assert.equal(body.message, '你好')
    assert.deepEqual(Object.keys(body).filter((key) => /time_?zone|utc_?offset|^tz$/i.test(key)), [])
  } finally { s.resetSSE() }
})

test('dropped connection is ambiguous (server may have stored it) → not marked, keeps the rollback path', async () => {
  const s = harness(() => { throw new TypeError('Failed to fetch') })
  try {
    await s.sendMessage({ prompt: '你好', projectId: 1 })
    await flush()
    assert.notEqual(userBubble(s)?.sendRejected, true)
  } finally { s.resetSSE() }
})

test('needsServerRollback: only a resend of a refused send skips the server rollback', () => {
  assert.equal(needsServerRollback({ resend: true, source: { sendRejected: true } }), false)
  assert.equal(needsServerRollback({ resend: true, source: {} }), true)
  assert.equal(needsServerRollback({ resend: true, source: null }), true)
  // plain rollback (edit and resend by hand) always goes to the server
  assert.equal(needsServerRollback({ resend: false, source: { sendRejected: true } }), true)
})

test('confirmRollback consults needsServerRollback before calling the server', () => {
  const src = readFileSync(new URL('../../src/components/ChatInterface.vue', import.meta.url), 'utf8')
  const start = src.indexOf('const confirmRollback = async')
  const body = src.slice(start, src.indexOf('const clearAttachmentDraft', start))
  const guard = body.indexOf('needsServerRollback(')
  const call = body.indexOf('rollbackConversation(')
  assert.ok(guard > 0 && call > guard, 'the server rollback must be gated by needsServerRollback')
})
