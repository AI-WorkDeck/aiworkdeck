// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 交办（dev-board#2509）：AI 面板交办列表与消息中心回报详情的行为（jsdom + 实际组件源码，接口是假的）。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import '../_lib/our-offers.mjs'
import { createRequire } from 'node:module'
import * as format from '../../src/utils/assignmentFormat.js'
import { ICONS } from '../../src/config/icons.js'
import assignments from '../../src/locales/zh-CN/assignments.js'
import common from '../../src/locales/zh-CN/common.js'
import messageCenter from '../../src/locales/zh-CN/messageCenter.js'
import errors from '../../src/locales/zh-CN/errors.js'
import chat from '../../src/locales/zh-CN/chat.js'
import admin from '../../src/locales/zh-CN/admin.js'
import assistants from '../../src/locales/zh-CN/assistants.js'
const require = createRequire(import.meta.url)
const { JSDOM } = require('jsdom'), { parse } = require('@vue/compiler-sfc')
const dom = new JSDOM('<!doctype html><body></body>', { url: 'http://localhost' })
for (const key of ['window', 'document', 'Document', 'Element', 'Node', 'HTMLElement', 'SVGElement']) globalThis[key] = dom.window[key]
const Vue = require('vue/dist/vue.cjs.js')
const tick = async () => { for (let i = 0; i < 3; i++) { await new Promise(resolve => setImmediate(resolve)); await Vue.nextTick() } }
const TABLES = { assignments, common, messageCenter, errors, chat, admin, assistants }
const $t = (key, params = {}) => {
  const [ns, ...path] = key.split('.')
  let value = TABLES[ns]
  for (const part of path) value = value?.[part]
  if (typeof value !== 'string') return key
  return value.replace(/\{(\w+)\}/g, (_, name) => String(params[name]))
}
const load = (file, names) => {
  const sfc = parse(readFileSync(new URL('../../src/components/' + file, import.meta.url), 'utf8')).descriptor
  const script = sfc.script.content.replace(/^import .*$/gm, '').replace('export default', 'return')
  return (deps) => ({ ...new Function(...names, script)(...names.map(n => deps[n])), template: sfc.template.content })
}
const fakeUni = () => { const events = [], toasts = [], handlers = new Map(); return { events, toasts, handlers, $on: (n, f) => handlers.set(n, f), $off: n => handlers.delete(n), $emit: (...a) => events.push(a), showToast: o => toasts.push(o.title) } }
const errorText = (error, fallback) => (error && error.message) || fallback

function mount(t, component, props) {
  const host = document.createElement('div'); document.body.append(host)
  let vm
  const app = Vue.createApp({ render: () => Vue.h(component, { ...props, ref: value => { vm = value } }) })
  app.config.globalProperties.$t = $t
  app.directive('awd-modal', {})
  app.mount(host)
  t.after(() => { app.unmount(); host.remove(); document.body.innerHTML = '' })
  return { host, get vm() { return vm } }
}

const entryDeps = (api, uni, extra = {}) => ({ ICONS, ...format, errorText, getAppLanguage: () => 'zh-CN', uni, requireRecharge: () => {}, ...api, ...extra })
const Detail = load('messages/AssignmentEntryDetail.vue', ['ICONS', 'getAssignmentEntry', 'decideAssignmentEntry', 'retryAssignmentEntry', 'entryStateLabel', 'entryTriggerText', 'costText', 'shortDateTime', 'errorText', 'getAppLanguage', 'uni', 'requireRecharge'])
const baseEntry = (extra = {}) => ({ id: 41, assignmentId: 5, assignmentTitle: '对方来件摘要', projectId: 3, status: 'SUCCEEDED', decision: 'PENDING', did: '为答辩状出了摘要和风险清单。', needs: '请核对第三条风险。', outputFile: { id: 88, name: '答辩状摘要.docx' }, failure: null, pausedAssignment: false, cost: { state: 'PENDING', cents: null, currency: 'USD' }, trigger: { type: 'NEW_FILE', files: [{ id: 7, name: '答辩状.docx' }] }, canRetry: false, createdAt: '2026-12-01T01:00:00Z', finishedAt: '2026-12-01T01:02:00Z', ...extra })
const notice = { id: 'local:assignment:41', sourceId: 'assignment', title: '对方来件摘要', sourceName: '交办', actionState: 'pending', target: { kind: 'assignment', projectId: 3, recordId: 41 } }

test('entry detail: did, output file, needs, meta, then accept applies at once and settles', async t => {
  const uni = fakeUni(); let release
  const calls = []
  const api = { getAssignmentEntry: async id => { calls.push(['get', id]); return baseEntry() }, decideAssignmentEntry: (id, decision) => { calls.push(['decide', id, decision]); return new Promise(r => { release = () => r({ ...baseEntry(), decision }) }) }, retryAssignmentEntry: async () => {} }
  let opened = 0
  const f = mount(t, Detail(entryDeps(api, uni)), { notice, onOpenFile: () => { opened += 1 } })
  await tick()
  assert.deepEqual(calls[0], ['get', '41'])
  const text = f.host.textContent
  for (const part of ['对方来件摘要', '待处理', '为答辩状出了摘要和风险清单。', '答辩状摘要.docx', '请核对第三条风险。', '答辩状.docx · 结算中']) assert.ok(text.includes(part), part)
  assert.ok(text.indexOf('为答辩状') < text.indexOf('答辩状摘要.docx') && text.indexOf('答辩状摘要.docx') < text.indexOf('请核对'))
  const buttons = [...f.host.querySelectorAll('.aed-footer button')]
  assert.deepEqual(buttons.map(b => b.textContent.trim()), ['接受', '忽略'])
  assert.ok(buttons[0].classList.contains('primary'))
  buttons[0].click(); await Vue.nextTick()
  assert.ok(f.host.textContent.includes('已接受'), 'state applies before the server answers')
  assert.equal(f.host.querySelector('.aed-footer'), null)
  release(); await tick()
  assert.deepEqual(calls[1], ['decide', 41, 'ACCEPTED'])
  assert.deepEqual(uni.events, [['awd:message-center-changed']])
  f.host.querySelector('.aed-file').click()
  assert.equal(opened, 1, 'clicking the output file asks the pane to open it')
})

test('entry detail: a refused decision restores the buttons and shows the server message inline', async t => {
  const uni = fakeUni()
  const api = { getAssignmentEntry: async () => baseEntry(), decideAssignmentEntry: async () => { throw new Error('这条已经处理过了') }, retryAssignmentEntry: async () => {} }
  const f = mount(t, Detail(entryDeps(api, uni)), { notice })
  await tick()
  f.host.querySelectorAll('.aed-footer button')[1].click(); await tick()
  assert.ok(f.host.textContent.includes('这条已经处理过了'))
  assert.ok(f.host.textContent.includes('待处理'))
  assert.equal(f.host.querySelectorAll('.aed-footer button').length, 2)
  assert.equal(uni.events.length, 0)
})

test('entry detail: a failed run says why, that the instruction is paused, and offers retry', async t => {
  const uni = fakeUni(); const retried = []
  const failed = baseEntry({ status: 'FAILED', did: null, needs: null, outputFile: null, failure: { code: 'CAP', message: '本月上限已到。' }, pausedAssignment: true, canRetry: true, cost: { state: 'NONE', cents: 0, currency: 'USD' } })
  const api = { getAssignmentEntry: async () => failed, decideAssignmentEntry: async () => ({}), retryAssignmentEntry: async id => { retried.push(id) } }
  const f = mount(t, Detail(entryDeps(api, uni)), { notice })
  await tick()
  const text = f.host.textContent
  assert.ok(text.includes('没有完成') && text.includes('本月上限已到。') && text.includes('这条交办已暂停。'))
  assert.equal(f.host.querySelector('.aed-file'), null)
  assert.ok(f.host.querySelector('.aed-state.is-danger'))
  const buttons = [...f.host.querySelectorAll('.aed-footer button')]
  assert.deepEqual(buttons.map(b => b.textContent.trim()), ['重试', '忽略'])
  buttons[0].click(); await tick()
  assert.deepEqual(retried, [41])
  assert.ok(f.host.textContent.includes('已重新排队'))
  assert.equal(f.host.querySelector('.aed-footer'), null)
})

// Live walk: the decision endpoint answered with the run as it was read before the update (decision still PENDING),
// and that reply was merged over the accepted state, bringing back 「待处理」 and the buttons.
for (const [label, decision, chip] of [['接受', 'ACCEPTED', '已接受'], ['忽略', 'IGNORED', '已忽略']]) {
  test(`entry detail: after ${label} succeeds, a reply that still says PENDING does not undo the new state`, async t => {
    const uni = fakeUni(); const sent = []
    const api = { getAssignmentEntry: async () => baseEntry(), decideAssignmentEntry: async (id, d) => { sent.push(d); return baseEntry() }, retryAssignmentEntry: async () => {} }
    const f = mount(t, Detail(entryDeps(api, uni)), { notice })
    await tick()
    ;[...f.host.querySelectorAll('.aed-footer button')].find(b => b.textContent.trim() === label).click(); await tick()
    assert.deepEqual(sent, [decision])
    assert.equal(f.host.querySelector('.aed-state').textContent.trim(), chip)
    assert.equal(f.host.querySelector('.aed-footer'), null)
    assert.ok(f.host.textContent.includes('为答辩状出了摘要和风险清单。'), 'the entry stays readable')
  })
}

test('entry detail: the source line names the assignment when the entry carries its title', async t => {
  const api = { getAssignmentEntry: async () => baseEntry({ assignmentTitle: '新文件摘要与风险清单' }), decideAssignmentEntry: async () => ({}), retryAssignmentEntry: async () => {} }
  const f = mount(t, Detail(entryDeps(api, fakeUni())), { notice: { ...notice, title: '答辩状摘要' } })
  await tick()
  assert.equal(f.host.querySelector('.aed-source > span').textContent.trim(), '来自 交办 · 新文件摘要与风险清单')
  assert.equal(f.host.querySelector('h3').textContent.trim(), '答辩状摘要')
  const plain = mount(t, Detail(entryDeps({ ...api, getAssignmentEntry: async () => baseEntry({ assignmentTitle: null }) }, fakeUni())), { notice })
  await tick()
  assert.equal(plain.host.querySelector('.aed-source > span').textContent.trim(), '来自 交办')
})

test('entry detail: decided entries show only their state', async t => {
  const api = { getAssignmentEntry: async () => baseEntry({ decision: 'IGNORED' }), decideAssignmentEntry: async () => ({}), retryAssignmentEntry: async () => {} }
  const f = mount(t, Detail(entryDeps(api, fakeUni())), { notice: { ...notice, actionState: 'cancelled' } })
  await tick()
  assert.ok(f.host.textContent.includes('已忽略'))
  assert.equal(f.host.querySelector('.aed-footer'), null)
})

const Empty = { props: ['title', 'hint'], template: '<div class="empty-stub">{{ title }}|{{ hint }}</div>' }
const Panel = load('assignments/AssignmentsPanel.vue', ['AwdEmptyState', 'listAssignments', 'updateAssignment', 'deleteAssignment', 'triggerSentence', 'lastRunText', 'monthSpendText', 'matterMonthSpendText', 'stateLabel', 'capFromInput', 'capToInput', 'showDialog', 'errorText', 'setGlobalOverlay', 'getAppLanguage', 'uni', 'requireRecharge'])
const row = (extra = {}) => ({ id: 5, projectId: 3, title: '来件摘要', instruction: '对方每发来新文件，先出摘要和风险清单', trigger: { type: 'NEW_FILE', frequency: null, dayOfWeek: null, timeOfDay: null }, state: 'ACTIVE', pausedReason: null, capCents: 500, capCurrency: 'USD', spentMonth: { cents: 12, currency: 'USD', pending: false, estimate: false }, lastRun: null, nextFireAt: null, createdAt: '2026-12-01T00:00:00Z', ...extra })
const panelDeps = (api, uni, extra = {}) => ({ AwdEmptyState: Empty, ...format, errorText, setGlobalOverlay: () => {}, getAppLanguage: () => 'zh-CN', showDialog: async () => ({ confirm: true }), requireRecharge: () => {}, uni, ...api, ...extra })

test('list: empty state, then rows with trigger, last run and month spend', async t => {
  let rows = []
  const uni = fakeUni()
  const f = mount(t, Panel(panelDeps({ listAssignments: async () => rows, updateAssignment: async () => ({}), deleteAssignment: async () => ({}) }, uni)), { projectId: '3' })
  await tick()
  assert.match(f.host.textContent, /还没有交办\|在对话里说一句/)
  rows = [row(), row({ id: 6, state: 'PAUSED', pausedReason: 'CAP', trigger: { type: 'SCHEDULE', frequency: 'WEEKLY', dayOfWeek: 1, timeOfDay: '09:00' }, lastRun: { id: 9, status: 'FAILED', finishedAt: null } })]
  uni.handlers.get('awd:assignments-changed')({ projectId: '4' }); await tick()
  assert.equal(f.host.querySelectorAll('.as-row').length, 0, 'another project does not refresh this list')
  uni.handlers.get('awd:assignments-changed')({ projectId: '3' }); await tick()
  const lines = [...f.host.querySelectorAll('.as-row')].map(r => r.textContent.replace(/\s+/g, ' ').trim())
  assert.equal(lines.length, 2)
  const first = f.host.querySelector('.as-row')
  assert.equal(first.querySelector('.as-text').textContent.trim(), '来件摘要', 'the headline is the short title')
  assert.equal(first.querySelector('.as-instruction').textContent.trim(), '对方每发来新文件，先出摘要和风险清单')
  assert.ok(first.querySelector('.as-text').compareDocumentPosition(first.querySelector('.as-instruction')) & 4)
  assert.ok(first.querySelector('.as-instruction').compareDocumentPosition(first.querySelector('.as-meta')) & 4)
  assert.ok(lines[0].includes('启用中') && lines[0].includes('新文件进入本项目时') && lines[0].includes('还没运行过') && lines[0].includes('本月已花 $0.12 / 上限 $5.00'), lines[0])
  assert.equal(f.host.querySelector('.as-row .as-meta-cost').textContent.trim(), '本月已花 $0.12 / 上限 $5.00')
  assert.ok(lines[1].includes('已暂停：本月上限已到') && lines[1].includes('每周一 09:00') && lines[1].includes('上次没有完成'), lines[1])
  assert.ok(f.host.querySelectorAll('.as-row')[1].querySelector('.is-failed'))
})

test('dev-board#2817: each row names its model, in the AI panel and on the assistant page', async t => {
  const rows = [
    row({ modelId: 'deepseek/deepseek-v4-pro', modelName: 'DeepSeek: DeepSeek V4 Pro' }),
    row({ id: 6, modelId: 'auto', modelName: null }),
    row({ id: 7, modelId: null, modelName: null }),
  ]
  const deps = panelDeps({ listAssignments: async () => rows, listAssistantAssignments: async () => rows, updateAssignment: async () => ({}), deleteAssignment: async () => ({}) }, fakeUni())
  const names = ['AwdEmptyState', 'listAssignments', 'listAssistantAssignments', 'updateAssignment', 'deleteAssignment', 'triggerSentence', 'lastRunText', 'monthSpendText', 'matterMonthSpendText', 'stateLabel', 'capFromInput', 'capToInput', 'showDialog', 'errorText', 'setGlobalOverlay', 'getAppLanguage', 'uni', 'requireRecharge']
  for (const props of [{ projectId: '3' }, { assistantId: 1 }]) {
    const f = mount(t, load('assignments/AssignmentsPanel.vue', names)(deps), props)
    await tick()
    const lines = [...f.host.querySelectorAll('.as-row')].map(r => [...r.querySelectorAll('.as-item')].map(i => i.textContent.trim()))
    assert.equal(lines.length, 3)
    assert.ok(lines[0].includes('模型 DeepSeek: DeepSeek V4 Pro'), JSON.stringify(lines[0]))
    assert.ok(lines[1].includes('自动选择模型（推荐）'), JSON.stringify(lines[1]))
    assert.ok(lines[2].includes('默认模型'), JSON.stringify(lines[2]))
  }
})

test('list: pause is optimistic and a refusal restores the row with the server message', async t => {
  const uni = fakeUni(); let fail = false; const sent = []
  const api = { listAssignments: async () => [row()], updateAssignment: async (id, patch) => { sent.push([id, patch]); if (fail) throw new Error('余额不足，请先充值'); return row({ ...patch, pausedReason: patch.state === 'PAUSED' ? 'USER' : null }) }, deleteAssignment: async () => ({}) }
  const f = mount(t, Panel(panelDeps(api, uni)), { projectId: '3' })
  await tick()
  // Round 2: 暂停 / 恢复, 编辑, 删除 are directly visible on each row
  const toggle = () => f.host.querySelector('.as-toggle')
  assert.equal(toggle().textContent.trim(), '暂停')
  assert.equal(f.host.querySelector('.as-edit-btn').textContent.trim(), '编辑')
  assert.equal(f.host.querySelector('.as-delete-btn').textContent.trim(), '删除')
  toggle().click(); await Vue.nextTick()
  assert.ok(f.host.textContent.includes('已暂停'), 'paused at once')
  assert.ok(f.host.querySelector('.as-row.is-paused'), 'the row looks paused')
  await tick()
  assert.deepEqual(sent[0], [5, { state: 'PAUSED' }])
  assert.deepEqual(uni.events.at(-1), ['awd:assignments-changed', { projectId: '3', source: 'list' }], 'the header label re-counts')
  fail = true
  assert.equal(toggle().textContent.trim(), '恢复')
  toggle().click(); await tick()
  assert.ok(f.host.textContent.includes('已暂停'), 'restored after refusal')
  assert.deepEqual(uni.toasts, ['余额不足，请先充值'])
})

test('list: Esc closes the panel', async t => {
  const uni = fakeUni()
  let closed = 0
  const f = mount(t, Panel(panelDeps({ listAssignments: async () => [row()], updateAssignment: async () => ({}), deleteAssignment: async () => ({}) }, uni)), { projectId: '3', onClose: () => { closed++ } })
  await tick()
  window.dispatchEvent(new window.KeyboardEvent('keydown', { key: 'Escape' })); await tick()
  assert.equal(closed, 1)
})

test('list: edit validates, saves instruction and cap in cents, keeps the text on failure', async t => {
  const uni = fakeUni(); const sent = []; let fail = true
  const api = { listAssignments: async () => [row()], updateAssignment: async (id, patch) => { sent.push(patch); if (fail) throw new Error('上限不能低于本月已花'); return row(patch) }, deleteAssignment: async () => ({}) }
  const f = mount(t, Panel(panelDeps(api, uni)), { projectId: '3' })
  await tick()
  f.host.querySelector('.as-edit-btn').click(); await tick()
  const area = document.querySelector('#as-edit-instruction'), cap = document.querySelector('#as-edit-cap')
  assert.equal(area.value, '对方每发来新文件，先出摘要和风险清单'); assert.equal(cap.value, '5')
  assert.ok(document.querySelector('.as-dialog').textContent.includes('每月最多花费（美元）'))
  cap.value = '0'; cap.dispatchEvent(new window.Event('input'))
  document.querySelector('.as-dialog-footer .awd-btn-primary').click(); await tick()
  assert.ok(document.querySelector('.as-dialog').textContent.includes('请填写大于 0 的金额。'))
  assert.equal(sent.length, 0)
  cap.value = '8.5'; cap.dispatchEvent(new window.Event('input'))
  area.value = '每次先出摘要'; area.dispatchEvent(new window.Event('input'))
  document.querySelector('.as-dialog-footer .awd-btn-primary').click(); await tick()
  assert.deepEqual(sent[0], { instruction: '每次先出摘要', capCents: 850 })
  assert.ok(document.querySelector('.as-dialog').textContent.includes('上限不能低于本月已花'))
  assert.equal(document.querySelector('#as-edit-instruction').value, '每次先出摘要')
  fail = false
  document.querySelector('.as-dialog-footer .awd-btn-primary').click(); await tick()
  assert.equal(document.querySelector('.as-dialog'), null)
  assert.ok(f.host.textContent.includes('每次先出摘要') && f.host.textContent.includes('$8.50'))
})

test('list: delete asks once (danger), removes at once, and puts the row back if the server refuses', async t => {
  const uni = fakeUni(); const asked = []
  const api = { listAssignments: async () => [row(), row({ id: 6, instruction: '每天 9 点汇总' })], updateAssignment: async () => ({}), deleteAssignment: async () => { throw new Error('删除失败') } }
  const f = mount(t, Panel(panelDeps(api, uni, { showDialog: async (o) => { asked.push(o); return { confirm: true } } })), { projectId: '3' })
  await tick()
  f.host.querySelector('.as-delete-btn').click(); await tick()
  assert.equal(asked.length, 1); assert.equal(asked[0].danger, true)
  assert.equal(asked[0].content, '删除后不再运行。已经产出的结果会保留。')
  assert.equal(f.host.querySelectorAll('.as-row').length, 2)
  assert.ok(f.host.querySelectorAll('.as-row')[0].textContent.includes('先出摘要和风险清单'), 'restored in place')
  assert.deepEqual(uni.toasts, ['删除失败'])
})

test('list: load error offers retry', async t => {
  let calls = 0
  const api = { listAssignments: async () => { calls++; if (calls === 1) throw new Error('本机服务没有响应'); return [] }, updateAssignment: async () => ({}), deleteAssignment: async () => ({}) }
  const f = mount(t, Panel(panelDeps(api, fakeUni())), { projectId: '3' })
  await tick()
  assert.ok(f.host.textContent.includes('本机服务没有响应'))
  f.host.querySelector('.as-error button').click(); await tick()
  assert.match(f.host.textContent, /还没有交办/)
})

// dev-board#2509 walk (F1): left open, the list said 「上次 05:10」 through a whole run and 「正在运行」 75 s after it
// succeeded. Nothing told it: awd:assignments-changed only fires when the chat creates one, and a background run ends
// by leaving a message-center entry.
test('list: follows a run while open (polls while running, stops after), and refreshes on message-center changes', async t => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  const uni = fakeUni(); let calls = 0
  const states = [
    [row({ lastRun: { id: 9, status: 'RUNNING', finishedAt: null } })],
    [row({ lastRun: { id: 9, status: 'SUCCEEDED', finishedAt: new Date().toISOString() } })],
    [row({ lastRun: { id: 9, status: 'SUCCEEDED', finishedAt: new Date().toISOString() } }), row({ id: 6, title: '新的', lastRun: null })],
  ]
  const f = mount(t, Panel(panelDeps({ listAssignments: async () => states[Math.min(calls++, states.length - 1)], updateAssignment: async () => ({}), deleteAssignment: async () => ({}) }, uni)), { projectId: '3' })
  await tick()
  assert.ok(f.host.textContent.includes('正在运行'))
  t.mock.timers.tick(4000); await tick()
  assert.equal(calls, 2)
  assert.ok(!f.host.textContent.includes('正在运行') && f.host.textContent.includes('上次 今天'), f.host.textContent)
  t.mock.timers.tick(20000); await tick()
  assert.equal(calls, 2, 'no polling once nothing is running')
  uni.handlers.get('awd:message-center-changed')(); await tick()
  assert.equal(f.host.querySelectorAll('.as-row').length, 2)
})

test('list: spend at or over the cap says so before the backend pauses it (F6)', async t => {
  const f = mount(t, Panel(panelDeps({ listAssignments: async () => [row({ capCents: 10, spentMonth: { cents: 14, currency: 'USD', pending: false, estimate: true } })], updateAssignment: async () => ({}), deleteAssignment: async () => ({}) }, fakeUni())), { projectId: '3' })
  await tick()
  assert.equal(f.host.querySelector('.as-chip').textContent.trim(), '本月上限已到')
})

// F5: a run stopped by the monthly cap (or a model that is gone) must not lead with 重试 — it would fail the same way.
for (const code of ['CAP', 'COST_UNKNOWN', 'MODEL_GONE', 'ERROR', 'CAP_DURING_RUN']) {
  test(`entry detail: a ${code} failure leads to the 交办 list, 忽略 second`, async t => {
    const failed = baseEntry({ status: 'FAILED', did: null, needs: null, outputFile: null, failure: { code, message: '没有完成。' }, canRetry: true, cost: { state: 'NONE', cents: 0, currency: 'USD' } })
    const opened = []
    const api = { getAssignmentEntry: async () => failed, decideAssignmentEntry: async () => ({}), retryAssignmentEntry: async () => { throw new Error('should not retry') } }
    const host = document.createElement('div'); document.body.append(host)
    const app = Vue.createApp({ render: () => Vue.h(Detail(entryDeps(api, fakeUni())), { notice, canOpenAssignments: true, onOpenAssignments: id => opened.push(id) }) })
    app.config.globalProperties.$t = $t
    app.mount(host); t.after(() => { app.unmount(); host.remove() })
    await tick()
    const buttons = [...host.querySelectorAll('.aed-footer button')]
    assert.deepEqual(buttons.map(b => b.textContent.trim()), ['打开交办列表', '忽略'])
    assert.ok(buttons[0].classList.contains('primary'))
    buttons[0].click(); await tick()
    assert.deepEqual(opened, [3])
  })
}

for (const code of ['INTERRUPTED', 'TIMEOUT', 'MODEL_ERROR', 'NOT_SIGNED_IN']) test(`entry detail: a ${code} failure still offers 重试 first`, async t => {
  const failed = baseEntry({ status: 'FAILED', did: null, needs: null, outputFile: null, failure: { code, message: '没有完成。' }, canRetry: true })
  const f = mount(t, Detail(entryDeps({ getAssignmentEntry: async () => failed, decideAssignmentEntry: async () => ({}), retryAssignmentEntry: async () => ({}) }, fakeUni())), { notice, canOpenAssignments: true })
  await tick()
  assert.deepEqual([...f.host.querySelectorAll('.aed-footer button')].map(b => b.textContent.trim()), ['重试', '忽略'])
})

test('entry detail: UNKNOWN cost reads 费用未知, the REST triggerLabel leads the meta line, and a failure that names the list is not repeated', async t => {
  const failed = baseEntry({ status: 'FAILED', did: null, needs: null, outputFile: null, triggerLabel: '证人证言.docx', failure: { code: 'NO_BALANCE', message: '余额不足，这次没有运行。充值后在交办列表里恢复。' }, pausedAssignment: true, canRetry: true, cost: { state: 'UNKNOWN', cents: null, currency: null } })
  const f = mount(t, Detail(entryDeps({ getAssignmentEntry: async () => failed, decideAssignmentEntry: async () => ({}), retryAssignmentEntry: async () => ({}) }, fakeUni())), { notice })
  await tick()
  assert.ok(f.host.querySelector('.aed-meta').textContent.startsWith('证人证言.docx · 费用未知'), f.host.querySelector('.aed-meta').textContent)
  assert.equal(f.host.querySelector('.aed-note'), null)
})

test('list: every paused reason the backend sends has its own words', async t => {
  const reasons = { MODEL_GONE: '已暂停：所用模型已不可用，恢复后改用当前默认模型', NO_ACCESS: '已暂停：没有这个项目的权限', NOT_SIGNED_IN: '已暂停：需要登录', COST_UNKNOWN: '已暂停：费用暂未确认，约一小时内自动恢复，也可现在恢复', CAP: '已暂停：本月上限已到', CAP_LOW: '已暂停：离本月上限太近，不够再跑一次', NO_BALANCE: '已暂停：余额已用完', ERROR: '已暂停：出了问题，可以恢复再试', USER: '已暂停' }
  const rows = Object.keys(reasons).map((pausedReason, i) => row({ id: i + 1, state: 'PAUSED', pausedReason }))
  const f = mount(t, Panel(panelDeps({ listAssignments: async () => rows, updateAssignment: async () => ({}), deleteAssignment: async () => ({}) }, fakeUni())), { projectId: '3' })
  await tick()
  assert.deepEqual([...f.host.querySelectorAll('.as-chip')].map(c => c.getAttribute('title')), Object.values(reasons))
})

test('list: a month whose spend cannot be worked out shows no figure', async t => {
  const f = mount(t, Panel(panelDeps({ listAssignments: async () => [row({ spentMonth: { cents: null, currency: 'USD', unknown: true } })], updateAssignment: async () => ({}), deleteAssignment: async () => ({}) }, fakeUni())), { projectId: '3' })
  await tick()
  assert.ok(f.host.textContent.includes('本月花费结算中 / 上限 $5.00'), f.host.textContent)
})

test('NOT_BILLED: the entry says 不经 AWD 计费 (no amount, not 结算中); a month of only such runs reads $0.00 / cap with no cap chip', async t => {
  const entry = baseEntry({ cost: { state: 'NOT_BILLED', cents: null, currency: null } })
  const f = mount(t, Detail(entryDeps({ getAssignmentEntry: async () => entry, decideAssignmentEntry: async () => ({}), retryAssignmentEntry: async () => ({}) }, fakeUni())), { notice })
  await tick()
  const meta = f.host.querySelector('.aed-meta').textContent
  assert.ok(meta.includes('答辩状.docx · 不经 AWD 计费'), meta)
  assert.ok(!meta.includes('结算中') && !meta.includes('$'), meta)
  assert.equal(format.costText({ state: 'NOT_BILLED', cents: null }, $t), '不经 AWD 计费')

  const list = mount(t, Panel(panelDeps({ listAssignments: async () => [row({ capCents: 500, spentMonth: { cents: 0, currency: 'USD', pending: false, estimate: false } })], updateAssignment: async () => ({}), deleteAssignment: async () => ({}) }, fakeUni())), { projectId: '3' })
  await tick()
  assert.ok(list.host.textContent.includes('本月已花 $0.00 / 上限 $5.00'), list.host.textContent)
  assert.equal(list.host.querySelector('.as-chip').textContent.trim(), '启用中')
})

test('unconfirmed runs: the cost line says how many are counted at an estimate', async t => {
  const f = mount(t, Panel(panelDeps({ listAssignments: async () => [row({ spentMonth: { cents: 120, currency: 'USD', pending: false, estimate: true, unconfirmedRuns: 2 } })], updateAssignment: async () => ({}), deleteAssignment: async () => ({}) }, fakeUni())), { projectId: '3' })
  await tick()
  const meta = f.host.querySelector('.as-meta-cost').textContent.replace(/\s+/g, '')
  assert.ok(meta.includes('本月已花约$1.20/上限$5.00含2次未确认的运行，暂按估算计'), meta)
})

test('a cap pause that rests on unconfirmed runs says so once, with how it resumes', async t => {
  const f = mount(t, Panel(panelDeps({ listAssignments: async () => [row({ state: 'PAUSED', pausedReason: 'CAP', spentMonth: { cents: 520, currency: 'USD', pending: false, estimate: true, unconfirmedRuns: 1, capReachedWithUnconfirmed: true } })], updateAssignment: async () => ({}), deleteAssignment: async () => ({}) }, fakeUni())), { projectId: '3' })
  await tick()
  assert.equal(f.host.querySelector('.as-chip').getAttribute('title'), '已暂停：按估算已到本月上限，调高上限或等费用确认后恢复')
  assert.ok(!f.host.textContent.includes('未确认的运行'), 'not stacked a second time on the cost line')
})

test('entry detail: CAP_UNCONFIRMED leads to the 交办 list like CAP', async t => {
  const failed = baseEntry({ status: 'FAILED', did: null, needs: null, outputFile: null, failure: { code: 'CAP_UNCONFIRMED', message: '按估算已到本月上限。' }, canRetry: true })
  const f = mount(t, Detail(entryDeps({ getAssignmentEntry: async () => failed, decideAssignmentEntry: async () => ({}), retryAssignmentEntry: async () => ({}) }, fakeUni())), { notice, canOpenAssignments: true })
  await tick()
  const buttons = [...f.host.querySelectorAll('.aed-footer button')]
  assert.deepEqual(buttons.map(b => b.textContent.trim()), ['打开交办列表', '忽略'])
  assert.ok(buttons[0].classList.contains('primary'))
})

test('en-US unconfirmed note picks singular and plural through vue-i18n', async () => {
  const { createI18n } = await import('vue-i18n')
  const en = (await import('../../src/locales/en-US/assignments.js')).default
  const i18n = createI18n({ legacy: false, locale: 'en-US', messages: { 'en-US': { assignments: en } } })
  assert.equal(i18n.global.t('assignments.month.unconfirmed', { count: 1 }, 1), 'includes 1 unconfirmed run, counted at an estimate')
  assert.equal(i18n.global.t('assignments.month.unconfirmed', { count: 3 }, 3), 'includes 3 unconfirmed runs, counted at an estimate')
})

test('entry detail: new files that arrived during the run are said to wait for the next one', async t => {
  const f = mount(t, Detail(entryDeps({ getAssignmentEntry: async () => baseEntry({ waitingFiles: 3 }), decideAssignmentEntry: async () => ({}), retryAssignmentEntry: async () => ({}) }, fakeUni())), { notice })
  await tick()
  assert.ok(f.host.textContent.includes('另有 3 份新文件排在下一次运行'))
  for (const waitingFiles of [0, null, 'x', undefined]) {
    const g = mount(t, Detail(entryDeps({ getAssignmentEntry: async () => baseEntry({ waitingFiles }), decideAssignmentEntry: async () => ({}), retryAssignmentEntry: async () => ({}) }, fakeUni())), { notice })
    await tick()
    assert.ok(!g.host.textContent.includes('排在下一次运行'), String(waitingFiles))
  }
})

// no-balance walk: a NO_BALANCE entry offered 重试 (fails again) and no way to add credit.
test('entry detail: NO_BALANCE leads with 充值 (the top-up dialog), then the 交办 list, then 忽略; no 重试', async t => {
  const failed = baseEntry({ status: 'FAILED', did: null, needs: null, outputFile: null, failure: { code: 'NO_BALANCE', message: '余额不足，这次没有运行。充值后在交办列表里恢复。' }, pausedAssignment: true, canRetry: true, cost: { state: 'NONE' } })
  const topUps = [], opened = []
  const host = document.createElement('div'); document.body.append(host)
  const app = Vue.createApp({ render: () => Vue.h(Detail(entryDeps({ getAssignmentEntry: async () => failed, decideAssignmentEntry: async () => ({}), retryAssignmentEntry: async () => { throw new Error('no retry') } }, fakeUni(), { requireRecharge: () => topUps.push(1) })), { notice, canOpenAssignments: true, onOpenAssignments: id => opened.push(id) }) })
  app.config.globalProperties.$t = $t
  app.mount(host); t.after(() => { app.unmount(); host.remove() })
  await tick()
  const buttons = [...host.querySelectorAll('.aed-footer button')]
  assert.deepEqual(buttons.map(b => b.textContent.trim()), ['充值', '打开交办列表', '忽略'])
  assert.ok(buttons[0].classList.contains('primary') && !buttons[1].classList.contains('primary'))
  buttons[0].click(); await tick()
  assert.deepEqual(topUps, [1])
  buttons[1].click(); await tick()
  assert.deepEqual(opened, [3])
})

test('list: a row paused for no balance offers 充值 inline; others do not', async t => {
  const topUps = []
  const rows = [row({ id: 1, state: 'PAUSED', pausedReason: 'NO_BALANCE' }), row({ id: 2, state: 'PAUSED', pausedReason: 'USER' })]
  const f = mount(t, Panel(panelDeps({ listAssignments: async () => rows, updateAssignment: async () => ({}), deleteAssignment: async () => ({}) }, fakeUni(), { requireRecharge: () => topUps.push(1) })), { projectId: '3' })
  await tick()
  const rowEls = [...f.host.querySelectorAll('.as-row')]
  const topUpBtn = rowEls[0].querySelector('.as-topup-btn')
  assert.ok(topUpBtn, 'NO_BALANCE row shows 充值 action')
  assert.equal(rowEls[1].querySelector('.as-topup-btn'), null, 'USER-paused row does not show 充值')
  topUpBtn.click(); await tick()
  assert.deepEqual(topUps, [1])
})

// 复审 15 F15-2: an instruction that kept failing was paused with ERROR. The entry leads to the list (no 重试, the
// backend sends canRetry false), says in plain words what happened without a second paused note; the row reads
// 「已暂停：出了问题，可以恢复再试」 and 恢复 sends state ACTIVE like any other pause.
test('ERROR: the entry offers 打开交办列表 then 忽略, no 重试 and no repeated paused note', async t => {
  const failed = baseEntry({ status: 'FAILED', did: null, needs: null, outputFile: null, failure: { code: 'ERROR', message: '这条交办出了问题，已经暂停。可以在“交办”列表里恢复；如果再次暂停，请把这条回报反馈给我们。' }, pausedAssignment: true, canRetry: false, cost: { state: 'NONE', cents: 0, currency: 'USD' } })
  const f = mount(t, Detail(entryDeps({ getAssignmentEntry: async () => failed, decideAssignmentEntry: async () => ({}), retryAssignmentEntry: async () => { throw new Error('should not retry') } }, fakeUni())), { notice, canOpenAssignments: true })
  await tick()
  assert.deepEqual([...f.host.querySelectorAll('.aed-footer button')].map(b => b.textContent.trim()), ['打开交办列表', '忽略'])
  assert.equal(f.host.querySelector('.aed-note'), null)
  assert.ok(f.host.textContent.includes('这条交办出了问题，已经暂停。'), f.host.textContent)
  const none = mount(t, Detail(entryDeps({ getAssignmentEntry: async () => failed, decideAssignmentEntry: async () => ({}), retryAssignmentEntry: async () => ({}) }, fakeUni())), { notice, canOpenAssignments: false })
  await tick()
  assert.deepEqual([...none.host.querySelectorAll('.aed-footer button')].map(b => b.textContent.trim()), ['忽略'], 'no list to open: only 忽略, still no 重试')
})

test('ERROR: the paused row reads 出了问题 and 恢复 sends state ACTIVE', async t => {
  const sent = []
  const api = { listAssignments: async () => [row({ state: 'PAUSED', pausedReason: 'ERROR' })], updateAssignment: async (id, patch) => { sent.push([id, patch]); return row({ ...patch, pausedReason: null }) }, deleteAssignment: async () => ({}) }
  const f = mount(t, Panel(panelDeps(api, fakeUni())), { projectId: '3' })
  await tick()
  assert.equal(f.host.querySelector('.as-chip').getAttribute('title'), '已暂停：出了问题，可以恢复再试')
  assert.equal(f.host.querySelector('.as-toggle').textContent.trim(), '恢复')
  f.host.querySelector('.as-toggle').click(); await tick()
  assert.deepEqual(sent[0], [5, { state: 'ACTIVE' }])
})

// Spend guard level 1: the run stopped reading at its per-run limit; the entry says so in one quiet line.
test('entry detail: a run that stopped reading at its spending limit says so in one quiet line', async t => {
  const f = mount(t, Detail(entryDeps({ getAssignmentEntry: async () => baseEntry({ stoppedReadingAtLimit: true }), decideAssignmentEntry: async () => ({}), retryAssignmentEntry: async () => ({}) }, fakeUni())), { notice })
  await tick()
  assert.equal(f.host.querySelector('.aed-stopped-reading').textContent.trim(), '这次运行到了单次花费上限，没有读完全部文件。')
  const g = mount(t, Detail(entryDeps({ getAssignmentEntry: async () => baseEntry(), decideAssignmentEntry: async () => ({}), retryAssignmentEntry: async () => ({}) }, fakeUni())), { notice })
  await tick()
  assert.equal(g.host.querySelector('.aed-stopped-reading'), null)
  // The round limit and a stopped file-by-file review each say what really happened, not the spending limit
  for (const [reason, line] of [['ROUNDS', '这次运行步数已到上限，没有读完全部文件。'], ['REVIEW', '这次逐份核查到了单次花费上限，有些文件没有核查。'],
    ['SPEND', '这次运行到了单次花费上限，没有读完全部文件。']]) {
    const h = mount(t, Detail(entryDeps({ getAssignmentEntry: async () => baseEntry({ stoppedReadingAtLimit: true, stoppedReadingReason: reason }), decideAssignmentEntry: async () => ({}), retryAssignmentEntry: async () => ({}) }, fakeUni())), { notice })
    await tick()
    assert.equal(h.host.querySelector('.aed-stopped-reading').textContent.trim(), line, reason)
  }
})

test('entry detail: a run finished by the backup model names that model', async t => {
  const f = mount(t, Detail(entryDeps({ getAssignmentEntry: async () => baseEntry({ answeredModel: 'Kimi K3' }), decideAssignmentEntry: async () => ({}), retryAssignmentEntry: async () => ({}) }, fakeUni())), { notice })
  await tick()
  assert.equal(f.host.querySelector('.aed-answered-model').textContent.trim(), '由 Kimi K3 回答')
})

// 拍摄走查 s1 #22/#23: what 接受 and 忽略 do, in one quiet line under the two buttons; not on a failed entry.
test('entry detail: one quiet line under 接受 / 忽略 says neither changes the original files', async t => {
  const f = mount(t, Detail(entryDeps({ getAssignmentEntry: async () => baseEntry(), decideAssignmentEntry: async () => ({}), retryAssignmentEntry: async () => ({}) }, fakeUni())), { notice })
  await tick()
  assert.deepEqual([...f.host.querySelectorAll('.aed-footer button')].map(b => b.textContent.trim()), ['接受', '忽略'])
  const note = f.host.querySelector('.aed-decision-note').textContent.trim()
  assert.ok(note.includes('原文件未改动') && note.includes('AI 助手文件/交办'), note)
  const failed = baseEntry({ status: 'FAILED', did: null, needs: null, outputFile: null, failure: { code: 'TIMEOUT', message: '运行超时。' }, canRetry: true })
  const g = mount(t, Detail(entryDeps({ getAssignmentEntry: async () => failed, decideAssignmentEntry: async () => ({}), retryAssignmentEntry: async () => ({}) }, fakeUni())), { notice })
  await tick()
  assert.equal(g.host.querySelector('.aed-decision-note'), null)
})

// dev-board#2509 A: what the model wrote outside the document is the assistant's notes, shown in the entry under
// AI 助手说明 (never in the saved file); a long note starts collapsed and opens in place.
test('entry detail: the assistant\'s notes show under AI 助手说明, collapsed when long, expanding in place', async t => {
  const long = '注意：补充协议为加密扫描件，未能打开。\n第二行说明。\n第三行说明，核查范围不含附件三。'
  const f = mount(t, Detail(entryDeps({ getAssignmentEntry: async () => baseEntry({ remarks: long }), decideAssignmentEntry: async () => ({}), retryAssignmentEntry: async () => ({}) }, fakeUni())), { notice })
  await tick()
  const section = f.host.querySelector('.aed-remarks')
  assert.ok(section, 'the notes are shown')
  assert.equal(section.querySelector('.aed-remarks-label').textContent.trim(), 'AI 助手说明')
  const text = section.querySelector('.aed-remarks-text')
  assert.equal(text.textContent, long)
  assert.ok(text.classList.contains('is-clamped'))
  const toggle = section.querySelector('.aed-link')
  assert.equal(toggle.textContent.trim(), '展开')
  assert.equal(toggle.getAttribute('aria-expanded'), 'false')
  toggle.click(); await tick()
  assert.ok(!text.classList.contains('is-clamped'))
  assert.equal(toggle.textContent.trim(), '收起')
  const short = mount(t, Detail(entryDeps({ getAssignmentEntry: async () => baseEntry({ remarks: '一句短说明。' }), decideAssignmentEntry: async () => ({}), retryAssignmentEntry: async () => ({}) }, fakeUni())), { notice })
  await tick()
  assert.equal(short.host.querySelector('.aed-remarks .aed-link'), null, 'a short note needs no toggle')
  const none = mount(t, Detail(entryDeps({ getAssignmentEntry: async () => baseEntry({ remarks: null }), decideAssignmentEntry: async () => ({}), retryAssignmentEntry: async () => ({}) }, fakeUni())), { notice })
  await tick()
  assert.equal(none.host.querySelector('.aed-remarks'), null)
})

// 拍摄走查 F1: new files arrived and wait to settle; the row says so until the run starts, then 「正在运行」.
test('list: a row with new files waiting says so until the run starts, and keeps polling', async t => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  const uni = fakeUni()
  let rows = [row({ waitingFiles: { count: 1, names: ['被告答辩状.pdf'] } })]
  let calls = 0
  const f = mount(t, Panel(panelDeps({ listAssignments: async () => { calls++; return rows }, updateAssignment: async () => ({}), deleteAssignment: async () => ({}) }, uni)), { projectId: '3' })
  await tick()
  const meta = () => f.host.querySelector('.as-meta').textContent.replace(/\s+/g, ' ')
  assert.ok(meta().includes('有 1 份新文件，稍后开始'), meta())
  rows = [row({ waitingFiles: null, lastRun: { id: 9, status: 'QUEUED', finishedAt: null } })]
  const before = calls
  t.mock.timers.tick(4000); await tick()
  assert.equal(calls, before + 1, 'a waiting row keeps the list polling')
  assert.ok(meta().includes('正在运行') && !meta().includes('稍后开始'), meta())
  // a paused instruction does not say it is waiting
  rows = [row({ state: 'PAUSED', pausedReason: 'USER', waitingFiles: { count: 2, names: ['a.pdf', 'b.pdf'] } })]
  uni.handlers.get('awd:files-changed')({ projectId: '3' }); await tick()
  assert.ok(!meta().includes('稍后开始'), meta())
})

// 复审 F11-4: while the list covers the chat, the chat is inert (Tab cannot reach a hidden confirm button); focus moves
// into the list and comes back to the 交办 button on close.
test('list: the covered chat is inert while the list is open; focus moves in and comes back', async t => {
  const page = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
  const dock = page.match(/<view class="right-dock-body" v-show="rightPaneKey === 'ai'"([^>]*)>\s*<ChatInterface/)
  assert.ok(dock, 'the chat dock body is found')
  assert.match(dock[1], /:inert="showAssignmentsDrawer && assignmentsAvailable \? '' : null"/)
  assert.match(page, /v-if="showAssignmentsDrawer && assignmentsAvailable" class="ai-dropdown-panel is-sheet"/, 'same condition as the sheet')
  // Vue sets and lifts the attribute with the flag
  const box = document.createElement('div'); document.body.append(box)
  const open = Vue.ref(true)
  const host = Vue.createApp({ render: () => Vue.h('div', { class: 'dock', inert: open.value ? '' : null }) }); host.mount(box)
  assert.ok(box.querySelector('.dock').hasAttribute('inert'))
  open.value = false; await tick()
  assert.ok(!box.querySelector('.dock').hasAttribute('inert'))
  host.unmount(); box.remove()

  t.mock.timers.enable({ apis: ['setTimeout'] })
  const trigger = document.createElement('button'); document.body.append(trigger); trigger.focus()
  const el = document.createElement('div'); document.body.append(el)
  const app = Vue.createApp({ render: () => Vue.h(Panel(panelDeps({ listAssignments: async () => [row()], updateAssignment: async () => ({}), deleteAssignment: async () => ({}) }, fakeUni())), { projectId: '3' }) })
  app.config.globalProperties.$t = $t
  app.directive('awd-modal', {})
  app.mount(el); await tick()
  assert.ok(document.activeElement.classList.contains('as-panel'), 'focus is in the list')
  app.unmount(); t.mock.timers.tick(0)
  assert.equal(document.activeElement, trigger, 'focus is back on the button that opened it')
  el.remove(); trigger.remove()
})

// Walk L1: Tab from the open list lands on a control inside the list (each row's ⋯), never on the mask outside it.
test('list: Tab and Shift+Tab cycle through the list controls', async t => {
  const outside = document.createElement('div'); outside.className = 'dropdown-fixed-mask'; outside.tabIndex = -1; document.body.append(outside)
  t.after(() => outside.remove())
  const f = mount(t, Panel(panelDeps({ listAssignments: async () => [row(), row({ id: 6, title: '每周进展' })], updateAssignment: async () => ({}), deleteAssignment: async () => ({}) }, fakeUni())), { projectId: '3' })
  await tick()
  // header (返回对话) + each row (暂停, 编辑, 删除)
  const controls = [...f.host.querySelectorAll('button')]
  assert.equal(controls.length, 7)
  assert.ok(document.activeElement.classList.contains('as-panel'))
  const tab = shiftKey => { const e = new window.KeyboardEvent('keydown', { key: 'Tab', shiftKey, bubbles: true, cancelable: true }); window.dispatchEvent(e); return e }
  const first = tab(false)
  assert.ok(first.defaultPrevented, 'the browser and the modal focus guard do not move focus')
  assert.equal(document.activeElement, controls[0], 'Tab lands on the first header button')
  tab(false); assert.equal(document.activeElement, controls[1])
  for (let i = 0; i < controls.length - 1; i++) tab(false)
  assert.equal(document.activeElement, controls[0], 'wraps inside the list')
  tab(true); assert.equal(document.activeElement, controls[controls.length - 1], 'Shift+Tab goes backwards and wraps')
  assert.ok(f.host.contains(document.activeElement) && document.activeElement !== outside)
})

// Review F14-3: the entry detail says how many files of the batch could not be read (same number as the list summary).
test('entry: the detail says how many files of the batch could not be read', async t => {
  const f = mount(t, Detail(entryDeps({ getAssignmentEntry: async () => baseEntry({ unreadableFiles: 2 }), decideAssignmentEntry: async () => ({}), retryAssignmentEntry: async () => ({}) }, fakeUni())), { notice })
  await tick()
  assert.ok(f.host.textContent.includes('另有 2 份文件没能读取，没有处理，各有一条单独的回报'), f.host.textContent)
  const g = mount(t, Detail(entryDeps({ getAssignmentEntry: async () => baseEntry({ unreadableFiles: 0 }), decideAssignmentEntry: async () => ({}), retryAssignmentEntry: async () => ({}) }, fakeUni())), { notice })
  await tick()
  assert.ok(!g.host.textContent.includes('没能读取'))
})

// 实走 X1 (narrow-panel check): two lines and no separator dots at all, so no visual line can start or end with one at
// any width; the state (with its reason) flows on the state line instead of a line of its own.
// 复审 19 跟进 3：「新文件进入本项目时」不在词组中间断开。CJK 不按字断（keep-all），有空格的文字只在词与词之间断，
// 太长时才在词内断；状态标签本身也是一个整体，不拆半行。
test('list: the trigger label is never broken inside the phrase (keep-all on the state line items)', () => {
  const vue = readFileSync(new URL('../../src/components/assignments/AssignmentsPanel.vue', import.meta.url), 'utf8')
  const css = vue.slice(vue.indexOf('<style'))
  assert.match(css, /\.as-meta-run \.as-item \{[^}]*display: inline-block/)
  assert.match(css, /\.as-meta-run \.as-item \{[^}]*word-break: keep-all/)
  assert.match(css, /\.as-meta-run \.as-item \{[^}]*overflow-wrap: anywhere/)
  assert.match(css, /\.as-chip \{[^}]*display: inline-block/)
  assert.doesNotMatch(css, /margin-right|margin-left|padding-right|padding-left|text-align: (left|right)/, 'logical properties only (RTL)')
})

// 复审 19 跟进 5：暂停期间等着的文件，行上说有几份等恢复后再读
test('list: a paused row says how many files wait for the resume', async t => {
  const rows = [row({ id: 7, state: 'PAUSED', pausedReason: 'CAP_LOW', waitingFiles: { count: 2, names: ['第1号函.docx', '第2号函.docx'], keys: ['u1', 'u2'] } })]
  const f = mount(t, Panel(panelDeps({ listAssignments: async () => rows, updateAssignment: async () => ({}), deleteAssignment: async () => ({}) }, fakeUni())), { projectId: '3' })
  await tick()
  const line = f.host.querySelector('.as-meta-run').textContent
  assert.ok(line.includes('有 2 份文件等恢复后再读'), line)
  assert.ok(!line.includes('稍后开始'), 'a paused row does not say it starts shortly')
})

test('list: two lines per row with · separator between trigger and last-run, state leads the state line', async t => {
  const rows = [row({ waitingFiles: { count: 1, names: ['被告答辩状.pdf'] } }),
    row({ id: 6, state: 'PAUSED', pausedReason: 'CAP', lastRun: { id: 9, status: 'FAILED', finishedAt: null }, spentMonth: { cents: 12, currency: 'USD', unconfirmedRuns: 2 } })]
  const f = mount(t, Panel(panelDeps({ listAssignments: async () => rows, updateAssignment: async () => ({}), deleteAssignment: async () => ({}) }, fakeUni())), { projectId: '3' })
  await tick()
  for (const li of f.host.querySelectorAll('.as-row')) {
    const lines = [...li.querySelectorAll('.as-meta')]
    assert.equal(lines.length, 2, li.innerHTML)
    assert.ok(lines[0].classList.contains('as-meta-run') && lines[1].classList.contains('as-meta-cost'))
    assert.ok(lines[1].textContent.includes('本月已花') || lines[1].textContent.includes('本月已花约'), lines[1].textContent)
    assert.ok(lines[0].querySelector('.as-sep'), 'trigger and last-run have a · separator: ' + li.textContent)
  }
  const paused = f.host.querySelectorAll('.as-row')[1].querySelector('.as-meta-run')
  assert.equal(paused.firstElementChild.className, 'as-chip', 'the state leads the state line')
  assert.ok(paused.textContent.includes('已暂停：本月上限已到') && paused.textContent.includes('上次没有完成'))
  assert.equal(f.host.querySelectorAll('.as-sep').length, 2)
  // 复审 17 跟进：列表宽 ≤300px 时状态行只写短状态，原因留在悬停提示里
  const chip = paused.querySelector('.as-chip')
  assert.equal(chip.getAttribute('title'), '已暂停：本月上限已到')
  assert.equal(chip.querySelector('.as-chip-long').textContent, '已暂停：本月上限已到')
  assert.equal(chip.querySelector('.as-chip-short').textContent, '已暂停')
  const css = readFileSync(new URL('../../src/components/assignments/AssignmentsPanel.vue', import.meta.url), 'utf8')
  assert.match(css, /\.as-list \{[^}]*container-type: inline-size/)
  assert.match(css, /@container \(max-width: 300px\) \{\s*\.as-chip-long \{ display: none; \}\s*\.as-chip-short \{ display: inline; \}/)
})

// Round 1 (s1 #12, #13 c): 「上次 …」 is a link to that run's entry; a run still going has no entry yet.
test('list: 上次 … links to the finished run\'s entry (lastRun.entryId, else lastRun.id); a running run is plain text', async t => {
  const rows = [row({ id: 1, lastRun: { id: 12, status: 'SUCCEEDED', finishedAt: '2026-12-18T10:00:00Z' } }),
    row({ id: 2, lastRun: { id: 13, entryId: 99, status: 'FAILED', finishedAt: '2026-12-18T10:00:00Z' } }),
    row({ id: 3, lastRun: { id: 14, status: 'RUNNING' } })]
  const opened = []
  const host = document.createElement('div'); document.body.append(host)
  const app = Vue.createApp({ render: () => Vue.h(Panel(panelDeps({ listAssignments: async () => rows, updateAssignment: async () => ({}), deleteAssignment: async () => ({}) }, fakeUni())), { projectId: '3', onOpenEntry: id => opened.push(id) }) })
  app.config.globalProperties.$t = $t
  app.mount(host); t.after(() => { app.unmount(); host.remove() })
  await tick()
  const links = [...host.querySelectorAll('.as-link')]
  assert.equal(links.length, 2)
  assert.ok(links[0].textContent.includes('上次'))
  links[0].click(); links[1].click()
  assert.deepEqual(opened, ['12', '99'])
  assert.ok(host.querySelectorAll('.as-row')[2].textContent.includes('正在运行'))
})

// Round 2: Edit and Delete are visible directly inside each row's action bar without covering row text.
test('list: row action bar exposes pause, edit, and delete directly without covering text', async t => {
  const f = mount(t, Panel(panelDeps({ listAssignments: async () => [row()], updateAssignment: async () => ({}), deleteAssignment: async () => ({}) }, fakeUni())), { projectId: '3' })
  await tick()
  const actions = [...f.host.querySelectorAll('.as-row-actions button')].map(b => b.textContent.trim())
  assert.deepEqual(actions, ['暂停', '编辑', '删除'])
})
