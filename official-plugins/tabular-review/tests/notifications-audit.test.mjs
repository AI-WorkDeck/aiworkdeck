// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import Audit from '../web/audit-export.js'
import { openPanel, seededHost, runAll, tick } from './lib/panel-env.mjs'

test('audit export follows every cursor, preserves long values and escapes spreadsheet formulas', async () => {
  const long = 'contract\n"quoted",📄'.repeat(5000)
  const events = Array.from({ length: 1001 }, (_, i) => ({ id: String(i), newValue: i === 1000 ? long : '=1+1' }))
  const calls = []
  const result = await Audit.load({ listAudit: async (table, file, col, limit, after) => {
    calls.push(after)
    const start = Number(after || 0)
    return { events: events.slice(start, start + limit), next: start + limit < events.length ? String(start + limit) : null }
  } }, 'table')
  assert.deepEqual(calls, [undefined, '500', '1000'])
  assert.equal(result.length, 1001)
  assert.equal(result[1000].newValue, long)
  assert.ok(Audit.csv(result).includes('"\'=1+1"'))
  const rows = Audit.rows([result[1000]])
  assert.equal(rows.slice(1).map(r => r[Audit.fields.indexOf('newValue')]).join(''), long)
  assert.ok(rows.slice(1).every(r => r.every(v => v.length <= 32767)))
})

test('notification badge opens persisted delivery, jumps to exact cell and marks it read', async () => {
  const files = [{ id: '11', path: 'A.docx' }, { id: '12', path: 'B.docx' }]
  const cols = [{ id: 'law', title: 'Law', prompt: 'Which law?', type: 'text' }]
  const host = await seededHost({ files, cols, collab: true })
  const original = host.call.bind(host)
  let read = false
  host.call = async (method, params) => {
    if (method === 'tabular.notifications.list') return { notifications: [{ id: 'n1', kind: 'COMMENT_MENTION', read,
      target: { tableId: host.tableId, fileId: '12', columnId: 'law' } }], unread: read ? 0 : 1 }
    if (method === 'tabular.notifications.read') { assert.equal(params.id, 'n1'); read = true; return { read: true } }
    return original(method, params)
  }
  const panel = await openPanel(host, { language: 'en-US' })
  try {
    assert.equal(panel.q('.notification-badge').textContent, '1')
    panel.q('[data-act="notifications"]').click(); await tick()
    assert.match(panel.q('#menu').textContent, /mentioned/)
    panel.q('[data-m="notifyOpen"]').click(); await tick(100)
    assert.ok(read)
    assert.equal(panel.state().sel.row, '12')
    assert.equal(panel.state().sel.col, 'law')
    assert.equal(panel.state().cellTab, 'comments')
    assert.equal(panel.q('.notification-badge'), null)
  } finally { panel.close() }
})

test('mention picker inserts a scoped identity token', async () => {
  const host = await seededHost({ files: [{ id: '11', path: 'A.docx' }], cols: [{ id: 'law', title: 'Law', prompt: 'Law?', type: 'text' }], collab: true })
  await runAll(host, [{ id: 'law', title: 'Law', prompt: 'Law?', type: 'text' }], [{ id: '11' }])
  const panel = await openPanel(host)
  try {
    panel.cell('11', 'law').querySelector('button').click(); await tick()
    panel.q('[data-celltab="comments"]').click(); await tick()
    const select = panel.q('[data-mention]')
    const option = select.options[1]
    select.value = option.value
    select.dispatchEvent(new panel.w.Event('change', { bubbles: true }))
    assert.equal(panel.q('#cm-body').value, '@[' + option.textContent + '](' + option.value + ') ')
  } finally { panel.close() }
})

test('notification loading and denied/read-error states preserve an honest unread badge', async () => {
  const host = await seededHost({ files: [{ id: '11', path: 'A.docx' }], cols: [{ id: 'law', title: 'Law', prompt: 'Law?', type: 'text' }], collab: true })
  const original = host.call.bind(host)
  let deniedLists = 2, release, readFails = true
  host.call = async (method, params) => {
    if (method === 'tabular.notifications.list') {
      if (deniedLists-- > 0) throw Object.assign(new Error(), { code: 'permission_denied' })
      return new Promise(resolve => { release = resolve })
    }
    if (method === 'tabular.notifications.read') {
      if (readFails) throw Object.assign(new Error(), { code: 'invoke_failed' })
      return { read: true }
    }
    return original(method, params)
  }
  const panel = await openPanel(host, { language: 'en-US' })
  try {
    assert.equal(panel.q('.notification-badge'), null)
    panel.q('[data-act="notifications"]').click(); await tick()
    assert.ok(panel.q('#menu [role="alert"]'))
    panel.q('[data-m="notifyRefresh"]').click(); await tick()
    assert.match(panel.q('#menu [role="status"]').textContent, /Loading/)
    release({ notifications: [{ id: 'n1', kind: 'ROW_ASSIGNED', read: false, target: { tableId: host.tableId, fileId: '11' } }], unread: 1 })
    await tick()
    panel.q('[data-m="notifyRead"]').click(); await tick()
    assert.equal(panel.q('.notification-badge').textContent, '1')
    readFails = false
    panel.q('[data-m="notifyRead"]').click(); await tick()
    assert.equal(panel.q('.notification-badge'), null)
  } finally { panel.close() }
})

test('deleted-table and missing-cell notifications do not change the current cell or mark read', async () => {
  for (const missingTable of [true, false]) {
    const host = await seededHost({ files: [{ id: '11', path: 'A.docx' }], cols: [{ id: 'law', title: 'Law', prompt: 'Law?', type: 'text' }], collab: true })
    const original = host.call.bind(host)
    let reads = 0, missingLoads = 0
    host.call = async (method, params) => {
      if (method === 'tabular.notifications.list') return { notifications: [{ id: 'n1', kind: 'COMMENT_MENTION', read: false,
        target: { tableId: missingTable ? 'deleted-table' : host.tableId, fileId: missingTable ? '11' : '999', columnId: 'law' } }], unread: 1 }
      if (method === 'tabular.notifications.read') { reads++; return { read: true } }
      if (method === 'docs.get' && params.id === 'deleted-table') { missingLoads++; throw Object.assign(new Error(), { code: 'not_found' }) }
      return original(method, params)
    }
    const panel = await openPanel(host, { language: 'en-US' })
    try {
      panel.q('[data-act="notifications"]').click(); await tick()
      panel.q('[data-m="notifyOpen"]').click(); await tick(100)
      assert.equal(panel.state().T.id, host.tableId)
      assert.equal(panel.state().cellTab, 'details')
      assert.equal(reads, 0)
      assert.equal(missingLoads, missingTable ? 1 : 0)
      assert.equal(panel.q('.notification-badge').textContent, '1')
      assert.match(panel.q('.toast').textContent, missingTable ? /not found|deleted/i : /no longer|not.*table/i)
    } finally { panel.close() }
  }
})
