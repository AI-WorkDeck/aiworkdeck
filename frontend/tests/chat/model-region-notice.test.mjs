// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

// Item 302: closed-weight models the region rule hides do not appear in the picker; the model menu shows one line
// "Some models aren't available in your region." only when something was hidden for that reason; a saved pick of
// such a model falls back silently, any other lost pick is announced.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'
import { isClosedWeightModelId, showRegionNotice, announceSavedModelFallback } from '../../src/utils/modelRegion.js'

const read = (p) => readFileSync(new URL(p, import.meta.url), 'utf8')

test('closed-weight ids include ~ aliases; open-weight ids do not', () => {
  for (const id of ['anthropic/claude-sonnet-5.5', '~anthropic/claude-sonnet-latest', '~openai/gpt-latest', 'Google/gemini-3.6-flash']) {
    assert.equal(isClosedWeightModelId(id), true, id)
  }
  for (const id of ['deepseek/deepseek-v4-pro', '~moonshotai/kimi-latest', 'x-ai/grok-4.3', 'auto', '', null]) {
    assert.equal(isClosedWeightModelId(id), false, String(id))
  }
})

test('the notice shows only when the backend says something was hidden for region reasons', () => {
  assert.equal(showRegionNotice({ regionLimited: true }), true)
  for (const res of [{ regionLimited: false }, {}, null, undefined, { regionLimited: 'true' }]) {
    assert.equal(showRegionNotice(res), false, JSON.stringify(res))
  }
})

test('only a pick the region rule hides falls back silently; every other lost pick gets the toast', () => {
  const hidden = { regionLimited: true, regionHiddenVendors: ['anthropic', 'google'] }
  assert.equal(announceSavedModelFallback('anthropic/claude-sonnet-5.5', hidden), false)
  assert.equal(announceSavedModelFallback('~google/gemini-flash-latest', hidden), false)
  assert.equal(announceSavedModelFallback('openai/gpt-5.6-terra', hidden), true)
  assert.equal(announceSavedModelFallback('z-ai/glm-4', hidden), true)
  // off the website's list, region fine; an older backend without the field
  for (const res of [{ regionLimited: false, regionHiddenVendors: [] }, { regionLimited: true }, {}, null, undefined]) {
    assert.equal(announceSavedModelFallback('google/gemini-3.6-flash', res), true, JSON.stringify(res))
  }
  assert.equal(announceSavedModelFallback('', hidden), false)
})

test('the line is wired from /api/ai/models through the ⋯ menu into the model menu', () => {
  const dropdown = read('../../src/components/ModelSelectorDropdown.vue')
  assert.match(dropdown, /<text v-if="regionLimited"[^>]*>\{\{ \$t\('chat\.modelsRegionLimited'\) \}\}<\/text>/)
  assert.match(dropdown, /regionLimited: \{ type: Boolean, default: false \}/)
  const more = read('../../src/components/chat/ChatMoreMenu.vue')
  assert.match(more, /:region-limited="regionLimited"/)
  const chat = read('../../src/components/ChatInterface.vue')
  assert.match(chat, /:region-limited="modelsRegionLimited"/)
  assert.match(chat, /modelsRegionLimited\.value = showRegionNotice\(res\)/)
  assert.match(chat, /if \(!announceSavedModelFallback\(saved, res\)\) return/)
})

test('the line is tokenized in all 20 locales', async () => {
  const dir = new URL('../../src/locales/', import.meta.url)
  const locales = readdirSync(dir, { withFileTypes: true }).filter(d => d.isDirectory()).map(d => d.name)
  assert.equal(locales.length, 20)
  for (const loc of locales) {
    const mod = await import(new URL(`${loc}/chat.js`, dir))
    const text = mod.default.modelsRegionLimited
    assert.ok(typeof text === 'string' && text.trim().length > 0, loc)
  }
  assert.equal((await import(new URL('en-US/chat.js', dir))).default.modelsRegionLimited, "Some models aren't available in your region.")
})
