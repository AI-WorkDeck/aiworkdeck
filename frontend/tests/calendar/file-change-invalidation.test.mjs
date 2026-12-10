// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2100（QA 对 db#2061 (d) 的 PARTIAL）：资源管理器把事项挂着的文件移入回收站后，开着的日程标签
// （keep-alive）仍显示旧文件名、「打开文件」点了没反应——事项缓存没作废。删除 / 还原 / 改名都要通知 taskStore。
// store 的装载手法同 task-store.test.mjs。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { reactive } from 'vue'
import * as taskUtils from '../../src/components/calendar/taskUtils.js'

const SRC = readFileSync(new URL('../../src/utils/taskStore.js', import.meta.url), 'utf8')
const EXPORTS = [...SRC.matchAll(/^export\s+(?:const|async function|function)\s+(\w+)/gm)].map((m) => m[1])

function makeStore(api) {
  const body = SRC
    .replace(/^import[\s\S]*?from\s*'[^']*'\s*$/gm, '')
    .replace(/^export\s+/gm, '')
    + '\nreturn { ' + EXPORTS.join(', ') + ' }'
  const deps = {
    reactive,
    getProjectTasks: api.getProjectTasks || (async () => ({ code: 0, data: { tasks: [] } })),
    getCalendarTasks: api.getCalendarTasks || (async () => ({ code: 0, data: { tasks: [] } })),
    getCalendarSummary: api.getCalendarSummary || (async () => ({ code: 0, data: { overdue: 0, today: 0, week: 0, nextDue: null } })),
    apiCreateTask: api.createTask || (async () => { throw new Error('no create') }),
    apiUpdateTask: api.updateTask || (async () => { throw new Error('no update') }),
    apiDeleteTask: api.deleteTask || (async () => ({ code: 0, data: { deleted: true } })),
    compareDue: taskUtils.compareDue,
    summarizeTasks: taskUtils.summarizeTasks,
    taskFileIds: taskUtils.taskFileIds,
  }
  // eslint-disable-next-line no-new-func
  return new Function(...Object.keys(deps), body)(...Object.values(deps))
}

const ok = (data) => ({ code: 0, data })
const LINKED = { id: 1, projectId: 34, title: 'Sign', dueDate: '2026-12-10', status: 'OPEN', files: [{ fileId: 77, fileName: '合同.pdf' }] }

async function loaded() {
  const s = makeStore({
    getProjectTasks: async () => ok({ tasks: [LINKED] }),
    getCalendarTasks: async () => ok({ tasks: [{ ...LINKED, projectName: 'Matter' }] }),
  })
  await s.loadProjectTasks(34, { force: true })
  await s.loadGlobal({ force: true })
  const seen = []
  s.subscribe((ev) => seen.push(ev.kind))
  return { s, seen }
}

test('deleting or renaming a linked file invalidates the task caches and broadcasts external', async () => {
  const { s, seen } = await loaded()
  assert.equal(s.noteLinkedFilesChanged(34, [77]), true)
  assert.deepEqual(seen, ['external'], 'the open Schedule view (CalendarPane, plugin pane) reloads on external')
  assert.equal(s.taskStore.byProject['34'].loadedAt, 0)
  assert.equal(s.taskStore.global.loadedAt, 0)
})

test('a file no task links leaves the caches alone', async () => {
  const { s, seen } = await loaded()
  assert.equal(s.noteLinkedFilesChanged(34, [12, '13']), false)
  assert.deepEqual(seen, [])
  assert.ok(s.taskStore.byProject['34'].loadedAt > 0)
})

test('ids are compared as strings; unknown ids (folder restore) always invalidate', async () => {
  const { s, seen } = await loaded()
  assert.equal(s.noteLinkedFilesChanged(34, ['77']), true)
  const again = await loaded()
  assert.equal(again.s.noteLinkedFilesChanged(34, null), true)
  assert.deepEqual(again.seen, ['external'])
  assert.deepEqual(seen, ['external'])
})

test('FileTree notifies the task store on every delete, rename and restore', () => {
  const tree = readFileSync(new URL('../../src/components/FileTree.vue', import.meta.url), 'utf8')
  const emits = [...tree.matchAll(/this\.\$emit\('(file-deleted|file-renamed)'[^\n]*\n\s*(.*)/g)]
  assert.ok(emits.length >= 7, 'expected every delete/rename emit, found ' + emits.length)
  for (const [, event, next] of emits) {
    assert.match(next, /^noteLinkedFilesChanged\(this\.projectId, /, event + ' must be followed by noteLinkedFilesChanged')
  }
  assert.match(tree, /await restoreFileApi\(projectId, item\.id\)[\s\S]{0,200}noteLinkedFilesChanged\(projectId, item\.isFolder \? null : \[item\.id\]\)/)
})
