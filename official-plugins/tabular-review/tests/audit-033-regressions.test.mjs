// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Regression tests for Independent Audit 0.3.3 fixes (dev-board#2572):
// - P0-6: Confirming a batch-reclassified cell MUST freeze the effective value (adapted from confirm-batch-probe.mjs)
//         and persist identically across reload, audit log, and Excel export.
// - P0-4: Stale file / prompt change / File Group scope change invalidates prior confirmed status in table-model.
// - P0-1 / P0-2 UI: Partial Ask coverage & Batch parse-failure/unknown disclosures render cleanly.
// - P1-11: Ask panel expand/wide toggle + compact citation pills with full path/label in tooltip.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'
import { M, seededHost, runAll, openPanel, tick } from './lib/panel-env.mjs'

test('P0-6 (probe adaptation): confirmCell freezes batchValue instead of deleting it and reverting to original extraction', async () => {
  const source = readFileSync(new URL('../web/panel.js', import.meta.url), 'utf8')
  const start = source.indexOf('  function confirmCell(advance) {')
  const end = source.indexOf('  function saveEdit()', start)
  assert.ok(start >= 0 && end > start, 'confirmCell function bounds must be found')

  const col = { id: 'q', title: 'Classification', prompt: 'Classify', type: 'text' }
  const row = { fileId: '1', order: 0 }
  const cell = { fileId: '1', columnId: 'q', status: 'done', basis: 'clause', verified: true, value: { text: 'Original extraction' }, quotes: [], seq: 1 }
  const ctx = {
    rows: [row],
    cols: [col],
    files: new Map([['1', { id: '1', name: 'fixture.docx', path: 'fixture.docx' }]]),
    cells: new Map([['1:q', cell]]),
    rv: new Map([['1:q', { batchValue: 'Reclassified value', batchNote: 'Normalized', batch: { batchId: 'b_probe', op: 'reclassify' } }]]),
    runFiles: new Map(),
    run: null
  }
  const t = (k) => k
  const before = M.cellInfo(row, col, ctx, t)
  const audit = []
  const sandbox = {
    M,
    S: { T: { id: 'fixture' } },
    t,
    curCell: () => ({ r: row, c: col, info: before }),
    canReview: (cc) => cc && cc.info.kind === 'answer' && !!cc.info.cell,
    writeRv: async (k, v) => { ctx.rv.set(k, v); return true },
    recordAuditSafe: (...args) => audit.push(args),
    renderSide: () => {},
    move: () => {},
    toast: () => {}
  }
  vm.runInNewContext(source.slice(start, end) + '\nconfirmCell(false);', sandbox)
  await new Promise((resolve) => setImmediate(resolve))

  const after = M.cellInfo(row, col, ctx, t)
  const storedRv = ctx.rv.get('1:q')
  assert.equal(before.d.text, 'Reclassified value')
  assert.equal(after.d.text, 'Reclassified value', 'Confirm MUST preserve the displayed batch-reclassified value')
  assert.equal(after.cat, 'confirmed')
  assert.equal(after.locked, true)
  assert.equal(storedRv.batchValue, 'Reclassified value', 'batchValue must remain persisted')
  assert.equal(storedRv.confirmedValue, 'Reclassified value', 'confirmedValue provenance must be recorded')
  assert.equal(storedRv.confirmedFrom, 'batch')
  assert.equal(storedRv.confirmedBatchId, 'b_probe')
  assert.equal(audit[0][4], 'Reclassified value', 'Audit event must match persisted value')
})

test('P0-6 full panel cycle: batch reclassify -> confirm -> reload -> export & audit all agree', async () => {
  const files = [{ id: '101', name: 'Contract_A.docx', path: '01_Contracts/Contract_A.docx', size: 1000 }]
  const cols = [{ id: 'q1', title: 'Classification', prompt: 'Classify', type: 'text', order: 0 }]
  const host = await seededHost({
    files,
    cols,
    answer: () => ({ basis: 'clause', verified: true, value: { type: 'text', text: 'Original extraction', reason: 'Clause 5' }, quotes: [] })
  })
  await runAll(host, cols, files)
  await host.call('docs.patch', {
    id: host.tableId,
    set: {
      'rv:101:q1': { batchValue: 'Normalized Consent Required', batchNote: 'Taxonomy v1', batch: { batchId: 'b_99', op: 'reclassify' } }
    }
  })

  const auditCalls = []
  const origCall = host.call
  host.call = async (method, params) => {
    if (method === 'tabular.members') {
      return { currentUserId: 1, isAdmin: true, canShare: false, members: [{ userId: 1, name: 'Lawyer', role: 'OWNER' }] }
    }
    if (method === 'tabular.assignments.list') return { assignments: [] }
    if (method === 'tabular.comments.counts') return { counts: {} }
    if (method === 'tabular.audit.record') {
      auditCalls.push(params)
      return { event: { id: 'ev1', ...params } }
    }
    return origCall(method, params)
  }

  const p = await openPanel(host)
  try {
    p.cell('101', 'q1').querySelector('button').click()
    await tick()
    assert.match(p.q('.ans .big').textContent, /Normalized Consent Required/)

    // Click Confirm
    p.q('[data-act="confirm"]').click()
    await tick(25)
    assert.match(p.cell('101', 'q1').textContent, /Normalized Consent Required/, 'Grid cell must stay on batch value after confirm')
    assert.equal(auditCalls.length, 1)
    assert.equal(auditCalls[0].eventType, 'LAWYER_CONFIRMED')
    assert.equal(auditCalls[0].newValue, 'Normalized Consent Required')

    // Reload table from persisted entries (simulating full panel reload)
    const p2 = await openPanel(host)
    try {
      const cellText = p2.cell('101', 'q1').textContent
      assert.match(cellText, /Normalized Consent Required/, 'Reloaded panel must preserve confirmed batch value')
      assert.ok(!cellText.includes('Original extraction'), 'Must NEVER revert to original AI extraction after reload')
      const exported = M.exportRows(
        { rows: p2.state().T.rows, cols: p2.state().T.cols, files: p2.state().files, cells: p2.state().cells, rv: p2.state().T.rv, runFiles: p2.state().runFiles, run: p2.state().run },
        p2.state().T.rows, (k) => k
      )
      assert.equal(exported.main[1][3], 'Normalized Consent Required', 'Excel/Word export must match confirmed batch value')
      assert.equal(exported.main[1][5], 'panel.cc.confirmed')
    } finally {
      p2.close()
    }
  } finally {
    p.close()
  }
})

test('P0-4 frontend staleness: stale_file, prompt change, and File Group scope change invalidate confirmed status', () => {
  const col = { id: 'q1', title: 'Governing Law', prompt: 'What is the governing law?', type: 'text' }
  const row = { fileId: '1', order: 0, scopeSeq: 0 }
  const baseCell = {
    fileId: '1', columnId: 'q1', status: 'done', basis: 'clause', verified: true, seq: 5,
    promptHash: M.promptHash(col), value: { type: 'text', text: 'PRC Law' }, quotes: []
  }
  const rv = { state: 'confirmed', aiHash: M.answerHash(baseCell), aiSeq: 5, scopeSeq: 0 }
  const t = (k) => k
  const mk = (r, c, cell) => M.cellInfo(r, c, {
    rows: [r], cols: [c],
    files: new Map([['1', { id: '1', name: 'A.docx', path: 'A.docx' }]]),
    cells: new Map([['1:q1', cell]]),
    rv: new Map([['1:q1', rv]]),
    runFiles: new Map(), run: null
  }, t)

  assert.equal(mk(row, col, baseCell).cat, 'confirmed')
  assert.equal(mk(row, col, { ...baseCell, status: 'stale_file' }).cat, 'stale', 'stale_file must invalidate confirmation')
  assert.equal(mk(row, { ...col, prompt: 'Updated prompt?' }, baseCell).cat, 'stale', 'prompt change must invalidate confirmation')
  assert.equal(mk({ ...row, scopeSeq: 6, groupFileIds: ['1', '2'] }, col, baseCell).cat, 'stale', 'File Group scope change must invalidate confirmation')
})

test('P0-1/P0-2 UI disclosure & P1-11 Ask wide toggle and compact citation pills', async () => {
  const longName = '01_Contracts/Subfolder_Alpha/Master_Supply_Agreement_Vendor_Long_Version_2026_Final.docx'
  const files = [{ id: '101', name: 'Master_Supply_Agreement_Vendor_Long_Version_2026_Final.docx', path: longName, size: 1000 }]
  const cols = [{ id: 'q1', title: 'Change of Control & Consent Requirement', prompt: 'Consent?', type: 'text', order: 0 }]
  const host = await seededHost({ files, cols })
  const tableId = host.tableId

  const origCall = host.call
  host.call = async (method, params) => {
    if (method === 'tabular.ask') {
      return {
        tableId, tableName: 'Ask UX Table',
        answer: `参见 [[cell:${tableId}:101:q1|${longName} · Change of Control & Consent Requirement]]。`,
        citations: [], strippedInvalidCitations: 0,
        coverage: { totalFiles: 2000, readableFiles: 1995, unreadableFiles: 5, failedFiles: 0, missingFiles: 0, queuedFiles: 0 },
        chunksUsed: 48, totalRows: 2000, scannedRows: 1880, truncatedRows: 120, failedChunks: 1, truncatedCells: 3, reduceRounds: 2
      }
    }
    if (method === 'tabular.batchPreview') {
      return {
        previewId: 'pv_1', tableId, operation: 'reclassify', summary: '归类',
        overrideLocked: false, affectedCells: 1, affectedRows: 1, skippedLockedCount: 0,
        totalCandidates: 2000, inspectedCount: 1960, failedCount: 40, uninspectedCount: 0,
        failedRowIds: ['301'], plannedEditCount: 1,
        changes: [{ fileId: '101', fileName: 'A.docx', colId: 'q1', colTitle: 'q1', beforeValue: 'old', afterValue: 'new', beforeFlag: 'none', afterFlag: 'none', reason: 'r', locked: false }],
        skippedLockedSamples: []
      }
    }
    return origCall(method, params)
  }

  const p = await openPanel(host)
  try {
    p.q('[data-act="ask"]').click()
    await tick()

    // P1-11: Toggle wide Ask panel
    const wideBtn = p.q('[data-act="toggleAskWide"]')
    assert.ok(wideBtn, 'Ask panel must expose expand/wide toggle button')
    assert.ok(!p.q('.side').classList.contains('side-wide'))
    wideBtn.click()
    await tick()
    assert.ok(p.q('.side').classList.contains('side-wide'), 'Clicking expand must apply .side-wide class')

    // P0-1 UI disclosure + P1-11 compact citation pill
    p.q('#ask-q').value = '汇总控制权变更'
    p.q('#ask-q').dispatchEvent(new p.w.Event('input', { bubbles: true }))
    p.q('[data-act="askRun"]').click()
    await tick()

    const partialBanner = p.q('.ask-warn')
    assert.ok(partialBanner, 'Partial Ask coverage must render unmistakable warning banner')
    assert.match(partialBanner.textContent, /1880.*2000.*120/)
    const askWarns = [...p.w.document.querySelectorAll('.ask-warn')]
    assert.ok(askWarns.some((el) => /3/.test(el.textContent) && /截断|clip|truncat/i.test(el.textContent)),
      'truncatedCells > 0 must render an explicit cell-truncation disclosure banner')

    const pill = p.q('.cite-pill')
    assert.ok(pill)
    assert.ok(pill.textContent.length < longName.length, 'Long citation pill must display compact short label')
    assert.ok(pill.title.includes(longName), 'Full path/label must be preserved in tooltip')

    // P2 (P1-11): Keyboard focus must stay on toggleAskWide after clicking it
    const wideAfter = p.q('[data-act="toggleAskWide"]')
    wideAfter.focus()
    wideAfter.click()
    await tick()
    assert.equal(p.w.document.activeElement && p.w.document.activeElement.getAttribute('data-act'), 'toggleAskWide',
      'Toggling Ask panel width must preserve keyboard focus on the toggle button')

    // P0-2 UI disclosure for malformed batch parse failures
    p.q('[data-asktab="batch"]').click()
    await tick()
    p.q('#batch-q').value = '归类'
    p.q('#batch-q').dispatchEvent(new p.w.Event('input', { bubbles: true }))
    p.q('[data-act="batchPreview"]').click()
    await tick()

    const batchWarn = p.q('.batch-warn')
    assert.ok(batchWarn, 'Batch parse failures must render unmistakable warning banner')
    assert.match(batchWarn.textContent, /40.*2000/)
  } finally {
    p.close()
  }
})

test('Round 2 regressions: P0-6 unconfirm preserves batch value, P0-2 applied NL filter retains unknown count, P0-4 transitive & batch dependency staleness', async () => {
  // 1. P0-4 transitive dependency A -> B -> C and upstream batchValue staleness in table-model.js
  const t = (k) => k
  const colA = { id: 'A', title: 'Col A', prompt: 'Old A', type: 'text', order: 0 }
  const colB = { id: 'B', title: 'Col B', prompt: 'B', type: 'text', order: 1, dependsOnColumnIds: ['A'] }
  const colC = { id: 'C', title: 'Col C', prompt: 'C', type: 'text', order: 2, dependsOnColumnIds: ['B'] }
  const row = { fileId: '1', pathAtAdd: 'Doc1.docx', order: 0 }
  const cellA = { fileId: '1', columnId: 'A', status: 'done', basis: 'clause', verified: true, value: { type: 'text', text: 'vA' }, quotes: [], seq: 1, updatedAt: '2026-12-20T10:00:00Z', promptHash: M.promptHash(colA) }
  const cellB = { fileId: '1', columnId: 'B', status: 'done', basis: 'clause', verified: true, value: { type: 'text', text: 'vB' }, quotes: [], seq: 1, updatedAt: '2026-12-20T10:00:00Z', promptHash: M.promptHash(colB) }
  const cellC = { fileId: '1', columnId: 'C', status: 'done', basis: 'clause', verified: true, value: { type: 'text', text: 'vC' }, quotes: [], seq: 1, updatedAt: '2026-12-20T10:00:00Z', promptHash: M.promptHash(colC) }
  const rvCConfirmed = { state: 'confirmed', aiSeq: 1, aiHash: M.answerHash(cellC) }

  // 1a. Prompt change on A (even with explicit lock on A) must transitively stale B AND C and invalidate C's confirmation
  const colAUpdated = { ...colA, prompt: 'New A' }
  const ctxPrompt = {
    cols: [colAUpdated, colB, colC], rows: [row],
    files: new Map([['1', { id: '1', name: 'Doc1.docx', path: 'Doc1.docx' }]]),
    cells: new Map([['1:A', cellA], ['1:B', cellB], ['1:C', cellC]]),
    rv: new Map([['1:A', { locked: true }], ['1:C', rvCConfirmed]]),
    runFiles: new Map(), run: null
  }
  assert.equal(M.cellInfo(row, colAUpdated, ctxPrompt, t).cat, 'stale')
  assert.equal(M.cellInfo(row, colB, ctxPrompt, t).cat, 'stale', 'Explicit lock on A must not block stale propagation to B')
  assert.equal(M.cellInfo(row, colC, ctxPrompt, t).cat, 'stale', 'Transitive dependency A -> B -> C must mark C stale and invalidate confirmation')

  // 1b. Batch reclassification on A must invalidate downstream B AND C
  const ctxBatch = {
    cols: [colA, colB, colC], rows: [row],
    files: new Map([['1', { id: '1', name: 'Doc1.docx', path: 'Doc1.docx' }]]),
    cells: new Map([['1:A', cellA], ['1:B', cellB], ['1:C', cellC]]),
    rv: new Map([
      ['1:A', { batchValue: 'Reclassified A', batch: { batchId: 'b9', at: '2026-12-20T12:00:00Z' } }],
      ['1:C', rvCConfirmed]
    ]),
    runFiles: new Map(), run: null
  }
  assert.equal(M.cellInfo(row, colB, ctxBatch, t).cat, 'stale', 'Upstream batchValue change must mark B stale')
  assert.equal(M.cellInfo(row, colC, ctxBatch, t).cat, 'stale', 'Upstream batchValue change must transitively mark C stale')

  // 2. P0-6 Unconfirming a batch-confirmed cell MUST preserve batchValue instead of reverting to raw AI extraction
  //    + P0-2 Applying an NL filter with failed/unknown rows MUST keep unknown disclosure on .nl-pill
  const files = [
    { id: '101', name: 'Match_Doc.docx', path: 'Match_Doc.docx', size: 1000 },
    { id: '102', name: 'Unknown_Doc.docx', path: 'Unknown_Doc.docx', size: 1000 }
  ]
  const cols = [{ id: 'q1', title: '控制权变更', prompt: '是否需同意？', type: 'text', order: 0 }]
  const host = await seededHost({
    files,
    cols,
    answer: () => ({ basis: 'clause', verified: true, value: { type: 'text', text: '旧原始提取值', reason: '原理由' }, quotes: [] })
  })
  await runAll(host, cols, files)
  const tableId = host.tableId
  const key = '101:q1'
  const origCall = host.call
  host.call = async (method, params) => {
    if (method === 'tabular.batchPreview') {
      return {
        previewId: '', tableId, operation: 'filter', summary: '筛选控制权变更',
        overrideLocked: false, affectedCells: 0, affectedRows: 1, skippedLockedCount: 0,
        totalCandidates: 2, inspectedCount: 1, failedCount: 1, uninspectedCount: 0,
        failedRowIds: ['102'], plannedEditCount: 0,
        changes: [], skippedLockedSamples: [],
        filter: {
          matchingFileIds: ['101'], summary: '筛选控制权变更',
          totalCandidates: 2, inspectedCount: 1, failedCount: 1, uninspectedCount: 0, failedRowIds: ['102']
        }
      }
    }
    return origCall(method, params)
  }
  await host.call('docs.patch', {
    id: tableId,
    set: {
      [`rv:${key}`]: {
        batchValue: '归类结论：需书面同意',
        batchNote: '批量归类',
        batch: { batchId: 'b_keep', at: '2026-12-20T00:00:00Z' }
      }
    }
  })

  const p = await openPanel(host)
  try {
    // Confirm the batch-reclassified cell
    p.cell('101', 'q1').querySelector('button').click()
    await tick()
    p.q('[data-act="confirm"]').click()
    await tick(25)
    assert.match(p.cell('101', 'q1').textContent, /归类结论：需书面同意/)

    // Re-select row 101 (confirmCell advances selection to row 102) and click UNCONFIRM -> batchValue MUST be preserved!
    p.cell('101', 'q1').querySelector('button').click()
    await tick()
    const unconfirmBtn = p.q('[data-act="unconfirm"]')
    assert.ok(unconfirmBtn, 'Unconfirm action must be available for confirmed cell')
    unconfirmBtn.click()
    await tick(25)

    const rvAfterUnconfirm = p.state().T.rv.get(key)
    assert.ok(rvAfterUnconfirm, 'rv entry must remain with preserved batchValue after unconfirm')
    assert.equal(rvAfterUnconfirm.state, undefined, 'Confirmation state must be cleared by unconfirm')
    assert.equal(rvAfterUnconfirm.batchValue, '归类结论：需书面同意', 'Unconfirm MUST preserve batchValue instead of reverting to raw AI extraction')
    assert.match(p.cell('101', 'q1').textContent, /归类结论：需书面同意/)

    // Now test P0-2 NL filter apply preserves failedCount / unknown warning on .nl-pill
    p.q('[data-act="ask"]').click()
    await tick()
    p.q('[data-asktab="batch"]').click()
    await tick()
    p.q('#batch-q').value = '筛选高风险'
    p.q('#batch-q').dispatchEvent(new p.w.Event('input', { bubbles: true }))
    p.q('[data-act="batchPreview"]').click()
    await tick()
    p.q('[data-act="batchApply"]').click()
    await tick()

    const nlPill = p.q('.nl-pill')
    assert.ok(nlPill, 'Applied NL filter must display .nl-pill')
    assert.ok(nlPill.classList.contains('warn'), 'NL filter with failed/unknown rows must mark .nl-pill with warn class')
    assert.equal(nlPill.getAttribute('data-unknown'), '1', 'NL filter pill must retain exact unknown/failed count')
    assert.match(nlPill.textContent, /1.*1/, 'NL filter pill must show both matched count and unknown/failed count')
  } finally {
    p.close()
  }
})
