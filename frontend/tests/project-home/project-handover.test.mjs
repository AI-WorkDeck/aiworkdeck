// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 负责人注销之后的项目：概览里说明缺负责人，有资格的人就地接手（dev-board#2715）。
import { test, afterEach } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { cleanup, loadApp, mount, settle } from './_overview-mount.mjs'

afterEach(cleanup)

const OWNERLESS = { ownerState: 'OWNERLESS', ownerRevision: 4, canClaim: true, firmMatter: false }
const failure = (message, more = {}) => Object.assign(new Error(message), more)

function block({ ownership = OWNERLESS, cloud = false, api = {}, ...props } = {}) {
  const app = loadApp({ api })
  const view = mount(app.load('components/project-home/ProjectHandover.vue').default,
    { projectId: 7, projectName: '甲案', ownership, cloud, ...props })
  return { app, view }
}
const click = async (view, selector) => { view.$(selector).click(); await settle() }

test('只有服务器明说「没有负责人」才出现；老服务器不给字段、归属待核时都不出现', () => {
  for (const ownership of [null, {}, { ownerState: 'ACTIVE', canClaim: true }, { ownerState: 'UNVERIFIED', canClaim: true }]) {
    const { view } = block({ ownership })
    assert.equal(view.$('.project-handover'), null, JSON.stringify(ownership))
    view.unmount()
  }
  const { view } = block()
  assert.match(view.text(), /已注销用户/)
  assert.match(view.text(), /此项目需要新的负责人/)
})

test('不能接手的人看得到说明、没有按钮；律所案卷说明由谁指定', () => {
  const plain = block({ ownership: { ...OWNERLESS, canClaim: false } }).view
  assert.equal(plain.$('button'), null)
  assert.doesNotMatch(plain.text(), /律所管理员/)
  const firm = block({ ownership: { ...OWNERLESS, canClaim: false, firmMatter: true } }).view
  assert.equal(firm.$('button'), null)
  assert.match(firm.text(), /此案卷由律所管理员指定负责人/)
})

test('点「接手」先问一次，把后果写出来，确认前不发请求；取消就收起', async () => {
  const { app, view } = block()
  await click(view, '.handover-claim')
  const dialog = view.$('[role="dialog"]')
  assert.ok(dialog)
  assert.match(dialog.textContent, /接手“甲案”？/)
  assert.match(dialog.textContent, /项目空间将算在你名下/)
  assert.equal(document.activeElement, view.$('.handover-cancel'), '焦点不落在「确认」上，回车不会误触')
  await click(view, '.handover-cancel')
  assert.equal(view.$('[role="dialog"]'), null)
  assert.equal(document.activeElement, view.$('.handover-claim'), '焦点还给原来的按钮')
  assert.deepEqual(app.calls, [])
})

test('Esc 也能收起', async () => {
  const { view } = block()
  await click(view, '.handover-claim')
  view.$('[role="dialog"]').dispatchEvent(new window.KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
  await settle()
  assert.equal(view.$('[role="dialog"]'), null)
})

test('确认时带上看到的那一版；处理中不能再点也不能关；成功后请宿主刷新', async () => {
  let done
  const { app, view } = block({ api: { claimProjectOwnership: () => new Promise((resolve) => { done = resolve }) } })
  await click(view, '.handover-claim')
  await click(view, '.handover-confirm')
  assert.deepEqual(app.calls, [['claimProjectOwnership', 7, 4]])
  assert.match(view.text(), /正在处理/)
  assert.equal(view.$('.handover-confirm').disabled, true)
  await click(view, '.handover-confirm')
  view.$('[role="dialog"]').dispatchEvent(new window.KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
  await settle()
  assert.ok(view.$('[role="dialog"]'))
  assert.equal(app.calls.length, 1)
  done({ code: 0, data: {} })
  await settle()
  assert.equal(view.$('[role="dialog"]'), null)
  assert.deepEqual(view.emitted, [['changed']])
  assert.deepEqual(app.toasts, ['已接手项目'])
})

test('桌面端走本机后端转给案件库的那条接口', async () => {
  const { app, view } = block({ cloud: true, api: { claimCloudOwnership: async () => ({ code: 0, data: {} }) } })
  await click(view, '.handover-claim')
  await click(view, '.handover-confirm')
  assert.deepEqual(app.calls, [['claimCloudOwnership', 7, 4]])
})

test('没成：原因留在对话框里，可以重试，不拿一闪而过的提示代替', async () => {
  let turn = 0
  const { app, view } = block({ api: { claimProjectOwnership: async () => {
    if (++turn === 1) throw failure('暂时没能核对律所身份，请稍后重试。', { status: 503, data: { errorKind: 'directory_unavailable' } })
    return { code: 0 }
  } } })
  await click(view, '.handover-claim')
  await click(view, '.handover-confirm')
  assert.match(view.$('[role="alert"]').textContent, /暂时没能核对律所身份/)
  assert.match(view.$('.handover-confirm').textContent, /重试/)
  assert.deepEqual(app.toasts, [])
  await click(view, '.handover-confirm')
  assert.equal(view.$('[role="dialog"]'), null)
  assert.equal(app.calls.length, 2)
})

test('已被别人接手或资格变了：说明原因，只给「刷新」，不再拿旧的一版去撞', async () => {
  for (const error of [
    failure('已由 李四 接手，请刷新项目。', { status: 409, data: { errorKind: 'owner_changed' } }),
    failure('已由 李四 接手，请刷新项目。', { code: 1, kind: 'owner_changed' }),
  ]) {
    const { app, view } = block({ api: { claimProjectOwnership: async () => { throw error } } })
    await click(view, '.handover-claim')
    await click(view, '.handover-confirm')
    assert.match(view.text(), /已由 李四 接手/)
    assert.match(view.$('.handover-confirm').textContent, /刷新/)
    await click(view, '.handover-confirm')
    assert.equal(app.calls.length, 1)
    assert.deepEqual(view.emitted, [['changed']])
    view.unmount()
  }
})

test('换了项目：上一个项目的对话框不留下，迟到的结果不算到这一个头上', async () => {
  let done
  const { app, view } = block({ api: { claimProjectOwnership: () => new Promise((resolve) => { done = resolve }) } })
  await click(view, '.handover-claim')
  await click(view, '.handover-confirm')
  view.state.projectId = 8
  await settle()
  assert.equal(view.$('[role="dialog"]'), null)
  done({ code: 0 })
  await settle()
  assert.deepEqual(view.emitted, [])
  assert.deepEqual(app.toasts, [])
})

// ---- 负责人注销前先邀请同事接手 ----
const INVITED = { ownerState: 'ACTIVE', ownerRevision: 3, canClaim: false, firmMatter: false,
  handoverInvitation: { id: 21, from: '甲某', ownerRevision: 3, expiresAt: '2027-01-12T00:00:00Z', bytes: 5 * 1024 * 1024 } }

test('被邀请的人看得到谁邀请、空间算谁的；占用读不到不拿 0 冒充', () => {
  const { view } = block({ ownership: INVITED })
  assert.match(view.text(), /甲某 邀请你接手这个项目/)
  assert.match(view.text(), /这个项目的空间将算在你名下。当前占用 5 MB，以接手时实际占用为准/)
  assert.doesNotMatch(view.text(), /已注销用户|需要新的负责人/)
  assert.deepEqual(view.$$('button').map((b) => b.textContent.trim()), ['暂不接手', '同意接手'])
  const unknown = block({ ownership: { ...INVITED, handoverInvitation: { ...INVITED.handoverInvitation, bytes: null } } }).view
  assert.match(unknown.text(), /暂时无法读取当前占用/)
  assert.doesNotMatch(unknown.text(), /0 MB|\{size\}/)
  assert.equal(block({ ownership: { ...INVITED, ownerState: 'UNVERIFIED' } }).view.$('.project-handover'), null)
})

test('桌面收到邀请也看得见：照后端实测过的回包，不手工造字段', () => {
  const said = JSON.parse(readFileSync(new URL('./fixtures/desktop-handover-invitation.json', import.meta.url), 'utf8'))
  const { ownerState, ...older } = said
  assert.equal(ownerState, 'ACTIVE')
  for (const ownership of [said, older]) {
    const { view } = block({ ownership, cloud: true })
    assert.match(view.text(), /林岚 邀请你接手这个项目/)
    assert.deepEqual(view.$$('button').map((b) => b.textContent.trim()), ['暂不接手', '同意接手'])
    view.unmount()
  }
  for (const ownerState of ['OWNERLESS', 'UNVERIFIED']) assert.doesNotMatch(block({ ownership: { ...said, ownerState }, cloud: true }).view.text(), /邀请你/)
})

test('同意接手：先确认一次，带上邀请时的那一版；网页和桌面各走各的接口', async () => {
  for (const [cloud, name] of [[false, 'answerProjectHandover'], [true, 'answerCloudHandover']]) {
    const { app, view } = block({ ownership: INVITED, cloud, api: { [name]: async () => ({ code: 0, data: {} }) } })
    await click(view, '.handover-accept')
    assert.match(view.$('[role="dialog"]').textContent, /接手“甲案”？/)
    assert.deepEqual(app.calls, [], '确认前不发请求')
    assert.equal(document.activeElement, view.$('.handover-cancel'))
    await click(view, '.handover-cancel')
    assert.equal(document.activeElement, view.$('.handover-accept'), '焦点还给原来的按钮')
    await click(view, '.handover-accept')
    await click(view, '.handover-confirm')
    assert.deepEqual(app.calls, [[name, 7, 21, true, 3]])
    assert.deepEqual(app.toasts, ['已接手项目'])
    assert.deepEqual(view.emitted, [['changed']])
    view.unmount()
  }
})

test('暂不接手：直接答复；没成就留下原因，可以再点', async () => {
  let turn = 0
  const { app, view } = block({ ownership: INVITED, api: { answerProjectHandover: async () => {
    if (++turn === 1) throw failure('network down')
    return { code: 0 }
  } } })
  await click(view, '.handover-decline')
  assert.ok(view.$('[role="alert"]').textContent.trim())
  assert.deepEqual(view.emitted, [])
  await click(view, '.handover-decline')
  assert.deepEqual(app.calls, [['answerProjectHandover', 7, 21, false], ['answerProjectHandover', 7, 21, false]])
  assert.deepEqual(app.toasts, [], '没有接手，不说「已接手」')
  assert.deepEqual(view.emitted, [['changed']])
})

test('邀请已经失效：说明原因，只给「刷新」', async () => {
  for (const button of ['.handover-decline', '.handover-accept']) {
    const { app, view } = block({ ownership: INVITED, api: { answerProjectHandover: async () => {
      throw failure('这份邀请已经失效。', { status: 409, data: { errorKind: 'invitation_ended' } })
    } } })
    await click(view, button)
    if (view.$('.handover-confirm')) await click(view, '.handover-confirm')
    assert.match(view.$('[role="alert"]').textContent, /这份邀请已经失效/)
    const refresh = view.$$('button').find((b) => /刷新/.test(b.textContent))
    assert.equal(view.$('.handover-decline'), null)
    refresh.click()
    await settle()
    assert.equal(app.calls.length, 1)
    assert.deepEqual(view.emitted, [['changed']])
    view.unmount()
  }
})

test('答复邀请的两条接口：同意带版本和确认，拒绝不带', () => {
  const api = readFileSync(new URL('../../src/services/api.js', import.meta.url), 'utf8')
  for (const [name, base] of [['answerProjectHandover', '/api/projects/'], ['answerCloudHandover', '/api/cloud/projects/']]) {
    const at = api.indexOf(`export function ${name}(`)
    assert.ok(at > 0, name)
    const source = api.slice(at + 7, api.indexOf('\n}', at) + 2)
    const call = new Function('request', `${source}; return ${name}`)((o) => o)
    assert.deepEqual(call(7, 21, true, 3), { url: `${base}7/handover-invitations/21/accept`, method: 'POST', data: { expectedOwnerRevision: 3, confirmed: true } })
    assert.deepEqual(call(7, 21, false), { url: `${base}7/handover-invitations/21/decline`, method: 'POST', data: {} })
  }
})

test('样式只用逻辑方向，窄栏能换行', () => {
  const css = readFileSync(new URL('../../src/components/project-home/project-handover.scss', import.meta.url), 'utf8')
  assert.doesNotMatch(css, /(margin|padding|border)-(left|right)|[^-]\b(left|right):/)
  assert.match(css, /overflow-wrap: anywhere/)
  assert.match(css, /flex-wrap: wrap/)
})

// ---- 接进概览的两个宿主 ----
const read = (path) => readFileSync(new URL('../../src/' + path, import.meta.url), 'utf8')

function pane({ refused, ...more } = {}) {
  const reply = (data) => async () => {
    if (refused) throw failure('无权访问该项目', { code: 1, reason: 'FORBIDDEN' })
    return { data }
  }
  const app = loadApp({ api: {
    getProjectProfile: reply({ fields: [] }), getProjectOverviewStats: reply({}), getProjectTasks: reply({ tasks: [] }),
    getProjectConversations: reply({ conversations: [] }), getVersionTimeline: reply({ versions: [] }), getProjectFiles: reply([]),
  } })
  return mount(app.load('components/project-home/ProjectHomePane.vue').default,
    { projectId: 7, projectName: '甲案', ownership: OWNERLESS, canEdit: false, isClient: false, accessReady: true, ...more })
}

test('概览左栏：律师看得到；客户、身份没确认、打不开的项目里都没有', async () => {
  const lawyer = pane()
  await settle()
  assert.match(lawyer.text(), /此项目需要新的负责人/)
  for (const more of [{ isClient: true }, { accessReady: false }, { refused: true }, { ownership: null }]) {
    const view = pane(more)
    await settle()
    assert.equal(view.$('.project-handover'), null, JSON.stringify(more))
  }
})

test('工作台：放进案件库的取案件库的归属，没放进去的取项目详情；接手后重读', async () => {
  const { projectOverviewPaneComputed: computed, projectOverviewPaneMethods: methods } = loadApp({}).load('pages/project-overview/projectOverviewPane.js')
  const project = { id: 7, name: '甲案', ownerState: 'OWNERLESS', ownerRevision: 2, canClaim: true, firmMatter: false }
  const collabCloud = { linked: true, ownerState: 'OWNERLESS', ownerRevision: 9, canClaim: false, firmMatter: true }
  assert.equal(computed.overviewOwnership.call({ collabLinked: true, collabCloud, project }), collabCloud)
  assert.equal(computed.overviewOwnership.call({ collabLinked: false, collabCloud: null, project }), project)
  const reload = async (collabLinked) => {
    const calls = []
    await methods.onOwnershipChanged.call({ collabLinked,
      loadProjectInfo: async () => calls.push('项目'), loadProjectMembers: async () => calls.push('成员'),
      fetchCollabState: async (o) => calls.push(['协作', o]) })
    return calls
  }
  assert.deepEqual(await reload(false), ['项目'], '项目读完会自己接着读成员')
  assert.deepEqual(await reload(true), [['协作', { online: true }], '成员'])
  const page = read('pages/project-overview/project-overview.vue')
  assert.match(page, /<ProjectHomePane[\s\S]{0,900}:ownership="overviewOwnership"[\s\S]{0,200}:cloud="collabLinked"[\s\S]{0,600}@ownership-changed="onOwnershipChanged"/)
})

test('网页上的无主项目谁都不能改；本机副本不受案件库那边影响', () => {
  const page = read('pages/project-overview/project-overview.vue')
  const source = page.slice(page.indexOf('    canWriteProject() {'), page.indexOf('\n    },', page.indexOf('    canWriteProject() {')) + 6)
  const write = new Function(`return ({${source}}).canWriteProject`)()
  const vm = (project, collabCloud) => ({ projectId: 7, projectInfoLoaded: true, permissionUserLoaded: true, currentUser: { id: 2, role: 'USER' },
    project: { id: 7, userId: 1, ...project }, collabCloud, localProjectMembersLoaded: true, localProjectMembersProjectId: 7,
    localProjectMembers: [{ userId: 2, role: 'ADMIN' }] })
  assert.equal(write.call(vm({ ownerState: 'OWNERLESS' })), false)
  assert.equal(write.call(vm({ ownerState: 'ACTIVE' })), true)
  assert.equal(write.call(vm({}, { linked: true, ownerState: 'OWNERLESS' })), true)
})
