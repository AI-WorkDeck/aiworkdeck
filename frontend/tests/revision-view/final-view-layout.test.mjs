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
const resetCode = source.match(/^function resetRevisionView\(\) \{[\s\S]*?^\}/m)[0]
const edits = between('function shownText(', '// ---- 最小修订比对')
const minimal = source.match(/^const MINIMAL_EDITS_MAX_D = .*$/m)[0] + '\n' + between('function myersEdits(', '// —— 最小修订比对')
const symbols = between('const SYMBOL_FONT = ', 'function setCellText(')
const routing = between('const FINAL_TEXT_ACTIONS = ', 'const FINAL_TEXT_READ_ACTIONS') + between('const FINAL_VIEW_TEXT_ACTIONS = ', 'const AGENT_VIEW_EXEMPT')
const resolution = between('function runRevisionResolution(', '\nfunction execCommand(')
const contextMenu = between('function hostHandlesContextMenu(', '\nfunction installContextMenuInterceptor(')

// model: RedlineDisplayType/margin as applyRevisionView leaves them. shown: the layout's own state (ShowTrackedChanges).
function rig({ mode = 'all', obeys = true, readable = true, layout = true } = {}) {
  const log = []
  let model = mode, shown = layout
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
    `let ctrl = ctrl0, atCursorPending = null; const inUndoStep = (title, fn) => fn(), inlineUndoTitle = String;
     ${viewCode}\n${resetCode}\n${routing}\n${resolution}\n${contextMenu}
     function noteMarginEntered() {}
     return { apply: applyUserRevisionView, state: userRevisionViewState, hidden: layoutHidesChanges, reset: resetRevisionView, wants: wantsFinalText,
       resolve: runRevisionResolution, menu: hostHandlesContextMenu, newController(c) { ctrl = c }, switchModel(m) { applyRevisionView(m) } }`)(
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

test('a file that asks for hidden changes opens with them shown', () => {
  const r = rig({ layout: false }); r.reset()
  assert.deepEqual([r.state().mode, r.shown()], ['all', true])
})

test('in Final, host commands that return or search text read the final text; edits and undo run on the intact model', () => {
  const r = rig()
  const reads = ['get_document_text', 'find_navigate', 'find_replace', 'find_text_locations', 'select_paragraph', 'bookmark_selection']
  for (const a of reads) assert.equal(r.wants(a, {}), false, `${a} in All Markup stays as it was`)
  r.apply('final')
  for (const a of reads) assert.equal(r.wants(a, {}), true, `${a} would hand back deleted words`)
  for (const a of ['delete_backward', 'delete_forward', 'delete_selection', 'replace_selection', 'insert_at_cursor', 'insert_paragraph', 'format_selection', 'ui_command', 'undo', 'redo', 'get_ui_state', 'get_selection', 'get_cursor_rect', 'list_revisions', 'list_comments']) {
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

test('accept in Final while an AI batch has the deletions out of the model puts both back', () => {
  const r = rig(); r.apply('final'); r.switchModel('margin')
  let seen = null
  r.resolve(() => { seen = [r.model(), r.shown()]; return { success: true } }, {}, 'resolve_revision')
  assert.deepEqual(seen, ['all', true])
  assert.deepEqual([r.model(), r.shown(), r.hidden()], ['margin', false, true])
})

// A paragraph as a list of [kind, text]. The fake cursor counts like the engine's model: hidden deletions and comment
// anchors (note: one character without text) included; the range reads like the view.
function para(...runs) {
  const model = runs.flatMap(([kind, s]) => (kind === 'note' ? [[kind, '']] : [...s].map((ch) => [kind, ch]))), done = []
  const read = (a, b) => model.slice(a, b).map((x) => x[1]).join('')
  const list = (items) => { let i = 0; return { hasMoreElements: () => i < items.length, nextElement: () => items[i++] } }
  const cursor = (a, b) => ({
    get span() { return [a, b] }, getText: () => text, getString: () => read(a, b), getStart: () => cursor(a, a), getEnd: () => cursor(b, b),
    goRight(n, extend) { if (b + n > model.length) return false; b += n; if (!extend) a = b; return true },
    gotoRange(r, extend) { b = r.span[1]; if (!extend) a = b },
    setString(s) { done.push([read(a, b), s, a]) },
    createEnumeration: () => list([{ supportsService: () => true, createEnumeration: () => list(portions(a, b)) }]),
  })
  const portion = (props, a, b) => Object.assign(cursor(a, b), { getPropertyValue: (n) => props[n] })
  const portions = (from, to) => {
    const out = []; let at = 0
    for (const [kind, s] of runs) {
      const len = kind === 'note' ? 1 : s.length, a = Math.max(from, at), b = Math.min(to, at + len)
      if (kind === 'del' && at >= from && at <= to) out.push(portion({ TextPortionType: 'Redline', RedlineType: 'Delete', IsStart: true }, a, a))
      if (b > a) out.push(portion({ TextPortionType: kind === 'note' ? 'AnnotationEnd' : kind === 'field' ? 'TextField' : 'Text' }, a, b))
      if (kind === 'del' && at + len > from && at + len <= to) out.push(portion({ TextPortionType: 'Redline', RedlineType: 'Delete', IsStart: false }, b, b))
      at += len
    }
    return out
  }
  const text = { createTextCursorByRange: (r) => cursor(...r.span), insertString(c, s) { done.push(['', s, c.span[0]]) } }
  const shown = (hide) => runs.filter((x) => !hide || x[0] !== 'del').map((x) => x[1]).join('')
  return { range: (hide = true) => ({ span: [0, model.length], getText: () => text, getStart: () => cursor(0, 0), getString: () => shown(hide) }), done }
}
const run = (hidden) => new Function('layoutHidesChanges', 'readShowChanges', 'releaseUno', 'log', 'errStr', `${minimal}\n${edits}\n${symbols}\nreturn { applyMinimalRedline, shownText, shownString }`)(() => hidden, () => true, () => {}, () => {}, String)

test('replacing a selection in Final edits the characters shown, not the ones a hidden deletion shifted', () => {
  const p = para(['live', '服'], ['del', '甲'], ['live', '务协议'])
  assert.equal(run(true).applyMinimalRedline(p.range(), '采购协议'), true)
  assert.deepEqual(p.done, [['服甲务', '采购', 0]], 'on master-style counting this was 服甲 and gave 采购务协议')
  const q = para(['live', '甲方'], ['del', '（旧）'], ['live', '应当付款'])
  assert.equal(run(true).applyMinimalRedline(q.range(), '甲方应该付款。'), true)
  assert.deepEqual(q.done, [['', '。', 9], ['当', '该', 6]])
})

// review of #2320: the first characters of 10[0]0 spell 100, so a check on them let the edit count the hidden 0
test('合同价款为10[0]0: 合同价款为108 pasted over the 合同价款为100 shown gives 合同价款为108, not 1080', () => {
  const p = para(['live', '合同价款为10'], ['del', '0'], ['live', '0'])
  assert.equal(run(true).applyMinimalRedline(p.range(), '合同价款为108'), true)
  // numbers are replaced whole (minimalEdits): 100 shown -> 108, over the model's 10[0]0; the engine keeps the hidden 0
  assert.deepEqual(p.done, [['1000', '108', 5]])
  const c = para(['live', '10'], ['del', '0'], ['live', '0'])
  assert.equal(run(true).applyMinimalRedline(c.range(), '1000'), false, 'a cell 10[0]0 showing 100: the number is replaced whole by the caller')
  assert.deepEqual(c.done, [])
})

test('a write that fails half way reports the failure; a piece that cannot be placed writes nothing', () => {
  const p = para(['live', '甲方'], ['del', '旧'], ['live', '应当付款'])
  const range = p.range(), text = range.getText(), make = text.createTextCursorByRange
  let n = 0
  text.createTextCursorByRange = (r) => Object.assign(make(r), { setString() { if (++n === 2) throw Error('engine'); p.done.push('written') } })
  assert.throws(() => run(true).applyMinimalRedline(range, '乙方应该付款'), /written only in part \(1 of 2/)
  const q = para(['live', '见'], ['field', '第3条'], ['live', '约定，甲方'])
  assert.equal(run(true).applyMinimalRedline(q.range(), '见第4条约定，乙方'), false)
  assert.deepEqual(q.done, [], 'the piece right of the field is not written before the one inside it fails')
})

test('a comment anchor in the selection does not shift the edit either, in any view', () => {
  for (const hide of [false, true]) {
    const p = para(['live', '甲方'], ['note'], ['live', '应当付款'])
    assert.equal(run(hide).applyMinimalRedline(p.range(hide), '甲方应该付款'), true)
    assert.deepEqual(p.done, [['当', '该', 4]], `hidden=${hide}`)
  }
})

test('All Markup with a deletion in the selection is edited as before', () => {
  const p = para(['live', '服'], ['del', '甲'], ['live', '务协议'])
  assert.equal(run(false).applyMinimalRedline(p.range(false), '服甲务合同'), true)
  assert.deepEqual(p.done, [['协议', '合同', 3]])
})

test('a change inside a field is not walked: the caller replaces the selection whole', () => {
  const p = para(['live', '见'], ['field', '第3条'], ['del', '旧'], ['live', '约定'])
  assert.equal(run(true).applyMinimalRedline(p.range(), '见第4条约定'), false)
  assert.deepEqual(p.done, [])
})

test('text handed to the host leaves hidden deletions out, also when the range starts inside one', () => {
  const p = para(['live', '甲'], ['del', '乙丙'], ['live', '丁'])
  assert.equal(run(true).shownString(p.range()), '甲丁')
  const inside = { ...p.range(), span: [2, 4] }
  assert.equal(run(true).shownString(inside), '丁')
})

test('the right-click menu over a hidden deletion stays the host menu in Final', () => {
  const r = rig()
  assert.equal(r.menu(), false, 'All Markup: Writer\'s accept/reject menu')
  r.apply('final')
  assert.equal(r.menu(), true)
})
