// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 思考那一行（dev-board#3182）：事务所里收着、点开才看、落定不替人收；另外两种布局照旧。真实组件源码（jsdom）。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
const require = createRequire(import.meta.url)
const { JSDOM } = require('jsdom'), { parse, compileScript } = require('@vue/compiler-sfc')
const dom = new JSDOM('<!doctype html><body></body>')
for (const key of ['window', 'document', 'Document', 'Element', 'Node', 'HTMLElement', 'SVGElement']) globalThis[key] = dom.window[key]
const observers = []
globalThis.ResizeObserver = class { constructor(fn) { this.fn = fn; observers.push(this) } observe() {} disconnect() { this.off = true } }
const Vue = require('vue/dist/vue.cjs.js')

const read = path => readFileSync(new URL('../../src/components/' + path, import.meta.url), 'utf8')
function load(path, deps) {
  const script = compileScript(parse(read(path)).descriptor, { id: 'x', inlineTemplate: true }).content
    .replace(/^import \{([^}]+)\} from ['"]vue['"].*$/gm, (_, names) => `const {${names.replace(/ as /g, ': ')}} = Vue`)
    .replace(/^import .*$/gm, '').replace('export default', 'return')
  return new Function('Vue', ...Object.keys(deps), script)(Vue, ...Object.values(deps))
}
const AwdFold = { props: ['open'], template: '<div v-if="open"><slot /></div>' }
const t = (key, params) => (params ? `${key}:${Object.values(params).join()}` : key)
const ThinkingCard = load('AgentMessage/ThinkingCard.vue', { MarkdownPreview: { props: ['content'], template: '<p>{{ content }}</p>' }, AwdFold, t })

function mount(component, props, provided = {}) {
  const state = Vue.reactive(props)
  const app = Vue.createApp({ render: () => Vue.h(component, { ...state }) })
  app.config.globalProperties.$t = t
  for (const [key, value] of Object.entries(provided)) app.provide(key, value)
  const el = document.createElement('div')
  app.mount(el)
  return { state, el, app, body: () => el.querySelector('.body') }
}
const live = { variant: 'ghost', status: 'thinking', content: '先看合同第三条', startTime: Date.now() }

test('事务所：正在想也只有一行，点开才看得到，落定后还开着', async () => {
  const { state, el, body, app } = mount(ThinkingCard, { ...live, quiet: true })
  assert.equal(body(), null)
  assert.equal(el.querySelector('.header').getAttribute('aria-expanded'), 'false')
  el.querySelector('.header').click(); await Vue.nextTick()
  assert.match(body().textContent, /第三条/)
  state.status = 'done'; state.duration = 12; await Vue.nextTick(); await Vue.nextTick()
  assert.ok(body(), '点开过的，想完不替人收')
  assert.ok(el.querySelector('.thinking-card.is-opened'), '答完收步骤时靠它认出「正在看」')
  assert.match(el.querySelector('.title').textContent, /^\s*chat\.thoughtFor/)
  app.unmount()
})

test('事务所：没点开过的，想完仍是收着的一行；没有内容时不画箭头', async () => {
  const { state, el, body, app } = mount(ThinkingCard, { ...live, content: '', quiet: true })
  assert.equal(el.querySelector('.chevron-icon'), null)
  state.content = '看完了'; state.status = 'done'; await Vue.nextTick()
  assert.equal(body(), null)
  assert.ok(el.querySelector('.chevron-icon'))
  app.unmount()
})

test('另外两种布局照旧：想的时候摊着，想完收起', async () => {
  const { state, body, app } = mount(ThinkingCard, { ...live })
  assert.ok(body())
  state.status = 'done'; await Vue.nextTick(); await Vue.nextTick()
  assert.equal(body(), null)
  app.unmount()
})

test('点开时还在想：跟着最新一行；人往上翻就不拽，翻回底接着跟；想完再点开从头看', async () => {
  const { state, el, body, app } = mount(ThinkingCard, { ...live, quiet: true })
  el.querySelector('.header').click(); await Vue.nextTick(); await Vue.nextTick()
  const box = body(), grow = () => observers.at(-1).fn()
  Object.defineProperties(box, { scrollHeight: { value: 900, configurable: true }, clientHeight: { value: 320 } })
  grow(); assert.equal(box.scrollTop, 900)
  box.scrollTop = 100; box.dispatchEvent(new dom.window.Event('scroll'))
  grow(); assert.equal(box.scrollTop, 100)
  box.scrollTop = 580; box.dispatchEvent(new dom.window.Event('scroll'))
  grow(); assert.equal(box.scrollTop, 900)
  state.status = 'done'; await Vue.nextTick()
  el.querySelector('.header').click(); await Vue.nextTick(); await Vue.nextTick()
  assert.ok(observers.at(-1).off, '收起就不再量')
  el.querySelector('.header').click(); await Vue.nextTick(); await Vue.nextTick()
  Object.defineProperty(body(), 'scrollHeight', { value: 900 })
  grow(); assert.equal(body().scrollTop, 0)
  app.unmount()
})

test('步骤里的那一种和外面的画成同一个样；只有事务所', () => {
  const none = () => null
  const ProcessCard = load('AgentMessage/ProcessCard.vue', {
    ThinkingCard, SubtaskResultCard: {}, FileTypeIcon: {}, AwdFold, toolDisplayName: code => code, toolFileSubject: none,
    humanizeToolOutput: none, isInternalToolOutput: () => false, copyToClipboard() {}, isEnglish: () => false, t,
    editProblem: none, editTarget: () => '', editTargetStart: () => '',
  })
  const process = { title: '核对期限', items: [{ type: 'thinking', status: 'done', content: 'x', duration: 3 }, { type: 'tool', code: 'a({})', status: 'success' }] }
  const quiet = mount(ProcessCard, { process }, { quietThinking: Vue.ref(true) })
  const usual = mount(ProcessCard, { process })
  return Vue.nextTick().then(() => {
    assert.ok(quiet.el.querySelector('.thinking-card.ghost.is-quiet'))
    assert.equal(quiet.el.querySelector('.thinking-inline'), null)
    assert.ok(usual.el.querySelector('.thinking-inline'))
    assert.equal(usual.el.querySelector('.thinking-card'), null)
    quiet.app.unmount(); usual.app.unmount()
  })
})

test('只由「对话开在事务所里」打开这个样子', () => {
  assert.match(read('ChatInterface.vue'), /provide\('quietThinking', computed\(\(\) => !!props\.pane\)\)/)
  assert.match(read('AgentMessage/RootBubble.vue'), /:quiet="!!quietThinking"/)
})
