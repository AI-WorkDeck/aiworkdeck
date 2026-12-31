// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 事务所里换案件：并排的几格、没发出去的话带过去；AI 正改文件时先问。
import test, { beforeEach } from 'node:test'
import assert from 'node:assert/strict'

const box = new Map()
let user = { id: 1 }, asked = [], answer = true
globalThis.sessionStorage = { getItem: k => box.get(k) ?? null, setItem: (k, v) => box.set(k, v), removeItem: k => box.delete(k) }
globalThis.uni = {
  getStorageSync: key => (key === 'checkba_user' ? user : ''), setStorageSync() {}, removeStorageSync() {},
  showModal: options => { asked.push(options.title); options.success({ confirm: answer }) },
}
const { matterHandoverMethods, putDraftBack } = await import('../../src/pages/project-overview/matterHandover.js')

beforeEach(() => { box.clear(); user = { id: 1 }; asked = []; answer = true })

const chatOf = (id, text = '', files = [], running = false) => ({
  currentConversationId: id, text, files: [...files],
  unsentText() { return this.text }, composerText() { return this.text }, typedText() { return this.text },
  draftFiles() { return this.files }, addFile(file) { this.files.push(file) },
  keepUnsent(words) { this.text = words; return true }, menuState: () => ({ aiRunning: running }),
})
const pageOf = ({ id, chat, panes = [], ...more }) => ({
  projectId: id, project: { name: '案件' + id }, isFirmMode: true, firmPanes: panes, $refs: { chatInterface: chat }, $t: key => key,
  $nextTick: async () => {}, firmPaneInfo: pane => pane.matter || { title: '标题' + pane.conversationId }, firmPaneChat: pane => pane.chat,
  openChats() { return [this.$refs.chatInterface, ...this.firmPanes.map(pane => pane.chat)] },
  addFirmPane(conversationId, matter, draft) { this.firmPanes.push({ conversationId, matter, draft }) },
  ...matterHandoverMethods, ...more,
})

test('换到另一个案件：并排的都在，原案件的变成「别的案件」，那个案件的变成自己的', () => {
  pageOf({ id: 1, chat: chatOf('a'), panes: [
    { conversationId: 'b', matter: null, chat: chatOf('b', '写了一半') },
    { conversationId: 'c', matter: { id: '2', name: '案件2', title: '丙' }, chat: chatOf('c') },
  ] }).saveHandover()
  const next = pageOf({ id: 2, chat: chatOf(null) })
  next.restoreFirmPanes('z')
  assert.deepEqual(next.firmPanes, [
    { conversationId: 'b', matter: { id: '1', name: '案件1', title: '标题b', sourceChannel: null }, draft: { text: '写了一半', files: [] } },
    { conversationId: 'c', matter: null, draft: null },
  ])
  const again = pageOf({ id: 2, chat: chatOf(null) })
  again.restoreFirmPanes('z')
  assert.equal(again.firmPanes.length, 0) // 只接一次
})

test('没说过话的空格子不带；写了字的带着', () => {
  pageOf({ id: 1, chat: chatOf('a'), panes: [{ conversationId: null, matter: null, chat: chatOf(null) }, { conversationId: null, matter: null, chat: chatOf(null, '新的一问') }] }).saveHandover()
  const next = pageOf({ id: 2, chat: chatOf(null) })
  next.restoreFirmPanes(null)
  assert.deepEqual(next.firmPanes.map(pane => pane.draft.text), ['新的一问'])
})

test('从那一格换过去：它放到中间不再并排，写的话跟着它', async () => {
  const pane = { conversationId: 'c', matter: { id: '2', name: '案件2' }, chat: chatOf('c', '接着问', [{ id: 9 }]) }
  pageOf({ id: 1, chat: chatOf('a'), panes: [pane], _paneToMain: pane }).saveHandover()
  const next = pageOf({ id: 2, chat: chatOf('c') })
  next.restoreFirmPanes('c')
  assert.equal(next.firmPanes.length, 0)
  await next.restoreMainDraft('c')
  assert.deepEqual([next.$refs.chatInterface.text, next.$refs.chatInterface.files], ['接着问', [{ id: 9 }]])
})

test('主对话没发的话留给原来那条，别的对话、别的案件都拿不到', async () => {
  pageOf({ id: 1, chat: chatOf('a', '甲案的话') }).saveHandover()
  for (const [id, conversation] of [[2, 'z'], [2, null], [1, 'other'], [1, null]]) {
    const page = pageOf({ id, chat: chatOf(conversation) })
    await page.restoreMainDraft(conversation)
    assert.equal(page.$refs.chatInterface.text, '')
  }
  const back = pageOf({ id: 1, chat: chatOf('a') })
  await back.restoreMainDraft('a')
  assert.equal(back.$refs.chatInterface.text, '甲案的话')
  const twice = pageOf({ id: 1, chat: chatOf('a') })
  await twice.restoreMainDraft('a')
  assert.equal(twice.$refs.chatInterface.text, '') // 放回去就不再留
})

test('刚按发送就换走：等它送到再走，送到的不带过去；一直没送到也不拦着', async () => {
  const chat = { ...chatOf('a', '已经发了'), sendSettled() { return new Promise(resolve => setTimeout(() => { this.text = ''; resolve() }, 20)) } }
  const page = pageOf({ id: 1, chat })
  await page.waitForSends()
  page.saveHandover()
  const back = pageOf({ id: 1, chat: chatOf('a') })
  await back.restoreMainDraft('a')
  assert.equal(back.$refs.chatInterface.text, '')
  const stuck = pageOf({ id: 1, chat: { ...chatOf('a', '没送到'), sendSettled: () => new Promise(() => {}) } })
  await stuck.waitForSends(20)
  stuck.saveHandover()
  await back.restoreMainDraft('a')
  assert.equal(back.$refs.chatInterface.text, '没送到')
  assert.equal(pageOf({ id: 1, chat: chatOf('a') }).waitForSends(), null) // 没有在送的，一步都不等
})

test('框里已有字、只读、已经换了一条：不放，也不丢', async () => {
  const draft = { text: '旧话', files: [] }
  assert.equal(putDraftBack(chatOf('a', '新话'), 'a', draft), false)
  assert.equal(putDraftBack(chatOf('b'), 'a', draft), false)
  assert.equal(putDraftBack({ ...chatOf('a'), keepUnsent: () => false }, 'a', draft), false)
  pageOf({ id: 1, chat: chatOf('a', '旧话') }).saveHandover()
  await pageOf({ id: 1, chat: chatOf('a', '新话') }).restoreMainDraft('a')
  const later = pageOf({ id: 1, chat: chatOf('a') })
  await later.restoreMainDraft('a')
  assert.equal(later.$refs.chatInterface.text, '旧话')
})

test('那一格还没载入完又换走：带过来的话接着带', () => {
  pageOf({ id: 1, chat: chatOf('a'), panes: [{ conversationId: 'b', matter: null, chat: null, draft: { text: '还没放回去', files: [] } }] }).saveHandover()
  const next = pageOf({ id: 2, chat: chatOf(null) })
  next.restoreFirmPanes(null)
  assert.equal(next.firmPanes[0].draft.text, '还没放回去')
})

test('没走成就还原；换了人登录不认；其他布局不带', async () => {
  const undo = pageOf({ id: 1, chat: chatOf('a', '话') }).saveHandover()
  undo()
  const stay = pageOf({ id: 1, chat: chatOf('a') })
  await stay.restoreMainDraft('a')
  assert.equal(stay.$refs.chatInterface.text, '')
  pageOf({ id: 1, chat: chatOf('a', '话') }).saveHandover()
  user = { id: 2 }
  const other = pageOf({ id: 1, chat: chatOf('a') })
  await other.restoreMainDraft('a')
  assert.equal(other.$refs.chatInterface.text, '')
  box.clear(); user = { id: 1 }
  pageOf({ id: 1, chat: chatOf('a', '话'), isFirmMode: false }).saveHandover()
  assert.ok(!box.get('awd_firm_handover').includes('话'))
})

test('AI 正改这里的文件才问；只是在回答、或已经停了都不问', async () => {
  const page = (running, touched, more = {}) => pageOf({ id: 1, chat: chatOf('a', '', [], running), _agentTouched: new Set(touched), ...more })
  assert.equal(await page(true, []).confirmLeaveWhileEditing(), true)
  assert.equal(await page(false, ['a']).confirmLeaveWhileEditing(), true)
  assert.equal(await page(true, ['a'], { isFirmMode: false }).confirmLeaveWhileEditing(), true)
  assert.deepEqual(asked, [])
  assert.equal(await page(true, ['a']).confirmLeaveWhileEditing(), true)
  answer = false
  assert.equal(await page(true, ['a']).confirmLeaveWhileEditing(), false)
  assert.equal(asked.length, 2)
})
