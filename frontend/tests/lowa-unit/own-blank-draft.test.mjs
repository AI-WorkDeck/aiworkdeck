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
    xModel: model, docSeq: 1, INFLIGHT: {}, CANCELLED: {}, AI_AUTHOR: 'AI WorkDeck', humanAuthor: 'Editor',
    hasParagraphSpanningDeletion: () => false, setRedlineAuthor() {}, log() {}, errStr: String,
    post: (kind, data) => { if (kind === 'result') results.push(data) },
    isWriterDoc: () => writer, isImpressDoc: () => false, revisionViewState: () => ({ mode }), hasAnyRedline: () => true,
    noteRedlinesMayHaveBeenRemoved() {}, releaseRetiredParaRanges() {},
    suspendModifyListener() {}, resumeModifyListener() {}, editGen: 0, agentMayWrite: () => true, editReceipt: () => ({}), textOnlyEdits: 0, textOnlyEditDepth: 0, spanningKeepDepth: 0, keepsSpanningAnswer: () => false, bulkFinalTextPlan: () => null,
    withViewOnlyChange: fn => fn(), applyRevisionView(next) { mode = next; return { mode } },
    ctrl: { getViewCursor: () => ({}) }, paragraphTextOf: () => '',
    REVISION_VIEWS: ['all', 'balloons', 'margin', 'final'], tableFail: message => ({ success: false, message }),
  })
  const guard = source.slice(source.indexOf('const FINAL_TEXT_ACTIONS = '), source.indexOf('\nconst RESOLVE_REVISION_ACTIONS'))
  vm.runInContext(guard + '\nconst EXEC = {};\nconst RESOLVE_REVISION_ACTIONS = new Set();\n', ctx)
  vm.runInContext(source.slice(source.indexOf('function agentAuthor('), source.indexOf('let humanAuthor')), ctx)
  vm.runInContext(source.slice(source.indexOf('function execCommand('), source.indexOf('// ---- message loop')), ctx)
  return {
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
