// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Q28 part 2 / X-S10 §4: in narrow windows the top bar never overlaps (three-part flex row
// with two equal sides; what does not fit folds into 「⋯」, headerFold.js, dev-board#3030) and the rail never shows a half-cut icon (plugins that
// don't fit go into 「更多」). The headless run in the PR measured the real layout; these pin the wiring.
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import { headerFoldComputed, headerFoldMethods } from '../../src/pages/project-overview/headerFold.js'

const page = fs.readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
const scss = fs.readFileSync(new URL('../../src/pages/project-overview/project-overview.scss', import.meta.url), 'utf8')

function computed(name) {
  const start = page.indexOf('    ' + name + '() {')
  assert.ok(start > 0, name)
  let i = page.indexOf('{', start), depth = 0
  for (; i < page.length; i++) { if (page[i] === '{') depth++; else if (page[i] === '}' && --depth === 0) break }
  return new Function('return {' + page.slice(start, i + 1) + '}')()[name]
}
const shown = computed('railShownPlugins')
const overflow = computed('railOverflowPlugins')
const vm = (fit, editMode = false) => {
  const v = { LEFT_SIDEBAR_PLUGINS: ['a', 'b', 'c', 'd', 'e', 'f'].map((key) => ({ key })), railFitCount: fit, railEditMode: editMode }
  Object.defineProperty(v, 'railShownPlugins', { get: () => shown.call(v) })
  return v
}

test('rail: everything fits → no 更多; too short → last slot becomes 更多 with the rest', () => {
  assert.equal(shown.call(vm(Infinity)).length, 6)
  assert.equal(overflow.call(vm(Infinity)).length, 0)
  const v = vm(4)
  assert.deepEqual(shown.call(v).map((p) => p.key), ['a', 'b', 'c'])
  assert.deepEqual(overflow.call(v).map((p) => p.key), ['d', 'e', 'f'])
  assert.equal(shown.call(vm(6)).length, 6, 'exactly fits: no 更多')
})

test('rail: arranging icons (edit mode) still lists every icon', () => {
  assert.equal(shown.call(vm(3, true)).length, 6)
})

test('top bar: switch is laid out in the row, not positioned over it; compact steps exist', () => {
  // In the row (relative + inset auto, stacked above an overflowing left section), never absolute
  assert.match(scss, /\.project-header \.header-center \{[^}]*position: relative;[^}]*inset: auto;[^}]*transform: none;\s*flex: 0 0 auto;/)
  assert.doesNotMatch(scss.match(/\.project-header \.header-center \{[^}]*\}/)[0], /position:\s*absolute/)
  assert.match(scss, /\.project-header \.header-left \{\s*flex: 1 1 0;\s*min-width: 120px;/)
  // The two sides stay equal whatever they hold, so the switch between them does not move
  assert.match(scss, /\.project-header \.header-right \{\s*flex: 1 1 0;\s*min-width: 0;/)
  assert.doesNotMatch(fs.readFileSync(new URL('../../src/App.vue', import.meta.url), 'utf8'), /\.header-right \{[^}]*flex-shrink: 0/)
  assert.doesNotMatch(scss, /@media \(max-width: (999|879)px\)/)
  assert.match(page, /class="header-tools-optional"/)
  assert.match(page, /class="top-bar-btn header-more-btn"/)
})

// Real layout (overlap, movement, 20 languages) is measured by topbar-switch-steady-ui.mjs
const bar = (folded, extra = {}) => {
  const calls = []
  const v = { headerFolded: folded, hasProject: true, hasNamedProject: true, isChatMode: true, chatHasCanvasTabs: true, headerMoreOpen: true, recordingToggleLabel: 'record', $t: (k) => k, $refs: { headerLangPicker: { openDropdown: () => calls.push('language') } }, themeCurrentIndex: () => 0, focusHeaderMore: () => calls.push('focus'), $nextTick: (fn) => fn() }
  for (const [method, key] of Object.entries({ handlePromoteScratchWorkspace: 'promote', openScratchTransfer: 'copy', openThemeMenu: 'appearance', toggleSidebar: 'sidebar', toggleToolsPanel: 'bottom', toggleAiPanel: 'ai', toggleChatCanvas: 'canvas', toggleSplitMode: 'split', startOcrCapture: 'ocr', openBrowserTab: 'browser', toggleRecording: 'record', onAvatarMenuSettings: 'settings' })) v[method] = () => calls.push(key)
  Object.assign(v, extra)
  return { v, calls, items: () => headerFoldComputed.headerMoreItems.call(v) }
}
const FOLDABLE = ['copy', 'promote', 'tools', 'settings', 'split', 'bottom', 'lang', 'theme', 'panels']

test('⋯ lists exactly what left the bar, and each entry does what its button did', () => {
  assert.deepEqual(bar(['collab-text', 'lang-name', 'login-label']).items(), [], 'shortened labels are not missing functions')
  const { items, calls } = bar(FOLDABLE)
  assert.deepEqual(items().map((i) => i.key), ['promote', 'copy', 'language', 'appearance', 'sidebar', 'bottom', 'ai', 'canvas', 'split', 'ocr', 'browser', 'record', 'settings'])
  for (const item of items()) { calls.length = 0; item.run(); assert.deepEqual(calls, [item.key]) }
  assert.deepEqual(bar(['tools', 'panels'], { hasProject: false, hasNamedProject: false, isChatMode: false }).items().map((i) => i.key), ['sidebar', 'browser'])
})

test('⋯ works by keyboard: arrows move, Enter runs, Esc closes and gives the focus back', () => {
  const { v, calls, items } = bar(['split', 'bottom'])
  const els = [0, 1].map((i) => ({ focus: () => { globalThis.document.activeElement = els[i] } }))
  const before = globalThis.document
  globalThis.document = { activeElement: null }
  try {
    Object.defineProperty(v, 'headerMoreItems', { get: items })
    Object.assign(v, { runHeaderMoreItem: headerFoldMethods.runHeaderMoreItem, headerMoreOpen: false, $el: { querySelectorAll: () => els } })
    const press = (key) => headerFoldMethods.onHeaderMoreKey.call(v, { key, preventDefault() {} })
    press('Enter')
    assert.equal(v.headerMoreOpen, true)
    assert.equal(document.activeElement, els[0])
    press('ArrowDown')
    assert.equal(document.activeElement, els[1])
    press('Enter')
    assert.deepEqual(calls, ['focus', 'split'])
    assert.equal(v.headerMoreOpen, false)
    press('ArrowDown'); calls.length = 0
    press('Escape')
    assert.equal(v.headerMoreOpen, false)
    assert.deepEqual(calls, ['focus'])
  } finally { globalThis.document = before }
})

test('status bar ⋯ menu sits above its mask, opens panel on pick, supports keyboard & recording aria-label, and closes when widened', () => {
  const maskZ = Number((scss.match(/\.theme-menu-mask\s*\{[^}]*z-index:\s*(\d+)/) || [])[1])
  const menuZ = Number((scss.match(/\.status-more-menu\s*\{[^}]*z-index:\s*(\d+)/) || [])[1])
  assert.ok(Number.isFinite(maskZ) && Number.isFinite(menuZ) && menuZ > maskZ, `status-more-menu z-index (${menuZ}) must exceed theme-menu-mask (${maskZ})`)
  assert.match(page, /class="status-more-btn"[\s\S]*@keydown="onStatusMoreKey"/)
  assert.match(page, /class="theme-menu status-more-menu"[\s\S]*@keydown="onStatusMoreKey"/)

  let openedPanel = null
  const calls = []
  const v = {
    statusMoreOpen: false,
    bottomToolsList: [{ key: 'clipboard', label: '剪贴板' }, { key: 'favorites', label: '收藏夹' }],
    showToolsPanel: false,
    activeToolKey: '',
    isRecording: true,
    hasNamedProject: true,
    versionWorkStatus: { enabled: true, working: true, onDraft: false },
    versionWorkStatusLabel: '上个版本之后改动了 1 个文件',
    collabLinked: false,
    $t: (k) => k,
    $nextTick: (fn) => fn(),
    openToolFromStatusBar(key) { this.showToolsPanel = true; this.activeToolKey = key; openedPanel = key; calls.push('tool:' + key) },
    openSettingsTab(opts) { calls.push('settings:' + opts.nav) },
    goHandleAdoptConflict() { calls.push('version') },
    openCollab(mode) { calls.push('collab:' + mode) },
    focusStatusMore() { calls.push('focus') },
    runStatusMoreItem: headerFoldMethods.runStatusMoreItem,
  }
  Object.defineProperty(v, 'statusMoreItems', { get: () => headerFoldComputed.statusMoreItems.call(v) })

  // Screen reader label announces active recording state
  assert.match(headerFoldComputed.statusMoreAriaLabel.call(v), /workbench\.recordingActive/)
  v.isRecording = false
  assert.equal(headerFoldComputed.statusMoreAriaLabel.call(v), 'workbench.moreTools')
  v.isRecording = true

  // Picking a menu item closes the menu and genuinely opens the target panel
  const els = v.statusMoreItems.map(() => ({ focus() { globalThis.document.activeElement = this } }))
  const beforeDoc = globalThis.document
  const beforeWin = globalThis.window
  globalThis.document = { activeElement: null }
  globalThis.window = { innerWidth: 390 }
  try {
    v.$el = { querySelectorAll: () => els, querySelector: () => null }
    const press = (key) => headerFoldMethods.onStatusMoreKey.call(v, { key, preventDefault() {} })
    press('Enter')
    assert.equal(v.statusMoreOpen, true)
    assert.equal(document.activeElement, els[0])
    press('Enter')
    assert.equal(v.statusMoreOpen, false)
    assert.equal(v.showToolsPanel, true)
    assert.equal(openedPanel, 'clipboard')
    assert.deepEqual(calls, ['focus', 'tool:clipboard'])

    // ArrowDown -> recording item -> Escape closes without running
    calls.length = 0
    press('ArrowDown')
    assert.equal(v.statusMoreOpen, true)
    press('ArrowDown')
    assert.equal(document.activeElement, els[1])
    press('Escape')
    assert.equal(v.statusMoreOpen, false)
    assert.deepEqual(calls, ['focus'])

    // Widening window past 768px closes an open status-more menu
    v.statusMoreOpen = true
    globalThis.window = { innerWidth: 1024 }
    headerFoldMethods.fitHeader.call(v)
    assert.equal(v.statusMoreOpen, false)
  } finally {
    globalThis.document = beforeDoc
    globalThis.window = beforeWin
  }
})
