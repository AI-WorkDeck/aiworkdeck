// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 文件中途关掉，AI 仍说没写的那处「已改」：界面写几处、写了哪几处，只按工具回执算，不看 AI 的话。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readdirSync, readFileSync } from 'node:fs'
import { computed, ref } from 'vue'
import { createI18n } from 'vue-i18n'
import chatZh from '../../src/locales/zh-CN/chat.js'
import * as errors from '../../src/utils/executionErrors.js'
import { captureChatTimeline, visibleChatTimeline, isTimelineEntryActive } from '../../src/components/AgentMessage/chatTimeline.mjs'
import { groupTurn, runCounts } from '../../src/components/AgentMessage/turnWork.mjs'
import { APPROVAL_PLAN_TYPES } from '../../src/components/AgentMessage/chatTurns.mjs'
import { buildAgentStreamFactory } from '../_lib/agent-stream-factory.mjs'

const NOT_RUN = '{"error":"这一步没有写入文档","code":"EDITOR_NOT_EXECUTED","retryable":true}'
const i18n = createI18n({ legacy: false, locale: 'zh-CN', messages: { 'zh-CN': { chat: chatZh } } })

/** 把一轮的工具步骤和 AI 的最终回答按后端的流喂进去，返回气泡。 */
function turn(steps, final) {
  const s = buildAgentStreamFactory({ expose: 'handleEvent, createAssistantBubble, currentAssistantBubble' })
  const bubble = s.createAssistantBubble()
  bubble.isStreaming = true
  s.bubbles.value.push(bubble)
  s.currentAssistantBubble.value = bubble
  const send = content => s.handleEvent('text_delta', JSON.stringify({ content }))
  for (const [code, ok, output] of steps) {
    send(`<process name="W"><tool_code>${code}</tool_code></process>`)
    send(`<tool_output status="${ok ? 'SUCCESS' : 'FAILURE'}">${output}</tool_output>`)
  }
  send(`<final>${final}</final>`)
  captureChatTimeline(bubble)
  bubble.isStreaming = false
  s.resetSSE()
  return bubble
}

/** 执行 RootBubble 的 script，取出界面上那几句。 */
function view(bubble, fileChanges, startFileId = null) {
  const source = readFileSync(new URL('../../src/components/AgentMessage/RootBubble.vue', import.meta.url), 'utf8')
  const body = source.match(/<script setup>([\s\S]*?)<\/script>/)[1].replace(/^import .*$/gm, '')
  const deps = {
    inject: () => null, computed, ref, watch: () => {}, onBeforeUnmount: () => {},
    t: (key, named, n) => i18n.global.t(key, named || {}, n), defineProps: () => ({ bubble, isLatest: true, fileChanges, startFileId }), defineEmits: () => () => {},
    visibleChatTimeline, isTimelineEntryActive, APPROVAL_PLAN_TYPES, toolDisplayName: () => '编辑', groupTurn, runCounts, ...errors,
  }
  const api = new Function(...Object.keys(deps), body
    + '\nreturn { timeline, activityLabel, fileEditNote, notice: typeof writeNotice === "undefined" ? null : writeNotice.value }')(...Object.values(deps))
  const labels = api.timeline.value.map((e, i) => (e.type === 'execution' ? api.activityLabel(e, i) : null)).filter(Boolean)
  return { labels, notes: fileChanges.map(api.fileEditNote), notice: api.notice }
}

const edit = i => `doc_find_replace({"findText":"甲0${i}","replaceText":"乙0${i}"})`
const contract = { fileId: 7, fileName: '合同.docx', changeType: 'MODIFIED' }

test('4 changes, 1 written, file closed, the AI still says the second was made: only 1 is shown as written', () => {
  const shown = view(turn([
    [edit(1), true, '{"success":true,"replaced":1}'],
    ['find_text_locations({"text":"甲02"})', false, NOT_RUN],
    ['get_document_text({})', false, NOT_RUN],
  ], '第1处（已改）、第2处（已改），第3、4处没有写入。'), [contract])
  assert.deepEqual(shown.labels, ['写进了 1 处，其余没有写进'])
  assert.deepEqual(shown.notes, [' · 写进了 1 处，其余没有写进'])
  assert.deepEqual(shown.notice, { text: '这一轮写进了 1 处，其余修改没有写进，请打开文件核对。写进的是：', places: ['甲01'], unsure: '' })
})

test('the file closed before anything was written', () => {
  const shown = view(turn([['get_document_text({})', false, NOT_RUN]], '已全部改好。'), [])
  assert.deepEqual(shown.labels, ['没有写进任何修改'])
  assert.deepEqual(shown.notice, { text: '这一轮没有写进任何修改，请打开文件核对。', places: [], unsure: '' })
})

test('Word, Excel and PPT: an edit that did not run keeps its own count and lists what was written', () => {
  for (const [ok, lost, place] of [
    [edit(1), edit(2), '甲01'],
    ['sheet_write_cells({"startCell":"A1","rowsJson":"[[\\"乙\\"]]"})', 'sheet_write_cells({"startCell":"A2","rowsJson":"[[\\"丙\\"]]"})', 'A1'],
    ['slide_replace_text({"searchText":"甲01","replaceText":"乙01"})', 'slide_replace_text({"searchText":"甲02","replaceText":"乙02"})', '甲01'],
  ]) {
    const shown = view(turn([[ok, true, '{"success":true}'], [lost, false, NOT_RUN]], '两处都已改。'), [contract])
    assert.deepEqual(shown.labels, ['已执行 1 项操作 · 有 1 处没有写入'])
    assert.deepEqual(shown.notes, [' · 有 1 处没有写入'])
    assert.deepEqual(shown.notice.places, [place])
  }
})

test('a replace that hit several places counts each, one that hit nothing or changed nothing counts none', () => {
  const shown = view(turn([
    [edit(1), true, '{"success":true,"replaced":3}'],
    [edit(2), true, '{"success":true,"replaced":0,"hits":[]}'],
    ['text_find_replace({"fileId":"9","find":"丁"})', true, '未改动：没找到'],
    ['doc_get_document_text({})', false, NOT_RUN],
  ], '好了。'), [contract])
  assert.match(shown.notice.text, /写进了 3 处/)
  assert.deepEqual(shown.notice.places, ['甲01 ×3'])
})

test('no such sentence when everything was written, the lost step was done again, or the failure is unrelated', () => {
  const written = [edit(1), true, '{"success":true,"replaced":1}']
  for (const steps of [
    [written],
    [['get_document_text({})', false, NOT_RUN], ['get_document_text({})', true, '正文'], written],
    [[edit(1), false, NOT_RUN], written],
    [written, ['search_web({"q":"x"})', false, 'Error: 网络不通']],
  ]) assert.equal(view(turn(steps, '好了。'), [contract]).notice, null)
})

test('work handed to a sub-agent is not counted here, so no exact number is claimed', () => {
  const shown = view(turn([
    ['dispatch_subtask({"goal":"改合同"})', true, '{"success":true}'],
    ['get_document_text({})', false, NOT_RUN],
  ], '好了。'), [contract])
  assert.equal(shown.notice, null)
  assert.deepEqual(shown.labels, ['2 项操作 · 有操作未完成'])
})

test('with two files, only the one that was closed says so', () => {
  const shown = view(turn([
    ['doc_open_file({"fileId":8})', true, 'ok'], [edit(1), true, '{"replaced":1}'],
    ['doc_open_file({"fileId":7})', true, 'ok'], [edit(2), true, '{"replaced":1}'], [edit(3), true, '{"replaced":1}'],
    ['get_document_text({})', false, NOT_RUN],
  ], '好了。'), [contract, { ...contract, fileId: 8 }])
  assert.deepEqual(shown.notes, [' · 写进了 2 处，其余没有写进', ''])
  assert.match(shown.notice.text, /写进了 3 处/)
})

// —— 哪些工具算「写进了文件」——
/** 后端全部 @Tool：[工具名, @ToolMeta.fileEffect（只读的是空串）]。 */
function backendTools() {
  const root = new URL('../../../backend/src/main/java/', import.meta.url)
  const tools = []
  let annotated = 0
  for (const path of readdirSync(root, { recursive: true })) {
    if (!path.endsWith('.java')) continue
    const source = readFileSync(new URL(path, root), 'utf8')
    annotated += (source.match(/^ {4}@Tool\b/gm) || []).length
    let from = 0
    for (const method of source.matchAll(/^ {4}public\s+[^\n(=]*?(\w+)\s*\(/gm)) {
      const before = source.slice(from, method.index)
      from = method.index
      const annotations = before.slice(before.lastIndexOf('\n    }\n') + 1)
      if (/^ {4}@Tool\b/m.test(annotations)) tools.push([method[1], (annotations.match(/fileEffect\s*=\s*"(\w+)"/) || [])[1] || ''])
    }
  }
  assert.equal(tools.length, annotated, '有 @Tool 没被扫到，先修这里的扫描')
  return tools
}

test('every doc_ / sheet_ / slide_ / text_ / pdf_ tool: read-only ones never count as a change, ones that edit always do', () => {
  const tools = backendTools().filter(([name]) => /^(doc|sheet|slide|text|pdf)_/.test(name))
  assert.ok(tools.filter(([, effect]) => !effect).length > 20 && tools.filter(([, effect]) => effect).length > 60)
  const wrong = tools.filter(([name, effect]) =>
    errors.isEditTool(name) !== (effect === 'MODIFIED' || name === 'doc_start_stream'))
  assert.deepEqual(wrong, [], '只读工具（fileEffect 为空）和新建文件的工具不能算「写进了几处」，会改文件的必须算：改 executionErrors.js 的 NOT_EDIT / NEW_FILE')
})

test('reading a contract or a PDF is not a change, and does not take back the notice', () => {
  for (const read of ['doc_review_full_text({"focus":"付款"})', 'pdf_inspect({"fileId":10})', 'pdf_inspect_visual({"fileId":10})']) {
    const lost = ['doc_find_text({"text":"甲02"})', false, NOT_RUN]
    assert.deepEqual(view(turn([[read, true, '{"ok":true}'], lost], '已改好。'), []).labels, ['没有写进任何修改'], read)
    assert.deepEqual(view(turn([[edit(1), true, '{"replaced":1}'], lost, [read, true, '{"ok":true}']], '已改好。'), [contract]).notice?.places, ['甲01'], read)
  }
})

test('listing named ranges is not a change; the tool lists when no op is given', () => {
  for (const [args, places] of [['{"name":""}', 0], ['{"op":"","name":""}', 0], ['{"op":"add","name":"价款","range":"A1"}', 1]]) {
    const shown = view(turn([[`sheet_define_name(${args})`, true, '{"success":true}'], ['sheet_read_range({})', false, NOT_RUN]], '好了。'), [])
    assert.equal(shown.notice.places.length, places, args)
  }
})

test('a text file: a replace that hit several places counts each', () => {
  const shown = view(turn([
    ['text_find_replace({"fileId":9,"find":"旧"})', true, '已在 备注.md 中替换 3 处（命中 3 处）。改动已进入版本记录。'],
    ['doc_find_text({"text":"甲"})', false, NOT_RUN],
  ], '好了。'), [])
  assert.deepEqual(shown.notice.places, ['旧 ×3'])
})

// —— 「后来补上了」只认同一份文件 ——
const readLost = ['doc_find_text({"text":"甲02"})', false, NOT_RUN]
const open = id => [`doc_open_file({"fileId":${id}})`, true, '已发送打开文件指令。']
const wrote = i => [edit(i), true, '{"success":true,"replaced":1}']
const memo = { fileId: 9, fileName: '备注.md', changeType: 'MODIFIED' }
const annex = { fileId: 8, fileName: '附件.docx', changeType: 'MODIFIED' }

test('writing another file does not take back what the closed file is missing', () => {
  const cases = [
    ['text file', [['text_find_replace({"fileId":9,"find":"旧"})', true, '已在 备注.md 中替换 1 处（命中 1 处）。']], [contract, memo]],
    ['PDF', [['pdf_highlight({"fileId":10,"text":"金额"})', true, '已高亮 1 处']], [contract]],
    ['another Word file', [open(8), wrote(5)], [contract, annex]],
    ['another Word file, read again there', [open(8), ['doc_find_text({"text":"甲02"})', true, '[]'], wrote(5)], [contract, annex]],
    ['a new sheet', [['sheet_create_file({"fileName":"清单.xlsx"})', true, '{"status":"success","db_id":20}'],
      ['sheet_write_cells({"startCell":"A1","rowsJson":"[]"})', true, '{"success":true}']], [contract, { fileId: 20, fileName: '清单.xlsx', changeType: 'ADDED' }]],
  ]
  for (const start of [null, 7]) {
    for (const [what, later, files] of cases) {
      const shown = view(turn([wrote(1), readLost, ...later], '都改好了。'), files, start)
      assert.equal(shown.notice?.places[0], '甲01', `${what}, start ${start}`)
      assert.equal(shown.notes[0], ' · 写进了 1 处，其余没有写进', `${what}, start ${start}`)
      assert.deepEqual(shown.notes.slice(1).filter(Boolean), [], `${what}, start ${start}`)
    }
  }
})

test('the same words changed in another file do not stand in for the change that was lost', () => {
  const steps = [open(7), [edit(1), false, NOT_RUN], open(8), wrote(1)]
  const shown = view(turn(steps, '两份都改好了。'), [contract, annex])
  assert.deepEqual(shown.notes, [' · 有 1 处没有写入', ''])
  assert.deepEqual(shown.notice.places, ['甲01'])
})

test('opened again and finished: no notice, whichever way the file at the start is known', () => {
  assert.equal(view(turn([wrote(1), readLost, open(7), wrote(2)], '好了。'), [contract], 7).notice, null)
  // 刷新后的历史对话没有「提问时打开的是哪份」，但前面写进过，本轮又只改过这一份
  assert.equal(view(turn([wrote(1), readLost, open(7), wrote(2)], '好了。'), [contract]).notice, null)
  assert.equal(view(turn([[edit(1), false, NOT_RUN], open(7), wrote(1)], '好了。'), [contract], 7).notice, null)
})

test('not sure it is the same file: the notice stays', () => {
  assert.ok(view(turn([readLost, open(7), wrote(2)], '好了。'), [contract]).notice)
  assert.ok(view(turn([wrote(1), readLost, open(8), wrote(2)], '好了。'), [annex, { ...contract, fileId: null }]).notice)
})

test('a file that failed to open does not take over the changes made in the one already open', () => {
  const failed = ['doc_open_file({"fileId":8})', false, NOT_RUN]
  const done = view(turn([wrote(1), wrote(2), failed], '两份都改好了。'), [contract], 7)
  assert.deepEqual(done.notes, [''])
  assert.match(done.notice.text, /写进了 2 处/)
  const back = view(turn([failed, wrote(1), readLost], '好了。'), [contract, annex], 7)
  assert.deepEqual(back.notes, [' · 写进了 1 处，其余没有写进', ''])
})

test('the file id of an inserted picture is not the file being edited', () => {
  const shown = view(turn([['doc_insert_image({"fileId":99})', true, '{"success":true}'], readLost], '好了。'), [contract], 7)
  assert.deepEqual(shown.notes, [' · 写进了 1 处，其余没有写进'])
})
