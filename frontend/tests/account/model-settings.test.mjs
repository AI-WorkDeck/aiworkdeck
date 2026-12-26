// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { effectiveModelSetting, modelFieldsToSave } from '../../src/utils/modelSettings.js'

const intl = {
  provider: 'openrouter', defaultModel: 'deepseek/deepseek-v4-pro',
  models: [{ id: 'deepseek/deepseek-v4-pro' }, { id: 'moonshotai/kimi-k3' }],
}

test('a saved default the international site no longer offers is shown as the default in effect', () => {
  assert.equal(effectiveModelSetting('defaultModel', 'qwen/qwen3.8-max', intl), 'deepseek/deepseek-v4-pro')
  assert.equal(effectiveModelSetting('defaultModel', 'moonshotai/kimi-k3', intl), 'moonshotai/kimi-k3')
  assert.equal(effectiveModelSetting('defaultModel', '', intl), '')
  assert.equal(effectiveModelSetting('defaultModel', 'a/gone', { ...intl, defaultModel: 'a/also-gone' }), '')
})

test('helper models no longer offered go back to the built-in choice', () => {
  for (const field of ['auxModel', 'subagentModel']) assert.equal(effectiveModelSetting(field, 'qwen/qwen3.7-flash', intl), '')
})

test('own key, China site and an unread list keep the saved id', () => {
  for (const catalog of [null, {}, { ...intl, provider: 'bailian' }, { ...intl, provider: undefined }, { ...intl, models: [] }]) {
    assert.equal(effectiveModelSetting('defaultModel', 'qwen/qwen3.8-max', catalog), 'qwen/qwen3.8-max')
  }
})

const stored = { defaultModel: 'moonshotai/kimi-k3', auxModel: 'qwen/qwen3.7-flash', subagentModel: '' }

test('a save writes the model fields the user changed and those whose stored model is gone, nothing else', () => {
  assert.deepEqual(modelFieldsToSave(stored, stored, intl), { auxModel: '' })
  assert.deepEqual(modelFieldsToSave({ ...stored, defaultModel: 'deepseek/deepseek-v4-pro' }, stored, intl), { defaultModel: 'deepseek/deepseek-v4-pro', auxModel: '' })
  assert.deepEqual(modelFieldsToSave({ ...stored, defaultModel: '' }, stored, intl), { defaultModel: '', auxModel: '' }, 'back to the built-in default')
  for (const catalog of [null, { ...intl, provider: 'bailian' }, { ...intl, models: [] }]) assert.deepEqual(modelFieldsToSave(stored, stored, catalog), {})
})

test('while the list hides models for the region, an untouched stored model is not replaced', () => {
  const hidden = { ...intl, regionLimited: true }
  const saved = { defaultModel: 'anthropic/claude-sonnet-5', auxModel: '', subagentModel: 'openai/gpt-5.6-terra' }
  assert.equal(effectiveModelSetting('defaultModel', saved.defaultModel, hidden), 'deepseek/deepseek-v4-pro', 'shown: the model in effect')
  assert.deepEqual(modelFieldsToSave(saved, saved, hidden), {})
  assert.deepEqual(modelFieldsToSave({ ...saved, defaultModel: 'moonshotai/kimi-k3' }, saved, hidden), { defaultModel: 'moonshotai/kimi-k3' })
})

/** handleSave as written in the page, run against a fake page. */
async function save(form, storedModels, modelCatalog, whileSaving = () => {}) {
  const pane = readFileSync(new URL('../../src/components/admin/AdminPane.vue', import.meta.url), 'utf8')
  const from = pane.indexOf('async handleSave() {')
  const body = pane.slice(from + 'async handleSave() {'.length, pane.indexOf('\n    },', from))
  const sent = []
  const page = { form: { ai: form }, storedModels: { ...storedModels }, modelCatalog, $t: (k) => k, loadModelCatalog() {} }
  const AsyncFunction = (async () => {}).constructor
  const ok = await new AsyncFunction('saveAdminConfig', 'modelFieldsToSave', 'uni', 'errorText', body)
    .call(page, async (p) => { sent.push(p); whileSaving(page) }, modelFieldsToSave, { showToast() {} }, String)
  return { ok, sent, page }
}

test('the settings page sends no untouched model, and keeps form and stored values in step after a save', async () => {
  const saved = { defaultModel: 'anthropic/claude-sonnet-5', auxModel: '', subagentModel: '' }
  const other = { activeProvider: 'AWD_CLOUD', networkRegion: 'auto', crossBorderConsent: true }
  const hidden = await save({ ...other, ...saved }, saved, { ...intl, regionLimited: true })
  assert.equal(hidden.ok, true)
  assert.deepEqual(hidden.sent, [{ ai: other }])
  assert.equal(hidden.page.form.ai.defaultModel, 'anthropic/claude-sonnet-5')
  const gone = await save({ ...other, ...stored }, stored, intl)
  assert.deepEqual(gone.sent, [{ ai: { ...other, auxModel: '' } }])
  assert.deepEqual(gone.page.storedModels, { ...stored, auxModel: '' })
  assert.equal(gone.page.form.ai.auxModel, '')
})

test('a model chosen while a save is under way is not put back by that save, and the next save writes it', async () => {
  const saved = { defaultModel: 'deepseek/deepseek-v4-pro', auxModel: '', subagentModel: '' }
  const other = { activeProvider: 'AWD_CLOUD' }
  const first = await save({ ...other, ...saved, defaultModel: 'moonshotai/kimi-k3' }, saved, intl,
    (page) => { page.form.ai.defaultModel = 'x-ai/grok-4.3' })
  assert.deepEqual(first.sent, [{ ai: { ...other, defaultModel: 'moonshotai/kimi-k3' } }])
  assert.equal(first.page.form.ai.defaultModel, 'x-ai/grok-4.3')
  assert.equal(first.page.storedModels.defaultModel, 'moonshotai/kimi-k3')
  assert.deepEqual(modelFieldsToSave(first.page.form.ai, first.page.storedModels, intl), { defaultModel: 'x-ai/grok-4.3' })
})

test('the settings page shows the value in effect and remembers what is stored', () => {
  const pane = readFileSync(new URL('../../src/components/admin/AdminPane.vue', import.meta.url), 'utf8')
  assert.ok(!/this\.form\.ai\[field\] \|\| ''/.test(pane), 'no place reads the saved id directly')
  const load = pane.slice(pane.indexOf('async loadConfig()'), pane.indexOf('async handleSave()'))
  assert.match(load, /this\.storedModels = \{\s*defaultModel: this\.form\.ai\.defaultModel,\s*auxModel: this\.form\.ai\.auxModel,\s*subagentModel: this\.form\.ai\.subagentModel,\s*\}/)
})
