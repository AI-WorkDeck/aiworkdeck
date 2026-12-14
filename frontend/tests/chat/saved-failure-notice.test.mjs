// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2320: a turn that fails before any text keeps its notice in history. The backend saves it
// (backend/src/main/resources/i18n/ai-failure-notices.json); it must read the same as the live notice, in all 20 languages.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const saved = JSON.parse(readFileSync(new URL('../../../backend/src/main/resources/i18n/ai-failure-notices.json', import.meta.url), 'utf8'))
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
