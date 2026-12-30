// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2169: the review panel and the margin cards read 1,000 redlines in slices, so a key typed meanwhile
// waits for one slice, not for the whole list. An edit between slices ends the read; nothing leaks.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
const source = readFileSync(new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url), 'utf8')
const realNow = Date.now
test.afterEach(() => { Date.now = realNow })
const start = source.indexOf('  list_revisions(p) {'), end = source.indexOf('\n  },', start) + 5

function fixture({ count = 300, msPerRow = 1, oneEnd = false } = {}) {
  const live = new Set(), released = []
  let now = 0, revision = 5, handles = 0
  const handle = (o) => { o.__h = ++handles; live.add(o.__h); return o }
  const story = { compareRegionStarts: (a, b) => Math.sign(b.at - a.at), createTextCursorByRange: (r) => handle({ at: r.at, gotoRange(e) { this.to = e.at }, getString() { return 'x'.repeat(this.to - this.at) } }) }
  const range = (at) => handle({ at, getText: () => story, getPropertyValue: () => null })
  const rows = Array.from({ length: count }, (_, i) => ({ getPropertyValue(name) {
    now += msPerRow / 10   // ten property reads per row
    if (name === 'RedlineStart') return range(i * 10)
    if (name === 'RedlineEnd') return oneEnd && i % 7 === 0 ? null : range(i * 10 + 3)
    return { RedlineIdentifier: 'id' + i, RedlineType: 'Delete', RedlineAuthor: 'R', RedlineMovedID: 0 }[name]
  } }))
  for (const r of rows) handle(r)
  const redlines = handle({ getCount: () => rows.length, getByIndex: (i) => rows[i], createEnumeration() { let i = 0; return { hasMoreElements: () => i < rows.length, nextElement: () => rows[i++] } } })
  const model = { getRedlines: () => redlines }
  const tasks = []   // macrotasks queued by yields: the test plays "a key arrives" between them
  const env = {
    currentReviewRevision: () => revision,
    releaseUno: (...objs) => { for (const o of objs) if (o && o.__h) { live.delete(o.__h); released.push(o.__h) } },
    yieldMacrotask: () => new Promise((r) => tasks.push(r)),
  }
  // The listing is compiled once per fixture; paraIndexEpoch and docSeq are the worker's own module variables.
  const worker = new Function('xModel', 'currentReviewRevision', 'releaseUno', 'yieldMacrotask',
    'rangeStartsEqual', 'applyLocator', 'tableFail', 'errStr', 'releaseLocatorCache', 'pad2',
    `const aiAuthorNames = () => ['AI']; let docSeq = 3, paraIndexEpoch = 0; const REVIEW_READ_SLICE_MS = 40, REVIEW_READ_SUPERSEDED = 'REVIEW_READ_SUPERSEDED';
     return { list: ({${source.slice(start, end)}}).list_revisions, invalidate() { paraIndexEpoch++ } }`)(
    model, env.currentReviewRevision, env.releaseUno, env.yieldMacrotask,
    (a, b) => !!a && !!b && a.at === b.at, () => {}, (message) => ({ success: false, message }), String, () => {}, String)
  // Date.now drives the 40 ms slice budget; the fixture's clock advances msPerRow per row (also after a yield).
  const read = (p) => { Date.now = () => now; return worker.list(p) }
  const drain = async (between) => {
    let slices = 0
    for (;;) {
      await new Promise((r) => setImmediate(r))
      const next = tasks.shift(); if (!next) return slices
      slices++; if (between) between(slices)
      next()
    }
  }
  return { read, drain, live, released, rowHandles: rows.map((r) => r.__h), redlinesHandle: redlines.__h, edit: () => { revision++ }, invalidateView: () => worker.invalidate(), clock: () => now }
}

test('a sliced read yields every ~40 ms and returns the same rows as the synchronous read', async () => {
  const f = fixture({ count: 300, msPerRow: 1 })
  const syncRows = fixture({ count: 300 }).read({ limit: 500, locate: false }).revisions
  const pending = f.read({ limit: 500, locate: false, sliced: true })
  assert.equal(typeof pending.then, 'function', 'sliced read is async')
  const slices = await f.drain()
  const result = await pending
  assert.equal(result.success, true)
  assert.ok(slices >= 6 && slices <= 8, `300 rows at ~1 ms in 40 ms slices yield about 7 times, got ${slices}`)
  assert.deepEqual(result.revisions, syncRows)
})

test('an edit between slices ends the read: superseded, no mixed rows', async () => {
  const f = fixture({ count: 300 })
  const pending = f.read({ limit: 500, locate: false, sliced: true })
  await f.drain((slice) => { if (slice === 2) f.edit() })
  const result = await pending
  assert.equal(result.success, false)
  assert.equal(result.code, 'REVIEW_READ_SUPERSEDED')
  assert.equal(result.revisions, undefined)
})

test('a view-only invalidation (export, view switch) between slices also ends the read', async () => {
  const f = fixture({ count: 300 })
  const pending = f.read({ limit: 500, locate: false, sliced: true })
  await f.drain((slice) => { if (slice === 1) f.invalidateView() })
  assert.equal((await pending).code, 'REVIEW_READ_SUPERSEDED')
})

test('every engine handle the sliced read takes is released, finished or superseded (releaseUno rule)', async () => {
  for (const [editAt, oneEnd] of [[0, false], [3, false], [0, true]]) {
    const f = fixture({ count: 300, oneEnd })
    const before = new Set(f.live)
    const pending = f.read({ limit: 500, locate: false, sliced: true })
    await f.drain((slice) => { if (slice === editAt) f.edit() })
    await pending
    const leaked = [...f.live].filter((h) => !before.has(h))
    assert.deepEqual(leaked, [], `editAt ${editAt} oneEnd ${oneEnd}: ranges and cursors created by the read are all released`)
  }
})

test('small lists finish in one slice; the hover read by index and the plain list stay synchronous', async () => {
  const f = fixture({ count: 20 })
  const pending = f.read({ limit: 500, locate: false, sliced: true })
  assert.equal(await f.drain(), 0)
  assert.equal((await pending).count, 20)
  assert.equal(typeof f.read({ limit: 500, locate: false }).then, 'undefined')
  assert.equal(typeof f.read({ index: 3, locate: false, sliced: true }).then, 'undefined')
})
