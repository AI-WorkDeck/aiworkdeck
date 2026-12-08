// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// rc-0.94.0 Schedule findings (moved to lane B 12-08):
//  N10  New Task defaulted to the most recently created project, not the open one.
//  N3   An open Schedule tab did not show tasks the AI had just created until reopened.
//  N4   The delete confirm broke English words mid-word ("deli very").
// The Schedule tab is the bundled calendar plugin (frontend/plugin-app/calendar → official-plugins/calendar/web).
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRenderer, h, nextTick, reactive } from 'vue'
import * as taskUtils from '../../src/components/calendar/taskUtils.js'
import { writableProjects } from '../../src/utils/personalCollections.js'

const read = (p) => readFileSync(new URL(p, import.meta.url), 'utf8')

function loadOptions(path, deps = {}) {
  const source = read(path)
  const script = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>'))
    .replace(/^import[\s\S]*?from\s*'[^']*'\s*$/gm, '')
    .replace(/export default/, 'return')
  return new Function(...Object.keys(deps), script)(...Object.values(deps))
}

const renderer = createRenderer({
  createComment: () => ({}), insert() {}, remove() {}, parentNode: () => null, nextSibling: () => null,
})
const projects = [
  { id: 9, name: 'Q1912 Converted', myRole: 'OWNER' }, // most recently created: first in the list
  { id: 7, name: 'Q094-Retest', myRole: 'OWNER' },
]

async function mountPluginDialog(t, overrides = {}) {
  const options = loadOptions('../../plugin-app/calendar/TaskDialog.vue', {
    ...taskUtils, writableProjects,
    AwdSelect: {}, AwdDatePicker: {}, AwdSwitch: {}, FilePickerDialog: {}, MentionInput: {},
    getProjectFiles: async () => [], getProjectMembers: async () => ({ data: [] }),
    createTask: async (body) => ({ id: 1, ...body }), updateTask: async () => ({}), deleteTask: async () => {},
    excludeSystemFolders: (f) => f, dirLabelOf: () => '', roleLabel: (r) => r, memberName: () => '',
    uni: { showToast() {} },
  })
  const props = reactive({ visible: true, projects: [], presetDate: '2026-12-08', ...overrides })
  let vm
  const component = { ...options, render: () => null }
  const app = renderer.createApp({ render: () => h(component, { ...props, ref: (v) => { vm = v } }) })
  app.config.globalProperties.$t = (k) => k
  app.mount({})
  t.after(() => app.unmount())
  await nextTick()
  return { vm, props }
}

test('N10: New Task preselects the open project, also when projects load after opening', async (t) => {
  const early = await mountPluginDialog(t, { projects, preferredProjectId: '7' })
  assert.equal(early.vm.form.projectId, 7)
  const late = await mountPluginDialog(t, { preferredProjectId: '7' })
  late.props.projects = projects
  await nextTick()
  assert.equal(late.vm.form.projectId, 7)
})

test('N10: without an open (or writable) project it still falls back to the first project', async (t) => {
  const none = await mountPluginDialog(t, { projects })
  assert.equal(none.vm.form.projectId, 9)
  const missing = await mountPluginDialog(t, { projects, preferredProjectId: '404' })
  assert.equal(missing.vm.form.projectId, 9)
})

test('N10: the Schedule panel passes the workbench project to the dialog', () => {
  assert.match(read('../../plugin-app/calendar/Panel.vue'), /:preferred-project-id="currentProjectId \|\| null"/)
})

// taskStore is loaded the same way as task-store.test.mjs (imports stripped, deps injected)
const STORE = read('../../src/utils/taskStore.js')
const EXPORTS = [...STORE.matchAll(/^export\s+(?:const|async function|function)\s+(\w+)/gm)].map((m) => m[1])
function makeStore() {
  const body = STORE.replace(/^import[\s\S]*?from\s*'[^']*'\s*$/gm, '').replace(/^export\s+/gm, '') + '\nreturn { ' + EXPORTS.join(', ') + ' }'
  const deps = {
    reactive, getProjectTasks: async () => ({ code: 0, data: { tasks: [] } }), getCalendarTasks: async () => ({ code: 0, data: { tasks: [] } }),
    getCalendarSummary: async () => ({ code: 0, data: {} }), apiCreateTask: async () => ({}), apiUpdateTask: async () => ({}), apiDeleteTask: async () => ({}),
    compareDue: taskUtils.compareDue, summarizeTasks: taskUtils.summarizeTasks, taskFileIds: taskUtils.taskFileIds,
  }
  return new Function(...Object.keys(deps), body)(...Object.values(deps))
}

test('N3: a successful AI task_create/task_update is detected; reads and failures are not', () => {
  const s = makeStore()
  const turn = (code, status = 'success') => [{ items: [{ type: 'text' }, { type: 'tool', status, code }] }]
  assert.equal(s.tasksWrittenByTools(turn('task_create(title="Hearing", dueDate="2026-12-10")')), true)
  assert.equal(s.tasksWrittenByTools(turn('task_update(id=3, status="DONE")')), true)
  assert.equal(s.tasksWrittenByTools(turn('task_list(from="2026-12-01")')), false)
  assert.equal(s.tasksWrittenByTools(turn('task_create(title="x")', 'error')), false)
  assert.equal(s.tasksWrittenByTools([]), false)
})

test('N3: noteTasksChangedElsewhere invalidates caches and broadcasts external', async () => {
  const s = makeStore()
  await s.loadGlobal({ force: true })
  await s.loadProjectTasks(7, { force: true })
  const seen = []
  s.subscribe((ev) => seen.push(ev.kind))
  s.noteTasksChangedElsewhere()
  assert.deepEqual(seen, ['external'])
  assert.equal(s.taskStore.global.loadedAt, 0)
  assert.equal(s.taskStore.byProject['7'].loadedAt, 0)
})

test('N3: the turn end triggers it; the plugin host and the native calendar react to external', () => {
  const stream = read('../../src/composables/useAgentStream.js')
  assert.match(stream, /if \(tasksWrittenByTools\(currentAssistantBubble\.value\.processes\)\) noteTasksChangedElsewhere\(\)/)
  assert.match(read('../../src/components/PluginPane.vue'), /\['created', 'updated', 'deleted', 'external'\]\.includes\(event\.kind\)\) this\.forwardEvent\('calendar\.changed'/)
  assert.match(read('../../src/components/calendar/CalendarPane.vue'), /ev\.kind === 'external'\) \{ this\.loadAll\(\)/)
})

test('N4: plugin modals do not break words mid-word', () => {
  const app = read('../../plugin-app/App.vue')
  assert.match(app, /\.uni-modal__bd\s*\{[^}]*word-break:\s*normal/)
  assert.match(app, /\.uni-modal__bd\s*\{[^}]*overflow-wrap:\s*anywhere/)
})
