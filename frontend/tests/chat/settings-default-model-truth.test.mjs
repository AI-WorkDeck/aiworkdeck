// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 巡检 1203-1530：设置页「默认模型」写着 qwen3.8-max 当前生效，而对话框选的 DeepSeek 才是每轮实际用的。
// 设置页必须同时如实写出对话框在本机的选择（具体模型或自动选择模型）。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const admin = readFileSync(new URL('../../src/components/admin/AdminPane.vue', import.meta.url), 'utf8')
const chat = readFileSync(new URL('../../src/components/ChatInterface.vue', import.meta.url), 'utf8')

// 取出 `name(...) {` 开头的方法体（花括号配平），改写成可调用的函数
function extract(src, name) {
  const start = src.indexOf(`    ${name}() {`)
  assert.ok(start >= 0, `${name} not found`)
  let i = src.indexOf('{', start)
  let depth = 0
  for (; i < src.length; i++) {
    if (src[i] === '{') depth++
    else if (src[i] === '}' && --depth === 0) break
  }
  return new Function('uni', `return function ${name}() ${src.slice(src.indexOf('{', start), i + 1)}`)
}

function makeAdmin(stored, { defaultModel = 'qwen3.8-max', models = [{ id: 'deepseek-v4-pro-0813', name: 'DeepSeek-V4-Pro' }] } = {}) {
  const uni = { getStorageSync: (k) => (k === 'ai_selected_model' ? stored : '') }
  const inst = {
    composerModelId: '',
    catalogDefaultModel: defaultModel,
    catalogModels: models,
    $t: (k, p) => (p ? `${k}(${p.model})` : k),
  }
  inst.readComposerModel = extract(admin, 'readComposerModel')(uni).bind(inst)
  const hint = extract(admin, 'defaultModelHint')(uni)
  Object.defineProperty(inst, 'hint', { get: () => hint.call(inst) })
  inst.readComposerModel()
  return inst
}

test('composer on a specific model: Settings names it next to the default', () => {
  const inst = makeAdmin('deepseek-v4-pro-0813')
  assert.equal(inst.hint, 'admin.effectiveDefaultModel(qwen3.8-max)\nadmin.composerModelOverride(DeepSeek-V4-Pro)')
})

test('composer on Auto: Settings says chat does not use the default', () => {
  const inst = makeAdmin('auto')
  assert.equal(inst.hint, 'admin.effectiveDefaultModel(qwen3.8-max)\nadmin.composerAutoOverride')
})

test('composer matches the default, or nothing stored: only the default line', () => {
  assert.equal(makeAdmin('qwen3.8-max').hint, 'admin.effectiveDefaultModel(qwen3.8-max)')
  assert.equal(makeAdmin('').hint, 'admin.effectiveDefaultModel(qwen3.8-max)')
  assert.equal(makeAdmin(42).hint, 'admin.effectiveDefaultModel(qwen3.8-max)')
})

test('model missing from the catalogue is shown by id, not hidden', () => {
  assert.equal(makeAdmin('old-model', { models: [] }).hint, 'admin.effectiveDefaultModel(qwen3.8-max)\nadmin.composerModelOverride(old-model)')
})

test('wiring: template uses the hint, chat emits on every persist, Settings listens and unsubscribes', () => {
  assert.match(admin, /:label="\$t\('admin\.defaultModelLabel'\)" :hint="defaultModelHint"/)
  assert.match(chat, /uni\.setStorageSync\(MODEL_STORAGE_KEY, id \|\| ''\)\s*\n(?:\s*\/\/.*\n)*\s*uni\.\$emit\?\.\('awd:composer-model-changed'/)
  assert.match(admin, /uni\.\$on\('awd:composer-model-changed', this\._onComposerModelChanged\)/)
  assert.match(admin, /uni\.\$off\('awd:composer-model-changed', this\._onComposerModelChanged\)/)
  assert.match(admin, /async loadModelCatalog\(\) \{\s*if \(this\._modelCatalogDisposed\) return\s*this\.readComposerModel\(\)/)
})
