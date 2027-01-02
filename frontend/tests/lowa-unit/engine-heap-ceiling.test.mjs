// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2174: the engine heap renew waited for 8 s of quiet, which never comes while the lawyer keeps
// typing or undoing; the heap ran into the 1 GB abort and everything typed since the last save was lost.
// Now: once over recycleAt the heap is sampled every 3 s (also while dirty); at hardAt input moves to a host
// box, the document is saved and the save confirmed, the engine is renewed, and the held text goes back.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'

const src = readFileSync(new URL('../../src/components/LibreOfficeEditor.vue', import.meta.url), 'utf8')
function body(name) {
  const start = src.search(new RegExp('^    (?:async )?' + name + '\\(', 'm'))
  assert.ok(start >= 0, 'method ' + name + ' exists')
  return src.slice(start, src.indexOf('\n    },', start) + 7).trim().replace(/,$/, '')
}
// Module-level constants and the waitFor helper, evaluated as written in the component.
function moduleSlice(from, to) {
  const a = src.indexOf(from)
  assert.ok(a >= 0, from)
  return src.slice(a, src.indexOf(to, a) + to.length)
}
// Long timers (the 2-minute keyboard guard) must not keep the test process alive.
const timer = (fn, ms) => { const t = setTimeout(fn, ms); if (ms >= 10000) t.unref(); return t }
const ctx = vm.createContext({ setTimeout: timer, clearTimeout, Promise, Date, JSON, Math, Number, globalThis: {} })
vm.runInContext(moduleSlice('const ENGINE_HEAP_HARD_AT', '\n}\n'), ctx)
const methods = vm.runInContext('({' + ['engineHeapPolicy', 'scheduleEngineHeapCheck', 'checkEngineHeap', 'watchEngineHeap', 'engineRenewBlocked',
  'renewAtCeiling', 'finishCeilingRenew', 'putCaretBack', 'afterEngineRenewed', 'lostWordsSentences', 'currentRevisionView', 'noteViewPosition', 'onGuestProcessGone',
  'forgetTextLossCopy', 'dropSaveStateOfLostEngine', 'dropBaselineVerdict'].map(body).join(',\n') + '})', ctx)
ctx.uni = { showToast() {} }

const MB = 1048576
function editor(o = {}) {
  const calls = []
  const v = {
    calls, ready: true, file: { id: 7 }, docKind: 'writer', dirty: true, saving: false, docLoadFailed: false, statusKey: 'ready',
    memoryRenewing: false, renewTyped: '', engineNotice: '', inputError: '', uiRefreshKey: 0, $refs: {}, _cmdBusy: 0, _heapCheckedAt: 0, heapUsed: 600 * MB,
    canWrite: true, formatReadOnly: false, log: [], appendLog(m) { this.log.push(m) }, $t: (k, p) => k + (p ? JSON.stringify(p) : ''),
    _documentOpened: true, isEditorInputActive: () => true, focusRenewInput() { calls.push('blockInput') }, focusEditor() { calls.push('focusEditor') },
    tryRenewEngine() { calls.push('tryRenewEngine') }, watchEngineHeap(ms) { calls.push('watch'); this.nextProbeMs = ms },
    async flushSave() { calls.push('flushSave'); this.dirty = false; return true },
    async remountEditor() { calls.push('remount') },
    ...o,
  }
  v.executor = o.executor || {
    async executeCommand(action, params) {
      calls.push(action)
      if (action === 'get_engine_heap') return { success: true, usedBytes: v.heapUsed, limitBytes: 1024 * MB }
      if (action === 'get_view_position') return { success: true, paragraph: 40, offset: 3 }
      if (action === 'restore_view_position') return { success: true, restored: Number.isInteger(params.paragraph) }
      if (action === 'insert_at_cursor') { v.inserted = (v.inserted || '') + params.text; return { success: true } }
      return { success: true }
    },
  }
  for (const [k, fn] of Object.entries(methods)) if (!(k in o) && !['focusRenewInput', 'tryRenewEngine', 'watchEngineHeap'].includes(k)) v[k] = fn
  return v
}

test('policy: hard ceiling defaults to 0.85 and is adjustable like recycleAt', () => {
  const v = editor()
  assert.deepEqual({ ...v.engineHeapPolicy() }, { recycleAt: 0.7, checkEveryMs: 60000, hardAt: 0.85 }, 'no setting = defaults (not checkEveryMs 0)')
  ctx.globalThis.localStorage = { getItem: () => JSON.stringify({ recycleAt: 0.001, hardAt: 0.002, checkEveryMs: 0 }) }
  assert.deepEqual({ ...v.engineHeapPolicy() }, { recycleAt: 0.001, checkEveryMs: 0, hardAt: 0.002 })
  delete ctx.globalThis.localStorage
})

test('the heap is measured after a save even when the lawyer has already typed again (dirty)', async () => {
  let checked = 0
  const v = editor({ dirty: true, checkEngineHeap() { checked++ } })
  const realSetTimeout = ctx.setTimeout
  ctx.setTimeout = (fn) => { fn(); return 0 }
  try { methods.scheduleEngineHeapCheck.call(v) } finally { ctx.setTimeout = realSetTimeout }
  assert.equal(checked, 1)
})

test('next probe: every 3 s over recycleAt; below it, before the fastest growth (16 MB/s) could reach it, 3-60 s', async () => {
  const at = async used => { const v = editor({ heapUsed: used * MB, _engineRenewDue: true }); await v.checkEngineHeap(); return Math.round(v.nextProbeMs / 1000) }
  assert.equal(await at(750), 3)
  assert.equal(await at(300), 26, '(0.7 x 1024 - 300) MB / 16 MB/s')
  assert.equal(await at(690), 3, 'close to recycleAt: never below 3 s')
  assert.equal(await at(10), 44)
  ctx.globalThis.localStorage = { getItem: () => JSON.stringify({ checkEveryMs: 20000 }) }
  assert.equal(await at(10), 20, 'checkEveryMs caps the wait')
  delete ctx.globalThis.localStorage
})

test('the watch probes only when something happened since the last probe, and never mid-save / mid-composition', () => {
  const realSetTimeout = ctx.setTimeout
  ctx.setTimeout = (fn) => { fn(); return 0 }
  const run = o => { let probes = 0, rearmed = 0; const v = editor({ _heapCheckedAt: 1000, checkEngineHeap() { probes++ }, ...o })
    v.watchEngineHeap = function (ms) { if (rearmed++ < 1) methods.watchEngineHeap.call(this, ms) }
    v.watchEngineHeap(3000); return probes }
  try {
    assert.equal(run({ _lastInteractionAt: 500, _lastCmdAt: 900 }), 0, 'quiet: the heap cannot have grown')
    assert.equal(run({ _lastInteractionAt: 2000 }), 1, 'typed since: probe')
    assert.equal(run({ _lastCmdAt: 2000 }), 1, 'command since: probe')
    assert.equal(run({ _lastInteractionAt: 2000, saving: true }), 0)
    assert.equal(run({ _lastInteractionAt: 2000, _imeComposing: true }), 0)
    assert.equal(run({ _lastInteractionAt: 2000, memoryRenewing: true }), 0)
  } finally { ctx.setTimeout = realSetTimeout }
})

test('over recycleAt: renew becomes due, soft renew still waits for quiet', async () => {
  const v = editor({ heapUsed: 750 * MB, renewAtCeiling() { v.calls.push('ceiling') } })
  await v.checkEngineHeap()
  assert.equal(v._engineRenewDue, true)
  assert.deepEqual(v.calls.filter(c => c !== 'get_engine_heap'), ['watch', 'tryRenewEngine'])
})

test('renew already due and over the ceiling: renews without waiting for quiet', async () => {
  const v = editor({ heapUsed: 900 * MB, _engineRenewDue: true, _heapCheckedAt: Date.now(), renewAtCeiling() { v.calls.push('ceiling') } })
  await v.checkEngineHeap()
  assert.deepEqual(v.calls, ['get_engine_heap', 'watch', 'ceiling'])
})

test('a heap that jumps straight past the ceiling also goes to the ceiling path', async () => {
  const v = editor({ heapUsed: 880 * MB, renewAtCeiling() { v.calls.push('ceiling') } })
  await v.checkEngineHeap()
  assert.deepEqual(v.calls, ['get_engine_heap', 'watch', 'ceiling'])
})

test('ceiling order: input held in the host -> engine drained -> save confirmed -> position -> new engine', async () => {
  const v = editor()
  await v.renewAtCeiling()
  const seq = v.calls
  assert.deepEqual(seq, ['blockInput', 'get_doc_kind', 'flushSave', 'get_view_position', 'remount'])
  assert.equal(v.memoryRenewing, true, 'input stays in the host box until the new engine has the text back')
  assert.equal(v._engineRenewal.kind, 'renew')
  assert.equal(v._engineRenewal.ceiling, true)
  assert.deepEqual({ ...v._engineRenewal.position }, { success: true, paragraph: 40, offset: 3 })
  assert.equal(v._engineRenewDue, false)
})

test('keys that reached the engine during the drain are saved before the swap (flush repeats until clean)', async () => {
  let flushes = 0
  const v = editor({
    async flushSave() {
      flushes++
      v.calls.push('flushSave')
      // first flush: a late key from the engine makes the doc dirty again right after the save
      if (flushes === 1) { v.dirty = true; return true }
      v.dirty = false
      return true
    },
  })
  await v.renewAtCeiling()
  assert.equal(flushes, 2)
  assert.equal(v.calls.at(-1), 'remount')
})

test('an AI command in flight is waited for before saving', async () => {
  const v = editor({ _cmdBusy: 1 })
  setTimeout(() => { v.calls.push('ai-done'); v._cmdBusy = 0 }, 150)
  await v.renewAtCeiling()
  assert.ok(v.calls.indexOf('ai-done') < v.calls.indexOf('flushSave'))
  assert.equal(v.calls.at(-1), 'remount')
})

test('save not confirmed: the engine is kept, the held text goes back into it, retry waits 30 s', async () => {
  const v = editor({ async flushSave() { v.calls.push('flushSave'); return false } })
  const p = v.renewAtCeiling()
  v.renewTyped = 'typed while held'
  await p
  assert.ok(!v.calls.includes('remount'), 'never swap an engine whose edits are not on disk')
  assert.equal(v.calls.filter(c => c === 'flushSave').length, 3)
  assert.equal(v.inserted, 'typed while held')
  assert.equal(v.memoryRenewing, false)
  assert.ok(v._ceilingRetryAt - Date.now() > 25000)
  // and the next sample does not block the keyboard again before the retry time
  v.calls.length = 0
  v.renewAtCeiling = () => v.calls.push('ceiling')
  v.heapUsed = 950 * MB
  v._engineRenewDue = true
  await v.checkEngineHeap()
  assert.ok(!v.calls.includes('ceiling'))
})

test('no ceiling renew while the document is reloading, failed to load, or already renewing', async () => {
  for (const o of [{ _reloading: true }, { docLoadFailed: true }, { memoryRenewing: true }, { ready: false }, { _saveDiscarded: true }]) {
    const v = editor(o)
    await v.renewAtCeiling()
    assert.deepEqual(v.calls, [], JSON.stringify(o))
  }
})

test('soft renew cannot fire in the middle of a ceiling renew', () => {
  const v = editor({ dirty: false, memoryRenewing: true, _lastInteractionAt: 0, _lastCmdAt: 0 })
  assert.equal(v.engineRenewBlocked(), true)
  v.memoryRenewing = false
  assert.equal(v.engineRenewBlocked(), false)
})

test('held text: Writer with the cursor restored gets it inserted, including keys typed during the insert', async () => {
  const v = editor({ memoryRenewing: true, renewTyped: 'abc' })
  const exec = v.executor.executeCommand
  let first = true
  v.executor.executeCommand = async (a, p) => { const r = await exec(a, p); if (first && a === 'insert_at_cursor') { first = false; v.renewTyped += 'd' } return r }
  await v.finishCeilingRenew(true)
  assert.equal(v.inserted, 'abcd')
  assert.equal(v.memoryRenewing, false)
  assert.equal(v.calls.at(-1), 'focusEditor')
  assert.equal(v.engineNotice, '')
})

test('held text is inserted exactly once even when the input box re-emits its old value (uni textarea)', async () => {
  const v = editor({ memoryRenewing: true, renewTyped: '117 118 ' })
  const exec = v.executor.executeCommand
  let n = 0
  v.executor.executeCommand = async (a, p) => {
    const r = await exec(a, p)
    // the box echoes its value back (as uni textarea does after a reset) and the lawyer types one more token
    if (a === 'insert_at_cursor' && n++ === 0) v.renewTyped = '117 118 119 '
    return r
  }
  await v.finishCeilingRenew(true)
  assert.equal(v.inserted, '117 118 119 ')
  assert.equal(v.renewTyped, '')
})

test('held text: when it cannot be placed (Excel/PPT, position lost) it is shown in the notice, never dropped', async () => {
  const v = editor({ memoryRenewing: true, renewTyped: '第三条' })
  await v.finishCeilingRenew(false)
  assert.equal(v.inserted, undefined)
  assert.match(v.engineNotice, /engineTypedNotInserted.*第三条/)
  const w = editor({ memoryRenewing: true, renewTyped: 'xyz' })
  w.executor.executeCommand = async (a) => { w.calls.push(a); return { success: false } }
  await w.finishCeilingRenew(true)
  assert.match(w.engineNotice, /xyz/)
})

test('after the swap: position restored first, then the held text, then the calm toast', async () => {
  const v = editor({ memoryRenewing: true, renewTyped: 'hello', _engineRenewal: { kind: 'renew', ceiling: true, position: { paragraph: 40, offset: 3 } } })
  await v.afterEngineRenewed()
  assert.deepEqual(v.calls, ['restore_view_position', 'insert_at_cursor', 'focusEditor'])
  assert.equal(v.inserted, 'hello')
  assert.equal(v.memoryRenewing, false)
})

test('engine died during a ceiling renew: the crash notice names the restore time and keeps the held text', async () => {
  const v = editor({ memoryRenewing: true, renewTyped: 'held', _engineRenewal: { kind: 'crashed', unsaved: false, lastSavedAt: Date.now() } })
  await v.afterEngineRenewed()
  assert.match(v.engineNotice, /^editor\.engineRecoveredAt\{"time":".+"\} editor\.engineTypedNotInserted\{"text":"held"\}$/)
  assert.equal(v.memoryRenewing, false)
})

test('lane E: the 2-minute guard handed the keyboard back mid-save -> the flow stops, no swap afterwards', async () => {
  const v = editor({
    async flushSave() { v.calls.push('flushSave'); await v.finishCeilingRenew(false); v.dirty = false; return true },
  })
  await v.renewAtCeiling()
  assert.ok(!v.calls.includes('remount'), 'keys typed after the keyboard came back must not be dropped with the old engine')
  assert.equal(v.memoryRenewing, false)
})

test('lane E: a command that starts between the confirmed save and the swap is saved first', async () => {
  let flushes = 0
  const v = editor({ async flushSave() { flushes++; v.calls.push('flushSave'); v.dirty = false; return true } })
  const exec = v.executor.executeCommand
  let first = true
  v.executor.executeCommand = async (a, p) => {
    const r = await exec(a, p)
    // a toolbar command starts (and dirties the doc) right after the position read
    if (a === 'get_view_position' && first) { first = false; v._cmdBusy = 1; v.dirty = true; setTimeout(() => { v._cmdBusy = 0 }, 100) }
    return r
  }
  await v.renewAtCeiling()
  assert.equal(flushes, 2)
  assert.equal(v.calls.at(-1), 'remount')
})

test('Q R2: the revision view (Final) is carried through the swap and restored before the cursor and the held text', async () => {
  const v = editor({ $refs: { toolbar: { state: { view: { revisionView: 'final' } } } } })
  await v.renewAtCeiling()
  assert.equal(v._engineRenewal.revisionView, 'final')
  const w = editor({ memoryRenewing: true, renewTyped: 'x', inputError: 'timeout', _engineRenewal: { ...v._engineRenewal } })
  await w.afterEngineRenewed()
  assert.deepEqual(w.calls, ['set_revision_view', 'restore_view_position', 'insert_at_cursor', 'focusEditor'])
  assert.equal(w.inputError, '', 'Q R3: a timeout bar from the old engine does not survive the swap')
})

test('Q R2: crash recovery also returns to the revision view; non-Writer documents have none', async () => {
  const v = editor({ _engineRenewal: { kind: 'crashed', unsaved: true, lastSavedAt: Date.now(), revisionView: 'final' } })
  await v.afterEngineRenewed()
  assert.deepEqual(v.calls, ['set_revision_view', 'restore_view_position'], 'no place known: still asked, so that typing waits for a click')
  assert.equal(editor({ docKind: 'calc', $refs: { toolbar: { state: { view: { revisionView: 'all' } } } } }).currentRevisionView(), null)
})

test('Q R3: a later edit that lands clears a stale editor-timeout bar', () => {
  assert.match(src, /msg\.type === 'modified'(?: \|\| msg\.type === 'input-committed')?\) \{\n(?:\s+\/\/[^\n]*\n)+\s+if \(this\.inputError\) this\.inputError = ''/)
})

test('lane E v9: after the 2-minute guard, the ceiling waits 30 s and a re-entered run never wakes the stalled one', async () => {
  let guard = null, releaseOld = null, saves = 0
  const realSetTimeout = ctx.setTimeout
  ctx.setTimeout = (fn, ms) => { if (ms === 120000) { guard = fn; return 0 } return realSetTimeout(fn, ms) }
  try {
    const v = editor({
      async flushSave() {
        v.calls.push('flushSave')
        if (++saves === 1) return new Promise((r) => { releaseOld = () => { v.dirty = false; r(true) } }) // the hung save
        v.dirty = false
        return true
      },
    })
    const old = v.renewAtCeiling()
    while (!releaseOld) await new Promise((r) => realSetTimeout(r, 5))
    await guard()
    assert.equal(v.memoryRenewing, false, 'the guard hands the keyboard back')
    assert.ok(v._ceilingRetryAt > Date.now() + 25000, 'the next heap check must not capture the keyboard again at once')
    v.dirty = true
    await v.renewAtCeiling() // the ceiling comes back later (same engine)
    assert.equal(v.calls.filter((c) => c === 'remount').length, 1)
    releaseOld()
    await old
    assert.equal(v.calls.filter((c) => c === 'remount').length, 1, 'the stalled first run must not remount a second time')
  } finally { ctx.setTimeout = realSetTimeout }
})

// dev-board#2193: after a crash the engine can no longer be asked where the caret was, so the host notes the
// position after every confirmed save and every healthy heap check, and the recovery puts the caret back there.
test('db#2193: a noted position is kept per file; an unindexed answer or a file switch mid-call keeps the old one', async () => {
  const v = editor()
  await v.noteViewPosition()
  assert.deepEqual(JSON.parse(JSON.stringify(v._lastViewPosition)), { fileId: 7, position: { success: true, paragraph: 40, offset: 3 } })
  const params = []
  const unindexed = editor({ executor: { async executeCommand(a, p) { params.push(p); return { success: true, indexed: false } } }, _lastViewPosition: 'old' })
  await unindexed.noteViewPosition()
  assert.equal(unindexed._lastViewPosition, 'old', 'the worker would have had to rebuild the paragraph index')
  assert.deepEqual(JSON.parse(JSON.stringify(params)), [{ ifIndexed: true }], 'always asks the cheap way')
  const moved = editor({ _lastViewPosition: 'old' })
  moved.executor = { async executeCommand() { moved.file = { id: 8 }; return { success: true, paragraph: 1, offset: 0 } } }
  await moved.noteViewPosition()
  assert.equal(moved._lastViewPosition, 'old', 'an answer for the previous file is dropped')
  for (const o of [{ memoryRenewing: true }, { _engineRenewal: { kind: 'renew' } }]) {
    const busy = editor(o); await busy.noteViewPosition(); assert.equal(busy._lastViewPosition, undefined, JSON.stringify(o))
  }
})

test('db#2193: the heap check notes the position only while healthy (renew paths take their own)', async () => {
  const healthy = editor({ heapUsed: 300 * MB, dirty: false })
  await healthy.checkEngineHeap(); await new Promise(r => setTimeout(r, 0))
  assert.ok(healthy.calls.includes('get_view_position'))
  const high = editor({ heapUsed: 750 * MB })
  await high.checkEngineHeap(); await new Promise(r => setTimeout(r, 0))
  assert.ok(!high.calls.includes('get_view_position'))
  // recovery reloads the last save, so a position taken on unsaved edits could be off by the paragraphs added above it (E review)
  const dirty = editor({ heapUsed: 300 * MB, dirty: true })
  await dirty.checkEngineHeap(); await new Promise(r => setTimeout(r, 0))
  assert.ok(!dirty.calls.includes('get_view_position'), 'not noted on a dirty document')
  assert.match(body('saveDocument'), /this\._lastSavedAt = Date\.now\(\)\n\s+this\.scheduleEngineHeapCheck\(\)\n\s+this\.noteViewPosition\(\)/, 'noted after every confirmed save')
})

test('db#2193: a crash carries the last position of this file; recovery restores view, then caret, then the notice', async () => {
  const v = editor({ dirty: true, _lastSavedAt: Date.now(), _lastViewPosition: { fileId: 7, position: { success: true, paragraph: 1500, offset: 2 } },
    currentRevisionView: () => 'final' })
  v.executor.dispose = () => {}
  await v.onGuestProcessGone('engine aborted')
  assert.deepEqual(v._engineRenewal.position, { success: true, paragraph: 1500, offset: 2 })
  assert.equal(v._engineRenewal.revisionView, 'final')
  const sent = []
  v.executor = { async executeCommand(a, p) { sent.push([a, p]); return { success: true, restored: true } } }
  await v.afterEngineRenewed()
  assert.deepEqual(sent.map(x => x[0]), ['set_revision_view', 'restore_view_position'])
  assert.deepEqual({ ...sent[1][1] }, { success: true, paragraph: 1500, offset: 2, crashed: true, hold: true })
  assert.match(v.engineNotice, /engineRecoveredAt.*engineUnsavedLost/, 'the crash notice is unchanged')
  const other = editor({ _lastViewPosition: { fileId: 99, position: { paragraph: 3 } } })
  other.executor.dispose = () => {}
  await other.onGuestProcessGone('engine aborted')
  assert.equal(other._engineRenewal.position, null, "another file's position is never applied")
})
