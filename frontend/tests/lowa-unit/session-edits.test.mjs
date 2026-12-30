// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2775 / #2931: what the session says it edited, sent with each save. A footnote the user inserted is
// declared; resolving one change exempts only its paragraphs (not the whole document); undo takes an exemption back.
import test from 'node:test'
import assert from 'node:assert/strict'
import vm from 'node:vm'
import { readFileSync } from 'node:fs'
const file = process.env.SESSION_EDITS_WORKER || new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url)
const source = readFileSync(file, 'utf8')
const slice = (from, to) => { const a = source.indexOf(from), b = source.indexOf(to, a); assert.ok(a >= 0 && b > a, from); return source.slice(a, b) }
const helpers = slice('const SESSION_EDIT_CHARS', '// AI commands that may change the document')

function rig() {
  const stack = []   // undo action titles, newest last
  const realm = vm.createContext({
    xModel: { getUndoManager: () => ({ getAllUndoActionTitles: () => stack.slice() }) },
    isWriterDoc: () => true, releaseUno() {}, ctrl: null, setTimeout: () => 1, clearTimeout() {},
    paragraphTextOf: () => '', undoStep: (um, kind, run) => run(),
  })
  vm.runInContext(helpers, realm)
  const fn = (name) => vm.runInContext(name, realm)
  return {
    stack,
    command(action, params, result) { stack.push(action); fn('noteCommandEdits')(action, params || {}, result || { success: true }) },
    payload: () => JSON.parse(JSON.stringify(fn('sessionEditsPayload')())),
    undoOne() { fn('undoStepNoted')(null, 'undo', () => stack.pop()) },
    redoOne(title) { fn('undoStepNoted')(null, 'redo', () => stack.push(title)) },
    resolveOne(paragraphs) { stack.push('accept'); fn('noteResolvedParagraphs')([markOver(paragraphs)]) },
  }
}
// A text cursor over consecutive paragraphs, as markResolution leaves it.
function markOver(paragraphs) {
  let at = 0
  const end = { end: true }
  const cursor = {
    gotoStartOfParagraph() {}, gotoEndOfParagraph() {}, collapseToEnd() {},
    getString: () => paragraphs[at],
    gotoNextParagraph: () => { if (at + 1 >= paragraphs.length) return false; at++; return true },
  }
  const text = { createTextCursorByRange: () => cursor, compareRegionStarts: () => 1 }
  return { getText: () => text, getEnd: () => end, getStart: () => ({}) }
}

test('a footnote the user inserted is declared with the save', () => {
  const r = rig()
  assert.equal(r.payload().notesAdded, false)
  r.command('insert_footnote', { text: '见附件一' })
  assert.equal(r.payload().notesAdded, true)
  const e = rig()
  e.command('insert_endnote', {})
  assert.equal(e.payload().notesAdded, true)
})
test('accepting or rejecting one change does not exempt the whole document', () => {
  for (const action of ['resolve_revision', 'resolve_revisions', 'resolve_revision_at_cursor']) {
    const r = rig()
    r.command(action, { index: 0, accept: true })
    assert.equal(r.payload().revisionsResolved, false, action)
    assert.equal(r.payload().fieldsUpdated, false, action)
  }
})
test('one resolved change exempts the paragraphs it covered', () => {
  const r = rig()
  r.resolveOne(['甲方应于十日内付款。', '乙方收到后开具发票。'])
  assert.deepEqual(r.payload().touched, ['甲方应于十日内付款。', '乙方收到后开具发票。'])
  assert.equal(r.payload().revisionsResolved, false)
})
test('accepting all changes, or a merge, still exempts every changed paragraph and refreshes fields', () => {
  const r = rig()
  r.command('resolve_all_revisions', { accept: true })
  assert.equal(r.payload().revisionsResolved, true)
  assert.equal(r.payload().fieldsUpdated, true)
  const m = rig()
  m.command('merge_take_other', { paraKey: 3 })
  assert.equal(m.payload().revisionsResolved, true)
  assert.equal(m.payload().fieldsUpdated, false)
})
test('header and footer fields refreshed only there', () => {
  const r = rig()
  r.command('edit_header_footer', { kind: 'footer', pageNumberPattern: '{PAGE}' })
  assert.equal(r.payload().fieldsUpdated, false)
  assert.deepEqual(r.payload().fieldsUpdatedIn, ['header', 'footer'])
})
test('undo takes back the exemptions of the step it undid; redo gives them back', () => {
  const r = rig()
  r.command('replace_selection', { text: '已经修改过的段落文字' })
  r.command('resolve_all_revisions', { accept: true })
  r.command('insert_footnote', { text: '脚注内容' })
  r.undoOne()
  assert.equal(r.payload().notesAdded, false)
  assert.equal(r.payload().revisionsResolved, true)
  r.undoOne()
  assert.equal(r.payload().revisionsResolved, false)
  assert.equal(r.payload().fieldsUpdated, false)
  r.undoOne()
  assert.deepEqual(r.payload().touched, [])
  r.redoOne('replace_selection')
  assert.deepEqual(r.payload().touched, ['已经修改过的段落文字'])
  r.redoOne('resolve_all_revisions')
  assert.equal(r.payload().revisionsResolved, true)
  assert.equal(r.payload().notesAdded, false)
})
test('an undone resolution of one change no longer exempts its paragraph', () => {
  const r = rig()
  r.resolveOne(['甲方应于十日内付款。'])
  r.undoOne()
  assert.deepEqual(r.payload().touched, [])
})
test('a new edit after undo ends the redo: the undone exemption does not come back', () => {
  const r = rig()
  r.command('insert_footnote', {})
  r.undoOne()
  r.command('replace_selection', { text: '另外一处新的修改' })
  r.redoOne('insert_footnote')
  assert.equal(r.payload().notesAdded, false)
})
test('the text undo and redo read back is not counted as an edit', () => {
  const r = rig()
  r.command('undo', {}, { success: true, text: '撤销后读回的旧文字内容' })
  r.command('redo', {}, { success: true, paragraphAfterEdit: '重做后读回的段落文字' })
  assert.deepEqual(r.payload().touched, [])
})

// dev-board#2931 (0.99.1): Writer's own menu Cut and Paste (right-click on a long selection, Edit > Cut) record the
// selection before the native command, or a cut across paragraphs with track changes off sends the save to a copy.
function nativeMenuRig(selected) {
  const calls = []
  const delegate = { dispatch(url) { calls.push(url.Complete) }, addStatusListener() {}, removeStatusListener() {} }
  let interceptor = null
  const frame = {
    registerDispatchProviderInterceptor(i) { interceptor = i; i.setSlaveDispatchProvider({ queryDispatch: () => delegate }) },
    releaseDispatchProviderInterceptor() {},
  }
  const cursor = { gotoStartOfParagraph() {}, gotoRange() {}, gotoEndOfParagraph() {}, getString: () => selected }
  const text = { compareRegionStarts: () => 1, createTextCursorByRange: () => cursor }
  const viewCursor = { isCollapsed: () => !selected, getText: () => text, getStart: () => ({}), getEnd: () => ({}) }
  const ctrl = { getFrame: () => frame, getPropertyValue: () => 0, getViewCursor: () => viewCursor }
  const realm = vm.createContext({
    xModel: { getUndoManager: () => ({ getAllUndoActionTitles: () => [] }) },
    isWriterDoc: () => true, releaseUno() {}, ctrl, setTimeout: () => 1, clearTimeout() {},
    paragraphTextOf: () => '', undoStep: (um, kind, run) => run(), docSeq: 1, INFLIGHT: {},
    zetajs: { unoObject: (_i, impl) => impl, fromAny: v => v },
    css: { frame: { XDispatch: 'd', XDispatchProviderInterceptor: 'i', XInterceptorInfo: 'n' } },
    post() {}, log() {}, errStr: e => e.message,
  })
  vm.runInContext(helpers, realm)
  vm.runInContext(slice('// ---- Native comment requests', '// ---- boot:'), realm)
  vm.runInContext('installReviewCommentInterceptor(ctrl)', realm)
  return {
    calls,
    intercepted: () => Array.from(interceptor.getInterceptedURLs()),
    run(command) { interceptor.queryDispatch({ Complete: command }, '', 0).dispatch({ Complete: command }, []) },
    payload: () => JSON.parse(JSON.stringify(vm.runInContext('sessionEditsPayload()', realm))),
  }
}
test("Writer's own Cut and Paste record the paragraphs the selection removes before the native command", () => {
  const selected = '第一条 甲方应于十日内付款。\n第二条 乙方收到后开具发票。\n第三条 本合同自签字之日起生效。'
  for (const command of ['.uno:Cut', '.uno:Paste']) {
    const r = nativeMenuRig(selected)
    assert.ok(r.intercepted().includes(command), command + ' is intercepted')
    r.run(command)
    assert.deepEqual(r.calls, [command], 'the native command still runs, once')
    assert.deepEqual(r.payload().removed, [selected], command)
  }
  const none = nativeMenuRig('')
  none.run('.uno:Paste')
  assert.deepEqual([none.calls, none.payload().removed], [['.uno:Paste'], []], 'paste at a caret removes nothing')
})
