// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
/**
 * dev-board#2810：回答里的违约金金额在文件里没找到时的那一句只给律师看。
 * 它走 bubble.amountNote，气泡外单独一行；插入文档、替换选区、导出、存知识库、复制拿到的文字里都没有它。
 */
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { computed, ref } from 'vue'
import { buildAgentStreamFactory } from '../_lib/agent-stream-factory.mjs'

const read = (p) => readFileSync(new URL('../../src/' + p, import.meta.url), 'utf8')
const NOTE = '以下金额没有在文件里找到：2,265元。'

function finishedBubble(note) {
  const s = buildAgentStreamFactory({ expose: 'handleEvent, createAssistantBubble, currentAssistantBubble' })
  s.currentAssistantBubble.value = s.createAssistantBubble()
  s.handleEvent('text_delta', JSON.stringify({ content: '<final>违约金为2,265元。</final>' }))
  s.handleEvent('bubble_end', JSON.stringify(note ? { status: 'finished', amountNote: note } : { status: 'finished' }))
  return s.currentAssistantBubble.value
}

/** 真脚本：点「用到文档」菜单里的每一项与「复制」会拿到什么 */
function mount(bubble) {
  const body = read('components/AgentMessage/RootBubble.vue').match(/<script setup>([\s\S]*?)<\/script>/)[1].replace(/^import .*$/gm, '')
  const sent = []
  const view = new Function('inject', 'computed', 'ref', 'watch', 'onBeforeUnmount', 't', 'defineProps', 'defineEmits',
    'visibleChatTimeline', 'isTimelineEntryActive', 'legalReadableText', 'allowPlainJsonLegalReferences', 'answerPlainText', 'humanizeToolNames',
    body + '\nreturn { sendAction, copyableText }')(
    () => null, computed, ref, () => {}, () => {}, (k) => k, () => ({ bubble }), () => (name, payload) => sent.push(payload),
    () => [], () => false, (x) => x, () => false, (x) => x, (x) => x)
  return { view, sent }
}

test('结束事件里的那一句落在单独的字段，正文一个字不多', () => {
  const bubble = finishedBubble(NOTE)
  assert.equal(bubble.amountNote, NOTE)
  assert.equal(bubble.content.trim(), '违约金为2,265元。')
  assert.equal(finishedBubble('').amountNote, '')
})

test('进文档、导出、存知识库、复制的文字里没有那一句', () => {
  const { view, sent } = mount(finishedBubble(NOTE))
  const types = [...read('components/AgentMessage/RootBubble.vue').matchAll(/(?:pickAction|sendAction)\('([^']+)'\)/g)].map((m) => m[1])
  assert.ok(types.length >= 3, '菜单里的动作没找到：' + types)
  types.forEach((type) => view.sendAction(type))
  assert.equal(sent.length, types.length)
  for (const text of [...sent.map((p) => JSON.stringify(p)), view.copyableText.value]) {
    assert.ok(text.includes('2,265元'))
    assert.ok(!text.includes('没有在文件里找到'), text)
  }
})

test('气泡里看得到它，重开对话从历史里取回', () => {
  assert.match(read('components/AgentMessage/RootBubble.vue'), /<div v-if="bubble\.amountNote"[^>]*>\{\{ bubble\.amountNote \}\}<\/div>/)
  assert.match(read('components/ChatInterface.vue'), /bubble\.amountNote = msg\.amountNote \|\| ''/)
})
