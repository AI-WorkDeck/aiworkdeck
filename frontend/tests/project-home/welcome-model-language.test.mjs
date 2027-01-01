// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Film round 1 #1: after switching the app language, the welcome model picker kept the automatic option's
// label in the old language until restart, because the label was stored in selectedModel.name at load time.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { JSDOM } from 'jsdom'
import { parse } from '@vue/compiler-sfc'
import { compile } from '@vue/compiler-dom'
import * as pricing from '../../src/utils/modelPricing.js'
import * as processing from '../../src/utils/modelProcessing.js'

const dom = new JSDOM('<body></body>')
for (const key of ['window', 'document', 'Element', 'HTMLElement', 'SVGElement', 'Node']) globalThis[key] = dom.window[key]
const Vue = await import('vue')
const noop = () => {}
const stub = { render: () => null }
function component(file, bindings) {
  const { descriptor } = parse(readFileSync(new URL(file, import.meta.url), 'utf8'))
  const script = descriptor.script.content.replace(/import[\s\S]*?from\s+['"][^'"]+['"]\s*\n/g, '').replace('export default', 'return')
  const result = new Function(...Object.keys(bindings), script)(...Object.values(bindings))
  result.render = new Function('Vue', compile(descriptor.template.content, { mode: 'function' }).code)(Vue)
  return result
}
const dropdown = component('../../src/components/ModelSelectorDropdown.vue', pricing)
const catalog = { models: [{ id: 'model-a', name: 'Model A', vendor: 'Vendor', vision: true }], defaultModel: 'model-a' }
globalThis.uni = { getStorageSync: () => 'auto' }
const Welcome = component('../../src/components/welcome/WelcomePane.vue', {
  ...processing, ModelSelectorDropdown: dropdown, CloudAcceptDialog: stub, FolderCatalog: stub, AccountProjectCatalog: stub, FirstTasks: stub, firstTasksOver: () => true, closeFirstTasks: () => {},
  fetchAiModels: async () => catalog,
  getMyProjects: async () => [], getTelemetrySettings: async () => ({ enabled: false }), getRecentProjectIds: () => [],
  getCurrentUser: () => null, isDesktopHost: () => false, host: {}, siteBaseUrl: () => '', setGlobalOverlay: noop,
  ICONS: {}, buildRecentProjects: () => [], loadTelemetryNoticeDismissed: () => true, uniStorage: {}, saveTelemetryNoticeDismissed: noop,
  createLocalServiceRetry: () => ({ failed: noop, dispose: noop }),
  onServerRecovered: () => noop, serverMaintenance: { active: false }, maintenanceText: () => '',
})
const settle = async () => { await new Promise(resolve => setTimeout(resolve, 0)); await Vue.nextTick() }
const strings = {
  'en-US': { 'chat.autoModelName': 'Auto-select model (recommended)' },
  'zh-CN': { 'chat.autoModelName': '自动选择模型（推荐）' },
}

test('the automatic model label follows a live language switch, on the button and in the open list', async () => {
  const language = Vue.ref('en-US')
  const root = document.createElement('div'); document.body.append(root)
  const app = Vue.createApp(Welcome)
  app.config.globalProperties.$t = key => strings[language.value][key] || key
  app.config.warnHandler = noop
  const vm = app.mount(root)
  await settle()
  const button = () => root.querySelector('[data-quick="model"]').textContent
  assert.match(button(), /Auto-select model \(recommended\)/)

  language.value = 'zh-CN'
  await Vue.nextTick()
  assert.match(button(), /自动选择模型（推荐）/)
  assert.doesNotMatch(button(), /Auto-select/)

  // Choosing the automatic option from the list (which hands over an object with a name) stays live too.
  root.querySelector('[data-quick="model"]').dispatchEvent(new window.Event('tap'))
  await settle()
  assert.match(root.querySelector('.model-auto-name').textContent, /自动选择模型（推荐）/)
  root.querySelector('.model-auto-option').dispatchEvent(new window.Event('tap', { bubbles: true }))
  await Vue.nextTick()
  language.value = 'en-US'
  await Vue.nextTick()
  assert.match(button(), /Auto-select model \(recommended\)/)
  assert.equal(vm.explicitModel.id, 'auto')
  app.unmount(); root.remove()
})
