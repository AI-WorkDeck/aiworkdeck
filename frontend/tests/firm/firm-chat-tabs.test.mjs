// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test, { beforeEach } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const at = path => new URL('../../src/' + path, import.meta.url)
const { firmLayoutData, firmLayoutComputed, firmLayoutMethods } = await import('data:text/javascript,' + encodeURIComponent(readFileSync(at('pages/project-overview/firmLayout.js'), 'utf8')
  .replace("'./chatMode.js'", `'${at('pages/project-overview/chatMode.js')}'`)
  .replace("'./firmTrail.js'", `'${at('pages/project-overview/firmTrail.js')}'`)
  .replace("'./firmTabDrag.js'", `'${at('pages/project-overview/firmTabDrag.js')}'`)
  .replace("'../../config/icons.js'", `'${at('config/icons.js')}'`)
  .replace("import { sourceChannelLabel } from '@/utils/conversationSource.js'", 'const sourceChannelLabel = value => value')
  .replace("import { getAiConversations } from '@/services/api.js'", 'const getAiConversations = async () => []')))

const chat = (id, extra = {}) => ({ conversationId: id, title: '对话' + id, runStatus: 'FINISHED', ...extra })
/** 换到一条＝页面上的当前对话变了，再记一次去处 */
function pageOf(extra = {}) {
  const page = { isFirmMode: true, firmAssistantShown: false, projectId: 7, currentConversationId: null, chatHistoryList: ['a', 'b', 'c'].map(id => chat(id)), $refs: {}, opened: [],
    ...firmLayoutData(), ...firmLayoutMethods,
    async loadHistoryChat({ conversationId }) { this.opened.push(conversationId); if (this.failing) return false; this.go(conversationId); return true },
    startFirmChat() { this.opened.push('new'); this.go(null) },
    go(id, projectId = this.projectId) { this.projectId = projectId; this.currentConversationId = id; this.noteFirmPlace(this.firmPlace) },
    ids() { return this.firmChatTabs.map(tab => (tab.active ? '*' : '') + tab.id) },
    ...extra }
  for (const [key, get] of Object.entries(firmLayoutComputed)) Object.defineProperty(page, key, { get, configurable: true })
  return page
}
beforeEach(() => {
  const kept = {}
  globalThis.sessionStorage = { getItem: key => kept[key] ?? null, setItem: (key, value) => { kept[key] = value } }
})

test('打开过的按先后排着，再点同一条不多出一个；新对话先占一个空的，说了第一句就成为它', () => {
  const page = pageOf()
  page.go(null)
  assert.deepEqual(page.ids(), ['*'])
  page.go('a'); page.go('b'); page.go('a')
  assert.deepEqual(page.ids(), ['*a', 'b'])
  page.go(null)
  assert.deepEqual(page.ids(), ['a', 'b', '*'])
  page.go('new1')
  assert.deepEqual(page.ids(), ['a', 'b', '*new1'])
})

test('每个案件各有一排，换走再回来还在；别的案件的不混进来', () => {
  const page = pageOf()
  page.go('a'); page.go('b')
  page.chatHistoryList = [chat('x')]
  page.go('x', 8)
  assert.deepEqual(page.ids(), ['*x'])
  const back = pageOf()
  back.go('b')
  assert.deepEqual(back.ids(), ['a', '*b'])
})

test('删掉的、并排开着的不在这一排；看助理时不记', () => {
  const page = pageOf()
  page.go('a'); page.go('b'); page.go('c')
  page.chatHistoryList = [chat('b'), chat('c')]
  page.firmPanes = [{ key: 1, conversationId: 'b', matter: null, tabs: ['b'] }]
  assert.deepEqual(page.ids(), ['*c'])
  page.firmAssistantShown = true
  page.focusedAssistantId = 'x1'
  page.currentConversationId = 'zz'
  page.noteFirmPlace(page.firmPlace)
  assert.equal(page.firmTabs.includes('zz'), false)
})

test('关掉旁边的不动当前的；关当前的换到右边那条，没有就左边；最后一条关了开新的', async () => {
  const page = pageOf()
  page.go('a'); page.go('b'); page.go('c')
  await page.closeFirmTab('a')
  assert.deepEqual([page.ids(), page.opened], [['b', '*c'], []])
  page.go('b')
  await page.closeFirmTab('b')
  assert.deepEqual([page.ids(), page.opened], [['*c'], ['c']])
  await page.closeFirmTab('c')
  assert.deepEqual([page.ids(), page.opened], [['*'], ['c', 'new']])
  await page.closeFirmTab('')
  assert.deepEqual([page.ids(), page.opened.length], [['*'], 2])
})

test('关当前的、旁边那条没打开成：当前这条和它的标签都留着', async () => {
  const page = pageOf({ failing: true })
  page.go('a'); page.go('b')
  await page.closeFirmTab('b')
  assert.deepEqual(page.ids(), ['a', '*b'])
})

test('最多 12 个，先拿掉最早打开的；状态和有新结果带给标签，正看着的不算有新结果', () => {
  const ids = Array.from({ length: 14 }, (_, i) => 'n' + i)
  const page = pageOf({ chatHistoryList: ids.map(id => chat(id, { unread: true, runStatus: 'RUNNING' })) })
  ids.forEach(id => page.go(id))
  assert.deepEqual([page.firmTabs.length, page.firmTabs[0]], [12, 'n2'])
  const [first, last] = [page.firmChatTabs[0], page.firmChatTabs.at(-1)]
  assert.deepEqual([first.unread, first.runStatus, last.unread, last.active], [true, 'RUNNING', false, true])
})
