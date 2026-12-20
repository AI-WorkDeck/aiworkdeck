// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { referencesFromTools, referenceFromModel } from '../../src/utils/legalReferences.js'
const caseRow = { caseName: 'Acme Corp. v. Beacon Labs', citation: '999 F.3d 123', court: 'Synthetic Circuit', dateFiled: '2025-01-02', url: 'https://www.courtlistener.com/opinion/42/acme/' }
const receipt = (tool, data, live = true) => [{ items: [{ type: 'tool', status: 'success', live, code: `${tool}({})`, output: JSON.stringify({ source: 'courtlistener', tool, ...data }) }] }]
test('only live citation receipts produce verified status; history/model text stays unverified', () => {
  const tool = 'courtlistener_verify_citation'
  for (const status of ['verified', 'ambiguous', 'not_found']) {
    const data = { results: [{ ...caseRow, status }] }
    const live = referencesFromTools(receipt(tool, data))[0]
    assert.equal(live.status, status)
    assert.equal(live.title, caseRow.caseName)
    assert.equal(live.metadata[0].value, caseRow.citation)
    assert.equal(referencesFromTools(receipt(tool, data, false))[0].status, 'unverified')
  }
  assert.equal(referenceFromModel({ kind: 'CASE', title: caseRow.caseName, source: 'CourtListener', status: 'verified' }).status, 'unverified')
})
test('ambiguous candidates remain distinct and search/opinion do not assert verified', () => {
  const ambiguous = referencesFromTools(receipt('courtlistener_verify_citation', { results: [{ status: 'ambiguous', citation: '999 F.3d 123', candidates: [caseRow, { ...caseRow, caseName: 'Beacon Labs v. Acme Corp.' }] }] }))
  assert.equal(ambiguous.length, 2)
  assert.ok(ambiguous.every(r => r.status === 'ambiguous'))
  assert.equal(referencesFromTools(receipt('courtlistener_search_cases', { results: [caseRow] }))[0].status, 'retrieved')
  const opinion = referencesFromTools(receipt('courtlistener_get_opinion', { ...caseRow, text: 'Synthetic excerpt', truncated: true }))[0]
  assert.equal(opinion.status, 'retrieved'); assert.equal(opinion.truncated, true)
  assert.equal(opinion.sections[0].text, 'Synthetic excerpt')
})
test('unrecognized states and non-official source URLs are not promoted', () => {
  assert.deepEqual(referencesFromTools(receipt('courtlistener_verify_citation', { results: [{ status: 'rate_limited' }] })), [])
  const ref = referencesFromTools(receipt('courtlistener_search_cases', { results: [{ ...caseRow, url: 'https://example.org/case' }] }))[0]
  assert.equal(ref.url, '')
  assert.deepEqual(referencesFromTools(receipt('courtlistener_search_cases', { error: 'failed', results: [caseRow] })), [])
})
