// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// writeRangeTracked (dev-board#2244, QA AI-3): commands that write over a found range keep other reviewers' hidden
// deletions in Final/margin views by taking the selection-edit detour; everywhere else they write as before.
import test from 'node:test'
import assert from 'node:assert/strict'
import vm from 'node:vm'
import { readFileSync } from 'node:fs'
const source = readFileSync(new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url), 'utf8')
const helpers = source.slice(source.indexOf('function rangeCrossesHiddenDeletion'), source.indexOf('// A failed or missing read counts as a break'))

function rig({ hidden = true, crosses = false, collapsed = false, margin = true, selectable = true } = {}) {
  const log = []
  const vc = { isCollapsed: () => collapsed, setString: (t) => log.push('vc.setString:' + t) }
  // the range's own text (a table cell, header, footnote...) takes it; the document body would not (db#2259)
  const own = { createTextCursorByRange: () => ({ isCollapsed: () => false, getStart: () => 's', getEnd: () => 'e' }) }
  const range = { setString: (t) => log.push('range.setString:' + t), getText: () => own }
  let anyStory = null
  const realm = vm.createContext({
    releaseUno() {}, MARGIN_SCAN_PARAS: 200, SELECTION_SCAN_PARAS: 40,
    hiddenViewTracked: () => hidden, readShowChangesInMargin: () => margin,
    xModel: { getText: () => ({ createTextCursorByRange() { throw Error('IllegalArgumentException') } }) },
    hiddenMarkAfter: (b, s, e, sel, cap) => { log.push(`scan:${sel}:${cap}`); return crosses },
    selectVisibly: () => { log.push('select'); return selectable },
    ctrl: { getViewCursor: () => vc },
    applyMinimalRedline: (r, t) => { log.push((r === vc ? 'vc' : 'range') + '.minimal:' + t); return false },
    insertTextAtCursor: (c, t) => log.push('insert:' + t),
    acrossHiddenMark: (fn, title, deleteOnly, all) => { anyStory = all; log.push(`detour:${title}:${!!deleteOnly}`); return fn(true) },
  })
  vm.runInContext(helpers, realm)
  return { log, anyStory: () => anyStory, write: (t, title) => vm.runInContext('writeRangeTracked', realm)(range, t, title) }
}

test('outside Final/margin views: plain write, no scan, no selection move', () => {
  const r = rig({ hidden: false })
  assert.equal(r.write('新').success, true)
  assert.deepEqual(r.log, ['range.minimal:新', 'range.setString:新'])
})
test('hidden view, range without a hidden deletion: plain write, the view does not move', () => {
  const r = rig({ crosses: false })
  r.write('')
  assert.deepEqual(r.log, ['scan:any:200', 'range.minimal:', 'range.setString:'])
})
test('Final view scans for hidden marks only (same gate as the selection edit)', () => {
  const r = rig({ crosses: false, margin: false })
  r.write('x')
  assert.equal(r.log[0], 'scan:true:40')
})
test('range across a hidden deletion, delete: selected, detoured as a delete-only edit', () => {
  const r = rig({ crosses: true, collapsed: true })
  r.write('')
  assert.deepEqual(r.log, ['scan:any:200', 'select', 'detour:删除:true'])
})
// db#2259: the scan reads the range's own text (the rig's document body refuses it), and the detour takes the
// selection in whatever story it is (a cell, a header) rather than leaving it to the engine.
test('a range in a table cell or another story is scanned in its own text and detoured there', () => {
  const r = rig({ crosses: true, collapsed: true })
  r.write('【改】')
  assert.deepEqual(r.log.slice(0, 3), ['scan:any:200', 'select', 'detour:替换:false'])
  assert.equal(r.anyStory(), true)
})
test('range across a hidden deletion, replace in margin views: pieces deleted, text inserted at the caret', () => {
  const r = rig({ crosses: true, collapsed: true })
  r.write('【改】')
  assert.deepEqual(r.log, ['scan:any:200', 'select', 'detour:替换:false', 'insert:【改】'])
})
test('range across a hidden deletion, inline detour (selection kept): written on the view cursor', () => {
  const r = rig({ crosses: true, collapsed: false })
  r.write('【改】', '采用审校建议')
  assert.deepEqual(r.log, ['scan:any:200', 'select', 'detour:采用审校建议:false', 'vc.minimal:【改】', 'vc.setString:【改】'])
})

test('range across a hidden deletion that cannot be selected: refused, nothing written (no lossy plain write)', () => {
  const r = rig({ crosses: true, selectable: false })
  const out = r.write('')
  assert.equal(out.success, false)
  assert.match(out.message, /nothing was written/)
  assert.deepEqual(r.log, ['scan:any:200', 'select'])
})
test('a refused range write is passed up: replace_nth_match reports it and writes nothing else', () => {
  const start = source.indexOf('\n  replace_nth_match(p) {'), end = source.indexOf('\n  },', start)
  const realm = vm.createContext({
    xModel: { setPropertyValue() {}, createSearchDescriptor: () => ({ setSearchString() {} }), findFirst: () => ({}), findNext: () => null },
    selectVisibly: () => true, writeRangeTracked: () => ({ success: false, message: 'refused' }),
  })
  const m = vm.runInContext('({' + source.slice(start, end) + '\n  }})', realm)
  assert.equal(m.replace_nth_match({ findText: 'x', matchIndex: 0, replaceText: 'y' }).success, false)
})
// Nit (E review): an inline-recorded edit inside a caller's undo group is remembered when the outermost group closes.
// The engine's XUndoManager has no isInContext(), so the stub has only the two methods it really has.
test('inline undo inside an outer undo group is remembered after the group closes, once', () => {
  const helpers2 = source.slice(source.indexOf('let inlineUndoPending = false;'), source.indexOf('function rememberInlineUndo() {'))
  let remembered = 0
  const realm = vm.createContext({ rememberInlineUndo: () => remembered++ })
  vm.runInContext(helpers2, realm)
  const um = { enterUndoContext() {}, leaveUndoContext() {} }
  const run = (code) => vm.runInContext(code, realm)
  realm.um = um
  run("enterUndoGroup(um, 'outer'); enterUndoGroup(um, 'inner'); inlineUndoPending = true")
  run('leaveUndoGroup(um)')   // an inner group closes: the outer one is still open
  assert.equal(remembered, 0)
  run('leaveUndoGroup(um)')   // outermost closes
  assert.equal(remembered, 1)
  run('leaveUndoGroup(um)')
  assert.equal(remembered, 1, 'not again without a new pending edit')
  assert.equal(run('undoGroupDepth'), 0, 'an extra leave does not go negative')
})
test('the gated write decides "inside a caller group" from the depth counter, not isInContext', () => {
  assert.doesNotMatch(source, /\.isInContext\(/)
  for (const name of ['apply_review_edit', 'complete_selection_drag']) assert.match(body(name), /enterUndoGroup\(um, /, name)
  assert.match(source.slice(source.indexOf('function completionEdit('), source.indexOf('function completionEdit(') + 400), /enterUndoGroup\(um, title\)/)
})

// Every worker command that writes over an existing body range goes through writeRangeTracked (or the selection
// gate). A new direct range.setString / applyMinimalRedline in one of these reopens QA's AI-3 loss.
const body = (name) => { const s = Math.max(source.indexOf('\n  ' + name + '('), source.indexOf('\n  async ' + name + '(')); assert.ok(s > 0, name); return source.slice(s, source.indexOf('\n  },', s)) }
test('range-writing commands route through writeRangeTracked', () => {
  for (const name of ['replace_at_position', 'replace_nth_match', 'delete_match', 'delete_text', 'modify_paragraph', 'apply_review_edit', 'complete_selection_drag', 'table_set_cell']) {
    const b = body(name)
    assert.match(b, /writeRangeTracked\(/, name)
    assert.doesNotMatch(b, /\b(hit|range|el|srcCur|checked\.range)\.setString\(/, name + ' writes a range directly')
  }
  assert.match(body('find_replace'), /writeRangeTracked\(hit, replaceText\)/)
  assert.match(body('find_replace'), /!hiddenViewTracked\(\) && replaceAllIsSingleBlock/, 'native replaceAll skipped in hidden views')
  for (const name of ['accept_writing_suggestion', 'insert_completion_content']) assert.match(body(name), /rangeCrossesHiddenDeletion\(vc\)/, name)
  for (const name of ['replace_selection', 'delete_selection']) assert.match(body(name), /acrossHiddenMark\(/, name)
})
test('every caller checks writeRangeTracked\'s result; drag-move stops before inserting', () => {
  for (const name of ['replace_at_position', 'replace_nth_match', 'delete_match', 'delete_text', 'modify_paragraph', 'apply_review_edit',
    'find_replace', 'accept_writing_suggestion', 'insert_completion_content', 'complete_selection_drag']) {
    const b = body(name), calls = b.split('writeRangeTracked(').length - 1, checks = (b.match(/success (===|!==) false/g) || []).length
    assert.ok(calls > 0 && checks >= calls, `${name}: ${calls} call(s), ${checks} result check(s)`)
  }
  const drag = body('complete_selection_drag')
  const check = drag.indexOf("bmFail('source-not-deleted')"), insert = drag.indexOf('vc.gotoRange(dstCur, false)')
  assert.ok(check > 0 && check < insert, 'drag aborts before it inserts at the destination (a move must not become a copy)')
})

// db#2259: a table cell that holds another reviewer's hidden deletion is written through the gate (else the
// character-level redline drops it in margin views: E's probe, 8/8 rows); a cut is a selection edit, a key is not.
test('table_set_cell checks the cell for a hidden deletion first and reports a refusal; a cut passes the cell flag', () => {
  const b = body('table_set_cell')
  assert.match(b, /if \(rangeCrossesHiddenDeletion\(cur\)\) \{\n\s*const w = writeRangeTracked\(cur, text, '写入单元格'\);\n\s*if \(w && w\.success === false\) return Object\.assign\(tableFail\(w\.message\), w\.code \? \{ code: w\.code \} : \{\}\);/)
  assert.ok(b.indexOf('rangeCrossesHiddenDeletion(cur)') < b.indexOf('applyMinimalRedline(cur, text)'), 'the check comes before the plain redline')
  const back = body('delete_backward')
  assert.match(back, /deleteKey\(false, function \(\) \{ dispatchUno\('\.uno:SwBackspace'\); \}, !!p\.clipboard\);\n\s*if \(r && r\.success === false\) return r;/)
  assert.match(body('delete_forward'), /deleteKey\(true, function \(\) \{ dispatchUno\('\.uno:Delete'\); \}\);/, 'a Delete key keeps the old reach')
  assert.match(body('replace_selection'), /'粘贴' : '替换', false, true\);/, 'paste/replace takes the cell gate')
})
test('the host shows a coded refusal in the user\'s language (editor.inputErrors), else the worker message', () => {
  const vue = readFileSync(new URL('../../src/components/LibreOfficeEditor.vue', import.meta.url), 'utf8')
  assert.match(vue, /const key = msg\.code \? 'editor\.inputErrors\.' \+ msg\.code : ''\n\s*this\.inputError = key && this\.\$te\(key\) \? this\.\$t\(key\) : String\(msg\.message \|\| ''\)/)
  assert.match(source, /code: 'EDIT_SPANS_CELLS', message: CELLS_REFUSED/)
  for (const l of ['zh-CN', 'en-US', 'zh-TW', 'ja-JP', 'ar-SA']) {
    const loc = readFileSync(new URL(`../../src/locales/${l}/editor.js`, import.meta.url), 'utf8')
    assert.match(loc, /inputErrors: \{ "EDIT_SPANS_CELLS": "/, l)
  }
})
