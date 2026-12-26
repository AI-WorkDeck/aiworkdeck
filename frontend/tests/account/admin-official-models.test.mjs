// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// The official models card of the settings page, rendered from the real template with the real zh-CN text
// (dev-board#2863). A background model chosen earlier still decides what is spent, so its row must stay in view
// until the saved choice is gone.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'
import { compileTemplate } from 'vue/compiler-sfc'
import * as Vue from 'vue'
import * as SSR from 'vue/server-renderer'
import { modelFieldsToSave } from '../../src/utils/modelSettings.js'

const source = readFileSync(new URL('../../src/components/admin/AdminPane.vue', import.meta.url), 'utf8')
const localeRoot = new URL('../../src/locales/', import.meta.url)
const adminText = (locale) => new Function(
  readFileSync(new URL(`${locale}/admin.js`, localeRoot), 'utf8').replace(/^\s*export\s+default\s*/m, 'return '))()
const zh = adminText('zh-CN')

const open = '<template #official-models>'
const from = source.indexOf(open) + open.length
const compiled = compileTemplate({
  source: source.slice(from, source.indexOf('</template>', from)),
  filename: 'AdminPane.vue', id: 'official-models', ssr: true, ssrCssVars: [],
})
assert.deepEqual(compiled.errors, [])
const body = compiled.code
  .replace(/^import \{([\s\S]*?)\} from "vue"$/m, 'const {$1} = Vue')
  .replace(/^import \{([\s\S]*?)\} from "vue\/server-renderer"$/m, 'const {$1} = SSR')
  .replace(/\bas\b/g, ':')
  .replace('export function ssrRender', 'function ssrRender')
const ssrRender = new Function('Vue', 'SSR', body + ';return ssrRender')(Vue, SSR)

/** Label and hint of every row the card shows. */
async function rows(page, ownAiAvailable = true) {
  const shown = []
  const app = Vue.createSSRApp({
    ssrRender,
    data: () => ({
      ownAiAvailable, storedModels: page.storedModels, form: page.form, legacyProvider: null,
      modelCatalogNeedsSignIn: false, modelCatalogError: '', defaultModelHint: '', catalogModels: [],
    }),
    methods: { modelLabels: () => [], modelIndex: () => 0, onModelPick() {}, isReferencePrice: () => false, switchToOfficialChannel() {}, onLoginAccount() {} },
  })
  app.component('SettingsRow', { props: ['label', 'hint'], setup(props) { shown.push({ label: props.label, hint: props.hint }); return () => Vue.h('div') } })
  app.component('SettingsSection', { props: ['title'], render() { return Vue.h('section', this.$slots.default?.()) } })
  app.component('AwdSelect', { render: () => Vue.h('div') })
  app.config.globalProperties.$t = (key) => key.split('.').slice(1).reduce((o, k) => o[k], zh)
  await SSR.renderToString(app)
  return shown
}
const labels = async (page) => (await rows(page)).map((r) => r.label)

function pageWith(subagentModel) {
  const models = { defaultModel: '', auxModel: '', subagentModel }
  return { form: { ai: { ...models } }, storedModels: { ...models }, modelCatalog: null, $t: (k) => k, loadModelCatalog() {} }
}

/** handleSave as written in the page. */
async function save(page) {
  const at = source.indexOf('async handleSave() {')
  const code = source.slice(at + 'async handleSave() {'.length, source.indexOf('\n    },', at))
  const sent = []
  const AsyncFunction = (async () => {}).constructor
  const ok = await new AsyncFunction('saveAdminConfig', 'modelFieldsToSave', 'uni', 'errorText', code)
    .call(page, async (p) => { sent.push(p) }, modelFieldsToSave, { showToast() {}, $emit() {} }, String)
  assert.equal(ok, true)
  return sent
}

test('a background model saved earlier keeps its row, worded after the renamed row above it', async () => {
  const shown = await rows(pageWith('z-ai/glm-5.2'))
  assert.deepEqual(shown.map((r) => r.label), ['默认模型', '后台小任务', '后台任务模型'])
  assert.equal(shown[2].hint, '留空即继承上面的“后台小任务”。')
})

test('without a saved background model the row is not there', async () => {
  assert.deepEqual(await labels(pageWith('')), ['默认模型', '后台小任务'])
})

test('back to inherit: the row stays until saved, and goes once saved', async () => {
  const page = pageWith('z-ai/glm-5.2')
  page.form.ai.subagentModel = ''
  assert.ok((await labels(page)).includes('后台任务模型'), 'the saved choice still applies, so it stays in view')
  assert.deepEqual(await save(page), [{ ai: { subagentModel: '' } }])
  assert.ok(!(await labels(page)).includes('后台任务模型'))
})

test('the small-tasks hint mentions the current account only to people who can register one', async () => {
  const hint = async (available) => (await rows(pageWith(''), available))[1].hint
  assert.equal(await hint(true), '起标题、整理记忆等，也用当前账户')
  assert.equal(await hint(false), '起标题、整理记忆等')
})

test('in every language the inherit wording names the small-tasks row by its label', () => {
  const locales = readdirSync(localeRoot).filter((d) => /^[a-z]{2}-[A-Z]{2}$/.test(d))
  assert.equal(locales.length, 20)
  for (const locale of locales) {
    const text = adminText(locale)
    assert.ok(text.inheritAux.includes(text.ownAi.auxTaskLabel), `${locale} inheritAux`)
    assert.ok(text.subagentModelNote.includes(text.ownAi.auxTaskLabel), `${locale} subagentModelNote`)
    assert.ok(text.ownAi.auxTaskHintShort && text.ownAi.auxTaskHintShort !== text.ownAi.auxTaskHint, `${locale} auxTaskHintShort`)
  }
})
