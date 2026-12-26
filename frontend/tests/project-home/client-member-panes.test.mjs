// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// The two overview panes, mounted with what the server answers a client member.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { cleanup, loadApp, mount, settle } from './_overview-mount.mjs'

test('overview: with what the server answers a client member, only titles and dates; no request for lawyer data', async (ctx) => {
  ctx.after(cleanup)
  const field = (fieldKey, fieldValue = null) => ({ fieldKey, label: fieldKey, fieldValue, source: fieldValue ? 'user' : null })
  // the next step entry is not in the answer; the task has every key, the lawyer's ones empty
  const fields = [field('client', 'Client Co'), field('matterType'), field('openedAt'), field('counterparty', 'Other Co')]
  const task = { id: 1, uid: 'u', projectId: 3, title: 'Hearing', status: 'OPEN', dueDate: '2030-01-05', dueTime: null, type: null, priority: null, notes: null,
    assigneeId: null, assigneeName: null, remindBefore: null, fileId: null, fileName: null, files: [], source: null, createdAt: null, updatedAt: null }
  // any other request throws
  const app = loadApp({ api: { getProjectProfile: async () => ({ data: { fields } }), getProjectTasks: async () => ({ data: { tasks: [task] } }) } })
  const props = { projectId: 3, canEdit: false, isClient: true, accessReady: true }
  const next = mount(app.load('components/project-home/ProjectNextPane.vue').default, { ...props, userId: 2, homeOpen: true })
  const home = mount(app.load('components/project-home/ProjectHomePane.vue').default, { ...props, compact: true })
  await settle()
  assert.deepEqual([...new Set(app.names())].sort(), ['getProjectProfile', 'getProjectTasks'])
  assert.match(next.text(), /Hearing/)
  assert.equal(next.$$('.next-row').length, 1)
  for (const gone of ['.next-hero', '.next-check', '.next-row-assignee', '.next-files', '.next-conversations', '.next-add-task', 'button']) assert.equal(next.$(gone), null, gone)
  assert.match(home.text(), /Client Co/)
  assert.match(home.text(), /Other Co/)
  assert.equal(home.$$('.profile-field').length, 2, 'no row for what is empty or not in the answer')
  assert.equal(home.$('button'), null)
  for (const pane of [next, home]) assert.doesNotMatch(pane.text(), /null|undefined|nextStep/)
})
