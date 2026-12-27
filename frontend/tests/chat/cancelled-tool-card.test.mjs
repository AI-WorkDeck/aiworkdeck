// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2867: a tool step the backend reports as not executed (<tool_output status="CANCELLED">) must leave
// "loading". Results attach to the first card still loading, so a card stuck there takes the next step's result.
import test from 'node:test'
import assert from 'node:assert/strict'
import { buildAgentStreamFactory } from '../_lib/agent-stream-factory.mjs'

test('a cancelled step settles, and the next result lands on its own card', () => {
  const s = buildAgentStreamFactory({ expose: 'handleEvent, createAssistantBubble, currentAssistantBubble' })
  test.after(() => s.resetSSE())
  const bubble = s.createAssistantBubble()
  bubble.isStreaming = true
  s.bubbles.value.push(bubble)
  s.currentAssistantBubble.value = bubble
  const send = (content) => s.handleEvent('text_delta', JSON.stringify({ content }))
  const tools = () => bubble.processes.flatMap((p) => p.items).filter((i) => i.type === 'tool')

  send('<process name="A"><tool_code>read_file({"path":"a"})</tool_code>')
  send('<tool_output status="CANCELLED">Not executed</tool_output></process>')
  assert.equal(tools()[0].status, 'error')

  send('<process name="B"><tool_code>read_file({"path":"b"})</tool_code>')
  send('<tool_output status="SUCCESS">body of b</tool_output></process>')
  assert.deepEqual(tools().map((t) => t.status), ['error', 'success'])
  assert.match(tools()[0].output, /Not executed/)
  assert.doesNotMatch(tools()[0].output, /body of b/)
  assert.match(tools()[1].output, /body of b/)
})
