// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Track C (dev-board#2558): Row Assignees & Filter, Cell Comments & Immutable Activity Log & Lock/Unlock,
// External Scoped Read-Only Share panel, and Excel export with Assignee + optional Comments sheet.
import test from 'node:test'
import assert from 'node:assert/strict'
import { openPanel, seededHost, runAll, tick } from './lib/panel-env.mjs'
import M from '../web/table-model.js'

const rowIds = (p) => [...p.qa('tbody tr.r')].map((tr) => tr.dataset.row)

const FILES = [
  { id: '11', path: '01_采购/合同A.docx', name: '合同A.docx' },
  { id: '12', path: '01_采购/合同B.docx', name: '合同B.docx' },
  { id: '13', path: '02_许可/IP协议C.docx', name: 'IP协议C.docx' }
]
const COLS = [
  { id: 'coc', title: '控制权变更', prompt: '控制权变更后果', type: 'yesno' },
  { id: 'term', title: '合同期限', prompt: '合同期限长度', type: 'text' }
]

test('Track C 1: 按行指派（单行 + 批量）、按人筛选与计数条联动、Excel 导出含负责人列', async (t) => {
  const host = await seededHost({ files: FILES, cols: COLS, collab: true })
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())

  // Single-row assign row 11 to 张律师 (userId=1, current user)
  p.q('[data-assignrow="11"]').click(); await tick()
  p.q('#menu [data-m="setRowAssign"][data-uid="1"]').click(); await tick(30)
  assert.equal(p.state().assignments.get('11').assigneeName, '张律师')

  // Multi-row batch assign rows 12 & 13 to 李律师 (userId=2)
  const chk12 = p.q('input[data-selrow="12"]')
  const chk13 = p.q('input[data-selrow="13"]')
  chk12.checked = true; chk12.dispatchEvent(new p.w.Event('change', { bubbles: true })); await tick()
  chk13.checked = true; chk13.dispatchEvent(new p.w.Event('change', { bubbles: true })); await tick()
  assert.match(p.q('.tr-batch').textContent, /已选 2 行/)
  p.q('[data-act="batchAssignMenu"]').click(); await tick()
  p.q('#menu [data-m="setBatchAssign"][data-uid="2"]').click(); await tick(30)
  assert.equal(p.state().assignments.get('12').assigneeName, '李律师')
  assert.equal(p.state().assignments.get('13').assigneeName, '李律师')

  // Filter: 指派给我 -> only row 11, count bar updates to 1 份 / 2 格
  p.q('[data-act="assigneeFilter"]').click(); await tick()
  p.q('#menu [data-m="af"][data-v="mine"]').click(); await tick()
  assert.deepEqual(rowIds(p), ['11'])
  assert.match(p.q('.tr-count').textContent, /1 份/)
  assert.match(p.q('.tr-count').textContent, /2 格/)

  // Filter: 指定成员 李律师 -> rows 12, 13, count bar updates to 2 份
  p.q('[data-act="assigneeFilter"]').click(); await tick()
  p.q('#menu [data-m="af"][data-v="user:2"]').click(); await tick()
  assert.deepEqual(rowIds(p), ['12', '13'])
  assert.match(p.q('.tr-count').textContent, /2 份/)

  // Filter: 未指派 -> 0 rows
  p.q('[data-act="assigneeFilter"]').click(); await tick()
  p.q('#menu [data-m="af"][data-v="unassigned"]').click(); await tick()
  assert.deepEqual(rowIds(p), [])

  // Clear filter & verify Excel export rows include 负责人 column when assigned
  p.q('[data-act="clearFilters"]').click(); await tick()
  const exported = M.exportRows(
    { files: p.state().files, cells: p.state().cells, cols: p.state().T.cols, rows: p.state().T.rows, rv: p.state().T.rv, run: null, runFiles: new Map(), assignments: p.state().assignments },
    p.state().T.rows,
    (k) => k
  )
  assert.equal(exported.main[0][3], 'panel.export.assignee')
  assert.equal(exported.main[1][3], '张律师')
  assert.equal(exported.main[2][3], '李律师')
})

test('Track C 2: 格子评论（发表/回复/解决）、显式锁定防编辑与重跑、风险标记与操作审计时间线', async (t) => {
  const host = await seededHost({ files: FILES, cols: COLS, collab: true })
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())

  // Open cell (11, coc)
  p.cell('11', 'coc').querySelector('button').click(); await tick()

  // Post a comment, reply, resolve
  p.q('[data-celltab="comments"]').click(); await tick(30)
  p.q('#cm-body').value = '请核对第 12 条除外情形'
  p.q('[data-act="postComment"]').click(); await tick(30)
  assert.match(p.q('.cm-list').textContent, /请核对第 12 条除外情形/)
  assert.equal(p.q('td[data-cell="11|coc"] .cm-badge').textContent, '1')

  // Reply
  p.q('[data-cmreply]').click(); await tick()
  p.q('#cm-body').value = '已核对，关联方转让豁免'
  p.q('[data-act="postComment"]').click(); await tick(30)
  assert.equal(p.qa('.cm-item.reply').length, 1)

  // Resolve root comment (dims both root and child reply in the resolved thread)
  p.q('[data-cmresolve]').click(); await tick(30)
  assert.equal(p.qa('.cm-item.resolved').length, 2)

  // Verify Excel export with includeComments produces Comments sheet
  const withComments = M.exportRows(
    { files: p.state().files, cells: p.state().cells, cols: p.state().T.cols, rows: p.state().T.rows, rv: p.state().T.rv, run: null, runFiles: new Map(), assignments: p.state().assignments },
    p.state().T.rows,
    (k) => k,
    { includeComments: true, comments: p.state().cellComments.get('11:coc').list }
  )
  assert.ok(withComments.comments && withComments.comments.length === 3, 'Header + 2 comments in exported comments sheet')

  // Switch back to Details, set unified Risk Flag = red, and Lock cell (no redundant #cell-risk dropdown)
  p.q('[data-celltab="details"]').click(); await tick()
  assert.equal(p.q('#cell-risk'), null, 'Duplicate #cell-risk dropdown must not coexist with unified flag buttons')
  assert.ok(p.q('td[data-cell="11|coc"]').classList.contains('has-cm'), 'Commented cell must reserve padding via has-cm class')
  p.q('[data-setflag="red"]').click(); await tick(30)
  assert.ok(p.q('td[data-cell="11|coc"]').classList.contains('f-red'))

  p.q('[data-act="toggleLock"]').click(); await tick(30)
  assert.equal(M.isExplicitLocked(p.state().T.rv.get('11:coc')), true)
  assert.equal(p.q('[data-act="edit"]'), null, 'Locked cell must not offer Edit button')
  assert.equal(p.q('[data-act="rerunCell"]'), null, 'Locked cell must not offer Rerun button')
  // Locking an unconfirmed cell MUST keep a valid classification (never undefined) in counts & Excel export
  const lockedInfo = M.cellInfo(p.state().T.rows[0], p.state().T.cols[0],
    { files: p.state().files, cells: p.state().cells, cols: p.state().T.cols, rows: p.state().T.rows, rv: p.state().T.rv, run: null, runFiles: new Map() },
    (k) => k)
  assert.ok(lockedInfo.cat && lockedInfo.cat !== 'undefined', 'Unconfirmed locked cell must preserve valid cat: ' + lockedInfo.cat)
  assert.equal(lockedInfo.explicitLocked, true)
  const expLocked = M.exportRows(
    { files: p.state().files, cells: p.state().cells, cols: p.state().T.cols, rows: p.state().T.rows, rv: p.state().T.rv, run: null, runFiles: new Map(), assignments: p.state().assignments },
    p.state().T.rows, (k) => k)
  assert.ok(!JSON.stringify(expLocked.main).includes('undefined'), 'Excel export must never output panel.cc.undefined for locked unconfirmed cell')

  // Locked cell must be excluded from single-column run (file 11 dropped) and placed in skip for multi-column run
  const runCtx = { files: p.state().files, cells: p.state().cells, cols: p.state().T.cols, rows: p.state().T.rows, rv: p.state().T.rv, run: null, runFiles: new Map() }
  const colPlan = M.runPlan(M.columnTargets('coc', runCtx), runCtx)
  assert.ok(!colPlan.files.includes('11'), 'Single-column run must drop file 11 when its cell is explicitly locked')
  const multiPlan = M.runPlan(M.columnTargets('coc', runCtx).concat(M.columnTargets('term', runCtx)), runCtx)
  assert.ok(multiPlan.skip.some(([f, c]) => f === '11' && c === 'coc'), 'Multi-column run must put explicitly locked cell in skip')

  // Switch to Activity Log tab and verify recorded timeline events (localized, no raw unlocked/locked tokens)
  p.q('[data-celltab="audit"]').click(); await tick(30)
  const auditText = p.q('.au-list').textContent
  assert.match(auditText, /锁定格子/)
  assert.match(auditText, /风险标记变更/)
  assert.match(auditText, /红旗/)
  assert.match(auditText, /新增评论/)
  assert.ok(!auditText.includes('unlocked'), 'Audit timeline must not leak raw English unlocked token in Chinese UI')

  // Unlock restores Edit button
  p.q('[data-celltab="details"]').click(); await tick()
  p.q('[data-act="toggleLock"]').click(); await tick(30)
  assert.equal(M.isExplicitLocked(p.state().T.rv.get('11:coc')), false)
  assert.ok(p.q('[data-act="edit"]'))

  // Injecting a docs.patch failure on Confirm must NOT record a false LAWYER_CONFIRMED audit event
  const auditCountBefore = host.calls('tabular.audit.record').length
  const origCall = host.call
  host.call = async (m, params) => {
    if (m === 'docs.patch') throw Object.assign(new Error('simulated save failure'), { code: 'invoke_failed' })
    return origCall(m, params)
  }
  p.q('[data-act="confirm"]').click(); await tick(40)
  host.call = origCall
  assert.equal(host.calls('tabular.audit.record').length, auditCountBefore,
    'Failed writeRv must not emit a false LAWYER_CONFIRMED audit event')
})

test('Track C 3: 对外安全只读分享面板（管理员创建、展示一次性链接、吊销；非管理员隐藏入口）', async (t) => {
  // Admin can open Share panel, create a scoped share link, and revoke it
  const host = await seededHost({ files: FILES, cols: COLS, collab: { canShare: true } })
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())

  assert.ok(p.q('[data-act="share"]'), 'Admin must see Share button')
  p.q('[data-act="share"]').click(); await tick(30)

  // Uncheck second column ("term") so only "coc" is shared
  const termChk = p.q('input[data-shcol="term"]')
  termChk.checked = false; termChk.dispatchEvent(new p.w.Event('change', { bubbles: true }))
  p.q('#sh-title').value = '给客户的只读合同表'
  p.q('#sh-pass').value = 'Pass2026'
  p.q('[data-act="createShare"]').click(); await tick(30)

  const urlEl = p.q('#sh-created-url')
  assert.ok(urlEl, 'One-time share URL input displayed after creation')
  assert.match(urlEl.value, /\/share\/tabular\//)
  const createCall = host.calls('tabular.shares.create')[0]
  assert.deepEqual(createCall.params.selectedColumns, ['coc'])
  assert.equal(createCall.params.passcode, 'Pass2026')

  // Revoke link immediately
  p.q('[data-revokeshare]').click(); await tick(30)
  assert.match(p.q('.sh-item').textContent, /已吊销/)
  assert.equal(p.q('[data-revokeshare]'), null)

  // Non-admin (canShare: false) must NOT see the Share button
  const hostNoShare = await seededHost({ files: FILES, cols: COLS, collab: { canShare: false } })
  await runAll(hostNoShare, COLS, FILES)
  const p2 = await openPanel(hostNoShare)
  t.after(() => p2.close())
  assert.equal(p2.q('[data-act="share"]'), null, 'Non-admin must not see external share button')
})
