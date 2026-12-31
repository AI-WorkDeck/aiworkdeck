// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Round-2 standing-assignment P0/P1 fix regressions (dev-board#2509, item 342).
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import '../_lib/our-offers.mjs'
import { createRequire } from 'node:module'
import * as format from '../../src/utils/assignmentFormat.js'
import * as notice from '../../src/utils/assignmentNotice.js'
import * as useInDoc from '../../src/utils/useInDocumentVisibility.js'
import { normalizeAskUserEvent } from '../../src/utils/askUserAnswer.mjs'
import chat from '../../src/locales/zh-CN/chat.js'
import zh from '../../src/locales/zh-CN/assignments.js'
import en from '../../src/locales/en-US/assignments.js'
import common from '../../src/locales/zh-CN/common.js'
import messageCenter from '../../src/locales/zh-CN/messageCenter.js'
import errors from '../../src/locales/zh-CN/errors.js'

const require = createRequire(import.meta.url)
const { JSDOM } = require('jsdom')
const { parse, compileScript } = require('@vue/compiler-sfc')
const dom = new JSDOM('<!doctype html><body></body>', { url: 'http://localhost' })
for (const key of ['window', 'document', 'Document', 'Element', 'Node', 'HTMLElement', 'SVGElement']) globalThis[key] = dom.window[key]
const Vue = require('vue/dist/vue.cjs.js')

const read = rel => readFileSync(new URL('../../src/' + rel, import.meta.url), 'utf8')
const tick = async () => { for (let i = 0; i < 3; i++) { await new Promise(r => setImmediate(r)); await Vue.nextTick() } }
const TABLES = { assignments: zh, common, messageCenter, errors }
const $t = (key, params = {}) => {
  const [ns, ...path] = key.split('.')
  let value = TABLES[ns]
  for (const part of path) value = value?.[part]
  if (typeof value !== 'string') return key
  return value.replace(/\{(\w+)\}/g, (_, name) => String(params[name] ?? ''))
}

test('Defect 1: messageCenterTab exposes persistent assignmentsActivity across waiting -> running -> done with zero gap', async t => {
  try { t.mock.timers.enable({ apis: ['setTimeout', 'setInterval', 'Date'], now: Date.now() }) } catch (_) {}
  const src = read('pages/project-overview/messageCenterTab.js')
    .replace(/^import .*$/gm, '').replace('export const messageCenterTabMethods =', 'return')
  const listeners = new Map(), toasts = []
  const uni = { $on: (e, f) => listeners.set(e, f), $off: e => listeners.delete(e), $emit() {} }
  const documentMock = { hidden: false, addEventListener() {}, removeEventListener() {} }
  const lists = [
    [{ id: 5, title: '新文件摘要与风险清单', state: 'ACTIVE', trigger: { type: 'NEW_FILE' }, lastRun: null, waitingFiles: { count: 1, names: ['被告答辩状（虚构）.docx'], keys: ['u1'] } }],
    [{ id: 5, title: '新文件摘要与风险清单', state: 'ACTIVE', trigger: { type: 'NEW_FILE' }, waitingFiles: null, lastRun: { id: 9, status: 'RUNNING', triggerLabel: '被告答辩状（虚构）.docx', startedAt: new Date().toISOString() } }],
    [{ id: 5, title: '新文件摘要与风险清单', state: 'ACTIVE', trigger: { type: 'NEW_FILE' }, waitingFiles: null, lastRun: { id: 9, status: 'SUCCEEDED', decision: 'PENDING', finishedAt: new Date().toISOString() } }],
  ]
  let idx = 0
  const names = ['messageCenterRequest', 'messageCenterIdentity', 'document', 'uni', 'ACCOUNT_CHANGED_EVENT', 'messageBadgeCount',
    'listAssignments', 'takeNewAssignmentNotices', 'isFailedAssignmentNotice', 'showActionToast', 'isUnreadableAssignmentNotice', 'assignmentTriggerLabel',
    'dismissActionToasts']
  const methods = new Function(...names, src)(
    async () => ({ notifications: [], unreadMessages: 0, unreadNotifications: 0, pending: 0 }),
    () => 'id', documentMock, uni, 'account-changed', notice.messageBadgeCount,
    async () => lists[Math.min(idx++, lists.length - 1)],
    notice.takeNewAssignmentNotices, notice.isFailedAssignmentNotice, o => toasts.push(o),
    notice.isUnreadableAssignmentNotice, notice.assignmentTriggerLabel, () => {}
  )
  const vm = { projectId: 3, hasNamedProject: true, assignmentsAvailable: true, assignmentsRunning: false, assignmentsWaiting: null, assignmentsActivity: null, messageCenterUnread: null, $t, $refs: {}, isActiveOverviewInstance: () => true }
  for (const [k, v] of Object.entries(methods)) vm[k] = v.bind(vm)
  vm.startMessageCenterBadge()
  t.after(() => vm.stopMessageCenterBadge())
  await tick()
  assert.ok(vm.assignmentsActivity, 'waiting phase produces persistent assignmentsActivity')
  assert.equal(vm.assignmentsActivity.phase, 'waiting')
  assert.equal(vm.assignmentsActivity.target, '被告答辩状（虚构）.docx')
  t.mock.timers.tick(4000); await tick()
  assert.ok(vm.assignmentsActivity, 'running phase keeps persistent assignmentsActivity')
  assert.equal(vm.assignmentsActivity.phase, 'running')
  assert.equal(vm.assignmentsActivity.target, '被告答辩状（虚构）.docx')
  assert.equal(vm.assignmentsActivity.title, '新文件摘要与风险清单')
  t.mock.timers.tick(5000); await tick()
  assert.equal(vm.assignmentsActivity, null, 'clears once run finishes')

  const chatSrc = read('components/ChatInterface.vue')
  assert.match(chatSrc, /assign-activity-strip/, 'ChatInterface renders a persistent inline running strip')
})

test('Defect 2: AssignmentsPanel has single back-to-chat button and empty-state CTA', async t => {
  const sfc = parse(read('components/assignments/AssignmentsPanel.vue')).descriptor
  const script = sfc.script.content.replace(/^import .*$/gm, '').replace('export default', 'return')
  const Empty = { props: ['title', 'hint', 'actionLabel'], emits: ['action'], template: '<div class="empty-stub">{{ title }}</div>' }
  const names = ['AwdEmptyState', 'listAssignments', 'updateAssignment', 'deleteAssignment', 'triggerSentence', 'lastRunText', 'monthSpendText', 'matterMonthSpendText', 'stateLabel', 'capFromInput', 'capToInput', 'showDialog', 'errorText', 'setGlobalOverlay', 'getAppLanguage', 'uni', 'requireRecharge']
  const deps = { AwdEmptyState: Empty, ...format, errorText: (_, f) => f, setGlobalOverlay: () => {}, getAppLanguage: () => 'zh-CN', showDialog: async () => ({ confirm: true }), requireRecharge: () => {}, uni: { $on() {}, $off() {}, $emit() {}, showToast() {} }, listAssignments: async () => [], updateAssignment: async () => ({}), deleteAssignment: async () => ({}) }
  const Comp = { ...new Function(...names, script)(...names.map(n => deps[n])), template: sfc.template.content }
  const host = document.createElement('div'); document.body.append(host)
  let closed = 0, started = 0
  const app = Vue.createApp({ render: () => Vue.h(Comp, { projectId: '3', onClose: () => { closed++ }, onStartInChat: () => { started++ } }) })
  app.config.globalProperties.$t = $t
  app.directive('awd-modal', {})
  app.mount(host)
  t.after(() => { app.unmount(); host.remove(); document.body.innerHTML = '' })
  await tick()

  const backBtn = host.querySelector('.as-back-btn')
  const emptyCta = host.querySelector('.as-empty-cta')
  assert.ok(backBtn, 'must render unmistakable back-to-chat button')
  assert.equal(host.querySelector('.as-close-btn'), null, 'Round-4 Bug #10: single exit control in sub-view header')
  assert.ok(emptyCta, 'must render primary CTA in empty state')
  backBtn.click(); await tick()
  assert.equal(closed, 1)
  emptyCta.click(); await tick()
  assert.equal(started, 1)
})

test('Defect 3: confirmation card uses real action buttons (not radios), locks on answer, and routes to deterministic endpoint', () => {
  const qCardSrc = read('components/AgentMessage/QuestionCard.vue')
  assert.match(qCardSrc, /q-confirm-actions/, 'confirmation cards render dedicated horizontal action buttons')
  assert.match(qCardSrc, /q-action-btn/, 'confirmation choices styled as real action buttons, not radio circles')
  assert.match(qCardSrc, /q-confirm-locked/, 'answered confirmation cards lock cleanly without live buttons')

  const ev = normalizeAskUserEvent({ v: 1, id: 'ask-1', header: '交办', question: '测试', options: [{ label: '确认' }, { label: '取消' }], allowOther: false, confirmKind: 'assignment' })
  assert.equal(ev.confirmKind, 'assignment')

  const apiSrc = read('services/assignments.js')
  assert.match(apiSrc, /confirmAssignmentCard/, 'services/assignments.js exports deterministic confirmAssignmentCard API')
  const chatSrc = read('components/ChatInterface.vue')
  assert.match(chatSrc, /confirmAssignmentCard/, 'ChatInterface invokes confirmAssignmentCard directly instead of second LLM turn')
})

test('Defect 4: MessageCenterPane prevents clipping, AssignmentEntryDetail wraps filename, and decisionNote reassures originals stay untouched', () => {
  const paneSrc = read('components/messages/MessageCenterPane.vue')
  assert.match(paneSrc, /grid-template-rows:\s*minmax\(0,\s*1fr\)/, '.center-body constrains grid row height so .notice-detail scrolls instead of clipping')
  const detailSrc = read('components/messages/AssignmentEntryDetail.vue')
  assert.match(detailSrc, /\.aed-file-name\s*\{[^}]*display:\s*flex[^}]*white-space:\s*nowrap/, '.aed-file-name keeps the draft pill on one clean line with tail preserved (Round-8 P1 #2b)')
  assert.match(detailSrc, /\.aed-file-stem\s*\{[^}]*text-overflow:\s*ellipsis/, '.aed-file-stem cleanly ellipsizes extreme lengths while preserving the tail')
  assert.match(zh.entry.decisionNote, /原文件未改动.*AI 助手文件\/交办/, 'decisionNote concisely reassures original files are untouched')
  assert.match(en.entry.decisionNote, /Original files are untouched/i, 'EN decisionNote concisely reassures original files are untouched')
})

test('Defect 5: AccountEntry renders dedicated visible Message Center button even when signed in', () => {
  const src = read('components/account/AccountEntry.vue')
  assert.match(src, /header-messages-btn/, 'AccountEntry exposes a dedicated top-bar Message Center button')
  const btnTag = src.slice(src.lastIndexOf('<view', src.indexOf('header-messages-btn')), src.indexOf('>', src.indexOf('header-messages-btn')) + 1)
  assert.match(btnTag, /v-if="!clientView && !rail"/, 'dedicated Message Center button must be gated only by !clientView, not !signedIn')
  // 「事务所」里这一份放在窄图标栏，铃铛由图标栏自己出，同样不看登没登录
  const items = read('pages/project-overview/firmLayout.js').match(/firmRailItems\(\) \{[\s\S]*?\n  \},/)[0]
  assert.match(items, /messages/)
  assert.doesNotMatch(items, /signedIn/)
})

test('Defect 6: completion toast names source file + summary subtitle and prevents mid-word Chinese wrap', async t => {
  const toastSrc = read('components/AwdToastHost.vue')
  assert.match(toastSrc, /word-break:\s*keep-all/, 'toast prevents mid-word CJK line breaks like 风 / 险清单')
  assert.match(toastSrc, /awd-toast__subtitle/, 'toast supports clean two-line subtitle')

  const src = read('pages/project-overview/messageCenterTab.js')
    .replace(/^import .*$/gm, '').replace('export const messageCenterTabMethods =', 'return')
  const toasts = []
  const names = ['messageCenterRequest', 'messageCenterIdentity', 'document', 'uni', 'ACCOUNT_CHANGED_EVENT', 'messageBadgeCount',
    'listAssignments', 'takeNewAssignmentNotices', 'isFailedAssignmentNotice', 'showActionToast', 'isUnreadableAssignmentNotice', 'assignmentTriggerLabel',
    'dismissActionToasts']
  const methods = new Function(...names, src)(
    async () => ({}), () => 'id', { hidden: false, addEventListener() {}, removeEventListener() {} },
    { $on() {}, $off() {}, $emit() {} }, 'account-changed', notice.messageBadgeCount,
    async () => [], notice.takeNewAssignmentNotices, notice.isFailedAssignmentNotice, o => toasts.push(o),
    notice.isUnreadableAssignmentNotice, notice.assignmentTriggerLabel, () => {}
  )
  const vm = { $t }
  for (const [k, v] of Object.entries(methods)) vm[k] = v.bind(vm)
  vm.announceAssignmentEntry({
    id: 'local:assignment:12',
    sourceId: 'assignment',
    kind: 'ASSIGNMENT_REPORT',
    title: '被告答辩状摘要与风险清单',
    target: { projectId: 3, recordId: '12', triggerLabel: '被告答辩状（虚构）.docx' },
  })
  assert.equal(toasts.length, 1)
  assert.ok(toasts[0].title.includes('被告答辩状（虚构）.docx'), `toast line 1 should name incoming file, got: ${toasts[0].title}`)
  assert.ok(toasts[0].subtitle && toasts[0].subtitle.includes('被告答辩状摘要与风险清单'), `toast line 2 should show summary, got: ${toasts[0].subtitle}`)
})

test('Defect 7: active badge, last-run outcome, visible edit/delete actions, and matter-level monthly spend header', () => {
  const NOW = new Date(2026, 11, 19, 22, 5)
  const tZh = (key, params = {}) => {
    let v = zh
    for (const part of key.replace(/^assignments\./, '').split('.')) v = v?.[part]
    return typeof v === 'string' ? v.replace(/\{(\w+)\}/g, (_, n) => String(params[n] ?? '')) : key
  }
  assert.equal(format.stateLabel({ state: 'ACTIVE', pausedReason: null }, tZh), '启用中')
  assert.equal(
    format.lastRunText({ status: 'SUCCEEDED', decision: 'PENDING', finishedAt: new Date(2026, 11, 19, 22, 0).toISOString() }, tZh, 'zh-CN', NOW).text,
    '上次 今天 22:00 · 已完成'
  )
  assert.equal(
    format.lastRunText({ status: 'SUCCEEDED', decision: 'ACCEPTED', finishedAt: new Date(2026, 11, 19, 22, 0).toISOString() }, tZh, 'zh-CN', NOW).text,
    '上次 今天 22:00 · 已接受'
  )
  assert.equal(
    format.matterMonthSpendText([
      { capCurrency: 'USD', spentMonth: { cents: 4, currency: 'USD', pending: false, estimate: false } },
    ], tZh),
    '本月交办花费 $0.04'
  )
  const panelSrc = read('components/assignments/AssignmentsPanel.vue')
  assert.match(panelSrc, /as-matter-spend/, 'AssignmentsPanel renders matter-level monthly spend summary header')
  assert.match(panelSrc, /as-row-actions/, 'AssignmentsPanel renders directly discoverable Edit/Delete actions')
})

test('Defect 8: suppresses irrelevant buttons on confirmation replies and filters active conversation from historyBadge', () => {
  assert.equal(typeof useInDoc.isAssignmentConfirmationReply, 'function')
  const confirmBubble = {
    role: 'ASSISTANT',
    isStreaming: false,
    content: '交办已设好：以后每有新文件进入本项目，我先出摘要和风险清单，存成新文件，并在消息中心提醒你。可在上方的交办列表里暂停、修改或删除。',
  }
  assert.equal(useInDoc.isAssignmentConfirmationReply(confirmBubble), true)
  assert.equal(useInDoc.shouldShowUseInDocument(confirmBubble), false)
  // dev-board#2588: 回话点名交给了哪个助理；以「好，已交给」开头的长回答不算回执
  for (const content of ['好，已交给我的助理：新文件摘要。', 'Okay, Zhou will take care of it: New file summary.']) assert.equal(useInDoc.isAssignmentConfirmationReply({ content }), true, content)
  assert.equal(useInDoc.isAssignmentConfirmationReply({ content: '好，已交给法院的材料有三份：\n1. 起诉状\n2. 证据目录' }), false)

  const rootSrc = read('components/AgentMessage/RootBubble.vue')
  assert.match(rootSrc, /isAssignmentConfirmationReply/, 'RootBubble suppresses save-vault/regenerate on assignment confirmation replies')

  const overviewSrc = read('pages/project-overview/project-overview.vue')
  const idx = overviewSrc.indexOf('historyBadge()')
  const body = overviewSrc.slice(idx, idx + 650)
  assert.match(body, /conversationId\s*!==\s*(?:activeId|this\.currentConversationId)/, 'historyBadge excludes active conversation for attention and unread states too')
})

test('Defect 9: ChatInterface header separates title row from utility bar so title is never crushed to 5 chars', () => {
  const chatSrc = read('components/ChatInterface.vue')
  assert.match(chatSrc, /chat-header-title-row/, 'ChatInterface header has a dedicated title row')
  assert.match(chatSrc, /chat-header-tools-row/, 'ChatInterface header has a dedicated utility row')
  assert.match(chatSrc, /assignments\.header\.tooltip/, '交办 button uses a descriptive tooltip')
})

test('SF-1 (frontend): ALREADY_HANDLED clears speculative answer instead of stamping confirmed/cancelled', () => {
  const chatSrc = read('components/ChatInterface.vue')
  const start = chatSrc.indexOf('const res = await confirmAssignmentCard(')
  assert.ok(start > 0)
  const block = chatSrc.slice(start, start + 1400)
  assert.match(block, /res\s*&&\s*res\.status\s*===\s*['"]ALREADY_HANDLED['"]/, 'must branch explicitly on ALREADY_HANDLED')
  assert.match(block, /ALREADY_HANDLED[\s\S]{0,220}targetQuestion\.answer\s*=\s*null/, 'ALREADY_HANDLED must clear speculative answer instead of leaving confirmed/cancelled stamped')
})

test('SF-2: markAnsweredQuestions preserves confirmed/cancelled on reload even with later USER messages and does not default unrelated assistant text to confirmed', () => {
  const chatSrc = read('components/ChatInterface.vue')
  const start = chatSrc.indexOf('const markAnsweredQuestions = () => {')
  assert.ok(start > 0, 'cannot find markAnsweredQuestions in ChatInterface.vue')
  const end = chatSrc.indexOf('\n    // 历史分页', start)
  assert.ok(end > start)
  const fnSource = chatSrc.slice(start, end)
  const makeRunner = (bubblesArr) => {
    const bubbles = { value: bubblesArr }
    const fn = new Function('bubbles', 'parseAskUserAnswer', `${fnSource}\nreturn markAnsweredQuestions`)(
      bubbles,
      () => null
    )
    fn()
    return bubbles.value
  }

  // Case A: confirmed card followed by deterministic reply AND a subsequent USER + ASSISTANT turn
  const confirmedThread = makeRunner([
    { role: 'USER', content: '以后有新文件就先出摘要' },
    { role: 'ASSISTANT', content: '', question: { kind: 'ask_user', id: 'ask-1', confirmKind: 'assignment', options: ['确认', '取消'], answered: false, answer: null } },
    { role: 'ASSISTANT', content: '交办已设好：以后每有新文件进入本项目，我先出摘要。' },
    { role: 'USER', content: '好的，顺便帮我看下起诉状' },
    { role: 'ASSISTANT', content: '起诉状的主要诉请如下……' },
  ])
  assert.equal(confirmedThread[1].question.answered, true)
  assert.deepEqual(confirmedThread[1].question.answer, { selected: ['确认'], other: '' })
  for (const content of ['好，已交给我的助理：新文件摘要。', 'Okay, Zhou will take care of it: New file summary.']) {
    const thread = makeRunner([
      { role: 'ASSISTANT', content: '', question: { kind: 'ask_user', id: 'ask-1', confirmKind: 'assignment', options: ['确认', '取消'], answered: false, answer: null } },
      { role: 'ASSISTANT', content }])
    assert.deepEqual(thread[0].question.answer, { selected: ['确认'], other: '' }, content)
  }

  // dev-board#2588 S3：普通回答以「好，已交给…：」开头不算确认；卡片点了助理的名字时，回执里的名字要对得上
  const card = text => ({ role: 'ASSISTANT', content: '', question: { kind: 'ask_user', id: 'ask-1', confirmKind: 'assignment', text, options: ['确认', '取消'], answered: false, answer: null } })
  const named = '案件有任何新文件进来时：列要点。\n交给：我的助理\n案件：甲案\n结果存成新文件，不改原文件。'
  for (const [text, content, confirmed] of [
    ['', '好，已交给法院的材料有三份：\n1. 起诉状\n2. 证据目录', false],
    ['', '好，已交给法院的材料有三份：起诉状、证据目录', false],
    [named, '好，已交给法院的材料有三份：起诉状、证据目录、授权委托书。', false],
    [named, '好，已交给我的助理：新文件摘要。', true],
    ['…\nAssistant: Zhou\nMatter: A', 'Okay, Zhou will take care of it: New file summary.', true],
    ['…\nAssistant: Zhou\nMatter: A', 'Okay, the court will take care of it: they set the date.', false],
  ]) assert.equal(!!makeRunner([card(text), { role: 'ASSISTANT', content }])[0].question.answer, confirmed, content)

  // Case B: cancelled card followed by deterministic cancel reply AND a subsequent USER turn
  const cancelledThread = makeRunner([
    { role: 'ASSISTANT', content: '', question: { kind: 'ask_user', id: 'ask-2', confirmKind: 'assignment', options: ['确认', '取消'], answered: false, answer: null } },
    { role: 'ASSISTANT', content: '好的，已取消设置这条交办。' },
    { role: 'USER', content: '换个话题' },
  ])
  assert.equal(cancelledThread[0].question.answered, true)
  assert.deepEqual(cancelledThread[0].question.answer, { selected: ['取消'], other: '' })

  // Case C: unrelated assistant bubble right after card (neither confirmed nor cancelled prefix) must NOT default to confirmed
  const unrelatedThread = makeRunner([
    { role: 'ASSISTANT', content: '', question: { kind: 'ask_user', id: 'ask-3', confirmKind: 'assignment', options: ['确认', '取消'], answered: false, answer: null } },
    { role: 'ASSISTANT', content: '网络波动，请稍后再试。' },
  ])
  assert.equal(unrelatedThread[0].question.answer, null, 'unrelated assistant text must not default to options[0] (confirmed)')
})

test('dev-board#2817: the confirmation card names the model the instruction will run on, before and after confirming', t => {
  const sfc = parse(read('components/AgentMessage/QuestionCard.vue')).descriptor
  const compiled = compileScript(sfc, { id: 'model-qcard-test', inlineTemplate: true }).content
    .replace(/^import \{([^}]*)\} from ['"]vue['"]$/gm, (_, names) => `const {${names.replace(/ as /g, ': ')}} = Vue`)
    .replace(/^import .*$/gm, '')
    .replace('export default', 'return')
  const Card = new Function('Vue', 'MarkdownPreview', 'humanizeToolNames', compiled)(
    Vue, { props: ['content'], template: '<div class="md">{{ content }}</div>' }, s => s
  )
  const mountCard = props => {
    const host = document.createElement('div'); document.body.append(host)
    const app = Vue.createApp({ render: () => Vue.h(Card, props) })
    app.config.globalProperties.$t = key => (key === 'chat.moreModel' ? chat.moreModel : key)
    app.mount(host)
    t.after(() => { app.unmount(); host.remove() })
    return host
  }
  const q = normalizeAskUserEvent({ v: 1, id: 'ask-1', header: '交办', question: '出摘要', options: [{ label: '确认' }, { label: '取消' }], allowOther: false, confirmKind: 'assignment', modelId: 'deepseek/deepseek-v4-pro', modelName: 'DeepSeek: DeepSeek V4 Pro' })
  const props = { kind: q.kind, text: q.text, options: q.options, allowOther: q.allowOther, confirmKind: q.confirmKind, modelName: q.modelName }
  assert.equal(mountCard({ ...props, actionable: true }).querySelector('.q-model').textContent, '模型 DeepSeek: DeepSeek V4 Pro')
  assert.equal(mountCard({ ...props, answered: true, answer: { selected: ['确认'], other: '' } }).querySelector('.q-model').textContent, '模型 DeepSeek: DeepSeek V4 Pro')
  assert.equal(mountCard({ ...props, modelName: '', actionable: true }).querySelector('.q-model'), null, 'other cards say nothing about a model')
  assert.match(read('components/AgentMessage/RootBubble.vue'), /:model-name="bubble\.question\.modelName \|\| ''"/)
})

test('SF-3: QuestionCard suppresses redundant 已回答 badge on confirmed/cancelled cards while keeping it when bypassed', t => {
  const sfc = parse(read('components/AgentMessage/QuestionCard.vue')).descriptor
  const compiled = compileScript(sfc, { id: 'sf3-qcard-test', inlineTemplate: true }).content
    .replace(/^import \{([^}]*)\} from ['"]vue['"]$/gm, (_, names) => `const {${names.replace(/ as /g, ': ')}} = Vue`)
    .replace(/^import .*$/gm, '')
    .replace('export default', 'return')
  const Card = new Function('Vue', 'MarkdownPreview', 'humanizeToolNames', compiled)(
    Vue, { props: ['content'], template: '<div class="md">{{ content }}</div>' }, s => s
  )
  const mountCard = (props) => {
    const host = document.createElement('div'); document.body.append(host)
    const app = Vue.createApp({ render: () => Vue.h(Card, props) })
    app.config.globalProperties.$t = key => ({
      'chat.questionTitle': '待你确认',
      'chat.answeredBadge': '已回答',
      'assignments.confirmCard.confirmed': '已确认',
      'assignments.confirmCard.cancelled': '已取消',
    }[key] || key)
    app.mount(host)
    t.after(() => { app.unmount(); host.remove() })
    return host
  }

  // Confirmed card: header updates cleanly to ✓ 已确认, NO redundant .q-badge (已回答) or duplicate bottom pill
  const confirmed = mountCard({
    kind: 'ask_user', header: '交办', text: '新文件进入时出摘要', options: ['确认', '取消'],
    allowOther: false, confirmKind: 'assignment', actionable: false, answered: true,
    answer: { selected: ['确认'], other: '' },
  })
  assert.equal(confirmed.querySelector('.q-badge'), null, 'confirmed card must not render redundant 已回答 badge')
  assert.equal(confirmed.querySelector('.q-confirm-locked'), null, 'confirmed card must not duplicate status pill below header')
  assert.match(confirmed.querySelector('.q-title')?.textContent || '', /已确认/)

  // Cancelled card: header updates cleanly to 已取消, NO redundant .q-badge or duplicate bottom pill
  const cancelled = mountCard({
    kind: 'ask_user', header: '交办', text: '新文件进入时出摘要', options: ['确认', '取消'],
    allowOther: false, confirmKind: 'assignment', actionable: false, answered: true,
    answer: { selected: ['取消'], other: '' },
  })
  assert.equal(cancelled.querySelector('.q-badge'), null, 'cancelled card must not render redundant 已回答 badge')
  assert.equal(cancelled.querySelector('.q-confirm-locked'), null, 'cancelled card must not duplicate status pill below header')
  assert.match(cancelled.querySelector('.q-title')?.textContent || '', /已取消/)

  // Bypassed card (answered without clicking either button): retains 已回答 badge cleanly
  const bypassed = mountCard({
    kind: 'ask_user', header: '交办', text: '新文件进入时出摘要', options: ['确认', '取消'],
    allowOther: false, confirmKind: 'assignment', actionable: false, answered: true,
    answer: null,
  })
  assert.ok(bypassed.querySelector('.q-badge'), 'bypassed confirmation card retains 已回答 badge')
})
