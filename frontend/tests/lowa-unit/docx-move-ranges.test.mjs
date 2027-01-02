// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Where moved text went, put back in a save (utils/docxMoveRanges.js). The same on the real engine:
// tests/lowa-e2e/docx-untouched-text.mjs moved
import { test } from 'node:test'
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { noteMoves, pairMoves } from '../../src/utils/docxMoveRanges.js'
import { shapeForEngine, restoreFromEngine, withEngineShape } from '../../src/utils/docxEngineShape.js'
import { docx } from '../lowa-e2e/fixtures/untouched-text-docx.mjs'

const r = text => `<w:r><w:t>${text}</w:t></w:r>`, d = text => `<w:r><w:delText>${text}</w:delText></w:r>`
const p = inner => `<w:p>${inner}</w:p>`
const tag = (kind, inner, author = '甲') => `<w:${kind} w:id="1" w:author="${author}" w:date="2026-12-01T00:00:00Z">${inner}</w:${kind}>`
const from = (inner, author) => tag('moveFrom', inner, author), to = (inner, author) => tag('moveTo', inner, author), del = inner => tag('del', inner)
const BY = ' w:author="甲" w:date="2026-12-01T00:00:00Z"'
const range = (side, id, name, inner) => `<w:move${side}RangeStart w:id="${id}"${BY} w:name="${name}"/>${inner}<w:move${side}RangeEnd w:id="${id}"/>`
const noted = xml => { const moves = []; noteMoves(xml, moves); return moves }
/** [the save, whether a place could not be told] */
const saved = (file, xml) => { let lost = false; const out = pairMoves(xml, noted(file), () => { lost = true }); return [out, lost] }
const MOVED = del(d('挪走的话'))
const file = p('一' + range('From', 1, 'move7', from(r('挪走的话')))) + p(range('To', 2, 'move7', to(MOVED)) + r('尾'))
const engine = (went, came = from(r('挪走的话'))) => p(r('一') + range('From', 0, 'move7', came)) + p(went)
const back = inner => range('To', 994000001, 'move7', inner)

test('the place moved text went to is marked again when the text was deleted there', () => {
  assert.deepEqual(saved(file, engine(to(MOVED) + r('尾'))), [engine(back(to(MOVED)) + r('尾')), false])
  // In two pieces, with something typed in between.
  const pieces = to(del(d('挪走'))) + r('又') + to(del(d('的话')))
  assert.deepEqual(saved(file, engine(pieces)), [engine(back(pieces)), false])
  // Written differently, or with a mark of ours in it.
  const signs = words => p(range('From', 1, 'move7', from(r('x')))) + p(range('To', 2, 'move7', to(del(d(words)))))
  const went = to(del(d('“A" &amp; B\u2063')))
  assert.deepEqual(saved(signs('“A&quot; &#38; B'), engine(went)), [engine(back(went)), false])
})

test('the words at the two ends may differ: what counts is what stood where the text went', () => {
  const other = p(range('To', 2, 'move7', to(del(d('。'))))) + p(range('From', 1, 'move7', from(r('b'))))
  const xml = p(to(del(d('。')))) + p(range('From', 0, 'move7', from(r('b'))))
  assert.deepEqual(saved(other, xml), [p(back(to(del(d('。'))))) + p(range('From', 0, 'move7', from(r('b')))), false])
})

test('two moves each get their own place back, also with the same words', () => {
  for (const [one, two] of [['第一句', '第二句'], ['同一句', '同一句']]) {
    const body = (a, b) => p(range('From', 3, 'move1', from(r(one))) + r('中') + range('From', 4, 'move2', from(r(two)))) + p(a + r('间') + b)
    const [a, b] = [one, two].map(words => to(del(d(words))))
    const [out, lost] = saved(body(range('To', 5, 'move1', a), range('To', 6, 'move2', b)), body(a, b))
    assert.equal(out, body(range('To', 994000001, 'move1', a), range('To', 994000002, 'move2', b)))
    assert.equal(lost, false)
  }
})

test('what is left after part of the deletion was accepted keeps its place', () => {
  const rest = to(del(d('挪走'))) + to(del(d('话')))
  assert.deepEqual(saved(file, engine(rest)), [engine(back(rest)), false])
})

test('text with words taken out of its middle keeps its place, whole or in pieces', () => {
  for (const went of [to(del(d('挪话'))), to(del(d('挪的'))) + r('新') + to(del(d('话'))), to(del(d('挪走'))) + r('新') + to(del(d('话')))]) {
    assert.deepEqual(saved(file, engine(went + r('尾'))), [engine(back(went) + r('尾')), false])
    const came = from(r('挪走的话'))
    assert.deepEqual(saved(file, p(came) + p(went)), [p(range('From', 994000001, 'move7', came)) + p(range('To', 994000002, 'move7', went)), false])
  }
  // In two places, or with its letters in another order: not guessed.
  for (const went of [to(del(d('挪话'))) + r('间') + to(del(d('挪话'))), to(del(d('话挪')))]) assert.deepEqual(saved(file, engine(went)), [engine(went), true])
  const twice = p(from(r('挪走的话'))) + p(to(del(d('挪话'))) + r('间') + to(del(d('挪话'))))
  assert.deepEqual(saved(file, twice), [twice, true])
})

test('a start without an end before the whole range by its name is made one with it, and nothing else is', () => {
  const lone = (side, id, name = 'move7') => `<w:move${side}RangeStart w:id="${id}"${BY} w:name="${name}"/>`, end = (side, id) => `<w:move${side}RangeEnd w:id="${id}"/>`
  for (const [side, came] of [['From', from], ['To', to]]) {
    const other = side === 'From' ? 'To' : 'From', whole = p(range(other, 9, 'move7', (side === 'From' ? to : from)(r('头中尾'))))
    const written = (first, second) => p(first + came(r('头'))) + p(came(r('中'))) + p(second + came(r('尾')) + end(side, 3)) + whole
    assert.deepEqual(saved('', written(lone(side, 1), lone(side, 3))), [written(lone(side, 3), ''), false])
    // Another name, or already one range: as it was.
    for (const xml of [written(lone(side, 1, 'move8'), lone(side, 3)), written(lone(side, 3), '')]) assert.deepEqual(saved('', xml), [xml, false])
  }
})

test('a place that cannot be told is not guessed', () => {
  for (const went of [to(del(d('别的字'))), to(del(d('挪走'))) + to(r('新挪来的')) + to(del(d('挪走')))]) {
    assert.deepEqual(saved(file, engine(went)), [engine(went), true])
  }
  // Nothing left where it went, or only what someone else moved: nothing is lost.
  for (const went of [r('尾'), to(del(d('别的字')), '乙')]) assert.deepEqual(saved(file, engine(went)), [engine(went), false])
})

test('a second mark around text that is marked as moved already goes, and no other', () => {
  const twice = name => p(range('From', 0, 'awdNativeMove2', range('From', 1, name, from(r('挪走的话'))))) + p(range('To', 2, 'awdNativeMove2', to(r('挪走的话'))))
  const once = p(range('From', 1, 'move7', from(r('挪走的话')))) + p(range('To', 2, 'move7', to(r('挪走的话'))))
  assert.deepEqual(saved(file, twice('move7')), [once, false])
  assert.deepEqual(saved(file, twice('another')), [twice('another'), false])
})

test('text deleted in part where it went is one move, not what is left of it and a mark of its own', () => {
  const native = ['To', 2, 'awdNativeMove2'], came = range('From', 0, 'awdNativeMove2', from(r('挪走的话')))
  const mark = (edge, id, name) => `<w:moveToRange${edge} w:id="${id}"${name ? `${BY} w:name="${name}"` : ''}/>`
  const two = p(came) + p(mark('Start', 2, 'awdNativeMove2') + mark('Start', 7, 'move7') + to(r('挪走的')) + mark('End', 2) + to(del(d('话'))) + mark('End', 7))
  const named = came.replace(/awdNativeMove2/g, 'move7'), one = p(named) + p(mark('Start', 7, 'move7') + to(r('挪走的')) + to(del(d('话'))) + mark('End', 7))
  assert.deepEqual(saved(file, two), [one, false])
  // The pair of the engine may leave out all of it.
  const none = p(came) + p(range(...native, '')) + p(range('To', 7, 'move7', to(r('挪走的话'))))
  assert.deepEqual(saved(file, none), [p(named) + p('') + p(range('To', 7, 'move7', to(r('挪走的话')))), false])
})

test('a file that has the names of the engine already keeps one pair when it is saved again', () => {
  const name = 'awdNativeMove2', own = p(range('From', 1, name, from(r('挪走的话')))) + p(range('To', 2, name, to(r('挪走的')) + to(del(d('话')))))
  const went = to(r('挪走的')) + to(del(d('话'))), came = range('From', 0, name, from(r('挪走的话')))
  assert.deepEqual(saved(own, p(came) + p(range('To', 2, name, '') + range('To', 7, name, went))), [p(came) + p(range('To', 7, name, went)), false])
  assert.deepEqual(saved(own, p(range('From', 3, name, came)) + p(range('To', 7, name, went))), [p(range('From', 3, name, from(r('挪走的话')))) + p(range('To', 7, name, went)), false])
  // Two places by one name, neither around the other: both stay.
  const two = p(came) + p(range('To', 7, name, went)) + p(range('To', 8, name, to(r('另一处'))))
  assert.deepEqual(saved(own, two), [two, false])
})

test('a move that lost both marks gets both back', () => {
  const bare = p(r('一') + from(r('挪走的话'))) + p(to(MOVED))
  assert.deepEqual(saved(file, bare), [p(r('一') + range('From', 994000001, 'move7', from(r('挪走的话')))) + p(range('To', 994000002, 'move7', to(MOVED))), false])
  // Accepted since, and something else moved by the same person; or nothing left at one end.
  for (const went of [from(r('新的一句')) + to(r('新的一句')), from(r('挪走的话')), to(MOVED), r('尾')]) assert.deepEqual(saved(file, p(went)), [p(went), false])
  // Twice the same words where only one can be meant: not guessed.
  const twice = p(from(r('挪走')) + r('间') + from(r('挪走'))) + p(to(MOVED))
  assert.deepEqual(saved(file, twice), [twice, true])
})

test('moves the file itself left unmarked, and marked pairs, are left alone', () => {
  const row = p(to(r('整行移来的'))), own = file + row
  assert.deepEqual(saved(own, engine(to(MOVED)) + row), [engine(back(to(MOVED))) + row, false])
  assert.deepEqual(saved(row, row), [row, false])
  assert.deepEqual(saved(file, file), [file, false])
  assert.deepEqual(noted(p(r('没有移动'))), [])
})

test('through the whole way: put back, refused with a copy where it cannot be, other files untouched', async () => {
  const text = async bytes => (await JSZip.loadAsync(bytes)).file('word/document.xml').async('string')
  // Deleted by someone else: nothing else of the file is reworded.
  const source = await docx(file.replace(MOVED, tag('del', d('挪走的话'), '乙'))), { bytes, state } = await shapeForEngine(source)
  assert.equal(bytes, source)
  const exported = await docx(engine(to(MOVED)))
  assert.ok((await text(await restoreFromEngine(exported, state))).includes(back(to(MOVED))))
  const kept = await docx(engine(range('To', 3, 'move7', to(MOVED))))
  assert.equal(await restoreFromEngine(kept, state), kept)
  const plain = await docx(p(r('没有移动')))
  assert.deepEqual(await shapeForEngine(plain), { bytes: plain, state: null })

  let next = exported
  const relay = withEngineShape({ dispose() {}, executeCommand: async action => action === 'export_document' ? { success: true, bytes: next } : { success: true } })
  await relay.executeCommand('load_document', { bytes: source })
  assert.equal((await relay.executeCommand('export_document')).success, true)
  next = await docx(engine(to(del(d('别的字')))))
  const refused = await relay.executeCommand('export_document')
  assert.equal(refused.success, false)
  assert.ok(refused.copy?.byteLength || refused.copy?.length)
  // A file it is only compared with holds nothing back.
  await relay.executeCommand('load_document', { bytes: plain })
  await relay.executeCommand('build_comparison_document', { baseBytes: source, revisedBytes: source })
  assert.equal((await relay.executeCommand('export_document')).success, true)
})
