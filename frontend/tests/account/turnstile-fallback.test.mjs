// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { acquireOrFallback, DESKTOP_TURNSTILE_BUDGET_MS } from '../../src/utils/captchaFallback.js'

const never = () => new Promise(() => {})
const now = () => Promise.resolve()

test('desktop Turnstile that never renders falls back to compatibility verification within 3 s', async () => {
  assert.equal(DESKTOP_TURNSTILE_BUDGET_MS, 3000)
  const waited = []
  const r = await acquireOrFallback(never, { desktop: true, provider: 'turnstile', wait: (ms) => { waited.push(ms); return now() } })
  assert.deepEqual(r, { fallback: true })
  assert.deepEqual(waited, [3000])
})

// dev-board#2492：托管页已加载、挑战还在跑时，3 秒不算「没加载出来」，继续等控件自己收口
test('desktop Turnstile that has loaded is not cut off at 3 s: its token is used when it arrives', async () => {
  let release
  const slow = () => new Promise((resolve) => { release = resolve })
  let budgetHit
  const budget = new Promise((resolve) => { budgetHit = resolve })
  const pending = acquireOrFallback(slow, { desktop: true, provider: 'turnstile', wait: () => budget, isReady: () => true })
  budgetHit()
  await new Promise((resolve) => setTimeout(resolve, 0))
  release({ token: 'late-but-valid' })
  assert.deepEqual(await pending, { token: 'late-but-valid' })
})

test('desktop Turnstile that has loaded but then gives no token still falls back', async () => {
  const r = await acquireOrFallback(async () => { await Promise.resolve(); return { rejected: true } },
    { desktop: true, provider: 'turnstile', wait: now, isReady: () => true })
  assert.deepEqual(r, { fallback: true })
})

test('desktop Turnstile that fails, is rejected or returns nothing also falls back', async () => {
  const opts = { desktop: true, provider: 'turnstile', wait: never }
  assert.deepEqual(await acquireOrFallback(async () => ({ failure: { provider: 'turnstile' } }), opts), { fallback: true })
  assert.deepEqual(await acquireOrFallback(async () => ({ rejected: true }), opts), { fallback: true })
  assert.deepEqual(await acquireOrFallback(async () => ({ token: '' }), opts), { fallback: true })
  assert.deepEqual(await acquireOrFallback(async () => { throw new Error('x') }, opts), { fallback: true })
})

test('a passed token is used; web pages and the cn Aliyun captcha keep their own behaviour', async () => {
  assert.deepEqual(await acquireOrFallback(async () => ({ token: 't' }), { desktop: true, provider: 'turnstile', wait: never }), { token: 't' })
  assert.deepEqual(await acquireOrFallback(async () => ({ rejected: true }), { desktop: false, provider: 'turnstile' }), { rejected: true })
  assert.deepEqual(await acquireOrFallback(async () => ({ rejected: true }), { desktop: true, provider: 'aliyun' }), { rejected: true })
})

test('the sign-in sheet switches to compatibility verification and tells the user why', () => {
  const src = readFileSync(new URL('../../src/components/account/AccountLoginDialog.vue', import.meta.url), 'utf8')
  assert.match(src, /acquireOrFallback\(\(\) => this\.acquireCaptchaToken\(\)/)
  assert.match(src, /isReady: \(\) => !!\(this\.captcha && typeof this\.captcha\.isReady === 'function' && this\.captcha\.isReady\(\)\)/)
  const captcha = readFileSync(new URL('../../src/utils/captcha.js', import.meta.url), 'utf8')
  assert.match(captcha, /isReady: \(\) => embed\.controller\.state\.ready && !embed\.controller\.state\.disabled && !embed\.controller\.state\.errored/)
  // 桌面 webview 托管页：非交互等待放宽到 15 秒（实测 reset 后出 token 最慢 7.4 秒）
  assert.match(captcha, /createEmbedController\(\{\s*\/\/[^\n]*\n[^\n]*\n\s*timeoutMs: 15000,/)
  assert.match(src, /if \(got\.fallback\) \{[\s\S]*?await this\.loadCompatChallenge\(\)[\s\S]*?onboarding\.unlock\.compatAuto/)
})
