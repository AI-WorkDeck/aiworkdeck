// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { loadWorkerFunctions } from './_workerFns.mjs'
const { officeFileExtension } = loadWorkerFunctions(['officeFileExtension'])
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import vm from 'node:vm'
const worker = fs.readFileSync(new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url), 'utf8')
const method = worker.slice(worker.indexOf('  load_document(p) {'), worker.indexOf('  // [Track E] export the current document'))
const setInputHeld = worker.slice(worker.indexOf('function setInputHeld(held) {'), worker.indexOf('function inputHeldRefuses('))
function harness({ failLoad = false, same = false, failClose = false, failFileLoad = false, failWrite = false, embedded = false } = {}) {
  const calls = []
  const old = { getCurrentController: () => 'old-controller', setPropertyValue() {},
    setModified: value => calls.push(['modified', value]),
    close: value => { calls.push(['close', value]); if (failClose) throw Error('close veto') },
  }
  const loaded = same ? old : { getCurrentController: () => 'new-controller', setPropertyValue() {} }
  const context = {
    inputHeldModel: null, post: (type, data) => calls.push([type, data.held]),
    formatReadOnlyModel: null, formatReadOnlyReason: '', officeFileExtension, embeddedOfficeReadOnlyReason: () => embedded ? 'embedded' : '', xModel: old, ctrl: 'old-controller', docSeq: 0, slideShowViewState: null, humanAuthor: '', IMPORT_FILTERS: { docx: 'docx' },
    standInScriptFonts: { eastAsia: ['CharFontNameAsian', 'old-stand-in'] }, statedDocx: { of: 'old' },
    css: { ucb: { SimpleFileAccess: { create: () => ({ exists: () => false, writeFile() { if (failWrite) throw Error('memfs') } }) } },
      io: { SequenceInputStream: { createStreamFromSequence: () => ({ closeInput() {} }) } } },
    context: {}, desktop: { loadComponentFromURL: (url, target, flags, args) => { calls.push(['load']); calls.push(['args', args]); return failLoad || (failFileLoad && url !== 'private:stream') ? null : loaded } },
    mkProp: (Name, Value) => ({ Name, Value }), errStr: String, log: text => calls.push(['log', text]),
    docKindOf: () => 'writer', isWriterDoc: () => true, docxMissingWordDefaults: () => null, docxHasStyles: () => true,
    applyWordDefaults: (m) => calls.push(['defaults', m === loaded]),
    recordStatedDocx: (m, url) => { calls.push(['record', m === loaded, url]); context.statedDocx = { of: 'new', url } },
    installReviewCommentInterceptor() {}, installContextMenuInterceptor() {}, ensureFullScreen() {},
    installKeyHandler() {}, installModifyListener() {}, installSelectionListener() {}, dropAiAnchors() {}, paintViewFrame() {},
    resetRevisionView: () => calls.push(['ready', context.xModel === loaded]),
  }
  context.loadOfficeComponent = (...args) => context.desktop.loadComponentFromURL(...args)
  const run = vm.runInNewContext(`${setInputHeld}; ({ ${method} }).load_document`, context)
  return { run, old, loaded, context, calls }
}
test('successful replacement closes the old model only after the new model is ready', () => {
  const h = harness()
  assert.equal(h.run({ bytes: [1], name: 'new.docx' }).success, true)
  assert.equal(h.context.xModel, h.loaded)
  assert.equal(h.context.ctrl, 'new-controller')
  assert.deepEqual(h.calls.filter(x => ['ready','modified','close'].includes(x[0])), [['ready',true],['modified',false],['close',true]])
})
test('both import failures retain the old model and its modified state', () => {
  const h = harness({ failLoad: true })
  assert.equal(h.run({ bytes: [1], name: 'bad.docx' }).code, 'DOC_REJECTED')
  assert.equal(h.context.xModel, h.old)
  assert.equal(h.calls.filter(x => x[0] === 'load').length, 2)
  assert.equal(h.calls.some(x => ['modified','close'].includes(x[0])), false)
})
test('empty input does not close the current document', () => {
  const h = harness()
  assert.equal(h.run({ bytes: [] }).empty, true)
  assert.deepEqual(h.calls, [])
})
test('a loader returning the current model does not close it', () => {
  const h = harness({ same: true })
  assert.equal(h.run({ bytes: [1] }).success, true)
  assert.equal(h.calls.some(x => x[0] === 'close'), false)
})
test('close veto is reported without retrying import or replacing the new model', () => {
  const h = harness({ failClose: true })
  assert.equal(h.run({ bytes: [1] }).success, true)
  assert.equal(h.context.xModel, h.loaded)
  assert.equal(h.calls.filter(x => x[0] === 'load').length, 1)
  assert.ok(h.calls.some(x => x[0] === 'log' && x[1].includes('previous model close failed')))
})

test('replacement ends a running presentation and restores its view before importing', () => {
  const h = harness()
  h.context.slideShowViewState = { documentSeq: 0 }
  h.context.isImpressDoc = () => true
  h.old.getPresentation = () => ({ isRunning: () => true, end: () => h.calls.push(['end-show']) })
  h.context.restoreSlideShowView = () => { h.calls.push(['restore-view']); h.context.slideShowViewState = null }
  assert.equal(h.run({ bytes: [1], name: 'new.docx' }).success, true)
  assert.deepEqual(h.calls.slice(0, 3), [['end-show'], ['restore-view'], ['load']])
  assert.equal(h.context.slideShowViewState, null)
})

// dev-board#2375 复核 P1/P2：打开时记下的原文件属于当前模型。不换模型的调用不清记录；换上新模型的（两条打开方式）都重新记。
test('author-only and empty calls keep the open document\'s save record', () => {
  for (const p of [{ authorName: 'Someone else' }, { bytes: [] }]) {
    const h = harness()
    const before = [h.context.statedDocx, h.context.standInScriptFonts]
    h.run(p)
    assert.equal(h.context.xModel, h.old)
    assert.deepEqual([h.context.statedDocx, h.context.standInScriptFonts], before)
  }
})
test('a rejected replacement keeps the old model\'s save record', () => {
  const h = harness({ failLoad: true })
  const before = [h.context.statedDocx, h.context.standInScriptFonts]
  assert.equal(h.run({ bytes: [1], name: 'bad.docx' }).code, 'DOC_REJECTED')
  assert.deepEqual([h.context.statedDocx, h.context.standInScriptFonts], before)
})
test('a successful load replaces the record: file route and stream fallback both record the original', () => {
  for (const failFileLoad of [false, true]) {
    const h = harness({ failFileLoad })
    const r = h.run({ bytes: [1], name: 'new.docx' })
    assert.equal(r.via, failFileLoad ? 'stream' : 'file')
    assert.deepEqual({ ...h.context.statedDocx }, { of: 'new', url: 'file:///tmp/ai_doc_1.docx' })
    assert.deepEqual(Object.keys(h.context.standInScriptFonts), [])
    assert.deepEqual(h.calls.filter(x => x[0] === 'defaults' || x[0] === 'record').map(x => x[0]), ['defaults', 'record'])
  }
})
test('stream fallback without the original in MEMFS applies no screen defaults it could not keep out of the save', () => {
  const h = harness({ failWrite: true })
  assert.equal(h.run({ bytes: [1], name: 'new.docx' }).via, 'stream')
  assert.equal(h.calls.some(x => x[0] === 'defaults' || x[0] === 'record'), false)
  assert.equal(h.context.statedDocx, null)
})
test('a non-docx load clears the previous docx record', () => {
  const h = harness()
  assert.equal(h.run({ bytes: [1], name: 'new.xlsx' }).success, true)
  assert.equal(h.context.statedDocx, null)
  assert.deepEqual(Object.keys(h.context.standInScriptFonts), [])
})

for (const failFileLoad of [false, true]) test(`read-only native import and model guard agree on both load routes: ${failFileLoad}`, () => {
  for (const embedded of [false, true]) {
    const h = harness({ failFileLoad, embedded })
    const result = h.run({ bytes: [80,75,1], name: embedded ? 'notes.docx' : 'macro.docm' })
    assert.equal(result.success,true)
    assert.equal(result.readOnlyReason,embedded ? 'embedded' : 'format')
    assert.equal(h.context.formatReadOnlyModel,h.loaded)
    for (const [, args] of h.calls.filter(c=>c[0]==='args')) {
      assert.equal(args.find(p=>p.Name==='ReadOnly').Value,true)
      assert.equal(args.find(p=>p.Name==='AsTemplate').Value,false)
    }
    h.context.embeddedOfficeReadOnlyReason = () => ''
    h.run({bytes:[80,75,1],name:'normal.docx'})
    assert.equal(h.context.formatReadOnlyModel,null,'opening a safe file clears protection')
  }
})
test('failed reload and author-only updates retain the current read-only guard', () => {
  const h=harness({failLoad:true})
  h.context.formatReadOnlyModel=h.old;h.context.formatReadOnlyReason='embedded'
  for(const params of [{bytes:[80,75,1],name:'new.docx'}, {authorName:'New author'}, {bytes:[]}]) {
    h.run(params)
    assert.equal(h.context.formatReadOnlyModel,h.old)
    assert.equal(h.context.formatReadOnlyReason,'embedded')
  }
})

test('reloaded before the click: typing stays refused, except on a blank or read-only document', () => {
  for (const [params, held] of [[{ bytes: [1], name: 'same.docx' }, true], [{ blank: true }, false], [{ bytes: [80, 75, 1], name: 'macro.docm' }, false]]) {
    const h = harness()
    h.context.inputHeldModel = h.old
    assert.equal(h.run(params).success, true)
    assert.equal(h.context.xModel, h.loaded)
    assert.equal(h.context.inputHeldModel, held ? h.loaded : null, JSON.stringify(params))
    assert.deepEqual(h.calls.filter(c => c[0] === 'input-held'), [['input-held', held]])
  }
})
test('an ordinary reload does not ask for a click', () => {
  const h = harness()
  h.run({ bytes: [1], name: 'same.docx' })
  assert.equal(h.context.inputHeldModel, null)
  assert.equal(h.calls.some(c => c[0] === 'input-held'), false)
})

test('a name without an extension keeps the legacy editable DOCX default', () => {
  for(const fileType of [undefined,'docx']) {
    const h=harness()
    const r=h.run({bytes:[1],name:'Contract',fileType})
    assert.equal(r.readOnlyReason,'')
    assert.equal(h.calls.find(c=>c[0]==='args')[1].find(p=>p.Name==='ReadOnly').Value,false)
  }
})
