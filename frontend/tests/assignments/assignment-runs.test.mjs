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
  const listeners = new Map(), emitted = [], toasts = []
  const uni = { $on: (e, f) => listeners.set(e, f), $off: e => listeners.delete(e), $emit: (...a) => emitted.push(a) }
  const document = { hidden: false, addEventListener() {}, removeEventListener() {} }
  let listCalls = 0
  const request = async action => action === 'list' ? { notifications: notices() } : { unreadMessages: 0, unreadNotifications: 0, pending: 0 }
  const listAssignments = async () => lists[Math.min(listCalls++, lists.length - 1)]
  const names = ['messageCenterRequest', 'messageCenterIdentity', 'document', 'uni', 'ACCOUNT_CHANGED_EVENT', 'messageBadgeCount',
    'listAssignments', 'takeNewAssignmentNotices', 'isFailedAssignmentNotice', 'showActionToast', 'isUnreadableAssignmentNotice', 'assignmentTriggerLabel']
  const methods = new Function(...names, source)(request, () => 'id', document, uni, 'account-changed', notice.messageBadgeCount,
    listAssignments, notice.takeNewAssignmentNotices, notice.isFailedAssignmentNotice, o => toasts.push(o),
    notice.isUnreadableAssignmentNotice, notice.assignmentTriggerLabel)
  const vm = { projectId: 3, hasNamedProject: true, assignmentsAvailable: true, assignmentsRunning: false, messageCenterUnread: null,
    $t: (k, p) => `${k}:${p ? p.title : ''}`, $refs: {}, isActiveOverviewInstance: () => true, opened: [] }
  for (const [key, value] of Object.entries(methods)) vm[key] = value.bind(vm)
  vm.openMessageCenterTab = options => vm.opened.push(options)
  vm.startMessageCenterBadge()
  t.after(() => vm.stopMessageCenterBadge())
  return { vm, emitted, toasts, listeners, calls: () => listCalls }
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
  assert.deepEqual(f.vm.assignmentsWaiting, { count: 1, names: ['被告答辩状.pdf'] })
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

// Files the assistant could not read: twenty of them in one batch are one notice, not twenty.
test('unreadable-file entries are announced in one notice per batch, the others as before', async t => {
  const now = new Date(Date.now() + 1000).toISOString()
  let entries = []
  const f = mount(t, { lists: [[{ id: 5, lastRun: { id: 9, status: 'RUNNING' } }], [{ id: 5, lastRun: { id: 9, status: 'SUCCEEDED' } }]], notices: () => entries })
  await tick()
  const unreadable = n => ({ id: 'local:assignment:' + (100 + n), sourceId: 'assignment', kind: 'ASSIGNMENT_FAILED', title: '来件摘要', createdAt: now,
    target: { projectId: 3, failureCode: 'UNREADABLE', triggerLabel: `扫描件${n}.pdf` } })
  entries = [...Array.from({ length: 20 }, (_, n) => unreadable(n)),
    { id: 'local:assignment:9', sourceId: 'assignment', kind: 'ASSIGNMENT_REPORT', title: '来件摘要', createdAt: now, target: { projectId: 3 } }]
  t.mock.timers.tick(5000); await tick(); await tick()
  const titles = f.toasts.map(toast => toast.title)
  assert.equal(titles.filter(title => title.startsWith('assignments.notice.unreadableMany')).length, 1, titles.join(' / '))
  assert.equal(titles.filter(title => title.startsWith('assignments.notice.done')).length, 1)
  assert.equal(f.toasts.length, 2)
  f.toasts.find(toast => toast.title.startsWith('assignments.notice.unreadable')).onTap()
  assert.deepEqual(f.vm.opened.at(-1), { noticeId: 'local:assignment:100' })
  assert.ok(notice.isUnreadableAssignmentNotice(unreadable(1)) && !notice.isUnreadableAssignmentNotice({ sourceId: 'assignment', target: {} }))
})
