// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 客户成员只读（dev-board#2665）：旧项目概览、「我的待办」、工作台事项弹窗、工作记录；律师照旧。
// 真模板渲染成 HTML，组件方法在同一个实例上直接调用。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createSSRApp } from 'vue'
import { renderToString } from 'vue/server-renderer'
import { compileString } from 'sass'
import * as taskUtils from '../../src/components/calendar/taskUtils.js'
import { colorForProject } from '../../src/components/calendar/eventColors.js'
import { ICONS } from '../../src/config/icons.js'
import { COMMANDS as ALL_COMMANDS, isEnabled } from '../../src/config/commands/index.js'

const read = (path) => readFileSync(new URL('../../src/' + path, import.meta.url), 'utf8')
const page = read('pages/project-overview/project-overview.vue')
const between = (source, from, to) => {
  const start = source.indexOf(from), end = source.indexOf(to, start)
  assert.ok(start >= 0 && end > start, from)
  return source.slice(start + from.length, end)
}

/** 组件的真脚本 + 真模板；import 换成 deps 里的替身，子组件换成 components */
function component(source, deps, components) {
  const names = [...source.matchAll(/^import (?:\{([^}]*)\}|(\w+)) from/gm)].flatMap((m) => (m[1] || m[2]).split(',')).map((s) => s.trim()).filter(Boolean)
  const all = Object.fromEntries(names.map((n) => [n, components[n] || (() => {})]))
  Object.assign(all, deps)
  const script = between(source, '<script>', '</script>')
    .replace(/^import[\s\S]*?from\s*'[^']*'\s*$/gm, '').replace('export default', 'return')
  const options = new Function(...Object.keys(all), script)(...Object.values(all))
  return { ...options, components, template: source.slice(source.indexOf('<template>') + 10, source.lastIndexOf('</template>')) }
}
async function render(options, props = {}, data = {}) {
  let vm
  const app = createSSRApp({ ...options, mixins: [{ created() { vm = this; Object.assign(this, data) } }] }, props)
  app.config.globalProperties.$t = (key) => key
  app.config.globalProperties.$te = () => true
  app.config.compilerOptions.isCustomElement = (tag) => ['view', 'text', 'input'].includes(tag)
  app.config.warnHandler = () => {}
  return { html: await renderToString(app), vm }
}
const stub = (name) => ({ name, inheritAttrs: false, template: `<i data-stub="${name}"></i>` })

// 服务器给客户成员的事项：只有标题、状态、日期
const forClient = (id, title, status) => ({ id, title, status, dueDate: '2030-01-05', dueTime: null, projectId: 7,
  type: null, priority: null, notes: null, assigneeId: null, assigneeName: null, remindBefore: null, files: null })
const tasks = [forClient(1, 'open-task', 'OPEN'), forClient(2, 'done-task', 'DONE')]

const writes = []
const taskDeps = {
  ...taskUtils, ICONS, writableProjects: (p) => p, errorText: String,
  taskStore: { byProject: { 7: { list: tasks, loadedAt: 1 } }, global: { list: tasks } },
  updateTask: async (...a) => { writes.push(a) }, deleteTask: async (...a) => { writes.push(a) },
}
globalThis.uni = { showModal: () => { writes.push('modal') }, showToast() {} }
const TaskRow = component(read('components/calendar/TaskRow.vue'), { ...taskUtils, ICONS, colorForProject }, {})
const lists = {
  'components/project-home/TaskSchedule.vue': { root: 'task-schedule', list: 'task-schedule', add: 'task-add-btn', toggle: 'onToggle', remove: 'onDelete',
    draw: (src, client) => render(component(src, taskDeps, { TaskRow, TaskDialog: stub('TaskDialog') }), { projectId: 7, clientView: client }, { showDone: true }) },
  'components/userprofile/PersonalTodosPanel.vue': { root: 'panel-todos', list: 'pt-groups', add: 'pt-add-btn', toggle: 'toggleDone', remove: 'requestDelete',
    draw: (src, client) => render(component(src, { ...taskDeps, getCurrentUser: () => ({ role: client ? 'CLIENT' : 'USER' }) },
      { TaskRow, TaskDialog: stub('TaskDialog') }), {}, { loaded: true, showDone: true }) },
}

for (const [path, list] of Object.entries(lists)) {
  const src = read(path)
  test(`${list.root}: a client member sees titles and dates, and nothing to change them with`, async () => {
    const { html, vm } = await list.draw(src, true)
    for (const text of ['open-task', 'done-task', 'is-done', 'tr-due']) assert.ok(html.includes(text), text)
    assert.match(html, new RegExp(`class="(${list.list} is-read-only|is-read-only ${list.list})"`))
    assert.ok(!html.includes(list.add))
    assert.ok(!html.includes('viewFullSchedule'), '日程入口不给客户')
    assert.ok(!html.includes('data-stub="TaskDialog"'))
    assert.doesNotMatch(html, /todosSubtitle|emptyTodosHow|assignee|tr-chip-file/)
    assert.doesNotMatch(html, /<view[^>]*class="[^"]*task-row[^>]*(tabindex|role="button")/)
    writes.length = 0
    vm.openEdit(tasks[0]); assert.equal(vm.dialogOpen, false)
    vm.openCreate(); assert.equal(vm.dialogOpen, false)
    await vm[list.toggle](tasks[0]); vm[list.remove](tasks[0])
    assert.deepEqual(writes, [])
  })

  test(`${list.root}: the checkbox, the type mark and the row buttons are hidden for a client member only`, () => {
    const style = compileString(src.slice(src.indexOf('>', src.lastIndexOf('<style')) + 1, src.lastIndexOf('</style>'))).css
    const hidden = style.match(/([^{}]*)\{\s*display: none;\s*\}/)[1]
    for (const part of ['tr-check', 'tr-type-bar', 'tr-type-icon', 'tr-actions']) {
      assert.ok(hidden.includes(`.${list.list}.is-read-only :deep(.${part})`), part)
    }
    assert.ok(style.includes(`.${list.list}.is-read-only :deep(.task-row) {\n  cursor: default;`))
    assert.ok(style.includes(`.${list.list}.is-read-only :deep(.task-row:hover .tr-side) {\n  opacity: 1;`), '悬停时日期不消失')
  })

  test(`${list.root}: a lawyer keeps adding, ticking, editing and deleting`, async () => {
    const { html, vm } = await list.draw(src, false)
    assert.ok(!html.includes('is-read-only'))
    if (list.root === 'panel-todos') assert.ok(html.includes('viewFullSchedule'))
    for (const text of [list.add, 'tr-check', 'tr-actions', 'data-stub="TaskDialog"']) assert.ok(html.includes(text), text)
    writes.length = 0
    vm.openEdit(tasks[0]); assert.equal(vm.dialogOpen, true); assert.equal(vm.dialogTask.id, 1)
    vm.closeDialog(); vm.openCreate(); assert.equal(vm.dialogOpen, true)
    await vm[list.toggle](tasks[0]); vm[list.remove](tasks[0])
    assert.deepEqual(writes, [[1, { status: 'DONE' }], 'modal'])
  })
}

test('overview: next step, activity and AI conversations are for the lawyer; the rest is for both', async () => {
  const asked = []
  const ask = (name, answer) => async () => { asked.push(name); return answer }
  const fields = ['client', 'matterType', 'openedAt', 'nextStep', 'counterparty'].map((fieldKey) => ({ fieldKey }))
  const parts = Object.fromEntries(['OverviewStatsBar', 'ActivityFeed', 'TaskSchedule', 'ConversationList'].map((n) => [n, stub(n)]))
  parts.ProfileHeader = { props: ['fields'], template: '<i v-for="f in fields" :key="f.fieldKey" :data-field="f.fieldKey"></i>' }
  const pane = component(read('components/project-home/ProjectHomePane.vue'), {
    canEditProfile: () => false, templateProfileLine: () => '', getProjectFiles: ask('files', []), getMyProjects: ask('projects', []),
    getProjectProfile: ask('profile', {}), getProjectOverviewStats: ask('stats', {}), getVersionTimeline: ask('timeline', {}),
    getProjectConversations: ask('conversations', {}),
  }, parts)
  for (const client of [true, false]) {
    const { html, vm } = await render(pane, { projectId: 7, clientView: client }, { profileFields: fields })
    for (const field of ['client', 'matterType', 'openedAt', 'counterparty']) assert.ok(html.includes(`data-field="${field}"`), field)
    for (const shown of ['data-stub="OverviewStatsBar"', 'data-stub="TaskSchedule"', 'taskSectionTitle']) assert.ok(html.includes(shown), shown)
    for (const staff of ['data-field="nextStep"', 'activitySectionTitle', 'data-stub="ActivityFeed"', 'conversationSectionTitle', 'data-stub="ConversationList"']) {
      assert.equal(html.includes(staff), !client, staff)
    }
    asked.length = 0
    vm.loadAll()
    for (const name of ['timeline', 'conversations']) assert.equal(asked.includes(name), !client, name)
    for (const name of ['projects', 'profile', 'stats']) assert.ok(asked.includes(name), name)
  }
})

test('overview: the hosts pass the client view on, down to the tasks and the statistics', () => {
  const pane = read('components/project-home/ProjectHomePane.vue')
  assert.match(pane, /<OverviewStatsBar [^>]*:client-view="clientView"/)
  assert.match(pane, /<TaskSchedule[^>]*:client-view="clientView"/)
  assert.match(page, /<ProjectHomePane[^>]*:client-view="isClientView"/)
  const shell = read('pages/project-home/project-home.vue')
  assert.match(shell, /<ProjectHomePane[^>]*:client-view="isClientView"/)
  for (const source of [page, shell]) {
    for (const [user, expected] of [[{ role: 'CLIENT' }, true], [{ role: 'USER' }, false], ['', false], [null, false]]) {
      const body = between(source, '    isClientView() {', '\n    },')
      assert.equal(new Function('getCurrentUser', body)(() => user), expected)
    }
  }
})

test('statistics: the background tasks tile is for the lawyer', async () => {
  const bar = component(read('components/project-home/OverviewStatsBar.vue'), { fileCountLabel: () => 'files', runStatusLabel: String }, {})
  const stats = { fileCount: 1, folderCount: 0, memberCount: 3, backgroundRuns: [] }
  const client = (await render(bar, { stats, clientView: true })).html, lawyer = (await render(bar, { stats })).html
  for (const html of [client, lawyer]) for (const text of ['files', 'folderCountLabel']) assert.ok(html.includes(text), text)
  assert.doesNotMatch(client, /runCountLabel|noRunningTasks/)
  assert.match(lawyer, /runCountLabel[\s\S]*noRunningTasks/)
  // 两列排布：律师 4 格；客户 3 格，最后一格占满整行；服务器不再给参与人数之后是 2 格
  const tiles = (html) => (html.match(/class="stat-tile"/g) || []).length
  assert.deepEqual([tiles(lawyer), tiles(client)], [4, 3])
  const source = read('components/project-home/OverviewStatsBar.vue')
  assert.match(source, /\n\.stat-tile:last-child:nth-child\(odd\) \{ grid-column: 1 \/ -1; \}/)
  const { memberCount, ...without } = stats
  const { html } = await render(bar, { stats: without, clientView: true })
  assert.equal(tiles(html), source.includes('v-if="memberCount != null"') ? 2 : 3)
})

test('workbench: the shared task dialog opens for a lawyer only', () => {
  const body = between(page, '    openTaskDialog({ mode = \'create\', task = null, presetFileIds = [] } = {}) {', '\n    },')
  for (const isClientView of [true, false]) {
    const vm = { isClientView, hasNamedProject: true, taskDialog: { visible: false } }
    new Function('mode', 'task', 'presetFileIds', body).call(vm, 'create', null, [])
    assert.equal(vm.taskDialog.visible, !isClientView)
  }
})

const method = (name, args, deps = []) => new Function(...deps, `return ({${name}(${args}) {${between(page, `\n    ${name}(${args}) {`, '\n    },')}\n}}).${name}`)

test('workbench: no AI panel, no chat mode and no way to open them for a client member', async () => {
  const toggle = method('toggleAiPanel', '')()
  const start = method('initializeChatViewMode', 'query = {}', ['resolveInitialViewMode', 'uni', 'STARTUP_ENTRY_MODE_KEY', 'VIEW_MODE_STORAGE_KEY'])(
    () => 'chat', { getStorageSync: () => 'chat' }, '', '')
  const stored = []
  const body = between(page, '    async switchViewMode(targetMode, options = {}) {', '\n    },')
  const change = new Function('normalizeViewMode', 'hasNonWelcomeOpenTabs', 'uni', 'VIEW_MODE_STORAGE_KEY', `return async function (targetMode, options = {}) {${body}}`)(
    (m) => m, () => false, { setStorageSync: (...a) => stored.push(a) }, 'key')
  // 右栏外层只取开标签，列宽由它自己带，不渲染就没有空列
  const column = `<view ${page.match(/v-if="aiPanelMounted[^"]*"/)[0]} class="side-panel-ai"></view>`
  const modes = page.match(/<view [^>]*class="mode-switch-capsule"[^>]*>/)[0] + '</view>'
  for (const isClientView of [true, false]) {
    const vm = { isClientView, hasProject: true, isChatMode: false, showAiPanel: false, aiPanelMounted: false, viewMode: 'ide', leftFiles: [], rightFiles: [],
      $nextTick() {}, loadChatWorkspaceFiles: async () => {}, fetchChatHistory: async () => {} }
    toggle.call(vm)
    assert.equal(vm.showAiPanel, !isClientView)
    start.call(vm, { mode: 'chat' })
    assert.equal(vm.viewMode, isClientView ? 'ide' : 'chat')
    vm.viewMode = 'ide'
    assert.equal(await change.call(vm, 'chat'), !isClientView)
    assert.deepEqual([vm.viewMode, vm.showAiPanel, vm.aiPanelMounted], isClientView ? ['ide', false, false] : ['chat', true, true])
    const state = { isClientView, hasProject: true, aiPanelMounted: true, activeRightDynamicPlugin: null }
    const { html } = await render({ template: column + modes, setup: () => state })
    assert.equal(html.includes('side-panel-ai'), !isClientView)
    assert.equal(html.includes('mode-switch-capsule'), !isClientView)
  }
  assert.equal(stored.length, 1, '客户成员不改写记住的模式')
  assert.match(page, /if \(payload\.aiPrompt && !this\.isClientView\)/)
})

test('welcome page: the question box and the new-document buttons are for the lawyer', () => {
  assert.match(read('components/welcome/WelcomePane.vue'), /<view v-if="!isClientUser" class="welcome-quick-chat"/)
})

test('menu: "New Task" follows the client rule of the other write commands', () => {
  assert.match(between(read('config/commands/file.js'), "id: 'task.new'", '},\n  {'), /when: \['workbench', 'project', 'notClient'\]/)
})

test("the client's own assistant lives in the client workspace tab and does not use the panel", () => {
  assert.match(read('components/dd/DdClientWorkspace.vue'), /<ClientAgentChat v-else-if="agentAvailable/)
  assert.doesNotMatch(read('components/dd/ClientAgentChat.vue'), /ChatInterface|showAiPanel/)
})

test('commands: the schedule and the AI review switch are off for a client member and on for a lawyer', () => {
  const byId = Object.fromEntries(ALL_COMMANDS.map((c) => [c.id, c]))
  for (const id of ['go.calendar', 'doc.aiReview', 'task.new']) {
    for (const role of ['CLIENT', 'LAWYER']) {
      const state = { page: 'workbench', role, flags: { hasProject: true, isDocTab: true } }
      assert.equal(isEnabled(byId[id], state), role === 'LAWYER', id + ' ' + role)
    }
  }
})

test('documents: what leads to the AI panel is not offered to a client member', async () => {
  // Word：「段落」面板里「交给 AI」一节；其余段落设置照旧
  const panel = read('components/ParagraphFormatPanel.vue')
  const format = await import('../../src/utils/paragraphFormat.js')
  for (const role of ['CLIENT', 'USER']) {
    const { html } = await render(component(panel, { ...format, getCurrentUser: () => ({ role }) }, {}), { call: async () => ({}) })
    assert.ok(html.includes('editor.format.houseStyle'), role)
    for (const text of ['editor.format.askAi', 'pfp-ta', 'aiChipLabels']) assert.equal(html.includes(text), role === 'USER', role + ' ' + text)
  }
  // Word 右键菜单「AI 修订选中内容」：只在可写的文档里弹出，客户账号在哪个项目都不可写
  assert.match(read('composables/zetaOfficeCompletion.js'), /const contextMenu = async \(e\) => \{\s*if \(disposed \|\| !config\.writable/)
  const canWrite = new Function(between(page, '    canWriteProject() {', '\n    },'))
  const project = { permissionUserLoaded: true, projectInfoLoaded: true, projectId: 7, project: { id: 7, userId: 1 } }
  assert.equal(canWrite.call({ ...project, currentUser: { id: 1, role: 'CLIENT' } }), false)
  assert.equal(canWrite.call({ ...project, currentUser: { id: 1, role: 'USER' } }), true)
  // 录音文件上方的「生成纪要 / 笔录 / 待办」
  assert.equal(page.match(/:recording-actions-enabled="!isClientView"/g).length, 2)
  assert.doesNotMatch(page, /:recording-actions-enabled="true"/)
  // Excel、PPT、PDF 自己没有通向 AI 面板的入口：工具栏里唯一的一处在 Word 的段落面板
  const toolbar = read('components/EditorToolbar.vue')
  assert.equal(toolbar.match(/@ai-format=/g).length, 1)
  assert.match(toolbar, /<ParagraphFormatPanel [^>]*@ai-format="onAiFormat"/)
  assert.doesNotMatch(read('components/PdfPreviewPane.vue') + read('components/OfficeNavigation.vue'), /ai-prompt|ai-format|AI_PROMPT_EVENT/)
})
