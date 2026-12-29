// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { JSDOM } from 'jsdom'
import { reactive, watch } from 'vue'
import { build } from 'esbuild'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { documentLinkPreviewMethods } from '../../src/pages/project-overview/documentLinkPreview.js'
import { attachDocumentLinkClicks } from '../../src/composables/zetaOfficeLinkClick.js'

function host(side = 'left') {
  return Object.assign({ splitMode: side === 'right', focusedPane: side, activeFileIdLeft: 1, activeFileIdRight: 2,
    opened: [], closeInsightHoverCard() {}, handleFileLinkClick(url, preview) { this.evidence = { url, preview } },
    openBrowserTab(url, pane) { this.opened.push({ url, pane }) }, openFileLinkTarget(target, pane) { this.opened.push({ target, pane }) },
  }, documentLinkPreviewMethods)
}
test('external links preview first, then split without replacing the source pane', async () => {
  for (const side of ['left', 'right']) {
    const h = host(side)
    h.openDocumentLinkPreview({ url: 'https://example.com/doc', fileId: side === 'left' ? 1 : 2, meta: { hostX: 350, hostY: 220 } })
    assert.equal(h.opened.length, 0)
    assert.equal(h.documentLinkPreview.x, 350)
    await h.openDocumentLinkAside()
    assert.equal(h.splitMode, true)
    assert.equal(h.opened[0].pane, side === 'left' ? 'right' : 'left')
    assert.equal(h.activeFileIdLeft, 1)
    assert.equal(h.activeFileIdRight, 2)
  }
})
test('bookmark preview does not navigate; evidence goes through preview lookup', async () => {
  const h = reactive(host())
  h.openDocumentLinkPreview({ url: '#target', fileId: 1, target: { name: 'target', text: 'Original target' } })
  assert.equal(h.documentLinkPreview.target.text, 'Original target')
  assert.equal(h.opened.length, 0)
  h.openDocumentLinkPreview({ url: 'checkba://filelink?k=EVID_1&projectId=8', fileId: 1 })
  assert.equal(h.evidence.preview, h.documentLinkPreview)
  await h.openDocumentLinkAside({ fileId: 1 })
  assert.equal(h.opened.length, 0, 'same-file source position is preserved')
  await h.openDocumentLinkAside({ fileId: 5, locator: { quote: 'Source' } })
  assert.equal(h.opened[0].pane, 'right')
})
function guest(execute = async () => ({ success: true, url: 'https://example.com' })) {
  const dom = new JSDOM('<canvas></canvas>')
  const canvas = dom.window.document.querySelector('canvas'), sent = [], contexts = [], qt = []
  const dispose = attachDocumentLinkClicks({ canvas, execute, send: m => sent.push(m), cursorContext: m => contexts.push(m) })
  canvas.addEventListener('mousedown', e => qt.push({ ctrl: e.ctrlKey, meta: e.metaKey }))
  const click = (mods = {}, drag = false) => {
    for (const type of ['mousedown', 'mouseup']) canvas.dispatchEvent(new dom.window.MouseEvent(type,
      { bubbles: true, cancelable: true, clientX: type === 'mouseup' && drag ? 180 : 100, clientY: 200, button: 0, ...mods }))
  }
  return { dom, click, sent, contexts, qt, dispose }
}
const settle = () => new Promise(r => setTimeout(r, 180))
test('Cmd/Ctrl activation positions Qt without modifiers and opens one preview; ordinary click and drag keep editing', async () => {
  const g = guest()
  g.click(); await settle(); assert.equal(g.sent.length, 0)
  g.click({ ctrlKey: true }); await settle()
  assert.equal(g.sent.length, 1)
  assert.equal(g.sent[0].meta.ctrlKey, true)
  assert.deepEqual(g.qt[1], { ctrl: false, meta: false })
  assert.equal(g.contexts.length, 1, 'hyperlink does not concurrently open an entity card')
  g.click({ metaKey: true }, true); await settle(); assert.equal(g.sent.length, 1)
  g.dispose(); g.dom.window.close()
})
test('continued typing discards an in-flight click lookup', async () => {
  let resolve
  const g = guest(() => new Promise(r => { resolve = r }))
  g.click({ metaKey: true }); await settle()
  g.dom.window.document.dispatchEvent(new g.dom.window.KeyboardEvent('keydown', { key: 'a' }))
  resolve({ success: true, url: '#old' }); await settle()
  assert.equal(g.sent.length, 0)
  g.dispose(); g.dom.window.close()
})

// dev-board#1887: a plain click on an evidence link opens it; JSDOM cannot
// create trusted events, so drive the capture listeners with plain objects.
function plainGuest(url) {
  const handlers = {}, sent = [], calls = []
  const win = { addEventListener() {}, removeEventListener() {} }
  const doc = { defaultView: win, addEventListener: (t, fn) => { handlers[t] = fn }, removeEventListener() {} }
  const canvas = { ownerDocument: doc }
  attachDocumentLinkClicks({ canvas, send: m => sent.push(m), cursorContext() {},
    execute: async (action) => { calls.push(action); return { success: true, url } } })
  const click = (extra = {}) => {
    for (const type of ['mousedown', 'mouseup']) handlers[type]({ type, target: canvas, button: 0, detail: 1, clientX: 10, clientY: 20,
      isTrusted: true, preventDefault() {}, stopImmediatePropagation() {}, ...extra })
  }
  return { click, sent, calls, handlers, canvas }
}
const plainSettle = () => new Promise(r => setTimeout(r, 450))
const EVIDENCE_URL = 'https://checkba-internal.local/open?u=' + encodeURIComponent('checkba://filelink?k=EVID_1&projectId=8')
test('plain click on an evidence filelink relays open-url with plainClick; ordinary links and synthetic clicks keep editing', async () => {
  const g = plainGuest(EVIDENCE_URL)
  g.click(); await plainSettle()
  assert.equal(g.sent.length, 1)
  assert.equal(g.sent[0].url, EVIDENCE_URL)
  assert.equal(g.sent[0].meta.plainClick, true)
  const web = plainGuest('https://example.com')
  web.click(); await plainSettle()
  assert.equal(web.sent.length, 0, 'normal hyperlinks still need Cmd/Ctrl')
  const synthetic = plainGuest(EVIDENCE_URL)
  synthetic.click({ isTrusted: false }); await plainSettle()
  assert.equal(synthetic.sent.length, 0); assert.equal(synthetic.calls.length, 0)
  const dbl = plainGuest(EVIDENCE_URL)
  dbl.click(); await new Promise(r => setTimeout(r, 200)); dbl.click({ detail: 2 }); await plainSettle()
  assert.equal(dbl.sent.length, 0, 'double-click to select anchor text does not open the original')
})

// Bundle the actual route, openFile deduplication, and tab mover. Only IO is
// stubbed; reproducing the dedup logic in a fake openFile would miss this bug.
const sourceRoot = fileURLToPath(new URL('../../src/', import.meta.url))
const built = await build({ stdin: { contents: `
  export { evidenceLinkMethods } from './pages/project-overview/evidenceLinkActions.js';
  export { fileOpenTabsMethods } from './pages/project-overview/fileOpenTabs.js';
  export { tabDragSplitMethods } from './pages/project-overview/tabDragSplit.js';
`, resolveDir: sourceRoot }, bundle: true, write: false, format: 'esm', platform: 'node', plugins: [{ name: 'io-only', setup(b) {
  b.onResolve({ filter: /^@\/(services\/api|utils\/activityTracker|utils\/dialog|config\/icons)\.js$/ }, args => ({ path: args.path, namespace: 'stub' }))
  b.onLoad({ filter: /.*/, namespace: 'stub' }, args => ({ contents: args.path.includes('api')
    ? 'export const getFileDetail=(...a)=>globalThis.__documentLinkTestIo.detail(...a); export const getEvidenceLink=(...a)=>globalThis.__documentLinkTestIo.evidence(...a); export const createEvidenceLink=()=>{}; export const addEvidenceTargets=()=>{}; export const updateEvidenceTarget=()=>{}; export const getProjectFiles=()=>{}; export const fetchProjectFileBytes=()=>{}; export const createComparisonFile=()=>{}; export const getRetainedOfficeOriginal=()=>{}; export const restoreRetainedOfficeOriginal=()=>{}; export const getApiBaseUrl=()=>"";'
    : args.path.includes('dialog') ? 'export const showDialog=async()=>({confirm:false});'
    : args.path.includes('activityTracker') ? 'export const activityTracker={trackActivePage(){}}' : 'export const ICONS={}; export const fileGlyph=()=>"";' }))
  // X-S1 toast text: the real helper with an identity translate (the app's @/i18n needs uni)
  b.onResolve({ filter: /^@\/utils\/errorToast\.js$/ }, () => ({ path: fileURLToPath(new URL('../_lib/error-text.mjs', import.meta.url)) }))
  b.onResolve({ filter: /^@\// }, args => ({ path: path.join(sourceRoot, args.path.slice(2)) }))
} }] })
const routes = await import('data:text/javascript;base64,' + Buffer.from(built.outputFiles[0].text).toString('base64'))
function realHost(io = {}) {
  globalThis.__documentLinkTestIo = { detail: async () => ({ id: 2, name: 'B.docx', fileType: 'docx' }), evidence: async () => ({ targets: [{ id: 5, fileId: 2, file: { name: 'B.docx' } }] }), ...io }
  const h = reactive(Object.assign(host(), routes.fileOpenTabsMethods, routes.tabDragSplitMethods, routes.evidenceLinkMethods, {
    projectId: 8, project: { id: 8 }, leftFiles: [{ id: 1, name: 'A.docx' }, { id: 2, name: 'B.docx' }], rightFiles: [],
    fileLinkPicker: { visible: false }, lastActiveIdsByMode: { left: {}, right: {} },
    $t: key => key, $nextTick: fn => fn(), isFileTypeSupported: () => true, saveActiveIdsByMode() {}, triggerWorkbenchResize() {},
    useLibreEditor: () => true, _libreRefs: {},
  }))
  h.$watch = (read, cb, options) => watch(read, cb, options)
  return h
}
const pending = () => { let resolve; const promise = new Promise(r => { resolve = r }); return { promise, resolve } }
const drain = async () => { await Promise.resolve(); await Promise.resolve(); await Promise.resolve() }

test('real openFile/moveTabTo move background B alongside A, after saving its live editor', async () => {
  const h = realHost(); let saved = 0
  h._libreRefs['left:2'] = { ready: true, dirty: true, file: { id: 2 }, flushSave: async () => { saved++; return true } }
  h.openDocumentLinkPreview({ fileId: 1, url: '#local', target: { text: 'excerpt' } })
  await h.openDocumentLinkAside({ fileId: 2, locator: { quote: 'B target' } })
  assert.equal(saved, 1)
  assert.equal(h.activeFileIdLeft, 1)
  assert.equal(h.activeFileIdRight, 2)
  assert.deepEqual(h.leftFiles.map(f => f.id), [1])
  assert.deepEqual(h.rightFiles.map(f => f.id), [2])
  assert.equal(h.rightFiles[0].pendingLocator.quote, 'B target')
})

test('a failed background save leaves source and destination untouched and shows the error', async () => {
  const h = realHost()
  h._libreRefs['left:2'] = { ready: true, dirty: true, file: { id: 2 }, flushSave: async () => false }
  h.openDocumentLinkPreview({ fileId: 1, url: '#local' })
  await h.openDocumentLinkAside({ fileId: 2 })
  assert.equal(h.activeFileIdLeft, 1); assert.equal(h.splitMode, false); assert.equal(h.rightFiles.length, 0)
  assert.equal(h.documentLinkPreview.error, 'editor.moveTabSaveFailed')
  h.closeDocumentLinkPreview()
})

test('source tab A -> B -> A closes preview and rejects the late evidence response', async () => {
  const response = pending(), h = realHost({ evidence: () => response.promise })
  h.openDocumentLinkPreview({ fileId: 1, url: 'checkba://filelink?k=EVID_1&projectId=8' })
  const old = h.documentLinkPreview
  h.activeFileIdLeft = 2; h.activeFileIdLeft = 1
  assert.equal(h.documentLinkPreview, null)
  response.resolve({ targets: [{ id: 99, fileId: 9 }] }); await drain()
  assert.deepEqual(old.targets, []); assert.equal(h.documentLinkPreview, null)
})

test('project change while file detail is pending cannot open or move a tab', async () => {
  const response = pending(), h = realHost({ detail: () => response.promise })
  h.openDocumentLinkPreview({ fileId: 1, url: '#local' })
  const opening = h.openDocumentLinkAside({ fileId: 2 })
  h.projectId = 9; h.project = { id: 9 }
  h.projectId = 8; h.project = { id: 8 } // returning cannot revive the previous request
  response.resolve({ id: 2, name: 'Old project B.docx' }); await opening
  assert.equal(h.documentLinkPreview, null); assert.equal(h.activeFileIdLeft, 1)
  assert.equal(h.splitMode, false); assert.equal(h.rightFiles.length, 0)
})

test('source change during the save await also prevents the pending tab move', async () => {
  const save = pending(), h = realHost()
  h._libreRefs['left:2'] = { ready: true, dirty: true, file: { id: 2 }, flushSave: () => save.promise }
  h.openDocumentLinkPreview({ fileId: 1, url: '#local' })
  const opening = h.openDocumentLinkAside({ fileId: 2 }); await drain()
  h.activeFileIdLeft = 2
  save.resolve(true); await opening
  assert.equal(h.activeFileIdLeft, 2); assert.equal(h.rightFiles.length, 0); assert.equal(h.splitMode, false)
})

test('卡片文案走语言包，不再按 zh / 非 zh 写死中英两套（J7，dev-board#1713）', async () => {
  const { readFileSync } = await import('node:fs')
  const src = readFileSync(new URL('../../src/components/DocumentLinkPreview.vue', import.meta.url), 'utf8')
  // 逐段剥掉 HTML 注释（不用一次性正则替换，避免 CodeQL「多字符过滤不完整」误报）
  let code = '', rest = src
  for (let i = rest.indexOf('<!--'); i >= 0; i = rest.indexOf('<!--')) {
    const end = rest.indexOf('-->', i + 4)
    code += rest.slice(0, i); rest = end < 0 ? '' : rest.slice(end + 3)
  }
  code = (code + rest).replace(/\/\/.*$/gm, '')
  assert.doesNotMatch(code, /[一-鿿]/, '组件里不许再有写死的中文')
  assert.doesNotMatch(code, /Open alongside|Link preview/, '组件里不许再有写死的英文')
  for (const key of ['linkPreviewTitle', 'linkPreviewUnavailable', 'linkPreviewTruncated', 'linkPreviewDocument', 'linkPreviewNoExcerpt', 'linkPreviewOpenAside', 'linkPreviewNoWeb']) {
    assert.ok(code.includes(`'${key}'`), `缺 editor.${key}`)
  }
})

test('plain click: a single evidence target opens alongside directly; several targets stay in the preview', async () => {
  const h = realHost()
  h.openDocumentLinkPreview({ fileId: 1, url: EVIDENCE_URL, meta: { plainClick: true } })
  for (let i = 0; i < 10; i++) await drain()
  assert.equal(h.documentLinkPreview, null)
  assert.equal(h.splitMode, true); assert.equal(h.activeFileIdRight, 2); assert.equal(h.activeFileIdLeft, 1)
  const many = realHost({ evidence: async () => ({ targets: [{ id: 5, fileId: 2 }, { id: 6, fileId: 3 }] }) })
  many.openDocumentLinkPreview({ fileId: 1, url: EVIDENCE_URL, meta: { plainClick: true } })
  for (let i = 0; i < 10; i++) await drain()
  assert.equal(many.documentLinkPreview.targets.length, 2); assert.equal(many.splitMode, false)
  const ctrl = realHost()
  ctrl.openDocumentLinkPreview({ fileId: 1, url: EVIDENCE_URL, meta: { ctrlKey: true } })
  for (let i = 0; i < 10; i++) await drain()
  assert.equal(ctrl.documentLinkPreview.targets.length, 1, 'Cmd/Ctrl click keeps the preview'); assert.equal(ctrl.splitMode, false)
  many.closeDocumentLinkPreview(); ctrl.closeDocumentLinkPreview()
})
