// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Patrol 20261202-2010: the autocomplete consent text told China-platform users their context
// goes to "Kimi K3 and Qwen3.8 Max", while that channel uses Qwen3.8 Max + Qwen3.8 Flash.
// The names now come from the backend (/api/ai/config writingReviewModels).
import test from 'node:test'
import assert from 'node:assert/strict'
import { readdirSync } from 'node:fs'
import { setWritingReviewModels, loadWritingReviewModels, writingReviewersText } from '../../src/utils/writingReviewModels.js'
import { makeInlineReviewVm } from '../_lib/inline-review-panel-vm.mjs'

const localesDir = new URL('../../src/locales/', import.meta.url)

test('no locale hard-codes the reviewer models; every consent string takes {reviewers}', async () => {
  for (const locale of readdirSync(localesDir).filter((d) => /^[a-z]{2}-[A-Z]{2}$/.test(d))) {
    const mod = await import(new URL(`${locale}/editor.js`, localesDir))
    const editor = mod.default
    for (const text of [editor.writingAssist.policy, editor.inlineReview.autocompleteHint]) {
      assert.ok(text.includes('{reviewers}'), `${locale}: ${text}`)
      assert.ok(!/Kimi K3|Grok 4|Qwen3\.8 (Max|Flash)/.test(text), `${locale}: ${text}`)
    }
  }
})

test('the China platform pair is named as the backend reports it', async () => {
  await loadWritingReviewModels(async () => ({ writingReviewModels: ['Qwen3.8 Max', 'Qwen3.8 Flash'] }))
  const zh = writingReviewersText('zh-CN')
  assert.ok(zh.includes('Qwen3.8 Max') && zh.includes('Qwen3.8 Flash') && !zh.includes('Kimi'), zh)
  assert.equal(writingReviewersText('en-US'), 'Qwen3.8 Max and Qwen3.8 Flash')
  const vm = makeInlineReviewVm(null, {})
  assert.equal(vm.reviewersText(), 'Qwen3.8 Max and Qwen3.8 Flash')
})

test('before the config arrives, or if it fails, every possible reviewer is named', async () => {
  setWritingReviewModels(null)
  await loadWritingReviewModels(async () => { throw new Error('offline') })
  assert.equal(writingReviewersText('en-US'), 'Kimi K3, Grok 4.3, Qwen3.8 Max, and Qwen3.8 Flash')
})

// RC 0.94.0 (Q, r2005-d): zh-CN showed "Qwen3.8 Max和Qwen3.8 Flash". docs/i18n zh style: no space between CJK
// characters, one space next to Latin words or numbers; full-width punctuation (、) takes no space.
test('Chinese lists put one space between 和 and the Latin model names', async () => {
  await loadWritingReviewModels(async () => ({ writingReviewModels: ['Qwen3.8 Max', 'Qwen3.8 Flash'] }))
  assert.equal(writingReviewersText('zh-CN'), 'Qwen3.8 Max 和 Qwen3.8 Flash')
  assert.equal(writingReviewersText('zh-TW'), 'Qwen3.8 Max 和 Qwen3.8 Flash')
  setWritingReviewModels(['Kimi K3', 'Qwen3.8 Max', 'Qwen3.8 Flash'])
  assert.equal(writingReviewersText('zh-CN'), 'Kimi K3、Qwen3.8 Max 和 Qwen3.8 Flash')
  assert.equal(writingReviewersText('ja-JP'), 'Kimi K3、Qwen3.8 Max、Qwen3.8 Flash', 'other locales unchanged')
})
