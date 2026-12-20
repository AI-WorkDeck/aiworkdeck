// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Track B 回归测试（dev-board#2557）：整表追问 + 格级引用跳转、批量标色/归类/筛选与锁保护/撤销、一键 Word 尽调报告、Excel 风险底色。
import test from 'node:test'
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { M, seededHost, runAll, openPanel, tick } from './lib/panel-env.mjs'

const require = createRequire(import.meta.url)
const XLSX = require('../web/xlsx.js')

const t = (k, p) => {
  let s = k
  if (p) Object.keys(p).forEach((x) => { s = s.replace('{' + x + '}', String(p[x])) })
  return s
}

test('model: risk flags, batch reclassification precedence, lock protection and Excel fills', () => {
  const cols = [{ id: 'q1', title: '控制权变更', prompt: '是否需同意', type: 'text', order: 0 }]
  const rows = [
    { fileId: '1', pathAtAdd: 'A.docx', order: 0 },
    { fileId: '2', pathAtAdd: 'B.docx', order: 1 },
    { fileId: '3', pathAtAdd: 'C.docx', order: 2 }
  ]
  const files = new Map(rows.map((r) => [r.fileId, { id: r.fileId, path: r.pathAtAdd, name: r.pathAtAdd }]))
  const cells = new Map([
    ['1:q1', { fileId: '1', columnId: 'q1', status: 'done', basis: 'clause', verified: true, value: { text: '原AI值1' } }],
    ['2:q1', { fileId: '2', columnId: 'q1', status: 'done', basis: 'clause', verified: true, value: { text: '原AI值2' } }],
    ['3:q1', { fileId: '3', columnId: 'q1', status: 'done', basis: 'clause', verified: true, value: { text: '原AI值3' } }]
  ])
  const rv = new Map([
    ['1:q1', { state: 'edited', value: '律师手改', flag: 'red', flagReason: '需同意' }],
    ['2:q1', { batchValue: '仅通知', flag: 'amber', flagReason: '需提前通知' }],
    ['3:q1', { flag: 'green' }]
  ])
  const ctx = { files, cells, cols, rows, rv, run: null, runFiles: new Map() }

  const i1 = M.cellInfo(rows[0], cols[0], ctx, t)
  const i2 = M.cellInfo(rows[1], cols[0], ctx, t)
  const i3 = M.cellInfo(rows[2], cols[0], ctx, t)
  assert.equal(i1.d.text, '律师手改')
  assert.equal(i1.locked, true)
  assert.equal(i1.flag, 'red')
  assert.equal(i2.d.text, '仅通知')
  assert.equal(i2.locked, false)
  assert.equal(i2.batchEdited, true)
  assert.equal(i2.flag, 'amber')
  assert.equal(i3.d.text, '原AI值3')
  assert.equal(i3.locked, false)
  assert.equal(i3.flag, 'green')

  const cnt = M.counts(ctx, t)
  assert.deepEqual(cnt.rf, { red: 1, amber: 1, green: 1 })

  const onlyRed = M.visibleRows(ctx, { search: '', chip: { k: 'r', v: 'red' }, filters: {}, sort: null }, t)
  assert.deepEqual(onlyRed.map((r) => r.fileId), ['1'])

  const nlRows = M.visibleRows(ctx, { search: '', chip: null, filters: {}, sort: null, nlFilter: { fileIds: ['2', '3'] } }, t)
  assert.deepEqual(nlRows.map((r) => r.fileId), ['2', '3'])

  const ex = M.exportRows(ctx, rows, t)
  assert.ok(ex.mainFills[1].includes('red'))
  assert.ok(ex.mainFills[2].includes('amber'))
  assert.ok(ex.mainFills[3].includes('green'))
  const xlsxBytes = XLSX.buildXlsx([{ name: '审阅表', rows: ex.main, widths: ex.mainWidths, fills: ex.mainFills }])
  const text = Buffer.from(xlsxBytes).toString('utf8')
  assert.ok(text.includes('s="3"'), 'Red fill style index should appear in worksheet XML')
  assert.ok(text.includes('s="4"'), 'Amber fill style index should appear in worksheet XML')
  assert.ok(text.includes('s="5"'), 'Green fill style index should appear in worksheet XML')
})

test('panel: Ask Over the Table click-to-cell citation, Batch Preview/Apply/Undo, and Word DD Report', async () => {
  const files = [
    { id: '101', path: '合同/A.docx', name: 'A.docx' },
    { id: '102', path: '合同/B.docx', name: 'B.docx' }
  ]
  const cols = [{ id: 'q1', title: '控制权变更', prompt: '是否需同意', type: 'text' }]
  const host = await seededHost({
    files,
    cols,
    answer: (file) => ({
      basis: 'clause',
      verified: true,
      value: { text: file.id === '101' ? '需书面同意' : '无限制', reason: '测试理由' },
      quotes: file.id === '101' ? [{ text: '第十二条 须经书面同意。', locator: { type: 'docx', quote: '第十二条 须经书面同意。' } }] : []
    })
  })
  await runAll(host, cols, files)
  const tableId = host.tableId

  const calls = []
  const origCall = host.call.bind(host)
  host.call = async (method, params) => {
    calls.push({ method, params })
    if (method === 'tabular.ask') {
      return {
        tableId,
        tableName: '重大合同审阅',
        answer: '### 核查结论\n\n未读文件：`扫描件.pdf`\n\n---\n\n| 序号 | 合同 | 结论 |\n| :--- | :--- | :--- |\n| 1 | A \\| B.docx | 需书面同意 [[cell:' + tableId + ':101:q1|A.docx · 控制权变更]] |\n| 2 | B.docx | 无限制 [[cell:' + tableId + ':102:q1\\|B.docx · 控制权变更]] |',
        citations: [{ tableId, fileId: '101', colId: 'q1', fileName: 'A.docx', colTitle: '控制权变更' }],
        coverage: { totalFiles: 2, readableFiles: 2, unreadableFiles: 0, failedFiles: 0, missingFiles: 0, queuedFiles: 0 }
      }
    }
    if (method === 'tabular.batchPreview') {
      return {
        previewId: 'pv_1',
        tableId,
        operation: 'flag',
        summary: '将需书面同意的合同标红',
        affectedCells: 1,
        affectedRows: 1,
        skippedLockedCount: 1,
        changes: [{ fileId: '101', fileName: 'A.docx', colId: 'q1', colTitle: '控制权变更', afterFlag: 'red', reason: '需书面同意' }]
      }
    }
    if (method === 'tabular.batchApply') {
      await origCall('docs.patch', { id: tableId, set: { 'rv:101:q1': { flag: 'red', flagReason: '需书面同意' } } })
      return { batchId: 'b_1', tableId, operation: 'flag', appliedCells: 1, appliedRows: 1, skippedLockedCount: 1 }
    }
    if (method === 'tabular.batchUndo') {
      await origCall('docs.patch', { id: tableId, remove: ['rv:101:q1'] })
      return { batchId: 'b_1', tableId, restoredEntries: 0, removedEntries: 1 }
    }
    if (method === 'tabular.ddReport') {
      return { fileId: '777', fileName: '重大合同审阅-法律尽调报告.docx', filePath: '尽调报告/重大合同审阅-法律尽调报告.docx', includedFiles: 2, redFlagCount: 1, unreadableCount: 0 }
    }
    if (method === 'ui.openFile') return {}
    return origCall(method, params)
  }

  const p = await openPanel(host)
  try {
    // 1. Open Ask Over the Table & click inline cell citation
    p.q('[data-act="ask"]').click()
    await tick()
    const askInput = p.q('#ask-q')
    assert.ok(askInput, 'Ask textarea should render')
    askInput.value = '哪些合同控制权变更需同意？'
    askInput.dispatchEvent(new p.w.Event('input', { bubbles: true }))
    p.q('[data-act="askRun"]').click()
    await tick()

    const citeBtns = [...p.qa('.cite-pill')]
    assert.equal(citeBtns.length, 2, 'Both unescaped and Markdown-table-escaped [[cell:...\\|...]] citations must render as pills')
    const citeBtn = citeBtns[0]
    assert.equal(citeBtn.textContent, 'A.docx · 控制权变更')
    assert.equal(citeBtns[1].textContent, 'B.docx · 控制权变更')
    assert.ok(p.q('code.ask-code') && p.q('code.ask-code').textContent === '扫描件.pdf', 'Inline backticks in Ask answer must render as <code>')
    assert.ok(p.q('table.ask-tbl'), 'Markdown pipe table in Ask answer must render as structured HTML table')
    assert.ok(p.q('table.ask-tbl').textContent.includes('A | B.docx'), 'Escaped pipe in Markdown cell must render literally without shifting columns')
    assert.ok(p.q('hr.ask-hr'), 'Markdown horizontal rule in Ask answer must render as <hr>')
    assert.ok(!p.q('.ask-res').textContent.includes(':---'), 'Ask answer must never expose raw markdown separator pipes')
    assert.ok(!p.q('.ask-res').textContent.includes('[[cell:'), 'Ask answer must never expose raw [[cell:...]] tokens')
    citeBtn.click()
    await tick()

    assert.equal(p.state().sel.row, '101')
    assert.equal(p.state().sel.col, 'q1')
    assert.equal(p.state().panel, 'cell')

    // 2. Batch Preview (shows skipped locked warning + opt-in checkbox) -> Apply -> Undo
    p.q('[data-act="ask"]').click()
    await tick()
    p.q('[data-asktab="batch"]').click()
    await tick()
    const batchInp = p.q('#batch-q')
    batchInp.value = '把需要书面同意的合同标红'
    batchInp.dispatchEvent(new p.w.Event('input', { bubbles: true }))
    p.q('[data-act="batchPreview"]').click()
    await tick()

    assert.ok(p.q('.batch-skip'), 'Skipped locked cells notice must appear')
    assert.ok(p.q('[data-batchoverride]'), 'Opt-in override checkbox must appear')
    assert.equal(p.q('[data-batchoverride]').checked, false, 'Override must default to unchecked')

    p.q('[data-act="batchApply"]').click()
    await tick()
    assert.equal(p.state().T.rv.get('101:q1')?.flag, 'red')
    assert.ok(p.q('[data-act="batchUndo"]'), 'One-click undo button must appear')

    p.q('[data-act="batchUndo"]').click()
    await tick()
    assert.equal(p.state().T.rv.get('101:q1'), undefined)

    // 3. One-click Word DD Report -> Open in editor
    p.q('[data-act="export"]').click()
    await tick()
    p.q('[data-m="ddReport"]').click()
    await tick()
    p.q('[data-act="ddGenerate"]').click()
    await tick()
    const openBtn = p.q('[data-act="ddOpen"]')
    assert.ok(openBtn, 'Open in editor button should appear after report generation')
    openBtn.click()
    await tick()
    assert.ok(calls.some((c) => c.method === 'ui.openFile' && c.params.fileId === '777'))

    // 4. External sidebar.command focus-cell from right-hand AI Assistant clears active filter and opens target cell
    const searchEl = p.q('#search')
    searchEl.value = '不存在的文件名'
    searchEl.dispatchEvent(new p.w.Event('input', { bubbles: true }))
    await tick()
    assert.equal(p.state().rows.length, 0, 'search filter should hide all rows before focus-cell')
    host.emit('sidebar.command', { command: 'focus-cell', tableId, fileId: '102', colId: 'q1' })
    await tick()
    assert.equal(p.state().ui.search, '', 'focus-cell should clear search filter if target row was hidden')
    assert.equal(p.q('#search').value, '', 'focus-cell should clear search input DOM value')
    assert.equal(p.state().sel.row, '102')
    assert.equal(p.state().sel.col, 'q1')
    assert.equal(p.state().panel, 'cell')
  } finally {
    p.close()
  }
})
