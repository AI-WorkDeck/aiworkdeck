// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 「事务所」布局在工作台页面上的那一份：并排开着的几条对话、右侧的文件、新用户默认用哪种布局。
// 照 headerFold.js 的写法展开进 data / computed / methods，`this` 是 project-overview 页面。
import { LAYOUT_DEFAULT_KEY, LAYOUT_NUDGED_KEY, USED_BEFORE_KEYS, resolveLayoutDefault } from './chatMode.js'
import { sourceChannelLabel } from '@/utils/conversationSource.js'
import { getAiConversations } from '@/services/api.js'

/** 主对话之外还能再开几条：再多每条就窄得读不了 */
export const FIRM_SIDE_PANES_MAX = 2

export const firmLayoutData = () => ({
  // 并排的对话：[{ key, conversationId, matter, draft }]。conversationId 空 = 还没说第一句；
  // matter 空 = 就是打开着的案件，否则是另一个案件 { id, name, title, sourceChannel }；
  // draft = 换案件时带过来、还没放回输入框的话
  firmPanes: [],
  firmDropPane: null, // 正把文件拖到哪一条上
  firmFilesOpen: false, // 开着文件标签时，点「文件」回到清单
  firmNudge: false, // 老用户升级后提示一次有新布局
})

export const firmLayoutComputed = {
  firmPanesShown() { return this.isFirmMode && !this.firmAssistantShown && this.firmPanes.length > 0 },
  firmBesideIds() { return this.firmPanes.map(pane => pane.conversationId).filter(Boolean).map(String) },
  firmCanSplit() { return this.firmPanes.length < FIRM_SIDE_PANES_MAX },
  /** 右侧现在是文件清单（而不是某一份打开的文件） */
  firmFilesShown() {
    return this.isFirmMode && this.chatCanvasOpen && this.hasProject && !this.assistantVisible
      && (this.firmFilesOpen || !this.chatHasCanvasTabs)
  },
  /** 对话「⋯」里的去处：原来占着标题行和标签条的几项 */
  firmMoreLinks() {
    if (!this.isFirmMode) return []
    return [
      { key: 'history', label: this.$t('workbench.historyConversations') },
      ...(this.assignmentsAvailable ? [{ key: 'assignments', label: this.$t('assignments.header.label') }] : []),
      ...this.rightDockTabs.filter(tab => !tab.disabled).map(tab => ({ key: `dock:${tab.key}`, label: tab.label })),
      { key: 'memory', label: this.$t('chat.memoryButton') },
    ]
  },
}

export const firmLayoutMethods = {
  // ---- 默认布局 ----
  /** 新用户默认事务所，用过的人不动。判过一次就记住，之后不再重算。 */
  layoutDefault() {
    const read = (key) => { try { return uni.getStorageSync(key) } catch { return '' } }
    const { value, fresh } = resolveLayoutDefault({ stored: read(LAYOUT_DEFAULT_KEY), used: USED_BEFORE_KEYS.some(key => !!read(key)) })
    if (fresh) { try { uni.setStorageSync(LAYOUT_DEFAULT_KEY, value) } catch { /* 存不了就下次再判 */ } }
    return value
  },
  nudgeFirmLayout() {
    if (this.isClientView || this.isFirmMode || this.layoutDefault() !== 'ide' || uni.getStorageSync(LAYOUT_NUDGED_KEY)) return
    uni.setStorageSync(LAYOUT_NUDGED_KEY, '1')
    this.firmNudge = true
  },
  tryFirmLayout() {
    this.firmNudge = false
    return this.switchViewMode('firm')
  },

  // ---- 并排的对话 ----
  setFirmPane(key, el) {
    if (!this._firmPaneRefs) this._firmPaneRefs = new Map()
    if (el) this._firmPaneRefs.set(key, el)
    else this._firmPaneRefs.delete(key)
  },
  firmPaneOf(conversationId) {
    return conversationId ? this.firmPanes.find(pane => String(pane.conversationId || '') === String(conversationId)) || null : null
  },
  firmPaneChat(pane) { return (pane && this._firmPaneRefs?.get(pane.key)?.chat()) || null },
  /** 开着这条对话的那一格；没在并排里就是主对话 */
  chatPaneFor(conversationId) {
    return this.firmPaneChat(this.firmPaneOf(conversationId)) || this.$refs?.chatInterface || null
  },
  /** 打开着的案件的几条对话。别的案件的对话碰不到这里的文件，不算在内 */
  openChats() {
    return [this.$refs?.chatInterface, ...this.firmPanes.filter(pane => !pane.matter).map(pane => this.firmPaneChat(pane))].filter(Boolean)
  },
  addFirmPane(conversationId = null, matter = null, draft = null) {
    if (!this.firmCanSplit) return
    this._firmPaneSeq = (this._firmPaneSeq || 0) + 1
    this.firmPanes.push({ key: this._firmPaneSeq, conversationId: conversationId || null, matter, draft })
    this.$nextTick(() => {
      this.triggerWorkbenchResize()
      // 窄窗口里整排横着滚：新开的那格要看得见
      const added = Array.from(this.$el?.querySelectorAll?.('.firm-pane-col') || []).pop()
      added?.scrollIntoView({ inline: 'nearest', block: 'nearest' })
    })
  },
  openFirmBeside({ conversationId, projectId, projectName, title, sourceChannel }) {
    const mainId = this.$refs.chatInterface?.currentConversationId || this.currentConversationId
    if (this.firmPaneOf(conversationId) || String(conversationId) === String(mainId || '')) return this.focusFirmChat(conversationId)
    this.leaveFirmAssistant()
    const at = this.unreadConversations.indexOf(conversationId)
    if (at >= 0) this.unreadConversations.splice(at, 1)
    const here = projectId == null || String(projectId) === String(this.projectId)
    this.addFirmPane(conversationId, here ? null : { id: String(projectId), name: projectName || '', title: title || '', sourceChannel: sourceChannel || null })
  },
  focusFirmChat(conversationId) {
    this.leaveFirmAssistant()
    this.$nextTick(() => this.chatPaneFor(conversationId)?.focusComposer?.())
  },
  dropFirmPane(pane) {
    this.firmPanes = this.firmPanes.filter(item => item !== pane)
    this.$nextTick(() => this.triggerWorkbenchResize())
  },
  closeFirmPane(pane) {
    if (!this.firmPaneChat(pane)?.unsentText?.() && !pane.draft) return this.dropFirmPane(pane)
    uni.showModal({
      title: this.$t('workbench.firm.closePaneTitle'),
      content: this.$t('workbench.firm.closePaneText'),
      confirmText: this.$t('common.close'),
      cancelText: this.$t('common.cancel'),
      success: (res) => { if (res.confirm) this.dropFirmPane(pane) },
    })
  },
  firmPaneInfo(pane) { return pane.matter || (this.chatHistoryList || []).find(item => item.conversationId === pane.conversationId) || {} },
  firmPaneTitle(pane) { return String(this.firmPaneInfo(pane).title || '').trim() },
  firmPaneReadOnly(pane) { return sourceChannelLabel(this.firmPaneInfo(pane).sourceChannel || null) },
  /** 从这一格再并排开一条新的：和它同一个案件 */
  splitFirmPane(pane) { this.addFirmPane(null, pane.matter && { ...pane.matter, title: '', sourceChannel: null }) },
  onFirmPaneConversation(pane, id) {
    pane.conversationId = id || null
    if (id) this.refreshFirmPane(pane)
  },
  /** 标题、只读按后端的重取：打开着的案件看历史清单，别的案件单独取，并让左栏跟上 */
  async refreshFirmPane(pane) {
    const { matter, conversationId } = pane
    if (!matter) return this.fetchChatHistory(true)
    this.$refs.firmSidebar?.reloadConversations(matter.id)
    if (!conversationId) return
    try {
      const chat = (await getAiConversations(matter.id) || []).find(item => item.conversationId === conversationId)
      // 取的这会儿又换了一条：以后来的为准
      if (chat && pane.conversationId === conversationId) pane.matter = { ...matter, title: chat.title || '', sourceChannel: chat.sourceChannel || null }
    } catch { /* 留着现在的标题 */ }
  },
  /** 换成从原对话分出来的那条：分出来的都能接着聊，不带原来的只读 */
  setFirmPaneBranch(pane, conversationId) {
    pane.conversationId = conversationId
    if (!pane.matter) return
    pane.matter = { ...pane.matter, sourceChannel: null }
    this.refreshFirmPane(pane)
  },
  firmPaneLinks(pane) { return pane.matter ? [{ key: 'matter', label: this.$t('workbench.firm.goMatter') }] : [] },
  /** 换到这一格的案件，这条对话放到中间；带着文件就一起打开 */
  async goFirmPaneMatter(pane, fileId = null) {
    const chat = pane.conversationId ? `&conversationId=${encodeURIComponent(pane.conversationId)}` : '&newChat=1'
    const file = fileId == null ? '' : `&openFileId=${encodeURIComponent(fileId)}`
    this._paneToMain = pane
    try {
      return await this.leaveWorkbench(`/pages/project-overview/project-overview?id=${pane.matter.id}&mode=firm${chat}${file}`)
    } finally { this._paneToMain = null }
  },
  onFirmPaneMessage(pane, action) {
    if (!pane.matter) return this.handleChatInterfaceAction(action)
    // 插入、替换的是打开着的那份文件，不是这个案件的
    if (action.type === 'insert' || action.type === 'replace') return
    if (action.type === 'export') return this.openExportDialog(action.msg, action.conversationId, pane.matter)
    return this.handleChatInterfaceAction(action)
  },
  onFirmPaneTranscribe(pane, file) {
    if (!pane.matter) return this.onTranscribeAudio(file)
    uni.showToast({ title: this.$t('workbench.firm.openMatterFirst', { name: pane.matter.name }), icon: 'none' })
  },
  onFirmPaneDrop(pane, event) {
    this.firmDropPane = null
    if (pane.matter) return this.dropOnOtherMatter(event, this.firmPaneChat(pane), pane.matter)
    this.handleAiDrop(event, this.firmPaneChat(pane))
  },
  /** 左栏里对话的改名、置顶、删除，别的案件的也行；做完（或没做成）都让左栏按后端的重取一次 */
  async onFirmChatAction({ action, projectId, chat, title }) {
    if (action === 'rename') await this.saveConversationTitle(chat, title)
    else if (action === 'pin') await this.togglePinConversation(chat)
    else if (action === 'delete') await this.confirmDeleteConversation(chat)
    await this.$refs.firmSidebar?.reloadConversations(projectId)
    const beside = this.firmPaneOf(chat.conversationId)
    if (beside?.matter) await this.refreshFirmPane(beside)
  },
  openFirmLink(key) {
    if (key === 'history') this.toggleHistoryDrawer()
    else if (key === 'assignments') this.toggleAssignmentsDrawer()
    else if (key === 'memory') this.openSettingsTab({ nav: 'memory' })
    else if (key.startsWith('dock:')) this.switchRightPane(key.slice(5))
  },

  // ---- 右侧的文件 ----
  openFirmFile(file) {
    this.firmFilesOpen = false
    this.openFile(file)
  },
  async addFirmFiles() {
    await this.onOverviewChooseFiles()
    await this.loadChatWorkspaceFiles().catch(() => {})
  },
  toggleFirmSidebar() {
    this.chatSidebarCollapsed = !this.chatSidebarCollapsed
    this.$nextTick(() => this.triggerWorkbenchResize())
  },
}
