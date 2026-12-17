<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 「在一批文件里查条款」范围卡（dev-board#2460 方案 B 流程二第 1 步）：问查什么，
     由律师选范围——逐份核查全部、只看一个文件夹、或只快速搜一下。份数和预估时间由 ChatInterface 传进来。 -->
<template>
  <view class="batch-card" role="group" tabindex="-1" :aria-label="$t('chat.homeTaskBatch')" @keydown.esc.stop="$emit('close')">
    <view class="batch-head">
      <text class="batch-title">{{ $t('chat.homeTaskBatch') }}</text>
      <component :is="'button'" type="button" class="batch-close" :aria-label="$t('chat.reviewClose')" @click="$emit('close')">×</component>
    </view>

    <text v-if="loading" class="batch-muted">{{ $t('chat.batchCounting') }}</text>
    <text v-else-if="!total" class="batch-muted">{{ $t('chat.batchNoFiles') }}</text>
    <template v-else>
      <input ref="question" v-model="question" class="batch-input" type="text" :placeholder="$t('chat.batchQuestionPlaceholder')"
             :aria-label="$t('chat.batchQuestionLabel')" @keydown.enter.prevent="start({ count: total })" />
      <text v-if="error" class="batch-error" role="alert">{{ error }}</text>
      <view class="batch-scopes">
        <component :is="'button'" type="button" class="batch-scope is-primary" data-scope="all" :disabled="!ready || busy || !!blocked"
                   @click="start({ count: total })">{{ $t('chat.batchScopeAll', { count: total, min: minutes(total) }) }}</component>
        <component :is="'button'" v-if="folder" type="button" class="batch-scope" data-scope="folder" :disabled="!ready || busy || !!blocked"
                   @click="start({ folder: folder.name, count: folder.count })">{{ $t('chat.batchScopeFolder', { folder: folder.name, count: folder.count, min: minutes(folder.count) }) }}</component>
        <component :is="'button'" type="button" class="batch-quick" data-scope="quick" :disabled="!ready || busy || !!blocked"
                   @click="start({ quick: true })">{{ $t('chat.batchScopeQuick') }}</component>
      </view>
      <text v-if="blocked" class="batch-muted">{{ blocked }}</text>
    </template>
  </view>
</template>

<script>
import { estimateMinutes } from '@/utils/fileCheck.js'

export default {
  name: 'BatchScopeCard',
  props: {
    total: { type: Number, default: 0 },
    // 建议的单个文件夹 { name, count }；没有合适的就不给这个选项
    folder: { type: Object, default: null },
    loading: { type: Boolean, default: false },
    busy: { type: Boolean, default: false },
    error: { type: String, default: '' },
    blocked: { type: String, default: '' },
    // 发送没成功、卡片重新出现时带回上次写的问题
    initialQuestion: { type: String, default: '' },
  },
  emits: ['start', 'close'],
  data() {
    return { question: this.initialQuestion }
  },
  computed: {
    ready() { return !!this.question.trim() },
  },
  mounted() {
    if (!this.loading) this.focusInput()
  },
  watch: {
    loading(now) { if (!now) this.focusInput() },
  },
  methods: {
    minutes: estimateMinutes,
    // 数完文件，光标落进输入框。App 里的 input 是 uni-app 组件（没有 focus()），里面包着原生 input；
    // 浏览器测试里直接是原生 input。两种都取到原生 input 再 focus
    focusInput() {
      this.$nextTick(() => {
        const ref = this.$refs.question
        const node = ref && (ref.$el || ref)
        const input = node && (node.tagName === 'INPUT' ? node : node.querySelector && node.querySelector('input'))
        if (input && typeof input.focus === 'function') input.focus()
      })
    },
    start(scope) {
      if (!this.ready || this.busy || this.blocked) return
      this.$emit('start', { question: this.question.trim(), scope })
    },
  },
}
</script>

<style scoped>
.batch-card:focus { outline: none; }
.batch-card { display: flex; flex-direction: column; gap: 8px; margin-top: 12px; }
.batch-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.batch-title { font-size: var(--awd-font-size-body); font-weight: 600; color: var(--awd-text); }
.batch-close { margin: 0; padding: 2px 8px; border: 0; background: transparent; color: var(--awd-text-2); font: inherit; font-size: var(--awd-font-size-body); line-height: 1.2; border-radius: var(--awd-radius-sm); }
.batch-close::after, .batch-scope::after, .batch-quick::after { border: 0; }
.batch-close:hover { background: var(--awd-accent-wash); }
.batch-muted { font-size: var(--awd-panel-fs-meta); color: var(--awd-text-3); }
.batch-error { font-size: var(--awd-panel-fs-meta); color: var(--awd-danger-text); }
.batch-input { padding: 6px 10px; font-size: var(--awd-panel-fs); color: var(--awd-text); background: var(--awd-surface); border: 1px solid var(--awd-border-strong); border-radius: var(--awd-radius-md); }
.batch-scopes { display: flex; flex-direction: column; align-items: stretch; gap: 6px; margin-top: 2px; }
.batch-scope {
  margin: 0; padding: 6px 12px; text-align: start; font: inherit; font-size: var(--awd-panel-fs); line-height: 1.4;
  color: var(--awd-text); background: var(--awd-surface); border: 1px solid var(--awd-border-strong); border-radius: var(--awd-radius-md);
  overflow-wrap: anywhere;
}
.batch-scope:not(:disabled):hover { background: var(--awd-accent-wash); }
.batch-scope.is-primary { color: var(--awd-text-on-accent); background: var(--awd-accent); border-color: var(--awd-accent); }
.batch-scope.is-primary:not(:disabled):hover { background: var(--awd-accent-hover); border-color: var(--awd-accent-hover); }
.batch-scope:disabled { background: transparent; color: var(--awd-text-3); border: 1px dashed var(--awd-border-strong); cursor: not-allowed; }
.batch-quick { align-self: flex-start; margin: 0; padding: 2px 0; border: 0; background: transparent; font: inherit; font-size: var(--awd-panel-fs-meta); color: var(--awd-text-2); text-decoration: underline; text-underline-offset: 2px; }
.batch-quick:disabled { color: var(--awd-text-3); text-decoration: none; cursor: not-allowed; }
.batch-scope:focus-visible, .batch-quick:focus-visible, .batch-close:focus-visible, .batch-input:focus-within {
  outline: var(--awd-focus-width, 2px) solid var(--awd-accent-text); outline-offset: 2px; box-shadow: 0 0 0 1px var(--awd-surface);
}
</style>
