// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 假后端里案件信息的三个写接口，照定稿的契约写（dev-board#2641）：
//   PUT  /profile/{fieldKey}            { value, expected }
//   POST /profile/nextStep/complete     { expected, taskUid }
//   POST /profile/nextStep/restore      { taskUid, value }
// db：{ fields, source, tasks, nextId, old, denied }。old=旧服务器（没有后两个接口，也不比对）；denied=没有写权限。

const norm = (v) => (v == null || String(v).trim() === '' ? null : String(v).trim())
export const FIELDS = ['client', 'matterType', 'openedAt', 'nextStep', 'counterparty']
const today = () => { const d = new Date(); return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}` }
const biz = (message, more) => Object.assign(new Error(message), { code: 1 }, more)
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/

export function profileServer(db) {
  db.source ||= {}
  /** source 为 default 的值是推算出来的，库里没有 */
  const stored = (key) => (db.source[key] === 'default' ? null : norm(db.fields[key]))
  const row = (key) => ({ fieldKey: key, label: key, fieldValue: norm(db.fields[key]), source: norm(db.fields[key]) ? db.source[key] || 'user' : null })
  const write = (key, value) => { db.fields[key] = norm(value) || ''; db.source[key] = 'user' }
  const changed = (key) => biz('这一项已在别处修改', { reason: 'PROFILE_CHANGED', data: { field: row(key) } })
  const gate = () => { if (db.denied) throw biz('无权修改该项目', db.old ? {} : { reason: 'FORBIDDEN' }) }
  const noRoute = () => { if (db.old) throw Object.assign(new Error('not found'), { status: db.old === 405 ? 405 : 404 }) }
  const born = (t) => JSON.stringify([t.title, t.notes, t.status, t.dueDate, t.assigneeId, t.files])
  const born0 = new Map()
  return {
    fields: () => FIELDS.map(row),
    put(key, value, expected) {
      gate()
      if (!db.old && stored(key) !== norm(expected) && stored(key) !== norm(value)) throw changed(key)
      write(key, value)
      return { data: row(key) }
    },
    complete({ expected, taskUid }) {
      noRoute(); gate()
      if (!UUID.test(taskUid)) throw biz('bad uid')
      const again = db.tasks.find((t) => t.uid === taskUid)
      if (again) return { data: { field: row('nextStep'), task: { ...again } } }
      if (stored('nextStep') !== norm(expected) || !norm(expected)) throw changed('nextStep')
      const text = stored('nextStep')
      const task = { id: db.nextId++, uid: taskUid, projectId: 3, title: text.slice(0, 500), notes: text.length > 500 ? text : null, type: 'TODO', status: 'DONE', source: 'next_step', dueDate: today(), updatedAt: '2026-12-23T10:00:00' }
      db.tasks.push(task); born0.set(taskUid, born(task))
      write('nextStep', '')
      return { data: { field: row('nextStep'), task: { ...task } } }
    },
    restore({ taskUid, value }) {
      noRoute(); gate()
      const task = db.tasks.find((t) => t.uid === taskUid)
      if (stored('nextStep') !== null && stored('nextStep') !== norm(value)) throw changed('nextStep')
      write('nextStep', value)
      const taskKept = !!task && born0.get(taskUid) !== born(task)
      if (task && !taskKept) db.tasks = db.tasks.filter((t) => t !== task)
      return { data: { field: row('nextStep'), taskKept } }
    },
  }
}
