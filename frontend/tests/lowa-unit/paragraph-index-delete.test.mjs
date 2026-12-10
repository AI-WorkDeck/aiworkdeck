// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2169 (c1): a collapsed Backspace/Delete inside one body paragraph is a text-only edit: the paragraph
// index survives it (one rebuild is ~450 ms at 1,500 paragraphs and the first reader after every key paid it).
// Paragraph merges, selections and other stories keep the full invalidation. The test is model-based: the cursor
// fake answers isStartOfParagraph for the model position, which is what keeps Final view's hidden seams safe.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
const source = readFileSync(new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url), 'utf8')
const helpers = source.slice(source.indexOf('function inParagraphDelete('), source.indexOf('let textOnlyEdits = 0;'))

function worker({ writer = true, collapsed = true, foreign = false, cell = false, atStart = false, atEnd = false, joined = false } = {}) {
  const released = [], made = []
  const own = (o) => { made.push(o); return o }
  const vc = { isCollapsed: () => collapsed, getPropertyValue: (n) => (n === 'Cell' && cell ? {} : null) }
  const body = own({
    getStart: () => own({ start: true }),
    compareRegionStarts: () => { if (foreign) throw Error('IllegalArgumentException'); return 0 },
    createTextCursorByRange: () => own({ isStartOfParagraph: () => atStart, isEndOfParagraph: () => atEnd }),
  })
  const xModel = { getText: () => body }
  const ranges = [{}], retired = []
  const paraIndex = { model: xModel, ranges, total: 1, joined }
  const fns = new Function('isWriterDoc', 'ctrl', 'xModel', 'releaseUno', 'paraIndex', 'retireRanges',
    `let textOnlyEditDepth = 0, textOnlyEdits = 0;
     ${helpers}
     return { inParagraphDelete, deleteKey, textOnlyIf, depth: () => textOnlyEditDepth, edits: () => textOnlyEdits }`)(
    () => writer, { getViewCursor: () => vc }, xModel, (...o) => released.push(...o.filter(Boolean)),
    paraIndex, (r) => retired.push(r))
  return { ...fns, released, made, paraIndex, ranges, retired }
}

test('Backspace and Delete in the middle of a body paragraph are text-only', () => {
  assert.equal(worker().inParagraphDelete(false), true)
  assert.equal(worker().inParagraphDelete(true), true)
})

test('paragraph merges keep the full invalidation: Backspace at a model paragraph start, Delete at its end', () => {
  // In Final view a caret that looks mid-paragraph can be at the model start after a hidden deleted mark: the
  // model-based isStartOfParagraph says so and the full path runs.
  assert.equal(worker({ atStart: true }).inParagraphDelete(false), false)
  assert.equal(worker({ atEnd: true }).inParagraphDelete(true), false)
  assert.equal(worker({ atStart: true }).inParagraphDelete(true), true, 'Delete at a paragraph start stays inside it')
  assert.equal(worker({ atEnd: true }).inParagraphDelete(false), true, 'Backspace at a paragraph end stays inside it')
})

test('selections, other stories, table cells and non-Writer documents keep the full path', () => {
  for (const opts of [{ collapsed: false }, { foreign: true }, { cell: true }, { writer: false }]) {
    assert.equal(worker(opts).inParagraphDelete(false), false, JSON.stringify(opts))
    assert.equal(worker(opts).inParagraphDelete(true), false, JSON.stringify(opts))
  }
})

test('a delete in a joined Final/Margin view drops that index first and still runs text-only', () => {
  // Real engine: a new tracked deletion in Final view left the joined paragraph's cached object reading ''.
  for (const forward of [false, true]) {
    const w = worker({ joined: true })
    let depth = -1
    w.deleteKey(forward, () => { depth = w.depth() })
    assert.equal(w.paraIndex.ranges, null, 'joined index dropped'); assert.deepEqual(w.retired, [w.ranges], 'and retired')
    assert.equal(depth, 1, 'the delete itself stays text-only (no structure change, no rescan)')
  }
  const kept = worker()
  kept.deleteKey(false, () => {})
  assert.equal(kept.paraIndex.ranges, kept.ranges, 'no joined paragraphs: the index survives')
  const seam = worker({ joined: true, atStart: true })
  let depth = -1
  seam.deleteKey(false, () => { depth = seam.depth() })
  assert.equal(depth, 0, 'a paragraph join is never text-only'); assert.equal(seam.paraIndex.ranges, seam.ranges, 'the full path drops it itself')
})

test('joined is decided when the index is built (readers pay the scan, keys never do)', () => {
  const build = source.slice(source.indexOf('function buildParaIndex('), source.indexOf('function getParaIndex('))
  assert.match(build, /paraIndex\.joined = paraIndex\.viewMode !== 'all' && hasParagraphSpanningDeletion\(\);/)
  assert.match(build, /paraIndex\.viewMode = 'all'; paraIndex\.joined = false;/, 'a parked inline index is never joined')
  const keys = source.slice(source.indexOf('function inParagraphDelete('), source.indexOf('let textOnlyEdits = 0;'))
  assert.doesNotMatch(keys, /hasParagraphSpanningDeletion|revisionViewState/)
})

test('a text-only edit carries the deleted-paragraph-mark answer to the next revision (no rescan per key)', () => {
  const fn = source.slice(source.indexOf('function invalidateParaIndex('), source.indexOf('// AI 的最终文本守卫切隐藏修订'))
  const xModel = {}
  const run = new Function('xModel', 'spanningDeletionCache', 'start', `
    let paraIndexEpoch = 0, exportInFlight = false, viewChangeInFlight = false, textOnlyEditDepth = 1, completionSnapshot = 1
    let reviewRevision = start; const paraIndex = { ranges: null }, parkedParaIndexes = new Map()
    ${fn}
    invalidateParaIndex(); return reviewRevision`)
  const cache = { model: xModel, revision: 7, value: true }
  assert.equal(run(xModel, cache, 7), 8); assert.equal(cache.revision, 8)
  const stale = { model: xModel, revision: 5, value: true }
  run(xModel, stale, 7); assert.equal(stale.revision, 5, 'an older answer is not revived')
  const other = { model: {}, revision: 7, value: false }
  run(xModel, other, 7); assert.equal(other.revision, 7, "another document's answer is not touched")
})

test('Final/Margin view: a deleted paragraph mark is found through the redline hidden text', () => {
  // In hidden views Writer really joins the two paragraphs, so the position check sees one paragraph; the redline's
  // RedlineText then holds the hidden text, two paragraphs for a deleted mark (real engine probe, dev-board#2169).
  const fn = source.slice(source.indexOf('function hasParagraphSpanningDeletion('), source.indexOf('// 台账 B11'))
  const scan = (redlines) => {
    const made = [], released = []
    const own = (o) => { made.push(o); return o }
    const enumOf = (items, mine = true) => { const e = { i: 0, hasMoreElements() { return this.i < items.length }, nextElement() { return own(items[this.i++]) } }; return mine ? own(e) : e }
    const body = { createTextCursorByRange: () => own({ gotoEndOfParagraph() {} }), compareRegionStarts: () => -1 }
    // the outer redline enumeration predates this check and is not released (counted only for the handles below)
    const xModel = { getText: () => body, getRedlines: () => ({ createEnumeration: () => enumOf(redlines.map((r) => ({
      getPropertyValue: (n) => n === 'RedlineType' ? r.type : n === 'RedlineText' ? (r.paras == null ? null : own({ createEnumeration: () => enumOf(Array.from({ length: r.paras }, () => ({}))) })) : own({}),
    })), false) }) }
    const value = new Function('xModel', 'releaseUno', `let reviewRevision = 1, spanningDeletionCache = { model: null }
      ${fn}; return hasParagraphSpanningDeletion()`)(xModel, (...o) => released.push(...o.filter(Boolean)))
    return { value, leaked: made.filter((o) => !released.includes(o)).length }
  }
  assert.deepEqual(scan([{ type: 'Delete', paras: 1 }, { type: 'Delete', paras: 2 }]), { value: true, leaked: 0 })
  assert.deepEqual(scan([{ type: 'Delete', paras: 1 }, { type: 'Insert' }, { type: 'Delete', paras: 1 }]), { value: false, leaked: 0 })
  assert.deepEqual(scan([{ type: 'Delete', paras: null }]), { value: false, leaked: 0 }, 'inline view: position check')
})

test('every engine handle the check creates is released (releaseUno rule, dev-board#2166)', () => {
  for (const opts of [{}, { atStart: true }, { foreign: true }]) {
    const w = worker(opts); w.inParagraphDelete(false)
    assert.deepEqual(w.made.filter((o) => !w.released.includes(o)), [], JSON.stringify(opts))
  }
})

test('textOnlyIf marks exactly the edit it wraps, also when the edit throws', () => {
  const w = worker()
  let inside = -1
  w.textOnlyIf(true, () => { inside = w.depth() })
  assert.equal(inside, 1); assert.equal(w.depth(), 0); assert.equal(w.edits(), 1)
  assert.throws(() => w.textOnlyIf(true, () => { throw Error('engine') }))
  assert.equal(w.depth(), 0); assert.equal(w.edits(), 2)
  w.textOnlyIf(false, () => { inside = w.depth() })
  assert.equal(inside, 0); assert.equal(w.edits(), 2, 'a full-path edit is not counted as text-only')
})

test('Backspace and Delete may run text-only under the suspended modify listener', () => {
  assert.match(source, /withModifySuspended\(body, TEXT_ONLY_CAPABLE_ACTIONS\.has\(action\)\)/)
  const set = source.match(/const TEXT_ONLY_CAPABLE_ACTIONS = new Set\(\[([^\]]*)\]\)/)[1]
  for (const a of ['insert_at_cursor', 'delete_backward', 'delete_forward']) assert.ok(set.includes(`'${a}'`), a)
  assert.ok(!set.includes('delete_selection') && !set.includes('insert_paragraph'), 'structure edits stay on the full path')
})
