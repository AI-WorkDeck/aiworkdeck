// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// A question stopped by the cross-border consent card. The whole path runs in the real chat component in
// tests/chat-presentation-ui/cross-border-consent.mjs (not in CI); these are its parts.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { sameChatDraft } from '../../src/composables/chatSubmissionState.mjs'
import { CHAT_DRAFT_CARRY_KEY, dropChatDraft, stashChatDraft } from '../../src/utils/chatDraftCarry.js'

const read = (path) => readFileSync(new URL(`../../src/${path}`, import.meta.url), 'utf8')

test('only the very same draft may be cleared after the resend', () => {
  const sent = { editorHtml: '问题', fileIds: [12], imageKeys: ['a'], modelId: 'x' }
  assert.equal(sameChatDraft(sent, { editorHtml: '问题', fileIds: ['12'], imageKeys: ['a'], modelId: 'mainland' }), true)
  assert.equal(sameChatDraft(sent, { ...sent, editorHtml: '问题，再加一句' }), false)
  assert.equal(sameChatDraft(sent, { ...sent, fileIds: [12, 13] }), false)
  assert.equal(sameChatDraft(sent, { ...sent, imageKeys: ['a', 'b'] }), false)
})

test('the stash goes only when it holds the question that was sent', () => {
  const kept = new Map()
  const storage = { get: (k) => kept.get(k) ?? null, set: (k, v) => kept.set(k, v), remove: (k) => kept.delete(k) }
  stashChatDraft(storage, '后来写的')
  dropChatDraft(storage, '问题')
  assert.equal(kept.get(CHAT_DRAFT_CARRY_KEY).text, '后来写的')
  dropChatDraft(storage, '后来写的')
  assert.equal(kept.size, 0)
  dropChatDraft({ get() { throw new Error('blocked') } }, 'x')
})

test('the card stays until the question is really sent again', () => {
  assert.doesNotMatch(read('components/AgentMessage/RootBubble.vue'), /consentRequired\s*=/)
})

test('a refusal by the consent card returns before the failed-send notice', () => {
  const chat = read('components/ChatInterface.vue')
  const refused = chat.slice(chat.indexOf('failChatSubmission(submissionTracker, attempt)'), chat.lastIndexOf("t('chat.sendFailedDraftKept')", chat.indexOf('const sendExternalPrompt')))
  assert.match(refused, /b\.consentRequired\)\) \{[\s\S]*blockedDraft = \{[\s\S]*return\s+\}[\s\S]*applyRecall\(refusedText\)/)
})
