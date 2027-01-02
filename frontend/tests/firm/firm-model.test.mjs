// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import {
  agoOf, assistantState, clampAssistantHeight, conversationState, conversationTitle, firmMatters, isMatterOpen, matterState, matterAvatar, mergeRecent, onlyRows, searchRows, sortAssistants, sortConversations, sortMatters, startMatters, visibleConversations,
} from '../../src/components/firm/firmModel.js'

const at = minutes => new Date(Date.UTC(2026, 11, 30, 8, minutes)).toISOString()
const ms = minutes => Date.UTC(2026, 11, 30, 8, minutes)

test('状态只照后端报的；跑完没看过才算新结果，正在看的不算', () => {
  const of = (runStatus, more) => conversationState({ conversationId: 'a', runStatus, updatedAt: at(10) }, more)
  assert.deepEqual(['RUNNING', 'AWAITING_APPROVAL', 'AWAITING_INPUT', 'PAUSED', 'INTERRUPTED', 'CANCELLED', 'ERROR', null, 'NEW_ONE'].map(s => of(s)),
    ['running', 'waiting', 'waiting', 'paused', 'paused', 'stopped', 'error', '', ''])
  const seen = { since: ms(5), ids: {} }
  assert.equal(of('FINISHED', { seen }), 'unread')
  assert.equal(of('FINISHED', { seen, currentId: 'a' }), '')
  assert.equal(of('FINISHED', { seen: { since: ms(5), ids: { a: ms(11) } } }), '')
  assert.equal(of('FINISHED', { seen: { since: ms(20), ids: {} } }), '', '第一次用之前就跑完的不算')
  assert.equal(of('FINISHED'), '')
})

test('收起的案件只露最要紧的一个状态', () => {
  assert.equal(matterState(['unread', 'running', 'waiting', 'error']), 'waiting')
  assert.equal(matterState(['paused', 'running', 'error']), 'error')
  assert.equal(matterState(['', 'stopped']), '')
})

test('助理自己的工作区不当案件列，临时项目排最后', () => {
  const list = firmMatters([{ id: 1, projectType: 'SCRATCH' }, { id: 2, projectType: 'ASSISTANT' }, { id: 3, projectType: 'BLANK' }, null])
  assert.deepEqual(list.map(item => item.id), [3, 1])
})

test('置顶在前，其余按最近更新；正在看的那条收不进「还有 n 条」', () => {
  const list = Array.from({ length: 9 }, (_, i) => ({ conversationId: 'c' + i, updatedAt: at(i), pinned: i === 0 }))
  const sorted = sortConversations(list)
  assert.deepEqual(sorted.slice(0, 3).map(c => c.conversationId), ['c0', 'c8', 'c7'])
  assert.deepEqual(visibleConversations(sorted, { currentId: 'c1' }).map(c => c.conversationId), ['c0', 'c8', 'c7', 'c6', 'c5', 'c1'])
  assert.equal(visibleConversations(sorted, { all: true }).length, 9)
  assert.equal(visibleConversations(sorted.slice(0, 6)).length, 6, '只多一条就直接列出来')
})

test('一次取回各案件最近几条：条数按总数算，另取全部的案件不被截短', () => {
  const rows = (n, from = 0) => Array.from({ length: n }, (_, i) => ({ conversationId: `c${from + i}` }))
  const held = { 1: { total: 9, list: rows(9) }, 2: { total: 1, list: rows(1) } }
  const next = mergeRecent(held, { 1: { total: 9, conversations: rows(6) }, 3: { total: 30, conversations: rows(6) } }, [1, 2, 3, 4], ['1', 4])
  assert.equal(next[1].list.length, 9, '正在看的案件手上有全部，不能换成六条')
  assert.deepEqual(next[2], { total: 0, list: [] }, '没回来的案件就是没有对话了')
  assert.equal(next[3].total, 30)
  assert.deepEqual(next[4], { total: 0, list: [] })
  assert.equal(visibleConversations(next[3].list, { total: 30 }).length, 5, '手上六条、一共三十条，仍先列五条')
  assert.equal(visibleConversations(rows(6), { total: 6 }).length, 6)
})

test('没点过的只展开正在看的案件，点过的照自己的', () => {
  assert.equal(isMatterOpen(3, {}, '3'), true)
  assert.equal(isMatterOpen(3, { 3: false }, 3), false)
  assert.equal(isMatterOpen(4, { 4: true }, 3), true)
  assert.equal(isMatterOpen(4, {}, 3), false)
})

test('助理区的高度、标题与时间', () => {
  assert.deepEqual([clampAssistantHeight(10, 800), clampAssistantHeight(200, 800), clampAssistantHeight(700, 800)], [88, 200, 320])
  assert.equal(conversationTitle({ title: '<b>改合同</b>' }), '改合同')
  assert.equal(conversationTitle({ lastMessage: '一'.repeat(30) }), '一'.repeat(20) + '…')
  assert.equal(conversationTitle({}), '')
  assert.deepEqual([agoOf(at(10), ms(10)), agoOf(at(0), ms(5)), agoOf(at(0), ms(150)), agoOf(at(0), ms(3000)), agoOf(null)],
    [{ key: 'justNow', n: 0 }, { key: 'minutesAgo', n: 5 }, { key: 'hoursAgo', n: 2 }, { key: 'daysAgo', n: 2 }, null])
})

test('开新对话的一排案件：正在看的打头，其余收进菜单，只多一个就直接列', () => {
  const list = [1, 2, 3, 4, 5].map(id => ({ id }))
  const ids = out => [out.shown.map(m => m.id), out.rest.map(m => m.id)]
  assert.deepEqual(ids(startMatters(list, '3')), [[3, 1, 2], [4, 5]])
  assert.deepEqual(ids(startMatters(list.slice(0, 4), 3)), [[3, 1, 2, 4], []])
  assert.deepEqual(ids(startMatters(list, null)), [[1, 2, 3], [4, 5]])
  assert.equal(matterAvatar(6, '周某劳动仲裁'), 'slate:周')
})

test('搜索：案件名对上留全部对话，否则只留标题对上的', () => {
  const rows = [{ name: '周某劳动仲裁', conversations: [{ title: '算赔偿' }] }, { name: '南桥租赁', conversations: [{ title: '回函' }, { title: '赔偿' }] }, { name: '青禾', conversations: [] }]
  assert.equal(searchRows(rows, ' '), null)
  assert.deepEqual(searchRows(rows, '周某').map(r => [r.name, r.shown.length, r.open]), [['周某劳动仲裁', 1, true]])
  assert.deepEqual(searchRows(rows, '赔偿').map(r => r.shown.map(c => c.title)), [['算赔偿'], ['赔偿']])
  assert.deepEqual(searchRows(rows, '没有'), [])
})

test('工作台引入的左栏组件都登记过（漏登记时页面不报错，只是整栏不出现）', () => {
  const source = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
  const registered = source.slice(source.indexOf('\n  components: {'), source.indexOf('\n  },', source.indexOf('\n  components: {')))
  for (const name of ['ChatModeSidebar', 'FirmSidebar', 'FirmStart', 'FirmChatPane', 'FirmFiles']) assert.match(registered, new RegExp(`\\b${name},`))
})

test('助理头像角上只画一种状态：等你决定最先，其次出错，再是正在做', () => {
  assert.equal(assistantState({ pendingCount: 1 }, ['error']), 'waiting')
  assert.equal(assistantState({}, ['running', 'waiting']), 'waiting')
  assert.equal(assistantState({}, ['error', 'running']), 'error')
  assert.equal(assistantState({}, ['running', 'error']), 'running', '更早那条出过错、最近一条在做，照最近的说')
  assert.equal(assistantState({ runningCount: 1 }, []), 'running')
  assert.equal(assistantState({}, ['', 'unread']), '')
})

test('助理选「需要你的在前」才换次序，同一档里照原来的先后', () => {
  const rows = [{ id: 1, state: '' }, { id: 2, state: 'running' }, { id: 3, state: '', unread: true }, { id: 4, state: 'error' }, { id: 5, state: 'waiting' }]
  assert.deepEqual(sortAssistants(rows, 'needs').map(r => r.id), [5, 4, 3, 1, 2])
  assert.deepEqual(sortAssistants(rows, '').map(r => r.id), [1, 2, 3, 4, 5])
})

test('案件换次序时临时项目总在最后', () => {
  const rows = [{ id: 1, name: 'B', conversations: [{ updatedAt: at(1) }] }, { id: 2, name: 'Z', scratch: true, conversations: [{ updatedAt: at(50) }] }, { id: 3, name: 'A', conversations: [] }, { id: 4, name: 'C', conversations: [{ updatedAt: at(9) }] }]
  assert.deepEqual(sortMatters(rows, 'recent').map(r => r.id), [4, 1, 3, 2])
  assert.deepEqual(sortMatters(rows, 'name').map(r => r.id), [3, 1, 4, 2])
  assert.equal(sortMatters(rows, 'added'), rows)
})

test('只看未读：没有的案件不列，正在看的那条不会从眼前消失', () => {
  const rows = [{ id: 1, conversations: [{ conversationId: 'a', state: 'unread' }, { conversationId: 'b', state: '' }] }, { id: 2, conversations: [{ conversationId: 'c', state: '' }] }, { id: 3, conversations: [{ conversationId: 'd', state: '' }] }]
  assert.deepEqual(onlyRows(rows, 'unread', 'c').map(r => [r.id, r.open, r.shown.map(i => i.conversationId)]), [[1, true, ['a']], [2, true, ['c']]])
  assert.equal(onlyRows(rows, '', 'c'), rows)
})
