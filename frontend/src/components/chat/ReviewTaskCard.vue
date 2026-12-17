<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 「审合同并修订」任务卡（dev-board#2460 方案 B 流程一第 1 步）：只问我们代表哪一方、
     商业条款怎么处理，修改写进「…-我方修订vN.docx」。数据由 ChatInterface 读好传进来。 -->
<template>
  <view class="review-card" role="group" tabindex="-1" :aria-label="title" @keydown.esc.stop="$emit('close')">
    <view class="review-head">
      <text class="review-title">{{ title }}</text>
      <component :is="'button'" type="button" class="review-close" :aria-label="$t('chat.reviewClose')" @click="$emit('close')">×</component>
    </view>

    <!-- 没打开文档：先选审哪一份 -->
    <template v-if="!file">
      <text class="review-q">{{ $t('chat.reviewPickFile') }}</text>
      <view v-if="files.length" class="review-files">
        <component :is="'button'" v-for="f in files" :key="f.id" type="button" class="review-file" @click="$emit('pick-file', f)">{{ f.name }}</component>
      </view>
      <text v-else class="review-muted">{{ $t('chat.reviewNoWordFiles') }}</text>
    </template>

    <template v-else>
      <text class="review-q">{{ $t('chat.reviewPartyQuestion') }}</text>
      <text v-if="partiesLoading" class="review-muted">{{ $t('chat.reviewPartiesLoading') }}</text>
      <view v-else-if="parties.length" class="review-chips" role="group" :aria-label="$t('chat.reviewPartyQuestion')">
        <component :is="'button'" v-for="(p, i) in parties" :key="p.label" type="button" class="review-chip"
                   :aria-pressed="partyIndex === i ? 'true' : 'false'" :data-party="i" @click="partyIndex = i">{{ optionLabel(p) }}</component>
      </view>
      <input v-else v-model="customParty" class="review-input" type="text" :placeholder="$t('chat.reviewPartyCustomPlaceholder')" :aria-label="$t('chat.reviewPartyQuestion')" />
      <!-- 选了以后提示隐去但留位置，下面的内容不跳 -->
      <text v-if="hintIndex >= 0 && parties[hintIndex]" class="review-muted" :class="{ 'review-hint-done': partyIndex >= 0 }" :aria-hidden="partyIndex >= 0 ? 'true' : null">{{ $t('chat.reviewPartyHint', { label: parties[hintIndex].label }) }}</text>

      <text class="review-q">{{ $t('chat.reviewCommercialLabel') }}</text>
      <view class="review-chips" role="group" :aria-label="$t('chat.reviewCommercialLabel')">
        <component :is="'button'" type="button" class="review-chip" data-commercial="suggest" :aria-pressed="commercial === 'suggest' ? 'true' : 'false'" @click="commercial = 'suggest'">{{ $t('chat.reviewCommercialSuggest') }}</component>
        <component :is="'button'" type="button" class="review-chip" data-commercial="edit" :aria-pressed="commercial === 'edit' ? 'true' : 'false'" @click="commercial = 'edit'">{{ $t('chat.reviewCommercialEdit') }}</component>
      </view>

      <text class="review-note">{{ $t('chat.reviewOutputNote', { output: outputName }) }}</text>
      <text v-if="error" class="review-error" role="alert">{{ error }}</text>
      <view class="review-actions">
        <component :is="'button'" type="button" class="review-start" :disabled="!ready || busy || !!blocked" @click="start">{{ busy ? $t('chat.reviewStarting') : $t('chat.reviewStart') }}</component>
        <text v-if="blocked" class="review-muted">{{ blocked }}</text>
        <text v-else-if="!ready && !partiesLoading" class="review-muted">{{ $t('chat.reviewNeedParty') }}</text>
      </view>
    </template>
  </view>
</template>

<script>
import { partyOptionLabel } from '@/utils/reviewTask.js'

export default {
  name: 'ReviewTaskCard',
  props: {
    file: { type: Object, default: null },
    files: { type: Array, default: () => [] },
    parties: { type: Array, default: () => [] },
    partiesLoading: { type: Boolean, default: false },
    hintIndex: { type: Number, default: -1 },
    outputName: { type: String, default: '' },
    busy: { type: Boolean, default: false },
    error: { type: String, default: '' },
    // 非空时不能开始（例如本机模型只能回答、改不了文档），显示这句原因
    blocked: { type: String, default: '' },
    // 上次点开始时的选择：发送没成功、卡片重新出现时原样带回
    choice: { type: Object, default: null },
  },
  emits: ['pick-file', 'start', 'close'],
  data() {
    const c = this.choice || {}
    return { partyIndex: c.partyIndex ?? -1, customParty: c.customParty || '', commercial: c.commercial || 'suggest' }
  },
  computed: {
    title() {
      if (!this.file) return this.$t('chat.reviewCardTitleNoFile')
      return this.$t('chat.reviewCardTitle', { name: String(this.file.name || '').replace(/\.(docx|doc)$/i, '') })
    },
    party() {
      if (this.parties.length) return this.parties[this.partyIndex] || null
      const text = this.customParty.trim()
      return text ? { label: '', role: '', name: text } : null
    },
    ready() { return !!this.party },
  },
  watch: {
    file() { this.partyIndex = -1; this.customParty = '' },
  },
  methods: {
    optionLabel: partyOptionLabel,
    start() {
      if (!this.ready || this.busy) return
      this.$emit('start', { party: this.party, commercial: this.commercial,
        choice: { partyIndex: this.partyIndex, customParty: this.customParty, commercial: this.commercial } })
    },
  },
}
</script>

<style scoped>
.review-card:focus { outline: none; }
.review-card { display: flex; flex-direction: column; gap: 8px; margin-top: 12px; }
.review-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.review-title { font-size: var(--awd-font-size-body); font-weight: 600; color: var(--awd-text); min-width: 0; overflow-wrap: anywhere; }
.review-close { margin: 0; padding: 2px 8px; border: 0; background: transparent; color: var(--awd-text-2); font: inherit; font-size: var(--awd-font-size-body); line-height: 1.2; border-radius: var(--awd-radius-sm); }
.review-close::after, .review-chip::after, .review-file::after, .review-start::after { border: 0; }
.review-close:hover { background: var(--awd-accent-wash); }
.review-q { margin-top: 6px; font-size: var(--awd-panel-fs); color: var(--awd-text-2); }
.review-muted { font-size: var(--awd-panel-fs-meta); color: var(--awd-text-3); }
.review-note { margin-top: 6px; font-size: var(--awd-panel-fs-meta); color: var(--awd-text-2); overflow-wrap: anywhere; }
.review-error { font-size: var(--awd-panel-fs-meta); color: var(--awd-danger-text); }
.review-chips, .review-files { display: flex; flex-wrap: wrap; gap: 6px; }
.review-files { flex-direction: column; }
.review-chip, .review-file {
  margin: 0; padding: 6px 10px; text-align: start; font: inherit; font-size: var(--awd-panel-fs); line-height: 1.4;
  color: var(--awd-text); background: var(--awd-surface); border: 1px solid var(--awd-border-strong); border-radius: var(--awd-radius-md);
  overflow-wrap: anywhere;
}
.review-file { width: 100%; }
.review-chip:hover, .review-file:hover { background: var(--awd-accent-wash); }
/* 选中：✓ + 深色边框；焦点：双层描边；不可点：虚线灰按钮 —— 三者不混 */
/* ✓ 的位置一直留着，选中时只是显出来，按钮不变宽、不换行 */
.review-chip::before { content: '✓'; display: inline-block; width: 1.1em; visibility: hidden; }
.review-chip[aria-pressed='true'] { border-color: var(--awd-accent-text); color: var(--awd-accent-text); }
.review-chip[aria-pressed='true']::before { visibility: visible; }
.review-hint-done { visibility: hidden; }
.review-chip:focus-visible, .review-file:focus-visible, .review-close:focus-visible, .review-start:focus-visible, .review-input:focus-within {
  outline: var(--awd-focus-width, 2px) solid var(--awd-accent-text); outline-offset: 2px; box-shadow: 0 0 0 1px var(--awd-surface);
}
.review-input { padding: 6px 10px; font-size: var(--awd-panel-fs); color: var(--awd-text); background: var(--awd-surface); border: 1px solid var(--awd-border-strong); border-radius: var(--awd-radius-md); }
.review-actions { display: flex; align-items: center; flex-wrap: wrap; gap: 10px; margin-top: 4px; }
.review-start { margin: 0; padding: 6px 14px; font: inherit; font-size: var(--awd-panel-fs); line-height: 1.4; color: var(--awd-text-on-accent); background: var(--awd-accent); border: 1px solid var(--awd-accent); border-radius: var(--awd-radius-md); }
.review-start:not(:disabled):hover { background: var(--awd-accent-hover); border-color: var(--awd-accent-hover); }
.review-start:disabled { background: transparent; color: var(--awd-text-3); border: 1px dashed var(--awd-border-strong); cursor: not-allowed; }
</style>
