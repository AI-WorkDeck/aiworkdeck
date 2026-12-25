// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { UNREACHABLE_RE, refusalNote } from './refusal.mjs'

// 与后端 OpenRouterStreamingChatModel 写出的一行同形（格式由 LogLengthsOnlyTest 钉住）
const line = (kind, refusal, status) => `2026-12-23T19:00:00 WARN x : Model call refused: model=google/m kind=${kind} refusal=${refusal} provider=- ms=9 requestChars=70 HTTP ${status} code=${status} type=- requestId=- provider=- body=[120 chars]`
const error = conv => `2026-12-23T19:00:00 ERROR x : Stream error for ${conv} model=google/m provider=unknown`

test('条款拒绝、没有端点、地域：都认成用不了这个模型，不会当瞬时故障重跑', () => {
  for (const [kind, refusal, status] of [['FATAL', 'provider_terms', 403], ['MODEL_UNAVAILABLE', 'no_endpoints', 404], ['REGION_BLOCKED', 'region', 403]]) {
    const note = refusalNote([line(kind, refusal, status), error('c1')].join('\n'), 'c1')
    assert.equal(note, ` refusal=${refusal} kind=${kind} HTTP ${status}`)
    assert.ok(UNREACHABLE_RE.test('模型流报错（见后端日志 Stream error）' + note))
  }
})
test('限流、5xx、断流：仍是瞬时故障，照常重跑', () => {
  for (const log of [line('RATE_LIMITED', '-', 429), line('TRANSIENT', '-', 502), '']) {
    const note = refusalNote([log, error('c1')].join('\n'), 'c1')
    assert.equal(note, '')
    assert.ok(!UNREACHABLE_RE.test('模型流报错（见后端日志 Stream error）' + note))
  }
})
test('只看这个会话报错之前最近的一次拒绝', () => {
  const log = [line('FATAL', 'provider_terms', 403), line('RATE_LIMITED', '-', 429), error('c1'), line('FATAL', 'provider_terms', 403), error('c2')].join('\n')
  assert.equal(refusalNote(log, 'c1'), '')
  assert.match(refusalNote(log, 'c2'), /provider_terms/)
})
test('更早的 ref 日志里是报错原话：照样认得', () => {
  const note = refusalNote(`${error('c1')}\nOpenAiHttpException: {"error":{"message":"The request is prohibited due to a violation of provider Terms Of Service"}}`, 'c1')
  assert.ok(UNREACHABLE_RE.test(note))
})
