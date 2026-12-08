// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2095: the add-in's fallback id (backend could not issue one) was conv-<ms>.
import test from 'node:test'
import assert from 'node:assert/strict'
import { newConversationId } from './chatSession.js'

test('two conversations created in the same millisecond get different ids', () => {
  const now = Date.now
  Date.now = () => 1765180800000
  let ids
  try { ids = Array.from({ length: 20 }, newConversationId) } finally { Date.now = now }
  assert.equal(new Set(ids).size, 20)
  for (const id of ids) { assert.ok(id.startsWith('conv-'), id); assert.ok(id.length <= 64, id) }
})
