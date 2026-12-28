// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import vm from 'node:vm'
const source = fs.readFileSync(process.env.PPT_INTERACTION_SOURCE || new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url), 'utf8')
const helper = source.slice(source.indexOf('function activeImpressSelection()'), source.indexOf('function activeImpressContext('))
const method = source.slice(source.indexOf('  get_ui_state(p = {}) {'), source.indexOf('  // 段落样式清单'))
function fixture(selection, count = 1000, overrides = {}) {
  let fullReads = 0
  const forbidden = () => { throw Error('interaction must not enumerate or mutate the slide') }
  const page = { getPropertyValue: name => { assert.equal(name, 'Number'); return 3 }, getCount: () => count,
    getByIndex: forbidden, getNotesPage: forbidden, getMasterPage: forbidden }
  const state = { ctrl: { getCurrentPage: () => page, getSelection: () => selection, getPropertyValue: () => 100 },
    xModel: { getDrawPages: () => ({ getCount: () => 5, getByIndex: forbidden }), getMasterPages: forbidden,
      getUndoManager: () => ({ isUndoPossible: () => true, isRedoPossible: () => false }) },
    docSeq: 9, docKindOf: () => 'impress', isCalcDoc: () => false, isImpressDoc: () => true,
    unoSameDrawPage: (a, b) => a === b, impressScriptKind: () => '',
    impressEditSaved: false, impressEditEnded() {}, impressTextEditing: () => false, noteImpressTyping() {},
    releaseUno() {}, releaseImpressRead() {},
    shapeCharFormat: shape => { assert.equal(shape, selection?.getByIndex?.(0) || selection); return { fontName: 'TestFont', fontSize: 21, bold: true } },
    impressShapeDetail: shape => ({ name: shape.getName(), index: 1, shapeIndex: 0, text: 'selected text', left: 12, top: 15 }),
    activeImpressContext: () => { fullReads++; return { selectedShape: null, slideNumber: 3, currentSlideIndex: 2, slideCount: 5,
      shapeCount: count, selectedShapeIndex: -1, selectedShapeName: '', notesText: 'Notes', masterPages: ['Master'], shapes: [{ name: 'All shapes' }] } },
    errStr: String, ...overrides }
  vm.createContext(state)
  vm.runInContext(helper + '\nthis.read = ({' + method + '}).get_ui_state', state)
  return { read: params => state.read(params), fullReads: () => fullReads }
}
function shape(name = 'Selected') {
  return { getName: () => name, getPosition: () => ({}), getSize: () => ({}), getShapeType: () => 'TextShape', setName() { throw Error('must not name shape') } }
}
test('interaction reads selected object without enumerating a dense slide or inventing an index', () => {
  const selected = shape()
  const h = fixture({ getCount: () => 1, getByIndex: () => selected })
  const r = h.read({ scope: 'selection' })
  assert.equal(h.fullReads(), 0)
  assert.equal(r.scope, 'selection'); assert.equal(r.character.font, 'TestFont'); assert.equal(r.character.bold, true)
  assert.equal(r.impress.slideNumber, 3); assert.equal(r.impress.shapeCount, 1000)
  assert.equal(r.impress.selectedShapeName, 'Selected'); assert.equal(r.impress.selectedShapeIndex, -1)
  assert.equal(r.impress.selectedShape.shapeIndex, -1); assert.equal('index' in r.impress.selectedShape, false)
  assert.equal(r.impress.selectedShape.left, 12); assert.equal(r.undo.canUndo, true)
  for (const field of ['shapes', 'masterPages', 'notesText', 'layout', 'widthPt']) assert.equal(field in r.impress, false)
})
test('empty and text-range selections never fall back to the first slide object', () => {
  for (const selected of [null, { getCount: () => 0 }, { getString: () => 'actual selection' }]) {
    const h = fixture(selected)
    const r = h.read({ scope: 'selection' })
    assert.equal(r.impress.selectedShape, null); assert.equal(r.impress.selectedShapeName, '')
    assert.equal(r.selection.hasShape, false); assert.equal(h.fullReads(), 0)
    assert.equal(r.selection.collapsed, !selected?.getString)
  }
})
test('unnamed selected shapes remain unnamed and have no invented page index', () => {
  const r = fixture(shape('')).read({ scope: 'selection' })
  assert.equal(r.impress.selectedShapeName, ''); assert.equal(r.impress.selectedShapeIndex, -1)
  assert.equal(r.impress.selectedShape.name, '')
})
test('default and unrecognised scopes preserve the complete tool/plugin response', () => {
  const h = fixture(null)
  for (const params of [undefined, {}, { scope: 'other' }]) {
    const r = h.read(params)
    assert.equal('scope' in r, false); assert.equal(r.impress.notesText, 'Notes')
    assert.equal(r.impress.masterPages[0], 'Master'); assert.equal(r.impress.shapes[0].name, 'All shapes')
  }
  assert.equal(h.fullReads(), 3)
})
// #2657: while text is being edited, a UNO read of the shape's text leaves the saved file short of the typed text
// (headless r16). The toolbar's read takes the format from command states and never touches that text.
test('while text is being edited the read takes the format from command states and the script from one released read', () => {
  const selected = shape()
  const noText = () => { throw Error('must not read the text being edited') }
  const details = [], contexts = [], released = [], scripts = []
  let typed = 0
  const h = fixture({ getCount: () => 1, getByIndex: () => selected }, 1000, {
    impressTextEditing: () => true, noteImpressTyping: () => { typed++ },
    impressEditCharFormat: () => ({ fontName: 'EditFont', fontSize: 44, italic: true, alignment: 'center' }),
    releaseImpressRead: ctx => released.push(ctx.selectedShape),
    shapeCharFormat: noText, impressScriptKind: (sh) => { scripts.push(sh); return 'asian' },
    impressShapeDetail: (sh, index, skipText) => { details.push(skipText); return { name: sh.getName(), index: 1, shapeIndex: 0, text: '', left: 1, top: 2 } },
    activeImpressContext: (want, editing) => { contexts.push(editing); return { selectedShape: selected, slideNumber: 3, currentSlideIndex: 2, slideCount: 5,
      shapeCount: 1, selectedShapeIndex: 0, selectedShapeName: 'Selected', notesText: '', masterPages: [], shapes: [] } },
  })
  const r = h.read({ scope: 'selection' })
  assert.equal(r.character.font, 'EditFont'); assert.equal(r.character.sizePt, 44); assert.equal(r.character.italic, true)
  // the script still decides which font the toolbar sets (fontNameAsian / fontNameWestern, EditorToolbar.applyFont)
  assert.equal(r.paragraph.alignment, 'center'); assert.equal(r.character.script, 'asian'); assert.deepEqual(scripts, [selected])
  h.read()
  assert.deepEqual(details, [true, true]); assert.deepEqual(contexts, [true]); assert.equal(typed, 2)
  // a kept reference to the edited shape keeps its stale text cache alive for the export
  assert.deepEqual(released, [selected, selected], 'both reads let go of the shape they read')
})

// The script is read once from the shape's text and every text object it took is let go (F4/F2 of the #2657 review).
const scriptSource = source.slice(source.indexOf('function impressScriptKind('), source.indexOf('// 中文字号名'))
for (const [label, text, want] of [['Chinese', '中文标题', 'asian'], ['Latin', 'Title', 'latin'], ['mixed', '中文 Title', 'mixed']]) {
  test('PPT script while editing: ' + label, () => {
    const released = []
    const xText = { text }, sh = { getText: () => xText }
    const kind = new Function('textEnds', 'engineScriptKind', 'releaseUno', scriptSource + '\nreturn impressScriptKind;')(
      t => ({ text: t.text, partial: false }),
      sel => /[\u4e00-\u9fff]/.test(sel.text) ? (/[A-Za-z]/.test(sel.text) ? 'mixed' : 'asian') : 'latin',
      (...xs) => released.push(...xs))
    assert.equal(kind(sh, null), want)
    assert.deepEqual(released, [xText], 'the XText proxy is let go')
  })
}
