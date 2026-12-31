// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { formatOwnAiError, parseOwnAiError, OWN_AI_ADDIN_ERROR_KEYS } from './ownAiError.js'
import { setLang, t } from './i18n.js'

test('parseOwnAiError extracts provider, reason, and i18n key; ignores ordinary errors', () => {
  assert.equal(parseOwnAiError('Stream Error: AI_QUOTA_EXHAUSTED: no credits'), null)
  assert.equal(parseOwnAiError('Network timeout'), null)

  const parsed = parseOwnAiError('Stream Error: AI_OWN_ACCOUNT:deepseek:no_balance: 余额不足 [AI_NOTICE:balanceLow]')
  assert.deepEqual(parsed, { provider: 'deepseek', reason: 'no_balance', key: 'ownAiBalanceLow' })

  const unknownReason = parseOwnAiError('AI_OWN_ACCOUNT:openai:something_new: oops')
  assert.deepEqual(unknownReason, { provider: 'openai', reason: 'something_new', key: 'ownAiOther' })
})

test('formatOwnAiError maps all 13 reasons to plain localized copy in zh-CN and en-US without leaking protocol codes or secrets', () => {
  const reasons = [
    ['deepseek', 'no_key', 'DeepSeek'],
    ['deepseek', 'not_ready', 'DeepSeek'],
    ['claude', 'invalid_key', 'Claude'],
    ['openai', 'no_access', 'OpenAI'],
    ['claude', 'region', 'Claude'],
    ['deepseek', 'no_balance', 'DeepSeek'],
    ['openrouter', 'rate_limited', 'OpenRouter'],
    ['deepseek', 'busy', 'DeepSeek'],
    ['openai', 'unreachable', 'OpenAI'],
    ['claude', 'context', 'Claude'],
    ['openai', 'model_unavailable', 'OpenAI'],
    ['claude', 'refused', 'Claude'],
    ['custom', 'other', '其他服务'],
    ['ollama', 'unreachable', '本机 Ollama'],
  ]

  setLang('zh-CN')
  for (const [provider, reason, expectedName] of reasons) {
    const raw = `Stream Error: AI_OWN_ACCOUNT:${provider}:${reason}: raw sk-secret-1234567890`
    const out = formatOwnAiError(raw, t)
    assert.ok(out, `expected formatted message for ${provider}:${reason}`)
    assert.ok(out.includes(expectedName), `expected ${expectedName} in "${out}"`)
    assert.ok(!out.includes('AI_OWN_ACCOUNT'), `must not leak protocol code in "${out}"`)
    assert.ok(!out.includes('sk-secret-1234567890'), `must not leak secret in "${out}"`)
    assert.ok(!OWN_AI_ADDIN_ERROR_KEYS.includes(out), `must resolve translation key, got "${out}"`)
  }

  setLang('en-US')
  const enOut = formatOwnAiError('Stream Error: AI_OWN_ACCOUNT:deepseek:no_balance: insufficient balance', t)
  assert.ok(enOut.includes('DeepSeek'))
  assert.ok(!enOut.includes('AI_OWN_ACCOUNT'))
  assert.match(enOut, /balance/i)

  setLang('zh-CN')
})

test('an unreachable local Ollama names the /v1 ending; an unreachable remote service keeps its wording', () => {
  const local = 'Stream Error: AI_OWN_ACCOUNT:ollama:unreachable: x'
  const remote = 'Stream Error: AI_OWN_ACCOUNT:custom:unreachable: x'
  setLang('zh-CN')
  assert.match(formatOwnAiError(local, t), /地址结尾要有 \/v1/)
  assert.equal(formatOwnAiError(remote, t), '连不上 其他服务 服务，请检查网络后重试，或换一个账户。')
  setLang('en-US')
  assert.match(formatOwnAiError(local, t), /address must end with \/v1/)
  assert.ok(!formatOwnAiError(remote, t).includes('/v1'))
  setLang('zh-CN')
})
