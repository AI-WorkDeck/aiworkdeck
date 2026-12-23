// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 客户问答助手标签（dev-board#1896）：本案卷的搭建、测试、发布与客户转来的待办。每个工作台（= 一个案卷）一个。

import { HAS_CASE_LIBRARY } from '../../config/brand.js'

export const CLIENT_AGENT_TAB_ID = 'client-agent'

// The assistant is published to the official case library; the intl one (its case library host) does not exist yet,
// so intl users can build but never publish. Re-enable when its case library host exists (#1991 gap list, 0.94.1).
export function clientAgentBuilderAvailable(site) {
  return HAS_CASE_LIBRARY && site !== 'intl'
}

export const clientAgentTabMethods = {
  openClientAgentTab() {
    if (!this.hasNamedProject || !clientAgentBuilderAvailable(this.licenseSite)) return
    for (const pane of ['left', 'right']) {
      const existing = this[pane === 'left' ? 'leftFiles' : 'rightFiles'].find(tab => tab.tabType === 'client-agent')
      if (!existing) continue
      this[pane === 'left' ? 'activeFileIdLeft' : 'activeFileIdRight'] = existing.id
      this.focusedPane = pane
      if (pane === 'right' && !this.splitMode) this.splitMode = true
      this.$nextTick(() => this.triggerWorkbenchResize())
      return
    }
    const pane = this.splitMode && this.focusedPane === 'right' ? 'right' : 'left'
    this[pane === 'left' ? 'leftFiles' : 'rightFiles'].push({ id: CLIENT_AGENT_TAB_ID, tabType: 'client-agent', name: this.$t('clientAgent.tabName') })
    this[pane === 'left' ? 'activeFileIdLeft' : 'activeFileIdRight'] = CLIENT_AGENT_TAB_ID
    this.focusedPane = pane
    this.$nextTick(() => this.triggerWorkbenchResize())
  },
}
