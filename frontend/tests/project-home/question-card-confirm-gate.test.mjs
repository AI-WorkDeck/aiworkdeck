// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 确认关卡（交办 / 不可撤回操作，dev-board#2509）：只有「确认 / 取消」这类选项，不给「其他」自由输入。
// 判据是 ask_user 载荷里的 allowOther:false（历史标记里是 other="false"）；没有这个字段的普通提问照旧有「其他」。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { normalizeAskUserEvent } from '../../src/utils/askUserAnswer.mjs'
const require = createRequire(import.meta.url)
const { JSDOM } = require('jsdom'), { parse, compileScript } = require('@vue/compiler-sfc')
const dom = new JSDOM('<!doctype html><body></body>', { url: 'http://localhost' })
for (const key of ['window', 'document', 'Document', 'Element', 'Node', 'HTMLElement', 'SVGElement']) globalThis[key] = dom.window[key]
const Vue = require('vue/dist/vue.cjs.js')

const file = new URL('../../src/components/AgentMessage/QuestionCard.vue', import.meta.url)
const sfc = parse(readFileSync(file, 'utf8')).descriptor
// inlineTemplate: the compiled setup returns its own render function; vue imports become locals.
const compiled = compileScript(sfc, { id: 'confirm-gate-test', inlineTemplate: true }).content
  .replace(/^import \{([^}]*)\} from ['"]vue['"]$/gm, (_, names) => `const {${names.replace(/ as /g, ': ')}} = Vue`)
  .replace(/^import .*$/gm, '')
  .replace('export default', 'return')
const Card = new Function('Vue', 'MarkdownPreview', 'humanizeToolNames', compiled)(
  Vue, { props: ['content'], template: '<div class="md">{{ content }}</div>' }, s => s)

function render(t, props) {
  const host = document.createElement('div'); document.body.append(host)
  const app = Vue.createApp({ render: () => Vue.h(Card, props) })
  app.config.globalProperties.$t = key => ({ 'chat.askUserOther': '其他' }[key] || key)
  app.mount(host)
  t.after(() => { app.unmount(); host.remove() })
  return host
}
const labels = host => [...host.querySelectorAll('.q-choice-label')].map(el => el.textContent.trim())

test('a confirmation gate (allowOther:false) offers only its options', t => {
  const q = normalizeAskUserEvent({ v: 1, id: 'ask-1', question: '每天 09:00：出摘要。\n结果存成新文件。', header: '交办', options: [{ label: '确认' }, { label: '取消' }], multiSelect: false, allowOther: false })
  assert.equal(q.allowOther, false)
  const host = render(t, { text: q.text, options: q.options, kind: q.kind, header: q.header, actionable: true, allowOther: q.allowOther })
  assert.deepEqual(labels(host), ['确认', '取消'])
  assert.equal(host.querySelector('.q-choice-other'), null)
  assert.equal(host.querySelector('.q-other-input'), null)
})

test('an ordinary ask_user question keeps 「其他」', t => {
  const q = normalizeAskUserEvent({ v: 1, id: 'ask-2', question: '选哪种？', options: [{ label: '甲' }, { label: '乙' }] })
  assert.equal(q.allowOther, true)
  const host = render(t, { text: q.text, options: q.options, kind: q.kind, actionable: true, allowOther: q.allowOther })
  assert.deepEqual(labels(host), ['甲', '乙', '其他'])
})

test('allowOther:false without options still leaves a way to answer', () => {
  assert.equal(normalizeAskUserEvent({ question: '案号？', allowOther: false }).allowOther, true)
})

test('the history markup carries the same switch (other="false") and the bubble passes it on', () => {
  const stream = readFileSync(new URL('../../src/composables/useAgentStream.js', import.meta.url), 'utf8')
  assert.match(stream, /allowOther: attributes\.other !== 'false'/)
  const bubble = readFileSync(new URL('../../src/components/AgentMessage/RootBubble.vue', import.meta.url), 'utf8')
  assert.match(bubble, /:allow-other="bubble\.question\.allowOther !== false"/)
})

test('question text keeps its line breaks', () => {
  assert.match(sfc.styles.map(s => s.content).join('\n'), /\.q-body :deep\(\.markdown-body p\) \{\s*white-space: pre-line;/)
})
