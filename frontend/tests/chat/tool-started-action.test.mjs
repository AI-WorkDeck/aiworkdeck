// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// A paid tool in the chat has to be announced to the page when it starts, so
// that its price can be shown (dev-board#2827, point 6). Old chats loaded from
// history have already been paid for and must stay silent.
import test from 'node:test'
import assert from 'node:assert/strict'
import { buildAgentStreamFactory } from '../_lib/agent-stream-factory.mjs'

const CALL = '<process name="法规检索"><tool_code>law_search({"query":"定金"})</tool_code></process>'

function stream() {
  const s = buildAgentStreamFactory({ expose: 'handleEvent, currentAssistantBubble, createAssistantBubble, processTextStream' })
  const bubble = s.createAssistantBubble()
  bubble.isStreaming = true
  s.bubbles.value.push(bubble)
  s.currentAssistantBubble.value = s.bubbles.value[0]
  const actions = []
  s.onClientAction(action => { actions.push(action) })
  return { s, started: () => actions.filter(a => a.action === 'tool_started') }
}

test('a live tool call is announced once, with its name, even when it arrives in pieces', () => {
  const { s, started } = stream()
  for (const char of CALL) s.handleEvent('text_delta', JSON.stringify({ content: char }))
  assert.deepEqual(started(), [{ action: 'tool_started', tool: 'law_search' }])
})

test('a tool call loaded from history is not announced', () => {
  const { s, started } = stream()
  s.processTextStream(CALL, true)
  assert.deepEqual(started(), [])
})
