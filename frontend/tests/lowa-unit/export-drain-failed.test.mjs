// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// #2657 finding 3: a save export whose typed keys could not be applied (drainNativeKeys failed) must not tell the host
// the document is clean: no save snapshot (the host would clear its dirty flag), the engine's modified flag stays set,
// and the result says the latest input was not applied. The export itself still goes out (it holds what is in the model).
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
const file = process.env.OFFICE_THREAD_SOURCE || new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url)
const source = fs.readFileSync(file, 'utf8')
const start = source.indexOf('drainNativeKeys(); // before the modified flag')
const fromDrain = start >= 0 ? start : source.indexOf('const drained = drainNativeKeys();')
const block = source.slice(fromDrain, source.indexOf('let changes = null;', fromDrain))

function run({ drained, saveSnapshotId = 7, modified = true }) {
  const st = { posts: [], modified }
  const xModel = {
    isModified: () => st.modified, setModified: v => { st.modified = v },
    storeToURL: () => { st.modified = true },
  }
  const env = {
    exportFeatures: () => undefined, drainNativeKeys: () => drained, impressSaveStart: () => null, impressSaveDone() {},
    xModel, editReceipt: () => ({ editSession: 's', editGen: 1 }), p: { saveSnapshotId },
    post: (m, d) => st.posts.push(m), ext: 'pptx', isWriterDoc: () => false, layoutHidesChanges: () => false,
    withoutAiAnchors: f => f(), repairMoveRangeBookmarks() {}, props: [], withInlineMarkupForExport: f => f(),
    lastEditedExpectation: () => null, total: 3, chunks: [new Uint8Array([1, 2, 3])], log() {}, name: 'x.pptx', filter: '',
  }
  const fn = new Function(...Object.keys(env), 'let exportInFlight = false, saveSeq = 0; const noteAiAuthor = () => {};\n' + block + '\nreturn done(u8);')
  return { res: fn(...Object.values(env)), st }
}

test('a save export after a failed drain: no snapshot, still modified, input reported not applied', () => {
  const { res, st } = run({ drained: false })
  assert.equal(res.success, true, 'the bytes still go out')
  assert.deepEqual(st.posts, [], 'no save snapshot')
  assert.equal(st.modified, true, 'the engine still has unsaved input')
  assert.equal(res.inputNotApplied, true)
})

test('a save export after a good drain: snapshot, clean, nothing flagged', () => {
  const { res, st } = run({ drained: true })
  assert.deepEqual(st.posts, ['save-snapshot'])
  assert.equal(st.modified, false)
  assert.equal(res.inputNotApplied, undefined)
})
