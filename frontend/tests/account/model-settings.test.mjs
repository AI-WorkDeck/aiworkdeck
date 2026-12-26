// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { effectiveModelSetting } from '../../src/utils/modelSettings.js'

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

test('the settings page lists, selects and saves the value in effect', () => {
  const pane = readFileSync(new URL('../../src/components/admin/AdminPane.vue', import.meta.url), 'utf8')
  assert.ok(!/this\.form\.ai\[field\] \|\| ''/.test(pane), 'no place reads the saved id directly')
  const save = pane.slice(pane.indexOf('async handleSave()'))
  const used = save.indexOf('this.useEffectiveModels()')
  assert.ok(used > 0 && used < save.indexOf('saveAdminConfig(this.form)'))
  const body = pane.slice(pane.indexOf('useEffectiveModels() {') + 22)
  const form = { ai: { defaultModel: 'qwen/qwen3.8-max', auxModel: 'qwen/qwen3.7-flash', subagentModel: '' } }
  new Function(body.slice(0, body.indexOf('\n    },'))).call({
    form, effectiveModel: (field) => effectiveModelSetting(field, form.ai[field], intl),
  })
  assert.deepEqual(form.ai, { defaultModel: 'deepseek/deepseek-v4-pro', auxModel: '', subagentModel: '' })
})
