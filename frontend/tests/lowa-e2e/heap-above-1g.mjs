#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Real engine, 2 GB heap only (r12, dev-board#1939): Word, Excel and PPT still edit, save and reopen
// correctly when the engine works above 1.2 GB, addresses the 1 GB engine never used.
// Pins patterned filler (and plugs the holes below it) until the malloc top passes the target, then for
// each format: load -> edit -> export -> reload -> check the edit; finally checks no byte of the filler
// changed. Skips on the 1 GB engine.
//
// Run:  npm run test:lowa-heap-above-1g   (from frontend/)
// Env:  same as run.mjs; LOWA_HEAP_TARGET_MB (default 1250).
import assert from 'node:assert/strict'
import fs from 'node:fs'; import os from 'node:os'; import path from 'node:path'
import { execFileSync } from 'node:child_process'
import { here, preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'
const TARGET_MB = Number(process.env.LOWA_HEAP_TARGET_MB || 1250)
const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-heap-above-'))
const docx = path.join(tmp, 'long-contract.docx'); execFileSync('python3', [path.join(here, 'fixtures/gen-long-contract.py'), docx])
const xlsx = path.resolve(here, '../../../scripts/eval/fixtures/case-ledger.xlsx')
const pptx = path.join(here, 'fixtures/impress-smoke.pptx')
preflight()
const server = await startServer(); const browser = await launchBrowser(await loadPuppeteer())
const out = {}
try {
  const page = await openEditor(browser)
  const exec = (a, p = {}) => page.evaluate((a, p) => window.__loExecutor.executeCommand(a, p), a, p)
  const ok = async (a, p) => { const r = await exec(a, p); assert.notEqual(r && r.success, false, a + ': ' + JSON.stringify(r).slice(0, 300)); return r }
  const roundtrip = (name, snap) => page.evaluate(async (name, snap) => {
    const r = await window.__loExecutor.executeCommand('export_document', { name, saveSnapshotId: snap })
    if (!r || r.success === false || !r.bytes) return { success: false, r: JSON.stringify(r).slice(0, 200) }
    const l = await window.__loExecutor.executeCommand('load_document', { name: 'reopen-' + name, bytes: Array.from(r.bytes) })
    return { success: l && l.success !== false, size: r.size, kind: l && l.kind }
  }, name, snap)
  const topMB = () => page.evaluate(() => { const M = globalThis.Module; const p = M._malloc(16 << 20); M._free(p); return (p + (16 << 20)) / 1048576 })
  const limit = (await ok('get_engine_heap')).limitBytes / 1048576
  if (limit < 2048) { console.log(JSON.stringify({ skipped: 'engine heap is ' + limit + ' MB; this test needs the 2 GB engine' })); process.exitCode = 0 } else {
  // boot a first document so the engine's own startup allocations sit below the filler
  await ok('load_document', { name: 'warm.docx', bytes: Array.from(fs.readFileSync(docx)) })
  out.topAfterWarmMB = Math.round(await topMB())
  const pinned = await page.evaluate((target) => {
    const M = globalThis.Module, blocks = []
    const top = () => { const p = M._malloc(16 << 20); M._free(p); return (p + (16 << 20)) / 1048576 }
    while (top() < target) { const n = 32 << 20, p = M._malloc(n); if (!p) break; M.HEAPU8.fill(0xA5, p, p + n); for (let o = 0; o < n; o += 4096) M.HEAPU32[(p + o) >>> 2] = (p + o) >>> 0; blocks.push([p, n]) }
    // plug holes below the target too, so the engine's later allocations land above it
    let holes = 0
    for (;;) { const n = 256 << 10, p = M._malloc(n); if (!p) break; if (p + n > target * 1048576) { M._free(p); break } M.HEAPU8.fill(0xA5, p, p + n); for (let o = 0; o < n; o += 4096) M.HEAPU32[(p + o) >>> 2] = (p + o) >>> 0; blocks.push([p, n]); holes++ }
    globalThis.__fill = blocks; return { blocks: blocks.length, holes, mb: Math.round(blocks.reduce((a, b) => a + b[1], 0) / 1048576), lastEndMB: Math.round((blocks.at(-1)[0] + blocks.at(-1)[1]) / 1048576) }
  }, TARGET_MB)
  out.filler = pinned; out.topAfterFillMB = Math.round(await topMB())
  const heap0 = await ok('get_engine_heap'); out.gaugeAfterFillMB = Math.round(heap0.usedBytes / 1048576); out.method = heap0.method

  // Word
  const w = await ok('load_document', { name: 'long-contract.docx', bytes: Array.from(fs.readFileSync(docx)) })
  assert.equal(w.kind, 'writer')
  const before = await ok('get_document_text', { startParagraph: 0, maxParagraphs: 10000, bulk: true })
  await ok('insert_at_cursor', { text: 'ABOVE-1G-MARKER 高地址' })
  out.wordGaugeMB = Math.round((await ok('get_engine_heap')).usedBytes / 1048576)
  const wx = await roundtrip('long-contract.docx', 1); assert.ok(wx.success && wx.kind === 'writer', 'word roundtrip ' + JSON.stringify(wx))
  const after = await ok('get_document_text', { startParagraph: 0, maxParagraphs: 10000, bulk: true })
  const allText = JSON.stringify(after)
  assert.ok(allText.includes('ABOVE-1G-MARKER 高地址'), 'word marker survives export+reload')
  assert.equal(after.totalParagraphs, before.totalParagraphs, 'paragraph count after round trip')
  out.word = { paragraphs: after.totalParagraphs, exportBytes: wx.size }

  // Excel
  const x = await ok('load_document', { name: 'case-ledger.xlsx', bytes: Array.from(fs.readFileSync(xlsx)) })
  assert.equal(x.kind, 'calc')
  await ok('sheet_write_cells', { startCell: 'H2', rows: [['ABOVE-1G', 12345.5], ['小写 xyz abc', 42]] })
  const xx = await roundtrip('case-ledger.xlsx', 2); assert.ok(xx.success && xx.kind === 'calc', 'excel roundtrip ' + JSON.stringify(xx))
  const xr = await ok('sheet_read_range', { range: 'H2:I3' })
  const xs = JSON.stringify(xr)
  assert.ok(xs.includes('ABOVE-1G') && xs.includes('12345.5') && xs.includes('小写 xyz abc'), 'excel cells survive: ' + xs.slice(0, 300))
  out.excel = 'H2:I3 round trip ok'; out.excelGaugeMB = Math.round((await ok('get_engine_heap')).usedBytes / 1048576)

  // PowerPoint
  const s = await ok('load_document', { name: 'impress-smoke.pptx', bytes: Array.from(fs.readFileSync(pptx)) })
  assert.equal(s.kind, 'impress')
  await ok('slide_write_notes', { slideNumber: 1, text: 'ABOVE-1G notes 备注' })
  const sx = await roundtrip('impress-smoke.pptx', 3); assert.ok(sx.success && sx.kind === 'impress', 'ppt roundtrip ' + JSON.stringify(sx))
  const sn = await ok('slide_read_notes', { slideNumber: 1 })
  assert.equal(sn.notes[0].text.trim(), 'ABOVE-1G notes 备注', 'ppt notes survive')
  out.ppt = 'notes round trip ok'; out.pptGaugeMB = Math.round((await ok('get_engine_heap')).usedBytes / 1048576)

  out.topEndMB = Math.round(await topMB())
  const heap1 = await ok('get_engine_heap'); out.gaugeEndMB = Math.round(heap1.usedBytes / 1048576)
  // filler intact?
  out.fillerIntact = await page.evaluate(() => { const M = globalThis.Module; let bad = 0
    for (const [p, n] of globalThis.__fill) for (let o = 0; o < n; o += 4096) { if (M.HEAPU32[(p + o) >>> 2] !== ((p + o) >>> 0)) bad++; if (M.HEAPU8[p + o + 4] !== 0xA5 || M.HEAPU8[p + o + 4095] !== 0xA5) bad++ }
    return bad === 0 ? true : bad })
  assert.equal(out.fillerIntact, true, 'filler pattern intact')
  console.log(JSON.stringify(out)); console.log(JSON.stringify({ pass: 1, fail: 0 }))
  }
} finally { await browser.close(); server.close() }
