// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 交办（dev-board#2509 走查 F3）：工作台知道本项目有没有正在运行的交办（入口上的运行点），运行结束时
// 找到新回报，用一条可点的提示说出来（点开即打开那条回报），并按项目刷新文件树与交办列表。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import * as notice from '../../src/utils/assignmentNotice.js'

const source = readFileSync(new URL('../../src/pages/project-overview/messageCenterTab.js', import.meta.url), 'utf8')
  .replace(/^import .*$/gm, '').replace('export const messageCenterTabMethods =', 'return')
const tick = () => new Promise(resolve => setImmediate(resolve))

function mount(t, { lists, notices }) {
  // Once per test: the second mount in a test reuses the clock the first one set up.
  try { t.mock.timers.enable({ apis: ['setTimeout', 'setInterval', 'Date'], now: Date.now() }) } catch (_) { /* already on */ }
  const listeners = new Map(), emitted = [], toasts = [], dismissedGroups = []
  const uni = { $on: (e, f) => listeners.set(e, f), $off: e => listeners.delete(e), $emit: (...a) => emitted.push(a) }
  const document = { hidden: false, addEventListener() {}, removeEventListener() {} }
  let listCalls = 0
  const request = async action => action === 'list' ? { notifications: notices() } : { unreadMessages: 0, unreadNotifications: 0, pending: 0 }
  const listAssignments = async () => lists[Math.min(listCalls++, lists.length - 1)]
  const names = ['messageCenterRequest', 'messageCenterIdentity', 'document', 'uni', 'ACCOUNT_CHANGED_EVENT', 'messageBadgeCount',
    'listAssignments', 'takeNewAssignmentNotices', 'isFailedAssignmentNotice', 'showActionToast', 'isUnreadableAssignmentNotice', 'assignmentTriggerLabel',
    'dismissActionToasts']
  const methods = new Function(...names, source)(request, () => 'id', document, uni, 'account-changed', notice.messageBadgeCount,
    listAssignments, notice.takeNewAssignmentNotices, notice.isFailedAssignmentNotice, o => toasts.push(o),
    notice.isUnreadableAssignmentNotice, notice.assignmentTriggerLabel,
    group => { for (let i = toasts.length - 1; i >= 0; i--) if (toasts[i].group === group) { toasts[i].dismissed = true; dismissedGroups.push(group) } })
  const vm = { projectId: 3, hasNamedProject: true, assignmentsAvailable: true, assignmentsRunning: false, messageCenterUnread: null,
    $t: (k, p) => `${k}:${p ? p.title : ''}`, $refs: {}, isActiveOverviewInstance: () => true, opened: [] }
  for (const [key, value] of Object.entries(methods)) vm[key] = value.bind(vm)
  vm.openMessageCenterTab = options => vm.opened.push(options)
  vm.startMessageCenterBadge()
  t.after(() => vm.stopMessageCenterBadge())
  return { vm, emitted, toasts, listeners, dismissedGroups, calls: () => listCalls }
}

test('a run in flight lights the entry and polls; when it ends the new entry is announced and opens on click', async t => {
  const now = new Date(Date.now() + 1000).toISOString()
  let entries = []
  const f = mount(t, {
    lists: [[{ id: 5, lastRun: { id: 9, status: 'RUNNING' } }], [{ id: 5, lastRun: { id: 9, status: 'FAILED' } }]],
    notices: () => entries,
  })
  await tick()
  assert.equal(f.vm.assignmentsRunning, true)
  entries = [{ id: 'local:assignment:9', sourceId: 'assignment', kind: 'ASSIGNMENT_FAILED', title: '鉴定申请摘要', createdAt: now, target: { projectId: 3 } }]
  t.mock.timers.tick(5000); await tick(); await tick()
  assert.equal(f.vm.assignmentsRunning, false)
  assert.equal(f.toasts.length, 1)
  assert.equal(f.toasts[0].title, 'assignments.notice.failed:鉴定申请摘要')
  assert.equal(f.toasts[0].icon, 'error')
  f.toasts[0].onTap()
  assert.deepEqual(f.vm.opened, [{ noticeId: 'local:assignment:9' }])
  assert.ok(f.emitted.some(([name, payload]) => name === 'awd:files-changed' && payload.projectId === 3))
  // walk 2: the 待处理 tab read one fewer than the badge until the open message center's own poll came round
  assert.ok(f.emitted.some(([name]) => name === 'awd:message-center-changed'), 'open message center re-reads at once')
  t.mock.timers.tick(30000); await tick(); await tick()
  assert.equal(f.toasts.length, 1, 'announced once')
  const before = f.calls(); t.mock.timers.tick(5000); await tick()
  assert.equal(f.calls(), before, 'no fast polling once nothing runs')
})

// walk 2 (P1): the dot appeared up to 13 s after a run started, because an idle matter is read every 30 s.
const idle = [{ id: 5, state: 'ACTIVE', trigger: { type: 'NEW_FILE' }, lastRun: null }]
test('after an instruction is confirmed the list is read every few seconds for two minutes, then back to 30 s', async t => {
  const f = mount(t, { lists: [idle], notices: () => [] })
  await tick()
  const start = f.calls()
  t.mock.timers.tick(4000); await tick()
  assert.equal(f.calls(), start, 'idle: nothing before the 30 s tick')
  f.listeners.get('awd:assignments-changed')({ projectId: 3 }); await tick()
  const watched = f.calls()
  for (let i = 0; i < 3; i++) { t.mock.timers.tick(4000); await tick() }
  assert.equal(f.calls(), watched + 3, 'fast while watching')
  t.mock.timers.tick(2 * 60 * 1000); await tick()
  const after = f.calls()
  t.mock.timers.tick(8000); await tick()
  assert.equal(f.calls(), after, 'back to idle after two minutes')
})

test('a file change speeds up the reads only when the matter has an active new-file instruction', async t => {
  const scheduled = [{ id: 5, state: 'ACTIVE', trigger: { type: 'SCHEDULE' }, lastRun: null }]
  const f = mount(t, { lists: [scheduled], notices: () => [] })
  await tick()
  f.listeners.get('awd:files-changed')({ projectId: 3 }); await tick()
  const base = f.calls()
  t.mock.timers.tick(8000); await tick()
  assert.equal(f.calls(), base, 'no new-file instruction: no fast reads')
  const g = mount(t, { lists: [idle], notices: () => [] })
  await tick()
  g.listeners.get('awd:files-changed')({ projectId: 3 }); await tick()
  const from = g.calls()
  t.mock.timers.tick(4000); await tick()
  t.mock.timers.tick(4000); await tick()
  assert.equal(g.calls(), from + 2)
})

// 拍摄走查 F1: after a file lands, ~20 s passed with nothing on screen. Now the 交办 button shows a still dot with a
// tooltip as soon as the list says files are waiting, one quiet notice per batch, and the dot pulses once the run starts.
test('new files waiting to settle: one notice per batch, the dot until the run starts, then running', async t => {
  const waitingRow = (names, count = names.length) => ({ id: 5, state: 'ACTIVE', trigger: { type: 'NEW_FILE' }, lastRun: null, waitingFiles: { count, names } })
  const lists = [
    [waitingRow(['被告答辩状.pdf'])],
    [waitingRow(['被告答辩状.pdf'])],
    [{ ...waitingRow([]), waitingFiles: null, lastRun: { id: 9, status: 'QUEUED' } }],
    [{ ...waitingRow([]), waitingFiles: null, lastRun: { id: 9, status: 'SUCCEEDED' } }],
    [waitingRow(['证据一.pdf', '证据二.pdf', '证据三.pdf'], 3)],
  ]
  const f = mount(t, { lists, notices: () => [] })
  await tick()
  assert.deepEqual(f.vm.assignmentsWaiting, { count: 1, names: ['被告答辩状.pdf'], allNames: ['被告答辩状.pdf'], keys: [] })
  assert.equal(f.vm.assignmentsRunning, false)
  assert.equal(f.toasts.length, 1)
  assert.match(f.toasts[0].title, /^assignments\.notice\.waitingOne/)
  assert.match(f.vm.assignmentWaitingText(f.vm.assignmentsWaiting), /^assignments\.notice\.waitingOne/, 'the tooltip says the same')
  t.mock.timers.tick(4000); await tick()
  assert.equal(f.toasts.length, 1, 'the same batch is announced once')
  assert.ok(f.vm.assignmentsWaiting)
  t.mock.timers.tick(4000); await tick()
  assert.equal(f.vm.assignmentsWaiting, null)
  assert.equal(f.vm.assignmentsRunning, true, 'queued counts as running: the second indicator change')
  assert.equal(f.toasts.length, 1, 'no second toast when the run starts')
  t.mock.timers.tick(5000); await tick(); await tick()
  assert.equal(f.vm.assignmentsRunning, false)
  f.listeners.get('awd:files-changed')({ projectId: 3 }); await tick()
  assert.equal(f.vm.assignmentsWaiting.count, 3)
  assert.equal(f.toasts.length, 2, 'a new batch is announced again')
  assert.match(f.toasts[1].title, /^assignments\.notice\.waitingMany/)
  f.vm.showAiPanel = true
  f.toasts[1].onTap()
  assert.equal(f.vm.showAssignmentsDrawer, true, 'the notice opens the 交办 list')
})

// Files the assistant could not read: twenty of them in one batch are one notice, not twenty; with a finished run in
// the same poll the two become one summary (review 17 F17-6), so the unreadable one is never pushed out.
test('unreadable-file entries are one notice per batch; mixed with results they become one summary', async t => {
  const now = new Date(Date.now() + 1000).toISOString()
  let entries = []
  const f = mount(t, { lists: [[{ id: 5, lastRun: { id: 9, status: 'RUNNING' } }], [{ id: 5, lastRun: { id: 9, status: 'SUCCEEDED' } }]], notices: () => entries })
  await tick()
  const unreadable = n => ({ id: 'local:assignment:' + (100 + n), sourceId: 'assignment', kind: 'ASSIGNMENT_FAILED', title: '来件摘要', createdAt: now,
    target: { projectId: 3, failureCode: 'UNREADABLE', triggerLabel: `扫描件${n}.pdf` } })
  entries = Array.from({ length: 20 }, (_, n) => unreadable(n))
  t.mock.timers.tick(5000); await tick(); await tick()
  assert.equal(f.toasts.length, 1)
  assert.match(f.toasts[0].title, /^assignments\.notice\.unreadableMany/)
  f.toasts[0].onTap()
  assert.deepEqual(f.vm.opened.at(-1), { noticeId: 'local:assignment:100' })
  assert.ok(notice.isUnreadableAssignmentNotice(unreadable(1)) && !notice.isUnreadableAssignmentNotice({ sourceId: 'assignment', target: {} }))

  entries = [unreadable(40), { id: 'local:assignment:9', sourceId: 'assignment', kind: 'ASSIGNMENT_REPORT', title: '来件摘要', createdAt: now, target: { projectId: 3 } }]
  await f.vm.refreshFilesForAssignments(); await tick()
  assert.equal(f.toasts.length, 2, f.toasts.map(x => x.title).join(' / '))
  assert.match(f.toasts[1].title, /^assignments\.notice\.summaryMixed/)
  assert.ok(!f.toasts[1].sticky && f.toasts[1].duration === 6000)
  assert.ok(f.toasts[0].dismissed, 'the new notice takes the place of the last: two never stack')
  f.toasts[1].onTap()
  assert.deepEqual(f.vm.opened.at(-1), { noticeId: 'local:assignment:140' }, '查看 opens the failure first')
})

// Review 17 F17-6: one poll with an unreadable file, a failure and three results is ONE notice.
test('several entries in one poll become one summary notice', async t => {
  const now = new Date(Date.now() + 1000).toISOString()
  let entries = []
  const f = mount(t, { lists: [[{ id: 5, lastRun: { id: 9, status: 'RUNNING' } }], [{ id: 5, lastRun: { id: 9, status: 'SUCCEEDED' } }]], notices: () => entries })
  await tick()
  const e = (id, kind, target = {}) => ({ id: 'local:assignment:' + id, sourceId: 'assignment', kind, title: 't' + id, createdAt: now, target: { projectId: 3, recordId: String(id), ...target } })
  entries = [e(71, 'ASSIGNMENT_FAILED', { failureCode: 'UNREADABLE' }), e(72, 'ASSIGNMENT_FAILED'), e(73, 'ASSIGNMENT_REPORT'), e(74, 'ASSIGNMENT_REPORT'), e(75, 'ASSIGNMENT_REPORT')]
  t.mock.timers.tick(5000); await tick(); await tick()
  assert.equal(f.toasts.length, 1, f.toasts.map(x => x.title).join(' / '))
  assert.match(f.toasts[0].title, /^assignments\.notice\.summaryMixed/)
  assert.equal(f.toasts[0].icon, 'error')
  entries = [e(76, 'ASSIGNMENT_REPORT'), e(77, 'ASSIGNMENT_REPORT')]
  await f.vm.refreshFilesForAssignments(); await tick()
  assert.match(f.toasts[1].title, /^assignments\.notice\.summaryDone/)
})

// Review 17 F17-4: seven files arrive at once; the notice counts all seven (the backend names only three).
test('the waiting notice counts every new file, not only the three it names', async t => {
  const keys = Array.from({ length: 7 }, (_, i) => 'u-' + i)
  const lists = [[{ id: 5, state: 'ACTIVE', trigger: { type: 'NEW_FILE' }, lastRun: null, waitingFiles: { count: 7, names: ['a.pdf', 'b.pdf', 'c.pdf'], keys } }]]
  const f = mount(t, { lists, notices: () => [] })
  f.vm.$t = (k, p) => `${k}:${p && p.count}`
  await tick()
  assert.equal(f.toasts.length, 1)
  assert.equal(f.toasts[0].title, 'assignments.notice.waitingMany:7')
})

// Live walk of 2412 (E-a): an unreadable-file entry appeared with no notice. The files stopped waiting without a run
// starting, and the only other trigger was the badge count growing on the 30 s tick. Now the end of waiting itself
// looks for the new entries, as the end of a run does.
test('files that stop waiting without a run: the 没能读取 entries are announced at once, without the count growing', async t => {
  const now = new Date(Date.now() + 1000).toISOString()
  let entries = []
  const waiting = { id: 5, state: 'ACTIVE', trigger: { type: 'NEW_FILE' }, lastRun: null, waitingFiles: { count: 1, names: ['扫描件.pdf'] } }
  const settled = { ...waiting, waitingFiles: null }
  const f = mount(t, { lists: [[waiting], [settled]], notices: () => entries })
  await tick()
  assert.match(f.toasts[0].title, /^assignments\.notice\.waitingOne/)
  entries = [{ id: 'local:assignment:41', sourceId: 'assignment', kind: 'ASSIGNMENT_FAILED', title: '来件摘要', createdAt: now,
    target: { projectId: 3, recordId: '41', failureCode: 'UNREADABLE', triggerLabel: '扫描件.pdf' } }]
  t.mock.timers.tick(4000); await tick(); await tick(); await tick()
  const unreadable = f.toasts.filter(toast => toast.title.startsWith('assignments.notice.unreadable'))
  assert.equal(unreadable.length, 1, f.toasts.map(x => x.title).join(' / '))
})

// Live walk of 2412 (E-b): after 重试 the 交办完成 notice showed twice, 6 s apart. One run is announced once, whatever
// notice id it is listed under and however many polls see it.
test('one completion notice per run, even when the run is listed again under another notice id', async t => {
  const now = new Date(Date.now() + 1000).toISOString()
  let entries = []
  const f = mount(t, { lists: [[{ id: 5, lastRun: { id: 12, status: 'RUNNING' } }], [{ id: 5, lastRun: { id: 12, status: 'SUCCEEDED' } }]], notices: () => entries })
  await tick()
  const done = id => ({ id, sourceId: 'assignment', kind: 'ASSIGNMENT_REPORT', title: '重试后的摘要', createdAt: now, target: { projectId: 3, recordId: '12' } })
  entries = [done('local:assignment:12')]
  t.mock.timers.tick(5000); await tick(); await tick()
  entries = [done('assignment:12')]
  f.listeners.get('awd:message-center-changed')?.(); await f.vm.refreshFilesForAssignments(); await tick()
  t.mock.timers.tick(6000); await f.vm.refreshFilesForAssignments(); await tick()
  assert.equal(f.toasts.filter(toast => toast.title.startsWith('assignments.notice.done')).length, 1, f.toasts.map(x => x.title).join(' / '))
  assert.equal(notice.assignmentNoticeKey(done('x')), 'run:12')
  assert.equal(notice.assignmentNoticeKey({ id: 'local:assignment:7' }), 'id:local:assignment:7')
})

// Live walk of 2412 (E-c) and round 1 (s1 #3, #8, s2 #1, #2, #6): 交办 is a text label like 记忆, not an unlabelled
// icon. Its name is its visible text (交办 / 交办 2 / 交办 · 已暂停); the waiting text is only tooltip and description.
test('the 交办 header control is a text label; the waiting text is only the tooltip and description', () => {
  const vue = readFileSync(new URL('../../src/components/ChatInterface.vue', import.meta.url), 'utf8')
  const start = vue.indexOf('class="memory-header-btn chat-assign-btn"')
  assert.ok(start > 0, 'styled as the 记忆 text control')
  const button = vue.slice(start, vue.indexOf('</component>', start))
  assert.doesNotMatch(button, /aria-label/, 'the visible label is the name')
  assert.doesNotMatch(button, /<svg/, 'no icon')
  assert.match(button, /\{\{ assignmentsLabel\.text \}\}<span v-if="assignmentsLabel\.state" class="assign-state"> · \{\{ assignmentsLabel\.state \}\}<\/span>/)
  assert.match(button, /:aria-description="assignmentsWaiting && !assignmentsRunning \? assignmentsWaiting : \(assignmentsLabel\.state \|\| null\)"/)
  assert.match(button, /:title="assignmentsWaiting && !assignmentsRunning \? assignmentsWaiting : \$t\('assignments\.header\.tooltip'\)"/)
  assert.match(button, /class="conv-dot header-dot"/, 'the waiting / running dot sits on the label')
  // the label's words, from the same computed the component uses
  const body = vue.slice(vue.indexOf('const assignmentsLabel = computed(() => {') + 'const assignmentsLabel = computed(() => {'.length)
  const fn = new Function('props', 't', body.slice(0, body.indexOf('\n    })')))
  const t = (k, p) => k + (p ? ':' + p.count : '')
  assert.deepEqual(fn({ assignmentsSummary: null }, t), { text: 'assignments.header.label', state: '' })
  assert.deepEqual(fn({ assignmentsSummary: { active: 2, total: 3 } }, t), { text: 'assignments.header.active:2', state: '' })
  assert.deepEqual(fn({ assignmentsSummary: { active: 0, total: 2 } }, t), { text: 'assignments.header.label', state: 'assignments.header.paused' })
})

test('the workbench counts active and all instructions for the label, and re-counts when the list changes a row', async t => {
  const f = mount(t, { lists: [[{ id: 1, state: 'ACTIVE', lastRun: null }, { id: 2, state: 'PAUSED', lastRun: null }, { id: 3, state: 'DELETED', lastRun: null }], [{ id: 1, state: 'PAUSED', lastRun: null }, { id: 2, state: 'PAUSED', lastRun: null }]], notices: () => [] })
  await tick()
  assert.deepEqual(f.vm.assignmentsSummary, { active: 1, total: 2 })
  const before = f.calls()
  f.listeners.get('awd:assignments-changed')({ projectId: 3, source: 'list' }); await tick()
  assert.equal(f.calls(), before + 1)
  assert.deepEqual(f.vm.assignmentsSummary, { active: 0, total: 2 })
  t.mock.timers.tick(8000); await tick()
  assert.equal(f.calls(), before + 1, 'a pause from the list does not start the fast window')
})

// dev-board#2588 walk: a sticky result notice piled up over the page (the entry is in 待处理 and the badge counts it): six
// seconds, with 查看 and 关闭.
test('the completion notice leaves by itself after six seconds, with 查看 that opens the entry; the waiting notice is short too', async t => {
  const now = new Date(Date.now() + 1000).toISOString()
  let entries = []
  const f = mount(t, { lists: [[{ id: 5, state: 'ACTIVE', trigger: { type: 'NEW_FILE' }, lastRun: null, waitingFiles: { count: 1, names: ['a.docx'] } }], [{ id: 5, lastRun: { id: 12, status: 'RUNNING' } }], [{ id: 5, lastRun: { id: 12, status: 'SUCCEEDED' } }]], notices: () => entries })
  await tick()
  const waiting = f.toasts[0]
  assert.ok(!waiting.sticky && waiting.duration > 0, 'the received-file notice is short')
  t.mock.timers.tick(4000); await tick(); await tick()
  entries = [{ id: 'local:assignment:12', sourceId: 'assignment', kind: 'ASSIGNMENT_REPORT', title: '答辩状摘要', createdAt: now, target: { projectId: 3, recordId: '12' } }]
  t.mock.timers.tick(5000); await tick(); await tick(); await tick()
  const done = f.toasts.find(x => x.title.startsWith('assignments.notice.done'))
  assert.ok(done, f.toasts.map(x => x.title).join(' / '))
  assert.ok(!done.sticky && done.duration === 6000)
  assert.ok(waiting.dismissed, 'it takes the place of the received-file notice')
  assert.equal(done.dismissText, 'common.close:')
  assert.equal(done.actionText, 'assignments.notice.view:')
  done.onTap()
  assert.deepEqual(f.vm.opened.at(-1), { noticeId: 'local:assignment:12' })
})

// Round 1 (s1 #12, #13 c): the row's 「上次 …」 opens that run's entry.
test('opening a run from the list closes the list and opens its entry in the message center', async t => {
  const f = mount(t, { lists: [[]], notices: () => [] })
  await tick()
  f.vm.showAssignmentsDrawer = true
  f.vm.openAssignmentEntry('41')
  assert.equal(f.vm.showAssignmentsDrawer, false)
  assert.deepEqual(f.vm.opened.at(-1), { noticeId: 'local:assignment:41' })
})

// 实走 W-a: a new file is announced even while another one is still waiting, and a waiting file is never announced twice.
test('waiting files: each newly arrived file is announced once; a run finishing does not re-announce the one still waiting', async t => {
  const waiting = (...names) => ({ id: 5, state: 'ACTIVE', trigger: { type: 'NEW_FILE' }, lastRun: null, waitingFiles: { count: names.length, names } })
  const f = mount(t, { lists: [[waiting('质证意见.pdf')], [waiting('质证意见.pdf', '被告答辩状.pdf')],
    [{ ...waiting('质证意见.pdf'), lastRun: { id: 9, status: 'QUEUED' } }], [waiting('质证意见.pdf')]], notices: () => [] })
  await tick()
  assert.equal(f.toasts.length, 1)
  assert.match(f.toasts[0].title, /^assignments\.notice\.waitingOne/)
  t.mock.timers.tick(4000); await tick()
  assert.equal(f.toasts.length, 2, 'B arrived while A waits: announced')
  assert.match(f.toasts[1].title, /^assignments\.notice\.waitingOne/)
  t.mock.timers.tick(4000); await tick()   // a run starts for B
  t.mock.timers.tick(5000); await tick(); await tick()   // the run ends; A is still waiting
  assert.equal(f.toasts.length, 2, 'A is not announced again')
})

// 实走 X2 + review 16 F16-2: one failure notice per batch; this feature's notices leave with the matter and
// 查看 on a leftover one does nothing.
test('failed entries: one notice per batch; the notices go when the workbench stops and 查看 is then harmless', async t => {
  const now = new Date(Date.now() + 1000).toISOString()
  let entries = []
  const f = mount(t, { lists: [[{ id: 5, lastRun: { id: 9, status: 'RUNNING' } }], [{ id: 5, lastRun: { id: 9, status: 'FAILED' } }]], notices: () => entries })
  await tick()
  const failed = n => ({ id: 'local:assignment:' + n, sourceId: 'assignment', kind: 'ASSIGNMENT_FAILED', title: '本月上限已到', createdAt: now, target: { projectId: 3, recordId: String(n) } })
  entries = [failed(61), failed(62), failed(63)]
  t.mock.timers.tick(5000); await tick(); await tick()
  assert.equal(f.toasts.length, 1, f.toasts.map(x => x.title).join(' / '))
  assert.match(f.toasts[0].title, /^assignments\.notice\.failedMany/)
  assert.ok(!f.toasts[0].sticky && f.toasts[0].duration === 6000)
  assert.equal(f.toasts[0].group, 'assignment')
  f.vm.stopMessageCenterBadge()
  assert.ok(f.toasts[0].dismissed, 'dismissed with the matter')
  f.toasts[0].onTap()
  assert.deepEqual(f.vm.opened, [], 'a leftover 查看 reaches nothing')
})

// dev-board#2588 walk: on an assistant's page the notices covered 交办 / 待你决定 and could not be clicked past.
test('while an assistant is on screen a finished run shows no notice; the lists and counts still re-read', async t => {
  const now = new Date(Date.now() + 1000).toISOString()
  let entries = []
  const f = mount(t, { lists: [[{ id: 5, lastRun: { id: 9, status: 'RUNNING' } }], [{ id: 5, lastRun: { id: 9, status: 'SUCCEEDED' } }]], notices: () => entries })
  f.vm.assistantVisible = true
  await tick()
  entries = [71, 72].map(n => ({ id: 'local:assignment:' + n, sourceId: 'assignment', kind: 'ASSIGNMENT_REPORT', title: '来件摘要', createdAt: now, target: { projectId: 3 } }))
  t.mock.timers.tick(5000); await tick(); await tick()
  assert.equal(f.toasts.length, 0)
  assert.ok(f.emitted.some(([name]) => name === 'awd:message-center-changed'))
  f.vm.assistantVisible = false
  await f.vm.refreshFilesForAssignments(); await tick()
  assert.equal(f.toasts.length, 0, 'seen there: not said again after leaving the page')
})
