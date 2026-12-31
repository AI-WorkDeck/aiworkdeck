// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// A table row dragged elsewhere in Word with Track Changes on is one movement over several cells. Marking its range
// failed, and with it every save of the document (dev-board#3197).
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'

const source = fs.readFileSync(new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url), 'utf8')
const slice = source.slice(source.indexOf('let moveRepairCache ='), source.indexOf('// As quiet as the export itself'))
assert.ok(slice.includes('function repairMoveRangeBookmarks()'))

// A text only compares and spans positions of its own, as in the engine: every cell is a text.
function makeText(name) {
  const own = r => { if (r.text !== text) throw new Error('not in this text') }
  const text = {
    name,
    compareRegionStarts(a, b) { own(a); own(b); return Math.sign(b.from - a.from) },
    compareRegionEnds(a, b) { own(a); own(b); return Math.sign(b.to - a.to) },
    createTextCursorByRange(r) { own(r); const c = range(r.from, r.to); c.gotoRange = end => { own(end); c.to = end.to }; return c },
    insertTextContent(r, bookmark) { bookmark.anchor = range(r.from, r.to); placed.push(bookmark) },
    removeTextContent(bookmark) { placed.splice(placed.indexOf(bookmark), 1) },
  }
  const range = (from, to = from) => ({ text, from, to, getText: () => text, getStart() { return range(this.from) }, getEnd() { return range(this.to) },
    isCollapsed() { return this.from === this.to } })
  const placed = text.placed = []
  text.range = range
  return text
}
const change = (type, id, text, from, to) => ({ getPropertyValue: k => ({ RedlineType: type, RedlineMovedID: id, RedlineStart: text.range(from), RedlineEnd: text.range(to) })[k] })

function repair(changes, texts) {
  const logs = [], names = () => texts.flatMap(t => t.placed.map(b => b.name))
  const xModel = {
    getRedlines: () => ({ getCount: () => changes.length, createEnumeration() { let i = 0; return { hasMoreElements: () => i < changes.length, nextElement: () => changes[i++] } } }),
    getBookmarks: () => ({ getElementNames: names, hasByName: n => names().includes(n) }),
    getPropertyValue: () => true, setPropertyValue() {},
    getUndoManager: () => ({ isLocked: () => false, lock() {}, unlock() {} }),
    createInstance: () => ({ setName(n) { this.name = n }, getName() { return this.name }, getAnchor() { return this.anchor } }),
  }
  new Function('xModel', 'isWriterDoc', 'log', 'errStr', slice + ';return repairMoveRangeBookmarks')(xModel, () => true, m => logs.push(m), e => String(e.message))()
  return { names: names(), logs }
}

test('a moved table row does not stop the save, and gets no bookmark in its cells', () => {
  const cells = ['A1', 'B1', 'A4', 'B4'].map(makeText)
  const { names, logs } = repair([
    change('Delete', 7, cells[0], 0, 3), change('Delete', 7, cells[1], 0, 5),
    change('Insert', 7, cells[2], 0, 3), change('Insert', 7, cells[3], 0, 5),
  ], cells)
  assert.deepEqual(names, [])
  assert.equal(logs.length, 1)
})

test('a moved paragraph beside a moved table row keeps its range markers', () => {
  const body = makeText('body'), cells = ['A1', 'B1', 'A4', 'B4'].map(makeText)
  const { names } = repair([
    change('Delete', 7, cells[0], 0, 3), change('Delete', 7, cells[1], 0, 5),
    change('Delete', 8, body, 10, 14), change('Delete', 8, body, 14, 20),
    change('Insert', 7, cells[2], 0, 3), change('Insert', 7, cells[3], 0, 5),
    change('Insert', 8, body, 40, 50),
  ], [body, ...cells])
  assert.deepEqual(names, ['__RefMoveFrom__awdNativeMove8', '__RefMoveTo__awdNativeMove8'])
  assert.deepEqual(body.placed.map(b => [b.anchor.from, b.anchor.to]), [[10, 20], [40, 50]])
})

test('a movement with an empty side does not stop the save either', () => {
  const body = makeText('body')
  assert.deepEqual(repair([change('Delete', 9, body, 3, 3), change('Insert', 9, body, 8, 12)], [body]).names, [])
})
