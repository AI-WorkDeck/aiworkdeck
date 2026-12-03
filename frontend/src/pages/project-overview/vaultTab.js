// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 团队 vault 标签（dev-board#1895）：全局单例，常量 id 'vault'，在聚焦栏打开（未分屏即左栏）。
// 零依赖方法组，node --test 可用假 this 直接跑。target = { path } 时让工作区打开那篇笔记。

export const VAULT_TAB_ID = 'vault'
export const VAULT_TAB_TYPE = 'vault'

export const vaultTabMethods = {
  /** VaultWorkspace 内的编辑器实例（null = 卸载）。登记后由 flushDirtyEditors 在离开/退出前落盘。 */
  registerVaultEditor(inst) {
    const refs = this._plainTextRefs || (this._plainTextRefs = {})
    if (inst) refs.vault = inst
    else delete refs.vault
  },
  openVaultTab(target) {
    const navigation = target && target.path
      ? { path: target.path, token: (this._vaultNavigationToken = (this._vaultNavigationToken || 0) + 1) }
      : null
    for (const pane of ['left', 'right']) {
      const existing = this[pane === 'left' ? 'leftFiles' : 'rightFiles'].find((tab) => tab.tabType === VAULT_TAB_TYPE)
      if (!existing) continue
      if (navigation) existing.vaultTarget = navigation
      this[pane === 'left' ? 'activeFileIdLeft' : 'activeFileIdRight'] = existing.id
      this.focusedPane = pane
      if (pane === 'right' && !this.splitMode) this.splitMode = true
      this.$nextTick(() => this.triggerWorkbenchResize())
      return
    }
    const pane = this.splitMode && this.focusedPane === 'right' ? 'right' : 'left'
    this[pane === 'left' ? 'leftFiles' : 'rightFiles'].push({
      id: VAULT_TAB_ID,
      tabType: VAULT_TAB_TYPE,
      name: this.$t('vault.tabName'),
      ...(navigation ? { vaultTarget: navigation } : {}),
    })
    this[pane === 'left' ? 'activeFileIdLeft' : 'activeFileIdRight'] = VAULT_TAB_ID
    this.focusedPane = pane
    this.$nextTick(() => this.triggerWorkbenchResize())
  },
}
