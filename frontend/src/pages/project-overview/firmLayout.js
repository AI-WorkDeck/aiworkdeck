// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 「事务所」布局在工作台页面上的那一份：并排开着的几条对话、右侧的文件、新用户默认用哪种布局。
// 照 headerFold.js 的写法展开进 data / computed / methods，`this` 是 project-overview 页面。
import { LAYOUT_DEFAULT_KEY, LAYOUT_NUDGED_KEY, USED_BEFORE_KEYS, resolveLayoutDefault } from './chatMode.js'
import { placeTab } from './firmTabDrag.js'
import { firmTrail } from './firmTrail.js'
import { ICONS } from '../../config/icons.js'
import { sourceChannelLabel } from '@/utils/conversationSource.js'
import { getAiConversations } from '@/services/api.js'

/** 主对话之外还能再开几条：再多每条就窄得读不了 */
export const FIRM_SIDE_PANES_MAX = 2

/** 每个案件各有一排对话标签，只记在这个窗口里；太多时先拿掉最早打开的 */
const FIRM_TABS_KEY = 'awd_firm_chat_tabs'
const FIRM_TABS_MAX = 12
const readFirmTabs = () => { try { return JSON.parse(sessionStorage.getItem(FIRM_TABS_KEY)) || {} } catch { return {} } }

export const firmLayoutData = () => ({
  // 并排的对话：[{ key, conversationId, matter, tabs, draft }]。conversationId 空 = 还没说第一句；
  // matter 空 = 就是打开着的案件，否则是另一个案件 { id, name, title, sourceChannel }；tabs 是这一格打开过的几条；
  // draft = 换案件时带过来、还没放回输入框的话
  firmPanes: [],
  firmFrontKey: null, // 当前格：最后点过、或光标在里面的那一格；空 = 主对话。左栏点的对话开在这里
  firmDropPane: null, // 正把文件拖到哪一条上
  firmFilesOpen: false, // 开着文件标签时，点「文件」回到清单
  firmNudge: false, // 老用户升级后提示一次有新布局
  firmSidePane: '', // 左栏换成了什么：'' = 助理和案件，'market' = 插件
  firmTrailState: firmTrail.state(), // 顶栏后退 / 前进各能不能走
  firmTabs: [], // 这个案件里打开过的对话，按打开的先后
})

/** 一排标签：打开过、还在的那几条；正开着的始终在。chats 空 = 清单还没取到，先都留着 */
const chatTabs = (ids, current, chats, titleOfCurrent = '') => {
  const known = new Map((chats || []).map(chat => [String(chat.conversationId), chat]))
  const tabs = ids.filter(id => id === current || !chats || known.has(id))
    .map(id => ({ id, title: known.get(id)?.title || (id === current ? titleOfCurrent : ''), active: id === current, runStatus: known.get(id)?.runStatus || null, unread: !!known.get(id)?.unread && id !== current }))
  return tabs.some(tab => tab.active) ? tabs : [...tabs, { id: current, title: known.get(current)?.title || titleOfCurrent, active: true, runStatus: null, unread: false }]
}
/** 关掉当前的换到哪条：右边那条，没有就左边 */
const tabBeside = (tabs, at) => tabs[at + 1] || tabs[at - 1]

/** 窄图标栏里图标库没有的两个 */
const RAIL_ICONS = {
  home: ['M12 3 3 7.5l9 4.5 9-4.5L12 3Z', 'M3 12l9 4.5 9-4.5', 'M3 16.5 12 21l9-4.5'],
  messages: ['M18 8a6 6 0 1 0-12 0c0 7-3 9-3 9h18s-3-2-3-9', 'M13.73 21a2 2 0 0 1-3.46 0'],
  vault: ['M4 19.5A2.5 2.5 0 0 1 6.5 17H20', 'M6.5 2H20v20H6.5A2.5 2.5 0 0 1 4 19.5v-15A2.5 2.5 0 0 1 6.5 2Z', 'M9 7h7', 'M9 11h5'],
}

export const firmLayoutComputed = {
  /** 窄图标栏：左栏那两段，和不属于哪一条对话的几个去处 */
  firmRailItems() {
    if (!this.isFirmMode) return []
    const tab = this.chatCanvasVisible && !this.firmFilesShown ? this.shellActiveTab : null
    const calendar = (this.LEFT_SIDEBAR_PLUGINS || []).find(plugin => plugin.key === 'plugin-calendar')
    const at = tab && { 'message-center': 'messages', vault: 'vault', plugin: tab.pluginId, calendar: 'calendar' }[tab.tabType]
    const active = this.firmSidePane || (['messages', 'calendar', 'vault'].includes(at) ? at : 'home')
    return [
      { key: 'home', label: this.$t('workbench.firm.railHome'), icon: RAIL_ICONS.home },
      { key: 'messages', label: this.$t('messageCenter.title'), icon: RAIL_ICONS.messages, count: this.messageCenterUnread || 0, partial: this.messageCenterBadgePartial },
      ...(calendar ? [{ key: 'calendar', label: this.railLabelOf(calendar), hint: this.railScheduleCount > 0 ? this.$t('calendar.railScheduleTitle', this.railScheduleSummary) : '', icon: ICONS.calendar, count: this.railScheduleCount }] : []),
      { key: 'vault', label: this.$t('vault.railLabel'), icon: RAIL_ICONS.vault },
      { key: 'market', label: this.$t('config.sidebar.market'), icon: ICONS.blocks },
    ].map(item => ({ ...item, active: item.key === active }))
  },
  /** 现在在哪儿，记进后退 / 前进 */
  firmPlace() {
    if (!this.isFirmMode) return ''
    if (this.firmAssistantShown) return `a:${this.focusedAssistantId}`
    if (this.projectId == null) return ''
    return this.currentConversationId ? `c:${this.projectId}:${this.currentConversationId}` : `p:${this.projectId}`
  },
  /** 对话顶上的标签：打开过、还在、没并排开着的；正开着的那条始终在 */
  firmChatTabs() {
    const current = String(this.currentConversationId || '')
    return chatTabs(this.firmTabs.filter(id => id === current || !this.firmPaneWith(id)), current, this.chatHistoryList || [])
  },
  firmPanesShown() { return this.isFirmMode && !this.firmAssistantShown && this.firmPanes.length > 0 },
  firmFrontPane() { return this.firmPanes.find(pane => pane.key === this.firmFrontKey) || null },
  /** 左栏里标成「正看着」的那条，和另外几格开着的 */
  firmFrontId() { return String((this.firmFrontPane ? this.firmFrontPane.conversationId : this.currentConversationId) || '') },
  firmBesideIds() { return [this.currentConversationId, ...this.firmPanes.map(pane => pane.conversationId)].filter(Boolean).map(String).filter(id => id !== this.firmFrontId) },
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
  /** 新用户默认事务所，用过的人不动。判过一次就记住，之后不再重算；这次才判成新用户的，还要拿案件清单核一遍。 */
  layoutDefault() {
    const read = (key) => { try { return uni.getStorageSync(key) } catch { return '' } }
    const { value, fresh } = resolveLayoutDefault({ stored: read(LAYOUT_DEFAULT_KEY), used: USED_BEFORE_KEYS.some(key => !!read(key)) })
    if (fresh) { try { uni.setStorageSync(LAYOUT_DEFAULT_KEY, value) } catch { /* 存不了就下次再判 */ } }
    if (fresh && value === 'firm') this._layoutUnconfirmed = true
    return value
  },
  /** 本机记录没了（清过设置、重装），自己建的案件还在：仍是用过的人。回 true＝改判了。读不到清单就照原来判的。 */
  async confirmNewUser(loadProjects) {
    this._layoutUnconfirmed = false
    const projects = await loadProjects().catch(() => [])
    if (!Array.isArray(projects) || !projects.some(project => project.myRole === 'OWNER')) return false
    uni.setStorageSync(LAYOUT_DEFAULT_KEY, 'ide')
    return true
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
  /** 标签排里有这条对话的那一格，不一定正开着 */
  firmPaneWith(conversationId) {
    const id = String(conversationId || '')
    return id ? this.firmPanes.find(pane => pane.tabs.includes(id) || String(pane.conversationId || '') === id) || null : null
  },
  /** 左栏点的、新开的对话放哪一格：当前格就是这个案件的才放进去，空 = 主对话 */
  firmPaneFor(projectId) {
    const pane = this.firmFrontPane
    return pane && String(pane.matter?.id ?? this.projectId) === String(projectId ?? this.projectId) ? pane : null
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
  /** at：插在第几格，不给就放最右 */
  addFirmPane(conversationId = null, matter = null, at = this.firmPanes.length, draft = null) {
    if (!this.firmCanSplit) return
    this._firmPaneSeq = (this._firmPaneSeq || 0) + 1
    const key = this._firmPaneSeq
    this.firmPanes.splice(at, 0, { key, conversationId: conversationId || null, matter, tabs: conversationId ? [String(conversationId)] : [], draft })
    this.firmFrontKey = key
    if (matter) this.loadFirmPaneChats(this.firmPanes[at])
    this.$nextTick(() => {
      this.triggerWorkbenchResize()
      // 窄窗口里整排横着滚：新开的那格要看得见
      this.$el?.querySelector?.(`[data-column="${key}"]`)?.scrollIntoView({ inline: 'nearest', block: 'nearest' })
    })
  },
  openFirmBeside({ conversationId, projectId, projectName, title, sourceChannel }) {
    const mainId = this.$refs.chatInterface?.currentConversationId || this.currentConversationId
    if (this.firmPaneWith(conversationId) || String(conversationId) === String(mainId || '')) return this.focusFirmChat(conversationId)
    this.leaveFirmAssistant()
    const at = this.unreadConversations.indexOf(conversationId)
    if (at >= 0) this.unreadConversations.splice(at, 1)
    const here = projectId == null || String(projectId) === String(this.projectId)
    this.addFirmPane(conversationId, here ? null : { id: String(projectId), name: projectName || '', title: title || '', sourceChannel: sourceChannel || null })
  },
  focusFirmChat(conversationId) {
    this.leaveFirmAssistant()
    const pane = this.firmPaneWith(conversationId)
    this.firmFrontKey = pane?.key ?? null
    if (pane) this.pickFirmPaneTab(pane, String(conversationId))
    this.$nextTick(() => this.chatPaneFor(conversationId)?.focusComposer?.())
  },
  dropFirmPane(pane) {
    // 收起的只是这一格：里面还在跑的对话接着改完，改动照样由页面执行
    const stop = this.firmPaneChat(pane)?.handOff?.(action => this.handleFirmPaneAction({ matter: pane.matter }, action))
    if (stop) (this._firmLeftRuns ||= []).push(stop)
    this.firmPanes = this.firmPanes.filter(item => item !== pane)
    if (this.firmFrontKey === pane.key) this.firmFrontKey = null
    this.$nextTick(() => this.triggerWorkbenchResize())
  },
  /** 页面要拆了，没人能执行改动了 */
  stopFirmLeftRuns() {
    for (const stop of this._firmLeftRuns || []) stop()
    this._firmLeftRuns = []
  },
  closeFirmPane(pane) {
    const go = this.confirmLeavePane(pane)
    return go === true ? this.dropFirmPane(pane) : go.then(yes => { if (yes) this.dropFirmPane(pane) })
  },
  /** 这一格要收起：里面有没发出去的话先问 */
  confirmLeavePane(pane) {
    if (!this.firmPaneChat(pane)?.unsentText?.() && !pane.draft) return true
    return new Promise(resolve => uni.showModal({
      title: this.$t('workbench.firm.closePaneTitle'),
      content: this.$t('workbench.firm.closePaneText'),
      confirmText: this.$t('common.close'),
      cancelText: this.$t('common.cancel'),
      success: (res) => resolve(!!res.confirm),
      fail: () => resolve(false),
    }))
  },
  firmPaneInfo(pane) { return pane.matter || (this.chatHistoryList || []).find(item => item.conversationId === pane.conversationId) || {} },
  firmPaneTitle(pane) { return String(this.firmPaneInfo(pane).title || '').trim() },
  firmPaneReadOnly(pane) { return sourceChannelLabel(this.firmPaneInfo(pane).sourceChannel || null) },
  /** 从这一格再并排开一条新的：和它同一个案件 */
  splitFirmPane(pane) { this.addFirmPane(null, pane.matter && { ...pane.matter, title: '', sourceChannel: null }) },
  onFirmPaneConversation(pane, id) {
    this.showInFirmPane(pane, id)
    if (id) this.refreshFirmPane(pane)
  },

  // ---- 每一格自己的标签 ----
  firmPaneTabs(pane) {
    return chatTabs(pane.tabs, String(pane.conversationId || ''), pane.matter ? pane.chats : this.chatHistoryList || [], this.firmPaneTitle(pane))
  },
  /** 这一格换成另一条：记进它的标签，别的案件的标题、只读跟着换 */
  showInFirmPane(pane, id) {
    if (pane.matter && String(id || '') !== String(pane.conversationId || '')) {
      const chat = (pane.chats || []).find(item => String(item.conversationId) === String(id)) || {}
      pane.matter = { ...pane.matter, title: chat.title || '', sourceChannel: chat.sourceChannel || null }
    }
    pane.conversationId = id || null
    if (id && !pane.tabs.includes(String(id))) pane.tabs = [...pane.tabs, String(id)].slice(-FIRM_TABS_MAX)
  },
  pickFirmPaneTab(pane, id) {
    const at = this.unreadConversations.indexOf(id)
    if (at >= 0) this.unreadConversations.splice(at, 1)
    if (id === String(pane.conversationId || '')) return
    this.showInFirmPane(pane, id)
    if (pane.matter) this.refreshFirmPane(pane)
  },
  /** 关标签不删对话。关的是正开着的就换到旁边那条；最后一条关了，这一格也收起 */
  closeFirmPaneTab(pane, id) {
    const tabs = this.firmPaneTabs(pane)
    const at = tabs.findIndex(tab => tab.id === id)
    if (at < 0) return
    if (tabs.length === 1) return this.closeFirmPane(pane)
    if (tabs[at].active) this.pickFirmPaneTab(pane, tabBeside(tabs, at).id)
    pane.tabs = pane.tabs.filter(item => item !== id)
  },
  /** 这条对话删掉了，或者换到中间去了：从那一格拿走，只有它一条的连格一起收 */
  takeFromFirmPane(pane, conversationId) {
    const tabs = this.firmPaneTabs(pane)
    if (tabs.length === 1 && tabs[0].active) return this.dropFirmPane(pane)
    this.closeFirmPaneTab(pane, String(conversationId))
    pane.tabs = pane.tabs.filter(id => id !== String(conversationId))
  },
  // ---- 拖标签 ----
  firmColumnMatter(key) { return String(this.firmPanes.find(pane => pane.key === key)?.matter?.id ?? '') },
  /** 标签放下了：排次序、并进另一栏，或在那一栏旁边新开一栏。column 空不了：'main' 或某一格 */
  async dropFirmTab({ column, id, target }) {
    const paneOf = key => this.firmPanes.find(pane => pane.key === key) || null
    const source = paneOf(column)
    const place = (pane, index) => {
      if (pane) pane.tabs = placeTab(pane.tabs, id, index)
      else this.keepFirmTabs(placeTab(this.firmTabs, id, this.hiddenTabsBefore(index)))
    }
    if (target.kind === 'order' && target.column === column) return place(source, target.index)
    const tab = (source ? this.firmPaneTabs(source) : this.firmChatTabs).find(item => item.id === id)
    if (!tab) return
    if (source) {
      if (this.firmPaneTabs(source).length === 1 && !(await this.confirmLeavePane(source))) return
      this.takeFromFirmPane(source, id)
    } else {
      this.firmFrontKey = null
      await this.closeFirmTab(id)
      if (this.firmTabs.includes(id)) return // 旁边那条没打开成，这条还在原处
    }
    if (target.kind === 'split') {
      const at = target.column === 'main' ? 0 : this.firmPanes.findIndex(pane => pane.key === target.column) + (target.before ? 0 : 1)
      const chat = (source?.chats || []).find(item => String(item.conversationId) === id)
      return this.addFirmPane(id, source?.matter ? { ...source.matter, title: tab.title, sourceChannel: chat?.sourceChannel || null } : null, at)
    }
    const into = paneOf(target.column)
    place(into, target.index ?? Infinity)
    this.firmFrontKey = into?.key ?? null
    if (into) this.pickFirmPaneTab(into, id)
    else this.loadHistoryChat({ conversationId: id })
  },
  /** 中间那排藏着并排开走的几条：把看得见的第 index 个换成记着的位置 */
  hiddenTabsBefore(index) {
    const next = this.firmChatTabs[index]?.id
    return next ? this.firmTabs.indexOf(next) : this.firmTabs.length
  },
  /** 别的案件的清单：给这一格的标签标题和状态 */
  async loadFirmPaneChats(pane) {
    try { pane.chats = await getAiConversations(pane.matter.id) || [] } catch { /* 留着上次的 */ }
  },
  /** 随打开着的案件那份清单一起刷新；只有一个标签的用不上 */
  refreshFirmPaneTabs() { this.firmPanes.forEach(pane => { if (pane.matter && pane.tabs.length > 1) this.loadFirmPaneChats(pane) }) },
  /** 标题、只读按后端的重取：打开着的案件看历史清单，别的案件单独取，并让左栏跟上 */
  async refreshFirmPane(pane) {
    const { matter, conversationId } = pane
    if (!matter) return this.fetchChatHistory(true)
    this.$refs.firmSidebar?.reloadConversations(matter.id)
    if (!conversationId) return
    await this.loadFirmPaneChats(pane)
    const chat = (pane.chats || []).find(item => item.conversationId === conversationId)
    // 取的这会儿又换了一条：以后来的为准
    if (chat && pane.conversationId === conversationId) pane.matter = { ...matter, title: chat.title || '', sourceChannel: chat.sourceChannel || null }
  },
  /** 换成从原对话分出来的那条：分出来的都能接着聊，不带原来的只读 */
  setFirmPaneBranch(pane, conversationId) {
    this.showInFirmPane(pane, conversationId)
    if (!pane.matter) return
    pane.matter = { ...pane.matter, sourceChannel: null }
    this.refreshFirmPane(pane)
  },
  firmPaneLinks(pane) {
    return [...(pane.matter ? [{ key: 'matter', label: this.$t('workbench.firm.goMatter') }] : []), { key: 'close', label: this.$t('workbench.firm.closePane') }]
  },
  openFirmPaneLink(pane, key) { return key === 'close' ? this.closeFirmPane(pane) : this.goFirmPaneMatter(pane) },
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
    // 插入、替换进它自己案件开着的那份文件
    const write = { insert: 'insertAiMessageToDoc', replace: 'applyAiMessageToSelection' }[action.type]
    if (write) return this.$options.methods[write].call(this.matterScope(pane.matter), action.msg)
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
    this.giveKeyboardToShownEditor?.(file)
  },
  /** Quickstart 示例案卷在「事务所」首次打开时自动展开右侧文件栏，方便一眼看到示例案卷 */
  maybeRevealQuickstartFiles() {
    if (!this.isFirmMode || !this.quickstartSampleProject || this._quickstartFilesRevealed || this.chatHasCanvasTabs) return
    this._quickstartFilesRevealed = true
    this.chatCanvasOpen = true
    this.firmFilesOpen = true
    this.$nextTick(() => this.triggerWorkbenchResize())
  },
  async addFirmFiles() {
    await this.onOverviewChooseFiles()
    await this.loadChatWorkspaceFiles().catch(() => {})
  },
  // ---- 窄图标栏、后退和前进 ----
  pickFirmRail(key) {
    if (key === 'home' || key === 'market') {
      const again = !this.chatSidebarCollapsed && this.firmSidePane === (key === 'market' ? 'market' : '')
      this.firmSidePane = key === 'market' ? 'market' : ''
      if (this.chatSidebarCollapsed) this.toggleFirmSidebar()
      // 已经在这儿了又点一次：收起右侧，回到对话
      else if (key === 'home' && again && !this.firmAssistantShown) this.chatCanvasOpen = false
      return
    }
    this.firmSidePane = ''
    this.firmFilesOpen = false
    this.chatCanvasOpen = true
    if (key === 'messages') this.openMessageCenterTab({ startWhereNeeded: true })
    else if (key === 'calendar') this.openCalendarTab()
    else if (key === 'vault') this.openVaultTab()
  },
  openFirmMarketDetail(spec) {
    this.firmFilesOpen = false
    this.chatCanvasOpen = true
    this.openMarketDetail(spec)
  },
  noteFirmPlace(place) {
    firmTrail.visit(place)
    this.firmTrailState = firmTrail.state()
    if (place && !place.startsWith('a:')) this.noteFirmTab()
  },

  // ---- 对话标签 ----
  /** 换到哪条就把哪条加进这个案件的标签；刚进这个案件时先拿回上次的 */
  noteFirmTab() {
    const matter = String(this.projectId)
    const id = String(this.currentConversationId || '')
    if (this._firmTabsOf !== matter) {
      this._firmTabsOf = matter
      this.firmTabs = readFirmTabs()[matter] || []
    }
    if (id && !this.firmTabs.includes(id)) this.keepFirmTabs([...this.firmTabs, id])
  },
  keepFirmTabs(ids) {
    ids = ids.slice(-FIRM_TABS_MAX)
    this.firmTabs = ids
    try { sessionStorage.setItem(FIRM_TABS_KEY, JSON.stringify({ ...readFirmTabs(), [String(this.projectId)]: ids })) } catch { /* 存不了就只在眼前有效 */ }
  },
  /** 关标签不删对话，正在跑的接着跑。关的是正开着的：换到旁边那条，没有了就开一条新的 */
  async closeFirmTab(id) {
    const tabs = this.firmChatTabs
    const at = tabs.findIndex(tab => tab.id === id)
    if (at < 0) return
    if (tabs[at].active) {
      const next = tabBeside(tabs, at)
      // 旁边那条没打开成：这条还开着，标签也留着
      if (next?.id) { if (!(await this.loadHistoryChat({ conversationId: next.id }))) return }
      else if (id) this.startFirmChat(null)
    }
    if (id) this.keepFirmTabs(this.firmTabs.filter(item => item !== id))
  },
  stepFirmTrail(delta) {
    const place = firmTrail.step(delta)
    this.firmTrailState = firmTrail.state()
    if (!place) return
    this.firmFrontKey = null // 走过的路记的是主对话
    if (place.assistantId) return this.openAssistantTab(place.assistantId)
    return place.conversationId ? this.openFirmConversation(place) : this.startFirmChat(place.projectId)
  },
  onFirmTrailKey(event) {
    if (!this.isFirmMode || event.shiftKey || (event.key !== 'ArrowLeft' && event.key !== 'ArrowRight')) return
    event.preventDefault()
    event.stopPropagation()
    this.stepFirmTrail((event.key === 'ArrowLeft') === (document.documentElement.dir === 'rtl') ? 1 : -1)
  },
  onFirmKey(key, event) {
    event.preventDefault()
    event.stopPropagation()
    if (event.repeat) return
    if (key === 'search') {
      this.firmSidePane = ''
      if (this.chatSidebarCollapsed) this.toggleFirmSidebar()
      this.$nextTick(() => this.$refs.firmSidebar?.focusSearch())
    } else if (key === 'new') {
      this.startFirmChat(this.firmFrontPane?.matter?.id ?? null)
      this.$nextTick(() => (this.firmFrontPane ? this.firmPaneChat(this.firmFrontPane) : this.$refs.chatInterface)?.focusComposer?.())
    } else if (key === 'files') {
      if (this.hasProject && !this.firmAssistantShown) this.toggleChatCanvas()
    } else this.$refs.firmSidebar?.step(key === 'down' ? 1 : -1)
  },
  openMatterInWorkbench(projectId) {
    if (String(projectId) === String(this.projectId)) return this.switchViewMode('ide')
    return this.leaveWorkbench(`/pages/project-overview/project-overview?id=${projectId}&mode=ide`)
  },
  toggleFirmSidebar() {
    this.chatSidebarCollapsed = !this.chatSidebarCollapsed
    this.$nextTick(() => this.triggerWorkbenchResize())
  },
}
