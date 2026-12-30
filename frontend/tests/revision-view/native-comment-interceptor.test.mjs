// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'

const source = readFileSync(new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url), 'utf8')
const begin = source.indexOf('// ---- Native comment requests')
const end = source.indexOf('// ---- boot:', begin)
class UnoAny { constructor(val) { this.val = val } }

function environment({ width = 280, fails = false, canUndo = null, beside = false, pending = null } = {}) {
  const calls = [], events = [], status = [], registrations = [], releases = [], inline = []
  const delegate = {
    dispatch(url, args) { calls.push({ command: url.Complete, args }); inline.push('dispatch ' + url.Complete) },
    addStatusListener(listener, url) { status.push(['add', listener, url]) },
    removeStatusListener(listener, url) { status.push(['remove', listener, url]) },
  }
  const slave = { queryDispatch: () => delegate }
  const frame = {
    registerDispatchProviderInterceptor(interceptor) {
      registrations.push(interceptor)
      if (fails) throw new Error('not supported')
      interceptor.setSlaveDispatchProvider(slave)
    },
    releaseDispatchProviderInterceptor(interceptor) { releases.push(interceptor) },
  }
  const controller = { getFrame: () => frame, getPropertyValue: () => width }
  const realm = vm.createContext({ ctrl: controller, docSeq: 4, INFLIGHT: {},
    zetajs: { unoObject: (_interfaces, implementation) => implementation, fromAny: value => value instanceof UnoAny ? value.val : value },
    css: { frame: { XDispatch: 'dispatch', XDispatchProviderInterceptor: 'interceptor', XInterceptorInfo: 'info' } },
    post: (cmd, payload) => events.push({ cmd, ...payload }), log() {}, errStr: e => e.message,
    xModel: { getUndoManager: () => (canUndo == null ? {} : { isUndoPossible: () => canUndo }) },
    undoStepNoted: (_um, kind, run) => { inline.push('step ' + kind); run() },
    inlineTitle: action => action, mustRecordInline: () => beside,
    recordInline: (action, _p, run) => { inline.push('inline ' + action); run() },
    takingEmptiedSelectionComments: (title, run) => { inline.push('comments ' + title); run() },
    afterSlicedEdit: fn => (pending ? pending.then(fn) : fn()),
  })
  assert.ok(begin >= 0 && end > begin, 'worker contains the native comment interception seam')
  vm.runInContext(source.slice(begin, end), realm)
  const install = () => vm.runInContext('installReviewCommentInterceptor(ctrl)', realm)
  return { calls, events, status, registrations, releases, inline, controller, frame, slave, realm, install,
    width(value) { width = value },
    query(command = '.uno:InsertAnnotation') {
      return registrations.at(-1).queryDispatch({ Complete: command }, '', 0)
    },
  }
}

test('native empty-comment dispatch requests the existing form before any document insertion', () => {
  const e = environment(); assert.equal(e.install(), true)
  for (const args of [[], [{ Name: 'Author', Value: 'Reviewer' }], [{ Name: 'Text', Value: '' }], [{ Name: 'Text', Value: new UnoAny('') }]]) {
    e.query().dispatch({ Complete: '.uno:InsertAnnotation' }, args)
  }
  assert.equal(e.calls.length, 0)
  assert.deepEqual(e.events, Array.from({ length: 4 }, () => ({ cmd: 'comment-request', documentSeq: 4 })))
})

test('comments with supplied text and unrelated commands retain native dispatch and status listeners', () => {
  const e = environment(); e.install()
  const args = [{ Name: 'Text', Value: new UnoAny('Confirmed comment') }], url = { Complete: '.uno:InsertAnnotation' }
  const dispatch = e.query(), listener = {}
  dispatch.addStatusListener(listener, url)
  dispatch.dispatch(url, args)
  dispatch.removeStatusListener(listener, url)
  e.query('.uno:Bold').dispatch({ Complete: '.uno:Bold' }, [])
  assert.deepEqual(e.calls, [{ command: '.uno:InsertAnnotation', args }, { command: '.uno:Bold', args: [] }])
  assert.deepEqual(e.status, [['add', listener, url], ['remove', listener, url]])
  assert.equal(e.events.length, 0)
  assert.deepEqual(Array.from(e.registrations[0].getInterceptedURLs()), ['.uno:InsertAnnotation', '.uno:Cut', '.uno:Paste', '.uno:Undo', '.uno:Redo',
    '.uno:RejectTrackedChange', '.uno:RejectTrackedChangeToNext', '.uno:RejectAllTrackedChanges', '.uno:ExportDirectToPDF', '.uno:ExportToPDF',
    '.uno:Quit', '.uno:OpenRemote', '.uno:WebHtml'])
})

// BUG-33：引擎自带的「退出 ZetaOffice / 打开远程文档 / 在浏览器中预览」在派发层没有派发对象
// （菜单项灰掉、Ctrl+Q 失效），且绝不落到原生派发。
test('engine-only menu commands (quit / open remote / preview in browser) get no dispatch at all', () => {
  const e = environment(); e.install()
  for (const command of ['.uno:Quit', '.uno:OpenRemote', '.uno:WebHtml']) {
    assert.equal(e.query(command), null, command)
  }
  assert.deepEqual(e.registrations[0].queryDispatches([{ FeatureURL: { Complete: '.uno:Quit' } }, { FeatureURL: { Complete: '.uno:Bold' } }])
    .map(d => d === null), [true, false])
  assert.equal(e.calls.length, 0)
})

// dev-board#886：原生「直接导出 PDF / 导出为 PDF…」在 WASM 里起不来文件选择器，派发静默结束。
// 拦下来转成宿主请求，绝不再交给原生派发；状态监听仍转给原生（菜单/图标的可用态照旧）。
test('native PDF export commands become a host request instead of the silent native dispatch', () => {
  const e = environment(); e.install()
  for (const command of ['.uno:ExportDirectToPDF', '.uno:ExportToPDF']) {
    const d = e.query(command), listener = {}
    d.addStatusListener(listener, { Complete: command })
    d.dispatch({ Complete: command }, [])
  }
  assert.equal(e.calls.length, 0, 'native dispatch must not run (it ends silently in WASM)')
  assert.deepEqual(e.events, [
    { cmd: 'export-pdf-request', documentSeq: 4, source: '.uno:ExportDirectToPDF' },
    { cmd: 'export-pdf-request', documentSeq: 4, source: '.uno:ExportToPDF' },
  ])
  assert.equal(e.status.length, 2)
})

test("Writer's own undo/redo go through the worker's undo step; other commands do not", () => {
  const e = environment(); e.install()
  for (const command of ['.uno:Undo', '.uno:Redo']) e.query(command).dispatch({ Complete: command }, [])
  e.query('.uno:Bold').dispatch({ Complete: '.uno:Bold' }, [])
  assert.deepEqual(e.inline, ['step undo', 'dispatch .uno:Undo', 'step redo', 'dispatch .uno:Redo', 'dispatch .uno:Bold'])
})

// dev-board#2182, #2212
test("Writer's own Cut and Paste take emptied comments along, and are recorded inline where deletions show beside the page", () => {
  for (const beside of [false, true]) for (const [command, action] of [['.uno:Cut', 'native_cut'], ['.uno:Paste', 'native_paste']]) {
    const e = environment({ beside }); e.install()
    e.query(command).dispatch({ Complete: command }, ['arg'])
    assert.deepEqual(e.inline, [...(beside ? ['inline ' + action] : []), 'comments ' + action, 'dispatch ' + command])
    assert.deepEqual(e.calls, [{ command, args: ['arg'] }])
  }
})

// dev-board#2793: earlier chat suggestions are void once the lawyer takes changes back from the engine's own menu or keys.
test("Writer's own Undo and Reject Change are reported after the native dispatch; accept, redo and our own commands are not", () => {
  const e = environment(); e.install()
  const own = ['.uno:Undo', '.uno:RejectTrackedChange', '.uno:RejectTrackedChangeToNext', '.uno:RejectAllTrackedChanges']
  for (const command of [...own, '.uno:Redo', '.uno:AcceptTrackedChange']) e.query(command).dispatch({ Complete: command }, ['arg'])
  assert.deepEqual(e.calls.map(c => c.command), [...own, '.uno:Redo', '.uno:AcceptTrackedChange'])
  assert.deepEqual(e.events, own.map(() => ({ cmd: 'undone' })))
  vm.runInContext("INFLIGHT.r1 = 'resolve_revision'", e.realm)
  assert.equal(e.query('.uno:RejectTrackedChange'), e.slave.queryDispatch(), 'our own command gets the native dispatch object itself')
})

test("Writer's own Undo with nothing left to undo is dispatched but not reported", () => {
  for (const [canUndo, reported] of [[false, 0], [true, 1], [null, 1]]) { // null: the engine cannot tell
    const e = environment({ canUndo }); e.install()
    e.query('.uno:Undo').dispatch({ Complete: '.uno:Undo' }, [])
    assert.deepEqual([e.calls.length, e.events.length], [1, reported], String(canUndo))
  }
})

test('without readable review support a cached dispatch checks the current gutter, not the state when the menu was built', () => {
  const e = environment({ width: 0 }); e.install(); const dispatch = e.query(), url = { Complete: '.uno:InsertAnnotation' }
  dispatch.dispatch(url, [])
  e.width(280); dispatch.dispatch(url, [])
  e.width(0); dispatch.dispatch(url, [])
  assert.equal(e.calls.length, 2); assert.equal(e.events.length, 1)
})

test('with the external review surface an empty request reaches the host form even while no gutter is reserved', () => {
  const e = environment({ width: 0 })
  Object.assign(e.realm, { isWriterDoc: () => true, supportsReviewGeometry: () => true })
  e.install()
  const url = { Complete: '.uno:InsertAnnotation' }, text = [{ Name: 'Text', Value: new UnoAny('Typed in the host form') }]
  e.query().dispatch(url, [])                                  // Qt context menu / Ctrl+Alt+C with the canvas focused
  e.query().dispatch(url, [{ Name: 'Text', Value: '' }])
  assert.deepEqual(e.events, [{ cmd: 'comment-request', documentSeq: 4 }, { cmd: 'comment-request', documentSeq: 4 }])
  assert.equal(e.calls.length, 0, 'no empty native point comment')
  e.query().dispatch(url, text)
  assert.deepEqual(e.calls, [{ command: '.uno:InsertAnnotation', args: text }])
})

test('without the review surface an empty request stays native unless a gutter is reserved', () => {
  for (const [writer, geometry] of [[true, false], [false, true]]) {
    const e = environment({ width: 0 })
    Object.assign(e.realm, { isWriterDoc: () => writer, supportsReviewGeometry: () => geometry })
    e.install(); e.query().dispatch({ Complete: '.uno:InsertAnnotation' }, [])
    assert.equal(e.calls.length, 1); assert.equal(e.events.length, 0)
  }
})

test('retargeting releases the old frame interceptor and cached old menu actions cannot target the new document', () => {
  const e = environment(); e.install(); const old = e.query()
  const nextFrame = { ...e.frame }
  e.realm.ctrl = { getFrame: () => nextFrame, getPropertyValue: () => 280 }; e.realm.docSeq = 5
  assert.equal(e.install(), true); assert.equal(e.releases.length, 1)
  old.dispatch({ Complete: '.uno:InsertAnnotation' }, [])
  assert.equal(e.calls.length, 0); assert.equal(e.events.length, 0)
  e.query().dispatch({ Complete: '.uno:InsertAnnotation' }, [])
  assert.deepEqual(e.events, [{ cmd: 'comment-request', documentSeq: 5 }])
})

test('registration is idempotent and failure stays unavailable without repeatedly retrying the same controller', () => {
  const good = environment(); assert.equal(good.install(), true); assert.equal(good.install(), true)
  assert.equal(good.registrations.length, 1)
  const bad = environment({ fails: true }); assert.equal(bad.install(), false); assert.equal(bad.install(), false)
  assert.equal(bad.registrations.length, 1); assert.equal(bad.events.length, 0)
})


test('an unavailable input interceptor cannot hide the native annotation editor', () => {
  const e = environment({ fails: true }); const writes = []
  e.controller.setPropertyValue = (...args) => writes.push(args)
  Object.assign(e.realm, { isWriterDoc: () => true, supportsReviewGeometry: () => true,
    tableFail: message => ({ success: false, message }), withViewOnlyChange: fn => fn() })
  const start = source.indexOf('  set_review_balloons(p) {')
  const stop = source.indexOf('\n  get_review_context()', start)
  vm.runInContext('const actions = ({' + source.slice(start, stop) + '});', e.realm)
  assert.equal(vm.runInContext('actions.set_review_balloons({enabled:true})', e.realm).success, false)
  assert.deepEqual(writes, [])
  assert.equal(vm.runInContext('actions.set_review_balloons({enabled:false})', e.realm).available, true)
  assert.deepEqual(writes, [['AwdReviewSidebarWidth', 0]])
})

test("undo from Writer's own menu waits for a long replace that is still running", async () => {
  let finish
  const e = environment({ canUndo: true, pending: new Promise(resolve => { finish = resolve }) }); e.install()
  e.query('.uno:Undo').dispatch({ Complete: '.uno:Undo' }, [])
  assert.deepEqual(e.inline, []); assert.equal(e.events.length, 0)
  finish(); await new Promise(resolve => setImmediate(resolve))
  assert.deepEqual(e.inline, ['step undo', 'dispatch .uno:Undo']); assert.deepEqual(e.events, [{ cmd: 'undone' }])
})

for (const command of ['.uno:Cut', '.uno:Paste']) test(`${command} from Writer's own menu waits for a long replace that is still running`, async () => {
  let finish
  const e = environment({ pending: new Promise(resolve => { finish = resolve }) }); e.install()
  e.query(command).dispatch({ Complete: command }, [])
  assert.deepEqual(e.inline, [])
  finish(); await new Promise(resolve => setImmediate(resolve))
  assert.equal(e.inline.at(-1), 'dispatch ' + command); assert.equal(e.calls.length, 1)
})
