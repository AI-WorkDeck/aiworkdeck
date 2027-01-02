// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 点开一条已有对话到它真正换上来之间的那一段。
// 标题和列表立刻指向新的那条，对话框却要等历史取回才换。这段时间对话框不发送（用户等打开后自己按）；
// 软件替用户发的话（插件、面板、首页）认准点下那一刻的对话，中途换了别的就不发，把话留在输入框里。
// 照 headerFold.js 的写法展开进 data / methods，`this` 是 project-overview 页面。

/** 历史一直不回来：到这个时间按没打开处理 */
const OPENING_LIMIT_MS = 30000

export function withinOpeningLimit(request, limitMs = OPENING_LIMIT_MS) {
  let timer
  const limit = new Promise((_, reject) => { timer = setTimeout(() => reject(new Error('history timed out')), limitMs) })
  return Promise.race([request, limit]).finally(() => clearTimeout(timer))
}

export const chatOpeningData = () => ({ chatOpening: false })

export const chatOpeningMethods = {
  beginChatOpening(id) {
    this.cancelChatOpening()
    // 作废时把请求也断开：同一地址的请求还挂着时，浏览器会让重试的那次排在它后面
    const opening = { id, request: new AbortController() }
    opening.done = new Promise((resolve) => { opening.settle = resolve })
    this._chatOpening = opening
    this.chatOpening = true
    return opening
  },
  endChatOpening(opening, ok) {
    if (this._chatOpening === opening) {
      this._chatOpening = null
      this.chatOpening = false
    }
    opening.request.abort()
    opening.settle(ok)
  },
  /** 用户改了主意（点了别的对话、新对话，或离开）：在途的那次不再作数，等它的也都落空 */
  cancelChatOpening() {
    const opening = this._chatOpening
    this._chatOpening = null
    this.chatOpening = false
    this._chatTurn = (this._chatTurn || 0) + 1
    opening?.request.abort()
    opening?.settle(false)
  },
  /** 页面要走了：在途的打开作废，也不再开新的，不再弹提示 */
  leaveChat() {
    this._chatLeft = true
    this.cancelChatOpening()
  },
  /** 没走成，还留在这一页 */
  stayInChat() {
    this._chatLeft = false
    this.showOpenConversation()
  },
  /** 标题、列表、能不能写，都按对话框里真正开着的那条来 */
  showOpenConversation() {
    const id = this.$refs.chatInterface?.currentConversationId || null
    this.currentConversationId = id
    this.pluginReadOnlySource = (id && (this.chatHistoryList || []).find((c) => c.conversationId === id)?.sourceChannel) || null
  },
  withinOpeningLimit(request) { return withinOpeningLimit(request, this._chatOpeningLimit) },
  /** 对话框还没挂上就先等它，最多 10 秒 */
  async chatForOpening(opening) {
    for (let i = 0; i < 100 && this._chatOpening === opening; i++) {
      const chat = this.$refs.chatInterface
      if (typeof chat?.loadMessages === 'function') return chat
      await new Promise((resolve) => setTimeout(resolve, 100))
    }
    return null
  },
  /** 点下那一刻要发给哪条对话：此刻开着的，或正在打开的那条 */
  chatTicket() {
    return { turn: this._chatTurn || 0, opening: this._chatOpening || null }
  },
  /** 等那条打开；没打开、中途换了别的、页面走了，都给 false */
  async chatTicketReady(ticket) {
    if (ticket.opening && !(await ticket.opening.done)) return false
    await this.$nextTick() // 对话框要到下一次渲染才知道已经打开
    return !this._chatLeft && !this._chatOpening && (this._chatTurn || 0) === ticket.turn
  },
  keepUnsentPrompt(prompt) {
    if (this._chatLeft) return
    const kept = this.$refs.chatInterface?.keepUnsent?.(prompt)
    const title = kept ? this.$t('chat.sendFailedDraftKept')
      : this.pluginReadOnlySource ? this.$t('chat.pluginReadOnlyNotice', { source: this.convSourceLabel({ sourceChannel: this.pluginReadOnlySource }) }) : ''
    if (title) uni.showToast({ title, icon: 'none' })
  },
  /**
   * 软件替用户发一句话，返回收下它的对话编号，没发成给 null。
   * 同一句连点只发一次；stillWanted 给 false 时不发也不留。
   */
  sendToChat(prompt, options = {}, stillWanted = () => true) {
    const key = JSON.stringify([prompt, options.fileId ?? null])
    if (this._chatSending) {
      if (this._chatSending.key === key) return this._chatSending.result
      uni.showToast({ title: this.$t('chat.busyToast'), icon: 'none' })
      return Promise.resolve(null)
    }
    const sending = { key }
    this._chatSending = sending
    const ticket = this.chatTicket()
    const tab = this.currentActiveTab
    const at = { tab: tab ? { ...tab } : null, pane: this.focusedPane, ...options }
    sending.result = (async () => {
      try {
        const chat = await this.resolveChatInterface()
        if (!chat || !stillWanted()) return null
        const ready = await this.chatTicketReady(ticket)
        if (!stillWanted()) return null
        if (!ready) {
          this.keepUnsentPrompt(prompt)
          return null
        }
        return await chat.sendExternalPrompt(prompt, at)
      } finally {
        this._chatSending = null
      }
    })()
    return sending.result
  },
}
