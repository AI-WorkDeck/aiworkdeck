<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!--
  平台 AI 跨境单独同意（dev-board#2650）：云后端拒绝发送时出现在输入框上方，文案与桌面端登录窗口同文。
  同意绝不预设，只有用户点「同意并继续」才记；用户写好的话留在输入框里，同意后由 chatSession 接着发。
-->
<template>
  <div class="consent-card" role="group" :aria-label="t('consentCardTitle')">
    <div class="consent-title">{{ consentModel && consentMainland ? t('modelConsentTitle', { name: consentModel.name }) : t('consentCardTitle') }}</div>
    <div class="consent-text">{{ consentMainland ? t('modelConsentText') : t('consentLabel') }}</div>
    <div v-if="noticeOpen" class="consent-text consent-notice">{{ t('consentNoticeBody') }} <button type="button" class="consent-link" @click="openModelList">{{ t('consentModelList') }}</button></div>
    <div class="consent-actions">
      <button type="button" class="consent-accept" :class="{ equal: consentMainland }" :disabled="busy" @click="accept">{{ t(consentMainland ? 'modelConsentAccept' : 'consentAccept') }}</button>
      <!-- 两个选择一样重：同意必须是自由选择 -->
      <button v-if="consentMainland" type="button" class="consent-accept equal" :disabled="busy" @click="useMainland">{{ t('modelConsentUseMainland') }}</button>
      <button type="button" class="consent-link" :aria-expanded="noticeOpen ? 'true' : 'false'" @click="noticeOpen = !noticeOpen">{{ noticeOpen ? t('consentHide') : t('consentView') }}</button>
    </div>
    <div v-if="consentMainland" class="consent-text consent-once">{{ t('modelConsentOnce') }}</div>
    <div v-if="failed" class="consent-error" role="alert">{{ t('consentFailed') }}</div>
  </div>
</template>

<script setup>
import { ref } from 'vue'
import { t } from '../lib/i18n.js'
import { acceptConsent, consentModel, consentMainland, openModelList, useMainlandModel } from '../lib/chatSession.js'

const noticeOpen = ref(false)
const busy = ref(false)
const failed = ref(false)

/** 两个按钮共用：点了一个，走完之前哪个都不能再点 */
async function press(action) {
  if (busy.value) return
  busy.value = true
  failed.value = false
  try { await action() } finally { busy.value = false }
}
const accept = () => press(async () => { failed.value = !(await acceptConsent()) })
const useMainland = () => press(useMainlandModel)
</script>

<style scoped>
.consent-card {
  display: flex;
  flex-direction: column;
  gap: 6px;
  margin-bottom: 8px;
  padding: 10px;
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-sm);
  background: var(--awd-surface);
}
.consent-title { font-size: 12.5px; font-weight: 600; color: var(--awd-text); }
.consent-text { font-size: 12px; line-height: 1.55; color: var(--awd-text-secondary); }
.consent-notice { padding: 8px; border-radius: var(--awd-radius-sm); background: var(--awd-bone); }
.consent-actions { display: flex; flex-wrap: wrap; align-items: center; gap: 12px; margin-top: 2px; }
.consent-accept {
  min-height: 28px;
  padding: 0 14px;
  border: 0;
  border-radius: var(--awd-radius-sm);
  background: var(--awd-primary);
  color: #fff;
  font: inherit;
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
}
.consent-accept:hover { background: var(--awd-primary-hover); }
.consent-accept.equal { border: 1px solid var(--awd-border-strong); background: var(--awd-surface); color: var(--awd-text); }
.consent-accept.equal:hover { background: var(--awd-mint-pale); }
.consent-once { font-size: 11.5px; }
.consent-accept:disabled { opacity: 0.6; cursor: default; }
.consent-link { min-height: 28px; padding: 0; border: 0; background: none; color: var(--awd-accent); font: inherit; font-size: 12px; cursor: pointer; }
.consent-error { font-size: 12px; color: var(--awd-danger); }
</style>
