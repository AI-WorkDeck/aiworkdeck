<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 云端功能用 AI 的单独同意框（dev-board#2650）：由 services/cloudAiConsent.js 在第一次用到时叫出来。两个选择一样重。 -->
<template>
  <Teleport to="body">
    <div v-if="request" class="cloud-consent-overlay awd-scrim" v-awd-modal="close" @click.self="close">
      <section class="cloud-consent-dialog" role="dialog" aria-modal="true" :aria-label="$t('cloudConsent.title')" tabindex="-1">
        <CloudAiConsentCard :blocked="request.blocked" @answered="finish" />
      </section>
    </div>
  </Teleport>
</template>

<script>
import CloudAiConsentCard from './CloudAiConsentCard.vue'
import { ACCOUNT_CHANGED_EVENT } from '@/utils/requireAccount.js'
import { CLOUD_CONSENT_ASK_EVENT, cloudConsent } from '@/services/cloudAiConsent.js'

export default {
  name: 'CloudAiConsentDialog',
  components: { CloudAiConsentCard },
  data: () => ({ request: null }),
  mounted() {
    uni.$on(CLOUD_CONSENT_ASK_EVENT, this.show)
    uni.$on(ACCOUNT_CHANGED_EVENT, this.close)   // 问的是上一个账户的人
    // 不出问题，只查一次：手机上说的「不」、上次没送到的「不」由本机后端趁这时转给另一台服务器
    cloudConsent().catch(() => {})
  },
  beforeUnmount() { uni.$off(CLOUD_CONSENT_ASK_EVENT, this.show); uni.$off(ACCOUNT_CHANGED_EVENT, this.close); this.finish(false) },
  methods: {
    show(request) { this.finish(false); this.request = request },
    // 点到框外不算回答：这次不用，下次用到再问
    close() { this.finish(false) },
    finish(agreed) { const request = this.request; this.request = null; if (request) request.done(agreed) },
  },
}
</script>

<style scoped>
.cloud-consent-overlay { position: fixed; inset: 0; z-index: 2200; display: flex; align-items: center; justify-content: center; padding: var(--awd-space-4); background: var(--awd-overlay); }
.cloud-consent-dialog { width: min(480px, 100%); max-height: 85vh; overflow: auto; box-sizing: border-box; --cloud-consent-pad: var(--awd-space-6); padding: var(--cloud-consent-pad); border: 1px solid var(--awd-border); border-radius: var(--awd-radius-dialog); background: var(--awd-surface); box-shadow: var(--awd-shadow-lg); outline: none; }
/* 放得很大时（最小窗口 500% 只剩约 150×100）：留白让给标题，标题和「同意」才能同时放得下 */
@media (max-width: 320px), (max-height: 240px) {
  .cloud-consent-overlay { padding: 2px; }
  .cloud-consent-dialog { --cloud-consent-pad: 4px; max-height: 100%; }
}
</style>
