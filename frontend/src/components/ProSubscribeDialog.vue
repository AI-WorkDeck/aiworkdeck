<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<template>
  <div v-if="visible && plan" class="awd-mask awd-scrim" v-awd-modal="close" @click.self="close">
    <div class="awd-dialog pro-dialog">
      <div class="awd-header">
        <span class="awd-title">{{ plan.name }}</span>
      </div>
      <div class="awd-body">
        <span v-if="bqtOnly" class="pro-hint">{{ $t('admin.bqtPayInApp') }}</span>
        <div v-else class="pro-wrap">
          <div v-if="pro" class="pro-price-box">
            <span class="pro-price-main">{{ $t('prices.proPrice', { price: pro.intro || pro.standard }) }}</span>
            <span v-if="pro.intro" class="pro-price-note">{{ $t('prices.proTerms', pro) }}</span>
            <span class="pro-price-note">{{ $t('prices.noRenewal') }}</span>
          </div>

          <div v-if="includes.aiUse || includes.storage" class="pro-benefits">
            <span v-if="includes.aiUse" class="pro-benefit-item">{{ $t(includes.aiUse.weekly ? 'prices.aiUse' : 'prices.aiUseNoWeek', includes.aiUse) }}</span>
            <span v-if="includes.storage" class="pro-benefit-item">{{ $t('prices.storage', { size: includes.storage }) }}</span>
          </div>

          <span v-if="!isCnSite" class="pro-hint">{{ $t('admin.proSubscribeIntlNote') }}</span>
          <div v-else-if="loading" class="pro-state-wrap">
            <div class="pro-waiting-dot"></div>
            <span class="pro-waiting">{{ $t('admin.rechargeSubmitting') }}</span>
          </div>
          <div v-else-if="errorMsg" class="pro-error-wrap">
            <span class="pro-error">{{ errorMsg }}</span>
            <component :is="'button'" type="button" class="awd-btn awd-btn-primary pro-retry-btn" @click="startOrder">{{ $t('common.retry') }}</component>
          </div>
          <div v-else-if="step === 'qrcode'" class="pro-qr-wrap">
            <div class="pro-qr-frame">
              <img v-if="qrDataUrl" :src="qrDataUrl" class="pro-qr" />
            </div>
            <span class="pro-qr-hint">{{ $t('admin.proSubscribeQrHint', { amount: amountText }) }}</span>
            <div class="pro-state-wrap">
              <div v-if="!pollTimedOut" class="pro-waiting-dot"></div>
              <span class="pro-waiting">{{ pollHint }}</span>
            </div>
          </div>
          <div v-else-if="step === 'redirect'" class="pro-qr-wrap">
            <span class="pro-qr-hint">{{ $t('admin.rechargeRedirectHint', { amount: amountText }) }}</span>
            <div class="pro-state-wrap">
              <div v-if="!pollTimedOut" class="pro-waiting-dot"></div>
              <span class="pro-waiting">{{ pollHint }}</span>
            </div>
          </div>
        </div>
      </div>
      <div class="awd-footer">
        <component
          :is="'button'"
          v-if="!bqtOnly"
          type="button"
          class="awd-btn awd-btn-secondary"
          @click="openWebsiteAccount"
        >{{ isCnSite ? $t('admin.proSubscribeOpenWeb') : $t('admin.subscriptionManage') }}</component>
        <component :is="'button'" type="button" class="awd-btn awd-btn-secondary" @click="close">{{ $t('common.close') }}</component>
      </div>
    </div>
  </div>
</template>

<script>
// Standalone dialog mounted on document.body via requireSubscription: use native HTML tags and @click.
// Buttons are <component :is="'button'">: uni-h5 rewrites a literal button tag into the styled uni-button
// (block, 18px, line-height 2.56, auto side margins), which split the footer apart.
import { createAccountSubscriptionOrder, getRechargeStatus, getAccountBalance, getPlatformPrices, getCloudAccountGeneration } from '@/services/api.js'
import { planOf } from '@/utils/offers.js'
import { isBqtBillingLine } from '@/utils/bqtBilling.js'
import { activeSite, loadSiteLinks, accountPageUrl } from '@/utils/siteLinks.js'
import { openExternalUrl } from '@/utils/externalLink.js'
import { amount, proPrices, proIncludes } from '@/utils/prices.js'
import { refreshEntitlements } from '@/composables/useEntitlement.js'

const POLL_INTERVAL_MS = 3000
const POLL_MAX_MS = 5 * 60 * 1000

export default {
  name: 'ProSubscribeDialog',
  props: {
    visible: { type: Boolean, default: false },
  },
  emits: ['update:visible', 'subscribed'],
  data() {
    return {
      loading: false,
      bqtOnly: false,
      step: 'idle', // idle | qrcode | redirect
      skuId: '',
      amountCents: 0,
      prices: null,
      balance: null,
      qrDataUrl: '',
      outTradeNo: '',
      errorMsg: '',
      pollTimedOut: false,
    }
  },
  computed: {
    /** The site in use, '' until it is known: then there is no window, price or order. */
    site() {
      return activeSite()
    },
    plan() {
      return planOf(this.site, this.$t, this.$i18n.locale)
    },
    isCnSite() {
      return this.site === 'cn'
    },
    pro() {
      return proPrices(this.balance, this.site)
    },
    includes() {
      return proIncludes(this.prices, this.site)
    },
    amountText() {
      return amount(this.amountCents, this.site)
    },
    pollHint() {
      return this.pollTimedOut ? this.$t('admin.rechargeTimeout') : this.$t('admin.rechargeWaiting')
    },
  },
  watch: {
    site(now) {
      // An order belongs to the site it was made on. (From unknown to known initAndStart goes on by itself.)
      if (now && this.visible && this.lastSite && now !== this.lastSite) this.initAndStart()
      if (now) this.lastSite = now
    },
    visible: {
      immediate: true,
      handler(v) {
        if (v) {
          this.initAndStart()
        } else {
          this.stopPolling()
        }
      },
    },
  },
  beforeUnmount() {
    this.stopPolling()
  },
  methods: {
    /** Whether an answer still belongs here: the same opening, site and account it was asked for. */
    askedNow() {
      const { site, _opening: opening } = this, account = getCloudAccountGeneration()
      return () => this.visible && opening === this._opening && site === this.site && account === getCloudAccountGeneration()
    },
    resetState() {
      this._opening = (this._opening || 0) + 1
      this.stopPolling()
      this.loading = false
      this.bqtOnly = false
      this.step = 'idle'
      this.skuId = ''
      this.amountCents = 0
      this.prices = null
      this.balance = null
      this.qrDataUrl = ''
      this.outTradeNo = ''
      this.errorMsg = ''
      this.pollTimedOut = false
    },
    async initAndStart() {
      this.resetState()
      const { _opening: opening } = this
      await loadSiteLinks()
      if (!this.visible || opening !== this._opening) return
      if (!this.site) {
        uni.showToast({ title: this.$t('admin.proSubscribeFailed'), icon: 'none' })
        this.close()
        return
      }
      if (!this.plan) return this.close() // this site sells no plan
      this.lastSite = this.site
      const current = this.askedNow()
      this.loadPrices()
      try {
        const balance = await getAccountBalance({ fresh: true })
        if (current()) {
          this.balance = balance
          this.bqtOnly = isBqtBillingLine(balance)
        }
      } catch (e) {
        // Proceed cleanly; server validates eligibility if reached.
      }
      if (!this.visible || opening !== this._opening) return
      // Another site or account meanwhile: ask again for that one before any order.
      if (!current()) return this.initAndStart()
      if (this.bqtOnly || !this.isCnSite) return
      await this.startOrder()
    },
    async loadPrices() {
      const current = this.askedNow()
      try {
        const prices = await getPlatformPrices()
        if (current()) this.prices = prices
      } catch (e) {
        // 没有回答就不显示这些数字
      }
    },
    async startOrder() {
      if (this.loading || this.bqtOnly || !this.isCnSite) return
      this.stopPolling()
      this.loading = true
      this.errorMsg = ''
      this.qrDataUrl = ''
      this.outTradeNo = ''
      this.pollTimedOut = false
      const { _opening: opening } = this, current = this.askedNow()
      try {
        const res = await createAccountSubscriptionOrder()
        if (!current()) return
        // 图画出来要等：每次等完都要还是这一次打开、这个账户、这张订单
        this._order = res
        const mine = () => current() && this._order === res
        // 下单时后端又问过一次官网（首次价可能刚好用完），以那一次的价格为准
        if (res && res.introOffer) this.balance = { subscription: { introOffer: res.introOffer } }
        if (res && res.skuId) this.skuId = String(res.skuId)
        if (res && typeof res.amount === 'number' && Number.isFinite(res.amount)) {
          this.amountCents = res.amount
        }
        this.outTradeNo = (res && res.outTradeNo) || ''
        if (res && res.present === 'redirect' && res.redirectUrl) {
          this.step = 'redirect'
          openExternalUrl(res.redirectUrl)
        } else {
          const qrCode = res && res.qrCode
          const codeUrl = res && res.codeUrl
          let picture = ''
          if (qrCode && String(qrCode).startsWith('data:')) {
            picture = qrCode
          } else if (codeUrl || qrCode) {
            const QRCode = (await import('qrcode')).default
            if (!mine()) return
            picture = await QRCode.toDataURL(String(codeUrl || qrCode), { margin: 1, width: 200 })
          }
          if (!mine()) return
          this.qrDataUrl = picture
          this.step = 'qrcode'
        }
        if (this.outTradeNo) this.startPolling()
      } catch (e) {
        if (current()) this.errorMsg = (e && e.message) || this.$t('admin.proSubscribeFailed')
      } finally {
        if (opening === this._opening) this.loading = false
      }
    },
    startPolling() {
      this.stopPolling()
      this.pollTimedOut = false
      this._pollStartedAt = Date.now()
      this._pollTimer = setInterval(() => this.pollOnce(), POLL_INTERVAL_MS)
    },
    async pollOnce() {
      const asked = this.outTradeNo, still = this.askedNow(), current = () => still() && asked === this.outTradeNo
      if (Date.now() - this._pollStartedAt > POLL_MAX_MS) {
        this.stopPolling()
        this.pollTimedOut = true
        return
      }
      try {
        const res = await getRechargeStatus(asked)
        if (!current()) return
        const order = res && res.order
        if (order && order.status === 'paid') {
          this.stopPolling()
          try { await refreshEntitlements(true) } catch (e) { /* best-effort */ }
          uni.$emit('awd:wallet-refresh')
          uni.$emit('awd:entitlements-changed', { source: 'subscription' })
          if (!current()) return
          uni.showToast({ title: this.plan.success, icon: 'success' })
          this.$emit('subscribed', { skuId: this.skuId, outTradeNo: this.outTradeNo })
          this.close()
        }
      } catch (e) {
        // Keep polling on transient failures until timeout.
      }
    },
    stopPolling() {
      if (this._pollTimer) {
        clearInterval(this._pollTimer)
        this._pollTimer = null
      }
    },
    openWebsiteAccount() {
      openExternalUrl(accountPageUrl())
    },
    close() {
      this.stopPolling()
      this.$emit('update:visible', false)
    },
  },
}
</script>

<style scoped>
.awd-mask {
  position: fixed; inset: 0; z-index: 9980;
  display: flex; align-items: center; justify-content: center;
  padding: 16px; box-sizing: border-box;
  background: var(--awd-overlay);
  -webkit-backdrop-filter: blur(var(--awd-blur-dialog)); backdrop-filter: blur(var(--awd-blur-dialog));
}
.awd-dialog {
  width: 440px; max-width: calc(100vw - 32px); max-height: calc(100vh - 64px);
  display: flex; flex-direction: column;
  background: var(--awd-surface); color: var(--awd-text);
  border-radius: var(--awd-radius-dialog); overflow: hidden;
  box-shadow: var(--awd-shadow-lg);
}
.awd-header { padding: 20px 24px 14px; border-bottom: 1px solid var(--awd-border); }
.awd-title {
  font-family: var(--awd-font-sans);
  font-size: var(--awd-font-size-title);
  font-weight: 600;
  line-height: 1.35;
  color: var(--awd-text);
}
.awd-body { padding: 18px 24px; overflow-y: auto; flex: 1; }
.pro-wrap { display: flex; flex-direction: column; gap: 14px; }
.pro-price-box {
  padding: 12px 14px;
  border-radius: var(--awd-radius-md);
  background: var(--awd-surface-2);
  border: 1px solid var(--awd-border);
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.pro-price-main {
  font-family: var(--awd-font-sans);
  font-size: 24px;
  font-weight: 700;
  line-height: 1.1;
  color: var(--awd-accent-text);
  font-variant-numeric: tabular-nums;
}
.pro-price-note {
  font-family: var(--awd-font-sans);
  font-size: var(--awd-panel-fs);
  line-height: var(--awd-line-height-ui);
  color: var(--awd-text-2);
}
.pro-benefits {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.pro-benefit-item {
  font-family: var(--awd-font-sans);
  font-size: var(--awd-font-size-body);
  line-height: var(--awd-line-height-ui);
  color: var(--awd-text);
}
.pro-qr-wrap, .pro-error-wrap {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 10px;
  padding-top: 4px;
}
.pro-qr-frame {
  padding: 10px;
  background: var(--awd-surface);
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-dialog);
  box-shadow: var(--awd-shadow-md);
}
.pro-qr { width: 168px; height: 168px; display: block; }
.pro-qr-hint, .pro-hint {
  font-family: var(--awd-font-sans);
  font-size: var(--awd-font-size-body);
  line-height: var(--awd-line-height-ui);
  color: var(--awd-text);
  text-align: center;
}
.pro-state-wrap { display: flex; align-items: center; justify-content: center; gap: 6px; padding: 6px 0; }
.pro-waiting-dot {
  width: 6px; height: 6px; border-radius: 50%; background: var(--awd-mint);
  animation: pro-pulse 1.2s ease-in-out infinite;
}
@keyframes pro-pulse {
  0%, 100% { opacity: .35; transform: scale(.85); }
  50% { opacity: 1; transform: scale(1); }
}
.pro-waiting {
  font-family: var(--awd-font-sans);
  font-size: var(--awd-panel-fs);
  color: var(--awd-info-text);
}
.pro-error {
  font-family: var(--awd-font-sans);
  font-size: var(--awd-font-size-body);
  color: var(--awd-danger-text);
  text-align: center;
}
.pro-retry-btn { margin-top: 4px; }
.awd-footer {
  display: flex; flex-wrap: wrap; justify-content: flex-end; gap: 10px;
  padding: 14px 24px 18px; border-top: 1px solid var(--awd-border);
}
/* 长语种（如 de-DE「Abo und Guthaben-Ausgaben verwalten」）在 360px 宽下换行，不再撑出弹窗 */
.awd-btn {
  height: auto; min-height: var(--awd-control-height); min-width: 88px; max-width: 100%; box-sizing: border-box;
  padding: 6px 16px; margin: 0; border: 1px solid transparent; border-radius: var(--awd-radius-md);
  font-family: var(--awd-font-sans);
  font-size: var(--awd-font-size-body);
  font-weight: 500;
  line-height: 1.3;
  text-align: center; white-space: normal;
  cursor: pointer; transition: background .15s ease, border-color .15s ease;
}
.awd-btn-primary { background: var(--awd-accent); color: var(--awd-text-on-accent); }
.awd-btn-primary:hover { background: var(--awd-accent-hover); }
.awd-btn-secondary { background: transparent; color: var(--awd-text); border-color: var(--awd-border); }
.awd-btn-secondary:hover { background: var(--awd-surface-2); }

@media (prefers-reduced-motion: reduce) {
  .pro-waiting-dot { animation: none; }
}
</style>
