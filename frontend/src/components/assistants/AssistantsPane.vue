<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 左栏「助理」（dev-board#2588）：列出助理，点一个在工作区打开它的标签；底部新建。 -->
<template>
  <div class="ast-pane">
    <AwdLoadingBlock v-if="!state.loaded && !state.error" :rows="3" />
    <div v-else-if="!state.loaded" class="ast-pane-error"><AwdInlineError :error="state.error" @action="host.refresh()" /></div>
    <template v-else>
      <AwdEmptyState v-if="!state.items.length" :title="$t('assistants.empty')" />
      <ul v-else class="ast-list">
        <li v-for="item in state.items" :key="item.id">
          <component :is="'button'" type="button" class="ast-row" :class="{ 'is-active': isActive(item) }" :aria-current="isActive(item) ? 'page' : null" @click="host.open(item.id)">
            <AssistantAvatar :avatar="item.avatar" :name="item.name" />
            <span class="ast-name"><span dir="auto">{{ item.name }}</span></span>
            <span v-if="item.runningCount > 0" class="ast-busy" role="img" :title="$t('assistants.busy')" :aria-label="$t('assistants.busy')"></span>
            <span v-if="item.pendingCount > 0" class="ast-count" :aria-label="$t('assistants.pendingBadge', { count: item.pendingCount }, item.pendingCount)">{{ item.pendingCount > 99 ? '99+' : item.pendingCount }}</span>
          </component>
        </li>
      </ul>
      <component :is="'button'" type="button" class="ast-row ast-new" @click="creating = true">
        <span class="ast-plus" aria-hidden="true"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.75" stroke-linecap="round"><path d="M12 5v14M5 12h14" /></svg></span>
        <span class="ast-name">{{ $t('assistants.create') }}</span>
      </component>
    </template>
    <AssistantCreateDialog v-if="creating" :names="state.items.map(item => item.name)" @close="creating = false" />
  </div>
</template>

<script>
import AwdEmptyState from '@/components/AwdEmptyState.vue'
import AwdLoadingBlock from '@/components/AwdLoadingBlock.vue'
import AwdInlineError from '@/components/AwdInlineError.vue'
import AssistantAvatar from './AssistantAvatar.vue'
import AssistantCreateDialog from './AssistantCreateDialog.vue'

export default {
  name: 'AssistantsPane',
  components: { AwdEmptyState, AwdLoadingBlock, AwdInlineError, AssistantAvatar, AssistantCreateDialog },
  inject: { host: { from: 'assistantHost' } },
  props: {
    state: { type: Object, required: true },
    activeId: { type: [String, Number], default: null },
  },
  data: () => ({ creating: false }),
  methods: {
    isActive(item) { return this.activeId != null && String(item.id) === String(this.activeId) },
  },
}
</script>

<style scoped>
.ast-pane { display: flex; flex-direction: column; height: 100%; padding: 4px 6px; box-sizing: border-box; overflow-y: auto; }
.ast-pane-error { padding: 8px 4px; }
.ast-list { list-style: none; margin: 0; padding: 0; }
.ast-row { display: flex; align-items: center; gap: 10px; width: 100%; min-height: 38px; margin: 0; padding: 5px 8px; border: 0; border-radius: var(--awd-radius-md); background: transparent; color: var(--awd-text); font: inherit; font-size: var(--awd-font-size-body); line-height: 1.5; text-align: start; cursor: pointer; transition: background-color var(--awd-motion-fast) ease; }
.ast-row::after { border: 0; }
.ast-row:hover { background: var(--awd-surface-2); }
.ast-row.is-active { background: var(--awd-accent-wash); color: var(--awd-accent-text); font-weight: 600; }
.ast-row:focus-visible { outline: var(--awd-focus-width) solid var(--awd-accent-text); outline-offset: -2px; }
.ast-name { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.ast-busy { flex: none; width: 6px; height: 6px; border-radius: 50%; background: var(--awd-accent); animation: ast-breathe 2.4s ease-in-out infinite; }
@keyframes ast-breathe { 0%, 100% { opacity: 1; } 50% { opacity: .3; } }
@media (prefers-reduced-motion: reduce) { .ast-busy { animation: none; } }
.ast-count { flex: none; min-width: 18px; padding: 0 5px; box-sizing: border-box; border-radius: 9px; background: var(--awd-accent); color: var(--awd-text-on-accent); font-size: 11px; font-weight: 600; line-height: 18px; text-align: center; font-variant-numeric: tabular-nums; }
.ast-new { color: var(--awd-text-2); }
.ast-plus { display: grid; place-items: center; width: 24px; height: 24px; flex: none; }
.ast-plus svg { width: 16px; height: 16px; }
</style>
