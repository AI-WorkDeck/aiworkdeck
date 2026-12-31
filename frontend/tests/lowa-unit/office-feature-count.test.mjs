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

// revisions: [type, author, from, to, story]
function engine(revisions, { comments = 0, writer = true, msPerRead = 0 } = {}) {
  const s = { now: 0, reads: 0, positions: 0, yields: 0, session: 's', gen: 1, epoch: 0, open: 0, onYield: null }
  const own = o => { s.open++; return o }
  const range = (at, story) => own({ at, story, getText: () => own({ compareRegionStarts: (a, b) => { if (a.story !== b.story) throw new Error('story'); return Math.sign(b.at - a.at) } }) })
  const redline = ([type, author, from, to, story = 'body']) => own({ getPropertyValue(name) {
    s.now += msPerRead; s.reads++
    if (name === 'RedlineType') return type
    if (name === 'RedlineAuthor') return author
    s.positions++
    return range(name === 'RedlineStart' ? from : to, story)
  } })
  const deps = {
    xModel: { getRedlines: () => own({ getCount: () => revisions.length, getByIndex: i => redline(revisions[i]) }),
      getTextFields: () => own({ createEnumeration: () => { let i = 0; return own({ hasMoreElements: () => i < comments + 1, nextElement: () => own({ supportsService: n => i++ > 0 && n.endsWith('Annotation') }) }) } }) },
    isWriterDoc: () => writer, isCalcDoc: () => false, isImpressDoc: () => false,
    releaseUno: (...list) => { for (const o of list) if (o) s.open-- },
    rangeStartsEqual: (a, b) => !!a && !!b && a.story === b.story && a.at === b.at,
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
    [[['Insert', 'A', 0, 3], ['Attributes', 'A', 0, 3], ['Insert', 'A', 3, 6]], 2],
    [[['Insert', 'A', 0, 3], ['Insert', 'A', 3, 6, 'note']], 2],
    [[], 0],
  ]) {
    const e = engine(revisions, { comments: 2 })
    assert.deepEqual(e.officeModelFeatures(), { revisions: expected, comments: 2 })
    assert.equal(e.open, 0, 'every engine object is released')
  }
  assert.equal(engine(spread(501)).officeModelFeatures(), null)
  assert.equal(engine([], { comments: 501 }).officeModelFeatures(), null)
})

test('reads a position only where two neighbours could be one revision', () => {
  const e = engine(Array.from({ length: 50 }, (_, i) => [i % 2 ? 'Delete' : 'Insert', 'A', i, i + 1]))
  assert.equal(e.officeModelFeatures().revisions, 50)
  assert.equal(e.positions, 0)
})

test('an export counts only when the host asks and its count is of another state', () => {
  const e = engine(spread(3)), now = { editSession: 's', editGen: 4 }
  assert.equal(e.exportFeatures({}, now), undefined)
  assert.equal(e.exportFeatures({ officeCountedAt: { ...now } }, now), undefined)
  assert.equal(e.reads, 0)
  assert.deepEqual(e.exportFeatures({ officeCountedAt: { ...now, editGen: 3 } }, now), { revisions: 3, comments: 0 })
  assert.deepEqual(e.exportFeatures({ officeCountedAt: {} }, now), { revisions: 3, comments: 0 })
  assert.ok(worker.includes("READ_ONLY_ACTIONS.add('get_office_features')"), 'counting is not a write')
})

test('the count lets other work in at least every slice and answers for one state', async () => {
  const e = engine(spread(100), { msPerRead: 5 })
  let last = 0, longest = 0
  e.onYield = s => { longest = Math.max(longest, s.now - last); last = s.now }
  assert.deepEqual(await e.get_office_features({ editSession: 's', editGen: 1 }), { success: true, officeFeatures: { revisions: 100, comments: 0 }, editSession: 's', editGen: 1 })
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
