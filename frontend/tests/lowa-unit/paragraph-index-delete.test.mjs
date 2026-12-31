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

// joined: the cached deleted-paragraph-mark answer for the current revision (true/false), or 'unknown' (stale/none).
function worker({ writer = true, collapsed = true, foreign = false, cell = false, atStart = false, atEnd = false, joined = false, view = 'final', shown = null } = {}) {
  const released = [], made = []
  const own = (o) => { made.push(o); return o }
  const vc = { isCollapsed: () => collapsed, getPropertyValue: (n) => (n === 'Cell' && cell ? {} : null) }
  const body = own({
    getStart: () => own({ start: true }),
    compareRegionStarts: () => { if (foreign) throw Error('IllegalArgumentException'); return 0 },
    createTextCursorByRange: () => own({ isStartOfParagraph: () => atStart, isEndOfParagraph: () => atEnd, gotoEndOfParagraph() {}, gotoStartOfParagraph() {} }),
  })
  const xModel = { getText: () => body }
  const ranges = [{}], retired = []
  const paraIndex = { model: xModel, ranges, total: 1, viewMode: view }
  const spanningDeletionCache = joined === 'unknown' ? { model: xModel, revision: 2, value: false } : { model: xModel, revision: 3, value: joined }
  // recordChangesOn false: the dev-board#2209 Final-view detour stays out of these (final-view-joined-delete.test.mjs)
  const fns = new Function('isWriterDoc', 'ctrl', 'xModel', 'releaseUno', 'paraIndex', 'retireRanges', 'spanningDeletionCache', 'recordChangesOn', 'layoutHidesChanges', 'shownString',
    `let textOnlyEditDepth = 0, textOnlyEdits = 0, reviewRevision = 3;
     ${helpers}
     return { inParagraphDelete, deleteKey, textOnlyIf, depth: () => textOnlyEditDepth, edits: () => textOnlyEdits }`)(
    () => writer, { getViewCursor: () => vc }, xModel, (...o) => released.push(...o.filter(Boolean)),
    paraIndex, (r) => retired.push(r), spanningDeletionCache, () => false, () => shown !== null, () => shown)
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

test('in Final with hidden deletions in the layout, only a shown character between the caret and the edge counts', () => {
  // the engine skips the hidden deletion at the paragraph edge and takes the mark behind it (dev-board#2237)
  for (const forward of [false, true]) {
    assert.equal(worker({ shown: '' }).inParagraphDelete(forward), false)
    assert.equal(worker({ shown: '乙' }).inParagraphDelete(forward), true)
  }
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
  const unknown = worker({ joined: 'unknown' })
  unknown.deleteKey(false, () => {})
  assert.equal(unknown.paraIndex.ranges, null, 'an unknown answer counts as joined (master behaviour: drop the index)')
  const inline = worker({ joined: true, view: 'all' })
  inline.deleteKey(false, () => {})
  assert.equal(inline.paraIndex.ranges, inline.ranges, 'the inline view never joins paragraphs')
  const seam = worker({ joined: true, atStart: true })
  let depth = -1
  seam.deleteKey(false, () => { depth = seam.depth() })
  assert.equal(depth, 0, 'a paragraph join is never text-only'); assert.equal(seam.paraIndex.ranges, seam.ranges, 'the full path drops it itself')
})

test('neither the index build nor a key scans the redlines (~850 ms at 1,000 tracked changes)', () => {
  const build = source.slice(source.indexOf('function buildParaIndex('), source.indexOf('function getParaIndex('))
  assert.doesNotMatch(build, /hasParagraphSpanningDeletion/)
  const keys = source.slice(source.indexOf('function inParagraphDelete('), source.indexOf('let textOnlyEdits = 0;'))
  assert.doesNotMatch(keys, /hasParagraphSpanningDeletion/)
  // the view mode is read only by a key that takes the hidden-mark detour (dev-board#2209/#2234), never per key
  assert.deepEqual(keys.match(/function \w+\([^)]*\) \{(?:(?!\nfunction )[\s\S])*?revisionViewState/g).map((m) => m.match(/function (\w+)/)[1]), ['deleteInline'])
})

const keepFns = source.slice(source.indexOf('let spanningKeepDepth = 0;'), source.indexOf('// ---- 宿主整篇读'))
// Cursor fake on positions: paragraph p spans [p*10, p*10+9]; vc start/end are positions (end may precede start).
function keeper({ start = 12, end = 15, recording = true, view = 'all', cell = false, foreign = false } = {}) {
  const released = [], made = []
  const own = (o) => { made.push(o); return o }
  const vc = {
    isCollapsed: () => start === end, getPropertyValue: (n) => (n === 'Cell' && cell ? {} : null),
    getStart: () => own({ pos: start }), getEnd: () => own({ pos: end }),
  }
  const body = own({
    createTextCursorByRange: (r) => { if (foreign) throw Error('IllegalArgumentException'); const c = own({ pos: r.pos, gotoEndOfParagraph: () => { c.pos = Math.floor(c.pos / 10) * 10 + 9 } }); return c },
    compareRegionStarts: (a, b) => Math.sign(b.pos - a.pos),
  })
  const xModel = { getText: () => body, getPropertyValue: (n) => (n === 'RecordChanges' ? recording : null) }
  const { keepsSpanningAnswer, selectionInOneBodyParagraph } = new Function('ctrl', 'xModel', 'releaseUno', 'revisionViewState',
    `${keepFns}; return { keepsSpanningAnswer, selectionInOneBodyParagraph }`)(
    { getViewCursor: () => vc }, xModel, (...o) => released.push(...o.filter(Boolean)), () => ({ mode: view }))
  return { keepsSpanningAnswer, selectionInOneBodyParagraph, vc, released, made }
}

test('Enter and a deletion inside one body paragraph keep the deleted-paragraph-mark answer', () => {
  assert.equal(keeper().keepsSpanningAnswer('delete_selection', {}, false), true, 'selection inside one paragraph')
  assert.equal(keeper({ start: 15, end: 12 }).keepsSpanningAnswer('delete_selection', {}, false), true, 'backwards selection')
  assert.equal(keeper({ end: 19 }).keepsSpanningAnswer('delete_selection', {}, false), true, 'up to the paragraph end, mark excluded')
  assert.equal(keeper({ start: 13, end: 13 }).keepsSpanningAnswer('insert_paragraph', {}, false), true, 'Enter, recording')
  assert.equal(keeper({ end: 15 }).keepsSpanningAnswer('insert_paragraph', {}, false), true, 'Enter without replaceSelection collapses first')
  assert.equal(keeper({ end: 15 }).keepsSpanningAnswer('insert_paragraph', { replaceSelection: true }, false), true)
  assert.equal(keeper({ start: 13, end: 13, recording: false, view: 'final' }).keepsSpanningAnswer('insert_paragraph', {}, false), true, 'deletions hidden')
  assert.equal(keeper({ start: 13, end: 13, recording: false }).keepsSpanningAnswer('insert_paragraph', {}, true), true, 'AI write: tracked')
})

test('everything else leaves the answer unknown (next view change or export rescans)', () => {
  assert.equal(keeper({ end: 21 }).keepsSpanningAnswer('delete_selection', {}, false), false, 'selection across a mark')
  assert.equal(keeper({ start: 21, end: 12 }).keepsSpanningAnswer('delete_selection', {}, false), false, 'backwards, across a mark')
  assert.equal(keeper({ end: 21 }).keepsSpanningAnswer('insert_paragraph', { replaceSelection: true }, false), false)
  assert.equal(keeper({ start: 13, end: 13, recording: false }).keepsSpanningAnswer('insert_paragraph', {}, false), false,
    'untracked Enter in the inline view: could land inside shown deleted text')
  assert.equal(keeper({ cell: true }).keepsSpanningAnswer('delete_selection', {}, false), false, 'table cell')
  assert.equal(keeper({ foreign: true }).keepsSpanningAnswer('delete_selection', {}, false), false, 'another story')
  for (const a of ['replace_selection', 'insert_at_cursor', 'delete_backward', 'paste', 'undo']) assert.equal(keeper().keepsSpanningAnswer(a, {}, false), false, a)
  for (const opts of [{}, { end: 21 }, { foreign: true }]) {
    const k = keeper(opts); k.selectionInOneBodyParagraph(k.vc)
    assert.deepEqual(k.made.filter((o) => !k.released.includes(o)), [], 'every UNO object released ' + JSON.stringify(opts))
  }
})

test('a kept edit carries the answer through the full-path invalidation; others do not', () => {
  const fn = source.slice(source.indexOf('function invalidateParaIndex('), source.indexOf('// AI 的最终文本守卫切隐藏修订'))
  const xModel = {}
  let plans = 0   // the hidden-content plan is carried by the same edits (dev-board#3162)
  const run = (keep, cache) => new Function('xModel', 'spanningDeletionCache', 'retireRanges', 'carryHiddenPlan', `
    let paraIndexEpoch = 0, exportInFlight = false, viewChangeInFlight = false, textOnlyEditDepth = 0, completionSnapshot = 1
    let reviewRevision = 7, spanningKeepDepth = ${keep}; const paraIndex = { ranges: null }, parkedParaIndexes = new Map()
    function retireParkedParaIndexes() {}
    ${fn}
    invalidateParaIndex(); invalidateParaIndex(); return reviewRevision`)(xModel, cache, () => {}, () => { plans++ })
  const kept = { model: xModel, revision: 7, value: false }
  assert.equal(run(1, kept), 9); assert.equal(kept.revision, 9, 'carried across both broadcasts')
  assert.equal(plans, 2, 'and so is the hidden-content plan')
  const plain = { model: xModel, revision: 7, value: false }
  run(0, plain); assert.equal(plain.revision, 7, 'an unhinted edit leaves it stale')
  assert.equal(plans, 2, 'an unhinted edit does not carry the plan')
  const stale = { model: xModel, revision: 5, value: false }
  run(1, stale); assert.equal(stale.revision, 5, 'an older answer is not revived')
})

test('the carry spans the deferred invalidation fired when the listener resumes', () => {
  const fn = source.slice(source.indexOf('function withModifySuspended('), source.indexOf('// AI 命令里不需要强制留痕的'))
  const seen = []
  const w = new Function('log', `let textOnlyEdits = 0, textOnlyEditDepth = 0, spanningKeepDepth = 0
    function suspendModifyListener() {} function resumeModifyListener() { log('resume', spanningKeepDepth) }
    ${fn}; return { withModifySuspended, depth: () => spanningKeepDepth }`)((...a) => seen.push(a.join(':')))
  w.withModifySuspended(() => seen.push('edit:' + w.depth()), false, true)
  assert.deepEqual(seen, ['edit:1', 'resume:1']); assert.equal(w.depth(), 0)
  assert.throws(() => w.withModifySuspended(() => { throw Error('engine') }, false, true)); assert.equal(w.depth(), 0)
  seen.length = 0; w.withModifySuspended(() => {}, false, false); assert.deepEqual(seen, ['resume:0'])
})

test('a text-only edit carries the deleted-paragraph-mark answer to the next revision (no rescan per key)', () => {
  const fn = source.slice(source.indexOf('function invalidateParaIndex('), source.indexOf('// AI 的最终文本守卫切隐藏修订'))
  const xModel = {}
  let plans = 0
  const edit = new Function('xModel', 'spanningDeletionCache', 'start', 'carryHiddenPlan', `
    let paraIndexEpoch = 0, exportInFlight = false, viewChangeInFlight = false, textOnlyEditDepth = 1, completionSnapshot = 1
    let reviewRevision = start; const paraIndex = { ranges: null }, parkedParaIndexes = new Map()
    ${fn}
    invalidateParaIndex(); return reviewRevision`)
  const run = (...args) => edit(...args, () => { plans++ })
  const cache = { model: xModel, revision: 7, value: true }
  assert.equal(run(xModel, cache, 7), 8); assert.equal(cache.revision, 8)
  assert.equal(plans, 1, 'the hidden-content plan too (dev-board#3162)')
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
    let asked = 0
    const own = (o) => { made.push(o); return o }
    const enumOf = (items, mine = true) => { const e = { i: 0, hasMoreElements() { return this.i < items.length }, nextElement() { return own(items[this.i++]) } }; return mine ? own(e) : e }
    const body = { createTextCursorByRange: () => { asked++; return own({ gotoEndOfParagraph() {} }) }, compareRegionStarts: () => -1 }
    const xModel = { getText: () => body, getRedlines: () => ({ createEnumeration: () => enumOf(redlines.map((r) => ({
      getPropertyValue: (n) => n === 'RedlineType' ? r.type : n === 'RedlineText' ? (r.broken ? (() => { throw Error('UnknownProperty') })() : r.paras == null ? null : own({ createEnumeration: () => enumOf(Array.from({ length: r.paras }, () => ({}))) })) : own({ getText: () => r.inNote ? {} : body }),
    }))) }) }
    const value = new Function('xModel', 'releaseUno', 'zetajs', `let reviewRevision = 1, spanningDeletionCache = { model: null }
      ${fn}; return hasParagraphSpanningDeletion()`)(xModel, (...o) => released.push(...o.filter(Boolean)), { sameUnoObject: (a, b) => a === b })
    if (redlines.some((r) => r.inNote)) return { value, asked }
    return { value, leaked: made.filter((o) => !released.includes(o)).length }
  }
  assert.deepEqual(scan([{ type: 'Delete', paras: 1 }, { type: 'Delete', paras: 2 }]), { value: true, leaked: 0 })
  assert.deepEqual(scan([{ type: 'Delete', paras: 1 }, { type: 'Insert' }, { type: 'Delete', paras: 1 }]), { value: false, leaked: 0 })
  assert.deepEqual(scan([{ type: 'Delete', paras: null }]), { value: false, leaked: 0 }, 'inline view: position check')
  // The body throws when asked for a place in a note, and hundreds of throws in one command crash the engine (dev-board#3162).
  assert.deepEqual(scan([{ type: 'Delete', paras: null, inNote: true }, { type: 'Delete', paras: null, inNote: true }]), { value: false, asked: 0 }, 'a change in a note is not looked up in the body')
  assert.deepEqual(scan([{ type: 'Delete', broken: true }]), { value: true, leaked: 0 }, 'an unreliable read counts as yes')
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
  assert.match(source, /withModifySuspended\(body, TEXT_ONLY_CAPABLE_ACTIONS\.has\(action\), keepsSpanningAnswer\(action, p, trackWrite\)\)/)
  const set = source.match(/const TEXT_ONLY_CAPABLE_ACTIONS = new Set\(\[([^\]]*)\]\)/)[1]
  for (const a of ['insert_at_cursor', 'delete_backward', 'delete_forward']) assert.ok(set.includes(`'${a}'`), a)
  assert.ok(!set.includes('delete_selection') && !set.includes('insert_paragraph'), 'structure edits stay on the full path')
})
