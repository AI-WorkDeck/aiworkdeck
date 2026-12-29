// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// PPT saves around a text edit (#2657, 0.98.0 Windows walk A/B/C): the export reads every slide typed into once
// before storing and checks it afterwards; the slide whose text is being edited is left to the export, and the end
// of that edit reports a change so the host saves the committed text.
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
const source = fs.readFileSync(new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url), 'utf8')
const block = source.slice(source.indexOf('// Slides (0-based) typed into since the last export'), source.indexOf('let nativeKeyRefreshTimer = 0;'))

function harness({ current = 0, editing = false, texts = [['t0'], ['t1'], ['t2']], modified = false } = {}) {
  const st = { current, editing, texts, modified, reads: [], posts: [], setModified: [] }
  const pageOf = i => ({ getCount: () => st.texts[i].length, getByIndex: k => ({ page: i, k }) })
  const model = {
    getDrawPages: () => ({ getCount: () => st.texts.length, getByIndex: i => { if (!st.texts[i]) throw Error('no page'); return pageOf(i) } }),
    isModified: () => st.modified, setModified: v => { st.setModified.push(v); st.modified = v },
  }
  st.model = model
  const env = {
    ctrl: { getCurrentPage: () => ({ getPropertyValue: () => st.current + 1 }) },
    impressTextEditing: () => st.editing, impressTextEditState: () => st.editing,
    shapeText: sh => { st.reads.push(sh.page + ':' + sh.k); return st.texts[sh.page][sh.k] },
    releaseUno() {}, log() {}, post: m => st.posts.push(m), isImpressDoc: () => true,
  }
  const api = new Function(...Object.keys(env), 'let xModel = null, editGen = 0;\n' + block +
    '\nreturn { setModel: m => { xModel = m }, noteImpressTyping, impressSaveStart, impressSaveDone, impressEditEnded, noteImpressStructureChanged, gen: () => editGen };')(...Object.values(env))
  api.setModel(model)
  return { st, api }
}

test('the slide being edited is left to the export; the end of that edit reports one change', () => {
  const { st, api } = harness({ current: 1, editing: true })
  api.noteImpressTyping()
  assert.equal(api.impressSaveStart(), null, 'nothing else to read')
  assert.deepEqual(st.reads, [], 'the text being edited is not read')
  api.impressEditEnded(); assert.deepEqual(st.setModified, [], 'still editing: nothing reported')
  st.editing = false
  api.impressEditEnded(); assert.deepEqual(st.setModified, [true], 'the end of the edit marks the document modified')
  api.impressEditEnded(); assert.deepEqual(st.setModified, [true], 'only once')
})

test('a flag that is already set reports the change itself', () => {
  const { st, api } = harness({ editing: true, modified: true })
  api.noteImpressTyping(); api.impressSaveStart()
  st.editing = false
  api.impressEditEnded()
  assert.deepEqual(st.posts, ['modified']); assert.equal(api.gen(), 1)
})

test('other slides typed into are read before and after; settled ones are dropped, the edited one stays', () => {
  const { st, api } = harness({ current: 0 })
  api.noteImpressTyping(); st.current = 2; st.editing = true; api.noteImpressTyping()
  const before = api.impressSaveStart()
  assert.deepEqual(st.reads, ['0:0'], 'slide 1 read, the slide being edited not')
  api.impressSaveDone(before)
  assert.deepEqual(st.setModified, [], 'same text before and after: nothing to report')
  st.editing = false; st.reads = []; st.setModified = []; st.modified = true
  api.impressSaveDone(api.impressSaveStart())
  assert.deepEqual(st.reads, ['2:0', '2:0'], 'slide 1 was settled; slide 3 is read now that its edit has ended')
})

test('a text that reads differently after the export is saved again', () => {
  const { st, api } = harness()
  api.noteImpressTyping()
  const before = api.impressSaveStart()
  st.texts[0][0] = 'newer'
  api.impressSaveDone(before)
  assert.deepEqual(st.setModified, [true])
  st.setModified = []; st.modified = false
  api.impressSaveDone(api.impressSaveStart())
  assert.deepEqual(st.setModified, [], 'the next save settles it')
})

test('a newly loaded document starts with nothing typed', () => {
  const { st, api } = harness({ editing: true })
  api.noteImpressTyping(); api.impressSaveStart()
  api.setModel({ ...st.model })
  st.editing = false
  api.impressEditEnded()
  assert.deepEqual(st.setModified, [], 'the edit belonged to the previous document')
  assert.equal(api.impressSaveStart(), null)
})

// F3 of the #2657 review: positions name other slides after a move, delete, insert, undo or redo.
test('after a structural change the save reads every slide, then only the slide still being edited stays', () => {
  const { st, api } = harness({ current: 1, texts: [['A'], ['B'], ['C']] })
  api.noteImpressTyping()                      // typed on B at position 1
  st.texts = [['B'], ['A'], ['C']]; st.current = 0  // B moved to position 0
  api.noteImpressStructureChanged()
  api.impressSaveDone(api.impressSaveStart())
  assert.deepEqual(st.reads, ['0:0', '1:0', '2:0', '0:0', '1:0', '2:0'], 'B is read where it is now, and so is every other slide')
  st.reads = []
  api.impressSaveDone(api.impressSaveStart())
  assert.deepEqual(st.reads, [], 'settled: nothing left to read')
  // typed and still editing when the structure changed: the other slides are read, the edited one stays tracked
  api.noteImpressTyping(); st.editing = true; api.noteImpressStructureChanged(); st.reads = []
  api.impressSaveDone(api.impressSaveStart())
  assert.deepEqual(st.reads, ['1:0', '2:0', '1:0', '2:0'])
  st.editing = false; st.reads = []
  api.impressSaveDone(api.impressSaveStart())
  assert.deepEqual(st.reads, ['0:0', '0:0'], 'the slide edited during the change is read once its edit has ended')
})
