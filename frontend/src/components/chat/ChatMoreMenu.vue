<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!--
  AI 面板右上角「⋯」菜单（dev-board#2460 方案 B）：工作方式、模型、编辑规则、高级设置
  原来摆在输入框底栏和空会话页上，律师第一眼看到的是工具而不是事情。这里收拢成一处；
  选了非默认工作方式时，输入框旁仍有一枚可摘掉的标签（见 ChatInterface 的 .mode-chip），
  不会悄悄处在「只回答」里。
-->
<template>
  <view class="chat-more-menu awd-float" role="dialog" :aria-label="$t('chat.moreMenuTitle')" @keydown.esc.stop="$emit('close')">
    <template v-if="matterOptions">
    <view class="more-row">
      <text class="more-row-label">{{ $t('chat.moreModePlan') }}</text>
      <AwdSwitch data-more-mode="PLAN" :checked="modeId === 'PLAN'" :disabled="localOnly"
                 :aria-label="$t('chat.moreModePlan')" @change="on => $emit('set-mode', on ? 'PLAN' : 'AGENT')" />
    </view>
    <view class="more-row">
      <text class="more-row-label">{{ $t('chat.moreModeAsk') }}</text>
      <AwdSwitch data-more-mode="ASK" :checked="modeId === 'ASK'" :disabled="localOnly"
                 :aria-label="$t('chat.moreModeAsk')" @change="on => $emit('set-mode', on ? 'ASK' : 'AGENT')" />
    </view>
    <text v-if="localOnly" class="more-note">{{ $t('chat.localModeNotice') }}</text>
    <view class="more-divider"></view>
    </template>
    <view class="model-selector more-model">
      <component :is="'button'" type="button" class="more-item more-model-btn" :aria-expanded="modelOpen ? 'true' : 'false'" @click="modelOpen = !modelOpen">
        <text class="more-row-label">{{ $t('chat.moreModel') }}</text>
        <text class="more-model-name">{{ modelName || $t('chat.modelsLoading') }}</text>
      </component>
      <ModelSelectorDropdown v-if="modelOpen" placement="down"
        :groups="modelGroups" :current-model-id="currentModelId"
        :price-display="priceDisplay" :network-region-basis="networkRegionBasis" :region-limited="regionLimited"
        :empty-state="modelsState" @select="m => { modelOpen = false; $emit('select-model', m) }" @retry="$emit('retry-models')" />
    </view>
    <component :is="'button'" v-if="matterOptions" type="button" class="more-item more-rules" @click="$emit('edit-rules')">{{ $t('chat.moreEditRules') }}</component>
    <template v-if="links.length">
      <view class="more-divider"></view>
      <component :is="'button'" v-for="link in links" :key="link.key" type="button" class="more-item" :data-more-link="link.key" @click="$emit('open-link', link.key)">{{ link.label }}</component>
    </template>
    <view class="more-divider"></view>
    <text class="more-section">{{ $t('chat.composerAdvancedSettings') }}</text>
    <view class="composer-preferences">
      <ChatSuggestionControl v-if="suggestionAvailable" :enabled="suggestionEnabled" @toggle="$emit('toggle-suggestion')" />
      <DecisionAssistControl v-if="!hideDecisionAssist" :enabled="decisionAssistEnabled" :local-only="localOnly" :unavailable="!decisionAssistAvailable" @toggle="$emit('toggle-decision-assist')" />
    </view>
  </view>
</template>

<script>
import AwdSwitch from '../AwdSwitch.vue'
import ModelSelectorDropdown from '../ModelSelectorDropdown.vue'
import ChatSuggestionControl from '../ChatSuggestionControl.vue'
import DecisionAssistControl from '../DecisionAssistControl.vue'

export default {
  name: 'ChatMoreMenu',
  components: { AwdSwitch, ModelSelectorDropdown, ChatSuggestionControl, DecisionAssistControl },
  props: {
    // 工作方式与编辑规则只对案件对话有意义；助理对话里收起（dev-board#2588）
    matterOptions: { type: Boolean, default: true },
    modeId: { type: String, default: 'AGENT' },
    localOnly: { type: Boolean, default: false },
    modelName: { type: String, default: '' },
    modelGroups: { type: Array, default: () => [] },
    currentModelId: { type: String, default: '' },
    priceDisplay: { type: Object, default: null },
    networkRegionBasis: { type: String, default: '' },
    regionLimited: { type: Boolean, default: false },
    modelsState: { type: String, default: 'loading' },
    suggestionAvailable: { type: Boolean, default: false },
    suggestionEnabled: { type: Boolean, default: false },
    decisionAssistEnabled: { type: Boolean, default: false },
    decisionAssistAvailable: { type: Boolean, default: true },
    hideDecisionAssist: { type: Boolean, default: false },
    initialModelOpen: { type: Boolean, default: false },
    // 宿主加进来的去处：[{ key, label }]
    links: { type: Array, default: () => [] },
  },
  emits: ['close', 'open-link', 'set-mode', 'select-model', 'retry-models', 'edit-rules', 'toggle-suggestion', 'toggle-decision-assist'],
  data() {
    return { modelOpen: this.initialModelOpen }
  },
  watch: {
    initialModelOpen(v) {
      if (v) this.modelOpen = true
    },
  },
}
</script>

<style scoped>
.chat-more-menu {
  position: absolute;
  top: calc(100% + 4px);
  inset-inline-end: 0;
  z-index: 60;
  width: min(288px, calc(100cqw - 24px));
  max-height: min(70vh, 560px);
  overflow-y: auto;
  padding: 6px;
  box-sizing: border-box;
  background: var(--awd-surface-elevated, var(--awd-surface));
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-dialog);
  box-shadow: var(--awd-shadow-lg);
  font-size: var(--awd-panel-fs);
  color: var(--awd-text);
  text-align: start;
}
.more-row { display: flex; align-items: center; gap: 10px; padding: 4px 6px; }
.more-row-label { flex: 1; min-width: 0; color: var(--awd-text); }
.more-model-btn .more-row-label { flex: 0 0 auto; }
.more-note { display: block; padding: 2px 6px 4px; color: var(--awd-text-2); font-size: var(--awd-panel-fs-meta); }
.more-divider { height: 1px; margin: 6px 2px; background: var(--awd-border-subtle); }
.more-section { display: block; padding: 2px 6px; color: var(--awd-text-3); font-size: var(--awd-panel-fs-meta); }
.more-item {
  display: flex; align-items: center; gap: 8px; width: 100%;
  min-height: var(--awd-panel-row-h, 28px); padding: 4px 6px; margin: 0;
  font: inherit; color: var(--awd-text); text-align: start;
  background: transparent; border: 0; border-radius: var(--awd-radius-sm); cursor: pointer;
}
.more-item::after { border: 0; }
.more-item:hover { background: var(--awd-accent-wash); }
.more-item:focus-visible { outline: var(--awd-focus-width, 2px) solid var(--awd-accent-text); outline-offset: -2px; }
.more-model { position: relative; }
.more-model-name { flex: 1; min-width: 0; text-align: end; color: var(--awd-text-2); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.more-model-name::after { content: ' ›'; }
.more-model-btn[aria-expanded='true'] .more-model-name::after { content: ' ⌄'; }
.more-model :deep(.model-dropdown) { position: static; width: auto; max-height: 320px; margin-top: 4px; box-shadow: none; }
.composer-preferences { padding: 0 2px; }
.composer-preferences > :deep(:not(:first-child)) { border-top: 1px solid var(--awd-border-subtle); }
</style>
