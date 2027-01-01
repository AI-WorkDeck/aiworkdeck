<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- Shown after a removal or a demotion that replaced an invite code: the new code or codes, each with a copy button. -->
<template>
  <view v-awd-modal="() => $emit('close')" class="tnc-mask" @tap.self="$emit('close')">
    <view class="tnc-panel" role="dialog" aria-modal="true" :aria-label="title">
      <text class="tnc-title">{{ title }}</text>
      <text class="tnc-name">{{ name }}</text>
      <text class="tnc-text">{{ $t('team.removeDoneDesc') }}</text>
      <view v-for="row in rows" :key="row.label" class="tnc-row">
        <text class="tnc-label">{{ row.label }}</text>
        <view class="tnc-line">
          <text class="tnc-code" dir="ltr">{{ row.code }}</text>
          <component :is="'button'" type="button" class="tnc-btn" @click="$emit('copy', row.code)">{{ $t('team.copyCode') }}</component>
        </view>
      </view>
      <view class="tnc-actions">
        <component :is="'button'" type="button" class="tnc-btn" @click="$emit('close')">{{ $t('common.close') }}</component>
      </view>
    </view>
  </view>
</template>

<script>
export default {
  name: 'TeamNewCodesDialog',
  props: {
    title: { type: String, required: true },
    name: { type: String, default: '' },
    joinCode: { type: String, default: '' },
    firmJoinCode: { type: String, default: '' },
  },
  emits: ['copy', 'close'],
  computed: {
    rows() {
      return [
        { label: this.$t('team.joinCodeTitle'), code: this.joinCode },
        { label: this.$t('team.firmJoinCodeTitle'), code: this.firmJoinCode },
      ].filter((row) => row.code)
    },
  },
}
</script>

<style scoped>
.tnc-mask {
  position: fixed;
  inset: 0;
  z-index: 9999;
  display: flex;
  align-items: center;
  justify-content: center;
  background: var(--awd-overlay);
}
.tnc-panel {
  width: 440px;
  max-width: 92vw;
  max-height: 82vh;
  overflow-y: auto;
  box-sizing: border-box;
  padding: var(--awd-space-5) var(--awd-space-6);
  display: flex;
  flex-direction: column;
  background: var(--awd-surface);
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-dialog);
  box-shadow: var(--awd-shadow-lg);
  text-align: start;
}
.tnc-title { font-size: var(--awd-font-size-title); font-weight: 600; color: var(--awd-text); }
.tnc-name {
  margin-top: var(--awd-space-2);
  font-size: var(--awd-font-size-body);
  font-weight: 600;
  color: var(--awd-text);
  overflow-wrap: anywhere;
}
.tnc-text { margin-top: var(--awd-space-1); font-size: var(--awd-font-size-body); line-height: 1.65; color: var(--awd-text-2); }
.tnc-row { margin-top: var(--awd-space-3); }
.tnc-label { display: block; font-size: 12px; color: var(--awd-text-2); }
.tnc-line { display: flex; flex-wrap: wrap; align-items: center; gap: var(--awd-space-3); margin-top: var(--awd-space-1); }
.tnc-code {
  font-family: var(--awd-font-mono);
  font-size: 20px;
  font-weight: 600;
  letter-spacing: 4px;
  color: var(--awd-text);
  user-select: text;
}
.tnc-actions { display: flex; justify-content: flex-end; margin-top: var(--awd-space-5); }
.tnc-btn {
  min-height: var(--awd-control-height);
  padding: 0 var(--awd-space-4);
  font: 500 var(--awd-font-size-body)/1 var(--awd-font-sans);
  color: var(--awd-text);
  background: var(--awd-surface);
  border: 1px solid var(--awd-border-strong);
  border-radius: var(--awd-radius-md);
  cursor: pointer;
}
.tnc-btn:hover { background: var(--awd-panel-hover); }
.tnc-btn:focus-visible { outline: var(--awd-focus-width) solid var(--awd-accent); outline-offset: var(--awd-focus-offset); }
</style>
