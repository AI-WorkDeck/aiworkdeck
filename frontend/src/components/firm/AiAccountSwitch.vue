<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 正在用的 AI 账户，点开就能换。左栏底部和输入框旁（compact）共用，状态也是同一份（utils/ownAiSwitch.js）。
     一个账户都没接时，左栏底部是「接入自己的 AI」，输入框旁不显示。 -->
<template>
  <component
    :is="'button'" v-if="visible" ref="button" type="button" class="ai-account" :class="{ compact, broken: view.connected && view.broken }"
    :title="view.connected ? $t('workbench.firm.switchAi') : null" :aria-haspopup="view.connected ? 'menu' : null" :aria-expanded="view.connected ? String(open) : null"
    :aria-label="view.connected ? $t('workbench.firm.switchAi') + ' · ' + label : null" @click="onClick"
  >
    <slot /><span class="ai-account-name">{{ label }}</span>
  </component>
  <Teleport to="body"><TabContextMenu ref="menu" @select="onSelect" @close="open = false" /></Teleport>
</template>

<script>
import { reactive } from 'vue'
import { host } from '@/services/host.js'
import { getOwnAiAccount, setOwnAiActive } from '@/services/api.js'
import { createOwnAiSwitch, describeOwnAi, rowNeeds } from '@/utils/ownAiSwitch.js'
import { backendReasonToErrorKey, ownAiProviderDisplayName } from '@/utils/ownAiAccounts.js'
import TabContextMenu from '@/components/TabContextMenu.vue'

const accounts = createOwnAiSwitch({ bridge: () => host.ownAi, getAccount: getOwnAiAccount, setActive: setOwnAiActive, wrap: reactive })

export default {
  name: 'AiAccountSwitch',
  components: { TabContextMenu },
  props: { compact: { type: Boolean, default: false } },
  // 去设置里的 AI 一页；带服务商时直接落到那一家
  // shown：这里能不能换账户（网页版、非管理员不能），取到了才报
  emits: ['settings', 'shown'],
  data: () => ({ open: false, state: accounts.state }),
  computed: {
    view() { return describeOwnAi(this.state) },
    visible() { return this.view.shown && (this.view.connected || !this.compact) },
    label() {
      if (!this.view.connected) return this.$t('workbench.firm.connectAi')
      if (this.view.current) return this.nameOf(this.view.current)
      return this.$t(this.view.broken ? 'workbench.firm.pickAi' : 'workbench.firm.aiAccount')
    },
  },
  watch: {
    state: { deep: true, immediate: true, handler(state) { if (state.loaded) this.$emit('shown', this.view.shown) } },
  },
  created() {
    accounts.use()
    uni.$on('awd:ai-config-changed', accounts.refresh)
    uni.$on('awd:own-ai-accounts-changed', accounts.refresh)
  },
  beforeUnmount() {
    accounts.release()
    uni.$off('awd:ai-config-changed', accounts.refresh)
    uni.$off('awd:own-ai-accounts-changed', accounts.refresh)
  },
  methods: {
    nameOf(row) { return row.isOfficial ? this.$t('admin.ownAi.officialName') : ownAiProviderDisplayName(row.provider, this.$t) },
    // 选着它，可这台电脑上已经没有它的钥匙
    lost(row) { return this.state.local && !row.isOfficial && !row.saved },
    onClick() {
      if (!this.view.connected) return this.$emit('settings', '')
      this.open = true
      this.$refs.menu.open({
        anchor: this.$refs.button.$el || this.$refs.button,
        label: this.$t('workbench.firm.switchAi'),
        actions: [
          ...this.view.rows.map(row => ({
            key: row.id, label: this.nameOf(row), checked: row.active, disabled: !row.active && rowNeeds(row, this.state.ready) === 'wait',
            note: row.problem || this.lost(row) ? this.$t('workbench.firm.aiNeedsKey') : '',
          })),
          { key: 'manage', label: this.$t('workbench.firm.manageAi'), divided: true },
        ],
      })
    },
    async onSelect(key) {
      if (key === 'manage') return this.$emit('settings', '')
      const row = this.view.rows.find(item => item.id === key)
      if (!row) return
      if (rowNeeds(row, true) === 'fix' || this.lost(row)) return this.$emit('settings', row.provider)
      if (row.active) return
      try {
        if (!await accounts.pick(row.provider)) return
        uni.$emit('awd:ai-config-changed')
        uni.showToast({ title: this.$t('workbench.firm.aiSwitched', { name: this.nameOf(row) }), icon: 'none' })
      } catch (error) {
        uni.showToast({ title: this.$t(backendReasonToErrorKey(error && error.reason)), icon: 'none' })
      }
    },
  },
}
</script>

<style scoped>
.ai-account { flex: 1; min-width: 0; display: flex; align-items: center; gap: 8px; height: 30px; margin: 0; padding: 0 8px; border: 0; border-radius: var(--awd-radius-md); background: transparent; color: var(--awd-text-2); font: inherit; font-size: var(--awd-panel-fs); line-height: 1.4; text-align: start; cursor: pointer; transition: background-color var(--awd-motion-fast) ease; }
.ai-account::after { border: 0; }
.ai-account:hover, .ai-account[aria-expanded='true'] { background: var(--awd-surface-2); color: var(--awd-text); }
.ai-account:focus-visible { outline: var(--awd-focus-width) solid var(--awd-accent-text); outline-offset: 1px; }
.ai-account.broken { color: var(--awd-danger-text); }
.ai-account-name { min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.ai-account.compact { flex: 0 1 auto; max-width: 140px; height: 28px; }
</style>
