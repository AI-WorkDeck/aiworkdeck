// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 步骤卡（dev-board#2588 走查）：只有一次工具调用时，标题与「成功 / 已完成」各写一次。真实组件源码（jsdom）。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
const require = createRequire(import.meta.url)
const { JSDOM } = require('jsdom'), { parse, compileScript } = require('@vue/compiler-sfc')
const dom = new JSDOM('<!doctype html><body></body>')
for (const key of ['window', 'document', 'Document', 'Element', 'Node', 'HTMLElement', 'SVGElement']) globalThis[key] = dom.window[key]
const Vue = require('vue/dist/vue.cjs.js')

const read = path => readFileSync(new URL('../../src/' + path, import.meta.url), 'utf8')
const NAMES = { list_matter_tasks: '查看案件日程', list_matter_files: '查看案件文件' }
const DEPS = {
  ThinkingCard: { template: '<i class="thinking" />' }, SubtaskResultCard: {}, AwdFold: { props: ['open'], template: '<slot v-if="open" />' }, FileTypeIcon: {},
  toolDisplayName: code => NAMES[String(code).split('(')[0]] || code, toolFileSubject: () => null,
  humanizeToolOutput: () => null, isInternalToolOutput: () => false, copyToClipboard() {}, isEnglish: () => false, t: key => key,
  editProblem: () => null, editTarget: () => '', editTargetStart: () => '',
}

function card(title, items) {
  const script = compileScript(parse(read('components/AgentMessage/ProcessCard.vue')).descriptor, { id: 'x', inlineTemplate: true }).content
    .replace(/^import \{([^}]+)\} from ['"]vue['"].*$/gm, (_, names) => `const {${names.replace(/ as /g, ': ')}} = Vue`)
    .replace(/^import .*$/gm, '').replace('export default', 'return')
  const component = new Function('Vue', ...Object.keys(DEPS), script)(Vue, ...Object.values(DEPS))
  const app = Vue.createApp({ render: () => Vue.h(component, { process: { title, items } }) })
  app.config.globalProperties.$t = key => key
  const el = document.createElement('div')
  app.mount(el)
  return { title: [...el.querySelectorAll('.title, .tool-name')].map(e => e.textContent), status: [...el.querySelectorAll('.status-badge, .tool-status')].map(e => e.textContent), el }
}
const tool = (code, status = 'success') => ({ type: 'tool', code, status, output: '共 1 项' })

test('一次调用、标题就是工具名：只有一行，名字与状态各一次，结果仍点得开', async () => {
  const { title, status, el } = card('查看案件日程', [tool('list_matter_tasks({"matterId":5})')])
  assert.deepEqual([title, status], [['查看案件日程'], ['chat.done']])
  el.querySelector('.tool-row').click(); await Vue.nextTick()
  assert.equal(el.querySelector('.output-text').textContent, '共 1 项')
  assert.deepEqual(card('查看案件日程', [tool('list_matter_tasks({})', 'error')]).status, ['chat.statusError'])
})

test('一次调用、标题是另一句话：两行文字都在，状态只在头部写一次', () => {
  const { title, status } = card('核对本周期限', [tool('list_matter_tasks({})')])
  assert.deepEqual([title, status], [['核对本周期限', '查看案件日程'], ['chat.statusSuccess']])
})

test('思考加一次调用：同样只写一次，思考还在', () => {
  const { title, status, el } = card('查看案件日程', [{ type: 'thinking', status: 'done', content: 'x' }, tool('list_matter_tasks({})')])
  assert.deepEqual([title, status, el.querySelectorAll('.thinking').length], [['查看案件日程'], ['chat.done'], 1])
})

test('几次调用：头部与每一行都照旧', () => {
  const { title, status } = card('查看案件日程', [tool('list_matter_tasks({})'), tool('list_matter_files({})', 'loading')])
  assert.deepEqual(title, ['查看案件日程', '查看案件日程', '查看案件文件'])
  assert.deepEqual(status, ['chat.statusRunning', 'chat.done', 'chat.toolCalling'])
})
