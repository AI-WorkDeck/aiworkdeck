// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 巡检 1205-0630：删除一份有截止事项挂着的文件，确认框一个字都不提；事项里的文件链接随即失效。
// 移入回收站的确认框要写明关联的未完成事项数（文件夹连子孙算，按事项去重；已完成的不算）。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { collectSubtreeIds } from '../../src/utils/fileTreeRecycle.js'
import { isDone, taskFileIds } from '../../src/components/calendar/taskUtils.js'

const src = readFileSync(new URL('../../src/components/FileTree.vue', import.meta.url), 'utf8')
function method(name) {
  const head = src.match(new RegExp(`\\n    (async )?${name}\\(([^)]*)\\) \\{\\n`))
  const start = head.index + head[0].length
  const body = src.slice(start, src.indexOf('\n    },\n', start))
  return new Function('taskStore', 'collectSubtreeIds', 'isDone', 'taskFileIds', 'showDialog',
    `return ${head[1] || ''}function (${head[2]}) {${body}\n}`)
}

function vm(tasks, dialogs = []) {
  const taskStore = { byProject: { 1: { list: tasks } } }
  const showDialog = async (o) => { dialogs.push(o); return { confirm: false } }
  const v = {
    projectId: 1, trashesToSystem: false,
    allFiles: [{ id: 10, parentId: null, isFolder: true }, { id: 11, parentId: 10 }, { id: 12, parentId: null }],
    $t: (k, p) => (p ? `${k}${JSON.stringify(p)}` : k),
  }
  for (const n of ['linkedTasksNote', 'showDeleteConfirmDialog']) v[n] = method(n)(taskStore, collectSubtreeIds, isDone, taskFileIds, showDialog).bind(v)
  return v
}
const task = (id, files, status = 'OPEN') => ({ id, status, files: files.map((fileId) => ({ fileId })) })

test('soft delete of a file linked to an open task says so; done tasks do not count', async () => {
  const dialogs = []
  const v = vm([task(1, [12]), task(2, [12], 'DONE')], dialogs)
  Object.assign(v, { deleteMode: 'soft', deleteIsBatch: false, deleteTargetItem: { id: 12, name: 'a.docx' } })
  await v.showDeleteConfirmDialog()
  assert.match(dialogs[0].content, /fileTree\.linkedTasksNote\{"count":1\}/)
})

test('a folder counts tasks on its children, each task once; batch delete too', async () => {
  const v = vm([task(1, [11, 12]), task(2, [11])])
  assert.equal(v.linkedTasksNote([10]), 'fileTree.linkedTasksNote{"count":2}')
  assert.equal(v.linkedTasksNote([10, 12]), 'fileTree.linkedTasksNote{"count":2}', 'task 1 links two of them but is one task')
  const dialogs = []
  const b = vm([task(1, [12])], dialogs)
  Object.assign(b, { deleteMode: 'soft', deleteIsBatch: true, deleteBatchIds: [12] })
  await b.showDeleteConfirmDialog()
  assert.match(dialogs[0].content, /linkedTasksNote/)
})

test('no linked tasks, or a permanent delete from the bin: no note', async () => {
  assert.equal(vm([task(1, [99])]).linkedTasksNote([12]), '')
  const dialogs = []
  const v = vm([task(1, [12])], dialogs)
  Object.assign(v, { deleteMode: 'hard', deleteIsBatch: false, deleteTargetItem: { id: 12, name: 'a.docx' } })
  await v.showDeleteConfirmDialog()
  assert.doesNotMatch(dialogs[0].content, /linkedTasksNote/)
})
