<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 「审合同并修订」结果卡（dev-board#2460 方案 B 流程一第 3 步）：改了几处、需要你定（采纳 / 不改）、
     先问客户、导出对外稿。数据由 ChatInterface 从这一轮的汇报与工具记录里取好传进来。 -->
<template>
  <view class="review-result" role="group" :aria-label="$t('chat.reviewResultLabel')">
    <text class="result-summary">{{ summary }}</text>

    <template v-if="decisions.length">
      <text class="result-section">{{ $t('chat.reviewDecisionTitle', { count: pendingCount }) }}</text>
      <view v-for="(d, i) in decisions" :key="i" class="decision" :data-decision="i">
        <text class="decision-clause">{{ d.clause }}</text>
        <text class="decision-line"><text class="decision-key">{{ $t('chat.reviewDecisionNow') }}</text>{{ d.now }}</text>
        <text class="decision-line"><text class="decision-key">{{ $t('chat.reviewDecisionSuggest') }}</text>{{ d.suggest }}</text>
        <text class="decision-reason">{{ d.reason }}</text>
        <view class="decision-actions">
          <text v-if="states[i] === 'adopted'" class="decision-done">✓ {{ $t('chat.reviewAdopted') }}</text>
          <text v-else-if="states[i] === 'kept'" class="decision-done">✓ {{ $t('chat.reviewKept') }}</text>
          <template v-else>
            <component :is="'button'" type="button" class="result-btn is-primary" :disabled="busy" data-adopt @click="$emit('adopt', i)">{{ $t('chat.reviewAdopt') }}</component>
            <component :is="'button'" type="button" class="result-btn" :disabled="busy" data-keep @click="$emit('keep', i)">{{ $t('chat.reviewKeep') }}</component>
          </template>
        </view>
      </view>
      <component v-if="pendingCount" :is="'button'" type="button" class="result-link" data-copy-client @click="$emit('copy')">
        {{ $t('chat.reviewCopyForClient', { count: pendingCount }) }}
      </component>
    </template>

    <view v-if="exported.length" class="result-exported" role="status">
      <text>{{ $t('chat.reviewExportDone', { count: exported.length }) }}</text>
      <component :is="'button'" v-for="f in exported" :key="f.id" type="button" class="result-link" @click="$emit('open-file', f)">{{ f.name }}</component>
    </view>
    <view class="result-footer">
      <component :is="'button'" type="button" class="result-btn" data-export @click="$emit('export')">{{ $t('chat.reviewExport') }}</component>
    </view>
  </view>
</template>

<script>
export default {
  name: 'ReviewResultCard',
  props: {
    summary: { type: String, default: '' },
    decisions: { type: Array, default: () => [] },
    // 与 decisions 同序：'adopted' | 'kept' | undefined
    states: { type: Array, default: () => [] },
    busy: { type: Boolean, default: false },
    exported: { type: Array, default: () => [] },
  },
  emits: ['adopt', 'keep', 'copy', 'export', 'open-file'],
  computed: {
    pendingCount() { return this.decisions.filter((_, i) => !this.states[i]).length },
  },
}
</script>

<style scoped>
.review-result { display: flex; flex-direction: column; gap: 8px; margin-top: 8px; padding: 12px; border: 1px solid var(--awd-border); border-radius: var(--awd-radius-lg); background: var(--awd-surface); font-size: var(--awd-panel-fs); color: var(--awd-text); }
.result-summary { font-weight: 600; line-height: 1.5; }
.result-section { margin-top: 4px; color: var(--awd-text-2); }
.decision { display: flex; flex-direction: column; gap: 2px; padding-top: 8px; border-top: 1px solid var(--awd-border-subtle); }
.decision-clause { font-weight: 600; }
.decision-line { line-height: 1.5; overflow-wrap: anywhere; }
.decision-key { color: var(--awd-text-2); margin-inline-end: 6px; }
.decision-reason { color: var(--awd-text-2); line-height: 1.5; overflow-wrap: anywhere; }
.decision-actions { display: flex; gap: 8px; align-items: center; margin-top: 4px; min-height: 28px; }
.decision-done { color: var(--awd-text-2); }
.result-btn { margin: 0; padding: 4px 12px; font: inherit; color: var(--awd-text); background: transparent; border: 1px solid var(--awd-border-strong); border-radius: var(--awd-radius-md); cursor: pointer; line-height: 1.4; }
.result-btn::after { border: 0; }
.result-btn:hover:not(:disabled) { background: var(--awd-accent-wash); }
/* 每项都有一对按钮：采纳用强调色描边，不铺满色块，三四项叠在一起也不压人 */
.result-btn.is-primary { color: var(--awd-accent-text); border-color: var(--awd-accent); }
.result-btn:disabled { cursor: default; opacity: 0.6; }
.result-link { align-self: flex-start; margin: 0; padding: 0; font: inherit; color: var(--awd-accent-text); background: transparent; border: 0; cursor: pointer; text-align: start; overflow-wrap: anywhere; }
.result-link::after { border: 0; }
.result-link:hover { text-decoration: underline; }
.result-exported { display: flex; flex-direction: column; gap: 2px; padding-top: 8px; border-top: 1px solid var(--awd-border-subtle); }
.result-footer { display: flex; gap: 8px; padding-top: 8px; border-top: 1px solid var(--awd-border-subtle); }
.result-btn:focus-visible, .result-link:focus-visible { outline: var(--awd-focus-width, 2px) solid var(--awd-accent-text); outline-offset: 2px; box-shadow: 0 0 0 1px var(--awd-surface); }
</style>
