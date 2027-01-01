// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2209: in Final view with changes tracked, the engine refuses a Backspace/Delete before a hidden deleted
// paragraph mark in the same paragraph. Such a key is detected from the text portions after the character and runs
// in the inline view on exactly the character Final view showed; the view always comes back. The real-engine check is
// tests/lowa-e2e/final-view-joined-delete.mjs; these fakes pin the decision, the selection and the handle releases.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
const source = readFileSync(new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url), 'utf8')
const helpers = source.slice(source.indexOf('function inParagraphDelete('), source.indexOf('let textOnlyEdits = 0;'))

const T = (s) => ({ type: 'Text', s })
// paras: paragraphs in the redline's hidden text (2 = it holds a paragraph mark); null = no hidden text; 'throw'
const DEL = (id, start, paras = 2) => ({ type: 'Redline', rtype: 'Delete', id, start, paras })
const INS = (id, start) => ({ type: 'Redline', rtype: 'Insert', id, start })
// The paragraph a Final-view key sees, from the target character to the model paragraph end:
// '...甲乙' + hidden deleted mark + '丙...' (one model paragraph in Final view, P4 text continues after the mark).
const JOINED = [T('甲乙'), DEL('7', true), T('丙丁')]

// view: 'final' | 'margin' | 'balloons' | 'all'. edge: caret at the paragraph edge the key would cross. widened: the text the
// inline view puts around the selected character ('' = none; 'head'/'tail' = where the character ends up).
function rig({
  writer = true, recording = true, view = 'final', collapsed = true, cell = false, edge = false, moves = true,
  ch = '乙', portions = JOINED, startPara = null, filler = 0, foreign = false, rangeText = null, dispatchThrows = false, leaveSelected = true,
  story = 'body', deletions = true,
} = {}) {
  const made = [], released = [], log = []
  // every range answers getText() with the body, as xModel.getText() does (the gate reads the range's own text, db#2259)
  const own = (o) => { made.push(o); if (o && typeof o === 'object' && !o.getText && o !== body) o.getText = () => own(body); return o }
  const enumOf = (items) => own({ i: 0, hasMoreElements() { return this.i < items.length }, nextElement() { return items[this.i++] } })
  // lazy: an element counts as made only once the code under test asks for it (early returns must not look like leaks)
  const lazyEnumOf = (items, make) => own({ i: 0, hasMoreElements() { return this.i < items.length }, nextElement() { return make(items[this.i++]) } })
  let current = view
  const vc = {
    collapsed,
    isCollapsed() { return this.collapsed },
    // story 'cell': the selection is inside one table cell (its own text works, the document body does not take it);
    // 'cells': it spans table cells (the controller's selection is the engine's table cursor)
    getPropertyValue: (n) => (n === 'Cell' && (cell || story !== 'body') ? {} : null),
    getText: () => own(body),
    gotoRange(r, expand) { log.push(`goto:${r.at}:${expand}`); if (expand) this.collapsed = false },
    collapseToEnd() { log.push('collapseToEnd'); this.collapsed = true },
    collapseToStart() { log.push('collapseToStart'); this.collapsed = true },
  }
  // the selected character, as the inline view reads it back (rangeText: the switch widened it)
  const charCursor = (str) => own({
    kind: 'char', getString: () => (current === 'all' && rangeText != null ? rangeText : str),
    getStart: () => own({ kind: 'start', at: 's' }), getEnd: () => own({ kind: 'end', at: 'e' }),
  })
  const body = ({
    getStart: () => own({ kind: 'bodyStart' }),
    compareRegionStarts: () => { if (foreign) throw Error('IllegalArgumentException'); return 0 },
    createTextCursorByRange(r) {
      if (foreign) throw Error('IllegalArgumentException')
      if (r === vc) {
        let str = ''
        return own({
          isStartOfParagraph: () => edge, isEndOfParagraph: () => edge,
          goLeft: () => { if (moves) str = ch; return moves }, goRight: () => { if (moves) str = ch; return moves },
          getString: () => (current === 'all' && rangeText != null ? rangeText : str),
          getStart: () => own({ kind: 'start', at: 's' }), getEnd: () => own({ kind: 'end', at: 'e' }),
        })
      }
      if (r.kind === 'start' && current !== 'all') {
        // startPara: the selection starts in an earlier paragraph; the joined one is read only when the cursor reaches
        // the selection end (gotoRange)
        let reached = !startPara
        const paraOf = (items) => own({ supportsService: () => true, createEnumeration: () => lazyEnumOf(items, (p) => own({
          getString: () => p.s || '',
          getPropertyValue: (n) => {
            if (n !== 'RedlineText') return ({ TextPortionType: p.type, RedlineType: p.rtype, RedlineIdentifier: p.id, IsStart: p.start })[n]
            if (p.paras === 'throw') throw Error('UnknownPropertyException')
            return p.paras == null ? null : own({ createEnumeration: () => enumOf(Array.from({ length: p.paras }, () => own({}))) })
          },
        })) })
        return own({ gotoEndOfParagraph() {}, gotoRange() { reached = true },
          createEnumeration: () => lazyEnumOf([...(startPara ? [startPara] : []),
            ...Array.from({ length: filler }, () => [T('x')]), ...(reached ? [portions] : [])], paraOf) })
      }
      if (r.kind === 'start') return own({ goRight() {}, getString: () => rangeText[0], getStart: () => own({ at: 'hs' }), getEnd: () => own({ at: 'he' }) })
      if (r.kind === 'end') return own({ goLeft() {}, getString: () => rangeText.at(-1), getStart: () => own({ at: 'ts' }), getEnd: () => own({ at: 'te' }) })
      return own({ getString: () => r.getString(), getStart: () => own({ at: 'cs' }), getEnd: () => own({ at: 'ce' }) })
    },
  })
  const um = { enterUndoContext: () => log.push('undo{'), leaveUndoContext: () => log.push('}undo') }
  const outside = { getStart: () => own({}), compareRegionStarts() { throw Error('IllegalArgumentException') }, createTextCursorByRange() { throw Error('IllegalArgumentException') } }
  // deletions: the document holds a tracked deletion (false = a clean document: only an insertion)
  const redlines = { createEnumeration: () => enumOf([own({ getPropertyValue: (n) => (n === 'RedlineType' ? (deletions ? 'Delete' : 'Insert') : null) })]) }
  const xModel = { getText: () => own(story === 'cell' ? outside : body), getRedlines: () => redlines, refresh: () => log.push('refresh'), getUndoManager: () => um }
  const paraIndex = { model: null, ranges: null, total: 0, viewMode: view }
  const fns = new Function('isWriterDoc', 'ctrl', 'xModel', 'releaseUno', 'paraIndex', 'retireRanges', 'spanningDeletionCache',
    'recordChangesOn', 'readShowChanges', 'readShowChangesInMargin', 'withViewOnlyChange', 'applyRevisionView',
    'revisionViewState', 'layoutHidesChanges', 'shownString',
    `let textOnlyEditDepth = 0, textOnlyEdits = 0, reviewRevision = 3;
     ${helpers}
     return { charBeforeHiddenMark, selectionBeforeHiddenMark, acrossHiddenMark, oneCharAtEdge, deleteInline, deleteKey,
       depth: () => textOnlyEditDepth }`)(
    () => writer, { getViewCursor: () => vc, getSelection: () => own({ getImplementationName: () => (story === 'cells' ? 'SwXTextTableCursor' : 'SwXTextRanges') }) }, xModel, (...o) => released.push(...o.filter(Boolean)), paraIndex, () => {},
    { model: null }, () => recording, () => current === 'all', () => current === 'margin' || current === 'balloons',
    (fn) => { log.push('viewOnly{'); try { fn() } finally { log.push('}') } },
    (mode) => { log.push(`view:${mode}`); current = mode }, () => ({ mode: current }), () => false, String)
  const dispatch = () => {
    log.push(`dispatch@${current}:${vc.collapsed ? 'caret' : 'sel'}:depth${fns.depth()}`)
    if (dispatchThrows) throw Error('engine')
    if (!leaveSelected) vc.collapsed = true
  }
  const leaked = () => made.filter((o) => !released.includes(o))
  return { ...fns, vc, log, made, released, leaked, dispatch, view: () => current, charCursor }
}

test('Backspace and Delete before a hidden deleted mark in Final view run on the shown character in the inline view', () => {
  for (const forward of [false, true]) {
    const r = rig()
    r.deleteKey(forward, r.dispatch)
    assert.deepEqual(r.log, [
      'viewOnly{', 'view:all', 'refresh', '}',
      'goto:cs:false', 'goto:ce:true', 'undo{', 'dispatch@all:sel:depth1', '}undo',
      forward ? 'collapseToEnd' : 'collapseToStart',
      'viewOnly{', 'view:final', 'refresh', '}',
    ], `forward=${forward}`)
    assert.equal(r.view(), 'final', 'Final view comes back')
    assert.deepEqual(r.leaked(), [], 'every engine handle released, the target range included')
  }
})

test('the check finds a Delete redline that starts after the character and runs past the paragraph end', () => {
  const at = (portions) => { const r = rig({ portions }); const t = r.charBeforeHiddenMark(false); const out = t && t.ch; if (t) r.released.push(t.range); return { out, leaked: r.leaked().length } }
  assert.deepEqual(at(JOINED), { out: '乙', leaked: 0 })
  assert.deepEqual(at([T('乙'), DEL('7', true)]), { out: '乙', leaked: 0 }, 'mark right at the paragraph end')
  assert.deepEqual(at([T('乙'), DEL('7', true), T('x'), DEL('7', false)]), { out: null, leaked: 0 }, 'a hidden deleted word: the engine takes the key')
  assert.deepEqual(at([DEL('7', true), T('乙')]), { out: null, leaked: 0 }, 'a deletion that starts before any text is not after the character')
  assert.deepEqual(at([T('乙'), INS('8', true)]), { out: null, leaked: 0 }, 'an insertion is not a hidden mark')
  assert.deepEqual(at([T('乙丙')]), { out: null, leaked: 0 }, 'no redline')
  assert.deepEqual(at([T('乙'), DEL('5', true), DEL('5', false), DEL('6', true)]), { out: '乙', leaked: 0 }, 'closed one, open one')
  // real engine (probe 2026-12-10): Final view drops the end of a deletion that stops at the paragraph end
  assert.deepEqual(at([T('乙'), DEL('9', true, 1)]), { out: null, leaked: 0 }, 'earlier Backspaces at a paragraph end: no mark')
  assert.deepEqual(at([T('乙'), DEL('9', true, 1), T('x'), DEL('7', true)]), { out: '乙', leaked: 0 }, 'trailing deletion is not it, the mark is')
  assert.deepEqual(at([T('乙'), DEL('7', true, null)]), { out: '乙', leaked: 0 }, 'no hidden text to read: detour (same result)')
  assert.deepEqual(at([T('乙'), DEL('7', true, 'throw')]), { out: '乙', leaked: 0 }, 'unreadable: detour (same result)')
})

test('everything else leaves the key to the engine untouched', () => {
  const cases = {
    'not Writer': { writer: false }, 'changes not tracked': { recording: false }, 'inline view': { view: 'all' },
    'Margin view (the whole command runs outside it, recordInline)': { view: 'margin' }, 'table cell': { cell: true },
    'paragraph join at the edge': { edge: true }, 'nothing to move over': { moves: false }, 'surrogate pair/field': { ch: '𠀀' },
    'another story': { foreign: true },
  }
  for (const [name, opts] of Object.entries(cases)) {
    for (const forward of [false, true]) {
      const r = rig(opts)
      assert.equal(r.charBeforeHiddenMark(forward), null, name)
      assert.deepEqual(r.leaked(), [], `${name}: handles released`)
      const k = rig(opts)
      k.deleteKey(forward, k.dispatch)
      assert.ok(!k.log.some((l) => l.startsWith('view:')), `${name}: no view switch`)
      assert.ok(k.log.at(-1).startsWith('dispatch@'), `${name}: the key still goes to the engine`)
    }
  }
})

test('the inline view widening the selection: take the shown character from the matching edge, else do nothing', () => {
  const pick = (rangeText) => {
    const r = rig({ rangeText })
    const range = r.charCursor('乙')
    r.deleteInline({ range, ch: '乙', forward: false }, () => r.log.push('fn'))
    r.released.push(range)
    return { gotos: r.log.filter((l) => l.startsWith('goto')), ran: r.log.includes('fn'), back: r.view(), leaked: r.leaked().length }
  }
  assert.deepEqual(pick('乙'), { gotos: ['goto:cs:false', 'goto:ce:true'], ran: true, back: 'final', leaked: 0 })
  assert.deepEqual(pick('乙X'), { gotos: ['goto:hs:false', 'goto:he:true'], ran: true, back: 'final', leaked: 0 }, 'deleted text after it')
  assert.deepEqual(pick('X乙'), { gotos: ['goto:ts:false', 'goto:te:true'], ran: true, back: 'final', leaked: 0 }, 'deleted text before it')
  assert.deepEqual(pick('XY'), { gotos: [], ran: false, back: 'final', leaked: 0 }, 'never delete text the lawyer did not see')
})

test('Final view comes back when the engine throws, and the selection is collapsed only when left selected', () => {
  const r = rig({ dispatchThrows: true })
  assert.throws(() => r.deleteKey(false, r.dispatch), /engine/)
  assert.equal(r.view(), 'final'); assert.deepEqual(r.leaked(), [])
  assert.equal(r.depth(), 0, 'the text-only mark is unwound')
  const plain = rig({ leaveSelected: false })
  plain.deleteKey(true, plain.dispatch)
  assert.ok(!plain.log.some((l) => l.startsWith('collapse')), 'an untracked-style delete already left a caret')
})

test('the check reads the paragraph portions only, never the document redlines (dev-board#2166 cost)', () => {
  const fn = source.slice(source.indexOf('function charBeforeHiddenMark('), source.indexOf('function oneCharAtEdge('))
  assert.doesNotMatch(fn, /getRedlines|hasParagraphSpanningDeletion/)
  assert.equal(fn.match(/getPropertyValue\('RedlineText'\)/g).length, 1, 'one hidden-text read (hiddenTextHoldsBreak)')
})

// dev-board#2234 (QA R5): a selection reaching a hidden deleted mark. Final view struck only the part after the mark.
// It detours to the inline view and deletes the whole selected range as one undo entry. Margin/balloons never edit in
// place with changes recorded: the whole command runs outside them (recordInline, dev-board#2212).
test('a selection across a hidden deleted mark: Final view detours inline, the caret at the selection start', () => {
  for (const forward of [false, true]) {
    const r = rig({ collapsed: false })
    r.deleteKey(forward, r.dispatch)
    assert.deepEqual(r.log, [
      'viewOnly{', 'view:all', 'refresh', '}',
      'goto:cs:false', 'goto:ce:true', 'undo{', 'dispatch@all:sel:depth0', '}undo',
      'collapseToStart',
      'viewOnly{', 'view:final', 'refresh', '}',
    ], `forward=${forward}`)
    assert.equal(r.view(), 'final'); assert.deepEqual(r.leaked(), [])
  }
})

test('a selection from an earlier paragraph across the hidden mark detours too', () => {
  const r = rig({ collapsed: false, startPara: [T('甲乙')] })
  const t = r.selectionBeforeHiddenMark(false)
  assert.ok(t, 'the paragraphs up to the selection end are read'); r.released.push(t.range)
  assert.deepEqual(r.leaked(), [])
})

test('a selection that starts right at the hidden mark (Shift+Right from the join) detours; a hidden word does not (db#2244)', () => {
  const at = (portions) => { const r = rig({ collapsed: false, portions }); const t = r.selectionBeforeHiddenMark(false); if (t) r.released.push(t.range); assert.deepEqual(r.leaked(), []); return !!t }
  assert.equal(at([DEL('7', true), T('第四段')]), true, 'mark deletion at the selection start')
  assert.equal(at([DEL('7', true, 1), DEL('7', false), T('第四段')]), false, 'a hidden deleted word does not (the engine keeps it there)')
  assert.equal(at([T('甲'), DEL('7', true), T('x'), DEL('7', false)]), true, 'a closed deletion whose hidden text holds a break')
})

// The scan cap (E, round 2): past SELECTION_SCAN_PARAS the selection detours without being read on (inline is safe there).
test('the scan cap: Final detours past 40 paragraphs', () => {
  const cap = Number(source.match(/SELECTION_SCAN_PARAS = (\d+)/)[1])
  const f = rig({ view: 'final', collapsed: false, startPara: [T('甲')], filler: cap + 5, portions: [T('乙丙')] })
  const t = f.selectionBeforeHiddenMark(false)
  assert.ok(t, 'Final, over the cap: detour'); f.released.push(t.range); assert.deepEqual(f.leaked(), [])
  const s = rig({ view: 'final', collapsed: false, startPara: [T('甲')], filler: 3, portions: [T('乙丙')] })
  assert.equal(s.selectionBeforeHiddenMark(false), null, 'Final, under the cap, no mark: engine'); assert.deepEqual(s.leaked(), [])
})

test('a selection with no hidden mark after its start, or outside tracked hidden views, goes to the engine untouched', () => {
  const cases = {
    'no redline': { portions: [T('乙丙')] }, 'hidden deleted word only': { portions: [T('乙'), DEL('7', true, 1), T('x'), DEL('7', false)] },
    'changes not tracked': { recording: false }, 'inline view': { view: 'all' }, 'table cell': { cell: true },
    'not Writer': { writer: false }, 'another story': { foreign: true },
  }
  for (const [name, opts] of Object.entries(cases)) {
    const r = rig({ ...opts, collapsed: false })
    assert.equal(r.selectionBeforeHiddenMark(false), null, name)
    assert.deepEqual(r.leaked(), [], `${name}: handles released`)
    const k = rig({ ...opts, collapsed: false })
    k.deleteKey(false, k.dispatch)
    assert.ok(!k.log.some((l) => l.startsWith('view:')), `${name}: no view switch`)
  }
})

test('typing over, paste/replace and the tool delete share the detour and keep their result', () => {
  const r = rig({ collapsed: false })
  const out = r.acrossHiddenMark(() => { r.log.push('edit@' + r.view()); return { success: true, inserted: 'X' } }, '输入')
  assert.deepEqual(out, { success: true, inserted: 'X' })
  assert.ok(r.log.includes('edit@all'), 'the edit runs in the inline view')
  assert.equal(r.view(), 'final'); assert.deepEqual(r.leaked(), [])
  const plain = rig({ collapsed: false, portions: [T('乙丙')] })
  assert.deepEqual(plain.acrossHiddenMark(() => { plain.log.push('edit@' + plain.view()); return 7 }), 7)
  assert.deepEqual(plain.log, ['edit@final'], 'no mark, no detour')
  const t = rig({ collapsed: false })
  assert.throws(() => t.acrossHiddenMark(() => { throw Error('engine') }), /engine/)
  assert.equal(t.view(), 'final', 'the view comes back when the edit throws'); assert.ok(t.log.includes('}undo'), 'undo context closed')
  assert.deepEqual(t.leaked(), [])
})

test('every selection edit route goes through acrossHiddenMark', () => {
  const body = (name) => source.slice(source.indexOf(name), source.indexOf('\n  },\n', source.indexOf(name)))
  assert.match(source.slice(source.indexOf('function typeOverSelection('), source.indexOf('function atHyperlinkEnd(')), /return acrossHiddenMark\(function/)
  assert.match(body('  replace_selection(p) {'), /return acrossHiddenMark\(function/)
  assert.match(body('  delete_selection() {'), /const r = acrossHiddenMark\(function \(\) \{\n      const c = cellTextSelection\(vc\);\n      \/\/ dev-board#2305: [^\n]*\n      try \{ if \(!\(layoutHidesChanges\(\) && deleteShownOnly\(c \|\| vc\)\)\) \(c \|\| vc\)\.setString\(''\); \} finally \{ releaseUno\(c\); \}\n    \}, '删除', true\);\n    if \(r && r\.success === false\) return r;/)
  assert.match(source.slice(source.indexOf('function deleteKey('), source.indexOf('function finalViewTracked(')), /isCollapsed\(\)\) return acrossHiddenMark\(function \(\) \{ textOnlyIf\(inPara, dispatch\); \}, '删除', anyStory\)/)
})

// dev-board#2259: the selection gate reads the selection's own text, so a selection inside one table cell (or a
// header/footer, footnote, frame) is gated like body text for paste/replace, cut and the AI tools. Keys and typing
// over a selection keep the old reach (body text outside tables) in this cut.
test('a selection inside one table cell: paste/replace, cut and the AI tools take the detour in the cell; keys do not (db#2259)', () => {
  const cell = { collapsed: false, story: 'cell' }
  const r = rig(cell)
  assert.deepEqual(r.acrossHiddenMark(() => { r.log.push('edit@' + r.view()); return { success: true } }, '替换', true), { success: true })
  assert.ok(r.log.includes('view:all') && r.log.includes('edit@all'), 'the edit runs in the inline view')
  assert.equal(r.view(), 'final'); assert.deepEqual(r.leaked(), [])
  const cut = rig(cell)
  cut.deleteKey(false, cut.dispatch, true)
  assert.ok(cut.log.includes('view:all'), 'a cut is gated in the cell')
  assert.deepEqual(cut.leaked(), [])
  const key = rig(cell)
  key.deleteKey(false, key.dispatch)
  assert.deepEqual(key.log, ['dispatch@final:sel:depth0'], 'a key in a cell is left to the engine')
  const typed = rig(cell)
  assert.equal(typed.acrossHiddenMark(() => 'typed', '输入'), 'typed')
  assert.deepEqual(typed.log, [], 'typing over a cell selection is left as it was')
})

test('a selection across table cells: selection edits are refused and change nothing; keys and unhidden views go on (db#2259)', () => {
  for (const view of ['final']) {   // Margin/balloons: recordInline
    const r = rig({ view, collapsed: false, story: 'cells' })
    let ran = false
    const out = r.acrossHiddenMark(() => { ran = true }, '替换', true)
    assert.equal(out.success, false, view); assert.match(out.message, /table cells/)
    assert.equal(ran, false); assert.deepEqual(r.log, [], `${view}: nothing written, no view switch`)
    assert.deepEqual(r.leaked(), [])
    const cut = rig({ view, collapsed: false, story: 'cells' })
    assert.equal(cut.deleteKey(false, cut.dispatch, true).success, false, `${view}: a cut is refused`)
    assert.deepEqual(cut.log, [])
    const key = rig({ view, collapsed: false, story: 'cells' })
    key.deleteKey(false, key.dispatch)
    assert.deepEqual(key.log, [`dispatch@${view}:sel:depth0`], `${view}: a key goes to the engine`)
  }
  const shown = rig({ view: 'all', collapsed: false, story: 'cells' })
  assert.equal(shown.acrossHiddenMark(() => 'ok', '替换', true), 'ok', 'All Markup: deletions are shown, the engine keeps them')
})

test('a selection across cells of a document without tracked deletions is edited as before (E review of #2299)', () => {
  for (const view of ['final', 'margin', 'balloons']) {
    const r = rig({ view, collapsed: false, story: 'cells', deletions: false })
    assert.equal(r.acrossHiddenMark(() => 'ok', '替换', true), 'ok', `${view}: not refused`)
    assert.deepEqual(r.log, [], `${view}: no detour`)
    assert.deepEqual(r.leaked(), [], `${view}: every handle released`)
    const cut = rig({ view, collapsed: false, story: 'cells', deletions: false })
    assert.notEqual(cut.deleteKey(false, cut.dispatch, true)?.success, false, `${view}: a cut goes on`)
    assert.deepEqual(cut.log, [`dispatch@${view}:sel:depth0`])
  }
})
