// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 企业洁净版（dev-board#1941）：本版本不含的组件在「设置 → 组件管理」里只读展示「本版本不含」，
// 不出现任何下载入口；其余组件与标准版一致。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'
import { createOptionalComponentsController } from '../../src/composables/useOptionalComponents.js'
import { createComponentDownloadManager } from '../../src/composables/useComponentDownloads.js'
import zh from '../../src/locales/zh-CN/components.js'
import en from '../../src/locales/en-US/components.js'

const source = readFileSync(new URL('../../src/components/OptionalComponentCard.vue', import.meta.url), 'utf8')
const script = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>'))
  .replace(/^import\s[\s\S]*?from\s+'[^']+'\s*;?\s*$/gm, '')

function t(messages) {
  return (key, params) => {
    const raw = key.split('.').reduce((o, k) => (o || {})[k], { components: messages })
    return typeof raw === 'string' ? raw.replace(/\{(\w+)\}/g, (_, k) => String((params || {})[k])) : key
  }
}

function te(messages) {
  return (key) => typeof key.split('.').reduce((o, k) => (o || {})[k], { components: messages }) === 'string'
}

function card(item, messages = zh) {
  const component = new Function(script.replace('export default', 'return'))()
  const vm = Object.assign({}, component.methods, { item, $t: t(messages), $te: te(messages) })
  for (const [key, fn] of Object.entries(component.computed)) Object.defineProperty(vm, key, { get: () => fn.call(vm) })
  return vm
}

const response = {
  components: [{ packId: 'mineru-runtime', service: 'mineru-service', installed: false, downloadBytes: 1, modelId: 'mineru-models', featureKeys: [] }],
  excludedComponents: [
    { packId: 'pptx-runtime', service: 'pptx-service', featureKeys: ['pptxGenerate'] },
    { packId: 'kokoro-runtime', service: 'kokoro-service', featureKeys: ['ttsPanel'] },
  ],
}

test('load keeps excluded components apart from the downloadable ones', async () => {
  const c = createOptionalComponentsController({ optionalComponents: async () => response, sleep: async () => {} })
  await c.load()
  assert.deepEqual(c.state.items.map((i) => i.packId), ['mineru-runtime'])
  assert.deepEqual(c.state.excluded.map((i) => [i.packId, i.localeKey, i.phase]),
    [['pptx-runtime', 'pptxRuntime', 'excluded'], ['kokoro-runtime', 'kokoroRuntime', 'excluded']])
})

test('a standard-build response has no excluded entries', async () => {
  const c = createOptionalComponentsController({ optionalComponents: async () => ({ components: response.components }), sleep: async () => {} })
  await c.load()
  assert.deepEqual(c.state.excluded, [])
})

test('the card says "not included in this edition" and names what is unavailable, in both languages', () => {
  const item = { packId: 'pptx-runtime', localeKey: 'pptxRuntime', phase: 'excluded' }
  const z = card(item, zh)
  assert.equal(z.stateLine, zh.notIncludedState)
  assert.match(z.usageLine, /不包含该组件/)
  assert.ok(z.usageLine.includes(zh.pptxRuntime.unlocks))
  const e = card(item, en)
  assert.equal(e.stateLine, 'Not included in this edition')
  assert.ok(e.usageLine.includes(en.pptxRuntime.unlocks))
})

test('no download-style control can show on an excluded card', () => {
  const tpl = source.slice(0, source.indexOf('<script>'))
  for (const m of tpl.matchAll(/<view v-if="([^"]*)" class="oc-btn[^>]*>/g)) {
    assert.match(m[1], /phase === '(model|ready|idle|failed)'/, `button guard ${m[1]} must be tied to a non-excluded phase`)
  }
  assert.ok(!/phase !== 'excluded'" class="oc-btn/.test(tpl))
  assert.match(tpl, /v-if="item\.phase !== 'excluded'" class="oc-size"/, 'no size or download line for an excluded component')
})

test('settings page lists excluded components under the cards', () => {
  const pane = readFileSync(new URL('../../src/components/admin/AdminPane.vue', import.meta.url), 'utf8')
  assert.match(pane, /v-for="item in optional\.state\.excluded"/)
})

test('all 20 locales carry both keys', () => {
  const dir = new URL('../../src/locales/', import.meta.url)
  const locales = readdirSync(dir, { withFileTypes: true }).filter((d) => d.isDirectory())
  assert.equal(locales.length, 20)
  for (const d of locales) {
    const src = readFileSync(new URL(`${d.name}/components.js`, dir), 'utf8')
    for (const k of ['notIncludedState', 'notIncludedNote']) assert.match(src, new RegExp(`${k}"?:`), `${d.name} lacks ${k}`)
    assert.match(src, /notIncludedNote"?: ['"][^]*\{unlocks\}/, `${d.name} note must keep the {unlocks} placeholder`)
  }
})

test('the app-level download manager (what Settings reads) exposes the excluded components too', async () => {
  const m = createComponentDownloadManager({ optionalComponents: async () => response, sleep: async () => {} })
  assert.deepEqual(m.state.excluded, [])
  await m.load()
  assert.deepEqual(m.state.excluded.map((i) => i.packId), ['pptx-runtime', 'kokoro-runtime'])
  assert.deepEqual(m.state.items.map((i) => i.packId), ['mineru-runtime'])
})

test('clean edition: the OCR card never mentions PPT or the excluded components, standard text unchanged', async () => {
  const { readdirSync } = await import('node:fs')
  const dir = new URL('../../src/locales/', import.meta.url)
  const c = createOptionalComponentsController({ optionalComponents: async () => response, sleep: async () => {} })
  await c.load()
  assert.equal(c.state.items[0].cleanEdition, true)
  const std = createOptionalComponentsController({ optionalComponents: async () => ({ components: response.components }), sleep: async () => {} })
  await std.load()
  assert.equal(std.state.items[0].cleanEdition, false)
  for (const d of readdirSync(dir, { withFileTypes: true }).filter((x) => x.isDirectory())) {
    const messages = (await import(new URL(`${d.name}/components.js`, dir))).default
    const excludedNames = [messages.pptxRuntime.name, messages.kokoroRuntime.name]
    const clean = card({ ...c.state.items[0] }, messages).usageLine
    assert.ok(messages.mineruRuntime.unlocksClean && messages.mineruRuntime.impactClean, `${d.name} lacks the clean OCR copy`)
    for (const n of excludedNames) assert.ok(!clean.includes(n), `${d.name}: clean OCR card names "${n}"`)
    assert.ok(!/PPT/i.test(clean), `${d.name}: clean OCR card mentions PPT: ${clean}`)
    const standard = card({ ...std.state.items[0] }, messages).usageLine
    assert.ok(standard.includes(messages.mineruRuntime.unlocks), `${d.name}: standard text must stay`)
  }
})
