// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// The revision round-trip guard (tests/lowa-e2e/revision-roundtrip.mjs,
// dev-board#1939) is only as good as its comparator. Each case below damages
// the synthetic fixture the way a lossy writer would and requires the
// comparator to report it; writer choices that change no revision must pass.
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import JSZip from 'jszip'
import { docxRevisionStructure, documentRevisions, diffRevisionStructures, compareDates } from '../lowa-e2e/_revision-structure.mjs'

const FIXTURE = new URL('../../../fixtures/contracts/revision-roundtrip.docx', import.meta.url)
const zip = await JSZip.loadAsync(fs.readFileSync(FIXTURE))
const xml = await zip.file('word/document.xml').async('string')
const original = await docxRevisionStructure(fs.readFileSync(FIXTURE))
const mutated = (fn, comments = original.comments) => ({ ...documentRevisions(fn(xml)), comments })
const losses = (after, opts) => diffRevisionStructures(original, after, opts).losses

test('the fixture covers every revision shape the guard checks', () => {
  const kinds = new Set(original.records.map((r) => r.kind + '/' + r.where + (r.nested ? '/nested' : '')))
  for (const k of ['ins/run', 'del/run', 'del/run/nested', 'ins/mark', 'ins/row', 'moveFrom/run', 'moveTo/run', 'rPrChange/run', 'pPrChange/run']) assert.ok(kinds.has(k), k)
  assert.equal(new Set(original.records.map((r) => r.author)).size, 2)
  assert.equal(original.comments.length, 1)
})

test('an identical document has no losses', () => {
  assert.deepEqual(losses(mutated((x) => x)), [])
})

test('splitting a revision into one element per run is not a loss', () => {
  const split = (x) => x.replace(/(<w:ins w:id="1" ([^>]*)>)<w:r><w:t xml:space="preserve">三十日<\/w:t><\/w:r>/,
    '$1<w:r><w:t>三十</w:t></w:r></w:ins><w:ins w:id="99" $2><w:r><w:b/><w:t>日</w:t></w:r>')
  assert.notEqual(split(xml), xml)
  assert.deepEqual(losses(mutated(split)), [])
})

test('a dropped insertion is reported (count, record and accept-all text)', () => {
  const l = losses(mutated((x) => x.replace(/<w:ins w:id="1" [^>]*>(.*?)<\/w:ins>/, '')))
  assert.ok(l.includes('revision count 15 -> 14'), l.join('\n'))
  assert.ok(l.some((s) => s.startsWith('lost ins by 陆知微 "三十日"')), l.join('\n'))
  assert.ok(l.includes('accept-all text differs'))
})

test('an insertion silently accepted (markup removed, text kept) is reported', () => {
  const l = losses(mutated((x) => x.replace(/<w:ins w:id="1" [^>]*>(.*?)<\/w:ins>/, '$1')))
  assert.ok(l.some((s) => s.startsWith('lost ins')), l.join('\n'))
  assert.ok(l.includes('reject-all text differs'))
})

test('a changed author is reported', () => {
  const l = losses(mutated((x) => x.replace('w:author="顾行舟"', 'w:author="未知作者"')))
  assert.ok(l.some((s) => s.startsWith('lost del by 顾行舟')) && l.some((s) => s.startsWith('added del by 未知作者')), l.join('\n'))
})

test('reordered revisions are reported', () => {
  const swap = (x) => x.replace(/(<w:ins w:id="1" [^>]*>.*?<\/w:ins>)(<w:del w:id="2" [^>]*>.*?<\/w:del>)/, '$2$1')
  assert.ok(losses(mutated(swap)).length > 0)
})

test('dropped formatting and paragraph-property changes are reported', () => {
  assert.ok(losses(mutated((x) => x.replace(/<w:rPrChange [^>]*><w:rPr\/><\/w:rPrChange>/, ''))).some((s) => s.startsWith('lost rPrChange')))
  assert.ok(losses(mutated((x) => x.replace(/<w:pPrChange [^>]*><w:pPr\/><\/w:pPrChange>/, ''))).some((s) => s.startsWith('lost pPrChange')))
})

test('a dropped nested deletion and a dropped paragraph-mark insertion are reported', () => {
  assert.ok(losses(mutated((x) => x.replace(/<w:del w:id="(\d+)" ([^>]*)><w:r><w:delText xml:space="preserve">临时插入后又被删除<\/w:delText><\/w:r><\/w:del>/,
    '<w:r><w:t>临时插入后又被删除</w:t></w:r>'))).some((s) => s.startsWith('lost del(nested)')))
  assert.ok(losses(mutated((x) => x.replace(/<w:rPr><w:ins [^>]*\/><\/w:rPr>/, ''))).some((s) => s.startsWith('lost ins/mark')))
})

test('a lost or changed comment is reported', () => {
  assert.ok(losses(mutated((x) => x, [])).some((s) => s.startsWith('comments')))
  assert.ok(losses(mutated((x) => x, [{ author: '陆知微', text: '改过的批注' }])).some((s) => s.startsWith('comments')))
})

test('dates: the local-time-with-Z quirk is tolerated only for the exact offset', () => {
  assert.equal(compareDates('2026-10-12T09:15:00Z', '2026-10-12T09:15:00Z', 0), 'same')
  assert.equal(compareDates('2026-10-12T09:15:00Z', '2026-10-12T09:15:59Z', 0), 'seconds')
  assert.equal(compareDates('2026-10-12T09:15:00Z', '2026-10-12T17:15:00Z', 480), 'local-shift')
  assert.equal(compareDates('2026-10-12T09:15:00Z', '2026-10-12T01:15:00Z', -480), 'local-shift')
  assert.equal(compareDates('2026-10-12T09:15:00Z', '2026-10-12T17:15:00Z', 0), 'lost')
  assert.equal(compareDates('2026-10-12T09:15:00Z', '', 0), 'lost')
  const shifted = mutated((x) => x.replaceAll('2026-10-12T09:15:00Z', '2026-10-12T17:15:00Z'))
  assert.deepEqual(losses(shifted, { tzOffsetMinutes: 480 }), [])
  assert.ok(losses(shifted, { tzOffsetMinutes: 0 }).some((s) => s.startsWith('date of')))
  // A date stamped "now" on export is a loss whatever the offset.
  assert.ok(losses(mutated((x) => x.replace('2026-10-13T14:40:00Z', '2026-12-04T10:00:00Z')), { tzOffsetMinutes: 480 }).some((s) => s.startsWith('date of')))
})

test('a content-less revision is ignored, one holding only a line break is not', () => {
  const empty = (inner) => documentRevisions(`<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body><w:p><w:r><w:t>前</w:t></w:r><w:del w:id="1" w:author="陆知微" w:date="2026-10-12T09:15:00Z">${inner}</w:del></w:p></w:body></w:document>`).records
  assert.deepEqual(empty('<w:r></w:r><w:r><w:rPr></w:rPr></w:r>'), [])
  assert.equal(empty('<w:r><w:br/></w:r>').length, 1)
})
