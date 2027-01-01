// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#1910：只有「当前用户自己从空白新建的 Word」装载时不开修订；其余一律照旧（worker 默认开）。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'
import { isOwnBlankDraft, draftLoadOptions, resolveCurrentUserId } from '../../src/utils/ownBlankDraft.js'

const BLANK = '{"origin":"blank"}'

test('自己新建的空白稿：不开修订', () => {
  assert.deepEqual(draftLoadOptions({ userId: 7, metaJson: BLANK }, 7), { recordChanges: false })
  assert.deepEqual(draftLoadOptions({ userId: '7', metaJson: BLANK }, 7), { recordChanges: false })
})

test('同事建的空白稿 / 上传来的 / 别的来源元数据 / 身份未知：照旧（不传，worker 默认开）', () => {
  assert.deepEqual(draftLoadOptions({ userId: 8, metaJson: BLANK }, 7), {})
  assert.deepEqual(draftLoadOptions({ userId: 7, metaJson: null }, 7), {})
  assert.deepEqual(draftLoadOptions({ userId: 7, metaJson: '{"sourceUrl":"https://x"}' }, 7), {})
  assert.deepEqual(draftLoadOptions({ userId: 7, metaJson: 'not json' }, 7), {})
  assert.deepEqual(draftLoadOptions({ userId: 7, metaJson: BLANK }, null), {})
  assert.equal(isOwnBlankDraft(null, 7), false)
})

test('当前用户 id：缓存优先，缓存没有再问后端，都没有给 null', async () => {
  assert.equal(await resolveCurrentUserId({ readCached: () => ({ id: 3 }), fetchRemote: async () => ({ id: 9 }) }), 3)
  assert.equal(await resolveCurrentUserId({ readCached: () => null, fetchRemote: async () => ({ id: 9 }) }), 9)
  assert.equal(await resolveCurrentUserId({ readCached: () => ({}), fetchRemote: async () => { throw new Error('offline') } }), null)
})

test('LibreOfficeEditor 两条装载路径都带上这份判定', () => {
  const src = readFileSync(new URL('../../src/components/LibreOfficeEditor.vue', import.meta.url), 'utf8')
  const loads = src.match(/executeCommand\('load_document', \{ bytes, name, authorName[^}]*\}/g) || []
  assert.equal(loads.length, 2, loads.join('\n'))
  for (const call of loads) assert.match(call, /\.\.\.draftOptions/, call)
})

function workerHarness({ recordChanges = false, writer = true, broken = null } = {}) {
  const source = readFileSync(new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url), 'utf8')
  const makeModel = (initial) => {
    let rec = initial
    const writes = []
    return {
      writes,
      get value() { return rec },
      getPropertyValue(name) { if (name === 'RecordChanges' && broken !== 'read') return rec; throw new Error(name) },
      setPropertyValue(name, val) {
        if (broken === 'write') throw new Error('locked')
        if (name === 'RecordChanges') { writes.push(val); if (broken !== 'ignored') rec = val }
      },
    }
  }
  let mode = 'all'
  const results = []
  const model = makeModel(recordChanges)
  const ctx = vm.createContext({
    formatReadOnlyModel: null, inputHeldRefuses: () => false, noteTyped() {}, setTimeout: () => 0, clearTimeout() {}, paintWaiting: null, readShowChangesInMargin: () => false, xModel: model, docSeq: 1, INFLIGHT: {}, CANCELLED: {}, AI_AUTHOR: 'AI WorkDeck', humanAuthor: 'Editor',
    hasParagraphSpanningDeletion: () => false, setRedlineAuthor() {}, log() {}, errStr: String,
    post: (kind, data) => { if (kind === 'result') results.push(data) },
    isWriterDoc: () => writer, isImpressDoc: () => false, revisionViewState: () => ({ mode }), hasAnyRedline: () => true,
    noteRedlinesMayHaveBeenRemoved() {}, releaseRetiredParaRanges() {},
    releaseUno() {}, suspendModifyListener() {}, resumeModifyListener() {}, editGen: 0, agentMayWrite: () => true, editReceipt: () => ({}), textOnlyEdits: 0, textOnlyEditDepth: 0, spanningKeepDepth: 0, keepsSpanningAnswer: () => false, bulkFinalTextPlan: () => null,
    withViewOnlyChange: fn => fn(), applyRevisionView(next) { mode = next; return { mode } },
    ctrl: { getViewCursor: () => ({}) }, paragraphTextOf: () => '',
    REVISION_VIEWS: ['all', 'balloons', 'margin', 'final'], tableFail: message => ({ success: false, message }),
  })
  const guard = source.slice(source.indexOf('const FINAL_TEXT_ACTIONS = '), source.indexOf('\nconst RESOLVE_REVISION_ACTIONS'))
  vm.runInContext(guard + '\nconst EXEC = {};\nconst RESOLVE_REVISION_ACTIONS = new Set();\n', ctx)
  vm.runInContext(source.slice(source.indexOf('function agentAuthor('), source.indexOf('let humanAuthor')), ctx)
  vm.runInContext(source.slice(source.indexOf('function execCommand('), source.indexOf('// ---- message loop')), ctx)
  return {
    ctx,
    model,
    results,
    actions: vm.runInContext('EXEC', ctx),
    dispatch: vm.runInContext('execCommand', ctx),
    cancel: id => { ctx.CANCELLED[id] = true },
    switchDocument: (nextRecordChanges = true) => {
      const next = makeModel(nextRecordChanges)
      ctx.xModel = next
      ctx.docSeq++
      return next
    },
  }
}

test('runTracked: AI 写命令在 RecordChanges=false 时临时打开并在同步/异步/异常后恢复', async () => {
  const h = workerHarness({ recordChanges: false })
  let seenSync = null
  h.actions.insert_at_cursor = () => { seenSync = h.model.value; return { success: true } }
  h.dispatch('sync', 'insert_at_cursor', { __agent: true })
  assert.equal(seenSync, true)
  assert.equal(h.model.value, false)
  assert.deepEqual(h.model.writes, [true, false])

  let finish, seenAsync = null
  h.actions.find_replace = () => {
    seenAsync = h.model.value
    return new Promise(resolve => { finish = resolve })
  }
  h.dispatch('async', 'find_replace', { __agent: true })
  assert.equal(seenAsync, true)
  assert.equal(h.model.value, true, '异步命令未结束前保持开启')
  finish({ success: true })
  for (let i = 0; i < 6; i++) await Promise.resolve()
  assert.equal(h.model.value, false)

  h.actions.replace_selection = () => { throw new Error('boom') }
  h.dispatch('err', 'replace_selection', { __agent: true })
  assert.equal(h.model.value, false, '同步抛错后也必须恢复')
})

test('runTracked: 人类编辑、AI 读命令、豁免命令和非 Writer 文档不碰 RecordChanges', () => {
  const h = workerHarness({ recordChanges: false })
  h.actions.insert_at_cursor = () => ({ success: true })
  h.actions.get_document_text = () => ({ success: true })
  h.actions.set_track_changes = () => ({ success: true })
  h.dispatch('human', 'insert_at_cursor', {})
  h.dispatch('read', 'get_document_text', { __agent: true })
  h.dispatch('toggle', 'set_track_changes', { __agent: true, on: false })
  assert.deepEqual(h.model.writes, [])

  const calc = workerHarness({ recordChanges: false, writer: false })
  calc.actions.insert_at_cursor = () => ({ success: true })
  calc.dispatch('calc', 'insert_at_cursor', { __agent: true })
  assert.deepEqual(calc.model.writes, [])
})

test('runTracked: 排队中被取消的 AI 命令不碰 RecordChanges；异步期间切换文档不关掉新文档的修订', async () => {
  const h = workerHarness({ recordChanges: false })
  let finish
  h.actions.apply_review_edit = () => new Promise(resolve => { finish = resolve })
  h.actions.insert_at_cursor = () => ({ success: true })
  h.dispatch('first', 'apply_review_edit', { __agent: true })
  h.dispatch('queued-cancel', 'insert_at_cursor', { __agent: true })
  h.cancel('queued-cancel')
  assert.deepEqual(h.model.writes, [true])
  finish({ success: true })
  for (let i = 0; i < 10; i++) await Promise.resolve()
  assert.deepEqual(h.model.writes, [true, false], '被取消的排队命令不得再把 RecordChanges 翻成 true')
  assert.equal(h.results.find(r => r.reqId === 'queued-cancel').result.success, false)

  const h2 = workerHarness({ recordChanges: false })
  let finish2
  h2.actions.apply_review_edit = () => new Promise(resolve => { finish2 = resolve })
  h2.dispatch('old-doc', 'apply_review_edit', { __agent: true })
  const nextModel = h2.switchDocument(true)
  finish2({ success: true })
  for (let i = 0; i < 10; i++) await Promise.resolve()
  assert.equal(nextModel.value, true, '旧文档异步命令收尾不能关掉新打开文档的 RecordChanges')
  assert.deepEqual(nextModel.writes, [])
})

// dev-board#2839: when tracked changes cannot be switched on, the AI writes nothing until the lawyer has chosen.
for (const broken of ['write', 'read', 'ignored']) {
  test(`tracked changes cannot be switched on (${broken}): an AI edit writes nothing and says so`, () => {
    const h = workerHarness({ broken })
    let ran = 0
    for (const action of ['insert_at_cursor', 'find_replace', 'stream_insert', 'format_text', 'table_set_cell', 'a_future_write']) {
      h.actions[action] = () => { ran++; return { success: true } }
      h.dispatch(action, action, { __agent: true })
      const { result } = h.results.find(r => r.reqId === action)
      assert.equal(result.success, false, action)
      assert.equal(result.code, 'TRACKING_UNAVAILABLE', action)
      assert.ok(result.message, action)
    }
    assert.equal(ran, 0)
  })
}

test('tracked changes cannot be switched on: reading, comments, the confirmed table deletion and the lawyer\'s own typing still work', () => {
  const h = workerHarness({ broken: 'write' })
  const allowed = ['get_document_text', 'table_read', 'set_selection', 'find_text_locations', 'add_comment', 'add_comment_at_selection', 'reply_comment', 'table_delete_row', 'table_delete_col']
  for (const action of allowed) {
    h.actions[action] = () => ({ success: true })
    h.dispatch(action, action, { __agent: true })
    assert.equal(h.results.find(r => r.reqId === action).result.success, true, action)
  }
  h.actions.insert_at_cursor = () => ({ success: true })
  h.dispatch('human', 'insert_at_cursor', {})
  assert.equal(h.results.find(r => r.reqId === 'human').result.success, true)
})

test('the lawyer\'s answer: "direct" writes and marks the receipt, "comments" allows only comments, "stop" allows only reading', async () => {
  const h = workerHarness({ broken: 'write' })
  const ran = []
  for (const action of ['insert_at_cursor', 'add_comment', 'get_paragraph', 'table_delete_row']) h.actions[action] = () => { ran.push(action); return { success: true } }
  h.actions.find_replace = async () => { ran.push('find_replace'); return { success: true } }
  const send = (id, action, choice) => { h.dispatch(id, action, { __agent: true, __untracked: choice }) }
  const got = id => h.results.find(r => r.reqId === id).result

  send('d1', 'insert_at_cursor', 'direct')
  send('d2', 'find_replace', 'direct')
  for (let i = 0; i < 6; i++) await Promise.resolve()
  assert.equal(got('d1').untracked, true)
  assert.equal(got('d2').untracked, true)
  assert.deepEqual(ran.splice(0), ['insert_at_cursor', 'find_replace'])

  for (const action of ['insert_at_cursor', 'table_delete_row', 'add_comment', 'get_paragraph']) send('c-' + action, action, 'comments')
  assert.deepEqual(ran.splice(0), ['add_comment', 'get_paragraph'])
  assert.equal(got('c-insert_at_cursor').code, 'TRACKING_DECLINED')

  for (const action of ['insert_at_cursor', 'table_delete_row', 'add_comment', 'get_paragraph']) send('s-' + action, action, 'stop')
  assert.deepEqual(ran.splice(0), ['get_paragraph'])
  assert.equal(got('s-add_comment').code, 'TRACKING_DECLINED')
})

test('"direct" does not switch tracking off where it works: the edit is tracked and the receipt is not marked', () => {
  const h = workerHarness({ recordChanges: false })
  let seen = null
  h.actions.insert_at_cursor = () => { seen = h.model.value; return { success: true } }
  h.dispatch('x', 'insert_at_cursor', { __agent: true, __untracked: 'direct' })
  assert.equal(seen, true)
  assert.equal(h.results[0].result.untracked, undefined)
})

// The commands themselves, cut out of the worker: a stand-in would hide a second, unguarded switch inside them.
const WORKER = readFileSync(new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url), 'utf8')
const EDITS = ['find_replace', 'replace_nth_match', 'delete_match', 'delete_text', 'modify_paragraph', 'replace_at_position']
function realEdits(h) {
  const cut = (from, to) => WORKER.slice(WORKER.indexOf(from), WORKER.indexOf(to, WORKER.indexOf(from)) + to.length)
  const doc = { text: '三十日', recordedAt: [] }
  const hit = { getString: () => doc.text, setString(v) { doc.text = v; doc.recordedAt.push(h.model.value) } }
  Object.assign(h.model, {
    createSearchDescriptor: () => ({ setSearchString() {}, setPropertyValue() {} }),
    findFirst: () => hit, findNext: () => null, findAll: () => ({ getCount: () => 1, getByIndex: () => hit }),
    getUndoManager: () => ({ enterUndoContext() {}, leaveUndoContext() {} }),
  })
  let hidden = false
  Object.assign(h.ctx, {
    tableCellOf: () => null,   // dev-board#3097: no table in this fixture
    isCalcDoc: () => false, layoutHidesChanges: () => hidden, setLayoutShowChanges(on) { hidden = !on }, finalViewTracked: () => false, replaceAllIsSingleBlock: () => false, selectVisibly: () => true,
    lockModel() {}, unlockModel() {}, invalidateParaIndex() {}, paraAt: () => hit, anchorRange: () => hit, anchorEditError: () => null,
    ANCHOR_PREFIX: '__ai_anchor_', finalParagraphTextOf: () => doc.text, rangeCrossesHiddenDeletion: () => false, applyMinimalRedline: () => false, newTextReadable() {},
  })
  vm.runInContext(cut('function recordChangesOn(', '\n}\n') + cut('function writeRangeTracked(', '\n}\n') + cut('function inUndoStep(', '\n}\n') + cut('function writeRangeTrackedStep(', '\n}\n'), h.ctx)
  for (const name of EDITS) {
    const from = new RegExp(`\\n  (?:async )?${name}\\(p\\) \\{`).exec(WORKER)
    assert.ok(from, name)
    h.actions[name] = vm.runInContext('({' + WORKER.slice(from.index, WORKER.indexOf('\n  },', from.index)) + '\n  }})', h.ctx)[name]
  }
  return doc
}
const ARGS = { findText: '三十日', text: '三十日', replaceText: '十五日', newText: '十五日', anchor: 'a' }

function assertUnconfirmed(got) {
  assert.equal(got.recordChanges, null, JSON.stringify(got))
  assert.equal(got.untracked, undefined, JSON.stringify(got))
  assert.match(got.trackingNote, /could not be confirmed/)
}

for (const name of EDITS) {
  for (const broken of ['write', 'read', 'ignored']) {
    test(`"direct" really writes with ${name} when the switch fails (${broken}), and nothing is written before the answer`, async () => {
      const h = workerHarness({ broken })
      const doc = realEdits(h)
      const send = async (id, choice) => {
        h.dispatch(id, name, { ...ARGS, __agent: true, __untracked: choice })
        for (let i = 0; i < 20; i++) await Promise.resolve()
        return h.results.find(r => r.reqId === id).result
      }
      const before = await send('before')
      assert.equal(before.code, 'TRACKING_UNAVAILABLE', JSON.stringify(before))
      assert.equal((await send('stop', 'stop')).code, 'TRACKING_DECLINED')
      assert.equal(doc.text, '三十日')
      const got = await send('direct', 'direct')
      assert.equal(got.success, true, JSON.stringify(got))
      // "edit directly" is permission, not proof: a switch that cannot be read says nothing about the mark
      if (broken === 'read') assertUnconfirmed(got)
      else assert.deepEqual([got.recordChanges, got.untracked], [false, true])
      assert.equal(doc.text, name.startsWith('delete') ? '' : '十五日')
    })
  }
  test(`${name}: the AI's edit and the lawyer's own are both recorded where the switch works`, async () => {
    for (const p of [{ __agent: true }, { __agent: true, __untracked: 'direct' }, {}]) {
      const h = workerHarness()
      const doc = realEdits(h)
      h.dispatch('x', name, { ...ARGS, ...p })
      for (let i = 0; i < 20; i++) await Promise.resolve()
      assert.equal(h.results[0].result.success, true, JSON.stringify(h.results[0]))
      assert.equal(h.results[0].result.untracked, undefined)
      assert.deepEqual(doc.recordedAt, [true])
    }
  })
}

// dev-board#2851: the receipt must not say "tracked" and "untracked" at once.
for (const wholeAtOnce of [false, true]) {
  const how = wholeAtOnce ? 'all at once' : 'hit by hit'
  const run = async (harness, params) => {
    const h = workerHarness(harness)
    realEdits(h)
    h.ctx.replaceAllIsSingleBlock = () => wholeAtOnce
    h.ctx.nativeTrackedReplaceAll = () => ({ n: 1 })
    h.dispatch('x', 'find_replace', { ...ARGS, ...params })
    for (let i = 0; i < 20; i++) await Promise.resolve()
    return h.results[0].result
  }
  test(`find_replace (${how}): the receipt says the edit was recorded only when it was`, async () => {
    for (const broken of ['write', 'ignored']) {
      const got = await run({ broken }, { __agent: true, __untracked: 'direct' })
      assert.equal(got.untracked, true, broken)
      assert.equal(got.recordChanges, false, broken)
    }
    for (const recordChanges of [true, false]) assertUnconfirmed(await run({ broken: 'read', recordChanges }, { __agent: true, __untracked: 'direct' }))
    for (const p of [{ __agent: true }, {}]) {
      const got = await run({}, p)
      assert.equal(got.recordChanges, true)
      assert.equal(got.untracked, undefined)
    }
  })
}

// dev-board#2851: "off" is written back only when "off" was really read.
test('runTracked: a switch that could not be read is left as it was, also after an async edit or an error', async () => {
  const h = workerHarness({ recordChanges: true, broken: 'read' })
  h.actions.insert_at_cursor = () => ({ success: true })
  h.actions.find_replace = async () => ({ success: true })
  h.actions.replace_selection = () => { throw new Error('boom') }
  for (const action of ['insert_at_cursor', 'find_replace', 'replace_selection']) {
    h.dispatch(action, action, { __agent: true, __untracked: 'direct' })
    for (let i = 0; i < 6; i++) await Promise.resolve()
    assert.deepEqual(h.model.writes, [], action)
  }
  assert.equal(h.model.value, true)
})

// dev-board#2851, review: three states (tracked, not tracked, could not be confirmed), read in the document that was
// written, at the time of writing.
const settle = async () => { for (let i = 0; i < 80; i++) await Promise.resolve() }
const DIRECT = { ...ARGS, __agent: true, __untracked: 'direct' }

test('receipt: tracking really on but unreadable is "could not be confirmed", never "not tracked"', async () => {
  const h = workerHarness({ recordChanges: true, broken: 'read' })
  const doc = realEdits(h)
  h.dispatch('x', 'find_replace', DIRECT)
  await settle()
  assert.deepEqual(doc.recordedAt, [true])
  assertUnconfirmed(h.results[0].result)
})

test('receipt: one failed read before the edit does not make a tracked edit both tracked and untracked', async () => {
  for (const name of EDITS) {
    const h = workerHarness({ recordChanges: true })
    realEdits(h)
    let calls = 0
    h.model.getPropertyValue = () => { if (++calls === 1) throw new Error('transient read failure'); return true }
    h.dispatch('x', name, DIRECT)
    await settle()
    const got = h.results[0].result
    assert.equal(got.success, true, JSON.stringify(got))
    assert.equal(got.untracked, undefined, name)
    assert.notEqual(got.recordChanges, false, name)
  }
})

// 60 hits, cancelled after the first batch of 30; between() runs at that point
async function sixty(h, doc, between, params = DIRECT, cancel = true) {
  const hit = h.model.findFirst()
  h.model.findAll = () => ({ getCount: () => 60, getByIndex: () => hit })
  h.ctx.postProgress = () => {}
  h.ctx.batchBreak = async () => { between(); return cancel }
  h.dispatch('x', 'find_replace', params)
  await settle()
  assert.equal(doc.recordedAt.length, cancel ? 30 : 60)
  return h.results[0].result
}

test('receipt: it describes the document that was written, not the one open at the end', async () => {
  for (const params of [DIRECT, ARGS]) {
    let h = workerHarness({ recordChanges: true })
    let got = await sixty(h, realEdits(h), () => h.switchDocument(false), params)
    assert.equal(got.recordChanges, true)
    assert.equal(got.untracked, undefined)
  }
  const h = workerHarness({ broken: 'write' })
  const got = await sixty(h, realEdits(h), () => h.switchDocument(true))
  assert.deepEqual([got.recordChanges, got.untracked], [false, true])
})

test('receipt: when only part of the changes is confirmed, it says how many', async () => {
  let h = workerHarness({ recordChanges: true })
  let got = await sixty(h, realEdits(h), () => { h.model.getPropertyValue = () => { throw new Error('gone') } }, DIRECT, false)
  assert.equal(got.replaced, 60)
  assert.equal(got.recordChanges, null)
  assert.equal(got.untracked, undefined)
  assert.match(got.trackingNote, /30 of the 60 .*tracked.*0 .*without.*30 .*could not be confirmed/)

  h = workerHarness({ recordChanges: true })
  got = await sixty(h, realEdits(h), () => { h.ctx.xModel.setPropertyValue('RecordChanges', false) }, DIRECT, false)
  assert.equal(got.recordChanges, null)
  assert.equal(got.untracked, undefined)
  assert.match(got.trackingNote, /30 of the 60 .*tracked.*30 .*without.*0 .*could not be confirmed/)
})

test('receipt: an async edit is called tracked only when that was read before and after it', async () => {
  const run = async (between) => {
    const h = workerHarness({ recordChanges: true })
    let finish
    h.actions.apply_house_style = () => new Promise((resolve) => { finish = resolve })
    h.dispatch('x', 'apply_house_style', { __agent: true, __untracked: 'direct' })
    between(h)
    finish({ success: true })
    await settle()
    return h.results[0].result
  }
  assert.deepEqual(await run(() => {}), { success: true })
  assert.deepEqual(await run((h) => h.switchDocument(false)), { success: true })
  assertUnconfirmed(await run((h) => { h.model.getPropertyValue = () => { throw new Error('closed') } }))
  assertUnconfirmed(await run((h) => h.model.setPropertyValue('RecordChanges', false)))
})

test('receipt: nothing replaced means nothing is said to be written without a mark', async () => {
  const h = workerHarness({ broken: 'read' })
  realEdits(h)
  h.model.findAll = () => ({ getCount: () => 0 })
  h.dispatch('x', 'find_replace', DIRECT)
  await settle()
  const got = h.results[0].result
  assert.deepEqual([got.replaced, got.recordChanges, got.untracked, got.trackingNote], [0, null, undefined, undefined])
})

test('runTracked: tracking that was on stays on after an async error and a document switch', async () => {
  const h = workerHarness({ recordChanges: true })
  let fail
  h.actions.find_replace = () => new Promise((_, reject) => { fail = reject })
  h.dispatch('x', 'find_replace', { __agent: true })
  const other = h.switchDocument(true)
  fail(new Error('synthetic failure'))
  await settle()
  assert.deepEqual([h.model.value, other.value, h.model.writes, other.writes], [true, true, [], []])
})
