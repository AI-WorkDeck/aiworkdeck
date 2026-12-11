// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// #66 PR-B：自建工具条黄金路径「接受/拒绝当前 + 全部」接线锁。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createLibreOfficeExecutor } from '../../src/composables/libreofficeExecutorClient.js'
import zh from '../../src/locales/zh-CN/editor.js'
import en from '../../src/locales/en-US/editor.js'

const TOOLBAR = readFileSync(new URL('../../src/components/EditorToolbar.vue', import.meta.url), 'utf8')
const WORKER = readFileSync(new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url), 'utf8')

const I18N_KEYS = [
  'acceptCurrent', 'acceptCurrentShort', 'rejectCurrent', 'rejectCurrentShort',
  'acceptAll', 'acceptAllShort', 'rejectAll', 'rejectAllShort',
  'resolveCurrentFailed', 'resolveAllFailed',
]

test('zh/en toolbar 修订处置键对齐', () => {
  for (const k of I18N_KEYS) {
    assert.equal(typeof zh.toolbar[k], 'string', `zh missing toolbar.${k}`)
    assert.equal(typeof en.toolbar[k], 'string', `en missing toolbar.${k}`)
    assert.ok(zh.toolbar[k].trim(), `zh toolbar.${k} empty`)
    assert.ok(en.toolbar[k].trim(), `en toolbar.${k} empty`)
  }
})

test('工具条挂四颗处置钮并走 i18n', () => {
  assert.match(TOOLBAR, /@tap\.stop="resolveAtCursor\('accept'\)"/)
  assert.match(TOOLBAR, /@tap\.stop="resolveAtCursor\('reject'\)"/)
  assert.match(TOOLBAR, /@tap\.stop="resolveAllRevisions\('accept'\)"/)
  assert.match(TOOLBAR, /@tap\.stop="resolveAllRevisions\('reject'\)"/)
  assert.match(TOOLBAR, /\$t\('editor\.toolbar\.acceptCurrentShort'\)/)
  assert.match(TOOLBAR, /\$t\('editor\.toolbar\.rejectCurrentShort'\)/)
  assert.match(TOOLBAR, /\$t\('editor\.toolbar\.acceptAllShort'\)/)
  assert.match(TOOLBAR, /\$t\('editor\.toolbar\.rejectAllShort'\)/)
})

test('工具条方法调用 worker 原语', () => {
  // dev-board#2253: the at-cursor call goes through resolveAtCursorPress (two-press protocol).
  assert.match(readFileSync(new URL('../../src/utils/revisionAtCursor.js', import.meta.url), 'utf8'), /call\('resolve_revision_at_cursor'/)
  assert.match(TOOLBAR, /import \{ resolveAtCursorPress \} from '@\/utils\/revisionAtCursor\.js'/)
  assert.match(TOOLBAR, /resolve_all_revisions/)
  assert.match(TOOLBAR, /async resolveAtCursor\(action\)/)
  assert.match(TOOLBAR, /async resolveAllRevisions\(action\)/)
})

test('worker 提供 at-cursor 原语并纳入修订处置守卫', () => {
  assert.match(WORKER, /function revisionIndexAtCursor\(/)
  assert.match(WORKER, /resolve_revision_at_cursor\(p\)/)
  assert.match(WORKER, /RESOLVE_REVISION_ACTIONS = new Set\(\[[^\]]*resolve_revision_at_cursor/)
})

test('接受/拒绝当前能经过真实 executor 白名单到达 worker port', async () => {
  let listener
  const sent = []
  const executor = createLibreOfficeExecutor()
  executor.connect({
    addEventListener: (_type, fn) => { listener = fn },
    start() {},
    postMessage(message) {
      sent.push(message)
      listener({ data: { cmd: 'result', reqId: message.reqId,
        result: { success: true, action: message.params.action, remaining: 1 } } })
    },
  })
  for (const action of ['accept', 'reject']) {
    const result = await executor.executeCommand('resolve_revision_at_cursor', { action })
    assert.equal(result.success, true, result.message)
    assert.equal(result.action, action)
    assert.equal(result.remaining, 1)
  }
  assert.deepEqual(sent.map(message => [message.action, message.params]), [
    ['resolve_revision_at_cursor', { action: 'accept' }],
    ['resolve_revision_at_cursor', { action: 'reject' }],
  ], '不能用全部接受/拒绝替代当前光标处置')
  const unknown = await executor.executeCommand('resolve_revision_at_cursor_typo', { action: 'accept' })
  assert.equal(unknown.success, false)
  assert.match(unknown.message, /Unknown action/)
  assert.equal(sent.length, 2, '未知动作仍然在客户端拦截')
})

test('当前修订命中：严格相交才算 hit，端点贴合是 touch，往后首个是 after；兼容反向原生端点与跨 story', () => {
  const source = WORKER.slice(WORKER.indexOf('function revisionIndexAtCursor()'), WORKER.indexOf('function selectionTouchesDeletion('))
  const locate = new Function('ctrl', 'xModel', source + '; return revisionIndexAtCursor()')
  const text = { compareRegionStarts: (a, b) => Math.sign(b - a) }
  // [start, end, identifier, type]; a's native endpoints are reversed (r5); d is zero-width (a deletion in Margin view).
  const ranges = [[4, 2, 'a', 'Delete'], [10, 12, 'b', 'Insert'], [12, 15, 'c', 'Delete'], [18, 18, 'd', 'Delete']]
  const e = (index) => ({ index, identifier: ranges[index][2], type: ranges[index][3] })
  const a = e(0), b = e(1), c = e(2), d = e(3)
  // dev-board#2253 review: a caret that only touches an endpoint is never a hit (P4 offset 0 next to P3's mark deletion).
  for (const [start, end, hit, touch, after] of [
    [1, 1, null, null, a],
    [2, 2, null, a, b],      // caret at the start of a
    [3, 3, a, null, null],   // strictly inside
    [4, 4, null, a, b],      // caret at the end of a
    [5, 9, null, null, b],
    [3, 11, a, null, null],  // selection overlapping a
    [11, 11, b, null, null],
    [12, 12, null, b, d],    // join point of b and c: the first touching one, never resolved on press 1
    [18, 18, null, d, null], // caret on a zero-width change
    [13, 20, c, null, null],
    [17, 19, d, null, null], // selection around a zero-width change
    [19, 19, null, null, null],
  ]) {
    const ctrl = { getViewCursor: () => ({ getText: () => text, getStart: () => start, getEnd: () => end }) }
    const xModel = { getRedlines: () => ({ createEnumeration: () => {
      let next = 0
      return { hasMoreElements: () => next < ranges.length, nextElement: () => {
        const range = ranges[next++]
        return { getPropertyValue: name => ({ RedlineStart: range[0], RedlineEnd: range[1], RedlineIdentifier: range[2], RedlineType: range[3] })[name] }
      } }
    } }) }
    assert.deepEqual(locate(ctrl, xModel), { hit, touch, after }, `selection [${start}, ${end}]`)
  }
  // 跨 story（正文光标 → 表格单元格内修订）：回退按表格锚点与正文光标顺序定位为 after
  const crossCtrl = { getViewCursor: () => ({ getText: () => ({ compareRegionStarts() { throw new Error('cross-story') } }), getStart: () => 2, getEnd: () => 2 }) }
  const crossModel = {
    getText: () => text,
    getRedlines: () => ({ createEnumeration: () => {
      let done = false
      return {
        hasMoreElements: () => !done,
        nextElement: () => {
          done = true
          return {
            getPropertyValue: name => name === 'RedlineStart'
              ? { getPropertyValue: prop => prop === 'TextTable' ? { getAnchor: () => ({ getStart: () => 5, getEnd: () => 8 }) } : null }
              : name === 'RedlineIdentifier' ? 't' : name === 'RedlineType' ? 'Insert' : 8,
          }
        },
      }
    } }),
  }
  assert.deepEqual(locate(crossCtrl, crossModel), { hit: null, touch: null, after: { index: 0, identifier: 't', type: 'Insert' } }, 'cross-story table revision after body cursor')
})

// dev-board#2253: the worker command's decision, with the native calls stubbed.
test('resolve_revision_at_cursor：hit 一次处置；touch/after 只选中并回传 identifier；第二次按 identifier 处置；最终稿拒绝隐藏删除', () => {
  const body = WORKER.slice(WORKER.indexOf('  resolve_revision_at_cursor(p) {'), WORKER.indexOf('  // 逐条处置。**光标摆放是硬要求**'))
  const make = (found) => {
    const calls = []
    const EXEC = new Function('revisionIndexAtCursor', 'redlineAt', 'selectRedlineRange', 'tableFail', 'calls',
      'const EXEC = {' + body + ' resolve_revision(p) { calls.push(["resolve", p]); return { success: true, index: p.index } } }; return EXEC')(
      () => found, (i) => ({ i }), (r) => { calls.push(['select', r.i]); return true }, (m) => ({ success: false, message: m }), calls)
    return { EXEC, calls }
  }
  const a = { index: 0, identifier: 'a', type: 'Delete' }, b = { index: 1, identifier: 'b', type: 'Insert' }
  let { EXEC, calls } = make({ hit: b, touch: null, after: null })
  assert.equal(EXEC.resolve_revision_at_cursor({ action: 'reject' }).success, true)
  assert.deepEqual(calls, [['resolve', { index: 1, action: 'reject', expectedRevisions: [{ identifier: 'b' }] }]], 'hit: resolved at once, pinned to its identifier')
  ;({ EXEC, calls } = make({ hit: null, touch: a, after: b }))
  const r1 = EXEC.resolve_revision_at_cursor({ action: 'reject' })
  assert.deepEqual([r1.success, r1.code, r1.identifier, calls], [false, 'MOVED_TO_NEXT_REVISION', 'a', [['select', 0]]], 'touch: press 1 only selects the touching change')
  calls.length = 0
  assert.equal(EXEC.resolve_revision_at_cursor({ action: 'reject', expectedIdentifier: 'a' }).success, true)
  assert.deepEqual(calls, [['resolve', { index: 0, action: 'reject', expectedRevisions: [{ identifier: 'a' }] }]], 'press 2 resolves the change press 1 selected')
  ;({ EXEC, calls } = make({ hit: null, touch: null, after: b }))
  const moved = EXEC.resolve_revision_at_cursor({ action: 'accept', expectedIdentifier: 'a' })
  assert.deepEqual([moved.code, moved.identifier, calls], ['MOVED_TO_NEXT_REVISION', 'b', [['select', 1]]], 'press 2 after the caret moved off the selected change: select again, resolve nothing')
  ;({ EXEC, calls } = make({ hit: b, touch: a, after: null }))
  EXEC.resolve_revision_at_cursor({ action: 'accept', expectedIdentifier: 'a' })
  assert.deepEqual(calls.map(c => c[1].index), [0], 'the expected change wins over another hit')
  ;({ EXEC, calls } = make({ hit: null, touch: a, after: b }))
  const hidden = EXEC.resolve_revision_at_cursor({ action: 'reject', __revisionViewBefore: 'final' })
  assert.deepEqual([hidden.code, calls], ['HIDDEN_IN_FINAL_VIEW', []], 'Final view: a hidden deletion is neither selected nor resolved')
  ;({ EXEC, calls } = make({ hit: a, touch: null, after: null }))
  assert.equal(EXEC.resolve_revision_at_cursor({ action: 'reject', __revisionViewBefore: 'final' }).code, 'HIDDEN_IN_FINAL_VIEW')
  ;({ EXEC, calls } = make({ hit: null, touch: null, after: b }))
  assert.equal(EXEC.resolve_revision_at_cursor({ action: 'reject', __revisionViewBefore: 'final' }).code, 'MOVED_TO_NEXT_REVISION', 'Final view: an insertion is visible text, it is selected as usual')
  ;({ EXEC, calls } = make({ hit: null, touch: null, after: null }))
  assert.equal(EXEC.resolve_revision_at_cursor({ action: 'accept' }).code, 'NO_REVISION_AT_CURSOR')
})

test('工具条两次按下：第一次的 identifier 随第二次发回；toast 按 code 取 i18n 键', async () => {
  const { resolveAtCursorPress } = await import('../../src/utils/revisionAtCursor.js')
  const sent = []
  const reply = (r) => async (action, params) => { sent.push([action, params]); return r }
  let step = await resolveAtCursorPress(reply({ success: false, code: 'MOVED_TO_NEXT_REVISION', identifier: 'x', message: '已选中' }), 'reject', null)
  assert.deepEqual([step.pending, step.toastKey, step.message], ['x', 'editor.toolbar.resolveCurrentMovedToNext', null])
  step = await resolveAtCursorPress(reply({ success: true, remaining: 0 }), 'reject', step.pending)
  assert.deepEqual([step.pending, step.toastKey], [null, null])
  assert.deepEqual(sent, [['resolve_revision_at_cursor', { action: 'reject' }], ['resolve_revision_at_cursor', { action: 'reject', expectedIdentifier: 'x' }]])
  step = await resolveAtCursorPress(reply({ success: false, code: 'HIDDEN_IN_FINAL_VIEW', message: '看不到' }), 'reject', null)
  assert.deepEqual([step.pending, step.toastKey], [null, 'editor.toolbar.resolveCurrentHiddenInFinal'])
  step = await resolveAtCursorPress(reply({ success: false, code: 'NO_REVISION_AT_CURSOR', message: '光标处没有修订' }), 'accept', 'stale')
  assert.deepEqual([step.pending, step.toastKey], [null, 'editor.toolbar.resolveCurrentFailed'], 'a failed press drops the pending identifier')
  step = await resolveAtCursorPress(reply({ success: false, message: '文档为只读状态' }), 'accept', null)
  assert.deepEqual([step.toastKey, step.message], [null, '文档为只读状态'], 'other failures show the worker message')
  for (const key of ['resolveCurrentMovedToNext', 'resolveCurrentHiddenInFinal', 'resolveCurrentFailed']) {
    assert.ok(zh.toolbar[key] && en.toolbar[key], key)
  }
  assert.match(TOOLBAR, /resolveAtCursorPress\(\(a, p\) => this\.call\(a, p\), action, this\.pendingResolveIdentifier\)/)
})

// Review must-fix 2 (dev-board#2253): in the margin views a resolution runs inline and its undo entry must be
// remembered whenever the undo stack changed, even if the call reports failure (a missed dispatch can leave a stray
// empty insertion); a select-only press leaves no entry and must not be remembered.
test('runRevisionResolution：页边视图下撤销栈顶变了就记 inline undo，不看返回值', () => {
  const src = WORKER.slice(WORKER.indexOf('function runRevisionResolution('), WORKER.indexOf('function execCommand('))
  const run = (fnResult, stackGrows) => {
    let titles = ['old'], remembered = 0
    const p = { action: 'reject' }
    const runner = new Function('h', `const { isWriterDoc, isReviewWritable, readShowChangesInMargin, readShowChanges, revisionViewState,
      withViewOnlyChange, applyRevisionView, xModel, topUndoEntry, sameUndoEntry, rememberInlineUndo, tableFail } = h; ${src}; return runRevisionResolution`)({
      isWriterDoc: () => true, isReviewWritable: () => true, readShowChangesInMargin: () => true, readShowChanges: () => true,
      revisionViewState: () => ({ mode: 'margin' }), withViewOnlyChange: (f) => f(), applyRevisionView() {},
      xModel: { refresh() {}, getUndoManager: () => ({}) },
      topUndoEntry: () => ({ depth: titles.length, title: titles[0] }),
      sameUndoEntry: (a, b) => a.depth === b.depth && a.title === b.title,
      rememberInlineUndo: () => { remembered++ }, tableFail: (m) => ({ success: false, message: m }),
    })
    const result = runner(() => { if (stackGrows) titles = ['Reject', ...titles]; return fnResult }, p, 'resolve_revision_at_cursor')
    return { result, remembered, view: p.__revisionViewBefore }
  }
  assert.equal(run({ success: false, message: '修订未被处置' }, true).remembered, 1, 'failed dispatch that left an entry: remembered')
  assert.equal(run({ success: false, code: 'MOVED_TO_NEXT_REVISION' }, false).remembered, 0, 'select-only press: nothing remembered')
  assert.equal(run({ success: true }, true).remembered, 1, 'resolution: remembered')
  assert.equal(run({ success: true }, false).remembered, 1, 'resolution at the undo limit (stack top looks unchanged): still remembered')
  assert.equal(run({ success: true }, true).view, 'margin', 'the user view is handed to the command')
})
