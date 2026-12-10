// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Reopen-cost (D36 follow-up): a reopened conversation restores the last platform runId so the footer
// can show the turn's charge again instead of only "N tokens this turn".
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { rememberTurnRun, recallTurnRun, forgetTurnRun, restoredTurnUsage, TURN_RUNS_SLOT, TURN_RUNS_MAX } from '../../src/utils/turnCostRuns.js'

const memory = () => { const m = new Map(); return { get: k => m.get(k), set: (k, v) => m.set(k, v), raw: m } }

test('reopen-cost: the latest platform runId per conversation is remembered and recalled', () => {
  const s = memory()
  rememberTurnRun(s, 'conv-1', 'run-a')
  rememberTurnRun(s, 'conv-2', 'run-b')
  rememberTurnRun(s, 'conv-1', 'run-c')          // a newer turn replaces the older one
  assert.equal(recallTurnRun(s, 'conv-1'), 'run-c')
  assert.equal(recallTurnRun(s, 'conv-2'), 'run-b')
  assert.equal(recallTurnRun(s, 'conv-3'), '')
  assert.equal(s.raw.get(TURN_RUNS_SLOT).length, 2)
})

test('reopen-cost: bounded, and junk or unavailable storage never throws', () => {
  const s = memory()
  for (let i = 0; i < TURN_RUNS_MAX + 20; i++) rememberTurnRun(s, 'conv-' + i, 'run-' + i)
  assert.equal(s.raw.get(TURN_RUNS_SLOT).length, TURN_RUNS_MAX)
  assert.equal(recallTurnRun(s, 'conv-0'), '', 'oldest entries drop out')
  rememberTurnRun(s, '../evil', 'run-x')
  rememberTurnRun(s, 'conv-ok', 'run with spaces')
  assert.equal(recallTurnRun(s, '../evil'), '')
  assert.equal(recallTurnRun(s, 'conv-ok'), '')
  s.raw.set(TURN_RUNS_SLOT, 'not an array')
  assert.equal(recallTurnRun(s, 'conv-1'), '')
  const broken = { get: () => { throw new Error('no storage') }, set: () => { throw new Error('full') } }
  assert.doesNotThrow(() => rememberTurnRun(broken, 'conv-1', 'run-a'))
  assert.equal(recallTurnRun(broken, 'conv-1'), '')
})

test('reopen-cost: the footer remembers the platform runId and a reopened conversation restores it', () => {
  const src = readFileSync(new URL('../../src/composables/useAgentStream.js', import.meta.url), 'utf8')
  const chat = readFileSync(new URL('../../src/components/ChatInterface.vue', import.meta.url), 'utf8')
  // remembered where both ids are settled (a new conversation's first turn has no id yet when token_usage arrives)
  assert.match(chat, /turnCost\.value = \{ settling: true \}[\s\S]{0,200}rememberTurnRun\(uniTurnRunStore, conversationId, runId\)/)
  assert.match(src, /tokenUsage\.value = restoredTurnUsage\(resp\.tokenUsage, recallTurnRun\(turnRunStore, conversationId\)\)/)
})

// patrol 1204-0900: after Roll Back / app restart a platform user saw "39,014 tokens this turn" (then 148,480):
// the metadata's whole-conversation token sum, shown in the BYOK branch because no runId was attached.
test('reopen-cost: without a remembered runId the conversation token sum is never shown as this turn', () => {
  const sum = { promptTokens: 140000, completionTokens: 8480, totalTokens: 148480 }
  assert.deepEqual(restoredTurnUsage(sum, ''), { promptTokens: 0, completionTokens: 0, totalTokens: 0 })
  assert.deepEqual(restoredTurnUsage(sum, 'run-a'), { ...sum, platform: true, runId: 'run-a' })
  assert.equal(restoredTurnUsage(undefined, 'run-a').totalTokens, 0)
})

test('reopen-cost: rollback clears the footer and forgets the rolled-back turn', () => {
  const s = memory()
  rememberTurnRun(s, 'conv-1', 'run-a')
  rememberTurnRun(s, 'conv-2', 'run-b')
  forgetTurnRun(s, 'conv-1')
  assert.equal(recallTurnRun(s, 'conv-1'), '')
  assert.equal(recallTurnRun(s, 'conv-2'), 'run-b')
  assert.doesNotThrow(() => forgetTurnRun({ get: () => { throw new Error('x') }, set: () => { throw new Error('y') } }, 'conv-1'))
  const chat = readFileSync(new URL('../../src/components/ChatInterface.vue', import.meta.url), 'utf8')
  assert.match(chat, /rollbackToMessage\(targetIndex\)\s*\n(\s*\/\/.*\n)*\s*tokenUsage\.value = \{ promptTokens: 0, completionTokens: 0, totalTokens: 0 \}\s*\n\s*forgetTurnRun\(uniTurnRunStore, currentConversationId\.value\)/)
})
