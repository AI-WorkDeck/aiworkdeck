// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 逐份核查表的整宽标签（dev-board#2460，owner 定）：AI 面板里那张表的「在标签页中打开」落在中间区主窗格，
// 不强开分屏；同一张表已开着就切过去。标签里存一份表的拷贝，重开应用也能还原（tabSnapshot 'file-check'）。
import { fileCheckTabId } from '../../utils/fileCheck.js'

export const fileCheckTabMethods = {
  openFileCheckTab(table, matter = null) {
    if (!table || !Array.isArray(table.hits)) return
    const scope = matter && matter.id != null ? { id: matter.id, name: matter.name || '' } : null
    const id = scope ? `${fileCheckTabId(table)}:${scope.id}` : fileCheckTabId(table)
    for (const pane of ['left', 'right']) {
      const existing = this[pane === 'left' ? 'leftFiles' : 'rightFiles'].find(tab => tab.id === id)
      if (!existing) continue
      this.focusedPane = pane
      this[pane === 'left' ? 'activeFileIdLeft' : 'activeFileIdRight'] = id
      this.$nextTick(() => this.triggerWorkbenchResize())
      return
    }
    const tab = {
      id,
      tabType: 'file-check',
      name: this.$t('chat.fileCheckTabName'),
      fileCheck: JSON.parse(JSON.stringify(table)),
      ...(scope ? { matter: scope, workspaceProjectId: String(scope.id), matterName: scope.name } : {}),
    }
    const targetPane = scope && typeof this.filePane === 'function' ? this.filePane(tab) : 'left'
    if (targetPane === 'right' && !this.splitMode) this.splitMode = true
    this.focusedPane = targetPane
    this[targetPane === 'right' ? 'rightFiles' : 'leftFiles'].push(tab)
    this[targetPane === 'right' ? 'activeFileIdRight' : 'activeFileIdLeft'] = id
    if (this.isChatMode) this.chatCanvasOpen = true
    this.$nextTick(() => this.triggerWorkbenchResize())
  },
}
