// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { loadWorkerFunctions } from './_workerFns.mjs'
const { officeFileExtension } = loadWorkerFunctions(['officeFileExtension'])
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const worker = readFileSync(new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url), 'utf8')
const exportMethod = worker.slice(worker.indexOf('  export_document(p) {'), worker.indexOf('  // 导出当前文档为 PDF 字节'))

for (const saveSnapshotId of [1, undefined, 0, '1']) {
  test(`worker acknowledges only a host save snapshot immediately before synchronous export: ${saveSnapshotId}`, () => {
    const events = []
    const deps = {
      officeFileExtension, formatReadOnlyModel: null, IMPORT_FILTERS: { odt: 'writer8' }, officeModelFeatures: () => null, drainNativeKeys: () => true, impressSaveStart: () => null, impressSaveDone() {}, lastEditedExpectation: () => null, zetajs: { unoObject: (_types, object) => object }, css: { io: { XOutputStream: {} } },
      mkProp: (name, value) => ({ name, value }),
      xModel: { isModified: () => true, storeToURL(_url, props) {
        events.push('store')
        props.find(p => p.name === 'OutputStream').value.writeBytes(new Uint8Array([1, 2]))
      } },
      withInlineMarkupForExport: fn => fn(), withoutAiAnchors: fn => fn(), repairMoveRangeBookmarks() {}, log() {}, isWriterDoc: () => true, layoutHidesChanges: () => false,
      post: (cmd, payload) => events.push({ cmd, ...payload }), standInScriptFonts: {}, statedDocx: null,
      editReceipt: () => ({ editSession: 's', editGen: 0 }),
    }
    const run = new Function(...Object.keys(deps), `let exportInFlight = false, saveSeq = 0; const noteAiAuthor = () => {}; return {${exportMethod}}`)(...Object.values(deps)).export_document
    const result = run({ name: 'test.docx', saveSnapshotId })
    assert.deepEqual([...result.bytes], [1, 2])
    assert.deepEqual(events, saveSnapshotId === 1 ? [{ cmd: 'save-snapshot', saveSnapshotId: 1 }, 'store'] : ['store'])
  })
}

// dev-board#2237: showing the changes for the length of a save would scroll the page to the caret, on every autosave.
test('a docx saved from the Final view is stored as it is, and the result says the changes are hidden in it', () => {
  const run = ({ name, showChanges, hidden = true }) => {
    let shown = 0
    const deps = {
      officeFileExtension, formatReadOnlyModel: null, IMPORT_FILTERS: { odt: 'writer8' }, officeModelFeatures: () => null, drainNativeKeys: () => true, impressSaveStart: () => null, impressSaveDone() {}, lastEditedExpectation: () => null, zetajs: { unoObject: (_types, object) => object }, css: { io: { XOutputStream: {} } },
      mkProp: (key, value) => ({ name: key, value }), post() {},
      xModel: { isModified: () => true, storeToURL(_url, props) { props.find(p => p.name === 'OutputStream').value.writeBytes(new Uint8Array([1])) } },
      withInlineMarkupForExport: (fn, layoutStays) => { if (!layoutStays) shown++; fn() }, withoutAiAnchors: fn => fn(), repairMoveRangeBookmarks() {}, log() {},
      isWriterDoc: () => true, layoutHidesChanges: () => hidden, standInScriptFonts: {}, statedDocx: null,
      editReceipt: () => ({ editSession: 'doc-session', editGen: 0 }),
    }
    const exportDocument = new Function(...Object.keys(deps), `let exportInFlight = false, saveSeq = 0; const noteAiAuthor = () => {}; return {${exportMethod}}`)(...Object.values(deps)).export_document
    return { flag: !!exportDocument({ name, showChanges }).revisionsHiddenInSettings, shown }
  }
  assert.deepEqual(run({ name: 'a.docx' }), { flag: true, shown: 0 })
  assert.deepEqual(run({ name: 'a.docx', showChanges: true }), { flag: false, shown: 1 })
  assert.deepEqual(run({ name: 'a.docx', hidden: false }), { flag: false, shown: 1 })
  assert.deepEqual(run({ name: 'a.odt' }), { flag: false, shown: 1 })
})

test('snapshot relay resets modify throttling so rapid edits after export are never dropped', () => {
  const source = readFileSync(new URL('../../src/zetaoffice/editor-main.js', import.meta.url), 'utf8')
  const fn = source.slice(source.indexOf('function relayModified(d) {'), source.indexOf('// Only real input resets the save idle window'))
  const messages = []
  const relay = new Function('hostTransport', 'Date', `let lastModifiedRelay = 0;
    const reviewBalloons = null, reviewHover = null, commentShading = null, inlineReview = null;
    ${fn}; return relayModified`)( { send: msg => messages.push(msg) }, { now: () => 1000 })
  relay({ cmd: 'modified' })
  relay({ cmd: 'modified' })
  relay({ cmd: 'save-snapshot', saveSnapshotId: 1 })
  relay({ cmd: 'modified' })
  assert.deepEqual(messages.map(m => m.type), ['modified', 'save-snapshot', 'modified'])
  assert.equal(messages[1].saveSnapshotId, 1)
})
