// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// rc-0.94.0 Schedule findings (moved to lane B 12-08):
//  N10  New Task defaulted to the most recently created project, not the open one.
//  N3   An open Schedule tab did not show tasks the AI had just created until reopened.
//  N4   The delete confirm broke English words mid-word ("deli very").
// Patrol rows moved from lane E:
//  1202-0850  Saving without a date only toasted behind the dialog; the field now shows an inline error.
//  1205-0850  Closing the Schedule tab kept its file filter; reopening showed one file's tasks only.
//  1205-1850  Completed tasks could be dragged to a new date.
//  1204-0250  Week → List / Month → Day jumped to the range start (last month / the 1st), not today.
//  1205-0630  A task whose linked files were all deleted still showed an "Open File" that did nothing.
// The Schedule tab is the bundled calendar plugin (frontend/plugin-app/calendar → official-plugins/calendar/web).
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRenderer, h, nextTick, reactive } from 'vue'
import * as taskUtils from '../../src/components/calendar/taskUtils.js'
import { calendarTabMethods } from '../../src/pages/project-overview/calendarTab.js'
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

async function mountPluginDialog(t, { path = '../../plugin-app/calendar/TaskDialog.vue', ...overrides } = {}) {
  const options = loadOptions(path, {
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
  const app = read('../../plugin-app/calendar/Panel.vue')
  assert.match(app, /\.uni-modal__bd\s*\{[^}]*word-break:\s*normal/)
  assert.match(app, /\.uni-modal__bd\s*\{[^}]*overflow-wrap:\s*anywhere/)
})

test('1202-0850: saving without a date marks the date field inline; picking a date clears it', async (t) => {
  for (const path of ['../../plugin-app/calendar/TaskDialog.vue', '../../src/components/calendar/TaskDialog.vue']) {
    const { vm } = await mountPluginDialog(t, { projects, presetDate: '', path })
    vm.form.title = 'Hearing'
    vm.form.dueDate = ''
    await nextTick()
    await vm.submit()
    assert.equal(vm.dateMissing, true, path)
    vm.form.dueDate = '2026-12-10'
    await nextTick()
    assert.equal(vm.dateMissing, false, path)
    const src = read(path)
    assert.match(src, /<text v-if="dateMissing" class="td-field-error" role="alert">\{\{ \$t\('calendar\.requiredDate'\) \}\}<\/text>/)
  }
})

test('1205-0850: closing the Schedule tab drops its file filter; nothing to clear is a no-op', () => {
  const patches = []
  const vm = { calendarWorkspaceState: { fileId: '41' }, calendarWorkspace: (arg) => patches.push(arg) }
  calendarTabMethods.clearCalendarFileFilter.call(vm)
  assert.deepEqual(patches, [{ patch: { fileId: '' } }])
  calendarTabMethods.clearCalendarFileFilter.call({ calendarWorkspaceState: { fileId: '' }, calendarWorkspace: (arg) => patches.push(arg) })
  assert.equal(patches.length, 1)
  assert.match(read('../../src/pages/project-overview/fileOpenTabs.js'),
    /file\.pluginId === 'calendar' && !this\.isOpenInOtherPane\(fileId, pane\)\) \{\s*this\.clearCalendarFileFilter\(\)/)
})

// Panel.vue options with every import stubbed except the real taskUtils
function panelOptions() {
  const src = read('../../plugin-app/calendar/Panel.vue')
  const script = src.slice(src.indexOf('<script>') + 8, src.indexOf('</script>'))
  const names = new Set()
  for (const m of script.matchAll(/^import\s+([\s\S]*?)\s+from\s*'[^']*'/gm)) {
    for (const n of m[1].replace(/[{}]/g, ' ').split(/[\s,]+/)) if (n) names.add(n)
  }
  const deps = Object.fromEntries([...names].map((n) => [n, n in taskUtils ? taskUtils[n] : {}]))
  return loadOptions('../../plugin-app/calendar/Panel.vue', deps)
}

test('1205-1850: completed tasks cannot be dragged; open ones still can (plugin and native calendar)', () => {
  const panel = panelOptions()
  const events = panel.methods.buildEvents.call({
    tasks: [
      { id: 1, title: 'open', dueDate: '2026-12-08', status: 'OPEN' },
      { id: 2, title: 'done', dueDate: '2026-12-08', status: 'DONE' },
    ],
    matchesFilter: () => true,
  })
  assert.equal(events.find((e) => e.id === '1').startEditable, true)
  assert.equal(events.find((e) => e.id === '2').startEditable, false)
  assert.match(read('../../src/components/calendar/CalendarPane.vue'), /startEditable: !done/)
})

test('1204-0250: switching views anchors on today when it is in view, else on the shown period', () => {
  const panel = panelOptions()
  const today = taskUtils.localDateKey()
  const switchTo = (state) => { let got; panel.methods.changeView.call({ ...state, changeWorkspace: (p) => { got = p } }, 'listMonth'); return got }
  assert.deepEqual(switchTo({ currentDate: taskUtils.addDaysKey(today, -3), currentEnd: taskUtils.addDaysKey(today, 4) }),
    { viewType: 'listMonth', date: today })
  const past = taskUtils.addDaysKey(today, -40)
  assert.deepEqual(switchTo({ currentDate: past, currentEnd: taskUtils.addDaysKey(past, 7) }), { viewType: 'listMonth', date: past })
})

test('1205-0630: "Open File" only shows when a linked file still exists (both dialogs)', async (t) => {
  for (const path of ['../../plugin-app/calendar/TaskDialog.vue', '../../src/components/calendar/TaskDialog.vue']) {
    assert.match(read(path), /<view v-if="isEdit && firstOpenableFileId != null" class="td-btn td-btn-link" @tap="openFile\(firstOpenableFileId\)"[^>]*>/, path)
    const task = { id: 9, projectId: 7, title: 'Hearing', dueDate: '2026-12-10', files: [{ fileId: 41, fileName: null }] }
    const { vm } = await mountPluginDialog(t, { path, projects, mode: 'edit', task })
    assert.equal(vm.fileChips.length, 1, path)
    assert.equal(vm.firstOpenableFileId, null, path)
  }
})
