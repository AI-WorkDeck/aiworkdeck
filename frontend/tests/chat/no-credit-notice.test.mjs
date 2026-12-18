// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

// QA N9 (rc-0.94.0): when the AI credit ran out mid-turn the card said "this request wasn't charged"
// while the footer showed "This turn $0.34", and a Top Up dialog opened without a click.
// Lead: Top Up opens only on a click; the card and the footer must agree.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { isCreditsRequired, isAccountRequired } from '../../src/utils/requireAccountCore.js'
import { toUserMessage, ERROR_KEYS } from '../../src/utils/userMessage.js'

const src = readFileSync(new URL('../../src/composables/useAgentStream.js', import.meta.url), 'utf8')

function loadPromptAccountAction(calls) {
  const start = src.indexOf('function promptAccountAction(payload) {')
  const end = src.indexOf('\n}\n', start) + 2
  const body = src.slice(start, end).replace("import('@/utils/requireAccount.js')", 'loadUi()')
  const ui = { requireAccountFor4011: async () => calls.push('login'), requireRecharge: async () => calls.push('recharge') }
  return new Function('isAccountRequired', 'isCreditsRequired', 'loadUi', 'console', body + '\nreturn promptAccountAction')(
    isAccountRequired, isCreditsRequired, async () => ui, console)
}

test('an AI run that hits an empty wallet never opens Top Up by itself; sign-in still prompts', async () => {
  const calls = []
  const prompt = loadPromptAccountAction(calls)
  for (const payload of [{ code: 1, kind: 'CONFLICT', reason: 'no_credits', message: 'x' }, { code: 1, gatewayKind: 'NO_CREDITS', message: 'x' }]) {
    prompt(payload)
  }
  await new Promise((r) => setTimeout(r, 0))
  assert.deepEqual(calls, [])
  prompt({ code: 4011, kind: 'NOT_CONNECTED', message: 'Sign in' })
  await new Promise((r) => setTimeout(r, 0))
  assert.deepEqual(calls, ['login'])
})

test('after earlier steps ran, the card says those steps are in the turn cost; Top Up is a button', () => {
  assert.ok(ERROR_KEYS.includes('balanceLowTurn'))
  assert.match(src, /ranBefore && notice\.key === 'balanceLow' \? \{ \.\.\.notice, key: 'balanceLowTurn' \}/)
  // what the bubble stores: AwdInlineError renders a pre-built {key, action, detail} as is
  const notice = toUserMessage({ code: 1, kind: 'CONFLICT', reason: 'no_credits', message: 'x' }, { fallbackKey: 'balanceLow', partial: true })
  const stored = { ...notice, key: 'balanceLowTurn' }
  assert.equal(stored.action, 'topUp')
  assert.ok('detail' in stored)
  const inline = readFileSync(new URL('../../src/components/AwdInlineError.vue', import.meta.url), 'utf8')
  assert.match(inline, /typeof e\.key === 'string' && 'action' in e && 'detail' in e\) return e/)
  const en = readFileSync(new URL('../../src/locales/en-US/errors.js', import.meta.url), 'utf8')
  assert.match(en, /"balanceLowTurn": "[^"]*wasn't charged; the steps before it are in this turn's cost/)
  // the notice keeps the Top Up button
  const plain = toUserMessage({ code: 1, kind: 'CONFLICT', reason: 'no_credits', message: 'x' }, { fallbackKey: 'balanceLow' })
  assert.equal(plain.action, 'topUp')
})

// 0.95.2 (winpc QA, 0.95.1): the wallet had money but not enough for one request's up-front reservation,
// and the card said the credit had run out. The backend names the notice; the card uses it and keeps Top Up.
test('a request the wallet cannot cover says "too low for this request", not "ran out"', () => {
  assert.ok(ERROR_KEYS.includes('balanceTooLowForRequest'))
  assert.match(src, /accountPayload\.notice === 'balanceTooLowForRequest'/)
  assert.match(src, /named \? \{ \.\.\.notice, key: named, action: 'topUp' \}/)
  const en = readFileSync(new URL('../../src/locales/en-US/errors.js', import.meta.url), 'utf8')
  assert.match(en, /"balanceTooLowForRequest": "Your AI balance is too low for this request/)
  // the platform's own provider account being short is not a top-up case
  const m = toUserMessage('Stream Error: the AI service account could not cover this request [AI_NOTICE:platformCreditsUnavailable]', { partial: false })
  assert.equal(m.key, 'platformCreditsUnavailable')
  assert.equal(m.action, 'retry')
})
