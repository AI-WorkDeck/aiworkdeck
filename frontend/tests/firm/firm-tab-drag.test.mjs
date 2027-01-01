// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 拖对话标签：落在哪儿算什么，放下以后几排标签各剩什么。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { dropTarget, placeTab } from '../../src/pages/project-overview/firmTabDrag.js'

const at = path => new URL(`../../src/${path}`, import.meta.url)
const source = readFileSync(at('pages/project-overview/firmLayout.js'), 'utf8')
  .replace("'./chatMode.js'", `'${at('pages/project-overview/chatMode.js')}'`)
  .replace("'./firmTrail.js'", `'${at('pages/project-overview/firmTrail.js')}'`)
  .replace("'./firmTabDrag.js'", `'${at('pages/project-overview/firmTabDrag.js')}'`)
  .replace("'../../config/icons.js'", `'${at('config/icons.js')}'`)
  .replace("import { sourceChannelLabel } from '@/utils/conversationSource.js'", 'const sourceChannelLabel = channel => channel || null')
  .replace("import { getAiConversations } from '@/services/api.js'", 'const getAiConversations = async () => []')
const { firmLayoutComputed, firmLayoutData, firmLayoutMethods } = await import(`data:text/javascript;base64,${Buffer.from(source).toString('base64')}`)

const box = (left, right, top = 0, bottom = 900) => ({ left, right, top, bottom })
const column = (key, left, right, matter = '', tabs = 2) => ({
  key, matter, rect: box(left, right), strip: { bottom: 40 },
  tabs: Array.from({ length: tabs }, (_, i) => box(left + 10 + i * 100, left + 105 + i * 100, 8, 36)),
})
const columns = [column('main', 0, 500), column(1, 500, 1000), column(2, 1000, 1500, '9')]
const from = (key, count = 2) => ({ column: key, matter: key === 2 ? '9' : '', count })
const drop = (x, y, source, options) => dropTarget(columns, { x, y }, source, options)

test('标签排里排次序，中间并过去，边上新开一栏', () => {
  assert.deepEqual(drop(200, 20, from('main')), { kind: 'order', column: 'main', index: 2 })
  assert.deepEqual(drop(520, 20, from('main')), { kind: 'order', column: 1, index: 0 })
  assert.deepEqual(drop(750, 500, from('main')), { kind: 'into', column: 1 })
  assert.deepEqual(drop(950, 500, from('main')), { kind: 'split', column: 1, before: false })
  assert.deepEqual(drop(550, 500, from('main')), { kind: 'split', column: 1, before: true })
  assert.deepEqual(drop(450, 500, from('main')), { kind: 'split', column: 'main', before: false })
  assert.equal(drop(250, 500, from('main')), null, '放回自己这一栏中间：不动')
  assert.equal(drop(50, 500, from('main')), null, '中间那条的左边不能再开')
  assert.equal(drop(450, 55, from('main')).kind, 'order', '刚离开标签排一点点：还算在排次序')
  assert.equal(drop(2000, 500, from('main')), null)
})

test('别的案件那一栏不收这条对话，只能在它旁边开', () => {
  assert.equal(drop(1250, 500, from('main')), null)
  assert.equal(drop(1100, 20, from('main')), null)
  assert.deepEqual(drop(1450, 500, from('main')), { kind: 'split', column: 2, before: false })
})

test('满三栏不再分；只有一条的那格挪走就空出位置', () => {
  const full = { canSplit: false }
  assert.deepEqual(drop(950, 500, from('main'), full), { kind: 'into', column: 1 })
  assert.deepEqual(drop(450, 500, from(1, 1), full), { kind: 'split', column: 'main', before: false })
  assert.equal(drop(950, 500, from(1, 1), full), null, '自己这栏只有它，分了还是一样')
  assert.equal(drop(450, 500, from('main', 1), {}), null)
})

test('从右往左的语言：左右对调', () => {
  const rtl = { rtl: true }
  assert.deepEqual(drop(550, 500, from('main'), rtl), { kind: 'split', column: 1, before: false })
  assert.deepEqual(drop(950, 500, from('main'), rtl), { kind: 'split', column: 1, before: true })
  assert.deepEqual(drop(990, 20, from('main'), rtl), { kind: 'order', column: 1, index: 0 })
})

test('换次序', () => {
  assert.deepEqual(placeTab(['a', 'b', 'c'], 'a', 2), ['b', 'a', 'c'])
  assert.deepEqual(placeTab(['a', 'b', 'c'], 'c', 0), ['c', 'a', 'b'])
  assert.deepEqual(placeTab(['a', 'b'], 'b', 1), ['a', 'b'])
  assert.deepEqual(placeTab(['a', 'b'], 'x', Infinity), ['a', 'b', 'x'])
})

globalThis.sessionStorage = { getItem: () => null, setItem() {} }
function pageOf(extra = {}) {
  const page = {
    isFirmMode: true, firmAssistantShown: false, projectId: 3, unreadConversations: [], $refs: {}, $t: key => key, opened: [],
    chatHistoryList: ['a', 'b', 'c', 'd'].map(id => ({ conversationId: id, title: id })),
    $nextTick: fn => fn(), triggerWorkbenchResize() {}, leaveFirmAssistant() {}, fetchChatHistory() {},
    startFirmChat() { this.opened.push('新'); this.currentConversationId = null },
    async loadHistoryChat({ conversationId }) { this.opened.push(conversationId); this.currentConversationId = conversationId; this.noteFirmTab?.(conversationId); return true },
    ...firmLayoutData(), ...firmLayoutMethods, _firmTabsOf: '3', ...extra,
  }
  for (const [key, get] of Object.entries(firmLayoutComputed)) Object.defineProperty(page, key, { get, configurable: true })
  return page
}
const shape = page => [page.firmChatTabs.map(tab => tab.id), ...page.firmPanes.map(pane => pane.tabs)]

test('从中间拖到边上：新开一栏，中间换到旁边那条', async () => {
  const page = pageOf({ currentConversationId: 'b', firmTabs: ['a', 'b', 'c'] })
  await page.dropFirmTab({ column: 'main', id: 'b', target: { kind: 'split', column: 'main', before: false } })
  assert.deepEqual([shape(page), page.currentConversationId, page.firmFrontId], [[['a', 'c'], ['b']], 'c', 'b'])
  await page.dropFirmTab({ column: 'main', id: 'a', target: { kind: 'split', column: page.firmPanes[0].key, before: true } })
  assert.deepEqual(shape(page), [['c'], ['a'], ['b']], '插在那一栏前面')
})

test('并进另一栏、再拖回中间：空了的那栏收起，位置照放下的地方', async () => {
  const page = pageOf({ currentConversationId: 'a', firmTabs: ['a', 'c'] })
  page.addFirmPane('b')
  const [pane] = page.firmPanes
  await page.dropFirmTab({ column: 'main', id: 'c', target: { kind: 'order', column: pane.key, index: 0 } })
  assert.deepEqual([shape(page), pane.conversationId, page.currentConversationId], [[['a'], ['c', 'b']], 'c', 'a'])
  await page.dropFirmTab({ column: pane.key, id: 'c', target: { kind: 'order', column: 'main', index: 0 } })
  assert.deepEqual([shape(page), page.currentConversationId, page.firmFrontKey], [[['c', 'a'], ['b']], 'c', null])
  await page.dropFirmTab({ column: pane.key, id: 'b', target: { kind: 'into', column: 'main' } })
  assert.deepEqual(shape(page), [['c', 'a', 'b']])
})

test('旁边那条没打开成：拖的这条留在原处', async () => {
  const page = pageOf({ currentConversationId: 'a', firmTabs: ['a', 'b'], loadHistoryChat: async () => false })
  await page.dropFirmTab({ column: 'main', id: 'a', target: { kind: 'split', column: 'main', before: false } })
  assert.deepEqual(shape(page), [['a', 'b']])
})

test('要收起的那格有没发的话：不答应就不动', async () => {
  const before = globalThis.uni
  globalThis.uni = { showModal: options => options.success({ confirm: false }) }
  try {
    const page = pageOf({ currentConversationId: 'a', firmTabs: ['a'] })
    page.addFirmPane('b')
    const [pane] = page.firmPanes
    page.setFirmPane(pane.key, { chat: () => ({ unsentText: () => '写了一半' }) })
    await page.dropFirmTab({ column: pane.key, id: 'b', target: { kind: 'into', column: 'main' } })
    assert.deepEqual(shape(page), [['a'], ['b']])
  } finally { globalThis.uni = before }
})

test('别的案件的对话拖出来：新的一栏还是那个案件', async () => {
  const page = pageOf({ currentConversationId: 'a', firmTabs: ['a'] })
  page.addFirmPane('x', { id: '9', name: '南桥', title: '回函', sourceChannel: null })
  const [pane] = page.firmPanes
  page.showInFirmPane(pane, 'y')
  await page.dropFirmTab({ column: pane.key, id: 'x', target: { kind: 'split', column: pane.key, before: false } })
  assert.deepEqual(page.firmPanes.map(item => [item.matter.id, item.tabs]), [['9', ['y']], ['9', ['x']]])
})
