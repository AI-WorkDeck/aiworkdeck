// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 律所管理员给没有负责人的案卷指定负责人（dev-board#2715）。
import { test, afterEach } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { cleanup, loadApp, mount, settle } from '../project-home/_overview-mount.mjs'

afterEach(cleanup)

const MATTER = { id: 7, name: '甲案', ownerRevision: 4, candidates: [{ userId: 21, name: '李四', role: 'ADMIN' }, { userId: 22, name: '王五', role: 'PARTICIPANT' }] }
const lists = (...answers) => () => Promise.resolve({ projects: answers.length > 1 ? answers.shift() : answers[0] })

async function section(actions) {
  const app = loadApp({ api: { firmCloudAction: (action, params) => actions[action.replace('cloud.ownerless.', '')](params) } })
  const view = mount(app.load('components/admin/FirmOwnerlessProjects.vue').default, {})
  await settle()
  return { app, view, sent: (name) => app.calls.filter((c) => c[1] === 'cloud.ownerless.' + name) }
}
const click = async (view, selector, n = 0) => { view.$$(selector)[n].click(); await settle() }

test('没有这样的案卷、或服务器还不认识这个动作时，整块不出现', async () => {
  assert.equal((await section({ list: lists([]) })).view.$('.firm-ownerless'), null)
  assert.equal((await section({ list: () => Promise.reject(new Error('不支持')) })).view.$('.firm-ownerless'), null)
})

test('列出案卷和能担任负责人的成员，带上各自的权限', async () => {
  const { view } = await section({ list: lists([MATTER]) })
  for (const text of ['需要指定负责人的案卷', '甲案', '李四', '管理员', '王五', '可编辑']) assert.ok(view.text().includes(text), text)
})

test('指定前先问一次；确认时带上看到的那一版，成功后重新读名单', async () => {
  const { app, view, sent } = await section({ list: lists([MATTER], []), assign: () => Promise.resolve({}) })
  await click(view, '.ownerless-assign', 1)
  assert.match(view.$('[role="dialog"]').textContent, /让 王五 负责“甲案”？/)
  assert.equal(document.activeElement, view.$('.handover-cancel'))
  assert.equal(sent('assign').length, 0)
  await click(view, '.handover-confirm')
  assert.deepEqual(sent('assign')[0][2], { projectId: 7, targetUserId: 22, expectedOwnerRevision: 4, confirmed: true })
  assert.deepEqual(app.toasts, ['王五 现在是负责人'])
  assert.equal(view.$('.firm-ownerless'), null)
})

test('处理中不能再点也不能关', async () => {
  let done
  const { view, sent } = await section({ list: lists([MATTER]), assign: () => new Promise((resolve) => { done = resolve }) })
  await click(view, '.ownerless-assign')
  await click(view, '.handover-confirm')
  await click(view, '.handover-confirm')
  view.$('[role="dialog"]').dispatchEvent(new window.KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
  await settle()
  assert.equal(sent('assign').length, 1)
  assert.ok(view.$('[role="dialog"]'))
  done({})
  await settle()
  assert.equal(view.$('[role="dialog"]'), null)
})

test('被拒时原因留在框里，重试用重新读到的那一版', async () => {
  let refuse = true
  const { view, sent } = await section({
    list: lists([MATTER], [{ ...MATTER, ownerRevision: 5 }]),
    assign: () => refuse ? Promise.reject(new Error('负责人情况已变化')) : Promise.resolve({}),
  })
  await click(view, '.ownerless-assign')
  await click(view, '.handover-confirm')
  assert.match(view.$('[role="alert"]').textContent, /负责人情况已变化/)
  refuse = false
  await click(view, '.handover-confirm')
  assert.equal(sent('assign')[1][2].expectedOwnerRevision, 5)
})

test('别人已经指定过：案卷从名单里消失，原因用提示说出来', async () => {
  const { app, view } = await section({ list: lists([MATTER], []), assign: () => Promise.reject(new Error('张三 已经是负责人')) })
  await click(view, '.ownerless-assign')
  await click(view, '.handover-confirm')
  assert.deepEqual(app.toasts, ['张三 已经是负责人'])
  assert.equal(view.$('.firm-ownerless'), null)
})

test('没有合适的人时先加成员，加完他就能被指定', async () => {
  const empty = { ...MATTER, candidates: [] }
  const { view, sent } = await section({ list: lists([empty], [MATTER]), addMember: () => Promise.resolve({}) })
  assert.match(view.text(), /请先添加/)
  await click(view, '.ownerless-add')
  assert.equal(sent('addMember').length, 0, '没填就不发')
  const input = view.$('input')
  input.value = ' 13800000000 '
  input.dispatchEvent(new window.Event('input'))
  await click(view, '.ownerless-add')
  assert.deepEqual(sent('addMember')[0][2], { projectId: 7, identifier: '13800000000' })
  assert.match(view.text(), /李四/)
  assert.equal(view.$('input').value, '')
})

test('加成员没成：原因就在输入框旁，填的内容还在', async () => {
  const { view } = await section({ list: lists([MATTER]), addMember: () => Promise.reject(new Error('没有找到这个人')) })
  view.$('input').value = 'x@example.com'
  view.$('input').dispatchEvent(new window.Event('input'))
  await click(view, '.ownerless-add')
  assert.match(view.$('[role="alert"]').textContent, /没有找到这个人/)
  assert.equal(view.$('input').value, 'x@example.com')
})

test('团队面板只在律所管理员那里放这一块', () => {
  const panel = readFileSync(new URL('../../src/components/admin/TeamPanel.vue', import.meta.url), 'utf8')
  assert.match(panel, /<FirmOwnerlessProjects v-if="canManageFirm" \/>/)
})
