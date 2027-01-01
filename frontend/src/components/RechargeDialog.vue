<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<template>
  <div v-if="visible && presetCents.length" class="awd-mask awd-scrim" v-awd-modal="close" @click.self="close">
    <div class="awd-dialog recharge-dialog">
      <div class="awd-header recharge-header">
        <span class="awd-title">{{ $t('admin.rechargeTitle') }}</span>
        <span class="recharge-subtitle">{{ $t('prices.desc') }}</span>
      </div>
      <div class="awd-body">
        <!-- 包晴天积分通道：余额由包晴天积分折算，只能在包晴天 App 充值/续费 -->
        <!-- 包晴天还有积分但会员不可用：先告诉用户开会员就能用积分，本站充值照常 -->
        <span v-if="!bqtOnly && bqtRenewPoints" class="recharge-hint">{{ $t('admin.bqtRenewRechargeNote', { points: bqtRenewPoints }) }}</span>
        <span v-if="bqtOnly" class="recharge-hint">{{ $t('admin.bqtRechargeNote') }}</span>
        <!-- 步骤一：选金额 -->
        <template v-else-if="step === 'pick'">
          <span class="recharge-label">{{ $t('admin.rechargeAmountLabel') }}</span>
          <div class="recharge-presets">
            <div
              v-for="cents in presetCents"
              :key="cents"
              class="recharge-preset"
              :class="{ checked: selectedCents === cents && !customInput.trim() }"
              @click="pickPreset(cents)"
            >
              <span class="recharge-preset-cur">{{ currencySymbol }}</span>
              <span class="recharge-preset-text">{{ amount(cents, site).slice(1) }}</span>
            </div>
          </div>
          <span class="recharge-label recharge-custom-label">{{ $t('admin.rechargeCustomLabel') }}</span>
          <div class="recharge-custom-row" :class="{ filled: customInput.trim() }">
            <span class="recharge-custom-prefix">{{ currencySymbol }}</span>
            <component
              :is="'input'"
              :value="customInput"
              @input="customInput = $event.target.value"
              class="recharge-custom-input"
              type="text"
              inputmode="decimal"
              :placeholder="$t('admin.rechargeCustomPlaceholder')"
            />
          </div>
          <span v-if="inputError" class="recharge-error">{{ inputError }}</span>
          <div v-if="counts.length" class="recharge-lines">
            <span v-for="line in counts" :key="line.text" class="recharge-line">{{ $t('prices.' + line.text, { amount: line.amount, count: line.count }) }}</span>
          </div>
          <div v-if="rows.length" class="recharge-prices">
            <span class="recharge-label">{{ $t('prices.listTitle') }}</span>
            <div v-for="row in rows" :key="row.label" class="recharge-price-row">
              <span>{{ $t('prices.' + row.label) }}</span>
              <span class="recharge-price">{{ $t('prices.' + row.unit, { price: row.from ? $t('prices.from', { price: row.price }) : row.price }) }}</span>
            </div>
            <span v-if="!isCnSite" class="recharge-line">{{ $t('prices.rounded') }}</span>
          </div>
          <!-- component :is 'button'：uni-h5 会把模板里的 button 标签换成自带样式的 uni-button -->
          <div v-if="isCnSite && plan" class="recharge-pro-upsell">
            <div class="recharge-pro-upsell-text">
              <span class="recharge-pro-title">{{ plan.offer }}</span>
              <span v-if="aiUse">{{ $t(aiUse.weekly ? 'prices.aiUse' : 'prices.aiUseNoWeek', aiUse) }}</span>
              <span v-if="pro && pro.intro">{{ $t('prices.proTerms', pro) }}</span>
              <span v-else-if="pro">{{ $t('prices.proPrice', { price: pro.standard }) }}</span>
            </div>
            <component :is="'button'" type="button" class="recharge-pro-upsell-btn" @click="openProSubscribe">{{ plan.cta }}</component>
          </div>
        </template>

        <!-- 步骤二 A：站内二维码（微信站） -->
        <template v-else-if="step === 'qrcode'">
          <div class="recharge-qr-wrap">
            <div class="recharge-qr-frame">
              <img v-if="qrDataUrl" :src="qrDataUrl" class="recharge-qr" />
            </div>
            <span class="recharge-hint">{{ $t('admin.rechargeQrHint', { amount: amountText }) }}</span>
            <div class="recharge-waiting-row">
              <div v-if="!pollTimedOut" class="recharge-waiting-dot"></div>
              <span class="recharge-waiting">{{ pollHint }}</span>
            </div>
          </div>
        </template>

        <!-- 步骤二 B：外跳浏览器（Stripe 站） -->
        <template v-else-if="step === 'redirect'">
          <div class="recharge-qr-wrap">
            <span class="recharge-hint">{{ $t('admin.rechargeRedirectHint', { amount: amountText }) }}</span>
            <div class="recharge-waiting-row">
              <div v-if="!pollTimedOut" class="recharge-waiting-dot"></div>
              <span class="recharge-waiting">{{ pollHint }}</span>
            </div>
          </div>
        </template>
      </div>
      <div class="awd-footer">
        <div class="awd-btn awd-btn-secondary" @click="close">{{ $t('common.close') }}</div>
        <div
          v-if="step === 'pick' && !bqtOnly"
          class="awd-btn awd-btn-primary"
          :class="{ 'awd-btn-disabled': submitting }"
          @click="submit"
        >{{ submitLabel }}</div>
      </div>
    </div>
  </div>
</template>

<script>
import { errorText } from '@/utils/errorToast.js'
// Also mounted as a standalone app by requireRecharge: use native elements and click/input events.
// 充值弹窗（dev-board#184）：档位按站点取品牌的 pricing.json（与官网同一份）+ 自定义金额；
// 价格与「大约够做什么」来自官网，取不到就不显示（dev-board#2827）；微信站站内渲染二维码，Stripe 站外跳浏览器。
// 两种形态都轮询 getRechargeStatus，paid 即成功。
//
// 轮询清理红线（本仓踩过：Stripe 回跳轮询被 cleanup 掐死）：定时器句柄存在组件实例上，
// beforeUnmount 与「关闭弹窗」都只清**自己的**定时器，不写任何全局 [open] 态互斥逻辑。
import { createAccountRecharge, getRechargeStatus, getAccountBalance, getPlatformPrices, getCloudAccountGeneration } from '@/services/api.js'
import { planOf, topUpAmounts } from '@/utils/offers.js'
import { isBqtBillingLine, bqtMemberView } from '@/utils/bqtBilling.js'
import { activeSite, loadSiteLinks } from '@/utils/siteLinks.js'
import { openExternalUrl } from '@/utils/externalLink.js'
import { amount, priceRows, topUpCounts, proPrices, proIncludes } from '@/utils/prices.js'

const DEFAULT_CN = 5000
// 自定义金额上限：1 万元（与后端 RECHARGE_MAX_CENTS 同）
const MAX_YUAN = 10000
// 轮询：3 秒一次，上限 5 分钟
const POLL_INTERVAL_MS = 3000
const POLL_MAX_MS = 5 * 60 * 1000

export default {
  name: 'RechargeDialog',
  props: {
    visible: { type: Boolean, default: false },
  },
  emits: ['update:visible'],
  data() {
    return {
      step: 'pick', // pick | qrcode | redirect
      selectedCents: 0,
      customInput: '',
      inputError: '',
      submitting: false,
      qrDataUrl: '',
      outTradeNo: '',
      amountCents: 0,
      pollTimedOut: false,
      bqtOnly: false,
      bqtRenewPoints: '',
      prices: null,
      balance: null,
    }
  },
  computed: {
    /** 正在使用的站点；没查到之前整个弹窗不出，换站后档位与币种跟着换 */
    site() {
      return activeSite()
    },
    isCnSite() {
      return this.site === 'cn'
    },
    currencySymbol() {
      return this.isCnSite ? '¥' : '$'
    },
    presetCents() {
      return topUpAmounts(this.site)
    },
    /** 套餐只在国内站能在应用内开通 */
    plan() {
      return this.isCnSite ? planOf('cn', this.$t, this.$i18n.locale) : null
    },
    /** 当前选中或填写的金额；填得不对时为 0 */
    chosenCents() {
      return this.customInput.trim() ? this.parseCustomCents(this.customInput) || 0 : this.selectedCents
    },
    counts() {
      return topUpCounts(this.prices, this.site, this.chosenCents)
    },
    rows() {
      return priceRows(this.prices, this.site)
    },
    pro() {
      return proPrices(this.balance, this.site)
    },
    aiUse() {
      return proIncludes(this.prices, this.site).aiUse
    },
    amountText() {
      return this.currencySymbol + (this.amountCents / 100).toFixed(2)
    },
    pollHint() {
      return this.pollTimedOut
        ? this.$t('admin.rechargeTimeout')
        : this.$t('admin.rechargeWaiting')
    },
    /** 主按钮带上当前金额（自定义金额非法时退回不带金额的文案，错误提示交给 submit）。 */
    submitLabel() {
      if (this.submitting) return this.$t('admin.rechargeSubmitting')
      if (!this.chosenCents) return this.$t('admin.rechargeSubmit')
      return this.$t('admin.rechargeSubmit') + ' ' + amount(this.chosenCents, this.site)
    },
  },
  watch: {
    site(now) {
      // 换了站，上一站选的金额与已下的单都不算数
      if (now && this.visible && !this.presetCents.length) this.close() // nothing is sold there
      else if (now && this.visible) {
        this.resetState()
        this.checkBillingLine()
        this.loadPrices()
      }
    },
    visible: {
      immediate: true,
      handler(v) {
        if (v) {
          this.resetState()
          this.checkBillingLine()
          this.loadPrices()
          this.requireSite()
        } else {
          // 弹窗被宿主关掉（v-model）也要停轮询——只清自己的定时器
          this.stopPolling()
        }
      },
    },
  },
  beforeUnmount() {
    this.stopPolling()
  },
  methods: {
    amount,
    /** 站点查不到就说明原因并关掉，不猜一个站点来定价。 */
    async requireSite() {
      await loadSiteLinks()
      if (!this.visible || this.presetCents.length) return
      if (this.site) return this.close()
      uni.showToast({ title: this.$t('admin.rechargeCreateFailed'), icon: 'none' })
      this.close()
    },
    /** Whether an answer still belongs here: the same opening, site and account it was asked for. */
    askedNow() {
      const { site, _opening: opening } = this, account = getCloudAccountGeneration()
      return () => this.visible && opening === this._opening && site === this.site && account === getCloudAccountGeneration()
    },
    resetState() {
      this._opening = (this._opening || 0) + 1
      this.stopPolling()
      this.bqtOnly = false
      this.bqtRenewPoints = ''
      this.step = 'pick'
      this.selectedCents = this.isCnSite && this.presetCents.includes(DEFAULT_CN) ? DEFAULT_CN : this.presetCents[0]
      this.prices = null
      this.balance = null
      this.customInput = ''
      this.inputError = ''
      this.submitting = false
      this.qrDataUrl = ''
      this.outTradeNo = ''
      this.amountCents = 0
      this.pollTimedOut = false
    },
    // 包晴天积分通道的账户不在本应用充值：打开时问一次余额端点（后端带缓存），
    // 失败或旧后端没有 billingLine 就保持原有充值流程
    async checkBillingLine() {
      const current = this.askedNow()
      try {
        const balance = await getAccountBalance({ fresh: true })
        if (!current()) return
        this.balance = balance
        this.bqtOnly = isBqtBillingLine(balance)
        const member = bqtMemberView(balance && balance.bqtMember)
        this.bqtRenewPoints = member && member.guidance === 'renew' ? member.points : ''
      } catch (e) {
        // 查不到不改变原有行为
      }
    },
    async loadPrices() {
      const current = this.askedNow()
      try {
        const prices = await getPlatformPrices()
        if (current()) this.prices = prices
      } catch (e) {
        // 没有回答就不显示价格，充值照常
      }
    },
    pickPreset(cents) {
      this.selectedCents = cents
      this.customInput = ''
      this.inputError = ''
    },
    /** 自定义金额（元）→ 分。正数、最多两位小数、不超过 1 万元；非法返回 null。 */
    parseCustomCents(raw) {
      const s = String(raw || '').trim()
      if (!s) return null
      if (!/^\d+(\.\d{1,2})?$/.test(s)) return null
      const [whole, part = ''] = s.split('.')
      const cents = Number(whole) * 100 + Number(part.padEnd(2, '0'))
      return cents > 0 && cents <= MAX_YUAN * 100 ? cents : null
    },
    async submit() {
      if (this.submitting || this.bqtOnly) return
      let cents = this.selectedCents
      if (this.customInput.trim()) {
        const parsed = this.parseCustomCents(this.customInput)
        if (parsed == null) {
          this.inputError = this.$t('admin.rechargeInvalidAmount')
          return
        }
        cents = parsed
      }
      if (!cents) {
        this.inputError = this.$t('admin.rechargeInvalidAmount')
        return
      }
      this.inputError = ''
      this.submitting = true
      const { _opening: opening } = this, current = this.askedNow()
      try {
        const res = await createAccountRecharge(cents)
        // Closed (Esc / mask / Close) while the order was being created: don't open the pay page
        // or start polling behind a closed dialog (same guard as ProSubscribeDialog / PluginSubscribeDialog).
        // Opened again, another site or account meanwhile: this order belongs to the one before.
        if (!current()) return
        // 图画出来要等：每次等完都要还是这一次打开、这个账户、这张订单
        this._order = res
        const mine = () => current() && this._order === res
        this.amountCents = (res && res.amount) || cents
        this.outTradeNo = (res && res.outTradeNo) || ''
        if (res && res.present === 'redirect' && res.redirectUrl) {
          this.step = 'redirect'
          openExternalUrl(res.redirectUrl)
        } else {
          // 微信站：codeUrl（weixin:// 支付串）优先转二维码；官网也可能直接给
          // qrCode（已是 dataURL 图片），有现成图片就直接用
          const qrCode = res && res.qrCode
          const codeUrl = res && res.codeUrl
          let picture = ''
          if (qrCode && String(qrCode).startsWith('data:')) {
            picture = qrCode
          } else if (codeUrl || qrCode) {
            // qrcode 库懒加载（照 PersonalSettingsPanel TOTP 的用法），主包不背这个体积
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
        if (current()) uni.showToast({ title: errorText(e, this.$t('admin.rechargeCreateFailed')), icon: 'none' })
      } finally {
        if (opening === this._opening) this.submitting = false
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
          uni.showToast({ title: this.$t('admin.rechargePaid'), icon: 'success' })
          // 余额变了：顶栏 chip 与账户面板都订着这个事件
          uni.$emit('awd:wallet-refresh')
          this.close()
        }
      } catch (e) {
        // 单次查询失败不终止轮询（网络抖动 / 官网慢），超时上限兜底
      }
    },
    stopPolling() {
      if (this._pollTimer) {
        clearInterval(this._pollTimer)
        this._pollTimer = null
      }
    },
    openProSubscribe() {
      this.close()
      import('@/utils/requireAccount.js').then(({ requireSubscription }) => requireSubscription()).catch(() => {})
    },
    close() {
      this.stopPolling()
      this.$emit('update:visible', false)
    },
  },
}
</script>

<style scoped>
/* 视觉对齐 AwdDialog.vue（dev-board#849）的 mask/panel/按钮令牌与间距——
   同一套弹窗质感，两处各自 scoped 不合并成一个组件。
   dev-board#890：单位统一改用 px（本仓 uni-h5 rpx 恒按 375 设计宽换算，
   1rpx=0.5px；rpx 混着写在这个弹窗上正是自定义金额输入框被裁掉的病灶之一，
   见 .recharge-custom-input 的说明）。 */
.awd-mask {
  position: fixed; inset: 0; z-index: 9980;
  display: flex; align-items: center; justify-content: center;
  padding: 16px; box-sizing: border-box;
  background: var(--awd-overlay);
  -webkit-backdrop-filter: blur(var(--awd-blur-dialog)); backdrop-filter: blur(var(--awd-blur-dialog));
}
.awd-dialog {
  width: 420px; max-width: calc(100vw - 32px); max-height: calc(100vh - 64px);
  display: flex; flex-direction: column;
  background: var(--awd-surface); color: var(--awd-text);
  border-radius: var(--awd-radius-dialog); overflow: hidden;
  box-shadow: var(--awd-shadow-lg);
}
.awd-header { padding: 22px 24px 16px; border-bottom: 1px solid var(--awd-border); }
.recharge-header { display: flex; flex-direction: column; gap: 4px; }
.awd-title {
  font-family: var(--awd-font-sans);
  font-size: var(--awd-font-size-title);
  font-weight: 600;
  line-height: 1.35;
  letter-spacing: -0.01em;
  color: var(--awd-text);
}
.recharge-subtitle {
  font-family: var(--awd-font-sans);
  font-size: var(--awd-font-size-body);
  line-height: var(--awd-line-height-ui);
  color: var(--awd-text-2);
}
.awd-body { padding: 20px 24px; overflow-y: auto; flex: 1; }
.awd-footer {
  display: flex; justify-content: flex-end; gap: 10px;
  padding: 16px 24px 20px; border-top: 1px solid var(--awd-border);
}
.awd-btn {
  height: var(--awd-control-height); min-width: 88px; box-sizing: border-box;
  padding: 0 18px; border: 1px solid transparent; border-radius: var(--awd-radius-md);
  font-family: var(--awd-font-sans);
  font-size: var(--awd-font-size-body);
  font-weight: 500;
  line-height: var(--awd-control-height);
  text-align: center; white-space: nowrap;
  cursor: pointer; transition: background .15s ease, border-color .15s ease;
}
.awd-btn-primary { background: var(--awd-accent); color: var(--awd-text-on-accent); }
.awd-btn-primary:hover { background: var(--awd-accent-hover); }
.awd-btn-secondary { background: transparent; color: var(--awd-text); border-color: var(--awd-border); }
.awd-btn-secondary:hover { background: var(--awd-surface-2); }
.awd-btn-disabled { opacity: .4; pointer-events: none; }

.recharge-label {
  font-family: var(--awd-font-sans);
  font-size: var(--awd-font-size-body);
  line-height: var(--awd-line-height-ui);
  color: var(--awd-text-2);
}
.recharge-presets { display: flex; gap: 10px; margin: 10px 0 18px; }
.recharge-preset {
  flex: 1; display: flex; align-items: baseline; justify-content: center; gap: 2px;
  padding: 16px 0; border: 1.5px solid var(--awd-border); border-radius: var(--awd-radius-md); cursor: pointer;
  transition: border-color .15s ease, background .15s ease, box-shadow .15s ease;
}
.recharge-preset:hover { border-color: var(--awd-mint); }
.recharge-preset.checked {
  border-color: var(--awd-accent); background: var(--awd-accent-soft);
  box-shadow: 0 0 0 1px var(--awd-accent) inset;
}
.recharge-preset-cur {
  font-family: var(--awd-font-sans);
  font-size: var(--awd-font-size-body);
  font-weight: 600;
  color: var(--awd-accent-text);
}
.recharge-preset-text {
  font-family: var(--awd-font-sans);
  font-size: 1.6em;
  font-weight: 700;
  color: var(--awd-accent-text);
  font-variant-numeric: tabular-nums;
}
.recharge-custom-label { display: block; margin-bottom: 6px; }
.recharge-custom-row {
  display: flex; align-items: center; gap: 6px;
  height: var(--awd-control-height); box-sizing: border-box; padding: 0 12px;
  border: 1.5px solid var(--awd-border); border-radius: var(--awd-radius-md);
  transition: border-color .15s ease;
}
.recharge-custom-row:focus-within, .recharge-custom-row.filled { border-color: var(--awd-accent); }
.recharge-custom-prefix {
  flex: none;
  font-family: var(--awd-font-sans);
  font-size: var(--awd-font-size-body);
  font-weight: 600;
  color: var(--awd-text-2);
}
.recharge-custom-row.filled .recharge-custom-prefix { color: var(--awd-accent-text); }
/* dev-board#890 根因：<input> 被 uni-h5 编译成 <uni-input> 宿主元素，
   @dcloudio/uni-components/style/input.css 给 uni-input 写死
   `height:1.4em; min-height:1.4em; overflow:hidden`。旧样式把
   `box-sizing:border-box` + `padding:18rpx 0`（=9px 上下）也落在这同一个宿主上：
   18px padding 吃掉 21px 上下（10000 情形下宿主净高约 18.9px 已经 <18px padding），
   overflow:hidden 一裁，输入的数字只剩不到 1px 的细边，看起来就是一排灰点
   （已用真实浏览器复现：BEFORE 内容区仅 0.9px 高）。
   修法：把高度与内边距移到父级 `.recharge-custom-row`（普通 view，不受
   uni-input.css 影响）；这里只留 `flex:1` + `height:100%`——
   `.recharge-custom-input` 的类选择器 + scoped 属性选择器（specificity 0,2,0）
   本就压得过 `uni-input` 的类型选择器（0,0,1），height:100% 直接覆盖掉
   uni-input.css 的 1.4em，撑满 row 的 38px 高度，不再依赖 border-box 去抵消
   自身 padding。同时给数字一个明确的 color 与等宽数字，别再指望继承。 */
.recharge-custom-input {
  flex: 1; height: 100%;
  border: none; background: transparent;
  font-family: var(--awd-font-sans);
  font-size: var(--awd-font-size-body);
  color: var(--awd-text);
  font-variant-numeric: tabular-nums;
}
.recharge-error {
  display: block; margin-top: 6px;
  font-family: var(--awd-font-sans);
  font-size: var(--awd-panel-fs);
  color: var(--awd-danger-text);
}
.recharge-lines { display: flex; flex-direction: column; gap: 4px; margin-top: 12px; }
.recharge-line, .recharge-price-row {
  font-family: var(--awd-font-sans);
  font-size: var(--awd-panel-fs);
  line-height: var(--awd-line-height-ui);
  color: var(--awd-text-2);
}
.recharge-prices { display: flex; flex-direction: column; gap: 4px; margin-top: 14px; }
.recharge-price-row { display: flex; justify-content: space-between; gap: 12px; }
.recharge-price { color: var(--awd-text); font-variant-numeric: tabular-nums; }
.recharge-qr-wrap { display: flex; flex-direction: column; align-items: center; gap: 12px; padding: 8px 0 4px; }
.recharge-qr-frame {
  padding: 10px; background: var(--awd-surface); border: 1px solid var(--awd-border); border-radius: var(--awd-radius-dialog);
  box-shadow: var(--awd-shadow-md);
}
.recharge-qr { width: 170px; height: 170px; display: block; }
.recharge-hint {
  font-family: var(--awd-font-sans);
  font-size: var(--awd-font-size-body);
  line-height: var(--awd-line-height-ui);
  color: var(--awd-text); text-align: center;
}
.recharge-waiting-row { display: flex; align-items: center; gap: 6px; }
.recharge-waiting-dot {
  width: 6px; height: 6px; border-radius: 50%; background: var(--awd-mint);
  animation: recharge-pulse 1.2s ease-in-out infinite;
}
@keyframes recharge-pulse {
  0%, 100% { opacity: .35; transform: scale(.85); }
  50% { opacity: 1; transform: scale(1); }
}
.recharge-waiting {
  font-family: var(--awd-font-sans);
  font-size: var(--awd-panel-fs);
  color: var(--awd-info-text);
}
.recharge-pro-upsell {
  margin-top: 14px;
  padding: 10px 12px;
  border-radius: var(--awd-radius-md);
  background: var(--awd-accent-soft);
  border: 1px solid var(--awd-border);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}
.recharge-pro-upsell-text {
  flex: 1; display: flex; flex-direction: column; gap: 2px;
  font-family: var(--awd-font-sans);
  font-size: var(--awd-panel-fs);
  line-height: var(--awd-line-height-ui);
  color: var(--awd-text);
}
.recharge-pro-title { font-weight: 600; }
.recharge-pro-upsell-btn {
  flex: none;
  padding: 5px 10px;
  border: 1px solid var(--awd-accent);
  border-radius: var(--awd-radius-md);
  background: var(--awd-surface);
  color: var(--awd-accent-text);
  font-family: var(--awd-font-sans);
  font-size: var(--awd-panel-fs);
  font-weight: 600;
  cursor: pointer;
  white-space: nowrap;
}
.recharge-pro-upsell-btn:hover {
  background: var(--awd-surface-2);
}

@media (prefers-reduced-motion: reduce) {
  .recharge-waiting-dot { animation: none; }
}
</style>
