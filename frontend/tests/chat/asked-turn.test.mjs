// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Which answer belongs to one certain question of the conversation (utils/askedTurn.js)
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { askedId, lastAsked, turnState } from '../../src/utils/askedTurn.js'

const user = (id, more = {}) => ({ role: 'USER', clientRequestId: id, content: id, ...more })
const ai = (more = {}) => ({ role: 'ASSISTANT', isStreaming: false, ...more })
const done = ai({ status: 'finished' })
const S = user('s')

test('the answer is finished only when the backend said so', () => {
  assert.equal(turnState([S, done], 's'), 'finished')
  assert.equal(turnState([S, ai({ isStreaming: true })], 's'), 'running')
  assert.equal(turnState([S, ai({ content: 'no network' })], 's'), 'failed')
  assert.equal(turnState([S, ai({ status: 'finished', errorNotice: {} })], 's'), 'failed')
  assert.equal(turnState([S, ai({ status: 'paused' })], 's'), 'failed')
  assert.equal(turnState([S, ai({ status: 'awaiting_input' })], 's'), 'waiting')
  // Stopped by the consent card: neither a result nor a failure, the same question goes out again after the click
  for (const status of ['failed', 'finished', undefined]) assert.equal(turnState([S, ai({ status, consentRequired: true })], 's'), 'waiting')
})

test('another question in the same conversation says nothing about this one', () => {
  const failed = ai()
  assert.equal(turnState([S, failed, user('x'), done], 's'), 'failed')
  assert.equal(turnState([S, ai({ consentRequired: true }), user('x'), done], 's'), 'waiting')
  assert.equal(turnState([S, done, user('x'), ai({ isStreaming: true })], 's'), 'finished')
  assert.equal(turnState([user('x'), done, S, ai({ isStreaming: true }), user('queued')], 's'), 'running')
})

test('an answer cut short by another question is no result', () => {
  // useAgentStream closes the first part without a status, or drops it when it was still empty
  assert.equal(turnState([S, ai({ content: 'half' }), user('x', { submissionMode: 'steer' }), done], 's'), 'failed')
  assert.equal(turnState([S, user('x', { submissionMode: 'steer' }), done], 's'), 'failed')
})

test('a reply to what the AI asked back carries the question on', () => {
  const asks = ai({ status: 'awaiting_input' })
  assert.equal(turnState([S, asks, user('the Buyer'), ai({ isStreaming: true })], 's'), 'running')
  assert.equal(turnState([S, asks, user('the Buyer'), done], 's'), 'finished')
  assert.equal(turnState([S, asks, user('the Buyer'), done, user('x'), ai()], 's'), 'finished')
})

test('sent again it is the same question; rolled back it is gone', () => {
  const again = user('new', { askedAs: 's' })
  assert.equal(askedId(again), 's')
  assert.equal(turnState([again, done], 's'), 'finished')
  assert.equal(turnState([user('x'), done], 's'), 'gone')
  assert.equal(turnState([], 's'), 'gone')
  assert.deepEqual(lastAsked([S, done, user('x', { displayContent: 'shown' }), ai()]), { id: 'x', text: 'shown' })
  assert.equal(lastAsked([]), null)
})

test('the chat panel reports a question that came or went, and keeps its identity when it is sent again', () => {
  const vue = readFileSync(new URL('../../src/components/ChatInterface.vue', import.meta.url), 'utf8')
  assert.match(vue, /watch\(\[isStreaming, currentModeId, runningTasks, \(\) => props\.conversationOpening, \(\) => lastAsked\(bubbles\.value\)\?\.id\], \(\) => emit\('menu-state'\)\)/)
  assert.match(vue, /askedAs: askedId\(source\)/)
  const stream = readFileSync(new URL('../../src/composables/useAgentStream.js', import.meta.url), 'utf8')
  assert.match(stream, /userBubble\.askedAs = askedAs/)
})
