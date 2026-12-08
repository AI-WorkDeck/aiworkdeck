// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2044: the calendar plugin has its own TaskDialog (plugin-app/calendar). #1972 (dev-board#1980)
// fixed only the workbench copy, so the plugin still PUT stale snapshots over newer changes.
// The plugin dialog must send expectedUpdatedAt and explain a rejected save (bridge code task_changed).
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const src = readFileSync(new URL('../../plugin-app/calendar/TaskDialog.vue', import.meta.url), 'utf8')
function methodBody(name, async = false) {
  const m = new RegExp(`\\n\\s+${async ? 'async ' : ''}${name}\\([^)]*\\) \\{`).exec(src)
  assert.ok(m, `missing ${name}`)
  const start = m.index + m[0].length - 1
  let depth = 0
  for (let i = start; i < src.length; i++) {
    if (src[i] === '{') depth++
    else if (src[i] === '}' && --depth === 0) return src.slice(start, i + 1)
  }
  throw new Error(`unbalanced ${name}`)
}
const buildBody = new Function(`return function buildBody() ${methodBody('buildBody')}`)()
const editCtx = () => ({
  isEdit: true,
  task: { id: 3, projectId: 1, updatedAt: '2026-12-05T04:30:12.345' },
  form: { title: 'T', type: 'DEADLINE', high: true, dueDate: '2026-12-11', dueTime: '', remindBefore: 1440, assigneeId: null, notes: '', fileIds: [], done: false },
})

test('plugin edit sends the updatedAt it was opened with', () => {
  assert.equal(buildBody.call(editCtx()).expectedUpdatedAt, '2026-12-05T04:30:12.345')
})

test('plugin create sends no expectedUpdatedAt', () => {
  const ctx = { ...editCtx(), isEdit: false, task: null, effectiveProjectId: 1 }
  assert.equal('expectedUpdatedAt' in buildBody.call(ctx), false)
})

test('plugin save rejected as task_changed: explains in a modal and closes, no failure toast', async () => {
  const calls = { toasts: [], modals: [], closed: 0 }
  const uni = { showToast: o => calls.toasts.push(o), showModal: o => calls.modals.push(o) }
  const err = Object.assign(new Error('This task was changed elsewhere after you opened it'), { code: 'task_changed' })
  const submit = new Function('uni', 'updateTask', 'createTask', `return async function submit() ${methodBody('submit', true)}`)(uni, async () => { throw err }, null)
  const ctx = { ...editCtx(), busy: false, $t: k => k, $emit: () => {}, buildBody, close() { calls.closed++ } }
  ctx.taskChanged = new Function('uni', `return function taskChanged(e) ${methodBody('taskChanged')}`)(uni)
  await submit.call(ctx)
  assert.equal(calls.toasts.length, 0)
  assert.equal(calls.modals.length, 1)
  assert.equal(calls.modals[0].title, 'calendar.taskChangedTitle')
  assert.match(calls.modals[0].content, /changed elsewhere/)
  assert.equal(calls.closed, 1)
})
