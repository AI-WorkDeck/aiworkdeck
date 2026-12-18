// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { normalizeMessageTarget } from '../../utils/messageTargets.js'
import { messageCenterRequest, messageCenterIdentity } from '../../services/messageCenter.js'
import { getDdRequestDetails, ensureLawFirmPlugin } from '../../services/api.js'
import { isGlobalPlugin } from '../../utils/pluginViews.js'
import { ACCOUNT_CHANGED_EVENT } from '../../utils/requireAccount.js'
import { errorText } from '@/utils/errorToast.js'
import { getAssignmentEntry } from '../../services/assignments.js'
import { takeNewAssignmentNotice } from '../../utils/assignmentFormat.js'

export const messageCenterTabMethods = {
  startMessageCenterBadge() {
    this._messageBadgeStopped = false
    this._messageBadgeSeq = 0
    this._assignmentWatchSince = Date.now()
    this._messageBadgeChanged = () => this.refreshMessageCenterBadge()
    this._messageBadgeAccount = () => {
      this._messageBadgeSeq++; this._messageBadgeBusy = false
      this.messageCenterUnread = null; this.messageCenterBadgePartial = false
      this.refreshMessageCenterBadge()
    }
    uni.$on(ACCOUNT_CHANGED_EVENT, this._messageBadgeAccount)
    uni.$on('awd:message-center-changed', this._messageBadgeChanged)
    document.addEventListener('visibilitychange', this._messageBadgeChanged)
    this._messageBadgeTimer = setInterval(this._messageBadgeChanged, 30000)
    this.refreshMessageCenterBadge()
  },
  stopMessageCenterBadge() {
    this._messageBadgeStopped = true; this._messageBadgeSeq++
    clearInterval(this._messageBadgeTimer)
    uni.$off(ACCOUNT_CHANGED_EVENT, this._messageBadgeAccount)
    uni.$off('awd:message-center-changed', this._messageBadgeChanged)
    document.removeEventListener('visibilitychange', this._messageBadgeChanged)
  },
  async refreshMessageCenterBadge() {
    if (this._messageBadgeStopped || this._messageBadgeBusy || this.isClientView || document.hidden || !this.isActiveOverviewInstance()) return
    this._messageBadgeBusy = true
    const sequence = ++this._messageBadgeSeq, identity = messageCenterIdentity()
    const current = () => !this._messageBadgeStopped && sequence === this._messageBadgeSeq && identity === messageCenterIdentity()
    try {
      const result = await messageCenterRequest('counts')
      if (!current() || !this.isActiveOverviewInstance()) return
      const count = Math.max(0, Number(result.unreadMessages) || 0) + Math.max(0, Number(result.unreadNotifications) || 0)
      this.messageCenterBadgePartial = !!result.partial
      this.messageCenterUnread = result.partial ? Math.max(this.messageCenterUnread || 0, count) : count
      const grew = this._messageBadgeLastCount != null && count > this._messageBadgeLastCount
      this._messageBadgeLastCount = count
      if (grew) this.refreshFilesForAssignments()
    } catch (_) {
      // Retain the last acknowledged count; unavailable sources are not evidence of an empty inbox.
      if (current()) this.messageCenterBadgePartial = true
    } finally { if (sequence === this._messageBadgeSeq) this._messageBadgeBusy = false }
  },
  // dev-board#2509: a standing instruction saved a new file in the open project. The count went up, so look once
  // whether that was an assignment entry for this project and reload the file tree (it emits awd:files-changed).
  async refreshFilesForAssignments() {
    if (!this.hasNamedProject) return
    const projectId = this.projectId, identity = messageCenterIdentity()
    try {
      const result = await messageCenterRequest('list', { limit: 20 })
      if (identity !== messageCenterIdentity() || !this.isActiveOverviewInstance() || String(projectId) !== String(this.projectId)) return
      if (!this._assignmentNoticesSeen) this._assignmentNoticesSeen = new Set()
      if (!takeNewAssignmentNotice(result?.notifications, this._assignmentNoticesSeen, this._assignmentWatchSince || 0, projectId)) return
      const tree = this.$refs?.fileTree
      if (tree && typeof tree.loadFiles === 'function') tree.loadFiles().then(() => this.syncOpenTabsFromFileTree && this.syncOpenTabsFromFileTree())
      else uni.$emit('awd:files-changed', { projectId })
    } catch (_) { /* The tree still refreshes on focus; a failed peek is not worth a message. */ }
  },
  openMessageCenterTab(options = {}) {
    for (const pane of ['left', 'right']) {
      const existing = this[pane === 'left' ? 'leftFiles' : 'rightFiles'].find(tab => tab.tabType === 'message-center')
      if (!existing) continue
      if (options.conversationId) {
        existing.messageFocus = ''
        this.$nextTick(() => { existing.messageFocus = String(options.conversationId) })
      }
      this[pane === 'left' ? 'activeFileIdLeft' : 'activeFileIdRight'] = existing.id
      this.focusedPane = pane
      if (pane === 'right' && !this.splitMode) this.splitMode = true
      this.$nextTick(() => this.triggerWorkbenchResize())
      return
    }
    const pane = this.splitMode && this.focusedPane === 'right' ? 'right' : 'left'
    this[pane === 'left' ? 'leftFiles' : 'rightFiles'].push({ id: 'message-center', tabType: 'message-center', name: this.$t('messageCenter.title'), messageFocus: options.conversationId || '' })
    this[pane === 'left' ? 'activeFileIdLeft' : 'activeFileIdRight'] = 'message-center'
    this.focusedPane = pane
    this.$nextTick(() => this.triggerWorkbenchResize())
  },
  async inviteMessageProject(conversation) {
    const id = String(conversation?.localProjectId || '')
    if (!/^[1-9][0-9]{0,15}$/.test(id)) throw new Error(this.$t('messageCenter.projectUnavailable'))
    if (id !== String(this.projectId || '')) return this.leaveWorkbench(`/pages/project-overview/project-overview?id=${id}&inviteMembers=1`)
    this.showInviteModal = true
    return true
  },
  async resolveMessageTarget(notificationId) {
    if (typeof notificationId !== 'string' || !notificationId || notificationId.length > 512) return
    const identity = messageCenterIdentity()
    try {
      const result = await messageCenterRequest('target', { id: notificationId })
      if (identity !== messageCenterIdentity() || !this.isActiveOverviewInstance()) return
      await this.openMessageTarget(result.target || result, notificationId)
    } catch (error) {
      if (identity === messageCenterIdentity()) uni.showToast({ title: errorText(error, this.$t('messageCenter.openFailed')), icon: 'none' })
    }
  },
  async openMessageTarget(value, notificationId) {
    const target = normalizeMessageTarget(value)
    if (!target || !this.isActiveOverviewInstance()) throw new Error(this.$t('messageCenter.targetUnavailable'))
    const identity = messageCenterIdentity()
    const stillCurrent = () => identity === messageCenterIdentity() && this.isActiveOverviewInstance()
    if (target.kind === 'im') { this.openMessageCenterTab({ conversationId: target.conversationId }); return true }
    // Invited-client project numbers belong to the remote connection, never the local project table.
    if (target.kind === 'dd-client') { this.openDdClientTab(target); return true }
    if (target.projectId && String(target.projectId) !== String(this.projectId || '')) {
      if (!notificationId) throw new Error(this.$t('messageCenter.targetUnavailable'))
      return this.leaveWorkbench(`/pages/project-overview/project-overview?id=${target.projectId}&messageId=${encodeURIComponent(notificationId)}`)
    }
    if (target.kind === 'dd') {
      const result = await getDdRequestDetails(target.requestId, target.projectId)
      if (!stillCurrent()) return false
      const detail = result.data || result
      const request = detail.request || detail
      if (String(request.id) !== target.requestId) throw new Error(this.$t('messageCenter.targetUnavailable'))
      this.handleOpenDdRequest({ ...request, focusItemId: target.itemId || null })
      return true
    }
    if (target.kind === 'agent') { this.openConversationInPanel(target.conversationId); return true }
    // dev-board#2509: a standing-instruction entry opens the file that run saved, through the same path as file links
    if (target.kind === 'assignment') {
      const entry = await getAssignmentEntry(target.recordId)
      if (!stillCurrent()) return false
      const fileId = entry?.outputFile?.id
      if (!fileId || String(entry.projectId) !== String(target.projectId)) throw new Error(this.$t('messageCenter.targetUnavailable'))
      await this.openFileLinkTarget({ fileId }, this.focusedPane || 'left')
      return true
    }
    // dev-board#1896: a client question the Q&A assistant handed to the lawyer opens that case's builder and its to-dos
    if (target.kind === 'client-agent') { this.openClientAgentTab(); return true }
    if (target.kind === 'calendar' || target.kind === 'plugin') {
      await this.loadDynamicPlugins()
      if (!stillCurrent()) return false
      const pluginId = target.kind === 'calendar' ? 'calendar' : target.pluginId
      let plugin = this.dynamicPlugins.find(p => p.pluginId === pluginId)
      // C18：律所管理随应用内置。没启用时就地一键启用，再接着打开，不让人去插件市场找
      if (!plugin && pluginId === 'lawfirm-management') {
        if (!(await this.confirmEnableLawFirmPlugin())) return false
        await ensureLawFirmPlugin()
        uni.$emit('awd:market-changed')
        await this.loadDynamicPlugins()
        if (!stillCurrent()) return false
        plugin = this.dynamicPlugins.find(p => p.pluginId === pluginId)
      }
      if (!plugin) throw new Error(this.$t('messageCenter.pluginUnavailable'))
      // Installed but project-scoped: the user only needs to open a project, not to check the plugin center.
      if (!this.hasProject && !isGlobalPlugin(plugin)) throw Object.assign(new Error(this.$t('messageCenter.projectRequired')), { projectRequired: true })
      if (target.kind === 'calendar') this.openCalendarTab({ focus: target.recordId })
      else if (pluginId === 'lawfirm-management') await this.handleOpenLawFirmPlugin({ tab: target.view, recordId: target.recordId })
      else {
        this.openPluginTab(pluginId)
        this.$nextTick(() => { if (stillCurrent()) uni.$emit('awd:plugin-sidebar-command', { pluginId, command: 'message-open', view: target.view, recordId: target.recordId, projectId: this.projectId }) })
      }
      return true
    }
    throw new Error(this.$t('messageCenter.targetUnavailable'))
  },

  confirmEnableLawFirmPlugin() {
    return new Promise(resolve => uni.showModal({
      title: this.$t('messageCenter.enableLawFirmTitle'),
      content: this.$t('messageCenter.enableLawFirmBody'),
      confirmText: this.$t('messageCenter.enableLawFirmConfirm'),
      cancelText: this.$t('common.cancel'),
      success: res => resolve(!!res.confirm),
      fail: () => resolve(false),
    }))
  },
}
