#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Per-revision DOCX round-trip guard on the real LOWA engine (dev-board#1939).
// Must stay green before and after any engine slimming: open each fixture with
// tracked changes, export it untouched, and compare every revision (kind,
// author, covered text, order, date), every comment, and the accept-all /
// reject-all text. Comparison rules: _revision-structure.mjs.
//
// Known losses are listed in KNOWN_LOSSES with the exact loss line. A listed
// loss that no longer happens fails too, so the list cannot go stale.
//
// Run:  npm run test:lowa-revision-roundtrip      (from frontend/; prerequisites: _boot.mjs)
import fs from 'node:fs'
import JSZip from 'jszip'
import path from 'node:path'
import { fixture as layeredFixture, adjacentDeletions } from './_revision-fixture.mjs'
import { nestedTables, footnotesEndnotes, headersFooters, numberedClauses } from './_revision-stress-fixtures.mjs'
import { docxRevisionStructure, diffRevisionStructures } from './_revision-structure.mjs'
import { here, preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'

const file = (rel) => () => fs.readFileSync(path.resolve(here, rel))
const FIXTURES = {
  'synthetic all-kinds (contracts/revision-roundtrip.docx)': file('../../../fixtures/contracts/revision-roundtrip.docx'),
  'contracts/with-revisions.docx': file('../../../fixtures/contracts/with-revisions.docx'),
  'comment-batch-revisions.docx': file('fixtures/comment-batch-revisions.docx'),
  'merge/b13-rc086/other.docx': file('fixtures/merge/b13-rc086/other.docx'),
  'merge/b13b-real/main.docx (table cells)': file('fixtures/merge/b13b-real/main.docx'),
  'layered deletion over insertion': async () => Uint8Array.from(await layeredFixture(true)),
  'adjacent deletions by two authors': async () => Uint8Array.from(await adjacentDeletions()),
  'Word 365 w16du:dateUtc': wordDateUtcFixture,
  // Stress fixtures (issue #1937): shapes the base set misses. The structure
  // reader also compares footnote/endnote/header/footer parts, so a revision
  // lost outside document.xml fails here too.
  'stress: nested tables + merged cells': async () => Uint8Array.from(await nestedTables()),
  'stress: footnotes + endnotes': async () => Uint8Array.from(await footnotesEndnotes()),
  'stress: headers + footers + PAGE field': async () => Uint8Array.from(await headersFooters()),
  'stress: multi-level numbered clauses (CJK/Latin/numbers)': async () => Uint8Array.from(await numberedClauses()),
}

// A Word 365 file: w:date is the author's local time (UTC+8 here), w16du:dateUtc the true instant.
async function wordDateUtcFixture() {
  const zip = await JSZip.loadAsync(fs.readFileSync(path.resolve(here, '../../../fixtures/contracts/with-revisions.docx')))
  const xml = (await zip.file('word/document.xml').async('string'))
    .replace(/<w:document\b/, '<w:document xmlns:mc="http://schemas.openxmlformats.org/markup-compatibility/2006" xmlns:w16du="http://schemas.microsoft.com/office/word/2023/wordml/word16du"')
    .replace(/(<w:(?:ins|del)\b[^>]*?w:date="([^"]+)")/g, (m, open, date) => open + ' w16du:dateUtc="' + new Date(Date.parse(date) - 8 * 3600000).toISOString().replace('.000', '') + '"')
  if (!/mc:Ignorable/.test(xml)) zip.file('word/document.xml', xml.replace('xmlns:w16du=', 'mc:Ignorable="w16du" xmlns:w16du='))
  return zip.generateAsync({ type: 'uint8array' })
}

// fixture name -> exact loss lines the engine is known to produce today.
const KNOWN_LOSSES = {
  // The engine has no w16du:dateUtc model and drops it on import (found 2026-12-04, r11);
  // w:date (local time, Word's convention) survives, so Word still shows the right time.
  'Word 365 w16du:dateUtc': [
    'dateUtc of del by Synthetic Editor "百分之十"',
    'dateUtc of ins by Synthetic Editor "百分之二十"',
    'dateUtc of ins by Synthetic Editor "新增：争议解决前双方应先行友好协商不少于十五个工作日。"',
  ],
  // The engine drops the row-insertion mark (w:ins inside w:trPr) on import
  // (found 2026-12-05, issue #1937): the row's cell text survives as ordinary
  // text, so accept-all parity holds, but a reject-all in Word would no
  // longer remove the row. Cell-level revisions in nested/merged cells all
  // survive. Evidence: ROUNDTRIP_DUMP of this fixture shows 6 records after
  // export, the missing one being the trPr mark.
  'stress: nested tables + merged cells': [
    'revision count 7 -> 6',
    'lost ins/row by 丙审阅人 ""',
  ],
  // A footnote whose ENTIRE content is one insertion comes back flattened:
  // the text survives as plain text but the w:ins wrapper is gone (found
  // 2026-12-05, issue #1937; the exported word/footnotes.xml keeps footnote
  // id 2 with its text and no w:ins). Reject-all therefore keeps text it
  // should remove. Partial revisions inside a footnote survive untouched.
  'stress: footnotes + endnotes': [
    'word/footnotes.xml: revision count 3 -> 2',
    'word/footnotes.xml: lost ins by 乙审阅人 "第二条脚注整条插入"',
    'word/footnotes.xml: reject-all text differs',
  ],
  // The PAGE field survives as a complex field (fldChar/instrText), but the
  // engine re-evaluates it on export with no page rendered, so the cached
  // result digit changes 1 -> 0 (found 2026-12-05, issue #1937; exported
  // footer shows <w:instrText> PAGE </w:instrText> with result "0"). Word
  // re-evaluates the field on open, so readers see the right number; only
  // the cached result text differs, in both accept-all and reject-all views.
  'stress: headers + footers + PAGE field': [
    'footer(default): accept-all text differs',
    'footer(default): reject-all text differs',
  ],
}
// A known loss matches either the whole line (e.g. a part-prefixed "lost ..."
// line) or a prefix followed by the ": before -> after" detail separator.
const knownMatch = (line, known) => known.some((k) => line === k || line.startsWith(k + ':'))

preflight()
const server = await startServer({})
const browser = await launchBrowser(await loadPuppeteer())
let failed = 0
try {
  const page = await openEditor(browser, { clipboard: false })
  const tzOffsetMinutes = await page.evaluate(() => -new Date().getTimezoneOffset()) // now: the engine stamps with today's offset
  console.log('browser time zone offset (min): ' + tzOffsetMinutes)
  const exec = (a, p) => page.evaluate((a2, p2) => window.__loExecutor.executeCommand(a2, p2 || {}), a, p)
  for (const [name, read] of Object.entries(FIXTURES)) {
    const bytes = await read()
    const loaded = await exec('load_document', { name: 'roundtrip.docx', bytes: Array.from(bytes) })
    if (!loaded.success) { failed++; console.log('FAIL ' + name + ': load ' + JSON.stringify(loaded)); continue }
    const out = await page.evaluate(async () => {
      const r = await window.__loExecutor.executeCommand('export_document', { name: 'roundtrip.docx' })
      return { success: r.success, bytes: Array.from(r.bytes || []) }
    })
    if (!out.success) { failed++; console.log('FAIL ' + name + ': export'); continue }
    const before = await docxRevisionStructure(bytes)
    const after = await docxRevisionStructure(Uint8Array.from(out.bytes))
    const { losses } = diffRevisionStructures(before, after)
    const known = KNOWN_LOSSES[name] || []
    const unexpected = losses.filter((l) => !knownMatch(l, known))
    const fixed = known.filter((k) => !losses.some((l) => knownMatch(l, [k])))
    const summary = `${before.records.length} revisions, ${before.comments.length} comments`
    if (unexpected.length || fixed.length) {
      failed++
      console.log('FAIL ' + name + ' (' + summary + ')')
      for (const l of unexpected) console.log('    loss: ' + l)
      for (const l of fixed) console.log('    known loss no longer happens (remove it from KNOWN_LOSSES): ' + l)
    } else {
      console.log('PASS ' + name + ' (' + summary + (known.length ? `; ${known.length} known loss(es)` : '') + ')')
    }
    if (process.env.ROUNDTRIP_DUMP) {
      const dir = process.env.ROUNDTRIP_DUMP
      fs.mkdirSync(dir, { recursive: true })
      const slug = name.replace(/[^\w.-]+/g, '_')
      fs.writeFileSync(path.join(dir, slug + '.out.docx'), Uint8Array.from(out.bytes))
      fs.writeFileSync(path.join(dir, slug + '.json'), JSON.stringify({ before, after, losses }, null, 1))
    }
  }

  // Edited round trip: one new tracked insertion must leave every existing
  // revision intact, and the new one must be dated the way Word dates it:
  // w:date = the author's local wall-clock time followed by "Z" (MS-DOCX:
  // w16du:dateUtc carries the true UTC instant). Writing real UTC into w:date
  // would make Word show the revision off by the zone offset. CI runs at
  // TZ=Asia/Shanghai so the two cannot be confused.
  {
    const name = 'edited: one new insertion after load'
    const bytes = fs.readFileSync(path.resolve(here, '../../../fixtures/contracts/revision-roundtrip.docx'))
    const added = '新增尾句'
    await exec('load_document', { name: 'roundtrip.docx', bytes: Array.from(bytes) })
    await exec('load_document', { authorName: '陆知微' })
    await exec('set_track_changes', { on: true })
    await exec('goto', { type: 'end' })
    const stamped = new Date()
    const ins = await exec('insert_at_cursor', { text: added })
    const out = await page.evaluate(async () => {
      const r = await window.__loExecutor.executeCommand('export_document', { name: 'roundtrip.docx' })
      return { success: r.success, bytes: Array.from(r.bytes || []) }
    })
    const before = await docxRevisionStructure(bytes)
    const after = await docxRevisionStructure(Uint8Array.from(out.bytes))
    const fresh = after.records.filter((r) => r.kind === 'ins' && r.text === added)
    const rest = { ...after, records: after.records.filter((r) => !fresh.includes(r)), accepted: before.accepted, rejected: after.rejected }
    const { losses } = diffRevisionStructures(before, rest)
    const problems = [...losses]
    if (!ins.success || !out.success) problems.push('edit/export failed')
    if (after.accepted !== before.accepted + added) problems.push('accept-all text is not the original plus the new sentence')
    if (fresh.length !== 1 || fresh[0].author !== '陆知微') problems.push('expected one new insertion by 陆知微: ' + JSON.stringify(fresh))
    const shiftMin = fresh.length ? Math.round((Date.parse(fresh[0].date) - stamped.getTime()) / 60000) : NaN
    if (!(Math.abs(shiftMin - tzOffsetMinutes) <= 2)) {
      problems.push(`new revision w:date ${fresh[0]?.date} is not local wall-clock time (now ${stamped.toISOString()}, zone ${tzOffsetMinutes} min): Word would show it shifted`)
    }
    if (problems.length) { failed++; console.log('FAIL ' + name); for (const l of problems) console.log('    loss: ' + l) }
    else console.log(`PASS ${name} (new revision w:date is local wall-clock time, ${shiftMin} min from UTC, as Word writes it)`)
  }
} finally {
  await browser.close()
  await new Promise((r) => server.close(r))
}
console.log(failed ? `${failed} fixture(s) failed` : 'all fixtures round-trip')
process.exit(failed ? 1 : 0)
