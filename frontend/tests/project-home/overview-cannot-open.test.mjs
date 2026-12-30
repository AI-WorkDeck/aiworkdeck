// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 项目概览里三种「中间没东西」要分清：真的是空项目、打不开这个项目、没读到（dev-board#2641）。真组件 + 真 store，只假网络。
import { afterEach, test } from 'node:test'
import assert from 'node:assert/strict'
import { profileServer } from './_profile-server.mjs'
import { cleanup, loadApp, mount, settle, t } from './_overview-mount.mjs'

afterEach(cleanup)

const refusal = () => Object.assign(new Error('无权访问该项目'), { code: 1, reason: 'FORBIDDEN' })
const CANNOT = '打不开这个项目。可能已被删除，或你不在成员里。'
const lawyer = { projectId: 3, userId: 1, canEdit: true, isClient: false, accessReady: true }
/** 成员名单也读不到的人，宿主按客户处理 */
const unknown = { ...lawyer, canEdit: false, isClient: true }

/** fail：null 正常；函数 = 每个读请求都抛它给的错误 */
async function both(who, fail, fields = {}) {
  const db = { tasks: [], fields, nextId: 1, fail }
  const server = profileServer(db)
  const read = (get) => async () => { if (db.fail) throw db.fail(); return get() }
  const app = loadApp({ api: {
    getProjectProfile: read(() => ({ data: { fields: server.fields() } })),
    getProjectTasks: read(() => ({ data: { tasks: [] } })),
    getProjectFiles: read(() => []),
    getProjectConversations: read(() => ({ data: { conversations: [] } })),
    getProjectOverviewStats: read(() => ({ data: {} })),
    getVersionTimeline: read(() => ({ data: { versions: [] } })),
  } })
  const next = mount(app.load('components/project-home/ProjectNextPane.vue').default, who)
  const { projectId, canEdit, isClient, accessReady } = who
  const home = mount(app.load('components/project-home/ProjectHomePane.vue').default, { projectId, canEdit, isClient, accessReady })
  await settle()
  const refresh = async () => { next.vm().refresh(); home.vm().refresh(); await settle() }
  return { db, next, home, refresh, shown: () => next.el.firstElementChild.style.display !== 'none' }
}
const buttons = (pane) => pane.$$('button').length

test('真的是空项目：照旧给投放区、「补充案件信息」；客户只有「还没有内容」', async () => {
  const mine = await both(lawyer, null)
  assert.ok(mine.next.$('.next-drop') && mine.next.$('.next-new-doc'))
  assert.equal(mine.home.text(), '补充案件信息')
  assert.ok(!(mine.next.text() + mine.home.text()).includes('打不开'))
  const client = await both(unknown, null)
  assert.equal(client.next.text(), t('projects.next.nothingYet'))
})

test('打不开（不是成员、项目不在了）：两栏都只有这一句，没有引导、没有按钮，也不收拖进来的文件', async () => {
  for (const who of [lawyer, unknown, { ...lawyer, accessReady: false }]) {
    const { next, home, shown } = await both(who, refusal)
    assert.ok(shown(), '身份没确认也直接说')
    assert.deepEqual([next.text(), home.text()], [CANNOT, CANNOT])
    assert.deepEqual([buttons(next), buttons(home), next.$('.awd-inline-error'), next.$('[data-awd-file-drop]')], [0, 0, null, null])
    assert.equal(next.el.firstElementChild.hasAttribute('data-awd-file-drop'), false)
  }
})

test('开着页面时被移出、项目被删：刷新之后换成这一句，之前读到的内容不留；重新加回来就恢复', async () => {
  const at = await both(lawyer, null, { client: '甲公司', nextStep: '跟法官通个气' })
  assert.match(at.next.text() + at.home.text(), /跟法官通个气.*甲公司/)
  at.db.fail = refusal; await at.refresh()
  assert.deepEqual([at.next.text(), at.home.text()], [CANNOT, CANNOT])
  at.db.fail = null; await at.refresh()
  assert.match(at.next.text() + at.home.text(), /跟法官通个气.*甲公司/)
})

test('没读到（断网、超时、500、后端说内部错误）：给能重试的错误行，不说打不开，也不说「还没有内容」', async () => {
  const kinds = {
    断网: () => ({ errMsg: 'request:fail' }),
    超时: () => new Error('timeout'),
    500: () => Object.assign(new Error('请求失败 (500)'), { status: 500 }),
    内部错误: () => Object.assign(new Error('服务器内部错误'), { code: 1 }),
  }
  for (const [name, fail] of Object.entries(kinds)) for (const who of [lawyer, unknown]) {
    const { db, next, home, refresh } = await both(who, fail)
    assert.ok(next.$('.awd-inline-error'), name)
    assert.ok(!/打不开|还没有内容/.test(next.text() + home.text()), name + next.text())
    db.fail = null
    next.$('.awd-inline-error').click(); await settle()
    assert.equal(next.$('.awd-inline-error'), null, name + '：重试就恢复')
    await refresh()
  }
})

test('工作台：左栏停在别的面板、按客户处理时，中间也说打不开，不给「选择文件开始工作」；标签栏的「＋」收起', () => {
  const app = loadApp({})
  const { projectOverviewPaneComputed: computed } = app.load('pages/project-overview/projectOverviewPane.js')
  const store = app.load('utils/projectOverviewStore.js').overviewStore
  const vm = { projectId: 3, hasNamedProject: true, overviewSettled: true, overviewReady: true, isChatMode: false, overviewAudience: 'client', overviewHomeOpen: false }
  const at = (error) => {
    store.byProject = { 3: { profile: { data: null, at: 1, error } } }
    vm.overviewRefused = computed.overviewRefused.call(vm)
    return [computed.showProjectNext.call(vm), computed.overviewHidesTabs.call(vm)]
  }
  assert.deepEqual(at(refusal()), [true, true])
  assert.deepEqual(at(new Error('timeout')), [false, false], '没读到：客户的首屏照旧')
  assert.deepEqual(at(null), [false, false])
})
