// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// project-overview.vue 的左栏面板切换状态机：toggleLeftPane / 模式级 tab 记忆持久化。
// 经展开进组件 methods（纯搬移，Phase 1 外置），`this` 即 project-overview 页面实例。

import { isGlobalPlugin, hasPluginNavigation, canOpenPluginWorkspace } from '@/utils/pluginViews.js'
import { shellSideFor, isContextPaneKey, isContextPlugin } from './shellContext.js'
import { migrateLeftPaneKey } from '@/config/leftSidebarPlugins.js'
import { track } from '@/utils/telemetryClient.js'
import { isPaneAllowedWithoutProject, workbenchStorageKey } from './noProjectShell.js'

export const panelSwitchingMethods = {
    toggleExplorerSearch() {
      this.toggleLeftPane(this.leftPaneKey === 'plugin-search' ? 'files' : 'plugin-search')
    },
    toggleLeftPane(key) {
      // 兼容旧菜单/命令：目录列表统一在欢迎页，不再切换左栏面板。
      if (key === 'projects') return this.openProjectsPane()
      // A visible cloud/client DD entry is current, not a stale hidden-pane preference.
      if (key !== 'dd-files' || (!this.isClientView && !this.ddCloudTrack)) key = migrateLeftPaneKey(key)
      // 无项目态（dev-board#1047）：只有全局面板能开。项目面板不挂载——它们带着
      // projectId=null 空转会打出 /api/projects/null/... 请求。菜单 / 命令面板 / 旧存量值
      // 都可能把一个项目面板的 key 送进来，这里是唯一的闸。
      if ((!this.hasProject || this.isLooseWorkspace) && !isPaneAllowedWithoutProject(key) && !isGlobalPlugin(this.dynamicPlugins.find(p => p.key === key))) return
      // 团队 vault 是启动器：打开（或聚焦）vault 标签，左栏保持原样
      if (key === 'vault') return this.openVaultTab()
      if (key === 'assistants' && !this.assistantsAvailable) return
      const plugin = this.dynamicPlugins.find(p => p.key === key)
      if (key?.startsWith('plugin-') && !hasPluginNavigation(plugin)) return
      // Workspace-only plugins leave the current panel and its inputs untouched.
      if (plugin?.hasDeclaredViews && !plugin.sidebarView) {
        this.openPluginTab(plugin.pluginId)
        return
      }
      // 埋点：三分支语义分开记（staging 特殊 / 同 key 收展 / 异 key 真切换），
      // 否则「切面板」数会被「折叠侧栏」污染
      track('ui.nav', {
        panelKey: String(key || ''),
        branch: key === 'staging' ? 'staging'
          : (this.leftPaneKey === key ? 'collapse_toggle' : 'switch')
      })
      if (key === 'staging') {
        // Toggle staging visibility
        if (this.showStagingArea) {
          // Currently showing, collapse it
          this.stagingPinned = false
          this.stagingManuallyCollapsed = true
        } else {
          // Currently hidden, expand it
          this.stagingPinned = true
          this.stagingManuallyCollapsed = false
          this.sidebarCollapsed = false
        }
        return
      }

      // 记录当前活跃 tab 到当前模式
      const oldKey = this.leftPaneKey
      if (oldKey) {
        this.lastActiveIdsByMode.left[oldKey] = this.activeFileIdLeft
        this.lastActiveIdsByMode.right[oldKey] = this.activeFileIdRight
      }

      if (this.leftPaneKey === key) {
        // 收展走统一出口（dev-board#727）：与顶栏的收起按钮共用同一个
        // toggleSidebar，确保持久化与 triggerWorkbenchResize 两条路径不会各走各的。
        this.toggleSidebar()
      } else {
        this.leftPaneKey = key
        if (this.sidebarCollapsed) this.toggleSidebar()

        // 「只看《某份文件》的历史」是版本面板的临时过滤态。切到别的面板就清掉，
        // 否则律师下次回到版本面板，还端着上一次右键那份文件的过滤条。
        if (key !== 'version') this.versionFileFilter = null

        // 标签常驻、与左栏面板解耦（dev-board#394）：切面板不再按 lastActiveIdsByMode
        // 换活跃标签，也不再因「新面板下不可见」把 activeFileId 置空——律师点一下
        // 插件中心，正在改的催款函不该凭空没了。lastActiveIdsByMode 仍照记，
        // 关标签时的兜底（fileOpenTabs.js）与存量本地存储都还读它。
      }

      // C16 (retest 0.91.1): on a lawyer's own case the pane leads with the lawyer side (「这份案卷的客户」when shared,
      // the client Q&A assistant); opening the client join page (「输入访问码 · 加入项目」) there sent the lawyer to the
      // client side. Patrol 1202-0045: same for a case not shared yet. It stays one click away in the pane.
      if (key === 'dd-client' && !(this.hasNamedProject && !this.isClientView)) this.openDdClientTab()
      if (key === 'assistants' && !this.sidebarCollapsed) this.openOnlyAssistant()

      // 插件的 rail 入口 = 聚焦或打开它唯一的工作区标签（dev-board#2055），左栏随后由 syncShellToActiveTab 跟随标签；
      // 再点一次是收起，不重开标签
      if (plugin && !this.sidebarCollapsed && isContextPlugin(plugin) && canOpenPluginWorkspace(plugin, this.hasProject && !this.isLooseWorkspace)) this.openPluginTab(plugin.pluginId)

      // Persistence：有项目按项目分，无项目落 global_*（此前无项目态写的是 project_null_*）
      uni.setStorageSync(workbenchStorageKey(this.projectId, 'leftPaneKey'), key)
      this.saveActiveIdsByMode()
    },
    // 外壳模型（dev-board#2055，readiness/specs/S1-shell-model.md）：焦点窗格的活跃标签决定左栏。
    // 插件上下文标签 → 它的侧视图；它没有侧视图 → 收起（不留空标题）；其它标签把残留的插件面板换回上一个工具面板。
    // 外壳自己收起的，换到有面板的上下文再展开；用户手动收起的不动，也不改写收起偏好。对话模式与客户视角不参与。
    syncShellToActiveTab() {
      if (!this.dynamicPluginsLoaded || this.isChatMode || this.isClientView) return
      const before = { key: this.leftPaneKey, collapsed: this.sidebarCollapsed }
      const side = shellSideFor(this.shellActiveTab, this.dynamicPlugins, { leftPaneKey: this.leftPaneKey, lastCorePaneKey: this.lastCorePaneKey })
      if (side && side.paneKey === null) {
        if (isContextPaneKey(this.leftPaneKey, this.dynamicPlugins)) this.leftPaneKey = this.lastCorePaneKey || null
        if (!this.sidebarCollapsed) {
          this.sidebarCollapsed = true
          this.shellAutoCollapsed = true
        }
      } else {
        if (side) this.leftPaneKey = side.paneKey
        if (this.shellAutoCollapsed && this.leftPaneKey) {
          this.sidebarCollapsed = false
          this.shellAutoCollapsed = false
        }
      }
      if (!this.leftPaneKey && !this.sidebarCollapsed) this.sidebarCollapsed = true
      if (this.leftPaneKey !== before.key && this.leftPaneKey) uni.setStorageSync(workbenchStorageKey(this.projectId, 'leftPaneKey'), this.leftPaneKey)
      if (this.sidebarCollapsed !== before.collapsed) this.$nextTick(() => this.triggerWorkbenchResize())
    },
    saveActiveIdsByMode() {
      uni.setStorageSync(workbenchStorageKey(this.projectId, 'activeTabsByMode'), this.lastActiveIdsByMode)
    },
    onLeftPluginClick(key) {
      // 兼容旧调用（若仍有地方使用）
      this.toggleLeftPane(key)
    },
}
