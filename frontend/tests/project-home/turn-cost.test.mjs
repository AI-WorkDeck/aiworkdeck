// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { formatTurnCost, pollTurnCost, TURN_COST_DELAYS, INTL_TAIL_DELAYS, INTL_LATE_DELAYS } from '../../src/utils/turnCost.js'

const noSleep = { sleep: async () => {} }

test('Q24: only a fully settled amount is shown, with its source label', () => {
  assert.deepEqual(formatTurnCost({ available: true, cents: 170, currency: 'CNY', pending: 0, walletCents: 170 }), { amount: '¥1.70', source: '' })
  assert.deepEqual(formatTurnCost({ available: true, cents: 2, currency: 'USD', pending: 0 }), { amount: '$0.02', source: '' })
  assert.deepEqual(formatTurnCost({ available: true, cents: 170, currency: 'CNY', pending: 0, subscriptionCents: 170 }), { amount: '¥1.70', source: 'subscription' })
  assert.deepEqual(formatTurnCost({ available: true, cents: 170, currency: 'CNY', pending: 0, bqtCents: 170 }), { amount: '¥1.70', source: 'bqt' })
  assert.deepEqual(formatTurnCost({ available: true, cents: 170, currency: 'CNY', pending: 0, subscriptionCents: 100, walletCents: 70 }), { amount: '¥1.70', source: '' })
  assert.equal(formatTurnCost({ available: true, cents: 170, currency: 'CNY', pending: 1 }), null)
  assert.equal(formatTurnCost({ available: false }), null)
  assert.equal(formatTurnCost({ available: true, cents: 1.5, pending: 0 }), null)
})

test('Q24: polls on the agreed schedule until settled, then stops', async () => {
  const waits = []
  let n = 0
  const shown = await pollTurnCost(async () => (++n < 3 ? { available: true, cents: 90, pending: 1 } : { available: true, cents: 170, currency: 'CNY', pending: 0 }),
    { sleep: async ms => { waits.push(ms) } })
  assert.deepEqual(shown, { amount: '¥1.70', source: '' })
  assert.deepEqual(waits, TURN_COST_DELAYS.slice(0, 3))
  assert.deepEqual(TURN_COST_DELAYS.reduce((acc, d) => [...acc, (acc.at(-1) || 0) + d], []), [500, 1500, 4000, 15000])
})

test('Q24: still pending after the last check, unavailable, failing or superseded falls back to 查看用量', async () => {
  assert.equal(await pollTurnCost(async () => ({ available: true, cents: 10, pending: 2 }), noSleep), null)
  assert.equal(await pollTurnCost(async () => ({ available: false }), noSleep), null)
  assert.equal(await pollTurnCost(async () => { throw new Error('offline') }, noSleep), null)
  let calls = 0
  assert.equal(await pollTurnCost(async () => { calls++; return { available: true, cents: 1, pending: 0 } }, { ...noSleep, stillCurrent: () => false }), null)
  assert.equal(calls, 0)
})

test('Q24: the stream keeps the platform runId and the footer stays quiet while settling, then shows amount or 查看用量', () => {
  const stream = readFileSync(new URL('../../src/composables/useAgentStream.js', import.meta.url), 'utf8')
  assert.match(stream, /d\.platform === true && typeof d\.runId === 'string'/)
  const chat = readFileSync(new URL('../../src/components/ChatInterface.vue', import.meta.url), 'utf8')
  assert.doesNotMatch(chat, /chat\.turnCostSettling/, 'async billing settlement must stay invisible above the composer')
  assert.match(chat, /showTurnUsage/)
  assert.match(chat, /getTurnCost\(conversationId, runId\)/)
  assert.match(chat, /chat\.viewUsage/)
})

test('Q24: a turn that also generated a presentation shows the partial amount and links to usage', () => {
  assert.deepEqual(formatTurnCost({ available: true, cents: 170, currency: 'CNY', pending: 0, excludesPresentation: true }), { amount: '¥1.70', source: '', partial: true })
  const chat = readFileSync(new URL('../../src/components/ChatInterface.vue', import.meta.url), 'utf8')
  assert.match(chat, /turnCost\.partial" class="token-value token-usage-link"[^>]*@tap="openUsageSettings"[^>]*>\{\{ \$t\('chat\.turnCostPartial'/)
})

test('Q24 intl: OpenRouter amounts display cleanly at 2 decimals (or <$0.01) while retaining 4-decimal exactAmount tooltip', () => {
  assert.deepEqual(formatTurnCost({ available: true, currency: 'USD', micros: 11300, cents: 1, pending: 0 }), { amount: '$0.01', source: '', exactAmount: '$0.0113' })
  assert.deepEqual(formatTurnCost({ available: true, currency: 'USD', micros: 49100, cents: 5, pending: 0 }), { amount: '$0.05', source: '', exactAmount: '$0.0491' })
  assert.deepEqual(formatTurnCost({ available: true, currency: 'USD', micros: 1500000, cents: 150, pending: 0 }), { amount: '$1.50', source: '' })
  assert.deepEqual(formatTurnCost({ available: true, currency: 'USD', micros: 0, cents: 0, pending: 0 }), { amount: '$0.00', source: '' })
})

test('Q24: the post-turn suggestion is billed to the turn and the footer waits for it', () => {
  const chat = readFileSync(new URL('../../src/components/ChatInterface.vue', import.meta.url), 'utf8')
  assert.match(chat, /chatSuggestions\.loading\.value\]/)
  assert.match(chat, /if \(suggesting\) return/)
  assert.match(chat, /runId: \(\) => tokenUsage\.value && tokenUsage\.value\.runId/)
  const api = readFileSync(new URL('../../src/services/api.js', import.meta.url), 'utf8')
  assert.match(api, /requestChatSuggestion\(conversationId, modelId, runId = null\)/)
})

test('Q24 rev 3 (#1858): an intl turn the backend reports unavailable never shows a provider-price figure; footer stays 查看用量', async () => {
  // Until the site's charged amount is wired in (D36), the backend answers available:false for the intl channel.
  // Even if a raw provider number rode along, nothing may be formatted from it.
  const intlRaw = { available: false, currency: 'USD', micros: 1200, cents: 0, pending: 0, calls: 1 }
  assert.equal(formatTurnCost(intlRaw), null)
  assert.equal(await pollTurnCost(async () => intlRaw, noSleep), null)
})

test('D36 intl: visible amount unifies to 2 decimals (<$0.01 when sub-half-cent) with 4-decimal exactAmount tooltip; a rejected id means no figure', () => {
  assert.deepEqual(formatTurnCost({ available: true, currency: 'USD', micros: 4250, cents: 0, pending: 0 }), { amount: '<$0.01', source: '', exactAmount: '$0.0043' })
  assert.deepEqual(formatTurnCost({ available: true, currency: 'USD', micros: 99990, cents: 10, pending: 0 }), { amount: '$0.10', source: '' })
  assert.deepEqual(formatTurnCost({ available: true, currency: 'USD', micros: 123456, cents: 12, pending: 0 }), { amount: '$0.12', source: '' })
  assert.equal(formatTurnCost({ available: true, currency: 'USD', micros: 4250, cents: 0, pending: 0, rejected: 1 }), null)
})

test('D36 intl: still settling at 15 s → reads at ~35 s and ~75 s, then the figure or 查看用量', async () => {
  const waits = []
  let n = 0
  const settling = { available: true, currency: 'USD', micros: 0, cents: 0, pending: 1 }
  const shown = await pollTurnCost(async () => (++n <= TURN_COST_DELAYS.length + 1 ? settling : { available: true, currency: 'USD', micros: 4250, cents: 0, pending: 0 }),
    { sleep: async ms => { waits.push(ms) } })
  assert.deepEqual(shown, { amount: '<$0.01', source: '', exactAmount: '$0.0043' })
  assert.deepEqual(waits, [...TURN_COST_DELAYS, ...INTL_TAIL_DELAYS])
  assert.equal([...waits].reduce((a, b) => a + b, 0), 75000, 'covers the site retry at 60 s after the first report (W, 11-30)')
  assert.equal(await pollTurnCost(async () => settling, noSleep), null, 'still settling after the tail → 查看用量')
  // cn keeps the old schedule: no tail
  const cnWaits = []
  await pollTurnCost(async () => ({ available: true, currency: 'CNY', cents: 1, pending: 1 }), { sleep: async ms => { cnWaits.push(ms) } })
  assert.deepEqual(cnWaits, TURN_COST_DELAYS)
})

test('D36 intl: after 查看用量, quiet late reads (~3 / ~6 min) swap in the charged amount while the turn is still on screen', async () => {
  const settling = { available: true, currency: 'USD', micros: 0, cents: 0, pending: 5 }
  const settled = { available: true, currency: 'USD', micros: 4264, cents: 0, pending: 0 }
  let n = 0, late = null
  const waits = []
  const sleep = async ms => { waits.push(ms) }
  const first = await pollTurnCost(async () => (++n <= TURN_COST_DELAYS.length + INTL_TAIL_DELAYS.length + 1 ? settling : settled),
    { sleep, onLate: shown => { late = shown } })
  assert.equal(first, null, 'footer shows 查看用量 after the 75 s tail')
  await new Promise(r => setTimeout(r, 0))
  assert.deepEqual(late, { amount: '<$0.01', source: '', exactAmount: '$0.0043' }, 'W 11-30: OpenRouter settled ~4 min after the turn')
  assert.deepEqual(waits.slice(-2), INTL_LATE_DELAYS)
  // superseded (another turn / conversation): no late update
  let stale = null, current = true
  await pollTurnCost(async () => { current = false; return settling }, { sleep: async () => {}, stillCurrent: () => current, onLate: s => { stale = s } })
  await new Promise(r => setTimeout(r, 0))
  assert.equal(stale, null)
  // cn: no late reads at all
  const cnWaits = []
  await pollTurnCost(async () => ({ available: true, currency: 'CNY', cents: 1, pending: 1 }), { sleep: async ms => { cnWaits.push(ms) }, onLate: () => assert.fail('cn has no late reads') })
  assert.deepEqual(cnWaits, TURN_COST_DELAYS)
})
