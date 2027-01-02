// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 项目概览在工作台里的宿主接线（dev-board#2641）：中栏什么时候是概览、身份与成员从哪来、
// 概览里点出去的动作各落到哪个既有入口。方法组经展开进页面，`this` 即 project-overview 页面实例。
import { importDroppedFiles, chooseAndImportFiles } from '@/utils/projectImport.js'
import { DIGEST_MS } from '@/utils/taskReminders.js'
import { loadProjectTasks } from '@/utils/taskStore.js'
import { SLOW_MS, adoptProjectFiles, clearProjectTreeSource, expireOverviewPart, loadOverviewPart, overviewPart, projectRefused, setProjectTreeSource } from '@/utils/projectOverviewStore.js'
import { t } from '@/i18n'
import { errorText } from '@/utils/errorToast.js'
import { getCurrentUser, getSessionId, onSessionChanged } from '@/utils/auth.js'
import { host, isDesktopHost } from '@/services/host.js'
import { createLocalServiceRetry } from '@/utils/localServiceRetry.js'
import { OVERVIEW_ACCESS_KEY, isRefusal, overviewAudience, overviewCenterMode, overviewProvisional, recallAccess, rememberAccess } from './overviewAudience.js'

export function projectOverviewPaneData() {
  return {
    // 标签快照恢复完之前不画概览：上次开着文档的话，它会先闪一下再被文档盖掉
    tabsRestored: false,
    projectImporting: false,
    // 身份、项目、成员的读取已经有结论（含失败）
    permissionUserSettled: false,
    // 当前用户没读到（断网、5xx、回包不对）。有新结果才改，重查期间保留上一次的结论
    permissionUserFailed: false,
    // 打开之后等了 SLOW_MS，用户、项目、成员三样还没齐：不再干等
    overviewIdentityLate: false,
    // 主列有没有可见内容（ProjectNextPane 报上来）
    overviewReady: false,
    projectInfoFailed: false,
    projectMembersFailed: false,
    // 上次在这份案卷里确认过的身份（overviewAudience.js），onLoad 同步读出
    overviewRemembered: null,
    // 当日事项摘要（全部项目），在底部状态栏显示几秒
    dailyDigest: '',
  }
}

export const projectOverviewPaneComputed = {
  /** 中栏的位置归项目概览：命名项目、不分屏、一个标签都没开（对话模式下还要画布展开着） */
  overviewCenter() {
    return this.hasNamedProject && !this.splitMode && this.leftFiles.length === 0
      && (!this.isChatMode || (this.chatCanvasVisible && !this.firmFilesShown))
  },
  /** 中栏归概览、标签也恢复完了 */
  overviewSettled() {
    return this.overviewCenter && this.tabsRestored
  },
  /**
   * 中间是律师的概览主列、一个标签都没有：标签栏不占空带，「＋」里的新建在主列里有。
   * 客户的主列里没有这些入口，他的标签栏始终在（身份未知、主列还没有内容时也先留着）；打不开的项目里没有可新建的地方，收起；对话模式的「收起画布」在这条里，也留着。
   */
  overviewHidesTabs() {
    if (!this.overviewSettled || this.isChatMode) return false
    return this.overviewRefused || (this.overviewReady && this.overviewAudience === 'lawyer')
  },
  /** 打不开这个项目：不管左栏开着什么，中间都由概览主列说明，不给「选择文件开始工作」 */
  overviewRefused() {
    return this.hasNamedProject && projectRefused(this.projectId)
  },
  /** 左栏的「项目概览」面板正露着 */
  overviewHomeOpen() {
    return this.leftPaneKey === 'home' && !this.sidebarCollapsed && !this.isChatMode
  },
  showProjectNext() {
    return this.overviewSettled && (this.overviewRefused || this.overviewIdentityFailed || overviewCenterMode({
      audience: this.overviewAudience,
      homeOpen: this.overviewHomeOpen,
    }) === 'overview')
  },
  /** 我在这份案卷里的成员角色；项目主人不一定在名单里 */
  overviewRole() {
    const user = this.currentUser
    if (!user || user.id == null) return ''
    const me = (this.localProjectMembers || []).find((m) => m.userId != null && String(m.userId) === String(user.id))
    return String((me && me.role) || (this.project && String(this.project.userId) === String(user.id) ? 'OWNER' : ''))
  },
  /** 接口确认过的角色是客户（用户角色，或这份案卷里的成员角色） */
  overviewClientRole() {
    const user = this.currentUser
    if (!user || user.id == null) return false
    if (String(user.role || '').toUpperCase() === 'CLIENT') return true
    return this.overviewRole.startsWith('CLIENT')
  },
  /** 用户、项目、成员名单这一次都读到了（能写的人不必等成员名单） */
  overviewConfirmed() {
    return this.canWriteProject
      || !!(this.permissionUserLoaded && this.projectInfoLoaded && this.localProjectMembersLoaded)
  },
  /**
   * 桌面本机免登。桌面壳只连自己拉起的本机后端（main.js 注入 http://127.0.0.1:端口，没有填远端地址的入口），
   * 安装包固定用 desktop 配置（local-mode: true），所以 localMode 还没读到时就按本机算。
   * 例外只有开发态与用环境变量换了 profile 的后端：那是要登录的多用户模式，登录后本机存着会话编号，
   * 免登的桌面端没有。有会话编号就等 localMode 读到再说。
   */
  overviewLocalDesktop() {
    return isDesktopHost() && (this.localMode === true || (this.localMode == null && !getSessionId()))
  },
  overviewSignals() {
    const user = this.currentUser, project = this.project
    return {
      clientView: this.isClientView,
      clientRole: this.overviewClientRole,
      canWrite: this.canWriteProject,
      localDesktop: this.overviewLocalDesktop,
      ownsProject: this.projectInfoLoaded && !!project && String(project.id) === String(this.projectId)
        && project.userId != null && !!user && user.id != null && String(project.userId) === String(user.id),
      remembered: !!this.overviewRemembered && this.overviewRemembered.canEdit !== undefined,
      unreadable: this.permissionUserFailed || this.projectInfoFailed || this.projectMembersFailed || this.overviewIdentityLate,
      settled: this.overviewConfirmed,
    }
  },
  overviewAudience() {
    return overviewAudience(this.overviewSignals)
  },
  /** 不用等成员名单就知道是律师：桌面本机、项目主人 */
  overviewCertainLawyer() {
    const { clientView, clientRole, localDesktop, ownsProject } = this.overviewSignals
    return !clientView && !clientRole && (localDesktop || ownsProject)
  },
  /** 共享案卷的参与人数（案件库名单）。名单这次没读到就不拿旧的充数 */
  overviewSharedMemberCount() {
    return this.collabLinked && !this.projectMembersFailed && this.projectMembers && this.projectMembers.length ? this.projectMembers.length : null
  },
  /** 负责人还在不在、我能不能接手：放进案件库的以案件库为准（dev-board#2715） */
  overviewOwnership() {
    return this.collabLinked ? this.collabCloud : this.project
  },
  /** 只凭上次的记录判成律师，这次还没确认 */
  overviewProvisional() {
    return overviewProvisional(this.overviewSignals)
  },
  overviewIsClient() {
    return this.overviewAudience === 'client'
  },
  overviewAccessReady() {
    return this.overviewAudience !== 'unknown'
  },
  /** 确认之前先用上次的结论（没有记录的本机项目按能写算），确认之后以确认的为准。真正的拦截在后端 */
  overviewCanEdit() {
    if (this.overviewAudience !== 'lawyer') return false
    if (this.overviewConfirmed || this.projectInfoFailed || this.projectMembersFailed || this.permissionUserFailed) return this.canWriteProject
    const last = this.overviewRemembered && this.overviewRemembered.canEdit
    return last === undefined || last === null ? true : last
  },
  /** null = 还不知道我是谁（有负责人的任务先不判断）；'' = 读过了也不知道 */
  overviewUserId() {
    const id = this.currentUser && this.currentUser.id
    if (id != null && id !== '') return id
    if (this.overviewRemembered && this.overviewRemembered.userId != null) return this.overviewRemembered.userId
    return this.permissionUserSettled || this.overviewIdentityLate ? '' : null
  },
  /** 项目信息或当前用户没读到：项目名、能不能写都没有着落，概览里要有「重试」可点（打不开的项目另有说明） */
  overviewIdentityFailed() {
    return this.hasNamedProject && !this.overviewRefused && (this.projectInfoFailed || this.permissionUserFailed)
  },
  /** 项目信息或当前用户第一次还没有结论 */
  overviewIdentityReading() {
    return (!this.projectInfoLoaded && !this.projectInfoFailed) || (!this.permissionUserLoaded && !this.permissionUserFailed)
  },
  /** 打开时要的东西有哪几样没读到，'' = 都读到了（打不开的项目不算）。还有在读的也记进来：读完了这个值会变，watch 据此再看一次 */
  overviewUnread() {
    if (!this.hasNamedProject || this.overviewRefused) return ''
    const missing = ['projectInfoFailed', 'permissionUserFailed', 'projectMembersFailed'].filter((name) => this[name])
      .concat(['profile', 'files'].filter((name) => (overviewPart(this.projectId, name) || {}).error))
    return missing.length ? missing.concat(this.overviewIdentityReading ? 'reading' : []).join() : ''
  },
  /** 确认过的结论变了就记下来，下次进这份案卷首帧就用得上 */
  overviewAccessToRemember() {
    const id = this.currentUser && this.currentUser.id
    if (!(this.overviewConfirmed || this.overviewClientRole) || id == null || id === '') return ''
    return [this.projectId, id, this.overviewIsClient ? 'client' : this.canWriteProject ? 'edit' : 'read', this.overviewRole].join('|')
  },
  /**
   * 右侧面板此刻正列着「近期对话」：面板开着、停在 AI、是一段还没说过话的新对话（会话 id 在发出
   * 第一句时才有），且有对话可列（清单还在取时先当作会列出来，免得主列闪一下又收走）。
   * 主列「最近对话」只听这一处。
   */
  overviewHideConversations() {
    return (this.isChatMode || this.showAiPanel) && this.rightPaneKey === 'ai' && !this.currentConversationId
      && ((this.chatHistoryList || []).length > 0 || this.loadingHistory)
  },
  /** 对话清单头几条的样子；变了说明有新对话、改名或删除 */
  overviewConversationKey() {
    return (this.chatHistoryList || []).slice(0, 6).map((c) => c.id + '|' + c.title).join('\n')
  },
}

/** 记录归谁：免登的桌面本机只有一个身份；登录过的（网页端、多用户后端）按登录用户分，没有登录用户就不记 */
function accessOwner() {
  if (isDesktopHost() && !getSessionId()) return 'desktop'
  const user = getCurrentUser()
  return user && user.id != null ? 'user:' + user.id : ''
}

export const projectOverviewPaneMethods = {
  /** onLoad 里同步调，赶在第一次渲染之前 */
  recallOverviewAccess() {
    this.overviewRemembered = recallAccess(uni.getStorageSync(OVERVIEW_ACCESS_KEY), accessOwner(), this.projectId)
  },
  /**
   * onLoad 里、第一次渲染之前调。
   * 没有标签可恢复、直链也不带别的东西时，中栏现在就归概览：不多等一轮、不让整页白画一遍，缓存里有数据时第一帧就是内容。
   * 任务与档案和项目信息同一拍发出；后面各处照旧要，但都会复用这一次（taskStore 与 projectOverviewStore 都合并在途的）。
   */
  startOverviewEarly(query) {
    if (!this.hasNamedProject) return
    this.armIdentityDeadline()
    this._overviewWake = () => {
      if (document.visibilityState === 'hidden') return
      this.retryCurrentUser()
      this.retryProjectInfo()
    }
    // 本机服务恢复正常时自己重读一遍，不用他点「重试」。网页端没有 host.backend，什么都不做
    this._overviewService = createLocalServiceRetry({
      backend: host.backend,
      isFailed: () => !this._collabDisposed && !!this.overviewUnread,
      // 还有请求挂着：这一次机会先留着，等它有了结论再用
      isBusy: () => this.overviewIdentityReading || !!this._projectRetrying || !!this._userRetrying,
      retry: () => this.onOverviewRetry(),
    })
    window.addEventListener('focus', this._overviewWake)
    document.addEventListener('visibilitychange', this._overviewWake)
    const plainOpen = Object.keys(query || {}).every((k) => k === 'id' || (k === 'pane' && query.pane !== 'projects'))
    if (plainOpen && !this.hasTabsToRestore()) this.tabsRestored = true
    loadProjectTasks(this.projectId).catch((e) => console.warn('[project-overview] 读取事项失败', e))
    if (this.showProjectNext) loadOverviewPart(this.projectId, 'profile')
  },
  /** 每次（重）查用户或成员时设：SLOW_MS 后仍没有结论就不再干等 */
  armIdentityDeadline() {
    if (!this.hasNamedProject || this._collabDisposed) return
    clearTimeout(this._overviewLateTimer)
    this._overviewLateTimer = setTimeout(() => {
      if (!this.overviewConfirmed) this.overviewIdentityLate = true
      this.flushOverviewRefresh()
    }, SLOW_MS)
  },
  /** 成员名单这次有了结论（读到、或读失败） */
  onMembersConcluded() {
    // 当前用户还在读的话，期限是替它留着的
    if (this.permissionUserLoaded || this.permissionUserFailed) {
      clearTimeout(this._overviewLateTimer)
      this.overviewIdentityLate = false
    }
    this.flushOverviewRefresh()
  },
  /** 写的时候后端说我不能改这份案卷：重新认一次我是谁，有了结论再取新的 */
  onOverviewAccessRefused() {
    if (this._collabDisposed) return
    this._overviewRefreshDue = true
    this.loadProjectMembers()
  },
  /** 回到前台时当前用户仍没读到就再读一次（窗口聚焦与可见性变化会先后各来一次，在途的不重发） */
  async retryCurrentUser() {
    if (!this.permissionUserFailed || this._userRetrying) return
    this._userRetrying = true
    try {
      await this.loadRealUserInfo()
    } finally {
      this._userRetrying = false
      this.onOverviewUnread(this.overviewUnread)
    }
  },
  /**
   * 项目信息上次没读到就再读一次。它只在 onLoad 读一次，读不到时项目名、能不能写、成员名单都没有着落
   * （loadProjectMembers 要等它），光重取案件信息和任务是回不来的。
   */
  async retryProjectInfo() {
    if (!this.projectInfoFailed || this.overviewRefused || this._projectRetrying) return
    this._projectRetrying = true
    try {
      await this.loadProjectInfo()
    } finally {
      this._projectRetrying = false
      this.onOverviewUnread(this.overviewUnread)
    }
  },
  /** 点了「重试」，或本机服务恢复了：两块面板的内容与「这是哪个项目、我是谁」一起重读，已经读到的不重复要 */
  async onOverviewRetry() {
    this.refreshOverviewPanes()
    await Promise.all([this.retryProjectInfo(), this.retryCurrentUser()])
    if (this.projectMembersFailed) await this.loadProjectMembers()
  },
  /** 负责人换了：能不能改、名单、归属都要重读。项目信息读完会自己接着读协作状态与成员 */
  async onOwnershipChanged() {
    if (!this.collabLinked) return this.loadProjectInfo()
    await this.fetchCollabState({ online: true })
    await this.loadProjectMembers()
  },
  /** 又有一样没读到（页面 watch overviewUnread）：服务此刻若是好的，只再试一次 */
  onOverviewUnread(unread) {
    if (unread && this._overviewService) this._overviewService.failed()
  },
  rememberOverviewAccess(signature) {
    if (signature) this.overviewIdentityLate = false
    const who = accessOwner()
    if (!signature || !who) return
    const saved = uni.getStorageSync(OVERVIEW_ACCESS_KEY)
    const next = rememberAccess(saved, { who, userId: this.currentUser.id, projectId: this.projectId, canEdit: this.canWriteProject, role: this.overviewRole, at: Date.now(), client: this.overviewIsClient })
    uni.setStorageSync(OVERVIEW_ACCESS_KEY, next)
    this.overviewRemembered = recallAccess(next, who, this.projectId)
  },
  /** 成员名单被后端拒绝：他可能已经从律师变成了客户，上次的记录作废。断网、超时不算 */
  forgetOverviewAccess(error) {
    if (!isRefusal(error)) return
    // 客户也拿不到名单；案件信息只对成员可读，问它才分得清「成了客户」与「打不开了」
    loadOverviewPart(this.projectId, 'profile', { force: true })
    const who = accessOwner()
    const saved = uni.getStorageSync(OVERVIEW_ACCESS_KEY)
    if (saved && saved.who === who) uni.setStorageSync(OVERVIEW_ACCESS_KEY, rememberAccess(saved, { who, userId: saved.userId, projectId: this.projectId, client: true }))
    if (this.overviewRemembered) this.overviewRemembered = { ...this.overviewRemembered, canEdit: undefined }
  },
  /**
   * 页面重新可见。不能当场确定是律师的，等成员名单有了结论再取新的：离开的这段时间他可能已经被改成客户，
   * 而档案接口不拒绝客户，新写的下一步会赶在「名单被拒」之前画出来。等的时候旧内容照旧，不闪。
   */
  refreshProjectOverview() {
    this.retryCurrentUser()
    this.retryProjectInfo()
    if (!this.$refs.projectNext && !this.$refs.projectHome) return
    this._overviewRefreshDue = true
    if (this.overviewCertainLawyer) this.flushOverviewRefresh()
  },
  flushOverviewRefresh() {
    if (!this._overviewRefreshDue) return
    this._overviewRefreshDue = false
    return this.refreshOverviewPanes()
  },
  async refreshOverviewPanes() {
    await this.$nextTick() // 新的身份先传进面板
    for (const name of ['projectNext', 'projectHome']) {
      const pane = this.$refs[name]
      if (pane && pane.refresh) pane.refresh()
    }
  },
  /** 换了身份（含同一浏览器的另一个页签）：内存里的「我是谁」与成员名单都不能再用，重查之后再画 */
  async onOverviewSessionChanged(event) {
    if (!this.hasNamedProject || this._collabDisposed) return
    this.currentUser = getCurrentUser() || {}
    Object.assign(this, { permissionUserLoaded: false, permissionUserSettled: false, localProjectMembers: [], localProjectMembersLoaded: false, projectMembers: [] })
    this.recallOverviewAccess()
    this.closeTaskDialog()
    // 本页签自己退出登录：页面马上离开。再发请求只会多收一次「登录已过期」
    if (!getSessionId() && !isDesktopHost() && !(event && event.otherTab)) return
    this._overviewRefreshDue = !this.overviewCertainLawyer
    // 两块面板刚把身份清空了；结论若和之前一样，属性不变就传不进去，直接叫它们重新认一次
    if (this.overviewAccessReady) this.refreshOverviewPanes()
    await this.loadRealUserInfo()
    this.flushOverviewRefresh()
    loadProjectTasks(this.projectId).catch((e) => console.warn('[project-overview] 读取事项失败', e))
  },
  /** 弹窗里有负责人、备注和关联文件名 */
  closeTaskDialog() {
    if (this.taskDialog) this.taskDialog = { ...this.taskDialog, visible: false, task: null }
  },
  /** 概览要整棵文件树时先问这里：资源管理器在场就等它那一次请求，一次打开只发一次 */
  registerOverviewTree() {
    this._overviewOffSession = onSessionChanged((event) => this.onOverviewSessionChanged(event))
    this._overviewTree = (projectId) => (String(projectId) === String(this.projectId) ? this.explorerTree() : null)
    setProjectTreeSource(this._overviewTree)
  },
  unregisterOverviewTree() {
    if (this._overviewOffSession) this._overviewOffSession()
    clearProjectTreeSource(this._overviewTree)
    clearTimeout(this._overviewLateTimer)
    if (this._overviewService) this._overviewService.dispose()
    if (this._overviewWake) {
      window.removeEventListener('focus', this._overviewWake)
      document.removeEventListener('visibilitychange', this._overviewWake)
    }
  },
  /**
   * 资源管理器手里那份是不是这个项目的整棵树，而且是它最近一次加载真的写进去的。
   * allFiles 一开始就是空数组，加载途中被卸载（窄窗口自动收起左栏）、作废、失败时也还是空数组：
   * 「没有文件」只能来自一次确实完成的加载，否则文件还在的案子会被画成空项目。
   */
  explorerHasTree(tree) {
    return !!tree && tree === this.$refs.fileTree && tree.showTree
      && String(tree.projectId) === String(this.projectId) && Array.isArray(tree.allFiles)
      && tree._treeLoadedBy != null && tree._treeLoadedBy === tree.fileLoadRequest
  },
  /** 返回 null = 这里拿不到，概览自己取 */
  async explorerTree() {
    const tree = this.$refs.fileTree
    if (!tree || !tree.showTree || tree.viewMode === 'recycle' || !tree._fileLoadPromise) return null
    // 等的过程中它又重拉了一次（上一次作废），就接着等新的那次
    for (let pending = null; pending !== tree._fileLoadPromise;) {
      pending = tree._fileLoadPromise
      await pending
    }
    return this.explorerHasTree(tree) ? tree.allFiles : null
  },
  showDailyDigest(text) {
    this.dailyDigest = text
    clearTimeout(this._dailyDigestTimer)
    this._dailyDigestTimer = setTimeout(() => { this.dailyDigest = '' }, DIGEST_MS)
  },
  /** 文件清单变了：资源管理器刚拉过整棵树就直接用，没有它才重取 */
  syncOverviewFiles(event) {
    const pid = this.projectId
    if (!this.hasNamedProject || this.overviewIsClient) return
    if (event && event.projectId != null && String(event.projectId) !== String(pid)) return
    const tree = this.$refs.fileTree
    if (this.explorerHasTree(tree)) adoptProjectFiles(pid, tree.allFiles)
    else if (this.showProjectNext) loadOverviewPart(pid, 'files', { restart: true })
    else expireOverviewPart(pid, 'files')
  },
  overviewRootNames() {
    const part = overviewPart(this.projectId, 'files')
    return (part && part.data && part.data.rootNames) || []
  },
  syncOverviewConversations(key, before) {
    if (!this.showProjectNext || this.overviewIsClient || !overviewPart(this.projectId, 'conversations')) return
    loadOverviewPart(this.projectId, 'conversations', { restart: !!before })
  },
  /** 概览里文件、对话两组的「查看全部」（任务在主列就地展开） */
  onOverviewViewAll(group) {
    if (group === 'files') this.showLeftPane('files')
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
      uni.showToast({ title: errorText(e, t('fileTree.importFileFailedRetry')), icon: 'none' })
    } finally {
      this.projectImporting = false
    }
  },
}
