// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Round-7 film-polish regressions (dev-board#2509):
// - P1-1: Eliminate 167ms .docx initial-open flash (100% clipped zoom + ruler + 33ms #000000 canvas frame)
// - P1-2: Keep turn-cost slot quietly blank during async billing settlement (no lingering 结算中…)
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import zhAssignments from '../../src/locales/zh-CN/assignments.js'
import zhCommon from '../../src/locales/zh-CN/common.js'

const require = createRequire(import.meta.url)
const { JSDOM } = require('jsdom')
const { parse } = require('@vue/compiler-sfc')
const dom = new JSDOM('<!doctype html><body></body>', { url: 'http://localhost' })
for (const key of ['window', 'document', 'Document', 'Element', 'Node', 'HTMLElement', 'SVGElement']) globalThis[key] = dom.window[key]
const Vue = require('vue/dist/vue.cjs.js')

const read = rel => readFileSync(new URL('../../src/' + rel, import.meta.url), 'utf8')
const tick = async () => { for (let i = 0; i < 3; i++) { await new Promise(r => setImmediate(r)); await Vue.nextTick() } }
const TABLES = { assignments: zhAssignments, common: zhCommon }
const $t = (key, params = {}) => {
  const [ns, ...path] = key.split('.')
  let value = TABLES[ns]
  for (const part of path) value = value?.[part]
  if (typeof value !== 'string') return key
  return value.replace(/\{(\w+)\}/g, (_, name) => String(params[name] ?? ''))
}

function evalComponentScript(rel, overrides = {}) {
  const source = read(rel)
  const script = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>'))
  const imports = [...script.matchAll(/^import\s+([\s\S]*?)\s+from\s+'[^']+'\s*;?\s*$/gm)]
  const names = imports.flatMap(([, clause]) => {
    const named = clause.match(/\{([\s\S]*?)\}/)?.[1].split(',').map(s => s.trim().split(/\s+as\s+/).at(-1)).filter(Boolean) || []
    const defaultName = clause.replace(/\{[\s\S]*?\}/, '').replace(/,/g, '').trim()
    return defaultName ? [...named, defaultName] : named
  })
  const body = script.replace(/^import\s[\s\S]*?from\s+'[^']+'\s*;?\s*$/gm, '').replace('export default', 'return')
  return new Function(...names, body)(...names.map(n => overrides[n] ?? (() => {})))
}

test('P1-1(a): AssignmentDraftBar mounts under loading overlay, exposes whenSettled(), and settles before set_zoom so reveal never resizes canvas', async t => {
  const editorSrc = read('components/LibreOfficeEditor.vue')
  const draftBarTag = editorSrc.match(/<AssignmentDraftBar\b[^>]*>/)?.[0] || ''
  assert.ok(draftBarTag, 'LibreOfficeEditor mounts AssignmentDraftBar')
  assert.doesNotMatch(draftBarTag, /!loadingOverlayVisible/, 'AssignmentDraftBar must mount while loadingOverlayVisible still covers canvas')
  assert.doesNotMatch(draftBarTag, /\bready\b/, 'AssignmentDraftBar must not wait for ready=true before prefetching pending-entry')
  assert.match(draftBarTag, /ref="assignmentDraftBar"/, 'LibreOfficeEditor binds ref="assignmentDraftBar" to await initial settle')
  assert.match(editorSrc, /class="libre-toolbar-reserve"/, 'LibreOfficeEditor reserves EditorToolbar height while loading overlay is up')

  // Mount real AssignmentDraftBar with a deferred pending-entry fetch and verify whenSettled()
  const barSrc = read('components/assignments/AssignmentDraftBar.vue')
  const sfc = parse(barSrc).descriptor
  const script = sfc.script.content.replace(/^import .*$/gm, '').replace('export default', 'return')
  const names = ['getPendingAssignmentEntryForFile', 'decideAssignmentEntry', 'isDesktopHost', 'errorText', 'uni']
  let resolveFetch
  const fetchPromise = new Promise(resolve => { resolveFetch = resolve })
  const deps = {
    getPendingAssignmentEntryForFile: () => fetchPromise,
    decideAssignmentEntry: async () => ({}),
    isDesktopHost: () => true,
    errorText: (_, f) => f,
    uni: { $on() {}, $off() {}, $emit() {} },
  }
  const Comp = { ...new Function(...names, script)(...names.map(n => deps[n])), template: sfc.template.content }
  const host = document.createElement('div'); document.body.append(host)
  const app = Vue.createApp({ render: () => Vue.h(Comp, { projectId: '3', fileId: '88' }) })
  app.config.globalProperties.$t = $t
  const rootVm = app.mount(host)
  t.after(() => { app.unmount(); host.remove() })
  const barVm = rootVm.$.subTree.component.proxy
  assert.equal(typeof barVm.whenSettled, 'function', 'AssignmentDraftBar exposes whenSettled()')

  let settledFlag = false
  const wait = barVm.whenSettled().then(() => { settledFlag = true })
  await tick()
  assert.equal(settledFlag, false, 'whenSettled() waits while pending-entry GET is still in flight')
  assert.equal(host.querySelector('.adb'), null)

  resolveFetch({ id: 99, projectId: 3, status: 'SUCCEEDED', decision: 'PENDING', outputFile: { id: 88, name: 'draft.docx' } })
  await wait
  await tick()
  assert.equal(settledFlag, true)
  assert.ok(host.querySelector('.adb'), '.adb renders immediately once settled')

  // Verify fitInitialPaneWidth awaits assignmentDraftBar.whenSettled() BEFORE calling set_zoom({ fit: 'width' })
  const editorOpts = evalComponentScript('components/LibreOfficeEditor.vue', {
    getWriterViewOptions: () => ({ formattingMarks: false, ruler: false, textBoundaries: false, bookmarks: false }),
  })
  const order = []
  let releaseDraft
  const vm = {
    ...editorOpts.methods,
    _docLoadSeq: 1,
    docLoadFailed: false,
    docKind: 'writer',
    uiRefreshKey: 0,
    initialToolbarState: null,
    $nextTick: async () => { order.push('nextTick') },
    $refs: {
      assignmentDraftBar: {
        whenSettled: () => new Promise(resolve => { releaseDraft = () => { order.push('draftSettled'); resolve() } }),
      },
    },
    executor: {
      async executeCommand(action, params) {
        order.push(action)
        if (action === 'set_view_options') return { success: true, ruler: false }
        if (action === 'set_zoom') return { success: true, zoom: 82, fitted: true }
        if (action === 'get_ui_state') return { success: true, view: { zoom: 82, ruler: false } }
        return { success: true }
      },
    },
  }
  const fitting = vm.fitInitialPaneWidth(1, 1500)
  await new Promise(r => setTimeout(r, 20))
  assert.ok(!order.includes('set_zoom'), 'set_zoom must wait until AssignmentDraftBar settles its 35px height')
  releaseDraft()
  const ok = await fitting
  assert.equal(ok, true)
  assert.ok(order.indexOf('draftSettled') < order.indexOf('set_zoom'), 'AssignmentDraftBar settles before set_zoom runs')
})

test('P1-1(b): editor container and #qtcanvas use paper/surface --awd-canvas background and hold overlay through bounded Qt5 paint settle', async t => {
  const html = read('zetaoffice/editor.html')
  assert.match(html, /#qtcanvas\s*\{[^}]*background:\s*var\(--awd-canvas\)/, '#qtcanvas uses var(--awd-canvas) background, never black')

  const editorSrc = read('components/LibreOfficeEditor.vue')
  assert.match(editorSrc, /\.libre-body\s*\{[^}]*background:\s*var\(--awd-canvas\)/, '.libre-body uses var(--awd-canvas)')
  assert.match(editorSrc, /\.libre-canvas-wrap\s*\{[^}]*background:\s*var\(--awd-canvas\)/, '.libre-canvas-wrap uses var(--awd-canvas)')
  assert.match(editorSrc, /\.libre-host\s*\{[^}]*background:\s*var\(--awd-canvas\)/, '.libre-host uses var(--awd-canvas)')
  assert.match(editorSrc, /el\.style\.background\s*=\s*['"]var\(--awd-canvas\)['"]/, 'mounted webview/iframe sets var(--awd-canvas) background')

  // Simulate visual browser with requestAnimationFrame and verify bounded post-set_zoom paint settle (>= 110ms)
  const prevRaf = globalThis.requestAnimationFrame
  let rafCalls = 0
  globalThis.requestAnimationFrame = fn => setTimeout(() => { rafCalls++; fn(Date.now()) }, 16)
  t.after(() => {
    if (prevRaf === undefined) delete globalThis.requestAnimationFrame
    else globalThis.requestAnimationFrame = prevRaf
  })

  const editorOpts = evalComponentScript('components/LibreOfficeEditor.vue', {
    getWriterViewOptions: () => ({ formattingMarks: false, ruler: false, textBoundaries: false, bookmarks: false }),
  })
  let zoomAt = 0
  const vm = {
    ...editorOpts.methods,
    _docLoadSeq: 1,
    docLoadFailed: false,
    docKind: 'writer',
    uiRefreshKey: 0,
    initialToolbarState: null,
    $refs: {},
    executor: {
      async executeCommand(action) {
        if (action === 'set_zoom') { zoomAt = Date.now(); return { success: true, zoom: 82, fitted: true } }
        if (action === 'get_ui_state') return { success: true, view: { zoom: 82, ruler: false } }
        return { success: true }
      },
    },
  }
  const ok = await vm.fitInitialPaneWidth(1, 1500)
  const afterZoomMs = Date.now() - zoomAt
  assert.equal(ok, true)
  assert.ok(rafCalls >= 2, `waited at least 2 rAFs after settle (got ${rafCalls})`)
  assert.ok(afterZoomMs >= 120, `holds loading overlay >= 120ms after set_zoom for Qt5 WASM flush (got ${afterZoomMs}ms)`)
  assert.ok(afterZoomMs < 500, `paint settle remains tightly bounded (got ${afterZoomMs}ms)`)
})

test('P1-2: ChatInterface never displays 结算中… while billing settles asynchronously and shows settled cost or 查看用量 quietly', () => {
  const chatSrc = read('components/ChatInterface.vue')
  assert.doesNotMatch(chatSrc, /chat\.turnCostSettling/, 'ChatInterface must not display 结算中… while billing settles in the background')
  assert.match(chatSrc, /turnCost\.value\s*=\s*\{\s*settling:\s*true\s*\}/, 'internal settling flag still prevents premature 查看用量 fallback')
  assert.match(chatSrc, /\bshowTurnUsage\b/, 'ChatInterface computes showTurnUsage to keep slot quietly blank while settling')
  assert.match(chatSrc, /class="status-bar-right"/, 'status-bar-right remains present for settled cost / fallback / BYOK tokens')
  assert.match(chatSrc, /chat\.turnCost'/, 'settled platform turn cost still renders via chat.turnCost')
  assert.match(chatSrc, /chat\.viewUsage/, 'failed/timed-out platform billing still falls back to 查看用量')
})
