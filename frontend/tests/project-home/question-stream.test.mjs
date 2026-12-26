// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// B6（dev-board#481）定向复测：真实解析器与 Vue 响应式，问题正文必须在本轮结束时可见，
// 不依赖用户再发一条消息触发刷新。没有复现「折叠点不开」，此文件只钉住数据到卡片的契约。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { ref, reactive, nextTick, computed, watchEffect } from 'vue'
import { createProtocolTagRegex, decodeProtocolTags, decodeProtocolTagsIncremental } from '../../src/composables/agentTagProtocol.mjs'
import {
  applyInboxReceipt,
  applyInboxSnapshot,
  applyInputApplied,
  createInboxState,
  markInboxEvent,
  removeInboxItem,
  replaceInboxItem,
} from '../../src/composables/agentInboxState.mjs'
import { ASK_USER_KIND, decodeAttr, normalizeAskUserEvent } from '../../src/utils/askUserAnswer.mjs'
import { captureChatTimeline, visibleChatTimeline } from '../../src/components/AgentMessage/chatTimeline.mjs'
import { nextBubbleId } from '../../src/composables/bubbleId.js'
import { documentEditedFromProcesses } from '../../src/utils/useInDocumentVisibility.js'

import { buildAgentStreamFactory } from '../_lib/agent-stream-factory.mjs'

function stream(overrides = {}) {
  const value = buildAgentStreamFactory({
    expose: 'handleEvent, currentAssistantBubble, createAssistantBubble, createUserBubble',
    getAgentInbox: overrides.getAgentInbox,
    updateAgentInboxItem: overrides.updateAgentInboxItem,
    deleteAgentInboxItem: overrides.deleteAgentInboxItem,
  })
  const bubble = value.createAssistantBubble()
  bubble.isStreaming = true
  value.bubbles.value.push(bubble)
  value.currentAssistantBubble.value = bubble
  return value
}

function deferred() {
  let resolve
  let reject
  const promise = new Promise((res, rej) => { resolve = res; reject = rej })
  return { promise, resolve, reject }
}

const QUESTION = '时间跨度请选择：'
const OPTIONS = ['仅争议期间', '合同签订至起诉', '全部事实']
const MARKUP = `<question>${QUESTION}${OPTIONS.map(o => `<option>${o}</option>`).join('')}</question>`

for (const chunkSize of [1, 7, 9999]) {
  test(`反问按 ${chunkSize} 字符分片：本轮结束即显示正文与三选项，无需下一条用户消息`, async () => {
    const s = stream()
    let visible = ''
    const stop = watchEffect(() => {
      const b = s.bubbles.value[0]
      visible = b.question ? `${b.question.text}|${b.question.options.join('|')}|${!b.isStreaming}` : ''
    })
    for (let i = 0; i < MARKUP.length; i += chunkSize) {
      s.handleEvent('text_delta', JSON.stringify({ content: MARKUP.slice(i, i + chunkSize) }))
    }
    s.handleEvent('bubble_end', JSON.stringify({ status: 'awaiting_input' }))
    await nextTick()
    assert.equal(visible, `${QUESTION}|${OPTIONS.join('|')}|true`)
    assert.equal(s.bubbles.value[0].content, '', '问题正文只渲染一次，不串进普通正文')
    assert.equal(s.agentAwaitingInput.value, true)
    assert.equal(s.bubbles.value.length, 1, '测试未靠添加新消息触发刷新')
    stop()
  })
}

test('dev-board#2817：交办确认卡标记里的模型名读回卡上（历史回灌走同一条解析）', async () => {
  const s = stream()
  s.handleEvent('text_delta', JSON.stringify({ content: '<question kind="ask_user" id="ask-1" header="交办" confirm="assignment" other="false" model="v/m" modelName="A &amp; B: M 1">出摘要<option>确认</option><option>取消</option></question>' }))
  s.handleEvent('bubble_end', JSON.stringify({ status: 'awaiting_input' }))
  await nextTick()
  const q = s.bubbles.value[0].question
  assert.deepEqual([q.id, q.confirmKind, q.allowOther, q.modelName], ['ask-1', 'assignment', false, 'A & B: M 1'])
})

test('模型漏闭合 question 时，bubble_end 冲出缓冲，开放式问题仍完整可见', async () => {
  const s = stream()
  const questionText = computed(() => s.bubbles.value[0].question?.text || '')
  s.handleEvent('text_delta', JSON.stringify({ content: `<question>${QUESTION}` }))
  s.handleEvent('bubble_end', JSON.stringify({ status: 'awaiting_input' }))
  await nextTick()
  assert.equal(questionText.value, QUESTION)
  assert.equal(s.bubbles.value[0].isStreaming, false)
})

test('inbox snapshot and applied event render steering once and keep one empty assistant segment', () => {
  const s = stream()
  s.handleEvent('plan_update', JSON.stringify({ todos: [{ content: 'Inherited task', status: 'in_progress' }] }))
  s.bubbles.value.unshift(s.createUserBubble('initial request'))

  s.handleEvent('inbox_updated', JSON.stringify({
    runId: 'run-1',
    status: 'RUNNING',
    items: [{ id: 'message-1', message: 'first steer', state: 'pending', runId: 'run-1', sequence: 1 }],
  }))
  const firstApplied = {
    messageId: 'message-1', runId: 'run-1', sequence: 1,
    message: 'canonical first steer', displayText: 'first steer', clientRequestId: 'request-1', submissionMode: 'steer',
  }
  s.handleEvent('input_applied', JSON.stringify(firstApplied))
  s.handleEvent('input_applied', JSON.stringify(firstApplied))

  assert.deepEqual(s.bubbles.value.map((bubble) => bubble.role), ['USER', 'USER', 'ASSISTANT'])
  assert.equal(s.bubbles.value[1].content, 'canonical first steer')
  assert.equal(s.bubbles.value[1].displayContent, 'first steer')

  s.handleEvent('inbox_updated', JSON.stringify({
    runId: 'run-1',
    status: 'RUNNING',
    items: [
      { id: 'message-1', message: 'canonical first steer', state: 'applied', runId: 'run-1', sequence: 1 },
      { id: 'message-2', message: 'second steer', state: 'pending', runId: 'run-1', sequence: 2 },
    ],
  }))
  s.handleEvent('input_applied', JSON.stringify({
    messageId: 'message-2', runId: 'run-1', sequence: 2, message: 'second steer', submissionMode: 'steer',
  }))
  s.handleEvent('input_applied', JSON.stringify({
    messageId: 'stale-message', runId: 'old-run', sequence: 99, message: 'must stay hidden', submissionMode: 'steer',
  }))

  assert.deepEqual(s.bubbles.value.map((bubble) => bubble.role), ['USER', 'USER', 'USER', 'ASSISTANT'])
  assert.deepEqual(s.bubbles.value.filter((bubble) => bubble.role === 'USER').map((bubble) => bubble.content),
    ['initial request', 'canonical first steer', 'second steer'])
  assert.equal(s.bubbles.value.at(-1).planTodos[0].content, 'Inherited task')
})

test('a restore snapshot that resolves after input_applied cannot restore a phantom pending item', async () => {
  const request = deferred()
  const s = stream({ getAgentInbox: async () => request.promise })
  s.setConversationId('conversation-1')

  const restoring = s.restoreInbox()
  s.handleEvent('inbox_updated', JSON.stringify({
    runId: 'run-1', status: 'RUNNING',
    items: [{ id: 'message-1', message: 'steer', state: 'pending', runId: 'run-1', sequence: 1 }],
  }))
  s.handleEvent('input_applied', JSON.stringify({
    messageId: 'message-1', runId: 'run-1', sequence: 1, message: 'steer', submissionMode: 'steer',
  }))
  request.resolve({
    runId: 'run-1', status: 'RUNNING',
    items: [{ id: 'message-1', message: 'steer', state: 'pending', runId: 'run-1', sequence: 1 }],
  })
  await restoring

  assert.equal(s.inboxState.items.length, 1)
  assert.equal(s.inboxState.items[0].state, 'applied')
})

test('an edit response that resolves after switching conversations cannot overwrite the new inbox', async () => {
  const request = deferred()
  const s = stream({ updateAgentInboxItem: async () => request.promise })
  s.setConversationId('conversation-1')
  s.handleEvent('inbox_updated', JSON.stringify({
    runId: 'run-1', status: 'RUNNING', items: [{ id: 'old', message: 'old', state: 'pending' }],
  }))

  const editing = s.updateInbox('old', { message: 'edited', expectedRevision: 1 })
  s.setConversationId('conversation-2')
  s.handleEvent('inbox_updated', JSON.stringify({
    runId: 'run-2', status: 'RUNNING', items: [{ id: 'new', message: 'new', state: 'pending' }],
  }))
  request.resolve({ id: 'old', message: 'edited', state: 'pending', revision: 2 })
  await editing

  assert.deepEqual(s.inboxState.items.map(item => item.id), ['new'])
})

test('a delete response that resolves after switching conversations cannot overwrite the new inbox', async () => {
  const request = deferred()
  const s = stream({ deleteAgentInboxItem: async () => request.promise })
  s.setConversationId('conversation-1')
  s.handleEvent('inbox_updated', JSON.stringify({
    runId: 'run-1', status: 'RUNNING', items: [{ id: 'old', message: 'old', state: 'pending' }],
  }))

  const deleting = s.deleteInbox('old', 1)
  s.setConversationId('conversation-2')
  s.handleEvent('inbox_updated', JSON.stringify({
    runId: 'run-2', status: 'RUNNING', items: [{ id: 'new', message: 'new', state: 'pending' }],
  }))
  request.resolve({ runId: 'run-1', status: 'RUNNING', items: [] })
  await deleting

  assert.deepEqual(s.inboxState.items.map(item => item.id), ['new'])
})

test('a late HTTP receipt after New Chat cannot repopulate the new conversation', async () => {
  const originalFetch = globalThis.fetch
  let releaseReceipt
  globalThis.fetch = async (url, options = {}) => {
    if (url.includes('/api/agent/connect/')) {
      return {
        ok: true,
        body: {
          getReader: () => ({
            read: () => new Promise((resolve, reject) => {
              if (options.signal.aborted) {
                reject(new DOMException('aborted', 'AbortError'))
                return
              }
              options.signal.addEventListener('abort', () => reject(new DOMException('aborted', 'AbortError')), { once: true })
            }),
          }),
        },
      }
    }
    if (url.includes('/api/agent/tasks/active')) {
      return { ok: true, json: async () => [] }
    }
    if (url.endsWith('/api/agent/chat')) {
      return new Promise((resolve) => { releaseReceipt = resolve })
    }
    throw new Error(`unexpected fetch ${url}`)
  }

  try {
    const s = stream()
    s.clearBubbles()
    s.setConversationId('old-conversation')
    const pending = s.sendMessage({
      prompt: 'keep working', projectId: '1', clientRequestId: 'request-old', submissionMode: 'steer',
    })
    while (!releaseReceipt) await Promise.resolve()

    s.setConversationId(null)
    s.clearBubbles()
    releaseReceipt({
      ok: true,
      status: 200,
      json: async () => ({
        status: 'accepted', messageId: 'message-old', runId: 'run-old', submissionMode: 'steer', state: 'applied',
      }),
    })

    const receipt = await pending
    assert.equal(receipt.messageId, 'message-old')
    assert.equal(s.currentConversationId.value, null)
    assert.deepEqual(s.bubbles.value, [])
    assert.deepEqual(s.inboxState.items, [])
  } finally {
    globalThis.fetch = originalFetch
  }
})

test('applying an interjection preserves buffered text in its original assistant segment', () => {
  const s = stream()
  s.bubbles.value.unshift(s.createUserBubble('initial request'))
  s.handleEvent('text_delta', JSON.stringify({ content: 'Visible untagged reply before steer' }))
  s.handleEvent('input_applied', JSON.stringify({ messageId: 'steer-buffer', message: 'Focus on payment', runId: 'run-buffer', sequence: 1 }))
  const prior = s.bubbles.value.filter(b => b.role === 'ASSISTANT')[0]
  assert.equal(prior.content, 'Visible untagged reply before steer')
  assert.equal(prior.isStreaming, false)
  s.handleEvent('text_delta', JSON.stringify({ content: '<final>New reply after steer</final>' }))
  s.handleEvent('bubble_end', JSON.stringify({ status: 'finished' }))
  assert.equal(s.bubbles.value.at(-1).content, 'New reply after steer')
  assert.equal(prior.content, 'Visible untagged reply before steer')
})

for (const chunkSize of [1, 7, 9999]) {
  test(`timeline preserves interleaved text/thinking/tools across ${chunkSize}-character deltas`, () => {
    const s = stream()
    const markup = '<thinking>First thought</thinking>Before.<process name="Read"><tool_code>read_file({})</tool_code></process><tool_output status="SUCCESS">Read result</tool_output><thinking>Second thought</thinking>After.<final>Final reply.</final>'
    for (let i = 0; i < markup.length; i += chunkSize) s.handleEvent('text_delta', JSON.stringify({ content: markup.slice(i, i + chunkSize) }))
    s.handleEvent('bubble_end', JSON.stringify({ status: 'finished' }))
    const bubble = s.bubbles.value[0]
    const entries = visibleChatTimeline(bubble)
    assert.deepEqual(entries.map(e => e.type), ['thinking', 'text', 'execution', 'thinking', 'text'])
    assert.equal(entries[2].procs[0].items[0].output, 'Read result')
    assert.equal(bubble.content, 'Before.After.\n\nFinal reply.')
    assert.equal(entries[3].data.content, 'Second thought')
    s.resetSSE()
  })
}

test('history replay preserves order, separate tool calls, markdown fences and unfinished questions without changing the active parser', () => {
  const s = stream()
  const code = '```js\nconst x = 1\n```'
  const markup = `<final>Before.</final><process name="One"><tool_code>one({})</tool_code><tool_output status="SUCCESS">one result</tool_output></process><thinking>Review</thinking><process name="Two"><tool_code>two({})</tool_code><tool_output status="FAILURE">two failure</tool_output></process><final>${code}</final><question>Choose<option>A</option>`
  const bubble = s.parseAssistantHistory(markup)
  assert.deepEqual(visibleChatTimeline(bubble).map(e => e.type), ['text', 'execution', 'thinking', 'execution', 'text'])
  assert.equal(new Set(bubble.processes.map(p => p.id)).size, 2)
  assert.equal(bubble.processes[0].items[0].output, 'one result')
  assert.equal(bubble.processes[1].items[0].output, 'two failure')
  assert.equal(bubble.processes[1].items[0].status, 'error')
  assert.ok(bubble.content.includes(code))
  assert.equal(bubble.question.text, 'Choose')
  assert.deepEqual(bubble.question.options, ['A'])
  assert.equal(s.bubbles.value.length, 1)
  s.handleEvent('text_delta', JSON.stringify({ content: '<final>Live' }))
  assert.equal(s.bubbles.value[0].content, 'Live', 'final streams before a closing tag')
  s.resetSSE()
})

test('reconnect rebuilds one ordered timeline and accepts subsequent text without duplication', () => {
  const s = stream()
  const content = 'Before.<process><tool_code>read_file({})</tool_code></process><tool_output status="SUCCESS">OK</tool_output><final>After'
  s.handleEvent('state_recovery', JSON.stringify({ content }))
  s.handleEvent('state_recovery', JSON.stringify({ content }))
  s.handleEvent('text_delta', JSON.stringify({ content: ' recovery.</final>' }))
  const bubble = s.bubbles.value[0]
  assert.deepEqual(visibleChatTimeline(bubble).map(e => e.type), ['text', 'execution', 'text'])
  assert.equal(bubble.content, 'Before.\n\nAfter recovery.')
  assert.equal(bubble.processes.length, 1)
  s.resetSSE()
})

// dev-board#481 复现：重连落在「停机等回答」前后——state_recovery 把快照（含 <question>）重放进气泡并
// 置为流式，紧接着只来一条 run_state AWAITING_INPUT，bubble_end 随旧连接丢了。改动前气泡永远
// isStreaming=true，问题卡 actionable=false：选项点不动，直到用户另发一句话。
for (const status of ['AWAITING_INPUT', 'FINISHED']) {
  test(`重连快照之后只收到 run_state ${status}：本轮落定，问题卡可作答`, async () => {
    const s = stream()
    s.bubbles.value[0].isStreaming = false
    s.isStreaming.value = false
    s.handleEvent('state_recovery', JSON.stringify({ content: '我需要先确认一件事。\n' + MARKUP }))
    assert.equal(s.isStreaming.value, true, '前提：快照续流把气泡置为流式')
    s.handleEvent('run_state', JSON.stringify({ status }))
    await nextTick()
    const b = s.bubbles.value.at(-1)
    assert.equal(b.isStreaming, false, '气泡仍是流式，问题卡就一直不可作答')
    assert.equal(s.isStreaming.value, false)
    assert.equal(b.question?.text, QUESTION)
    assert.deepEqual(b.question?.options, OPTIONS)
    if (status === 'AWAITING_INPUT') assert.equal(s.agentAwaitingInput.value, true)
  })
}

test('run_state RUNNING 不收尾：后台还在跑，照旧等续流', async () => {
  const s = stream()
  s.handleEvent('run_state', JSON.stringify({ status: 'RUNNING' }))
  await nextTick()
  assert.equal(s.bubbles.value[0].isStreaming, true)
  assert.equal(s.isStreaming.value, true)
})

// 审查（PR #1902）：被取消 / 进程被杀 / 出错的一轮，快照里仍在跑的工具卡不能被收成「成功」
for (const [status, expected] of [['CANCELLED', 'error'], ['INTERRUPTED', 'error'], ['ERROR', 'error'], ['AWAITING_INPUT', 'success']]) {
  test(`重连快照里仍在跑的工具卡，run_state ${status} 后落成 ${expected}`, async () => {
    const s = stream()
    s.bubbles.value[0].isStreaming = false
    s.isStreaming.value = false
    s.handleEvent('state_recovery', JSON.stringify({ content: '<process name="检索法规"><tool_code>law_search({})</tool_code></process>' }))
    const tools = () => (s.bubbles.value.at(-1).processes || []).flatMap(p => (p.items || []).filter(i => i.type === 'tool'))
    assert.ok(tools().length > 0 && tools().every(i => i.status === 'loading'), '前提：快照里有一张仍在跑的工具卡 ' + JSON.stringify(tools()))
    s.handleEvent('run_state', JSON.stringify({ status }))
    await nextTick()
    assert.equal(s.bubbles.value.at(-1).isStreaming, false)
    assert.deepEqual([...new Set(tools().map(i => i.status))], [expected])
  })
}

test('dev-board#2130: newlines between options do not leave a blank gap in the question text', async () => {
  const s = stream()
  const markup = '<question>\nDeep red marks only one spot: the decisive point of this case.\n\n'
    + '<option>0. No deep red on the whole figure</option>\n\n<option>1. 2023-09-15 statement confirmed</option>\n\n'
    + '(no reply = I choose one spot and explain why)\n</question>'
  s.handleEvent('text_delta', JSON.stringify({ content: markup }))
  s.handleEvent('bubble_end', JSON.stringify({ status: 'awaiting_input' }))
  await nextTick()
  const q = s.bubbles.value[0].question
  assert.equal(q.text, 'Deep red marks only one spot: the decisive point of this case.\n\n(no reply = I choose one spot and explain why)')
  assert.deepEqual(q.options, ['0. No deep red on the whole figure', '1. 2023-09-15 statement confirmed'])
})
