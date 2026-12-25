// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Round-9 final polish regressions (dev-board#2509, Item 342):
// - P0 #1: Eliminate final 1-frame (33ms) 100%-zoom + horizontal-ruler snap on .docx initial open
// - P0 #2: Post-drop immediate parallel Explorer + assignment indicator refresh (< 1.5s end-to-end)
// - P0 #3: MessageCenterPane 全部项目 select inset chevron + single-line .row-meta (no orphaned （虚构） wrap)
// - P0 #4: AssignmentsPanel removes unconditional native title tooltip covering rule description on hover
// - P1 #5a: Hide leftover 复制 button on short assignment system confirmation notices (keep on normal AI replies)
// - P1 #7a: LibreOfficeEditor handleHostPageKeyDown excludes ReviewPanel (.libre-review-overview), menu, listbox
// - P1 #7b: LibreOfficeEditor tracks editedThisSession and re-syncs setBallSuppressed in onDocModified()
// - P1 #7c: AssignmentDraftBar .adb-label carries :title="statusLabel"
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import '../_lib/our-offers.mjs'
import { createRequire } from 'node:module'
import zhAssignments from '../../src/locales/zh-CN/assignments.js'
import zhCommon from '../../src/locales/zh-CN/common.js'

const require = createRequire(import.meta.url)
const { JSDOM } = require('jsdom')
const { parse } = require('@vue/compiler-sfc')
const dom = new JSDOM('<!doctype html><body></body>', { url: 'http://localhost' })
for (const key of ['window', 'document', 'Document', 'Element', 'Node', 'HTMLElement', 'SVGElement', 'MouseEvent']) {
  globalThis[key] = dom.window[key]
}
const Vue = require('vue/dist/vue.cjs.js')

const read = rel => readFileSync(new URL('../../src/' + rel, import.meta.url), 'utf8')
const tick = async () => { for (let i = 0; i < 4; i++) { await new Promise(r => setImmediate(r)); await Vue.nextTick() } }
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

test('P0 #1: .docx initial open hides ruler during load_document retarget and barriers Qt5 repaint before guest paint-sync', async t => {
  const prevRaf = globalThis.requestAnimationFrame
  globalThis.requestAnimationFrame = fn => setTimeout(() => fn(Date.now()), 8)
  t.after(() => {
    if (prevRaf === undefined) delete globalThis.requestAnimationFrame
    else globalThis.requestAnimationFrame = prevRaf
  })

  // 1) Worker applies initial ruler=false BEFORE first paintViewFrame() on Writer load_document
  const workerSrc = read('zetaoffice/public/office_thread.js')
  assert.match(workerSrc, /initialRuler|initialViewOptions/, 'office_thread load_document accepts initial view options to suppress ruler before first paint')

  // 2) Guest paint-sync honors bounded settleMs before 3 guest rAFs
  const editorMain = read('zetaoffice/editor-main.js')
  assert.match(editorMain, /msg\.type === 'paint-sync'[\s\S]*?settleMs[\s\S]*?paint-sync-ack[\s\S]*?requestAnimationFrame/)

  // 3) Host fitInitialPaneWidth runs set_view_options -> set_zoom -> settle -> worker barrier get_ui_state -> paint-sync (with settleMs) -> host rAFs
  const editorOpts = evalComponentScript('components/LibreOfficeEditor.vue', {
    getWriterViewOptions: () => ({ formattingMarks: false, ruler: false, textBoundaries: false, bookmarks: false }),
  })
  const events = []
  let paintSyncMsg = null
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
        paintSyncMsg = msg
        events.push('paint-sync')
        setTimeout(() => {
          const resolve = vm._paintSyncResolvers?.get(msg.id)
          if (resolve) resolve(true)
        }, 10)
      }
    },
    executor: {
      async executeCommand(action) {
        events.push(action)
        if (action === 'set_zoom') return { success: true, zoom: 82, fitted: true }
        if (action === 'get_ui_state') return { success: true, view: { zoom: 82, ruler: false } }
        return { success: true, ruler: false }
      },
    },
  }
  const ok = await vm.fitInitialPaneWidth(1, 2000)
  assert.equal(ok, true)
  assert.ok(paintSyncMsg && paintSyncMsg.settleMs >= 60 && paintSyncMsg.settleMs <= 160,
    `paint-sync sends bounded guest settleMs (got ${JSON.stringify(paintSyncMsg)})`)
  assert.ok(events.indexOf('set_view_options') < events.indexOf('set_zoom'))
  assert.ok(events.indexOf('set_zoom') < events.indexOf('get_ui_state'))
  assert.ok(events.indexOf('get_ui_state') < events.indexOf('paint-sync'))
})

test('P0 #2: SSE local file-change refreshes Explorer and assignment indicator in parallel without serial delay', () => {
  const fileTreeSrc = read('components/FileTree.vue')
  assert.match(fileTreeSrc, /awd:local-files-changed/,
    'FileTree emits awd:local-files-changed immediately on SSE files_changed so assignment indicator refreshes in parallel with Explorer')

  const mcTabSrc = read('pages/project-overview/messageCenterTab.js')
  assert.match(mcTabSrc, /awd:local-files-changed/,
    'messageCenterTab listens to awd:local-files-changed to poll waitingFiles immediately in parallel with FileTree.loadFiles')
  assert.match(mcTabSrc, /noteAssignmentWaiting[\s\S]*?fileTree/,
    'noteAssignmentWaiting also triggers Explorer refresh when a fresh waiting file is detected before Explorer lists it')
})

test('P0 #3: MessageCenterPane 全部项目 select uses inset custom chevron and .row-meta stays single-line with intact tail', () => {
  const mcSrc = read('components/messages/MessageCenterPane.vue')
  assert.match(mcSrc, /class="project-filter-chevron"/, 'renders custom inset chevron SVG for project filter select')
  assert.match(mcSrc, /\.project-filter\s+select\s*\{[^}]*appearance:\s*none;[^}]*padding-inline-end:\s*28px;/,
    'project-filter select removes crowded native arrow and reserves 28px logical end padding')
  assert.match(mcSrc, /\.project-filter\s+\.project-filter-chevron\s*\{[^}]*inset-inline-end:\s*10px;/,
    'chevron is cleanly inset 10px from logical end border (RTL-safe)')
  assert.match(mcSrc, /class="row-meta-head"/, 'matter name head truncates cleanly on a single line')
  assert.match(mcSrc, /\.row-meta\s*\{[^}]*flex-wrap:\s*nowrap;[^}]*align-items:\s*center;[^}]*gap:\s*8px;/,
    '.row-meta is a single-line nowrap flex row')
  assert.match(mcSrc, /\.row-meta-head\s*\{[^}]*text-overflow:\s*ellipsis;[^}]*white-space:\s*nowrap;/,
    '.row-meta-head ellipsizes long matter titles without wrapping （虚构） onto a second line')
  assert.match(mcSrc, /\.row-meta-tail\s*\{[^}]*flex:\s*none;[^}]*white-space:\s*nowrap;/,
    '.row-meta-tail keeps （虚构） intact on the same line')
  assert.doesNotMatch(mcSrc, /\.row-meta\s*>\s*span:first-child\s*\{[^}]*-webkit-line-clamp:\s*2/,
    '.row-meta no longer uses 2-line clamp that orphans （虚构） under 待处理')
})

test('P0 #4: AssignmentsPanel omits native title on untruncated heading/description and attaches it only on real overflow', async t => {
  const panelSrc = read('components/assignments/AssignmentsPanel.vue')
  assert.doesNotMatch(panelSrc, /class="as-text"[^>]*:title=/, 'heading must not have unconditional :title')
  assert.doesNotMatch(panelSrc, /class="as-instruction"[^>]*:title=/, 'instruction subtitle must not have unconditional :title')

  const sfc = parse(panelSrc).descriptor
  const script = sfc.script.content.replace(/^import .*$/gm, '').replace('export default', 'return')
  const names = [
    'AwdEmptyState', 'listAssignments', 'updateAssignment', 'deleteAssignment',
    'triggerSentence', 'lastRunText', 'monthSpendText', 'matterMonthSpendText',
    'stateLabel', 'capFromInput', 'capToInput', 'shouldShowInstructionSubtitle',
    'instructionSubtitle', 'showDialog', 'errorText', 'requireRecharge',
    'setGlobalOverlay', 'getAppLanguage', 'uni',
  ]
  const row = {
    id: 1,
    title: '新文件摘要与风险清单',
    instruction: '先出摘要和风险清单',
    trigger: { type: 'NEW_FILE' },
    state: 'ACTIVE',
    outputMode: 'NEW_DRAFT',
    capCents: 500,
    capCurrency: 'USD',
    spentMonth: { cents: 8, currency: 'USD' },
  }
  const deps = {
    AwdEmptyState: { template: '<div />' },
    listAssignments: async () => [row],
    updateAssignment: async () => row,
    deleteAssignment: async () => ({}),
    triggerSentence: () => '新文件进入本项目时',
    lastRunText: () => ({ text: '上次 今天 11:34 · 已接受', failed: false }),
    monthSpendText: () => '本月已花 $0.08 / 上限 $5.00',
    matterMonthSpendText: () => '',
    stateLabel: () => '启用中',
    capFromInput: v => Number(v) * 100,
    capToInput: v => String(v / 100),
    shouldShowInstructionSubtitle: () => true,
    instructionSubtitle: () => '先出摘要和风险清单 · 存成新文件，不改原文件',
    showDialog: async () => ({ confirm: false }),
    errorText: (_, f) => f,
    requireRecharge: () => {},
    setGlobalOverlay: () => {},
    getAppLanguage: () => 'zh-CN',
    uni: { $on() {}, $off() {}, $emit() {}, showToast() {} },
  }
  const Comp = { ...new Function(...names, script)(...names.map(n => deps[n])), template: sfc.template.content }
  const host = document.createElement('div')
  document.body.append(host)
  const app = Vue.createApp({ render: () => Vue.h(Comp, { projectId: '7' }) })
  app.config.globalProperties.$t = $t
  app.mount(host)
  t.after(() => { app.unmount(); host.remove() })
  await tick()

  const heading = host.querySelector('.as-text')
  const subtitle = host.querySelector('.as-instruction')
  assert.ok(heading && subtitle)
  assert.equal(heading.getAttribute('title'), null, 'no initial native title on heading')
  assert.equal(subtitle.getAttribute('title'), null, 'no initial native title on subtitle')

  // Simulate hover when heading does NOT overflow -> still no title
  Object.defineProperty(heading, 'scrollWidth', { configurable: true, value: 140 })
  Object.defineProperty(heading, 'clientWidth', { configurable: true, value: 260 })
  Object.defineProperty(heading, 'scrollHeight', { configurable: true, value: 20 })
  Object.defineProperty(heading, 'clientHeight', { configurable: true, value: 20 })
  heading.dispatchEvent(new MouseEvent('mouseenter'))
  assert.equal(heading.getAttribute('title'), null, 'untruncated heading never spawns native tooltip')

  // Simulate hover when heading DOES overflow -> attaches full title
  Object.defineProperty(heading, 'scrollHeight', { configurable: true, value: 64 })
  Object.defineProperty(heading, 'clientHeight', { configurable: true, value: 40 })
  heading.dispatchEvent(new MouseEvent('mouseenter'))
  assert.equal(heading.getAttribute('title'), '新文件摘要与风险清单', 'truncated heading exposes full title on hover')
})

test('P1 #5a: RootBubble hides 复制 button on short assignment confirmation replies while keeping it on regular AI answers', () => {
  const rootSrc = read('components/AgentMessage/RootBubble.vue')
  assert.match(rootSrc, /const showCopy = computed\(\(\)\s*=>\s*!!copyableText\.value\s*&&\s*!isAssignmentReply\.value\)/,
    'RootBubble suppresses 复制 on short assignment confirmation/cancellation replies')
})

test('P1 #7a: handleHostPageKeyDown excludes ReviewPanel (.libre-review-overview), menu, and listbox', () => {
  const editorOpts = evalComponentScript('components/LibreOfficeEditor.vue')
  const commands = []
  const hostEl = document.createElement('div')
  const reviewPanel = document.createElement('div')
  reviewPanel.className = 'libre-review-overview'
  const reviewCard = document.createElement('button')
  reviewPanel.append(reviewCard)
  const menu = document.createElement('div')
  menu.setAttribute('role', 'menu')
  const menuItem = document.createElement('button')
  menu.append(menuItem)
  const listbox = document.createElement('div')
  listbox.setAttribute('role', 'listbox')
  const option = document.createElement('div')
  listbox.append(option)
  hostEl.append(reviewPanel, menu, listbox)
  document.body.append(hostEl)

  const vm = {
    ...editorOpts.methods,
    active: true,
    ready: true,
    loadingOverlayVisible: false,
    docLoadFailed: false,
    $el: hostEl,
    executor: { executeCommand: async (a, p) => { commands.push({ a, p }); return { success: true } } },
    focusEditor() {},
  }

  for (const target of [reviewCard, menuItem, option]) {
    let prevented = false
    vm.handleHostPageKeyDown({ key: 'PageDown', target, defaultPrevented: false, preventDefault() { prevented = true } })
    assert.equal(prevented, false, `must not hijack PageDown inside ${target.parentElement.className || target.parentElement.getAttribute('role')}`)
  }
  assert.equal(commands.length, 0)
  hostEl.remove()
})

test('P1 #7b: LibreOfficeEditor tracks editedThisSession (reset on file change) and re-syncs setBallSuppressed in onDocModified', () => {
  const editorOpts = evalComponentScript('components/LibreOfficeEditor.vue', {
    createAuthorNameResolver: () => ({ current: () => '', refresh: () => {} }),
  })
  const calls = []
  const vm = {
    ...editorOpts.data(),
    ...editorOpts.methods,
    ready: true,
    file: { id: 88, metaJson: JSON.stringify({ origin: 'assignment' }) },
    docLoadFailed: false,
    _checkpointInvalidated: false,
    _reloading: false,
    _saveDiscarded: false,
    _inlineReviewHost: {
      modified() {},
      setBallSuppressed(v) { calls.push(v) },
    },
    _writingHost: { modified() {} },
    scheduleAutoSave() {},
    scheduleAnchorCheck() {},
    invalidateBackendSaveHint() {},
    prefetchBytes() {},
    adoptAndLoad() {},
    startBootTrickle() {},
  }
  // Fresh accepted draft with bar dismissed: still suppressed before user edits
  vm.assignmentDraftActive = false
  assert.equal(vm.shouldSuppressInlineReviewBall(), true)

  // User starts editing -> onDocModified flips editedThisSession and unsuppresses ball immediately
  vm.onDocModified()
  assert.equal(vm.editedThisSession, true)
  assert.equal(vm.shouldSuppressInlineReviewBall(), false)
  assert.equal(calls.at(-1), false, 'onDocModified immediately re-syncs setBallSuppressed(false)')

  // Even after autosave clears dirty = false, editedThisSession keeps inline review enabled
  vm.dirty = false
  assert.equal(vm.shouldSuppressInlineReviewBall(), false)

  // File ID change resets editedThisSession and re-syncs setBallSuppressed defensively
  const nextFile = { id: 99, metaJson: '{}' }
  vm.file = nextFile
  editorOpts.watch.file.call(vm, nextFile, { id: 88, metaJson: JSON.stringify({ origin: 'assignment' }) })
  assert.equal(vm.editedThisSession, false)
  assert.equal(calls.at(-1), false, 'switching to a normal file leaves ball unsuppressed')
})

test('P1 #7c: AssignmentDraftBar .adb-label exposes :title="statusLabel" for narrow split panes', () => {
  const barSrc = read('components/assignments/AssignmentDraftBar.vue')
  assert.match(barSrc, /class="adb-label"[^>]*:title="statusLabel"/, '.adb-label has hover :title="statusLabel"')
})
