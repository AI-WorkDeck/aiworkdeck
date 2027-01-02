// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 事务所里换案件要整页换（leaveWorkbench）。并排开着的几格、各条对话里没发出去的话，经 sessionStorage 带过去；
// AI 正动着文件时先问一声。照 firmLayout.js 的写法展开进 methods，`this` 是 project-overview 页面。
import { getCurrentUser } from '../../utils/auth.js'
import { followedRuns } from '../../composables/backgroundRunFollower.mjs'

export const HANDOVER_KEY = 'awd_firm_handover'

// 换了人登录就不认：里面有上一个人写的话
const owner = () => String(getCurrentUser()?.id ?? '')
const read = () => {
  try {
    const kept = JSON.parse(sessionStorage.getItem(HANDOVER_KEY) || 'null')
    if (kept?.owner === owner()) return { owner: kept.owner, panes: kept.panes || [], drafts: kept.drafts || {}, mainTabs: kept.mainTabs || [] }
  } catch { /* 读不出就当没有 */ }
  return { owner: owner(), panes: [], drafts: {}, mainTabs: [] }
}
const write = (kept) => { try { sessionStorage.setItem(HANDOVER_KEY, JSON.stringify(kept)) } catch { /* 存不下就不带 */ } }
const draftKey = (projectId, conversationId) => `${projectId}/${conversationId || 'new'}`

/** 一格里没发出去的话和附件；什么都没有给 null */
export function draftOf(chat) {
  const unsent = chat?.unsentText?.() || ''
  // 附件标签另外带，不当成字
  const text = unsent && unsent === chat.composerText() ? chat.typedText() : unsent
  const files = chat?.draftFiles?.() || []
  return text || files.length ? { text, files } : null
}

/** 放回输入框。框里已经有字、对话只读或已经换了一条时不放，给 false */
export function putDraftBack(chat, conversationId, draft) {
  if (!chat || (chat.currentConversationId || null) !== (conversationId || null) || chat.unsentText()) return false
  if (draft.text && !chat.keepUnsent(draft.text)) return false
  draft.files.forEach(file => chat.addFile(file))
  return true
}

export const matterHandoverMethods = {
  /** AI 正在动文件：换走以后它改不了，先问。并排的别的案件、切走或收起后还在改的都算。没有就直接走 */
  confirmLeaveWhileEditing() {
    if (!this.isFirmMode) return true
    const chats = [this.$refs.chatInterface, ...this.firmPanes.map(pane => this.firmPaneChat(pane))]
    const running = [...chats.filter(chat => chat?.menuState?.().aiRunning).map(chat => chat.currentConversationId), ...followedRuns()]
    // 别的案件的改动记在它自己那一份上（matterScope.js）
    const touched = [this, ...(this._matterScopes?.values() || [])].map(scope => scope._agentTouched)
    const editing = running.some(id => touched.some(ids => ids?.has(id)))
    if (!editing) return true
    return new Promise(resolve => uni.showModal({
      title: this.$t('workbench.firm.leaveEditingTitle'),
      content: this.$t('workbench.firm.leaveEditingText'),
      confirmText: this.$t('workbench.firm.leaveEditingGo'),
      cancelText: this.$t('workbench.firm.leaveEditingStay'),
      success: res => resolve(!!res.confirm),
      fail: () => resolve(false),
    }))
  },

  /** 刚按了发送、还没送到的先等一等：现在走，请求会断，发过的话还会再回到输入框里。没有就给 null */
  waitForSends(limitMs = 3000) {
    if (!this.isFirmMode) return null
    const chats = [this.$refs.chatInterface, ...this.firmPanes.map(pane => this.firmPaneChat(pane))] // 别的案件的格也算
    const sending = chats.map(chat => chat?.sendSettled?.()).filter(Boolean)
    return sending.length ? Promise.race([Promise.all(sending), new Promise(resolve => setTimeout(resolve, limitMs))]) : null
  },

  /** 离开前记下来。返回一个「没走成就还原」的函数 */
  saveHandover() {
    const before = read()
    const next = { owner: before.owner, panes: [], drafts: { ...before.drafts }, mainTabs: [] }
    if (this.isFirmMode && this.projectId != null) {
      const main = this.$refs.chatInterface
      const words = this.isScratchWorkspace || this.carryDraftToMatter ? null : draftOf(main) // 这两种另有一条路带走
      if (words) next.drafts[draftKey(this.projectId, main.currentConversationId)] = words
      for (const pane of this.firmPanes) {
        const draft = draftOf(this.firmPaneChat(pane)) || pane.draft || null
        const { title, sourceChannel } = this.firmPaneInfo(pane)
        const matter = pane.matter || {
          id: String(this.projectId), title: title || '', sourceChannel: sourceChannel || null,
          name: this.isScratchWorkspace ? this.$t('workbench.chatMode.scratchTitle') : this.isLooseWorkspace ? this.$t('workbench.looseFiles') : this.project?.name || '',
        }
        // 正要换到这一格的案件去：它会放到中间，不再并排
        if (pane === this._paneToMain) {
          if (draft) next.drafts[draftKey(matter.id, pane.conversationId)] = draft
          next.mainTabs = pane.tabs
        } else if (pane.conversationId || draft || pane.tabs.length) next.panes.push({ conversationId: pane.conversationId, matter, draft, tabs: pane.tabs })
      }
    }
    write(next)
    return () => write(before)
  },

  /** 新页面打开时接上并排的几格。mainId 是马上要放到中间的那条 */
  restoreFirmPanes(mainId) {
    if (!this.isFirmMode || this.projectId == null) return
    const kept = read()
    if (kept.mainTabs.length) {
      this.noteFirmTab()
      this.keepFirmTabs([...new Set([...this.firmTabs, ...kept.mainTabs])])
    }
    for (const { conversationId, matter, draft, tabs } of kept.panes) {
      if (conversationId && conversationId === mainId) {
        if (draft) kept.drafts[draftKey(matter.id, conversationId)] = draft
        continue
      }
      const at = this.firmPanes.length
      this.addFirmPane(conversationId, String(matter.id) === String(this.projectId) ? null : matter, at, draft)
      if (this.firmPanes[at]) this.firmPanes[at].tabs = (tabs || []).filter(id => id !== String(mainId || '')) // 要放到中间的那条不在两处都留
    }
    this.firmFrontKey = null // 先从中间那条看起
    write({ ...kept, panes: [], mainTabs: [] })
  },

  /** 主对话打开后，把上次没发出去的放回去 */
  async restoreMainDraft(conversationId = null) {
    if (!this.isFirmMode) return
    const projectId = this.projectId
    const key = draftKey(projectId, conversationId)
    if (!read().drafts[key]) return
    // 新对话没有「打开」这一步，等对话框挂上；打开着的要等它渲染完，输入框才是那一条的
    for (let i = 0; i < 100 && !this._chatLeft && !this.$refs.chatInterface?.keepUnsent; i++) await new Promise(resolve => setTimeout(resolve, 100))
    await this.$nextTick()
    await this.$nextTick()
    const kept = read()
    if (this._chatLeft || !kept.drafts[key] || !putDraftBack(this.$refs.chatInterface, conversationId, kept.drafts[key])) return
    delete kept.drafts[key]
    write(kept)
  },
}
