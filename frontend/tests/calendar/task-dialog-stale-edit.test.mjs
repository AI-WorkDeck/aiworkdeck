// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#1980：日程里打开得早的编辑弹窗把整份旧值提交，悄悄把 AI 刚改的截止时间改回去。
// 编辑时必须带上打开时的 updatedAt（后端据此拒绝旧快照）；被拒时弹窗说明原因并关闭，不再只是一闪而过的 toast。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const src = readFileSync(new URL('../../src/components/calendar/TaskDialog.vue', import.meta.url), 'utf8')

function methodBody(name, async = false) {
  // 方法定义（行首缩进 + 名字 + 参数 + {），不是 this.xxx() 调用
  const m = new RegExp(`\\n\\s+${async ? 'async ' : ''}${name}\\([^)]*\\) \\{`).exec(src)
  assert.ok(m, `找不到 ${name}`)
  const start = m.index + m[0].length - 1
  let depth = 0
  for (let i = start; i < src.length; i++) {
    if (src[i] === '{') depth++
    else if (src[i] === '}' && --depth === 0) return src.slice(start, i + 1)
  }
  throw new Error(`${name} 的括号没配上`)
}

const buildBody = new Function(`return function buildBody() ${methodBody('buildBody')}`)()

function editCtx() {
  return {
    isEdit: true,
    task: { id: 3, projectId: 1, updatedAt: '2026-12-05T04:30:12.345' },
    form: { title: '提交证据目录', type: 'DEADLINE', high: true, dueDate: '2026-12-11', dueTime: '', remindBefore: 1440, assigneeId: null, notes: '', fileIds: [], done: false },
  }
}

test('编辑保存带上打开时的 updatedAt，供后端判断是不是旧快照', () => {
  const body = buildBody.call(editCtx())
  assert.equal(body.expectedUpdatedAt, '2026-12-05T04:30:12.345')
})

test('新建不带 expectedUpdatedAt', () => {
  const ctx = editCtx()
  ctx.isEdit = false
  ctx.task = null
  ctx.effectiveProjectId = 1
  assert.equal('expectedUpdatedAt' in buildBody.call(ctx), false)
})

test('保存被拒（TASK_CHANGED）：弹窗说明原因并关闭编辑框，不报成普通保存失败', async () => {
  const calls = { toasts: [], modals: [], closed: 0 }
  const uni = { showToast: (o) => calls.toasts.push(o), showModal: (o) => calls.modals.push(o) }
  const err = Object.assign(new Error('这条事项在你打开后已在别处修改'), { reason: 'TASK_CHANGED' })
  const updateTask = async () => { throw err }
  const submit = new Function('uni', 'updateTask', 'createTask', 'errorText',
    `return async function submit() ${methodBody('submit', true)}`)(uni, updateTask, null, (e, d) => (e && e.message) || d)
  const ctx = {
    ...editCtx(),
    busy: false,
    $t: (k) => k,
    $emit: () => {},
    buildBody,
    close() { calls.closed++ },
  }
  ctx.taskChanged = new Function('uni', 'errorText', `return function taskChanged(e) ${methodBody('taskChanged')}`)(uni, (e, d) => (e && e.message) || d)
  await submit.call(ctx)
  assert.equal(calls.toasts.length, 0, '不该再弹「保存失败」toast')
  assert.equal(calls.modals.length, 1)
  assert.match(calls.modals[0].content, /已在别处修改/)
  assert.equal(calls.closed, 1)
})
