// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { serializeTab, restore } from '../../src/pages/project-overview/tabSnapshot.js'
import { isContextEligibleTab } from '../../src/pages/project-overview/activeTabContext.js'

const source = readFileSync(new URL('../../src/pages/project-overview/panelSwitching.js', import.meta.url), 'utf8')
const { panelSwitchingMethods } = await import('data:text/javascript;base64,' + Buffer.from(readFileSync(new URL('../../src/utils/pluginViews.js', import.meta.url), 'utf8').replace(/export /g, '') + '\n' + readFileSync(new URL('../../src/pages/project-overview/shellContext.js', import.meta.url), 'utf8').replace(/^import .*$/gm, '').replace(/export /g, '') + '\n' + source.replace(/^import .*$/gm, '') + '\nconst migrateLeftPaneKey = key => key; const track = () => {}; const isPaneAllowedWithoutProject = () => false; const workbenchStorageKey = () => "pane";').toString('base64'))

test('rail click opens the plugin workspace instead of only selecting a narrow pane', () => {
  const opened = []
  globalThis.uni = { setStorageSync() {} }
  const vm = { hasProject: true, projectId: 1, leftPaneKey: 'files', lastActiveIdsByMode: { left: {}, right: {} }, dynamicPlugins: [{ key: 'plugin-tencent-meeting', pluginId: 'tencent-meeting' }], openPluginTab(id) { opened.push(id) }, saveActiveIdsByMode() {}, toggleSidebar() { this.sidebarCollapsed = !this.sidebarCollapsed } }
  panelSwitchingMethods.toggleLeftPane.call(vm, 'plugin-tencent-meeting')
  assert.deepEqual(opened, ['tencent-meeting'])
  panelSwitchingMethods.toggleLeftPane.call(vm, 'plugin-tencent-meeting')
  assert.equal(vm.sidebarCollapsed, true)
  assert.deepEqual(opened, ['tencent-meeting'], 'collapse never reopens the workspace')
  panelSwitchingMethods.toggleLeftPane.call(vm, 'plugin-tencent-meeting')
  assert.equal(vm.sidebarCollapsed, false)
  assert.deepEqual(opened, ['tencent-meeting', 'tencent-meeting'])
})

test('plugin snapshot only keeps identity and is never a document context', () => {
  const tab = { id: 'plugin-tencent-meeting', tabType: 'plugin', pluginId: 'tencent-meeting', name: '腾讯会议', url: 'https://untrusted.invalid', permissions: ['editor'], devInstalled: true }
  assert.deepEqual(serializeTab(tab), { id: tab.id, tabType: 'plugin', pluginId: tab.pluginId, name: tab.name })
  assert.equal(isContextEligibleTab(tab), false)
  const snapshot = { v: 1, left: [tab], right: [{ ...tab, id: 'duplicate' }], splitMode: true }
  const restored = restore(snapshot)
  assert.equal(restored.leftFiles.length + restored.rightFiles.length, 1)
  // dev-board#2055: plugin tabs restore without a project too (global views such as Schedule open there);
  // reconcilePluginTabs drops project-scoped ones once the plugin list arrives.
  assert.equal(restore(snapshot, { hasProject: false }).leftFiles.length, 1)
})

const { pluginWorkspaceTabMethods } = await import('../../src/pages/project-overview/pluginWorkspaceTabs.js')
const { tabSnapshotMethods } = await import('../../src/pages/project-overview/tabSnapshot.js')
const plugin = (id = 'tencent-meeting') => ({ pluginId: id, key: `plugin-${id}`, label: id, hasFrontend: true, frontendEntry: `/api/plugin-web/${id}/index.html`, permissions: ['file_read'], devInstalled: false })
function workbench(extra = {}) {
  const vm = { hasProject: true, dynamicPlugins: [plugin(), plugin('due-diligence')], dynamicPluginsLoaded: true,
    leftFiles: [], rightFiles: [], activeFileIdLeft: null, activeFileIdRight: null, splitMode: false, focusedPane: 'left',
    lastActiveIdsByMode: { left: {}, right: {} }, saveActiveIdsByMode() {}, $nextTick(fn) { fn() }, triggerWorkbenchResize() {}, ...extra }
  return Object.assign(vm, pluginWorkspaceTabMethods)
}

test('plugins open as independent tabs and refocus a singleton across panes', () => {
  const vm = workbench({ splitMode: true, focusedPane: 'right' })
  vm.openPluginTab('tencent-meeting')
  const first = vm.rightFiles[0]
  assert.equal(vm.activeFileIdRight, 'plugin-tencent-meeting')
  vm.focusedPane = 'left'
  vm.openPluginTab('due-diligence')
  assert.equal(vm.activeFileIdLeft, 'plugin-due-diligence')
  vm.openPluginTab('tencent-meeting')
  assert.equal(vm.focusedPane, 'right')
  assert.equal(vm.rightFiles[0], first)
  assert.equal(vm.leftFiles.length + vm.rightFiles.length, 2)
})

test('no-project and unavailable plugin entry cannot open a workspace', () => {
  const vm = workbench({ hasProject: false })
  vm.openPluginTab('tencent-meeting')
  vm.hasProject = true
  vm.openPluginTab('uninstalled')
  assert.deepEqual(vm.leftFiles, [])
})

test('workspace uses live manifest metadata; snapshot fields cannot grant permissions or change URL', () => {
  const vm = workbench()
  vm.openPluginTab('tencent-meeting')
  const tab = vm.leftFiles[0]
  Object.assign(tab, { frontendEntry: 'https://untrusted.invalid', permissions: ['editor'], devInstalled: true })
  let entries = vm.pluginWorkspaceTabs(vm.leftFiles)
  assert.equal(entries[0].plugin, vm.dynamicPlugins[0])
  assert.equal(entries[0].plugin.frontendEntry, '/api/plugin-web/tencent-meeting/index.html')
  assert.deepEqual(entries[0].plugin.permissions, ['file_read'])
  assert.equal(entries[0].plugin.devInstalled, false)
  vm.dynamicPlugins = [{ ...plugin(), permissions: [], frontendEntry: '/api/plugin-web/tencent-meeting/v2.html' }]
  entries = vm.pluginWorkspaceTabs(vm.leftFiles)
  assert.equal(entries[0].plugin.frontendEntry, '/api/plugin-web/tencent-meeting/v2.html')
  assert.deepEqual(entries[0].plugin.permissions, [])
})

test('switching active files does not remove either plugin from the mounted pool; closing does', () => {
  const vm = workbench()
  vm.openPluginTab('tencent-meeting')
  vm.openPluginTab('due-diligence')
  const initial = vm.pluginWorkspaceTabs(vm.leftFiles).map(e => e.tab)
  vm.leftFiles.push({ id: 42, fileType: 'docx' })
  vm.activeFileIdLeft = 42
  assert.deepEqual(vm.pluginWorkspaceTabs(vm.leftFiles).map(e => e.tab), initial)
  vm.leftFiles.splice(0, 1)
  assert.deepEqual(vm.pluginWorkspaceTabs(vm.leftFiles).map(e => e.tab.pluginId), ['due-diligence'])
})

test('authoritative removal cleans both panes and stale active memories, preserving other tabs', () => {
  const vm = workbench({ splitMode: true })
  vm.leftFiles.push({ id: 11, name: 'file' })
  vm.openPluginTab('tencent-meeting')
  vm.focusedPane = 'right'
  vm.openPluginTab('due-diligence')
  vm.lastActiveIdsByMode.left['plugin-tencent-meeting'] = vm.activeFileIdLeft
  vm.lastActiveIdsByMode.right.files = vm.activeFileIdRight
  vm.dynamicPlugins = []
  vm.reconcilePluginTabs()
  assert.deepEqual(vm.leftFiles, [{ id: 11, name: 'file' }])
  assert.deepEqual(vm.rightFiles, [])
  assert.equal(vm.activeFileIdLeft, 11)
  assert.equal(vm.activeFileIdRight, null)
  assert.equal(vm.lastActiveIdsByMode.left['plugin-tencent-meeting'], null)
  assert.equal(vm.lastActiveIdsByMode.right.files, null)
})

test('restored tabs wait for an authoritative list; a failed first request cannot mount or delete them', () => {
  const vm = workbench({ dynamicPluginsLoaded: false, dynamicPlugins: [], leftFiles: [{ id: 'plugin-tencent-meeting', tabType: 'plugin', pluginId: 'tencent-meeting', name: 'old' }] })
  vm.reconcilePluginTabs()
  assert.equal(vm.leftFiles.length, 1)
  assert.deepEqual(vm.pluginWorkspaceTabs(vm.leftFiles), [])
  vm.dynamicPlugins = [plugin()]
  vm.dynamicPluginsLoaded = true
  vm.reconcilePluginTabs()
  assert.equal(vm.leftFiles[0].name, 'tencent-meeting')
  assert.equal(vm.pluginWorkspaceTabs(vm.leftFiles).length, 1)
  vm.dynamicPlugins = []
  vm.reconcilePluginTabs()
  assert.deepEqual(vm.leftFiles, [])
})

test('snapshot finishing after plugin list still reconciles unavailable entries', async () => {
  const tab = { id: 'plugin-removed', tabType: 'plugin', pluginId: 'removed', name: 'old' }
  const vm = workbench({ projectId: 1, $tabStorage: { getStorageSync() { return { v: 1, left: [tab], right: [] } } } })
  Object.assign(vm, tabSnapshotMethods)
  vm.scheduleTabSnapshotSave = () => {}
  await vm.restoreTabSnapshot()
  assert.deepEqual(vm.leftFiles, [])
  assert.equal(vm.activeFileIdLeft, null)
})

test('plugin tabs cannot be duplicated with an Alt drag', async () => {
  const dragSource = readFileSync(new URL('../../src/pages/project-overview/tabDragSplit.js', import.meta.url), 'utf8')
  const { tabDragSplitMethods } = await import('data:text/javascript;base64,' + Buffer.from(dragSource.replace(/^import .*$/gm, '')).toString('base64'))
  const vm = workbench()
  vm.openPluginTab('tencent-meeting')
  assert.equal(tabDragSplitMethods.canDualOpenTab.call(vm, 'plugin-tencent-meeting', 'left'), false)
})


test('sidebar workspace status reflects actual visible panes without changing tab or sidebar selection', () => {
  const vm = workbench({ leftPaneKey: 'files' })
  assert.equal(vm.workspaceTabState('plugin', 'tencent-meeting'), 'closed')
  vm.openPluginTab('tencent-meeting')
  assert.equal(vm.workspaceTabState('plugin', 'tencent-meeting'), 'active')
  vm.leftFiles.push({ id: 42, fileType: 'docx' }); vm.activeFileIdLeft = 42
  assert.equal(vm.workspaceTabState('plugin', 'tencent-meeting'), 'open')
  assert.equal(vm.activeFileIdLeft, 42)
  assert.equal(vm.leftPaneKey, 'files')
  vm.rightFiles.push({ id: 'dd-client', tabType: 'dd-client' }); vm.activeFileIdRight = 'dd-client'
  assert.equal(vm.workspaceTabState('dd-client'), 'open')
  vm.splitMode = true
  assert.equal(vm.workspaceTabState('dd-client'), 'active')
  vm.rightFiles = []
  assert.equal(vm.workspaceTabState('dd-client'), 'closed')
})

test('workspace navigation reveals an existing plugin in a hidden right pane without duplicating it', () => {
  const vm = workbench({ splitMode: true, focusedPane: 'right' })
  vm.openPluginTab('tencent-meeting')
  const existing = vm.rightFiles[0]
  vm.splitMode = false
  assert.equal(vm.workspaceTabState('plugin', 'tencent-meeting'), 'open')
  vm.openPluginTab('tencent-meeting')
  assert.equal(vm.splitMode, true)
  assert.equal(vm.workspaceTabState('plugin', 'tencent-meeting'), 'active')
  assert.equal(vm.rightFiles[0], existing)
  assert.equal(vm.rightFiles.length, 1)
  assert.equal(vm.leftFiles.length, 0)
})


test('calendar rail opens its workspace even when it also has a real sidebar', () => {
  const opened = []
  globalThis.uni = { setStorageSync() {} }
  const vm = { hasProject: true, projectId: 1, leftPaneKey: 'files', lastActiveIdsByMode: { left: {}, right: {} },
    // Shape of official-plugins/calendar/manifest.json: a sidebar view and a workspace view, both global.
    dynamicPlugins: [{ key: 'plugin-calendar', pluginId: 'calendar', hasDeclaredViews: true, views: [{ id: 'sidebar', placement: 'sidebar', scope: 'global' }, { id: 'main', placement: 'workspace', scope: 'global' }], sidebarView: { id: 'sidebar', placement: 'sidebar', scope: 'global' }, workspaceView: { id: 'main', placement: 'workspace', scope: 'global' } }],
    openPluginTab: id => opened.push(id), saveActiveIdsByMode() {}, toggleSidebar() {} }
  panelSwitchingMethods.toggleLeftPane.call(vm, 'plugin-calendar')
  assert.equal(vm.leftPaneKey, 'plugin-calendar')
  assert.deepEqual(opened, ['calendar'])
})

const declaredPlugin = (placements, scopes = {}) => {
  const views = placements.map(placement => ({ id: placement, placement, scope: scopes[placement] || 'project', url: '/api/plugin-web/test/' + placement + '.html' }))
  return { ...plugin('test'), hasDeclaredViews: true, views, sidebarView: views.find(v => v.placement === 'sidebar'), workspaceView: views.find(v => v.placement === 'workspace') }
}

test('workspace-only rail preserves current panel; a plugin with a workspace opens it from the rail (dev-board#2055)', () => {
  globalThis.uni = { setStorageSync() {} }
  for (const placements of [[], ['workspace'], ['sidebar'], ['sidebar', 'workspace']]) {
    const p = declaredPlugin(placements), opened = []
    const vm = { hasProject: true, leftPaneKey: 'files', sidebarCollapsed: true, dynamicPlugins: [p],
      lastActiveIdsByMode: { left: {}, right: {} }, openPluginTab: id => opened.push(id), saveActiveIdsByMode() {}, toggleSidebar() { this.sidebarCollapsed = !this.sidebarCollapsed } }
    panelSwitchingMethods.toggleLeftPane.call(vm, p.key)
    assert.deepEqual(opened, placements.includes('workspace') ? ['test'] : [])
    assert.equal(vm.leftPaneKey, placements.includes('sidebar') ? p.key : 'files')
    assert.equal(vm.sidebarCollapsed, !placements.includes('sidebar'))
  }
})

test('no UI and sidebar-only cannot open, mount or restore a workspace', () => {
  for (const placements of [[], ['sidebar']]) {
    const vm = workbench({ dynamicPlugins: [declaredPlugin(placements)] })
    assert.equal(vm.openPluginTab('test'), false)
    vm.leftFiles.push({ id: 'plugin-test', tabType: 'plugin', pluginId: 'test' })
    assert.deepEqual(vm.pluginWorkspaceTabs(vm.leftFiles), [])
    vm.reconcilePluginTabs()
    assert.deepEqual(vm.leftFiles, [])
  }
})

test('workspace uses its own scope, not an unrelated global sidebar', () => {
  const vm = workbench({ hasProject: false, dynamicPlugins: [declaredPlugin(['sidebar', 'workspace'], { sidebar: 'global' })] })
  assert.equal(vm.openPluginTab('test'), false)
  vm.dynamicPlugins = [declaredPlugin(['workspace'], { workspace: 'global' })]
  assert.equal(vm.openPluginTab('test'), true)
  assert.equal(vm.pluginWorkspaceTabs(vm.leftFiles).length, 1)
  vm.hasProject = true; vm.isLooseWorkspace = true
  vm.dynamicPlugins = [declaredPlugin(['sidebar', 'workspace'], { sidebar: 'global' })]
  assert.equal(vm.openPluginTab('test'), false)
  vm.reconcilePluginTabs()
  assert.deepEqual(vm.leftFiles, [])
})
