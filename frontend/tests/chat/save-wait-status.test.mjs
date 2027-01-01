// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2407: while the backend waits for the save that holds the AI's last write (up to 20 s), the chat shows
// a status line instead of silence; it clears when the wait ends and at the end of the turn, whatever the outcome.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { buildAgentStreamFactory } from '../_lib/agent-stream-factory.mjs'

function stream() {
  const s = buildAgentStreamFactory({ expose: 'handleEvent, createAssistantBubble, currentAssistantBubble, saveWaiting' })
  const bubble = s.createAssistantBubble()
  bubble.isStreaming = true
  test.after(() => s.resetSSE())
  s.bubbles.value.push(bubble)
  s.currentAssistantBubble.value = bubble
  return s
}

test('save_wait turns the status on and off', () => {
  const s = stream()
  assert.equal(s.saveWaiting.value, false)
  s.handleEvent('save_wait', '{"waiting":true}')
  assert.equal(s.saveWaiting.value, true)
  s.handleEvent('save_wait', '{"waiting":false}')
  assert.equal(s.saveWaiting.value, false)
})

for (const end of ['bubble_end', 'error', 'cancelled']) {
  test(`the status clears at ${end} even if the off event was lost`, () => {
    const s = stream()
    s.handleEvent('save_wait', '{"waiting":true}')
    s.handleEvent(end, end === 'error' ? 'boom' : '{"status":"finished"}')
    assert.equal(s.saveWaiting.value, false)
  })
}

test('a malformed save_wait never leaves the status on', () => {
  const s = stream()
  s.handleEvent('save_wait', '{"waiting":true}')
  s.handleEvent('save_wait', 'not json')
  assert.equal(s.saveWaiting.value, false)
})

test('the chat renders the status line from the shared key, in every locale', () => {
  const vue = readFileSync(new URL('../../src/components/ChatInterface.vue', import.meta.url), 'utf8')
  assert.match(vue, /v-if="saveWaiting && isStreaming && !conversationOpening"[^>]*role="status"[^>]*>\s*<text>\{\{ \$t\('chat\.saveWaiting'\) \}\}<\/text>/)
})
