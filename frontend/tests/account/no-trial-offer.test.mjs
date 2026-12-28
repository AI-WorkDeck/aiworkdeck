// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 官网不再给新试用（dev-board#2827 第 8 点）：界面上没有「14 天或 80 次」，也没有试用余额。
import test from 'node:test'
import assert from 'node:assert/strict'
import { existsSync, readdirSync, readFileSync } from 'node:fs'

const src = new URL('../../src/', import.meta.url)

test('no language offers a trial of days and calls', async () => {
  for (const locale of readdirSync(new URL('locales/', src))) {
    const file = new URL(`locales/${locale}/account.js`, src)
    if (!existsSync(file)) continue
    const { default: account } = await import(file)
    const left = ['trialNotStarted', 'trialActive', 'trialExhaustedCalls', 'trialExpiredDays', 'trialStale', 'trialTerms']
      .filter((key) => key in account)
    assert.deepEqual(left, [], locale)
  }
})

test('nothing reads the trial balance any more', () => {
  assert.equal(existsSync(new URL('utils/trialBalanceText.js', src)), false)
  assert.doesNotMatch(readFileSync(new URL('services/api.js', src), 'utf8'), /getTrialBalance/)
})
