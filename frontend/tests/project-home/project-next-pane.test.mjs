// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 概览中间主列与左栏（dev-board#2641）：真组件 + 真 store 挂进 jsdom，只假掉网络。
import { afterEach, test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { profileServer } from './_profile-server.mjs'
import { cleanup, loadApp, mount, settle, Vue } from './_overview-mount.mjs'

afterEach(cleanup)

const key = (offset = 0) => {
  const d = new Date(); d.setDate(d.getDate() + offset)
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`
}

/** 一个会记住写入的假后端 */
function backend({ tasks = [], nextStep = '', files = [], conversations = [], versions = [], runs = [], fail = {}, profile = {} } = {}) {
  const db = { tasks: tasks.map((t) => ({ status: 'OPEN', projectId: 3, ...t })), fields: { ...profile, nextStep }, nextId: 900, log: [] }
  const step = (name) => {
    db.log.push(name)
    const f = fail[name]
    if (typeof f === 'function' ? f(db) : f) throw new Error(name + ' failed')
  }
  const env = { code: 0 }
  const server = profileServer(db)
  const api = {
    getProjectProfile: async () => { step('getProfile'); return { ...env, data: { fields: server.fields() } } },
    saveProjectProfileField: async (pid, k, v, expected) => { step(v ? 'save' : 'clear'); return server.put(k, v, expected) },
    completeProjectNextStep: async (pid, body) => { step('complete'); (db.uids ||= []).push(body.taskUid); return server.complete(body) },
    restoreProjectNextStep: async (pid, body) => { step('restore'); return server.restore(body) },
    getProjectTasks: async () => ({ data: { tasks: db.tasks.map((t) => ({ ...t })) } }),
    createTask: async (body) => { step('create'); const task = { id: db.nextId++, status: 'OPEN', updatedAt: '2026-12-23T09:00:00', ...body }; db.tasks.push(task); db.created = body; return { data: { ...task } } },
    updateTask: async (id, patch) => { step('update:' + patch.status); const task = db.tasks.find((t) => t.id === id); db.patch = patch; Object.assign(task, patch, { updatedAt: '2026-12-23T10:00:00' }); return { data: { ...task } } },
    deleteTask: async (id) => { step('delete'); db.tasks = db.tasks.filter((t) => t.id !== id) },
    getProjectConversations: async () => ({ data: { conversations } }),
    getProjectFiles: async () => { step('files'); return files },
    getProjectOverviewStats: async () => ({ data: { memberCount: 1, backgroundRuns: runs } }),
    getVersionTimeline: async () => ({ data: { versions } }),
    getFileText: async () => ({ data: '{"font":"x"}' }),
  }
  return { db, api }
}
const file = (id, over = {}) => ({ id, name: `证据${id}.docx`, fileType: 'docx', parentId: null, isFolder: false, updatedAt: `2026-12-1${id}T10:00:00`, ...over })
const lawyer = { projectId: 3, userId: 1, canEdit: true, isClient: false, accessReady: true }

async function open(world, props = {}, on) {
  const app = loadApp({ api: world.api })
  const pane = mount(app.load('components/project-home/ProjectNextPane.vue').default, { ...lawyer, ...props }, on)
  await settle()
  return Object.assign(pane, { app })
}
const feed = async (pane) => {
  const home = mount(pane.app.load('components/project-home/ProjectHomePane.vue').default, { projectId: 3, compact: true, canEdit: true, isClient: false, accessReady: true })
  await settle()
  return home
}
/** 鼠标点的（detail 为 1）；element.click() 与键盘一样 detail 为 0 */
const mouseClick = (el) => el.dispatchEvent(new window.MouseEvent('click', { bubbles: true, cancelable: true, detail: 1 }))
/** 越过连点保护（600ms） */
const cool = (pane) => { Object.assign(pane.vm().$.ctx.guard, { until: 0, keyUndoAt: 0 }) }
/** 等过了保护期再用鼠标点「撤销」 */
const clickUndo = (pane) => { cool(pane); mouseClick(pane.$('.next-undo-btn')) }

test('有截止的任务当主角：文案、按钮、另有 N 件', async () => {
  const pane = await open(backend({ tasks: [
    { id: 1, title: '核对签收单', dueDate: key(0), files: [{ fileId: 5, fileName: '03-签收单.docx' }] },
    { id: 2, title: '回函', dueDate: key(0) }, { id: 3, title: '开庭', dueDate: key(9), assigneeId: 8, assigneeName: '陆知微' },
  ], files: [file(1)], nextStep: '手填的' }))
  assert.equal(pane.$('.next-hero').dataset.hero, 'task')
  assert.equal(pane.$('.next-hero-title').textContent.trim(), '核对签收单')
  assert.match(pane.$('.next-hero-when.is-today').textContent, /今天截止/)
  assert.ok(pane.$('[data-row-key="task-2"] .next-row-when.is-today'))
  assert.equal(pane.$('.next-complete').textContent.trim(), '标为完成')
  assert.equal(pane.$('[data-row-key="task-2"] .next-check').getAttribute('aria-label'), '标为完成 回函')
  assert.ok(pane.$('.next-hero-peers').classList.contains('next-link'))
  assert.equal(pane.$('.next-open').getAttribute('aria-label'), '打开 03-签收单.docx')
  assert.equal(pane.$$('.is-primary').length, 1, '全页只有一个实心按钮')
  assert.deepEqual(pane.$$('.next-task-row').map((r) => r.dataset.rowKey), ['task-2', 'next', 'task-3'])
  assert.match(pane.$('[data-row-key="task-3"]').textContent, /陆知微/)
  assert.doesNotMatch(pane.$('[data-row-key="task-2"]').textContent, /陆知微|未指派/)
  pane.$('.next-open').click()
  assert.deepEqual(pane.emitted.at(-1), ['open-file', { fileId: 5 }])
  pane.$('.next-hero-peers').click()
  await settle()
  assert.equal(document.activeElement, pane.$('[data-row-key="task-2"] .next-row-main'), '焦点带到那一档的第一件')
  pane.unmount()
})

test('逾期写成文字；Tab 顺序就是视觉顺序，每个可点的都是原生 button', async () => {
  const pane = await open(backend({ tasks: [{ id: 1, title: 'A', dueDate: key(-2) }, { id: 2, title: 'B', dueDate: key(-1) }], files: [file(1)], conversations: [{ conversationId: 'c1', title: '对话一' }] }))
  assert.match(pane.$('.next-hero-when.is-overdue').textContent, /已逾期 2 天/)
  assert.match(pane.$('.next-row-when.is-overdue').textContent, /已逾期 1 天/)
  assert.equal(pane.$$('[onclick], [role=button]').length, 0)
  const order = pane.$$('button').map((b) => b.closest('.next-hero, .next-tasks, .next-files, .next-conversations, .next-footer').className.split(' ').at(-1))
  assert.deepEqual([...new Set(order)], ['next-hero', 'next-tasks', 'next-files', 'next-conversations'])
  pane.unmount()
})

test('上限 5 行与「查看全部」：任务、文件、对话', async () => {
  const pane = await open(backend({
    tasks: Array.from({ length: 8 }, (_, i) => ({ id: i + 1, title: 'T' + i, dueDate: key(5 + i) })),
    files: [1, 2, 3, 4, 5, 6].map((n) => file(n)),
    conversations: Array.from({ length: 6 }, (_, i) => ({ conversationId: 'c' + i, title: '对话' + i })),
  }))
  assert.equal(pane.$$('.next-task-row').length, 5)
  assert.equal(pane.$$('.next-file-row').length, 5)
  assert.equal(pane.$$('.next-conversation-row').length, 5)
  assert.equal(pane.$('.next-tasks .next-view-all').textContent, '查看全部（7）')
  for (const b of pane.$$('.next-view-all')) { cool(pane); b.click() }
  assert.deepEqual(pane.emitted.map((e) => e[1]), ['files', 'conversations'], '任务就地展开，不通知宿主')
  pane.unmount()
})

test('零值不显示：没有对话整组不在；任何地方没有「0 个」「未填写」、没有加载文案', async () => {
  const world = backend({ files: [file(1)] })
  const app = loadApp({ api: world.api })
  const pane = mount(app.load('components/project-home/ProjectNextPane.vue').default, lawyer)
  assert.equal(pane.text(), '', '首次取数期间保持安静的空白')
  await settle()
  assert.equal(pane.$('.next-conversations'), null)
  assert.equal(pane.$('.next-hero').dataset.hero, 'file')
  assert.match(pane.text(), /最近的文件/)
  const home = await feed({ app })
  assert.equal(home.$('.activity-feed'), null, '没有动态整组不渲染')
  for (const p of [pane, home]) assert.doesNotMatch(p.text(), /0 [个份件位]|未填写|正在|加载|还没有动态/)
  assert.equal(home.text(), '补充案件信息')
  pane.unmount(); home.unmount()
})

test('请求纪律：左栏与中间共用一份，一轮不超过 7 个，绝不调版本状态', async () => {
  const world = backend({ files: [file(1), { id: 50, name: '_模板', isFolder: true, parentId: null }, file(9, { id: 51, name: '画像.json', parentId: 50 })] })
  const app = loadApp({ api: world.api })
  const pane = mount(app.load('components/project-home/ProjectNextPane.vue').default, lawyer)
  const home = mount(app.load('components/project-home/ProjectHomePane.vue').default, { projectId: 3, canEdit: true })
  await settle()
  assert.deepEqual(app.names().sort(), ['getFileText', 'getProjectConversations', 'getProjectFiles', 'getProjectOverviewStats', 'getProjectProfile', 'getProjectTasks', 'getVersionTimeline'])
  assert.deepEqual(app.calls.find((c) => c[0] === 'getProjectFiles'), ['getProjectFiles', 3, null, true])
  assert.deepEqual(app.calls.find((c) => c[0] === 'getProjectConversations')[2], { limit: 6 })
  assert.match(home.text(), /已学习模板/)
  pane.unmount(); home.unmount()
})

test('空项目：投放区 + 选择文件，下面是新建文档与添加任务；没有主角块', async () => {
  const pane = await open(backend())
  assert.equal(pane.$('.next-hero'), null)
  assert.equal(pane.text(), '把案卷拖到这里选择文件添加任务新建文档')
  assert.deepEqual(pane.$$('.next-footer.is-centered .next-link').map((b) => b.textContent), ['添加任务', '新建文档'], '两个入口在同一行、同一种按钮')
  pane.$('.next-choose').click()
  pane.$('.next-add-task').click()
  assert.deepEqual(pane.emitted, [['choose-files'], ['open-task', null]])
  pane.unmount()
})

test('没有文件但有任务：主角照常，文件组的位置是矮投放行', async () => {
  const pane = await open(backend({ tasks: [{ id: 1, title: 'A', dueDate: key(3) }] }))
  assert.equal(pane.$('.next-hero').dataset.hero, 'task')
  assert.ok(pane.$('.next-drop.is-strip .next-choose'))
  assert.ok(pane.$('.next-footer .next-new-doc'), '标签栏的「＋」不在时，新建文档仍找得到')
  assert.equal(pane.$$('.next-new-doc').length, 1)
  assert.equal(pane.$('.next-files'), null)
  pane.unmount()
})

const drag = (pane, type, dt) => {
  const e = new window.Event(type, { bubbles: true, cancelable: true })
  Object.defineProperty(e, 'dataTransfer', { value: dt })
  pane.$('.project-next-pane').dispatchEvent(e)
  return e
}

test('拖入：投放区高亮，松手时同步捕获文件交给宿主；离开即熄灭', async () => {
  const pane = await open(backend())
  const f = new window.File(['x'], 'a.pdf')
  assert.ok(pane.$('[data-awd-file-drop]'), 'App.vue 靠它不把拖进来的文件夹当成「打开为项目」')
  drag(pane, 'dragenter', { types: ['Files'] })
  await settle()
  assert.ok(pane.$('.next-drop.is-active'))
  drag(pane, 'dragleave', { types: ['Files'] })
  await settle()
  assert.ok(!pane.$('.next-drop.is-active'))
  const e = drag(pane, 'drop', { types: ['Files'], files: [f], items: [] })
  assert.ok(e.defaultPrevented)
  assert.deepEqual(pane.emitted, [['import-files', [f]]])
  pane.unmount()
})

test('只读成员：没有任何写操作；拖进来不高亮、不导入；空项目只有一句话', async () => {
  const pane = await open(backend({ tasks: [{ id: 1, title: 'A', dueDate: key(0), files: [{ fileId: 5, fileName: 'a.docx' }] }, { id: 2, title: 'B', dueDate: key(1) }], files: [file(1)], nextStep: '手填' }), { canEdit: false })
  for (const s of ['.next-complete', '.next-check', '.next-add-task', '.next-new-doc', '.next-choose', '.next-drop']) assert.equal(pane.$(s), null, s)
  assert.ok(pane.$('.next-open'), '打开文件仍在')
  assert.equal(pane.$$('.next-tasks button').length, 0, '任务只能看')
  pane.unmount()

  const empty = await open(backend(), { canEdit: false })
  assert.equal(empty.text(), '这个案子还没有内容')
  assert.equal(empty.$('[data-awd-file-drop]'), null)
  drag(empty, 'dragenter', { types: ['Files'] })
  drag(empty, 'drop', { types: ['Files'], files: [new window.File(['x'], 'a.pdf')], items: [] })
  await settle()
  assert.deepEqual(empty.emitted, [])
  empty.unmount()

  const app = loadApp({ api: backend().api })
  const home = mount(app.load('components/project-home/ProjectHomePane.vue').default, { projectId: 3, canEdit: false })
  await settle()
  assert.equal(home.$('.profile-edit-btn'), null, '左栏也没有补充 / 编辑入口')
  home.unmount()
})

test('客户身份：没有主角；任务只列标题与日期、点不开；不请求文件树；没有文件名、负责人、备注、手填下一步', async () => {
  const world = backend({
    tasks: [
      { id: 1, title: '内部整理', dueDate: key(-1), notes: '律师备注', files: [{ fileId: 5, fileName: '机密底稿.docx' }] },
      { id: 2, title: '提供营业执照', dueDate: key(3), assigneeId: 7, assigneeName: '苏禾', files: [{ fileId: 6, fileName: '清单.xlsx' }] },
      { id: 3, title: '回函', dueDate: key(4), assigneeId: 1, assigneeName: '沈砚' },
      { id: 4, title: '已经做完的', dueDate: key(-3), status: 'DONE', updatedAt: '2026-12-20T09:00:00' },
    ],
    runs: [{ conversationId: 'c', status: 'RUNNING', updatedAt: '2026-12-20T09:00:00' }],
    nextStep: '跟法官通个气', files: [file(1), file(2)], conversations: [{ conversationId: 'c', title: '咨询' }],
  })
  const pane = await open(world, { userId: 7, canEdit: false, isClient: true })
  assert.ok(!pane.app.names().includes('getProjectFiles'))
  assert.equal(pane.$('.next-hero'), null, '负责人是客户本人也不当主角')
  // 没有「下一步」当主角时，列表不叫「其他任务」
  assert.equal(pane.$('.next-tasks .next-group-title').textContent.trim(), '任务')
  assert.deepEqual(pane.$$('.next-task-row').map((r) => r.dataset.rowKey), ['task-1', 'task-2', 'task-3'])
  assert.match(pane.$('[data-row-key="task-1"]').textContent, /内部整理.*已逾期 1 天/)
  assert.doesNotMatch(pane.el.innerHTML, /docx|xlsx|机密底稿|清单|证据|跟法官|苏禾|沈砚|律师备注/)
  assert.equal(pane.$('.next-files'), null)
  for (const row of pane.$$('.next-task-row .next-row-main')) row.click()
  assert.deepEqual(pane.emitted, [], '点不开任务弹窗')
  assert.equal(pane.$$('.next-tasks button').length, 0)
  assert.equal(pane.$('.next-conversations'), null)
  const home = mount(pane.app.load('components/project-home/ProjectHomePane.vue').default, { projectId: 3, isClient: true })
  await settle()
  assert.equal(home.$('.activity-feed'), null, '动态整组没有：版本、AI 任务、完成了的任务都不给客户')
  for (const p of [pane, home]) assert.doesNotMatch(p.el.innerHTML, /咨询|完成了|AI 任务|已经做完的/)
  for (const name of ['getProjectFiles', 'getVersionTimeline', 'getProjectConversations', 'getProjectOverviewStats']) assert.ok(!pane.app.names().includes(name), name)
  home.unmount(); pane.unmount()

  // 缓存里就算已经有对话（同一个窗口先后登录过两种身份），客户身份下也不画
  const app = loadApp({ api: world.api })
  await app.load('utils/projectOverviewStore.js').loadOverview(3, ['conversations', 'files'])
  const cached = mount(app.load('components/project-home/ProjectNextPane.vue').default, { ...lawyer, userId: 7, canEdit: false, isClient: true })
  await settle()
  assert.doesNotMatch(cached.el.innerHTML, /咨询|docx/)
  cached.unmount()

  const nothing = await open(backend({ nextStep: '跟法官通个气' }), { userId: 7, canEdit: false, isClient: true })
  assert.match(nothing.text(), /^这个案子还没有内容/)
  nothing.unmount()
})

test('任务缺 assigneeId / assigneeName / notes / files / fileName 时照常显示', async () => {
  for (const props of [{ userId: 7, canEdit: false, isClient: true }, {}]) {
    const pane = await open(backend({ tasks: [{ id: 1, title: '提供营业执照', dueDate: key(0) }, { id: 2, title: '盖章', dueDate: key(2), assigneeId: null, assigneeName: null, notes: null, files: null, fileName: null }] }), props)
    assert.match(pane.text(), /提供营业执照/)
    assert.match(pane.text(), /盖章/)
    pane.unmount()
  }
})

test('身份还没确认：不画、也不请求文件树；确认后身份重查期间按钮不闪', async () => {
  const pane = await open(backend({ files: [file(1)], nextStep: '手填' }), { accessReady: false, canEdit: false })
  assert.equal(pane.text(), '')
  assert.ok(!pane.app.names().includes('getProjectFiles'))
  Object.assign(pane.state, { accessReady: true, canEdit: true })
  await settle()
  assert.ok(pane.$('.next-complete'))
  Object.assign(pane.state, { accessReady: false, canEdit: false })
  await settle()
  assert.ok(pane.$('.next-complete'))
  pane.unmount()
})

test('任务完成：立刻换成下一件并给撤销；动态里出现「完成了」；撤销只改 status，动态里消失', async () => {
  const world = backend({ tasks: [{ id: 1, title: '核对签收单', dueDate: key(0), notes: '保留' }, { id: 2, title: '回函', dueDate: key(1) }] })
  const pane = await open(world)
  const home = await feed(pane)
  pane.$('.next-complete').click()
  await Vue.nextTick()
  assert.equal(pane.$('.next-hero-title').textContent.trim(), '回函', '不等接口')
  assert.match(pane.$('.next-undo').textContent, /已完成“核对签收单”/)
  await settle()
  assert.match(home.text(), /完成了：核对签收单/)
  clickUndo(pane)
  await settle()
  assert.deepEqual(world.db.patch, { status: 'OPEN' })
  assert.equal(world.db.tasks[0].notes, '保留')
  assert.doesNotMatch(home.text(), /完成了/)
  assert.equal(pane.$('.next-hero-title').textContent.trim(), '核对签收单')
  assert.equal(pane.$('.next-undo'), null)
  pane.unmount(); home.unmount()
})

test('任务完成失败：主角恢复原状并提示', async () => {
  const pane = await open(backend({ tasks: [{ id: 1, title: 'A', dueDate: key(0) }], fail: { 'update:DONE': true } }))
  pane.$('.next-complete').click()
  await settle()
  assert.equal(pane.$('.next-hero-title').textContent.trim(), 'A')
  assert.equal(pane.$('.next-undo'), null)
  assert.deepEqual(pane.app.toasts, ['保存失败'])
  pane.unmount()
})

test('手填完成：一个请求做完——记一条已完成的任务、清空这一句；撤销一个请求写回全文并删掉那条任务', async () => {
  const text = '联系法院'.repeat(200)
  const world = backend({ nextStep: text })
  const pane = await open(world)
  const home = await feed(pane)
  world.db.log.length = 0
  pane.$('.next-complete').click()
  await settle()
  assert.deepEqual(world.db.log, ['complete'])
  assert.deepEqual([world.db.tasks.length, world.db.tasks[0].status, world.db.tasks[0].uid], [1, 'DONE', world.db.uids[0]])
  assert.equal(world.db.fields.nextStep, '')
  assert.match(home.text(), /完成了：/)
  world.db.log.length = 0
  clickUndo(pane)
  await settle()
  assert.deepEqual(world.db.log, ['restore'])
  assert.equal(world.db.fields.nextStep, text)
  assert.equal(world.db.tasks.length, 0)
  assert.doesNotMatch(home.text(), /完成了/)
  assert.equal(pane.$('.next-hero').dataset.hero, 'next')
  // 再完成一次是另一件事：换新的编号
  cool(pane); pane.$('.next-complete').click(); await settle()
  assert.equal(new Set(world.db.uids).size, 2)
  assert.equal(world.db.fields.nextStep, '')
  pane.unmount(); home.unmount()
})

test('手填完成途中：主角先换掉，结果回来之前没有「撤销」；回来才有', async () => {
  const world = backend({ nextStep: '联系法院', tasks: [{ id: 2, title: 'B', dueDate: key(9) }] })
  const complete = world.api.completeProjectNextStep
  let release
  world.api.completeProjectNextStep = async (...a) => { await new Promise((r) => { release = r }); return complete(...a) }
  const pane = await open(world)
  pane.$('.next-complete').focus(); await hold('Enter', 0)
  assert.equal(heroOf(pane), 'B')
  assert.equal(pane.$('.next-undo'), null)
  release(); await settle()
  assert.match(pane.$('.next-undo').textContent, /已完成“联系法院”/)
  assert.equal(document.activeElement, pane.$('.next-undo-btn'), '键盘点的，这时焦点才到「撤销」')
  pane.unmount()
})

test('手填完成没有办成（断网、超时、登录过期）：界面复原并提示，不自动重发；再点用同一个编号，已经落库的不会记两条', async () => {
  for (const [how, error, landed] of [['断网', new Error('net'), false], ['回包丢了', new Error('net'), true], ['登录过期', Object.assign(new Error('请先登录'), { code: 4010 }), false]]) {
    const world = backend({ nextStep: '联系法院' })
    const complete = world.api.completeProjectNextStep
    let n = 0
    world.api.completeProjectNextStep = async (...a) => { if (n++) return complete(...a); if (landed) await complete(...a); else (world.db.uids ||= []).push(a[1].taskUid); throw error }
    const pane = await open(world)
    pane.$('.next-complete').focus(); await hold('Enter', 0)
    assert.equal(heroOf(pane), '联系法院', how)
    assert.equal(pane.$('.next-undo'), null)
    assert.equal(pane.app.toasts.length, 1)
    assert.match(pane.app.toasts[0], how === '登录过期' ? /^保存失败｜登录已过期/ : /^保存失败$/)
    assert.equal(document.activeElement, pane.$('.next-hero-title'), '焦点不丢，也不在会写数据的按钮上')
    await settle(); assert.equal(n, 1)
    cool(pane); pane.$('.next-complete').click(); await settle()
    assert.equal(new Set(world.db.uids).size, 1, how + '：同一个编号')
    assert.deepEqual([world.db.tasks.length, world.db.fields.nextStep], [1, ''])
    assert.ok(pane.$('.next-undo-btn'))
    pane.unmount()
  }
})

test('没等到结果的完成其实办成了，之后这一项换过内容：编号作废，再写同一句也按新的一次来', async () => {
  const world = backend({ nextStep: '联系法院' })
  const complete = world.api.completeProjectNextStep
  world.api.completeProjectNextStep = async (...a) => { await complete(...a); world.api.completeProjectNextStep = complete; throw new Error('net') }
  const pane = await open(world)
  pane.$('.next-complete').click(); await settle()
  pane.vm().refresh(); await settle()
  assert.equal(pane.$('.next-hero'), null, '刷新后看到已经清空了')
  world.db.fields.nextStep = '联系法院'
  pane.vm().refresh(); await settle()
  cool(pane); pane.$('.next-complete').click(); await settle()
  assert.equal(new Set(world.db.uids).size, 2)
  assert.deepEqual([world.db.tasks.length, world.db.fields.nextStep], [2, ''])
  pane.unmount()
})

test('旧服务器没有这个接口（404 或 405）：没被改过才清空，撤销条写明不会记进动态；撤销写回原文。每次都先试新接口', async () => {
  for (const old of [404, 405]) {
    const world = backend({ nextStep: '联系法院' })
    world.db.old = old
    const pane = await open(world)
    world.db.log.length = 0
    pane.$('.next-complete').click(); await settle()
    assert.deepEqual(world.db.log, ['complete', 'getProfile', 'clear'])
    assert.equal(pane.$('.next-undo-text').textContent.trim(), '已完成“联系法院”。这台服务器版本较旧，不会记进动态')
    assert.deepEqual([world.db.fields.nextStep, world.db.tasks.length], ['', 0])
    world.db.log.length = 0
    clickUndo(pane); await settle()
    assert.deepEqual(world.db.log, ['restore', 'getProfile', 'save'])
    assert.equal(world.db.fields.nextStep, '联系法院')
    // 别人改过：不清空
    world.db.fields.nextStep = '同事写的'; world.db.log.length = 0
    cool(pane); pane.$('.next-complete').click(); await settle()
    assert.deepEqual(world.db.log, ['complete', 'getProfile'])
    assert.equal(pane.$('.next-undo').textContent.trim(), '下一步已被更新，没有标为完成')
    // 完成之后别人写了新的：撤销不覆盖
    cool(pane); pane.$('.next-complete').click(); await settle()
    world.db.fields.nextStep = '又有新的'; world.db.log.length = 0
    clickUndo(pane); await settle()
    assert.deepEqual(world.db.log, ['restore', 'getProfile'])
    assert.equal(pane.$('.next-undo').textContent.trim(), '下一步已被更新，未撤销')
    pane.unmount()
  }
  // 登录与权限问题不算旧服务器
  for (const error of [{ status: 401 }, { status: 403 }, { code: 4010 }, { status: 500 }]) {
    const world = backend({ nextStep: '联系法院' })
    world.api.completeProjectNextStep = async () => { throw Object.assign(new Error('x'), error) }
    const pane = await open(world); world.db.log.length = 0
    pane.$('.next-complete').click(); await settle()
    assert.deepEqual(world.db.log, [], JSON.stringify(error))
    assert.equal(heroOf(pane), '联系法院')
    pane.unmount()
  }
})

test('撤销时那条任务已经被改过：原文写回，任务留着，说一声', async () => {
  const world = backend({ nextStep: '联系法院' })
  const pane = await open(world)
  pane.$('.next-complete').click(); await settle()
  world.db.tasks[0].notes = '同事补的备注'
  clickUndo(pane); await settle()
  assert.equal(pane.$('.next-undo').textContent.trim(), '已撤销。那条任务已被修改，没有删除')
  assert.equal(pane.$('.next-undo-btn'), null)
  assert.deepEqual([world.db.fields.nextStep, world.db.tasks.length], ['联系法院', 1])
  pane.unmount()
})

test('撤销前别人已经改了下一步：不改字段、不删任务，换成一句话', async () => {
  const world = backend({ nextStep: '旧的' })
  const pane = await open(world)
  pane.$('.next-complete').click()
  await settle()
  world.db.fields.nextStep = '同事写的'
  clickUndo(pane)
  await settle()
  assert.equal(world.db.fields.nextStep, '同事写的')
  assert.equal(world.db.tasks.length, 1)
  assert.equal(pane.$('.next-undo').textContent.trim(), '下一步已被更新，未撤销')
  assert.equal(pane.$('.next-undo-btn'), null)
  assert.equal(pane.$('.next-hero-title').textContent.trim(), '同事写的', '重读到的新内容直接当主角')
  pane.unmount()
})

test('连点只算一次：主按钮、行内勾选、手填完成、撤销', async () => {
  const world = backend({ tasks: [{ id: 1, title: 'A', dueDate: key(0) }, { id: 2, title: 'B', dueDate: key(1) }, { id: 3, title: 'C', dueDate: key(5) }] })
  const pane = await open(world)
  pane.$('.next-complete').click()
  await settle()
  pane.$('.next-complete').click() // 第一下的请求已经回来，这一下落在下一件的同一个按钮上
  await settle()
  assert.deepEqual(world.db.tasks.map((t) => t.status), ['DONE', 'OPEN', 'OPEN'])
  world.db.log.length = 0
  const undo = pane.$('.next-undo-btn')
  cool(pane); mouseClick(undo); mouseClick(undo)
  await settle()
  assert.deepEqual(world.db.log, ['update:OPEN'])
  cool(pane)
  world.db.log.length = 0
  const check = pane.$('[data-row-key="task-3"] .next-check')
  check.click(); check.click()
  await settle()
  assert.deepEqual(world.db.log, ['update:DONE'])
  pane.unmount()

  const next = backend({ nextStep: '手填' })
  const p2 = await open(next)
  next.db.log.length = 0
  p2.$('.next-complete').click(); p2.$('.next-complete')?.click()
  await settle()
  assert.deepEqual(next.db.log, ['complete'])
  p2.unmount()
})

test('撤销条 6 秒后自己消失；指针停在上面时不消失', async (ctx) => {
  const pane = await open(backend({ tasks: [{ id: 1, title: 'A', dueDate: key(0) }] }))
  ctx.mock.timers.enable({ apis: ['setTimeout'] })
  pane.$('.next-complete').dispatchEvent(new window.MouseEvent('click', { bubbles: true, detail: 1 })) // 鼠标点的
  await settle()
  ctx.mock.timers.tick(5000)
  await settle()
  assert.ok(pane.$('.next-undo'))
  pane.$('.next-undo').dispatchEvent(new window.Event('mouseenter'))
  ctx.mock.timers.tick(20000)
  await settle()
  assert.ok(pane.$('.next-undo'))
  pane.$('.next-undo').dispatchEvent(new window.Event('mouseleave'))
  ctx.mock.timers.tick(6000)
  await settle()
  assert.equal(pane.$('.next-undo'), null)
  ctx.mock.timers.reset()
  pane.unmount()
})

test('最近文件当主角：实心「打开」+「添加任务」，页脚不再放一个；加完的任务成为主角', async () => {
  const world = backend({ files: [file(1), file(2)] })
  const pane = await open(world)
  assert.deepEqual(pane.$$('.next-hero-actions button').map((b) => b.textContent.trim()), ['打开', '添加任务'])
  assert.equal(pane.$$('.next-add-task').length, 1)
  assert.equal(pane.$('.next-footer'), null)
  pane.$('.next-hero .next-add-task').click()
  assert.deepEqual(pane.emitted, [['open-task', null]])
  await pane.app.load('utils/taskStore.js').createTask({ projectId: 3, title: '联系法院', dueDate: key(6), type: 'TODO' })
  await settle()
  assert.equal(pane.$('.next-hero').dataset.hero, 'task')
  assert.equal(pane.$('.next-hero-title').textContent.trim(), '联系法院')
  assert.ok(pane.$('.next-footer .next-add-task'), '主角换成任务后，入口回到页脚')
  pane.unmount()

  const others = await open(backend({ files: [file(1)], tasks: [{ id: 1, title: 'A', dueDate: key(0), assigneeId: 9 }] }))
  assert.equal(others.$('.next-hero').dataset.hero, 'file')
  assert.equal(others.$$('.next-add-task').length, 1, '有别人的任务时，组标题旁也不再重复一个')
  others.unmount()
})

test('任务组：标题随主角变；「查看全部」就地展开再收起，不去日程；手填在折叠时占第 5 行', async () => {
  const tasks = [...Array.from({ length: 7 }, (_, i) => ({ id: i + 1, title: 'T' + (i + 1), dueDate: key(i - 9) })), { id: 30, title: '以后', dueDate: key(9) }]
  const pane = await open(backend({ tasks, nextStep: '手填的一句' }))
  const keys = () => pane.$$('.next-task-row').map((r) => r.dataset.rowKey)
  const toggle = () => pane.$('.next-tasks .next-view-all')
  assert.equal(pane.$('.next-tasks .next-group-title').textContent.trim(), '其他任务')
  assert.deepEqual(keys(), ['task-2', 'task-3', 'task-4', 'task-5', 'next'])
  assert.equal(pane.$('.next-hero-peers').textContent, '另有 6 件已逾期')
  assert.equal(toggle().textContent, '查看全部（8）')
  assert.equal(toggle().getAttribute('aria-expanded'), 'false')
  cool(pane); toggle().click()
  await settle()
  assert.deepEqual(keys(), ['task-2', 'task-3', 'task-4', 'task-5', 'task-6', 'task-7', 'next', 'task-30'])
  assert.equal(document.activeElement.closest('.next-row').dataset.rowKey, 'task-6', '焦点到新露出来的第一行')
  assert.equal(toggle().textContent, '收起')
  assert.equal(toggle().getAttribute('aria-expanded'), 'true')
  cool(pane); toggle().click()
  await settle()
  assert.deepEqual(keys(), ['task-2', 'task-3', 'task-4', 'task-5', 'next'])
  cool(pane); pane.$('.next-hero-peers').click()
  await settle()
  assert.deepEqual(keys(), ['task-2', 'task-3', 'task-4', 'task-5', 'task-6', 'task-7', 'next'])
  assert.equal(toggle().textContent, '查看全部（8）', '还有以后的没列出来')
  assert.deepEqual(pane.emitted, [])
  pane.unmount()

  const byHand = await open(backend({ tasks: [{ id: 1, title: 'A', dueDate: key(9) }], nextStep: '手填' }))
  assert.equal(byHand.$('.next-tasks .next-group-title').textContent.trim(), '其他任务')
  assert.equal(byHand.$('.next-tasks .next-view-all'), null)
  byHand.unmount()
})

test('跨过零点：窗口重新获得焦点时按新日期重选主角；卸载后监听都摘掉', async () => {
  const pane = await open(backend({ tasks: [{ id: 1, title: '两天后的', dueDate: key(2) }], nextStep: '手填' }))
  assert.equal(pane.$('.next-hero').dataset.hero, 'next')
  const Real = Date
  const shifted = class extends Real { constructor(...a) { super(...(a.length ? a : [Real.now() + 86400000])) } }
  globalThis.Date = shifted
  try {
    window.dispatchEvent(new window.Event('focus'))
    await settle()
    assert.equal(pane.$('.next-hero').dataset.hero, 'task')
  } finally { globalThis.Date = Real }
  const vm = pane.vm()
  pane.unmount()
  const before = vm.now
  window.dispatchEvent(new window.Event('focus'))
  assert.equal(vm.now, before)
})

test('核心数据取不到：说出来并能重试，不把读失败的案子画成空项目', async () => {
  const world = backend({ files: [file(1)], fail: { files: (db) => db.log.filter((x) => x === 'files').length < 2 } })
  const pane = await open(world)
  assert.equal(pane.$('.next-drop'), null)
  assert.ok(pane.$('.awd-inline-error'))
  pane.$('.awd-inline-error').click()
  await settle()
  assert.equal(pane.$('.awd-inline-error'), null)
  assert.equal(pane.$('.next-hero').dataset.hero, 'file')
  pane.unmount()
})

test('换项目：展开的列表、撤销条不带过去，按新项目重新取', async () => {
  const world = backend({ tasks: Array.from({ length: 8 }, (_, i) => ({ id: i + 1, title: 'T' + i, dueDate: key(5 + i) })) })
  const pane = await open(world)
  pane.$('.next-complete').click()
  await settle()
  cool(pane); pane.$('.next-tasks .next-view-all').click()
  await settle()
  assert.equal(pane.$$('.next-task-row').length, 6)
  pane.state.projectId = 4
  await settle()
  assert.equal(pane.$('.next-undo'), null)
  assert.ok(pane.$$('.next-task-row').length <= 5)
  assert.ok(pane.app.calls.some((c) => c[0] === 'getProjectProfile' && c[1] === 4))
  pane.unmount()
})

test('左栏：只列已填字段，编辑状态五个字段全列；保存失败还原输入；动态上限 5 条', async () => {
  const world = backend({ profile: { client: '示范甲公司', counterparty: '示范乙公司' }, nextStep: '手填', versions: Array.from({ length: 6 }, (_, i) => ({ sha: 's' + i, note: 'V' + i, when: '2026-12-0' + (i + 1) })), fail: { save: true } })
  const app = loadApp({ api: world.api })
  const home = mount(app.load('components/project-home/ProjectHomePane.vue').default, { projectId: 3, canEdit: true, sharedMemberCount: 3 })
  await settle()
  assert.deepEqual(home.$$('.profile-field-label').map((x) => x.textContent), ['客户', '对方', '参与人'])
  assert.equal(home.$('.profile-lead'), null, '没填事项类型就没有那一行')
  assert.doesNotMatch(home.$('.profile-header').textContent, /手填|下一步|文件|后台任务/)
  assert.equal(home.$$('.activity-row').length, 5)
  home.$('.activity-more').click()
  assert.deepEqual(home.emitted, [['view-versions']])
  home.$('.profile-edit-btn').click()
  await settle()
  assert.equal(home.$$('.profile-field').length, 5)
  assert.doesNotMatch(home.text(), /未填写/)
  const header = home.vm().$refs.profileHeader
  header.startEdit('client'); header.draft = '新名字'; header.commitEdit(); header.leaveEdit()
  await settle()
  assert.equal(header.editing, true)
  assert.deepEqual([header.editingKey, header.draft], ['client', '新名字'])
  home.unmount()
})

test('主角是最近的文件：标题写文件名，按钮只写「打开」，列表不再重复它；没有任务就没有任务组，入口落到页脚', async () => {
  const pane = await open(backend({ files: [file(1), file(2), file(3)] }))
  assert.equal(pane.$('.next-hero-title').textContent.trim(), '证据3.docx')
  assert.equal(pane.$('.next-open').textContent.trim(), '打开')
  assert.equal(pane.$('.next-open').getAttribute('aria-label'), '打开 证据3.docx')
  assert.deepEqual(pane.$$('.next-file-row').map((r) => r.querySelector('.next-row-title').textContent), ['证据2.docx', '证据1.docx'])
  assert.equal(pane.text().split('证据3').length - 1, 1, '同一个文件名只出现一次')
  // 主角已经叫「最近的文件」，紧挨着的列表不再叫「最近文件」
  assert.equal(pane.$('.next-files .next-group-title').textContent.trim(), '其他文件')
  assert.equal(pane.$('.next-tasks'), null)
  assert.equal(pane.$('.next-footer'), null)
  pane.unmount()

  const one = await open(backend({ files: [file(1)] }))
  assert.equal(one.$('.next-files'), null)
  assert.deepEqual(one.$$('.next-footer .next-link').map((b) => b.textContent), ['新建文档'])
  one.$('.next-footer .next-new-doc').click()
  assert.equal(one.emitted[0][0], 'new-document')
  one.unmount()

  const readonly = await open(backend({ files: [file(1)] }), { canEdit: false })
  assert.equal(readonly.$('.next-footer'), null, '一个入口都不需要时整行不画')
  readonly.unmount()
})

test('有任务时「添加任务」只在组标题旁，不在页脚再放一个', async () => {
  const pane = await open(backend({ tasks: [{ id: 1, title: 'A', dueDate: key(0) }, { id: 2, title: 'B', dueDate: key(5) }], files: [file(1)] }))
  assert.equal(pane.$$('.next-add-task').length, 1)
  assert.ok(pane.$('.next-tasks .next-add-task'))
  assert.equal(pane.$('.next-open'), null)
  assert.equal(pane.$('.next-files .next-group-title').textContent.trim(), '最近文件')
  pane.unmount()
})

test('hideConversations：右侧正列着近期对话时主列不列、也不请求；放开后取一次并排在最后一组，前面的不动', async () => {
  const pane = await open(backend({ tasks: [{ id: 1, title: 'A', dueDate: key(0) }, { id: 2, title: 'B', dueDate: key(5) }], files: [file(1)], conversations: [{ conversationId: 'c', title: '咨询' }] }), { hideConversations: true })
  assert.equal(pane.$('.next-conversations'), null)
  assert.ok(!pane.app.names().includes('getProjectConversations'))
  const blocks = () => pane.$$('.next-column > *').map((el) => el.className.split(' ').at(-1))
  assert.deepEqual(blocks(), ['next-hero', 'next-tasks', 'next-files'])
  const kept = pane.$('.next-tasks')
  pane.state.hideConversations = false
  await settle()
  assert.deepEqual(blocks(), ['next-hero', 'next-tasks', 'next-files', 'next-conversations'])
  assert.equal(pane.$('.next-tasks'), kept, '前面几组原地不动')
  assert.equal(pane.app.names().filter((n) => n === 'getProjectConversations').length, 1)
  assert.equal(pane.app.names().filter((n) => n === 'getProjectFiles').length, 1)
  pane.state.hideConversations = true
  await settle()
  assert.equal(pane.$('.next-conversations'), null)
  pane.unmount()
})

test('RTL：标题外层随界面方向，内层才随自己的文字方向；文件名仍是 ltr', async () => {
  const pane = await open(backend({ tasks: [{ id: 1, title: 'A', dueDate: key(0) }, { id: 2, title: 'B', dueDate: key(5) }], files: [file(1)], conversations: [{ conversationId: 'c', title: '咨询' }] }))
  for (const s of ['.next-hero-title', '.next-task-row .next-row-title', '.next-file-row .next-row-title', '.next-conversation-row .next-row-title']) {
    const el = pane.$(s)
    assert.ok(!el.hasAttribute('dir'), s + ' 自己不定方向')
    assert.equal(el.children.length, 1)
    assert.equal(el.children[0].getAttribute('dir'), s.includes('file') ? 'ltr' : 'auto')
  }
  pane.unmount()
})

test('左栏动态：对话清单只在有没了结的 AI 任务要配名字时才取', async () => {
  const run = (status) => [{ conversationId: 'c', status, updatedAt: '2026-12-20T09:00:00' }]
  const quiet = await feed({ app: loadApp({ api: backend({ runs: run('FINISHED'), conversations: [{ conversationId: 'c', title: '咨询' }] }).api }) })
  assert.equal(quiet.$('.activity-feed'), null)
  quiet.unmount()
  const app = loadApp({ api: backend({ runs: run('RUNNING'), conversations: [{ conversationId: 'c', title: '咨询' }] }).api })
  const live = await feed({ app })
  assert.match(live.text(), /咨询/)
  live.$('.activity-body.is-link').click()
  assert.deepEqual(live.emitted, [['open-conversation', 'c']])
  live.unmount()
})

test('左栏编辑：顺序与平时一致、退出叫「收起」；下一步是占满一行的多行输入，回车保存，输入法与 Shift+回车不提交', async () => {
  const world = backend({ profile: { client: '甲', counterparty: '乙', matterType: 'x', openedAt: '2026-12-22' } })
  const app = loadApp({ api: world.api })
  const home = mount(app.load('components/project-home/ProjectHomePane.vue').default, { projectId: 3, canEdit: true })
  await settle()
  assert.equal(home.$('.profile-edit-btn').textContent, '编辑案件信息', '只差下一步，不算没填全')
  assert.equal(home.$('.profile-header').firstElementChild.className.trim(), 'profile-lead', '事项类型在最上面')
  assert.equal(home.$('.profile-lead').textContent, 'x')
  assert.deepEqual(home.$$('.profile-field-label').map((v) => v.textContent), ['客户', '对方', '立项时间'], '下面不再重复')
  home.$('.profile-edit-btn').click()
  await settle()
  assert.deepEqual(home.$$('.profile-field-label').map((x) => x.textContent), ['客户', '对方', '事项类型', '立项时间', '下一步'])
  assert.equal(home.$('.profile-done-btn').textContent, '收起')
  assert.equal(home.$('.profile-field-input'), null, '案件信息都填了，不替用户点开下一步')
  home.$('.profile-field.is-wide .is-editable').click()
  await settle()
  const box = home.$('textarea.profile-field-input')
  assert.equal(document.activeElement, box)
  assert.ok(box.placeholder.length > 0)
  const press = (over) => box.dispatchEvent(new window.KeyboardEvent('keydown', { key: 'Enter', bubbles: true, cancelable: true, ...over }))
  box.value = '联系法院'
  box.dispatchEvent(new window.Event('input'))
  press({ isComposing: true }); press({ shiftKey: true })
  await settle()
  assert.equal(world.db.fields.nextStep, '')
  press({})
  await settle()
  assert.equal(world.db.fields.nextStep, '联系法院')
  home.unmount()
})

test('版式约束（样式源码）：标签列自适应、撤销条留白、长文件名按钮封顶、焦点框在行内、投放区高亮、空态高度', () => {
  const css = (f) => readFileSync(new URL('../../src/components/project-home/' + f, import.meta.url), 'utf8')
  const next = css('project-next-pane.scss'), profile = css('ProfileHeader.vue')
  assert.match(profile, /grid-template-columns: fit-content\(45%\) minmax\(0, 1fr\);\s*column-gap: var\(--awd-space-3\)/)
  assert.match(profile, /grid-template-columns: subgrid/)
  assert.match(profile, /\.profile-field-label \{\s*overflow-wrap: anywhere/)
  assert.match(next, /\.next-column > \.next-undo \{\s*margin-top: var\(--awd-space-3\)/)
  assert.doesNotMatch(next, /\.next-undo \+ \*/, '下一组保持自己的组间距')
  assert.match(next, /\.next-open \{\s*max-width: 65%/)
  assert.match(next, /\.next-row::before \{[\s\S]*?inset: 0 calc\(-1 \* var\(--awd-space-2\)\);[\s\S]*?border-radius: var\(--awd-radius-sm\)/)
  assert.match(next, /\.next-row:has\(> \.next-row-main:focus-visible\)::before \{\s*inset-block: 3px;\s*outline: var\(--awd-focus-width\) solid var\(--awd-accent-text\);\s*\}/, '整行圆角框，圈和图标都在里面')
  assert.doesNotMatch(next, /outline-offset: -/, '负偏移会把圆角减成直角')
  assert.match(next, /\.next-hero-peers \{[\s\S]*?text-decoration: underline;[\s\S]*?&:focus-visible \{ text-decoration-color: currentColor/)
  assert.match(next, /\.is-today,\s*\.next-row-when\.is-today \{\s*color: var\(--awd-warning-text\)/)
  assert.match(profile, /\.is-multiline \{[\s\S]*?resize: none/)
  assert.match(profile, /\.is-multiline:focus \{\s*outline: var\(--awd-focus-width\) solid var\(--awd-accent-text\)/)
  const app = readFileSync(new URL('../../src/App.vue', import.meta.url), 'utf8')
  for (const token of ['--awd-warning-text', '--awd-danger-text']) assert.equal(app.split(token + ':').length - 1, 2, token + ' 亮暗各一份')
  assert.match(next, /min-height: 320px;\s*min-height: clamp\(240px, 45cqh, 400px\)/)
  assert.match(next, /&\.is-active \{\s*border-color: var\(--awd-accent\);\s*border-style: solid;\s*background: var\(--awd-accent-soft\)/)
  assert.doesNotMatch(next, /text-align: left|(?:margin|padding)-(?:left|right)|[^-]left:|[^-]right:/, '横向一律用逻辑属性')
})

test('20 种语言都有「打开」「收起」与全部项目的当日摘要；旧键已删', async () => {
  const { readdirSync } = await import('node:fs')
  const dir = new URL('../../src/locales/', import.meta.url)
  const locales = readdirSync(dir).filter((d) => /^[a-z]{2}-[A-Z]{2}$/.test(d))
  assert.equal(locales.length, 20)
  for (const loc of locales) {
    const p = (await import(new URL(loc + '/projects.js', dir).href)).default
    assert.ok(p.next.showLess && p.next.tasksTitle !== p.next.tasksTitlePlain, loc)
    for (const gone of ['addNextStep', 'viewAllWithNext']) assert.ok(!(gone in p.next), loc + ' ' + gone)
    assert.ok(p.next.openShort && !p.next.openShort.includes('{'), loc)
    assert.ok(p.next.collapseEditing && !('finishEditing' in p.next), loc)
    assert.notEqual(p.next.collapseEditing, p.next.complete, loc + ' 与「完成」同屏不同词')
    for (const k of ['todayAndOverdue', 'todayOnly', 'overdueOnly']) assert.ok(p.dailyDigest[k], loc + ' ' + k)
    assert.match(p.dailyDigest.todayAndOverdue, /\{count\}[\s\S]*\{overdue\}/)
  }
})

test('左栏动态：本机就能确定是律师时，版本时间线与档案在挂载同一拍最先发出，不等文件树、统计、任务；它一回来就画', async () => {
  const never = () => new Promise(() => {})
  const versions = [{ sha: 'a', note: '初始版本', when: '2026-12-20T09:00:00' }]
  let reply
  const app = loadApp({ api: {
    getProjectProfile: never, getProjectOverviewStats: never, getProjectFiles: never, getProjectTasks: never, getProjectConversations: never,
    getVersionTimeline: () => new Promise((r) => { reply = () => r({ data: { versions } }) }),
  } })
  const home = mount(app.load('components/project-home/ProjectHomePane.vue').default, { projectId: 3, canEdit: true, isClient: false, accessReady: true })
  assert.deepEqual(app.names().slice(0, 2), ['getProjectProfile', 'getVersionTimeline'], '挂载那一刻就已经发出，前面没有别的请求')
  reply()
  await settle()
  assert.equal(home.$('.activity-row').textContent, '初始版本2026-12-20T09:00:00', '其余请求都没回来，动态已经在了')
  home.unmount()
})

test('左栏动态：身份未知时不发版本请求、不画动态，确认是律师后才有；重查期间不闪', async () => {
  const world = backend({ versions: [{ sha: 'a', note: 'V', when: '2026-12-01T09:00:00' }], runs: [{ conversationId: 'c', status: 'ERROR', updatedAt: '2026-12-22T09:00:00' }], tasks: [{ id: 1, title: '回函', dueDate: key(0), status: 'DONE', updatedAt: '2026-12-21T09:00:00' }] })
  const app = loadApp({ api: world.api })
  await app.load('utils/taskStore.js').loadProjectTasks(3)
  const home = mount(app.load('components/project-home/ProjectHomePane.vue').default, { projectId: 3, accessReady: false })
  await settle()
  assert.equal(home.$('.activity-feed'), null)
  assert.deepEqual(app.names(), ['getProjectTasks', 'getProjectProfile'], '左栏只取了案件信息')
  home.state.accessReady = true
  await settle()
  assert.deepEqual(home.$$('.activity-title').map((x) => x.textContent.slice(0, 4)), ['AI 任', '完成了：', 'V'])
  home.state.accessReady = false
  await settle()
  assert.equal(home.$$('.activity-row').length, 3, '身份重查期间不闪')
  home.unmount()
})

test('添加 / 新建 / 补充类文字按钮带加号，编辑带铅笔，「查看全部」不带；图标在文字起始侧', async () => {
  const { ICONS } = loadApp().load('config/icons.js')
  const glyph = (el) => { const svg = el.querySelector('svg.link-glyph'); return svg && el.firstElementChild === svg ? [...svg.querySelectorAll('path')].map((p) => p.getAttribute('d')).join() : '' }
  const plus = ICONS.plus.join(), pencil = ICONS.pencil.join()
  const pane = await open(backend({ tasks: Array.from({ length: 8 }, (_, i) => ({ id: i + 1, title: 'T' + i, dueDate: key(5 + i) })), files: [1, 2, 3, 4, 5, 6].map((n) => file(n)) }))
  assert.equal(glyph(pane.$('.next-add-task')), plus)
  assert.equal(glyph(pane.$('.next-new-doc')), plus)
  for (const b of pane.$$('.next-view-all')) assert.equal(b.querySelector('svg'), null)
  pane.unmount()
  const only = await open(backend({ files: [file(1)] }))
  for (const s of ['.next-hero .next-add-task', '.next-footer .next-new-doc']) assert.equal(glyph(only.$(s)), plus, s)
  only.unmount()
  for (const [profile, want] of [[{ client: '甲' }, plus], [{ client: '甲', counterparty: '乙', matterType: 'x', openedAt: 'y' }, pencil]]) {
    const home = await feed({ app: loadApp({ api: backend({ profile }).api }) })
    assert.equal(glyph(home.$('.profile-edit-btn')), want)
    home.unmount()
  }
  assert.match(readFileSync(new URL('../../src/components/project-home/LinkGlyph.vue', import.meta.url), 'utf8'), /width: 12px;\s*height: 12px/)
})

test('文件名按实际宽度省略中间：只在 ResizeObserver 回调里读尺寸；放得下的不量字宽；改名时不强制布局', async (ctx) => {
  const observers = []
  let canvases = 0, fonts = 0, full = 0
  globalThis.ResizeObserver = class { constructor(fn) { this.fn = fn; observers.push(this) } observe() {} disconnect() { this.off = true } }
  const proto = window.HTMLElement.prototype
  const getContext = window.HTMLCanvasElement.prototype.getContext, realStyle = globalThis.getComputedStyle
  let box = 0, reads = 0
  Object.defineProperty(proto, 'scrollWidth', { configurable: true, get() { reads++; return Math.max(full, box) } })
  Object.defineProperty(proto, 'clientWidth', { configurable: true, get() { reads++; return box } })
  window.HTMLCanvasElement.prototype.getContext = () => { canvases++; return { measureText: (t) => ({ width: t.length * 10 }) } }
  globalThis.getComputedStyle = (...a) => { fonts++; return realStyle(...a) }
  ctx.after(() => { delete globalThis.ResizeObserver; window.HTMLCanvasElement.prototype.getContext = getContext; globalThis.getComputedStyle = realStyle; delete proto.scrollWidth; delete proto.clientWidth })
  const resize = async (width, name) => { box = width; full = name.length * 10; observers[0].fn([{ contentRect: { width } }]); await settle() }
  const name = '设备到货验收记录与逐项缺陷清单终稿.docx'
  const el = mount(loadApp().load('components/project-home/FileNameText.vue').default, { name })
  assert.equal(el.text(), name)
  assert.deepEqual([reads, fonts, canvases], [0, 0, 0], '首帧不读布局')
  await resize(900, name)
  assert.equal(el.text(), name)
  assert.deepEqual([fonts, canvases], [0, 0], '放得下：不取字体，不建画布')
  await resize(160, name)
  assert.equal(el.text(), '设备到货验…清单终稿.docx')
  assert.equal(el.$('.file-name-text').dataset.name, name)
  const before = [reads, fonts]
  el.state.name = '另一份很长很长很长很长的文件名字.docx'
  await settle()
  assert.match(el.text(), /^另一份.*….*\.docx$/)
  assert.deepEqual([reads, fonts], before, '改名时布局是脏的，不去读它')
  await resize(900, el.state.name)
  assert.equal(el.text(), '另一份很长很长很长很长的文件名字.docx')
  el.unmount()
  assert.ok(observers[0].off)
})

test('「标为完成」：各语言都是动作说法，不再是一个光秃秃的「完成」', async () => {
  const want = { 'zh-CN': '标为完成', 'zh-TW': '標為完成', 'en-US': 'Mark done', 'ko-KR': '완료로 표시', 'th-TH': 'ทำเครื่องหมายว่าเสร็จ', 'ru-RU': 'Отметить выполненным', 'ar-SA': 'وضع علامة منجز', 'vi-VN': 'Đánh dấu xong', 'el-GR': 'Σήμανση ως ολοκληρωμένη' }
  for (const [loc, text] of Object.entries(want)) assert.equal((await import(`../../src/locales/${loc}/projects.js`)).default.next.complete, text)
})

test('完成手填的下一步之前别人刚改过：什么都不做，主角换成新的那一句，换成一句话', async () => {
  const world = backend({ nextStep: '旧的' })
  const pane = await open(world)
  world.db.fields.nextStep = '同事刚写的'
  pane.$('.next-complete').click()
  await settle()
  assert.deepEqual([world.db.fields.nextStep, world.db.tasks.length], ['同事刚写的', 0])
  assert.equal(pane.$('.next-hero-title').textContent.trim(), '同事刚写的')
  assert.equal(pane.$('.next-undo').textContent.trim(), '下一步已被更新，没有标为完成')
  assert.equal(pane.$('.next-undo-btn'), null)
  pane.unmount()
})

test('撤销还没返回时点不了下一件的完成；迟到的收尾不清掉别人的撤销条', async () => {
  const world = backend({ tasks: [{ id: 1, title: 'A', dueDate: key(0) }, { id: 2, title: 'B', dueDate: key(1) }] })
  const update = world.api.updateTask
  let release
  world.api.updateTask = async (id, patch) => { if (patch.status === 'OPEN') await new Promise((r) => { release = r }); return update(id, patch) }
  const pane = await open(world)
  pane.$('.next-complete').click()
  await settle()
  clickUndo(pane)
  await settle()
  cool(pane)
  pane.$('.next-complete').click()
  await settle()
  assert.equal(world.db.tasks[1].status, 'OPEN', '撤销在途：这一下不算')
  // 就算那一条在途中被换掉，收尾也只认自己的
  const later = { seq: 99, kind: 'task', taskId: 2, title: 'B', text: '', blocked: '' }
  pane.vm().undoBar = later
  release()
  await settle()
  assert.match(pane.$('.next-undo').textContent, /已完成“B”/)
  pane.unmount()
})

test('键盘勾选列表里的一行：离场动画期间那行还在 DOM，焦点也已经到「撤销」；鼠标点的不抢焦点', async () => {
  const world = () => backend({ tasks: [{ id: 1, title: 'A', dueDate: key(0) }, { id: 2, title: 'B', dueDate: key(1) }, { id: 3, title: 'C', dueDate: key(2) }] })
  const pane = await open(world())
  const check = pane.$('[data-row-key="task-2"] .next-check')
  check.focus()
  check.dispatchEvent(new window.MouseEvent('click', { bubbles: true, detail: 0 }))
  await Vue.nextTick(); await Vue.nextTick()
  assert.ok(check.isConnected, '离场动画还没完')
  assert.equal(document.activeElement, pane.$('.next-undo-btn'))
  pane.unmount()
  const mouse = await open(world())
  const box = mouse.$('[data-row-key="task-2"] .next-check')
  box.focus()
  box.dispatchEvent(new window.MouseEvent('click', { bubbles: true, detail: 1 }))
  await settle()
  assert.notEqual(document.activeElement, mouse.$('.next-undo-btn'), '否则撤销条会一直等着')
  mouse.unmount()
})

test('焦点在「撤销」上时 6 秒不走，移开才走；点完撤销焦点回到原来那一行的主体', async (ctx) => {
  const pane = await open(backend({ tasks: [{ id: 1, title: 'A', dueDate: key(0) }, { id: 2, title: 'B', dueDate: key(1) }] }))
  ctx.mock.timers.enable({ apis: ['setTimeout'] })
  pane.$('[data-row-key="task-2"] .next-check').focus()
  pane.$('[data-row-key="task-2"] .next-check').click()
  await settle()
  assert.equal(document.activeElement, pane.$('.next-undo-btn'))
  ctx.mock.timers.tick(20000)
  await settle()
  assert.ok(pane.$('.next-undo'))
  pane.$('.next-undo').dispatchEvent(new window.Event('mouseenter'))
  pane.$('.next-undo').dispatchEvent(new window.Event('mouseleave'))
  ctx.mock.timers.tick(20000)
  await settle()
  assert.ok(pane.$('.next-undo'), '指针离开了但焦点还在')
  clickUndo(pane)
  await settle()
  assert.equal(pane.$('.next-undo'), null)
  assert.equal(document.activeElement, pane.$('[data-row-key="task-2"] .next-row-main'))
  cool(pane)
  pane.$('[data-row-key="task-2"] .next-check').focus()
  pane.$('[data-row-key="task-2"] .next-check').click()
  await settle()
  document.activeElement.blur()
  ctx.mock.timers.tick(6000)
  await settle()
  assert.equal(pane.$('.next-undo'), null)
  assert.equal(document.activeElement, document.body, '焦点不在撤销条里就不去动它')
  ctx.mock.timers.reset()
  pane.unmount()
})

test('导入进行中再拖入：标记还在（App.vue 不会当成「打开为项目」），不高亮、不导入', async () => {
  const pane = await open(backend(), { importing: true })
  assert.ok(pane.$('[data-awd-file-drop]'))
  const over = drag(pane, 'dragover', { types: ['Files'] })
  await settle()
  assert.ok(over.defaultPrevented)
  assert.equal(pane.vm().dropActive, false)
  const drop = drag(pane, 'drop', { types: ['Files'], files: [new window.File(['x'], '目录')], items: [] })
  assert.ok(drop.defaultPrevented)
  assert.deepEqual(pane.emitted, [])
  pane.unmount()
  // 第一批已经落进来、投放区收走了，但导入还没完：标记仍在
  const half = await open(backend({ files: [file(1)] }), { importing: true })
  assert.ok(half.$('[data-awd-file-drop]'))
  assert.ok(half.$('.project-next-pane.is-dropping'), '没有投放区可亮：导入没完，整列亮着')
  half.state.importing = false
  await settle()
  assert.ok(half.$('[data-awd-file-drop]'), '有文件之后整列照样接')
  assert.equal(half.$('.project-next-pane.is-dropping'), null)
  half.unmount()
})

test('案子里已有文件：平时看不出投放区；拖着文件进来整列高亮，松手走与空项目同一个事件', async () => {
  const pane = await open(backend({ files: [file(1)], nextStep: '手填的' }))
  const lit = () => !!pane.$('.project-next-pane.is-dropping')
  assert.equal(pane.$('.next-drop'), null)
  assert.equal(lit(), false)
  const over = drag(pane, 'dragover', { types: ['Files'] })
  await settle()
  assert.ok(over.defaultPrevented)
  assert.ok(lit())
  assert.equal(pane.$('.next-drop'), null, '不冒出投放区，内容不跳')
  drag(pane, 'dragleave', { types: ['Files'] }); await settle()
  assert.equal(lit(), false)
  drag(pane, 'dragover', { types: ['Files'] })
  const f = new window.File(['x'], '证据1.docx')
  assert.ok(drag(pane, 'drop', { types: ['Files'], files: [f], items: [] }).defaultPrevented)
  await settle()
  assert.equal(lit(), false)
  assert.deepEqual(pane.emitted, [['import-files', [f]]])
})

test('拖着文件在主列里的子元素之间移动不熄灭，真正离开才熄灭', async () => {
  const pane = await open(backend({ files: [file(1)], nextStep: '手填的' }))
  const lit = () => !!pane.$('.project-next-pane.is-dropping')
  const leave = async (to) => {
    const e = new window.Event('dragleave', { bubbles: true, cancelable: true })
    Object.defineProperties(e, { dataTransfer: { value: { types: ['Files'] } }, relatedTarget: { value: to } })
    pane.$('.next-hero').dispatchEvent(e); await settle()
  }
  drag(pane, 'dragover', { types: ['Files'] }); await settle()
  await leave(pane.$('.next-file-row')); assert.equal(lit(), true)
  await leave(document.body); assert.equal(lit(), false)
  drag(pane, 'dragover', { types: ['Files'] }); await settle()
  await leave(null); assert.equal(lit(), false, '拖出窗口')
})

test('拖的不是文件（标签页、文字、网页链接、应用内的文件行）：不高亮、不导入', async () => {
  const pane = await open(backend({ files: [file(1)] }))
  const refuse = async (dt, name) => {
    const over = drag(pane, 'dragover', dt); await settle()
    assert.equal(over.defaultPrevented, false, name)
    assert.equal(pane.$('.project-next-pane.is-dropping'), null, name)
    drag(pane, 'drop', { files: [], items: [], ...dt })
  }
  await refuse({ types: ['application/json', 'text/plain'] }, '标签页')
  await refuse({ types: ['text/plain', 'text/html'] }, '文字')
  await refuse({ types: ['text/uri-list', 'text/plain'] }, '网页链接')
  const empty = await open(backend())
  assert.ok(empty.$('.next-drop'))
  assert.equal(drag(empty, 'dragover', { types: ['text/uri-list', 'text/plain'] }).defaultPrevented, false)
  await settle()
  assert.equal(empty.$('.is-active, .is-dropping'), null, '空项目露着投放区时，拖链接也不亮')
  empty.unmount()
  document.__checkbaDraggedFile = { id: 1 }
  try { await refuse({ types: ['Files'] }, '应用内拖着的文件') } finally { document.__checkbaDraggedFile = null }
  assert.deepEqual(pane.emitted, [])
  // 只读的人、客户：照旧什么都不收
  for (const props of [{ canEdit: false }, { canEdit: false, isClient: true }]) {
    const other = await open(backend({ files: [file(1)] }), props)
    assert.equal(other.$('[data-awd-file-drop]'), null)
    assert.equal(drag(other, 'dragover', { types: ['Files'] }).defaultPrevented, false)
    drag(other, 'drop', { types: ['Files'], files: [new window.File(['x'], 'a.pdf')], items: [] })
    assert.deepEqual(other.emitted, [])
  }
})

test('下一步存了两行：主角与左栏编辑列表都照两行显示，太长再省略；左栏焦点框不压上面的标签', async () => {
  const two = '联系法院书记员\n确认开庭日期'
  const pane = await open(backend({ files: [file(1)], nextStep: two }))
  assert.equal(pane.$('.next-hero-title .next-hero-title-text').textContent, two)
  const home = await feed(pane)
  home.$('.profile-edit-btn').click(); await settle()
  const row = home.$('[data-field="nextStep"]')
  assert.equal(row.querySelector('.profile-next-text')?.textContent, two)
  assert.equal(row.title, two, '省略了的话，全文在提示里')
  assert.equal(row.querySelector('.profile-next-text').dir, 'auto')
  // 样式源码检查（不是真排版）
  const css = (f) => readFileSync(new URL('../../src/components/project-home/' + f, import.meta.url), 'utf8')
  const rule = (text, selector) => text.slice(text.indexOf('\n' + selector + ' {'), text.indexOf('\n}', text.indexOf('\n' + selector + ' {')))
  assert.match(rule(css('project-next-pane.scss'), '.next-hero-title-text'), /-webkit-line-clamp: 3;[\s\S]*white-space: pre-line/)
  assert.match(rule(css('ProfileHeader.vue'), '.profile-next-text'), /overflow: hidden;[\s\S]*-webkit-line-clamp: 6;[\s\S]*white-space: pre-line/)
  assert.match(rule(css('ProfileHeader.vue'), '.profile-field.is-wide'), /row-gap: var\(--awd-space-1\)/)
  const app = readFileSync(new URL('../../src/App.vue', import.meta.url), 'utf8')
  const px = (name) => Number(app.match(new RegExp(name + ': (\\d+)px'))[1])
  assert.ok(px('--awd-space-1') >= px('--awd-focus-width') + px('--awd-focus-offset'), '间距装得下整个焦点框')
})

test('窗口一直开着过了零点：到点自己按新日期重选主角', async (ctx) => {
  const d = new Date(); d.setHours(23, 59, 0, 0)
  ctx.mock.timers.enable({ apis: ['setTimeout', 'Date'], now: d.getTime() })
  const pane = await open(backend({ tasks: [{ id: 1, title: '两天后的', dueDate: key(2) }], nextStep: '手填' }))
  assert.equal(pane.$('.next-hero').dataset.hero, 'next')
  ctx.mock.timers.tick(120000)
  await settle()
  assert.equal(pane.$('.next-hero').dataset.hero, 'task')
  pane.unmount()
  ctx.mock.timers.reset()
})

test('页面从后台回到前台（visibilitychange）按新日期重算；AI 或别处改了任务就重取', async (ctx) => {
  const world = backend({ tasks: [{ id: 1, title: '两天后的', dueDate: key(2) }], nextStep: '手填' })
  const pane = await open(world)
  world.db.tasks.push({ id: 2, projectId: 3, title: 'AI 新加的', dueDate: key(0), status: 'OPEN' })
  pane.app.load('utils/taskStore.js').noteTasksChangedElsewhere()
  await settle()
  assert.equal(pane.$('.next-hero-title').textContent.trim(), 'AI 新加的')
  const before = pane.vm().now
  ctx.mock.timers.enable({ apis: ['Date'], now: Date.now() + 86400000 })
  document.dispatchEvent(new window.Event('visibilitychange'))
  assert.notEqual(pane.vm().now, before)
  ctx.mock.timers.reset()
  pane.unmount()
})

test('客户身份重查成员期间：左栏不闪出动态，也从不请求版本记录', async () => {
  const world = backend({ versions: [{ sha: 'a', note: '内部版本', when: '2026-12-01T09:00:00' }] })
  const app = loadApp({ api: world.api })
  const home = mount(app.load('components/project-home/ProjectHomePane.vue').default, { projectId: 3, accessReady: false, canEdit: false, isClient: false })
  await settle()
  home.state.accessReady = true; home.state.isClient = true
  await settle()
  // 重查：宿主短暂回到「未知」
  Object.assign(home.state, { accessReady: false, isClient: false })
  home.vm().refresh()
  await settle()
  assert.equal(home.$('.activity-feed'), null)
  assert.ok(!app.names().includes('getVersionTimeline'))
  home.unmount()
})

test('20 种语言都有「下一步已被更新，没有标为完成」，且与撤销那句不同', async () => {
  const { readdirSync } = await import('node:fs')
  const dir = new URL('../../src/locales/', import.meta.url)
  for (const loc of readdirSync(dir).filter((d) => /^[a-z]{2}-[A-Z]{2}$/.test(d))) {
    const { next } = (await import(new URL(loc + '/projects.js', dir).href)).default
    assert.ok(next.completeBlocked && next.completeBlocked !== next.undoBlocked, loc)
  }
})

/** 列表请求可以逐个放行的后端：发出那一刻就拍下快照，和真服务端一样 */
function slowLists(world) {
  const waits = []
  let slow = false
  world.api.getProjectTasks = () => {
    const tasks = world.db.tasks.map((t) => ({ ...t }))
    return slow ? new Promise((resolve, reject) => waits.push({ go: () => resolve({ data: { tasks } }), fail: () => reject(new Error('net')) })) : Promise.resolve({ data: { tasks } })
  }
  return { waits, slow: () => { slow = true } }
}
const TWO = () => [{ id: 1, title: 'A', dueDate: key(0) }, { id: 2, title: 'B', dueDate: key(1) }]
const heroOf = (pane) => pane.$('.next-hero-title')?.textContent.trim()

test('重取在途时点完成：写之前的旧响应回来，主角不回跳；写后只再取一次，回来即以服务端为准', async () => {
  const world = backend({ tasks: TWO() })
  const lists = slowLists(world)
  const pane = await open(world)
  lists.slow()
  pane.vm().refresh()
  pane.$('.next-complete').click()
  await settle()
  assert.equal(world.db.tasks[0].status, 'DONE')
  lists.waits[0].go()
  await settle()
  assert.equal(pane.app.load('utils/taskStore.js').taskStore.byProject['3'].list[0].status, 'OPEN', '缓存确实被旧响应盖回去了')
  assert.equal(heroOf(pane), 'B')
  assert.equal(lists.waits.length, 2, '写后再取一次')
  assert.deepEqual(Object.keys(pane.vm().written), ['1'])
  lists.waits[1].go()
  await settle()
  assert.equal(heroOf(pane), 'B')
  assert.deepEqual(pane.vm().written, {})
  assert.equal(lists.waits.length, 2, '只一次')
  // 屏蔽清掉了：别处又打开它，下一次刷新照常当主角
  world.db.tasks[0].status = 'OPEN'
  pane.vm().refresh()
  lists.waits[2].go()
  await settle()
  assert.equal(heroOf(pane), 'A')
  pane.unmount()
})

test('重取在途时撤销：旧响应还说它已完成，主角也不跳走；写后重取回来状态正确', async () => {
  const world = backend({ tasks: TWO() })
  const lists = slowLists(world)
  const pane = await open(world)
  pane.$('.next-complete').click()
  await settle()
  lists.slow()
  pane.vm().refresh()
  clickUndo(pane)
  await settle()
  lists.waits[0].go()
  await settle()
  assert.equal(heroOf(pane), 'A')
  lists.waits[1].go()
  await settle()
  assert.equal(heroOf(pane), 'A')
  assert.deepEqual(pane.vm().written, {})
  pane.unmount()
})

test('重取在途时完成手填的下一步、随后撤销：旧响应里那条任务不冒出来', async () => {
  const world = backend({ nextStep: '联系法院', tasks: [{ id: 2, title: 'B', dueDate: key(9) }] })
  const lists = slowLists(world)
  const pane = await open(world)
  lists.slow(); pane.vm().refresh()
  pane.$('.next-complete').click()
  await settle()
  assert.equal(heroOf(pane), 'B')
  clickUndo(pane)
  await settle()
  for (let i = 0; i < lists.waits.length; i++) { lists.waits[i].go(); await settle() }
  assert.deepEqual(world.db.tasks.map((t) => t.id), [2])
  assert.equal(heroOf(pane), '联系法院')
  assert.deepEqual(pane.$$('.next-task-row').map((r) => r.dataset.rowKey), ['task-2'])
  pane.unmount()
})

test('写后那次重取失败：仍不回跳，下一次读取一定重新问服务端', async () => {
  const world = backend({ tasks: TWO() })
  const lists = slowLists(world)
  const pane = await open(world)
  lists.slow()
  pane.vm().refresh()
  pane.$('.next-complete').click()
  await settle()
  lists.waits[0].go()
  await settle()
  const warn = console.warn; console.warn = () => {}
  lists.waits[1].fail()
  await settle()
  console.warn = warn
  assert.equal(heroOf(pane), 'B')
  pane.vm().loadTasks()
  lists.waits[2].go()
  await settle()
  assert.equal(heroOf(pane), 'B')
  assert.deepEqual(pane.vm().written, {})
  pane.unmount()
})

const hidden = (pane) => pane.$('.project-next-pane').style.display === 'none'
/** 每一份数据都手动放行 */
function gated(world, names) {
  const gate = {}
  for (const name of names) {
    const real = world.api[name]
    world.api[name] = (...a) => new Promise((resolve, reject) => { gate[name] = () => Promise.resolve(real(...a)).then(resolve, reject) })
  }
  return gate
}

test('数据没到之前主列不露面，也不画投放区；空项目要等文件确认', async () => {
  const world = backend()
  const gate = gated(world, ['getProjectTasks', 'getProjectProfile', 'getProjectFiles'])
  const pane = await open(world)
  const blank = () => { assert.ok(hidden(pane)); assert.equal(pane.text(), ''); assert.equal(pane.$('.next-drop'), null) }
  blank()
  gate.getProjectTasks(); await settle(); blank()
  gate.getProjectProfile(); await settle(); blank()
  gate.getProjectFiles(); await settle()
  assert.ok(!hidden(pane))
  assert.ok(pane.$('.next-drop'))
  pane.unmount()
})

for (const [what, tasks, nextStep, hero] of [['到点的任务', [{ id: 1, title: 'A', dueDate: key(0) }, { id: 2, title: 'B', dueDate: key(9) }], '', 'task'], ['以后的任务', [{ id: 1, title: 'A', dueDate: key(8) }, { id: 2, title: 'B', dueDate: key(9) }], '', 'task'], ['手填的下一步', [{ id: 2, title: 'B', dueDate: key(9) }], '手填', 'next']]) {
  test(`主角是${what}：主角和任务列表一起出现，不等文件；文件、对话、页脚后到，只加在下面，上面原地不动`, async () => {
    const world = backend({ tasks, nextStep, files: [file(1)], conversations: [{ conversationId: 'c', title: '咨询' }] })
    const gate = gated(world, ['getProjectTasks', 'getProjectProfile', 'getProjectFiles', 'getProjectConversations'])
    const pane = await open(world)
    const blocks = () => pane.$$('.next-column > *').map((el) => el.className.split(' ').at(-1))
    gate.getProjectTasks(); await settle()
    assert.ok(hidden(pane), '只有任务：手填的下一步还不知道，不先画半列')
    gate.getProjectConversations(); gate.getProjectProfile(); await settle()
    assert.ok(!hidden(pane))
    assert.equal(pane.$('.next-hero').dataset.hero, hero)
    assert.deepEqual(blocks(), ['next-hero', 'next-tasks'], '对话先到也不抢文件的位置，不闪投放行和页脚')
    const kept = [pane.$('.next-hero'), pane.$('.next-tasks')], html = kept.map((el) => el.outerHTML)
    gate.getProjectFiles(); await settle()
    assert.deepEqual(blocks(), ['next-hero', 'next-tasks', 'next-files', 'next-conversations'])
    assert.deepEqual([pane.$('.next-hero'), pane.$('.next-tasks')], kept)
    assert.deepEqual(kept.map((el) => el.outerHTML), html)
    pane.unmount()
  })
}

test('轮到最近的文件、或只有别人的任务：等文件到了再一起画，不先画成没有主角', async () => {
  for (const tasks of [[], [{ id: 1, title: '别人的', dueDate: key(0), assigneeId: 9 }]]) {
    const world = backend({ tasks, files: [file(1), file(2)] })
    const gate = gated(world, ['getProjectFiles'])
    const pane = await open(world)
    assert.ok(hidden(pane)); assert.equal(pane.text(), '')
    gate.getProjectFiles(); await settle()
    assert.equal(pane.$('.next-hero').dataset.hero, 'file')
    pane.unmount()
  }
})

test('页脚等对话到了再画，不先出来再被推下去', async () => {
  const world = backend({ tasks: [{ id: 1, title: 'A', dueDate: key(3) }], conversations: [{ conversationId: 'c', title: '咨询' }] })
  const gate = gated(world, ['getProjectConversations'])
  const pane = await open(world)
  assert.ok(pane.$('.next-drop.is-strip'))
  assert.equal(pane.$('.next-footer'), null)
  gate.getProjectConversations(); await settle()
  assert.ok(pane.$('.next-footer'))
  pane.unmount()
})

test('回到同一个项目：缓存里有数据，挂载的那一刻（不等任何一拍）就是完整的一列，主角不淡入；换掉主角时才淡入', async () => {
  const world = backend({ tasks: TWO(), files: [file(1)], conversations: [{ conversationId: 'c', title: '咨询' }] })
  const first = await open(world)
  const text = first.text()
  first.unmount()
  const again = mount(first.app.load('components/project-home/ProjectNextPane.vue').default, lawyer)
  assert.ok(!hidden(again))
  assert.equal(heroOf(again), 'A')
  assert.equal(again.text(), text)
  assert.ok(!again.$('.next-hero-text').classList.contains('is-swapped'))
  const cold = await open(backend({ tasks: TWO() }))
  assert.ok(!cold.$('.next-hero-text').classList.contains('is-swapped'), '冷开第一次出现也不淡入')
  cold.unmount()
  await settle()
  again.$('.next-complete').click()
  await settle()
  assert.ok(again.$('.next-hero-text').classList.contains('is-swapped'))
  // 换到别的项目再换回来：组件不重建，也当场就有
  again.state.projectId = 4
  await settle()
  again.state.projectId = 3
  await Vue.nextTick()
  assert.ok(!hidden(again))
  assert.equal(heroOf(again), 'B')
  again.unmount()
})

test('行没变时不量位置：文件、对话后到，或窗口里别的东西变了，任务列表不强制整页布局；行真的变了才量', async (ctx) => {
  const world = backend({ tasks: [...TWO(), { id: 3, title: 'C', dueDate: key(4) }], files: [file(1), file(2)], conversations: [{ conversationId: 'c', title: '咨询' }] })
  const gate = gated(world, ['getProjectFiles', 'getProjectConversations'])
  const proto = window.Element.prototype, real = proto.getBoundingClientRect
  let measured = 0
  proto.getBoundingClientRect = function () { measured++; return real.call(this) }
  ctx.after(() => { proto.getBoundingClientRect = real })
  const pane = await open(world)
  assert.equal(pane.$$('.next-task-row').length, 2)
  gate.getProjectFiles(); await settle()
  gate.getProjectConversations(); await settle()
  pane.state.importing = true
  await settle()
  pane.vm().refresh(); await settle() // 重取回来的内容一样
  gate.getProjectFiles(); gate.getProjectConversations(); await settle()
  assert.ok(pane.$('.next-files') && pane.$('.next-conversations'))
  assert.equal(measured, 0)
  pane.$('[data-row-key="task-2"] .next-check').click()
  await settle()
  assert.ok(measured > 0, '补位动画还在')
  assert.deepEqual(pane.$$('.next-task-row').map((r) => r.dataset.rowKey), ['task-3'])
  pane.unmount()
})

test('点列表行拿到的是重取之后的最新任务；那条已经不在了就什么都不做，不会当成手填的下一步或新建', async () => {
  const world = backend({ tasks: TWO(), nextStep: '手填' })
  const pane = await open(world)
  world.db.tasks[1].notes = '刚补的'
  pane.vm().refresh(); await settle()
  pane.$('[data-row-key="task-2"] .next-row-main').click()
  assert.equal(pane.emitted.at(-1)[1].notes, '刚补的')
  const n = pane.emitted.length
  world.db.log.length = 0
  pane.vm().openRow({ taskId: 77 }); pane.vm().completeRow({ taskId: 77 })
  await settle()
  assert.equal(pane.emitted.length, n)
  assert.deepEqual(world.db.log, [])
  assert.equal(world.db.fields.nextStep, '手填')
  pane.unmount()
})

test('任务缓存作废、重取又失败，这时点「标为完成」：任务不弹回来当主角；之后别处取回新列表，就以新列表为准', async () => {
  const world = backend({ tasks: TWO() })
  const pane = await open(world)
  const store = pane.app.load('utils/taskStore.js')
  const lists = slowLists(world)
  lists.slow()
  const warn = console.warn; console.warn = () => {}
  store.noteTasksChangedElsewhere()
  lists.waits[0].fail(); await settle()
  console.warn = warn
  assert.equal(heroOf(pane), 'A', '还显示着旧列表')
  pane.$('.next-complete').click()
  await settle()
  assert.equal(world.db.tasks[0].status, 'DONE')
  assert.equal(heroOf(pane), 'B')
  // 别处又把它打开，左栏（不是主列）取回了新列表
  world.db.tasks[0].status = 'OPEN'
  const elsewhere = store.loadProjectTasks(3, { force: true })
  lists.waits.at(-1).go(); await elsewhere; await settle()
  assert.deepEqual(pane.vm().written, {})
  assert.equal(heroOf(pane), 'A')
  pane.unmount()
})

test('写操作在途时换项目（组件复用）：上一个项目的屏蔽、撤销条与任务不混进新项目', async () => {
  const world = backend({ tasks: TWO() })
  const pane = await open(world)
  world.api.getProjectTasks = async (pid) => ({ data: { tasks: pid === 4 ? [{ id: 40, projectId: 4, title: '四号', dueDate: key(3), status: 'OPEN' }] : world.db.tasks } })
  const store = pane.app.load('utils/taskStore.js')
  await store.loadProjectTasks(4)
  world.api.getProjectTasks = () => new Promise(() => {})
  pane.vm().refresh()
  await store.updateTask(2, { title: 'B 改了名' }); await settle()
  assert.deepEqual(Object.keys(pane.vm().written), ['2'])
  pane.state.projectId = 4
  await Vue.nextTick()
  assert.deepEqual(pane.vm().written, {})
  await settle()
  assert.equal(heroOf(pane), '四号')
  assert.doesNotMatch(pane.el.innerHTML, /B 改了名/)
  pane.unmount()
})

test('当场变成客户或失去写权限：撤销条立刻收起，也撤不动；左栏展开着的编辑态退出，下一步原文不留在界面上', async () => {
  for (const flip of [{ isClient: true, canEdit: false }, { canEdit: false }]) {
    const world = backend({ nextStep: '跟法官通个气', profile: { client: '甲', counterparty: '乙', matterType: 'x', openedAt: 'y' } })
    const pane = await open(world)
    const home = await feed(pane)
    pane.$('.next-complete').click()
    await settle()
    assert.ok(pane.$('.next-undo'))
    const bar = pane.vm().undoBar
    world.db.fields.nextStep = '跟法官通个气'
    home.vm().refresh(); await settle()
    home.$('.profile-edit-btn').click(); await settle()
    assert.match(home.text(), /跟法官/)
    Object.assign(pane.state, flip); Object.assign(home.state, flip)
    await settle()
    assert.equal(pane.$('.next-undo'), null)
    world.db.log.length = 0
    for (const again of [bar, { ...bar, kind: 'task', taskId: 900 }]) {
      cool(pane)
      pane.vm().undoBar = again
      await pane.vm().undo()
    }
    assert.deepEqual(world.db.log, [])
    assert.doesNotMatch((flip.isClient ? home : { el: home.$('.profile-header') }).el.innerHTML, /跟法官/)
    assert.equal(home.$('.profile-done-btn'), null)
    // 保存正好因为没权限失败：不把编辑态又打开
    assert.equal(home.vm().$refs.profileHeader.restoreEdit('nextStep'), false)
    await settle()
    assert.equal(home.$('.profile-done-btn'), null)
    pane.unmount(); home.unmount()
  }
})

for (const [what, name] of [['任务', 'getProjectTasks'], ['档案', 'getProjectProfile'], ['文件', 'getProjectFiles']]) {
  test(`${what}请求一直不回：15 秒后露面并给出可重试的错误行，不画空项目；迟到的响应回来就接上，错误行消失`, async (ctx) => {
    ctx.mock.timers.enable({ apis: ['setTimeout'] })
    const world = backend({ files: [file(1), file(2)] })
    const gate = gated(world, [name])
    const pane = await open(world)
    ctx.mock.timers.tick(14900); await settle()
    assert.ok(hidden(pane)); assert.equal(pane.$('.awd-inline-error'), null)
    ctx.mock.timers.tick(100); await settle()
    assert.ok(!hidden(pane))
    assert.deepEqual(pane.ready, [false, true])
    assert.ok(pane.$('.awd-inline-error'))
    assert.equal(pane.$('.next-drop'), null)
    gate[name](); await settle()
    assert.equal(pane.$('.awd-inline-error'), null)
    assert.equal(heroOf(pane), '证据2.docx')
    pane.unmount()
    ctx.mock.timers.reset()
  })
}

test('等太久之后点重试：真的再发一次请求；先前那次迟到的响应作废', async (ctx) => {
  ctx.mock.timers.enable({ apis: ['setTimeout'] })
  const world = backend({ nextStep: '新的' })
  const waits = []
  world.api.getProjectProfile = () => new Promise((r) => waits.push((v) => r({ data: { fields: [{ fieldKey: 'nextStep', fieldValue: v }] } })))
  const pane = await open(world)
  ctx.mock.timers.tick(15000); await settle()
  pane.$('.awd-inline-error').click(); await settle()
  assert.equal(waits.length, 2)
  waits[1]('新的'); await settle()
  waits[0]('旧的'); await settle()
  assert.equal(heroOf(pane), '新的')
  pane.unmount()
  ctx.mock.timers.reset()
})

test('退出登录或换账号：上一个身份取来的任务、档案、人数全部清空，在途的响应也作废；客户左栏不读统计人数', async () => {
  const world = backend({ tasks: TWO(), nextStep: '跟法官通个气', profile: { client: '甲' } })
  world.api.getProjectOverviewStats = async () => ({ data: { memberCount: 9, backgroundRuns: [] } })
  const pane = await open(world)
  const home = await feed(pane)
  assert.match(home.text(), /9 位/)
  home.state.isClient = true; home.state.canEdit = false
  await settle()
  assert.doesNotMatch(home.text(), /9 位/)
  // 在途的那次是上一个身份发的
  const gate = gated(world, ['getProjectProfile'])
  const { loadOverviewPart, overviewStore } = pane.app.load('utils/projectOverviewStore.js')
  const late = loadOverviewPart(3, 'profile', { force: true })
  pane.vm().written = { 1: null }
  const sent = pane.app.calls.length
  pane.app.changeSession()
  gate.getProjectProfile(); await late; await settle()
  assert.equal(pane.app.calls.length, sent, '不拿没了的会话再发请求（401 会再清一次会话，来回打转）')
  assert.deepEqual(overviewStore.byProject, {})
  assert.deepEqual(pane.app.load('utils/taskStore.js').taskStore.byProject, {})
  assert.deepEqual(pane.vm().written, {})
  assert.doesNotMatch(pane.el.innerHTML + home.el.innerHTML, /跟法官|9 位|核对|>A</)
  pane.unmount(); home.unmount()
})

/** utils/auth.js 的真实现 + 一份假的 localStorage；window 换成能手动派发 storage 的 */
function realAuth(stored = {}) {
  const source = readFileSync(new URL('../../src/utils/auth.js', import.meta.url), 'utf8').replace(/^import.*$/gm, '').replace(/^export /gm, '')
  let onStorage
  const uni = { setStorageSync: (k, v) => { stored[k] = v }, removeStorageSync: (k) => { delete stored[k] }, getStorageSync: (k) => stored[k] ?? '' }
  const auth = new Function('uni', 'getAppLanguage', 'console', 'window', source + '\nreturn { saveSession, clearSession, setSessionUser, onSessionChanged }')(
    uni, () => 'zh-CN', { error() {} }, { addEventListener: (name, fn) => { if (name === 'storage') onStorage = fn } })
  return { auth, storage: (key, oldValue, newValue) => onStorage({ key, oldValue, newValue }) }
}

test('会话的真实现：登录、换账号、清除都通知，取消订阅后不再通知；一个回调出错不影响别的；本来就没会话时清除不通知', async () => {
  const { auth } = realAuth()
  let n = 0
  auth.onSessionChanged(() => { throw new Error('x') })
  const off = auth.onSessionChanged(() => n++)
  auth.clearSession()
  assert.equal(n, 0, '否则「未登录」的回包会和重查身份来回打转')
  auth.saveSession('s', { id: 1 }); auth.saveSession('s2', { id: 2 }); auth.clearSession()
  assert.equal(n, 3)
  auth.setSessionUser({ id: 2, displayName: '改了昵称' })
  assert.equal(n, 3)
  off(); auth.saveSession('s', { id: 1 })
  assert.equal(n, 3)
})

test('另一个页签登录、退出、换账号：本页签也收到通知；改昵称、别的键不算', () => {
  const { auth, storage } = realAuth()
  const got = []
  auth.onSessionChanged((e) => got.push(e.otherTab))
  const user = (id, name) => JSON.stringify({ type: 'object', data: { id, displayName: name } })
  storage('checkba_session_id', 'a', 'b')
  storage('checkba_session_id', 'b', null)
  storage('checkba_user', user(1, '甲'), user(2, '乙'))
  storage(null, null, null) // localStorage.clear()
  assert.deepEqual(got, [true, true, true, true])
  storage('checkba_user', user(1, '甲'), user(1, '甲改名'))
  storage('awd_theme', 'a', 'b')
  assert.equal(got.length, 4)
})

/** 键盘按一下：keydown（按钮上的回车由浏览器变成 click）→ keyup，keyup 落在那时有焦点的元素上 */
async function pressKey(k, over = {}) {
  const at = document.activeElement
  const down = new window.KeyboardEvent('keydown', { key: k, bubbles: true, cancelable: true, ...over })
  at.dispatchEvent(down)
  if (k === 'Enter' && at.tagName === 'BUTTON' && !down.defaultPrevented) at.click()
  await settle()
  const now = document.activeElement
  now.dispatchEvent(new window.KeyboardEvent('keyup', { key: k, bubbles: true, ...over }))
  if (k === 'Enter' && now.tagName === 'INPUT') now.dispatchEvent(new window.Event('confirm', { bubbles: true })) // uni 的 confirm 挂在 keyup 上
  await settle()
}
/** 提示看清楚了再按（过了保护期） */
const readConflict = (home) => { home.vm().$refs.profileHeader.$.ctx.conflictAt = 0 }
async function editing(over = {}) {
  const world = backend({ profile: { client: '甲', counterparty: '乙', matterType: 'x', openedAt: '2026-12-22' }, nextStep: '原来的' })
  world.db.source.openedAt = 'default' // 立项时间是系统推算的
  const saves = [], save = world.api.saveProjectProfileField
  world.api.saveProjectProfileField = async (...a) => { if (over.fail && !saves.length) { saves.push(a.slice(1, 3)); throw new Error('net') } if (over.hold) await new Promise((r) => { over.hold.release = r }); const reply = await save(...a); saves.push(a.slice(1, 3)); return reply } // 没存进去的（被别人改过、无权）不算
  const app = loadApp({ api: world.api })
  const home = await feed({ app })
  home.$('.profile-edit-btn').click(); await settle()
  const field = (key) => home.$(`[data-field="${key}"]`)
  const input = () => home.$('.profile-field-input')
  const type = (v) => { input().value = v; input().dispatchEvent(new window.Event('input', { bubbles: true })) }
  /** uni 的 input 靠 :focus 自己聚焦，jsdom 里替它做 */
  const enter = async (key) => {
    field(key).focus()
    const at = document.activeElement
    at.dispatchEvent(new window.KeyboardEvent('keydown', { key: 'Enter', bubbles: true, cancelable: true })); at.click()
    await settle(); window.HTMLElement.prototype.focus.call(input())
    input().dispatchEvent(new window.KeyboardEvent('keyup', { key: 'Enter', bubbles: true }))
    input().dispatchEvent(new window.Event('confirm', { bubbles: true }))
    await settle()
  }
  return { world, home, app, saves, field, input, type, enter }
}

test('用回车打开字段：同一次按键的 keyup / confirm 不会把它关上；再按回车才保存，焦点回到这个字段', async () => {
  for (const key of ['client', 'counterparty', 'openedAt', 'nextStep']) {
    const e = await editing()
    await e.enter(key)
    assert.ok(e.input(), key + ' 还开着')
    assert.equal(document.activeElement, e.input())
    assert.deepEqual(e.saves, [])
    e.type('新值')
    await pressKey('Enter', { isComposing: true })
    assert.deepEqual(e.saves, [], '输入法上屏的回车不算')
    await pressKey('Enter')
    assert.deepEqual(e.saves, [[key, '新值']])
    assert.equal(e.input(), null)
    assert.equal(document.activeElement, e.field(key))
    e.home.unmount()
  }
})

test('打开再原样关上（回车、失焦、Esc）：一次保存都不发，系统推算的立项时间不会变成用户填写；Esc 丢弃改到一半的字', async () => {
  for (const key of ['client', 'counterparty', 'openedAt', 'nextStep']) {
    for (const how of ['Enter', 'blur', 'Escape']) {
      const e = await editing()
      await e.enter(key)
      if (how === 'blur') { e.input().dispatchEvent(new window.Event('blur')); await settle() } else await pressKey(how)
      assert.equal(e.input(), null, key + ' ' + how)
      assert.deepEqual(e.saves, [], key + ' ' + how)
      e.home.unmount()
    }
  }
  const e = await editing()
  await e.enter('client')
  e.type('改到一半')
  await pressKey('Escape')
  assert.deepEqual(e.saves, [])
  assert.equal(e.field('client').textContent, '甲')
  e.home.unmount()
})

test('保存失败、字还在框里：不用改动，再按一次回车就是重试', async () => {
  const e = await editing({ fail: true })
  await e.enter('client')
  e.type('新值'); await pressKey('Enter')
  assert.equal(e.input().value, '新值')
  window.HTMLElement.prototype.focus.call(e.input())
  await pressKey('Enter')
  assert.deepEqual(e.saves, [['client', '新值'], ['client', '新值']])
  assert.equal(e.input(), null)
  e.home.unmount()
})

test('左栏改下一步：打开编辑之后别人改过，就不盖掉——两边的字都摆出来，失焦不算数，按回车才用自己的替换，按 Esc 保留新的', async () => {
  for (const how of ['Enter', 'Escape']) {
    const e = await editing()
    await e.enter('nextStep')
    e.type('我写的')
    e.world.db.fields.nextStep = '同事刚写的'
    await pressKey('Enter')
    assert.deepEqual(e.saves, [])
    assert.equal(e.input().value, '我写的')
    assert.equal(e.home.$('.profile-conflict-title').textContent, '下一步已被更新。按回车用你写的替换，按 Esc 保留新的')
    assert.equal(e.home.$('.profile-conflict-text').textContent, '同事刚写的')
    e.input().dispatchEvent(new window.Event('blur')); await settle()
    assert.deepEqual(e.saves, [], '失焦不自动重存')
    assert.equal(e.input().value, '我写的')
    window.HTMLElement.prototype.focus.call(e.input())
    if (how === 'Enter') { await pressKey('Enter'); assert.ok(e.input(), '提示刚弹出来就按下的回车不算'); readConflict(e.home) }
    await pressKey(how)
    assert.equal(e.input(), null)
    assert.equal(e.home.$('.profile-conflict'), null)
    assert.equal(e.world.db.fields.nextStep, how === 'Enter' ? '我写的' : '同事刚写的')
    e.home.unmount()
  }
  // 他看着提示的这会儿又被改了一次：再拦一次
  const again = await editing()
  await again.enter('nextStep')
  again.type('我写的'); again.world.db.fields.nextStep = '第一次'
  await pressKey('Enter')
  again.world.db.fields.nextStep = '第二次'; readConflict(again.home)
  window.HTMLElement.prototype.focus.call(again.input())
  await pressKey('Enter')
  assert.equal(again.home.$('.profile-conflict-text').textContent, '第二次')
  assert.deepEqual(again.saves, [])
  again.home.unmount()
})

test('保存失败、编辑框重开之后别人写了新内容：失焦不重存，按回车由后端拦下，两边的字都在', async () => {
  for (const [field, title] of [['nextStep', '下一步已被更新'], ['client', '这一项已被更新']]) {
    const e = await editing({ fail: true })
    await e.enter(field)
    e.type('我写的'); await pressKey('Enter')
    assert.equal(e.input().value, '我写的')
    e.world.db.fields[field] = '同事刚写的'
    e.home.vm().refresh(); await settle()
    e.input().dispatchEvent(new window.Event('blur')); await settle()
    assert.equal(e.world.db.fields[field], '同事刚写的')
    assert.equal(e.home.$('.profile-conflict'), null)
    window.HTMLElement.prototype.focus.call(e.input()); await pressKey('Enter')
    assert.equal(e.world.db.fields[field], '同事刚写的')
    assert.equal(e.input().value, '我写的')
    assert.equal(e.home.$('.profile-conflict-text').textContent, '同事刚写的')
    assert.match(e.home.$('.profile-conflict-title').textContent, new RegExp('^' + title + '。按回车用你写的替换'))
    e.home.unmount()
  }
})

test('存一个字段只发一个请求，带着打开时库里的值；系统推算的立项时间按「没有」传，不误报冲突', async () => {
  for (const [field, expected] of [['client', '甲'], ['openedAt', null], ['nextStep', '原来的']]) {
    const e = await editing()
    const sent = [], save = e.world.api.saveProjectProfileField
    e.world.api.saveProjectProfileField = async (...a) => { sent.push(a); return save(...a) }
    await e.enter(field); e.world.db.log.length = 0
    e.type('2026-01-05'); await pressKey('Enter')
    assert.deepEqual(sent, [[3, field, '2026-01-05', expected]])
    assert.deepEqual(e.world.db.log, ['save'])
    assert.equal(e.world.db.fields[field], '2026-01-05')
    assert.equal(e.home.$('.profile-conflict'), null)
    e.home.unmount()
  }
})

test('保存失败后又改回原样：等于没改，不落库（推算的立项时间仍是推算的，下一步旧原文不重写）', async () => {
  for (const [key, origin] of [['openedAt', '2026-12-22'], ['nextStep', '原来的']]) {
    for (const how of ['Enter', 'blur']) {
      const e = await editing({ fail: true })
      await e.enter(key)
      e.type('改过的'); await pressKey('Enter')
      assert.equal(e.saves.length, 1)
      e.type(origin)
      window.HTMLElement.prototype.focus.call(e.input())
      if (how === 'Enter') await pressKey('Enter'); else { e.input().dispatchEvent(new window.Event('blur')); await settle() }
      assert.equal(e.saves.length, 1, key + ' ' + how)
      assert.equal(e.input(), null)
      e.home.unmount()
    }
  }
})

/** 让 setTimeout(0) 跑到：夹具里的定时器不留住进程，得有人陪着转 */
const tick5 = async () => { const end = Date.now() + 5; while (Date.now() < end) await new Promise((r) => setImmediate(r)) }

test('页面还活着时换了身份：在途的旧响应作废，重新确认后任务与档案都重取，主列不留白；左栏同样', async () => {
  const world = backend({ tasks: TWO(), nextStep: '手填', profile: { client: '甲' }, versions: [{ sha: 'a', note: '内部版本', when: '2026-12-01T09:00:00' }] })
  const pane = await open(world)
  const home = await feed(pane)
  pane.app.changeSession()
  await settle()
  assert.ok(hidden(pane)); assert.doesNotMatch(home.text(), /甲|内部版本/)
  pane.vm().refresh(); home.vm().refresh()
  await settle()
  await tick5(); await settle()
  assert.equal(heroOf(pane), 'A')
  assert.match(home.text(), /甲.*内部版本/)
  // 身份由宿主重新传进来的那条路也一样
  pane.app.changeSession()
  pane.state.accessReady = false; await settle()
  pane.state.accessReady = true; await settle()
  await tick5(); await settle()
  assert.equal(heroOf(pane), 'A')
  pane.unmount(); home.unmount()
})

test('换账号时任务请求正好在途：上一个人的响应落地也不采信，谁都读不到，随后换成新账号的（项目、日程、概览条三份）', async () => {
  const waits = []
  const ask = (who) => (...args) => new Promise((r) => waits.push({ who, args, go: (title) => r({ data: who === 'summary' ? { today: title } : { tasks: [{ id: 1, projectId: 3, title, dueDate: key(0), status: 'OPEN', assigneeName: title }] } }) }))
  const app = loadApp({ api: { getProjectTasks: ask('project'), getCalendarTasks: ask('global'), getCalendarSummary: ask('summary') } })
  app.load('utils/projectOverviewStore.js')
  const store = app.load('utils/taskStore.js')
  const seen = []
  store.subscribe(() => seen.push(JSON.stringify(store.taskStore)))
  store.loadProjectTasks(3); store.loadGlobal(); store.loadSummary()
  app.changeSession()
  store.loadProjectTasks(3, { force: true }) // 新账号的页面来要：会复用在途的那个
  for (const w of waits.splice(0)) w.go('上一个人的')
  await settle(); await tick5(); await settle()
  assert.deepEqual(waits.map((w) => w.who).sort(), ['global', 'project', 'summary'], '每样再取一次')
  for (const w of waits.splice(0)) w.go('新账号的')
  await settle(); await tick5()
  assert.equal(waits.length, 0, '不再重复取')
  assert.ok(seen.every((s) => !s.includes('上一个人的')), '任何一个读缓存的面板都没见过')
  assert.equal(store.taskStore.byProject[3].list[0].title, '新账号的')
  assert.equal(store.taskStore.global.list[0].title, '新账号的')
  assert.equal(store.taskStore.global.summary.today, '新账号的')
})

test('在登录页登录、还没人用过任务缓存：不为它多发请求', async () => {
  let n = 0
  const app = loadApp({ api: { getProjectTasks: async () => { n++; return { data: { tasks: [] } } } } })
  app.load('utils/projectOverviewStore.js')
  app.changeSession()
  await app.load('utils/taskStore.js').loadProjectTasks(3)
  await tick5(); await settle()
  assert.equal(n, 1)
})

test('客户、或身份没确认：左栏没有参与人数，不管数字从哪来', async () => {
  const world = backend({ profile: { client: '甲' } })
  const app = loadApp({ api: world.api })
  for (const [over, shown] of [[{}, true], [{ isClient: true, canEdit: false }, false], [{ accessReady: false }, false]]) {
    const home = mount(app.load('components/project-home/ProjectHomePane.vue').default, { projectId: 3, canEdit: true, isClient: false, accessReady: true, sharedMemberCount: 7, ...over })
    await settle()
    assert.equal(/7 位/.test(home.text()), shown)
    home.unmount()
  }
})

test('换身份时主列的列表请求在途：旧响应被抹掉之后主列自己接着取，不把抹空的表当成「没有任务」画出投放区', async (ctx) => {
  ctx.mock.timers.enable({ apis: ['setTimeout'] })
  const world = backend({ tasks: TWO() })
  const lists = slowLists(world)
  const pane = await open(world)
  lists.slow()
  pane.vm().refresh()
  pane.app.changeSession()
  pane.vm().refresh(); await settle()
  lists.waits[0].go(); await settle()
  assert.ok(hidden(pane)); assert.equal(pane.$('.next-drop'), null)
  assert.equal(lists.waits.length, 2)
  lists.waits[1].go(); await settle()
  assert.equal(heroOf(pane), 'A')
  pane.unmount()
  ctx.mock.timers.reset()
})

test('缓存里还留着上一个身份的统计（有进行中的 AI 任务）：客户的左栏不为它去取对话清单', async () => {
  const app = loadApp({ api: backend({ runs: [{ conversationId: 'c', status: 'RUNNING', updatedAt: '2026-12-20T09:00:00' }], conversations: [{ conversationId: 'c', title: '策略咨询' }] }).api })
  await app.load('utils/projectOverviewStore.js').loadOverview(3, ['stats'])
  const home = mount(app.load('components/project-home/ProjectHomePane.vue').default, { projectId: 3, isClient: true })
  await settle()
  assert.ok(!app.names().includes('getProjectConversations'))
  home.unmount()
})

test('换身份后叫自己留着一份任务的面板（日程标签、日历插件）重取；本页签自己退出登录时不叫', async () => {
  const run = async (event, session) => {
    const app = loadApp({ api: { getProjectTasks: async () => ({ data: { tasks: [] } }) } })
    globalThis.uni.getStorageSync = (k) => (k === 'checkba_session_id' ? session : '')
    app.load('utils/projectOverviewStore.js')
    const store = app.load('utils/taskStore.js')
    await store.loadProjectTasks(3)
    const kinds = []
    store.subscribe((e) => kinds.push(e.kind))
    app.changeSession(event)
    return kinds
  }
  assert.deepEqual(await run({ otherTab: true }, ''), ['external'])
  assert.deepEqual(await run({ otherTab: false }, 's2'), ['external'])
  assert.deepEqual(await run({ otherTab: false }, ''), [])
})

test('后端说我不能改这份案卷（FORBIDDEN）：收起编辑，提示一次，请宿主重新认我是谁；完成、撤销、勾任务同样', async () => {
  for (const field of ['client', 'nextStep']) {
    const e = await editing()
    await e.enter(field); e.type('我写的')
    demote(e.world)
    await pressKey('Enter')
    assert.deepEqual(e.saves, [])
    assert.equal(e.home.$('.profile-done-btn'), null)
    assert.deepEqual(e.app.toasts, ['保存失败'])
    assert.deepEqual(e.home.emitted.filter((x) => x[0] === 'access-refused').length, 1)
    e.home.unmount()
  }
  for (const act of ['task', 'complete', 'undo']) {
    const world = backend(act === 'task' ? { tasks: TWO() } : { nextStep: '跟法官通个气' })
    const pane = await open(world)
    if (act === 'undo') { pane.$('.next-complete').click(); await settle() }
    demote(world)
    cool(pane); mouseClick(pane.$(act === 'undo' ? '.next-undo-btn' : '.next-complete')); await settle()
    assert.equal(writes(world).length, 1, '不反复重试')
    assert.deepEqual(pane.app.toasts, ['保存失败'])
    assert.equal(pane.emitted.filter((x) => x[0] === 'access-refused').length, 1, act)
    pane.unmount()
  }
})

test('带业务编号的别的错误（服务器内部错误、内容不合要求）不当成无权：字还在框里', async () => {
  const e = await editing()
  await e.enter('client'); e.type('我写的')
  e.world.api.saveProjectProfileField = async () => { throw Object.assign(new Error('服务器内部错误'), { code: 1 }) }
  await pressKey('Enter')
  assert.equal(e.input().value, '我写的')
  assert.equal(e.home.emitted.filter((x) => x[0] === 'access-refused').length, 0)
  e.home.unmount()
})

test('被别人改过、而回包没带来现在的内容：再读一次；读也失败就只说被改过，字还在', async () => {
  for (const readable of [true, false]) {
    const e = await editing()
    await e.enter('nextStep'); e.type('我写的'); e.world.db.fields.nextStep = '同事刚写的'
    e.world.api.saveProjectProfileField = async () => { throw Object.assign(new Error('x'), { code: 1, reason: 'PROFILE_CHANGED' }) }
    if (!readable) e.world.api.getProjectProfile = async () => { throw new Error('net') }
    await pressKey('Enter')
    assert.equal(e.input().value, '我写的')
    assert.ok(e.home.$('.profile-conflict-title'))
    assert.equal(e.home.$('.profile-conflict-text')?.textContent, readable ? '同事刚写的' : undefined)
    e.home.unmount()
  }
})

test('冲突提示还在时去改别的字段：提示不跟过去，那个字段失焦照常保存', async () => {
  const e = await editing()
  await e.enter('nextStep')
  e.type('我写的'); e.world.db.fields.nextStep = '同事刚写的'
  await pressKey('Enter')
  assert.ok(e.home.$('.profile-conflict'))
  await e.enter('client')
  assert.equal(e.home.$('.profile-conflict'), null)
  e.type('新客户')
  e.input().dispatchEvent(new window.Event('blur')); await settle()
  assert.deepEqual(e.saves, [['client', '新客户']])
  e.home.unmount()
})

test('身份重查期间才点开左栏：缓存里有档案就不重取，中间主列不会画出新的下一步；确认之后（律师或客户）再取', async () => {
  for (const client of [false, true]) {
    const world = backend({ nextStep: '旧的', profile: { client: '甲' } })
    const pane = await open(world)
    world.db.fields.nextStep = '新的内部安排'
    const reads = () => pane.app.names().filter((n) => n === 'getProjectProfile').length
    const before = reads()
    pane.app.load('utils/projectOverviewStore.js').expireOverviewPart(3, 'profile')
    const home = mount(pane.app.load('components/project-home/ProjectHomePane.vue').default, { projectId: 3, accessReady: false, canEdit: true })
    await settle()
    home.vm().refresh(); await settle()
    assert.equal(reads(), before)
    assert.match(home.text(), /甲/, '缓存里的案件信息照样显示')
    assert.equal(heroOf(pane), '旧的')
    Object.assign(home.state, { accessReady: true, isClient: client, canEdit: !client })
    await settle()
    assert.equal(reads(), before + 1)
    home.unmount(); pane.unmount()
  }
})

test('先退出、再用另一个账号登录：第一个人的在途任务落地仍不采信', async () => {
  const waits = []
  const app = loadApp({ api: { getProjectTasks: () => new Promise((r) => waits.push((title) => r({ data: { tasks: [{ id: 1, projectId: 3, title, status: 'OPEN' }] } }))) } })
  app.load('utils/projectOverviewStore.js')
  const store = app.load('utils/taskStore.js')
  const seen = []
  store.subscribe(() => seen.push(JSON.stringify(store.taskStore)))
  store.loadProjectTasks(3)
  app.changeSession(); app.changeSession()
  waits.shift()('上一个人的')
  await settle(); await tick5(); await settle()
  assert.equal(waits.length, 1)
  waits.shift()('新账号的'); await settle()
  assert.ok(seen.every((t) => !t.includes('上一个人的')))
  assert.equal(store.taskStore.byProject[3].list[0].title, '新账号的')
})

// ---- 他当场被改成客户、页面没刷新。响应形状照后端（#2571）：
//   GET profile 仍是 5 项，nextStep 那一项还在、fieldValue 与 source 为 null（ProjectProfileService.getProfileFor）；
//   GET tasks 没有 source=next_step 的事项，其余只留标题、状态、日期，files 为 []，别的键都在但为 null（ProjectTaskService.forViewer）；
//   PUT profile、POST / PUT / DELETE tasks 一律 HTTP 200 + {code:1,reason:'FORBIDDEN',message}
const CLIENT_FIELDS = ['id', 'uid', 'projectId', 'projectName', 'title', 'status', 'dueDate', 'dueTime']
function demote(world) {
  const { api } = world
  const refused = (name) => async () => { world.db.log.push('refused:' + name); throw Object.assign(new Error('无权修改该项目'), { code: 1, reason: 'FORBIDDEN' }) }
  const profile = api.getProjectProfile, tasks = api.getProjectTasks
  api.getProjectProfile = async () => { const r = await profile(); return { ...r, data: { fields: r.data.fields.map((f) => (f.fieldKey === 'nextStep' ? { ...f, fieldValue: null, source: null } : f)) } } }
  api.getProjectTasks = async () => ({ data: { tasks: (await tasks()).data.tasks.filter((t) => t.source !== 'next_step').map((t) => Object.fromEntries(Object.entries({ notes: null, assigneeId: null, source: null, files: null, ...t }).map(([k, v]) => [k, CLIENT_FIELDS.includes(k) ? v : k === 'files' ? [] : null]))) } })
  Object.assign(api, { saveProjectProfileField: refused('profile'), completeProjectNextStep: refused('complete'), restoreProjectNextStep: refused('restore'), createTask: refused('create'), updateTask: refused('update'), deleteTask: refused('delete') })
  world.db.log.length = 0
}
const writes = (world) => world.db.log.filter((x) => /refused|create|update|delete|save|clear|complete|restore/.test(x))
/** 宿主的重查：查出来是客户，把结论传回面板 */
const nowClient = (...panes) => async () => { for (const p of panes) Object.assign(p.state, { isClient: true, canEdit: false }) }

test('同样是空值，仍是律师就照「别人清空了」处理：完成与撤销各走各的，左栏提示已更新', async () => {
  const world = backend({ nextStep: '旧的' })
  const pane = await open(world)
  world.db.fields.nextStep = null
  pane.$('.next-complete').click(); await settle()
  assert.equal(pane.$('.next-undo').textContent.trim(), '下一步已被更新，没有标为完成')
  assert.equal(world.db.tasks.length, 0)
  pane.unmount()
  const e = await editing()
  await e.enter('nextStep')
  e.type('我写的'); e.world.db.fields.nextStep = null
  await pressKey('Enter')
  assert.ok(e.home.$('.profile-conflict-title'))
  assert.equal(e.home.$('.profile-conflict-text'), null, '清空了，没有新内容可列')
  assert.deepEqual(e.saves, [])
  e.home.unmount()
})

test('被改成客户后切回页签重取：手填的下一步从主角与列表里消失，由它记下的事项也不见，不触发任何写请求', async () => {
  for (const dueDate of [key(0), key(9)]) { // 列表里有 / 当主角
    const world = backend({ nextStep: '跟法官通个气', tasks: [{ id: 1, title: '提供营业执照', dueDate, notes: '备注' }, { id: 2, title: '内部安排', dueDate: key(1), source: 'next_step', assigneeId: 1 }] })
    const pane = await open(world)
    const home = await feed(pane)
    assert.match(pane.text(), /跟法官通个气/)
    demote(world)
    await nowClient(pane, home)()
    await settle()
    pane.vm().refresh(); home.vm().refresh(); await settle()
    assert.doesNotMatch(pane.el.innerHTML + home.el.innerHTML, /跟法官|内部安排|备注/)
    assert.deepEqual(pane.$$('.next-task-row').map((r) => r.dataset.rowKey), ['task-1'])
    assert.deepEqual(writes(world), [])
    pane.unmount(); home.unmount()
  }
})

test('回来的档案里没有「下一步」这一项（不是空值）：不立主角、不报错，左栏照样列其余四项', async () => {
  const world = backend({ profile: { client: '甲' }, nextStep: '联系法院' })
  const get = world.api.getProjectProfile
  world.api.getProjectProfile = async () => { const r = await get(); return { data: { fields: r.data.fields.filter((f) => f.fieldKey !== 'nextStep') } } }
  const pane = await open(world), home = await feed(pane)
  assert.doesNotMatch(pane.text(), /联系法院/)
  home.$('.profile-edit-btn').click(); await settle()
  assert.deepEqual(home.$$('.profile-field-label').map((x) => x.textContent), ['客户', '对方', '事项类型', '立项时间'])
  pane.unmount(); home.unmount()
})

test('键盘按主角上的「标为完成」：焦点到「撤销」；撤销之后回到主角的标题。鼠标点的不移焦点', async () => {
  for (const world of [backend({ tasks: TWO() }), backend({ nextStep: '手填', tasks: [{ id: 2, title: 'B', dueDate: key(9) }] })]) {
    const pane = await open(world)
    pane.$('.next-complete').focus()
    pane.$('.next-complete').dispatchEvent(new window.MouseEvent('click', { bubbles: true, detail: 0 }))
    await settle()
    assert.equal(document.activeElement, pane.$('.next-undo-btn'))
    clickUndo(pane); await settle()
    assert.equal(document.activeElement, pane.$('.next-hero-title'))
    pane.unmount()
  }
  const mouse = await open(backend({ tasks: TWO() }))
  const button = mouse.$('.next-complete')
  button.focus()
  button.dispatchEvent(new window.MouseEvent('click', { bubbles: true, detail: 1 })); await settle()
  assert.equal(document.activeElement, document.body, '不去「撤销」；也不留在按钮上——它已经是下一件的了')
  mouse.unmount()
})

// ---- 事项类型：真的 AwdSelect ----
async function matterEditing(profile = { client: '甲', counterparty: '乙', matterType: '诉讼', openedAt: 'y' }, fail = false) {
  const world = backend({ profile })
  const saves = [], save = world.api.saveProjectProfileField
  world.api.saveProjectProfileField = async (...a) => { saves.push(a.slice(1)); if (fail && saves.length === 1) throw new Error('net'); return save(...a) }
  const app = loadApp({ api: world.api, real: ['components/AwdSelect.vue'] })
  const home = await feed({ app })
  const { MATTER_TYPES } = app.load('config/matterTypes.js')
  home.$('.profile-edit-btn').click(); await settle()
  return { home, saves, types: MATTER_TYPES, row: () => home.$('[data-field="matterType"]'), items: () => home.$$('.awd-select-item'), trigger: () => home.$('.awd-select-trigger') }
}
/** 选项展开后看清楚了再按（过了保护期） */
const looked = (home) => { home.vm().$refs.profileHeader.$.ctx.selectShownAt = 0 }
const optionKey = async (k) => { document.activeElement.dispatchEvent(new window.KeyboardEvent('keydown', { key: k, bubbles: true, cancelable: true })); await settle() }

test('事项类型：点一下（或回车）就展开选项，焦点留在选择框上；选了、选了同一项、Esc、点别处，焦点都回到这一行', async () => {
  const pickOther = async (e) => { await optionKey('ArrowDown'); await optionKey('ArrowDown'); await optionKey('Enter') }
  const ways = {
    选了另一项: [pickOther, 1],
    选了同一项: [async (e) => { await optionKey('Enter'); assert.equal(document.activeElement, e.items()[0]); looked(e.home); await optionKey('Enter') }, 0],
    Esc: [async () => optionKey('Escape'), 0],
    点别处: [async (e) => { e.home.$('.awd-select-mask').click(); await settle() }, 0],
    鼠标选: [async (e) => { e.items().at(-1).click(); await settle() }, 1],
  }
  for (const [name, [act, saved]] of Object.entries(ways)) {
    const probe = await matterEditing()
    const current = probe.types[0]
    probe.home.unmount()
    const e = await matterEditing({ client: '甲', counterparty: '乙', matterType: current, openedAt: 'y' })
    e.row().focus(); e.row().click(); await settle()
    assert.equal(e.items().length, e.types.length, name + '：第一次就展开')
    assert.equal(document.activeElement, e.trigger(), name + '：焦点不直接放在选项上，选项上按一下就存了')
    await act(e)
    assert.equal(e.items().length, 0)
    assert.equal(e.trigger(), null, name + '：回到平时的样子')
    assert.equal(document.activeElement, e.row(), name)
    assert.equal(e.saves.length, saved, name)
    e.home.unmount()
  }
})

test('事项类型：进编辑时自动停在这个空字段上，只聚焦不展开；保存失败还回来时同样，焦点不丢', async () => {
  const e = await matterEditing({ client: '甲', counterparty: '乙', openedAt: 'y' }, true)
  assert.equal(e.items().length, 0)
  assert.equal(document.activeElement, e.trigger())
  await optionKey('Enter')
  assert.equal(document.activeElement, e.items()[0])
  looked(e.home); await optionKey('Enter')
  assert.equal(e.saves.length, 1)
  assert.equal(document.activeElement, e.trigger(), '保存失败，选择框还回来')
  await optionKey('Enter'); await optionKey('Escape')
  assert.equal(document.activeElement, e.row())
  e.home.unmount()
})

test('左栏档案读不到（失败、被拒、超时、回来的不是档案）：不说「补充案件信息」、不能编辑，给错误行；点重试读到就恢复', async (ctx) => {
  ctx.mock.timers.enable({ apis: ['setTimeout'] })
  const cases = {
    失败: () => { throw new Error('HTTP 502') },
    被拒: () => { throw Object.assign(new Error('无权访问该项目'), { code: 1 }) },
    不是档案: async () => ({ data: {} }),
    超时: () => new Promise(() => {}),
  }
  for (const [name, broken] of Object.entries(cases)) {
    const world = backend({ profile: { client: '甲' }, versions: [{ sha: 'a', note: 'V', when: '2026-12-01T09:00:00' }] })
    const good = world.api.getProjectProfile
    world.api.getProjectProfile = async () => broken()
    const home = await feed({ app: loadApp({ api: world.api }) })
    if (name === '超时') { assert.equal(home.$('.awd-inline-error'), null); ctx.mock.timers.tick(15000); await settle() }
    assert.ok(home.$('.awd-inline-error'), name)
    assert.equal(home.$('.awd-inline-error').textContent, '加载失败，请稍后重试', name)
    assert.equal(home.$('.profile-header'), null)
    assert.equal(home.$('.profile-edit-btn'), null)
    assert.doesNotMatch(home.text(), /补充案件信息/)
    assert.match(home.text(), /V/, '动态不受影响')
    world.api.getProjectProfile = good
    home.$('.awd-inline-error').click(); await settle()
    assert.equal(home.$('.awd-inline-error'), null, name)
    assert.match(home.text(), /甲/)
    assert.ok(home.$('.profile-edit-btn'))
    home.unmount()
  }
  ctx.mock.timers.reset()
})

test('读到了但五项都空：照旧「补充案件信息」；客户与身份没确认的：读不到也不给编辑入口、不报错', async () => {
  const empty = await feed({ app: loadApp({ api: backend().api }) })
  assert.equal(empty.text(), '补充案件信息')
  empty.unmount()
  for (const who of [{ isClient: true, canEdit: false }, { accessReady: false, canEdit: true }]) {
    const world = backend()
    world.api.getProjectProfile = async () => { throw new Error('net') }
    const home = mount(loadApp({ api: world.api }).load('components/project-home/ProjectHomePane.vue').default, { projectId: 3, ...who })
    await settle()
    assert.equal(home.$('.awd-inline-error'), null)
    assert.equal(home.text(), '')
    home.unmount()
  }
})

test('读到过、这次刷新失败：内容留着，编辑入口先收起，读到才恢复；正在改的那一格不打断，但不能从旧值再开一格', async () => {
  const world = backend({ profile: { client: '甲', counterparty: '乙', matterType: 'x', openedAt: 'y' } })
  const good = world.api.getProjectProfile, bad = async () => { throw new Error('net') }
  const home = await feed({ app: loadApp({ api: world.api }) })
  world.api.getProjectProfile = bad
  home.vm().refresh(); await settle()
  assert.match(home.text(), /甲/)
  assert.ok(home.$('.awd-inline-error'))
  assert.equal(home.$('.profile-edit-btn'), null)
  world.api.getProjectProfile = good
  home.$('.awd-inline-error').click(); await settle()
  home.$('.profile-edit-btn').click(); await settle()
  home.$('[data-field="client"]').click(); await settle()
  const box = home.$('.profile-field-input')
  box.value = '改到一半'; box.dispatchEvent(new window.Event('input', { bubbles: true }))
  world.api.getProjectProfile = bad
  home.vm().refresh(); await settle()
  assert.equal(home.$('.profile-field-input').value, '改到一半')
  home.$('[data-field="counterparty"]').click(); await settle()
  assert.equal(home.$('.profile-field-input').value, '改到一半', '另一格打不开')
  home.unmount()
})

test('错误行的文案：超时与没分出类的换成「加载失败，请稍后重试」，不再说文件太大；断网、登录过期、没权限照旧；主列同一句', async () => {
  const app = loadApp({ real: ['components/AwdInlineError.vue'] })
  const { loadErrorText } = app.load('components/project-home/overviewNext.js')
  const { t } = await import('./_overview-mount.mjs')
  const show = (error) => { const el = mount(app.load('components/AwdInlineError.vue').default, { error, messageText: loadErrorText(error, t) }); const text = el.$('.awd-inline-error-message').textContent; const actions = el.text(); el.unmount(); return [text, actions] }
  for (const e of [new Error('timeout'), new Error('HTTP 502'), new Error('project profile: not a list')]) {
    const [text, all] = show(e)
    assert.equal(text, '加载失败，请稍后重试')
    assert.match(all, /重试/)
    assert.doesNotMatch(all, /拆成几份/)
  }
  assert.match(show(new Error('request:fail'))[0], /网络连接中断/)
  assert.match(show(Object.assign(new Error('x'), { code: 4010 }))[0], /登录已过期/)
  const plain = mount(app.load('components/AwdInlineError.vue').default, { error: new Error('timeout') })
  assert.match(plain.text(), /拆成几份/, '别的地方用这个组件不受影响')
  plain.unmount()
  const world = backend({ fail: { files: true } })
  const pane = await open(world)
  assert.equal(pane.$('.awd-inline-error').textContent, '加载失败，请稍后重试')
  pane.unmount()
  const { readdirSync } = await import('node:fs')
  const dir = new URL('../../src/locales/', import.meta.url)
  for (const loc of readdirSync(dir).filter((d) => /^[a-z]{2}-[A-Z]{2}$/.test(d))) assert.ok((await import(new URL(loc + '/projects.js', dir).href)).default.loadFailedRetry, loc)
})

/** 按住一个键：第一下，然后系统连发 repeat。按钮上的回车每一下都会变成点击，除非 keydown 被拦下 */
async function hold(k, times = 6) {
  for (let i = 0; i <= times; i++) {
    const at = document.activeElement
    const down = new window.KeyboardEvent('keydown', { key: k, bubbles: true, cancelable: true, repeat: i > 0 })
    at.dispatchEvent(down)
    if (k === 'Enter' && at.tagName === 'BUTTON' && !down.defaultPrevented) at.click()
    await settle()
  }
}

test('按住回车不放：在「补充案件信息」或空的事项类型那一行上，绝不会替他选中、存下任何类型；单次回车照旧', async () => {
  const blank = { client: '甲', counterparty: '乙', openedAt: 'y' }
  const world = backend({ profile: blank })
  const saves = [], save = world.api.saveProjectProfileField
  world.api.saveProjectProfileField = async (...a) => { saves.push(a); return save(...a) }
  const home = await feed({ app: loadApp({ api: world.api, real: ['components/AwdSelect.vue'] }) })
  home.$('.profile-edit-btn').focus()
  await hold('Enter')
  assert.deepEqual(saves, [])
  assert.equal(home.$$('.awd-select-item').length, 0)
  assert.equal(document.activeElement, home.$('.awd-select-trigger'))
  await hold(' ')
  assert.deepEqual(saves, [], '空格同理：最多展开')
  await optionKey('Escape')
  home.$('[data-field="matterType"]').focus()
  await hold('Enter')
  assert.deepEqual(saves, [])
  assert.ok(home.$$('.awd-select-item').length > 0, '第一下照常展开')
  await optionKey('ArrowDown'); await optionKey('Enter')
  assert.equal(saves.length, 1, '用方向键挑过再按才算选')
  home.unmount()
})

test('输入框里：按住空格照常连打，按住回车不会反复开关', async () => {
  const e = await editing()
  await e.enter('client')
  const space = new window.KeyboardEvent('keydown', { key: ' ', bubbles: true, cancelable: true, repeat: true })
  e.input().dispatchEvent(space)
  assert.equal(space.defaultPrevented, false)
  const enter = new window.KeyboardEvent('keydown', { key: 'Enter', bubbles: true, cancelable: true, repeat: true })
  e.input().dispatchEvent(enter); await settle()
  assert.ok(enter.defaultPrevented && e.input())
  e.home.unmount()
})

test('键盘连按两下、或按住「标为完成」：只算完成，不会接着撤销；过了保护期键盘撤销照常，鼠标随时可以撤', async () => {
  for (const act of [async () => { await hold('Enter', 0); await hold('Enter', 0) }, async () => hold('Enter')]) {
    const world = backend({ tasks: TWO() })
    const pane = await open(world)
    pane.$('.next-complete').focus()
    await act()
    assert.deepEqual(world.db.tasks.map((t) => t.status), ['DONE', 'OPEN'])
    assert.equal(document.activeElement, pane.$('.next-undo-btn'))
    cool(pane)
    await hold('Enter', 0)
    assert.equal(world.db.tasks[0].status, 'OPEN')
    pane.unmount()
  }
  const long = backend({ tasks: TWO() })
  const pane = await open(long)
  pane.$('.next-complete').focus(); await hold('Enter', 0)
  cool(pane) // 按住超过保护期
  const more = new window.KeyboardEvent('keydown', { key: 'Enter', bubbles: true, cancelable: true, repeat: true })
  document.activeElement.dispatchEvent(more)
  assert.ok(more.defaultPrevented)
  clickUndo(pane); await settle()
  assert.equal(long.db.tasks[0].status, 'OPEN')
  pane.unmount()
})

test('事项类型保存失败、选择框带着新值还回来：再选同一项就是重试，不是放弃', async () => {
  const e = await matterEditing({ client: '甲', counterparty: '乙', matterType: '公司治理', openedAt: 'y' }, true)
  e.row().focus(); e.row().click(); await settle()
  await optionKey('ArrowDown'); await optionKey('ArrowDown'); await optionKey('Enter')
  assert.equal(e.saves.length, 1)
  assert.equal(document.activeElement, e.trigger())
  await optionKey('Enter'); looked(e.home); await optionKey('Enter')
  assert.deepEqual(e.saves.map((x) => x[1]), ['资本市场证券', '资本市场证券'])
  assert.equal(e.trigger(), null)
  assert.equal(document.activeElement, e.row())
  e.home.unmount()
})

test('刷新失败之后把正在改的那一格存下来：错误行留着、编辑入口不恢复，并整份重取；重取成功才恢复', async () => {
  const world = backend({ profile: { client: '甲', counterparty: '乙', matterType: 'x', openedAt: 'y' } })
  const good = world.api.getProjectProfile
  const home = await feed({ app: loadApp({ api: world.api }) })
  home.$('.profile-edit-btn').click(); await settle()
  home.$('[data-field="client"]').click(); await settle()
  let reads = 0
  let fail = () => {}
  world.api.getProjectProfile = () => { reads++; return new Promise((_, reject) => { fail = () => reject(new Error('net')) }) }
  home.vm().refresh(); fail(); await settle()
  world.db.fields.counterparty = '同事改过的'
  const type = (v) => { const box = home.$('.profile-field-input'); box.value = v; box.dispatchEvent(new window.Event('input', { bubbles: true })); box.dispatchEvent(new window.Event('blur')) }
  type('新客户'); await settle()
  assert.equal(world.db.fields.client, '新客户')
  assert.equal(reads, 2, '存完整份重取一次')
  assert.ok(home.$('.awd-inline-error'), '重取还没回来，错误先不撤')
  fail(); await settle()
  assert.ok(home.$('.awd-inline-error'))
  assert.match(home.text(), /新客户/)
  home.$('[data-field="counterparty"]').click(); await settle()
  assert.equal(home.$('.profile-field-input'), null, '另一格还是旧值，打不开')
  home.$('.profile-done-btn').click(); await settle()
  assert.equal(home.$('.profile-edit-btn'), null)
  world.api.getProjectProfile = good
  home.$('.awd-inline-error').click(); await settle()
  assert.match(home.text(), /新客户.*同事改过的/)
  assert.ok(home.$('.profile-edit-btn'))
  home.unmount()
  // 平时保存不多发请求
  const calm = backend({ profile: { client: '甲' } })
  const quiet = loadApp({ api: calm.api })
  await quiet.load('utils/projectOverviewStore.js').loadOverviewPart(3, 'profile'); await quiet.load('components/project-home/profileWrites.js').saveField(3, 'client', '乙', '甲'); await settle()
  assert.deepEqual(calm.db.log, ['getProfile', 'save'])
})

test('错误行上的按钮不管是「重试」「刷新」还是「登录」，点了都会重新取（左栏与主列）', async () => {
  for (const [error, label] of [[{ message: 'timeout' }, '重试'], [{ message: 'x', code: 4090 }, '刷新'], [{ message: 'x', code: 4010 }, '登录']]) {
    const world = backend({ files: [file(1)] })
    const good = { ...world.api }
    let reads = 0
    const app = loadApp({ api: world.api, real: ['components/AwdInlineError.vue'] })
    world.api.getProjectProfile = async () => { reads++; throw Object.assign(new Error(error.message), error) }
    const home = await feed({ app })
    const pane = mount(app.load('components/project-home/ProjectNextPane.vue').default, lawyer)
    await settle()
    for (const at of [home, pane]) {
      const button = at.$('.awd-inline-error-btn')
      assert.equal(button.textContent.trim(), label)
      const before = reads
      button.click(); await settle()
      assert.ok(reads > before, label)
    }
    Object.assign(world.api, good)
    home.unmount(); pane.unmount()
  }
})

test('键盘按「重试」读到之后，焦点到编辑入口；还没读到就留在错误行；刷新失败收走编辑入口时，焦点到「重试」', async () => {
  const world = backend({ profile: { client: '甲' } })
  const good = world.api.getProjectProfile, bad = async () => { throw new Error('net') }
  const home = await feed({ app: loadApp({ api: world.api }) })
  const retry = () => home.$('.awd-inline-error [tabindex="0"]')
  home.$('.profile-edit-btn').focus()
  world.api.getProjectProfile = bad
  home.vm().refresh(); await settle()
  assert.equal(document.activeElement, retry())
  retry().click(); await settle()
  assert.equal(document.activeElement, retry())
  world.api.getProjectProfile = good
  retry().click(); await settle()
  assert.equal(document.activeElement, home.$('.profile-edit-btn'))
  // 焦点在别处的不抢
  document.activeElement.blur()
  world.api.getProjectProfile = bad
  home.vm().refresh(); await settle()
  assert.equal(document.activeElement, document.body)
  world.api.getProjectProfile = good
  mouseClick(home.$('.awd-inline-error')); await settle()
  assert.equal(document.activeElement, document.body)
  home.unmount()
})

test('案子里只有这一件事：键盘完成再撤销，焦点回到主角的标题，不掉到页面开头', async () => {
  for (const world of [{ tasks: [{ id: 1, title: 'A', dueDate: key(0) }] }, { nextStep: '手填' }]) {
    const pane = await open(backend(world))
    pane.$('.next-complete').focus(); await hold('Enter', 0)
    assert.equal(document.activeElement, pane.$('.next-undo-btn'))
    cool(pane)
    await hold('Enter', 0)
    assert.equal(document.activeElement, pane.$('.next-hero-title'))
    pane.unmount()
  }
})

/** 面板之外的一个输入框，当作对话框 */
function chatBox() {
  const box = document.createElement('textarea'); document.body.append(box)
  return box
}

test('撤销、完成还没返回时去对话框打字：返回之后焦点不被抢回来；没去别处的照常交接', async () => {
  const chat = chatBox()
  const world = backend({ nextStep: '手填', tasks: [{ id: 2, title: 'B', dueDate: key(9) }] })
  const pane = await open(world)
  pane.$('.next-complete').focus(); await hold('Enter', 0)
  const restore = world.api.restoreProjectNextStep
  let release
  world.api.restoreProjectNextStep = async (...a) => { await new Promise((r) => { release = r }); return restore(...a) }
  pane.$('.next-undo-btn').focus(); clickUndo(pane); await settle()
  chat.focus()
  release(); await settle()
  assert.equal(world.db.fields.nextStep, '手填')
  assert.equal(document.activeElement, chat)
  pane.unmount()

  const other = backend({ tasks: TWO() })
  const p2 = await open(other)
  p2.$('.next-complete').focus(); p2.$('.next-complete').click(); chat.focus() // 键盘完成的同一拍里焦点就走了
  await settle()
  assert.equal(document.activeElement, chat)
  p2.unmount(); chat.remove()
})

test('点「重试」之后去对话框打字：读到了也不把焦点抢到编辑入口', async () => {
  const chat = chatBox()
  const world = backend({ profile: { client: '甲' } })
  const good = world.api.getProjectProfile
  world.api.getProjectProfile = async () => { throw new Error('net') }
  const home = await feed({ app: loadApp({ api: world.api }) })
  let release
  world.api.getProjectProfile = async () => { await new Promise((r) => { release = r }); return good() }
  const retry = home.$('.awd-inline-error [tabindex="0"]')
  retry.focus(); retry.click(); await settle()
  chat.focus(); release(); await settle()
  assert.ok(home.$('.profile-edit-btn'))
  assert.equal(document.activeElement, chat)
  home.unmount(); chat.remove()
})

test('左栏的下一步存到一半去对话框打字，回来发现别人改过：提示照给，焦点不抢——不会被接着的回车当成「用我的替换」', async () => {
  const chat = chatBox()
  const gate = {}
  const e = await editing({ hold: gate })
  await e.enter('nextStep')
  e.type('我写的'); e.world.db.fields.nextStep = '同事刚写的'
  chat.focus(); e.input()?.dispatchEvent(new window.Event('blur')); await settle()
  gate.release(); await settle()
  assert.ok(e.home.$('.profile-conflict'))
  assert.equal(document.activeElement, chat)
  assert.deepEqual(e.saves, [])
  e.home.unmount(); chat.remove()
})

test('键盘连按两下、或按住「撤销」：只撤销，不会接着又完成；过了保护期照常', async () => {
  for (const act of [async () => { await hold('Enter', 0); await hold('Enter', 0) }, async () => hold('Enter')]) {
    const world = backend({ nextStep: '手填' })
    const pane = await open(world)
    pane.$('.next-complete').focus(); await hold('Enter', 0)
    cool(pane)
    await act()
    assert.equal(world.db.fields.nextStep, '手填')
    assert.equal(pane.$('.next-undo'), null)
    assert.equal(document.activeElement, pane.$('.next-hero-title'), '不落在会写数据的按钮上')
    cool(pane)
    pane.$('.next-complete').focus(); await hold('Enter', 0)
    assert.equal(world.db.fields.nextStep, '')
    pane.unmount()
  }
})

// ---- 防误触：按后果写，最终的数据只变一次 ----
/** 三种误触。按住 1 秒：第一下，约 0.5 秒后开始、每 33 毫秒一次的重复 */
const SLIPS = {
  键盘连按两下: async (ctx, el) => { el.focus(); await hold('Enter', 0); ctx.mock.timers.tick(120); await hold('Enter', 0) },
  '按住 1 秒多': async (ctx, el) => {
    el.focus(); await hold('Enter', 0)
    ctx.mock.timers.tick(500)
    for (let i = 0; i < 30; i++) {
      const at = document.activeElement
      const down = new window.KeyboardEvent('keydown', { key: 'Enter', bubbles: true, cancelable: true, repeat: true })
      at.dispatchEvent(down)
      if (at.tagName === 'BUTTON' && !down.defaultPrevented) at.click()
      ctx.mock.timers.tick(33); await settle()
    }
  },
  鼠标双击: async (ctx, el, again) => { mouseClick(el); await settle(); ctx.mock.timers.tick(120); const next = again(); if (next) mouseClick(next); await settle() },
}
for (const [slip, act] of Object.entries(SLIPS)) {
  test(`${slip}：标为完成、行内勾选、撤销，最终都只变一次——不会把下一件也完成，不会完成后又撤销、撤销后又完成`, async (ctx) => {
    ctx.mock.timers.enable({ apis: ['setTimeout', 'Date'], now: Date.now() })
    const four = () => backend({ tasks: [0, 1, 2, 3].map((n) => ({ id: n + 1, title: 'T' + n, dueDate: key(n) })) })
    const done = (w) => w.db.tasks.filter((t) => t.status === 'DONE').map((t) => t.id)
    // 主角：第二下落在顶上来的下一件的同一个按钮上（键盘时落在「撤销」上）
    const a = four(), pa = await open(a)
    await act(ctx, pa.$('.next-complete'), () => pa.$('.next-complete'))
    assert.deepEqual(done(a), [1])
    // 完成之后立刻点「撤销」同样不算；过了保护期才算
    ctx.mock.timers.tick(1300)
    const undoIt = async () => act(ctx, pa.$('.next-undo-btn'), () => pa.$('.next-complete'))
    if (pa.$('.next-undo-btn')) { a.db.log.length = 0; await undoIt(); assert.deepEqual(done(a), []); assert.deepEqual(a.db.log.filter((x) => x.startsWith('update')), ['update:OPEN']) }
    pa.unmount()
    // 行内勾选：第二下落在补上来的那一行
    const b = four(), pb = await open(b)
    await act(ctx, pb.$('[data-row-key="task-2"] .next-check'), () => pb.$('[data-row-key="task-3"] .next-check'))
    assert.deepEqual(done(b), [2])
    pb.unmount()
    // 手填的下一步：完成只清空一次、只记一条；撤销只写回一次
    const c = backend({ nextStep: '手填', tasks: [{ id: 2, title: 'B', dueDate: key(9) }] }), pc = await open(c)
    c.db.log.length = 0
    await act(ctx, pc.$('.next-complete'), () => pc.$('.next-complete'))
    assert.deepEqual(writes(c), ['complete'])
    ctx.mock.timers.tick(1300)
    c.db.log.length = 0
    await act(ctx, pc.$('.next-undo-btn'), () => pc.$('.next-complete'))
    assert.equal(c.db.fields.nextStep, '手填')
    assert.deepEqual(writes(c), ['restore'])
    pc.unmount()
    ctx.mock.timers.reset()
  })

  test(`${slip}：在左栏任何入口都不会存下没选过的事项类型`, async (ctx) => {
    ctx.mock.timers.enable({ apis: ['setTimeout', 'Date'], now: Date.now() })
    for (const [profile, start] of [[{ client: '甲', counterparty: '乙', openedAt: 'y' }, '.profile-edit-btn'], [{ client: '甲', counterparty: '乙', openedAt: 'y', nextStep: 'z' }, '[data-field="matterType"]'], [{ client: '甲', counterparty: '乙', openedAt: 'y' }, '.awd-select-trigger']]) {
      const world = backend({ profile })
      const saves = [], save = world.api.saveProjectProfileField
      world.api.saveProjectProfileField = async (...a) => { saves.push(a); return save(...a) }
      const home = await feed({ app: loadApp({ api: world.api, real: ['components/AwdSelect.vue'] }) })
      if (start !== '.profile-edit-btn') { home.$('.profile-edit-btn').click(); await settle() }
      if (start.startsWith('[data')) { await optionKey('Enter'); await optionKey('Escape'); ctx.mock.timers.tick(700) }
      // 鼠标的第二下：展开之后落在遮罩上
      await act(ctx, home.$(start), () => home.$('.awd-select-mask') || home.$('.awd-select-trigger'))
      assert.deepEqual(saves, [], start)
      home.unmount()
    }
    ctx.mock.timers.reset()
  })
}

test('写动作在途时不接受第二个：完成没回来之前点不了撤销、也勾不了别的；回来再过 0.6 秒才行，撤销条从能撤时起算 6 秒', async (ctx) => {
  ctx.mock.timers.enable({ apis: ['setTimeout', 'Date'], now: Date.now() })
  const world = backend({ tasks: TWO() })
  const update = world.api.updateTask
  let release
  world.api.updateTask = async (...a) => { await new Promise((r) => { release = r }); return update(...a) }
  const pane = await open(world)
  mouseClick(pane.$('.next-complete')); await settle()
  ctx.mock.timers.tick(7000)
  mouseClick(pane.$('.next-undo-btn')); mouseClick(pane.$('.next-complete')); await settle()
  release(); await settle()
  assert.deepEqual(world.db.log.filter((x) => x.startsWith('update')), ['update:DONE'])
  ctx.mock.timers.tick(599); mouseClick(pane.$('.next-undo-btn')); await settle()
  assert.equal(world.db.tasks[0].status, 'DONE')
  ctx.mock.timers.tick(1); mouseClick(pane.$('.next-undo-btn')); await settle(); release(); await settle()
  assert.equal(world.db.tasks[0].status, 'OPEN')
  pane.unmount()
  ctx.mock.timers.reset()
})

test('按住不放在其余按钮上也只算第一下：添加任务、错误行的重试、编辑入口', async () => {
  const pane = await open(backend({ tasks: TWO() }))
  pane.$('.next-tasks .next-add-task').focus(); await hold('Enter')
  assert.equal(pane.emitted.filter((e) => e[0] === 'open-task').length, 1)
  pane.unmount()
  const world = backend()
  let reads = 0
  world.api.getProjectProfile = async () => { reads++; throw new Error('net') }
  const app = loadApp({ api: world.api, real: ['components/AwdInlineError.vue'] })
  const home = await feed({ app })
  home.$('.awd-inline-error-btn').focus()
  const before = reads
  await hold('Enter')
  assert.equal(reads, before + 1)
  home.unmount()
})

// ---- 档案第一次就读不到时的主列 ----
test('档案读失败：没有到点的任务就不立主角（不拿以后的任务、最近的文件顶上），错误行在、列表照列；读到之后按正常规则', async () => {
  for (const [what, seed, rows] of [
    ['只有以后的任务', { tasks: [{ id: 1, title: 'A', dueDate: key(8) }, { id: 2, title: 'B', dueDate: key(9) }] }, { tasks: 2, files: 0, hero: 'next' }],
    ['只有文件', { files: [file(1), file(2)] }, { tasks: 0, files: 2, hero: 'next' }],
  ]) {
    for (const homeOpen of [true, false]) {
      const world = backend({ ...seed, nextStep: '手填' })
      const good = world.api.getProjectProfile
      world.api.getProjectProfile = async () => { throw new Error('net') }
      const pane = await open(world, { homeOpen })
      assert.equal(pane.$('.next-hero'), null, what)
      assert.ok(pane.$('.awd-inline-error'), what + '：左栏开没开都要说')
      assert.equal(pane.$$('.next-task-row').length, rows.tasks)
      assert.equal(pane.$$('.next-file-row').length, rows.files)
      if (rows.tasks) assert.equal(pane.$('.next-tasks .next-group-title').textContent.trim(), '任务')
      if (rows.files) assert.equal(pane.$('.next-files .next-group-title').textContent.trim(), '最近文件')
      assert.equal(pane.$('.next-drop:not(.is-strip)'), null)
      world.api.getProjectProfile = good
      pane.$('.awd-inline-error').click(); await settle()
      assert.equal(pane.$('.next-hero').dataset.hero, rows.hero)
      assert.equal(pane.$('.awd-inline-error'), null)
      pane.unmount()
    }
  }
})

test('档案读失败、有到点的任务：主角是它；左栏概览正开着说这条时中间不重复，否则照说；任务、文件自己的错误不受影响', async () => {
  const seed = () => ({ tasks: TWO(), files: [file(1)] })
  const shows = async (props, broken = {}) => {
    const world = backend({ ...seed(), ...broken })
    world.api.getProjectProfile = async () => { throw new Error('net') }
    const pane = await open(world, props)
    const got = [heroOf(pane), !!pane.$('.awd-inline-error')]
    pane.unmount()
    return got
  }
  assert.deepEqual(await shows({ homeOpen: true }), ['A', false])
  assert.deepEqual(await shows({ homeOpen: false }), ['A', true])
  assert.deepEqual(await shows({ homeOpen: true, provisional: true }), ['A', true], '身份没确认时左栏什么都不说')
  assert.deepEqual(await shows({ homeOpen: true }, { fail: { files: true } }), ['A', true], '文件读不到仍要说')
})

// ---- 第二批误触：按钮底下换了东西 ----
const statuses = (w) => w.db.tasks.filter((t) => t.status === 'DONE').map((t) => t.id)
const EIGHT = () => Array.from({ length: 8 }, (_, i) => ({ id: i + 1, title: 'T' + i, dueDate: key(5 + i) }))

test('「查看全部」连按两下或双击：不会完成刚露出来的任务；焦点落在新露出第一行的主体上', async () => {
  for (const by of ['键盘', '鼠标']) {
    const world = backend({ tasks: EIGHT() })
    const pane = await open(world)
    const all = pane.$('.next-tasks .next-view-all')
    all.focus()
    if (by === '键盘') { await hold('Enter', 0); await hold('Enter', 0) } else {
      mouseClick(all); await settle()
      assert.ok(pane.$('[data-row-key="task-7"]'))
      mouseClick(pane.$('[data-row-key="task-7"] .next-check')); await settle()
    }
    assert.deepEqual(statuses(world), [])
    if (by === '鼠标') assert.equal(document.activeElement, pane.$('[data-row-key="task-7"] .next-row-main'))
    // 收起那一下同样
    cool(pane); mouseClick(pane.$('.next-tasks .next-view-all')); await settle()
    mouseClick(pane.$('[data-row-key="task-2"] .next-check')); await settle()
    assert.deepEqual(statuses(world), [])
    cool(pane); mouseClick(pane.$('[data-row-key="task-2"] .next-check')); await settle()
    assert.deepEqual(statuses(world), [2])
    pane.unmount()
  }
})

test('列表行：完成失败、或撤销之后，焦点回到那一行的主体；接着按回车是打开那件任务，不会完成主角', async () => {
  for (const [name, row] of [['失败', 'task-2'], ['撤销', 'task-2'], ['失败', 'next'], ['撤销', 'next']]) {
    const world = backend({ tasks: TWO(), nextStep: '手填', fail: name === '失败' ? { 'update:DONE': true, complete: true } : {} })
    const pane = await open(world)
    pane.$(`[data-row-key="${row}"] .next-check`).focus(); await hold('Enter', 0)
    if (name === '撤销') { cool(pane); assert.equal(document.activeElement, pane.$('.next-undo-btn')); await hold('Enter', 0) }
    assert.equal(document.activeElement, pane.$(`[data-row-key="${row}"] .next-row-main`), name + row)
    cool(pane); await hold('Enter', 0)
    assert.deepEqual(statuses(world), [])
    assert.equal(world.db.fields.nextStep, '手填')
    pane.unmount()
  }
})

test('程序移动焦点只有「完成后到撤销」一处落在会写数据的按钮上：只剩主角时回到标题', async () => {
  const pane = await open(backend({ tasks: [{ id: 1, title: 'A', dueDate: key(0) }] }))
  pane.$('.next-complete').focus(); await hold('Enter', 0)
  cool(pane); await hold('Enter', 0)
  assert.equal(document.activeElement, pane.$('.next-hero-title'))
  const src = readFileSync(new URL('../../src/components/project-home/ProjectNextPane.vue', import.meta.url), 'utf8')
  assert.equal((src.match(/undoButton\.focus\(\)/g) || []).length, 1)
  assert.doesNotMatch(src.slice(src.indexOf('focusBack(bar) {'), src.indexOf('// ---- 主角块里的其余动作')), /next-hero-actions|next-check|next-complete/)
  pane.unmount()
})

test('左栏保存失败：同一个字段后来又存成了、或他正在改别的，就不把旧的还回来', async () => {
  const setup = async () => {
    const world = backend({ profile: { client: '甲', counterparty: '乙', matterType: 'x', openedAt: 'y' } })
    const save = world.api.saveProjectProfileField, waits = []
    world.api.saveProjectProfileField = (...a) => new Promise((resolve, reject) => waits.push({ ok: () => save(...a).then(resolve), fail: () => reject(new Error('net')) }))
    const app = loadApp({ api: world.api })
    const home = await feed({ app })
    home.$('.profile-edit-btn').click(); await settle()
    const edit = async (field, v) => { home.$(`[data-field="${field}"]`).click(); await settle(); const box = home.$('.profile-field-input'); box.value = v; box.dispatchEvent(new window.Event('input', { bubbles: true })); return box }
    const leave = async () => { home.$('.profile-field-input').dispatchEvent(new window.Event('blur')); await settle() }
    return { world, app, home, waits, edit, leave }
  }
  // 又存了一次更新的：两次按先后落地，旧的失败不还原
  const a = await setup()
  await a.edit('client', '第一次'); await a.leave()
  await a.edit('client', '第二次'); await a.leave()
  assert.equal(a.waits.length, 1, '排队：前一个没回来，后一个先不发')
  a.waits[0].fail(); await settle()
  a.waits[1].ok(); await settle()
  assert.equal(a.home.$('.profile-field-input'), null)
  assert.equal(a.world.db.fields.client, '第二次')
  assert.deepEqual(a.app.toasts, [], '他已经写了更新的，也存成了')
  a.home.unmount()
  // 正在改别的：不切走，字还在
  const b = await setup()
  await b.edit('client', '新客户'); await b.leave()
  const box = await b.edit('counterparty', '改到一半')
  b.waits[0].fail(); await settle()
  assert.equal(b.home.$('.profile-field-input'), box)
  assert.equal(box.value, '改到一半')
  assert.deepEqual(b.app.toasts, ['保存失败'])
  // 再打开那一格时还给他；点开看一眼就离开不写
  await b.leave(); b.waits[1].ok(); await settle()
  b.home.$('[data-field="client"]').click(); await settle()
  assert.equal(b.home.$('.profile-field-input').value, '新客户')
  await b.leave()
  assert.equal(b.waits.length, 2)
  b.home.unmount()
})

test('左栏保存失败时他已经去对话框打字：字还回来，但不聚焦、没动过就离开也不自动重存；动过才算', async () => {
  const chat = chatBox()
  const e = await editing({ fail: true })
  await e.enter('client'); e.type('新值')
  const box = e.input()
  chat.focus(); box.dispatchEvent(new window.Event('blur')); await settle()
  assert.equal(e.saves.length, 1)
  assert.equal(e.input().value, '新值')
  assert.equal(e.home.vm().$refs.profileHeader.takeFocus, false, 'uni 的 input 靠 :focus 聚焦')
  assert.equal(document.activeElement, chat)
  e.input().dispatchEvent(new window.Event('blur')); await settle()
  assert.equal(e.saves.length, 1)
  assert.equal(e.input().value, '新值')
  e.type('再改'); e.input().dispatchEvent(new window.Event('blur')); await settle()
  assert.equal(e.saves.length, 2)
  e.home.unmount(); chat.remove()
})

test('左栏改着下一步，直接点主角的「标为完成」：等那次保存落地再判断，新写的一个字都不丢', async () => {
  const world = backend({ nextStep: '旧的', profile: { client: '甲', counterparty: '乙', matterType: 'x', openedAt: 'y' } })
  const save = world.api.saveProjectProfileField
  let release
  world.api.saveProjectProfileField = async (...a) => { await new Promise((r) => { release = r }); return save(...a) }
  const pane = await open(world)
  const home = await feed(pane)
  home.$('.profile-edit-btn').click(); await settle()
  home.$('[data-field="nextStep"]').click(); await settle()
  const box = home.$('textarea.profile-field-input')
  box.value = '刚写的新内容'; box.dispatchEvent(new window.Event('input'))
  box.dispatchEvent(new window.Event('blur')) // 按下鼠标那一刻
  mouseClick(pane.$('.next-complete')); await settle()
  release(); await settle(); await settle()
  assert.equal(world.db.fields.nextStep, '刚写的新内容')
  assert.equal(world.db.tasks.length, 0)
  assert.equal(pane.$('.next-undo').textContent.trim(), '下一步已被更新，没有标为完成')
  assert.equal(heroOf(pane), '刚写的新内容')
  pane.unmount(); home.unmount()
})

test('打完最后几个字马上离开：uni 的 input 事件被节流掉了，也以失焦带来的值为准', async () => {
  const e = await editing()
  await e.enter('client')
  e.type('甲公')
  const blur = new window.Event('blur'); Object.defineProperty(blur, 'detail', { value: { value: '甲公司' } })
  e.input().dispatchEvent(blur); await settle()
  assert.deepEqual(e.saves, [['client', '甲公司']])
  await e.enter('nextStep')
  e.input().value = '整句话' // 原生多行框：值在 target 上
  e.input().dispatchEvent(new window.Event('blur')); await settle()
  assert.deepEqual(e.saves.at(-1), ['nextStep', '整句话'])
  e.home.unmount()
})

test('只差首尾空格不算改动：字段行上连按两下空格，推算的立项时间不会变成用户填写', async () => {
  for (const how of ['Enter', 'blur']) {
    const e = await editing()
    await e.enter('openedAt')
    e.type(' 2026-12-22 ')
    if (how === 'Enter') await pressKey('Enter'); else { e.input().dispatchEvent(new window.Event('blur')); await settle() }
    assert.deepEqual(e.saves, [])
    await e.enter('client')
    e.type(' 甲方 '); await pressKey('Enter')
    assert.equal(e.saves.length, 1, '真改了的照存')
    e.home.unmount()
  }
})

test('任务弹窗：开着时主列一律不写；关上后 0.6 秒内也不写——双击「取消」的第二下穿不到底下', async (ctx) => {
  ctx.mock.timers.enable({ apis: ['setTimeout', 'Date'], now: Date.now() })
  const world = backend({ tasks: TWO() })
  const pane = await open(world)
  pane.state.dialogOpen = true; await settle()
  ctx.mock.timers.tick(5000)
  for (const s of ['.next-complete', '.next-task-row .next-check']) { pane.$(s).focus(); await hold('Enter', 0); mouseClick(pane.$(s)); await settle() }
  assert.deepEqual(statuses(world), [])
  pane.state.dialogOpen = false; await settle()
  ctx.mock.timers.tick(300); mouseClick(pane.$('.next-complete')); await settle()
  assert.deepEqual(statuses(world), [])
  ctx.mock.timers.tick(300); mouseClick(pane.$('.next-complete')); await settle()
  assert.deepEqual(statuses(world), [1])
  pane.unmount()
  ctx.mock.timers.reset()
})

test('主角换人、撤销条消失、换项目：都冷却 0.6 秒', async (ctx) => {
  ctx.mock.timers.enable({ apis: ['setTimeout', 'Date'], now: Date.now() })
  const world = backend({ tasks: [{ id: 5, title: '后来的', dueDate: key(3) }] })
  const pane = await open(world)
  const blocked = async (why) => {
    const n = statuses(world).length
    ctx.mock.timers.tick(590); mouseClick(pane.$('.next-complete')); await settle()
    assert.equal(statuses(world).length, n, why)
    ctx.mock.timers.tick(20); mouseClick(pane.$('.next-complete')); await settle()
    assert.equal(statuses(world).length, n + 1, why + '：过后照常')
  }
  ctx.mock.timers.tick(5000)
  world.db.tasks.push({ id: 6, projectId: 3, title: '别处刚加的急事', dueDate: key(0), status: 'OPEN' })
  pane.app.load('utils/taskStore.js').noteTasksChangedElsewhere(); await settle()
  assert.equal(heroOf(pane), '别处刚加的急事')
  await blocked('主角换人')
  ctx.mock.timers.tick(5400); await settle()
  assert.ok(pane.$('.next-undo'))
  ctx.mock.timers.tick(620); await settle()
  assert.equal(pane.$('.next-undo'), null)
  world.db.tasks.push({ id: 7, projectId: 3, title: 'x', dueDate: key(4), status: 'OPEN' })
  await blocked('撤销条消失')
  pane.unmount()

  const other = backend({ tasks: TWO() })
  other.api.getProjectTasks = async (pid) => ({ data: { tasks: other.db.tasks.map((t) => ({ ...t, projectId: pid, id: pid * 10 + t.id })) } })
  let sent = 0
  other.api.updateTask = async (id, patch) => { sent++; return { data: { id, projectId: 4, title: 'x', dueDate: key(0), ...patch } } }
  const p2 = await open(other)
  ctx.mock.timers.tick(5000)
  p2.state.projectId = 4; await settle()
  mouseClick(p2.$('.next-complete')); await settle()
  assert.equal(sent, 0, '新项目第一次画出来')
  ctx.mock.timers.tick(610); mouseClick(p2.$('.next-complete')); await settle()
  assert.equal(sent, 1)
  p2.unmount()
  ctx.mock.timers.reset()
})

/** 宿主的弹窗：一开就聚焦标题框，标题框里的回车是保存整张表单，另有 Ctrl+回车（真 TaskDialog / MentionInput 就是这两条路） */
function fakeDialog(pane) {
  const saves = []
  const box = document.createElement('textarea')
  box.addEventListener('keydown', (e) => { if (e.key === 'Enter' && !e.shiftKey && !e.defaultPrevented) saves.push('回车') })
  const onWindow = (e) => { if (e.key === 'Enter' && (e.ctrlKey || e.metaKey)) saves.push('Ctrl+回车') }
  return {
    saves,
    open: () => { document.body.append(box); window.addEventListener('keydown', onWindow, true); box.focus(); pane.state.dialogOpen = true },
    close: () => { box.remove(); window.removeEventListener('keydown', onWindow, true); pane.state.dialogOpen = false },
  }
}

test('在标题、行、「添加任务」上连按或按住回车：打开弹窗，但什么都没改就不会把整张表单存一遍；动过手再按才算', async (ctx) => {
  ctx.mock.timers.enable({ apis: ['setTimeout', 'Date'], now: Date.now() })
  const key1 = (type, over = {}) => document.activeElement.dispatchEvent(new window.KeyboardEvent(type, { key: 'Enter', bubbles: true, cancelable: true, ...over }))
  for (const s of ['.next-hero-title.is-link', '.next-task-row .next-row-main', '.next-tasks .next-add-task']) {
    const world = backend({ tasks: TWO() })
    let dialog
    const app = loadApp({ api: world.api })
    const pane = mount(app.load('components/project-home/ProjectNextPane.vue').default, lawyer, { 'open-task': () => dialog.open() })
    dialog = fakeDialog(pane)
    await settle()
    pane.$(s).focus(); await hold('Enter', 0)
    key1('keydown'); key1('keydown', { ctrlKey: true })
    assert.deepEqual(dialog.saves, [], s + '：连按两下')
    ctx.mock.timers.tick(2000); key1('keydown', { repeat: true })
    assert.deepEqual(dialog.saves, [], s + '：一直按着没松')
    key1('keyup'); key1('keydown')
    assert.deepEqual(dialog.saves, [], s + '：什么都没改就按回车，不存')
    key1('keydown', { key: 'a' }); key1('keydown')
    assert.deepEqual(dialog.saves, ['回车'], s + '：打过字再按才存')
    dialog.close(); await settle()
    // 关上就摘除：别处打开的弹窗不受影响
    dialog.saves.length = 0; dialog.open(); key1('keydown')
    assert.deepEqual(dialog.saves, ['回车'])
    dialog.close(); pane.unmount()
  }
  // 宿主没有开弹窗：过一会儿自己摘掉
  const lone = await open(backend({ tasks: TWO() }))
  lone.$('.next-hero-title.is-link').click()
  ctx.mock.timers.tick(700)
  const press = new window.KeyboardEvent('keydown', { key: 'Enter', bubbles: true, cancelable: true, repeat: true })
  document.body.dispatchEvent(press)
  assert.equal(press.defaultPrevented, false)
  lone.unmount()
  ctx.mock.timers.reset()
})

test('「撤销」上连按两下回车（间隔 120、350 毫秒）：任务保持未完成，不打开文件、不打开弹窗；焦点在主角标题，过后照常', async (ctx) => {
  ctx.mock.timers.enable({ apis: ['setTimeout', 'Date'], now: Date.now() })
  for (const gap of [120, 350]) {
    const world = backend({ tasks: [{ id: 1, title: 'A', dueDate: key(0), files: [{ fileId: 5, fileName: '03-签收单.docx' }] }, { id: 2, title: 'B', dueDate: key(1) }], files: [file(1)] })
    const pane = await open(world)
    assert.ok(pane.$('.next-open'))
    pane.$('.next-complete').focus(); await hold('Enter', 0)
    ctx.mock.timers.tick(1300)
    world.db.log.length = 0
    await hold('Enter', 0)
    assert.equal(document.activeElement, pane.$('.next-hero-title'))
    ctx.mock.timers.tick(gap)
    await hold('Enter', 0)
    assert.deepEqual(statuses(world), [])
    assert.deepEqual(world.db.log.filter((x) => x.startsWith('update')), ['update:OPEN'])
    assert.deepEqual(pane.emitted, [])
    ctx.mock.timers.tick(700); await hold('Enter', 0)
    assert.equal(pane.emitted[0][0], 'open-task')
    pane.unmount()
  }
  ctx.mock.timers.reset()
})

test('冷却期内主列哪儿都点不动：打开文件、标题、任务行、文件行、对话行、「查看全部」、新建文档；过后都照常', async () => {
  const pane = await open(backend({ tasks: [{ id: 1, title: 'A', dueDate: key(0), files: [{ fileId: 5, fileName: 'x.docx' }] }, ...EIGHT().map((t) => ({ ...t, id: t.id + 10 }))], files: [1, 2, 3, 4, 5, 6, 7].map((n) => file(n)), conversations: [{ conversationId: 'c', title: '咨询' }] }))
  const spots = ['.next-open', '.next-hero-title', '.next-task-row .next-row-main', '.next-file-row .next-row-main', '.next-conversation-row .next-row-main', '.next-files .next-view-all', '.next-new-doc', '.next-tasks .next-add-task', '.next-tasks .next-view-all']
  const guard = () => pane.vm().$.ctx.guard
  guard().cool()
  const rows = pane.$$('.next-task-row').length
  for (const s of spots) { mouseClick(pane.$(s)); pane.$(s).click() }
  await settle()
  assert.deepEqual(pane.emitted, [])
  assert.equal(pane.$$('.next-task-row').length, rows)
  for (const s of spots) { guard().until = 0; mouseClick(pane.$(s)); await settle() }
  assert.deepEqual(pane.emitted.map((e) => e[0]), ['open-file', 'open-task', 'open-task', 'open-file', 'open-conversation', 'view-all', 'new-document', 'open-task'])
  assert.ok(pane.$$('.next-task-row').length > rows)
  pane.unmount()
})

test('新建文档：连按两下、按住不放都不会选中菜单第一项；松开再按才算；菜单以外的回车不受影响', async (ctx) => {
  ctx.mock.timers.enable({ apis: ['setTimeout', 'Date'], now: Date.now() })
  const picked = []
  const menu = document.createElement('div')
  menu.setAttribute('role', 'menu'); menu.tabIndex = -1
  menu.addEventListener('keydown', (e) => { if (e.key === 'Enter') picked.push('Word') })
  const box = document.createElement('textarea')
  const pane = await open(backend({ tasks: TWO() }), {}, { 'new-document': () => { document.body.append(menu, box); menu.focus() } })
  const enter = (type, at, over = {}) => { const e = new window.KeyboardEvent(type, { key: 'Enter', bubbles: true, cancelable: true, ...over }); at.dispatchEvent(e); return e }
  pane.$('.next-new-doc').click()
  enter('keydown', menu)
  assert.equal(enter('keydown', box).defaultPrevented, false, '别处打字照常')
  for (let i = 0; i < 40; i++) { ctx.mock.timers.tick(50); enter('keydown', menu, { repeat: true }) }
  assert.deepEqual(picked, [], '按住两秒也不选')
  enter('keyup', menu); enter('keydown', menu)
  assert.deepEqual(picked, ['Word'])
  menu.remove(); box.remove(); pane.unmount()
  ctx.mock.timers.reset()
})

test('任务弹窗关上之后，别处的回车立刻照常（没动过弹窗里的东西也一样）', async () => {
  const world = backend({ tasks: TWO() })
  let dialog
  const app = loadApp({ api: world.api })
  const pane = mount(app.load('components/project-home/ProjectNextPane.vue').default, lawyer, { 'open-task': () => dialog.open() })
  dialog = fakeDialog(pane)
  await settle()
  pane.$('.next-hero-title.is-link').click(); await settle()
  const press = () => { const e = new window.KeyboardEvent('keydown', { key: 'Enter', bubbles: true, cancelable: true }); document.body.dispatchEvent(e); return e.defaultPrevented }
  assert.equal(press(), true, '弹窗刚打开')
  dialog.close(); await settle()
  assert.equal(press(), false)
  pane.unmount()
})

test('标为完成其实存进去了、只是回包丢了：不说失败，撤销条留着', async () => {
  const world = backend({ tasks: TWO() })
  const real = world.api.updateTask
  world.api.updateTask = async (...args) => { await real(...args); throw new Error('network') }
  const pane = await open(world)
  pane.$('.next-complete').click(); await settle(); await settle()
  assert.equal(statuses(world).length, 1)
  assert.ok(pane.$('.next-undo-btn'))
  assert.deepEqual(pane.app.toasts, [])
  pane.unmount()
})

test('换到一份读得慢的案卷：内容画出来的那一刻起再冷却 0.6 秒', async (ctx) => {
  ctx.mock.timers.enable({ apis: ['setTimeout', 'Date'], now: Date.now() })
  const world = backend({ tasks: TWO() })
  let sent = 0
  const pane = await open(world)
  world.api.getProjectTasks = async (pid) => { await new Promise((r) => setTimeout(r, 2000)); return { data: { tasks: [{ id: 41, projectId: pid, title: 'x', dueDate: key(0), status: 'OPEN' }] } } }
  world.api.updateTask = async (id, patch) => { sent++; return { data: { id, projectId: 4, title: 'x', dueDate: key(0), ...patch } } }
  pane.state.projectId = 4; await settle()
  ctx.mock.timers.tick(2000); await settle()
  mouseClick(pane.$('.next-complete')); await settle()
  assert.equal(sent, 0)
  ctx.mock.timers.tick(620); mouseClick(pane.$('.next-complete')); await settle()
  assert.equal(sent, 1)
  pane.unmount()
  ctx.mock.timers.reset()
})

test('正在打字时失去写权限：最后几个还没报上来的字也一起留下，说一声；没写什么就不出声', async () => {
  const e = await editing()
  await e.enter('client'); e.type('新写'); e.input().value = '新写的' // 最后一个字被 uni 节流掉了
  e.home.state.canEdit = false; await settle()
  assert.equal(e.input(), null)
  assert.equal(e.app.load('components/project-home/profileWrites.js').peekDraft(3, 'client').value, '新写的')
  assert.deepEqual(e.app.toasts, ['保存失败'])
  e.home.unmount()
  const calm = await editing()
  await calm.enter('client'); calm.home.state.canEdit = false; await settle()
  assert.deepEqual(calm.app.toasts, [])
  calm.home.unmount()
})
