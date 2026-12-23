// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 项目概览在工作台里的宿主接线（dev-board#2641）：中栏什么时候是概览、身份与成员从哪来、
// 概览里点出去的动作各落到哪个既有入口。方法组经展开进页面，`this` 即 project-overview 页面实例。
import { importDroppedFiles, chooseAndImportFiles } from '@/utils/projectImport.js'
import { adoptProjectFiles, expireOverviewPart, loadOverviewPart, overviewPart } from '@/utils/projectOverviewStore.js'
import { clientMembership } from '@/components/project-home/overviewNext.js'
import { errorText } from '@/utils/errorToast.js'

export function projectOverviewPaneData() {
  return {
    // 标签快照恢复完之前不画概览：上次开着文档的话，它会先闪一下再被文档盖掉
    tabsRestored: false,
    projectImporting: false,
    // 身份、项目、成员的读取已经有结论（含失败）。失败时按只读处理，不让页面一直空着
    permissionUserSettled: false,
    projectInfoFailed: false,
    projectMembersFailed: false,
    // 案件库的参与人名单已成功并入 projectMembers
    cloudMembersMerged: false,
  }
}

export const projectOverviewPaneComputed = {
  /** 中栏的位置归项目概览：命名项目、不分屏、一个标签都没开（对话模式下还要画布展开着） */
  overviewCenter() {
    return this.hasNamedProject && !this.splitMode && this.leftFiles.length === 0
      && (!this.isChatMode || this.chatCanvasVisible)
  },
  showProjectNext() {
    return this.overviewCenter && this.tabsRestored
  },
  overviewIsClient() {
    if (this.isClientView) return true
    const uid = this.currentUser && this.currentUser.id
    if (uid == null) return false
    if (String(this.currentUser.role || '').toUpperCase() === 'CLIENT') return true
    const me = (this.localProjectMembers || []).find((m) => m.userId != null && String(m.userId) === String(uid))
    return !!me && String(me.role || '').startsWith('CLIENT')
  },
  overviewAccessReady() {
    if (this.isClientView || this.canWriteProject || this.projectInfoFailed) return true
    return this.permissionUserSettled && this.projectInfoLoaded
      && (this.localProjectMembersLoaded || this.projectMembersFailed)
  },
  overviewHasClients() {
    return clientMembership({
      localLoaded: this.localProjectMembersLoaded && String(this.localProjectMembersProjectId) === String(this.projectId),
      // 协作状态还没读到时不知道进没进案件库
      linked: this.collabCloud ? !!this.collabCloud.linked : null,
      cloudMerged: this.cloudMembersMerged,
      clientCount: this.projectClientCount,
    })
  },
  /** 对话清单头几条的样子；变了说明有新对话、改名或删除 */
  overviewConversationKey() {
    return (this.chatHistoryList || []).slice(0, 6).map((c) => c.id + '|' + c.title).join('\n')
  },
}

export const projectOverviewPaneMethods = {
  refreshProjectOverview() {
    for (const name of ['projectNext', 'projectHome']) {
      const pane = this.$refs[name]
      if (pane && pane.refresh) pane.refresh()
    }
  },
  /** 文件清单变了：资源管理器刚拉过整棵树就直接用，没有它才重取 */
  syncOverviewFiles(event) {
    const pid = this.projectId
    if (!this.hasNamedProject || this.overviewIsClient) return
    if (event && event.projectId != null && String(event.projectId) !== String(pid)) return
    const tree = this.$refs.fileTree
    if (tree && tree.showTree && tree.viewMode !== 'recycle' && Array.isArray(tree.allFiles)) adoptProjectFiles(pid, tree.allFiles)
    else if (this.showProjectNext) loadOverviewPart(pid, 'files', { restart: true })
    else expireOverviewPart(pid, 'files')
  },
  overviewRootNames() {
    const part = overviewPart(this.projectId, 'files')
    return (part && part.data && part.data.rootNames) || []
  },
  syncOverviewConversations(key, before) {
    if (!this.showProjectNext || !overviewPart(this.projectId, 'conversations')) return
    loadOverviewPart(this.projectId, 'conversations', { restart: !!before })
  },
  /** 概览各组的「查看全部」 */
  onOverviewViewAll(group) {
    if (group === 'tasks') this.openCalendarTab()
    else if (group === 'files') this.showLeftPane('files')
    else if (group === 'conversations') {
      if (!this.showAiPanel) this.toggleAiPanel()
      this.rightPaneKey = 'ai'
      if (!this.showHistoryDrawer) this.toggleHistoryDrawer()
    }
  },
  /** toggleLeftPane 对同一个 key 是收起；这里只要它露出来 */
  showLeftPane(key) {
    if (this.leftPaneKey !== key || this.sidebarCollapsed) this.toggleLeftPane(key)
  },
  /** 与标签栏「＋」同一个菜单，贴着被点的按钮打开 */
  onOverviewNewDocument(trigger) {
    this.tabsPlusPane = 'left'
    this.$refs.tabsPlusMenu?.open({ anchor: trigger ? trigger.getBoundingClientRect() : null, trigger })
  },
  onOverviewChooseFiles() {
    return this.runOverviewImport((pid) => chooseAndImportFiles(pid, () => { this.projectImporting = true }))
  },
  onOverviewImportFiles(files) {
    this.projectImporting = true
    return this.runOverviewImport((pid) => importDroppedFiles(pid, files))
  },
  async runOverviewImport(run) {
    const pid = Number(this.projectId)
    try {
      if (!(await run(pid))) return
      const tree = this.$refs.fileTree
      // 资源管理器在场就让它重拉（它会发 awd:files-changed，概览直接接过去）
      if (tree && tree.loadFiles) await tree.loadFiles()
      else await loadOverviewPart(pid, 'files', { restart: true })
    } catch (e) {
      uni.showToast({ title: errorText(e, this.$t('fileTree.importFileFailedRetry')), icon: 'none' })
    } finally {
      this.projectImporting = false
    }
  },
}
