<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 「导出对外稿」（dev-board#2460 方案 B 流程一第 4 步）：修订稿 / 清洁稿两份，放进「对外」文件夹。 -->
<template>
  <view v-awd-modal="close" class="export-mask awd-scrim" @tap="close">
    <view class="export-dialog" role="dialog" aria-modal="true" :aria-label="$t('chat.reviewExport')" @tap.stop>
      <text class="export-title">{{ $t('chat.reviewExport') }}</text>
      <text v-if="pending" class="export-pending">{{ $t('chat.reviewExportPending', { count: pending }) }}</text>
      <!-- uni-app 的 input 不认 checkbox，这里用按钮当勾选框 -->
      <component :is="'button'" type="button" class="export-option" role="checkbox" :aria-checked="redline ? 'true' : 'false'" data-export-redline @click="redline = !redline">
        <text class="export-box" aria-hidden="true">{{ redline ? '✓' : '' }}</text>
        <view class="export-option-text">
          <text>{{ $t('chat.reviewExportRedline') }}</text>
          <text class="export-name">{{ names.redline }}</text>
        </view>
      </component>
      <!-- uni-app 的 input 不认 checkbox，这里用按钮当勾选框 -->
      <component :is="'button'" type="button" class="export-option" role="checkbox" :aria-checked="clean ? 'true' : 'false'" data-export-clean @click="clean = !clean">
        <text class="export-box" aria-hidden="true">{{ clean ? '✓' : '' }}</text>
        <view class="export-option-text">
          <text>{{ $t('chat.reviewExportClean') }}</text>
          <text class="export-name">{{ names.clean }}</text>
        </view>
      </component>
      <text class="export-note">{{ $t('chat.reviewExportFrom', { output, source }) }}</text>
      <text v-if="error" class="export-error" role="alert">{{ error }}</text>
      <view class="export-actions">
        <component :is="'button'" type="button" class="export-btn" @click="close">{{ $t('common.cancel') }}</component>
        <component :is="'button'" ref="go" type="button" class="export-btn is-primary" data-export-go :disabled="busy || (!redline && !clean)" @click="go">
          {{ busy ? $t('chat.reviewExporting') : $t('chat.reviewExportGo') }}
        </component>
      </view>
    </view>
  </view>
</template>

<script>
export default {
  name: 'ReviewExportDialog',
  props: {
    names: { type: Object, default: () => ({ redline: '', clean: '' }) },
    output: { type: String, default: '' },
    source: { type: String, default: '' },
    pending: { type: Number, default: 0 },
    busy: { type: Boolean, default: false },
    error: { type: String, default: '' },
  },
  emits: ['close', 'export'],
  data() {
    return { redline: true, clean: true }
  },
  mounted() {
    this.$nextTick(() => {
      const el = this.$refs.go && (this.$refs.go.$el || this.$refs.go)
      if (el && typeof el.focus === 'function') el.focus()
    })
  },
  methods: {
    close() { if (!this.busy) this.$emit('close') },
    go() { if (!this.busy && (this.redline || this.clean)) this.$emit('export', { redline: this.redline, clean: this.clean }) },
  },
}
</script>

<style scoped>
.export-mask { position: fixed; inset: 0; z-index: 9999; display: flex; align-items: center; justify-content: center; background: var(--awd-overlay); }
.export-dialog { display: flex; flex-direction: column; gap: 10px; width: 380px; max-width: calc(100vw - 32px); padding: 18px; box-sizing: border-box; background: var(--awd-surface); border-radius: var(--awd-radius-dialog); box-shadow: var(--awd-shadow-lg); color: var(--awd-text); font-size: var(--awd-panel-fs); text-align: start; }
.export-title { font-size: var(--awd-font-size-body); font-weight: 600; }
.export-pending { font-weight: 600; line-height: 1.5; }
.export-option { display: flex; align-items: flex-start; gap: 8px; margin: 0; padding: 0; border: 0; background: transparent; font: inherit; color: inherit; text-align: start; line-height: 1.5; cursor: pointer; }
.export-option::after { border: 0; }
.export-box { flex: none; display: inline-flex; align-items: center; justify-content: center; width: 16px; height: 16px; margin-top: 2px; box-sizing: border-box; border: 1px solid var(--awd-border-strong); border-radius: var(--awd-radius-sm); font-size: var(--awd-panel-fs-meta); line-height: 1; color: var(--awd-text-on-accent); }
.export-option[aria-checked='true'] .export-box { background: var(--awd-accent); border-color: var(--awd-accent); }
.export-option-text { display: flex; flex-direction: column; min-width: 0; }
.export-name { color: var(--awd-text-2); overflow-wrap: anywhere; }
.export-note { color: var(--awd-text-2); line-height: 1.5; overflow-wrap: anywhere; }
.export-error { color: var(--awd-danger-text); }
.export-actions { display: flex; justify-content: flex-end; gap: 8px; margin-top: 4px; }
.export-btn { margin: 0; padding: 5px 14px; font: inherit; color: var(--awd-text); background: transparent; border: 1px solid var(--awd-border-strong); border-radius: var(--awd-radius-md); cursor: pointer; }
.export-btn::after { border: 0; }
.export-btn.is-primary { color: var(--awd-text-on-accent); background: var(--awd-accent); border-color: var(--awd-accent); }
.export-btn.is-primary:hover:not(:disabled) { background: var(--awd-accent-hover); }
.export-btn:disabled { opacity: 0.6; cursor: default; }
.export-btn:focus-visible, .export-option:focus-visible { outline: var(--awd-focus-width, 2px) solid var(--awd-accent-text); outline-offset: 2px; box-shadow: 0 0 0 1px var(--awd-surface); }
</style>
