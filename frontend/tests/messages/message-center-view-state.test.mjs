// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// The workbench renders the 消息中心 tab in a v-else-if chain, so switching to another tab in the same pane unmounts
// MessageCenterPane. Coming back must show the same tab, filter, search and selected entry (F2: the lawyer opened the
// draft of a 交办 entry, came back and had to find the entry again before 接受).
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { normalizeMessageTarget } from '../../src/utils/messageTargets.js'
import { mentionsAssistant } from '../../src/utils/assistantMention.js'
import { isFailedAssignmentNotice, assignmentTriggerLabel } from '../../src/utils/assignmentNotice.js'
import zh from '../../src/locales/zh-CN/messageCenter.js'
const require = createRequire(import.meta.url)
const { JSDOM } = require('jsdom'), { parse } = require('@vue/compiler-sfc')
const dom = new JSDOM('<!doctype html><body></body>', { url: 'http://localhost' })
for (const key of ['window', 'document', 'Document', 'Element', 'Node', 'HTMLElement', 'SVGElement']) globalThis[key] = dom.window[key]
const Vue = require('vue/dist/vue.cjs.js')
const source = parse(readFileSync(new URL('../../src/components/messages/MessageCenterPane.vue', import.meta.url), 'utf8')).descriptor
const script = source.script.content.replace(/^import .*$/gm, '').replace('export default', 'return')
const tick = async () => { await new Promise(resolve => setImmediate(resolve)); await Vue.nextTick() }
const entry = (id, title, extra = {}) => ({ id, sourceId: 'assignment', title, body: '已出初稿', sourceName: '交办', actionState: 'pending', projectName: '测试案卷', target: { kind: 'assignment', projectId: 3, recordId: 41 }, ...extra })

async function mountHost(t, notices) {
  let identity = 'account-one', projects = [{ key: 'cloud:42', name: '测试案卷' }]; const events = new Map(), calls = []
  const request = async (action, params) => {
    calls.push({ action, params })
    if (action === 'list') return { conversations: [], notifications: structuredClone(notices), counts: { pending: notices.length }, projects: structuredClone(projects) }
    if (action === 'read') return {}
    if (params.action === 'self') return { id: 7 }
    if (params.action === 'agentScopes') return { agents: [] }
    throw new Error(`unhandled ${action}`)
  }
  const uni = { $on(name, callback) { events.set(name, callback) }, $off(name) { events.delete(name) }, $emit() {} }
  const options = new Function('MessageConversationPane', 'messageCenterRequest', 'messageCenterIdentity', 'normalizeMessageTarget', 'requireAccount', 'ACCOUNT_CHANGED_EVENT', 'uni', 'mentionsAssistant', 'AssignmentEntryDetail', 'isFailedAssignmentNotice', 'assignmentTriggerLabel', script)({ template: '<div />' }, request, () => identity, normalizeMessageTarget, async () => false, 'account-changed', uni, mentionsAssistant, { props: ['notice', 'opening', 'canOpenAssignments'], template: '<div class="aed-stub">{{ notice.title }}</div>' }, isFailedAssignmentNotice, assignmentTriggerLabel)
  const Pane = { ...options, template: source.template.content }
  // The host owns the tab object, like leftFiles in project-overview.vue; another tab in the pane unmounts the center.
  const host = Vue.reactive({ active: 'message-center', tab: { id: 'message-center', tabType: 'message-center', messageFocus: '', noticeFocus: '' } })
  let vm; const el = document.createElement('div'); document.body.append(el)
  const app = Vue.createApp({ render: () => host.active === 'message-center'
    ? Vue.h(Pane, { key: 'center', viewState: host.tab, initialConversationId: host.tab.messageFocus || '', initialNoticeId: host.tab.noticeFocus || '', openTarget: async () => true, ref: value => { vm = value } })
    : Vue.h('div', { class: 'draft-editor' }, 'draft') })
  app.config.globalProperties.$t = key => zh[key.split('.').at(-1)] || key
  app.mount(el); t.after(() => { app.unmount(); el.remove() }); await tick(); clearInterval(vm._poll)
  const leaveAndReturn = async (between) => {
    host.active = 'draft.docx'; await tick(); assert.equal(el.querySelector('.message-center'), null, 'other tab unmounts the center')
    if (between) await between()
    host.active = 'message-center'; await tick(); clearInterval(vm._poll); await tick()
  }
  return { el, host, get vm() { return vm }, calls, leaveAndReturn, switchAccount() { identity = 'account-two' }, setProjects(list) { projects = list } }
}

async function pickPendingEntry(f) {
  f.el.querySelectorAll('[role=tab]')[2].click(); await tick()
  const select = f.el.querySelector('.project-filter select'); select.value = 'cloud:42'; select.dispatchEvent(new dom.window.Event('change', { bubbles: true })); await tick()
  const search = f.el.querySelector('.center-search'); search.value = '延期'; search.dispatchEvent(new dom.window.Event('input', { bubbles: true })); await tick()
  f.el.querySelector('.inbox-row').click(); await tick()
  assert.equal(f.el.querySelector('.aed-stub').textContent, '延期举证申请')
}

test('F2: leaving the 消息中心 tab for the draft and coming back keeps 待处理, filter, search and the selected entry', async t => {
  const f = await mountHost(t, [entry('local:assignment:43', '延期举证申请'), entry('local:assignment:44', '答辩状摘要')])
  await pickPendingEntry(f)
  await f.leaveAndReturn()
  assert.equal(f.vm.category, 'pending')
  assert.equal(f.el.querySelector('[role=tab][aria-selected=true]').textContent.trim().startsWith(zh.pending), true)
  assert.equal(f.el.querySelector('.project-filter select').value, 'cloud:42')
  assert.equal(f.el.querySelector('.center-search').value, '延期')
  assert.equal(f.el.querySelector('.aed-stub')?.textContent, '延期举证申请', 'the entry detail is shown again, not 「选择一条消息继续」')
  assert.equal(f.el.querySelector('.center-placeholder'), null)
  assert.equal(f.calls.filter(c => c.action === 'list').at(-1).params.projectKey, 'cloud:42', 'the restored filter is what the list asks for')
})

test('F2: a notice focused later (toast) still overrides the kept selection', async t => {
  const f = await mountHost(t, [entry('local:assignment:43', '延期举证申请'), entry('local:assignment:44', '答辩状摘要', { actionState: 'done' })])
  await pickPendingEntry(f)
  // openMessageCenterTab on an existing tab: clear, then set the focus on the next tick, then activate.
  await f.leaveAndReturn(async () => { f.host.tab.noticeFocus = ''; await Vue.nextTick(); f.host.tab.noticeFocus = 'local:assignment:44' })
  assert.equal(f.vm.selection, 'local:assignment:44'); assert.equal(f.vm.category, 'notifications')
  assert.equal(f.el.querySelector('.aed-stub')?.textContent, '答辩状摘要')
  // Leaving and returning again keeps the toast's notice rather than replaying an older focus.
  f.vm.changeCategory('pending'); await tick(); f.el.querySelector('.inbox-row').click(); await tick()
  await f.leaveAndReturn()
  assert.equal(f.vm.selection, 'local:assignment:43'); assert.equal(f.vm.category, 'pending')
})

test('F2: a closed and reopened tab, or a different account, starts fresh', async t => {
  const f = await mountHost(t, [entry('local:assignment:43', '延期举证申请')])
  await pickPendingEntry(f)
  await f.leaveAndReturn(async () => { f.switchAccount() })
  assert.equal(f.vm.category, 'conversations'); assert.equal(f.vm.selection, ''); assert.equal(f.vm.projectKey, ''); assert.equal(f.vm.search, '')
  await pickPendingEntry(f)
  await f.leaveAndReturn(async () => { f.host.tab = { id: 'message-center', tabType: 'message-center', messageFocus: '', noticeFocus: '' } })
  assert.equal(f.vm.category, 'conversations'); assert.equal(f.vm.selection, ''); assert.ok(f.el.querySelector('.center-placeholder'))
})

// F11-3: the kept matter filter points at a matter that is gone by the time the lawyer comes back: back to all matters.
test('a kept matter filter whose matter is gone is reset to all matters', async t => {
  const f = await mountHost(t, [entry('local:assignment:43', '延期举证申请')])
  await pickPendingEntry(f)
  assert.equal(f.vm.projectKey, 'cloud:42')
  await f.leaveAndReturn(async () => f.setProjects([]))
  assert.equal(f.vm.projectKey, '', 'the filter goes back to all matters')
  assert.equal(f.el.querySelector('.project-filter select').value, '')
  const last = f.calls.filter(call => call.action === 'list').at(-1)
  assert.equal(last.params.projectKey, undefined, 'the list is read again without the gone matter')
  // a matter that is still there stays selected
  const g = await mountHost(t, [entry('local:assignment:44', '延期举证申请')])
  await pickPendingEntry(g)
  await g.leaveAndReturn()
  assert.equal(g.vm.projectKey, 'cloud:42')
})
