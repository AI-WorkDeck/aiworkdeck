// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 插件工作区是项目级单例标签；标签只持有身份，运行配置始终取当前插件清单。
import { canOpenPluginWorkspace } from '../../utils/pluginViews.js'

export const pluginWorkspaceTabMethods = {
  workspaceTabState(tabType, pluginId) {
    let opened = false
    for (const pane of ['left', 'right']) {
      const tab = this[pane === 'left' ? 'leftFiles' : 'rightFiles'].find(item => item.tabType === tabType && (!pluginId || item.pluginId === pluginId))
      if (!tab) continue
      opened = true
      const activeId = this[pane === 'left' ? 'activeFileIdLeft' : 'activeFileIdRight']
      if ((pane === 'left' || this.splitMode) && activeId === tab.id) return 'active'
    }
    return opened ? 'open' : 'closed'
  },

  // ui.openWorkspace({ projectId }): the plugin's own workspace view inside a project the user belongs to. Another
  // project is opened the way the calendar opens one (leaveWorkbench → reLaunch); the reloaded workbench then shows
  // the tab (query openPlugin). Returns 'opened' | 'forbidden' | 'unavailable'.
  async openPluginWorkspaceInProject(pluginId, projectId, listMyProjects) {
    const plugin = this.dynamicPlugins.find(p => p.pluginId === pluginId)
    if (!plugin?.workspaceView) return 'unavailable'
    const pid = String(projectId)
    let mine
    try { mine = await listMyProjects() } catch { return 'unavailable' }
    if (!(mine || []).some(p => String(p.id) === pid)) return 'forbidden'
    if (this.hasProject && !this.isLooseWorkspace && String(this.projectId) === pid) return this.openPluginTab(pluginId) === true ? 'opened' : 'unavailable'
    const left = await this.leaveWorkbench(`/pages/project-overview/project-overview?id=${encodeURIComponent(pid)}&openPlugin=${encodeURIComponent(pluginId)}`)
    return left ? 'opened' : 'unavailable'
  },

  // After the reload: the plugin list may still be loading; it opens the tab once it arrives.
  openPendingPluginWorkspace(pluginId) {
    if (this.dynamicPluginsLoaded) this.openPluginTab(pluginId)
    else this.pendingPluginWorkspace = pluginId
  },

  openPluginTab(pluginId) {
    const plugin = this.dynamicPlugins.find(p => p.pluginId === pluginId)
    if (!canOpenPluginWorkspace(plugin, this.hasProject && !this.isLooseWorkspace)) return false
    for (const pane of ['left', 'right']) {
      const existing = this[pane === 'left' ? 'leftFiles' : 'rightFiles'].find(t => t.tabType === 'plugin' && t.pluginId === pluginId)
      if (!existing) continue
      this[pane === 'left' ? 'activeFileIdLeft' : 'activeFileIdRight'] = existing.id
      this.focusedPane = pane
      if (pane === 'right' && !this.splitMode) this.splitMode = true
      this.$nextTick(() => this.triggerWorkbenchResize())
      return true
    }
    const pane = this.splitMode && this.focusedPane === 'right' ? 'right' : 'left'
    const tab = { id: `plugin-${pluginId}`, tabType: 'plugin', pluginId, name: plugin.label }
    this[pane === 'left' ? 'leftFiles' : 'rightFiles'].push(tab)
    this[pane === 'left' ? 'activeFileIdLeft' : 'activeFileIdRight'] = tab.id
    this.focusedPane = pane
    this.$nextTick(() => this.triggerWorkbenchResize())
    return true
  },

  // 没有通过服务端清单核验的快照只能留标签占位，不能启动 iframe。
  pluginWorkspaceTabs(files) {
    return files.filter(t => t.tabType === 'plugin').flatMap(tab => {
      const plugin = this.dynamicPlugins.find(p => p.pluginId === tab.pluginId)
      return plugin && canOpenPluginWorkspace(plugin, this.hasProject && !this.isLooseWorkspace) ? [{ tab, plugin }] : []
    })
  },

  reconcilePluginTabs() {
    if (!this.dynamicPluginsLoaded) return
    // Legacy 'calendar' tabs (before the calendar became a plugin, #1538) become the plugin tab here, not only when the
    // plugin list loads: a snapshot restore can finish after that and left a second 日程 tab in the other pane.
    for (const pane of ['left', 'right']) {
      const activeKey = pane === 'left' ? 'activeFileIdLeft' : 'activeFileIdRight'
      for (const tab of this[pane === 'left' ? 'leftFiles' : 'rightFiles']) {
        if (tab.tabType !== 'calendar') continue
        const oldId = tab.id
        tab.tabType = 'plugin'; tab.pluginId = 'calendar'; tab.id = 'plugin-calendar'
        if (this[activeKey] === oldId) this[activeKey] = tab.id
      }
    }
    const valid = new Map(this.dynamicPlugins.filter(plugin => canOpenPluginWorkspace(plugin, this.hasProject && !this.isLooseWorkspace)).map(p => [p.pluginId, p]))
    const removed = new Set()
    // One tab per plugin across both panes (dev-board#2055): the first one, left pane first, stays. A legacy
    // 'calendar' tab migrated next to an existing plugin-calendar in the other pane was shown twice.
    const kept = new Set()
    for (const pane of ['left', 'right']) {
      const list = this[pane === 'left' ? 'leftFiles' : 'rightFiles']
      const activeKey = pane === 'left' ? 'activeFileIdLeft' : 'activeFileIdRight'
      for (let i = 0; i < list.length; i++) {
        const tab = list[i]
        if (tab.tabType !== 'plugin') continue
        const plugin = valid.get(tab.pluginId)
        if (plugin && !kept.has(tab.pluginId)) {
          kept.add(tab.pluginId)
          tab.name = plugin.label
          continue
        }
        list.splice(i, 1)
        if (!kept.has(tab.pluginId)) removed.add(tab.id)
        if (this[activeKey] === tab.id) this[activeKey] = list[Math.min(i, list.length - 1)]?.id ?? null
        i--
      }
    }
    for (const pane of ['left', 'right']) {
      const memory = this.lastActiveIdsByMode[pane]
      for (const key of Object.keys(memory)) if (removed.has(memory[key])) memory[key] = null
    }
    if (removed.size) this.saveActiveIdsByMode()
  },
}
