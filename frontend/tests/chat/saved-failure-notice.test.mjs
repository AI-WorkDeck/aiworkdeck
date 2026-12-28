// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2320: a turn that fails before any text keeps its notice in history. The backend saves it
// (backend/src/main/resources/i18n/ai-failure-notices.json); it must read the same as the live notice, in all 20 languages.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { toUserMessage } from '../../src/utils/userMessage.js'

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
  unknown: ['errors', 'unknown'],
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
      assert.equal(text, ns === 'errors' ? '> ' + live : live, `${key} ${locale}`)
    }
  }
})

test('the live notice is the one the backend saved, not a second guess from the raw text', () => {
  for (const key of Object.keys(LIVE).filter((k) => LIVE[k][0] === 'errors')) {
    const m = toUserMessage(`Stream Error: {"error":{"message":"Provider returned error"}} [AI_NOTICE:${key}]`, { partial: false })
    assert.equal(m.key, key)
    assert.doesNotMatch(m.detail, /AI_NOTICE/, 'the tag is not shown in Details')
  }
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
