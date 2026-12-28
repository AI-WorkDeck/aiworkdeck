// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// #2657 second block, failure 1: export_document marks the expectation modelReadAfterStore only for a drained save of a
// binary (OLE2) format with a readable, complete expectation. The host trusts a CFB file only with that mark
// (savedInputCheck.js), so the worker condition itself is what keeps undrained, pending, unknown and zip exports out.
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
const file = process.env.OFFICE_THREAD_SOURCE || new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url)
const source = fs.readFileSync(file, 'utf8')
const start = source.indexOf('drainNativeKeys(); // before the modified flag')
const fromDrain = start >= 0 ? start : source.indexOf('const drained = drainNativeKeys();')
const block = source.slice(fromDrain, source.indexOf('let changes = null;', fromDrain))
const extsDecl = (source.match(/^const BINARY_EXPORT_EXTS = [^;]+;$/m) || [''])[0]

const IMPRESS = () => ({ kind: 'impress', slide: 0, texts: ['typed'] })
const CALC = () => ({ kind: 'calc', sheet: 0, cell: 'A1', text: 'typed' })

function run({ ext, drained = true, expectation }) {
  const xModel = { isModified: () => true, setModified() {}, storeToURL() {} }
  const env = {
    officeModelFeatures: () => null, drainNativeKeys: () => drained, impressSaveStart: () => null, impressSaveDone() {},
    xModel, editReceipt: () => ({ editSession: 's', editGen: 1 }), p: { saveSnapshotId: 7 },
    post() {}, ext, isWriterDoc: () => ext === 'doc' || ext === 'docx', layoutHidesChanges: () => false,
    withoutAiAnchors: f => f(), repairMoveRangeBookmarks() {}, props: [], withInlineMarkupForExport: f => f(),
    lastEditedExpectation: () => (typeof expectation === 'function' ? expectation() : expectation),
    total: 3, chunks: [new Uint8Array([1, 2, 3])], log() {}, name: 'x.' + ext, filter: '',
  }
  const fn = new Function(...Object.keys(env), extsDecl + '\nlet exportInFlight = false, saveSeq = 0; const noteAiAuthor = () => {};\n' + block + '\nreturn done(u8);')
  return fn(...Object.values(env))
}

test('the worker source has the binary format table and the export block', () => {
  assert.ok(extsDecl, 'BINARY_EXPORT_EXTS declaration found')
  assert.ok(fromDrain >= 0 && block.includes('modelReadAfterStore'), 'export block with the mark found')
})

test('a drained .ppt save with a complete Impress expectation is marked', () => {
  const res = run({ ext: 'ppt', expectation: IMPRESS })
  assert.equal(res.verify.modelReadAfterStore, true)
  assert.equal(res.inputNotApplied, undefined)
})

test('a drained .xls save with a complete Calc expectation is marked', () => {
  const res = run({ ext: 'xls', expectation: CALC })
  assert.equal(res.verify.modelReadAfterStore, true)
})

test('an undrained .ppt / .xls save is not marked (and reports input not applied)', () => {
  for (const [ext, expectation] of [['ppt', IMPRESS], ['xls', CALC]]) {
    const res = run({ ext, drained: false, expectation })
    assert.equal(res.verify.modelReadAfterStore, undefined, ext)
    assert.equal(res.inputNotApplied, true, ext)
  }
})

test('a pending expectation is not marked', () => {
  assert.equal(run({ ext: 'ppt', expectation: () => ({ kind: 'impress', pending: true }) }).verify.modelReadAfterStore, undefined)
  assert.equal(run({ ext: 'xls', expectation: () => ({ kind: 'calc', pending: true }) }).verify.modelReadAfterStore, undefined)
})

test('an unknown expectation is not marked', () => {
  assert.equal(run({ ext: 'xls', expectation: () => ({ kind: 'calc', unknown: true }) }).verify.modelReadAfterStore, undefined)
  assert.equal(run({ ext: 'ppt', expectation: () => ({ kind: 'impress', unknown: true }) }).verify.modelReadAfterStore, undefined)
})

test('zip formats (pptx, xlsx, docx) are never marked, even drained with a complete expectation', () => {
  assert.equal(run({ ext: 'pptx', expectation: IMPRESS }).verify.modelReadAfterStore, undefined)
  assert.equal(run({ ext: 'xlsx', expectation: CALC }).verify.modelReadAfterStore, undefined)
  assert.equal(run({ ext: 'docx', expectation: IMPRESS }).verify.modelReadAfterStore, undefined)
})

test('a Writer .doc save has no expectation: no verify on the result, nothing to mark', () => {
  // lastEditedExpectation only tracks Impress and Calc edits; for Writer it returns null.
  const res = run({ ext: 'doc', expectation: null })
  assert.equal(res.verify, undefined)
  assert.equal(res.inputNotApplied, undefined)
  assert.equal(run({ ext: 'doc', drained: false, expectation: null }).inputNotApplied, true)
})
