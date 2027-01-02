// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// PR#819, dev-board#2212: margin/balloon views make Writer's undo fragile, so revision
// resolutions and every other command that edits run outside them, and their undo entry
// carries a mark at the end of its title; undo/redo take the same inline detour while such
// an entry is on top of the stack. Every other entry is undone where it was recorded.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const source = readFileSync(new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url), 'utf8')
const declaration = name => source.slice(source.indexOf(`function ${name}(`), source.indexOf('\n}', source.indexOf(`function ${name}(`)) + 2)
const slice = (from, to) => source.slice(source.indexOf(from), source.indexOf(to, source.indexOf(from)))
const MARK = '\u2060'

// ---- runRevisionResolution: who marks the inline undo entry ---------

const buildResolve = ({ showChanges, inMargin }) => {
  const seen = { modes: [], groups: [], refreshes: 0, edits: 0 }
  let mode = 'balloons'
  const resolve = new Function(
    'isWriterDoc', 'readShowChanges', 'readShowChangesInMargin', 'inUndoStep', 'inlineUndoTitle',
    'revisionViewState', 'withViewOnlyChange', 'applyRevisionView', 'xModel', 'isReviewWritable',
    `const layoutHidesChanges = () => false, applyUserRevisionView = null;${declaration('runRevisionResolution')};return runRevisionResolution`)(
    () => true, () => showChanges, () => inMargin, (title, fn) => { seen.groups.push(title); return fn() }, t => t + MARK,
    () => ({ mode }), fn => fn(), next => { seen.modes.push(next); mode = next },
    { refresh() { seen.refreshes++; if (seen.failRefreshAt === seen.refreshes) throw new Error('refresh failed') } },
    () => true)
  return { resolve, seen, edit: () => { seen.edits++; return { success: true } }, modeNow: () => mode }
}

test('a resolution taken in the balloon view leaves one marked undo entry', () => {
  const { resolve, seen, edit, modeNow } = buildResolve({ showChanges: true, inMargin: true })
  assert.deepEqual(resolve(edit), { success: true })
  assert.equal(seen.edits, 1)
  assert.deepEqual(seen.groups, ['处理修订' + MARK], 'the edit runs in one marked undo group')
  assert.deepEqual(seen.modes, ['all', 'balloons'], 'resolve inline, then restore the user view')
  assert.equal(modeNow(), 'balloons')
})

test('a failed detour into the inline view records nothing and restores the balloon view', () => {
  const { resolve, seen, edit, modeNow } = buildResolve({ showChanges: true, inMargin: true })
  seen.failRefreshAt = 1
  assert.throws(() => resolve(edit), /refresh failed/)
  assert.equal(seen.edits, 0)
  assert.deepEqual(seen.groups, [], 'no edit happened, so there is no entry')
  assert.deepEqual(seen.modes, ['all', 'balloons'])
  assert.equal(modeNow(), 'balloons')
})

test('a resolution taken in the inline view neither switches views nor marks an entry', () => {
  const { resolve, seen, edit, modeNow } = buildResolve({ showChanges: true, inMargin: false })
  assert.deepEqual(resolve(edit), { success: true })
  assert.equal(seen.edits, 1)
  assert.deepEqual(seen.groups, [], 'inline edits already undo where they were made')
  assert.deepEqual(seen.modes, [], 'the user view is left alone')
  assert.equal(modeNow(), 'balloons')
})

// ---- the margin views' own machinery, run over a fake document -------------

// undoStep, holdPainting and recordInline as shipped. The fake keeps what the real engine showed to matter: the view,
// whether the layout hides deletions, the controller locks, the modify listener and the undo stacks.
function rig({ writer = true, mode = 'balloons', undo = [], redo = [], selection = null, cells = null } = {}) {
  const log = [], titles = { undo: [...undo], redo: [...redo] }
  const state = { mode, layout: true, locks: 0, listenerOff: 0, group: null, timers: new Map(), now: 1000, fail: null, released: [] }
  const failing = (step, name = step) => { if (state.fail === step) throw new Error(name + ' failed') }
  const um = {
    getAllUndoActionTitles: () => [...titles.undo], getAllRedoActionTitles: () => [...titles.redo],
    enterUndoContext(t) { assert.equal(state.group, null, 'no nested group in these fixtures'); state.group = t; log.push('group{'); fire('enteredContext') },
    leaveUndoContext() { push(state.group); state.group = null; log.push('}group'); fire('leftContext') },
    getCurrentUndoActionTitle: () => { if (!titles.undo.length) throw new Error('empty'); return titles.undo[0] },
    getCurrentRedoActionTitle: () => { if (!titles.redo.length) throw new Error('empty'); return titles.redo[0] },
    addUndoManagerListener: l => listeners.add(l), removeUndoManagerListener: l => listeners.delete(l),
  }
  const listeners = new Set(), posted = [], fire = (name, title) => listeners.forEach(l => l[name]({ UndoActionTitle: title }))
  const push = t => { titles.undo.unshift(t); titles.undo.length = Math.min(100, titles.undo.length); if (titles.redo.length) { titles.redo = []; fire('redoActionsCleared') } }
  // what Writer's own command does, one action or a group of them
  const add = (t, { grouped = false } = {}) => { if (grouped) { fire('enteredContext'); fire('undoActionAdded', t) } push(t); fire(grouped ? 'leftContext' : 'undoActionAdded', t) }
  const makeModel = () => ({ getUndoManager: () => um, lockControllers() { failing('lock'); state.locks++; log.push('lock') }, unlockControllers() { state.locks--; log.push('paint') }, isModified: () => state.modified !== false, setModified(on) { state.modified = on; log.push('modified') } })
  let timer = 0
  const range = { getStart: () => 's', getEnd: () => 'e', isCollapsed: () => false }
  const vc = {
    isCollapsed: () => !selection && !cells, getText: () => ({ createTextCursorByRange: () => range }),
    getPropertyValue: () => ({ getCellRangeByName: n => 'cells:' + n }), gotoRange: (r, expand) => log.push(`goto:${r}:${expand}`),
  }
  const api = new Function('model0', 'isWriterDoc', 'readShowChangesInMargin', 'revisionViewState', 'applyRevisionView', 'setLayoutShowChanges',
    'withViewOnlyChange', 'noteRedlinesMayHaveBeenRemoved', 'suspendModifyListener', 'resumeModifyListener', 'setTimeout', 'clearTimeout', 'Date',
    'ctrl', 'tableCellSelection', 'cellTextSelection', 'releaseUno', 'tableFail', 'agentOnlyReads', 'agentOnlyComments', 'log', 'errStr', 'post', 'zetajs', 'css', 'hides',
    `let xModel = model0, agentViewPending = null;
     ${slice('const INLINE_UNDO_MARK', '// reserveGutter: only a user switch')}
     ${slice('const NOT_RECORDED_ACTIONS', '\nconst RESOLVE_REVISION_ACTIONS')}
     const userRevisionViewState = () => ({ mode: hides.on ? 'final' : revisionViewState().mode });
     function applyUserRevisionView(m) { const was = readShowChangesInMargin(); hides.on = m === 'final'; applyRevisionView(m === 'final' ? 'all' : m); noteUndoPlaces(was) }
     return { undoStep, userView: applyUserRevisionView, userMode: () => userRevisionViewState().mode, recordInline, mustRecordInline, holdPainting, paintNow, PAINT_WAIT_MS, NOT_RECORDED_ACTIONS, SELF_GROUPED, inlineTitle,
       waiting: () => paintWaiting, depth: () => inlineRecording + inlineDetour, pending: () => agentViewPending,
       switchTo(m) { xModel = m } }`)(
    makeModel(), () => writer, () => state.mode === 'margin' || state.mode === 'balloons', () => ({ mode: state.mode }),
    next => { if (state.fail === 'view:' + next) throw new Error('view failed'); log.push('view:' + next); state.mode = next },
    on => { failing(on ? 'layout:show' : 'layout:hide', 'layout'); state.layout = on; log.push(on ? 'layout:show' : 'layout:hide') }, fn => fn(), () => {},
    () => { state.listenerOff++ }, () => { state.listenerOff-- },
    fn => { state.timers.set(++timer, fn); return timer }, id => { failing('clearTimeout'); state.timers.delete(id) }, { now: () => state.now },
    { getViewCursor: () => vc, getSelection: () => ({ getRangeName: () => cells }), select: c => log.push('select:' + c) },
    () => !!cells, () => null, (...objects) => { state.released.push(...objects) }, message => ({ success: false, message }),
    a => /^(get_|list_)/.test(a), a => /comment/.test(a), () => {}, String, kind => posted.push(kind), { unoObject: (t, l) => l }, { document: {} }, { on: false })
  const tick = () => { const due = [...state.timers.values()]; state.timers.clear(); due.forEach(f => f()) }
  const settled = () => { tick(); return { mode: state.mode, layout: state.layout, locks: state.locks, listenerOff: state.listenerOff, depth: api.depth() } }
  const move = kind => () => {
    log.push(`${kind}@${state.mode}:${state.listenerOff > 0 ? 'listener off' : 'listener on'}`)
    const title = titles[kind].shift()
    titles[kind === 'undo' ? 'redo' : 'undo'].unshift(title); fire(kind === 'undo' ? 'actionUndone' : 'actionRedone', title)
  }
  return { ...api, um, log, titles, listeners, posted, add, state, range, makeModel, tick, settled, step: kind => api.undoStep(um, kind, move(kind)) }
}
const REST = { mode: 'balloons', layout: true, locks: 0, listenerOff: 0, depth: 0 }

test('undo and redo of a marked entry run in the inline view, in both margin views', () => {
  for (const mode of ['balloons', 'margin']) for (const kind of ['undo', 'redo']) {
    const r = rig({ mode, [kind]: ['删除' + MARK] })
    r.step(kind)
    assert.deepEqual(r.log, ['lock', 'view:all', `${kind}@all:listener off`, 'view:' + mode], `${kind} in ${mode}`)
    assert.deepEqual(r.settled(), { ...REST, mode })
    assert.equal(r.log.filter(l => l === 'paint').length, 1, 'painted once, at the end')
    const other = kind === 'undo' ? 'redo' : 'undo'
    r.step(other)
    assert.ok(r.log.some(l => l.startsWith(other + '@all')), 'and the way back takes the same detour')
  }
})

test('an empty stack, the inline view and other document kinds stay where they are', () => {
  for (const [name, opts] of Object.entries({
    'inline view': { mode: 'all', undo: ['删除' + MARK] },
    'not Writer': { writer: false, undo: ['删除' + MARK] },
  })) {
    const r = rig(opts), mode = r.state.mode
    r.step('undo')
    assert.deepEqual(r.log, [`undo@${mode}:listener off`], name)   // the listener is off for every step (dev-board#2173)
    assert.equal(r.state.listenerOff, 0)
  }
  const empty = rig()
  assert.throws(() => empty.undoStep(empty.um, 'undo', () => { throw new Error('nothing to undo') }), /nothing to undo/)
  assert.deepEqual(empty.settled(), REST)
})

// Writer takes the modified flag off when a step ends where it was last cleared (a save, or a program's read).
test('a step back to where the modified flag was cleared still counts as a change, before the listener is back', () => {
  for (const kind of ['undo', 'redo']) {
    const r = rig({ mode: 'all', [kind]: ['输入'] })
    r.undoStep(r.um, kind, () => { r.state.modified = false })
    assert.equal(r.state.modified, true, kind)
  }
  const empty = rig({ mode: 'all' })
  empty.undoStep(empty.um, 'undo', () => { empty.state.modified = false })
  assert.equal(empty.state.modified, false, 'nothing to undo: nothing changed')
})

// dev-board#2212, #3184: where each unmarked entry was recorded decides where it is undone and redone. Undone elsewhere it
// takes characters out of other reviewers' deletions or hangs the engine.
const places = (r, list) => list.split(' ').map(kind => {
  r.log.length = 0; r.step(kind); r.tick()
  return (r.log.find(l => l.startsWith(kind)) || 'nothing').split(':')[0]
}).join(' ')

test('an entry recorded before the margin view was turned on is undone and redone inline, a newer one in place', () => {
  const r = rig({ mode: 'all', undo: ['b', 'a'] })
  r.userView('balloons')
  r.add('native')
  const round = 'undo@balloons undo@all undo@all redo@all redo@all redo@balloons'
  for (let i = 0; i < 2; i++) assert.equal(places(r, 'undo undo undo redo redo redo'), round)
  places(r, 'undo undo'); r.add('native 2')   // replaces 'b' and 'native'
  assert.equal(places(r, 'undo undo redo redo'), 'undo@balloons undo@all redo@all redo@balloons')
  for (const opts of [{ redo: ['a'] }, { undo: ['a'], redo: ['b'] }]) {
    const s = rig({ mode: 'all', ...opts }); s.userView('margin')
    assert.equal(places(s, 'redo undo redo'), 'redo@all undo@all redo@all', 'already undone when the view was turned on')
    places(s, 'undo'); s.add('native', { grouped: true })
    assert.equal(places(s, 'undo redo undo'), 'undo@margin redo@margin undo@margin', 'a group is one entry')
  }
})

test('an entry recorded in a margin view stays known after leaving it and coming back, and with a full stack', () => {
  const r = rig({ mode: 'all' })
  r.userView('balloons'); r.add('cut'); r.userView('all')
  r.userView('balloons')
  assert.equal(places(r, 'undo redo undo'), 'undo@balloons redo@balloons undo@balloons')
  const full = rig({ mode: 'all', undo: Array(100).fill('typed') })
  full.userView('balloons'); full.add('cut')
  assert.equal(full.titles.undo.length, 100, 'the oldest one is dropped')
  assert.equal(places(full, 'undo undo redo redo'), 'undo@balloons undo@all redo@all redo@balloons')
})

test('an entry recorded in a margin view is undone there when the user has left it', () => {
  for (const view of ['all', 'final']) {
    const r = rig({ mode: 'all' })
    r.userView('balloons'); r.add('cut'); r.userView(view); r.add('typed')
    assert.equal(places(r, 'undo undo redo redo'), 'undo@all undo@balloons redo@balloons redo@all')
    assert.equal(r.userMode(), view, 'the user is back in their view')
  }
})

test('marked entries come and go without moving the others', () => {
  const r = rig({ mode: 'all', undo: ['typed'] })
  r.userView('balloons'); r.add('cut')
  r.recordInline('delete_backward', {}, () => ({ success: true }))
  assert.equal(places(r, 'undo undo undo redo redo redo'), 'undo@all undo@balloons undo@all redo@all redo@balloons redo@all')
  places(r, 'undo undo')
  r.recordInline('delete_backward', {}, () => ({ success: true }))   // replaces the cut and the first deletion
  r.add('paste')
  assert.equal(places(r, 'undo undo undo'), 'undo@balloons undo@all undo@all')
})

test('when it is not known where an entry was recorded, nothing is done and the host is told', () => {
  const r = rig({ undo: ['native'] })   // in a margin view from the start, never followed
  assert.equal(places(r, 'undo'), 'nothing'); assert.deepEqual(r.posted, ['undo-refused']); assert.deepEqual(r.titles.undo, ['native'])
  const s = rig({ mode: 'all' })
  s.userView('balloons'); s.titles.undo.unshift('unseen')
  assert.equal(places(s, 'undo'), 'nothing'); assert.deepEqual(s.posted, ['undo-refused'])
  s.switchTo(s.makeModel())
  assert.equal(places(s, 'undo'), 'nothing', 'another document has its own record')
})

test('the engine is only asked to report entries while that is needed, and never during a command recorded inline', () => {
  const r = rig({ mode: 'all' })
  assert.equal(r.listeners.size, 0)
  r.userView('balloons'); assert.equal(r.listeners.size, 1)
  r.recordInline('find_replace', {}, () => { assert.equal(r.listeners.size, 0); return { success: true } })
  assert.equal(r.listeners.size, 1)
  r.userView('all'); assert.equal(r.listeners.size, 0)
  r.userView('margin'); r.add('cut'); r.userView('final'); assert.equal(r.listeners.size, 1)
  places(r, 'undo'); r.add('typed'); r.userView('all'); assert.equal(r.listeners.size, 0, 'no entry of a margin view is left')
})

test('a failing step brings back the view, the painting and the listener', () => {
  const r = rig({ undo: ['删除' + MARK] })
  assert.throws(() => r.undoStep(r.um, 'undo', () => { throw new Error('engine') }), /engine/)
  assert.deepEqual(r.settled(), REST)
})

// dev-board#2212, #2183: the shipped order. Deletions stay in the model (inline view) and are hidden in the layout only.
test('recordInline: a key edits outside the margin view, in one marked group, painted once', () => {
  const r = rig()
  const out = r.recordInline('delete_backward', {}, () => { r.log.push('edit@' + r.state.mode + ':' + r.state.locks); return { success: true } })
  assert.deepEqual(out, { success: true })
  assert.deepEqual(r.log, ['lock', 'view:all', 'layout:hide', 'group{', 'edit@all:1', '}group', 'layout:show', 'view:balloons'])
  assert.deepEqual(r.titles.undo, ['删除' + MARK])
  assert.deepEqual(r.settled(), REST)
  assert.equal(r.log.filter(l => l === 'paint').length, 1)
})

test('recordInline: typing at a caret does not touch the layout', () => {
  const r = rig()
  r.recordInline('insert_at_cursor', { text: 'x' }, () => ({ success: true }))
  assert.ok(!r.log.some(l => l.startsWith('layout')), r.log.join())
  const over = rig({ selection: true })
  over.recordInline('insert_at_cursor', { text: 'x' }, () => ({ success: true }))
  assert.ok(over.log.includes('layout:hide'), 'typing over a selection deletes')
  assert.ok(over.log.indexOf('goto:s:false') > over.log.indexOf('layout:hide') && over.log.includes('goto:e:true'), 'the selection is put back in the other view')
})

// With the painting held the engine reads cells A1:B2 as the run from A1 to B2 and clears C1 too (real engine, 12-29).
test('recordInline: a selection of cells, and every command but the keys, get the layout before they run', () => {
  for (const [name, r, action] of [['cells', rig({ cells: 'A1:B2' }), 'delete_backward'], ['format', rig({ selection: true }), 'format_selection']]) {
    let locks = null
    r.recordInline(action, {}, () => { locks = r.state.locks; return { success: true } })
    assert.equal(locks, 0, name)
    assert.deepEqual(r.settled(), REST, name)
  }
  const r = rig({ cells: 'A1:B2' })
  r.recordInline('delete_backward', {}, () => ({ success: true }))
  assert.ok(r.log.indexOf('paint') < r.log.indexOf('select:cells:A1:B2'), 'laid out before the cells are selected again')
})

test('recordInline: everything comes back when the edit throws, sync or async, and when the view cannot be switched', async () => {
  const boom = () => { throw new Error('engine') }
  for (const action of ['delete_backward', 'format_selection']) {
    const r = rig()
    assert.throws(() => r.recordInline(action, {}, boom), /engine/)
    assert.deepEqual(r.settled(), REST, action)
    assert.equal(r.state.group, null)
    const a = rig()
    await assert.rejects(a.recordInline(action, {}, async () => boom()), /engine/)
    assert.deepEqual(a.settled(), REST, action + ' async'); assert.equal(a.state.group, null)
  }
  const v = rig(); v.state.fail = 'view:all'
  let ran = false
  assert.throws(() => v.recordInline('delete_backward', {}, () => { ran = true }), /view failed/)
  assert.equal(ran, false); assert.deepEqual(v.settled(), REST)
})

test('recordInline: an async command keeps the inline view until it settles (what waits for it: sliced-edit-queue.test.mjs)', async () => {
  const r = rig()
  let finish
  const first = r.recordInline('find_replace', {}, () => new Promise(resolve => { finish = resolve }))
  assert.equal(r.state.mode, 'all'); assert.equal(r.state.layout, false); assert.ok(r.pending())
  finish({ success: true })
  assert.deepEqual(await first, { success: true })
  assert.deepEqual(r.titles.undo, ['全部替换' + MARK]); assert.deepEqual(r.settled(), REST); assert.equal(r.pending(), null)
  const s = rig()
  const batch = s.recordInline('find_replace', {}, () => new Promise(resolve => { finish = resolve }))
  s.switchTo(s.makeModel()); finish({ success: true })
  await batch
  assert.equal(s.depth(), 0); assert.equal(s.pending(), null)
})

// ---- one step failing must not take the steps after it along -----------------

test('holdPainting: when locking or an owed painting fails, the modify listener is back', () => {
  const r = rig()
  r.state.fail = 'lock'
  assert.throws(() => r.holdPainting(), /lock failed/)
  assert.equal(r.state.listenerOff, 0, 'without it no edit is reported and the autosave stops for the session')
  assert.throws(() => r.recordInline('delete_backward', {}, () => assert.fail('must not run')), /lock failed/)
  r.state.fail = null
  assert.deepEqual(r.settled(), REST)
  const s = rig()
  s.recordInline('delete_backward', {}, () => ({ success: true }))   // leaves its painting owed
  s.switchTo(s.makeModel()); s.state.fail = 'clearTimeout'           // paintNow fails before it unlocks
  assert.throws(() => s.holdPainting(), /clearTimeout failed/)
  assert.equal(s.state.listenerOff, 0)
})

test('recordInline: the view, the painting and the listener come back when showing the layout again fails', async () => {
  for (const ask of [r => r.recordInline('delete_backward', {}, () => ({ success: true })), r => r.recordInline('find_replace', {}, async () => ({ success: true }))]) {
    const r = rig()
    r.state.fail = 'layout:show'
    await assert.rejects(async () => ask(r), /layout failed/)
    assert.deepEqual(r.settled(), { ...REST, layout: false }); assert.equal(r.state.group, null); assert.equal(r.pending(), null)
  }
  const r = rig()
  assert.throws(() => r.recordInline('delete_backward', {}, () => { r.state.fail = 'view:balloons'; return { success: true } }), /view failed/)
  assert.deepEqual(r.settled(), { ...REST, mode: 'all' }, 'the layout, the lock and the listener do not wait for the view')
  const e = rig()
  assert.throws(() => e.recordInline('delete_backward', {}, () => { e.state.fail = 'layout:show'; throw new Error('the edit itself') }), /the edit itself/)
  assert.deepEqual(e.settled(), { ...REST, layout: false })
})

test('recordInline: the held selection is released once, whether or not it was put back', () => {
  for (const fail of [null, 'lock', 'view:all', 'layout:hide']) {
    const r = rig({ selection: true })
    r.state.fail = fail
    const edit = () => r.recordInline('delete_selection', {}, () => ({ success: true }))
    if (fail) assert.throws(edit, / failed/); else edit()
    assert.equal(r.state.released.filter(x => x === r.range).length, 1, String(fail))
  }
})

test('recordInline: self-grouped commands get no outer group', () => {
  const r = rig()
  for (const action of r.SELF_GROUPED) r.recordInline(action, {}, () => ({ success: true }))
  assert.deepEqual(r.titles.undo, []); assert.deepEqual(r.settled(), REST)
})

test('mustRecordInline: every command that may edit, in a margin view of a Writer document only', () => {
  const m = rig()
  for (const a of ['delete_backward', 'insert_at_cursor', 'format_selection', 'add_comment_at_selection', 'table_set_cell', 'a_command_added_later']) assert.equal(m.mustRecordInline(a, {}), true, a)
  for (const a of ['undo', 'redo', 'set_track_changes', 'cancel', 'get_ui_state', 'list_revisions', 'merge_documents']) assert.equal(m.mustRecordInline(a, {}), false, a)
  assert.equal(m.mustRecordInline('ui_command', { name: 'bold' }), true)
  for (const name of ['select_all', 'word_left', 'format_painter_once']) assert.equal(m.mustRecordInline('ui_command', { name }), false, name)
  for (const opts of [{ mode: 'all' }, { mode: 'final' }, { writer: false }]) assert.equal(rig(opts).mustRecordInline('delete_backward', {}), false)
})

// ---- holdPainting: one lock handed from key to key ---------------------------

test('keys queued behind each other share one painting, and none waits longer than the limit', () => {
  const r = rig()
  const key = () => r.recordInline('delete_backward', {}, () => ({ success: true }))
  key(); r.state.now += 100; key(); r.state.now += 100; key()
  assert.equal(r.state.locks, 1); assert.equal(r.log.filter(l => l === 'paint').length, 0)
  r.state.now += r.PAINT_WAIT_MS; key()
  assert.equal(r.state.locks, 0, 'over the limit: painted at once'); assert.equal(r.waiting(), null)
  key(); assert.deepEqual(r.settled(), REST)
})

test('a waiting painting of the previous document is released on its own model', () => {
  const r = rig()
  r.recordInline('delete_backward', {}, () => ({ success: true }))
  const next = r.makeModel(); r.switchTo(next)
  r.recordInline('delete_backward', {}, () => ({ success: true }))
  assert.deepEqual(r.settled(), REST)
})

test('execCommand paints first for every command but undo, redo and the ones recorded inline', () => {
  assert.match(source, /if \(paintWaiting && action !== 'undo' && action !== 'redo' && !mustRecordInline\(action, p\)\) paintNow\(\);\n\s*if \(!SLICED_EDITS\.has\(action\)\) return route\(\);/)
  assert.match(source, /if \(mustRecordInline\(action, p\)\) return recordInline\(action, p, route\);/)
})
