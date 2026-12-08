// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2055 (spec readiness/specs/S1-shell-model.md): the focused pane's active tab is the single source of truth
// for the rail highlight and the side panel; one tab per plugin across both panes; global plugin tabs survive a
// no-project restart.
import test from 'node:test'
import assert from 'node:assert/strict'
import { contextPluginOf, shellSideFor, railActiveKey } from '../../src/pages/project-overview/shellContext.js'
import { pluginWorkspaceTabMethods } from '../../src/pages/project-overview/pluginWorkspaceTabs.js'
import { restore } from '../../src/pages/project-overview/tabSnapshot.js'

const view = (placement, scope = 'global') => ({ id: placement, placement, scope, url: 'x' })
const P = {
  calendar: { key: 'plugin-calendar', pluginId: 'calendar', hasDeclaredViews: true, views: [view('sidebar'), view('workspace')], sidebarView: view('sidebar'), workspaceView: view('workspace') },
  venture: { key: 'plugin-aifirm-partner', pluginId: 'aifirm-partner', hasDeclaredViews: true, views: [view('workspace'), view('sidebar')], sidebarView: view('sidebar'), workspaceView: view('workspace') },
  tabular: { key: 'plugin-tabular-review', pluginId: 'tabular-review', hasDeclaredViews: true, views: [view('workspace', 'project')], sidebarView: null, workspaceView: view('workspace', 'project') },
  search: { key: 'plugin-search', pluginId: 'search', hasDeclaredViews: true, views: [view('sidebar', 'project')], sidebarView: view('sidebar', 'project'), workspaceView: null },
}
const plugins = Object.values(P)
const tab = (pluginId) => ({ id: `plugin-${pluginId}`, tabType: 'plugin', pluginId })
const file = { id: 7, name: 'memo.docx' }
const welcome = { id: 'welcome', tabType: 'welcome' }

test('a plugin tab with a workspace view is the context; a side-only plugin never is', () => {
  assert.equal(contextPluginOf(tab('calendar'), plugins), P.calendar)
  assert.equal(contextPluginOf(tab('search'), plugins), null)
  assert.equal(contextPluginOf(file, plugins), null)
  assert.equal(contextPluginOf(tab('gone'), plugins), null)
})

test('a plugin tab shows its own side view, or collapses the panel when it has none', () => {
  assert.deepEqual(shellSideFor(tab('aifirm-partner'), plugins, { leftPaneKey: 'plugin-calendar', lastCorePaneKey: 'files' }), { paneKey: 'plugin-aifirm-partner' })
  assert.deepEqual(shellSideFor(tab('tabular-review'), plugins, { leftPaneKey: 'files', lastCorePaneKey: 'files' }), { paneKey: null })
})

test('the owner screenshot: switching to another tab leaves no stale plugin panel behind', () => {
  // Venture AI's panel was open; the lawyer switches to a file or the welcome tab.
  assert.deepEqual(shellSideFor(file, plugins, { leftPaneKey: 'plugin-aifirm-partner', lastCorePaneKey: 'files' }), { paneKey: 'files' })
  assert.deepEqual(shellSideFor(welcome, plugins, { leftPaneKey: 'plugin-calendar', lastCorePaneKey: null }), { paneKey: null })
})

test('working through documents never moves a core or side-only panel', () => {
  for (const leftPaneKey of ['files', 'plugin-search', 'version', 'market']) {
    assert.equal(shellSideFor(file, plugins, { leftPaneKey, lastCorePaneKey: 'files' }), null, leftPaneKey)
  }
  assert.equal(shellSideFor(null, plugins, { leftPaneKey: 'files', lastCorePaneKey: 'files' }), null)
})

test('the rail highlights the open core panel, otherwise the active context, even with the panel collapsed', () => {
  const base = { plugins, contextKey: 'plugin-calendar' }
  assert.equal(railActiveKey({ ...base, leftPaneKey: 'plugin-calendar', sidebarCollapsed: false }), 'plugin-calendar')
  assert.equal(railActiveKey({ ...base, leftPaneKey: 'plugin-calendar', sidebarCollapsed: true }), 'plugin-calendar')
  assert.equal(railActiveKey({ ...base, leftPaneKey: 'files', sidebarCollapsed: false }), 'files')
  assert.equal(railActiveKey({ plugins, contextKey: null, leftPaneKey: 'files', sidebarCollapsed: true }), null)
  assert.equal(railActiveKey({ plugins, contextKey: null, leftPaneKey: 'plugin-search', sidebarCollapsed: false }), 'files')
})

function workbench(left, right, extra = {}) {
  return {
    ...pluginWorkspaceTabMethods,
    leftFiles: left, rightFiles: right, activeFileIdLeft: left[0]?.id ?? null, activeFileIdRight: right[0]?.id ?? null,
    splitMode: right.length > 0, focusedPane: 'left', hasProject: false, isLooseWorkspace: false,
    dynamicPluginsLoaded: true, dynamicPlugins: plugins, lastActiveIdsByMode: { left: {}, right: {} },
    saveActiveIdsByMode() {}, triggerWorkbenchResize() {}, $nextTick: (fn) => fn && fn(), ...extra,
  }
}

test('one tab per plugin across both panes: a restored duplicate in the right pane is removed', () => {
  const w = workbench([file, tab('calendar')], [tab('calendar')])
  w.activeFileIdRight = 'plugin-calendar'
  w.reconcilePluginTabs()
  const all = [...w.leftFiles, ...w.rightFiles].filter((t) => t.pluginId === 'calendar')
  assert.equal(all.length, 1)
  assert.equal(w.leftFiles.some((t) => t.pluginId === 'calendar'), true)
  assert.equal(w.activeFileIdRight, null)
})

test('a plugin update keeps its one open tab (no drop, no duplicate)', () => {
  const w = workbench([tab('calendar')], [])
  w.dynamicPlugins = plugins.map((p) => (p.pluginId === 'calendar' ? { ...p, version: '1.2.0', label: '日程' } : p))
  w.reconcilePluginTabs()
  assert.deepEqual(w.leftFiles.map((t) => [t.id, t.name]), [['plugin-calendar', '日程']])
})

test('global plugin tabs survive a no-project restore; the snapshot is not rewritten without them', () => {
  const snap = { v: 1, left: [{ id: 'welcome', tabType: 'welcome', name: 'Welcome' }, { id: 'plugin-calendar', tabType: 'plugin', pluginId: 'calendar', name: 'Schedule' }], right: [], activeLeft: 'plugin-calendar', activeRight: null }
  const out = restore(snap, { hasProject: false })
  assert.deepEqual(out.leftFiles.map((t) => t.id), ['welcome', 'plugin-calendar'])
  assert.equal(out.activeLeft, 'plugin-calendar')
})

test('a legacy calendar tab restored after the plugin list arrived is migrated and deduplicated (owner: two 日程 tabs)', () => {
  // Restore waits on the file-index request, so it can finish after loadDynamicPlugins already ran its migration.
  const w = workbench([file, tab('calendar')], [{ id: 'calendar', tabType: 'calendar', name: '日程' }])
  w.activeFileIdRight = 'calendar'
  w.reconcilePluginTabs()
  const calendars = [...w.leftFiles, ...w.rightFiles].filter((t) => t.id === 'calendar' || t.pluginId === 'calendar')
  assert.deepEqual(calendars.map((t) => t.id), ['plugin-calendar'])
  assert.notEqual(w.activeFileIdRight, 'calendar')
})

test('a lone legacy calendar tab becomes the plugin tab and keeps focus', () => {
  const w = workbench([{ id: 'calendar', tabType: 'calendar', name: '日程' }], [])
  w.activeFileIdLeft = 'calendar'
  w.reconcilePluginTabs()
  assert.deepEqual(w.leftFiles.map((t) => [t.id, t.tabType, t.pluginId]), [['plugin-calendar', 'plugin', 'calendar']])
  assert.equal(w.activeFileIdLeft, 'plugin-calendar')
})
