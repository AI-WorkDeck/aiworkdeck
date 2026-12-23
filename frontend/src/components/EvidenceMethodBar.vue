<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<template>
  <view v-if="visible" class="evidence-bar" :class="{ 'is-error': isError, 'at-top': placement === 'top' }" @mousedown.stop @tap.stop>
    <svg class="evidence-bar-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
      <path v-for="(d, i) in linkIcon" :key="i" :d="d" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" />
    </svg>
    <template v-if="isError">
      <text class="evidence-bar-linked">{{ $t('workbench.evidence.failedTitle', { name: fileName }) }}</text>
      <text v-if="errorText" class="evidence-bar-error-text">{{ errorText }}</text>
    </template>
    <template v-else>
      <text class="evidence-bar-linked">{{ $t('workbench.evidence.linked', { name: fileName }) }}</text>
      <EvidenceTagPicker floating :model-value="method" :disabled="saving" @change="pick" />
      <text v-if="saving" class="evidence-bar-error-text" role="status">{{ $t('workbench.evidence.tags.saving') }}</text>
      <text v-else-if="errorText" class="evidence-bar-error-text" role="alert">{{ errorText }}</text>
    </template>
    <text :title="$t('common.close')" class="evidence-bar-close" @tap="$emit('close')">x</text>
  </view>
</template>

<script>
// 拖文件到编辑器建链的回执小条（spec §4.1）。纯展示，状态在宿主
// （evidenceLinkActions.js），这里只回传点击。
// **不自动收起**：它既是回执，又是引用标签的编辑入口，自动消失两件事都
// 办不成（dev-board#138）。成功态：绿色描边 + method chips。
// **失败也走小条**（dev-board#139）：uni.showToast 在编辑器场景会被 webview
// 遮挡（#133 定性），建链失败若只弹 toast 就是「文字变成了链接但库里没记录、
// 用户毫无感知」——失败态红描边 + 原因，凡编辑器回执一律不用 toast。
import EvidenceTagPicker from './EvidenceTagPicker.vue'
import { ICONS } from '@/config/icons.js'

export default {
  name: 'EvidenceMethodBar',
  emits: ['change', 'close'],
  components: { EvidenceTagPicker },
  props: {
    visible: { type: Boolean, default: false },
    fileName: { type: String, default: '' },
    method: { type: String, default: 'written_review' },
    targetId: { type: [Number, String], default: null },
    status: { type: String, default: 'success' },
    errorText: { type: String, default: '' },
    saving: { type: Boolean, default: false },
    // 'top'：刚建链的文字在画布下部，小条改贴顶部，不压住它的下一行（教程反馈 77）
    placement: { type: String, default: 'bottom' },
  },
  computed: {
    isError() { return this.status === 'error' },
  },
  data() {
    return { linkIcon: ICONS.link }
  },
  methods: {
    pick(m) {
      if (m === this.method) return
      this.$emit('change', { targetId: this.targetId, method: m })
    },
  },
}
</script>

<style scoped>
/* 浅色、悬浮在编辑器画布底部左侧；限宽避免压到右侧并排的审阅面板 */
.evidence-bar {
  position: absolute; left: 16px; bottom: 16px; z-index: 30;
  box-sizing: border-box; max-width: calc(100% - 32px);
  display: flex; align-items: center; flex-wrap: wrap; gap: 6px;
  padding: 8px 12px; border-radius: 10px;
  background: var(--awd-surface); border: 1px solid var(--awd-accent);
  box-shadow: 0 6px 20px color-mix(in srgb, var(--awd-accent) 22%, transparent);
  font-size: 12px; color: var(--awd-text);
}
.evidence-bar.at-top { top: 16px; bottom: auto; }
.evidence-bar.is-error { border-color: var(--awd-danger); box-shadow: 0 6px 20px rgba(180, 35, 24, 0.18); }
.evidence-bar.is-error .evidence-bar-icon,
.evidence-bar.is-error .evidence-bar-linked { color: var(--awd-danger-text); }
.evidence-bar-error-text { color: var(--awd-text-2); max-width: 420px; }
.evidence-bar-icon { width: 15px; height: 15px; flex: none; color: var(--awd-accent-text); }
.evidence-bar-linked { font-weight: 600; color: var(--awd-accent-text); max-width: 260px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.evidence-bar-close { margin-left: 4px; padding: 0 6px; color: var(--awd-text-3); cursor: pointer; font-family: monospace; }
.evidence-bar-close:hover { color: var(--awd-text); }
</style>
