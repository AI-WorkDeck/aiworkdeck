// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2237: the user's Final view hides the changes in the layout and leaves deletions in the model, so undo
// entries keep their positions. The real-engine check is tests/lowa-e2e/final-view-undo.mjs; these pin the route, what
// the host is told, which host commands read the final text, and that accept/reject shows the changes first.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
const source = readFileSync(new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url), 'utf8')
const between = (a, b) => { const i = source.indexOf(a), j = source.indexOf(b, i); assert.ok(i >= 0 && j > i, a); return source.slice(i, j) }
const viewCode = between("const SHOW_TRACKED_CHANGES_URL = ", '// Writer\'s final-text view can lose')
const resetCode = source.match(/^function resetRevisionView\(\).*$/m)[0]
const routing = between('const FINAL_TEXT_ACTIONS = ', 'const FINAL_TEXT_READ_ACTIONS') + between('const FINAL_VIEW_TEXT_ACTIONS = ', 'const AGENT_VIEW_EXEMPT')
const resolution = between('function runRevisionResolution(', '\nfunction execCommand(')
const contextMenu = between('function hostHandlesContextMenu(', '\nfunction installContextMenuInterceptor(')

// model: RedlineDisplayType/margin as applyRevisionView leaves them. shown: the layout's own state (ShowTrackedChanges).
function rig({ mode = 'all', obeys = true, readable = true } = {}) {
  const log = []
  let model = mode, shown = true
  const url = {}
  const dispatch = {
    addStatusListener(l) { if (readable) l.statusChanged({ State: shown }) }, removeStatusListener() { log.push('unlisten') },
  }
  const ctrl = { getFrame: () => ({ queryDispatch: () => dispatch }), getViewCursor: () => ({ getString: () => '甲乙' }) }
  const css = {
    util: { URL: function URL(v) { Object.assign(this, v) }, URLTransformer: { create: () => ({ parseStrict(h) { url.seen = h.val.Complete } }) } },
    frame: { XStatusListener: 'l', DispatchHelper: { create: () => ({ executeDispatch(f, u, t, n, args) { log.push(`${u}=${args[0].Value}`); if (obeys) shown = args[0].Value } }) } },
  }
  const api = new Function('css', 'context', 'ctrl0', 'zetajs', 'mkProp', 'errStr', 'revisionViewState', 'applyRevisionView', 'withViewOnlyChange',
    'invalidateParaIndex', 'xModel', 'REVISION_VIEWS', 'DEFAULT_REVISION_VIEW', 'isWriterDoc', 'isReviewWritable', 'readShowChangesInMargin',
    'readShowChanges', 'hostContextMenu', 'contextMenuInterceptor', 'selectionTouchesDeletion', 'releaseUno',
    `let ctrl = ctrl0, atCursorPending = null;
     ${viewCode}\n${resetCode}\n${routing}\n${resolution}\n${contextMenu}
     return { apply: applyUserRevisionView, state: userRevisionViewState, hidden: layoutHidesChanges, reset: resetRevisionView, wants: wantsFinalText,
       resolve: runRevisionResolution, menu: hostHandlesContextMenu, newController(c) { ctrl = c } }`)(
    css, {}, ctrl, { unoObject: (t, o) => o, fromAny: (v) => v }, (Name, Value) => ({ Name, Value }), String,
    () => ({ mode: model, showChanges: model !== 'final', showChangesInMargin: model === 'margin' }),
    (m) => { log.push(`model:${m}`); model = m; return { mode: m } }, (fn) => fn(), () => {}, { refresh: () => log.push('refresh') },
    ['all', 'balloons', 'margin', 'final'], 'all', () => true, () => true, () => model === 'margin', () => model !== 'final',
    { enabled: true, maxLength: 100 }, { controller: ctrl }, () => true, () => {})
  return { ...api, log, model: () => model, shown: () => shown }
}
const HIDE = '.uno:ShowTrackedChanges=false', SHOW = '.uno:ShowTrackedChanges=true'

test('Final keeps the deletions in the model and hides them in the layout; the host still hears final', () => {
  const r = rig()
  const st = r.apply('final')
  assert.equal(r.model(), 'all', 'the model must never be switched to final for the user: that is what broke undo')
  assert.equal(r.shown(), false)
  assert.deepEqual([st.mode, st.showChanges, st.requested, st.warnings], ['final', false, 'final', undefined])
  assert.equal(r.state().mode, 'final')
  assert.deepEqual(r.log.filter(x => x !== 'unlisten'), ['model:all', HIDE])
})

test('leaving Final shows the changes again, before the model view is set', () => {
  for (const next of ['all', 'margin', 'balloons']) {
    const r = rig(); r.apply('final'); r.log.length = 0
    const st = r.apply(next)
    assert.equal(st.mode, next)
    assert.equal(r.shown(), true, next)
    assert.deepEqual(r.log.filter(x => x !== 'unlisten'), [SHOW, `model:${next}`])
  }
})

test('choosing Final twice, or a view that never hid anything, does not touch the layout switch', () => {
  const r = rig(); r.apply('final'); r.log.length = 0; r.apply('final')
  assert.ok(!r.log.some(x => x.startsWith('.uno')), 'hidden already')
  const s = rig(); s.apply('margin')
  assert.ok(!s.log.some(x => x.startsWith('.uno')))
})

test('an engine that ignores the switch is reported as the view it really shows', () => {
  const r = rig({ obeys: false })
  const st = r.apply('final')
  assert.equal(st.mode, 'all')
  assert.match(st.warnings.join(), /ShowTrackedChanges/)
})

test('when the layout state cannot be read, the requested state is assumed', () => {
  const r = rig({ readable: false })
  assert.equal(r.apply('final').mode, 'final')
  assert.equal(r.apply('all').mode, 'all')
})

test('a new document starts with the changes shown; another controller is never taken for a hidden one', () => {
  const r = rig(); r.apply('final'); r.reset()
  assert.deepEqual([r.state().mode, r.shown()], ['all', true])
  const s = rig(); s.apply('final'); s.newController({})
  assert.equal(s.hidden(), false)
  assert.equal(s.state().mode, 'all')
})

test('in Final, host commands that return or search text read the final text; edits and undo run on the intact model', () => {
  const r = rig()
  const reads = ['get_selection', 'get_document_text', 'find_navigate', 'find_replace', 'find_text_locations', 'select_paragraph', 'bookmark_selection', 'list_comments']
  for (const a of reads) assert.equal(r.wants(a, {}), false, `${a} in All Markup stays as it was`)
  r.apply('final')
  for (const a of reads) assert.equal(r.wants(a, {}), true, `${a} would hand back deleted words`)
  for (const a of ['delete_backward', 'delete_forward', 'delete_selection', 'replace_selection', 'insert_at_cursor', 'insert_paragraph', 'format_selection', 'ui_command', 'undo', 'redo', 'get_ui_state', 'get_cursor_rect', 'list_revisions']) {
    assert.equal(r.wants(a, {}), false, a)
  }
  assert.equal(r.wants('undo', { __agent: true }), true, 'AI commands: unchanged')
  assert.equal(r.wants('get_review_context', {}), true)
})

test('accept and reject in Final run with the changes shown, then Final comes back', () => {
  const r = rig(); r.apply('final'); r.log.length = 0
  const p = {}
  let seen = null
  assert.equal(r.resolve(() => { seen = [r.model(), r.shown()]; return { success: true } }, p, 'resolve_revision').success, true)
  assert.deepEqual(seen, ['all', true])
  assert.equal(p.__revisionViewBefore, 'final', 'a hidden deletion is still refused at the cursor')
  assert.deepEqual([r.state().mode, r.model(), r.shown()], ['final', 'all', false])
  assert.throws(() => r.resolve(() => { throw Error('engine') }, {}, 'resolve_revision'), /engine/)
  assert.equal(r.state().mode, 'final', 'also after a failure')
})

test('the right-click menu over a hidden deletion stays the host menu in Final', () => {
  const r = rig()
  assert.equal(r.menu(), false, 'All Markup: Writer\'s accept/reject menu')
  r.apply('final')
  assert.equal(r.menu(), true)
})
