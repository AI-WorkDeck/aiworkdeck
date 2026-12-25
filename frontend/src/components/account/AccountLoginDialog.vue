<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!--
  登录卡（登录后置设计 2026-09-29 §5.1，dev-board#1046）。从 pages/unlock/unlock.vue 抽出，两处复用：

  - variant="dialog"：就地登录弹层。由 utils/requireAccount.js 在 <body> 下单独 createApp 挂载，
    需要账户的功能（AI、广场付费项、团队、手机同步、会议转写、平台服务）用到时才弹；
    成功 emit('success', 回包)、取消 emit('cancel')，调用方继续原动作，不 reLaunch、不刷新页面。
  - variant="page"：pages/unlock/unlock.vue 这个薄壳页的右侧卡片（直链与 e2e 形态断言用）。

  **标签选择不是风格问题**（同 FeedbackWidget.vue / AwdDialog.vue）：弹层形态挂在页面树之外的
  独立 app 上，uni 的 H5 编译器会把 button / input / textarea / image 改写成 uni 内置组件，
  而那些组件在独立 app 里根本不存在。所以一律 div / span / img，按钮与输入框写成
  `<component :is="'button'">` / `<component :is="'input'">` 拿真原生元素；事件用 @click 不用 @tap。
  v-model 在 `<component :is>` 上会被编译成组件 v-model（modelValue），所以输入框一律 :value + @input。

  站点分段控件、手机号/邮箱验证码、两枚同意勾选、语言切换、试用码/粘 Key（仅 trialCodeEnabled）
  的行为与原解锁页逐条一致，改动只有三处：加「暂不登录」出口；两项同意在提交前记下
  （utils/accountConsent.js，原 completeSetup 的那一半）；首启向导提交整段删掉（后端 DataInitializer 接管）。
-->
<template>
  <div :class="variant === 'dialog' ? 'awd-login-mask' : 'awd-login-inline'" v-awd-modal="variant === 'dialog' ? onEsc : false">
    <div
      ref="card"
      class="unlock-card"
      :class="{ 'is-dialog': variant === 'dialog' }"
      :role="variant === 'dialog' ? 'dialog' : null"
      :aria-modal="variant === 'dialog' ? 'true' : null"
      tabindex="-1"
    >
      <div v-if="variant === 'dialog'" class="awd-login-close" role="button" :title="$t('account.loginDialog.close')" @click="cancel">&#x2715;</div>

      <!-- Logo 图片自带产品名字标，下面不再重复写一行文字标题 -->
      <img class="unlock-logo" :class="{ 'awd-brand-logo': logo.recolour }" :src="logo.src" :alt="$t('common.productName')" />

      <!-- 弹层形态：顶部一句说明是哪个功能要账户 -->
      <div v-if="variant === 'dialog'" class="awd-login-reason" :role="reason === 'expired' ? 'alert' : undefined">{{ reasonText }}</div>

      <!-- 站点分段控件（2026-09-23 §2.2）。单站形态（multiSite=false）整个不渲染；被配置钉定时渲染但不可点。
           弹层形态不在顶部放分段控件，改成底部语言选择器旁的小下拉（.unlock-site-select，问题 g13，dev-board#1713）。 -->
      <div
        v-if="siteStatus.multiSite && variant !== 'dialog'"
        class="unlock-site-seg"
        :class="{ 'is-disabled': siteStatus.pinned, 'is-busy': siteBusy || rescueBusy }"
      >
        <span
          v-for="s in siteStatus.sites"
          :key="s.id"
          class="unlock-site-seg-item"
          :class="{ 'is-active': s.id === siteStatus.current }"
          role="button"
          @click="onSiteSegTap(s)"
        >{{ siteSegLabel(s) }}</span>
      </div>

      <!-- 大陆站：手机号/口令登录 与 包晴天律师扫码登录 顶部分段切换（dev-board#1665）。
           弹层形态用文字下划线标签（.unlock-mode-tabs），页面形态仍是药丸分段控件。 -->
      <div
        v-if="isPhoneSite && bqtScanEnabled && (mode === 'login' || mode === 'bqt')"
        :class="[variant === 'dialog' ? 'unlock-mode-tabs' : 'unlock-site-seg', { 'is-busy': submitBusy || sendingCode }]"
        :style="variant === 'dialog' ? null : 'margin-top: 8px; margin-bottom: 16px;'"
      >
        <component
          :is="'button'"
          type="button"
          :disabled="submitBusy || sendingCode"
          :class="[variant === 'dialog' ? 'unlock-mode-tab' : 'unlock-site-seg-item', { 'is-active': mode === 'login' }]"
          @click="switchMode('login')"
        >{{ $t('account.accountLoginTab') }}</component>
        <component
          :is="'button'"
          type="button"
          :disabled="submitBusy || sendingCode"
          :class="[variant === 'dialog' ? 'unlock-mode-tab' : 'unlock-site-seg-item', { 'is-active': mode === 'bqt' }]"
          @click="switchMode('bqt')"
        >{{ $t('account.bqtScanSwitch') }}</component>
      </div>

      <!-- 登录与注册是同一条链路（官网验证码端点「不存在即注册」）。用 v-show：
           人机验证控件挂在这块里，切到 Key 模式再切回来时 DOM 不能被销毁重建 -->
      <div v-show="mode === 'login'" class="unlock-main">
        <div class="unlock-title">{{ $t('onboarding.unlock.title') }}</div>
        <div class="unlock-desc">{{ $t(authFlow === 'setup' ? 'accountPassword.setupHint' : authFlow === 'reset' ? 'accountPassword.resetHint' : (isPhoneSite ? 'accountPassword.intro' : 'accountPassword.introEmail')) }}</div>
        <div v-if="planBanner && mode === 'login' && (authFlow === 'register' || authFlow === 'password')" class="unlock-promo">{{ planBanner }}</div>

        <div class="unlock-form">
          <!-- 标识符按站点取：cn 是手机号，intl 是邮箱。两个字段各自保留输入。 -->
          <div v-if="isPhoneSite" class="unlock-field-box">
            <span class="unlock-field-prefix">+86</span>
            <component
              :is="'input'"
              class="unlock-field"
              type="tel"
              inputmode="numeric"
              autocomplete="tel"
              :disabled="authFlow === 'setup' || submitBusy || sendingCode"
              :value="phone"
              :placeholder="$t('onboarding.unlock.phonePlaceholder')"
              @input="phone = $event.target.value"
              @keydown.enter="handlePrimary"
            />
          </div>
          <div v-else class="unlock-field-box">
            <component
              :is="'input'"
              class="unlock-field"
              type="email"
              autocomplete="email"
              :disabled="authFlow === 'setup' || submitBusy || sendingCode"
              :value="email"
              :placeholder="$t('onboarding.unlock.emailPlaceholder')"
              @input="email = $event.target.value"
              @keydown.enter="handlePrimary"
            />
          </div>
          <div v-if="authFlow === 'register' || authFlow === 'reset'" class="unlock-code-row">
            <div class="unlock-field-box unlock-field-inline">
              <component
                :is="'input'"
                class="unlock-field"
                type="text"
                inputmode="numeric"
                autocomplete="one-time-code"
                :value="smsCode"
                :placeholder="isPhoneSite ? $t('onboarding.unlock.smsPlaceholder') : $t('onboarding.unlock.emailCodePlaceholder')"
                @input="smsCode = $event.target.value"
                @keydown.enter="handlePrimary"
              />
            </div>
            <component
              :is="'button'"
              type="button"
              class="unlock-code-btn"
              :disabled="sendingCode || compatLoading || cooldown > 0 || !codeIdentifier"
              @click="handleSendCode"
            >{{ codeBtnLabel }}</component>
          </div>
          <div v-if="authFlow !== 'register'" class="unlock-field-box">
            <component :is="'input'" class="unlock-field" type="password"
              :autocomplete="authFlow === 'password' ? 'current-password' : 'new-password'"
              :value="password" :placeholder="$t('accountPassword.password')"
              @input="password = $event.target.value" @keydown.enter="handlePrimary" />
          </div>
          <div v-if="authFlow === 'setup' || authFlow === 'reset'" class="unlock-field-box">
            <component :is="'input'" class="unlock-field" type="password" autocomplete="new-password"
              :value="confirmPassword" :placeholder="$t('accountPassword.confirm')"
              @input="confirmPassword = $event.target.value" @keydown.enter="handlePrimary" />
          </div>
          <div v-if="authFlow === 'setup' || authFlow === 'reset'" class="unlock-desc">{{ $t('accountPassword.passwordHint') }}</div>
          <!-- 国际站注册/设密：可选填 Circle 联盟所邀请码（dev-board#1665） -->
          <div v-if="partnerInvites && !isPhoneSite && (authFlow === 'register' || authFlow === 'setup')" class="unlock-circle-box">
            <div class="unlock-desc" style="margin-bottom: 4px;">{{ $t('account.circleInviteLabel') }}</div>
            <div class="unlock-field-box">
              <component
                :is="'input'"
                class="unlock-field"
                type="text"
                autocomplete="off"
                :disabled="submitBusy || sendingCode"
                :value="inviteCode"
                :placeholder="$t('account.circleInvitePlaceholder')"
                @input="inviteCode = $event.target.value"
                @keydown.enter="handlePrimary"
              />
            </div>
            <div class="unlock-desc" style="margin-top: 4px; font-size: 12px;">{{ $t('account.circleInviteHint') }}</div>
          </div>
          <div class="unlock-code-links">
            <component :is="'button'" type="button" class="unlock-link unlock-auth-link" :disabled="submitBusy || sendingCode" @click="switchAuthFlow(authFlow === 'password' ? 'register' : 'password')">{{ $t(authFlow === 'password' ? 'accountPassword.register' : 'accountPassword.back') }}</component>
            <component v-if="authFlow === 'password'" :is="'button'" type="button" class="unlock-link unlock-auth-link" :disabled="submitBusy || sendingCode" @click="switchAuthFlow('reset')">{{ $t('accountPassword.reset') }}</component>
          </div>
          <div v-if="authFlow === 'register' || authFlow === 'reset'" class="unlock-compat-verification">
            <component :is="'button'" type="button" class="unlock-link unlock-auth-link" :disabled="submitBusy || sendingCode" @click="loadCompatChallenge">{{ $t(compatLoading ? 'onboarding.unlock.compatLoading' : compatVerification ? 'onboarding.unlock.compatRefresh' : 'onboarding.unlock.compatUse') }}</component>
            <div v-if="compatVerification" class="unlock-desc">{{ $t(isPhoneSite ? 'onboarding.unlock.compatHint' : 'onboarding.unlock.compatHintEmail') }}</div>
            <template v-if="compatChallenge">
              <img :src="compatChallenge.image" width="210" height="70" :alt="$t('onboarding.unlock.compatImage')" />
              <div class="unlock-field-box"><component :is="'input'" class="unlock-field" type="text" maxlength="6" autocomplete="off" :value="compatAnswer" :placeholder="$t('onboarding.unlock.compatAnswer')" :aria-label="$t('onboarding.unlock.compatAnswer')" :disabled="sendingCode" @input="compatAnswer = $event.target.value" /></div>
            </template>
          </div>
          <!-- 人机验证控件挂点。阿里云（大陆站）点了才弹拼图，平时不占版面；
               Turnstile（国际站）走官网托管页，is-embed 给它留位置。未启用时整块不渲染。 -->
          <div
            v-show="!compatVerification && captcha && (authFlow === 'register' || authFlow === 'reset')"
            class="unlock-captcha-holder"
            :class="{ 'is-embed': captcha && captcha.provider === 'turnstile' }"
          >
            <div :id="captchaId"></div>
            <!-- 阿里云 SDK 要一个它能挂点击事件的元素；Turnstile 用不到但留着无害 -->
            <component :is="'button'" :id="captchaId + '-trigger'" class="unlock-captcha-trigger" type="button"></component>
          </div>
        </div>
      </div>

      <!-- 大陆站：包晴天律师端 App 扫码登录（dev-board#1665） -->
      <div v-if="mode === 'bqt'" class="unlock-main">
        <div class="unlock-title">{{ $t('account.bqtScanTitle') }}</div>
        <div class="unlock-desc">{{ $t('account.bqtScanHint') }}</div>
        <div class="unlock-form" style="align-items: center; display: flex; flex-direction: column; gap: 12px; padding: 12px 0;">
          <div v-if="bqtSession && bqtSession.qrDataUrl && !bqtExpired" style="background: #fff; padding: 10px; border-radius: 12px; border: 1px solid rgba(0,0,0,0.08);">
            <img :src="bqtSession.qrDataUrl" width="180" height="180" alt="QR" style="display: block;" />
          </div>
          <div v-else-if="bqtExpired" class="unlock-desc" style="text-align: center;">
            <div>{{ $t('account.bqtScanExpired') }}</div>
            <component :is="'button'" type="button" class="unlock-link unlock-auth-link" style="margin-top: 8px;" @click="startBqtScan">
              {{ $t('account.bqtScanRefresh') }}
            </component>
          </div>
          <div class="unlock-code-links" style="width: 100%; justify-content: center;">
            <component :is="'button'" type="button" class="unlock-link unlock-auth-link" @click="switchMode('login')">
              {{ $t('account.bqtScanBack') }}
            </component>
          </div>
        </div>
      </div>

      <!-- 试用码 / 手工粘 Key：trialCodeEnabled 为真时才有（商业版 / 私有部署 / 自行构建） -->
      <div v-if="mode === 'code'" class="unlock-main">
        <div class="unlock-title">{{ $t('onboarding.unlock.codeTitle') }}</div>
        <div class="unlock-form">
          <component
            :is="'textarea'"
            class="unlock-input"
            :value="code"
            :placeholder="$t('onboarding.unlock.codePlaceholder')"
            @input="code = $event.target.value"
          />
          <div class="unlock-code-links">
            <span v-if="canRescue" class="unlock-link" role="button" @click="handleRescue">
              {{ rescueBusy ? $t('onboarding.unlock.rescueSwitching') : rescueLabel }}
            </span>
            <span v-if="trialCodeUrl" class="unlock-link" role="button" @click="openTrialCodePage">{{ $t('onboarding.unlock.getTrialCode') }}</span>
          </div>
        </div>
      </div>

      <!-- 共用提交区。两项同意分两枚勾选框且都不预勾选：《服务条款》《隐私政策》是合同同意；
           跨境传输是个保法第三十九条的「单独同意」，绝不能并进协议一揽子打包。
           弹层形态把勾选框挪到按钮上方，提示夹在勾选框与按钮之间（问题 g13）；页面形态仍是 提示 → 按钮 → 勾选框。 -->
      <div v-if="errorMsg && variant !== 'dialog'" class="unlock-error">{{ errorMsg }}</div>
      <component
        v-if="mode !== 'bqt' && variant !== 'dialog'"
        :is="'button'"
        type="button"
        class="unlock-btn"
        :class="{ 'is-busy': submitBusy }"
        :disabled="submitBusy"
        @click="handlePrimary"
      >{{ footerLabel }}</component>
      <div class="unlock-consent">
        <div class="consent-row" role="checkbox" :aria-checked="agreementChecked ? 'true' : 'false'" @click="agreementChecked = !agreementChecked">
          <span class="consent-mark" :class="{ checked: agreementChecked }"></span>
          <span class="consent-text">
            {{ $t('onboarding.unlock.agreePrefix') }}
            <span class="unlock-link" @click.stop="openLegalDoc('terms')">{{ $t('onboarding.unlock.termsName') }}</span>
            {{ $t('onboarding.unlock.agreeAnd') }}
            <span class="unlock-link" @click.stop="openLegalDoc('privacy')">{{ $t('onboarding.unlock.privacyName') }}</span>
          </span>
        </div>
        <div v-if="crossBorderApplies" class="consent-row" role="checkbox" :aria-checked="crossBorderChecked ? 'true' : 'false'" @click="crossBorderChecked = !crossBorderChecked">
          <span class="consent-mark" :class="{ checked: crossBorderChecked }"></span>
          <span class="consent-text">
            {{ $t(crossBorderKey('crossBorderLabel')) }}
            <span class="unlock-link" @click.stop="showCrossBorderNotice">{{ $t('onboarding.unlock.crossBorderView') }}</span>
          </span>
        </div>
      </div>
      <div v-if="errorMsg && variant === 'dialog'" class="unlock-error">{{ errorMsg }}</div>
      <component
        v-if="mode !== 'bqt' && variant === 'dialog'"
        :is="'button'"
        type="button"
        class="unlock-btn"
        :class="{ 'is-busy': submitBusy }"
        :disabled="submitBusy"
        @click="handlePrimary"
      >{{ footerLabel }}</component>

      <!-- 底部一行：左边语言切换（语言名用各自的语言写，不翻译），右边 Key 入口 / 返回 / 暂不登录 -->
      <div class="unlock-card-foot">
        <div class="unlock-lang">
          <LanguagePicker
            compact
            placement="top"
            @change="({ resolved }) => pickLanguage(resolved)"
          />
          <!-- 弹层形态的站点切换：样式照语言选择器的小触发器；选中后走与分段控件同一个 onSiteSegTap，
               没切成（取消确认、切站失败、忙）就把原生 select 的显示值拨回当前站点 -->
          <div
            v-if="siteStatus.multiSite && variant === 'dialog'"
            class="unlock-site-select"
            :class="{ 'is-disabled': siteStatus.pinned, 'is-busy': siteBusy || rescueBusy }"
          >
            <component
              :is="'select'"
              class="unlock-site-select-field"
              :value="siteStatus.current"
              :disabled="siteStatus.pinned || siteBusy || rescueBusy || submitBusy || sendingCode"
              :aria-label="$t('onboarding.unlock.switchSiteTitle')"
              :title="$t('onboarding.unlock.switchSiteTitle')"
              @change="onSiteSegTap(siteStatus.sites.find((s) => s.id === $event.target.value)); $event.target.value = siteStatus.current"
            >
              <option v-for="s in siteStatus.sites" :key="s.id" :value="s.id">{{ siteSegLabel(s) }}</option>
            </component>
            <svg class="unlock-site-caret" width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
              <polyline points="6 9 12 15 18 9" />
            </svg>
          </div>
        </div>
        <div class="unlock-foot-right">
          <span v-if="mode === 'code'" class="unlock-foot-link" role="button" @click="switchMode('login')">{{ $t('onboarding.unlock.back') }}</span>
          <span v-else-if="trialCodeEnabled" class="unlock-foot-link" role="button" @click="switchMode('code')">{{ $t('onboarding.unlock.useKeyLink') }}</span>
          <span v-if="variant === 'dialog'" class="unlock-foot-link awd-login-cancel" role="button" @click="cancel">{{ $t('account.loginDialog.cancel') }}</span>
        </div>
      </div>
    </div>
  </div>
</template>

<script>
import { brandLogo } from '@/utils/brandLogo.js'
import { IS_DEFAULT_BRAND, SOURCE_URL, asksCrossBorderConsent } from '@/config/brand.js'
import { planOf } from '@/utils/offers.js'
import { localizeSites } from '@/utils/siteNames.js'
import { activateLicense, getLicenseStatus, getSiteStatus, selectSite, sendAccountLoginCode, loginAccount, getAccountCaptchaConfig, getAccountCaptchaChallenge, accountPasswordOperation, createBqtScanSession, pollBqtScanStatus, getAppLanguageRemote, saveAppLanguageRemote } from '@/services/api.js'
import { setupCaptcha, teardownCaptcha } from '@/utils/captcha.js'
import { acquireOrFallback } from '@/utils/captchaFallback.js'
import { isDesktopHost } from '@/services/host.js'
import { captchaFailureNotice, toCaptchaFailure } from '@/utils/captchaFailure.js'
import { openExternalUrl } from '@/utils/externalLink.js'
import { loadSiteLinks, siteBaseUrl, resetSiteLinks } from '@/utils/siteLinks.js'
import { getAppLanguage, setAppLanguage, isLanguageManuallyChosen, normalizeLocaleCode } from '@/utils/appLanguage.js'
import { siteLanguageToApply } from '@/utils/siteLanguage.js'
import { applyI18nLocale } from '@/i18n/index.js'
import { recordAccountConsents } from '@/utils/accountConsent.js'
import { showDialog } from '@/utils/dialog.js'
import LanguagePicker from '@/components/LanguagePicker.vue'

// 与站点无关（GitHub README），不走 siteBaseUrl()
const TRIAL_CODE_URL = SOURCE_URL && `${SOURCE_URL}#readme`

// 首装按界面语言预选站点只做一次，落本机标记（与原解锁页同一个键）
const SITE_PRESELECT_KEY = 'awd_site_preselected'

export default {
  name: 'AccountLoginDialog',
  components: { LanguagePicker },
  props: {
    // 'dialog'：就地登录弹层；'page'：解锁页薄壳里的卡片
    variant: { type: String, default: 'dialog' },
    // 哪个功能要账户（utils/requireAccountCore.js 的 REASONS），决定弹层顶部那句说明
    reason: { type: String, default: '' },
    // 人机验证挂点 id。弹层与解锁页各用各的，免得两套控件挂进同一个元素
    captchaId: { type: String, default: 'awd-login-captcha' },
  },
  emits: ['success', 'cancel', 'language-changed', 'site-changed'],
  data() {
    return {
      code: '',
      errorMsg: '',
      unlocking: false,
      // 判据只有后端一处（security.license.trial-code.enabled）；查不到时按 true 渲染
      trialCodeEnabled: true,
      trialCodeUrl: TRIAL_CODE_URL,
      siteStatus: { current: '', pinned: false, multiSite: false, sites: [] },
      siteBusy: false,
      rescueBusy: false,
      // 只用来判断切站要不要二次确认。读不到时按「可能有东西会被清掉」处理
      licenseKnown: false,
      licenseMode: '',
      licenseAccountConnected: false,
      mode: 'login',
      authFlow: 'password',
      password: '',
      confirmPassword: '',
      setupToken: '',
      setupAccount: '',
      phone: '',
      email: '',
      smsCode: '',
      inviteCode: '',
      partnerInvites: IS_DEFAULT_BRAND, // 联盟所邀请码是我们自己的计划，换标产品没有
      bqtSession: null,
      bqtScanEnabled: false,
      bqtLoading: false,
      bqtExpired: false,
      bqtPollTimer: null,
      bqtPolling: false,
      sendingCode: false,
      loggingIn: false,
      cooldown: 0,
      cooldownTimer: null,
      // 人机验证控件。null 且 captchaFailure 为空 = 本站未启用，此时照常发码（官网那边也不会校验）
      captcha: null,
      compatVerification: false,
      compatChallenge: null,
      compatAnswer: '',
      compatLoading: false,
      // 官网说启用了、控件却装不出来：{ provider, reason }。此时绝不盲发码（必 403），
      // 点「获取验证码」先重试一次装配，仍失败就说清楚要放行哪些地址（dev-board#1056）
      captchaFailure: null,
      // 在途的装配（promise）。点按钮时它还没落地就先等它，别趁控件没装好盲发
      captchaSetup: null,
      // 装配代次：切站后重新装配时，先发出的那次若后返回，不许覆盖新站的控件
      captchaGen: 0,
      // 两项同意都绝不预勾选：预勾选的同意无效（跨境那枚还是个保法 39 条的单独同意）
      agreementChecked: false,
      crossBorderChecked: false,
      // 界面语言的响应式副本（appLanguage 的缓存不是响应式的）
      uiLang: getAppLanguage(),
      done: false,
    }
  },
  computed: {
    logo() {
      return brandLogo(this.$i18n.locale)
    },
    isPhoneSite() {
      return this.siteStatus.current !== 'intl'
    },
    codeIdentifier() {
      return this.isPhoneSite ? (this.phone || '').trim() : (this.email || '').trim()
    },
    /** 套餐的体验价只在国内站能买；品牌没有定价就没有这一行 */
    planBanner() {
      return (this.siteStatus.current === 'cn' && planOf('cn', this.$t, this.$i18n.locale)?.banner) || ''
    },
    isEn() {
      return this.uiLang === 'en-US' || !String(this.uiLang || 'zh-CN').startsWith('zh')
    },
    reasonText() {
      if (this.reason === 'expired') return this.$t('common.loginExpired')
      const key = `account.loginDialog.reason.${this.reason || 'generic'}`
      const text = this.$t(key)
      return text === key ? this.$t('account.loginDialog.reason.generic') : text
    },
    codeBtnLabel() {
      if (this.cooldown > 0) return this.$t('onboarding.unlock.resendIn', { n: this.cooldown })
      return this.sendingCode ? this.$t('onboarding.unlock.sendingCode') : this.$t('onboarding.unlock.sendCode')
    },
    otherSites() {
      return (this.siteStatus.sites || []).filter((s) => s && s.id !== this.siteStatus.current)
    },
    needsSwitchConfirm() {
      return !this.licenseKnown || this.licenseAccountConnected || this.licenseMode === 'account'
    },
    canRescue() {
      return !!this.errorMsg && this.siteStatus.multiSite === true
        && this.otherSites.length > 0 && !!this.normalizedCode
    },
    rescueLabel() {
      return this.otherSites.length === 1
        ? this.$t('onboarding.unlock.rescueToOne', { name: this.otherSites[0].displayName })
        : this.$t('onboarding.unlock.rescueGeneric')
    },
    normalizedCode() {
      return (this.code || '').replace(/\s+/g, '')
    },
    footerLabel() {
      if (this.mode === 'code') {
        return this.unlocking ? this.$t('onboarding.unlock.unlocking') : this.$t('onboarding.unlock.unlock')
      }
      return this.loggingIn ? this.$t('onboarding.unlock.loggingIn') : this.$t({password:'accountPassword.signIn', register:'accountPassword.verify', setup:'accountPassword.setup', reset:'accountPassword.resetTitle'}[this.authFlow])
    },
    submitBusy() {
      return this.loggingIn || this.unlocking || this.compatLoading
    },
    /** 当前站点是否征求跨境单独同意（后端站点表 cross-border-consent；缺字段按要征求；后端还没答时看品牌文件夹）。 */
    crossBorderApplies() {
      const cur = (this.siteStatus.sites || []).find((s) => s && s.id === this.siteStatus.current)
      return cur ? cur.crossBorderConsent !== false : asksCrossBorderConsent(this.siteStatus.current)
    },
    consentsReady() {
      return this.agreementChecked && (this.crossBorderChecked || !this.crossBorderApplies)
    },
  },
  watch: {
    codeIdentifier() { this.clearCompatChallenge() },
    authFlow() { this.clearCompatChallenge() },
    'siteStatus.current'() { this.clearCompatChallenge() },
    consentsReady(ok) {
      if (ok && this.mode === 'bqt' && !this.bqtSession && !this.bqtLoading) this.startBqtScan()
    },
  },
  mounted() {
    loadSiteLinks()
    // D37: the captcha config is read from the backend's current site. A first-run preselect may switch
    // cn → intl (and switchSite mounts the widget itself), so mount only after it has landed; otherwise
    // the first read went to the mainland host while the sheet was saving International.
    this.bootstrapSite().catch(() => {}).finally(() => { if (!this.captchaGen) this.setupCaptchaWidget() })
    if (this.variant === 'dialog') {
      // 焦点进弹层：Esc 才进得来，工作台的快捷键也不会被这次输入误触
      this.$nextTick(() => {
        try { this.$refs.card && this.$refs.card.focus() } catch (e) { /* ignore */ }
      })
    }
  },
  beforeUnmount() {
    this.done = true
    this.clearLoginSecrets()
    this.stopBqtPoll()
    if (this.cooldownTimer) clearInterval(this.cooldownTimer)
    // 托管页 iframe 的 message 监听挂在 window 上，走了也要摘
    teardownCaptcha()
  },
  methods: {
    onEsc() {
      if (this.variant === 'dialog') this.cancel()
    },
    clearCompatChallenge() {
      this.compatChallenge = null
      this.compatAnswer = ''
    },
    async loadCompatChallenge() {
      if (this.submitBusy || this.sendingCode) return
      if (!this.codeIdentifier) { this.errorMsg = this.$t('onboarding.unlock.compatContactFirst'); return }
      this.compatVerification = true
      this.clearCompatChallenge()
      this.errorMsg = ''
      this.compatLoading = true
      const identifier = this.codeIdentifier
      const purpose = this.authFlow === 'reset' ? 'reset' : 'login'
      const site = this.siteStatus.current
      try {
        const challenge = await getAccountCaptchaChallenge({ [this.isPhoneSite ? 'phone' : 'email']: identifier, purpose })
        if (!this.done && identifier === this.codeIdentifier && site === this.siteStatus.current && purpose === (this.authFlow === 'reset' ? 'reset' : 'login')) this.compatChallenge = challenge
      } catch (e) {
        this.errorMsg = (e && e.message) || this.$t('onboarding.unlock.accountNetworkFailed')
      } finally { this.compatLoading = false }
    },
    clearLoginSecrets() {
      this.clearCompatChallenge()
      this.password = ''
      this.confirmPassword = ''
      this.smsCode = ''
      this.setupToken = ''
      this.setupAccount = ''
    },
    cancel() {
      if (this.done || this.submitBusy) return
      this.done = true
      this.clearLoginSecrets()
      this.$emit('cancel')
    },
    async bootstrapSite() {
      await Promise.all([this.refreshSiteStatus(), this.refreshTrialGate()])
      await this.maybePreselectSite()
    },
    /** 首装按界面语言预选站点：非中文 → 国际站，否则大陆站。只做一次，且只在切站不会清掉任何东西时做。 */
    async maybePreselectSite() {
      const st = this.siteStatus
      if (!st.multiSite || st.pinned || !st.current) return
      try {
        if (uni.getStorageSync(SITE_PRESELECT_KEY)) return
      } catch (e) { /* 读不到按没做过处理 */ }
      try { uni.setStorageSync(SITE_PRESELECT_KEY, '1') } catch (e) { /* ignore */ }
      if (this.needsSwitchConfirm) return
      const want = getAppLanguage() === 'zh-CN' ? 'cn' : 'intl'
      if (want === st.current) return
      const target = (st.sites || []).find((s) => s && s.id === want)
      if (target) await this.switchSite(target)
    },
    /**
     * 装配人机验证控件。**配置读不到只是不装**，不拦路——
     * 官网没启用时本来就不校验，而配置读不到时为此把人挡在门外不划算
     * （发码本身还有官网的 IP 限流与全局熔断兜着）。
     * 但配置说启用了（provider 非空）、控件却装不出来，就记进 captchaFailure，
     * 不能再按「未启用」处理：那样会不带 token 盲发，官网必 403（dev-board#1056）。
     * setupCaptcha 回 null 只有两种情形：官网未启用；或装配被更新的一次取代 / 挂点已随弹层卸载
     * （这两种情形本组件的代次检查或卸载已经让结果无人消费），都不算「装不出来」。
     */
    setupCaptchaWidget() {
      const run = this.runCaptchaSetup()
      this.captchaSetup = run
      return run
    },
    async runCaptchaSetup() {
      const gen = ++this.captchaGen
      this.captcha = null
      this.bqtScanEnabled = false
      this.captchaFailure = null
      // #ifdef H5
      teardownCaptcha()
      try {
        const holder = document.getElementById(this.captchaId)
        if (holder) holder.innerHTML = ''
      } catch (e) { /* ignore */ }
      // #endif
      let config = null
      try {
        config = await getAccountCaptchaConfig()
      } catch (e) {
        console.warn('人机验证配置读取失败（按未启用处理）:', e && e.message)
        return
      }
      if (gen !== this.captchaGen || this.done) return
      this.bqtScanEnabled = config?.bqtScanEnabled === true
      try {
        const widget = await setupCaptcha(config, this.captchaId)
        if (gen === this.captchaGen) this.captcha = widget
      } catch (e) {
        console.warn('人机验证组件加载失败:', e && e.message)
        if (gen === this.captchaGen) this.captchaFailure = toCaptchaFailure(e, config && config.provider)
      }
    },
    /** 已知装不出来：装配时就失败了，或控件装上之后才报失败（阿里云 onError、托管页一直不 ready）。 */
    currentCaptchaFailure() {
      if (this.captchaFailure) return this.captchaFailure
      const w = this.captcha
      return (w && typeof w.loadError === 'function' && w.loadError()) || null
    },
    /**
     * 取发码要带的 token。回 `{ token }`（未启用时 token 为空串）、
     * `{ failure }`（组件加载失败）或 `{ rejected: true }`（控件在、但没通过）。
     */
    async acquireCaptchaToken() {
      // 装配还在路上：等它落地，别趁控件没装好不带 token 发出去
      if (this.captchaSetup) await this.captchaSetup
      // 已知装不出来：先自动重试一次装配（网络可能已经放行、托管页可能只是慢）
      if (this.currentCaptchaFailure()) await this.setupCaptchaWidget()
      const failure = this.currentCaptchaFailure()
      if (failure) return { failure }
      const widget = this.captcha
      if (!widget) return { token: '' }
      const token = await widget.getToken()
      if (token) return { token }
      const late = typeof widget.loadError === 'function' ? widget.loadError() : null
      return late ? { failure: late } : { rejected: true }
    },
    captchaFailureMessage(failure) {
      const { key, params } = captchaFailureNotice({ provider: failure && failure.provider, siteBaseUrl: siteBaseUrl() })
      return this.$t(key, params)
    },
    async refreshTrialGate() {
      try {
        const s = await getLicenseStatus()
        this.trialCodeEnabled = !(s && s.trialCodeEnabled === false)
        this.licenseMode = (s && s.mode) || ''
        this.licenseAccountConnected = !!(s && s.accountConnected)
        this.licenseKnown = true
        if (!this.trialCodeEnabled && this.mode === 'code') this.mode = 'login'
      } catch (e) {
        console.warn('读取解锁门配置失败（按试用码可用渲染）:', e && e.message)
      }
    },
    async refreshSiteStatus() {
      try {
        const s = await getSiteStatus()
        this.siteStatus = {
          current: (s && s.current) || '',
          pinned: !!(s && s.pinned),
          multiSite: !!(s && s.multiSite),
          sites: localizeSites((s && s.sites) || [], this.$t.bind(this)),
        }
        // 解锁页的品牌展示区按站点换文案，跟着这里走
        this.$emit('site-changed', this.siteStatus.current)
      } catch (e) {
        // 拿不到就当单站，站点入口不渲染
      }
    },
    switchAuthFlow(next) {
      if (this.submitBusy || this.sendingCode) return
      this.authFlow = next
      this.password = ''
      this.confirmPassword = ''
      this.smsCode = ''
      this.setupToken = ''
      this.setupAccount = ''
      this.errorMsg = ''
    },
    switchMode(next) {
      if (this.submitBusy || this.sendingCode || this.mode === next) return
      if (next === 'bqt') {
        if (!this.bqtScanEnabled || !this.isPhoneSite) return
        // 先切过去；两项同意没勾就停在扫码页提示，勾齐后由 watch 自动出码
        this.mode = 'bqt'
        this.errorMsg = ''
        if (this.consentGatePassed()) this.startBqtScan()
        return
      }
      this.stopBqtPoll()
      this.switchAuthFlow('password')
      this.mode = next
      this.errorMsg = ''
    },
    stopBqtPoll() {
      if (this.bqtPollTimer) {
        clearInterval(this.bqtPollTimer)
        this.bqtPollTimer = null
      }
    },
    async startBqtScan() {
      this.stopBqtPoll()
      this.bqtLoading = true
      this.bqtExpired = false
      this.errorMsg = ''
      try {
        await recordAccountConsents({ crossBorder: this.crossBorderApplies })
        const session = await createBqtScanSession()
        if (this.done || this.mode !== 'bqt') return
        this.bqtSession = session
        this.bqtPollTimer = setInterval(() => this.pollBqtOnce(), 2000)
      } catch (e) {
        this.errorMsg = (e && e.message) || this.$t('onboarding.unlock.accountNetworkFailed')
      } finally {
        this.bqtLoading = false
      }
    },
    async pollBqtOnce() {
      if (this.bqtPolling || this.done || this.mode !== 'bqt' || !this.bqtSession || !this.bqtSession.qrid || !this.bqtSession.pollToken) return
      const session = this.bqtSession
      this.bqtPolling = true
      try {
        const res = await pollBqtScanStatus(session.qrid, session.pollToken)
        if (this.done || this.mode !== 'bqt' || this.bqtSession !== session) return
        if (!res || res.status === 'pending') return
        if (res.status === 'expired') {
          this.bqtExpired = true
          this.stopBqtPoll()
          return
        }
        if (res.status === 'rejected') {
          this.stopBqtPoll()
          this.errorMsg = this.$t('account.errBqtNotLawyer')
          this.bqtExpired = true
          return
        }
        if (res.status === 'confirmed') {
          this.stopBqtPoll()
          await this.finishLogin(res, {
            title: res.isNewUser
              ? this.$t('onboarding.unlock.registered')
              : this.$t('onboarding.unlock.loggedIn'),
          })
        }
      } catch (e) {
        // 轮询期间瞬时网络抖动静默忽略，待下一轮重试
      } finally {
        this.bqtPolling = false
      }
    },
    async handleSendCode() {
      if (this.sendingCode || this.compatLoading || this.cooldown > 0) return
      const identifier = this.codeIdentifier
      if (!identifier) {
        this.errorMsg = this.isPhoneSite
          ? this.$t('onboarding.unlock.phoneFirst')
          : this.$t('onboarding.unlock.emailFirst')
        return
      }
      this.errorMsg = ''
      this.sendingCode = true
      try {
        // 先取人机验证 token 再发。拿不到就别发——发了必被官网 403，白让用户等一轮。
        if (this.compatVerification && (!this.compatChallenge || !/^[a-z0-9]{6}$/i.test(this.compatAnswer.trim()))) {
          this.errorMsg = this.$t('onboarding.unlock.compatAnswerFirst')
          return
        }
        const got = this.compatVerification
          ? { token: `local:${this.compatChallenge.id}:${this.compatAnswer.trim()}` }
          : await acquireOrFallback(() => this.acquireCaptchaToken(),
            { desktop: isDesktopHost(), provider: (this.captcha && this.captcha.provider) || (this.captchaFailure && this.captchaFailure.provider),
              isReady: () => !!(this.captcha && typeof this.captcha.isReady === 'function' && this.captcha.isReady()) })
        if (got.fallback) {
          // 桌面端 Turnstile 3 秒内没加载出来，或加载了却没给出通过的 token：自动换成兼容验证，提示用户输入图片字符后再发
          this.sendingCode = false
          await this.loadCompatChallenge()
          if (this.compatChallenge) this.errorMsg = this.$t('onboarding.unlock.compatAuto')
          return
        }
        if (got.failure) {
          this.errorMsg = this.captchaFailureMessage(got.failure)
          this.sendingCode = false
          return
        }
        if (got.rejected) {
          this.errorMsg = this.$t('onboarding.unlock.captchaFailed')
          this.sendingCode = false
          return
        }
        const captchaToken = got.token
        if (this.compatVerification) this.clearCompatChallenge()
        if (this.authFlow === 'reset') {
          await accountPasswordOperation('reset/send-code', { [this.isPhoneSite ? 'phone' : 'email']: identifier, captchaToken })
        } else {
          await sendAccountLoginCode(identifier, captchaToken, this.isPhoneSite)
        }
        uni.showToast({ title: this.$t('onboarding.unlock.codeSent'), icon: 'none', duration: 1600 })
        this.startCooldown(60)
      } catch (e) {
        this.errorMsg = (e && e.message) || this.$t('onboarding.unlock.accountNetworkFailed')
      } finally {
        this.sendingCode = false
      }
    },
    stopCooldown() {
      if (this.cooldownTimer) clearInterval(this.cooldownTimer)
      this.cooldownTimer = null
      this.cooldown = 0
    },
    startCooldown(seconds) {
      this.cooldown = seconds
      if (this.cooldownTimer) clearInterval(this.cooldownTimer)
      this.cooldownTimer = setInterval(() => {
        this.cooldown -= 1
        if (this.cooldown <= 0) {
          clearInterval(this.cooldownTimer)
          this.cooldownTimer = null
          this.cooldown = 0
        }
      }, 1000)
    },
    handlePrimary() {
      if (this.submitBusy) return
      if (this.mode === 'code') this.handleUnlock()
      else this.handleLogin()
    },
    /**
     * 跨境同意的措辞按站点取（问题 2+38）：国内站接阿里云百炼，只是「可能涉及境外处理」，
     * 勾选框、告知、提示统一这个口径；国际站沿用原措辞。同意项本身两站都保留。
     */
    crossBorderKey(name) {
      return `onboarding.unlock.${name}${this.isPhoneSite ? 'Domestic' : ''}`
    },
    /** 两项同意是提交前置：不满足时把提示给在勾选框旁边，而不是提交失败之后。两项都缺时一次说清（问题 1）。 */
    consentGatePassed() {
      if (!this.crossBorderApplies) {
        if (this.agreementChecked) return true
        this.errorMsg = this.$t('onboarding.unlock.agreementRequired')
        return false
      }
      if (!this.agreementChecked && !this.crossBorderChecked) {
        this.errorMsg = this.$t('onboarding.unlock.consentBothRequired')
        return false
      }
      if (!this.agreementChecked) {
        this.errorMsg = this.$t('onboarding.unlock.agreementRequired')
        return false
      }
      if (!this.crossBorderChecked) {
        this.errorMsg = this.$t(this.crossBorderKey('crossBorderRequired'))
        return false
      }
      return true
    },
    openLegalDoc(kind) {
      const locale = (this.$i18n && this.$i18n.locale) || 'zh'
      const lang = String(locale).toLowerCase().startsWith('zh') ? 'zh' : 'en'
      openExternalUrl(`${siteBaseUrl()}/${lang}/legal/${kind}`)
    },
    showCrossBorderNotice() {
      uni.showModal({
        title: this.$t(this.crossBorderKey('crossBorderNoticeTitle')),
        content: this.$t(this.crossBorderKey('crossBorderNoticeBody')),
        showCancel: false,
        confirmText: this.$t('onboarding.unlock.gotIt'),
      })
    },
    async handleLogin() {
      if (!this.consentGatePassed()) return
      const identifier = this.codeIdentifier
      const smsCode = (this.smsCode || '').trim()
      if (!identifier) {
        this.errorMsg = this.isPhoneSite
          ? this.$t('onboarding.unlock.phoneFirst')
          : this.$t('onboarding.unlock.emailFirst')
        return
      }
      if ((this.authFlow === 'register' || this.authFlow === 'reset') && !smsCode) {
        this.errorMsg = this.$t('onboarding.unlock.smsCodeFirst')
        return
      }
      if (this.authFlow !== 'register' && !this.password) {
        this.errorMsg = this.$t('accountPassword.required')
        return
      }
      if (this.authFlow === 'setup' || this.authFlow === 'reset') {
        if (this.password.length < 8 || this.password.length > 72) {
          this.errorMsg = this.$t('accountPassword.invalid'); return
        }
        if (this.password !== this.confirmPassword) {
          this.errorMsg = this.$t('accountPassword.mismatch'); return
        }
      }
      const trimmedInvite = !this.isPhoneSite ? (this.inviteCode || '').trim() : ''
      const payload = this.authFlow === 'password'
        ? { account: identifier, password: this.password, ...(trimmedInvite ? { inviteCode: trimmedInvite } : {}) }
        : { [this.isPhoneSite ? 'phone' : 'email']: identifier, code: smsCode, ...(trimmedInvite ? { inviteCode: trimmedInvite } : {}) }
      this.errorMsg = ''
      this.loggingIn = true
      try {
        // 同意落在连接之前：连上账户就是内容开始能出境的时点（accountConsent.js 文件头）
        await recordAccountConsents({ crossBorder: this.crossBorderApplies })
        if (this.done) return
        if (this.authFlow === 'reset') {
          await accountPasswordOperation('reset', { ...payload, password: this.password })
          this.loggingIn = false
          this.switchAuthFlow('password')
          this.errorMsg = this.$t('accountPassword.resetDone')
          return
        }
        let res
        if (this.authFlow === 'setup') {
          await accountPasswordOperation('setup', {
            setupToken: this.setupToken,
            password: this.password,
            ...(trimmedInvite ? { inviteCode: trimmedInvite } : {}),
          })
          if (this.done) return
          // The setup ticket is consumed. If sign-in fails, retry using the saved password form.
          this.setupToken = ''
          this.authFlow = 'password'
          res = await loginAccount({
            account: this.setupAccount || identifier,
            password: this.password,
            ...(trimmedInvite ? { inviteCode: trimmedInvite } : {}),
          })
        } else res = await loginAccount(payload)
        if (res && res.passwordSetupRequired) {
          this.authFlow = 'setup'
          this.setupToken = res.setupToken
          this.setupAccount = res.account || identifier
          this.smsCode = ''
          this.password = ''
          this.confirmPassword = ''
          return
        }
        this.password = ''
        this.confirmPassword = ''
        await this.finishLogin(res, {
          title: res && res.isNewUser
            ? this.$t('onboarding.unlock.registered')
            : this.$t('onboarding.unlock.loggedIn'),
        })
      } catch (e) {
        this.errorMsg = (e && e.message) || this.$t('onboarding.unlock.accountNetworkFailed')
      } finally {
        this.loggingIn = false
      }
    },
    async handleUnlock() {
      if (!this.consentGatePassed()) return
      const code = this.normalizedCode
      if (!code) {
        this.errorMsg = this.$t('onboarding.unlock.pasteFirst')
        return
      }
      this.errorMsg = ''
      this.unlocking = true
      try {
        await recordAccountConsents({ crossBorder: this.crossBorderApplies })
        const res = await activateLicense(code)
        await this.finishUnlock(res)
      } catch (e) {
        this.errorMsg = (e && e.message) || this.$t('onboarding.unlock.unlockFailed')
      } finally {
        this.unlocking = false
      }
    },
    async finishUnlock(res) {
      const mode = res && res.mode
      // 粘 awdk_ Key 时解锁与账户连接是两件事，后者失败要让用户看见
      const accountNotice = (res && res.accountNotice) || ''
      uni.showToast({
        title: mode === 'trial' ? this.$t('onboarding.unlock.trialUnlocked')
          : accountNotice ? this.$t('onboarding.unlock.fullUnlocked') : this.$t('onboarding.unlock.accountAndUnlocked'),
        icon: 'success',
        duration: 1600,
      })
      if (accountNotice) {
        await showDialog({
          title: this.$t('onboarding.unlock.accountNoticeTitle'),
          content: accountNotice,
          showCancel: false,
          confirmText: this.$t('onboarding.unlock.gotIt'),
        })
      }
      await this.finishLogin({ ...(res || {}), connected: !!(res && res.accountConnected) }, null)
    },
    /**
     * 登录（或粘 Key）成功后的收尾：一次性说明 → emit('success')。
     * 两条说明都**不阻断**：关掉就继续原动作。
     */
    async finishLogin(res, toast) {
      if (toast) uni.showToast({ title: toast.title, icon: 'success', duration: 1600 })
      try {
        if (isLanguageManuallyChosen()) {
          saveAppLanguageRemote(getAppLanguage()).catch(() => {})
        } else {
          getAppLanguageRemote()
            .then((r) => {
              const remoteLang = normalizeLocaleCode(r && (r.language || r.appLanguage || (r.data && r.data.language)))
              if (remoteLang && remoteLang !== getAppLanguage()) {
                this.applyLanguage(remoteLang, { auto: true })
              }
            })
            .catch(() => {})
        }
      } catch (e) { /* ignore */ }
      // 换了一个账户（后端 previousAccountDiffers，一次性）：维护者拍板「本机项目属于这台电脑」
      if (res && res.previousAccountDiffers) {
        await showDialog({
          title: this.$t('account.loginDialog.switchedTitle'),
          content: this.$t('account.loginDialog.switchedBody'),
          showCancel: false,
          confirmText: this.$t('account.loginDialog.gotIt'),
        })
      }
      // 存量账号还没绑手机号：提示去官网绑定。**不阻断**——补绑硬期限之前照常能用
      if (res && res.mustBindPhone) {
        const r = await showDialog({
          title: this.$t('onboarding.unlock.mustBindTitle'),
          content: this.$t('onboarding.unlock.mustBindBody'),
          confirmText: this.$t('onboarding.unlock.openWebsite'),
          cancelText: this.$t('onboarding.unlock.gotIt'),
        })
        if (r && r.confirm) this.openOfficialSite()
      }
      if (this.done) return
      this.done = true
      this.$emit('success', res || {})
    },
    siteSegLabel(site) {
      if (site && site.id === 'cn') return this.$t('onboarding.unlock.siteCn')
      if (site && site.id === 'intl') return this.$t('onboarding.unlock.siteIntl')
      return (site && site.displayName) || ''
    },
    onSiteSegTap(site) {
      if (!site) return
      // 点当前站 = 确认这个站点：后端只在还没选过站时记下（dev-board#1899），不清任何东西
      if (site.id === this.siteStatus.current) {
        if (!this.siteStatus.pinned) selectSite(site.id).catch(() => {})
        return
      }
      if (this.siteStatus.pinned || this.siteBusy || this.rescueBusy || this.submitBusy || this.sendingCode) return
      if (this.needsSwitchConfirm) this.confirmSwitchSite(site)
      else this.switchSite(site)
    },
    confirmSwitchSite(target) {
      uni.showModal({
        title: this.$t('onboarding.unlock.switchSiteTitle'),
        content: this.$t('onboarding.unlock.switchSiteContent', { name: target.displayName }),
        confirmText: this.$t('onboarding.unlock.switch'),
        cancelText: this.$t('onboarding.unlock.cancel'),
        success: (res) => {
          if (res.confirm) this.switchSite(target)
        },
      })
    },
    async switchSite(target) {
      this.siteBusy = true
      this.errorMsg = ''
      try {
        await selectSite(target.id)
        resetSiteLinks()
        await this.refreshSiteStatus()
        await this.refreshTrialGate()
      } catch (e) {
        this.errorMsg = (e && e.message) || this.$t('onboarding.unlock.switchFailed')
        return
      } finally {
        this.siteBusy = false
      }
      // 验证码只对发给的那个手机号/邮箱有效，换了站就是换了收件目标
      this.switchAuthFlow('password')
      this.smsCode = ''
      this.stopCooldown()
      // 先切语言再装配：国际站托管页的语言随 URL 参数定
      this.followSiteLanguage(target.id)
      this.setupCaptchaWidget()
    },
    /** 切站后界面语言随动（dev-board#864）；用户亲手选过语言就尊重用户。 */
    followSiteLanguage(siteId) {
      const lang = siteLanguageToApply({ siteId, current: this.uiLang, manual: isLanguageManuallyChosen() })
      if (lang) this.applyLanguage(lang, { auto: true })
    },
    pickLanguage(lang) {
      if (lang === this.uiLang) return
      this.applyLanguage(lang)
      if (this.captcha && this.captcha.provider === 'turnstile') this.setupCaptchaWidget()
    },
    /** 就地切语言：持久化 + 广播、vue-i18n 全局 locale、本组件的响应式副本三处一起改。 */
    applyLanguage(lang, opts = {}) {
      setAppLanguage(lang, opts)
      applyI18nLocale(lang)
      this.uiLang = lang
      this.$emit('language-changed', lang)
    },
    handleRescue() {
      if (this.rescueBusy || this.siteBusy) return
      const others = this.otherSites
      if (others.length === 1) {
        this.switchSiteAndRetry(others[0])
        return
      }
      uni.showActionSheet({
        itemList: others.map((s) => s.displayName),
        success: (res) => {
          const target = others[res.tapIndex]
          if (target) this.switchSiteAndRetry(target)
        },
        fail: () => {},
      })
    },
    async switchSiteAndRetry(target) {
      this.rescueBusy = true
      try {
        await selectSite(target.id)
        resetSiteLinks()
        await this.refreshSiteStatus()
        const res = await activateLicense(this.normalizedCode)
        this.errorMsg = ''
        await this.finishUnlock(res)
      } catch (e) {
        this.errorMsg = (e && e.message) || this.$t('onboarding.unlock.rescueFailed')
      } finally {
        this.rescueBusy = false
      }
    },
    openTrialCodePage() {
      openExternalUrl(TRIAL_CODE_URL)
    },
    openOfficialSite() {
      openExternalUrl(siteBaseUrl())
    },
  },
}
</script>

<style lang="scss" scoped>
.unlock-auth-link {
  appearance: none;
  border: 0;
  border-radius: 0;
  background: transparent;
  padding: 2px 0;
  font: inherit;
  font-size: var(--awd-panel-fs);
  line-height: 1.5;
  text-align: left;
  cursor: pointer;
}
.unlock-auth-link:disabled { opacity: .55; cursor: default; }

/* ---------- 弹层形态：遮罩 + 居中卡片 ----------
   z-index 9990：低于 AwdDialog 宿主（10000）——卡片里弹的「跨境说明」「换了账户」要盖在它上面；
   高于工作台自家的 .awd-mask（9999 以下的业务浮层），并且 requireAccount.js 持有全局浮层让
   BrowserView 让开（overlayState.js）。 */
.awd-login-mask {
  position: fixed;
  inset: 0;
  z-index: 9990;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 24px 16px;
  box-sizing: border-box;
  overflow-y: auto;
  background: var(--awd-overlay);
  backdrop-filter: blur(var(--awd-blur-dialog));
  font-family: var(--awd-font-sans, inherit);
}

.awd-login-inline {
  display: contents;
}

.unlock-card.is-dialog {
  position: relative;
  margin: auto;
  box-shadow: var(--awd-shadow-lg);
  animation: awd-login-in 160ms ease-out;
}

@keyframes awd-login-in {
  from { opacity: 0; transform: scale(0.97); }
  to { opacity: 1; transform: scale(1); }
}

@media (prefers-reduced-motion: reduce) {
  .unlock-card.is-dialog { animation: none; }
}

.unlock-card:focus {
  outline: none;
}

.awd-login-close {
  position: absolute;
  top: 14px;
  right: 16px;
  width: 28px;
  height: 28px;
  line-height: 28px;
  text-align: center;
  border-radius: var(--awd-radius-dialog);
  font-size: var(--awd-login-close-fs);
  color: var(--awd-text-3);
  cursor: pointer;

  &:hover {
    background: var(--awd-surface-2);
    color: var(--awd-text);
  }
}

.awd-login-reason {
  margin-top: 18px;
  padding: 10px 12px;
  border-radius: var(--awd-login-item-radius);
  background: var(--awd-accent-soft);
  color: var(--awd-text);
  font-size: var(--awd-font-size-body);
  line-height: 1.6;
}

/* ---------- 以下与原解锁页卡片逐条一致（原生元素的重置补在各自选择器里） ---------- */

.unlock-captcha-trigger {
  width: 0;
  height: 0;
  padding: 0;
  border: 0;
  opacity: 0;
  position: absolute;
}

.unlock-captcha-holder.is-embed {
  margin-top: 12px;
  min-height: 65px;
  max-width: 100%;
  overflow: hidden;
}

.unlock-card {
  --awd-login-card-radius: 18px;
  --awd-login-item-radius: 10px;
  --awd-login-btn-radius: 11px;
  --awd-login-title-fs: 20px;
  --awd-login-close-fs: 14px;
  width: 400px;
  max-width: calc(100vw - 48px);
  box-sizing: border-box;
  background: var(--awd-surface);
  border: 1px solid var(--awd-glass-border);
  border-radius: var(--awd-login-card-radius);
  box-shadow: var(--awd-shadow-sm), var(--awd-shadow-lg);
  padding: 36px 40px 28px;
  display: flex;
  flex-direction: column;
  text-align: left;
}

.unlock-logo {
  height: 30px;
  width: auto;
  align-self: flex-start;
}

.unlock-site-seg {
  display: flex;
  padding: 3px;
  margin: 26px 0 22px;
  background: var(--awd-surface-2);
  border-radius: var(--awd-login-item-radius);

  &.is-disabled .unlock-site-seg-item {
    cursor: default;
  }

  &.is-busy {
    opacity: 0.7;
  }
}

.awd-login-reason + .unlock-site-seg {
  margin-top: 16px;
}

.unlock-site-seg-item {
  flex: 1;
  padding: 0;
  font-family: inherit;
  background: transparent;
  text-align: center;
  white-space: nowrap;
  font-size: var(--awd-font-size-body);
  font-weight: 500;
  line-height: 30px;
  color: var(--awd-text-2);
  border: 1px solid transparent;
  border-radius: var(--awd-radius-dialog);
  cursor: pointer;
  transition: background 0.15s, color 0.15s;

  &.is-active {
    background: var(--awd-surface);
    color: var(--awd-text);
    border-color: var(--awd-border);
    box-shadow: var(--awd-shadow-sm);
  }
}

/* 单站形态没有分段控件，标题与上方之间补回同样的间距 */
.unlock-logo + .unlock-main,
.awd-login-reason + .unlock-main {
  margin-top: 26px;
}

.unlock-main {
  display: flex;
  flex-direction: column;
}

.unlock-title {
  font-size: var(--awd-login-title-fs);
  line-height: 1.3;
  font-weight: 600;
  letter-spacing: -0.01em;
  color: var(--awd-text);
  margin-bottom: 6px;
}

.unlock-desc {
  font-size: var(--awd-font-size-body);
  line-height: 1.6;
  color: var(--awd-text-2);
  margin-bottom: 22px;
}

.unlock-promo {
  margin: -12px 0 18px;
  font-size: var(--awd-panel-fs);
  line-height: 1.6;
  color: var(--awd-gold-text);
}

.unlock-form {
  display: flex;
  flex-direction: column;
}

.unlock-field-box {
  height: 44px;
  box-sizing: border-box;
  margin-bottom: 12px;
  padding: 0 14px;
  display: flex;
  align-items: center;
  gap: 10px;
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-login-item-radius);
  background: var(--awd-surface);
  transition: border-color 0.15s, box-shadow 0.15s;

  &:focus-within {
    border-color: var(--awd-accent);
    box-shadow: 0 0 0 3px var(--awd-accent-soft);
  }
}

.unlock-field-prefix {
  flex-shrink: 0;
  padding-right: 10px;
  border-right: 1px solid var(--awd-border);
  font-size: var(--awd-font-size-reading);
  font-weight: 500;
  color: var(--awd-text-2);
}

.unlock-field {
  flex: 1;
  min-width: 0;
  height: 42px;
  padding: 0;
  border: 0;
  outline: none;
  font-size: var(--awd-font-size-reading);
  font-family: inherit;
  color: var(--awd-text);
  background: transparent;

  &::placeholder {
    color: var(--awd-text-3);
  }
}

.unlock-code-row {
  display: flex;
  gap: 10px;
  align-items: flex-start;
}

.unlock-field-inline {
  flex: 1;
  min-width: 0;
}

.unlock-code-btn {
  flex-shrink: 0;
  height: 44px;
  line-height: 42px;
  margin: 0;
  padding: 0 14px;
  background: var(--awd-surface);
  color: var(--awd-accent-text);
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-login-item-radius);
  font-size: var(--awd-font-size-body);
  font-weight: 500;
  font-family: inherit;
  cursor: pointer;
  transition: border-color 0.2s, color 0.2s;

  &:hover:not([disabled]) {
    border-color: var(--awd-accent);
  }

  &[disabled] {
    color: var(--awd-text-3);
    background: var(--awd-surface);
    cursor: default;
  }
}

.unlock-input {
  width: 100%;
  height: 88px;
  box-sizing: border-box;
  padding: 12px 14px;
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-login-item-radius);
  outline: none;
  resize: none;
  font-size: var(--awd-font-size-body);
  line-height: 1.6;
  color: var(--awd-text);
  background: var(--awd-surface);
  font-family: 'SF Mono', Menlo, Consolas, monospace;

  &:focus {
    border-color: var(--awd-accent);
    box-shadow: 0 0 0 3px var(--awd-accent-soft);
  }

  &::placeholder {
    color: var(--awd-text-3);
  }
}

.unlock-code-links {
  margin-top: 10px;
  display: flex;
  flex-wrap: wrap;
  gap: 16px;
}

.unlock-error {
  margin-top: 4px;
  font-size: var(--awd-panel-fs);
  line-height: 1.6;
  color: var(--awd-danger-text);
}

.unlock-btn {
  margin: 8px 0 0;
  width: 100%;
  height: 46px;
  line-height: 46px;
  padding: 0;
  background: var(--awd-accent);
  color: var(--awd-text-on-accent);
  border: none;
  border-radius: var(--awd-login-btn-radius);
  font-size: var(--awd-font-size-reading);
  font-weight: 600;
  font-family: inherit;
  letter-spacing: 0.02em;
  cursor: pointer;
  transition: background 0.2s;

  &:hover {
    background: var(--awd-accent-hover);
  }

  &.is-busy {
    opacity: 0.7;
  }
}

.unlock-consent {
  margin-top: 18px;
  display: flex;
  flex-direction: column;
  gap: 9px;
}

.consent-row {
  display: flex;
  align-items: flex-start;
  gap: 9px;
  cursor: pointer;
}

.consent-mark {
  flex-shrink: 0;
  width: 15px;
  height: 15px;
  margin-top: 2px;
  box-sizing: border-box;
  border: 1.5px solid var(--awd-border-strong);
  border-radius: var(--awd-radius-sm);
  background: var(--awd-surface);
  transition: background 0.15s, border-color 0.15s;

  &.checked {
    border-color: var(--awd-accent);
    background: var(--awd-accent) url("data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 16 16'%3E%3Cpath fill='none' stroke='%23fff' stroke-width='2.2' stroke-linecap='round' stroke-linejoin='round' d='M3.5 8.5l3 3 6-7'/%3E%3C/svg%3E") center / 11px no-repeat;
  }
}

.consent-text {
  font-size: var(--awd-panel-fs);
  line-height: 1.55;
  color: var(--awd-text-2);
}

.unlock-link {
  font-size: var(--awd-panel-fs);
  color: var(--awd-accent-text);
  cursor: pointer;

  &:hover {
    text-decoration: underline;
  }
}

.unlock-card-foot {
  margin-top: 22px;
  padding-top: 16px;
  border-top: 1px solid var(--awd-border-subtle);
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: var(--awd-panel-fs);
  line-height: 1;
  color: var(--awd-text-3);
}

.unlock-lang {
  display: flex;
  align-items: center;
  gap: 6px;
}

.unlock-lang-item {
  cursor: pointer;

  &.is-active {
    color: var(--awd-text);
    font-weight: 500;
    cursor: default;
  }
}

/* ---------- 弹层形态专用（问题 g13）：登录方式下划线标签、底部站点小下拉、勾选框在按钮上方 ---------- */

.unlock-mode-tabs {
  display: flex;
  gap: 20px;
  margin: 20px 0 22px;
  border-bottom: 1px solid var(--awd-border-subtle);

  &.is-busy {
    opacity: 0.7;
  }
}

.unlock-mode-tab {
  appearance: none;
  margin: 0 0 -1px;
  padding: 0 0 8px;
  border: 0;
  border-bottom: 2px solid transparent;
  background: transparent;
  font: inherit;
  font-size: var(--awd-font-size-body);
  font-weight: 500;
  line-height: 1.5;
  white-space: nowrap;
  color: var(--awd-text-3);
  cursor: pointer;
  transition: color 0.15s, border-color 0.15s;

  &:hover:not([disabled]) {
    color: var(--awd-text-2);
  }

  &.is-active {
    color: var(--awd-accent-text);
    border-bottom-color: var(--awd-accent);
  }

  &[disabled] {
    cursor: default;
  }
}

.unlock-card.is-dialog {
  .unlock-error {
    margin-top: 10px;
  }

  .unlock-btn {
    margin-top: 14px;
  }

  .unlock-card-foot {
    flex-wrap: wrap;
    row-gap: 10px;
  }

  .unlock-lang {
    gap: 8px;
  }
}

/* 外观照 LanguagePicker 的 compact 触发器（透明底、细边框、12px、右侧小箭头） */
.unlock-site-select {
  position: relative;
  display: inline-flex;
  align-items: center;
  color: var(--awd-text-2);

  &:hover:not(.is-disabled) {
    color: var(--awd-text);
  }

  &.is-busy {
    opacity: 0.7;
  }
}

.unlock-site-select-field {
  appearance: none;
  min-height: 28px;
  margin: 0;
  padding-block: 3px;
  padding-inline: 8px 24px;
  border: 1px solid var(--awd-border-subtle);
  border-radius: var(--awd-radius-md);
  background: transparent;
  color: inherit;
  font-family: inherit;
  font-size: var(--awd-panel-fs);
  line-height: 1.3;
  cursor: pointer;
  transition: border-color 0.15s;

  &:hover:not([disabled]),
  &:focus-visible {
    border-color: var(--awd-accent);
    outline: none;
  }

  &[disabled] {
    cursor: default;
  }

  option {
    color: var(--awd-text);
    background: var(--awd-surface);
  }
}

.unlock-site-caret {
  position: absolute;
  inset-inline-end: 8px;
  opacity: 0.6;
  pointer-events: none;
}

.unlock-foot-right {
  display: flex;
  align-items: center;
  gap: 16px;
}

.unlock-foot-link {
  color: var(--awd-text-2);
  cursor: pointer;

  &:hover {
    color: var(--awd-accent-text);
  }
}
</style>
