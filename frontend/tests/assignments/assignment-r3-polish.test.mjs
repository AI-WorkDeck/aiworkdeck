// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Round-3 surgical polish regressions (item 342, dev-board#2509, #2549).
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import '../_lib/our-offers.mjs'
import { createRequire } from 'node:module'
import * as format from '../../src/utils/assignmentFormat.js'
import * as notice from '../../src/utils/assignmentNotice.js'
import { ICONS } from '../../src/config/icons.js'
import zh from '../../src/locales/zh-CN/assignments.js'
import en from '../../src/locales/en-US/assignments.js'
import zhEditor from '../../src/locales/zh-CN/editor.js'
import enEditor from '../../src/locales/en-US/editor.js'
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

test('Fix 1: MessageCenterPane & AssignmentEntryDetail tighten vertical rhythm, flatten remarks, sticky footer, and show calm post-accept toast + settled cue', async t => {
  const detailSrc = read('components/messages/AssignmentEntryDetail.vue')
  const paneSrc = read('components/messages/MessageCenterPane.vue')

  // Flattened remarks (no nested card background box)
  const remarksCss = detailSrc.match(/\.aed-remarks\s*\{[^}]*\}/)?.[0] || ''
  assert.match(remarksCss, /background:\s*transparent/, 'remarks should be flattened without nested card background')
  assert.match(remarksCss, /border-inline-start:/, 'remarks should use clean inset border instead of nested card')

  // Sticky action wrap so Accept/Ignore are never clipped below fold even on long entries
  assert.match(detailSrc, /aed-actions-wrap/, 'actions and reassurance note live in a sticky bottom container')
  assert.match(detailSrc, /position:\s*sticky;\s*bottom:\s*0/, 'action bar sticks cleanly to bottom of viewport')

  // Tightened MessageCenterPane heading & notice detail padding
  const headingCss = paneSrc.match(/\.center-heading\s*\{[^}]*\}/)?.[0] || ''
  assert.doesNotMatch(headingCss, /var\(--awd-space-6,\s*24px\)/, 'center-heading vertical padding should be tightened for above-the-fold fit')

  // Preserves detail scrollTop in viewState across tab switches
  assert.match(paneSrc, /detailScrollTop/, 'MessageCenterPane preserves notice detail scroll position across tab switches')

  // Interactive test: clicking 接受 fires calm confirmation toast and shows cohesive settled cue
  const sfc = parse(detailSrc).descriptor
  const script = sfc.script.content.replace(/^import .*$/gm, '').replace('export default', 'return')
  const toasts = []
  const uni = { $emit() {}, showToast: o => toasts.push(o) }
  const names = ['ICONS', 'getAssignmentEntry', 'decideAssignmentEntry', 'retryAssignmentEntry', 'entryStateLabel', 'entryTriggerText', 'costText', 'shortDateTime', 'errorText', 'getAppLanguage', 'uni', 'requireRecharge']
  const baseEntry = { id: 41, assignmentId: 5, assignmentTitle: '新文件摘要与风险清单', projectId: 3, status: 'SUCCEEDED', decision: 'PENDING', did: '梳理了五项抗辩理由。', needs: '请核实维修记录。', outputFile: { id: 88, name: '答辩状摘要（草稿）.docx' }, cost: { state: 'SETTLED', cents: 14, currency: 'USD' }, trigger: { type: 'NEW_FILE', files: [{ id: 7, name: '被告答辩状.docx' }] }, createdAt: '2026-12-20T04:34:00Z', finishedAt: '2026-12-20T04:34:00Z' }
  const deps = { ICONS, ...format, errorText: (_, f) => f, getAppLanguage: () => 'zh-CN', uni, requireRecharge: () => {}, getAssignmentEntry: async () => ({ ...baseEntry }), decideAssignmentEntry: async (id, decision) => ({ ...baseEntry, decision }), retryAssignmentEntry: async () => {} }
  const Comp = { ...new Function(...names, script)(...names.map(n => deps[n])), template: sfc.template.content }
  const host = document.createElement('div'); document.body.append(host)
  const app = Vue.createApp({ render: () => Vue.h(Comp, { notice: { id: 'local:assignment:41', sourceId: 'assignment', title: '被告答辩状-摘要与风险清单', sourceName: '交办', actionState: 'pending', target: { kind: 'assignment', projectId: 3, recordId: 41 } } }) })
  app.config.globalProperties.$t = $t
  app.mount(host)
  t.after(() => { app.unmount(); host.remove() })
  await tick()

  host.querySelector('.aed-footer .primary').click()
  await tick()
  assert.equal(toasts.length, 1, 'accepting an entry shows a calm confirmation toast')
  assert.ok(toasts[0].title && toasts[0].title.includes('已接受'), `toast should confirm acceptance, got: ${toasts[0]?.title}`)
  assert.ok(host.querySelector('.aed-settled-cue'), 'accepted entry displays a cohesive settled cue')
  assert.ok(zh.entry.acceptedToast && en.entry.acceptedToast, 'acceptedToast exists in zh-CN and en-US')
})

test('Fix 2 & Fix 3b: AssignmentsPanel start-in-chat suppresses returnFocus race so composer keeps focus; returning to chat renders zero empty USER bubbles', async t => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  const panelSrc = read('components/assignments/AssignmentsPanel.vue')
  const sfc = parse(panelSrc).descriptor
  const script = sfc.script.content.replace(/^import .*$/gm, '').replace('export default', 'return')
  const Empty = { props: ['title', 'hint'], template: '<div class="empty-stub">{{ title }}</div>' }
  const names = ['AwdEmptyState', 'listAssignments', 'updateAssignment', 'deleteAssignment', 'triggerSentence', 'lastRunText', 'monthSpendText', 'matterMonthSpendText', 'stateLabel', 'capFromInput', 'capToInput', 'showDialog', 'errorText', 'setGlobalOverlay', 'getAppLanguage', 'uni', 'requireRecharge']
  const deps = { AwdEmptyState: Empty, ...format, errorText: (_, f) => f, setGlobalOverlay: () => {}, getAppLanguage: () => 'zh-CN', showDialog: async () => ({ confirm: true }), requireRecharge: () => {}, uni: { $on() {}, $off() {}, $emit() {}, showToast() {} }, listAssignments: async () => [], updateAssignment: async () => ({}), deleteAssignment: async () => ({}) }
  const Comp = { ...new Function(...names, script)(...names.map(n => deps[n])), template: sfc.template.content }

  const trigger = document.createElement('button'); trigger.className = 'chat-assign-btn'; document.body.append(trigger)
  const composer = document.createElement('div'); composer.setAttribute('contenteditable', 'true'); composer.tabIndex = 0; document.body.append(composer)
  trigger.focus()

  const open = Vue.ref(true)
  const host = document.createElement('div'); document.body.append(host)
  const app = Vue.createApp({
    render: () => open.value
      ? Vue.h(Comp, {
          projectId: '3',
          onStartInChat: () => {
            open.value = false
            Vue.nextTick(() => composer.focus())
          },
        })
      : null,
  })
  app.config.globalProperties.$t = $t
  app.directive('awd-modal', {})
  app.mount(host)
  t.after(() => { app.unmount(); host.remove(); trigger.remove(); composer.remove() })
  await tick()

  // Click 「去对话里设置交办」 -> panel unmounts, composer gets focused, setTimeout(0) MUST NOT steal focus back to trigger!
  host.querySelector('.as-empty-cta').click()
  await tick()
  t.mock.timers.tick(50)
  assert.equal(document.activeElement, composer, 'composer must retain focus after clicking 去对话里设置交办 without beforeUnmount stealing it back')

  // Verify ChatInterface renders no stray avatar or empty USER bubble on assignment confirm
  const chatSrc = read('components/ChatInterface.vue')
  assert.doesNotMatch(chatSrc, /AvatarInitial/, 'ChatInterface must never render user avatars inside chat messages')
  assert.match(chatSrc, /focusComposer/, 'ChatInterface exposes focusComposer')
})

test('Fix 3a & Fix 6: home task removes overflowing native title tooltip; project-name-display only binds title when truncated', () => {
  const chatSrc = read('components/ChatInterface.vue')
  const homeTaskMatch = chatSrc.match(/<component[^>]*class="home-task"[\s\S]*?<\/component>/)
  assert.ok(homeTaskMatch, 'home-task button exists')
  assert.doesNotMatch(homeTaskMatch[0], /:title=.*builtinWorkflowRightClickHint/, 'starter task must not attach overflowing native title tooltip')

  const titleMatch = chatSrc.match(/<text[^>]*class="project-name-display"[^>]*>/)
  assert.ok(titleMatch, 'project-name-display exists')
  assert.doesNotMatch(titleMatch[0], /:title="projectName"/, 'project-name-display must not unconditionally bind :title="projectName"')
  assert.match(titleMatch[0], /:title="projectNameOverflow \? chatHeaderTitle : null"/, 'project-name-display only binds :title when actually overflowing')
})

test('Fix 4: settled confirmation card updates header itself to 已确认/已取消 without contradicting 需要你确认 or duplicating bottom pill', t => {
  const sfc = parse(read('components/AgentMessage/QuestionCard.vue')).descriptor
  const compiled = compileScript(sfc, { id: 'r3-qcard-test', inlineTemplate: true }).content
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
      'chat.questionTitle': '需要你确认',
      'chat.answeredBadge': '已回答',
      'assignments.confirmCard.confirmed': '已确认',
      'assignments.confirmCard.cancelled': '已取消',
    }[key] || key)
    app.mount(host)
    t.after(() => { app.unmount(); host.remove() })
    return host
  }

  const confirmed = mountCard({
    kind: 'ask_user', header: '交办', text: '新文件进入时出摘要', options: ['确认', '取消'],
    allowOther: false, confirmKind: 'assignment', actionable: false, answered: true,
    answer: { selected: ['确认'], other: '' },
  })
  assert.equal(confirmed.querySelector('.q-title').textContent.trim(), '已确认', 'header title must change from 需要你确认 to 已确认')
  assert.ok(!confirmed.textContent.includes('需要你确认'), 'confirmed card must never display contradictory 需要你确认')
  assert.equal(confirmed.querySelector('.q-confirm-locked'), null, 'must not duplicate 已确认 pill at bottom when shown in header')
  assert.equal(confirmed.querySelector('.q-badge'), null)

  const cancelled = mountCard({
    kind: 'ask_user', header: '交办', text: '新文件进入时出摘要', options: ['确认', '取消'],
    allowOther: false, confirmKind: 'assignment', actionable: false, answered: true,
    answer: { selected: ['取消'], other: '' },
  })
  assert.equal(cancelled.querySelector('.q-title').textContent.trim(), '已取消')
  assert.ok(!cancelled.textContent.includes('需要你确认'))
  assert.equal(cancelled.querySelector('.q-confirm-locked'), null)

  // Pending card still shows 需要你确认 and action buttons
  const pending = mountCard({
    kind: 'ask_user', header: '交办', text: '新文件进入时出摘要', options: ['确认', '取消'],
    allowOther: false, confirmKind: 'assignment', actionable: true, answered: false,
    answer: null,
  })
  assert.equal(pending.querySelector('.q-title').textContent.trim(), '需要你确认')
  assert.equal(pending.querySelectorAll('.q-action-btn').length, 2)
})

test('Fix 5: running timer is strictly monotonic across waiting -> running and filename formatting stays consistent', async t => {
  const start = Date.UTC(2026, 11, 20, 4, 33, 45)
  t.mock.timers.enable({ apis: ['setTimeout', 'setInterval', 'Date'], now: start })
  const src = read('pages/project-overview/messageCenterTab.js')
    .replace(/^import .*$/gm, '').replace('export const messageCenterTabMethods =', 'return')
  const uni = { $on() {}, $off() {}, $emit() {} }
  const documentMock = { hidden: false, addEventListener() {}, removeEventListener() {} }
  const lists = [
    [{ id: 5, title: '新文件摘要与风险清单', state: 'ACTIVE', trigger: { type: 'NEW_FILE' }, lastRun: null, waitingFiles: { count: 1, names: ['被告答辩状（虚构）.docx'], keys: ['u1'] } }],
    // 15 seconds later, backend starts running with its own later startedAt
    [{ id: 5, title: '新文件摘要与风险清单', state: 'ACTIVE', trigger: { type: 'NEW_FILE' }, waitingFiles: null, lastRun: { id: 9, status: 'RUNNING', triggerLabel: '被告答辩状（虚构）.docx', startedAt: new Date(start + 15000).toISOString() } }],
  ]
  let idx = 0
  const names = ['messageCenterRequest', 'messageCenterIdentity', 'document', 'uni', 'ACCOUNT_CHANGED_EVENT', 'messageBadgeCount',
    'listAssignments', 'takeNewAssignmentNotices', 'isFailedAssignmentNotice', 'showActionToast', 'isUnreadableAssignmentNotice', 'assignmentTriggerLabel',
    'dismissActionToasts']
  const methods = new Function(...names, src)(
    async () => ({ notifications: [], unreadMessages: 0, unreadNotifications: 0, pending: 0 }),
    () => 'id', documentMock, uni, 'account-changed', notice.messageBadgeCount,
    async () => lists[Math.min(idx++, lists.length - 1)],
    notice.takeNewAssignmentNotices, notice.isFailedAssignmentNotice, () => {},
    notice.isUnreadableAssignmentNotice, notice.assignmentTriggerLabel, () => {}
  )
  const vm = { projectId: 3, hasNamedProject: true, assignmentsAvailable: true, assignmentsRunning: false, assignmentsWaiting: null, assignmentsActivity: null, messageCenterUnread: null, $t, $refs: {}, isActiveOverviewInstance: () => true }
  for (const [k, v] of Object.entries(methods)) vm[k] = v.bind(vm)
  vm.startMessageCenterBadge()
  t.after(() => vm.stopMessageCenterBadge())
  await tick()

  const waitingStartMs = Date.parse(vm.assignmentsActivity.startedAt)
  assert.equal(vm.assignmentsActivity.phase, 'waiting')
  t.mock.timers.tick(15000)
  await tick()

  assert.equal(vm.assignmentsActivity.phase, 'running')
  const runningStartMs = Date.parse(vm.assignmentsActivity.startedAt)
  assert.ok(runningStartMs <= waitingStartMs, `running startedAt (${runningStartMs}) must not jump forward past waitingSince (${waitingStartMs}), which would reset elapsed timer backwards`)

  // Consistent prefix & filename framing across waitingFile and runningFile (Round-4 Bug #3 removes 《》 and …)
  assert.ok(zh.activity.waitingFile.includes('{file}') && zh.activity.runningFile.includes('{file}'))
  assert.equal(zh.activity.waitingFile.indexOf('{file}'), zh.activity.runningFile.indexOf('{file}'),
    'waitingFile and runningFile should align {file} at the same prefix offset with zero text jump')
})

test('Fix 7: paused card keeps crisp surface + separator dot + cohesive buttons; 交办 has button affordance; doc loader copy is plain Chinese', () => {
  const panelSrc = read('components/assignments/AssignmentsPanel.vue')
  assert.match(panelSrc, /class="as-sep"/, 'AssignmentsPanel inserts · separator between trigger and last-run')
  assert.doesNotMatch(panelSrc, /\.as-row:hover\s*\{\s*background:\s*var\(--awd-surface-2\)/, 'hovered/paused row must not flood with the same flat surface-2 grey as the matter spend strip')

  const chatSrc = read('components/ChatInterface.vue')
  const memBtnCss = chatSrc.match(/\.memory-header-btn\s*\{[^}]*\}/)?.[0] || ''
  assert.match(memBtnCss, /border:/, '交办 / 记忆 header buttons must have subtle pill/button border affordance')
  assert.doesNotMatch(chatSrc, /\.chat-assign-btn\s*\{[^}]*border:\s*0/, 'later .chat-assign-btn rule must not strip the pill border from 交办')
  assert.doesNotMatch(chatSrc, /\.chat-assign-btn\s*\{[^}]*background:\s*transparent/, 'later .chat-assign-btn rule must not strip the pill background from 交办')

  assert.doesNotMatch(zhEditor.firstOpenHint, /初始化文档引擎/, 'doc loader copy must not leak internal engine jargon')
  assert.equal(zhEditor.firstOpenHint, '首次打开文档准备中，请稍候')
  assert.doesNotMatch(enEditor.firstOpenHint, /document engine/i, 'EN doc loader copy must not leak internal engine jargon')
})

test('Fix 8: WelcomePane has bottom fade mask and AccountProjectCatalog bounds scrolling cleanly without slicing rows', () => {
  const welcomeSrc = read('components/welcome/WelcomePane.vue')
  assert.match(welcomeSrc, /welcome-pane-wrap/, 'WelcomePane wraps scroll container to provide a subtle bottom fade mask')
  assert.match(welcomeSrc, /linear-gradient\(to bottom,\s*transparent,\s*var\(--awd-surface\)\)/, 'WelcomePane renders subtle bottom fade mask so rows never slice abruptly')
  const catalogSrc = read('components/project-list/AccountProjectCatalog.vue')
  assert.match(catalogSrc, /catalog-list/, 'AccountProjectCatalog wraps remote projects in a cleanly padded list container')
})
