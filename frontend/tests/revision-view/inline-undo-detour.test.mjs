// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// PR#819: margin/balloon views make Writer's undo fragile, so revision resolutions
// taken there run in the inline view and remember their undo entry; undo/redo take
// the same inline detour only while such an entry is on top of the stack.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const source = readFileSync(new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url), 'utf8')
const declaration = name => source.slice(source.indexOf(`function ${name}(`), source.indexOf('\n}', source.indexOf(`function ${name}(`)) + 2)
// sameUndoEntry is a single-line declaration, so the block extractor above would swallow its neighbour.
const oneLiner = name => {
  const line = source.split('\n').find(l => l.startsWith(`function ${name}(`))
  assert.ok(line && line.endsWith('}'), `${name} is no longer a single-line declaration`)
  return line
}

// ---- runRevisionResolution: who remembers the inline undo boundary ---------

const buildResolve = ({ showChanges, inMargin }) => {
  const seen = { modes: [], remembered: 0, refreshes: 0, edits: 0 }
  let mode = 'balloons'
  const resolve = new Function(
    'isWriterDoc', 'readShowChanges', 'readShowChangesInMargin', 'rememberInlineUndo',
    'revisionViewState', 'withViewOnlyChange', 'applyRevisionView', 'xModel', 'isReviewWritable',
    `const layoutHidesChanges = () => false, applyUserRevisionView = null;${declaration('runRevisionResolution')};return runRevisionResolution`)(
    () => true, () => showChanges, () => inMargin, () => { seen.remembered++ },
    () => ({ mode }), fn => fn(), next => { seen.modes.push(next); mode = next },
    { refresh() { seen.refreshes++; if (seen.failRefreshAt === seen.refreshes) throw new Error('refresh failed') } },
    () => true)
  return { resolve, seen, edit: () => { seen.edits++; return { success: true } }, modeNow: () => mode }
}

test('a resolution taken in the balloon view remembers exactly one inline undo boundary', () => {
  const { resolve, seen, edit, modeNow } = buildResolve({ showChanges: true, inMargin: true })
  assert.deepEqual(resolve(edit), { success: true })
  assert.equal(seen.edits, 1)
  assert.equal(seen.remembered, 1, 'the inline undo entry is recorded once, after the edit')
  assert.deepEqual(seen.modes, ['all', 'balloons'], 'resolve inline, then restore the user view')
  assert.equal(modeNow(), 'balloons')
})

test('a failed detour into the inline view remembers nothing and restores the balloon view', () => {
  const { resolve, seen, edit, modeNow } = buildResolve({ showChanges: true, inMargin: true })
  seen.failRefreshAt = 1
  assert.throws(() => resolve(edit), /refresh failed/)
  assert.equal(seen.edits, 0)
  assert.equal(seen.remembered, 0, 'no edit happened, so there is no inline entry to remember')
  assert.deepEqual(seen.modes, ['all', 'balloons'])
  assert.equal(modeNow(), 'balloons')
})

test('a resolution taken in the inline view neither switches views nor remembers an entry', () => {
  const { resolve, seen, edit, modeNow } = buildResolve({ showChanges: true, inMargin: false })
  assert.deepEqual(resolve(edit), { success: true })
  assert.equal(seen.edits, 1)
  assert.equal(seen.remembered, 0, 'inline edits already undo where they were made')
  assert.deepEqual(seen.modes, [], 'the user view is left alone')
  assert.equal(modeNow(), 'balloons')
})

// ---- undoStep: the detour fires only for a remembered margin resolution ----

const RESOLUTION = '接受修订'

// kind: which stack the pending step reads. `remembered` is the entry office_thread
// recorded for that stack; `foreignModel` seeds it against a different document.
const buildUndoStep = ({ kind = 'undo', writer = true, inMargin = true, remembered = null, foreignModel = false } = {}) => {
  const seen = { modes: [], runs: 0, refreshes: 0, runsWithListenerOff: 0 }
  let mode = 'balloons', listenerOff = 0
  const xModel = { refresh() { seen.refreshes++ } }
  // The step's own stack holds the resolution; the opposite stack is empty.
  const titles = { undo: [], redo: [] }
  titles[kind] = [RESOLUTION]
  const um = {
    getAllUndoActionTitles: () => titles.undo.slice(),
    getAllRedoActionTitles: () => titles.redo.slice(),
  }
  const other = kind === 'undo' ? 'redo' : 'undo'
  const run = () => { seen.runs++; if (listenerOff > 0) seen.runsWithListenerOff++; titles[other].unshift(titles[kind].shift()) }
  const entries = { undo: [], redo: [] }
  if (remembered) entries[kind].push({ model: foreignModel ? { refresh() {} } : xModel, ...remembered })
  const step = new Function(
    'isWriterDoc', 'readShowChangesInMargin', 'inlineUndoEntries', 'revisionViewState',
    'withViewOnlyChange', 'applyRevisionView', 'xModel', 'noteRedlinesMayHaveBeenRemoved',
    'suspendModifyListener', 'resumeModifyListener',
    `const linkState = {};${declaration('topUndoEntry')};${oneLiner('sameUndoEntry')};${declaration('pruneInlineUndo')};${declaration('undoStep')};return undoStep`)(
    () => writer, () => inMargin, entries, () => ({ mode }), fn => fn(),
    next => { seen.modes.push(next); mode = next }, xModel, () => {},
    () => { listenerOff++ }, () => { listenerOff-- })
  return { xModel, step: () => step(um, kind, run), seen, entries, modeNow: () => mode }
}

const onTop = { depth: 1, title: RESOLUTION }

test('undo detours through the inline view while the remembered resolution is on top', () => {
  const { xModel, step, seen, entries, modeNow } = buildUndoStep({ remembered: onTop })
  step()
  assert.equal(seen.runs, 1)
  assert.deepEqual(seen.modes, ['all', 'balloons'], 'undo runs in the view that recorded the edit')
  assert.equal(seen.runsWithListenerOff, 1, 'the step runs with the modify listener off (dev-board#2173)')
  assert.equal(modeNow(), 'balloons')
  assert.deepEqual(entries.undo, [], 'the entry left the undo stack')
  assert.deepEqual(entries.redo, [{ model: xModel, depth: 1, title: RESOLUTION }], 'and is now remembered for redo')
})

test('redo takes the same detour and hands the entry back to undo', () => {
  const { xModel, step, seen, entries, modeNow } = buildUndoStep({ kind: 'redo', remembered: onTop })
  step()
  assert.equal(seen.runs, 1)
  assert.deepEqual(seen.modes, ['all', 'balloons'])
  assert.equal(modeNow(), 'balloons')
  assert.deepEqual(entries.redo, [])
  assert.deepEqual(entries.undo, [{ model: xModel, depth: 1, title: RESOLUTION }])
})

test('undo stays put when nothing was recorded in a margin view', () => {
  const { step, seen, modeNow } = buildUndoStep({ remembered: null })
  step()
  assert.equal(seen.runs, 1)
  assert.deepEqual(seen.modes, [], 'a plain edit undoes where it is')
  assert.equal(modeNow(), 'balloons')
  assert.equal(seen.runsWithListenerOff, 1, 'also without the detour (dev-board#2173)')
})

test('undo stays put once the user has typed past the remembered resolution', () => {
  const { step, seen } = buildUndoStep({ remembered: { depth: 3, title: RESOLUTION } })
  step()
  assert.equal(seen.runs, 1)
  assert.deepEqual(seen.modes, [], 'a deeper stack means somebody else is on top')
})

test('undo stays put when the remembered title no longer matches the top of the stack', () => {
  const { step, seen } = buildUndoStep({ remembered: { depth: 1, title: '输入' } })
  step()
  assert.equal(seen.runs, 1)
  assert.deepEqual(seen.modes, [])
})

test('undo stays put when the remembered entry belongs to another document', () => {
  const { step, seen } = buildUndoStep({ remembered: onTop, foreignModel: true })
  step()
  assert.equal(seen.runs, 1)
  assert.deepEqual(seen.modes, [], 'a stale entry from the previous document must not detour')
})

test('undo stays put in the inline view even for a remembered resolution', () => {
  const { step, seen } = buildUndoStep({ inMargin: false, remembered: onTop })
  step()
  assert.equal(seen.runs, 1)
  assert.deepEqual(seen.modes, [], 'the inline view is already the safe one')
})

test('undo never touches views outside Writer', () => {
  const { step, seen } = buildUndoStep({ writer: false, remembered: onTop })
  step()
  assert.equal(seen.runs, 1)
  assert.deepEqual(seen.modes, [])
})

// dev-board#2234: two inline-recorded entries on the stack at once (two detoured selection edits in a row). Undoing the
// lower one in the margin view is the #587 hang, so every remembered entry detours, not just the latest.
test('two remembered entries: both undo and both redo through the inline view', () => {
  const seen = { modes: [] }
  let mode = 'balloons'
  const xModel = { refresh() {} }
  const titles = { undo: ['删除', '输入'], redo: [] }
  const um = { getAllUndoActionTitles: () => titles.undo.slice(), getAllRedoActionTitles: () => titles.redo.slice() }
  const entries = { undo: [{ model: xModel, depth: 1, title: '输入' }, { model: xModel, depth: 2, title: '删除' }], redo: [] }
  const step = new Function(
    'isWriterDoc', 'readShowChangesInMargin', 'inlineUndoEntries', 'revisionViewState',
    'withViewOnlyChange', 'applyRevisionView', 'xModel', 'noteRedlinesMayHaveBeenRemoved',
    'suspendModifyListener', 'resumeModifyListener',
    `const linkState = {};${declaration('topUndoEntry')};${oneLiner('sameUndoEntry')};${declaration('pruneInlineUndo')};${declaration('undoStep')};return undoStep`)(
    () => true, () => true, entries, () => ({ mode }), fn => fn(), next => { seen.modes.push(next); mode = next }, xModel,
    () => {}, () => {}, () => {})
  const run = (kind) => () => { const other = kind === 'undo' ? 'redo' : 'undo'; seen.modes.push('run:' + kind); titles[other].unshift(titles[kind].shift()) }
  step(um, 'undo', run('undo')); step(um, 'undo', run('undo'))
  assert.deepEqual(seen.modes, ['all', 'run:undo', 'balloons', 'all', 'run:undo', 'balloons'], 'both undos run inline')
  assert.deepEqual(entries.undo, []); assert.equal(entries.redo.length, 2)
  seen.modes.length = 0
  step(um, 'redo', run('redo')); step(um, 'redo', run('redo'))
  assert.deepEqual(seen.modes, ['all', 'run:redo', 'balloons', 'all', 'run:redo', 'balloons'], 'both redos run inline')
  assert.equal(entries.undo.length, 2); assert.deepEqual(entries.redo, [])
})

// E review (dev-board#2234 round 2): entries never pruned could outlive their stack (a new edit clears the redo stack)
// and later match a margin-recorded entry at the same depth and title: that would detour it into the #587 hang.
test('a stale redo entry is dropped once the redo stack was cleared, so a later native redo stays put', () => {
  const { xModel, step, seen, entries } = buildUndoStep({ remembered: null })
  entries.redo.push({ model: xModel, depth: 1, title: RESOLUTION })   // left from before a new edit cleared redo
  step()   // native undo of the margin-recorded entry: it moves to redo at depth 1 with the same title
  assert.deepEqual(seen.modes, [], 'the undo itself is native')
  assert.deepEqual(entries.redo, [], 'the stale redo entry was pruned (the redo stack was empty), nothing new remembered')
})

test('rememberInlineUndo prunes entries deeper than the stack and entries of another document', () => {
  const titles = { undo: ['删除'], redo: [] }
  const xModel = { getUndoManager: () => ({ getAllUndoActionTitles: () => titles.undo.slice(), getAllRedoActionTitles: () => titles.redo.slice() }) }
  const other = {}
  const entries = { undo: [{ model: xModel, depth: 4, title: '输入' }, { model: other, depth: 1, title: '删除' }], redo: [{ model: xModel, depth: 1, title: '删除' }] }
  const remember = new Function('inlineUndoEntries', 'xModel',
    `const linkState = {};${declaration('topUndoEntry')};${declaration('pruneInlineUndo')};${declaration('rememberInlineUndo')};return rememberInlineUndo`)(entries, xModel)
  remember()
  assert.deepEqual(entries.undo, [{ model: xModel, depth: 1, title: '删除' }], 'only the new entry is left')
  assert.deepEqual(entries.redo, [])
})
