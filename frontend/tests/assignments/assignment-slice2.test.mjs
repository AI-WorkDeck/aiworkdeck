// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 交办 Slice 2（dev-board#2509）：日期临近触发展示/编辑 与 待审修订提案回报详情/接受/忽略。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import '../_lib/our-offers.mjs'
import { createRequire } from 'node:module'
import * as format from '../../src/utils/assignmentFormat.js'
import { ICONS } from '../../src/config/icons.js'
import assignmentsZh from '../../src/locales/zh-CN/assignments.js'
import assignmentsEn from '../../src/locales/en-US/assignments.js'
import common from '../../src/locales/zh-CN/common.js'
import messageCenter from '../../src/locales/zh-CN/messageCenter.js'
import errors from '../../src/locales/zh-CN/errors.js'

const require = createRequire(import.meta.url)
const { JSDOM } = require('jsdom')
const { parse } = require('@vue/compiler-sfc')
const dom = new JSDOM('<!doctype html><body></body>', { url: 'http://localhost' })
for (const key of ['window', 'document', 'Document', 'Element', 'Node', 'HTMLElement', 'SVGElement']) globalThis[key] = dom.window[key]
const Vue = require('vue/dist/vue.cjs.js')
const tick = async () => { for (let i = 0; i < 4; i++) { await new Promise(resolve => setImmediate(resolve)); await Vue.nextTick() } }

const makeTranslator = (tables) => (key, params = {}, choice) => {
  const [ns, ...path] = key.split('.')
  let value = tables[ns]
  for (const part of path) value = value?.[part]
  if (typeof value !== 'string') return key
  if (value.includes(' | ')) {
    const parts = value.split(' | ')
    const idx = Number(choice) === 1 ? 0 : Math.min(1, parts.length - 1)
    value = parts[idx]
  }
  return value.replace(/\{(\w+)\}/g, (_, name) => String(params[name]))
}
const $tZh = makeTranslator({ assignments: assignmentsZh, common, messageCenter, errors })
const $tEn = makeTranslator({ assignments: assignmentsEn, common, messageCenter, errors })

const load = (file, names) => {
  const sfc = parse(readFileSync(new URL('../../src/components/' + file, import.meta.url), 'utf8')).descriptor
  const script = sfc.script.content.replace(/^import .*$/gm, '').replace('export default', 'return')
  return (deps) => ({ ...new Function(...names, script)(...names.map(n => deps[n])), template: sfc.template.content })
}
const fakeUni = () => {
  const events = [], toasts = [], handlers = new Map()
  return { events, toasts, handlers, $on: (n, f) => handlers.set(n, f), $off: n => handlers.delete(n), $emit: (...a) => events.push(a), showToast: o => toasts.push(o.title) }
}
const errorText = (error, fallback) => (error && error.message) || fallback

function mount(t, component, props) {
  const host = document.createElement('div'); document.body.append(host)
  let vm
  const app = Vue.createApp({ render: () => Vue.h(component, { ...props, ref: value => { vm = value } }) })
  app.config.globalProperties.$t = $tZh
  app.directive('awd-modal', {})
  app.mount(host)
  t.after(() => { app.unmount(); host.remove(); document.body.innerHTML = '' })
  return { host, get vm() { return vm } }
}

const Empty = { props: ['title', 'hint'], template: '<div class="empty-stub">{{ title }}</div>' }
const Panel = load('assignments/AssignmentsPanel.vue', [
  'AwdEmptyState', 'listAssignments', 'updateAssignment', 'deleteAssignment',
  'triggerSentence', 'lastRunText', 'monthSpendText', 'matterMonthSpendText',
  'stateLabel', 'capFromInput', 'capToInput', 'showDialog', 'errorText',
  'setGlobalOverlay', 'getAppLanguage', 'uni', 'requireRecharge',
])
const Detail = load('messages/AssignmentEntryDetail.vue', [
  'ICONS', 'getAssignmentEntry', 'decideAssignmentEntry', 'retryAssignmentEntry',
  'entryStateLabel', 'entryTriggerText', 'costText', 'shortDateTime',
  'errorText', 'getAppLanguage', 'uni', 'requireRecharge',
])

test('format: DATE_APPROACHING renders human local date (never ISO) and COMPLETED state', () => {
  assert.equal(
    format.triggerSentence({ type: 'DATE_APPROACHING', targetDate: '2027-01-15', leadDays: 3, targetLabel: '举证期限' }, $tZh, 'zh-CN'),
    '2027 年 1 月 15 日举证期限前 3 天',
  )
  assert.equal(
    format.triggerSentence({ type: 'DATE_APPROACHING', targetDate: '2027-01-15', leadDays: 3 }, $tZh, 'zh-CN'),
    '2027 年 1 月 15 日前 3 天',
  )
  assert.equal(
    format.triggerSentence({ type: 'DATE_APPROACHING', targetDate: '2027-01-15', leadDays: 0, targetLabel: '开庭' }, $tZh, 'zh-CN'),
    '2027 年 1 月 15 日开庭当天',
  )
  const enLabeled = format.triggerSentence({ type: 'DATE_APPROACHING', targetDate: '2027-01-15', leadDays: 3, targetLabel: 'Hearing' }, $tEn, 'en-US')
  assert.ok(enLabeled.includes('3 days before') && enLabeled.includes('2027') && enLabeled.includes('Hearing'), enLabeled)
  assert.ok(!enLabeled.includes('2027-01-15'), 'must never display raw ISO date')
  assert.equal(format.stateLabel({ state: 'COMPLETED' }, $tZh), '已完成')
  assert.equal(format.stateLabel({ state: 'COMPLETED' }, $tEn), 'Completed')
  assert.equal(
    format.entryTriggerText({ type: 'DATE_APPROACHING', targetDate: '2027-01-15', leadDays: 7, targetLabel: '开庭' }, $tZh, 'zh-CN'),
    '2027 年 1 月 15 日开庭前 7 天',
  )
})

test('AssignmentsPanel: displays DATE_APPROACHING human date, COMPLETED state, PROPOSE_REVISION mode, and edits date + leadDays', async t => {
  const uni = fakeUni()
  const updated = []
  const rows = [
    {
      id: 21, projectId: 3, title: '举证核查', instruction: '核查证据并准备清单',
      trigger: { type: 'DATE_APPROACHING', targetDate: '2027-01-15', leadDays: 3, targetLabel: '举证期限' },
      outputMode: 'NEW_DRAFT', state: 'ACTIVE', pausedReason: null,
      capCents: 500, capCurrency: 'USD', spentMonth: { cents: 0, currency: 'USD' }, lastRun: null,
    },
    {
      id: 22, projectId: 3, title: '开庭准备', instruction: '备好开庭材料清单',
      trigger: { type: 'DATE_APPROACHING', targetDate: '2027-01-10', leadDays: 7, targetLabel: '开庭' },
      outputMode: 'PROPOSE_REVISION', state: 'COMPLETED', pausedReason: null,
      capCents: 500, capCurrency: 'USD', spentMonth: { cents: 15, currency: 'USD' },
      lastRun: { id: 88, status: 'SUCCEEDED', decision: 'ACCEPTED', finishedAt: '2027-01-03T09:05:00' },
    },
  ]
  const api = {
    listAssignments: async () => rows,
    updateAssignment: async (id, patch) => {
      updated.push([id, patch])
      return {
        ...rows[0],
        instruction: patch.instruction,
        capCents: patch.capCents,
        trigger: { ...rows[0].trigger, targetDate: patch.targetDate, leadDays: patch.leadDays },
      }
    },
    deleteAssignment: async () => ({}),
  }
  const deps = {
    AwdEmptyState: Empty, ...format, errorText, setGlobalOverlay: () => {},
    getAppLanguage: () => 'zh-CN', showDialog: async () => ({ confirm: true }),
    requireRecharge: () => {}, uni, ...api,
  }
  const f = mount(t, Panel(deps), { projectId: '3' })
  await tick()

  const rowEls = [...f.host.querySelectorAll('.as-row')]
  assert.equal(rowEls.length, 2)
  assert.ok(rowEls[0].textContent.includes('2027 年 1 月 15 日举证期限前 3 天'))
  assert.ok(!rowEls[0].textContent.includes('2027-01-15'), 'row must not display raw ISO date')
  assert.ok(rowEls[1].textContent.includes('已完成'))
  assert.ok(rowEls[1].textContent.includes('修订建议'))
  assert.equal(rowEls[1].querySelector('.as-toggle'), null, 'completed date-approaching row hides pause/resume toggle')

  // Open edit dialog on DATE_APPROACHING row and modify date + leadDays
  rowEls[0].querySelector('.as-edit-btn').click()
  await tick()
  const dateInput = document.querySelector('#as-edit-target-date')
  const leadInput = document.querySelector('#as-edit-lead-days')
  assert.ok(dateInput && leadInput, 'edit dialog renders targetDate and leadDays controls')
  assert.equal(dateInput.value, '2027-01-15')
  assert.equal(leadInput.value, '3')

  dateInput.value = '2027-02-01'
  dateInput.dispatchEvent(new dom.window.Event('input'))
  leadInput.value = '5'
  leadInput.dispatchEvent(new dom.window.Event('input'))
  await Vue.nextTick()

  const saveBtn = [...document.querySelectorAll('.as-dialog-footer button')].find(b => b.textContent.trim() === '保存')
  saveBtn.click()
  await tick()
  assert.equal(updated.length, 1)
  assert.deepEqual(updated[0], [21, { instruction: '核查证据并准备清单', capCents: 500, targetDate: '2027-02-01', leadDays: 5 }])
  assert.ok(f.host.querySelectorAll('.as-row')[0].textContent.includes('2027 年 2 月 1 日举证期限前 5 天'))
})

test('AssignmentEntryDetail: revision proposal renders preview, openRevisions, Accept -> open-file(autoApply), Ignore -> reject without undo', async t => {
  const uni = fakeUni()
  const openedPayloads = []
  const decisions = []
  const revEntry = {
    id: 71, assignmentId: 9, assignmentTitle: '合同修订建议', projectId: 3,
    status: 'SUCCEEDED', decision: 'PENDING', outputMode: 'PROPOSE_REVISION',
    did: '已审阅《采购合同.docx》，提出 2 处修订建议，原文件未改动。',
    needs: '请打开文档查看并确认是否接受修订。',
    outputFile: null,
    revisionProposal: {
      id: 301, fileId: 44, fileName: '采购合同.docx', status: 'PENDING', editCount: 2, appliedCount: 0,
      edits: [
        { find: '违约金为合同总价的50%', replace: '违约金为合同总价的20%', reason: '违约金比例偏高' },
        { find: '卖方所在地法院管辖', replace: '合同履行地法院管辖', reason: '单方管辖失衡' },
      ],
    },
    failure: null, pausedAssignment: false,
    cost: { state: 'SETTLED', cents: 4, currency: 'USD' },
    trigger: { type: 'NEW_FILE', files: [{ id: 44, name: '采购合同.docx' }] },
    canRetry: false, createdAt: '2027-01-12T09:00:00', finishedAt: '2027-01-12T09:01:00',
  }
  const notice = { id: 'local:assignment:71', sourceId: 'assignment', title: '采购合同修订建议', sourceName: '交办', actionState: 'pending', target: { kind: 'assignment', projectId: 3, recordId: 71 } }
  const api = {
    getAssignmentEntry: async () => ({ ...revEntry }),
    decideAssignmentEntry: async (id, d) => { decisions.push([id, d]); return { ...revEntry, decision: d } },
    retryAssignmentEntry: async () => {},
  }
  const deps = { ICONS, ...format, errorText, getAppLanguage: () => 'zh-CN', uni, requireRecharge: () => {}, ...api }
  const f = mount(t, Detail(deps), { notice, onOpenFile: (p) => openedPayloads.push(p) })
  await tick()

  const text = f.host.textContent
  assert.ok(text.includes('采购合同.docx'))
  assert.ok(text.includes('2 处修订建议'))
  assert.ok(text.includes('打开查看修订'))
  assert.ok(text.includes('违约金为合同总价的50%') && text.includes('违约金为合同总价的20%'))
  assert.ok(text.includes('原文件尚未改动'))

  // Clicking document bar opens revisions without autoApply
  f.host.querySelector('.aed-revision-file').click()
  assert.deepEqual(openedPayloads[0], { fileId: 44, revisionId: 301, autoApply: false })

  // Clicking Accept on PENDING revision proposal routes through editor tracked-change flow (autoApply: true), does not mark ACCEPTED prematurely
  const btns = [...f.host.querySelectorAll('.aed-footer button')]
  assert.deepEqual(btns.map(b => b.textContent.trim()), ['接受', '忽略'])
  btns[0].click()
  await tick()
  assert.deepEqual(openedPayloads[1], { fileId: 44, revisionId: 301, autoApply: true })
  assert.equal(decisions.length, 0, 'Accept does not bypass tracked-change application')

  // Clicking Ignore discards proposal via decideAssignmentEntry(IGNORED) and notifies pendingRevisionStore
  btns[1].click()
  await tick()
  assert.deepEqual(decisions, [[71, 'IGNORED']])
  assert.ok(uni.events.some(e => e[0] === 'awd:pending-revisions-changed' && e[1]?.projectId === 3))
  assert.equal(f.host.querySelector('.aed-undo-btn'), null, 'discarded revision proposal does not show Undo')
})

test('AssignmentEntryDetail: STALE revision proposal hides Accept and shows stale notice', async t => {
  const uni = fakeUni()
  const staleEntry = {
    id: 72, assignmentId: 9, assignmentTitle: '合同修订建议', projectId: 3,
    status: 'SUCCEEDED', decision: 'PENDING', outputMode: 'PROPOSE_REVISION',
    did: '已提出修订建议。', needs: null, outputFile: null,
    revisionProposal: { id: 302, fileId: 44, fileName: '采购合同.docx', status: 'STALE', editCount: 1, appliedCount: 0, edits: [] },
    failure: null, pausedAssignment: false, cost: { state: 'NONE', cents: 0, currency: 'USD' },
    trigger: { type: 'NEW_FILE', files: [{ id: 44, name: '采购合同.docx' }] },
    canRetry: false, createdAt: '2027-01-12T09:00:00', finishedAt: '2027-01-12T09:01:00',
  }
  const notice = { id: 'local:assignment:72', sourceId: 'assignment', title: '采购合同修订建议', sourceName: '交办', actionState: 'pending', target: { kind: 'assignment', projectId: 3, recordId: 72 } }
  const api = { getAssignmentEntry: async () => staleEntry, decideAssignmentEntry: async () => ({}), retryAssignmentEntry: async () => {} }
  const f = mount(t, Detail({ ICONS, ...format, errorText, getAppLanguage: () => 'zh-CN', uni, requireRecharge: () => {}, ...api }), { notice })
  await tick()

  assert.ok(f.host.textContent.includes('文档在生成建议后已被修改'))
  const labels = [...f.host.querySelectorAll('.aed-footer button')].map(b => b.textContent.trim())
  assert.deepEqual(labels, ['打开查看修订', '忽略'])
  assert.equal(f.host.querySelector('.aed-revision-file .aed-file-name')?.getAttribute('dir'), 'auto', 'RTL bidi isolation on revision filename')
})

test('AssignmentEntryDetail (SF-4): 0-edit PROPOSE_REVISION run (status NONE, id null) uses neutral copy and openFile', async t => {
  const uni = fakeUni()
  const decisions = []
  const zeroEditEntry = {
    id: 73, assignmentId: 9, assignmentTitle: '合同修订建议', projectId: 3,
    status: 'SUCCEEDED', decision: 'PENDING', outputMode: 'PROPOSE_REVISION',
    did: '已审阅《采购合同.docx》，未发现需要修订的条款，原文件未改动。',
    needs: null, outputFile: null,
    revisionProposal: { id: null, fileId: 44, fileName: '采购合同.docx', status: 'NONE', editCount: 0, appliedCount: 0, edits: [] },
    failure: null, pausedAssignment: false, cost: { state: 'SETTLED', cents: 2, currency: 'USD' },
    trigger: { type: 'NEW_FILE', files: [{ id: 44, name: '采购合同.docx' }] },
    canRetry: false, createdAt: '2027-01-12T09:00:00', finishedAt: '2027-01-12T09:01:00',
  }
  const notice = { id: 'local:assignment:73', sourceId: 'assignment', title: '采购合同审阅', sourceName: '交办', actionState: 'pending', target: { kind: 'assignment', projectId: 3, recordId: 73 } }
  const api = {
    getAssignmentEntry: async () => ({ ...zeroEditEntry }),
    decideAssignmentEntry: async (id, d) => { decisions.push([id, d]); return { ...zeroEditEntry, decision: d } },
    retryAssignmentEntry: async () => {},
  }
  const f = mount(t, Detail({ ICONS, ...format, errorText, getAppLanguage: () => 'zh-CN', uni, requireRecharge: () => {}, ...api }), { notice })
  await tick()

  const textBefore = f.host.textContent
  assert.ok(textBefore.includes('打开文件'), '0-edit bar says openFile rather than openRevisions')
  assert.ok(!textBefore.includes('打开查看修订'), '0-edit bar must not promise revisions to review')
  assert.ok(!textBefore.includes('将以修订模式写入建议'), '0-edit entry must not show revisionDecisionNote')
  assert.ok(!textBefore.includes('草稿存于'), '0-edit entry must not claim a draft file exists')
  assert.equal(f.host.querySelector('.aed-revision-file .aed-file-name')?.getAttribute('dir'), 'auto')

  const acceptBtn = [...f.host.querySelectorAll('.aed-footer button')].find(b => b.textContent.trim() === '接受')
  assert.ok(acceptBtn)
  acceptBtn.click()
  await tick()
  assert.deepEqual(decisions, [[73, 'ACCEPTED']])
  const settledText = f.host.querySelector('.aed-settled-cue')?.textContent || ''
  assert.ok(settledText.includes('已接受'))
  assert.ok(!settledText.includes('建议已以修订模式写入原文档'), '0-edit settled cue must not falsely claim revisions were written')
  assert.ok(!settledText.includes('草稿保留在'), '0-edit settled cue must not falsely claim a draft was kept')
})
