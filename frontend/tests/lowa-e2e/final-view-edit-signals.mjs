#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2166 (owner feedback 12-08 item 2): with many tracked changes, Backspace/Delete/Cut in the final view
// took seconds per key (hung at 200 changes). The engine re-touches every hidden redline on each edit and calls the
// JS modify listener once per touch; each call also re-scanned every redline. The fix suspends the listener around
// single-call edits and scans only for view-only invalidations. This guards the contract, not a timing:
//   - each edit runs with ZERO listener callbacks and posts exactly ONE 'modified' (autosave fires once);
//   - each edit still advances reviewRevision, so revision accept/reject and inline completion see it as a change;
//   - no redline scan per edit;
//   - one edit = one undo step; undo/redo (also of Accept all) post one 'modified' with no listener callback (#2173);
//   - new deletions are tracked (author, date, text) and every change survives save as .docx and reopen;
//   - the same holds in all three views (final, simple markup, all markup);
//   - a final-view edit does not slow down after autosaves and review-panel reads (no leaked engine ranges);
//   - search and review-list reads (find_navigate, find_text_locations, list_revisions) leave no engine ranges alive.
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import JSZip from 'jszip'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor, keepDebugReadsInPlace } from './_boot.mjs'

const PARAS = 200, EVERY = 4 // 50 ins+del pairs = 100 tracked changes
const run = s => `<w:r><w:t xml:space="preserve">${s}</w:t></w:r>`
async function trackedDoc() {
  const zip = new JSZip()
  zip.file('[Content_Types].xml', '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>')
  zip.file('_rels/.rels', '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>')
  let id = 1, body = ''
  for (let i = 0; i < PARAS; i++) {
    const text = `第 ${i + 1} 条：双方按照本合同约定履行各自义务，违约方赔偿对方损失。`
    body += EVERY && i % EVERY === 0
      ? `<w:p>${run(text)}<w:ins w:id="${id++}" w:author="甲" w:date="2026-09-10T08:00:00Z">${run('（新增' + i + '）')}</w:ins><w:del w:id="${id++}" w:author="乙" w:date="2026-09-10T08:00:00Z"><w:r><w:delText>原第${i}项。</w:delText></w:r></w:del></w:p>`
      : `<w:p>${run(text)}</w:p>`
  }
  zip.file('word/document.xml', `<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>${body}<w:sectPr><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440"/></w:sectPr></w:body></w:document>`)
  return Array.from(await zip.generateAsync({ type: 'uint8array' }))
}

const DEBUG = `debug_edit_signals() { let m = null; try { m = !!xModel.isModified(); } catch (e) {} return { success: true, posts: self.__sig.posts, calls: self.__sig.calls, scans: self.__sig.scans, redlines: countRedlines(), revision: reviewRevision, modified: m, live: zetajs && typeof zetajs.liveProxies === 'function' ? zetajs.liveProxies() : null }; },`
preflight()
const server = await startServer({ patchServed(url, bytes) {
  if (url === '/office_thread.js') {
    let s = keepDebugReadsInPlace(bytes.toString(), ['debug_edit_signals'])
    const one = (from, to) => { assert.equal(s.split(from).length, 2, 'anchor: ' + from); s = s.replace(from, to) }
    one('function post(cmd, data) {', "self.__sig = { posts: 0, calls: 0, scans: 0 };\nfunction post(cmd, data) { if (cmd === 'modified') self.__sig.posts++;")
    one('    modified() {', '    modified() { self.__sig.calls++;')
    one('function hasParagraphSpanningDeletion() {', 'function hasParagraphSpanningDeletion() { self.__sig.scans++;')
    one('const EXEC = {', 'const EXEC = {\n' + DEBUG)
    return Buffer.from(s)
  }
  if (/^\/assets\/editor-.*\.js$/.test(url)) return Buffer.from(bytes.toString().replace(/(['"])get_hyperlink_at_cursor\1/, m => m + ',"debug_edit_signals"'))
  return bytes
} })
const browser = await launchBrowser(await loadPuppeteer())
let failures = 0
const check = (label, ok, detail = '') => { console.log((ok ? 'PASS  ' : 'FAIL  ') + label + (detail ? '  — ' + detail : '')); if (!ok) failures++ }
try {
  const page = await openEditor(browser, { clipboard: false })
  const exec = (a, p = {}) => page.evaluate((a2, p2) => window.__loExecutor.executeCommand(a2, p2), a, p)
  const ok = async (a, p) => { const r = await exec(a, p); assert.equal(r && r.success, true, a + ': ' + JSON.stringify(r).slice(0, 300)); return r }
  const sig = () => ok('debug_edit_signals')
  const bytesOf = () => page.evaluate(async () => {
    const r = await window.__loExecutor.executeCommand('export_document', { name: 'tracked.docx' })
    return r && r.bytes ? Array.from(r.bytes) : null
  })
  const doc = await trackedDoc()

  for (const view of ['final', 'margin', 'all']) {
    await ok('load_document', { name: 'tracked.docx', bytes: doc })
    await ok('set_revision_view', { mode: view })
    await new Promise(r => setTimeout(r, 500))
    const base = await sig()
    check(`${view}: fixture carries 100 tracked changes`, base.redlines === 100, String(base.redlines))

    // Each single-call edit: zero listener callbacks, one 'modified', no redline scan.
    // Each edit: [label, cursor set-up (not measured), the edit itself (measured)].
    const edits = [
      ['delete_selection', () => ok('select_paragraph', { index: 41 }), () => ok('delete_selection')],
      ['delete_backward (Backspace)', async () => { await ok('select_paragraph', { index: 61 }); await ok('collapse_selection', { to: 'end' }) }, () => ok('delete_backward')],
      ['delete_forward (Delete)', async () => { await ok('select_paragraph', { index: 81 }); await ok('collapse_selection', { to: 'start' }) }, () => ok('delete_forward')],
      ['replace_selection (paste)', () => ok('select_paragraph', { index: 101 }), () => ok('replace_selection', { text: '替换后的条款。' })],
      ['insert_at_cursor (typing)', async () => { await ok('select_paragraph', { index: 121 }); await ok('collapse_selection', { to: 'end' }) }, () => ok('insert_at_cursor', { text: '甲' })],
      ['insert_paragraph (Enter)', async () => { await ok('select_paragraph', { index: 141 }); await ok('collapse_selection', { to: 'end' }) }, () => ok('insert_paragraph', {})],
    ]
    for (const [label, prep, edit] of edits) {
      await prep()
      const before = await sig()
      await edit()
      const after = await sig()
      check(`${view}: ${label} posts exactly one 'modified'`, after.posts - before.posts === 1, JSON.stringify({ before, after }))
      check(`${view}: ${label} runs with no listener callback and no redline scan`,
        after.calls === before.calls && after.scans === before.scans, JSON.stringify({ calls: after.calls - before.calls, scans: after.scans - before.scans }))
      check(`${view}: ${label} advances the review-staleness token (reviewRevision)`, after.revision > before.revision, `${before.revision} -> ${after.revision}`)
      check(`${view}: ${label} is recorded as a tracked change`, after.redlines > before.redlines, `${before.redlines} -> ${after.redlines}`)
    }

    // One edit = one undo step.
    await ok('select_paragraph', { index: 161 })
    const u0 = await sig()
    await ok('delete_selection')
    const u1 = await sig()
    await ok('undo')
    const u2 = await sig()
    check(`${view}: one Undo takes back the whole delete`, u1.redlines > u0.redlines && u2.redlines === u0.redlines, `${u0.redlines} -> ${u1.redlines} -> ${u2.redlines}`)
    // dev-board#2173: undo/redo replay many writes (each touched redline); the listener stays off for the
    // step and one 'modified' is posted after it. Accept all + Undo is the worst case (every redline comes back).
    const undoSignals = (label, a, b) => check(`${view}: ${label} posts exactly one 'modified' with no listener callback`,
      b.posts - a.posts === 1 && b.calls === a.calls, JSON.stringify({ posts: b.posts - a.posts, calls: b.calls - a.calls }))
    undoSignals('Undo', u1, u2)
    await ok('redo')
    const u3 = await sig()
    check(`${view}: Redo puts the delete back`, u3.redlines === u1.redlines, `${u2.redlines} -> ${u3.redlines}`)
    undoSignals('Redo', u2, u3)
    await ok('resolve_all_revisions', { action: 'accept' })
    const a1 = await sig()
    await ok('undo')
    const a2 = await sig()
    check(`${view}: Undo after Accept all brings every tracked change back`, a1.redlines === 0 && a2.redlines === u3.redlines, `${u3.redlines} -> ${a1.redlines} -> ${a2.redlines}`)
    undoSignals('Undo after Accept all', a1, a2)

    // Save as .docx and reopen: every change survives; the new deletion keeps text, author and date.
    const saved = await sig()
    const out = await bytesOf()
    check(`${view}: exported`, !!out && out.length > 1000)
    const xml = await (await JSZip.loadAsync(Uint8Array.from(out))).file('word/document.xml').async('string')
    const ins = (xml.match(/<w:ins\b/g) || []).length, del = (xml.match(/<w:del\b/g) || []).length
    check(`${view}: saved document.xml has the original 50 ins / 50 del plus the new ones`, ins > 50 && del > 50, `ins ${ins} del ${del}`)
    await ok('load_document', { name: 'tracked.docx', bytes: out })
    const reopened = await sig()
    check(`${view}: same number of tracked changes after reopen`, reopened.redlines === saved.redlines, `${saved.redlines} vs ${reopened.redlines}`)
    const list = await ok('list_revisions', { limit: 500, locate: false })
    const mine = (list.revisions || list.items || []).filter(r => /Delet/i.test(r.type || '') && r.author !== '乙')
    check(`${view}: new deletions keep their text, author and date after reopen`,
      mine.length >= 1 && mine.every(r => r.author && r.date && (r.text || '').length > 0), JSON.stringify(mine.slice(0, 2)))
  }

  // Edits must not get slower over a session. Every autosave export from the final view scans the
  // redlines, and the review panel lists them; each read used to leave ~1,000 engine cursors/ranges
  // alive, and the final view services every live range on each edit: after 8 autosaves one Backspace
  // took ~220 ms instead of ~25 ms on the 1,000-change fixture, and kept growing.
  await ok('load_document', { name: 'tracked-1000.docx', bytes: Array.from(readFileSync(new URL('./fixtures/tracked-1000.docx', import.meta.url))) })
  await ok('set_revision_view', { mode: 'final' })
  const backspaceMs = async index => {
    await ok('select_paragraph', { index }); await ok('collapse_selection', { to: 'end' })
    const ms = []
    for (let i = 0; i < 3; i++) { const t = Date.now(); await ok('delete_backward'); ms.push(Date.now() - t) }
    return ms.sort((a, b) => a - b)[1]
  }
  const fresh = await backspaceMs(1200)
  for (let i = 0; i < 8; i++) {
    await ok('delete_backward')
    await ok('export_document', { name: 'tracked-1000.docx' })
    await ok('list_revisions', { limit: 500 })
  }
  const later = await backspaceMs(1100)
  check('final view: a Backspace after 8 autosaves and review-panel reads costs about the same as on a fresh document',
    later <= fresh * 2 + 15, `fresh ${fresh} ms, after ${later} ms`)

  // The worker calls that read ranges must free them: each live range or cursor is a mark the engine services on
  // every later edit. Counted directly as live zetajs proxies, since a few hundred per call cost only ~1 ms per key
  // at first and would hide in timing noise. One warm-up call first (the paragraph index is built once), then the
  // median growth of three calls. Unreleased, these were ~370-550 (find_navigate), ~200 (find_text_locations:
  // hits and context cursors; ~100 remain from the bookmark inserts' change events) and ~900 (list_revisions).
  const growth = async (action, params) => {
    await ok(action, params)
    const d = []
    for (let i = 0; i < 3; i++) { const l0 = (await sig()).live; await ok(action, params); d.push((await sig()).live - l0) }
    return d.sort((a, b) => a - b)[1]
  }
  for (const [action, params, max] of [
    ['find_navigate', { keyword: '条' }, 50],
    ['list_revisions', { limit: 500 }, 300],
    ['find_text_locations', { keyword: '条' }, 150], // last: its bookmark inserts edit the document
  ]) {
    const g = await growth(action, params)
    check(`${action} frees the engine ranges and cursors it reads`, Number.isInteger(g) && g <= max, `+${g} live proxies per call (max ${max})`)
  }
} finally {
  await browser.close(); server.close()
}
console.log(failures ? `\n${failures} failed` : '\nall passed')
process.exit(failures ? 1 : 0)
