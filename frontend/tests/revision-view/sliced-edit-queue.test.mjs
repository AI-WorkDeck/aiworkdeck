// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2212: a long replace gives the event loop back between its batches, with its undo group open. Whatever the
// user does then has to wait for it, or it lands in that group and undoing the replace takes the user's words back too.
// An autosave still goes through, and its bytes hold every tracked change. Everything here enters through execCommand,
// as the host's commands do; the real-engine check is tests/lowa-e2e/sliced-replace-interleave.mjs.
import fs from 'node:fs'
import vm from 'node:vm'
import test from 'node:test'
import assert from 'node:assert/strict'

const source = fs.readFileSync(new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url), 'utf8')
const slice = (from, to) => { const i = source.indexOf(from), j = source.indexOf(to, i); assert.ok(i >= 0 && j > i, from); return source.slice(i, j) }

// A document that is a list of writes, with Writer's undo rules: a write made while a group is open belongs to it, and
// an undo inside an open group is refused.
function rig(view) {
  const state = { mode: view === 'final' ? 'all' : view, hidden: view === 'final', caret: 'home', body: [], undo: [], redo: [], group: null, saved: [], results: {}, listenerOff: 0, locks: 0 }
  const um = {
    enterUndoContext(title) { assert.equal(state.group, null, 'group inside a group'); state.group = { title, writes: [] } },
    leaveUndoContext() { const g = state.group; state.group = null; if (g.writes.length) { state.undo.unshift(g); state.redo = [] } },
    getCurrentUndoActionTitle() { if (!state.undo.length) throw new Error('EmptyUndoStackException'); return state.undo[0].title },
    getCurrentRedoActionTitle() { if (!state.redo.length) throw new Error('EmptyUndoStackException'); return state.redo[0].title },
    getAllUndoActionTitles: () => state.undo.map(g => g.title), getAllRedoActionTitles: () => state.redo.map(g => g.title),
    undo() {
      if (state.group) throw new Error('UndoContextNotClosedException')
      if (!state.undo.length) throw new Error('EmptyUndoStackException')
      const g = state.undo.shift(); state.redo.unshift(g); state.body = state.body.filter(w => !g.writes.includes(w))
    },
  }
  const write = text => {
    const w = { text, at: state.caret }
    state.body.push(w)
    if (state.group) state.group.writes.push(w); else { state.undo.unshift({ title: text, writes: [w] }); state.redo = [] }
    return { success: true }
  }
  const makeModel = () => ({
    getUndoManager: () => um, lockControllers() { state.locks++ }, unlockControllers() { state.locks-- }, refresh() {}, isModified: () => true, setModified() {},
    getPropertyValue: () => true, setPropertyValue() {}, storeToURL() { state.saved.push({ mode: state.mode, body: state.body.map(w => w.text) }) },
  })
  const noop = () => {}
  const text = {
    createTextCursorByRange: () => { const at = state.caret; return { getStart: () => at, getEnd: () => at, isCollapsed: () => true, getText: () => text, at } },
    compareRegionStarts: (a, b) => (a.at === b.at ? 0 : 1), compareRegionEnds: (a, b) => (a.at === b.at ? 0 : 1),
  }
  const ctx = vm.createContext({
    console, setTimeout, clearTimeout, Date, Promise,
    xModel: makeModel(), ctrl: { getSelection: () => ({ supportsService: () => true }), getViewCursor: () => ({ isCollapsed: () => true, getText: () => text, gotoRange(to, expand) { state.caret = to; state.mark = !!expand } }) }, docSeq: 1, editGen: 0, INFLIGHT: {}, CANCELLED: {}, formatReadOnlyModel: null, formatReadOnlyReason: '',
    humanAuthor: 'Editor', exportInFlight: false, saveSeq: 0, statedDocx: null, standInScriptFonts: {}, inputSinceExport: false, inlineReflowOwed: null,
    IMPORT_FILTERS: {}, BINARY_EXPORT_EXTS: {}, css: { io: {} }, zetajs: { unoObject: (t, o) => o }, mkProp: (Name, Value) => ({ Name, Value }),
    officeFileExtension: () => 'docx', drainNativeKeys: () => true, impressSaveStart: noop, impressSaveDone: noop, noteAiAuthor: noop, withoutAiAnchors: fn => fn(),
    repairMoveRangeBookmarks: noop, lastEditedExpectation: () => null,
    isWriterDoc: () => true, isImpressDoc: () => false, isCalcDoc: () => false, isReviewWritable: () => true, hasAnyRedline: () => true, hasParagraphSpanningDeletion: () => false,
    log: noop, errStr: String, tableFail: message => ({ success: false, message }), post: (kind, data) => { if (kind === 'result') state.results[data.reqId] = data.result },
    agentAuthor: () => 'AI', setRedlineAuthor: noop, noteRedlinesMayHaveBeenRemoved: noop, releaseRetiredParaRanges: noop, markSlideWriteModified: noop, bulkFinalTextPlan: () => null, editReceipt: () => ({}), agentMayWrite: () => true, keepsSpanningAnswer: () => false, refusedByLawyer: () => null,
    takingEmptiedSelectionComments: (title, fn) => fn(),
    withViewOnlyChange: fn => fn(), invalidateParaIndex: noop, inUndoStep: (title, fn) => { um.enterUndoContext(title); try { return fn() } finally { um.leaveUndoContext() } },
    readShowChanges: () => state.mode !== 'final', readShowChangesInMargin: () => state.mode === 'margin' || state.mode === 'balloons',
    revisionViewState: () => ({ mode: state.mode }), applyRevisionView: mode => { state.mode = mode; return { mode } }, applyUserRevisionView: mode => { state.hidden = mode === 'final'; state.mode = mode === 'final' ? 'all' : mode },
    layoutHidesChanges: () => state.hidden, setLayoutShowChanges: on => { state.hidden = !on; return null },
    suspendModifyListener() { state.listenerOff++ }, resumeModifyListener() { state.listenerOff-- },
    tableCellSelection: () => false, cellTextSelection: () => null, releaseUno: noop, currentReviewRevision: () => 1, atCursorPending: null, paragraphTextOf: () => '', officeModelFeatures: () => null, zipRewrite: b => b,
    EXEC: {},
  })
  const run = code => vm.runInContext(code, ctx)
  run(slice('const INLINE_UNDO_MARK', '// reserveGutter: only a user switch'))
  run(slice('function withInlineMarkupForExport(', '// 批注插入不该被记成修订'))
  run(slice('const FINAL_TEXT_ACTIONS = ', '\n// Model evidence, read independently of the exported package'))
  run(slice('function execCommand(', '// 在 RecordChanges 开着的情况下跑一条 AI 写命令'))
  run('function runTracked(fn) { return fn() } function withModifySuspended(fn) { return fn() } function resolveRevisionsNoted(fn, p, a) { return runRevisionResolution(fn, p, a) }')
  run(`Object.assign(EXEC, { ${slice('  export_document(p) {', '  // 导出当前文档为 PDF 字节')} })`)
  let finish
  Object.assign(ctx, { unlockModel: noop, lockModel: noop, postProgress: noop, yieldMacrotask: () => new Promise(resolve => { finish = resolve }) })
  run(slice('async function batchBreak(', '\n}\n') + '\n}')
  // the store hands its bytes over as the engine does
  const store = ctx.xModel.storeToURL
  ctx.xModel.storeToURL = (url, props) => { store(); props[0].Value.writeBytes(new Uint8Array([1])) }
  Object.assign(ctx.EXEC, {
    // the per-hit route: its own group, a write in each batch, the event loop free in between
    async find_replace() {
      if (!state.group) { um.enterUndoContext('全部替换'); state.own = true }
      state.caret = 'a hit'; write('r1')
      await ctx.batchBreak({}, 1, 2)
      state.caret = 'a hit'; write('r2')
      if (state.own) { state.own = false; um.leaveUndoContext() }
      state.caret = 'first hit'   // as shipped, the replace ends with its first hit selected
      return { success: true }
    },
    async apply_house_style() { write('f1'); await ctx.batchBreak({}, 1, 2); write('f2'); return { success: true } },
    insert_at_cursor: p => write(p.text), // as the engine: a caret with an empty selection on it counts as one, and that is what Backspace deletes
    delete_backward: () => (state.mark ? { success: true } : write('-back')), format_selection: () => write('bold'),
    ui_command: p => { state.moved = p.name; return { success: true } },
    resolve_revision: () => write('accept'), get_ui_state: () => ({ success: true }), get_doc_kind: () => ({ success: true, settled: true }),
    set_revision_view: p => { ctx.applyUserRevisionView(p.mode); return { success: true } },
    undo() { try { ctx.undoStep(um, 'undo', () => um.undo()) } catch (e) { return { success: false, message: e.message } } return { success: true } },
  })
  let n = 0
  const send = (action, params = {}) => { const id = action + '#' + (++n); ctx.execCommand(id, action, params); return id }
  const settle = async () => { for (let i = 0; i < 5; i++) await new Promise(resolve => setTimeout(resolve, 0)) }
  return { state, send, settle, text: () => state.body.map(w => w.text).join(' '), done: async () => { finish(); await settle() },
    at: () => state.body.map(w => w.at), newDocument() { ctx.xModel = makeModel() }, ctx }
}
const VIEWS = ['balloons', 'margin', 'final', 'all']

for (const view of VIEWS) for (const agent of [false, true]) {
  const who = `${agent ? 'the AI' : 'the user'} replaces all in ${view}`
  const params = agent ? { __agent: true } : {}

  for (const [name, action, p, left] of [
    ['typing', 'insert_at_cursor', { text: 'mine' }, 'mine'], ['Backspace', 'delete_backward', {}, '-back'],
    ['a paste', 'insert_at_cursor', { text: 'pasted', clipboard: true }, 'pasted'], ['formatting', 'format_selection', {}, 'bold'],
    ['accepting one change', 'resolve_revision', { index: 0 }, 'accept'],
  ]) test(`${who}: ${name} in between waits, and survives undoing the replace`, async () => {
    const r = rig(view)
    const long = r.send('find_replace', params), mine = r.send(action, p)
    assert.equal(r.text(), 'r1', 'nothing of the user goes in while the replace is open')
    assert.equal(r.state.results[mine], undefined)
    await r.done()
    assert.equal(r.state.results[long].success, true)
    assert.equal(r.state.results[mine].success, true)
    assert.equal(r.text(), 'r1 r2 ' + left)
    assert.equal(r.at().at(-1), 'home', 'where the user was, not over the first hit')
    assert.equal(r.state.undo.length, 2, 'two undo steps')
    assert.deepEqual(r.state.undo[1].writes.map(w => w.text), ['r1', 'r2'], 'the replace holds its own writes only')
    r.send('undo'); assert.equal(r.text(), 'r1 r2'); r.send('undo'); assert.equal(r.text(), '')
  })

  test(`${who}: undo in between waits and then takes the replace back whole`, async () => {
    const r = rig(view)
    r.send('insert_at_cursor', { text: 'before' })
    r.send('find_replace', params); const undo = r.send('undo')
    assert.equal(r.text(), 'before r1'); assert.equal(r.state.results[undo], undefined)
    await r.done()
    assert.equal(r.state.results[undo].success, true); assert.equal(r.text(), 'before')
  })

  test(`${who}: an autosave in between goes through at once, with every change shown, and the replace goes on as it was`, async () => {
    const r = rig(view)
    r.send('find_replace', params)
    const during = { mode: r.state.mode, hidden: r.state.hidden }
    r.send('insert_at_cursor', { text: 'mine' })
    const save = r.send('export_document', { name: 'a.docx' })
    assert.equal(r.state.results[save]?.success, true, 'not queued')
    assert.deepEqual(r.state.saved, [{ mode: 'all', body: ['r1'] }], 'stored with every deletion in the text')
    assert.deepEqual({ mode: r.state.mode, hidden: r.state.hidden }, during, 'the view the replace works in is back')
    await r.done()
    assert.equal(r.text(), 'r1 r2 mine')
    assert.deepEqual([r.state.mode, r.state.hidden], [view === 'final' ? 'all' : view, view === 'final'])
  })
}

test('what the user does during a long format goes in afterwards, in the order it was done', async () => {
  for (const view of VIEWS) {
    const r = rig(view)
    r.send('apply_house_style')
    r.send('insert_at_cursor', { text: 'one' }); r.send('ui_command', { name: 'line_end' }); r.send('insert_at_cursor', { text: 'two' })
    assert.equal(r.state.moved, undefined, 'the caret does not move ahead of the typing before it')
    await r.done()
    assert.equal(r.text(), 'f1 f2 one two', view); assert.equal(r.state.moved, 'line_end')
  }
})

test('a second long command starts after the first, and later keys wait for both', async () => {
  const r = rig('balloons')
  r.send('find_replace'); r.send('apply_house_style'); r.send('insert_at_cursor', { text: 'mine' })
  await r.done(); assert.equal(r.text(), 'r1 r2 f1')
  r.send('insert_at_cursor', { text: 'later' }); assert.equal(r.text(), 'r1 r2 f1')
  await r.done(); assert.equal(r.text(), 'r1 r2 f1 f2 mine later')
})

test('plain reads answer at once; the question asked before closing waits for the keys queued before it', async () => {
  const r = rig('balloons')
  r.send('find_replace'); r.send('insert_at_cursor', { text: 'mine' })
  const read = r.send('get_ui_state'), closing = r.send('get_doc_kind', { settle: true })
  assert.equal(r.state.results[read].success, true)
  assert.equal(r.state.results[closing], undefined, 'not "settled" while a key is still waiting')
  await r.done(); assert.equal(r.state.results[closing].settled, true); assert.equal(r.text(), 'r1 r2 mine')
})

test('a waiting command is dropped when it was cancelled or another document is open by then', async () => {
  const r = rig('balloons')
  r.send('find_replace'); const cancelled = r.send('insert_at_cursor', { text: 'mine' }); r.ctx.CANCELLED[cancelled] = true
  await r.done(); assert.equal(r.state.results[cancelled].success, false); assert.equal(r.text(), 'r1 r2')
  const s = rig('all')
  s.send('find_replace'); const old = s.send('insert_at_cursor', { text: 'mine' }); s.newDocument()
  await s.done(); assert.equal(s.state.results[old].success, false); assert.ok(!s.text().includes('mine'))
})

test('a long command that fails lets the queue go on', async () => {
  const r = rig('balloons')
  let fail
  r.ctx.EXEC.find_replace = async () => { await new Promise((_, reject) => { fail = reject }) }
  const long = r.send('find_replace'), mine = r.send('insert_at_cursor', { text: 'mine' })
  fail(new Error('engine')); await r.settle()
  assert.equal(r.state.results[long].success, false); assert.equal(r.state.results[mine].success, true)
  assert.equal(r.text(), 'mine'); assert.deepEqual([r.state.mode, r.state.listenerOff, r.state.locks], ['balloons', 0, 0])
})

test('each waiting command runs where the user was when they gave it', async () => {
  for (const view of VIEWS) {
    const r = rig(view)
    r.send('find_replace')
    assert.equal(r.state.caret, 'home', 'the caret is the user\'s again between two batches')
    r.send('insert_at_cursor', { text: 'one' }); r.send('insert_at_cursor', { text: 'two' })
    r.state.caret = 'clicked'; r.send('insert_at_cursor', { text: 'three' })
    await r.done()
    assert.equal(r.text(), 'r1 r2 one two three'); assert.deepEqual(r.at().slice(2), ['home', 'home', 'clicked'], view)
  }
  // the same behind two long commands
  const r = rig('balloons')
  r.send('find_replace'); r.send('find_replace'); r.send('insert_at_cursor', { text: 'mine' })
  await r.done(); await r.done()
  assert.equal(r.text(), 'r1 r2 r1 r2 mine'); assert.equal(r.at().at(-1), 'home')
})

test('two places are the same only in the same table, cell range, picture or text position', () => {
  const start = source.indexOf('function atPlace(held) {')
  let now
  const text = { compareRegionStarts: (a, b) => a.s - b.s, compareRegionEnds: (a, b) => a.e - b.e }
  const at = vm.runInNewContext(source.slice(start, source.indexOf('\n}\n', start) + 2) + '\natPlace', { holdPlace: () => now, releaseUno() {}, releasePlace() {} })
  const table = (name, cells) => ({ table: { getName: () => name }, cells }), picture = name => ({ object: { getName: () => name } }), range = (s, e) => ({ range: { s, e, getText: () => text } })
  const places = [table('T1', 'A1:B2'), table('T2', 'A1:B2'), table('T1', 'A1:B3'), picture('P1'), picture('P2'), range(1, 1), range(1, 2)]
  for (const a of places) for (const b of places) { now = b; assert.equal(at(a), a === b) }
  now = null; assert.equal(at(places[0]), false)
})
