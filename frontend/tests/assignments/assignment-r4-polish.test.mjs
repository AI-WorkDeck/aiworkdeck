// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Round-4 craft polish + PR #2451 follow-ups (item 342, dev-board#2509, #2513).
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'
import '../_lib/our-offers.mjs'
import { createRequire } from 'node:module'
import * as format from '../../src/utils/assignmentFormat.js'
import * as notice from '../../src/utils/assignmentNotice.js'
import { ICONS } from '../../src/config/icons.js'
import zh from '../../src/locales/zh-CN/assignments.js'
import en from '../../src/locales/en-US/assignments.js'
import de from '../../src/locales/de-DE/assignments.js'
import zhChat from '../../src/locales/zh-CN/chat.js'
import enChat from '../../src/locales/en-US/chat.js'
import common from '../../src/locales/zh-CN/common.js'
import messageCenter from '../../src/locales/zh-CN/messageCenter.js'
import errors from '../../src/locales/zh-CN/errors.js'

const require = createRequire(import.meta.url)
const { JSDOM } = require('jsdom')
const { parse } = require('@vue/compiler-sfc')
const dom = new JSDOM('<!doctype html><body></body>', { url: 'http://localhost' })
for (const key of ['window', 'document', 'Document', 'Element', 'Node', 'HTMLElement', 'SVGElement']) globalThis[key] = dom.window[key]
const Vue = require('vue/dist/vue.cjs.js')

const read = rel => readFileSync(new URL('../../src/' + rel, import.meta.url), 'utf8')
const tick = async () => { for (let i = 0; i < 3; i++) { await new Promise(r => setImmediate(r)); await Vue.nextTick() } }
const TABLES = { assignments: zh, common, messageCenter, errors, chat: zhChat }
const $t = (key, params = {}) => {
  const [ns, ...path] = key.split('.')
  let value = TABLES[ns]
  for (const part of path) value = value?.[part]
  if (typeof value !== 'string') return key
  return value.replace(/\{(\w+)\}/g, (_, name) => String(params[name] ?? ''))
}

test('Bug #2: ChatInterface eliminates stacked bottom dead space and keeps scrollTop=0 when content fits', async () => {
  const chatSrc = read('components/ChatInterface.vue')
  const rootSrc = read('components/AgentMessage/RootBubble.vue')

  assert.match(chatSrc, /\.conversation-turn:last-child\s*\{[^}]*margin-bottom:\s*0/, 'last conversation turn must not leave dead bottom margin')
  assert.match(chatSrc, /\.conversation-turn\s+\.message-row:last-child\s*\{[^}]*margin-bottom:\s*0/, 'last message row in a turn must not stack bottom margin')
  assert.match(chatSrc, /\.message-list-content\s*\{[^}]*padding-bottom:\s*0/, 'message-list-content must not add extra bottom padding above return-to-latest')
  const rootBoxCss = rootSrc.match(/\.root-bubble-container\s*\{[^}]*\}/)?.[0] || ''
  assert.doesNotMatch(rootBoxCss, /margin-bottom:\s*14px/, 'RootBubble must not double .message-row margin-bottom')

  // scrollToBottom stays strictly at 0 when all messages fit in the viewport
  let top = 40
  const list = {
    scrollHeight: 380,
    clientHeight: 420,
    querySelector: () => null,
    getBoundingClientRect: () => ({ top: 0, bottom: 420 }),
    get scrollTop() { return top },
    set scrollTop(v) { top = Math.max(0, Math.min(v, Math.max(0, this.scrollHeight - this.clientHeight))) },
  }
  const { useChatReadingPosition } = await import('../../src/composables/useChatReadingPosition.js')
  const { scrollToBottom } = useChatReadingPosition(Vue.ref(list), Vue.ref(null))
  scrollToBottom()
  await Vue.nextTick()
  assert.equal(list.scrollTop, 0, 'scrollTop must stay 0 when content fits inside viewport')
})

test('Bug #3 & SF-5: running status strip uses clean two-line layout without ... or 新..., synced across all 20 locales', async () => {
  const chatSrc = read('components/ChatInterface.vue')
  assert.match(chatSrc, /class="assign-activity-sub"/, 'status strip renders standing rule title on its own subtle second line so it is never crushed to 新...')
  assert.doesNotMatch(chatSrc, /text \+= ` · \$\{act\.title\}`/, 'must not append rule title after ellipsis on single line')

  const localeDir = new URL('../../src/locales/', import.meta.url)
  const locales = readdirSync(localeDir, { withFileTypes: true }).filter(d => d.isDirectory()).map(d => d.name)
  assert.equal(locales.length, 20, 'expected all 20 locales')
  for (const loc of locales) {
    const mod = (await import(`../../src/locales/${loc}/assignments.js`)).default
    const w = mod.activity?.waitingFile || ''
    const r = mod.activity?.runningFile || ''
    assert.ok(w.includes('{file}'), `${loc} waitingFile missing {file}: ${w}`)
    assert.ok(r.includes('{file}'), `${loc} runningFile missing {file}: ${r}`)
    assert.doesNotMatch(w, /[…\.]{1,3}$|《\{file\}》/, `${loc} waitingFile must drop trailing ellipsis and book-title quotes: ${w}`)
    assert.doesNotMatch(r, /[…\.]{1,3}$|《\{file\}》/, `${loc} runningFile must drop trailing ellipsis and book-title quotes: ${r}`)
    assert.ok(w.length <= 42 && r.length <= 42, `${loc} activity labels should stay compact: waiting=${w} running=${r}`)
  }
  assert.equal(zh.activity.waitingFile, '准备中：{file}')
  assert.equal(zh.activity.runningFile, '处理中：{file}')
})

test('Bug #4 & SF-1 & SF-2: draft pill has clear open cue, 1-line plain footnote, emits loaded, and RTL-safe remarks padding', async t => {
  const detailSrc = read('components/messages/AssignmentEntryDetail.vue')
  const paneSrc = read('components/messages/MessageCenterPane.vue')

  // Bug #4: clickable open cue + single concise reassurance line
  assert.match(detailSrc, /class="aed-file-open"/, 'draft file pill renders unmistakable open cue')
  assert.equal(zh.entry.decisionNote, '原文件未改动，草稿存于“AI 助手文件/交办”')
  assert.doesNotMatch(zh.entry.decisionNote, /“接受”表示/, 'must not use PRD boilerplate')
  assert.ok(zh.entry.openDraft && en.entry.openDraft, 'openDraft localized')

  // SF-2: RTL-safe logical padding on .aed-remarks
  const remarksCss = detailSrc.match(/\.aed-remarks\s*\{[^}]*\}/)?.[0] || ''
  assert.match(remarksCss, /padding-inline-start:\s*12px/, 'remarks uses logical inline-start padding for RTL')
  assert.doesNotMatch(remarksCss, /padding:\s*2px 0 2px 12px/, 'must not use physical left padding with logical border-inline-start')

  // SF-1: AssignmentEntryDetail emits loaded after entry populates; MessageCenterPane restores scroll on @loaded
  assert.match(detailSrc, /emits:\s*\[[^\]]*'loaded'/, 'AssignmentEntryDetail declares loaded emit')
  assert.match(paneSrc, /@loaded="onAssignmentEntryLoaded"/, 'MessageCenterPane listens to @loaded to avoid async scroll race')

  const sfc = parse(detailSrc).descriptor
  const script = sfc.script.content.replace(/^import .*$/gm, '').replace('export default', 'return')
  const names = ['ICONS', 'getAssignmentEntry', 'decideAssignmentEntry', 'retryAssignmentEntry', 'entryStateLabel', 'entryTriggerText', 'costText', 'shortDateTime', 'errorText', 'getAppLanguage', 'uni', 'requireRecharge']
  const baseEntry = { id: 41, assignmentId: 5, assignmentTitle: '新文件摘要与风险清单', projectId: 3, status: 'SUCCEEDED', decision: 'PENDING', did: '梳理了五项抗辩理由。', needs: '请核实维修记录。', outputFile: { id: 88, name: '答辩状摘要（草稿）.docx' }, cost: { state: 'SETTLED', cents: 8, currency: 'USD' }, trigger: { type: 'NEW_FILE', files: [{ id: 7, name: '被告答辩状.docx' }] }, createdAt: '2026-12-20T04:34:00Z', finishedAt: '2026-12-20T04:34:00Z' }
  const deps = { ICONS, ...format, errorText: (_, f) => f, getAppLanguage: () => 'zh-CN', uni: { $emit() {}, showToast() {} }, requireRecharge: () => {}, getAssignmentEntry: async () => ({ ...baseEntry }), decideAssignmentEntry: async (id, decision) => ({ ...baseEntry, decision }), retryAssignmentEntry: async () => {} }
  const Comp = { ...new Function(...names, script)(...names.map(n => deps[n])), template: sfc.template.content }
  let loadedCount = 0
  const host = document.createElement('div'); document.body.append(host)
  const app = Vue.createApp({ render: () => Vue.h(Comp, { notice: { id: 'local:assignment:41', sourceId: 'assignment', title: '被告答辩状-摘要与风险清单', sourceName: '交办', actionState: 'pending', target: { kind: 'assignment', projectId: 3, recordId: 41 } }, onLoaded: () => { loadedCount++ } }) })
  app.config.globalProperties.$t = $t
  app.mount(host)
  t.after(() => { app.unmount(); host.remove() })
  await tick()
  assert.equal(loadedCount, 1, 'AssignmentEntryDetail emits loaded once entry renders')
  assert.ok(host.querySelector('.aed-file-open')?.textContent.includes('打开'), 'draft pill displays 打开 cue')
})

test('Bug #5: LibreOfficeEditor applies initial fit-to-width BEFORE revealing canvas (ready=true)', () => {
  const editorSrc = read('components/LibreOfficeEditor.vue')
  assert.match(editorSrc, /async fitInitialPaneWidth\(/, 'LibreOfficeEditor defines bounded initial fit-to-width helper')
  const finishBlock = editorSrc.slice(editorSrc.indexOf('if (!this.docLoadFailed) await this.prepareInitialChrome()'), editorSrc.indexOf('this.$emit(\'ready\', this.executor)'))
  assert.match(finishBlock, /await this\.fitInitialPaneWidth\(/, 'initial fit-to-width is awaited before ready=true')
  assert.ok(finishBlock.indexOf('await this.fitInitialPaneWidth(') < finishBlock.indexOf('this.ready = true'),
    'fitInitialPaneWidth must complete before this.ready = true lifts the loading overlay')
})

test('Bug #6 & N-4: natural lawyer-facing spend copy and German KI-Assistent-Dateien consistency', () => {
  assert.equal(zh.month.matterTotal, '本月交办花费 {spent}')
  assert.equal(zh.month.ofCap, '本月已花 {spent} / 上限 {cap}')
  assert.doesNotMatch(zh.month.matterTotal, /运行/)
  assert.doesNotMatch(zh.month.ofCap, /运行/)
  assert.match(en.month.ofCap, /Spent/i)
  assert.doesNotMatch(en.month.ofCap, /^Runs this month/i)
  assert.match(de.entry.acceptedToast, /KI-Assistent-Dateien/)
  assert.match(de.entry.acceptedCue, /KI-Assistent-Dateien/)
  assert.doesNotMatch(de.entry.acceptedToast, /AI Assistant Files/)
})

test('Bug #7: ignored entry supports undo back to PENDING and MessageCenterPane avoids stuck card beside empty pending list', async t => {
  const detailSrc = read('components/messages/AssignmentEntryDetail.vue')
  const paneSrc = read('components/messages/MessageCenterPane.vue')
  assert.match(paneSrc, /settledNotice/, 'MessageCenterPane transitions cleanly to a settled state when last pending item is resolved')

  const sfc = parse(detailSrc).descriptor
  const script = sfc.script.content.replace(/^import .*$/gm, '').replace('export default', 'return')
  const names = ['ICONS', 'getAssignmentEntry', 'decideAssignmentEntry', 'retryAssignmentEntry', 'entryStateLabel', 'entryTriggerText', 'costText', 'shortDateTime', 'errorText', 'getAppLanguage', 'uni', 'requireRecharge']
  const calls = []
  const baseEntry = { id: 41, assignmentId: 5, assignmentTitle: '新文件摘要与风险清单', projectId: 3, status: 'SUCCEEDED', decision: 'IGNORED', did: '梳理了五项抗辩理由。', needs: '请核实维修记录。', outputFile: { id: 88, name: '答辩状摘要（草稿）.docx' }, cost: { state: 'SETTLED', cents: 8, currency: 'USD' }, trigger: { type: 'NEW_FILE', files: [{ id: 7, name: '被告答辩状.docx' }] }, createdAt: '2026-12-20T04:34:00Z', finishedAt: '2026-12-20T04:34:00Z' }
  const deps = { ICONS, ...format, errorText: (_, f) => f, getAppLanguage: () => 'zh-CN', uni: { $emit() {}, showToast() {} }, requireRecharge: () => {}, getAssignmentEntry: async () => ({ ...baseEntry }), decideAssignmentEntry: async (id, decision) => { calls.push([id, decision]); return { ...baseEntry, decision } }, retryAssignmentEntry: async () => {} }
  const Comp = { ...new Function(...names, script)(...names.map(n => deps[n])), template: sfc.template.content }
  const decidedEvents = []
  const host = document.createElement('div'); document.body.append(host)
  const app = Vue.createApp({ render: () => Vue.h(Comp, { notice: { id: 'local:assignment:41', sourceId: 'assignment', title: '被告答辩状-摘要与风险清单', sourceName: '交办', actionState: 'cancelled', target: { kind: 'assignment', projectId: 3, recordId: 41 } }, onDecided: e => decidedEvents.push(e) }) })
  app.config.globalProperties.$t = $t
  app.mount(host)
  t.after(() => { app.unmount(); host.remove() })
  await tick()

  const undoBtn = host.querySelector('.aed-undo-btn')
  assert.ok(undoBtn, 'ignored entry exposes an inline undo button')
  undoBtn.click()
  await tick()
  assert.deepEqual(calls, [[41, 'PENDING']])
  assert.deepEqual(decidedEvents, [{ id: 41, decision: 'PENDING' }])
  assert.equal(host.querySelectorAll('.aed-footer button').length, 2, 'undoing restores 接受 and 忽略 buttons')
})

test('Bug #10 & Bug #12: AssignmentsPanel has single 返回对话 exit and avoids sticky pointer focus ring on toggle', async t => {
  const panelSrc = read('components/assignments/AssignmentsPanel.vue')
  assert.doesNotMatch(panelSrc, /class="as-close-btn"/, 'AssignmentsPanel sub-view header must not duplicate × beside 返回对话')
  assert.match(panelSrc, /:focus:not\(:focus-visible\)\s*\{\s*outline:\s*none/, 'pointer clicks must not leave sticky focus outline')

  const sfc = parse(panelSrc).descriptor
  const script = sfc.script.content.replace(/^import .*$/gm, '').replace('export default', 'return')
  const Empty = { props: ['title', 'hint'], template: '<div />' }
  const names = ['AwdEmptyState', 'listAssignments', 'updateAssignment', 'deleteAssignment', 'triggerSentence', 'lastRunText', 'monthSpendText', 'matterMonthSpendText', 'stateLabel', 'capFromInput', 'capToInput', 'showDialog', 'errorText', 'setGlobalOverlay', 'getAppLanguage', 'uni', 'requireRecharge']
  const row = { id: 5, projectId: 3, title: '来件摘要', instruction: '先出摘要', trigger: { type: 'NEW_FILE' }, state: 'ACTIVE', pausedReason: null, capCents: 500, capCurrency: 'USD', spentMonth: { cents: 8, currency: 'USD', pending: false, estimate: false }, lastRun: null }
  const deps = { AwdEmptyState: Empty, ...format, errorText: (_, f) => f, setGlobalOverlay: () => {}, getAppLanguage: () => 'zh-CN', showDialog: async () => ({ confirm: true }), requireRecharge: () => {}, uni: { $on() {}, $off() {}, $emit() {}, showToast() {} }, listAssignments: async () => [row], updateAssignment: async (id, patch) => ({ ...row, ...patch, pausedReason: patch.state === 'PAUSED' ? 'USER' : null }), deleteAssignment: async () => ({}) }
  const Comp = { ...new Function(...names, script)(...names.map(n => deps[n])), template: sfc.template.content }
  const host = document.createElement('div'); document.body.append(host)
  const app = Vue.createApp({ render: () => Vue.h(Comp, { projectId: '3' }) })
  app.config.globalProperties.$t = $t
  app.directive('awd-modal', {})
  app.mount(host)
  t.after(() => { app.unmount(); host.remove() })
  await tick()

  const toggle = host.querySelector('.as-toggle')
  toggle.focus()
  // Simulate mouse click (detail=1): button should blur so no sticky focus ring stays on 恢复
  toggle.dispatchEvent(new dom.window.MouseEvent('click', { bubbles: true, detail: 1 }))
  await tick()
  assert.notEqual(document.activeElement, toggle, 'pointer click on 暂停/恢复 must blur so focus ring does not stick')
})

test('Bug #11 & SF-3: clock icon sits in window-actions group, empty state shows standing-rule hint, projectNameOverflow uses ResizeObserver', () => {
  const chatSrc = read('components/ChatInterface.vue')
  const windowActions = chatSrc.slice(chatSrc.indexOf('<view class="header-window-actions">'), chatSrc.indexOf('<view class="chat-header-tools-row">'))
  const toolsRow = chatSrc.slice(chatSrc.indexOf('<view class="chat-header-tools-row">'), chatSrc.indexOf('class="assign-activity-strip"'))
  assert.match(windowActions, /toggle-history/, 'clock history icon belongs in top window-actions icon group')
  assert.doesNotMatch(toolsRow, /toggle-history/, 'tools row holds only text pills (交办 / 记忆), no stray unlabeled icon')

  // Empty state standing-instruction quick task
  assert.match(chatSrc, /homeTaskStanding/, 'ChatInterface empty-state homeTasks includes standing-instruction example when assignmentsAvailable')
  assert.ok(zhChat.homeTaskStanding && zhChat.homeTaskStandingDesc && zhChat.homeTaskStandingPrompt)
  assert.ok(enChat.homeTaskStanding && enChat.homeTaskStandingDesc && enChat.homeTaskStandingPrompt)

  // SF-3: ResizeObserver + onMounted sync for projectNameOverflow
  assert.match(chatSrc, /projectNameObserver/, 'projectNameOverflow observes width changes via ResizeObserver')
})

test('Bug #13: floating 审 N review ball reserves bottom canvas clearance so it never overlaps .docx text', async t => {
  const html = read('zetaoffice/editor.html')
  assert.match(html, /height:\s*calc\(100%\s*-\s*var\(--awd-cover-bottom,\s*0px\)\)/, 'editor.html reserves --awd-cover-bottom below #qtcanvas')

  const { attachInlineReview } = await import('../../src/composables/zetaOfficeInlineReview.js')
  const subDom = new JSDOM('<canvas></canvas><input><div class="awd-wa-panel" hidden></div>', { pretendToBeVisual: true, url: 'https://guest.test/' })
  const doc = subDom.window.document
  let receive
  const reserved = []
  const api = attachInlineReview({
    canvas: doc.querySelector('canvas'),
    input: doc.querySelector('input'),
    language: 'zh-CN',
    onReserveBottom: px => reserved.push(px),
    execute: async () => ({ success: true, available: false }),
    transport: { subscribe(fn) { receive = fn; return () => {} }, send() {} },
  })
  t.after(() => { api.destroy(); subDom.window.close() })

  receive({ __lo: 'lo-relay', type: 'inline-review-state', session: 's1', ai: true, hidden: false, writable: true, status: 'ready', deepStatus: 'idle', revision: 1, findings: [{ id: '1', paragraphIndex: 0, start: 0, end: 2 }] })
  assert.ok(reserved.at(-1) >= 32, `visible default ball must reserve bottom clearance (got ${reserved.at(-1)})`)

  receive({ __lo: 'lo-relay', type: 'inline-review-state', session: 's1', ai: true, hidden: true, writable: true, status: 'ready', deepStatus: 'idle', revision: 1, findings: [] })
  assert.equal(reserved.at(-1), 0, 'docked ball releases bottom clearance')
})

test('SF-4: stopMessageCenterBadge and !assignmentsAvailable reset waiting tracking fields', async () => {
  const src = read('pages/project-overview/messageCenterTab.js')
    .replace(/^import .*$/gm, '').replace('export const messageCenterTabMethods =', 'return')
  const names = ['messageCenterRequest', 'messageCenterIdentity', 'document', 'uni', 'ACCOUNT_CHANGED_EVENT', 'messageBadgeCount',
    'listAssignments', 'takeNewAssignmentNotices', 'isFailedAssignmentNotice', 'showActionToast', 'isUnreadableAssignmentNotice', 'assignmentTriggerLabel',
    'dismissActionToasts']
  const methods = new Function(...names, src)(
    async () => ({}), () => 'id', { hidden: false, addEventListener() {}, removeEventListener() {} },
    { $on() {}, $off() {}, $emit() {} }, 'account-changed', notice.messageBadgeCount,
    async () => [], notice.takeNewAssignmentNotices, notice.isFailedAssignmentNotice, () => {},
    notice.isUnreadableAssignmentNotice, notice.assignmentTriggerLabel, () => {}
  )
  const vm = {
    projectId: 3, assignmentsAvailable: false, assignmentsRunning: true, assignmentsWaiting: { count: 1 }, assignmentsActivity: { phase: 'waiting' },
    _assignmentWaitingSince: '2026-12-20T00:00:00Z', _assignmentWaitingTarget: 'a.docx', _assignmentActiveRunId: 9,
  }
  for (const [k, v] of Object.entries(methods)) vm[k] = v.bind(vm)
  await vm.refreshAssignmentRuns()
  assert.equal(vm._assignmentWaitingSince, null)
  assert.equal(vm._assignmentWaitingTarget, '')
  assert.equal(vm._assignmentActiveRunId, null)

  vm._assignmentWaitingSince = '2026-12-20T00:00:00Z'
  vm._assignmentWaitingTarget = 'b.docx'
  vm._assignmentActiveRunId = 12
  vm.stopMessageCenterBadge()
  assert.equal(vm._assignmentWaitingSince, null)
  assert.equal(vm._assignmentWaitingTarget, '')
  assert.equal(vm._assignmentActiveRunId, null)
})

test('PR #2460 SF-2: retrying FAILED entry emits retried:true and suppresses 已忽略 + 撤销', async t => {
  const detailSrc = read('components/messages/AssignmentEntryDetail.vue')
  const paneSrc = read('components/messages/MessageCenterPane.vue')

  const sfc = parse(detailSrc).descriptor
  const script = sfc.script.content.replace(/^import .*$/gm, '').replace('export default', 'return')
  const names = ['ICONS', 'getAssignmentEntry', 'decideAssignmentEntry', 'retryAssignmentEntry', 'entryStateLabel', 'entryTriggerText', 'costText', 'shortDateTime', 'errorText', 'getAppLanguage', 'uni', 'requireRecharge']
  const failedPending = { id: 52, assignmentId: 5, assignmentTitle: '新文件摘要', projectId: 3, status: 'FAILED', decision: 'PENDING', canRetry: true, failure: { code: 'MODEL_ERROR', message: '模型调用失败' }, cost: { state: 'SETTLED', cents: 0, currency: 'USD' }, trigger: { type: 'NEW_FILE', files: [{ id: 7, name: '被告答辩状.docx' }] }, createdAt: '2026-12-20T04:34:00Z', finishedAt: '2026-12-20T04:34:00Z' }
  const decidedEvents = []
  let retriedId = null
  const deps = { ICONS, ...format, errorText: (_, f) => f, getAppLanguage: () => 'zh-CN', uni: { $emit() {}, showToast() {} }, requireRecharge: () => {}, getAssignmentEntry: async () => ({ ...failedPending }), decideAssignmentEntry: async () => ({}), retryAssignmentEntry: async id => { retriedId = id } }
  const Comp = { ...new Function(...names, script)(...names.map(n => deps[n])), template: sfc.template.content }
  const host = document.createElement('div'); document.body.append(host)
  const app = Vue.createApp({ render: () => Vue.h(Comp, { notice: { id: 'local:assignment:52', sourceId: 'assignment', title: '运行失败', sourceName: '交办', actionState: 'pending', target: { kind: 'assignment', projectId: 3, recordId: 52 } }, onDecided: e => decidedEvents.push(e) }) })
  app.config.globalProperties.$t = $t
  app.mount(host)
  t.after(() => { app.unmount(); host.remove() })
  await tick()

  const retryBtn = [...host.querySelectorAll('.aed-footer button')].find(b => b.textContent.includes('重试'))
  assert.ok(retryBtn, 'FAILED pending entry shows 重试 button')
  retryBtn.click()
  await tick()
  assert.equal(retriedId, 52)
  assert.deepEqual(decidedEvents, [{ id: 52, decision: 'IGNORED', retried: true }], 'retry emits retried:true so MessageCenterPane does not show 已忽略 + 撤销')

  // Superseded FAILED entry viewed later under 全部通知 (retried local state reset) must NOT show 撤销
  const supersededHost = document.createElement('div'); document.body.append(supersededHost)
  const deps2 = { ...deps, getAssignmentEntry: async () => ({ ...failedPending, decision: 'IGNORED' }) }
  const Comp2 = { ...new Function(...names, script)(...names.map(n => deps2[n])), template: sfc.template.content }
  const app2 = Vue.createApp({ render: () => Vue.h(Comp2, { notice: { id: 'local:assignment:52', sourceId: 'assignment', title: '运行失败', sourceName: '交办', actionState: 'cancelled', target: { kind: 'assignment', projectId: 3, recordId: 52 } } }) })
  app2.config.globalProperties.$t = $t
  app2.mount(supersededHost)
  t.after(() => { app2.unmount(); supersededHost.remove() })
  await tick()
  assert.equal(supersededHost.querySelector('.aed-undo-btn'), null, 'superseded FAILED entry must not expose 撤销')

  // MessageCenterPane: settledNotice for retried entry uses RETRIED (not IGNORED) and hides undo button
  assert.match(paneSrc, /onAssignmentDecided\(notice,\s*\{\s*decision,\s*retried\s*=\s*false\b/, 'onAssignmentDecided accepts retried flag')
  assert.match(paneSrc, /settledNotice\.decision\s*===\s*'RETRIED'/, 'settledNotice renders retried copy instead of 已忽略')
})

test('PR #2460 SF-3 & N-1: resetAccount clears settledNotice/_pendingScrollRestore; RTL chevron flip and logical back-btn padding', () => {
  const paneSrc = read('components/messages/MessageCenterPane.vue')
  const detailSrc = read('components/messages/AssignmentEntryDetail.vue')
  const panelSrc = read('components/assignments/AssignmentsPanel.vue')

  const resetLine = paneSrc.match(/resetAccount\(\)\s*\{[^}]*\}/)?.[0] || ''
  assert.match(resetLine, /this\.settledNotice\s*=\s*null/, 'resetAccount must clear settledNotice')
  assert.match(resetLine, /this\._pendingScrollRestore\s*=\s*false/, 'resetAccount must clear _pendingScrollRestore')

  // N-1: RTL chevron flip + logical padding on .as-back-btn
  assert.match(detailSrc, /\[dir="rtl"\][^{]*\.aed-file-chevron\s*\{[^}]*transform:\s*scaleX\(-1\)/, '.aed-file-chevron must flip in RTL')
  assert.match(detailSrc, /\.aed-file-chevron\s*\{[^}]*display:\s*inline-block/, '.aed-file-chevron must be inline-block so scaleX(-1) applies')
  const backBtnCss = panelSrc.match(/\.as-back-btn\s*\{[^}]*\}/)?.[0] || ''
  assert.match(backBtnCss, /padding-block:\s*3px;\s*padding-inline:\s*4px 8px;/, '.as-back-btn uses logical padding')
  assert.doesNotMatch(backBtnCss, /padding:\s*3px 8px 3px 4px;/, '.as-back-btn must not use physical padding')
})
