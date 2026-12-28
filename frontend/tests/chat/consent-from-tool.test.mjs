// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2863: a tool that needs official AI while the cross-border consent is missing opens the consent
// question once. A turn refused at the start already shows the consent card in its bubble: no second question.
import test from 'node:test'
import assert from 'node:assert/strict'
import { buildAgentStreamFactory } from '../_lib/agent-stream-factory.mjs'

const REFUSAL = { code: 1, kind: 'CONFLICT', reason: 'cross_border_consent_required', message: 'x' }

function stream(t) {
  const emitted = []
  const before = globalThis.uni
  globalThis.uni = { ...before, $emit: (name) => emitted.push(name) }
  const s = buildAgentStreamFactory({ expose: 'handleEvent, createAssistantBubble, currentAssistantBubble' })
  t.after(() => { s.resetSSE(); globalThis.uni = before })
  const bubble = s.createAssistantBubble()
  bubble.isStreaming = true
  s.bubbles.value.push(bubble)
  s.currentAssistantBubble.value = bubble
  return { s, asked: () => emitted.filter(n => n === 'awd:consent-required').length }
}

test('a tool refused for want of the consent asks once', (t) => {
  const { s, asked } = stream(t)
  s.handleEvent('account_action_required', JSON.stringify(REFUSAL))
  assert.equal(asked(), 1)
})

test('other account reasons do not open the consent question', (t) => {
  const { s, asked } = stream(t)
  s.handleEvent('account_action_required', JSON.stringify({ ...REFUSAL, reason: 'insufficient_balance' }))
  assert.equal(asked(), 0)
})

test('a turn refused at the start keeps to the card in the bubble', (t) => {
  const { s, asked } = stream(t)
  s.handleEvent('error', JSON.stringify(REFUSAL))
  assert.equal(asked(), 0)
})
