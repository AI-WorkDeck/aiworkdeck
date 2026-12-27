<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 云端功能用 AI 的单独同意：问题、告知、两个一样重的回答。对话框、功能页顶部、设置页共用（dev-board#2650）。 -->
<template>
  <div class="cloud-consent" role="group" :aria-label="$t('cloudConsent.title')">
    <strong v-if="!setting" class="cloud-consent-title">{{ $t('cloudConsent.title') }}</strong>
    <span v-if="blocked" class="cloud-consent-text">{{ $t('cloudConsent.needed') }}</span>
    <span class="cloud-consent-text">{{ $t('cloudConsent.text') }}</span>
    <span v-if="setting" class="cloud-consent-text" role="status">{{ $t('cloudConsent.' + (answer || 'open')) }}</span>
    <span v-if="noticeOpen" class="cloud-consent-notice">{{ $t('onboarding.unlock.crossBorderNoticeBodyDomestic') }}</span>
    <div class="cloud-consent-actions">
      <component v-if="answer !== 'yes'" :is="'button'" type="button" class="cloud-consent-btn" :disabled="busy" @click="save(true)">{{ $t('cloudConsent.agree') }}</component>
      <component v-if="!inline && (!setting || answer !== 'no')" :is="'button'" type="button" class="cloud-consent-btn" :disabled="busy" @click="save(false)">
        {{ $t(answer === 'yes' ? 'cloudConsent.withdraw' : 'cloudConsent.decline') }}
      </component>
      <component :is="'button'" type="button" class="cloud-consent-link" :aria-expanded="noticeOpen ? 'true' : 'false'" @click="noticeOpen = !noticeOpen">
        {{ $t(noticeOpen ? 'onboarding.unlock.consentHideNotice' : 'onboarding.unlock.crossBorderView') }}
      </component>
    </div>
    <span v-if="!setting && !blocked && !inline" class="cloud-consent-once">{{ $t('cloudConsent.once') }}</span>
    <span v-if="failed" class="cloud-consent-error" role="alert">{{ $t('onboarding.unlock.consentFailed') }}</span>
  </div>
</template>

<script>
import { cloudConsent } from '@/services/cloudAiConsent.js'

export default {
  name: 'CloudAiConsentCard',
  props: {
    /** 说过「暂不同意」之后又用到：标题换成一句「需要你同意」 */
    blocked: { type: Boolean, default: false },
    /** 放在功能页里：已经说过不，只再给「同意」 */
    inline: { type: Boolean, default: false },
    /** 设置页：显示现在的回答，已同意时给「撤回同意」 */
    setting: { type: Boolean, default: false },
    answer: { type: String, default: '' },
  },
  emits: ['answered'],
  data: () => ({ noticeOpen: false, busy: false, failed: false }),
  methods: {
    async save(agree) {
      if (this.busy) return
      this.busy = true; this.failed = false
      try {
        await cloudConsent(agree ? 'POST' : 'DELETE')
        this.$emit('answered', agree)
      } catch (e) {
        this.failed = true
      } finally {
        this.busy = false
      }
    },
  },
}
</script>

<style scoped>
.cloud-consent { display: flex; flex-direction: column; gap: var(--awd-space-2); font-size: var(--awd-font-size-body); line-height: 1.6; color: var(--awd-text); text-align: start; }
/* 标题就是要同意的那件事。小窗口、放大后框里要滚动：标题留在原处，看不见它就点不到「同意」 */
.cloud-consent-title { position: sticky; top: calc(-1 * var(--cloud-consent-pad, 0px)); z-index: 1; padding: var(--cloud-consent-pad, 0px) 0 var(--awd-space-1); margin-top: calc(-1 * var(--cloud-consent-pad, 0px)); font-weight: 600; background: var(--awd-surface); }
.cloud-consent-btn, .cloud-consent-link { scroll-margin-top: 6em; }
.cloud-consent-text, .cloud-consent-notice { color: var(--awd-text-2); }
.cloud-consent-notice { padding: var(--awd-space-2); border-radius: var(--awd-radius-sm); background: var(--awd-surface-2); }
.cloud-consent-actions { display: flex; align-items: center; flex-wrap: wrap; gap: var(--awd-space-3); margin-top: var(--awd-space-1); }
.cloud-consent-btn { height: var(--awd-control-height); min-width: 88px; box-sizing: border-box; margin: 0; padding: 0 18px; border: 1px solid var(--awd-border-strong); border-radius: var(--awd-radius-md); background: var(--awd-surface); color: var(--awd-text); font-family: var(--awd-font-sans); font-size: var(--awd-font-size-body); font-weight: 600; cursor: pointer; }
.cloud-consent-btn:hover { background: var(--awd-accent-soft); }
.cloud-consent-btn:disabled { opacity: 0.6; cursor: default; }
.cloud-consent-link { border: 0; padding: 0; background: none; color: var(--awd-accent); font: inherit; cursor: pointer; }
.cloud-consent-once { font-size: 12px; color: var(--awd-text-2); }
.cloud-consent-error { color: var(--awd-danger-text); }
@media (max-width: 320px), (max-height: 240px) {
  .cloud-consent-title { font-size: 11px; line-height: 1.25; }
  .cloud-consent-btn { min-width: 0; max-width: 100%; height: auto; padding: 2px 8px; font-size: 11px; }
}
</style>
