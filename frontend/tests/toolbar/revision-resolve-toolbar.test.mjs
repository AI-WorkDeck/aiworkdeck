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
  assert.match(TOOLBAR, /import \{ resolveAtCursorPress, pressTooSoon \} from '@\/utils\/revisionAtCursor\.js'/)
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

test('当前修订命中：严格相交才算 hit，端点贴合的全部记入 touches，往后首个是 after；兼容反向原生端点与跨 story', () => {
  const source = WORKER.slice(WORKER.indexOf('function revisionIndexAtCursor()'), WORKER.indexOf('function selectionTouchesDeletion('))
  const locate = new Function('ctrl', 'xModel', 'tableCellSelection = () => false', source + '; return revisionIndexAtCursor()')
  const text = { compareRegionStarts: (a, b) => Math.sign(b - a) }
  // [start, end, identifier, type, author]; a's native endpoints are reversed (r5); d is zero-width (Margin deletion).
  const ranges = [[4, 2, 'a', 'Delete', 'B'], [10, 12, 'b', 'Insert', 'A'], [12, 15, 'c', 'Delete', 'B'], [18, 18, 'd', 'Delete', 'me']]
  const e = (index) => ({ index, identifier: ranges[index][2], type: ranges[index][3], author: ranges[index][4] })
  const a = e(0), b = e(1), c = e(2), d = e(3)
  // dev-board#2253 review: a caret that only touches an endpoint is never a hit (P4 offset 0 next to P3's mark deletion);
  // review r2 S2: every touching change is listed, not only the first.
  // dev-board#2257: a selection lists every change it overlaps (hits); a caret has at most the one it is in.
  for (const [start, end, hit, touches, after, hits = hit ? [hit] : []] of [
    [1, 1, null, [], a],
    [2, 2, null, [a], b],     // caret at the start of a
    [3, 3, a, [], null],      // strictly inside
    [4, 4, null, [a], b],     // caret at the end of a
    [5, 9, null, [], b],
    [3, 11, a, [], c, [a, b]],  // selection overlapping a and b
    [11, 11, b, [], null],
    [12, 12, null, [b, c], d],// join point of b and c: both touch
    [18, 18, null, [d], null],// caret on a zero-width change
    [13, 20, c, [], null, [c, d]],
    [17, 19, d, [], null],    // selection around a zero-width change
    [19, 19, null, [], null],
  ]) {
    const ctrl = { getViewCursor: () => ({ getText: () => text, getStart: () => start, getEnd: () => end, isCollapsed: () => start === end }) }
    const xModel = { getRedlines: () => ({ createEnumeration: () => {
      let next = 0
      return { hasMoreElements: () => next < ranges.length, nextElement: () => {
        const range = ranges[next++]
        return { getPropertyValue: name => ({ RedlineStart: range[0], RedlineEnd: range[1], RedlineIdentifier: range[2], RedlineType: range[3], RedlineAuthor: range[4] })[name] }
      } }
    } }) }
    assert.deepEqual(locate(ctrl, xModel), { hit, hits, touches, after }, `selection [${start}, ${end}]`)
  }
  // 跨 story（正文光标 → 表格单元格内修订）：回退按表格锚点与正文光标顺序定位为 after
  const crossCtrl = { getViewCursor: () => ({ getText: () => ({ compareRegionStarts() { throw new Error('cross-story') } }), getStart: () => 2, getEnd: () => 2, isCollapsed: () => true }) }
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
              : ({ RedlineIdentifier: 't', RedlineType: 'Insert', RedlineAuthor: 'A' })[name] ?? 8,
          }
        },
      }
    } }),
  }
  assert.deepEqual(locate(crossCtrl, crossModel), { hit: null, hits: [], touches: [], after: { index: 0, identifier: 't', type: 'Insert', author: 'A' } }, 'cross-story table revision after body cursor')
})

// dev-board#2253: the worker command's decision, with the native calls stubbed. `__atCursorConfirmed` is what
// runRevisionResolution hands over when the previous press's change, caret, undo top and document are unchanged.
test('resolve_revision_at_cursor：hit 永远优先；touch/after 只选中；确认后才处置；自己唯一的贴合修订一次处置；最终稿拒绝隐藏删除', () => {
  const body = WORKER.slice(WORKER.indexOf('  resolve_revision_at_cursor(p) {'), WORKER.indexOf('  // 逐条处置。**光标摆放是硬要求**'))
  const token = WORKER.slice(WORKER.indexOf('function atCursorToken('), WORKER.indexOf('function atCursorState('))
  const make = (found, me = 'me') => {
    const calls = []
    const EXEC = new Function('revisionIndexAtCursor', 'redlineAt', 'selectRedlineRange', 'tableFail', 'calls', 'humanAuthor',
      token + '; const EXEC = {' + body + ' resolve_revision(p) { calls.push(["resolve", p]); return { success: true, index: p.index } } }; return EXEC')(
      () => ({ hits: found.hit ? [found.hit] : [], ...found }), (i) => ({ i }), (r) => { calls.push(['select', r.i]); return true }, (m) => ({ success: false, message: m }), calls, me)
    return { EXEC, calls }
  }
  const X = { index: 0, identifier: 'x', type: 'Delete', author: 'B' }, Y = { index: 1, identifier: 'y', type: 'Insert', author: 'A' }
  const mine = { index: 2, identifier: 'm', type: 'Insert', author: 'me' }, noId = { index: 3, identifier: '', type: 'Delete', author: 'B' }
  const resolved = (calls) => calls.filter(c => c[0] === 'resolve').map(c => c[1].index)
  let { EXEC, calls } = make({ hit: Y, touches: [X], after: null })
  EXEC.resolve_revision_at_cursor({ action: 'reject', __atCursorConfirmed: 'x', expectedIdentifier: 'x' })
  assert.deepEqual(calls, [['resolve', { index: 1, action: 'reject', expectedRevisions: [{ identifier: 'y' }] }]], 'review r2 M1: a strict hit wins over the confirmed press-1 change')
  ;({ EXEC, calls } = make({ hit: null, touches: [X, Y], after: null }))
  const r1 = EXEC.resolve_revision_at_cursor({ action: 'reject' })
  assert.deepEqual([r1.success, r1.code, r1.identifier, r1.author, calls], [false, 'MOVED_TO_NEXT_REVISION', 'x', 'B', [['select', 0]]], 'touch: press 1 only selects the first touching change')
  ;({ EXEC, calls } = make({ hit: null, touches: [X, Y], after: null }))
  EXEC.resolve_revision_at_cursor({ action: 'reject', __atCursorConfirmed: 'y', expectedIdentifier: 'y' })
  assert.deepEqual(resolved(calls), [1], 'review r2 S2: a confirmed change is found among all touching changes')
  ;({ EXEC, calls } = make({ hit: null, touches: [X], after: null }))
  EXEC.resolve_revision_at_cursor({ action: 'reject', __atCursorConfirmed: 'x' })
  assert.deepEqual(resolved(calls), [0], 'review r2 S1: a caller without expectedIdentifier confirms with the same second call')
  ;({ EXEC, calls } = make({ hit: null, touches: [X], after: null }))
  assert.equal(EXEC.resolve_revision_at_cursor({ action: 'reject', expectedIdentifier: 'x' }).code, 'MOVED_TO_NEXT_REVISION', 'a toolbar identifier alone (caret or document changed since press 1) does not confirm')
  assert.deepEqual(resolved(calls), [])
  ;({ EXEC, calls } = make({ hit: null, touches: [X], after: null }))
  assert.equal(EXEC.resolve_revision_at_cursor({ action: 'reject', __atCursorConfirmed: 'x', expectedIdentifier: 'other' }).code, 'MOVED_TO_NEXT_REVISION', 'identifier mismatch does not confirm')
  ;({ EXEC, calls } = make({ hit: null, touches: [noId], after: null }))
  const r3 = EXEC.resolve_revision_at_cursor({ action: 'reject' })
  assert.equal(r3.identifier, 'index:3', 'review r2 S3: no identifier -> position token')
  ;({ EXEC, calls } = make({ hit: null, touches: [noId], after: null }))
  EXEC.resolve_revision_at_cursor({ action: 'reject', __atCursorConfirmed: 'index:3' })
  assert.deepEqual(calls, [['resolve', { index: 3, action: 'reject' }]], 'the position token confirms too')
  ;({ EXEC, calls } = make({ hit: null, touches: [mine], after: Y }))
  EXEC.resolve_revision_at_cursor({ action: 'accept' })
  assert.deepEqual(resolved(calls), [2], 'review r2 S5: my own change, the only one touching the caret: one press')
  ;({ EXEC, calls } = make({ hit: null, touches: [mine, X], after: null }))
  assert.equal(EXEC.resolve_revision_at_cursor({ action: 'accept' }).code, 'MOVED_TO_NEXT_REVISION', 'my own change next to another one: two presses')
  ;({ EXEC, calls } = make({ hit: null, touches: [mine], after: null }, ''))
  assert.equal(EXEC.resolve_revision_at_cursor({ action: 'accept' }).code, 'MOVED_TO_NEXT_REVISION', 'no signed-in author: nothing counts as own')
  for (const placeholder of ['本机用户', 'Local user', 'Utilisateur local', '未知作者', 'Unknown Author']) {
    ;({ EXEC, calls } = make({ hit: null, touches: [{ ...X, author: placeholder }], after: null }, placeholder))
    assert.equal(EXEC.resolve_revision_at_cursor({ action: 'reject' }).code, 'MOVED_TO_NEXT_REVISION', `review r3 M2: placeholder author ${placeholder} is not a person: two presses`)
    assert.deepEqual(resolved(calls), [])
  }
  ;({ EXEC, calls } = make({ hit: null, touches: [], after: Y }))
  assert.equal(EXEC.resolve_revision_at_cursor({ action: 'accept', __atCursorConfirmed: 'y' }).code, 'MOVED_TO_NEXT_REVISION', 'after (not touching) is never resolved by confirmation alone')
  ;({ EXEC, calls } = make({ hit: null, touches: [X], after: Y }))
  const hidden = EXEC.resolve_revision_at_cursor({ action: 'reject', __revisionViewBefore: 'final' })
  assert.deepEqual([hidden.code, calls], ['HIDDEN_IN_FINAL_VIEW', []], 'Final view: a hidden deletion is neither selected nor resolved')
  ;({ EXEC, calls } = make({ hit: X, touches: [], after: null }))
  assert.equal(EXEC.resolve_revision_at_cursor({ action: 'reject', __revisionViewBefore: 'final' }).code, 'HIDDEN_IN_FINAL_VIEW')
  ;({ EXEC, calls } = make({ hit: null, touches: [], after: Y }))
  assert.equal(EXEC.resolve_revision_at_cursor({ action: 'reject', __revisionViewBefore: 'final' }).code, 'MOVED_TO_NEXT_REVISION', 'Final view: an insertion is visible text, it is selected as usual')
  ;({ EXEC, calls } = make({ hit: null, touches: [], after: null }))
  assert.equal(EXEC.resolve_revision_at_cursor({ action: 'accept' }).code, 'NO_REVISION_AT_CURSOR')
})

test('worker 的非人名署名表 = editorAuthor.js 的 PLACEHOLDER_AUTHOR_NAMES + 引擎兜底作者', async () => {
  const { PLACEHOLDER_AUTHOR_NAMES } = await import('../../src/utils/editorAuthor.js')
  const src = WORKER.slice(WORKER.indexOf('const NOT_A_PERSON_AUTHORS = '), WORKER.indexOf('function isOwnRevisionAuthor('))
  const list = new Function(src + '; return NOT_A_PERSON_AUTHORS')()
  assert.deepEqual(list, [...PLACEHOLDER_AUTHOR_NAMES, '未知作者', 'Unknown Author'])
})

test('选区跨多条修订一次处置（dev-board#2257）：最终稿跳过看不见的删除；没处置完要报失败；单条仍走原路', () => {
  const body = WORKER.slice(WORKER.indexOf('  resolve_revision_at_cursor(p) {'), WORKER.indexOf('  // 逐条处置。**光标摆放是硬要求**'))
  const many = WORKER.slice(WORKER.indexOf('function resolveSelectedRevisions('), WORKER.indexOf('function runRevisionResolution('))
  const hit = (index, type) => ({ index, identifier: 'r' + index, type, author: 'B' })
  const press = (hits, view, resolvedOf = (n) => n) => {
    const sent = [], groups = []
    const EXEC = new Function('revisionIndexAtCursor', 'tableFail', 'inUndoStep', 'sent',
      'const humanAuthor = "me"; function atCursorToken(e) { return e.identifier } function isOwnRevisionAuthor() { return false }' + many
      + 'const EXEC = {' + body + ' resolve_revision(p) { sent.push(["one", p.index]); return { success: true } }, resolve_revisions(p) { sent.push(["many", p.indices, p.expectedRevisions.map(r => r.identifier), p.action]); return { success: true, resolved: resolvedOf(p.indices.length), remaining: 1 } } }; return EXEC'.replace('resolvedOf(', '(' + resolvedOf + ')('))(
      () => ({ hit: hits[0], hits, touches: [], after: null }), (m) => ({ success: false, message: m }), (title, fn) => { groups.push(title); return fn() }, sent)
    return { result: EXEC.resolve_revision_at_cursor({ action: 'accept', __revisionViewBefore: view }), sent, groups }
  }
  const three = [hit(0, 'Insert'), hit(1, 'Delete'), hit(2, 'Insert')]
  let r = press(three, 'all')
  assert.deepEqual([r.sent, r.groups.length, r.result.hiddenSkipped], [[['many', [0, 1, 2], ['r0', 'r1', 'r2'], 'accept']], 1, undefined], 'all of them, one undo step')
  r = press(three, 'final')
  assert.deepEqual([r.sent, r.result.hiddenSkipped], [[['many', [0, 2], ['r0', 'r2'], 'accept']], 1], 'Final view: the hidden deletion stays')
  r = press([hit(0, 'Delete'), hit(1, 'Delete')], 'final')
  assert.deepEqual([r.sent, r.result.code], [[], 'HIDDEN_IN_FINAL_VIEW'], 'Final view: only hidden deletions')
  r = press(three, 'all', () => 2)
  assert.deepEqual([r.result.success, r.result.resolved], [false, 2], 'a partial result is not a success')
  r = press([hit(4, 'Insert')], 'all')
  assert.deepEqual(r.sent, [['one', 4]])
})

test('工具条两次按下：第一次的 identifier 随第二次发回；toast 按 code 取 i18n 键', async () => {
  const { resolveAtCursorPress } = await import('../../src/utils/revisionAtCursor.js')
  const sent = []
  const reply = (r) => async (action, params) => { sent.push([action, params]); return r }
  let step = await resolveAtCursorPress(reply({ success: false, code: 'MOVED_TO_NEXT_REVISION', identifier: 'x', message: '已选中' }), 'reject', null)
  assert.deepEqual([step.pending, step.toastKey, step.message], ['x', 'editor.toolbar.resolveCurrentMovedToNext', null])
  step = await resolveAtCursorPress(reply({ success: true, remaining: 0 }), 'reject', step.pending)
  assert.deepEqual([step.pending, step.toastKey], [null, null])
  const partly = await resolveAtCursorPress(async () => ({ success: true, resolved: 2, hiddenSkipped: 1 }), 'accept', null)
  assert.deepEqual([partly.pending, partly.toastKey], [null, 'editor.toolbar.resolveCurrentHiddenInFinal'], 'dev-board#2257: the hidden deletions left alone are announced')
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

// Review must-fix 2 (dev-board#2253): in the margin views a resolution runs inline and the entry it leaves must be undone
// there too, even if the call reports failure (a missed dispatch can leave a stray empty insertion). The whole call runs
// in one undo group with the mark undoStep looks for; a select-only press leaves the group empty and the engine drops it.
test('runRevisionResolution：页边视图下整条命令在带标记的撤销组里跑，不看返回值；行内视图不加', () => {
  const src = WORKER.slice(WORKER.indexOf('function runRevisionResolution('), WORKER.indexOf('function execCommand('))
  const run = (fnResult, inMargin = true) => {
    const groups = [], p = { action: 'reject' }
    const runner = new Function('h', `const { isWriterDoc, isReviewWritable, readShowChangesInMargin, readShowChanges, revisionViewState,
      withViewOnlyChange, applyRevisionView, layoutHidesChanges, applyUserRevisionView, xModel, inUndoStep, inlineUndoTitle, tableFail } = h; let atCursorPending = null; ${src}; return runRevisionResolution`)({
      isWriterDoc: () => true, isReviewWritable: () => true, readShowChangesInMargin: () => inMargin, readShowChanges: () => true,
      revisionViewState: () => ({ mode: inMargin ? 'margin' : 'all' }), withViewOnlyChange: (f) => f(), applyRevisionView() {}, applyUserRevisionView() {}, layoutHidesChanges: () => false,
      xModel: { refresh() {} }, inUndoStep: (title, f) => { groups.push(title); return f() }, inlineUndoTitle: (t) => t + '|marked', tableFail: (m) => ({ success: false, message: m }),
    })
    return { result: runner(() => fnResult, p, 'resolve_revision_at_cursor'), groups, view: p.__revisionViewBefore }
  }
  for (const result of [{ success: true }, { success: false, message: '修订未被处置' }, { success: false, code: 'MOVED_TO_NEXT_REVISION' }]) {
    const r = run(result)
    assert.equal(r.groups.length, 1); assert.match(r.groups[0], /\|marked$/)
    assert.deepEqual(r.result, result); assert.equal(r.view, 'margin', 'the user view is handed to the command')
  }
  assert.deepEqual(run({ success: true }, false).groups, [], 'the inline view needs no mark')
})

// Review r2 M1/S1/S4: the press-1 change is confirmed only while the caret, the undo top and the document are unchanged.
test('runRevisionResolution：记录第一次选中的修订，光标/撤销栈顶/文档都没变才把它交给第二次', () => {
  const src = WORKER.slice(WORKER.indexOf('function runRevisionResolution('), WORKER.indexOf('function execCommand('))
  let caret = 5, undoTop = 'u1', model = {}, redlines = 3
  const h = {
    isWriterDoc: () => true, isReviewWritable: () => true, readShowChangesInMargin: () => true, readShowChanges: () => true,
    revisionViewState: () => ({ mode: 'margin' }), withViewOnlyChange: (f) => f(), applyRevisionView() {}, applyUserRevisionView() {}, layoutHidesChanges: () => false,
    topUndoEntry: () => ({ title: undoTop }), sameUndoEntry: (a, b) => a.title === b.title, inUndoStep: (t, f) => f(), inlineUndoTitle: String,
    countRedlines: () => redlines,
    tableFail: (m) => ({ success: false, message: m }),
    get xModel() { return Object.assign(model, { refresh() {}, getUndoManager: () => ({}) }) },
  }
  const run = new Function('h', `const { isWriterDoc, isReviewWritable, readShowChangesInMargin, readShowChanges, revisionViewState,
    withViewOnlyChange, applyRevisionView, layoutHidesChanges, applyUserRevisionView, topUndoEntry, sameUndoEntry, inUndoStep, inlineUndoTitle, tableFail, countRedlines } = h;
    let atCursorPending = null;
    const ctrl = { getViewCursor: () => ({ getText: () => ({ compareRegionStarts: (a, b) => Math.sign(b - a) }), getStart: () => h.caret(), getEnd: () => h.caret() }) };
    ${WORKER.slice(WORKER.indexOf('function atCursorState('), WORKER.indexOf('function selectionTouchesDeletion('))}
    ${src.replace(/\bxModel\b/g, 'h.xModel')}; return runRevisionResolution`.replace('function atCursorState() {\n  const vc', 'function atCursorState() {\n  const xModel = h.xModel; const vc'))
  h.caret = () => caret
  const runner = run(h)
  const press = (moved) => { const p = { action: 'reject' }; runner(() => moved ? { success: false, code: 'MOVED_TO_NEXT_REVISION', identifier: 'x' } : { success: true }, p, 'resolve_revision_at_cursor'); return p.__atCursorConfirmed }
  assert.equal(press(true), null, 'press 1: nothing pending yet')
  assert.equal(press(false), 'x', 'press 2, nothing changed: the press-1 change is confirmed')
  assert.equal(press(false), null, 'one-shot: a third press has nothing pending')
  press(true); caret = 9
  assert.equal(press(false), null, 'the caret moved (a click elsewhere): not confirmed')
  press(true); undoTop = 'u2'
  assert.equal(press(false), null, 'an edit or undo since press 1: not confirmed')
  press(true); redlines = 4
  assert.equal(press(false), null, 'review r3: the redline count changed (an edit with a full undo stack leaves the top as it was): not confirmed')
  press(true); model = {}
  assert.equal(press(false), null, 'another document: not confirmed')
  press(true)
  const other = { action: 'reject' }
  runner(() => ({ success: true }), other, 'resolve_revision')
  assert.equal(other.__atCursorConfirmed, null, 'other resolution commands never get a confirmation')
  assert.equal(press(false), 'x', 'and do not consume the pending at-cursor press')
})

// Q on-screen anomaly on #2288 (lead: real-user route to a duplicate dispatch): press 1 answers in tens of ms, so the
// second click of a double click arrived as press 2 and resolved the change before the user saw the toast. The
// toolbar now ignores a press that comes within CONFIRM_GAP_MS of press 1's answer; a deliberate press 2 still works.
test('double click on Accept/Reject at the cursor: the second click does not resolve; a later press does', async () => {
  const util = await import('../../src/utils/revisionAtCursor.js')
  const start = TOOLBAR.indexOf('    async resolveAtCursor(action) {')
  const src = TOOLBAR.slice(start, TOOLBAR.indexOf('    async resolveAllRevisions(action) {'))
  let now = 1000
  const sent = []
  const replies = [{ success: false, code: 'MOVED_TO_NEXT_REVISION', identifier: 'x' }, { success: true, remaining: 0 }]
  const make = new Function('resolveAtCursorPress', 'pressTooSoon', 'uni', 'Date', 'return {' + src + '}')
  const bar = Object.assign(make(util.resolveAtCursorPress, util.pressTooSoon, { showToast() {} }, { now: () => now }), {
    resolvingRevision: false, pendingResolveIdentifier: null, pendingResolveAt: null,
    closeMenus() {}, $t: (k) => k, after: async (r) => r,
    call: async (a, p) => { sent.push(p); return replies[sent.length - 1] },
  })
  await bar.resolveAtCursor('reject')
  now += 150   // second click of a double click
  assert.equal(await bar.resolveAtCursor('reject'), null, 'the double click second click is ignored')
  assert.deepEqual(sent, [{ action: 'reject' }], 'only press 1 reached the worker')
  now += util.CONFIRM_GAP_MS
  const r = await bar.resolveAtCursor('reject')
  assert.equal(r && r.success, true, 'a deliberate press 2 resolves')
  assert.deepEqual(sent[1], { action: 'reject', expectedIdentifier: 'x' })
})
