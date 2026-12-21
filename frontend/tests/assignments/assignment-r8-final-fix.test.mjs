// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Round-8 final fix regressions (dev-board#2509):
// - P0 #3: PageDown / PageUp immediately scroll newly opened .docx (focus transfer + host fallback + Qt wake)
// - P1: Eliminate final 1-frame (33ms) 100%-zoom + ruler snap (VCL flush + guest paint-sync rAF handshake)
// - P1 #4b: Unified W icon for .docx in Explorer (high-contrast active badge) and MessageCenter (FileTypeIcon)
// - P1 #4a: Suppress unexplained floating 审 N ▾ pill on fresh AI assignment drafts while keeping normal docs intact
// - P1 #2b/c: MessageCenter single-line attachment pill + left-list breathing room
// - P1 #1: Unified 2-decimal turn-cost display with 4-decimal hover tooltip
// - P2 #6/#7: Clarified accepted draft bar copy (20 locales, fixed 35px height) & hide single-assignment monthly total header
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'
import { createRequire } from 'node:module'
import zhAssignments from '../../src/locales/zh-CN/assignments.js'
import zhCommon from '../../src/locales/zh-CN/common.js'
import { createInlineReviewHost } from '../../src/composables/inlineReviewHost.js'
import { attachInlineReview } from '../../src/composables/zetaOfficeInlineReview.js'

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

test('P0 #3: newly revealed .docx focuses guest editor and handles PageDown/PageUp without stealing input/dialog keys', async () => {
  const editorOpts = evalComponentScript('components/LibreOfficeEditor.vue')
  const sent = []
  const commands = []
  let webviewFocused = 0
  const hostEl = document.createElement('div')
  const insideBtn = document.createElement('button')
  hostEl.append(insideBtn)
  const externalInput = document.createElement('input')
  const externalSide = document.createElement('div')
  document.body.append(hostEl, externalInput, externalSide)

  const vm = {
    ...editorOpts.methods,
    active: true,
    ready: true,
    loadingOverlayVisible: false,
    docLoadFailed: false,
    $el: hostEl,
    webviewEl: { focus() { webviewFocused++ } },
    _transportSend: msg => sent.push(msg),
    executor: { executeCommand: async (a, p) => { commands.push({ a, p }); return { success: true } } },
    $nextTick: fn => fn(),
  }

  // Reveal transition calls focusEditor() -> focuses webview AND sends focus-editor relay
  editorOpts.watch.loadingOverlayVisible.call(vm, false, true)
  assert.equal(webviewFocused, 1, 'focuses outer webview/iframe on reveal')
  assert.deepEqual(sent, [{ __lo: 'lo-relay', type: 'focus-editor' }], 'sends focus-editor relay to guest IME overlay')

  // PageDown on document.body scrolls the active .docx via ui_command page_down
  let prevented = false
  vm.handleHostPageKeyDown({ key: 'PageDown', target: document.body, defaultPrevented: false, preventDefault() { prevented = true } })
  assert.equal(prevented, true)
  assert.deepEqual(commands.at(-1), { a: 'ui_command', p: { name: 'page_down' } })

  // PageUp inside editor container scrolls up
  prevented = false
  vm.handleHostPageKeyDown({ key: 'PageUp', target: insideBtn, defaultPrevented: false, preventDefault() { prevented = true } })
  assert.equal(prevented, true)
  assert.deepEqual(commands.at(-1), { a: 'ui_command', p: { name: 'page_up' } })

  // Never hijacks PageDown inside an external <input> or unrelated side panel
  const before = commands.length
  prevented = false
  vm.handleHostPageKeyDown({ key: 'PageDown', target: externalInput, defaultPrevented: false, preventDefault() { prevented = true } })
  vm.handleHostPageKeyDown({ key: 'PageDown', target: externalSide, defaultPrevented: false, preventDefault() { prevented = true } })
  assert.equal(prevented, false)
  assert.equal(commands.length, before)

  hostEl.remove(); externalInput.remove(); externalSide.remove()

  // Guest editor-main.js handles focus-editor & office_thread.js wakes Qt main loop on page_down/page_up
  const editorMain = read('zetaoffice/editor-main.js')
  assert.match(editorMain, /msg\.type === 'focus-editor'/)
  assert.match(editorMain, /activeOverlay\?\.focus\?\.\(\)/)
  const workerSrc = read('zetaoffice/public/office_thread.js')
  assert.match(workerSrc, /name === 'page_down' \|\| name === 'page_up'[\s\S]*?Module\.resumeMainLoop\(\)/)
})

test('P1 1-frame snap: fitInitialPaneWidth awaits guest paint-sync ack and worker flushes VCL on ruler/zoom changes', async t => {
  const prevRaf = globalThis.requestAnimationFrame
  globalThis.requestAnimationFrame = fn => setTimeout(() => fn(Date.now()), 8)
  t.after(() => {
    if (prevRaf === undefined) delete globalThis.requestAnimationFrame
    else globalThis.requestAnimationFrame = prevRaf
  })

  const editorOpts = evalComponentScript('components/LibreOfficeEditor.vue', {
    getWriterViewOptions: () => ({ formattingMarks: false, ruler: false, textBoundaries: false, bookmarks: false }),
  })
  let paintSyncSent = 0
  let paintSyncAcked = false
  const vm = {
    ...editorOpts.methods,
    _docLoadSeq: 1,
    docLoadFailed: false,
    docKind: 'writer',
    uiRefreshKey: 0,
    initialToolbarState: null,
    $refs: {},
    _transportSend(msg) {
      if (msg && msg.type === 'paint-sync') {
        paintSyncSent++
        setTimeout(() => {
          paintSyncAcked = true
          const resolve = vm._paintSyncResolvers?.get(msg.id)
          if (resolve) resolve(true)
        }, 12)
      }
    },
    executor: {
      async executeCommand(action) {
        if (action === 'set_zoom') return { success: true, zoom: 82, fitted: true }
        if (action === 'get_ui_state') return { success: true, view: { zoom: 82, ruler: false } }
        return { success: true }
      },
    },
  }
  const ok = await vm.fitInitialPaneWidth(1, 1500)
  assert.equal(ok, true)
  assert.equal(paintSyncSent, 1, 'sends paint-sync handshake to guest webview')
  assert.equal(paintSyncAcked, true, 'waits for guest paint-sync-ack before lifting overlay')

  const editorMain = read('zetaoffice/editor-main.js')
  assert.match(editorMain, /msg\.type === 'paint-sync'[\s\S]*?paint-sync-ack/)
  const workerSrc = read('zetaoffice/public/office_thread.js')
  assert.match(workerSrc, /ZoomValue[\s\S]*?processEventsToIdle\(\)[\s\S]*?resumeMainLoop\(\)/)
  assert.match(workerSrc, /ShowVertRuler[\s\S]*?processEventsToIdle\(\)[\s\S]*?resumeMainLoop\(\)/)
})

test('P1 #4b: FileTypeIcon renders W icon for docx (including high-contrast active state) and AssignmentEntryDetail uses FileTypeIcon', () => {
  const iconOpts = evalComponentScript('components/FileTypeIcon.vue', { ICONS: { doc: [] } })
  for (const input of ['docx', 'DOCX', '.docx', '被告答辩状-摘要与风险清单（草稿）.docx']) {
    const vm = { ...iconOpts.methods, type: input, active: false }
    Object.defineProperty(vm, 'colors', { get: () => iconOpts.computed.colors.call(vm) })
    const svg = iconOpts.computed.svgData.call(vm)
    assert.ok(svg && svg.paths.some(p => p.type === 'badge-word'), `renders W badge for ${input}`)
    assert.equal(vm.getPathColor('badge-word'), '#7E94B3')
    vm.active = true
    assert.equal(vm.getPathColor('badge-word'), 'var(--awd-accent)', 'active selected row uses high-contrast accent color so W stays sharp against sage background')
  }

  const detailSrc = read('components/messages/AssignmentEntryDetail.vue')
  assert.match(detailSrc, /OFFICE_BADGE_PATHS/, 'AssignmentEntryDetail renders unified Office W/X/P badge SVG matching FileTypeIcon')
  assert.match(detailSrc, /v-if="outputFileSvg"/, 'outputFile button renders unified Office W icon')
  assert.match(detailSrc, /v-if="revisionFileSvg"/, 'revisionProposal button renders unified Office W icon')
})

test('P1 #4a: fresh AI assignment draft suppresses floating 审 N pill while keeping normal documents unaffected', async t => {
  // 1) Guest attachInlineReview hides ball + dock + chip when ballSuppressed: true, shows ball when false
  const wrap = document.createElement('div')
  const canvas = document.createElement('canvas')
  const input = document.createElement('input')
  wrap.append(canvas, input)
  document.body.append(wrap)
  let handler = null
  let reserved = 0
  const ir = attachInlineReview({
    canvas,
    input,
    execute: async () => ({ available: false }),
    transport: { send() {}, subscribe(fn) { handler = fn; return () => {} } },
    language: 'zh-CN',
    onReserveBottom: px => { reserved = px },
  })
  t.after(() => { ir.destroy(); wrap.remove() })

  handler({ __lo: 'lo-relay', type: 'inline-review-state', session: 's1', revision: 1, status: 'ready', ai: true, hidden: false, ballSuppressed: true, findings: [{ id: '1', kind: 'rule', paragraphIndex: 0, quote: 'a' }] })
  assert.equal(document.querySelector('.awd-ir-ball').hidden, true, 'ball stays hidden on fresh AI assignment draft')
  assert.equal(document.querySelector('.awd-ir-dock').hidden, true, 'dock stays hidden on fresh AI assignment draft')
  assert.equal(reserved, 0, 'zero bottom clearance reserved while suppressed')

  handler({ __lo: 'lo-relay', type: 'inline-review-state', session: 's1', revision: 1, status: 'ready', ai: true, hidden: false, ballSuppressed: false, findings: [{ id: '1', kind: 'rule', paragraphIndex: 0, quote: 'a' }] })
  assert.equal(document.querySelector('.awd-ir-ball').hidden, false, 'normal document still shows review ball')
  assert.ok(reserved > 0, 'normal document preserves bottom clearance')

  handler({ __lo: 'lo-relay', type: 'inline-review-state', session: 's1', revision: 1, status: 'ready', ai: true, hidden: false, ballSuppressed: true, findings: [{ id: '1', kind: 'rule', paragraphIndex: 0, quote: 'a' }] })
  assert.equal(document.querySelector('.awd-ir-ball').hidden, true, 're-suppressing hides ball again')
  assert.equal(reserved, 0, 're-suppressing clears bottom clearance back to 0')

  // 2) Host createInlineReviewHost forwards ballSuppressed and allows toggling via setBallSuppressed
  const published = []
  const host = createInlineReviewHost({
    projectId: 1, fileId: 2, userId: 3,
    execute: async () => ({ success: true, revision: 1, paragraphs: [] }),
    send: msg => published.push(msg),
    review: async () => ({ findings: [] }),
    ballSuppressed: true,
    timers: { set: () => 1, clear() {} },
  })
  host.start()
  assert.equal(published.at(-1).ballSuppressed, true)
  host.setBallSuppressed(false)
  assert.equal(published.at(-1).ballSuppressed, false)
  host.destroy()

  // 3) LibreOfficeEditor wires AssignmentDraftBar @draft-state -> setBallSuppressed
  const editorSrc = read('components/LibreOfficeEditor.vue')
  assert.match(editorSrc, /@draft-state="onAssignmentDraftState"/)
  assert.match(editorSrc, /ballSuppressed:\s*this\.shouldSuppressInlineReviewBall\(\)/)
})

test('P1 #2b/c: MessageCenter attachment pill stays single-line with tail preserved, and left list preserves matter title room', () => {
  const detailSrc = read('components/messages/AssignmentEntryDetail.vue')
  assert.match(detailSrc, /<span class="aed-file-stem">\{\{\s*draftNameParts\.stem\s*\}\}<\/span>/)
  assert.match(detailSrc, /\.aed-file-name\s*\{[^}]*display:\s*flex;[^}]*white-space:\s*nowrap;/)
  assert.match(detailSrc, /\.aed-file-stem\s*\{[^}]*text-overflow:\s*ellipsis;[^}]*white-space:\s*nowrap;/)
  assert.match(detailSrc, /\.aed-file-tail\s*\{[^}]*flex:\s*none;[^}]*white-space:\s*nowrap;/)

  const mcSrc = read('components/messages/MessageCenterPane.vue')
  assert.match(mcSrc, /clamp\(288px,\s*34%,\s*360px\)/)
  assert.match(mcSrc, /class="row-meta"><span\s+:title=/)
  assert.match(mcSrc, /class="row-meta-tail"/)
  assert.match(mcSrc, /\.row-meta\s*>\s*span:first-child\s*\{[^}]*-webkit-line-clamp:\s*2;/)
})

test('P2 #6 & #7: AssignmentDraftBar accepted copy updated across all 20 locales with fixed 35px height; AssignmentsPanel hides single-item monthly total header', async t => {
  const barSrc = read('components/assignments/AssignmentDraftBar.vue')
  assert.match(barSrc, /\.adb\s*\{[^}]*height:\s*35px;/)
  assert.match(barSrc, /\.adb-label\s*\{[^}]*white-space:\s*nowrap;[^}]*text-overflow:\s*ellipsis;/)
  assert.equal(zhAssignments.draftBar.accepted, '已接受 · 文件保存在“AI 助手文件/交办”，可直接编辑定稿')

  const localesDir = new URL('../../src/locales/', import.meta.url)
  const locales = readdirSync(localesDir, { withFileTypes: true }).filter(d => d.isDirectory()).map(d => d.name)
  assert.equal(locales.length, 20)
  for (const loc of locales) {
    const src = readFileSync(new URL(`../../src/locales/${loc}/assignments.js`, import.meta.url), 'utf8')
    assert.match(src, /draftBar:\s*\{[\s\S]*?accepted:\s*"[^"]{20,}"/, `${loc} has updated draftBar.accepted copy`)
  }

  const panelSrc = read('components/assignments/AssignmentsPanel.vue')
  assert.match(panelSrc, /v-if="items\.length > 1 && matterSpendText"\s+class="as-matter-spend"/, 'hides redundant aggregate spend header when 0 or 1 assignments exist')
})
