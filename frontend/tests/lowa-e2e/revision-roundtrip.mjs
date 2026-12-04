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
import path from 'node:path'
import { fixture as layeredFixture, adjacentDeletions } from './_revision-fixture.mjs'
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
}

// fixture name -> exact loss lines the engine is known to produce today.
const KNOWN_LOSSES = {}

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
    const { losses, dates } = diffRevisionStructures(before, after, { tzOffsetMinutes })
    const known = KNOWN_LOSSES[name] || []
    const unexpected = losses.filter((l) => !known.includes(l))
    const fixed = known.filter((l) => !losses.includes(l))
    const summary = `${before.records.length} revisions, ${before.comments.length} comments, dates ${JSON.stringify(dates)}`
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
  // revision intact. Its date shows the engine's stamping quirk: imported
  // dates come back unchanged (above), but a NEW redline is stamped with local
  // wall-clock time written with "Z" (_kb awd.md 2026-11-15), so in a non-UTC
  // zone it is off by the zone offset. Accepted here as 'local-shift' and
  // printed; it becomes 'same' once the engine stamps UTC.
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
    const { losses, dates } = diffRevisionStructures(before, rest, { tzOffsetMinutes })
    const problems = [...losses]
    if (!ins.success || !out.success) problems.push('edit/export failed')
    if (after.accepted !== before.accepted + added) problems.push('accept-all text is not the original plus the new sentence')
    if (fresh.length !== 1 || fresh[0].author !== '陆知微') problems.push('expected one new insertion by 陆知微: ' + JSON.stringify(fresh))
    const shiftMin = fresh.length ? Math.round((Date.parse(fresh[0].date) - stamped.getTime()) / 60000) : NaN
    let stamp = 'lost'
    if (Math.abs(shiftMin) <= 2) stamp = 'utc'
    else if (Math.abs(shiftMin - tzOffsetMinutes) <= 2) stamp = 'local-shift (known engine quirk)'
    if (stamp === 'lost') problems.push(`new revision date ${fresh[0]?.date} is neither UTC nor local time (now ${stamped.toISOString()})`)
    if (problems.length) { failed++; console.log('FAIL ' + name); for (const l of problems) console.log('    loss: ' + l) }
    else console.log(`PASS ${name} (existing dates ${JSON.stringify(dates)}; new revision stamped ${stamp}, ${shiftMin} min from UTC)`)
  }
} finally {
  await browser.close()
  await new Promise((r) => server.close(r))
}
console.log(failed ? `${failed} fixture(s) failed` : 'all fixtures round-trip')
process.exit(failed ? 1 : 0)
