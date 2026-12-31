// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 点开一条对话到它真正换上来之间：打开的次数、退回、超时，以及软件替用户发的话认准目标。
// 用户自己按发送那一半（没打开不发）在真浏览器里守：tests/chat-opening-e2e/run.mjs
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
function setup({ mounted = true, current = 'A', list = [] } = {}) {
  const requests = [], toasts = [], loaded = [], sent = [], kept = []
  globalThis.uni = { showToast: ({ title }) => toasts.push(title) }
  const chat = {
    currentConversationId: current,
    loadMessages(id) { this.currentConversationId = id; loaded.push(id); page.onChatConversationChanged(id) },
    async sendExternalPrompt(prompt, at) { sent.push([this.currentConversationId, prompt, at.tab?.id ?? null]); await page.sending; return this.currentConversationId },
    keepUnsent(prompt) { kept.push([this.currentConversationId, prompt]) },
  }
  const page = {
    ...chatOpeningData(), ...chatOpeningMethods, $refs: mounted ? { chatInterface: chat } : {}, $t: (key) => key, $nextTick: turn, projectId: 1,
    currentConversationId: current, pluginReadOnlySource: null, chatHistoryList: list, unreadConversations: [], cancelRestartRecovery() {},
    currentActiveTab: { id: 101 }, focusedPane: 'left', resolveChatInterface: async () => page.$refs.chatInterface || null,
    onChatConversationChanged: changed,
    loadHistoryChat(c) {
      return loadHistoryChat.call(this, ({ conversationId }, { signal }) => new Promise((resolve, reject) => {
        requests.push({ id: conversationId, resolve, reject, signal })
        signal.addEventListener('abort', () => reject(new Error('aborted')))
      }), globalThis.uni, { error() {} }, c)
    },
  }
  return { page, chat, requests, toasts, loaded, sent, kept }
}
const B = { conversationId: 'B' }, C = { conversationId: 'C' }

test('没在换对话：软件发的话直接进开着的那条', async () => {
  const { page, sent } = setup()
  assert.equal(await page.sendToChat('核查'), 'A')
  assert.deepEqual(sent, [['A', '核查', 101]])
})

test('点开乙、历史还没回来：软件发的话等乙打开，进乙；带的是点下那一刻的文件', async () => {
  const { page, requests, sent } = setup()
  page.loadHistoryChat(B)
  const send = page.sendToChat('核查')
  page.currentActiveTab = { id: 102 }
  await turn(); await turn()
  assert.deepEqual(sent, [])
  requests[0].resolve([])
  assert.equal(await send, 'B')
  assert.deepEqual(sent, [['B', '核查', 101]])
  assert.equal(page.chatOpening, false)
})

for (const order of [[0, 1], [1, 0]]) test(`要发给乙，中途点了丙（先回来的是第 ${order[0] + 1} 个）：不发，话留下`, async () => {
  const { page, chat, requests, sent, kept, loaded } = setup()
  page.loadHistoryChat(B)
  const send = page.sendToChat('写给乙')
  await turn()
  const opened = page.loadHistoryChat(C)
  for (const i of order) { requests[i].resolve([]); await turn() }
  assert.equal(await send, null)
  assert.equal(await opened, true)
  assert.deepEqual([sent, kept.map(([, prompt]) => prompt), loaded, chat.currentConversationId], [[], ['写给乙'], ['C'], 'C'])
})

test('乙打不开：不发，话留下；标题退回甲，再点一次会重试', async () => {
  const { page, requests, toasts, sent, kept } = setup()
  const opened = page.loadHistoryChat(B)
  const send = page.sendToChat('写给乙')
  requests[0].reject(new Error('x'))
  assert.deepEqual([await opened, await send], [false, null])
  assert.deepEqual([page.currentConversationId, sent, kept], ['A', [], [['A', '写给乙']]])
  assert.ok(toasts.includes('workbench.loadConversationFailed'))
  page.loadHistoryChat(B)
  assert.equal(requests.length, 2)
})

test('历史一直不回来：到时间按打不开处理，晚到的那份不算', async () => {
  const { page, requests, toasts, loaded } = setup()
  page._chatOpeningLimit = 20
  assert.equal(await page.loadHistoryChat(B), false)
  assert.deepEqual([page.currentConversationId, page.chatOpening, page.loadingHistory, toasts], ['A', false, false, ['workbench.loadConversationFailed']])
  requests[0].resolve([]); await turn()
  assert.deepEqual(loaded, [])
})

test('同一句连点两下只发一次；另一句要等这句发完', async () => {
  const { page, sent, toasts } = setup()
  const first = page.sendToChat('核查'), again = page.sendToChat('核查')
  assert.equal(await page.sendToChat('另一句'), null)
  assert.deepEqual(toasts, ['chat.busyToast'])
  assert.deepEqual([await first, await again, sent.length], ['A', 'A', 1])
  await page.sendToChat('核查')
  assert.equal(sent.length, 2, '发完之后再点是新的一次')
})

test('发送报错要让调用方知道，也不挡住下一句', async () => {
  const { page, chat } = setup()
  const real = chat.sendExternalPrompt
  chat.sendExternalPrompt = async () => { throw new Error('offline') }
  await assert.rejects(page.sendToChat('核查'), /offline/)
  chat.sendExternalPrompt = real
  assert.equal(await page.sendToChat('核查'), 'A')
})

test('先点只读的那条、再点丙而丙打不开：按甲来，甲能写', async () => {
  const { page, requests } = setup({ list: [{ conversationId: 'A', sourceChannel: null }] })
  page.loadHistoryChat({ conversationId: 'RO', sourceChannel: 'office-word' })
  assert.equal(page.pluginReadOnlySource, 'office-word')
  const opened = page.loadHistoryChat(C)
  requests[1].reject(new Error('x')); await opened
  assert.deepEqual([page.currentConversationId, page.pluginReadOnlySource], ['A', null])
})

test('从只读的那条点丙而丙打不开：还是只读', async () => {
  const { page, requests } = setup({ current: 'RO', list: [{ conversationId: 'RO', sourceChannel: 'office-word' }] })
  const opened = page.loadHistoryChat({ ...C, sourceChannel: null })
  requests[0].reject(new Error('x')); await opened
  assert.equal(page.pluginReadOnlySource, 'office-word')
})

test('同一条点了两次：只取一次、只换一次', async () => {
  const { page, requests, loaded } = setup()
  const first = page.loadHistoryChat(B), second = page.loadHistoryChat(B)
  assert.equal(requests.length, 1)
  requests[0].resolve([])
  assert.deepEqual([await first, await second, loaded], [true, true, ['B']])
})

test('对话框还没挂上：它报的「没有对话」不冲掉点中的，挂上后照样换过去', async () => {
  const { page, chat, requests } = setup({ mounted: false, current: null })
  const opened = page.loadHistoryChat(B)
  requests[0].resolve([]); await turn()
  page.onChatConversationChanged(null)
  assert.equal(page.currentConversationId, 'B')
  page.$refs.chatInterface = chat
  assert.equal(await opened, true)
  assert.equal(chat.currentConversationId, 'B')
})

test('等的时候点了新对话：那次不再作数，也不弹提示', async () => {
  const { page, requests, loaded, toasts } = setup()
  const opened = page.loadHistoryChat(B)
  page.cancelChatOpening(); page.currentConversationId = null
  requests[0].reject(new Error('x'))
  assert.equal(await opened, false)
  assert.deepEqual([page.currentConversationId, loaded, toasts], [null, [], []])
})

test('离开这一页：在途的作废，等着的话不发、不留、不提示；没走成就照常能用', async () => {
  const { page, requests, sent, kept, toasts, loaded } = setup()
  const opened = page.loadHistoryChat(B)
  const send = page.sendToChat('写给乙')
  await turn()
  page.leaveChat()
  requests[0].resolve([])
  assert.deepEqual([await opened, await send], [false, null])
  assert.deepEqual([sent, kept, toasts, loaded, page._chatOpening], [[], [], [], [], null])
  assert.equal(await page.loadHistoryChat(C), false)
  assert.equal(requests.length, 1, '走了就不再开新的')
  page.stayInChat()
  assert.equal(page.currentConversationId, 'A')
  const again = page.loadHistoryChat(C); requests[1].resolve([])
  assert.equal(await again, true)
})

test('案件换了（stillWanted 给 false）：不发也不留', async () => {
  const { page, sent, kept } = setup()
  assert.equal(await page.sendToChat('核查', {}, () => false), null)
  assert.deepEqual([sent, kept], [[], []])
})

test('改主意、超时、离开：在途的请求真的断开，重试不会排在它后面', async () => {
  const { page, requests, toasts, loaded } = setup()
  page.loadHistoryChat(B); page.loadHistoryChat(C)
  assert.deepEqual(requests.map((r) => r.signal.aborted), [true, false])
  page._chatOpeningLimit = 20
  page.loadHistoryChat(B)
  await new Promise((resolve) => setTimeout(resolve, 60))
  assert.deepEqual([requests[2].signal.aborted, toasts.length], [true, 1])
  page.loadHistoryChat(B); page.leaveChat()
  await turn()
  assert.deepEqual([requests[3].signal.aborted, toasts.length, loaded], [true, 1, []])
})

test('停在只读对话、没有输入框可放：不说「草稿已保留」，说明这条只读', async () => {
  const { page, chat, requests, toasts, sent } = setup({ current: 'R', list: [{ conversationId: 'R', sourceChannel: 'office-word' }] })
  page.convSourceLabel = (c) => c.sourceChannel
  chat.keepUnsent = () => false
  page.loadHistoryChat(B)
  const send = page.sendToChat('核查')
  requests[0].reject(new Error('x'))
  assert.equal(await send, null)
  assert.deepEqual([sent, toasts], [[], ['workbench.loadConversationFailed', 'chat.pluginReadOnlyNotice']])
})
