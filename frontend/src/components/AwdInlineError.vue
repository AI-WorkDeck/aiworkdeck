<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- X-S1: the one way to show a failure inline. The message comes from the errors.* catalogue
     (utils/userMessage.js); raw text only appears behind "Details". -->
<template>
  <view class="awd-inline-error" role="alert">
    <text class="awd-inline-error-message">{{ text }}</text>
    <view class="awd-inline-error-actions">
      <!-- X39：调用方给一个领头动作（如「继续」）时它是主按钮，目录动作（重试）退为次按钮 -->
      <view v-if="leadAction" class="awd-inline-error-btn primary" role="button" tabindex="0" :title="leadAction.title || ''"
        @tap.stop="$emit('lead')" @keydown.enter.prevent="$emit('lead')">{{ $t('errors.actions.' + leadAction.key) }}</view>
      <view v-if="showAction" class="awd-inline-error-btn" :class="{ primary: !leadAction }" role="button" tabindex="0"
        @tap.stop="onAction" @keydown.enter.prevent="onAction">{{ $t('errors.actions.' + message.action) }}</view>
      <view v-if="showSecondaryAction" class="awd-inline-error-btn" role="button" tabindex="0"
        @tap.stop="onSecondaryAction" @keydown.enter.prevent="onSecondaryAction">{{ $t('errors.actions.' + message.secondaryAction) }}</view>
      <view v-if="safeInstallUrl" class="awd-inline-error-btn" role="link" tabindex="0"
        @tap.stop="openInstallUrl" @keydown.enter.prevent="openInstallUrl">{{ $t('errors.actions.openInstallPage') }}</view>
      <view v-if="message.detail" class="awd-inline-error-btn" role="button" tabindex="0" :aria-expanded="detailsOpen"
        @tap.stop="detailsOpen = !detailsOpen" @keydown.enter.prevent="detailsOpen = !detailsOpen">{{ $t(detailsOpen ? 'errors.actions.hideDetails' : 'errors.actions.details') }}</view>
    </view>
    <text v-if="detailsOpen && message.detail" class="awd-inline-error-detail">{{ message.detail }}</text>
  </view>
</template>

<script>
import { noTopUpKey, toUserMessage } from '@/utils/userMessage.js'
import { topUpClosed } from '@/utils/siteLinks.js'
import { host } from '@/services/host.js'

const ALLOWED_INSTALL_PREFIXES = [
  'https://developers.openai.com/',
  'https://code.claude.com/',
]

export default {
  name: 'AwdInlineError',
  props: {
    // Anything that failed: Error, fetch failure, backend envelope, or a precomputed toUserMessage() result.
    error: { type: [Object, String, Error], default: null },
    // toUserMessage context: { partial, desktop, area, params, fallbackKey }
    context: { type: Object, default: () => ({}) },
    // Already-translated text that replaces the catalogue sentence; the action and Details stay.
    messageText: { type: String, default: '' },
    // Hide the primary button when the caller has nothing to wire it to.
    actionable: { type: Boolean, default: true },
    // X39: optional leading action { key: 'continue', title } shown before the catalogue action
    leadAction: { type: Object, default: null },
  },
  emits: ['retry', 'sign-in', 'refresh', 'reconnect', 'top-up', 'open-ai-settings', 'switch-account', 'switch-model', 'action', 'lead'],
  data() {
    return { detailsOpen: false }
  },
  computed: {
    message() {
      const e = this.error
      if (e && typeof e === 'object' && typeof e.key === 'string' && 'action' in e && 'detail' in e) return e
      const desktop = typeof window !== 'undefined' && !!window.checkbaDesktop
      return toUserMessage(e, { desktop, ...this.context })
    },
    /** The texts for an empty wallet end with "top up in Settings", which this brand does not offer. */
    cannotTopUp() {
      return this.message.action === 'topUp' && topUpClosed()
    },
    text() {
      if (this.cannotTopUp) return this.$t('errors.' + noTopUpKey(this.message.key))
      return this.messageText || this.$t('errors.' + this.message.key, this.message.params || {})
    },
    showAction() {
      return this.actionable && !!this.message.action && !this.cannotTopUp
    },
    showSecondaryAction() {
      return this.actionable && !!this.message.secondaryAction && this.message.secondaryAction !== this.message.action
    },
    safeInstallUrl() {
      const url = this.message && typeof this.message.installUrl === 'string' ? this.message.installUrl : ''
      return ALLOWED_INSTALL_PREFIXES.some((p) => url.startsWith(p)) ? url : ''
    },
  },
  methods: {
    openInstallUrl() {
      if (!this.safeInstallUrl) return
      try {
        if (host.shell && typeof host.shell.openExternal === 'function') {
          host.shell.openExternal(this.safeInstallUrl)
        } else if (typeof window !== 'undefined' && typeof window.open === 'function') {
          window.open(this.safeInstallUrl, '_blank', 'noopener,noreferrer')
        }
      } catch (_) { /* ignore */ }
    },
    dispatchAction(a) {
      this.$emit('action', a)
      if (a === 'signIn') this.$emit('sign-in')
      else if (a === 'refresh') this.$emit('refresh')
      else if (a === 'reconnect') this.$emit('reconnect')
      else if (a === 'openAiSettings') this.$emit('open-ai-settings', this.message.provider || '')
      else if (a === 'switchAccount') this.$emit('switch-account', this.message.provider || '')
      else if (a === 'switchModel') this.$emit('switch-model')
      else if (a === 'topUp') {
        // Q29: open top-up here so every caller gets a working button; explicit click, never suppressed.
        this.$emit('top-up')
        import('@/utils/requireAccount.js').then((m) => m.requireRecharge()).catch(() => {})
      } else this.$emit('retry')
    },
    onAction() {
      this.dispatchAction(this.message.action)
    },
    onSecondaryAction() {
      this.dispatchAction(this.message.secondaryAction)
    },
  },
}
</script>

<style scoped>
.awd-inline-error {
  display: flex; flex-direction: column; gap: 6px;
  padding: 8px 10px; border-radius: 6px;
  background: var(--awd-danger-soft); border: 1px solid var(--awd-border-subtle);
  color: var(--awd-text); font-size: var(--awd-panel-fs);
}
.awd-inline-error-message { line-height: 1.5; }
.awd-inline-error-actions { display: flex; gap: 8px; flex-wrap: wrap; }
.awd-inline-error-btn {
  padding: 2px 10px; border-radius: 4px; cursor: pointer;
  color: var(--awd-text-2); border: 1px solid var(--awd-border);
}
.awd-inline-error-btn.primary { background: var(--awd-accent); color: var(--awd-text-on-accent); border-color: transparent; }
.awd-inline-error-detail {
  font-family: var(--awd-font-mono); font-size: 11px; color: var(--awd-text-3);
  white-space: pre-wrap; word-break: break-all; direction: ltr; unicode-bidi: isolate;
}
</style>
