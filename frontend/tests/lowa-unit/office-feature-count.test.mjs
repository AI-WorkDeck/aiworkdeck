// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#3142: counting revisions and comments for save evidence, in slices, only when asked.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const worker = readFileSync(new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url), 'utf8')
const between = (a, b) => { const i = worker.indexOf(a), j = worker.indexOf(b, i); assert.ok(i >= 0 && j > i, a); return worker.slice(i, j) }
const body = between('function exportFeatures(p, edit) {', '\nfunction execCommand(')
const command = between('  get_office_features(p) {', '\n  // 导出当前文档为 PDF 字节')

// revisions: [type, author, from, to, story, { words, under, hidden }]. In `words`, \n ends a paragraph, \v is a line
// break inside one and \u0002 a picture; the engine reads the first two alike and leaves the third out. `under`: the
// author of the insertion a deletion is in. `hidden`: the view keeps the deleted words apart. `words: null`: unreadable.
function engine(revisions, { comments = 0, writer = true, msPerRead = 0 } = {}) {
  const s = { now: 0, reads: 0, yields: 0, session: 's', gen: 1, epoch: 0, open: 0, onYield: null }
  const own = o => { s.open++; return o }
  const cursorOver = (words, from, story) => {
    let a = 0, b = 0
    const lineEnd = i => { const at = words.indexOf('\n', i); return at < 0 ? words.length : at }
    return own({ story, get at() { return from + b },
      gotoRange: (to, keep) => { b = to.at - from; if (!keep) a = b }, gotoStart: keep => { b = 0; if (!keep) a = b },
      gotoEnd: keep => { b = words.length; if (!keep) a = b }, collapseToStart: () => { b = a }, collapseToEnd: () => { a = b },
      gotoEndOfParagraph: keep => { b = lineEnd(b); if (!keep) a = b; return true },
      gotoNextParagraph: keep => { const at = lineEnd(b); if (at === words.length) return false; b = at + 1; if (!keep) a = b; return true },
      isCollapsed: () => a === b, getString: () => words.slice(a, b).replaceAll('\v', '\n').replaceAll('\u0002', '') })
  }
  const range = (at, story, said) => own({ at, story, getText: () => own({ compareRegionStarts: (a, b) => { if (a.story !== b.story) throw new Error('story'); return Math.sign(b.at - a.at) },
    compareRegionEnds: (a, b) => { if (a.story !== b.story) throw new Error('story'); return Math.sign(b.at - a.at) },
    createTextCursorByRange: () => { if (said.words === null) throw new Error('unreadable'); return cursorOver(said.words, said.from, story) } }) })
  const redline = ([type, author, from, to, story = 'body', { words = 'x'.repeat(Math.abs(to - from)), under, hidden } = {}]) => own({ getPropertyValue(name) {
    s.now += msPerRead; s.reads++
    if (name === 'RedlineType') return type
    if (name === 'RedlineAuthor') return author
    if (name === 'RedlineText') return hidden ? own({ createTextCursor: () => cursorOver(words, 0, 'hidden') }) : null
    if (name === 'RedlineSuccessorData') return under ? [{ Name: 'RedlineType', Value: 'Insert' }, { Name: 'RedlineAuthor', Value: under }] : []
    return range(name === 'RedlineStart' ? from : to, story, { words, from: Math.min(from, to) })
  } })
  const deps = {
    xModel: { getRedlines: () => own({ getCount: () => revisions.length, getByIndex: i => redline(revisions[i]) }),
      getTextFields: () => own({ createEnumeration: () => { let i = 0; return own({ hasMoreElements: () => i < comments + 1, nextElement: () => own({ supportsService: n => i++ > 0 && n.endsWith('Annotation') }) }) } }) },
    isWriterDoc: () => writer, isCalcDoc: () => false, isImpressDoc: () => false,
    releaseUno: (...list) => { for (const o of list) if (o) s.open-- },
    rangeStartsEqual: (a, b) => !!a && !!b && a.story === b.story && a.at === b.at,
    shownAuthor: name => String(name || '').replace(/[\u2062\u2064]+$/, ''),
    propOf: (list, name) => list.find(one => one.Name === name)?.Value,
    REVIEW_READ_SLICE_MS: 40, REVIEW_READ_SUPERSEDED: 'REVIEW_READ_SUPERSEDED',
    editReceipt: () => ({ editSession: s.session, editGen: s.gen }), Date: { now: () => s.now },
    yieldMacrotask: async () => { s.yields++; if (s.onYield) s.onYield(s) }, setTimeout: (fn, ms) => { s.now += ms; queueMicrotask(fn) },
  }
  const api = new Function(...Object.keys(deps), 's', `${body.replaceAll('editGen !==', 's.gen !==')}
    return { exportFeatures, officeModelFeatures, ${command.replaceAll('paraIndexEpoch', 's.epoch').replaceAll(' editGen !==', ' s.gen !==')} }`)(...Object.values(deps), s)
  return Object.assign(s, api)
}
const spread = n => Array.from({ length: n }, (_, i) => ['Insert', 'A', i * 10, i * 10 + 3])

test('groups what touches, as the revision list does, and leaves other kinds out', () => {
  for (const [revisions, expected] of [
    [[['Insert', 'A', 0, 3], ['Insert', 'A', 3, 6], ['Insert', 'A', 7, 9]], 2],
    [[['Insert', 'A', 3, 0], ['Insert', 'A', 6, 3]], 1], // mark after point
    [[['Insert', 'A', 0, 3], ['Insert', 'B', 3, 6], ['Delete', 'B', 6, 8]], 3],
    [[['Insert', 'A', 0, 3], ['Attributes', 'A', 0, 3], ['Insert', 'A', 3, 6]], 1],
    [[['Insert', 'A', 0, 3], ['Insert', 'A', 3, 6, 'note']], 2],
    // One person, under two names for the engine only.
    [[['Insert', 'A', 0, 3], ['Insert', 'A\u2062\u2062', 3, 6]], 1],
    [[['Delete', 'A\u2062', 0, 3, 'body', { under: 'A' }], ['Insert', 'A\u2062\u2062', 3, 6]], 2],
    [[], 0],
  ]) {
    const e = engine(revisions, { comments: 2 })
    const { ins, del, ...counts } = e.officeModelFeatures()
    assert.deepEqual(counts, { revisions: expected, comments: 2 }); assert.equal(ins + del, expected)
    assert.equal(e.open, 0, 'every engine object is released')
  }
  assert.equal(engine(spread(501)).officeModelFeatures(), null)
  assert.equal(engine([], { comments: 501 }).officeModelFeatures(), null)
})

// The server counts the marks in the file (OfficePackageLoss): one for the words of a change in a paragraph, one for the
// paragraph's end. One redline over whole paragraphs is several of them.
const read = (...list) => {
  let at = 0
  const e = engine(list.map(([type, author, words, more = {}]) => {
    const from = at
    if (!more.apart) at += words.length
    return [type, author, from, at, 'body', { words, ...more }]
  }))
  const { ins, del } = e.officeModelFeatures()
  assert.equal(e.open, 0, 'every engine object is released')
  return { ins, del }
}
test('counts the marks the file holds: the words of each paragraph, and each paragraph end', () => {
  for (const [what, list, ins, del] of [
    ['words in a paragraph', [['Insert', 'A', 'abc']], 1, 0],
    ['a whole paragraph', [['Insert', 'A', 'abc\n']], 2, 0],
    ['two of them, and part of a third', [['Delete', 'A', 'abc\ndef\ngh']], 0, 5],
    ['only an end', [['Delete', 'A', '\n']], 0, 1],
    ['an empty paragraph between two', [['Insert', 'A', 'abc\n\ndef\n']], 5, 0],
    ['a line break ends no paragraph', [['Insert', 'A', 'abc\vdef']], 1, 0],
    ['a line break in one of two paragraphs', [['Insert', 'A', 'a\vb\nc']], 3, 0],
    ['a picture, alone and as a paragraph', [['Insert', 'A', '\u0002'], ['Delete', 'A', '\u0002\n']], 1, 2],
    ['the character put in for the engine is no mark', [['Delete', 'A', '\u2063']], 0, 0],
    ['nor is it with the end of its paragraph', [['Delete', 'A', '\u2063\n']], 0, 1],
    ['words cut in two by one person', [['Insert', 'A', 'abc'], ['Insert', 'A', 'def\n']], 2, 0],
    ['cut where a paragraph ends', [['Insert', 'A', 'abc\n'], ['Insert', 'A', 'def']], 3, 0],
    ['words and the end apart', [['Insert', 'A', 'abc'], ['Insert', 'A', '\n']], 2, 0],
    ['an insertion with a part of it deleted by another', [['Insert', 'A', 'abc'], ['Delete', 'B', 'def', { under: 'A' }], ['Insert', 'A', 'ghi']], 1, 1],
    ['somebody else inserted the deleted part', [['Insert', 'A', 'abc'], ['Delete', 'B', 'def', { under: 'C' }]], 2, 1],
    ['a paragraph inserted and deleted again: its end is told of by the export', [['Delete', 'B', 'abc\n', { under: 'A' }]], 1, 2],
    ['a deletion between two insertions', [['Insert', 'A', 'abc'], ['Delete', 'A', 'x'], ['Insert', 'A', 'def']], 2, 1],
    ['one in a table: as before', [['Delete', 'A', null, { apart: true }]], 0, 1],
  ]) {
    assert.deepEqual(read(...list), { ins, del }, what)
    if (list.every(one => one[2] !== null)) assert.deepEqual(read(...list.map(([type, author, words, more]) => [type, author, words, type === 'Delete' ? { ...more, hidden: true, apart: true } : more])), { ins, del }, what + ', not shown')
  }
})

test('an export counts only when the host asks and its count is of another state', () => {
  const e = engine(spread(3)), now = { editSession: 's', editGen: 4 }
  assert.equal(e.exportFeatures({}, now), undefined)
  assert.equal(e.exportFeatures({ officeCountedAt: { ...now } }, now), undefined)
  assert.equal(e.reads, 0)
  assert.deepEqual(e.exportFeatures({ officeCountedAt: { ...now, editGen: 3 } }, now), { revisions: 3, comments: 0, ins: 3, del: 0 })
  assert.deepEqual(e.exportFeatures({ officeCountedAt: {} }, now), { revisions: 3, comments: 0, ins: 3, del: 0 })
  assert.ok(worker.includes("READ_ONLY_ACTIONS.add('get_office_features')"), 'counting is not a write')
})

test('the count lets other work in at least every slice and answers for one state', async () => {
  const e = engine(spread(100), { msPerRead: 5 })
  let last = 0, longest = 0
  e.onYield = s => { longest = Math.max(longest, s.now - last); last = s.now }
  assert.deepEqual(await e.get_office_features({ editSession: 's', editGen: 1 }), { success: true, officeFeatures: { revisions: 100, comments: 0, ins: 100, del: 0 }, editSession: 's', editGen: 1 })
  assert.ok(e.yields > 20); assert.ok(longest <= 80, 'one slice and one revision at most: ' + longest); assert.equal(e.open, 0)
})

test('an edit ends a count for a given state; without one it starts over until the document is still', async () => {
  let e = engine(spread(100), { msPerRead: 5 })
  e.onYield = s => { if (s.yields === 3) s.gen++ }
  assert.equal((await e.get_office_features({ editSession: 's', editGen: 1 })).code, 'REVIEW_READ_SUPERSEDED'); assert.equal(e.open, 0)
  e = engine(spread(100), { msPerRead: 5 }); e.onYield = s => { if (s.yields === 3) s.gen++ }
  assert.equal((await e.get_office_features({ waitMs: 15000 })).editGen, 2)
  e = engine(spread(100), { msPerRead: 5 }); e.onYield = s => { s.gen++ }
  assert.equal((await e.get_office_features({ waitMs: 1000 })).code, 'REVIEW_READ_SUPERSEDED'); assert.equal(e.open, 0)
  e = engine(spread(100), { msPerRead: 5 }); e.onYield = s => { s.session = 'other' }
  assert.equal((await e.get_office_features({ waitMs: 15000 })).code, 'REVIEW_READ_SUPERSEDED', 'another document was loaded')
  assert.equal((await engine(spread(1)).get_office_features({ editSession: 's', editGen: 9 })).code, 'REVIEW_READ_SUPERSEDED')
})

test('an export or view switch while counting only starts the count over', async () => {
  const e = engine(spread(100), { msPerRead: 5 })
  e.onYield = s => { if (s.yields === 3) s.epoch++ }
  assert.equal((await e.get_office_features({ editSession: 's', editGen: 1 })).officeFeatures.revisions, 100)
})

test('opening and saving a Word document do not count', () => {
  const finish = between("if (action === 'load_document' && result && result.success && params && params.bytes)", "if (action === 'get_review_context'")
  assert.match(finish, /isWriterDoc\(\) \? \{\} : \{ officeFeatures: officeModelFeatures\(\) \}/)
  assert.doesNotMatch(between('  export_document(p) {', '  // dev-board#3142: what the model holds'), /officeModelFeatures\(\)/)
})
