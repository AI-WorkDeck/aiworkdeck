// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2320: a turn that fails before any text keeps its notice in history. The backend saves it
// (backend/src/main/resources/i18n/ai-failure-notices.json); it must read the same as the live notice, in all 20 languages.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { toUserMessage } from '../../src/utils/userMessage.js'
import { brandText } from '../_lib/brand-text.mjs'

const saved = JSON.parse(readFileSync(new URL('../../../backend/src/main/resources/i18n/ai-failure-notices.json', import.meta.url), 'utf8'))
// Both sides may name the product with a token. Brand forms are written with a straight apostrophe (tr-TR).
const brand = loadBrand({ env: {} })
const shown = (text, locale) => resolveTokens(text, tokenValues(brand, locale)).replaceAll('’', "'")
const LIVE = {
  regionBlocked: ['agentStream', 'regionBlockedNotice'],
  quotaExhausted: ['agentStream', 'quotaExhaustedNotice'],
  contextOverflow: ['agentStream', 'contextOverflowNotice'],
  dataPolicyUnavailable: ['agentStream', 'dataPolicyUnavailableNotice'],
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

test('the live notice is the one the backend saved, not a second guess from the raw text', () => {
  for (const key of Object.keys(LIVE).filter((k) => LIVE[k][0] === 'errors')) {
    const m = toUserMessage(`Stream Error: {"error":{"message":"Provider returned error"}} [AI_NOTICE:${key}]`, { partial: false })
    assert.equal(m.key, key)
    assert.doesNotMatch(m.detail, /AI_NOTICE/, 'the tag is not shown in Details')
  }
  // Part of the answer is on screen: keep it and offer Retry, as before.
  assert.equal(toUserMessage('Stream Error: terminated [AI_NOTICE:unknown]', { partial: true }).key, 'streamInterrupted')
})
