// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import fs from 'node:fs'
import assert from 'node:assert/strict'
import { assertRepairPreservesTokens } from './docx-save-preservation.mjs'
import { guardDocxExport, readDocxBaseline } from '../../src/utils/docxSaveGuard.js'
const root = process.env.DOCX_GUARD_OUT
assert.ok(root, 'Set DOCX_GUARD_OUT')
const exported = JSON.parse(fs.readFileSync(root + '/native-export.json'))
const rows = []
for (const item of exported) {
  assert.equal(item.error, undefined, JSON.stringify(item))
  const raw = new Uint8Array(fs.readFileSync(`${root}/native-${item.id}-raw.docx`)), input = { success: true, bytes: raw }
  const baseline = await readDocxBaseline(fs.readFileSync(`${root}/${item.case}.docx`))
  const start = performance.now(), result = await guardDocxExport(input, { baseline })
  const row = { id: item.id, success: result.success, repaired: result.success && result.bytes !== raw, checkMs: performance.now() - start }
  if (result.success) {
    fs.writeFileSync(`${root}/native-${item.id}-saved.docx`, result.bytes)
    if (row.repaired) {
      await assertRepairPreservesTokens(raw, result.bytes)
    } else assert.equal(result, input, 'normal native exports remain byte-identical')
  }
  rows.push(row)
}
const timing = []
for (const name of ['ordinary', 'long']) {
  const file = root + '/native-' + name + '-contract-0.docx'
  if (!fs.existsSync(file)) continue
  for (let i = 0; i < 6; i++) {
    const input = { success: true, bytes: new Uint8Array(fs.readFileSync(root + '/native-' + name + '-contract-' + i + '.docx')) }
    assert.equal(await guardDocxExport(input), input, 'every contract save stays byte-identical')
  }
  const raw = { success: true, bytes: new Uint8Array(fs.readFileSync(file)) }, measurements = []
  for (let i = 0; i < 6; i++) { const start = performance.now(); assert.equal(await guardDocxExport(raw), raw); measurements.push(performance.now() - start) }
  timing.push({ name, cold: measurements[0], warm: measurements.slice(1) })
}
fs.writeFileSync(root + '/native-check-timing.json', JSON.stringify(timing, null, 2))
fs.writeFileSync(root + '/native-checked.json', JSON.stringify(rows, null, 2))
console.log(JSON.stringify({ cases: rows.length, saved: rows.filter(x => x.success).length, repaired: rows.filter(x => x.repaired).length, blocked: rows.filter(x => !x.success).length }))
