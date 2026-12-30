// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 文件中途关掉，AI 仍说没写的那处「已改」：界面写几处、写了哪几处，只按工具回执算，不看 AI 的话。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { computed, ref } from 'vue'
import { createI18n } from 'vue-i18n'
import chatZh from '../../src/locales/zh-CN/chat.js'
import * as errors from '../../src/utils/executionErrors.js'
import { captureChatTimeline, visibleChatTimeline, isTimelineEntryActive } from '../../src/components/AgentMessage/chatTimeline.mjs'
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
function view(bubble, fileChanges) {
  const source = readFileSync(new URL('../../src/components/AgentMessage/RootBubble.vue', import.meta.url), 'utf8')
  const body = source.match(/<script setup>([\s\S]*?)<\/script>/)[1].replace(/^import .*$/gm, '')
  const deps = {
    inject: () => null, computed, ref, watch: () => {}, onBeforeUnmount: () => {},
    t: (key, named, n) => i18n.global.t(key, named || {}, n), defineProps: () => ({ bubble, isLatest: true, fileChanges }), defineEmits: () => () => {},
    visibleChatTimeline, isTimelineEntryActive, APPROVAL_PLAN_TYPES, toolDisplayName: () => '编辑', ...errors,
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
