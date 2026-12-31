// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 点开一条对话、历史还没取回时发的话，必须进点中的那条；没换成就不发。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { chatOpeningData, chatOpeningMethods } from '../../src/pages/project-overview/chatOpening.js'

const PAGE = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
const method = (head, args) => {
  const start = PAGE.indexOf(`\n    ${head} {\n`); assert.ok(start > 0, head)
  const end = PAGE.indexOf('\n    },\n', start)
  return PAGE.slice(start + head.length + 7, end)
}
const AsyncFunction = (async () => {}).constructor
const loadHistoryChat = new AsyncFunction('getAiHistory', 'uni', 'console', 'chat', method('async loadHistoryChat(chat)'))
const changed = new Function('id', method('onChatConversationChanged(id)'))

const turn = () => new Promise((resolve) => setTimeout(resolve, 0))
function setup({ mounted = true, current = 'A' } = {}) {
  const requests = [], toasts = [], loaded = []
  const chat = { currentConversationId: current, loadMessages(id) { this.currentConversationId = id; loaded.push(id); page.onChatConversationChanged(id) } }
  const page = {
    ...chatOpeningData(), ...chatOpeningMethods, $refs: mounted ? { chatInterface: chat } : {}, $t: (key) => key, projectId: 1,
    currentConversationId: current, pluginReadOnlySource: null, chatHistoryList: [], unreadConversations: [], isFirmMode: true, cancelRestartRecovery() {},
    onChatConversationChanged: changed,
    loadHistoryChat(c) {
      return loadHistoryChat.call(this, ({ conversationId }) => new Promise((resolve, reject) => requests.push({ id: conversationId, resolve, reject })), { showToast: ({ title }) => toasts.push(title) }, { error() {} }, c)
    },
  }
  return { page, chat, requests, toasts, loaded }
}

test('没有在换对话时不用等', () => {
  assert.equal(setup().page.awaitChatOpening(), null)
})

test('历史还没取回就发：等到换好，发进点中的那条', async () => {
  const { page, chat, requests } = setup()
  page.loadHistoryChat({ conversationId: 'B' })
  let sentTo = null
  const send = page.awaitChatOpening().then((ok) => { if (ok) sentTo = chat.currentConversationId })
  await turn(); assert.equal(sentTo, null)
  requests[0].resolve([]); await send
  assert.equal(sentTo, 'B')
  assert.equal(page.chatOpening, false)
})

test('没取回来：不发，标题退回真正开着的那条，再点一次会重试', async () => {
  const { page, requests, toasts } = setup()
  const opened = page.loadHistoryChat({ conversationId: 'B' })
  const send = page.awaitChatOpening()
  requests[0].reject(new Error('x'))
  assert.equal(await send, false)
  assert.equal(await opened, false)
  assert.equal(page.currentConversationId, 'A')
  assert.equal(toasts.length, 1)
  page.loadHistoryChat({ conversationId: 'B' })
  assert.equal(requests.length, 2)
})

test('连点两条：等后点的那条，先点的晚回来也不算', async () => {
  const { page, chat, requests, loaded } = setup()
  page.loadHistoryChat({ conversationId: 'B' })
  const send = page.awaitChatOpening()
  page.loadHistoryChat({ conversationId: 'C' })
  requests[0].resolve([]); await turn()
  requests[1].resolve([])
  assert.equal(await send, true)
  assert.equal(chat.currentConversationId, 'C')
  assert.deepEqual(loaded, ['C'])
})

test('同一条点了两次：只换一次，不会把刚发的话冲掉', async () => {
  const { page, requests, loaded } = setup()
  const first = page.loadHistoryChat({ conversationId: 'B' })
  page.loadHistoryChat({ conversationId: 'B' })
  requests[1].resolve([]); await turn()
  requests[0].resolve([]); await first
  assert.deepEqual(loaded, ['B'])
})

test('对话框还没挂上：它报的「没有对话」不冲掉点中的，挂上后照样换过去', async () => {
  const { page, chat, requests } = setup({ mounted: false, current: null })
  const opened = page.loadHistoryChat({ conversationId: 'B' })
  requests[0].resolve([]); await turn()
  page.onChatConversationChanged(null)
  assert.equal(page.currentConversationId, 'B')
  page.$refs.chatInterface = chat
  assert.equal(await opened, true)
  assert.equal(chat.currentConversationId, 'B')
})

test('等的时候点了新对话：那次不再作数', async () => {
  const { page, requests, loaded, toasts } = setup()
  const opened = page.loadHistoryChat({ conversationId: 'B' })
  page.cancelChatOpening(); page.currentConversationId = null
  requests[0].reject(new Error('x'))
  assert.equal(await opened, false)
  assert.equal(page.currentConversationId, null)
  assert.deepEqual([loaded, toasts], [[], []])
})

test('对话框发送前先问宿主，外部面板代发也一样', () => {
  const chat = readFileSync(new URL('../../src/components/ChatInterface.vue', import.meta.url), 'utf8')
  assert.match(chat, /const ready = conversationReady\(\)\s+if \(ready !== true && !\(await ready\)\) return/)
  assert.match(chat, /const sendExternalPrompt[\s\S]{0,900}const opening = props\.awaitConversation\?\.\(\)\s+if \(opening && !\(await opening\)\) return null/)
  assert.match(PAGE, /:await-conversation="awaitChatOpening"/)
})
