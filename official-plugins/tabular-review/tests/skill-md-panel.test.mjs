// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// End-to-end panel JSDOM regression test proving real upstream mike-skills tabular SKILL.md
// never falls back to AI (extract.parseDrl) and pairs cleanly with table-columns.yaml (dev-board#2565).
import test from 'node:test'
import assert from 'node:assert/strict'
import { seededHost, openPanel, tick } from './lib/panel-env.mjs'

const UPSTREAM_MIKE_NDA_SKILL_MD = `---
name: "nda-tabular-review"
description: "Use this workflow to review uploaded documents and extract structured information into the tabular review columns defined in table-columns.yaml."
license: "MIT"
metadata:
  version: "1.0.0"
  author: "Open Legal Products"
  language: "English"
  mike-display-name: "NDA Tabular Review"
  mike-type: "tabular"
  mike-availability: "system"
  practice: "General Transactions"
  jurisdictions: "General"
---
# NDA Tabular Review

Use this workflow to review uploaded documents and extract structured information into the tabular review columns defined in \`table-columns.yaml\`.
`

const UPSTREAM_MIKE_NDA_COLUMNS = `$schema: "../../workflow-schema/table-columns.schema.yaml"
columns:
  - index: 0
    name: "Direction"
    format: "tag"
    tags:
      - "Mutual"
      - "Unilateral"
    prompt: "Is this NDA mutual or unilateral?"
  - index: 1
    name: "Effective Date"
    format: "date"
    prompt: "What is the effective date?"
  - index: 2
    name: "Liability Cap"
    format: "monetary_amount"
    prompt: "What is the maximum liability cap?"
  - index: 3
    name: "Standard Carveouts Present?"
    format: "yes_no"
    prompt: "Are all four standard confidentiality carveouts included?"
`

function mockLocalFile(w, name, content) {
  return new w.File([content], name, { type: 'text/plain' })
}

test('panel DRL upload: upstream mike-skills tabular SKILL.md alone shows actionable hint with ZERO AI calls, and paired upload loads all columns with ZERO AI calls', async (t) => {
  let parseDrlCalls = 0
  const host = await seededHost({
    files: [{ id: '1', path: 'NDA-A.docx', name: 'NDA-A.docx' }],
    cols: [{ id: 'law', title: 'Governing Law', prompt: 'What is the governing law?', type: 'text' }],
    parseDrl: () => {
      parseDrlCalls++
      return { sourceName: 'AI', columns: [{ title: 'AI Fallback', prompt: 'Should never be called', type: 'text' }] }
    }
  })

  const ui = await openPanel(host, { language: 'en-US' })
  t.after(() => ui.close())

  // Open Questions sidebar -> Import DRL columns
  ui.q('[data-act="questions"]').click()
  await tick(15)
  ui.q('[data-act="openDrl"]').click()
  await tick(15)

  const upload = ui.q('#drl-upload')
  assert.ok(upload, '#drl-upload input should exist')
  assert.equal(upload.hasAttribute('multiple'), true, '#drl-upload should allow multi-file selection')

  // 1. Upload ONLY upstream mike-skills tabular SKILL.md -> must NOT call parseDrl (AI)
  Object.defineProperty(upload, 'files', {
    configurable: true,
    value: [mockLocalFile(ui.w, 'SKILL.md', UPSTREAM_MIKE_NDA_SKILL_MD)]
  })
  upload.dispatchEvent(new ui.w.Event('change', { bubbles: true }))
  await ui.until(() => ui.state().drl && ui.state().drl.error && ui.state().drl.error.includes('table-columns.yaml'))

  assert.equal(parseDrlCalls, 0, 'Upstream tabular SKILL.md must NEVER fall back to AI parseDrl')
  assert.equal(ui.state().drl.items.length, 0)
  assert.match(ui.state().drl.error, /NDA Tabular Review/)
  assert.match(ui.state().drl.error, /table-columns\.yaml/)

  // 2. Upload SKILL.md + table-columns.yaml together -> loads all 4 columns deterministically with ZERO AI calls
  const upload2 = ui.q('#drl-upload')
  Object.defineProperty(upload2, 'files', {
    configurable: true,
    value: [
      mockLocalFile(ui.w, 'SKILL.md', UPSTREAM_MIKE_NDA_SKILL_MD),
      mockLocalFile(ui.w, 'table-columns.yaml', UPSTREAM_MIKE_NDA_COLUMNS)
    ]
  })
  upload2.dispatchEvent(new ui.w.Event('change', { bubbles: true }))
  await ui.until(() => ui.state().drl && ui.state().drl.items && ui.state().drl.items.length === 4)

  assert.equal(parseDrlCalls, 0, 'Paired SKILL.md + table-columns.yaml must NEVER call AI parseDrl')
  assert.equal(ui.state().drl.error, '')
  assert.equal(ui.state().drl.sourceName, 'NDA Tabular Review')
  assert.deepEqual(
    Array.from(ui.state().drl.items, (x) => [x.title, x.type]),
    [
      ['Direction', 'text'],
      ['Effective Date', 'date'],
      ['Liability Cap', 'amount'],
      ['Standard Carveouts Present?', 'yesno']
    ]
  )
})
