// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 「助理」标签（dev-board#2588）：每个助理一个标签（id 'assistant:<id>'），不是单例，也不属于任何项目。
// 方法组用假 this 直接跑得了 node --test；接口由宿主的 assistantsApi() 给。
//
// 助理清单只有一份：this.assistantState（左栏列表、rail 角标、助理页头部都读它）。它搭消息角标的 30 秒节拍刷新，
// 看得见助理时另加 ASSISTANT_POLL_MS 一次；待决定数先在本地改、再以后端为准。
//
// 助理写的文件在它的隐藏工作区里（dev-board#2588 走查）：打开后是普通的文件标签，另带 workspaceProjectId 与 assistantId。
// 编辑器一律用 tabProjectId(file) / canWriteTab(file)，工作台的项目不跟着换；这种标签不是当前案件的文档，
// 不进案件对话的上下文（activeTabContext.js），快照也按它自己的规则恢复（tabSnapshot.js）。

import { defaultAssistantName } from '../../utils/assistantNames.js'
import { swapInitial } from '../../utils/assistantAvatar.js'
import { createPollGate } from '../../utils/pollGate.js'

export const ASSISTANT_TAB_TYPE = 'assistant'
// 左栏列着助理、或画面里开着助理时，清单这么勤地重读一次：一次交办常常不到半分钟就跑完，等 30 秒的节拍看不到「在忙」
export const ASSISTANT_POLL_MS = 5000
export const assistantTabId = id => 'assistant:' + id

export const assistantTabData = () => ({
  assistantState: { items: [], pendingTotal: 0, loaded: false, loading: false, error: null },
})

/** 任一看得见的窗格正显示助理（分屏时两边都算）：右栏的案件对话跟它走，与焦点在哪边无关。 */
export const assistantTabComputed = {
  assistantVisible() {
    return [this.activeFileLeft, this.splitMode ? this.activeFileRight : null].some(tab => !!tab && tab.tabType === ASSISTANT_TAB_TYPE)
  },
  focusedAssistantId() {
    const tab = this.shellActiveTab
    return tab && tab.tabType === ASSISTANT_TAB_TYPE ? tab.assistantId : null
  },
}

const PANES = [['left', 'leftFiles', 'activeFileIdLeft'], ['right', 'rightFiles', 'activeFileIdRight']]
const same = (a, b) => String(a) === String(b)

export const assistantTabMethods = {
  assistantById(id) {
    return this.assistantState.items.find(item => same(item.id, id)) || null
  },

  /** 重读清单。读到之后把已开标签的名字对齐，被删掉的助理的标签关掉。返回是否读到。 */
  async refreshAssistants() {
    if (!this.assistantsAvailable) return false
    const state = this.assistantState
    const seq = this._assistantSeq = (this._assistantSeq || 0) + 1
    state.loading = true
    try {
      const result = await this.assistantsApi().listAssistants()
      if (seq !== this._assistantSeq) return state.loaded
      if (!Array.isArray(result && result.assistants)) throw new Error('assistants: unexpected reply')
      state.items = result.assistants
      state.pendingTotal = Number(result && result.pendingTotal) || 0
      state.loaded = true
      state.error = null
      this.nameAssistants()
      return true
    } catch (error) {
      // 读不到时保留上一次的清单与角标
      if (seq === this._assistantSeq) state.error = error
      return false
    } finally {
      if (seq === this._assistantSeq) state.loading = false
    }
  },

  /**
   * 默认助理没改过名时显示当前语言的名字，头像上的首字也跟着（清单里的 name、avatar 是显示用的，
   * storedName、storedAvatar 是库里的）；标签跟着对齐。
   * 读到清单、改了名字、切换界面语言时各走一次。
   */
  nameAssistants() {
    if (!this.assistantState.loaded) return
    for (const item of this.assistantState.items) {
      if (!item.isDefault) continue
      item.name = defaultAssistantName(item.storedName ??= item.name, key => this.$t(key))
      item.avatar = swapInitial(item.storedAvatar ??= item.avatar, item.storedName, item.name)
    }
    this.syncAssistantTabs()
  },

  syncAssistantTabs() {
    let emptiedRight = false
    for (const [pane, listKey, activeKey] of PANES) {
      const list = this[listKey]
      for (let i = list.length - 1; i >= 0; i--) {
        const tab = list[i]
        // 别的案件的文件（带 matterName）不跟助理走
        if (tab.tabType !== ASSISTANT_TAB_TYPE && (!tab.workspaceProjectId || tab.matterName != null)) continue
        const assistant = this.assistantById(tab.assistantId)
        if (assistant) { if (tab.tabType === ASSISTANT_TAB_TYPE && tab.name !== assistant.name) tab.name = assistant.name; continue }
        // 它写的文件随它一起删掉了：没存的改动也没有地方可存，别在卸载时再去写
        if (tab.workspaceProjectId) {
          this._libreRefs?.[pane + ':' + tab.id]?.discardPendingSave?.()
          this.evictPdfKeepAlive?.(pane, tab.id)
        }
        list.splice(i, 1)
        if (pane === 'right' && !list.length) emptiedRight = true
        if (this[activeKey] === tab.id) this[activeKey] = (list[Math.min(i, list.length - 1)] || {}).id ?? null
      }
    }
    if (emptiedRight && this.splitMode && typeof this.toggleSplitMode === 'function') this.toggleSplitMode()
  },

  /** 搭消息角标的 30 秒节拍；窗口不在前台时不读，上一次还没回来也不读。 */
  pollAssistants({ always = true } = {}) {
    if (document.hidden || !this.isActiveOverviewInstance()) return
    this._assistantBeat ||= createPollGate()
    this._assistantBeat(() => this.refreshAssistants(), { always })
  },

  /** 看得见助理（左栏列着、或标签开着）时的快节拍；连着读不到就放慢 */
  pollVisibleAssistants() {
    if ((this.leftPaneKey === 'assistants' && !this.sidebarCollapsed) || this.assistantVisible || this.isFirmMode) this.pollAssistants({ always: false })
  },

  /** 恢复标签快照前核对助理还在不在；读不到返回 null（标签先留着，下一次刷新再对齐）。 */
  async fetchAssistantIdIndex() {
    if (!this.assistantsAvailable) return new Set()
    if (!await this.refreshAssistants()) return null
    return new Set(this.assistantState.items.map(item => String(item.id)))
  },

  /** 接受 / 忽略 / 撤销之后角标立刻变，随后的刷新以后端为准（在途的旧回包作废）。 */
  adjustAssistantPending(id, delta) {
    const assistant = this.assistantById(id)
    if (!assistant) return
    this._assistantSeq = (this._assistantSeq || 0) + 1
    this.assistantState.loading = false
    assistant.pendingCount = Math.max(0, (Number(assistant.pendingCount) || 0) + delta)
    this.assistantState.pendingTotal = Math.max(0, this.assistantState.pendingTotal + delta)
  },

  /** 助理页改了名字 / 头像 / 负责范围：就地换掉清单里那一条。 */
  patchAssistant(next) {
    const assistant = next && this.assistantById(next.id)
    if (!assistant) return
    this._assistantSeq = (this._assistantSeq || 0) + 1
    this.assistantState.loading = false
    Object.assign(assistant, next, next.name == null ? null : { storedName: next.name }, next.avatar == null ? null : { storedAvatar: next.avatar })
    this.nameAssistants()
  },

  /**
   * 打开（或聚焦）一个助理的标签。options.page 指定分页，options.draft 填进对话输入框，
   * options.conversationId 打开它的那段对话（options.resume = { live, settle } 时接着跑被重启打断的那一轮）。
   * 不给 id、或这个助理已经不在了：打开默认助理。
   */
  async openAssistantTab(id = null, options = {}) {
    if (!this.assistantsAvailable) return false
    if (!this.assistantState.loaded || (id != null && !this.assistantById(id))) await this.refreshAssistants()
    const assistant = (id != null && this.assistantById(id))
      || this.assistantState.items.find(item => item.isDefault) || this.assistantState.items[0]
    if (!assistant) {
      if (typeof uni !== 'undefined') uni.showToast({ title: this.$t('assistants.loadFailed'), icon: 'none' })
      return false
    }
    // 对话模式的主屏本来就是一段案件对话：先回工作台，一个画面只留一个对话。
    // 事务所布局里助理占中间整片，案件对话让开，不用换布局
    if (this.isFirmMode) this.chatCanvasOpen = true
    else if (this.isChatMode) this.switchViewMode('ide')
    const tabId = assistantTabId(assistant.id)
    let pane = PANES.find(([, listKey]) => this[listKey].some(tab => tab.id === tabId))
    if (!pane) {
      pane = PANES[this.splitMode && this.focusedPane === 'right' ? 1 : 0]
      this[pane[1]].push({ id: tabId, tabType: ASSISTANT_TAB_TYPE, assistantId: assistant.id, name: assistant.name })
    }
    const tab = this[pane[1]].find(item => item.id === tabId)
    if (options.page || options.draft || options.conversationId) {
      // 助理页读到后自己清掉
      tab.assistantTarget = { page: options.page || 'chat', draft: options.draft || '' }
      if (options.conversationId) tab.assistantTarget.conversation = { id: options.conversationId, resume: options.resume || null }
    }
    this[pane[2]] = tabId
    this.focusedPane = pane[0]
    if (pane[0] === 'right' && !this.splitMode) this.splitMode = true
    this.$nextTick(() => this.triggerWorkbenchResize())
    return true
  },

  /**
   * 这个项目 id 是不是某个助理的隐藏工作区。是 → { assistant }（助理已经不在了就是 { assistant: null }），不是 → null。
   * 隐藏工作区绝不能当案件打开：凡是拿着外来的项目 id 要跳转的地方先问这里。认不出又读不到项目时抛错，由调用方停下。
   */
  async assistantWorkspaceOf(projectId) {
    if (projectId == null || projectId === '') return null
    const find = () => this.assistantState.items.find(item => same(item.homeProjectId, projectId)) || null
    if (!this.assistantState.loaded) await this.refreshAssistants()
    if (find()) return { assistant: find() }
    const project = await this.assistantsApi().getProject(projectId)
    if (!project || project.projectType !== 'ASSISTANT') return null
    await this.refreshAssistants()
    return { assistant: find() }
  },

  /** 总兜底：工作台被带着隐藏工作区的 id 打开了，换成无项目态，并打开对应的助理。 */
  async leaveHiddenWorkspace(conversationId = '') {
    const { assistant } = (await this.assistantWorkspaceOf(this.projectId).catch(() => null)) || {}
    let query = ''
    if (assistant) {
      query = `?tab=assistant&assistantId=${encodeURIComponent(assistant.id)}`
      if (conversationId) query += `&conversationId=${encodeURIComponent(conversationId)}`
    }
    return this.leaveWorkbench('/pages/project-overview/project-overview' + query)
  },

  /** 焦点所在的助理页组件；焦点不在助理上时为 null。AI 菜单命令与标签快照用。 */
  focusedAssistantWorkspace() {
    if (this.focusedAssistantId == null) return null
    return this.$refs[this.splitMode && this.focusedPane === 'right' ? 'assistantRight' : 'assistantLeft'] || null
  },

  /** 写标签快照之前，把输入框里还没发的字收到标签上 */
  keepAssistantDrafts() {
    for (const name of ['assistantLeft', 'assistantRight']) this.$refs?.[name]?.keepDraft?.()
  },

  /** 点 rail 的「助理」：只有一个助理时没有什么可选的，直接打开它。 */
  async openOnlyAssistant() {
    if (!this.assistantState.loaded) await this.refreshAssistants()
    const { items } = this.assistantState
    if (items.length === 1 && this.leftPaneKey === 'assistants' && !this.sidebarCollapsed) this.openAssistantTab(items[0].id)
  },

  async createAssistant(draft) {
    const created = await this.assistantsApi().createAssistant(draft)
    await this.refreshAssistants()
    await this.openAssistantTab(created && created.id, { page: 'chat' })
    return created
  },

  async removeAssistant(id) {
    const { movedAssignments } = await this.assistantsApi().deleteAssistant(id) || {}
    this.assistantState.items = this.assistantState.items.filter(item => !same(item.id, id))
    this.syncAssistantTabs()
    if (movedAssignments > 0 && typeof uni !== 'undefined') uni.$emit('awd:assignments-changed')
    await this.refreshAssistants()
  },

  /** 编辑器读写这份文件用哪个项目：助理写的文件用它的隐藏工作区，别的案件的文件用那个案件，其余是当前项目。 */
  tabProjectId(file) { return (file && file.workspaceProjectId) || this.projectId },
  /** 文档上方有没有 AssistantFileBar 那一条：助理还在，或说得出存到了哪。 */
  hasAssistantBar(file) { return !!(file && file.workspaceProjectId && (this.assistantById(file.assistantId) || file.savedToMatter)) },
  canWriteTab(file) {
    if (!file || !file.workspaceProjectId) return this.canWriteProject
    return !this.isClientView && (file.matterName == null || this.firmMatterAccess?.[String(file.workspaceProjectId)] === true)
  },

  /**
   * 助理提到的文件：先看它自己写的（在隐藏工作区里，就地开成标签，不切项目），再看当前案件，
   * 再逐个看它负责的案件，找到就在那个案件里打开。
   */
  async openAssistantFile(assistantId, { name, fileId } = {}) {
    const missing = () => { if (typeof uni !== 'undefined') uni.showToast({ title: this.$t('workbenchOps.fileNotFoundNamed', { name: name || fileId || '' }), icon: 'none' }) }
    if (fileId == null || fileId === '') return missing()
    const home = (this.assistantById(assistantId) || {}).homeProjectId
    if (home != null) {
      try {
        const file = await this.assistantsApi().getFileDetail(home, fileId)
        const found = file && (file.data || file)
        if (found && same(found.id, fileId) && !found.isDeleted) return this.openFile({ ...found, projectId: home, workspaceProjectId: home, assistantId })
      } catch (_) { /* 不是它写的 */ }
    }
    let matters = []
    try {
      matters = ((await this.assistantsApi().getAssistantMatters(assistantId)) || {}).matters || []
    } catch (_) { /* 读不到范围就只看当前案件 */ }
    const ids = [this.projectId, ...matters.filter(matter => matter.covered).map(matter => matter.projectId)].filter(id => id != null && id !== '')
    for (const projectId of [...new Set(ids.map(String))]) {
      try {
        const file = await this.assistantsApi().getFileDetail(projectId, fileId)
        const found = file && (file.data || file)
        if (found && same(found.id, fileId)) return this.openFileInMatter(fileId, projectId)
      } catch (_) { /* 不在这个案件里 */ }
    }
    return missing()
  },

  /** 文件卡片与文件标签上的动作：{ action: 'save-matter' | 'save-vault', file: { fileId, name }, anchor } */
  assistantFileAction(assistantId, { action, file, anchor } = {}) {
    if (!file || file.fileId == null || file.fileId === '') return
    if (action === 'save-vault') return this.onSaveFileToVault({ id: file.fileId, name: file.name })
    return this.pickMatterForFile(assistantId, file, anchor)
  },

  /** 「存到案件…」：只列本人能写的；只有一个就直接存，几个就在按钮旁边选（当前案件排第一，多了可以筛）。 */
  async pickMatterForFile(assistantId, file, anchor) {
    let matters
    try {
      matters = (((await this.assistantsApi().getAssistantMatters(assistantId)) || {}).matters || []).filter(matter => matter.covered && matter.writable)
    } catch (error) {
      this.assistantFailed(error, 'assistants.loadFailed')
      return false
    }
    if (!matters.length) {
      uni.showToast({ title: this.$t('assistants.file.noMatter'), icon: 'none' })
      return false
    }
    if (matters.length === 1) return this.saveFileToMatter(assistantId, file, matters[0].projectId)
    matters.sort((a, b) => Number(same(b.projectId, this.projectId)) - Number(same(a.projectId, this.projectId)))
    this._matterPick = { assistantId, file }
    this.$refs.matterMenu?.open({
      actions: matters.map(matter => ({ key: String(matter.projectId), label: matter.name, title: matter.name })),
      label: this.$t('assistants.file.saveToMatter'), anchor,
      filter: { label: this.$t('assistants.file.filter'), empty: this.$t('assistants.file.noMatch') },
    })
    return true
  },
  onMatterPicked(projectId) {
    const pick = this._matterPick
    this._matterPick = null
    if (pick) return this.saveFileToMatter(pick.assistantId, pick.file, projectId)
  },

  /** 复制进案件；原件留在助理那里。开着没存的改动先落盘，否则存进去的是旧内容。 */
  async saveFileToMatter(assistantId, file, projectId) {
    const key = String(file.fileId)
    const saving = this._savingToMatter ||= new Set()
    if (saving.has(key)) return false
    saving.add(key)
    try {
      if ((await this.flushEditorsBeforeDelete([file.fileId])).length) throw new Error(this.$t('assistants.saveFailed'))
      const edits = () => (this._workspaceEdits && this._workspaceEdits.get(key)) || 0
      const before = edits()
      const saved = await this.assistantsApi().saveAssistantFileToMatter(assistantId, file.fileId, projectId)
      for (const tab of [...this.leftFiles, ...this.rightFiles]) {
        // 复制的当口又存了新的改动：案件里那份已经旧了，不写「已存到」
        if (tab.workspaceProjectId && same(tab.id, file.fileId)) tab.savedToMatter = edits() === before ? { ...saved } : null
      }
      if (same(saved.projectId, this.projectId)) this.$refs.fileTree?.loadFiles?.()
      // 正看着这份文件：上方那一条已经写了存到哪、也能点开，不再另弹
      if ([this.activeFileLeft, this.splitMode ? this.activeFileRight : null].some(tab => tab && tab.savedToMatter && same(tab.id, file.fileId))) return true
      this.showActionToast({
        title: this.$t('assistants.file.saved', { name: saved.projectName }), icon: 'success', duration: 6000,
        actionText: this.$t('common.open'), onTap: () => this.openFileInMatter(saved.fileId, saved.projectId),
      })
      return true
    } catch (error) {
      this.assistantFailed(error, 'assistants.saveFailed')
      return false
    } finally {
      saving.delete(key)
    }
  },

  /** 助理的文件又存了一次改动：案件里那份副本已经旧了，撤掉上方的「已存到」。 */
  onWorkspaceFileSaved({ projectId, fileId } = {}) {
    const tabs = [...this.leftFiles, ...this.rightFiles].filter(tab => tab.workspaceProjectId && same(tab.workspaceProjectId, projectId) && same(tab.id, fileId))
    if (!tabs.length) return
    const edits = this._workspaceEdits ||= new Map()
    edits.set(String(fileId), (edits.get(String(fileId)) || 0) + 1)
    for (const tab of tabs) tab.savedToMatter = null
  },

  /**
   * 画面里有助理时收起右栏的案件对话，都不在了再恢复原样：一个画面只有一个对话。
   * 右栏正停着别的插件时不动它。
   * 只切显隐，右栏实例不卸载，进行中的一轮照跑。中途用户自己又打开了右栏，就由用户说了算（见 showAiPanel 的 watcher）。
   */
  syncAiPanelForAssistant(visible) {
    if (this.isChatMode) return
    if (visible) {
      if (this.rightPaneKey !== 'ai') return
      const auto = this.panelAutoCollapsed && this.panelAutoCollapsed.ai
      if (!this.showAiPanel && !auto) return
      this._aiPanelBeforeAssistant = true
      if (auto) this.panelAutoCollapsed.ai = false
      this.showAiPanel = false
    } else {
      if (!this._aiPanelBeforeAssistant) return
      this._aiPanelBeforeAssistant = false
      if (this.showAiPanel || !this.hasProject) return
      // 期间窗口可能变窄了：恢复后按现有让位规则再排一次，放不下就照常自动收起
      this.narrowLayoutApplying = true
      this.showAiPanel = true
      this.aiPanelMounted = true
      this.$nextTick(() => {
        this.narrowLayoutApplying = false
        const geometry = this.narrowLayoutGeometry && this.narrowLayoutGeometry()
        if (geometry) this.applyNarrowLayout(geometry)
      })
    }
    this.$nextTick(() => this.triggerWorkbenchResize())
  },

  startAssistants() {
    this._assistantsChanged = () => this.refreshAssistants()
    uni.$on('awd:message-center-changed', this._assistantsChanged)
    uni.$on('awd:assignments-changed', this._assistantsChanged)
    this._workspaceFileSaved = event => this.onWorkspaceFileSaved(event)
    uni.$on('awd:file-saved', this._workspaceFileSaved)
    this._assistantTimer = setInterval(() => this.pollVisibleAssistants(), ASSISTANT_POLL_MS)
    this.refreshAssistants()
  },
  stopAssistants() {
    clearInterval(this._assistantTimer)
    this._assistantSeq = (this._assistantSeq || 0) + 1
    uni.$off('awd:message-center-changed', this._assistantsChanged)
    uni.$off('awd:assignments-changed', this._assistantsChanged)
    uni.$off('awd:file-saved', this._workspaceFileSaved)
  },
}
