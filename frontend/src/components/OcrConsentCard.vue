<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!--
  AI 读取遇到图片 / 扫描件、而「扫描件识别」为「每次询问」时的对话内确认（dev-board#1901）。
  一张卡列出本轮跳过的全部文件：允许本次 / 始终允许云端识别 / 跳过；选完由 useOcrRouting
  的同一套续跑逻辑重发原消息，工具据此重读（或带着跳过说明继续）。
-->
<template>
  <view class="ocr-consent" role="dialog" :aria-label="t('chat.ocrConsentTitle')">
    <view class="ocr-consent-head">
      <text class="ocr-consent-title">{{ t('chat.ocrConsentTitle') }}</text>
      <button class="ocr-consent-x" type="button" :aria-label="t('chat.ocrConsentDismiss')" @click="$emit('cancel')">✕</button>
    </view>
    <text>{{ t('chat.ocrConsentDesc') }}</text>
    <view class="ocr-consent-files">
      <text v-for="file in shown" :key="file.id" class="ocr-consent-file">{{ file.name }}</text>
      <text v-if="hidden > 0" class="ocr-consent-more">{{ t('chat.ocrConsentMore', { count: hidden }) }}</text>
    </view>
    <text class="ocr-consent-notice">{{ state.notice }}</text>
    <text v-if="price.text" class="ocr-consent-price">{{ price.text }}</text>
    <template v-if="price.state === 'unknown'">
      <text role="status">{{ t('prices.unavailable') }}</text>
      <button class="ocr-consent-price-retry" type="button" @click="$emit('retry-price')">{{ t('prices.retry') }}</button>
    </template>
    <text v-if="state.error" class="ocr-consent-error" role="alert">{{ state.error }}</text>
    <view v-if="state.phase === 'choose'" class="ocr-consent-actions">
      <button class="primary" type="button" :disabled="price.state !== 'ready'" @click="$emit('choose', 'once')">{{ t('chat.ocrConsentAllowOnce') }}</button>
      <button type="button" :disabled="price.state !== 'ready'" @click="$emit('choose', 'always')">{{ t('chat.ocrConsentAlways') }}</button>
      <button type="button" @click="$emit('choose', 'skip')">{{ t('chat.ocrConsentSkip') }}</button>
    </view>
    <text v-else role="status">{{ state.phase === 'saving' ? t('chat.ocrConsentSaving') : t('chat.ocrConsentContinuing') }}</text>
  </view>
</template>
<script setup>
import { computed } from 'vue'
import { t } from '@/i18n'
const props = defineProps({ state: { type: Object, required: true }, price: { type: Object, required: true } })
defineEmits(['choose', 'cancel', 'retry-price'])
const MAX_SHOWN = 8
const files = computed(() => Array.isArray(props.state.files) ? props.state.files : [])
const shown = computed(() => files.value.slice(0, MAX_SHOWN))
const hidden = computed(() => Math.max(0, files.value.length - MAX_SHOWN))
</script>
<style scoped>
.ocr-consent { padding: 16px; margin: 10px; border: 1px solid var(--awd-border); border-radius: 8px; background: var(--awd-surface); display: flex; flex-direction: column; gap: 8px; font-size: 13px; line-height: 1.6; color: var(--awd-text); }
.ocr-consent-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.ocr-consent-title { font-size: 15px; font-weight: 600; }
.ocr-consent-x { margin: 0; padding: 0 4px; border: none; background: transparent; color: var(--awd-text-2); font-size: 13px; line-height: 1.5; cursor: pointer; }
.ocr-consent-x::after { border: none; }
.ocr-consent-files { display: flex; flex-direction: column; gap: 2px; padding-inline-start: 10px; border-inline-start: 2px solid var(--awd-border); }
.ocr-consent-file { overflow-wrap: anywhere; direction: ltr; unicode-bidi: isolate; text-align: start; }
.ocr-consent-more, .ocr-consent-notice { color: var(--awd-text-2); }
.ocr-consent-price { white-space: pre-line; }
.ocr-consent-error { color: var(--awd-danger, #b33333); }
.ocr-consent-actions { display: flex; gap: 8px; flex-wrap: wrap; }
.ocr-consent-actions button, .ocr-consent-price-retry { font-size: 13px; margin: 0; padding: 6px 12px; border: 1px solid var(--awd-border-strong); border-radius: 5px; background: var(--awd-surface); color: var(--awd-text); line-height: 1.5; cursor: pointer; }
.ocr-consent-price-retry { align-self: flex-start; }
.ocr-consent-actions button:disabled { opacity: .5; cursor: not-allowed; }
.ocr-consent-actions button.primary { background: var(--awd-accent); color: var(--awd-text-on-accent); }
</style>
