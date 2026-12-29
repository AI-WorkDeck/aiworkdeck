// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 案件信息：没有改动就不保存；按住回车不会替用户选中事项类型。挂整个左栏（真组件 + 真 store），只假网络，
// 看的是发出去的保存请求和最后库里的值。
import { afterEach, test } from 'node:test'
import assert from 'node:assert/strict'
import { MATTER_TYPES } from '../../src/config/matterTypes.js'
import { FIELDS, profileServer } from './_profile-server.mjs'
import { cleanup, loadApp, mount, settle } from './_overview-mount.mjs'

afterEach(cleanup)

/** known：{ 字段: [值, 来源] }，没列的为空。sent 记发出去的保存请求 */
async function openPane(known) {
  const db = { tasks: [], nextId: 1, fields: {}, source: {} }
  for (const [key, [value, source]] of Object.entries(known)) { db.fields[key] = value; db.source[key] = source }
  const server = profileServer(db)
  const sent = []
  const app = loadApp({
    real: ['components/AwdSelect.vue'],
    api: {
      getProjectProfile: async () => ({ data: { fields: server.fields() } }),
      saveProjectProfileField: async (pid, key, value, expected) => { sent.push(key); return server.put(key, value, expected) },
      getProjectTasks: async () => ({ data: { tasks: [] } }),
      getProjectFiles: async () => [],
      getProjectOverviewStats: async () => ({ data: {} }),
      getVersionTimeline: async () => ({ data: { versions: [] } }),
    },
  })
  const pane = mount(app.load('components/project-home/ProjectHomePane.vue').default, { projectId: 3, canEdit: true, isClient: false, accessReady: true })
  await settle()
  pane.$('.profile-edit-btn').click(); await settle()
  const input = () => pane.$('.profile-field-input')
  return {
    pane, sent, input,
    row: (key) => server.fields()[FIELDS.indexOf(key)],
    open: async (key) => { pane.$(`[data-field="${key}"]`).click(); await settle() },
    type: async (value) => { input().value = value; input().dispatchEvent(new window.Event('input', { bubbles: true })); await settle() },
    leave: async () => { input().dispatchEvent(new window.Event('blur')); await settle() },
    // 回车提交后输入框随即消失，浏览器会再补一次失焦
    enter: async () => {
      const box = input()
      box.dispatchEvent(new window.KeyboardEvent('keydown', { key: 'Enter', bubbles: true, cancelable: true }))
      box.dispatchEvent(new window.Event('blur'))
      await settle()
    },
  }
}
/** 按钮上的回车由浏览器变成点击，除非 keydown 被拦下 */
async function press(key, repeat = false) {
  const at = document.activeElement
  const down = new window.KeyboardEvent('keydown', { key, repeat, bubbles: true, cancelable: true })
  at.dispatchEvent(down)
  if (at.tagName === 'BUTTON' && key === 'Enter' && !down.defaultPrevented) at.click()
  await settle()
}

// 五项都有值：进编辑时不会自动停在某个空字段上
const FULL = { client: ['示例公司', 'user'], counterparty: ['对方公司', 'user'], matterType: [MATTER_TYPES[0], 'user'], openedAt: ['2026-08-05', 'default'], nextStep: ['催对方回函', 'user'] }

for (const [name, key] of [['推算的值', 'openedAt'], ['用户填写的值', 'client'], ['手填的下一步', 'nextStep']]) {
  const [original, source] = FULL[key]
  test(`${name}：不改就离开、按回车、只加首尾空格，都不保存`, async () => {
    for (const how of ['leave', 'enter']) {
      for (const text of [null, `  ${original}  `]) {
        const view = await openPane(FULL)
        await view.open(key)
        assert.equal(view.input().value, original)
        if (text !== null) await view.type(text)
        await view[how]()
        assert.equal(view.input(), null, '应已退出编辑')
        assert.deepEqual(view.sent, [], `${how} ${JSON.stringify(text)}`)
        assert.equal(view.row(key).source, source, '来源不变：推算的仍是推算的')
        view.pane.unmount()
      }
    }
  })
  test(`${name}：真改了保存一次，存成去掉首尾空格后的值；清空也算改动`, async () => {
    for (const [text, value] of [['  2026-07-01 ', '2026-07-01'], ['', null]]) {
      for (const how of ['leave', 'enter']) {
        const view = await openPane(FULL)
        await view.open(key)
        await view.type(text)
        await view[how]()
        assert.deepEqual(view.sent, [key], how)
        assert.equal(view.row(key).fieldValue, value)
        view.pane.unmount()
      }
    }
  })
}

test('空字段里只敲空格不保存', async () => {
  const view = await openPane({ ...FULL, nextStep: ['', null] })
  await view.open('nextStep')
  await view.type('   ')
  await view.leave()
  assert.deepEqual(view.sent, [])
})

for (const key of ['Enter', ' ']) {
  const label = key === ' ' ? '空格' : '回车'
  // 事项类型空着时，进编辑就停在它的选择框上，焦点已在那里
  const blank = { ...FULL, matterType: ['', null] }
  test(`事项类型为空：按住${label}只打开下拉，不选中不保存`, async () => {
    const view = await openPane(blank)
    assert.equal(document.activeElement, view.pane.$('.awd-select-trigger'))
    await press(key)
    for (let i = 0; i < 10; i++) await press(key, true)
    assert.ok(view.pane.$('.awd-select-menu'), '下拉应开着')
    assert.deepEqual(view.sent, [])
  })
  test(`事项类型为空：单次${label}打开下拉，再选一项能保存`, async () => {
    const view = await openPane(blank)
    await press(key)
    await press('ArrowDown')
    await press('ArrowDown', true)
    await press(key)
    assert.deepEqual(view.sent, ['matterType'])
    assert.equal(view.row('matterType').fieldValue, MATTER_TYPES[2])
  })
}
