// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2110：计划停机等审批时，执行组标题不能说「已执行 N 项操作」（会被读成计划已经跑了），
// 也不能是红色的「有操作未完成」；改为中性的「等待你确认计划」，审批之后恢复「已执行」。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { computed, ref, reactive } from 'vue'
import { captureChatTimeline, visibleChatTimeline, isTimelineEntryActive } from '../../src/components/AgentMessage/chatTimeline.mjs'
import { groupTurn, runCounts } from '../../src/components/AgentMessage/turnWork.mjs'
import { APPROVAL_PLAN_TYPES } from '../../src/components/AgentMessage/chatTurns.mjs'
import { hasUnrecoveredError, unwrittenEdits, interruptedWrites, startFileOf, fileEdits } from '../../src/utils/executionErrors.js'

function mount(bubble) {
  const source = readFileSync(new URL('../../src/components/AgentMessage/RootBubble.vue', import.meta.url), 'utf8')
  const body = source.match(/<script setup>([\s\S]*?)<\/script>/)[1].replace(/^import .*$/gm, '')
  return new Function('inject', 'computed', 'ref', 'watch', 'onBeforeUnmount', 't', 'defineProps', 'defineEmits',
    'visibleChatTimeline', 'isTimelineEntryActive', 'APPROVAL_PLAN_TYPES', 'hasUnrecoveredError', 'unwrittenEdits', 'interruptedWrites', 'startFileOf', 'fileEdits', 'groupTurn', 'runCounts', body + '\nreturn { timeline, activityLabel }')(
    () => null, computed, ref, () => {}, () => {}, k => k, () => ({ bubble, isLatest: true }), () => () => {},
    visibleChatTimeline, isTimelineEntryActive, APPROVAL_PLAN_TYPES, hasUnrecoveredError, unwrittenEdits, interruptedWrites, startFileOf, fileEdits, groupTurn, runCounts)
}

function planTurn(status) {
  const bubble = reactive({ thinking: { status: 'idle', content: '' }, content: '', processes: [], artifacts: [], isStreaming: true })
  bubble.processes.push({ id: 'a', stepIndex: 0, items: [{ type: 'tool', status: 'success', code: 'todo_write({})' }] })
  captureChatTimeline(bubble)
  bubble.artifacts.push({ id: 'p', type: 'implementation_plan', status, data: '1. ...' })
  captureChatTimeline(bubble)
  bubble.isStreaming = false
  return mount(bubble)
}

const executionLabel = view => {
  const i = view.timeline.value.findIndex(e => e.type === 'execution')
  return view.activityLabel(view.timeline.value[i], i)
}

test('plan awaiting approval: execution header says waiting, not executed', () => {
  assert.equal(executionLabel(planTurn('draft')), 'chat.timelineAwaitingApproval')
})

test('after the plan is approved the header goes back to executed', () => {
  assert.equal(executionLabel(planTurn('approved')), 'chat.timelineExecuted')
})
