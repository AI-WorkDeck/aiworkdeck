// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 助理（dev-board#2588）界面行为：真实组件源码（jsdom + compiler-sfc），接口是假的。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'
import { createRequire } from 'node:module'
import * as format from '../../src/utils/assignmentFormat.js'
import * as avatarUtil from '../../src/utils/assistantAvatar.js'
import * as names from '../../src/utils/assistantNames.js'
import * as profileSaves from '../../src/utils/assistantProfileSaves.js'
import { createPollGate } from '../../src/utils/pollGate.js'
import { ICONS } from '../../src/config/icons.js'
import assistants from '../../src/locales/zh-CN/assistants.js'
import assignments from '../../src/locales/zh-CN/assignments.js'
import common from '../../src/locales/zh-CN/common.js'
import messageCenter from '../../src/locales/zh-CN/messageCenter.js'
import errors from '../../src/locales/zh-CN/errors.js'
import workbench from '../../src/locales/zh-CN/workbench.js'
import chat from '../../src/locales/zh-CN/chat.js'
import assistantsJa from '../../src/locales/ja-JP/assistants.js'
const require = createRequire(import.meta.url)
const { JSDOM } = require('jsdom'), { parse, compileTemplate } = require('@vue/compiler-sfc')
const dom = new JSDOM('<!doctype html><body></body>', { url: 'http://localhost' })
for (const key of ['window', 'document', 'Document', 'Element', 'Node', 'HTMLElement', 'SVGElement']) globalThis[key] = dom.window[key]
globalThis.getComputedStyle = dom.window.getComputedStyle
globalThis.requestAnimationFrame = fn => setTimeout(fn, 0)
const Vue = require('vue/dist/vue.cjs.js')
const wait = ms => new Promise(resolve => setTimeout(resolve, ms))
const tick = async () => { for (let i = 0; i < 6; i++) { await new Promise(resolve => setImmediate(resolve)); await Vue.nextTick() } }
const TABLES = { assistants, assignments, common, messageCenter, errors, workbench, chat }
const $t = (key, params = {}) => {
  const [ns, ...path] = key.split('.')
  let value = TABLES[ns]
  for (const part of path) value = value?.[part]
  return typeof value === 'string' ? value.replace(/\{(\w+)\}/g, (_, name) => String(params[name])) : key
}

/** 按源码里的 import 装配组件：.vue 递归加载（ChatInterface 用替身），函数从 deps 取。 */
function load(path, deps) {
  const sfc = parse(readFileSync(new URL('../../src/components/' + path, import.meta.url), 'utf8')).descriptor
  const names = [], values = []
  for (const [, clause, from] of sfc.script.content.matchAll(/^import (.+) from '([^']+)'$/gm)) {
    if (from.endsWith('.vue')) {
      names.push(clause)
      values.push(deps[clause] || load(from.startsWith('./') ? path.replace(/[^/]+$/, '') + from.slice(2) : from.replace('@/components/', ''), deps))
      continue
    }
    for (const name of clause.replace(/[{}]/g, '').split(',').map(item => item.trim().split(' as ').pop()).filter(Boolean)) {
      assert.ok(name in deps, `${path} needs ${name}`)
      names.push(name); values.push(deps[name])
    }
  }
  const script = sfc.script.content.replace(/^import .*$/gm, '').replace('export default', 'return')
  return { ...new Function('uni', ...names, script)(deps.uni, ...values), template: sfc.template.content }
}

const ChatStub = {
  props: ['assistantMode', 'visible', 'projectId', 'projectName', 'conversationTitle', 'recentHistory', 'openers'],
  emits: ['toggle-history', 'load-history', 'refresh-history', 'new-chat', 'conversation-changed', 'client-action', 'message-action', 'artifact-open-tab', 'open-file', 'menu-state'],
  data: () => ({ loaded: [], text: '', blocked: '', focused: 0 }),
  methods: {
    loadMessages(id, page) { this.loaded.push([id, page]); this.$emit('conversation-changed', id) },
    loadConversationMetadata() {},
    fillComposer(text) { this.text = text },
    composerText() { return this.text },
    unsentText() { return this.text || this.blocked },
    focusComposer() { this.focused++ },
  },
  template: '<div class="chat-interface">{{ projectId }}|{{ openers.join("|") }}</div>',
}

const row = (extra = {}) => ({ id: 5, projectId: 3, projectName: '华东租赁案', assistantId: 1, title: '来件要点', instruction: '列要点', state: 'ACTIVE', trigger: { type: 'NEW_FILE' }, capCents: 500, capCurrency: 'USD', spentMonth: { cents: 12, currency: 'USD' }, lastRun: null, ...extra })
const entry = (id, extra = {}) => ({ id, assignmentId: 5, assignmentTitle: '来件要点', title: '要点 ' + id, projectId: 3, projectName: '华东租赁案', status: 'SUCCEEDED', decision: 'PENDING', did: '列了要点。', cost: { state: 'SETTLED', cents: 3, currency: 'USD' }, trigger: { type: 'NEW_FILE' }, ...extra })

function setup(t, api = {}, host = {}) {
  const calls = [], toasts = [], actionToasts = [], handlers = {}
  const uni = {
    showToast: options => toasts.push(options.title),
    $on: (name, fn) => { (handlers[name] ||= new Set()).add(fn) }, $off: (name, fn) => handlers[name]?.delete(fn),
    $emit: (name, payload) => handlers[name]?.forEach(fn => fn(payload)),
  }
  const record = (name, result) => (...args) => { calls.push([name, ...args]); return typeof result === 'function' ? result(...args) : Promise.resolve(result) }
  const deps = {
    uni, ICONS, ...format, ...avatarUtil, ...names, ...profileSaves, createPollGate, ChatInterface: ChatStub,
    errorText: (error, fallback) => fallback || error.message, toUserMessage: error => ({ key: 'unknown', params: {}, action: 'retry', detail: error?.message || '' }),
    getAppLanguage: () => 'zh-CN', requireRecharge() {}, topUpClosed: () => false, noTopUpKey: (key) => key, setGlobalOverlay() {}, showDialog: async () => ({ confirm: true }),
    showActionToast: options => actionToasts.push(options), dismissActionToasts() {}, uniStorage: {}, loadLastConversation: () => '',
    listAssignments: record('listAssignments', []), listAssistantAssignments: record('listAssistantAssignments', []),
    updateAssignment: record('updateAssignment', {}), deleteAssignment: record('deleteAssignment', {}),
    getAssignmentEntry: record('getAssignmentEntry', async id => entry(Number(id))), decideAssignmentEntry: record('decideAssignmentEntry', async (id, decision) => entry(id, { decision })), retryAssignmentEntry: record('retry', {}),
    listAssistantEntries: record('listAssistantEntries', { pendingCount: 0, entries: [] }),
    listAssistantMemories: record('listAssistantMemories', []), addAssistantMemory: record('addAssistantMemory', async (id, text) => ({ id: 99, text })),
    updateAssistantMemory: record('updateAssistantMemory', {}), deleteAssistantMemory: record('deleteAssistantMemory', {}),
    getAssistant: record('getAssistant', async id => ({ id, name: '诉讼助理', avatar: 'pine:诉', persona: '你是诉讼助理' })), updateAssistant: record('updateAssistant', {}),
    getAssistantMatters: record('getAssistantMatters', { coversAll: false, matters: [] }), updateAssistantMatters: record('updateAssistantMatters', async (id, scope) => null),
    listAssistantTemplates: record('listAssistantTemplates', [{ key: 'blank', name: '空白' }, { key: 'litigation', name: '诉讼助理' }]),
    getAiConversations: record('getAiConversations', []), getAiHistory: record('getAiHistory', { messages: [] }), sendEditorResult: record('sendEditorResult', {}),
    ...api,
  }
  const assistantHost = {}
  for (const name of ['open', 'refresh', 'create', 'remove', 'patch', 'adjustPending', 'openFile', 'fileAction', 'openMatterFile', 'createMatter', 'openEntryFile', 'openArtifact', 'messageAction', 'draftChanged', 'chatChanged']) assistantHost[name] = record('host.' + name)
  assistantHost.recentProjectIds = () => []
  Object.assign(assistantHost, host)
  const mount = (path, props) => {
    const el = document.createElement('div'); document.body.append(el)
    const component = load(path, deps)
    const app = Vue.createApp({ render: () => Vue.h(component, props) })
    app.config.globalProperties.$t = $t
    app.config.warnHandler = message => { if (!/Failed to resolve component: (view|text)/.test(message)) throw new Error(message) }
    app.directive('awd-modal', {})
    app.directive('awd-outside', {})
    app.provide('assistantHost', assistantHost)
    app.mount(el)
    let up = true
    const unmount = () => { if (up) { up = false; app.unmount(); el.remove() } }
    t.after(unmount)
    return { el, unmount, $: selector => el.querySelector(selector) || document.body.querySelector(selector), $$: selector => [...el.querySelectorAll(selector)] }
  }
  return { mount, calls, toasts, actionToasts, uni, called: name => calls.filter(call => call[0] === name) }
}
const type = (el, value) => { el.value = value; el.dispatchEvent(new dom.window.Event('input', { bubbles: true })) }
const press = (el, key) => el.dispatchEvent(new dom.window.KeyboardEvent('keydown', { key, bubbles: true }))
const byText = (view, selector, text) => view.$$(selector).find(el => el.textContent.trim() === text)

const LIST = [{ id: 1, name: '我的助理', avatar: 'pine:我', isDefault: true, homeProjectId: 900, matterCount: 5, pendingCount: 2, activeAssignmentCount: 3 }, { id: 2, name: '诉讼助理', avatar: 'sand:诉', homeProjectId: 901, matterCount: 1, pendingCount: 0, activeAssignmentCount: 0 }]
const loaded = (items = LIST) => Vue.reactive({ items: items.map(item => ({ ...item })), pendingTotal: 2, loaded: true, loading: false, error: null })

test('左栏：头像、名字、待决定数、当前打开的高亮；点一个就打开', async t => {
  const env = setup(t)
  const view = env.mount('assistants/AssistantsPane.vue', { state: loaded(), activeId: 2 })
  const rows = view.$$('.ast-list .ast-row')
  assert.deepEqual(rows.map(el => el.textContent.trim()), ['我我的助理2', '诉诉讼助理'])
  assert.equal(rows[1].getAttribute('aria-current'), 'page')
  assert.equal(rows[0].getAttribute('aria-current'), null)
  rows[0].click()
  assert.deepEqual(env.called('host.open'), [['host.open', 1]])
})

test('左栏：有交办在跑时一个小点，系统设了减少动态就不动；没有在跑的不出', async t => {
  const env = setup(t)
  const view = env.mount('assistants/AssistantsPane.vue', { state: loaded([{ ...LIST[0], runningCount: 1 }, { ...LIST[1], runningCount: 0 }]) }); await tick()
  assert.equal(view.$$('.ast-busy').length, 1)
  assert.equal(view.$('.ast-busy').getAttribute('aria-label'), '在忙')
  const css = readFileSync(new URL('../../src/components/assistants/AssistantsPane.vue', import.meta.url), 'utf8')
  assert.match(css, /prefers-reduced-motion: reduce\) \{ \.ast-busy \{ animation: none/)
})

test('左栏：读取中、读不到（可重试）', async t => {
  const env = setup(t)
  const state = Vue.reactive({ items: [], pendingTotal: 0, loaded: false, loading: true, error: null })
  const view = env.mount('assistants/AssistantsPane.vue', { state })
  assert.ok(view.$('.awd-loading-block'))
  state.error = new Error('down'); await tick()
  assert.ok(view.$('.awd-inline-error'))
  assert.equal(view.$('.ast-new'), null)
})

test('新建：模板是单选行，没写过名字时名字跟着模板；提交名字、头像、模板', async t => {
  const env = setup(t)
  const view = env.mount('assistants/AssistantsPane.vue', { state: loaded() })
  view.$('.ast-new').click(); await tick()
  const dialog = document.querySelector('.acd')
  assert.equal(dialog.querySelectorAll('input[type=radio]').length, 2)
  assert.equal(dialog.querySelector('.acd-body').firstElementChild.textContent, '模板', '模板在最前')
  assert.equal(dialog.querySelector('.acd-scope').textContent, assistants.createScope)
  assert.deepEqual([...dialog.querySelectorAll('.ast-tone')].map(el => el.textContent.trim()), ['助', '助', '助', '助', '助'], '没写名字时圆里也有样字')
  assert.ok(dialog.querySelector('.acd-submit').disabled)
  dialog.querySelectorAll('input[type=radio]')[1].dispatchEvent(new dom.window.Event('change', { bubbles: true })); await tick()
  assert.equal(dialog.querySelector('#acd-name').value, '诉讼助理 2', '已经有一个诉讼助理：自动加序号')
  dialog.querySelector('[data-tone=plum]').click(); await tick()
  dialog.querySelector('.acd-submit').click(); await tick()
  assert.equal(document.querySelector('.acd'), null, '建好就关')
  assert.deepEqual(env.called('host.create'), [['host.create', { name: '诉讼助理 2', avatar: 'plum:诉', templateKey: 'litigation' }]])
})

test('新建：模板名跟着界面语言（日语），名字随之预填；词条里没有的模板用后端给的名字', async t => {
  TABLES.assistants = assistantsJa
  t.after(() => { TABLES.assistants = assistants })
  const env = setup(t, { listAssistantTemplates: async () => [{ key: 'blank', name: 'Blank' }, { key: 'litigation', name: 'Litigation assistant' }, { key: 'later', name: 'Added later' }] })
  const view = env.mount('assistants/AssistantsPane.vue', { state: loaded() })
  view.$('.ast-new').click(); await tick()
  const dialog = document.querySelector('.acd')
  assert.deepEqual([...dialog.querySelectorAll('.acd-template')].map(el => el.textContent.trim()), ['白紙', '訴訟アシスタント', 'Added later'])
  dialog.querySelectorAll('input[type=radio]')[1].dispatchEvent(new dom.window.Event('change', { bubbles: true })); await tick()
  assert.equal(dialog.querySelector('#acd-name').value, '訴訟アシスタント')
})

test('默认助理的名字：没改过就显示当前语言的，设定里也是，不当成改动存回去；改过的、别的助理的原样', async t => {
  const env = setup(t, { getAssistant: async id => ({ id, name: 'My assistant', persona: '' }) })
  const mine = env.mount('assistants/AssistantProfile.vue', { assistant: LIST[0] }); await tick()
  assert.equal(mine.$('input[type=text]').value, '我的助理')
  type(mine.$('textarea'), '说话简短'); await wait(850); await tick()
  assert.deepEqual(env.called('updateAssistant'), [['updateAssistant', 1, { persona: '说话简短' }]])
  mine.unmount()
  const other = env.mount('assistants/AssistantProfile.vue', { assistant: LIST[1] }); await tick()
  assert.equal(other.$('input[type=text]').value, 'My assistant')
  const rows = setup(t, { listAssignments: async () => [row({ assistantName: 'My assistant', assistantIsDefault: true }), row({ id: 6, assistantName: '小林', assistantIsDefault: true }), row({ id: 7, assistantName: 'My assistant', assistantIsDefault: false })] })
  const panel = rows.mount('assignments/AssignmentsPanel.vue', { projectId: '3', canOpenAssistant: true }); await tick()
  assert.deepEqual(panel.$$('.as-meta-cost .as-link').map(el => el.textContent), ['我的助理', '小林', 'My assistant'])
})

test('默认助理的头像：设定里首字跟着显示的名字，只换色调时按库里名字的首字存，切换语言后还能跟着变', async t => {
  const env = setup(t, { getAssistant: async id => ({ id, name: 'My assistant', avatar: 'pine:M', persona: '' }) })
  const view = env.mount('assistants/AssistantProfile.vue', { assistant: LIST[0] }); await tick()
  assert.equal(view.$('.ast-glyph').value, '我')
  view.$('[data-tone=plum]').click(); await wait(850); await tick()
  assert.deepEqual(env.called('updateAssistant'), [['updateAssistant', 1, { avatar: 'plum:M' }]])
  assert.deepEqual(env.called('host.patch'), [['host.patch', { id: 1, avatar: 'plum:M' }]])
  assert.equal(view.$('.ast-glyph').value, '我')
})

test('默认助理改名：头像上的首字换成新名字的，不露出库里旧名字的首字；自己选的字不动', async t => {
  for (const [avatar, saved] of [['plum:M', { name: '小林', avatar: 'plum:小' }], ['plum:律', { name: '小林' }]]) {
    const env = setup(t, { getAssistant: async id => ({ id, name: 'My assistant', avatar, persona: '' }) })
    const view = env.mount('assistants/AssistantProfile.vue', { assistant: LIST[0] }); await tick()
    const name = view.$('input[type=text]')
    type(name, '小林'); name.dispatchEvent(new dom.window.Event('blur')); await tick()
    assert.deepEqual(env.called('updateAssistant'), [['updateAssistant', 1, saved]])
    assert.deepEqual(env.called('host.patch'), [['host.patch', { id: 1, ...saved }]])
    assert.equal(view.$('.ast-glyph').value, avatar === 'plum:M' ? '小' : '律')
    view.unmount()
  }
})

test('新建失败：对话框留着、写过的字还在、说明原因', async t => {
  const env = setup(t, {}, { create: async () => { throw new Error('x') } })
  const view = env.mount('assistants/AssistantsPane.vue', { state: loaded() })
  view.$('.ast-new').click(); await tick()
  type(document.querySelector('#acd-name'), '小林'); await tick()
  document.querySelector('.acd-submit').click(); await tick()
  assert.equal(document.querySelector('#acd-name').value, '小林')
  assert.equal(document.querySelector('.acd-error').textContent, assistants.saveFailed)
})

test('助理页：六个分页按顺序，带数；默认落在对话；切走再回来对话没有重建', async t => {
  const env = setup(t)
  const tab = Vue.reactive({ id: 'assistant:1', assistantId: 1, name: '我的助理' })
  const view = env.mount('assistants/AssistantWorkspace.vue', { tab, state: loaded() }); await tick()
  assert.deepEqual(view.$$('[role=tab]').map(el => el.textContent.trim()), ['对话', '交办3', '待你决定2', '记忆', '设定', '负责的案件'])
  assert.equal(view.$('.ast-scope').textContent, '负责 5 个案件')
  view.$('.ast-scope').click(); await tick()
  assert.equal(tab.assistantPage, 'matters', '点「负责 N 个案件」到那一页')
  view.$('[data-page=chat]').click(); await tick()
  const chat = view.$('.chat-interface')
  assert.ok(chat.textContent.startsWith('900|'), '对话挂在助理自己的工作区上')
  view.$('[data-page=memory]').click(); await tick()
  assert.ok(view.$('.amm'))
  assert.equal(tab.assistantPage, 'memory')
  view.$('[data-page=chat]').click(); await tick()
  assert.equal(view.$('.chat-interface'), chat)
  assert.equal(view.$('.amm'), null)
})

test('交办空态：三句示例各对应一种触发；点一句跳到对话并填进输入框，不发出去', async t => {
  const env = setup(t)
  const tab = Vue.reactive({ id: 'assistant:1', assistantId: 1, name: '我的助理', assistantPage: 'assignments' })
  const view = env.mount('assistants/AssistantWorkspace.vue', { tab, state: loaded() }); await tick()
  assert.equal(view.$('.chat-interface'), null, '没打开过对话就不挂')
  assert.deepEqual(view.$$('.ast-example').map(el => el.textContent), [assistants.opener.standing, assistants.example.date, assistants.example.schedule])
  view.$$('.ast-example')[1].click(); await tick()
  assert.equal(view.$('[data-page=chat]').getAttribute('aria-selected'), 'true')
  view.unmount()
  assert.equal(tab.assistantDraft, assistants.example.date, '填进了输入框；没发出去的字在切走后留着')
})

test('A6 示例不盖掉写了一半的话：对话挂着时把光标放回去，没挂着时留着原来的草稿', async t => {
  let chat
  const Probe = { ...ChatStub, mounted() { chat = this } }
  const env = setup(t, { ChatInterface: Probe })
  const tab = Vue.reactive({ id: 'assistant:1', assistantId: 1, name: '我的助理' })
  const view = env.mount('assistants/AssistantWorkspace.vue', { tab, state: loaded() }); await tick()
  chat.text = '写了一半'
  view.$('[data-page=assignments]').click(); await tick()
  view.$('.ast-example').click(); await tick()
  assert.equal(chat.text, '写了一半')
  assert.equal(chat.focused, 1)
  view.unmount()
  Object.assign(tab, { assistantPage: 'assignments' })
  const again = env.mount('assistants/AssistantWorkspace.vue', { tab, state: loaded() }); await tick()
  again.$('.ast-example').click(); await tick()
  assert.equal(chat.text, '写了一半')
})

const board = async (t, rows, api = {}) => {
  const env = setup(t, { listAssistantAssignments: async () => rows, ...api })
  const view = env.mount('assistants/AssistantWorkspace.vue', { tab: Vue.reactive({ id: 'assistant:1', assistantId: 1, name: '', assistantPage: 'assignments' }), state: loaded() }); await tick()
  const rowOf = title => view.$$('.as-row').find(el => el.querySelector('.as-text').textContent === title)
  const menu = async title => { rowOf(title).querySelector('.as-more').click(); await tick(); return [...document.querySelectorAll('.tab-ctx-menu [role=menuitem]')] }
  return { env, view, rowOf, menu }
}

test('B1/B2/B3 交办：进行中、已暂停、等待中、已完成；每行标题加一行，动作在「⋯」里，只有暂停的露出「恢复」', async t => {
  const { view, rowOf } = await board(t, [
    row({ id: 1, title: '完', state: 'COMPLETED' }), row({ id: 2, title: '停', state: 'PAUSED', pausedReason: 'CAP' }),
    row({ id: 3, title: '跑', projectId: 8, lastRun: { status: 'RUNNING' } }), row({ id: 4, title: '等', projectId: 8 })])
  assert.deepEqual(view.$$('.as-group').map(el => el.textContent), ['进行中', '已暂停', '等待中', '已完成'])
  const line = title => [...rowOf(title).querySelectorAll('.as-item')].map(el => el.textContent)
  assert.deepEqual(line('等'), ['华东租赁案', '有新文件时', '还没运行过', '本月已花 $0.12 / 上限 $5.00'])
  assert.deepEqual(line('停'), ['华东租赁案', '有新文件时', '本月上限已到', '本月已花 $0.12 / 上限 $5.00'])
  const text = view.$('.as-panel').textContent
  for (const gone of ['启用中', '不改原文件', '暂停编辑', '删除']) assert.ok(!text.includes(gone), gone)
  assert.deepEqual(view.$$('.as-toggle').map(el => el.textContent), ['恢复'])
  assert.equal(view.$$('.as-more').length, 4)
  assert.equal(view.$('.as-back-btn'), null)
  press(view.$('.as-more'), 'Escape'); await tick()
  assert.ok(view.$('.as-panel'), '不是浮层，Esc 不关')
})

test('交办：合计用接口给的本月花费（含已删除的交办），只剩一件也写；没花过不写', async t => {
  const env = setup(t, { listAssistantAssignments: async () => [row({ id: 1 })] })
  const props = { assistantId: 1, monthSpent: { cents: 34, currency: 'USD' } }
  const view = env.mount('assignments/AssignmentsPanel.vue', props); await tick()
  assert.match(view.$('.as-matter-spend').textContent, /\$0\.34/)
  const none = setup(t, { listAssistantAssignments: async () => [row({ id: 1 })] }).mount('assignments/AssignmentsPanel.vue', { assistantId: 1, monthSpent: { cents: 0, currency: 'USD' } }); await tick()
  assert.equal(none.el.querySelector('.as-matter-spend'), null)
})

test('「交办」「待你决定」看得见时每 5 秒重读；窗口不可见、别的分页、关掉标签后都不读', async t => {
  t.mock.timers.enable({ apis: ['setInterval'] })
  const hide = value => Object.defineProperty(document, 'hidden', { value, configurable: true })
  hide(false)
  let reads = 0
  const board = setup(t, { listAssistantAssignments: async () => { reads++; return [row({ id: 1 })] } })
  const view = board.mount('assistants/AssistantWorkspace.vue', { tab: { id: 'assistant:1', assistantId: 1, name: 'x' }, state: loaded() }); await tick()
  const beat = async () => { t.mock.timers.tick(5000); await tick() }
  await beat()
  assert.equal(reads, 0, '在对话页')
  view.$('[data-page=assignments]').click(); await tick()
  assert.equal(reads, 1)
  await beat(); await beat()
  assert.equal(reads, 3, '没有在跑的也读：开跑的那一刻才看得到')
  hide(true); await beat(); hide(false)
  assert.equal(reads, 3)
  view.$('[data-page=decisions]').click(); await tick()
  const before = board.called('listAssistantEntries').length
  await beat()
  assert.equal(board.called('listAssistantEntries').length, before + 1)
  view.unmount(); await beat()
  assert.equal(board.called('listAssistantEntries').length, before + 1)
})

test('S4 两份清单也不叠着读、出错放慢；换到另一页就重新按 5 秒来', async t => {
  t.mock.timers.enable({ apis: ['setInterval'] })
  Object.defineProperty(document, 'hidden', { value: false, configurable: true })
  let mode = 'ok', reads = 0, release
  const read = async result => {
    reads++
    if (mode === 'slow') await new Promise(resolve => { release = resolve })
    if (mode === 'down') throw new Error('down')
    return result
  }
  const env = setup(t, { listAssistantAssignments: () => read([]), listAssistantEntries: () => read({ entries: [] }) })
  const view = env.mount('assistants/AssistantWorkspace.vue', { tab: { id: 'assistant:1', assistantId: 1, name: 'x' }, state: loaded() }); await tick()
  const beats = async count => { const seen = []; for (let i = 0; i < count; i++) { const before = reads; t.mock.timers.tick(5000); await tick(); seen.push(reads - before) } return seen }
  for (const page of ['assignments', 'decisions']) {
    mode = 'ok'
    view.$(`[data-page=${page}]`).click(); await tick()
    assert.deepEqual(await beats(2), [1, 1], page)
    mode = 'slow'
    assert.deepEqual(await beats(3), [1, 0, 0], page)
    mode = 'ok'; release(); await tick()
    mode = 'down'
    assert.deepEqual(await beats(5), [1, 0, 0, 1, 0], page)
  }
})

const menuOf = async (t, count, options = {}) => {
  const env = setup(t), picked = []
  let menu
  const view = env.mount('TabContextMenu.vue', { ref: value => { menu = value }, onSelect: key => picked.push(key) })
  const actions = Array.from({ length: count }, (_, i) => ({ key: String(i + 1), label: `案件 ${i + 1}`, title: `案件 ${i + 1}` }))
  await menu.open({ actions, label: '存到案件…', filter: { label: '筛选案件', empty: '没有匹配的案件' }, ...options }); await tick()
  return { env, view, menu, picked, rows: () => view.$$('[role=menuitem]') }
}

test('B2 案件多时菜单自己滚：滚菜单不关，滚后面才关；方向键把那一项滚进来', async t => {
  const { view, menu, rows } = await menuOf(t, 40)
  const css = readFileSync(new URL('../../src/components/TabContextMenu.vue', import.meta.url), 'utf8')
  assert.match(css, /max-height: calc\(100vh - 16px\)/)
  assert.match(css, /\.tab-ctx-items \{[^}]*overflow-y: auto/)
  assert.match(css, /> span \{[^}]*text-overflow: ellipsis/)
  const scroll = target => target.dispatchEvent(new dom.window.Event('scroll'))
  scroll(view.$('.tab-ctx-items')); await tick()
  assert.equal(menu.visible, true)
  const shown = []
  rows()[39].scrollIntoView = options => shown.push(options)
  press(rows()[0], 'End')
  assert.equal(document.activeElement, rows()[39])
  assert.deepEqual(shown, [{ block: 'nearest' }])
  scroll(document); await tick()
  assert.equal(menu.visible, false)
})

test('B2 超过 12 个案件给筛选框：输入即过滤，回车选第一个；拼音选字的回车不算；没有匹配说一句', async t => {
  const { view, picked, rows } = await menuOf(t, 40)
  const filter = view.$('.tab-ctx-filter')
  assert.equal(document.activeElement, filter, '打开就能打字')
  type(filter, '案件 4'); await tick()
  assert.deepEqual(rows().map(el => el.textContent.trim()), ['案件 4', '案件 40'])
  filter.dispatchEvent(new dom.window.KeyboardEvent('keydown', { key: 'Enter', bubbles: true, isComposing: true })); await tick()
  assert.deepEqual(picked, [])
  press(filter, 'ArrowDown')
  assert.equal(document.activeElement, rows()[0])
  press(rows()[0], 'ArrowUp')
  assert.equal(document.activeElement, filter)
  type(filter, '没有这个'); await tick()
  assert.equal(view.$('.tab-ctx-none').textContent, '没有匹配的案件')
  press(filter, 'Enter')
  assert.deepEqual(picked, [])
  type(filter, '40'); await tick()
  press(filter, 'Enter'); await tick()
  assert.deepEqual(picked, ['40'])
})

test('B2 12 个以内没有筛选框，标签右键菜单照旧', async t => {
  const few = await menuOf(t, 12)
  assert.equal(few.view.$('.tab-ctx-filter'), null)
  assert.equal(document.activeElement, few.rows()[0])
  few.view.unmount()
  const tabs = await menuOf(t, 0, { actions: null, count: 3 })
  assert.equal(tabs.rows().length, 4)
  assert.equal(tabs.view.$('.tab-ctx-filter'), null)
})

test('暂停还没回来时不重读：读回来的可能是改之前的样子', async t => {
  let release, reads = 0, panel
  const env = setup(t, { listAssistantAssignments: async () => { reads++; return [row({ id: 1, state: 'PAUSED' })] }, updateAssignment: () => new Promise(resolve => { release = resolve }) })
  const view = env.mount('assignments/AssignmentsPanel.vue', { assistantId: 1, ref: value => { panel = value } }); await tick()
  view.$('.as-toggle').click(); await tick()
  await panel.load(true)
  assert.equal(reads, 1)
  assert.equal(view.$('.as-toggle'), null, '已经不是暂停的样子')
  release({ id: 1, state: 'ACTIVE' }); await tick()
  assert.ok(reads > 1, '回来之后照常重读')
})

test('待你决定的数变大时亮一下；变小不亮', async t => {
  const env = setup(t), state = loaded()
  const view = env.mount('assistants/AssistantWorkspace.vue', { tab: { id: 'assistant:1', assistantId: 1, name: 'x' }, state }); await tick()
  state.items[0].pendingCount = 1; await tick()
  assert.equal(view.$('.ast-tab-count.is-bumped'), null)
  state.items[0].pendingCount = 2; await tick()
  assert.equal(view.$('[data-page=decisions] .is-bumped').textContent, '2')
  assert.equal(view.$$('.is-bumped').length, 1)
})

test('没有案件：头部写「还没有案件」，旁边的「新建案件」去新建；只负责部分案件的照旧去选', async t => {
  const env = setup(t)
  const head = async item => { const view = env.mount('assistants/AssistantWorkspace.vue', { tab: { id: 'assistant:1', assistantId: 1, name: 'x' }, state: loaded([{ ...LIST[0], ...item }]) }); await tick(); return view }
  const none = await head({ coversAll: true, matterCount: 0 })
  assert.equal(none.$('.ast-none').textContent, '还没有案件')
  assert.equal(none.$('.ast-none').tagName, 'SPAN', '是状态，不是按钮')
  assert.equal(none.$('.ast-scope').textContent, '新建案件')
  none.$('.ast-scope').click(); await tick()
  assert.deepEqual(env.called('host.createMatter'), [['host.createMatter', 1]], '带上助理，返回时回到它')
  none.unmount()
  const partial = await head({ coversAll: false, matterCount: 0 })
  assert.equal(partial.$('.ast-scope').textContent, '负责 0 个案件')
  partial.$('.ast-scope').click(); await tick()
  assert.equal(partial.$('[data-page=matters]').getAttribute('aria-selected'), 'true')
})

test('打开着助理写的文件：上方一条写是谁写的，可存到案件；存过后写存到了哪、点开那一份', async t => {
  const env = setup(t), file = Vue.reactive({ id: 88, name: '回函.docx', workspaceProjectId: 900, assistantId: 1 })
  const view = env.mount('assistants/AssistantFileBar.vue', { file, assistant: LIST[0] }); await tick()
  assert.equal(view.$('.afb-text').textContent, '我的助理写的文件')
  view.$('.afb-btn').click(); await tick()
  const [, id, event] = env.called('host.fileAction')[0]
  assert.deepEqual([id, event.action, event.file, event.anchor], [1, 'save-matter', { fileId: 88, name: '回函.docx' }, view.$('.afb-btn')])
  file.savedToMatter = { fileId: 91, projectId: 3, projectName: '甲案' }; await tick()
  assert.equal(view.$('.afb-text').textContent, '已存到“甲案”')
  const [open, again] = view.$$('.afb-btn')
  assert.deepEqual([open.textContent, again.textContent], ['打开', '存到案件…'], 'S1 存过还能再存')
  open.click(); await tick()
  assert.deepEqual(env.called('host.openMatterFile'), [['host.openMatterFile', 91, 3]])
  again.click(); await tick()
  assert.equal(env.called('host.fileAction').length, 2)
  file.savedToMatter = null; await tick()
  assert.equal(view.$('.afb-text').textContent, '我的助理写的文件')
  const orphan = env.mount('assistants/AssistantFileBar.vue', { file: { id: 9, savedToMatter: { projectName: '甲案' } }, assistant: null }); await tick()
  assert.deepEqual(orphan.$$('.afb-btn').map(el => el.textContent), ['打开'])
  const gone = env.mount('assistants/AssistantFileBar.vue', { file: { id: 9 }, assistant: null }); await tick()
  assert.equal(gone.el.querySelector('.afb'), null, '助理已删：没有可存的案件')
})

test('文件卡片：助理对话里有「存到案件…」与「存入知识库」（文件本身），案件对话里没有', () => {
  const bubble = readFileSync(new URL('../../src/components/AgentMessage/RootBubble.vue', import.meta.url), 'utf8')
  assert.match(bubble, /<template v-if="fileActions && file\.fileId">[\s\S]*fileAction\('save-matter', file, \$event\)[\s\S]*v-if="vaultEnabled"[^>]*fileAction\('save-vault', file, \$event\)/)
  // S8：回答下面那个存的是文字，卡片上这个存的是文件，两句话要不一样
  assert.match(bubble, /fileAction\('save-vault', file, \$event\)">\{\{ \$t\('assistants\.file\.saveToVault'\) \}\}/)
  assert.equal(assistants.file.saveToVault, '把文件存入知识库')
  assert.match(chatSource, /:file-actions="assistantMode"\s+@file-action="\$emit\('file-action', \$event\)"/)
  const chat = readFileSync(new URL('../../src/components/assistants/AssistantChat.vue', import.meta.url), 'utf8')
  assert.match(chat, /@file-action="host\.fileAction\(assistant\.id, \$event\)"/)
})

test('B1「⋯」：运行中的有暂停、编辑、删除；没钱停的有充值；暂停带着那个案件的编号通知；关了菜单焦点回到按钮', async t => {
  const events = [], deleted = []
  const { env, rowOf, menu } = await board(t, [row({ id: 4, title: '等', projectId: 8 }), row({ id: 5, title: '没钱', state: 'PAUSED', pausedReason: 'NO_BALANCE' })], { deleteAssignment: async id => { deleted.push(id) } })
  env.uni.$on('awd:assignments-changed', event => events.push(event))
  assert.deepEqual((await menu('没钱')).map(el => el.textContent), ['充值', '编辑', '删除'])
  press(document.querySelector('.tab-ctx-menu'), 'Escape'); await tick()
  assert.equal(document.activeElement, rowOf('没钱').querySelector('.as-more'))
  const items = await menu('等')
  assert.deepEqual(items.map(el => el.textContent), ['暂停', '编辑', '删除'])
  items[0].click(); await tick()
  assert.deepEqual(env.called('updateAssignment')[0], ['updateAssignment', 4, { state: 'PAUSED' }])
  assert.deepEqual(events, [{ projectId: 8, source: 'list' }])
  assert.ok(rowOf('等').querySelector('.as-toggle'), '停了就露出恢复')
  ;(await menu('等')).at(-1).click(); await tick()
  assert.deepEqual(deleted, [4])
  ;(await menu('没钱'))[1].click(); await tick()
  assert.equal(document.querySelector('#as-edit-instruction').value, '列要点')
})

test('B11 案件对话里的交办：头部没有「由助理负责」，每行的助理名点得开；其余和原来一样', async t => {
  const env = setup(t, { listAssignments: async () => [row({ assistantName: '诉讼助理', assistantId: 2 }), row({ id: 6, assistantName: '我的助理', assistantId: 1 })] })
  const opened = []
  const view = env.mount('assignments/AssignmentsPanel.vue', { projectId: '3', canOpenAssistant: true, onOpenAssistant: id => opened.push(id) }); await tick()
  assert.equal(view.$('.as-owner'), null)
  assert.ok(!view.$('.as-row').textContent.includes('华东租赁案'))
  assert.ok(view.$('.as-row').textContent.includes('新文件进入本项目时'), '案件里的触发文案不动')
  assert.deepEqual([...view.$('.as-row').querySelectorAll('.as-row-actions button')].map(el => el.textContent), ['暂停', '编辑', '删除'])
  assert.equal(view.$$('.as-group').length, 0)
  for (const name of ['诉讼助理', '我的助理']) byText(view, '.as-link', name).click()
  assert.deepEqual(opened, [2, 1])
})

test('待你决定：每条带案件与花费；忽略后立刻离开列表、角标减一，右边留着结果；撤销再加回来', async t => {
  let left = [entry(41), entry(42)]
  const env = setup(t, {
    listAssistantEntries: async () => ({ pendingCount: left.length, entries: left }),
    decideAssignmentEntry: async (id, decision) => { left = decision === 'PENDING' ? [entry(41), entry(42)] : left.filter(item => item.id !== id); return entry(id, { decision }) },
  })
  const view = env.mount('assistants/AssistantDecisions.vue', { assistantId: 1 }); await tick()
  assert.deepEqual(view.$$('.adc-row').map(el => el.textContent.trim()), ['要点 41华东租赁案$0.03', '要点 42华东租赁案$0.03'])
  assert.ok(view.$('.aed').textContent.includes('列了要点。'), '第一条的详情已经打开')
  assert.equal(view.$('.aed-state'), null, 'B7 待决定时详情不再贴状态')
  assert.deepEqual(view.$$('.adc-filter-btn').map(el => el.textContent), [assistants.page.decisions, '已处理'], 'B7 筛选与分页同名')
  assert.equal(view.$('.aed-body').getAttribute('dir'), 'auto')
  const shown = () => view.$$('.adc-rows > li:not(.adc-row-leave-active) .adc-title').map(el => el.textContent)
  byText(view, '.aed-footer button', '忽略').click(); await tick()
  assert.deepEqual(env.called('host.adjustPending')[0], ['host.adjustPending', 1, -1])
  assert.deepEqual(shown(), ['要点 42'])
  assert.equal(view.$('.aed').textContent.split('已忽略').length, 2, '只在撤销旁边说一次')
  view.$('.aed-undo-btn').click(); await tick()
  assert.deepEqual(env.called('host.adjustPending')[1], ['host.adjustPending', 1, 1])
  assert.deepEqual(shown(), ['要点 41', '要点 42'])
})

test('待你决定：花费结算后打开着的详情跟着变：就地换，不闪、展开的还展开；没变就不重取', async t => {
  let cost = { state: 'PENDING' }
  const remarks = '说明'.repeat(80)
  const reads = []
  const env = setup(t, {
    listAssistantEntries: async () => ({ entries: [entry(41, { cost })] }),
    getAssignmentEntry: async id => { reads.push(id); return entry(Number(id), { cost, remarks }) },
  })
  const view = env.mount('assistants/AssistantDecisions.vue', { assistantId: 1 }); await tick()
  assert.ok(view.$('.aed-meta').textContent.includes('结算中'), view.$('.aed-meta').textContent)
  view.$('.aed-link').click(); await tick()
  const body = view.$('.aed-body')
  env.uni.$emit('awd:message-center-changed'); await tick()
  assert.equal(reads.length, 1, '没变就不重取')
  cost = { state: 'SETTLED', cents: 9, currency: 'USD' }
  env.uni.$emit('awd:message-center-changed'); await tick()
  assert.ok(view.$('.adc-row').textContent.includes('$0.09'))
  assert.ok(view.$('.aed-meta').textContent.includes('$0.09'), view.$('.aed-meta').textContent)
  assert.equal(view.$('.aed-body'), body, '同一个节点，没有拆掉重画')
  assert.equal(view.$('.aed-link').getAttribute('aria-expanded'), 'true')
  env.uni.$emit('awd:message-center-changed'); await tick()
  assert.equal(reads.length, 2)
})

test('待你决定：重取还没回来时点了忽略，迟到的旧详情不把它改回去', async t => {
  let cost = { state: 'PENDING' }, release
  const reads = []
  const env = setup(t, {
    listAssistantEntries: async () => ({ entries: [entry(41, { cost })] }),
    getAssignmentEntry: id => { reads.push(id); return reads.length === 1 ? Promise.resolve(entry(41, { cost })) : new Promise(resolve => { release = () => resolve(entry(41, { cost })) }) },
  })
  const view = env.mount('assistants/AssistantDecisions.vue', { assistantId: 1 }); await tick()
  cost = { state: 'SETTLED', cents: 9, currency: 'USD' }
  env.uni.$emit('awd:message-center-changed'); await tick()
  byText(view, '.aed-footer button', '忽略').click(); await tick()
  release(); await tick()
  assert.ok(view.$('.aed-undo-btn'), '仍是已忽略')
})

test('待你决定：可切到已处理；从交办行点进来直接看那一次；打开文件带着案件', async t => {
  const env = setup(t, { getAssignmentEntry: async id => entry(Number(id), { outputFile: { id: 88, name: '要点.docx' } }) })
  const view = env.mount('assistants/AssistantDecisions.vue', { assistantId: 1, initialId: '41' }); await tick()
  assert.ok(view.$('.aed').textContent.includes('要点 41'))
  assert.ok(view.$('.awd-empty-state').textContent.includes('没有要你决定的事'))
  view.$('.aed-file').click(); await tick()
  assert.equal(env.called('host.openEntryFile')[0][1].projectId, 3)
  byText(view, '.adc-filter-btn', '已处理').click(); await tick()
  assert.deepEqual(env.called('listAssistantEntries').map(call => call[2]), ['pending', 'handled'])
})

test('A4 点名的那条读不到：不翻到空白的详情，列表还在；宽的时候右边改看第一条', async t => {
  const env = setup(t, { listAssistantEntries: async () => ({ entries: [entry(41)] }), getAssignmentEntry: async id => { if (Number(id) === 99) throw new Error('404'); return entry(Number(id)) } })
  const view = env.mount('assistants/AssistantDecisions.vue', { assistantId: 1, initialId: 99 }); await tick()
  assert.equal(view.$('.adc').classList.contains('has-open'), false, '窄窗格仍看得到列表')
  assert.deepEqual(env.toasts, [assignments.entry.loadFailed])
  assert.ok(view.$('.aed').textContent.includes('要点 41'))
})

test('A4 从交办行点进来之后切到「已处理」：右边是那一页的第一条，不空着', async t => {
  const env = setup(t, { listAssistantEntries: async (_, status) => ({ entries: status === 'handled' ? [entry(50, { decision: 'ACCEPTED' })] : [entry(41)] }), getAssignmentEntry: async id => entry(Number(id), Number(id) === 50 ? { decision: 'ACCEPTED' } : {}) })
  const view = env.mount('assistants/AssistantDecisions.vue', { assistantId: 1, initialId: 41 }); await tick()
  assert.ok(view.$('.adc').classList.contains('has-open'))
  assert.ok(view.$('.adc-back'))
  byText(view, '.adc-filter-btn', '已处理').click(); await tick()
  assert.ok(view.$('.aed').textContent.includes('要点 50'))
})

test('A5 回包到的时候已经在看另一条：离开列表的是决定了的那条', async t => {
  let release
  const env = setup(t, { listAssistantEntries: async () => ({ entries: [entry(41), entry(42)] }), decideAssignmentEntry: (id, decision) => new Promise(resolve => { release = () => resolve(entry(id, { decision })) }) })
  const view = env.mount('assistants/AssistantDecisions.vue', { assistantId: 1 }); await tick()
  byText(view, '.aed-footer button', '忽略').click()
  view.$$('.adc-row')[1].click(); await Vue.nextTick()
  const left = []
  const seen = new dom.window.MutationObserver(() => left.push(view.$$('.adc-rows > li:not(.adc-row-leave-active) .adc-title').map(el => el.textContent).join()))
  seen.observe(view.$('.adc-rows'), { childList: true, subtree: true, attributes: true })
  release(); await tick(); seen.disconnect()
  assert.equal(left[0], '要点 42')
  assert.ok(view.$('.aed').textContent.includes('要点 42'), '还在看第二条')
})

test('记忆：加、行内改、忘记可撤销；改失败放回原文', async t => {
  const env = setup(t, { listAssistantMemories: async () => [{ id: 1, text: '对方律师姓周' }, { id: 2, text: '周五开会' }] })
  const view = env.mount('assistants/AssistantMemory.vue', { assistantId: 1 }); await tick()
  const texts = () => view.$$('.amm-item:not(.amm-item-leave-active) .amm-text').map(el => el.textContent)
  type(view.$('.amm-new'), ' 客户只看结论 '); await tick()
  press(view.$('.amm-new'), 'Enter'); await tick()
  assert.deepEqual(texts(), ['客户只看结论', '对方律师姓周', '周五开会'])
  assert.equal(view.$('.amm-new').value, '')

  byText(view, '.amm-text', '周五开会').click(); await tick()
  const editor = view.$('.amm-list .amm-input')
  type(editor, '周四开会'); await tick()
  press(editor, 'Enter'); await tick()
  assert.deepEqual(env.called('updateAssistantMemory'), [['updateAssistantMemory', 1, 2, '周四开会']], '回车后的失焦不会再存一次')

  view.$$('.amm-item')[1].querySelector('.amm-forget').click(); await tick()
  assert.deepEqual(env.called('deleteAssistantMemory'), [['deleteAssistantMemory', 1, 1]])
  assert.equal(env.actionToasts[0].actionText, '撤销')
  env.actionToasts[0].onTap(); await tick()
  assert.deepEqual(env.called('addAssistantMemory').at(-1), ['addAssistantMemory', 1, '对方律师姓周'])
  assert.equal(texts()[1], '对方律师姓周', '回到原来的位置')
})

test('A9 离开记忆页之后点撤销：字记了回去，重新打开的那一页跟着出现', async t => {
  let store = [{ id: 1, text: '对方律师姓周' }]
  const env = setup(t, { listAssistantMemories: async () => store.map(item => ({ ...item })), deleteAssistantMemory: async (_, id) => { store = store.filter(item => item.id !== id) }, addAssistantMemory: async (_, text) => { const made = { id: 9, text }; store = [made, ...store]; return made } })
  const first = env.mount('assistants/AssistantMemory.vue', { assistantId: 1 }); await tick()
  first.$('.amm-forget').click(); await tick()
  first.unmount()
  const second = env.mount('assistants/AssistantMemory.vue', { assistantId: '1' }); await tick()
  assert.equal(second.$('.amm-text'), null)
  env.actionToasts[0].onTap(); await tick()
  assert.equal(second.$('.amm-text').textContent, '对方律师姓周')
  assert.ok(!second.$('.awd-loading-block'))
})

test('记忆：Esc 放弃修改；忘记失败放回去并说明', async t => {
  const env = setup(t, { listAssistantMemories: async () => [{ id: 1, text: 'A' }], deleteAssistantMemory: async () => { throw new Error('x') } })
  const view = env.mount('assistants/AssistantMemory.vue', { assistantId: 1 }); await tick()
  view.$('.amm-text').click(); await tick()
  type(view.$('.amm-list .amm-input'), 'B'); await tick()
  press(view.$('.amm-list .amm-input'), 'Escape'); await tick()
  assert.equal(view.$('.amm-text').textContent, 'A')
  assert.equal(env.called('updateAssistantMemory').length, 0)
  view.$('.amm-forget').click(); await tick()
  assert.ok(view.$$('.amm-text').some(el => el.textContent === 'A'))
  assert.deepEqual(env.toasts, [assistants.saveFailed])
  assert.equal(env.actionToasts.length, 0)
})

test('设定：停顿 800ms 或失焦自动保存，只发改过的；存好说一声「已保存」；默认助理没有删除', async t => {
  const env = setup(t)
  const view = env.mount('assistants/AssistantProfile.vue', { assistant: LIST[0], fallbackName: '我的助理' }); await tick()
  assert.equal(view.$('.apf-delete'), null)
  const persona = view.$('textarea')
  assert.equal(persona.getAttribute('placeholder').split('\n').length, 3)
  type(persona, '说话简短'); await wait(300)
  assert.equal(env.called('updateAssistant').length, 0)
  type(persona, '说话简短一点'); await wait(850); await tick()
  assert.deepEqual(env.called('updateAssistant'), [['updateAssistant', 1, { persona: '说话简短一点' }]])
  assert.ok(view.$('.apf-state').classList.contains('is-shown'))
  const name = view.$('input[type=text]')
  type(name, '小林'); name.dispatchEvent(new dom.window.Event('blur')); await tick()
  assert.deepEqual(env.called('updateAssistant')[1], ['updateAssistant', 1, { name: '小林' }])
  assert.deepEqual(env.called('host.patch').at(-1), ['host.patch', { id: 1, name: '小林' }])
  type(name, '  '); name.dispatchEvent(new dom.window.Event('blur')); await tick()
  assert.equal(env.called('updateAssistant').length, 2, '名字不能存成空的')
  assert.equal(name.value, '小林')
})

test('设定：没停够就关掉标签也不丢字；存不上给重试', async t => {
  const env = setup(t)
  const view = env.mount('assistants/AssistantProfile.vue', { assistant: LIST[1] }); await tick()
  type(view.$('textarea'), '关得很快'); view.unmount()
  assert.deepEqual(env.called('updateAssistant'), [['updateAssistant', 2, { persona: '关得很快' }]])
  let fail = true
  const bad = setup(t, { updateAssistant: async () => { if (fail) throw new Error('x') } })
  const page = bad.mount('assistants/AssistantProfile.vue', { assistant: LIST[1] }); await tick()
  type(page.$('textarea'), '甲'); page.$('textarea').dispatchEvent(new dom.window.Event('blur')); await tick()
  assert.ok(page.$('.apf-state').classList.contains('is-failed'))
  assert.equal(page.$('textarea').value, '甲')
  fail = false
  page.$('.apf-link').click(); await tick()
  assert.ok(!page.$('.apf-state').classList.contains('is-failed'))
})

test('A7 离开时没存上：说一声，写的字留着；回来还在，能重试', async t => {
  let fail = true
  const env = setup(t, { getAssistant: async id => ({ id, name: '小王', avatar: 'pine:王', persona: '旧' }), updateAssistant: async () => { if (fail) throw new Error('x') } })
  const assistant = { ...LIST[1], id: 71 }
  const page = env.mount('assistants/AssistantProfile.vue', { assistant }); await tick()
  type(page.$('textarea'), '写了很久的一段'); page.unmount(); await tick()
  assert.deepEqual(env.toasts, [assistants.saveFailed])
  const back = env.mount('assistants/AssistantProfile.vue', { assistant }); await tick()
  assert.equal(back.$('textarea').value, '写了很久的一段')
  assert.ok(back.$('.apf-state').classList.contains('is-failed'))
  fail = false
  back.$('.apf-link').click(); await tick()
  back.unmount(); await tick()
  const clean = env.mount('assistants/AssistantProfile.vue', { assistant }); await tick()
  assert.equal(clean.$('textarea').value, '旧', '存上之后不再拿留着的那份盖后端')
})

test('A7 切到别的分页时没存上也说一声；还在这一页就只写在页面上', async t => {
  const env = setup(t, { updateAssistant: async () => { throw new Error('x') } })
  const props = Vue.reactive({ assistant: { ...LIST[1], id: 72 }, visible: true })
  const view = env.mount('assistants/AssistantProfile.vue', props); await tick()
  type(view.$('textarea'), '甲'); view.$('textarea').dispatchEvent(new dom.window.Event('blur')); await tick()
  assert.deepEqual(env.toasts, [])
  props.visible = false; await tick()
  view.$('.apf-link').click(); await tick()
  assert.deepEqual(env.toasts, [assistants.saveFailed])
})

test('A15 离开时的保存还没回来就回来了：等它结束再读，不拿旧的盖住', async t => {
  let stored = '旧', release
  const env = setup(t, { getAssistant: async id => ({ id, name: '小李', avatar: 'pine:李', persona: stored }), updateAssistant: (id, patch) => new Promise(resolve => { release = () => { stored = patch.persona; resolve() } }) })
  const assistant = { ...LIST[1], id: 73 }
  const page = env.mount('assistants/AssistantProfile.vue', { assistant }); await tick()
  type(page.$('textarea'), '新'); page.unmount()
  const back = env.mount('assistants/AssistantProfile.vue', { assistant }); await tick()
  assert.equal(back.$('textarea'), null, '还在等')
  release(); await tick()
  assert.equal(back.$('textarea').value, '新')
})

test('设定：删除前说清对话、记忆与交办各去了哪', async t => {
  const asked = []
  const env = setup(t, { showDialog: async options => { asked.push(options); return { confirm: true } } })
  const view = env.mount('assistants/AssistantProfile.vue', { assistant: LIST[1], fallbackName: '我的助理' }); await tick()
  view.$('.apf-delete').click(); await tick()
  assert.equal(asked[0].title, '删除“诉讼助理”？')
  assert.equal(asked[0].content, '它的对话、记忆和没存到案件的文件会一起删除。交办会转给负责那个案件的助理，没有或不止一个时转给“我的助理”。')
  assert.deepEqual(env.called('host.remove'), [['host.remove', 2]])
})

test('负责的案件：「全部」开着时只列名字、没有勾选框；收窄时保留现在负责的；连点只发最后的样子；失败放回去', async t => {
  let saved = []
  let release
  const env = setup(t, {
    getAssistantMatters: async () => ({ coversAll: true, matters: [{ projectId: 3, name: '甲案', covered: true }, { projectId: 4, name: '乙案', covered: true }] }),
    updateAssistantMatters: (id, scope) => { saved.push(scope); return new Promise((resolve, reject) => { release = ok => (ok ? resolve(null) : reject(new Error('x'))) }) },
  })
  const view = env.mount('assistants/AssistantMatters.vue', { assistantId: 1 }); await tick()
  const boxes = () => view.$$('input[type=checkbox]')
  assert.equal(boxes().length, 0)
  assert.deepEqual(view.$$('.amt-row').map(el => el.textContent), ['甲案', '乙案'])
  assert.equal(view.$('.amt-scope').textContent, '你看不到的，它也看不到。')
  press(view.$('.awd-switch'), 'Enter'); await tick()
  assert.deepEqual(saved, [{ coversAll: false, projectIds: [3, 4] }])
  assert.deepEqual(boxes().map(box => box.checked), [true, true])
  boxes()[0].click(); await tick()
  boxes()[1].click(); await tick()
  assert.equal(saved.length, 1, '上一份还没回来，不并发')
  release(true); await tick()
  assert.deepEqual(saved[1], { coversAll: false, projectIds: [] })
  release(true); await tick()
  assert.deepEqual(env.called('host.patch').at(-1), ['host.patch', { id: 1, coversAll: false, matterCount: 0 }])
})

test('负责的案件：「全部」开着时最多列 12 个名字，再说一共几个', async t => {
  const matters = Array.from({ length: 14 }, (_, i) => ({ projectId: i + 1, name: '案件' + (i + 1), covered: true }))
  const env = setup(t, { getAssistantMatters: async () => ({ coversAll: true, matters }) })
  const view = env.mount('assistants/AssistantMatters.vue', { assistantId: 1 }); await tick()
  const rows = view.$$('.amt-row').map(el => el.textContent)
  assert.equal(rows.length, 13)
  assert.deepEqual(rows.slice(-2), ['案件12', '等 14 个'])
  press(view.$('.awd-switch'), 'Enter'); await tick()
  assert.equal(view.$$('input[type=checkbox]').length, 14, '要勾的时候全列出来')
})

test('负责的案件：因此转走了交办就说一句去了哪，没转走不说', async t => {
  const matters = [{ projectId: 3, name: '甲案', covered: true }], changed = []
  let reply = { coversAll: false, matters, movedAssignments: 2, movedTo: ['诉讼助理'] }
  const env = setup(t, { getAssistantMatters: async () => ({ coversAll: false, matters }), updateAssistantMatters: async () => reply })
  env.uni.$on('awd:assignments-changed', () => changed.push(1))
  const view = env.mount('assistants/AssistantMatters.vue', { assistantId: 1 }); await tick()
  view.$('input[type=checkbox]').click(); await tick()
  assert.equal(view.$('.amt-scope').textContent, '有 2 件交办转给了“诉讼助理”。')
  assert.deepEqual(env.toasts, [], 'N4 弹出来的提示会盖住头部那个案件数')
  assert.equal(changed.length, 1)
  reply = { coversAll: false, matters, movedAssignments: 1, movedTo: ['My assistant'], movedToDefault: true }
  view.$('input[type=checkbox]').click(); await tick()
  assert.equal(view.$('.amt-scope').textContent, '有 1 件交办转给了“我的助理”。')
  reply = { coversAll: false, matters, movedAssignments: 0, movedTo: [] }
  view.$('input[type=checkbox]').click(); await tick()
  assert.equal(view.$('.amt-scope').textContent, '你看不到的，它也看不到。')
})

test('负责的案件：存不上放回原来的勾选', async t => {
  const env = setup(t, {
    getAssistantMatters: async () => ({ coversAll: false, matters: [{ projectId: 3, name: '甲案', covered: false }] }),
    updateAssistantMatters: async () => { throw new Error('x') },
  })
  const view = env.mount('assistants/AssistantMatters.vue', { assistantId: 1 }); await tick()
  view.$('input[type=checkbox]').click(); await tick()
  assert.equal(view.$('input[type=checkbox]').checked, false)
  assert.deepEqual(env.toasts, [assistants.saveFailed])
})

test('对话：接回上次那段；没有就给三句开场，最近的案件优先；没有案件不出第二句', async t => {
  const conversations = [{ conversationId: 'c1', title: '查日期', updatedAt: '2026-12-20T10:00:00' }]
  const matters = { matters: [{ projectId: 3, name: '甲案', covered: true }, { projectId: 4, name: '乙案', covered: true }, { projectId: 5, name: '丙案', covered: false }] }
  const env = setup(t, { getAiConversations: async () => conversations, getAssistantMatters: async () => matters, loadLastConversation: (_, id) => (id === '900' ? 'c1' : '') }, { recentProjectIds: () => [5, 4, 3] })
  const view = env.mount('assistants/AssistantChat.vue', { assistant: LIST[0], tab: {} }); await tick()
  assert.deepEqual(env.called('getAiHistory'), [['getAiHistory', { projectId: '900', conversationId: 'c1', limit: 60 }]])
  assert.equal(view.$('.chat-interface').textContent, '900|这周我有哪些要盯的日期？|帮我看看“乙案”新进的材料|以后对方每发来材料，先帮我列要点')
  const empty = setup(t)
  const plain = empty.mount('assistants/AssistantChat.vue', { assistant: LIST[0], tab: {} }); await tick()
  assert.equal(plain.$('.chat-interface').textContent.split('|').length, 3)
  assert.equal(empty.called('getAiHistory').length, 0)
})

test('对话：编辑器指令当场回绝，不落到旁边的案件文档上；其他动作不回', async t => {
  let chat
  const Probe = { ...ChatStub, mounted() { chat = this } }
  const env = setup(t, { ChatInterface: Probe })
  env.mount('assistants/AssistantChat.vue', { assistant: LIST[0], tab: {} }); await tick()
  chat.$emit('client-action', { tool: 'editor_command', action: 'doc_replace', requestId: 'r1', conversationId: 'c1' })
  chat.$emit('client-action', { action: 'refresh_files' })
  chat.$emit('open-file', { name: 'a.docx', fileId: 8 }); await tick()
  assert.deepEqual(env.called('sendEditorResult'), [['sendEditorResult', 'c1', 'r1', false, null, assistants.noDocument]])
  assert.deepEqual(env.called('host.openFile'), [['host.openFile', 1, { name: 'a.docx', fileId: 8 }]])
})

test('A1/A3 点名一段对话：只开那一段，不先开上次的；带 resume 的接着跑，并告诉发起的人', async t => {
  let chat
  const resumed = []
  const Probe = { ...ChatStub, mounted() { chat = this }, methods: { ...ChatStub.methods, async resumeAfterRestart(fileId, live) { resumed.push([fileId, live()]); return true } } }
  const env = setup(t, { ChatInterface: Probe, loadLastConversation: () => 'c-last' })
  const settled = []
  const tab = Vue.reactive({ id: 'assistant:1', assistantId: 1, name: '', assistantPage: 'memory', assistantTarget: { page: 'chat', draft: '', conversation: { id: 'c-cut', resume: { live: () => true, settle: value => settled.push(value) } } } })
  env.mount('assistants/AssistantWorkspace.vue', { tab, state: loaded() }); await tick()
  assert.deepEqual(chat.loaded.map(([id]) => id), ['c-cut'])
  assert.deepEqual(resumed, [[null, true]])
  assert.deepEqual(settled, [true])
  tab.assistantTarget = { page: 'chat', draft: '', conversation: { id: 'c-other', resume: null } }; await tick()
  assert.deepEqual(chat.loaded.map(([id]) => id), ['c-cut', 'c-other'], '已经挂着时直接换过去')
})

test('A8 AI 菜单要的对话：不在对话页时先切过去，等上次那段接回来再给；历史打开的是它自己的', async t => {
  let page, chat
  const Probe = { ...ChatStub, mounted() { chat = this } }
  const env = setup(t, { ChatInterface: Probe })
  const tab = Vue.reactive({ id: 'assistant:1', assistantId: 1, name: '', assistantPage: 'memory' })
  const view = env.mount('assistants/AssistantWorkspace.vue', { tab, state: loaded(), ref: value => { page = value } }); await tick()
  assert.equal(page.chat(), null)
  const given = await page.openChat()
  assert.equal(given.loaded, chat.loaded)
  assert.equal(tab.assistantPage, 'chat')
  assert.equal(page.chat().loaded, chat.loaded)
  page.openHistory(); await tick()
  assert.ok(view.$('.ast-history'))
  chat.$emit('menu-state')
  assert.equal(env.called('host.chatChanged').length, 1)
})

test('A14 草稿：切标签前与写快照前都收到标签上；重启后填回去', async t => {
  let page, chat
  const Probe = { ...ChatStub, mounted() { chat = this } }
  const env = setup(t, { ChatInterface: Probe })
  const tab = Vue.reactive({ id: 'assistant:1', assistantId: 1, name: '', assistantDraft: '上次没发的' })
  const view = env.mount('assistants/AssistantWorkspace.vue', { tab, state: loaded(), ref: value => { page = value } }); await tick()
  assert.equal(chat.text, '上次没发的')
  chat.text = '又改了'; page.keepDraft()
  assert.equal(tab.assistantDraft, '又改了')
  chat.text = ''; chat.blocked = '停在同意卡那里的话'; page.keepDraft()
  assert.equal(tab.assistantDraft, '停在同意卡那里的话')
  chat.blocked = ''
  chat.text = ''; page.keepDraft()
  assert.equal(tab.assistantDraft, '', '发出去了就不留')
  view.$('.ast-chat').dispatchEvent(new dom.window.Event('input', { bubbles: true }))
  assert.equal(env.called('host.draftChanged').length, 1)
})

// ChatInterface 太大，挂不起来：取出那一段真实源码跑
const chatSource = readFileSync(new URL('../../src/components/ChatInterface.vue', import.meta.url), 'utf8')
const cut = (from, to) => { const start = chatSource.indexOf(from), end = chatSource.indexOf(to, start); assert.ok(start > 0 && end > start, from); return chatSource.slice(start, end) }

test('A6 开场句：输入框空着才发，有字就不动它，只把光标放回去', () => {
  const calls = [], richInput = { value: { innerText: '' } }
  const sendOpener = new Function('richInput', 'focusComposer', 'sendQuickPrompt', cut('const composerText =', '// Expose methods') + '\nreturn sendOpener')(richInput, () => calls.push('focus'), text => calls.push(text))
  sendOpener('甲')
  richInput.value.innerText = '写了一半'
  sendOpener('乙')
  assert.deepEqual(calls, ['甲', 'focus'])
  assert.match(chatSource, /v-for="text in openers"[^>]*@click="sendOpener\(text\)"/)
})

test('A12 助理对话里粘贴图片：说一句收不了；连着文字一起贴的照常贴文字，不提示；案件对话不受影响', () => {
  const toasts = [], inserted = []
  const make = assistantMode => new Function('props', 'uni', 't', 'document', 'admitPastedImage', 'pastedImages', 'contextFiles', 'contextLimits', 'FileReader', cut('const handlePaste =', 'const { ask: keepAsk') + '\nreturn handlePaste')(
    { assistantMode }, { showToast: options => toasts.push(options.title) }, $t, { execCommand: (_, __, text) => inserted.push(text) }, () => ({ ok: true }), { value: [] }, { value: [] }, { value: {} }, class { readAsDataURL() {} })
  const event = (text, ...types) => ({ preventDefault() {}, clipboardData: { items: types.map(kind => ({ type: kind, getAsFile: () => ({ size: 1 }) })), getData: () => text } })
  make(true)(event('', 'image/png'))
  assert.deepEqual(toasts, [assistants.noImages])
  make(true)(event('一段话', 'text/plain', 'image/png'))
  assert.deepEqual(inserted, ['一段话'])
  make(false)(event('', 'image/png'))
  assert.equal(toasts.length, 1)
})

test('A11 本机模型只能问答：助理对话的两处输入框上方都写着原因', () => {
  const localModeNotice = new Function('computed', 'isLocalOnlyProvider', 't', cut('const localModeNotice =', '// 律师刻意选的') + '\nreturn localModeNotice')
  assert.equal(localModeNotice(fn => fn(), { value: true }, $t), chat.localModeNotice)
  assert.equal(localModeNotice(fn => fn(), { value: false }, $t), '')
  const template = parse(chatSource).descriptor.template.content
  const note = template.match(/<text v-if="assistantMode && localModeNotice"[^>]*>\{\{ localModeNotice \}\}<\/text>/g)
  assert.equal(note.length, 2)
  const view = Vue.createApp({ data: () => ({ assistantMode: true, localModeNotice: chat.localModeNotice }), template: note[0] })
  view.config.compilerOptions.isCustomElement = tag => tag === 'text'
  const el = document.createElement('div'); view.mount(el)
  assert.equal(el.textContent, chat.localModeNotice)
  view.unmount()
})

test('ChatInterface 的 assistantMode：要案件或正文的入口都有闸，草稿接力不碰，案件对话默认不变', () => {
  const vue = readFileSync(new URL('../../src/components/ChatInterface.vue', import.meta.url), 'utf8')
  const { template, script } = parse(vue).descriptor
  const gated = (pattern, count) => {
    const tags = template.content.match(/<[a-z](?:[^>"]|"[^"]*")*>/gi).filter(tag => pattern.test(tag))
    assert.equal(tags.length, count, String(pattern))
    for (const tag of tags) assert.match(tag, /!assistantMode/, tag)
  }
  gated(/@tap="triggerFileSelect"/, 2)
  gated(/class="skill-selector"/, 2)
  gated(/class="branch-btn"/, 1)
  gated(/class="chat-header-tools-row"/, 1)
  gated(/@tap="\$emit\('close'\)"/, 1)
  gated(/<RootBubble/, 1)
  gated(/<ChatMoreMenu/, 1)
  assert.match(script.content, /assistantMode: \{ type: Boolean, default: false \}/)
  assert.equal(script.content.match(/typeof sessionStorage === 'undefined' \|\| props\.assistantMode/g).length, 2)
  assert.match(script.content, /if \(items && !props\.assistantMode\)/, '粘贴的图片不导入')
})

test('改过的组件模板都能编译', () => {
  const files = [...readdirSync(new URL('../../src/components/assistants/', import.meta.url)).map(name => 'components/assistants/' + name),
    'components/ChatInterface.vue', 'components/chat/ChatMoreMenu.vue', 'components/AgentMessage/RootBubble.vue', 'components/assignments/AssignmentsPanel.vue', 'pages/project-overview/project-overview.vue']
  for (const file of files) {
    const source = readFileSync(new URL('../../src/' + file, import.meta.url), 'utf8')
    const { template } = parse(source).descriptor
    assert.deepEqual(compileTemplate({ source: template.content, filename: file, id: file }).errors, [], file)
  }
})

test('样式：只用令牌颜色，横向定位用逻辑属性，不用会被 uni 改写的标签选择器', () => {
  for (const name of readdirSync(new URL('../../src/components/assistants/', import.meta.url))) {
    const css = parse(readFileSync(new URL('../../src/components/assistants/' + name, import.meta.url), 'utf8')).descriptor.styles[0].content
    assert.doesNotMatch(css, /#[0-9a-f]{3,8}\b|rgba?\(/i, name)
    assert.doesNotMatch(css, /(?:^|[\s;{])(?:left|right|margin-left|margin-right|padding-left|padding-right|border-left|border-right):|text-align: (?:left|right)/, name)
    assert.doesNotMatch(css, /(?:^|[\s>])(?:input|button|textarea|label|form|image|text|view)(?:\s*[{,:[])/m, name)
  }
})

test('提示条在助理页落到分页条下面，不盖名字；回答里的分隔线上下留同样的距离', () => {
  assert.match(readFileSync(new URL('../../src/components/AwdToastHost.vue', import.meta.url), 'utf8'), /body:has\(\.ast-page\) \.awd-toast-stack \{ top: 188px; \}/)
  const hr = readFileSync(new URL('../../src/components/MarkdownPreview.vue', import.meta.url), 'utf8').match(/:deep\(hr\) \{([^}]*)\}/)
  assert.match(hr[1], /margin: 14px 0;/)
})
