// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 点开一条已有对话到它真正换上来之间的那一段。
// 标题和列表立刻指向新的那条，对话框却要等历史取回才换；这段时间发出去的话必须等到换好，
// 没换成就不发，否则会进原来那条，或另起一条新的。
// 照 headerFold.js 的写法展开进 data / methods，`this` 是 project-overview 页面。

export const chatOpeningData = () => ({ chatOpening: false })

export const chatOpeningMethods = {
  beginChatOpening(id) {
    const opening = { id }
    opening.done = new Promise((resolve) => { opening.settle = resolve })
    this._chatOpening = opening
    this.chatOpening = true
    return opening
  },
  endChatOpening(opening, ok) {
    if (this._chatOpening === opening) this.cancelChatOpening()
    opening.settle(ok)
  },
  /** 用户改了主意（点了新对话）：在途的那次不再作数 */
  cancelChatOpening() {
    this._chatOpening = null
    this.chatOpening = false
  },
  /** 没有正在打开的对话时返回 null（发送照常同步走）；否则等最后点的那条，返回换成了没有 */
  awaitChatOpening() {
    if (!this._chatOpening) return null
    return (async () => {
      let ok = false
      while (this._chatOpening) ok = await this._chatOpening.done
      return ok
    })()
  },
  /** 对话框还没挂上就先等它，最多 10 秒 */
  async chatForOpening(opening) {
    for (let i = 0; i < 100 && this._chatOpening === opening; i++) {
      const chat = this.$refs.chatInterface
      if (typeof chat?.loadMessages === 'function') return chat
      await new Promise((resolve) => setTimeout(resolve, 100))
    }
    return null
  },
}
