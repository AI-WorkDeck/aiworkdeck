// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 一轮做完以后，中间几步收成一行（dev-board#3182）：哪些收、写几份、什么时候先不收。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { computed, nextTick, reactive, ref, watch } from 'vue'
import { createI18n } from 'vue-i18n'
import chatZh from '../../src/locales/zh-CN/chat.js'
import * as errors from '../../src/utils/executionErrors.js'
import { visibleChatTimeline, isTimelineEntryActive } from '../../src/components/AgentMessage/chatTimeline.mjs'
import { APPROVAL_PLAN_TYPES } from '../../src/components/AgentMessage/chatTurns.mjs'
import { groupTurn, runCounts } from '../../src/components/AgentMessage/turnWork.mjs'

const tool = (code, output = 'ok', status = 'success') => ({ type: 'tool', code, output, status })
const procs = (...items) => [{ items }]
const read = (id, name) => tool(`extract_file_text({"fileId":${id}})`, `[文件 ${name}]\n正文`)
const edit = text => tool(`doc_find_replace({"findText":"${text}","replaceText":"乙"})`, '{"success":true,"replaced":1}')

/** 按顺序拼一条时间线：字符串是正文，其余原样。 */
function line(...parts) {
  let content = ''
  const timeline = parts.map((part, key) => {
    if (typeof part !== 'string') return { key, ...part }
    const start = content.length
    content += part
    return { key, type: 'text', start, end: content.length }
  })
  return { timeline, content }
}
const think = { type: 'thinking', data: { duration: 3 } }
const run = (...items) => ({ type: 'execution', procs: procs(...items) })
const members = (...parts) => { const { timeline, content } = line(...parts); return groupTurn(timeline, content).map(fold => fold.members) }

test('steps fold together with the short notes between them; the answer never does', () => {
  assert.deepEqual(members(think, '先看合同。', run(read(1, 'a')), '再改。', run(edit('甲')), '已改好。'), [[0, 1, 2, 3, 4]])
})

test('a single step gets no extra line', () => {
  assert.deepEqual(members(run(read(1, 'a')), '看完了。'), [])
  assert.deepEqual(members(think, '答复。'), [])
  assert.deepEqual(members('答复。'), [])
  assert.deepEqual(groupTurn([], ''), [])
})

test('long or multi-line text stays outside and splits the run', () => {
  const long = '甲'.repeat(121)
  assert.deepEqual(members(think, run(read(1, 'a')), long, think, run(edit('甲')), '好了。'), [[0, 1], [3, 4]])
  assert.deepEqual(members(think, '一\n二', run(read(1, 'a')), '好了。'), [])
})

test('the last text stays outside even when steps follow it', () => {
  assert.deepEqual(members(think, run(read(1, 'a')), '好了。', run(edit('甲'))), [[0, 1]])
})

test('a card that waits for the lawyer, and the title, are never folded away', () => {
  const card = { type: 'artifact', data: {} }
  assert.deepEqual(members(think, run(read(1, 'a')), card, run(read(2, 'b')), think, '好了。'), [[0, 1], [3, 4]])
  assert.deepEqual(members(think, { type: 'title' }, run(read(1, 'a')), '好了。'), [])
})

const counts = (...items) => runCounts(procs(...items), 7).map(({ kind, n }) => `${kind} ${n}`)

test('files are counted once each, in the order they came up', () => {
  assert.deepEqual(counts(read(1, 'a'), read(2, 'b'), read(1, 'a'), edit('甲'), edit('丙')), ['read 2', 'edited 1'])
  assert.deepEqual(counts(read(7, 'a'), tool('doc_get_document_text({})')), ['read 1'])
})

test('only what succeeded counts', () => {
  assert.deepEqual(counts(read(1, 'a'), tool('extract_file_text({"fileId":2})', '失败', 'error')), ['read 1'])
  assert.deepEqual(counts(read(1, 'a'), tool('doc_find_replace({"findText":"x"})', '{"replaced":0}')), ['read 1', 'other 1'])
})

test('a new file that is then written to is one new file, not also a changed one', () => {
  assert.deepEqual(counts(tool('sheet_create_file({"fileName":"表"})', '{"db_id":31}'), tool('sheet_write_cells({"startCell":"A1"})')), ['created 1'])
  assert.deepEqual(counts(tool('text_write_file({"fileName":"a.md","content":"x"})', '{"status":"success","db_id":9}')), ['created 1'])
  assert.deepEqual(counts(tool('text_write_file({"fileId":9,"content":"x"})', '{"status":"success","db_id":9}')), ['edited 1'])
})

test('reviews and lookups have their own words; notes the AI keeps for itself are left out', () => {
  assert.deepEqual(counts(tool('review_files({})', '已读 12 / 30 份文件'), tool('review_files({})', '已读 30 / 30 份文件')), ['reviewed 30'])
  assert.deepEqual(counts(tool('law_search({})'), tool('search_web({})'), tool('todo_write({})')), ['lookedUp 2'])
})

test('when it cannot tell which file, it does not state a number of files', () => {
  // 打开了一份新的，却认不出是哪份
  assert.deepEqual(counts(read(1, 'a'), edit('甲'), tool('doc_open_file({"fileName":"b"})'), edit('乙')), ['read 1', 'other 3'])
  // 两批不同的文件，可能有重合
  assert.deepEqual(counts(tool('review_files({})', '已读 3 / 3 份文件'), tool('review_files({})', '已读 5 / 5 份文件')), [])
  assert.deepEqual(counts(tool('create_folder({})'), tool('todo_write({})')), [])
})

// —— 界面上那一行 ——
const i18n = createI18n({ legacy: false, locale: 'zh-CN', messages: { 'zh-CN': { chat: chatZh } } })
const source = readFileSync(new URL('../../src/components/AgentMessage/RootBubble.vue', import.meta.url), 'utf8')
const script = source.match(/<script setup>([\s\S]*?)<\/script>/)[1].replace(/^import .*$/gm, '')

function view(items, { streaming = false, reading = false } = {}) {
  const bubble = reactive({ content: '好了。', processes: [], artifacts: [], isStreaming: streaming, thinking: {} })
  const { timeline } = line(think, run(...items), '好了。')
  const deps = {
    inject: key => (key === 'chatReading' ? () => reading : null), computed, ref, watch, onBeforeUnmount: () => {},
    t: (key, named, n) => i18n.global.t(key, named || {}, n), defineProps: () => ({ bubble, isLatest: true, fileChanges: [], startFileId: 7 }), defineEmits: () => () => {},
    visibleChatTimeline: () => timeline, isTimelineEntryActive, APPROVAL_PLAN_TYPES, toolDisplayName: () => '编辑', groupTurn, runCounts, ...errors,
  }
  const api = new Function(...Object.keys(deps), script + '\nstopTicker(); return { workAt, isShown, isSpread, toggleWork, toggleEntry, workLabel, workHasError, timeline }')(...Object.values(deps))
  return { ...api, bubble, shown: () => timeline.map((_, i) => api.isShown(i)) }
}

test('a finished turn shows one sentence and the answer; a click brings the steps back', () => {
  const v = view([read(1, 'a'), read(2, 'b'), edit('甲')])
  assert.equal(v.workLabel(v.workAt(0)), '读了 2 份文件，改了 1 份文件')
  assert.deepEqual(v.shown(), [false, false, true])
  v.toggleWork(v.workAt(0))
  assert.deepEqual(v.shown(), [true, true, true])
  v.toggleWork(v.workAt(0))
  assert.deepEqual(v.shown(), [false, false, true])
})

test('once the sentence is opened, the steps are listed straight away, without a second summary', () => {
  const v = view([read(1, 'a'), edit('甲')])
  const steps = v.timeline.value.findIndex(entry => entry.type === 'execution')
  assert.equal(v.isSpread(steps), false)
  v.toggleWork(v.workAt(0))
  assert.equal(v.isSpread(steps), true)
  assert.equal(v.timeline.value.some((entry, i) => entry.type !== 'execution' && v.isSpread(i)), false)
  assert.match(source, /class="activity-summary"[^>]*v-if="!isSpread\(index\)"|v-if="!isSpread\(index\)"[^>]*class="activity-summary"/)
  // 只有一步、没有外面那一行时，照旧自己写总述
  const single = view([])
  assert.equal(single.isSpread(0), false)
})

test('an edit that was not written, or a step that failed, is said on that line in red', () => {
  const lost = view([read(1, 'a'), tool('doc_find_replace({"findText":"甲"})', '{"code":"EDITOR_NOT_EXECUTED"}', 'error')])
  assert.match(lost.workLabel(lost.workAt(0)), /没有写/)
  assert.equal(lost.workHasError(lost.workAt(0)), true)
  const failed = view([read(1, 'a'), tool('law_search({})', '超时', 'error')])
  assert.equal(failed.workLabel(failed.workAt(0)), '2 项操作 · 有操作未完成')
  assert.equal(failed.workHasError(failed.workAt(0)), true)
})

test('while it is answering every step stays in view, and folds when it is done', async () => {
  const v = view([read(1, 'a')], { streaming: true })
  assert.equal(v.workAt(0), undefined)
  assert.deepEqual(v.shown(), [true, true, true])
  v.bubble.isStreaming = false
  await nextTick()
  assert.deepEqual(v.shown(), [false, false, true])
})

test('it stays open when the reader has scrolled up, or opened a step', async () => {
  const scrolled = view([read(1, 'a')], { streaming: true, reading: true })
  scrolled.bubble.isStreaming = false
  await nextTick()
  assert.deepEqual(scrolled.shown(), [true, true, true])

  const opened = view([read(1, 'a')], { streaming: true })
  opened.toggleEntry(opened.timeline.value[1], 1)
  opened.bubble.isStreaming = false
  await nextTick()
  assert.deepEqual(opened.shown(), [true, true, true])
  opened.toggleWork(opened.workAt(0))
  assert.deepEqual(opened.shown(), [false, false, true])
})
