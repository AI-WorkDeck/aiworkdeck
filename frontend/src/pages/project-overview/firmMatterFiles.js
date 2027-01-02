// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 并排开着别的案件的对话时，那个案件的文件也能开在右侧、由它自己的 AI 改（规矩见 matterScope.js）。
// 经展开进页面的 data 与 methods，`this` 即 project-overview 页面实例。
import { getProject, getProjectMembers, getCloudStatus, getProjectFiles } from '@/services/api.js'
import { findChatFile, isCurrentDocSentinel, matchesActiveTab } from '@/utils/chatFileChange.js'
import { readActivePointer, readActiveSelection } from './activeSelectionContext.js'
import { flushActiveDocument } from './flushActiveDocument.js'
import { agentClientActionMethods } from './agentClientActions.js'
import { canWriteMatter, createMatterScope, isMatterTab, matterFront, matterKey, paneForFile } from './matterScope.js'

export const firmMatterFilesData = () => ({
  firmMatterAccess: {}, // 案件号 → 能不能改；没有这一项＝还没读到，按不能改算
  firmSelections: {}, // 别的案件的文件号 → 此刻选中的文字
})

/** 并排着的别的案件，各自眼前的那份文件和选中的文字；没开文件的没有这一项 */
export const firmMatterFilesComputed = {
  // 对它自己的案件来说就是一份普通文件，归属不用再带给对话
  firmMatterTabs() {
    const tabs = {}
    for (const { matter } of this.firmPanes) {
      const front = matter && matterFront(this, matter.id)
      if (!front) continue
      const { workspaceProjectId, matterName, ...own } = front.tab
      tabs[matter.id] = own
    }
    return tabs
  },
  firmMatterSelections() {
    const all = {}
    for (const [id, tab] of Object.entries(this.firmMatterTabs)) {
      const text = this.firmSelections[String(tab.id)]
      if (text) all[id] = { fileId: tab.id, text }
    }
    return all
  },
}

export const firmMatterFilesMethods = {
  /** 这个案件的视角，一个案件一份；格关掉以后 AI 可能还在写，留着不丢 */
  matterScope(matter) {
    const all = this._matterScopes || (this._matterScopes = new Map())
    const id = String(matter.id)
    if (!all.has(id)) all.set(id, createMatterScope(this, { id, name: matter.name || '' }, agentClientActionMethods))
    return all.get(id)
  },

  /** 已经知道能不能改就返回 null，否则返回在途的那次读取。 */
  ensureMatterAccess(id) {
    return this.firmMatterAccess[String(id)] === undefined ? this.loadMatterAccess(id) : null
  },
  loadMatterAccess(id) {
    const key = String(id)
    const pending = this._matterAccessReads || (this._matterAccessReads = new Map())
    if (!pending.has(key)) pending.set(key, this.readMatterAccess(key).finally(() => pending.delete(key)))
    return pending.get(key)
  },
  async readMatterAccess(id) {
    const userId = this.currentUser?.id
    try {
      const [project, members, cloud] = await Promise.all([
        getProject(id), getProjectMembers(id), getCloudStatus(id),
      ])
      const valid = this.permissionUserLoaded && this.currentUser?.id === userId && String(project?.id) === String(id)
        && Array.isArray(members?.data) && (members.code == null || members.code === 0)
        && typeof cloud?.data?.linked === 'boolean' && (cloud.code == null || cloud.code === 0)
      this.firmMatterAccess[id] = !!valid && canWriteMatter({ user: this.currentUser, project, members: members.data, cloud: cloud.data })
    } catch {
      // 权限没有核实，不能凭上一次的可写状态继续改。
      this.firmMatterAccess[id] = false
    }
  },
  /** 窗口重新到前台：开着文件的别的案件都重读一次，中途被移出的当场变只读 */
  refreshMatterAccess() {
    const open = new Set([...this.leftFiles, ...this.rightFiles].map(matterKey).filter(Boolean))
    for (const id of open) this.loadMatterAccess(id)
  },

  async openMatterFile(matter, { name, fileId, locator, review } = {}) {
    this.firmFilesOpen = false
    await this.loadMatterAccess(matter.id)
    const front = matterFront(this, matter.id)
    const byName = fileId == null || fileId === ''
    if (front && !locator && !review && matchesActiveTab({ name, fileId }, front.tab)) {
      this.activateTab(front.tab, front.pane)
      return this.revealMatterFile()
    }
    if (byName && isCurrentDocSentinel(name)) {
      uni.showToast({ title: this.$t('workbenchOps.openDocumentFirst', { name: this.$t('chat.activeDocChipLabel') }), icon: 'none' })
      return
    }
    try {
      const resp = await getProjectFiles(matter.id, null, true)
      const file = findChatFile(Array.isArray(resp) ? resp : (resp?.data || []), { name, fileId })
      if (!file) return uni.showToast({ title: this.$t('workbenchOps.fileNotFound'), icon: 'none' })
      this.openFile({ ...file, projectId: matter.id, workspaceProjectId: matter.id, matterName: matter.name || '' }, { locator, review })
      this.revealMatterFile()
    } catch (e) {
      uni.showToast({ title: this.$t('workbenchOps.fetchFileListFailed'), icon: 'none' })
    }
  },
  revealMatterFile() {
    if (this.chatCanvasOpen) return
    this.chatCanvasOpen = true
    this.$nextTick(() => this.triggerWorkbenchResize())
  },

  /** 这份文件该开在哪一侧 */
  filePane(file) {
    return paneForFile({ splitMode: this.splitMode, focusedPane: this.focusedPane, left: this.activeFileLeft, right: this.activeFileRight }, file)
  },
  /** 律师正看着的是另一个案件的文件 */
  otherMatterInFront(file) {
    const front = this.focusedPane === 'right' ? this.activeFileRight : this.activeFileLeft
    return !!front && matterKey(front) !== matterKey(file)
  },

  /** 律师眼前那份文件的编辑器，不论它是哪个案件的：往里放图片、文字这类他自己动手的事用它 */
  frontLibreExecutor() {
    const pane = this.focusedPane === 'right' ? 'right' : 'left'
    const tab = pane === 'right' ? this.activeFileRight : this.activeFileLeft
    return isMatterTab(tab) ? this.getLibreExecutorMap()[pane + ':' + tab.id] || null : this.libreOfficeExecutor
  },

  firmPaneSide(pane) { return pane.matter ? matterFront(this, pane.matter.id)?.pane || null : this.focusedPane },
  readFirmPanePointer(pane, fileId) { return readActivePointer(this._libreRefs || {}, { side: this.firmPaneSide(pane), fileId }) },
  flushFirmPaneDocument(pane, fileId, options) {
    return flushActiveDocument(this._libreRefs || {}, { side: this.firmPaneSide(pane), fileId, timeoutMs: options?.timeoutMs || 1500 })
  },

  matterTabOf(fileId) {
    return fileId == null ? null : [...(this.leftFiles || []), ...(this.rightFiles || [])].find(tab => isMatterTab(tab) && String(tab.id) === String(fileId)) || null
  },
  /** 别的案件的文件里选中的文字，按文件各记各的，不碰打开着的案件那一份 */
  refreshMatterSelection(tab) {
    const id = String(tab.id)
    const timers = this._matterSelectionTimers || (this._matterSelectionTimers = new Map())
    clearTimeout(timers.get(id))
    const timer = setTimeout(async () => {
      const side = (this.rightFiles || []).includes(this.matterTabOf(id)) ? 'right' : 'left'
      const read = await readActiveSelection(this._libreRefs, this._plainTextRefs, { side, fileId: tab.id })
      if (timers.get(id) !== timer) return
      timers.delete(id)
      if (read?.text) this.firmSelections[id] = read.text
      else delete this.firmSelections[id]
    }, 200)
    timers.set(id, timer)
  },
  /** 在别的案件的文件里把一段话交给 AI：发给那个案件并排开着的对话 */
  async sendMatterPrompt(tab, { prompt, selectionText }) {
    const belongs = item => item?.matter && String(item.matter.id) === matterKey(tab)
    const pane = belongs(this.firmFrontPane) ? this.firmFrontPane : this.firmPanes.find(belongs)
    const chat = this.firmPaneChat(pane)
    if (!chat) return uni.showToast({ title: this.$t('workbench.firm.openMatterChat', { name: tab.matterName }), icon: 'none' })
    if (selectionText) this.firmSelections[String(tab.id)] = String(selectionText)
    const { workspaceProjectId, matterName, ...file } = tab
    const side = this.rightFiles?.includes(tab) ? 'right' : 'left'
    await chat.sendExternalPrompt(prompt, { tab: file, pane: side, fileId: tab.id, selectionText })
  },
}
