// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 这一轮改了哪些文件（dev-board#3182）：Word 写几处、点开看每一处、点一处就停在那里；说不准就不写数。真实组件源码（jsdom）。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { groupTurn, runCounts } from '../../src/components/AgentMessage/turnWork.mjs'
import { APPROVAL_PLAN_TYPES } from '../../src/components/AgentMessage/chatTurns.mjs'
import * as errors from '../../src/utils/executionErrors.js'
import { findChatFile, isCurrentDocSentinel, matchesActiveTab } from '../../src/utils/chatFileChange.js'
const require = createRequire(import.meta.url)
const { JSDOM } = require('jsdom'), { parse, compileScript } = require('@vue/compiler-sfc')
const dom = new JSDOM('<!doctype html><body></body>')
for (const key of ['window', 'document', 'Document', 'Element', 'Node', 'HTMLElement', 'SVGElement']) globalThis[key] = dom.window[key]
// 这份会带进 vue；vue 载入那一刻就认准 document，要排在上面后头
const { visibleChatTimeline, isTimelineEntryActive } = await import('../../src/components/AgentMessage/chatTimeline.mjs')
const Vue = require('vue/dist/vue.cjs.js')

const { fileEdits } = errors
const OK = '{"success":true}'
const tool = (name, args = {}, output = OK, status = 'success') => ({ type: 'tool', status, code: `${name}(${typeof args === 'string' ? args : JSON.stringify(args)})`, output })
const replace = (findText, replaceText, replaced = 1) => tool('doc_find_replace', { findText, replaceText, replaceAll: true }, `{"success":true,"replaced":${replaced}}`)
const word = (fileId = 1, fileName = '买卖合同.docx') => ({ fileId, fileName, changeType: 'MODIFIED' })
const edits = (items, file = word(), start = 1) => fileEdits([{ items }], start, file)

test('几处加起来，原文、改后和次数都取得到', () => {
  const got = edits([
    replace('违约金为合同总额的 5%', '违约金为合同总额的 10%', 2),
    tool('doc_modify_paragraph', { paragraphIndex: 3, newText: '第三条　"交货"地点\n以订单为准' }),
    tool('doc_delete_selection'),
    tool('doc_get_text')
  ])
  assert.equal(got.n, 4)
  assert.deepEqual(got.rows.map(row => [row.from, row.to, row.n]), [
    ['违约金为合同总额的 5%', '违约金为合同总额的 10%', 2],
    [null, '第三条　"交货"地点\n以订单为准', 1],
    [null, null, 1]
  ])
})

test('参数被后端截断也读得出来；定位用的字不带省略号', () => {
  for (const mark of ['...(截断)', '...(truncated)']) {
    const [row] = edits([{ ...tool('doc_modify_paragraph'), code: `doc_modify_paragraph({"paragraphIndex":3,"newText":"甲方应当按期付款${mark})` }]).rows
    assert.equal(row.to, '甲方应当按期付款…')
    assert.equal(row.quote, '甲方应当按期付款')
  }
})

test('太短的字和批注不拿去定位，免得停错地方', () => {
  const rows = edits([replace('五', '5%'), tool('doc_add_comment', { anchorId: 'a1', comment: '这一条建议请客户确认' }), tool('doc_insert_under_heading', { headingText: '违约责任', content: '逾期按日计算' })]).rows
  assert.deepEqual(rows.map(row => row.quote), ['', '', '逾期按日计算'])
  assert.equal(rows[2].from, null)
})

test('说不准就不报：别的格式、新文件、撤销过、退回过、逐字写长文、子任务、认不出是哪份', () => {
  const one = replace('甲方', '买方')
  for (const file of [word(1, '清单.xlsx'), word(1, '汇报.pptx'), word(1, '附件.pdf'), { ...word(), changeType: 'ADDED' }, { ...word(), fileId: null }]) {
    assert.equal(edits([one], file), null, file.fileName)
  }
  for (const name of ['doc_undo', 'doc_redo', 'doc_restore_checkpoint', 'doc_start_stream', 'dispatch_subtask']) {
    assert.equal(edits([one, tool(name, { fileId: 1 })]), null, name)
  }
  assert.equal(edits([one, tool('doc_revisions', { action: 'accept_all' })]), null)
  assert.equal(edits([one], word(), null), null, '不知道开头是哪份')
  assert.equal(edits([tool('doc_get_text')]), null)
  assert.equal(edits([tool('doc_find_replace', { findText: '甲', replaceText: '乙' }, '', 'error')]), null)
})

test('只看了看修订不算处置，处数照报', () => {
  assert.equal(edits([replace('甲方', '买方'), tool('doc_revisions', { action: 'list' })]).n, 1)
})

test('换着改两份，各算各的', () => {
  const items = [replace('甲方', '买方', 3), tool('doc_open_file', { fileId: 2 }), replace('乙方', '卖方')]
  assert.equal(edits(items).n, 3)
  assert.equal(edits(items, word(2, '补充协议.docx')).n, 1)
})

// ---- 画出来 ----
const t = (key, params) => (params ? `${key}:${Object.values(params).join()}` : key)
const stub = { template: '<i />' }
const AwdFold = { props: ['open'], template: '<div v-if="open"><slot /></div>' }
const source = readFileSync(new URL('../../src/components/AgentMessage/RootBubble.vue', import.meta.url), 'utf8')
const deps = {
  setInterval: (run, ms) => globalThis.setInterval(run, ms).unref(), // 挂载半途出错时秒表没人停，别让进程退不出来
  ThinkingCard: stub, TodoProgressCard: stub, ProcessCard: stub, AwdFold, ArtifactCard: stub, QuestionCard: stub, VerificationReportCard: stub, SkillCreatedCard: stub,
  LegalReferenceCard: stub, CrossBorderConsentCard: stub, LegalReferencePane: stub, turnBasisFiles: () => [], groupTurn, runCounts,
  legalMessageParts: () => [], referencesFromTools: () => [], legalReadableText: x => x, allowPlainJsonLegalReferences: () => false, liveLawToolOutputs: () => [], corroborateReference: x => x,
  requireAccount: () => true, stripEmoji: x => x, t, visibleChatTimeline: bubble => bubble.rows, isTimelineEntryActive: () => false, APPROVAL_PLAN_TYPES,
  shouldShowUseInDocument: () => false, isAssignmentConfirmationReply: () => false, answerPlainText: x => x, copyToClipboard: () => {}, recordAnswerCopied: () => {},
  visibleLabelFor: () => '', withVisibleLabel: x => x, toolDisplayName: code => errors.toolNameOf(code), humanizeToolNames: x => x, ...errors,
  isDesktopHost: () => false, vaultDisplayPath: x => x, MarkdownPreview: stub, AwdInlineError: stub, continueDecision: () => null, resolveSavedPath: () => '', vaultCitations: () => [], visibleTop: () => 0, menuPosition: () => ({})
}
const RootBubble = new Function('Vue', ...Object.keys(deps), compileScript(parse(source).descriptor, { id: 'x', inlineTemplate: true }).content
  .replace(/^import \{([^}]+)\} from ['"]vue['"].*$/gm, (_, names) => `const {${names.replace(/ as /g, ': ')}} = Vue`)
  .replace(/^import .*$/gm, '').replace('export default', 'return'))(Vue, ...Object.values(deps))

function show(items, fileChanges, { firm = true, isStreaming = false } = {}) {
  const opened = []
  const bubble = { content: '', processes: [{ items }], artifacts: [], thinking: {}, isStreaming, rows: [{ type: 'execution', procs: [{ items }] }] }
  const app = Vue.createApp({ render: () => Vue.h(RootBubble, { bubble, fileChanges, startFileId: 1, onOpenFile: file => opened.push(file) }) })
  app.config.globalProperties.$t = t
  app.config.warnHandler = () => {}
  if (firm) app.provide('quietThinking', Vue.ref(true))
  const el = document.createElement('div')
  app.mount(el)
  return { el, opened, app, all: selector => [...el.querySelectorAll(selector)] }
}
const text = node => node.textContent.replace(/\s+/g, ' ').trim()

test('事务所：写几处，默认收着；点开列每一处，点一处就停在那里', async () => {
  const file = word()
  const { el, opened, app, all } = show([replace('违约金 5%', '违约金为 10%', 2), tool('doc_delete_selection')], [file])
  assert.equal(text(el.querySelector('.turn-file-kind')), 'chat.fileModified · chat.fileEdits:3')
  assert.equal(all('.turn-edit').length, 0)
  const toggle = el.querySelector('.turn-file-toggle')
  assert.equal(toggle.getAttribute('aria-expanded'), 'false')
  toggle.click(); await Vue.nextTick()
  assert.equal(toggle.getAttribute('aria-expanded'), 'true')
  assert.deepEqual(all('.turn-edit').map(text), ['违约金 5%违约金为 10%×2', 'doc_delete_selection'])
  all('.turn-edit')[0].click()
  all('.turn-edit')[1].click()
  el.querySelector('.turn-file').click()
  assert.deepEqual(opened, [{ ...file, locator: { quote: '违约金为 10%' } }, file, { ...file, locator: { quote: '违约金为 10%' } }], '点文件名停在第一处')
  app.unmount()
})

test('事务所：超过五份先列五份，点了全列出来', async () => {
  const files = Array.from({ length: 7 }, (_, i) => word(i + 1, `合同${i + 1}.xlsx`))
  const { el, app, all } = show([], files)
  assert.equal(all('.turn-file').length, 5)
  assert.equal(text(el.querySelector('.turn-files-more')), 'chat.filesMore:2')
  el.querySelector('.turn-files-more').click(); await Vue.nextTick()
  assert.equal(all('.turn-file').length, 7)
  assert.equal(el.querySelector('.turn-files-more'), null)
  assert.equal(el.querySelector('.turn-file-toggle'), null, 'Excel 不写处数，也没有可展开的')
  app.unmount()
})

test('还在回答时不报处数', () => {
  const { el, app } = show([replace('甲方', '买方')], [word()], { isStreaming: true })
  assert.equal(el.querySelector('.turn-file-toggle'), null)
  app.unmount()
})

test('另外两种布局照旧：全列、不写处数、点开不带位置', () => {
  const files = Array.from({ length: 7 }, (_, i) => word(i + 1, `合同${i + 1}.docx`))
  const { el, opened, app, all } = show([replace('甲方当事人', '买方当事人')], files, { firm: false })
  assert.equal(all('.turn-file').length, 7)
  assert.equal(text(el.querySelector('.turn-file-kind')), 'chat.fileModified')
  assert.equal(el.querySelector('.turn-file-toggle'), null)
  el.querySelector('.turn-file').click()
  assert.deepEqual(opened, [files[0]])
  app.unmount()
})

// ---- 打开并停在那里 ----
const tabs = readFileSync(new URL('../../src/pages/project-overview/fileOpenTabs.js', import.meta.url), 'utf8')
const methods = new Function('getProjectFiles', 'activityTracker', 'GLYPHS', 'fileGlyph', 'uni', 'findChatFile', 'isCurrentDocSentinel', 'matchesActiveTab',
  tabs.replace(/^\s*import[\s\S]*?from\s*'[^']*'\s*$/gm, '').replace(/export const fileOpenTabsMethods = \{/, 'return {'))(
  async () => ({ data: [{ id: 1, name: '买卖合同.docx' }] }), { track() {} }, {}, () => '', { showToast: () => assert.fail('不该弹提示') }, findChatFile, isCurrentDocSentinel, matchesActiveTab)
const locator = { quote: '违约金为 10%' }

test('没开着：打开时带上位置；没有位置时和以前一样只传文件', async () => {
  const calls = []
  const page = { ...methods, projectId: 5, currentActiveTab: null, $nextTick: fn => fn(), openFile: (...args) => calls.push(args) }
  await page.handleOpenFileFromChat({ name: '买卖合同.docx', fileId: 1, locator })
  await page.handleOpenFileFromChat({ name: '买卖合同.docx', fileId: 1 })
  assert.deepEqual(calls.map(args => args.slice(1)), [[{ locator }], []])
})

test('就在眼前：不重开，把位置和键盘交给那个标签', async () => {
  const tab = { id: 1, name: '买卖合同.docx' }
  let focused = 0
  const page = { ...methods, projectId: 5, currentActiveTab: tab, rightFiles: [], $nextTick: fn => fn(),
    _libreRefs: { 'left:1': { focusEditorIfSafe: () => focused++ } }, openFile: () => assert.fail('不该重开'), activateTab() {} }
  await page.handleOpenFileFromChat({ name: '买卖合同.docx', fileId: 1, locator })
  assert.equal(tab.pendingLocator, locator)
  assert.equal(focused, 1)
})

test('并排格里点的：本案、别的案件都带着位置', async () => {
  const got = []
  const page = { ...methods, handleOpenFileFromChat: target => got.push(target.locator), openMatterFile: (matter, target) => got.push(matter.id, target.locator) }
  await page.openFirmPaneFile({ matter: null }, { name: '买卖合同.docx', fileId: 1, locator })
  await page.openFirmPaneFile({ matter: { id: '2' } }, { name: '买卖合同.docx', fileId: 1, locator })
  assert.deepEqual(got, [locator, '2', locator])
})
