// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 思考深度：只在事务所、只在这个模型支持时带给后端；没选就不带这个字段。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { computed, ref, nextTick } from 'vue'
import { buildAgentStreamFactory } from '../_lib/agent-stream-factory.mjs'
import { EFFORT_KEY, modelEfforts, usableEffort } from '../../src/utils/reasoningEffort.js'

const LEVELS = ['low', 'medium', 'high']
const MODELS = [{ id: 'deep', efforts: LEVELS }, { id: 'plain' }, { id: 'odd', efforts: 'high' }]

/** 跑 ChatInterface 里真正的那一段 */
function picker({ pane, model, stored }) {
  const source = readFileSync(new URL('../../src/components/ChatInterface.vue', import.meta.url), 'utf8')
  const from = source.indexOf('const pickedEffort = ref(')
  const body = source.slice(from, source.indexOf('// 当前模型能不能直接读图', from))
  assert.ok(from > 0 && body.length > 100)
  const store = { [EFFORT_KEY]: stored }
  const uni = { getStorageSync: key => store[key], setStorageSync: (key, value) => { store[key] = value } }
  const currentModelId = ref(model)
  const out = new Function('ref', 'computed', 'uni', 'props', 'availableModels', 'currentModelId', 'EFFORT_KEY', 'modelEfforts', 'usableEffort',
    body + '\nreturn { currentModelEfforts, currentEffort, pickEffort }')(ref, computed, uni, { pane }, ref(MODELS), currentModelId, EFFORT_KEY, modelEfforts, usableEffort)
  return { ...out, currentModelId, store }
}

test('levels come from the catalogue only', () => {
  assert.deepEqual(modelEfforts(MODELS, 'deep'), LEVELS)
  for (const id of ['plain', 'odd', 'auto', 'gone', '', undefined]) assert.deepEqual(modelEfforts(MODELS, id), [])
  assert.deepEqual(modelEfforts(null, 'deep'), [])
})

test('the picked level survives a model that has none and comes back with one that does', () => {
  const p = picker({ pane: 'main', model: 'deep' })
  assert.equal(p.currentEffort.value, '')
  p.pickEffort('high')
  assert.equal(p.currentEffort.value, 'high')
  assert.equal(p.store[EFFORT_KEY], 'high')
  p.currentModelId.value = 'auto'
  assert.equal(p.currentEffort.value, '')
  assert.deepEqual(p.currentModelEfforts.value, [])
  p.currentModelId.value = 'deep'
  assert.equal(p.currentEffort.value, 'high')
  p.pickEffort('')
  assert.equal(p.currentEffort.value, '')
})

test('an unknown stored level and the other two layouts mean automatic', () => {
  assert.equal(picker({ pane: 'main', model: 'deep', stored: 'xhigh' }).currentEffort.value, '')
  const other = picker({ pane: '', model: 'deep', stored: 'high' })
  assert.equal(other.currentEffort.value, '')
  assert.deepEqual(other.currentModelEfforts.value, [])
})

test('the request carries the level at the moment of sending, and no field when automatic', async () => {
  globalThis.window = { addEventListener() {} }
  globalThis.document = { visibilityState: 'visible', addEventListener() {} }
  const sent = []
  globalThis.fetch = async (url, init = {}) => {
    if (String(url).includes('/api/agent/connect/')) return { ok: true, status: 200, body: { getReader: () => ({ read: () => new Promise(() => {}) }) } }
    if (String(url).includes('/api/agent/chat')) {
      sent.push(JSON.parse(init.body))
      return { ok: true, status: 200, json: async () => ({ data: { status: 'accepted', messageId: 'm', state: 'applied', submissionMode: 'steer' } }) }
    }
    return { ok: true, status: 200, json: async () => [] }
  }
  let level = ''
  const stream = buildAgentStreamFactory({ options: { reasoningEffort: () => level } })
  const send = async () => {
    const pending = stream.sendMessage({ prompt: '看看', projectId: 1 })
    for (let i = 0; i < 5; i++) { await new Promise(resolve => setImmediate(resolve)); await nextTick() }
    await pending
  }
  try {
    await send()
    level = 'high'
    await send()
    assert.equal(sent.length, 2)
    assert.equal('reasoningEffort' in sent[0], false)
    assert.equal(sent[1].reasoningEffort, 'high')
  } finally { stream.resetSSE() }
})
