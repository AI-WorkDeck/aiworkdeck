// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2095: conv-<ms> ids collided for two conversations started in the same millisecond.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { newConversationId } from '../../src/utils/conversationId.js'

function frozenClock(fn) {
  const now = Date.now
  Date.now = () => 1765180800000
  try { return fn() } finally { Date.now = now }
}
function withCrypto(value, fn) {
  const desc = Object.getOwnPropertyDescriptor(globalThis, 'crypto')
  Object.defineProperty(globalThis, 'crypto', { value, configurable: true, writable: true })
  try { return fn() } finally { Object.defineProperty(globalThis, 'crypto', desc) }
}

test('two conversations created in the same millisecond get different ids', () => {
  const [a, b] = frozenClock(() => [newConversationId(), newConversationId()])
  assert.notEqual(a, b)
  assert.match(a, /^conv-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/)
})

test('fallbacks without randomUUID still differ within one millisecond and keep the conv- prefix', () => {
  const real = globalThis.crypto
  for (const fake of [{ getRandomValues: a => real.getRandomValues(a) }, undefined]) {
    const ids = withCrypto(fake, () => frozenClock(() => Array.from({ length: 50 }, newConversationId)))
    assert.equal(new Set(ids).size, 50)
    for (const id of ids) { assert.ok(id.startsWith('conv-'), id); assert.ok(id.length <= 64, id) }
  }
})

test('no client site mints a bare conv-<ms> id any more', () => {
  for (const file of ['../../src/composables/useAgentStream.js', '../../src/components/ChatInterface.vue', '../../../office-addin/taskpane/lib/chatSession.js']) {
    const source = readFileSync(new URL(file, import.meta.url), 'utf8')
    assert.doesNotMatch(source, /`conv-\$\{Date\.now\(\)\}`/, file)
    assert.match(source, /newConversationId\(\)/, file)
  }
})
