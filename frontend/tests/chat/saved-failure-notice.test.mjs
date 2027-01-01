// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2320: a turn that fails before any text keeps its notice in history. The backend saves it
// (backend/src/main/resources/i18n/ai-failure-notices.json); it must read the same as the live notice, in all 20 languages.
import test from 'node:test'
import assert from 'node:assert/strict'
import { existsSync, readFileSync } from 'node:fs'
import { noTopUpKey, toUserMessage } from '../../src/utils/userMessage.js'
import { brandText } from '../_lib/brand-text.mjs'

const saved = JSON.parse(readFileSync(new URL('../../../backend/src/main/resources/i18n/ai-failure-notices.json', import.meta.url), 'utf8'))
const LIVE = {
  regionBlocked: ['agentStream', 'regionBlockedNotice'],
  quotaExhausted: ['agentStream', 'quotaExhaustedNotice'],
  contextOverflow: ['agentStream', 'contextOverflowNotice'],
  dataPolicyUnavailable: ['agentStream', 'dataPolicyUnavailableNotice'],
  emptyAnswer: ['agentStream', 'emptyAnswerNotice'],
  emptyAnswerAfterChange: ['agentStream', 'emptyAnswerAfterChangeNotice'],
  networkUnreachable: ['agentStream', 'networkUnreachableNotice'],
  internalError: ['agentStream', 'internalErrorNotice'],
  rateLimited: ['errors', 'rateLimited'],
  modelUnavailable: ['errors', 'modelUnavailable'],
  serverError: ['errors', 'serverError'],
  maintenance: ['errors', 'maintenance'],
  maybeProcessed: ['errors', 'maybeProcessed'],
  requestOutcomeUncertain: ['errors', 'requestOutcomeUncertain'],
  unknown: ['errors', 'unknown'],
  localOnlyChat: ['errors', 'localOnlyChat'],
  modelKeyInvalid: ['errors', 'modelKeyInvalid'],
  timeout: ['errors', 'timeout'],
  balanceTooLowForRequest: ['errors', 'balanceTooLowForRequest'],
  platformCreditsUnavailable: ['errors', 'platformCreditsUnavailable'],
  modelNotConfigured: ['errors', 'modelNotConfigured'],
}

test('saved failure notices match the live ones in every language', async () => {
  assert.deepEqual(Object.keys(saved).sort(), Object.keys(LIVE).sort())
  for (const [key, [ns, id]] of Object.entries(LIVE)) {
    assert.equal(Object.keys(saved[key]).length, 20, key)
    for (const [locale, text] of Object.entries(saved[key])) {
      const live = (await import(`../../src/locales/${locale}/${ns}.js`)).default[id]
      // The brand's Turkish name forms use a straight apostrophe; the saved text may still have a curly one.
      assert.equal(brandText(text, locale).replaceAll('AI WorkDeck’', "AI WorkDeck'"), brandText(ns === 'errors' ? '> ' + live : live, locale), `${key} ${locale}`)
    }
  }
})

// The backend has the words for a brand without top-up in a file of its own; it comes with the backend's brand branches.
const NO_TOP_UP = new URL('../../../backend/src/main/resources/i18n/no-top-up.json', import.meta.url)
test('without top-up the live notices use the words the backend saves, in every language', { skip: !existsSync(NO_TOP_UP) && 'no-top-up.json is not in this branch yet' }, async () => {
  const words = JSON.parse(readFileSync(NO_TOP_UP, 'utf8'))
  for (const locale of Object.keys(words.creditsUsedUp)) {
    const { noTopUp } = (await import(`../../src/locales/${locale}/errors.js`)).default
    const { quotaExhaustedNoTopUp } = (await import(`../../src/locales/${locale}/agentStream.js`)).default
    assert.equal(noTopUp.creditsUsedUp, words.creditsUsedUp[locale], locale)
    assert.equal('> ' + noTopUp.balanceTooLowForRequest, words.balanceTooLowForRequest[locale], locale)
    assert.equal(noTopUp.turnStopped, words.turnStopped[locale], locale)
    assert.equal(quotaExhaustedNoTopUp, words.quotaExhausted[locale], locale)
  }
})

test('the running turn and the review panel take these words too', async () => {
  const read = (path) => readFileSync(new URL(`../../src/${path}`, import.meta.url), 'utf8')
  assert.match(read('composables/useAgentStream.js'), /t\(topUpClosed\(\) \? 'agentStream\.quotaExhaustedNoTopUp' : 'agentStream\.quotaExhaustedNotice'\)/)
  const rule = read('components/InlineReviewPanel.vue').match(/const reasonKey = (.*)/)[1]
  const key = (closed, code) => new Function('topUpClosed', `return ${rule}`)(() => closed)(code)
  assert.equal(key(true, 'DEEP_QUOTA'), 'errors.noTopUp.creditsUsedUp')
  assert.equal(key(false, 'DEEP_QUOTA'), 'editor.inlineReview.deepReason.DEEP_QUOTA')
  assert.equal(key(true, 'DEEP_REGION'), 'editor.inlineReview.deepReason.DEEP_REGION')
})

test('without top-up every empty-wallet notice has words and none of them says top up', async () => {
  const { default: errors } = await import('../../src/locales/en-US/errors.js')
  const words = ['balanceLow', 'balanceLowTurn', 'balanceTooLowForRequest'].map((key) => errors.noTopUp[noTopUpKey(key).split('.')[1]])
  assert.deepEqual(words, [errors.noTopUp.creditsUsedUp, errors.noTopUp.turnStopped, errors.noTopUp.balanceTooLowForRequest])
  for (const text of words) assert.doesNotMatch(text, /top up/i)
})

test('the live notice is the one the backend saved, not a second guess from the raw text', () => {
  for (const key of Object.keys(LIVE).filter((k) => LIVE[k][0] === 'errors')) {
    const m = toUserMessage(`Stream Error: {"error":{"message":"Provider returned error"}} [AI_NOTICE:${key}]`, { partial: false })
    assert.equal(m.key, key)
    assert.doesNotMatch(m.detail, /AI_NOTICE/, 'the tag is not shown in Details')
  }
  // Refused for a reason retrying cannot change: say so even when part of the answer is on screen.
  assert.deepEqual([true, false].map((partial) => { const m = toUserMessage('x [AI_NOTICE:localOnlyChat]', { partial }); return [m.key, m.action] }), [['localOnlyChat', ''], ['localOnlyChat', '']])
  // Part of the answer is on screen: keep it and offer Retry, as before.
  assert.equal(toUserMessage('Stream Error: terminated [AI_NOTICE:unknown]', { partial: true }).key, 'streamInterrupted')
})

// dev-board#2611: a server with no model configured is not a transient failure. Say so, name where the admin
// configures it, and offer no Retry button (retrying fails the same way).
test('no model configured: its own notice, no Retry', async () => {
  const m = toUserMessage('Internal Error: 当前 AI 供应商是「自备 Key」（OpenRouter），但没有配置 API Key。 [AI_NOTICE:modelNotConfigured]', { partial: false })
  assert.equal(m.key, 'modelNotConfigured')
  assert.equal(m.action, '')
  for (const locale of ['zh-CN', 'en-US']) {
    const text = (await import(`../../src/locales/${locale}/errors.js`)).default.modelNotConfigured
    assert.match(text, /OPENROUTER_API_KEY/, locale)
  }
  // The generic failure still offers Retry.
  assert.equal(toUserMessage('Internal Error: x [AI_NOTICE:unknown]', { partial: false }).action, 'retry')
})

// dev-board#3172: website gateway 409 service_unavailable (accepted then dropped/timed out) must warn the user
// that the request may already have been processed and retrying could charge again; other 409 stays unchanged.
test('gateway 409 uncertain outcome: warns about possible repeat charge, lets user decide', async () => {
  const m = toUserMessage(
    'Stream Error: {"error":"service_unavailable","message":"The server did not finish responding."} [AI_NOTICE:requestOutcomeUncertain]',
    { partial: false },
  )
  assert.equal(m.key, 'requestOutcomeUncertain')
  assert.equal(m.action, 'retry')
  assert.doesNotMatch(m.detail, /AI_NOTICE/)
  const zh = (await import('../../src/locales/zh-CN/errors.js')).default.requestOutcomeUncertain
  const en = (await import('../../src/locales/en-US/errors.js')).default.requestOutcomeUncertain
  assert.match(zh, /可能已经处理/)
  assert.match(zh, /计.*费/)
  assert.match(en, /may already have been processed/i)
  assert.match(en, /charged again/i)
  // Another provider's 409 still carries [AI_NOTICE:unknown] from the backend and keeps generic wording.
  assert.equal(toUserMessage('Stream Error: {"error":"conflict"} [AI_NOTICE:unknown]', { partial: false }).key, 'unknown')
})

// dev-board#3172 Item 11: mid-stream cut (partial=true) on website gateway must still show requestOutcomeUncertain
// rather than falling back to streamInterrupted, while direct channel unknown/terminated keeps streamInterrupted.
test('gateway mid-stream cut (partial=true) preserves requestOutcomeUncertain notice', () => {
  const cut = toUserMessage(
    'Stream Error: Connection reset [AI_NOTICE:requestOutcomeUncertain]',
    { partial: true },
  )
  assert.equal(cut.key, 'requestOutcomeUncertain')
  assert.equal(cut.action, 'retry')
  assert.doesNotMatch(cut.detail, /AI_NOTICE/)
  // Direct channel mid-stream cut without requestOutcomeUncertain keeps streamInterrupted
  assert.equal(
    toUserMessage('Stream Error: Connection reset [AI_NOTICE:unknown]', { partial: true }).key,
    'streamInterrupted',
  )
})
