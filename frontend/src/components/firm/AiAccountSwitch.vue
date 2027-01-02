<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 正在用的 AI 账户，点开就能换。左栏底部和输入框旁（compact）共用，状态也是同一份（utils/ownAiSwitch.js）。
     一个账户都没接时，左栏底部是「接入自己的 AI」，输入框旁不显示。 -->
<template>
  <component
    :is="'button'" v-if="visible" ref="button" type="button" class="ai-account"
    :class="{ compact, 'is-own': view.connected && view.isOwn && !view.broken, 'is-official': view.connected && view.isOfficial && !view.broken, broken: view.connected && view.broken }"
    :title="buttonTitle" :aria-haspopup="view.connected ? 'menu' : null" :aria-expanded="view.connected ? String(open) : null"
    :aria-label="view.connected ? [$t('workbench.firm.switchAi'), ariaAccountLabel, ...usageLines].join(' · ') : null" @click="onClick"
  >
    <slot />
    <span v-if="compact && view.connected" class="ai-account-dot" aria-hidden="true"></span>
    <span class="ai-account-name">{{ label }}</span>
    <span v-if="usage" class="ai-account-usage" :title="usageLines.join('\n')">
      <span v-if="!(usage.near && usage.left)" class="ai-account-meter"><span :style="{ width: usage.used + '%' }"></span></span>
      <span>{{ usage.percent }}</span><span v-if="usage.near && usage.left">{{ usage.left }}</span>
    </span>
  </component>
  <Teleport to="body"><TabContextMenu ref="menu" @select="onSelect" @close="open = false" /></Teleport>
</template>

<script>
import { reactive } from 'vue'
import { host } from '@/services/host.js'
import { getOwnAiAccount, setOwnAiActive } from '@/services/api.js'
import { createOwnAiSwitch, describeOwnAi, rowNeeds } from '@/utils/ownAiSwitch.js'
import { backendReasonToErrorKey, ownAiProviderDisplayName } from '@/utils/ownAiAccounts.js'
import { createPlanUsage, describePlanUsage, USAGE_PLAN } from '@/utils/planUsage.js'
import TabContextMenu from '@/components/TabContextMenu.vue'

const accounts = createOwnAiSwitch({ bridge: () => host.ownAi, getAccount: getOwnAiAccount, setActive: setOwnAiActive, wrap: reactive })
// 老一点的桌面端没有这个方法：读不到，就什么都不显示
const planUsage = createPlanUsage({ ask: () => host.ownAi.planUsage(), wrap: reactive })

export default {
  name: 'AiAccountSwitch',
  components: { TabContextMenu },
  props: {
    compact: { type: Boolean, default: false },
    // 预留给按对话切换自有 AI 账户（dev-board / 事项 735）：传入时按当前对话解析/切换，未传走全局账户
    conversationId: { type: String, default: null },
    selectedProvider: { type: String, default: null },
    selectedProblem: { type: String, default: '' },
    onPick: { type: Function, default: null },
  },
  // 去设置里的 AI 一页；带服务商时直接落到那一家
  // shown：这里能不能换账户（网页版、非管理员不能），取到了才报
  // select：按对话选择账户时向外通告（不阻塞全局默认切换）
  emits: ['settings', 'shown', 'select'],
  data: () => ({ open: false, state: accounts.state, reading: planUsage.state, now: Date.now() }),
  computed: {
    view() {
      return describeOwnAi(this.state, {
        override: this.selectedProvider || undefined,
        overrideProblem: this.selectedProblem || '',
      })
    },
    visible() { return this.view.shown && (this.view.connected || !this.compact) },
    label() {
      if (!this.view.connected) return this.$t('workbench.firm.connectAi')
      if (this.view.current) {
        const name = this.nameOf(this.view.current)
        if (this.compact && !this.view.current.isOfficial) {
          return this.$t('workbench.firm.myAiLabel', { name })
        }
        return name
      }
      return this.$t(this.view.broken ? 'workbench.firm.pickAi' : 'workbench.firm.aiAccount')
    },
    ariaAccountLabel() {
      if (!this.view.current) return this.label
      const name = this.nameOf(this.view.current)
      return this.view.current.isOfficial ? name : this.$t('workbench.firm.myAiLabel', { name })
    },
    buttonTitle() {
      if (!this.view.connected) return null
      return [this.$t('workbench.firm.switchAi'), this.ariaAccountLabel].join(' · ')
    },
    onPlan() { return !this.compact && this.view.shown && !this.view.broken && this.view.current?.provider === USAGE_PLAN },
    usage() { return this.onPlan ? describePlanUsage(this.reading.windows, { now: this.now, locale: this.$i18n.locale }) : null },
    usageLines() {
      return (this.usage?.rows || []).map(row => [
        row.name ? this.$t('workbench.firm.planUsedIn', { window: row.name, percent: row.percent }) : this.$t('workbench.firm.planUsed', { percent: row.percent }),
        row.left && this.$t('workbench.firm.planBack', { time: row.left }),
      ].filter(Boolean).join(' · '))
    },
  },
  watch: {
    onPlan() { this.readUsage() },
    state: { deep: true, immediate: true, handler(state) { if (state.loaded) this.$emit('shown', this.view.shown) } },
  },
  created() {
    accounts.use()
    if (!this.compact) { this.readUsage(); this._usageTimer = setInterval(this.readUsage, 60_000) }
    uni.$on('awd:ai-config-changed', accounts.refresh)
    uni.$on('awd:own-ai-accounts-changed', accounts.refresh)
  },
  beforeUnmount() {
    accounts.release()
    clearInterval(this._usageTimer)
    uni.$off('awd:ai-config-changed', accounts.refresh)
    uni.$off('awd:own-ai-accounts-changed', accounts.refresh)
  },
  methods: {
    readUsage() { if (!this.compact) { this.now = Date.now(); planUsage.tick(this.onPlan) } },
    nameOf(row) { return row.isOfficial ? this.$t('admin.ownAi.officialName') : ownAiProviderDisplayName(row.provider, this.$t) },
    // 选着它，可这台电脑上已经没有它的钥匙或已退出套餐
    lost(row) { return this.state.local && !row.isOfficial && !row.saved },
    rowNote(row) {
      if (row.isOfficial) return ''
      if (row.problem || this.lost(row)) {
        return this.$t(row.isPlan ? 'workbench.firm.aiNeedsSignIn' : 'workbench.firm.aiNeedsKey')
      }
      if (row.isPlan && row.email) return row.email
      return this.$t('workbench.firm.myAiTag')
    },
    onClick() {
      if (!this.view.connected) return this.$emit('settings', '')
      this.open = true
      const ownStart = this.view.rows.findIndex(row => !row.isOfficial)
      this.$refs.menu.open({
        anchor: this.$refs.button.$el || this.$refs.button,
        label: this.$t('workbench.firm.switchAi'),
        actions: [
          ...this.view.rows.map((row, idx) => ({
            key: row.id,
            label: this.nameOf(row),
            checked: row.active,
            divided: idx === ownStart && ownStart > 0,
            disabled: !row.active && rowNeeds(row, this.state.ready) === 'wait',
            note: this.rowNote(row),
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
        if (typeof this.onPick === 'function') {
          const picked = await this.onPick({ provider: row.provider, conversationId: this.conversationId, row })
          if (picked === false) return
          this.$emit('select', { provider: row.provider, conversationId: this.conversationId })
          uni.showToast({ title: this.$t('workbench.firm.aiSwitched', { name: this.nameOf(row) }), icon: 'none' })
          return
        }
        if (!await accounts.pick(row.provider)) return
        this.$emit('select', { provider: row.provider, conversationId: this.conversationId })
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
.ai-account { flex: 1; min-width: 0; display: flex; align-items: center; gap: 8px; height: 30px; margin: 0; padding: 0 8px; border: 0; border-radius: var(--awd-radius-md); background: transparent; color: var(--awd-text-2); font: inherit; font-size: var(--awd-panel-fs); line-height: 1.4; text-align: start; cursor: pointer; transition: background-color var(--awd-motion-fast) ease, color var(--awd-motion-fast) ease; }
.ai-account::after { border: 0; }
.ai-account:hover, .ai-account[aria-expanded='true'] { background: var(--awd-surface-2); color: var(--awd-text); }
.ai-account:focus-visible { outline: var(--awd-focus-width) solid var(--awd-accent-text); outline-offset: 1px; }
.ai-account-dot { flex: none; width: 6px; height: 6px; border-radius: 50%; background: var(--awd-text-3); }
.ai-account.is-official.compact { background: var(--awd-surface-2); color: var(--awd-text-2); }
.ai-account.is-official.compact .ai-account-dot { background: var(--awd-text-3); }
.ai-account.is-own.compact { background: var(--awd-accent-soft); color: var(--awd-accent-text); }
.ai-account.is-own.compact:hover, .ai-account.is-own.compact[aria-expanded='true'] { background: var(--awd-accent-soft); color: var(--awd-accent-text); filter: brightness(0.97); }
.ai-account.is-own.compact .ai-account-dot { background: var(--awd-accent); }
.ai-account.broken { color: var(--awd-danger-text); }
.ai-account.broken.compact { background: var(--awd-danger-soft); color: var(--awd-danger-text); }
.ai-account.broken.compact .ai-account-dot { background: var(--awd-danger); }
.ai-account-name { min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.ai-account-usage { flex: none; display: flex; align-items: center; gap: 6px; margin-inline-start: auto; color: var(--awd-text-3); font-size: var(--awd-panel-fs-meta); font-variant-numeric: tabular-nums; white-space: nowrap; }
.ai-account-meter { width: 48px; height: 6px; overflow: hidden; border-radius: 3px; background: var(--awd-border); }
.ai-account-meter > span { display: block; height: 100%; border-radius: 3px; background: var(--awd-text-3); transition: width 300ms ease; }
.ai-account.compact { flex: 0 1 auto; max-width: 172px; height: 28px; gap: 6px; padding: 0 9px; }
@media (prefers-reduced-motion: reduce) { .ai-account-meter > span { transition: none; } }
</style>
