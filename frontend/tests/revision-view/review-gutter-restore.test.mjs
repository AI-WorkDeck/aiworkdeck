// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Temporary revision-view switches (export, revision resolution, AI final-text
// reads) must restore balloons with exactly the gutter the host chose. The
// worker's real view functions run in a vm realm over a mock Writer view.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'

const source = readFileSync(new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url), 'utf8')
const slice = (from, to) => {
  const start = source.indexOf(from), stop = source.indexOf(to, start)
  assert.ok(start >= 0 && stop > start, 'worker contains ' + from)
  return source.slice(start, stop)
}
const declaration = name => slice('\nfunction ' + name + '(', '\n}\n') + '\n}\n'

function view() {
  const state = { showChanges: true, inMargin: false, width: 0, writes: [], refreshes: 0, bookmarks: ['stays', 'moves'] }
  const realm = vm.createContext({
    xModel: {
      getPropertyValue(name) { assert.equal(name, 'ShowChanges'); return state.showChanges },
      setPropertyValue(name, any) {
        assert.equal(name, 'RedlineDisplayType')
        // As the engine does with bookmarks in a deletion: hiding copies them, and some of the originals go.
        if (state.showChanges && any.val !== 2) state.bookmarks = state.bookmarks.filter(n => !n.startsWith('moves')).concat(state.bookmarks.map(n => n + ' Copy 1'), state.comment ? '__Annotation__12_34_____ Copy 1' : [])
        state.showChanges = any.val === 2
      },
      getBookmarks: () => ({
        getElementNames: () => [...state.bookmarks], hasByName: n => state.bookmarks.includes(n),
        getByName: n => ({ n, setName(to) { state.bookmarks[state.bookmarks.indexOf(n)] = to } }),
      }),
      getText: () => ({ removeTextContent({ n }) { state.bookmarks = state.bookmarks.filter(b => b !== n) } }),
      getUndoManager: () => ({ isLocked: () => false, lock() {}, unlock() {}, getAllUndoActionTitles: () => [], getAllRedoActionTitles: () => [], addUndoManagerListener() {}, removeUndoManagerListener() {} }),
      isSetModifiedEnabled: () => true, disableSetModified() {}, enableSetModified() {},
      refresh() { state.refreshes++ },
      // No pictures and no notes: hiding the changes puts nothing at risk (dev-board#3162, covered by lowa-e2e).
      getDrawPage: () => ({ getCount: () => 0 }), getFootnotes: () => ({ getCount: () => 0 }), getEndnotes: () => ({ getCount: () => 0 }),
    },
    ctrl: {
      getViewSettings: () => ({
        getPropertyValue(name) { assert.equal(name, 'ShowChangesInMargin'); return state.inMargin },
        setPropertyValue(name, value) { state.inMargin = value },
      }),
      getPropertyValue(name) { assert.equal(name, 'AwdReviewSidebarWidth'); return state.width },
      setPropertyValue(name, value) { assert.equal(name, 'AwdReviewSidebarWidth'); state.writes.push(value); state.width = value },
    },
    zetajs: { unoObject: (t, l) => l }, css: { document: {} },
    shortAny: n => ({ val: n }), errStr: String, releaseUno() {}, log() {}, dispatchUno() { throw new Error('toggle not expected') },
    installReviewCommentInterceptor: () => true, supportsReviewGeometry: () => true, invalidateParaIndex() {}, retireParkedParaIndexes() { state.retired = (state.retired || 0) + 1 },
    isWriterDoc: () => true, isReviewWritable: () => true, viewChangeInFlight: 0,
    // These fixtures are all about documents that DO carry tracked changes; the
    // redline-free shortcut (dev-board#725) is covered by lowa-e2e.
    hasAnyRedline: () => true, hasParagraphSpanningDeletion: () => false,
    currentReviewRevision: () => 1, releaseUno() {}, log(line) { throw new Error('unexpected log: ' + line) },
    agentViewPending: null, inUndoStep: (title, fn) => fn(), inlineUndoTitle: String,
    tableFail: message => ({ success: false, message }),
    // dev-board#2305: anchor/selection writes take the intact-model route; these fixtures only read
    AGENT_INTACT_WRITES: new Set(['replace_at_position', 'replace_selection', 'delete_selection']), layoutHidesChanges: () => false,
    FINAL_TEXT_READ_ACTIONS: new Set(['get_document_text']), noteAgentModelRouteWrite() {},
  })
  vm.runInContext(slice('const REVISION_VIEWS = ', '// 批注插入不该被记成修订') + declaration('runRevisionResolution')
    + declaration('runAgentCommandInMarginView') + 'function clearReportedModified() {}\n' + 'const AGENT_VIEW_EXEMPT = {};\n'
    + 'const actions = ({' + slice('  set_revision_view(p) {', '\n  // [spike] Phase B') + '});', realm)
  const run = code => vm.runInContext(code, realm)
  const mode = () => run('revisionViewState().mode')
  // The user picks balloons; the host then releases the empty gutter (only insertions, no comments).
  function releasedBalloons() {
    assert.equal(run("actions.set_revision_view({ mode: 'balloons' })").success, true)
    assert.deepEqual(state.writes, [280], 'a user switch into balloons reserves the default gutter')
    state.width = 0; state.writes.length = 0
    assert.equal(mode(), 'balloons')
  }
  return { state, run, mode, releasedBalloons }
}

test('an export in balloons view keeps a released gutter released', () => {
  const v = view(); v.releasedBalloons()
  let seen
  v.run('withInlineMarkupForExport')(() => { seen = v.mode() })
  assert.equal(seen, 'all', 'the export itself sees inline markup')
  assert.equal(v.mode(), 'balloons')
  assert.deepEqual(v.state.writes, [], 'no gutter write, so no relayout or page jump')
  assert.equal(v.state.width, 0)
})

test('an export keeps a reserved gutter at the width the host chose', () => {
  const v = view(); v.releasedBalloons()
  v.state.width = 320   // host-set width other than the default
  v.run('withInlineMarkupForExport')(() => {})
  assert.deepEqual(v.state.writes, []); assert.equal(v.state.width, 320)
})

test('revision resolution restores balloons without reserving the gutter again', () => {
  const v = view(); v.releasedBalloons()
  v.state.showChanges = false   // markup hidden behind the worker's back (e.g. Writer's own menu)
  let seen
  const result = v.run('runRevisionResolution')(() => { seen = v.state.showChanges; return { success: true } }, {}, 'resolve_revision')
  assert.deepEqual(JSON.parse(JSON.stringify(result)), { success: true })
  assert.equal(seen, true, 'resolution runs with markup shown')
  assert.deepEqual(v.state.writes, []); assert.equal(v.state.width, 0)
})

test('AI final-text reads in all-markup view never touch the gutter', () => {
  const v = view(); v.state.width = 0
  let seen
  v.run('runAgentCommandInMarginView')('get_document_text', () => { seen = v.mode(); return { success: true } })
  // Hiding the revisions gives the reader the same final text as the margin view
  // without writing ShowChangesInMargin — that write is a controller view setting
  // and scrolls the view back to the caret on every read (dev-board#604).
  assert.equal(seen, 'final'); assert.equal(v.mode(), 'all')
  assert.deepEqual(v.state.writes, [])
  assert.equal(v.state.inMargin, false, 'a final-text read never writes the controller view setting')
})

test('an engine that cannot hide revisions still reads final text, through the margin view', () => {
  const v = view(); v.state.width = 0
  v.run('xModel.setPropertyValue = function () {}')   // RedlineDisplayType writes do nothing
  let seen
  v.run('runAgentCommandInMarginView')('get_document_text', () => { seen = v.mode(); return { success: true } })
  assert.equal(seen, 'margin', 'the margin fallback keeps the final-text contract on such engines')
  assert.equal(v.mode(), 'all'); assert.deepEqual(v.state.writes, [])
})

test('choosing balloons again while already in balloons keeps the host gutter', () => {
  const v = view(); v.releasedBalloons()
  assert.equal(v.run("actions.set_revision_view({ mode: 'balloons' })").success, true)
  assert.deepEqual(v.state.writes, []); assert.equal(v.state.width, 0)
  assert.equal(v.run("actions.set_revision_view({ mode: 'all' })").success, true)
  assert.equal(v.run("actions.set_revision_view({ mode: 'balloons' })").success, true)
  assert.deepEqual(v.state.writes, [280], 'a real switch from another mode reserves the default again')
})

// dev-board#2048: a user switch through the final view merges paragraphs whose marks are
// deleted; reusing the parked inline index afterwards read empty text and broke the next export.
test('a user view switch refreshes the layout and drops every parked paragraph index', () => {
  const v = view()
  for (const mode of ['final', 'all']) {
    const before = { refreshes: v.state.refreshes, retired: v.state.retired || 0 }
    assert.equal(v.run(`actions.set_revision_view({ mode: '${mode}' })`).success, true)
    assert.equal(v.state.refreshes, before.refreshes + 1, mode + ': layout refreshed after the switch')
    assert.equal(v.state.retired, before.retired + 1, mode + ': parked indexes retired')
  }
  const reads = { refreshes: v.state.refreshes, retired: v.state.retired }
  assert.equal(v.run('actions.set_revision_view({})').mode, 'all')
  assert.deepEqual({ refreshes: v.state.refreshes, retired: v.state.retired }, reads, 'a state read changes nothing')
})

test('bookmarks the engine copies each time it hides revisions keep their number and names', () => {
  const v = view()
  for (let i = 0; i < 5; i++) {
    assert.equal(v.run('applyShowChanges(false)'), null)
    assert.equal(v.run('applyShowChanges(true)'), null)
    assert.deepEqual([...v.state.bookmarks].sort(), ['moves', 'stays'])
  }
})

test('the copy the engine makes of the range of a comment goes', () => {
  const v = view()
  v.state.comment = true
  for (let i = 0; i < 5; i++) {
    assert.equal(v.run('applyShowChanges(false)'), null)
    assert.equal(v.run('applyShowChanges(true)'), null)
    assert.deepEqual([...v.state.bookmarks].sort(), ['moves', 'stays'])
  }
})

test('revisions still hide when the bookmarks cannot be read', () => {
  const v = view()
  // The product logs the unreadable bookmarks on purpose; the shared stub throws on any log.
  v.run("globalThis.__logged = []; log = function (line) { __logged.push(String(line)) }")
  v.run("xModel.getBookmarks = function () { throw new Error('no bookmarks') }")
  assert.equal(v.run('applyShowChanges(false)'), null)
  assert.equal(v.state.showChanges, false)
  assert.ok(v.run('__logged.length') >= 1, 'the unreadable bookmarks are logged')
})
