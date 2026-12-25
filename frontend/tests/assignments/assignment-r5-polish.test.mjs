// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Round-5 final craft polish regressions (item 342, dev-board#2509).
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync, existsSync } from 'node:fs'
import '../_lib/our-offers.mjs'
import { createRequire } from 'node:module'
import * as format from '../../src/utils/assignmentFormat.js'
import { ICONS } from '../../src/config/icons.js'
import zh from '../../src/locales/zh-CN/assignments.js'
import en from '../../src/locales/en-US/assignments.js'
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
const TABLES = { assignments: zh, common, messageCenter, errors }
const $t = (key, params = {}) => {
  const [ns, ...path] = key.split('.')
  let value = TABLES[ns]
  for (const part of path) value = value?.[part]
  if (typeof value !== 'string') return key
  return value.replace(/\{(\w+)\}/g, (_, name) => String(params[name] ?? ''))
}

function evalComponentScript(rel, overrides = {}) {
  const source = read(rel)
  const script = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>'))
  const imports = [...script.matchAll(/^import\s+([\s\S]*?)\s+from\s+'[^']+'\s*;?\s*$/gm)]
  const names = imports.flatMap(([, clause]) => {
    const named = clause.match(/\{([\s\S]*?)\}/)?.[1].split(',').map(s => s.trim().split(/\s+as\s+/).at(-1)).filter(Boolean) || []
    const defaultName = clause.replace(/\{[\s\S]*?\}/, '').replace(/,/g, '').trim()
    return defaultName ? [...named, defaultName] : named
  })
  const body = script.replace(/^import\s[\s\S]*?from\s+'[^']+'\s*;?\s*$/gm, '').replace('export default', 'return')
  return new Function(...names, body)(...names.map(n => overrides[n] ?? (() => {})))
}

test('P1 #1: Writer view prefs default ruler off for clean scroll viewport without ruler/glyph collision, while preserving explicit saved ruler=true', async () => {
  let saved = ''
  globalThis.uni = { getStorageSync: () => saved, setStorageSync: (_, v) => { saved = v } }
  const { readViewPrefs, getWriterViewOptions } = await import('../../src/utils/editorViewPrefs.js')
  assert.equal(readViewPrefs().ruler, false, 'default ruler must be false so scrolled .docx text never collides with LOWA Qt ruler tab-stop ticks')
  assert.equal(getWriterViewOptions().ruler, false)

  saved = JSON.stringify({ ruler: true, formattingMarks: false })
  assert.equal(readViewPrefs().ruler, true, 'explicit user preference ruler=true must be preserved')
  assert.equal(getWriterViewOptions().ruler, true)
})

test('P1 #1 & P1 #2: LibreOfficeEditor applies initial view options, fits width, and pre-fetches toolbar UI state before revealing canvas', async () => {
  const commands = []
  const editorOpts = evalComponentScript('components/LibreOfficeEditor.vue', {
    getWriterViewOptions: () => ({ formattingMarks: false, ruler: false, textBoundaries: false, bookmarks: false }),
  })
  const vm = {
    ...editorOpts.methods,
    ready: false,
    chromeInitialized: false,
    chromeInitFailed: false,
    initialToolbarState: null,
    file: { id: 42, name: 'draft.docx' },
    docKind: 'writer',
    docLoadFailed: false,
    statusKey: 'loadingDoc',
    uiRefreshKey: 0,
    $refs: {},
    executor: {
      async executeCommand(action, params) {
        commands.push({ action, params })
        if (action === 'set_chrome') return { success: true, applied: { menubar: false, statusbar: false, toolbars: { standardbar: false } } }
        if (action === 'set_view_options') return { success: true, ruler: false, formattingMarks: false }
        if (action === 'set_zoom') return { success: true, zoom: 86, fitted: true }
        if (action === 'get_ui_state') return { success: true, character: { font: '楷体_GB2312', size: 12 }, paragraph: { styleName: 'Standard' }, selection: {}, view: { zoom: 86, ruler: false } }
        return { success: true }
      },
    },
    async loadDocument() {},
    $emit() {},
    initEvidence() {},
    initWritingAssistance() {},
    appendLog() {},
  }

  await vm.finishDocLoad()
  assert.equal(vm.ready, true)
  const actions = commands.map(c => c.action)
  assert.deepEqual(actions, ['set_chrome', 'set_view_options', 'set_zoom', 'get_ui_state'],
    'initial open must hide chrome -> apply view prefs (ruler=false) -> fit width -> prefetch toolbar state before ready=true')
  assert.equal(commands[1].params.ruler, false)
  assert.deepEqual(commands[2].params, { fit: 'width' })
  assert.equal(vm.initialToolbarState?.view?.zoom, 86)
  assert.equal(vm.initialToolbarState?.character?.font, '楷体_GB2312')

  const editorSrc = read('components/LibreOfficeEditor.vue')
  assert.match(editorSrc, /:initial-state="initialToolbarState"/, 'LibreOfficeEditor passes initialToolbarState to EditorToolbar')

  const toolbarOpts = evalComponentScript('components/EditorToolbar.vue')
  const seeded = toolbarOpts.data.call({ initialState: vm.initialToolbarState })
  assert.equal(seeded.state.view.zoom, 86, 'EditorToolbar frame 1 renders settled 86% zoom, not 100%')
  assert.equal(seeded.state.character.font, '楷体_GB2312', 'EditorToolbar frame 1 renders actual font, not 字体 placeholder')
  assert.equal(seeded.state.paragraph.styleName, 'Standard', 'EditorToolbar frame 1 renders actual style, not 段落样式 placeholder')
})

test('P1 #3: post-accept MessageCenterPane avoids duplicate 查看全部通知 button, trims redundant 已接受 prefix, and offers 打开文件', async t => {
  const paneSrc = read('components/messages/MessageCenterPane.vue')
  assert.ok(zh.entry.acceptedSub, 'zh-CN assignments.entry.acceptedSub exists')
  assert.doesNotMatch(zh.entry.acceptedSub, /^已接受/, 'acceptedSub must not repeat 已接受 prefix under 已接受 heading')
  assert.ok(zh.entry.openFile && en.entry.openFile, 'openFile localized')

  // Mount real MessageCenterPane and trigger onAssignmentDecided for last pending item with output file
  const sfc = parse(paneSrc).descriptor
  const script = sfc.script.content.replace(/^import .*$/gm, '').replace('export default', 'return')
  const names = ['mentionsAssistant', 'getCurrentUser', 'MessageConversationPane', 'AssignmentEntryDetail',
    'messageCenterRequest', 'messageCenterIdentity', 'normalizeMessageTarget', 'isFailedAssignmentNotice',
    'assignmentTriggerLabel', 'requireAccount', 'ACCOUNT_CHANGED_EVENT', 'uni']
  const notice = { id: 'local:assignment:41', sourceId: 'assignment', title: '被告答辩状-摘要与风险清单', body: '已生成草稿', sourceName: '交办', actionState: 'pending', target: { kind: 'assignment', projectId: 3, recordId: 41 } }
  const openedTargets = []
  const deps = {
    mentionsAssistant: () => false,
    getCurrentUser: () => ({ id: 1, role: 'LAWYER' }),
    MessageConversationPane: { template: '<div />' },
    AssignmentEntryDetail: { props: ['notice', 'suppressAcceptToast'], template: '<div class="aed-stub" />' },
    messageCenterRequest: async (op) => {
      if (op === 'list') return { conversations: [], notifications: [notice], counts: { pending: 1, unreadNotifications: 1, unreadMessages: 0 }, projects: [] }
      if (op === 'target') return { target: notice.target }
      return {}
    },
    messageCenterIdentity: () => 'u1',
    normalizeMessageTarget: x => x,
    isFailedAssignmentNotice: () => false,
    assignmentTriggerLabel: () => '',
    requireAccount: async () => false,
    ACCOUNT_CHANGED_EVENT: 'account-changed',
    uni: { $on() {}, $off() {}, $emit() {} },
  }
  const Comp = { ...new Function(...names, script)(...names.map(n => deps[n])), template: sfc.template.content }
  const host = document.createElement('div'); document.body.append(host)
  const app = Vue.createApp({
    render: () => Vue.h(Comp, {
      currentProjectId: '3',
      startWhereNeeded: true,
      openTarget: async (target, id) => { openedTargets.push([target, id]); return true },
    }),
  })
  app.config.globalProperties.$t = $t
  const vm = app.mount(host)
  t.after(() => { app.unmount(); host.remove() })
  await tick()

  // Select pending notice, then settle it as ACCEPTED with hasOutputFile: true
  const pane = vm.$.subTree.component.proxy
  pane.category = 'pending'
  pane.selection = notice.id
  await tick()
  pane.onAssignmentDecided(notice, { decision: 'ACCEPTED', hasOutputFile: true })
  await tick()

  const viewAllBtns = [...host.querySelectorAll('button')].filter(b => b.textContent.includes('查看全部通知'))
  assert.equal(viewAllBtns.length, 1, `must not render duplicate side-by-side 查看全部通知 buttons (found ${viewAllBtns.length})`)
  const settled = host.querySelector('.center-settled')
  assert.ok(settled, 'settled card renders')
  assert.ok(!settled.textContent.includes('已接受 ·'), 'settled card must not repeat 已接受 · under 已接受 heading')
  const openBtn = [...settled.querySelectorAll('button')].find(b => b.textContent.includes('打开文件'))
  assert.ok(openBtn, 'settled accepted card offers 打开文件 button')
  openBtn.click()
  await tick()
  assert.equal(openedTargets.length, 1, 'clicking 打开文件 opens the accepted draft')
})

test('P1 #4(b): AssignmentEntryDetail wraps trailing parenthesized suffix + extension in a non-breaking span', async t => {
  assert.equal(typeof format.splitFilenameSuffix, 'function', 'splitFilenameSuffix exported from assignmentFormat.js')
  assert.deepEqual(format.splitFilenameSuffix('被告答辩状-摘要与风险清单（草稿）.docx'), {
    stem: '被告答辩状-摘要与风险清单',
    tail: '（草稿）.docx',
  })
  assert.deepEqual(format.splitFilenameSuffix('Defense Summary (Draft).docx'), {
    stem: 'Defense Summary ',
    tail: '(Draft).docx',
  })
  assert.deepEqual(format.splitFilenameSuffix('普通合同.docx'), {
    stem: '普通合同',
    tail: '.docx',
  })

  const detailSrc = read('components/messages/AssignmentEntryDetail.vue')
  assert.match(detailSrc, /\.aed-file-tail\s*\{[^}]*white-space:\s*nowrap/, '.aed-file-tail prevents mid-parentheses break')

  const sfc = parse(detailSrc).descriptor
  const script = sfc.script.content.replace(/^import .*$/gm, '').replace('export default', 'return')
  const names = ['ICONS', 'getAssignmentEntry', 'decideAssignmentEntry', 'retryAssignmentEntry', 'entryStateLabel', 'entryTriggerText', 'costText', 'shortDateTime', 'splitFilenameSuffix', 'errorText', 'getAppLanguage', 'uni', 'requireRecharge']
  const baseEntry = { id: 41, assignmentId: 5, assignmentTitle: '新文件摘要', projectId: 3, status: 'SUCCEEDED', decision: 'PENDING', did: '梳理了要点。', needs: '请核实。', outputFile: { id: 88, name: '被告答辩状-摘要与风险清单（草稿）.docx' }, cost: { state: 'SETTLED', cents: 12, currency: 'USD' }, trigger: { type: 'NEW_FILE', files: [{ id: 7, name: '被告答辩状.docx' }] }, createdAt: '2026-12-20T04:34:00Z', finishedAt: '2026-12-20T04:34:00Z' }
  const deps = { ICONS, ...format, errorText: (_, f) => f, getAppLanguage: () => 'zh-CN', uni: { $emit() {}, showToast() {} }, requireRecharge: () => {}, getAssignmentEntry: async () => ({ ...baseEntry }), decideAssignmentEntry: async () => ({}), retryAssignmentEntry: async () => {} }
  const Comp = { ...new Function(...names, script)(...names.map(n => deps[n])), template: sfc.template.content }
  const host = document.createElement('div'); document.body.append(host)
  const app = Vue.createApp({ render: () => Vue.h(Comp, { notice: { id: 'local:assignment:41', sourceId: 'assignment', title: '被告答辩状-摘要与风险清单', sourceName: '交办', actionState: 'pending', target: { kind: 'assignment', projectId: 3, recordId: 41 } } }) })
  app.config.globalProperties.$t = $t
  app.mount(host)
  t.after(() => { app.unmount(); host.remove() })
  await tick()

  const tail = host.querySelector('.aed-file-tail')
  assert.ok(tail, 'renders .aed-file-tail span')
  assert.equal(tail.textContent, '（草稿）.docx')
  assert.equal(host.querySelector('.aed-file-name').textContent, '被告答辩状-摘要与风险清单（草稿）.docx')
})

test('P1 #4(c): AssignmentDraftBar shows compact 接受/忽略 strip for pending draft, calls decision API, refreshes inbox, and hides for ordinary files', async t => {
  const barPath = new URL('../../src/components/assignments/AssignmentDraftBar.vue', import.meta.url)
  assert.ok(existsSync(barPath), 'AssignmentDraftBar.vue must exist')
  const editorSrc = read('components/LibreOfficeEditor.vue')
  const mainSrc = read('main.js')
  assert.match(mainSrc, /AssignmentDraftBar/, 'AssignmentDraftBar registered globally in main.js')
  assert.match(editorSrc, /<AssignmentDraftBar\b/, 'LibreOfficeEditor mounts AssignmentDraftBar in normal flex flow')

  const barSrc = read('components/assignments/AssignmentDraftBar.vue')
  assert.doesNotMatch(barSrc, /<button\b/, 'AssignmentDraftBar must use <component :is="\'button\'"> per design-system gate')

  const sfc = parse(barSrc).descriptor
  const script = sfc.script.content.replace(/^import .*$/gm, '').replace('export default', 'return')
  const names = ['getPendingAssignmentEntryForFile', 'decideAssignmentEntry', 'isDesktopHost', 'errorText', 'uni']
  const decided = [], emitted = [], toasts = []
  let pendingEntry = { id: 99, projectId: 3, status: 'SUCCEEDED', decision: 'PENDING', outputFile: { id: 88, name: 'draft.docx' } }
  const deps = {
    getPendingAssignmentEntryForFile: async (_pid, fid) => (String(fid) === '88' ? pendingEntry : null),
    decideAssignmentEntry: async (id, decision) => { decided.push([id, decision]); pendingEntry = null; return { id, decision } },
    isDesktopHost: () => true,
    errorText: (_, f) => f,
    uni: { $on() {}, $off() {}, $emit: (ev, payload) => emitted.push([ev, payload]), showToast: o => toasts.push(o) },
  }
  const Comp = { ...new Function(...names, script)(...names.map(n => deps[n])), template: sfc.template.content }

  // 1) Ordinary file -> zero DOM footprint
  const ordinaryHost = document.createElement('div'); document.body.append(ordinaryHost)
  const appOrd = Vue.createApp({ render: () => Vue.h(Comp, { projectId: '3', fileId: '77' }) })
  appOrd.config.globalProperties.$t = $t
  appOrd.mount(ordinaryHost)
  t.after(() => { appOrd.unmount(); ordinaryHost.remove() })
  await tick()
  assert.equal(ordinaryHost.querySelector('.adb'), null, 'ordinary .docx renders zero bar DOM')

  // 2) Pending draft -> shows bar, clicking 接受 decides, emits refresh events, and dismisses
  const draftHost = document.createElement('div'); document.body.append(draftHost)
  const appDraft = Vue.createApp({ render: () => Vue.h(Comp, { projectId: '3', fileId: '88' }) })
  appDraft.config.globalProperties.$t = $t
  appDraft.mount(draftHost)
  t.after(() => { appDraft.unmount(); draftHost.remove() })
  await tick()

  const bar = draftHost.querySelector('.adb')
  assert.ok(bar, 'pending assignment draft shows compact bar')
  assert.ok(bar.textContent.includes('来自交办的待处理草稿'))
  const acceptBtn = bar.querySelector('.adb-btn.primary')
  assert.ok(acceptBtn && acceptBtn.textContent.includes('接受'))
  acceptBtn.click()
  await tick()

  assert.deepEqual(decided, [[99, 'ACCEPTED']])
  assert.ok(emitted.some(([ev]) => ev === 'awd:message-center-changed'), 'refreshes 消息中心 counts/list')
  assert.ok(emitted.some(([ev]) => ev === 'awd:assignments-changed'), 'refreshes 交办 list')
  const settledBar = draftHost.querySelector('.adb')
  assert.ok(settledBar && settledBar.classList.contains('is-settled'), 'bar stays mounted in-place after decision (Round-6 P1 #1)')
  settledBar.querySelector('.adb-dismiss').click()
  await tick()
  assert.equal(draftHost.querySelector('.adb'), null, 'bar dismisses cleanly on × click')
})

test('P2 #5: ChatInterface header displays conversation title (or 新对话) instead of repeating truncated matter name', () => {
  const chatSrc = read('components/ChatInterface.vue')
  const overviewSrc = read('pages/project-overview/project-overview.vue')
  assert.match(chatSrc, /chatHeaderTitle/, 'ChatInterface computes chatHeaderTitle')
  const titleEl = chatSrc.match(/<text[^>]*class="project-name-display"[^>]*>[^<]*<\/text>/)
  assert.ok(titleEl, 'header title element exists')
  assert.match(titleEl[0], /\{\{\s*chatHeaderTitle\s*\}\}/, 'right AI panel header displays chatHeaderTitle instead of repeating window matter title')
  assert.doesNotMatch(titleEl[0], /\{\{\s*projectName\s*\}\}/)
  assert.match(overviewSrc, /:conversation-title="currentConversationTitle"/, 'project-overview passes currentConversationTitle to ChatInterface')
})

test('P2 #7 & P2 #8: AssignmentsPanel shows confirmed scope subtitle, suppresses verbatim duplicates, and softens hover border on 恢复', () => {
  assert.equal(typeof format.shouldShowInstructionSubtitle, 'function', 'shouldShowInstructionSubtitle exported')
  assert.equal(format.shouldShowInstructionSubtitle('新文件摘要与风险清单', '新文件摘要与风险清单'), false, 'verbatim duplicate instruction is hidden')
  assert.equal(format.shouldShowInstructionSubtitle('新文件摘要与风险清单', '先出摘要和风险清单'), true, 'meaningful instruction wording is shown (Round-6 P1 #3)')
  assert.equal(format.shouldShowInstructionSubtitle('新文件摘要与风险清单', '重点排查付款条件、违约金上限、管辖条款与解除权'), true, 'distinct instruction with extra detail is shown')
  assert.equal(format.shouldShowInstructionSubtitle('Weekly Case Update', 'weekly case update'), false, 'case-folded verbatim duplicate English instruction is hidden')

  const panelSrc = read('components/assignments/AssignmentsPanel.vue')
  assert.match(panelSrc, /shouldShowInstructionSubtitle/, 'AssignmentsPanel uses shouldShowInstructionSubtitle')
  const toggleHoverCss = panelSrc.match(/\.as-toggle:hover\s*\{[^}]*\}/)?.[0] || ''
  assert.doesNotMatch(toggleHoverCss, /border-color:\s*var\(--awd-accent\)/, '.as-toggle:hover uses softer border than dark --awd-accent')
  assert.match(panelSrc, /\.as-toggle:focus-visible/, 'keyboard focus ring on .as-toggle remains intact')
})

test('P2 #9: remarksLabel uses consistent AI 助手说明 across all 20 locales', async () => {
  assert.equal(zh.entry.remarksLabel, 'AI 助手说明')
  assert.match(en.entry.remarksLabel, /AI Assistant/i)
  const localeDir = new URL('../../src/locales/', import.meta.url)
  const locales = readdirSync(localeDir, { withFileTypes: true }).filter(d => d.isDirectory()).map(d => d.name)
  assert.equal(locales.length, 20)
  for (const loc of locales) {
    const mod = (await import(`../../src/locales/${loc}/assignments.js`)).default
    assert.ok(mod.entry.acceptedSub && mod.entry.openFile && mod.draftBar?.label, `${loc} has new R5 keys`)
    assert.ok(/(?:AI|IA|KI|ИИ|الذكاء|Yapay Zekâ)/.test(mod.entry.remarksLabel), `${loc} remarksLabel includes AI prefix: ${mod.entry.remarksLabel}`)
  }
})

test('PR #2469 SF-2: shouldShowInstructionSubtitle works across non-Latin & accented locales (ar-SA, ru-RU, ko-KR, th-TH, hi-IN, el-GR, fr-FR)', () => {
  const distinctPairs = [
    ['ar-SA', 'ملخص العقود', 'مراجعة شروط الدفع والغرامات والاختصاص القضائي بالتفصيل'],
    ['ru-RU', 'Сводка договора', 'Проверить условия оплаты, неустойку, подсудность и сроки расторжения'],
    ['ko-KR', '계약서 요약', '지급 조건, 위약금 상한, 관할 조항 및 해지권을 중점 검토'],
    ['th-TH', 'สรุปสัญญาใหม่', 'ตรวจสอบเงื่อนไขการชำระเงิน ค่าปรับ และเขตอำนาจศาลอย่างละเอียด'],
    ['hi-IN', 'अनुबंध सारांश', 'भुगतान शर्तें, जुर्माना सीमा और क्षेत्राधिकार की विस्तृत जांच करें'],
    ['el-GR', 'Σύνοψη σύμβασης', 'Έλεγχος όρων πληρωμής, ρητρών ποινής και δικαιοδοσίας'],
    ['fr-FR', 'Résumé du contrat', 'Vérifier les délais de paiement et les pénalités de retard'],
  ]
  for (const [loc, title, instruction] of distinctPairs) {
    assert.equal(format.shouldShowInstructionSubtitle(title, instruction), true,
      `${loc}: distinct instruction subtitle must not be hidden`)
  }
  assert.equal(format.shouldShowInstructionSubtitle('Résumé des risques', 'résumé des risques'), false,
    'fr-FR: identical/case-folded subtitle is still deduplicated')
  assert.equal(format.shouldShowInstructionSubtitle('Сводка договора', 'сводка договора'), false,
    'ru-RU: identical/case-folded subtitle is still deduplicated')
})

test('PR #2469 SF-3: MessageCenterPane hides 打开文件 when accepted entry has no outputFile even if notice.target.kind is assignment', async t => {
  const paneSrc = read('components/messages/MessageCenterPane.vue')
  const detailSrc = read('components/messages/AssignmentEntryDetail.vue')

  // 1) AssignmentEntryDetail explicitly emits hasOutputFile: false when entry.outputFile is null
  const dSfc = parse(detailSrc).descriptor
  const dScript = dSfc.script.content.replace(/^import .*$/gm, '').replace('export default', 'return')
  const dNames = ['ICONS', 'getAssignmentEntry', 'decideAssignmentEntry', 'retryAssignmentEntry', 'entryStateLabel', 'entryTriggerText', 'costText', 'shortDateTime', 'splitFilenameSuffix', 'errorText', 'getAppLanguage', 'uni', 'requireRecharge']
  const noFileEntry = { id: 61, assignmentId: 5, assignmentTitle: '新文件摘要', projectId: 3, status: 'SUCCEEDED', decision: 'PENDING', did: '已完成处理。', needs: '', outputFile: null, cost: { state: 'SETTLED', cents: 5, currency: 'USD' }, trigger: { type: 'NEW_FILE', files: [{ id: 7, name: 'a.docx' }] }, createdAt: '2026-12-20T04:34:00Z', finishedAt: '2026-12-20T04:34:00Z' }
  const decidedPayloads = []
  const dDeps = { ICONS, ...format, errorText: (_, f) => f, getAppLanguage: () => 'zh-CN', uni: { $emit() {}, showToast() {} }, requireRecharge: () => {}, getAssignmentEntry: async () => ({ ...noFileEntry }), decideAssignmentEntry: async (id, decision) => ({ ...noFileEntry, decision }), retryAssignmentEntry: async () => {} }
  const DetailComp = { ...new Function(...dNames, dScript)(...dNames.map(n => dDeps[n])), template: dSfc.template.content }
  const dHost = document.createElement('div'); document.body.append(dHost)
  const dApp = Vue.createApp({ render: () => Vue.h(DetailComp, { notice: { id: 'local:assignment:61', sourceId: 'assignment', title: '无文件回报', sourceName: '交办', actionState: 'pending', target: { kind: 'assignment', projectId: 3, recordId: 61 } }, onDecided: e => decidedPayloads.push(e) }) })
  dApp.config.globalProperties.$t = $t
  dApp.mount(dHost)
  t.after(() => { dApp.unmount(); dHost.remove() })
  await tick()
  dHost.querySelector('.aed-footer .primary').click()
  await tick()
  assert.deepEqual(decidedPayloads, [{ id: 61, decision: 'ACCEPTED', hasOutputFile: false }], 'accept without outputFile emits hasOutputFile: false')

  // 2) MessageCenterPane respects hasOutputFile: false even though notice.target.kind === 'assignment'
  const pSfc = parse(paneSrc).descriptor
  const pScript = pSfc.script.content.replace(/^import .*$/gm, '').replace('export default', 'return')
  const pNames = ['mentionsAssistant', 'getCurrentUser', 'MessageConversationPane', 'AssignmentEntryDetail',
    'messageCenterRequest', 'messageCenterIdentity', 'normalizeMessageTarget', 'isFailedAssignmentNotice',
    'assignmentTriggerLabel', 'requireAccount', 'ACCOUNT_CHANGED_EVENT', 'uni']
  const notice = { id: 'local:assignment:61', sourceId: 'assignment', title: '无文件回报', body: '已完成', sourceName: '交办', actionState: 'pending', target: { kind: 'assignment', projectId: 3, recordId: 61 } }
  const pDeps = {
    mentionsAssistant: () => false,
    getCurrentUser: () => ({ id: 1, role: 'LAWYER' }),
    MessageConversationPane: { template: '<div />' },
    AssignmentEntryDetail: { props: ['notice', 'suppressAcceptToast'], template: '<div />' },
    messageCenterRequest: async op => (op === 'list' ? { conversations: [], notifications: [notice], counts: { pending: 1, unreadNotifications: 1, unreadMessages: 0 }, projects: [] } : {}),
    messageCenterIdentity: () => 'u1',
    normalizeMessageTarget: x => x,
    isFailedAssignmentNotice: () => false,
    assignmentTriggerLabel: () => '',
    requireAccount: async () => false,
    ACCOUNT_CHANGED_EVENT: 'account-changed',
    uni: { $on() {}, $off() {}, $emit() {} },
  }
  const PaneComp = { ...new Function(...pNames, pScript)(...pNames.map(n => pDeps[n])), template: pSfc.template.content }
  const pHost = document.createElement('div'); document.body.append(pHost)
  const pApp = Vue.createApp({ render: () => Vue.h(PaneComp, { currentProjectId: '3', startWhereNeeded: true, openTarget: async () => true }) })
  pApp.config.globalProperties.$t = $t
  const pVm = pApp.mount(pHost)
  t.after(() => { pApp.unmount(); pHost.remove() })
  await tick()
  const pane = pVm.$.subTree.component.proxy
  pane.category = 'pending'
  pane.selection = notice.id
  await tick()
  pane.onAssignmentDecided(notice, { decision: 'ACCEPTED', hasOutputFile: false })
  await tick()
  const settled = pHost.querySelector('.center-settled')
  assert.ok(settled, 'settled card renders')
  const openBtn = [...settled.querySelectorAll('button')].find(b => b.textContent.includes('打开文件'))
  assert.equal(openBtn, undefined, 'must NOT show broken 打开文件 button when hasOutputFile is false')
})

test('PR #2469 N-1 & N-2: draft-bar skips 2m fast-poll and avoids self-refresh GETs; splitFilenameSuffix is linear-time and .aed-file-name isolates bidi', async t => {
  const tabSrc = read('pages/project-overview/messageCenterTab.js')
  assert.match(tabSrc, /source === 'draft-bar'/, 'messageCenterTab treats source === draft-bar like source === list (no 2m fast-poll)')

  // AssignmentDraftBar must not trigger redundant /pending-entry GETs from its own decide() emits
  const barSrc = read('components/assignments/AssignmentDraftBar.vue')
  const sfc = parse(barSrc).descriptor
  const script = sfc.script.content.replace(/^import .*$/gm, '').replace('export default', 'return')
  const names = ['getPendingAssignmentEntryForFile', 'decideAssignmentEntry', 'isDesktopHost', 'errorText', 'uni']
  let fetchCount = 0
  const listeners = new Map()
  const fakeUni = {
    $on(ev, fn) { if (!listeners.has(ev)) listeners.set(ev, new Set()); listeners.get(ev).add(fn) },
    $off(ev, fn) { listeners.get(ev)?.delete(fn) },
    $emit(ev, payload) { for (const fn of listeners.get(ev) || []) fn(payload) },
    showToast() {},
  }
  let pendingEntry = { id: 99, projectId: 3, status: 'SUCCEEDED', decision: 'PENDING' }
  const deps = {
    getPendingAssignmentEntryForFile: async () => { fetchCount++; return pendingEntry },
    decideAssignmentEntry: async (id, decision) => { pendingEntry = null; return { id, decision } },
    isDesktopHost: () => true,
    errorText: (_, f) => f,
    uni: fakeUni,
  }
  const Comp = { ...new Function(...names, script)(...names.map(n => deps[n])), template: sfc.template.content }
  const host = document.createElement('div'); document.body.append(host)
  const app = Vue.createApp({ render: () => Vue.h(Comp, { projectId: '3', fileId: '88' }) })
  app.config.globalProperties.$t = $t
  app.mount(host)
  t.after(() => { app.unmount(); host.remove() })
  await tick()
  assert.equal(fetchCount, 1, 'initial mount fetches once')
  host.querySelector('.adb-btn.primary').click()
  await tick()
  assert.equal(fetchCount, 1, 'own decide() must not trigger redundant double /pending-entry GETs')

  // N-2: linear-time splitFilenameSuffix on 30k spaces + RTL bidi isolation on .aed-file-name
  const t0 = Date.now()
  assert.deepEqual(format.splitFilenameSuffix(' '.repeat(30000)), { stem: ' '.repeat(30000), tail: '' })
  assert.ok(Date.now() - t0 < 50, 'splitFilenameSuffix must be linear-time on long whitespace input')
  const detailSrc = read('components/messages/AssignmentEntryDetail.vue')
  assert.match(detailSrc, /class="aed-file-name"\s+dir="auto"/, '.aed-file-name sets dir="auto"')
  assert.match(detailSrc, /\.aed-file-name\s*\{[^}]*unicode-bidi:\s*isolate/, '.aed-file-name sets unicode-bidi: isolate for RTL')
})
