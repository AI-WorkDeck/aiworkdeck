<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!--
  系统设置的内容本体。

  从 pages/admin/admin.vue 整体抽出来，为的是**同一份内容有两个宿主**（照
  plugin-market.vue + MarketPane 的先例）：
   · 工作台中栏的「系统设置」标签（主用法，顶栏右上角头像下拉进来，
     照 market-detail 那套 tab 形制）；
   · pages/admin 薄壳页（直链、浏览器端、以及仓里十来处既有的
     navigateTo '/pages/admin/admin?nav=xxx'，一条都没断）。

  页面生命周期换成组件生命周期，别的一律没动：
    onLoad(query) → mounted()（query 由宿主经 initialNav / initialService 传进来）
    onUnload()    → beforeUnmount()
-->
<template>
  <view class="page-admin" :class="{ 'is-embedded': embedded, 'mcp-settings': activeNav === 'mcp', 'narrow-show-content': narrowShowContent }">
    <view class="admin-container">
      <!-- Sidebar -->
      <view class="admin-sidebar">
        <view class="nav-card">
            <!-- 整页形态（/pages/admin/admin、/pages/userprofile/userprofile）没有标签栏可退，自带一个回工作台的出口 -->
            <view v-if="!embedded" class="nav-back" role="button" tabindex="0" @tap="goBackToWorkbench" @keydown.enter.stop.prevent="goBackToWorkbench">
              <text>{{ $t('admin.backToWorkbench') }}</text>
            </view>
            <!-- 紧凑用户行取代了原来单独一张大居中头像卡（dev-board#892）：
                 头像可点：local-mode 且已连接账户时写官网（展示名与头像的唯一权威源），
                 自建服务器仍走原来那条 uni.chooseImage + uploadAvatar。 -->
            <view class="sidebar-user-row" @tap="triggerAvatarUpload">
              <view class="user-avatar-wrapper">
                <image
                  v-if="userInfo.avatarUrl"
                  class="user-avatar"
                  :src="userInfo.avatarUrl"
                  mode="aspectFill"
                />
                <view v-else class="user-avatar-placeholder">
                  <AvatarInitial :name="userInfo.displayName" text-class="avatar-text" />
                </view>
              </view>
              <view class="sidebar-user-info">
                <text class="user-name">{{ shownName(userInfo.displayName) }}</text>
              </view>
            </view>
            <!-- 三组：「个人」、「系统」（原系统设置各分区）与垫底的「我的工作」（原个人中心的工作记录等四栏）。
                 分组只是排版，可见性仍由 visibleNavItems 一处决定
                 （desktopOnly + 系统组要 isAdmin）。 -->
            <view v-for="group in navGroups" :key="group.key" class="nav-group">
              <text class="nav-group-title">{{ group.label }}</text>
              <view class="nav-list">
                  <view
                    v-for="nav in group.items"
                    :key="nav.key"
                    class="nav-item"
                    :class="{ active: activeNav === nav.key }"
                    @tap="onNavTap(nav)"
                  >
                    <text class="nav-text">{{ nav.label }}</text>
                  </view>
              </view>
            </view>
        </view>

        <!-- 关于（AGPL §0 Appropriate Legal Notices）。
             常显、不可关闭、不随 activeNav 变化：许可与商标告示的要求是「用户看得到」，
             不是「用户翻到某个页签才看得到」。刻意**不**挂在「软件更新」分区那行版本号下面
             ——那个分区 desktopOnly + 仅管理员可见，普通用户和浏览器端根本进不去。
             版本号在桌面端由 loadUpdateStatus() 填，浏览器端取不到就只显示产品名。 -->
        <view class="legal-notice">
          <text class="legal-line legal-strong">{{ legalProductLine }}</text>
          <text class="legal-line">{{ $t('admin.legalLicense') }}</text>
          <view v-if="LEGAL_URLS" class="legal-line legal-links">
            <text>{{ $t('admin.legalSourceLabel') }}</text>
            <text class="legal-link" @tap="openLegalLink(LEGAL_URLS.source)">{{ LEGAL_URLS.source }}</text>
            <text> · {{ $t('admin.legalLicenseLabel') }}</text>
            <text class="legal-link" @tap="openLegalLink(LEGAL_URLS.license)">LICENSE</text>
            <template v-if="!UPSTREAM_NOTICE">
              <text> · {{ $t('admin.legalTrademarkLabel') }}</text>
              <text class="legal-link" @tap="openLegalLink(LEGAL_URLS.trademarks)">TRADEMARKS.md</text>
            </template>
          </view>
          <view v-if="!UPSTREAM_NOTICE" class="legal-line legal-links">
            <text class="legal-link" @tap="openContributors">{{ $t('admin.legalContributors') }}</text>
          </view>
          <!-- 换标的产品：版权行只写自己的公司，另起一行原样写明原项目（不翻译）；商标说明是我们自己的，不替别人声明 -->
          <text class="legal-line">{{ UPSTREAM_NOTICE || $t('admin.legalTrademark') }}</text>
        </view>
      </view>

      <!-- 右侧内容 -->
      <view class="admin-main awd-set-container">
        <view class="narrow-back-bar" role="button" tabindex="0" @tap="narrowShowContent = false" @keydown.enter.stop.prevent="narrowShowContent = false" @keydown.space.stop.prevent="narrowShowContent = false">
          <text class="narrow-back-btn">‹ {{ $t('shell.back') }}</text>
          <text class="narrow-back-title">{{ activeNavLabel }}</text>
        </view>
        <!-- 配置管理 -->
        <!-- 「系统配置」这个分区已整体撤掉（2026-08-18）。它到最后只剩两样东西，
             各自都有更该待的地方：
             ① OpenRouter 的 Key 与地址 → 「AI 功能设置」的供应商单选下面（选中那一档才出现）；
             ② 界面语言 → 个人中心「设置」。语言是**每个人自己的偏好**（storage 权威源，
                人人可改、不要 admin 权限），摆在「系统管理」下面本身就是错的分类。
             留一个只剩一项、还配着一个存不了任何东西的「保存配置」按钮的分区，
             比没有这个分区更让人困惑。 -->

        <!-- AI 配置 -->
        <scroll-view
          v-if="activeNav === 'ai'"
          scroll-y
          class="config-scroll"
        >
          <OwnAiAccountsSection
            :focus-provider="ownAiFocusProvider"
            @active-changed="onOwnAiActiveChanged"
            @availability-changed="ownAiAvailable = $event"
          >
            <template #official-models>
              <SettingsSection :title="ownAiAvailable ? '' : $t('admin.aiSectionTitle')">
                  <!-- 老用户以前切过旧版供应商时，这里给一条提示 + 一键切回；否则整块不渲染。 -->
                  <view v-if="legacyProvider" class="awd-set-note warn">
                    <text class="awd-set-note-title">{{ $t('admin.legacyProviderTitle') }}</text>
                    <text>{{ $t('admin.legacyProviderBody') }}</text>
                    <text class="platform-link" @tap="switchToOfficialChannel">{{ $t('admin.switchToOfficialChannel') }}</text>
                  </view>

                  <view v-if="legacyProvider" class="section-divider"></view>
                  <view v-if="!ownAiAvailable" class="section-header-inline">
                      <text class="section-title-sm">{{ $t('admin.modelSelectionTitle') }}</text>
                  </view>
                  <!-- Q3：没登录时就地给「登录」，不再让人去找不存在的「右上角」 -->
                  <view v-if="modelCatalogNeedsSignIn" class="field-note field-note-warn catalog-signin">
                    <text>{{ $t('admin.catalogNeedsSignIn') }}</text>
                    <text class="platform-link" @tap="onLoginAccount">{{ $t('account.accountEntry.loginAccountButton') }}</text>
                  </view>
                  <text v-else-if="modelCatalogError" class="field-note field-note-warn">{{ modelCatalogError }}</text>
                  <SettingsRow :label="$t('admin.defaultModelLabel')" :hint="defaultModelHint">
                    <AwdSelect
                      class="mode-picker"
                      :range="modelLabels('defaultModel')"
                      :value="modelIndex('defaultModel')"
                      @change="onModelPick('defaultModel', $event)"
                    />
                  </SettingsRow>
                  <!-- 看不到「用哪家的 AI」登记区的人没有「当前账户」可言，说明只留前半句 -->
                  <SettingsRow :label="$t('admin.ownAi.auxTaskLabel')" :hint="ownAiAvailable ? $t('admin.ownAi.auxTaskHint') : $t('admin.ownAi.auxTaskHintShort')">
                    <AwdSelect
                      class="mode-picker"
                      :range="modelLabels('auxModel')"
                      :value="modelIndex('auxModel')"
                      @change="onModelPick('auxModel', $event)"
                    />
                  </SettingsRow>
                  <!-- 只给单独选过的人看：这个选择仍在生效、决定花费，不能看不到。看已保存的值，改回「继承」保存后才收起 -->
                  <SettingsRow v-if="storedModels.subagentModel" :label="$t('admin.subagentModelLabel')" :hint="$t('admin.subagentModelNote')">
                    <AwdSelect
                      class="mode-picker"
                      :range="modelLabels('subagentModel')"
                      :value="modelIndex('subagentModel')"
                      @change="onModelPick('subagentModel', $event)"
                    />
                  </SettingsRow>
                  <text v-if="catalogModels.some(isReferencePrice)" class="field-note">{{ $t('chat.modelPriceReference') }} · {{ $t('chat.modelPriceReferenceHint') }}</text>
              </SettingsSection>
            </template>
          </OwnAiAccountsSection>

          <SettingsSection :title="$t('chat.builtinWorkflowsFoldEntry')">
              <text class="field-note">
                {{ $t('chat.builtinWorkflowsSub') }}
              </text>
              <SettingsRow :label="$t('chat.builtinWorkflowsHeader')" :hint="$t('chat.builtinWorkflowsScope')">
                <button type="button" class="comp-btn" @tap="onNavTap({ key: 'workflows' })">{{ $t('chat.builtinWorkflowsAdvancedBtn') }}</button>
              </SettingsRow>
          </SettingsSection>

          <!-- 扫描件识别（OCR）：属于 AI 功能，原先误放在「账户与余额」里 -->
          <OcrRoutingSettings ref="ocrRouting" :key="'ocr-routing-' + identityCurrentId" />

          <!-- 保存按钮（仅在官方 AI 模式下需要保存官方模型下拉；自备账户模型即时保存） -->
          <view v-if="!ownAiActiveProvider" class="fixed-footer">
            <button
              class="btn-save"
              type="primary"
              :disabled="saving"
              :loading="saving"
              @tap="handleSave"
            >
              {{ $t('admin.saveConfigButton') }}
            </button>
          </view>
        </scroll-view>

        <scroll-view v-else-if="activeNav === 'mcp'" scroll-y class="config-scroll">
          <McpConnectionsPanel :focus-id="initialService" />
        </scroll-view>

        <!-- 账户与用量（仅桌面端：连接 产品账户、余额） -->
        <scroll-view
          v-else-if="activeNav === 'account'"
          scroll-y
          class="config-scroll"
        >
          <!-- 预扣提示 / 低余额提示。原属已撤销的「平台服务」分区顶部，随花费闸门
               一并搬来这里——它们是余额/预扣相关的通知，「账户与用量」是唯一还留着的家。
               ① 未结算的预扣。设计 §4.6 要求这笔钱「必须可解释」：一场两小时录音的预扣
               会把余额压低、进而让余额闸拦住 AI 对话——用户会同时发现转写和对话都停了，
               没有这一行他无从知道是转写占住的。
               ② 余额低于用户设定的阈值。只在**确知**余额时出现（读不到给 null，
               不拿「不知道」编一个数出来），阈值为 0 表示用户没启用这条提醒。 -->
          <view v-if="pendingHoldNotice" class="awd-set-note info">
            <text>{{ pendingHoldNotice }}</text>
          </view>
          <view v-if="lowBalanceNotice" class="awd-set-note warn">
            <text>{{ lowBalanceNotice }}</text>
          </view>

          <!-- 当前站点。摆在账户连接之前：账户 Key 是站点签发的，
               连接之前先知道自己在哪个站，才不会拿着另一个站的 Key 连不上。 -->
          <SettingsSection v-if="site.displayName" :title="$t('admin.siteSectionTitle')" :description="$t('admin.siteSectionSubtitle')">
              <SettingsRow :label="$t('admin.siteLabel')">
                <view class="awd-set-row-spread">
                  <text class="site-name">{{ site.displayName }}</text>
                  <view v-if="!site.pinned && siteSwitchTargets.length" class="awd-set-row-spread-actions">
                    <button
                      v-for="target in siteSwitchTargets"
                      :key="target.id"
                      class="comp-btn"
                      :disabled="siteBusy"
                      @tap="onSwitchSite(target)"
                    >
                      {{ siteBusy ? $t('admin.siteSwitching') : $t('admin.switchToSite', { name: target.displayName }) }}
                    </button>
                  </view>
                </view>
              </SettingsRow>
              <text v-if="site.pinned" class="awd-set-note info">
                {{ $t('admin.sitePinnedNote') }}
              </text>
              <text v-else-if="siteSwitchTargets.length" class="awd-set-note info">
                {{ $t('admin.siteSwitchNote') }}
              </text>
          </SettingsSection>

          <!-- 未连接：主动作是就地登录（登录后置，dev-board#1046）；粘 Key 退成高级入口 -->
          <SettingsSection v-if="accountLoadState !== 'ready'" :title="$t('admin.navAccount')">
              <text class="account-intro" role="status">{{ $t(accountLoadState === 'error' ? 'admin.accountStatusFailed' : 'admin.accountStatusLoading') }}</text>
              <button v-if="accountLoadState === 'error'" class="comp-btn" @tap="loadAccount">{{ $t('admin.accountStatusRetry') }}</button>
          </SettingsSection>
          <SettingsSection v-if="accountLoadState === 'ready' && !account.connected" :title="$t('admin.navAccount')" :description="$t('admin.accountSectionSubtitle')">
              <text class="account-intro">
                {{ $t('account.loginDialog.reason.settings') }}
              </text>
              <view class="account-connect-actions is-start">
                <button class="btn-primary account-login-btn" @tap="onLoginAccount">
                  {{ $t('account.accountEntry.loginAccountButton') }}
                </button>
              </view>
              <text class="account-advanced-toggle" @tap="keyPasteOpen = !keyPasteOpen">
                {{ keyPasteOpen ? $t('account.accountEntry.pasteKeyCollapse') : $t('account.accountEntry.pasteKeyAdvanced') }}
              </text>
              <template v-if="keyPasteOpen">
                <text class="account-intro">
                  {{ $t('admin.accountIntro') }}
                </text>
                <view class="account-link-row">
                  <button class="comp-btn" @tap="openAccountSite">{{ $t('admin.getKeyButton') }}</button>
                </view>
                <SettingsRow :label="$t('admin.accountKeyLabel')">
                  <input
                    v-model="accountKeyInput"
                    class="form-input"
                    :placeholder="$t('admin.accountKeyPlaceholder')"
                  />
                </SettingsRow>
                <!-- 与登录弹层同样的协议同意（绝不预勾选） -->
                <view class="account-consent">
                  <view class="account-consent-row" @tap="keyAgreementChecked = !keyAgreementChecked">
                    <view class="account-consent-mark" :class="{ checked: keyAgreementChecked }"></view>
                    <text class="account-consent-text">
                      {{ $t('onboarding.unlock.agreePrefix') }}{{ $t('onboarding.unlock.termsName') }}{{ $t('onboarding.unlock.agreeAnd') }}{{ $t('onboarding.unlock.privacyName') }}
                    </text>
                  </view>
                </view>
                <view class="account-connect-actions">
                  <button class="comp-btn" :disabled="accountBusy" @tap="onConnectAccount">
                    {{ accountBusy ? $t('admin.accountConnecting') : $t('admin.connectAccountButton') }}
                  </button>
                </view>
              </template>
          </SettingsSection>

          <!-- 手机端同步（登录后置，dev-board#1046）：原来没登录时静默不工作，现在如实说 + 给登录入口 -->
          <SettingsSection v-if="isDesktop && accountLoadState === 'ready'" :title="$t('account.accountEntry.mobileSyncTitle')" :description="$t('account.accountEntry.mobileSyncDesc')">
              <text class="account-intro">
                {{ account.connected ? $t('account.accountEntry.mobileSyncOn') : $t('account.accountEntry.mobileSyncNeedsLogin') }}
              </text>
              <view v-if="!account.connected" class="account-connect-actions is-start">
                <button class="comp-btn account-login-btn" @tap="onLoginForMobile">{{ $t('account.accountEntry.loginButton') }}</button>
              </view>
          </SettingsSection>

          <!-- 检查连接（dev-board#1918）：没登录、账户状态读不出来时也要在，那时最需要它 -->
          <SettingsSection v-if="isDesktop" :title="$t('connectionCheck.title')">
              <ConnectionCheck />
          </SettingsSection>

          <!-- 已连接：账户信息 + 余额 + 本地用量明细 -->
          <template v-if="accountLoadState === 'ready' && account.connected">
            <!-- 会员钱包卡（dev-board#183）：余额 + 充值 + 等级/成长值/升档进度。
                 原「余额」小指标行（account-metrics）已收进本卡，别再加回去。 -->
            <SettingsSection :title="$t(showTiers ? 'admin.walletCardTitle' : 'admin.walletBalanceLabel')" :description="showTiers && siteInUse && membershipData ? $t(isCnSite ? 'admin.walletCardSubtitle' : 'admin.walletCardSubtitleUsd') : ''">
                <view class="provider-card">
                  <view class="wallet-main">
                    <view class="wallet-left">
                      <text class="wallet-balance-label">{{ $t('admin.walletBalanceLabel') }}</text>
                      <text class="wallet-balance-value">{{ walletBalanceText }}</text>
                      <!-- 包晴天积分通道：不在本应用充值（dev-board BQT 积分通道） -->
                      <text v-if="isBqtBilling" class="account-note">{{ $t('admin.bqtPayInApp') }}</text>
                      <button v-else-if="topUpOffered" class="btn-primary wallet-recharge-btn" @tap="showRecharge = true">
                        {{ $t('admin.rechargeButton') }}
                      </button>
                    </view>
                    <view v-if="membershipData && showTiers" class="wallet-right">
                      <view class="wallet-tier-row">
                        <text class="wallet-tier-badge">{{ membershipTierName }}</text>
                        <text class="wallet-growth">{{ $t('admin.growthPointsLabel', { points: membershipData.growthPoints || 0 }) }}</text>
                      </view>
                      <template v-if="membershipData.nextTier">
                        <view class="wallet-progress-bar">
                          <view class="wallet-progress-fill" :style="{ width: tierProgressPercent + '%' }"></view>
                        </view>
                        <text class="wallet-progress-text">
                          {{ $t('admin.nextTierHint', { name: nextTierName, points: membershipData.nextTier.remainingPoints }) }}
                        </text>
                      </template>
                      <text v-else class="wallet-progress-text">{{ $t('admin.topTierReached') }}</text>
                      <text v-if="tierBonusPermille > 0" class="wallet-bonus">
                        {{ $t('admin.tierBonusNote', { percent: tierBonusPermille / 10 }) }}
                      </text>
                    </view>
                  </view>
                  <!-- Circle 联盟所徽章与包晴天晴天币月度额度（dev-board#1665） -->
                  <view v-if="walletCircleFirm" class="wallet-circle-badge">
                    <text class="wallet-circle-badge-text">
                      {{ $t('admin.walletCircleBadge', { firm: walletCircleFirm.name || walletCircleFirm.code, suffix: walletCircleFirm.suffix }) }}
                    </text>
                  </view>
                  <view v-if="walletBqtQingtian" class="wallet-qingtian-card">
                    <text class="wallet-qingtian-title">{{ $t('admin.walletQingtianTitle') }}</text>
                    <text class="wallet-qingtian-balance">{{ $t('admin.walletQingtianBalance', { remaining: walletBqtQingtian.remainingCoins, monthly: walletBqtQingtian.monthlyCoins }) }}</text>
                    <text class="wallet-qingtian-ratio">{{ $t('admin.walletQingtianRatio', { creditsPerCoin: walletBqtQingtian.creditsPerCoin }) }}</text>
                  </view>
                  <!-- 包晴天会员：等级、状态、到期、积分与折算 Credits（DeepSeek 用量优先扣积分）；取代上面的晴天币月度额度 -->
                  <view v-if="walletBqtMember" class="bqt-member-card">
                    <view class="bqt-member-head">
                      <text class="bqt-member-title">{{ $t('admin.bqtMemberTitle') }} · {{ $t(walletBqtMember.levelKey) }}</text>
                      <text class="bqt-member-status" :class="{ 'is-expired': !walletBqtMember.active }">
                        {{ walletBqtMember.active ? $t('admin.bqtStatusActive') : $t('admin.bqtStatusExpired') }}
                      </text>
                    </view>
                    <text v-if="walletBqtMember.expireAt" class="account-note">{{ $t('admin.bqtExpireAt', { date: formatUsageTime(walletBqtMember.expireAt) }) }}</text>
                    <text class="account-note">{{ $t('admin.bqtPointsLine', { points: walletBqtMember.points, credits: walletBqtMember.credits }) }}</text>
                    <text v-if="walletBqtMember.hasDebt" class="bqt-member-warn">{{ $t('admin.bqtDebtWarning', { count: walletBqtMember.failedCount, amount: walletBqtMember.outstandingCredits }) }}</text>
                    <text v-if="isBqtBilling" class="account-note">{{ $t('admin.bqtPayInApp') }}</text>
                    <text v-else-if="walletBqtMember.guidance === 'renew'" class="bqt-member-warn">{{ $t('admin.bqtRenewHint', { points: walletBqtMember.points }) }}</text>
                    <text v-else-if="walletBqtMember.guidance === 'wallet'" class="account-note">{{ $t('admin.bqtWalletHint') }}</text>
                    <text v-else class="account-note">{{ $t('admin.bqtPriorityNote') }}</text>
                  </view>
                  <!-- 兑换码 / Circle 联盟所邀请码绑定入口（储值入口，包晴天积分通道不显示） -->
                  <view v-if="codesOffered && !isBqtBilling" class="wallet-redeem-box">
                    <text class="wallet-redeem-label">{{ $t('admin.walletRedeemTitle') }}</text>
                    <view style="display: flex; gap: 8px; align-items: center;">
                      <input
                        class="form-input"
                        style="flex: 1;"
                        v-model="redeemCodeInput"
                        :disabled="redeemBusy"
                        :placeholder="$t('admin.walletRedeemPlaceholder')"
                        @confirm="onRedeemCode"
                      />
                      <button class="comp-btn" :disabled="redeemBusy || !redeemCodeInput.trim()" @tap="onRedeemCode">
                        {{ redeemBusy ? $t('admin.walletRedeemSubmitting') : $t('admin.walletRedeemBtn') }}
                      </button>
                    </view>
                  </view>
                  <!-- 等级规则：七档表全部来自 getAccountMembership 的 tiers，不在前端硬编码第二份 -->
                  <view v-if="showTiers && membershipData" class="wallet-rules">
                    <view class="wallet-rules-head">
                      <text class="wallet-rules-toggle" @tap="tierRulesOpen = !tierRulesOpen">
                        {{ tierRulesOpen ? $t('admin.tierRulesCollapse') : $t('admin.tierRulesToggle') }}
                      </text>
                      <text class="wallet-rules-link" @tap="openMembershipRules">{{ $t('admin.membershipRulesLink') }}</text>
                    </view>
                    <view v-if="tierRulesOpen && membershipTiers.length" class="wallet-tier-table">
                      <view class="wallet-tier-tr wallet-tier-th">
                        <text class="wallet-tier-td">{{ $t('admin.tierColName') }}</text>
                        <text class="wallet-tier-td">{{ $t('admin.tierColThreshold') }}</text>
                        <text class="wallet-tier-td">{{ $t('admin.tierColBonus') }}</text>
                      </view>
                      <view
                        v-for="tier in membershipTiers"
                        :key="tier.key"
                        class="wallet-tier-tr"
                        :class="{ 'is-current': membershipData && membershipData.tier && tier.key === membershipData.tier.key }"
                      >
                        <text class="wallet-tier-td">{{ tierDisplayName(tier) }}</text>
                        <text class="wallet-tier-td">{{ tier.threshold || 0 }}</text>
                        <text class="wallet-tier-td">{{ tier.bonusPermille > 0 ? $t('admin.tierBonusCell', { percent: tier.bonusPermille / 10 }) : '—' }}</text>
                      </view>
                    </view>
                  </view>
                </view>
            </SettingsSection>

            <SettingsSection v-if="subscription && plan" :title="plan.title" :description="$t('admin.subscriptionSeparate')">
              <view v-if="subscription.active" class="provider-card">
                <text class="provider-name">{{ $t('admin.subscriptionMonth', { used: subscriptionAmount(subscription.monthlyUsedCents), limit: subscriptionAmount(subscription.monthlyLimitCents) }) }}</text>
                <text v-if="hasWeeklyLimit(subscription.monthlyLimitCents, subscription.weeklyLimitCents)" class="account-note">{{ $t('admin.subscriptionWeek', { used: subscriptionAmount(subscription.weeklyUsedCents), limit: subscriptionAmount(subscription.weeklyLimitCents) }) }}</text>
                <text v-if="hasWeeklyLimit(subscription.monthlyLimitCents, subscription.weeklyLimitCents)" class="account-note">{{ $t('admin.subscriptionReset', { date: formatUsageTime(subscription.weeklyEnd) }) }}</text>
                <text class="account-note">{{ $t('admin.subscriptionEnds', { date: formatUsageTime(subscription.periodEnd) }) }}</text>
                <text class="account-note">{{ $t(subscription.walletFallbackEnabled ? 'admin.subscriptionFallbackOn' : 'admin.subscriptionFallbackOff') }}</text>
                <text v-if="isBqtBilling" class="account-note">{{ $t('admin.bqtPayInApp') }}</text>
                <view v-else class="comp-actions">
                  <button v-if="isCnSite" class="comp-btn" @tap="onSubscribePro">{{ $t('admin.subscriptionRenewBtn') }}</button>
                  <button class="comp-btn" @tap="openSubscriptionAccount">{{ $t('admin.subscriptionManage') }}</button>
                </view>
              </view>
              <view v-else class="provider-card">
                <text class="account-note">{{ plan.inactiveNote }}</text>
                <!-- 首次价和之后的价总是一起写；官网没答的那一行不显示（dev-board#2827） -->
                <text v-if="pro" class="account-note">{{ pro.intro ? $t('prices.proTerms', pro) : $t('prices.proPrice', { price: pro.standard }) }}</text>
                <text v-if="proContents.aiUse" class="account-note">{{ $t(proContents.aiUse.weekly ? 'prices.aiUse' : 'prices.aiUseNoWeek', proContents.aiUse) }}</text>
                <text v-if="proContents.storage" class="account-note">{{ $t('prices.storage', { size: proContents.storage }) }}</text>
                <text class="account-note">{{ $t('prices.noRenewal') }}</text>
                <text v-if="isBqtBilling" class="account-note">{{ $t('admin.bqtPayInApp') }}</text>
                <button v-else class="comp-btn" @tap="isCnSite ? onSubscribePro() : openSubscriptionAccount()">{{ isCnSite ? plan.cta : $t('admin.subscriptionSubscribeBtn') }}</button>
              </view>
            </SettingsSection>

            <SettingsSection :title="$t('admin.accountTitle')" :description="$t('admin.accountConnectedSubtitle')">
                <!-- 账户卡（dev-board#200/#205）：一行排布——左边身份（头像/展示名），
                     右边两个动作按齐。「断开连接」已统一成「退出登录」（utils/signOut.js
                     唯一编排：摘账户连接，账户模式顺带清授权票据，回启动页重跑分流）。
                     用户名一行已按 Spec §6 去掉：它是 uid，不是名字，用户分不清两者。 -->
                <view class="provider-card account-card">
                  <!-- 姓名引导：手机号注册的默认展示名是打码手机号，同事在案卷里看到的就是它 -->
                  <view v-if="accountProfile.displayNameIsDefault" class="account-name-nudge" @tap="goFillName">
                    <text class="account-name-nudge-text">{{ $t('account.nameNudgeText') }}</text>
                  </view>
                  <view class="account-row">
                    <view class="account-avatar">
                      <AvatarInitial :name="account.displayName" text-class="account-avatar-text" />
                    </view>
                    <view class="account-identity">
                      <text class="provider-name">{{ shownName(account.displayName) }}</text>
                      <text v-if="accountPlanLabel" class="account-sub">{{ accountPlanLabel }}</text>
                    </view>
                    <view class="account-actions">
                      <button class="comp-btn" :disabled="entitlementBusy" @tap="onRefreshEntitlements">
                        {{ entitlementBusy ? $t('admin.refreshing') : $t('admin.refreshEntitlementsButton') }}
                      </button>
                      <button class="comp-btn danger" @tap="onSignOut">{{ $t('account.logoutBtn') }}</button>
                    </view>
                  </view>
                  <!-- 官网不可达：只降级平台数字，本地统计照常。
                       余额展示已随钱包卡（上方）收编，这里只剩不可达提示 -->
                  <text v-if="!accountPlatformReachable" class="account-note">
                    {{ (accountPlatform && accountPlatform.message) || $t('admin.platformUnreachable') }}
                  </text>
                  <!-- 购买在官网完成，桌面端拉一次即可看到新解锁的功能 -->
                  <text v-if="sellsAnything" class="account-hint">{{ $t('admin.refreshEntitlementsHint') }}</text>
                  <!-- 团队一行（设计 §10.4 第 2 条）：账户与团队是同一件事的两面，
                       在这里看得见「我在不在团队里」，并且能一步走过去。
                       取不到时整行不渲染——不拿「未加入」去顶「没问出来」。 -->
                  <view v-if="teamLine.loaded" class="account-team-row">
                    <text class="account-team-text">
                      {{ $t('team.accountRowLabel') }}：{{ teamLineText }}
                    </text>
                    <text class="account-team-link" @tap="onNavTap({ key: 'team' })">
                      {{ $t('team.goTeam') }}
                    </text>
                  </view>
                </view>
            </SettingsSection>

            <SettingsSection :title="$t('admin.recentUsageTitle')" :description="$t('admin.recentUsageSubtitle')">
                <view v-if="!accountUsageRows.length" class="empty">
                  <text class="empty-text">{{ $t('admin.noUsage') }}</text>
                </view>
                <view
                  v-for="(row, idx) in accountUsageRows"
                  :key="'usage-' + idx"
                  class="usage-row"
                >
                  <view class="usage-main">
                    <text class="usage-model">{{ row.model || $t('admin.unknownModel') }}</text>
                    <text class="usage-time">
                      {{ formatUsageTime(row.createdAt) }}
                      <text v-if="usageNotes(row)">{{ usageNotes(row) }}</text>
                    </text>
                  </view>
                  <view class="usage-numbers">
                    <text v-if="row.totalTokens || row.model" class="usage-tokens">{{ row.totalTokens || 0 }} tokens</text>
                    <text class="usage-cost" :title="usageCostExact(row)">{{ usageCostText(row) }}</text>
                  </view>
                </view>
            </SettingsSection>
          </template>

          <!-- 团队 vault 位置（dev-board#1895，仅桌面端） -->
          <VaultLocationSetting />

          <!-- 本机工作区（免登身份）。只在本机确实有一个以上账号时出现——
               绝大多数安装只有一个，摆一张永远只有一行的卡片是噪音。
               这里是选错工作区之后的补救入口：老安装的库里常有多个历史账号，
               启动时的选择页只出现一次。 -->
          <SettingsSection v-if="identityCandidates.length > 1" :title="$t('admin.identitySectionTitle')" :description="$t('admin.identitySectionSubtitle')">
              <view
                v-for="item in identityCandidates"
                :key="item.userId"
                class="comp-row"
              >
                <view class="comp-main">
                  <text class="comp-name">{{ item.displayName || item.username }}</text>
                  <text class="comp-sub">
                    {{ $t('admin.identityMeta', { username: item.username, projects: item.projectCount, files: item.fileCount }) }}
                  </text>
                </view>
                <view class="comp-actions">
                  <text v-if="item.userId === identityCurrentId" class="account-note">{{ $t('admin.identityCurrent') }}</text>
                  <button
                    v-else
                    class="comp-btn"
                    :disabled="identityBusy"
                    @tap="onSwitchIdentity(item)"
                  >
                    {{ $t('admin.switchButton') }}
                  </button>
                </view>
              </view>
          </SettingsSection>

          <!-- 花费闸门。原属已撤销的「平台服务」分区，官方版全部外部服务统一平台代采后
               那个分区已无实际作用；这张卡是其中仍然真实的功能，随通知一起搬来本分区末尾
               （刻意放在最后，减少与本分区其它改动的冲突面）。
               设计 §4.9 的用户闸：超过上限时问一句「是否继续」，是可恢复的确认而不是失败。
               刻意不做「每次调用前弹确认」——与「零配置、少打扰」的产品目标冲突，设计里明确否了。 -->
          <SettingsSection :title="$t('platform.budgetTitle')" :description="$t('platform.budgetSubtitle')">
              <view v-if="usageTotalText" class="platform-row-head">
                <text class="platform-usage">{{ usageTotalText }}</text>
              </view>

              <SettingsRow :label="$t('platform.budgetLowBalanceLabel')" :hint="$t('platform.budgetLowBalanceNote')">
                <input
                  v-model="budgetForm.lowBalance"
                  class="form-input"
                  type="digit"
                  :placeholder="walletCurrencySymbol"
                />
              </SettingsRow>

              <text v-if="!platformRemote.pricingAvailable" class="field-note region-summary-note">
                {{ $t('platform.usageUnavailable') }}
              </text>

              <view class="platform-budget-actions">
                <button class="comp-btn primary" :disabled="budgetBusy" @tap="onSaveBudget">
                  {{ $t('platform.budgetSave') }}
                </button>
              </view>
          </SettingsSection>
        </scroll-view>

        <!-- 组件管理（仅桌面端：Office 插件、本地模型下载与服务启用） -->
        <scroll-view
          v-else-if="activeNav === 'components'"
          scroll-y
          class="config-scroll"
        >
          <OfficeAddinSection />
          <!-- 与首次登录面板共用同一张卡片：两处口径漂移的代价是用户在一处看到
               「已就绪」、另一处看到「未安装」，谁都不知道该信哪个。 -->
          <SettingsSection :title="$t('admin.navComponents')" :description="$t('admin.componentsSubtitle')">
              <view v-if="optional.state.loading" class="empty">
                <text class="empty-text">{{ $t('admin.loadingDots') }}</text>
              </view>
              <view v-for="item in optional.state.items" :key="item.packId" class="comp-item">
                <OptionalComponentCard
                  :item="item"
                  :selectable="false"
                  :busy="optional.state.activeCount > 0"
                  @install="onInstallComponent"
                  @retry="onInstallComponent"
                  @update="onUpdateComponent"
                  @cancel="onCancelComponent"
                />
                <view v-if="item.phase === 'ready'" class="comp-actions">
                  <button class="comp-btn danger" @tap="handleComponentRemove(item)">
                    {{ $t('common.delete') }}
                  </button>
                </view>
              </view>
              <view v-for="item in optional.state.excluded" :key="'excluded-' + item.packId" class="comp-item comp-excluded">
                <OptionalComponentCard :item="item" :selectable="false" />
              </view>
          </SettingsSection>
          <PluginPacksPanel />
          <ExternalDependenciesPanel />
        </scroll-view>

        <!-- 软件更新（仅桌面端）：后台准备，安全退出后安装。 -->
        <scroll-view
          v-else-if="activeNav === 'updates'"
          scroll-y
          class="config-scroll"
        >
          <SettingsSection :title="$t('admin.navUpdates')" :description="$t('admin.updatesSubtitle')">
              <view class="comp-row">
                <view class="comp-main">
                  <text class="comp-name">{{ $t('admin.currentVersion', { version: update.effectiveVersion || '-' }) }}</text>
                  <text class="comp-sub">
                    <text v-if="update.effectiveVersion !== update.appVersion">{{ $t('admin.updateBaseAndPatch', { app: update.appVersion, effective: update.effectiveVersion }) }}</text>
                    <text v-else>{{ $t('admin.fullInstallerVersion') }}</text>
                    <text v-if="update.checkedAt"> · {{ $t('admin.lastChecked', { time: formatUpdateTime(update.checkedAt) }) }}</text>
                  </text>
                  <text v-if="update.phase === 'checking'" class="comp-sub">{{ $t('admin.checkingUpdate') }}</text>
                  <text v-else-if="update.phase === 'downloading'" class="comp-sub">
                    {{ update.progress?.component === 'installer' ? $t('admin.downloadingInstaller') : (update.progress && update.progress.component ? $t('admin.downloadingPatchComp', { name: update.progress.component }) : $t('admin.downloadingPatch')) }}
                  </text>
                  <text v-else-if="update.phase === 'preparing'" class="comp-sub">{{ $t(updatePreparingKey) }}</text>
                  <text v-else-if="update.phase === 'ready'" class="comp-sub">
                    {{ updateHold.busy ? $t('shell.updateWaitFiles') : $t('admin.updateReady', { version: update.available && update.available.version }) }}
                  </text>
                  <text v-else-if="update.phase === 'error'" class="comp-error">{{ $t('admin.updateCheckFailedMsg', { error: update.error }) }}</text>
                  <text v-else-if="update.verifyBlocked" class="comp-sub">{{ $t('admin.updateVerifyBlocked') }}</text>
                  <text v-else-if="update.checkedAt && !update.majorAvailable" class="comp-sub">{{ $t('admin.upToDate') }}</text>
                  <view v-if="update.phase === 'downloading' && update.progress && update.progress.total" class="comp-progress">
                    <view
                      class="comp-progress-fill"
                      :style="{ width: Math.min(100, Math.round(update.progress.received / update.progress.total * 100)) + '%' }"
                    />
                  </view>
                </view>
                <view class="comp-actions">
                  <button
                    v-if="update.phase === 'ready'"
                    class="comp-btn primary"
                    :disabled="updateHold.busy"
                    @tap="handleUpdateRestart"
                  >
                    {{ $t('admin.restartNowButton') }}
                  </button>
                  <button
                    v-else
                    class="comp-btn"
                    :disabled="['checking', 'downloading', 'preparing'].includes(update.phase)"
                    @tap="handleUpdateCheck"
                  >
                    {{ $t('admin.checkUpdateButton') }}
                  </button>
                </view>
              </view>
              <view v-if="update.majorAvailable" class="comp-row">
                <view class="comp-main">
                  <text class="comp-name">{{ $t('admin.majorReleased', { version: update.majorAvailable.major }) }}</text>
                  <text class="comp-sub">{{ $t('admin.majorNote') }}</text>
                </view>
                <view class="comp-actions">
                  <button class="comp-btn primary" @tap="handleUpdateOpenDownload">{{ $t('admin.goDownloadButton') }}</button>
                </view>
              </view>
          </SettingsSection>
        </scroll-view>

        <!-- 数据统计（匿名使用统计开关 + 本地使用统计） -->
        <scroll-view
          v-else-if="activeNav === 'telemetry'"
          scroll-y
          class="config-scroll"
        >
          <!-- 隐私与数据：跨境传输同意 / 匿名使用统计开关 / 文档属性 / 本地使用统计 都收在这一页 -->
          <SettingsSection v-if="crossBorderApplies" :title="$t(modelsLabelled ? 'admin.leaveModelsTitle' : isCnSite ? 'onboarding.unlock.crossBorderNoticeTitleDomestic' : 'admin.consentTitle')">
              <!-- 跨境传输的单独同意（个保法第三十九条）。官方通道会把内容送往境外，
                 所以征求同意的站点上它恒显示（站点表 cross-border-consent: false 的站点不显示）。
                 绝不预勾选——预勾选的同意是无效的。 -->
            <view class="consent-box">
              <text class="consent-body">{{ $t(isCnSite ? 'onboarding.unlock.crossBorderNoticeBodyDomestic' : 'onboarding.unlock.crossBorderNoticeBody') }}</text>
              <view class="consent-check" :class="{ 'is-locked': consentLocked }" :aria-disabled="consentLocked ? 'true' : 'false'" @tap="toggleCrossBorderConsent">
                <view class="consent-box-mark" :class="{ checked: crossBorderConsented }"></view>
                <text class="consent-check-label">{{ $t(isCnSite ? 'onboarding.unlock.crossBorderLabelDomestic' : 'admin.consentCheckLabel') }}</text>
              </view>
              <text v-if="crossBorderConsentAt" class="consent-meta">{{ $t('admin.consentAt', { time: formatConsentAt }) }}</text>
              <text v-else class="consent-meta" role="status">{{ $t(modelsLabelled ? 'admin.leaveModelsMissing' : 'admin.consentMissing') }}</text>
              <text v-if="consentLocked && !isDesktop" class="consent-meta">{{ $t('platform.consentWithdrawByAdmin') }}</text>
              <text class="consent-link" @tap="openPrivacyCrossBorder">{{ $t('admin.consentPrivacyLink') }}</text>
            </view>
          </SettingsSection>

          <SettingsSection v-if="cloudConsentAnswer !== null" :title="$t('cloudConsent.setting')">
            <view class="consent-box"><CloudAiConsentCard setting :answer="cloudConsentAnswer" /></view>
          </SettingsSection>

          <SettingsSection :title="$t('admin.telemetrySectionTitle')" :description="$t('admin.telemetrySubtitle')">
              <view class="provider-card">
                <view class="provider-header telemetry-switch-row">
                  <view class="telemetry-switch-info">
                    <text class="provider-name">{{ $t('admin.telemetryRollupTitle') }}</text>
                    <text class="telemetry-switch-desc">
                      {{ $t('admin.telemetryRollupDesc') }}
                    </text>
                  </view>
                  <AwdSwitch
                    :checked="telemetrySettings.rollupEnabled"
                    :disabled="telemetryBusy || !isAdminUser"
                    @change="onToggleTelemetry('rollupEnabled', $event)"
                  />
                </view>
              </view>
              <view class="provider-card">
                <view class="provider-header telemetry-switch-row">
                  <view class="telemetry-switch-info">
                    <text class="provider-name">{{ $t('admin.telemetryEventsTitle') }}</text>
                    <text class="telemetry-switch-desc">
                      {{ $t('admin.telemetryEventsDesc') }}
                    </text>
                  </view>
                  <AwdSwitch
                    :checked="telemetrySettings.eventsEnabled"
                    :disabled="telemetryBusy || !isAdminUser"
                    @change="onToggleTelemetry('eventsEnabled', $event)"
                  />
                </view>
              </view>
              <view class="telemetry-privacy-note">
                <text class="telemetry-privacy-title">{{ $t('admin.telemetryPrivacyTitle') }}</text>
                <text class="telemetry-privacy-line">{{ $t('admin.telemetryPrivacyLine') }}</text>
              </view>
          </SettingsSection>

          <DocGeneratorSetting :disabled="!isAdminUser" />

          <SettingsSection v-if="isAdminUser" :title="$t('admin.localStatsTitle')" :description="$t('admin.localStatsSubtitle')">
              <template #actions>
                <view class="telemetry-days-row">
                  <text
                    v-for="d in [7, 30, 90]"
                    :key="d"
                    class="telemetry-days-btn"
                    :class="{ active: telemetryDays === d }"
                    @tap="setTelemetryDays(d)"
                  >{{ $t('admin.lastNDays', { n: d }) }}</text>
                </view>
              </template>
              <template v-if="telemetrySummary">
                <view class="telemetry-kpi-row">
                  <view class="telemetry-kpi">
                    <text class="telemetry-kpi-num">{{ telemetrySummary.counters['ai.turn'] || 0 }}</text>
                    <text class="telemetry-kpi-label">{{ $t('admin.kpiTurns') }}</text>
                  </view>
                  <view class="telemetry-kpi">
                    <text class="telemetry-kpi-num">{{ telemetrySummary.counters['ai.tool'] || 0 }}</text>
                    <text class="telemetry-kpi-label">{{ $t('admin.kpiTools') }}</text>
                  </view>
                  <view class="telemetry-kpi">
                    <text class="telemetry-kpi-num">{{ telemetrySummary.editorActions.agent || 0 }}</text>
                    <text class="telemetry-kpi-label">{{ $t('admin.kpiAgentEdits') }}</text>
                  </view>
                </view>
                <view
                  v-if="telemetrySummary.byMatterCategory.length || telemetrySummary.byTool.length"
                  class="telemetry-list-columns"
                >
                  <view v-if="telemetrySummary.byMatterCategory.length" class="telemetry-list">
                    <text class="telemetry-list-title">{{ $t('admin.matterCategoryTitle') }}</text>
                    <view v-for="item in telemetrySummary.byMatterCategory" :key="'m-' + item.name" class="telemetry-list-row">
                      <text class="telemetry-list-name">{{ matterTypeLabel(item.name, $t) }}</text>
                      <text class="telemetry-list-count">{{ item.count }}</text>
                    </view>
                  </view>
                  <view v-if="telemetrySummary.byTool.length" class="telemetry-list">
                    <text class="telemetry-list-title">{{ $t('admin.topToolsTitle') }}</text>
                    <view v-for="item in telemetrySummary.byTool.slice(0, 8)" :key="'t-' + item.name" class="telemetry-list-row">
                      <text class="telemetry-list-name" :title="item.name">{{ toolDisplayName(item.name) }}</text>
                      <text class="telemetry-list-count">{{ item.count }}</text>
                    </view>
                  </view>
                </view>
              </template>
              <text v-else class="telemetry-empty">{{ $t('admin.telemetryEmpty') }}</text>
          </SettingsSection>
        </scroll-view>

        <!-- 用户反馈：谁在什么时候提了什么，以及优化者把它办到哪一步了 -->
        <scroll-view
          v-else-if="activeNav === 'feedback'"
          scroll-y
          class="config-scroll"
        >
          <!-- 优化者是维护者侧能力：只有这台机器的后端配了 optimizer.* 才展示；
               普通用户的机器 enabled 恒为 false，只看得到下面的反馈记录 -->
          <SettingsSection v-if="optimizer.enabled" :title="$t('admin.optimizerTitle')" :description="$t('admin.optimizerSubtitle')">
              <view class="fb-status-row">
                <view class="fb-status-cell">
                  <text class="fb-status-label">{{ $t('admin.statusLabelText') }}</text>
                  <text class="fb-status-value">
                    {{ optimizer.enabled ? (optimizer.running ? $t('admin.optimizerRunningNow') : $t('admin.enabledText')) : $t('admin.notEnabledText') }}
                  </text>
                </view>
                <view class="fb-status-cell">
                  <text class="fb-status-label">{{ $t('admin.scheduleLabel') }}</text>
                  <text class="fb-status-value mono">{{ optimizer.cron || '—' }}</text>
                </view>
                <view class="fb-status-cell">
                  <text class="fb-status-label">{{ $t('admin.pendingLabel') }}</text>
                  <text class="fb-status-value">{{ optimizer.pending }}</text>
                </view>
                <view class="fb-status-cell">
                  <text class="fb-status-label">{{ $t('admin.notifyChannelLabel') }}</text>
                  <text class="fb-status-value">
                    {{ optimizer.notifyReady ? optimizer.notifyChannel : (optimizer.notifyIssue || $t('admin.notConfigured')) }}
                  </text>
                </view>
                <view class="fb-status-cell">
                  <text class="fb-status-label">{{ $t('admin.lastRunLabel') }}</text>
                  <text class="fb-status-value">{{ optimizer.lastRunAt || $t('admin.never') }}</text>
                </view>
              </view>
              <view class="fb-actions">
                <text class="fb-btn" @tap="reloadFeedbackPanel">{{ $t('admin.refreshButton') }}</text>
                <text
                  class="fb-btn primary"
                  :class="{ disabled: !optimizer.enabled || optimizer.running }"
                  @tap="triggerOptimizer"
                >{{ $t('admin.runNowButton') }}</text>
              </view>
              <text v-if="optimizer.lastReportText" class="fb-report">{{ optimizer.lastReportText }}</text>
          </SettingsSection>

          <SettingsSection :title="$t('admin.feedbackRecordsTitle')" :description="$t('admin.feedbackRecordsSubtitle')">
              <template #actions>
                <view class="telemetry-days-row">
                  <text
                    v-for="f in feedbackFilters"
                    :key="'ff-' + f.key"
                    class="telemetry-days-btn"
                    :class="{ active: feedbackFilter === f.key }"
                    @tap="setFeedbackFilter(f.key)"
                  >{{ f.label }}</text>
                </view>
              </template>
              <view v-if="!feedbackList.length" class="telemetry-empty">
                <text>{{ feedbackLoading ? $t('common.loading') : $t('admin.noFeedbackYet') }}</text>
              </view>
              <view
                v-for="fb in feedbackList"
                :key="'fb-' + fb.id"
                class="fb-item"
                @tap="toggleFeedbackDetail(fb.id)"
              >
                <view class="fb-item-head">
                  <text class="fb-chip" :class="'fb-chip-' + fb.status.toLowerCase()">{{ statusLabel(fb.status) }}</text>
                  <text v-if="fb.priorityReview" class="fb-chip fb-chip-failed">{{ $t('feedback.priorityReview') }}</text>
                  <text v-if="fb.reviewOverdue" class="fb-chip fb-chip-failed">{{ $t('feedback.reviewOverdue') }}</text>
                  <text class="fb-item-title">#{{ fb.id }} · {{ fb.kind === 'IDEA' ? $t('admin.kindIdea') : $t('admin.kindBug') }}</text>
                  <text class="fb-item-meta">{{ fb.username || $t('admin.unknownUser') }} · {{ shortTime(fb.createdAt) }}</text>
                </view>
                <text class="fb-item-text">{{ fb.text || fb.voiceTranscript || $t('admin.onlyAttachment') }}</text>
                <view class="fb-item-sub">
                  <text class="fb-item-tag">{{ fb.page || $t('admin.unknownPage') }}</text>
                  <text class="fb-item-tag">{{ fb.appVersion || '—' }}</text>
                  <text v-if="fb.triageVerdict" class="fb-item-tag">{{ $t('admin.triageLabel', { verdict: verdictLabel(fb.triageVerdict) }) }}</text>
                  <text v-if="fb.prUrl" class="fb-item-tag link" @tap.stop="openPr(fb.prUrl)">
                    {{ fb.status === 'PR_OPENED' ? $t('admin.viewPr') : $t('admin.viewIssue') }}
                  </text>
                </view>

                <view v-if="feedbackDetail && feedbackDetail.id === fb.id" class="fb-detail" @tap.stop>
                  <view v-if="feedbackDetail.attachments && feedbackDetail.attachments.length" class="fb-atts">
                    <template v-for="a in feedbackDetail.attachments" :key="'a-' + a.id">
                      <image
                        v-if="a.type === 'IMAGE'"
                        class="fb-att-img"
                        mode="aspectFill"
                        :src="attachmentUrl(fb.id, a.id)"
                        @tap.stop="previewAttachment(fb.id, a.id)"
                      />
                      <text v-else class="fb-item-tag link" @tap.stop="previewAttachment(fb.id, a.id)">
                        {{ $t('admin.voiceSize', { size: Math.round((a.sizeBytes || 0) / 1024) }) }}
                      </text>
                    </template>
                  </view>
                  <text v-if="fb.voiceTranscript" class="fb-detail-line">{{ $t('admin.voiceTranscript', { text: fb.voiceTranscript }) }}</text>
                  <text v-if="feedbackDetail.triageText" class="fb-detail-line">{{ feedbackDetail.triageText }}</text>
                  <text v-if="fb.lastError" class="fb-detail-line err">{{ $t('admin.lastError', { error: fb.lastError }) }}</text>
                  <text class="fb-detail-label">{{ $t('admin.contextLabel') }}</text>
                  <text class="fb-detail-pre">{{ feedbackDetail.contextText }}</text>
                </view>
              </view>
          </SettingsSection>
        </scroll-view>

        <!-- 「个人」组四栏（2026-08-20 从个人中心并进来）。四段内容各自成组件，
             都只在被选中时渲染，各自的 mounted 就是那一次数据加载。 -->
        <scroll-view v-else-if="activeNav === 'work_log'" scroll-y class="config-scroll">
          <PersonalWorkLogPanel />
        </scroll-view>
        <scroll-view v-else-if="activeNav === 'case_intake'" scroll-y class="config-scroll">
          <PersonalCaseIntakePanel :project-id="projectId" />
        </scroll-view>
        <scroll-view v-else-if="activeNav === 'favorites'" scroll-y class="config-scroll">
          <PersonalFavoritesPanel />
        </scroll-view>
        <scroll-view v-else-if="activeNav === 'todos'" scroll-y class="config-scroll">
          <PersonalTodosPanel />
        </scroll-view>
        <scroll-view v-else-if="activeNav === 'personal_settings'" scroll-y class="config-scroll">
          <!-- Q9：「个人资料与登录」页没登录时，第一屏先给登录，而不是语言和退出设置 -->
          <SettingsSection v-if="isDesktop && accountLoadState === 'ready' && !account.connected" :title="$t('admin.signInCardTitle')" :description="$t('admin.signInCardText')">
            <button class="btn-primary account-login-btn" @tap="onLoginAccount">{{ $t('account.accountEntry.loginButton') }}</button>
          </SettingsSection>
          <PersonalSettingsPanel @open-office-addin="onNavTap({ key: 'components' })" />
        </scroll-view>
        <scroll-view v-else-if="activeNav === 'language'" scroll-y class="config-scroll">
          <SettingsSection :title="$t('account.languageGroupTitle')">
            <text class="field-note">
              {{ $t('account.languageGroupHint') }}
            </text>
            <view style="margin-top: 12px;">
              <LanguagePicker />
            </view>
          </SettingsSection>
        </scroll-view>

        <!-- 能力升级（dev-board#497）：一项「能力」= 一个槽，槽有内置实现与若干候选，
             切换即生效、可回滚。粘一个 GitHub 链接让 AI 去装，是这里唯一的写入口。
             分支必须接在这条 v-if/v-else-if 长链的**末尾**，不能动链头。 -->
        <scroll-view v-else-if="activeNav === 'capabilities'" scroll-y class="config-scroll">
          <SettingsSection :title="$t('admin.capabilityUpgradeTitle')" :description="$t('admin.capabilityUpgradeSubtitle')">
              <view class="cap-form">
                <input
                  v-model="capabilityUrl"
                  class="cap-input"
                  type="text"
                  :placeholder="$t('admin.capabilityUrlPlaceholder')"
                />
                <input
                  v-model="capabilityNote"
                  class="cap-input"
                  type="text"
                  :placeholder="$t('admin.capabilityNotePlaceholder')"
                />
                <button
                  class="comp-btn primary"
                  :disabled="!capabilityUrl.trim()"
                  @tap="onCapabilityAskAi"
                >{{ $t('admin.capabilityAskAi') }}</button>
              </view>
              <text class="cap-hint">{{ $t('admin.capabilityAskAiHint') }}</text>
          </SettingsSection>

          <SettingsSection :title="$t('admin.capabilitySlotsTitle')" :description="$t('admin.capabilitySlotsSubtitle')">
              <!-- 拉失败时不能一直挂着「加载中…」——那是在骗人 -->
              <view v-if="!capabilitySlots.length" class="empty">
                <text class="empty-text">{{ capabilityError || $t('admin.loadingDots') }}</text>
              </view>
              <view v-for="slot in capabilitySlots" :key="slot.id" class="comp-row">
                <view class="comp-main">
                  <text class="comp-name">{{ capabilitySlotName(slot) }}</text>
                  <text class="comp-sub">
                    {{ slot.id }} · {{ $t('admin.capabilityCurrent') }}{{ capabilityCurrentLabel(slot) }}
                    <text v-if="slot.degraded" class="comp-error"> · {{ $t('admin.capabilityDegraded') }}</text>
                  </text>
                </view>
                <view class="comp-actions">
                  <AwdSelect
                    v-if="(slot.candidates || []).length > 1"
                    :range="capabilityOptionLabels(slot)"
                    :value="capabilitySelectedIndex(slot)"
                    @change="onCapabilitySelect(slot, $event)"
                  />
                  <text v-else class="comp-readonly">{{ capabilityCurrentLabel(slot) }}</text>
                  <button
                    class="comp-btn"
                    :disabled="!slot.previous"
                    @tap="onCapabilityRollback(slot)"
                  >{{ $t('admin.capabilityRollback') }}</button>
                </view>
              </view>
          </SettingsSection>

          <SettingsSection :title="$t('admin.capabilityDevModeTitle')" :description="$t('admin.capabilityDevModeSubtitle')">
              <view class="provider-card">
                <view class="provider-header telemetry-switch-row">
                  <view class="telemetry-switch-info">
                    <text class="provider-name">{{ $t('admin.capabilityDevModeSwitch') }}</text>
                    <text class="telemetry-switch-desc">{{ $t('admin.capabilityDevModeDesc') }}</text>
                  </view>
                  <AwdSwitch
                    :checked="!!capabilityDevMode"
                    :disabled="capabilityBusy || capabilityDevMode === null"
                    @change="onToggleCapabilityDevMode($event)"
                  />
                </view>
              </view>
          </SettingsSection>
        </scroll-view>

        <scroll-view v-else-if="activeNav === 'memory'" scroll-y class="config-scroll">
          <KeptMemory :project-id="projectId" :scope="initialService === 'project' ? 'project' : ''" />
        </scroll-view>
        <scroll-view v-else-if="activeNav === 'workflows'" scroll-y class="config-scroll">
          <SettingsSection :title="$t('chat.builtinWorkflowsFoldEntry')" :description="$t('chat.builtinWorkflowModalSubtitle')">
            <view class="admin-builtin-workflow-wrap">
              <BuiltinWorkflowEditor :project-id="projectId || ''" :embedded-in-settings="true" />
            </view>
          </SettingsSection>
        </scroll-view>
        <scroll-view v-else-if="activeNav === 'permissions'" scroll-y class="config-scroll">
          <SettingsSection :title="$t('admin.permissionsSectionTitle')" :description="$t(isCnSite ? 'admin.permissionsSectionSubtitle' : 'admin.permissionsSectionSubtitleIntl')">
            <template #actions>
              <view class="awd-set-row-spread-actions">
                <button class="comp-btn" @tap="loadPermissionsStatus">{{ $t('admin.permissionsRefreshBtn') }}</button>
                <button class="comp-btn" @tap="openPermissionGuideModal">{{ $t('admin.permissionsOpenWizardBtn') }}</button>
              </view>
            </template>
            <view
              v-for="perm in permissionDisplayRows"
              :key="perm.id"
              class="provider-card"
            >
              <view class="provider-header telemetry-switch-row">
                <view class="telemetry-switch-info">
                  <text class="provider-name">
                    {{ perm.title }}
                    <text v-if="perm.requiredForWeChatDrop" style="font-size: 12px; color: var(--awd-accent-text); margin-left: 8px;">
                      ({{ $t('admin.permissionsTagWeChatRequired') }})
                    </text>
                  </text>
                  <text class="telemetry-switch-desc">{{ perm.description }}</text>
                </view>
                <view class="awd-set-row-spread-actions perm-status-actions">
                  <text class="perm-status-text" :class="perm.status === 'granted' ? 'is-granted' : 'is-missing'">
                    {{ perm.status === 'granted' ? '✓ ' + $t('admin.permissionsStatusGranted') : $t('admin.permissionsStatusMissing') }}
                  </text>
                  <button class="comp-btn" @tap="onRequestPermissionRow(perm)">
                    {{ perm.status === 'granted' ? $t('admin.permissionsReopenBtn') : $t('admin.permissionsGrantBtn') }}
                  </button>
                </view>
              </view>
            </view>
          </SettingsSection>
        </scroll-view>
        <scroll-view v-else-if="activeNav === 'remote_access'" scroll-y class="config-scroll">
          <RemoteAccessSetting />
        </scroll-view>
        <!-- 律所审计日志（S20）：只有服务端确认是律所管理员时这一栏才出现（firmAuditAvailable） -->
        <scroll-view v-else-if="activeNav === 'audit_log'" scroll-y class="config-scroll">
          <FirmAuditLogPanel />
        </scroll-view>
        <!-- 存储空间（dev-board#3060 / #3061）：从「账户与余额」独立出来，
             「更改位置」紧跟「当前位置」及迁移说明，下方以分隔线承接版本记录占用与重复占用空间。 -->
        <scroll-view v-else-if="activeNav === 'storage'" scroll-y class="config-scroll">
          <SettingsSection v-if="storageLocation.path" :title="$t('admin.storageSectionTitle')" :description="$t('admin.storageSectionSubtitle')">
              <SettingsRow :label="$t('admin.storageCurrentLabel')">
                <view class="storage-location-control">
                  <text class="storage-path">{{ storageLocation.path }}</text>
                  <view class="storage-location-actions">
                    <button
                      class="comp-btn"
                      :disabled="storageBusy"
                      @tap="onChangeStorageLocation"
                    >
                      {{ storageBusy ? $t('admin.migrating') : $t('admin.changeLocationButton') }}
                    </button>
                    <button
                      v-if="storageLocation.custom"
                      class="comp-btn"
                      :disabled="storageBusy"
                      @tap="onResetStorageLocation"
                    >
                      {{ $t('admin.resetLocationButton') }}
                    </button>
                  </view>
                </view>
              </SettingsRow>
              <text v-if="!storageLocation.available" class="storage-warn">
                {{ $t('admin.storageUnavailableWarn') }}
              </text>
              <text v-else-if="!storageLocation.custom" class="account-note storage-location-note">
                {{ $t('admin.storageDefaultNote') }}
              </text>
              <text class="account-note storage-location-note">
                {{ $t('admin.storageMoveNotePrefix') }}<text class="storage-emph">{{ $t('admin.storageMoveNoteEm') }}</text>{{ $t('admin.storageMoveNoteSuffix') }}
              </text>
              <VersionUsageRow v-if="storageLocation.available" />
          </SettingsSection>
          <SettingsSection v-else-if="storageLocationError" :title="$t('admin.storageSectionTitle')" :description="$t('admin.storageSectionSubtitle')">
            <view class="storage-load-error">
              <text class="account-note">{{ $t('admin.storageLoadFailed') }}</text>
              <button class="comp-btn" @tap="loadStorageLocation">{{ $t('common.retry') }}</button>
            </view>
          </SettingsSection>
        </scroll-view>
        <!-- 团队（dev-board#496）。接在链尾：这条 v-if/v-else-if 长链的链头是
             activeNav === 'ai'，动链头会拿到「v-else 没有相邻 v-if」的编译错。 -->
        <scroll-view v-else-if="activeNav === 'team'" scroll-y class="config-scroll">
          <TeamPanel @go-account="onNavTap({ key: 'account' })" />
        </scroll-view>
      </view>
    </view>

    <!-- 充值弹窗（dev-board#184）：会员钱包卡的「充值」按钮打开 -->
    <RechargeDialog v-model:visible="showRecharge" />

  </view>
</template>

<script>
import { CODES, DOWNLOAD_PAGE, MEMBERSHIP_TIERS, SOURCE_URL, UPSTREAM_NOTICE, asksCrossBorderConsent } from '@/config/brand.js'
import { canTopUp, planOf, sellsAnything } from '@/utils/offers.js'
import { errorText } from '@/utils/errorToast.js'
import {
  getAdminConfig, saveAdminConfig,
  getCrossBorderConsent, acceptCrossBorderConsent, withdrawCrossBorderConsent,
  getAccountStatus, connectAccount, getAccountUsage,
  getAccountBalance, getAccountMembership, getPlatformPrices, getCloudAccountGeneration, redeemAccountCode, getTeam,
  getStorageLocation, moveStorageLocation, resetStorageLocation,
  getLocalIdentityCandidates, selectLocalIdentity,
  getCurrentUser as fetchCurrentUser, uploadAvatar,
  uploadAccountAvatar,
  getTelemetrySettings, updateTelemetrySettings, getTelemetrySummary,
  getCapabilities, selectCapability, rollbackCapability, setCapabilityDevMode,
  fetchAiModels,
  getFeedbackList, getFeedbackDetail, getOptimizerStatus, runOptimizer, getApiBaseUrl,
  getSiteStatus, selectSite,
  getPlatformServices, getPlatformServiceRemote, savePlatformBudget,
  packUninstall,
  firmCloudAction,
  getRemoteAccess,
} from '@/services/api.js'
import { cachedIsAdmin, getCurrentUser, getSessionId, setSessionUser } from '@/utils/auth.js'
import AvatarInitial from '@/components/account/AvatarInitial.vue'
import { isReferencePrice, isolateAmount, usageCost, usageOtherAmount } from '@/utils/modelPricing.js'
import { effectiveModelSetting, modelFieldsToSave } from '@/utils/modelSettings.js'
import { openExternalUrl } from '@/utils/externalLink.js'
import { accountPageUrl, siteBaseUrl, activeSite, loadSiteLinks, resetSiteLinks } from '@/utils/siteLinks.js'
import { host } from '@/services/host.js'
import { checkUpdateHold, restartForUpdate, updateHold } from '@/utils/updateHold.js'
import { signOut } from '@/utils/signOut.js'
import { requireAccount, requireSubscription, broadcastAccountChanged, ACCOUNT_CHANGED_EVENT } from '@/utils/requireAccount.js'
import { recordAccountConsents } from '@/utils/accountConsent.js'
import { cloudConsent, CLOUD_CONSENT_CHANGED_EVENT } from '@/services/cloudAiConsent.js'
import CloudAiConsentCard from '@/components/account/CloudAiConsentCard.vue'
import { refreshEntitlements } from '@/composables/useEntitlement.js'
import { loadIdentityProfile, readNudgeRecords, markNudgeShown, PROFILE_SOURCE } from '@/services/accountProfile.js'
import { shouldPromptNameNudge } from '@/utils/identityProfile.js'
import { shouldAcceptResponse } from '@/utils/requestGeneration.js'
import RechargeDialog from '@/components/RechargeDialog.vue'
import { isBqtBillingLine, bqtMemberView } from '@/utils/bqtBilling.js'
import { amount, currencySymbol, proPrices, proIncludes, hasWeeklyLimit } from '@/utils/prices.js'
import AwdSelect from '@/components/AwdSelect.vue'
import AwdSwitch from '@/components/AwdSwitch.vue'
import PersonalWorkLogPanel from '@/components/userprofile/PersonalWorkLogPanel.vue'
import PersonalCaseIntakePanel from '@/components/userprofile/PersonalCaseIntakePanel.vue'
import PersonalFavoritesPanel from '@/components/userprofile/PersonalFavoritesPanel.vue'
import PersonalTodosPanel from '@/components/userprofile/PersonalTodosPanel.vue'
import PersonalSettingsPanel from '@/components/userprofile/PersonalSettingsPanel.vue'
import TeamPanel from '@/components/admin/TeamPanel.vue'
import FirmAuditLogPanel from '@/components/admin/FirmAuditLogPanel.vue'
import OcrRoutingSettings from '@/components/admin/OcrRoutingSettings.vue'
import OwnAiAccountsSection from '@/components/admin/OwnAiAccountsSection.vue'
import OptionalComponentCard from '@/components/OptionalComponentCard.vue'
import McpConnectionsPanel from '@/components/admin/McpConnectionsPanel.vue'
import ExternalDependenciesPanel from '@/components/admin/ExternalDependenciesPanel.vue'
import PluginPacksPanel from '@/components/admin/PluginPacksPanel.vue'
import KeptMemory from '@/components/KeptMemory.vue'
import BuiltinWorkflowEditor from '@/components/BuiltinWorkflowEditor.vue'
import LanguagePicker from '@/components/LanguagePicker.vue'
import SettingsSection from '@/components/settings/SettingsSection.vue'
import OfficeAddinSection from '@/components/settings/OfficeAddinSection.vue'
import DocGeneratorSetting from '@/components/settings/DocGeneratorSetting.vue'
import ConnectionCheck from '@/components/settings/ConnectionCheck.vue'
import RemoteAccessSetting from '@/components/settings/RemoteAccessSetting.vue'
import VaultLocationSetting from '@/components/settings/VaultLocationSetting.vue'
import SettingsRow from '@/components/settings/SettingsRow.vue'
import VersionUsageRow from '@/components/settings/VersionUsageRow.vue'
import { matterTypeLabel } from '@/config/matterTypes.js'
import { localizeSites } from '@/utils/siteNames.js'
import { toolDisplayName } from '@/utils/toolDisplayNames.js'
import { personalName } from '@/utils/editorAuthor.js'
import { componentDownloads } from '@/services/componentDownloads.js'
import { openPermissionOnboarding, normalizePermissionItems } from '@/utils/permissionOnboarding.js'

const NAV_LABEL_KEYS = {
  language: 'account.languageGroupTitle',
  work_log: 'account.tabWorkLog',
  case_intake: 'account.tabCaseIntake',
  favorites: 'account.tabFavorites',
  todos: 'account.tabTodos',
  personal_settings: 'admin.navPersonalSettings',
  team: 'team.navTeam',
  audit_log: 'auditLog.nav',
  remote_access: 'remoteAccess.title',
  memory: 'chat.memoryButton',
  workflows: 'chat.builtinWorkflowsFoldEntry',
  mcp: 'mcp.title',
  account: 'admin.navAccount',
  storage: 'admin.navStorage',
  ai: 'admin.navAi',
  updates: 'admin.navUpdates',
  components: 'admin.navComponents',
  permissions: 'admin.navPermissions',
  capabilities: 'admin.navCapabilities',
  telemetry: 'admin.navTelemetry',
  feedback: 'admin.navFeedback',
}

export function resolveAdminNavKey(key) {
  if (!key) return ''
  const k = String(key).trim()
  const map = {
    worklog: 'work_log',
    work_log: 'work_log',
    security: 'personal_settings',
    personal_settings: 'personal_settings',
    lang: 'language',
    language: 'language',
    workflow: 'workflows',
    workflows: 'workflows',
    'builtin-workflows': 'workflows',
    storage: 'storage',
    'storage-space': 'storage',
    'version-space': 'storage',
    'version-usage': 'storage',
  }
  return map[k] || k
}

export default {
  name: 'AdminPane',
  components: {
    AvatarInitial,
    DocGeneratorSetting,
    ConnectionCheck,
    RemoteAccessSetting,
    VaultLocationSetting,
    VersionUsageRow,
    OcrRoutingSettings,
    OwnAiAccountsSection,
    RechargeDialog, AwdSelect, AwdSwitch, CloudAiConsentCard,
    PersonalWorkLogPanel, PersonalCaseIntakePanel, PersonalFavoritesPanel, PersonalTodosPanel, PersonalSettingsPanel,
    McpConnectionsPanel, TeamPanel, FirmAuditLogPanel, OptionalComponentCard, KeptMemory, BuiltinWorkflowEditor, ExternalDependenciesPanel, PluginPacksPanel,
    LanguagePicker, SettingsSection, SettingsRow, OfficeAddinSection,
  },
  /**
   * ai-prompt：把一句话交给工作台的 AI 对话（「能力升级」的「让 AI 升级」按钮）。
   * 只有 embedded（工作台标签形态）时才发；薄壳页里没有对话面板，退化为复制到剪贴板。
   */
  emits: ['ai-prompt'],
  // 工作台把设置渲染成标签时注入（dev-board#576）；整页设置（pages/admin）没有工作台，为 null。
  inject: { leaveWorkbench: { default: null } },
  props: {
    /** true = 嵌在工作台中栏的标签里（去掉整页的 40px 外边距，自己滚动） */
    embedded: { type: Boolean, default: false },
    /** 深链定位面板。薄壳页从 onLoad 的 query.nav 传进来，工作台从 openSettingsTab 传 */
    initialNav: { type: String, default: '' },
    /** ?nav=platform&service=ocr。宿主仍会传它；BYOK 折叠区撤掉后深链只落到面板本身 */
    initialService: { type: String, default: '' },
    /** 工作台内打开时带当前项目，以显示项目记忆；独立设置页省略即可。 */
    projectId: { type: [String, Number], default: null },
  },
  data() {
    return {
      // 「关于」区块的三条链接（AGPL §0 告示）。仓库根 LICENSE = AGPL-3.0，
      // 商标说明 = legal/TRADEMARKS.md，都指 master 分支的常驻路径。
      // 品牌没有给源码地址时整行不显示。
      UPSTREAM_NOTICE,
      LEGAL_URLS: SOURCE_URL ? {
        source: SOURCE_URL,
        license: `${SOURCE_URL}/blob/master/LICENSE`,
        trademarks: `${SOURCE_URL}/blob/master/legal/TRADEMARKS.md`,
      } : null,
      // 侧栏用户卡（头像/昵称/@用户名）。loadUserInfo() 先读缓存再拉 /api/auth/me 合并。
      userInfo: {
        id: null,
        username: '',
        displayName: '',
        avatarUrl: null,
      },
      // 「系统」组是否可见。原来这条规则长在个人中心的 checkAdminTab（只有管理员
      // 才多出一个「系统设置」tab），两页合并后它就是这一处。
      isAdminUser: cachedIsAdmin(),
      // 律所审计日志一栏是否出现：服务端确认当前账户是律所管理员后才置 true（见 probeFirmAudit）
      firmAuditAvailable: false,
      remoteAccessAvailable: false,
      // 非管理员进来时默认落「个人资料与登录」——落在一个自己看不见的面板上等于空白页
      activeNav: cachedIsAdmin() ? 'ai' : 'personal_settings',
      // 窄屏（<=768px）两步导航：先显示侧栏导航列表，点进去后占满宽显示内容并可返回
      narrowShowContent: false,
      /** 服务端记录的同意时间戳；空 = 未同意或告知文本已改版需重新征求 */
      crossBorderConsentAt: '',
      crossBorderConsentShared: false,
      /** 云端功能的单独同意：'yes' | 'no' | ''；null = 不适用或查不到，不显示 */
      cloudConsentAnswer: null,
      modelsLabelled: false,
      crossBorderApplies: asksCrossBorderConsent(activeSite()),
      showTiers: MEMBERSHIP_TIERS,
      codesOffered: CODES,
      // 三组导航（个人 / 系统 / 我的工作）。group 只决定排版分组，可见性一律在 visibleNavItems 里判。
      navItems: [
        // 2026-08-20 从个人中心搬来的四栏（工作记录 / 立案与利冲 / 全部收藏 / 我的待办）现在单列
        // 在最后一组「我的工作」。key 刻意避开 'account'（系统组的「账户与余额」已经占了这个 key）。
        { key: 'language', label: this.$t('account.languageGroupTitle'), group: 'personal' },
        { key: 'work_log', label: this.$t('account.tabWorkLog'), group: 'mywork' },
        { key: 'case_intake', label: this.$t('account.tabCaseIntake'), group: 'mywork' },
        { key: 'favorites', label: this.$t('account.tabFavorites'), group: 'mywork' },
        { key: 'todos', label: this.$t('account.tabTodos'), group: 'mywork' },
        { key: 'personal_settings', label: this.$t('admin.navPersonalSettings'), group: 'personal' },
        // 隐私与数据（原「数据统计」）：匿名统计开关、跨境传输同意、文档属性都收在这里；
        // 人人要能看到自己的同意与文档属性开关，所以挂「个人」组而不是仅管理员可见的「系统」组。
        { key: 'telemetry', label: this.$t('admin.navTelemetry'), group: 'personal' },
        // 团队（dev-board#496）：挂「个人」组而不是「系统」组——团队是每个人自己的归属，
        // 普通成员也要看得到自己的统计与那个数据共享开关，而「系统」组对非管理员整组收起
        { key: 'team', label: this.$t('team.navTeam'), group: 'personal' },
        // 律所审计日志（S20）：律所管理员才有。是否显示由服务端说了算（cloud.settings.get 的 firmAdmin），
        // 不是闸门——读日志的接口自己按账户名录拒绝非管理员。
        { key: 'audit_log', label: this.$t('auditLog.nav'), group: 'personal', firmAdminOnly: true },
        // 远程访问（dev-board#1918）：本机后端说开放了才有
        { key: 'remote_access', label: this.$t('remoteAccess.title'), group: 'personal', remoteAccessOnly: true },
        { key: 'mcp', label: this.$t('mcp.title'), group: 'personal' },
        { key: 'memory', label: this.$t('chat.memoryButton'), group: 'personal' },
        { key: 'workflows', label: this.$t('chat.builtinWorkflowsFoldEntry'), group: 'personal' },
        // 「系统」组：'config'（系统配置）已撤，内容分别并入 'ai' 与「账户与安全」；
        // 'platform'（平台服务）2026-08-27 已撤——官方版外部服务统一平台代采，档位
        // 下拉全是单选项，分区已无实际作用（花费闸门/预扣提醒搬进了 'account' 末尾）。
        { key: 'account', label: this.$t('admin.navAccount'), group: 'system', desktopOnly: true },
        { key: 'storage', label: this.$t('admin.navStorage'), group: 'system', desktopOnly: true },
        { key: 'ai', label: this.$t('admin.navAi'), group: 'system' },
        { key: 'updates', label: this.$t('admin.navUpdates'), group: 'system', desktopOnly: true },
        { key: 'components', label: this.$t('admin.navComponents'), group: 'system', desktopOnly: true },
        { key: 'permissions', label: this.$t('admin.navPermissions'), group: 'system', desktopOnly: true, macOnly: true },
        // 能力升级（dev-board#497）：能力槽切换 + 从 GitHub 装能力包。桌面端才有意义
        //（落盘到本机 plugins/ 目录、进程型引擎跑在本机）
        { key: 'capabilities', label: this.$t('admin.navCapabilities'), group: 'system', desktopOnly: true },
                { key: 'feedback', label: this.$t('admin.navFeedback'), group: 'system' },
        // 'plugins'（插件广场）2026-08-27 已撤——入口统一收敛到左 rail 的插件中心，
        // 独立页 /pages/plugin-market 仍保留给直链。
      ],
      // 能力升级（dev-board#497）。capabilitySlots 里每条形如
      // {id, name, protocol, selected, previous, degraded, candidates:[{ref,source,label,available,unsigned,reason}]}
      capabilityUrl: '',
      capabilityNote: '',
      capabilitySlots: [],
      // 初始 null：还没拿到后端返回前不认定「关」，避免默认开的开关在加载瞬间闪一下「关」
      capabilityDevMode: null,
      capabilityBusy: false,
      capabilityError: '',
      // 用户反馈与优化者（右下角浮窗提交 → 优化者分诊 → 开 PR / 发邮件）
      feedbackList: [],
      feedbackDetail: null,
      // 最后一次点开详情的目标 id：慢到的旧响应不许覆盖后点的那条
      feedbackDetailPendingId: null,
      feedbackLoading: false,
      feedbackListSeq: 0, // 请求代次：切筛选档太快时，只认"此刻最新一次"发出的列表响应
      feedbackFilter: '',
      optimizer: {
        enabled: false,
        running: false,
        cron: '',
        pending: 0,
        notifyChannel: '',
        notifyReady: false,
        notifyIssue: '',
        lastRunAt: '',
        lastReportText: '',
      },
      // 组件管理与首次登录面板共用同一张卡片，下载走应用级单例（dev-board#581）：
      // 别的入口转入后台的下载，进这一页就能看到同一份实时进度。
      optional: componentDownloads,
      updateHold,
      // 软件更新状态（主进程 update-service 快照；事件推送增量刷新）
      update: {
        phase: 'idle',
        appVersion: '',
        effectiveVersion: '',
        checkedAt: null,
        available: null,
        majorAvailable: null,
        progress: null,
        error: null,
      },
      // 官方版不再回传 external（七家 BYOK 凭证 + OpenRouter）与 ollama 两个字段：
      // AdminConfigController.toSettingsUpdates 对 null/缺省字段跳过不写，
      // 老用户库里存着的 key 原样保留；带空串回去才是「显式清空」。
      form: {
        ai: {
          // 后端解析后的生效值；'' = 还没拉到。官方版只认 AWD_CLOUD，其余值触发 legacyProvider 提示
          activeProvider: '',
          // 三个模型键：空串 = 跟随内置默认（子 Agent 是继承辅助模型）
          defaultModel: '',
          auxModel: '',
          subagentModel: '',
          networkRegion: 'auto',
          // 跨境单独同意：null = 本次未动，true/false = 本次勾选/撤回。
          // 绝不初始化为 true——预勾选的同意在个保法下无效。
        },
      },
      // 库里存着的三个模型值（loadConfig / 保存成功时更新）：保存时只写与它不同的
      storedModels: { defaultModel: '', auxModel: '', subagentModel: '' },
      // 模型目录（GET /api/ai/models）：模型清单 + 区域判定结果与依据。
      // 前端不许再自己硬编码任何模型清单。
      modelCatalog: null,
      modelCatalogError: '',
      ownAiAvailable: false,
      ownAiActiveProvider: null,
      // 对话框在本机选的模型（ai_selected_model）。聊天每轮按它发，优先于默认模型（巡检 1203-1530）
      composerModelId: '',
      modelCatalogNeedsSignIn: false,
      // 平台 AI 通道是否可选（= 是否已连接账户），来自 /api/account/status
      platformAiAvailable: false,
      // 花费闸门 + 预扣/低余额提醒的数据源（GET /api/platform-services 与其 /remote 端点）。
      // 原属已撤销的「平台服务」分区，两张卡搬进「账户与用量」后这份状态跟着搬来。
      // pricingAvailable=false 时 enabled/balanceCents/pendingHoldCents 全是「不知道」，
      // 不许当成 false/0 渲染（同 ai-usage「查不到用量显示破折号不显示 0」那条）。
      // 本地那一半：GET /api/platform-services 秒回。远端那一半单独放 platformRemote，
      // 异步填，填不上就是「—」。
      platformState: {
        budget: { lowBalanceCents: 0 },
      },
      // 远端那一半（GET /api/platform-services/remote）。三个 null 与空 enabled 表
      // 都是「不知道」的初值，**不是** 0 / 未开放——在真值到达之前一律显示破折号。
      platformRemote: {
        pricingAvailable: false, enabled: {}, balanceCents: null,
        pendingHoldCents: null, usage: null,
      },
      // 花费闸门的两个阈值，界面上以 Credits（元）为单位编辑，存库是分。
      // 与档位不同，它们是输入框而不是开关：跟着每个字符写库既没必要也会打断输入，
      // 所以留一个明确的保存动作。
      budgetForm: { lowBalance: '0' },
      budgetBusy: false,
      saving: false,
      // 当前站点（双主站）。displayName 为空 = 还没取到 / 旧后端没有该端点，整块不渲染
      site: { current: '', displayName: '', pinned: false, multiSite: false, sites: [] },
      siteBusy: false,
      // 账户与用量（商业化 PR-B）
      // status 是纯本地读盘（不含余额），余额与额度都在 usage 的 platform 段
      account: { connected: false, displayName: '', keyMasked: '' },
      accountLoadState: 'loading',
      // 官网那份资料（Spec §5 的 GET /api/account/profile）。source 决定头像点下去写哪儿：
      // ACCOUNT=写官网（唯一权威源），LOCAL=自建服务器，仍写本机 /api/users/avatar。
      accountProfile: { source: PROFILE_SOURCE.LOCAL, accountId: '', displayNameIsDefault: false },
      accountUsage: null, // { local: {...}, platform: {...} }，形状见 api.js getAccountUsage
      // 会员钱包卡（dev-board#183）。walletData 来自轻端点 getAccountBalance（余额），
      // membershipData 来自 getAccountMembership（等级/成长值/七档表），分开取分开失败
      walletData: { loaded: false, available: true, balanceCents: null, circleFirm: null, bqtQingtian: null },
      prices: null, // 官网当次的价格，没答就是 null
      membershipData: null,
      redeemCodeInput: '',
      redeemBusy: false,
      // 账户卡里的「团队」一行（dev-board#496 设计 §10.4 第 2 条）。
      // loaded 只在真的问到了之后才置 true——问不到时整行不渲染，
      // 而不是显示「未加入」（那是在拿「不知道」冒充一个事实）
      teamLine: { loaded: false, teamName: '', firmName: '' },
      showRecharge: false,
      tierRulesOpen: false,
      accountKeyInput: '',
      accountBusy: false,
      // 粘 Key 退成高级入口（登录后置，dev-board#1046）：默认收起；两项同意都绝不预勾选
      keyPasteOpen: false,
      keyAgreementChecked: false,
      entitlementBusy: false,
      // 文件缓存区存储位置（PR-C）
      // { path, defaultPath, custom, available, movedAt }
      // path 为空 = 后端没给（非单机模式/旧后端），整块不显示
      storageLocation: { path: '', defaultPath: '', custom: false, available: true },
      storageLocationError: false,
      storageBusy: false,
      // 数据统计（匿名使用统计开关 + 本地统计）
      telemetrySettings: { rollupEnabled: true, eventsEnabled: false },
      telemetryBusy: false,
      telemetrySummary: null,
      telemetryDays: 30,
      // 本机工作区（免登身份）候选。长度 <= 1 时整块卡片不渲染
      identityCandidates: [],
      identityCurrentId: null,
      identityBusy: false,
      permissionsState: {
        supported: false,
        items: [],
      },
    }
  },
  computed: {
    // 整包「验证并准备」分阶段提示（问题 92），与顶栏 DesktopUpdateIndicator 同一组词条
    updatePreparingKey() {
      const keys = { mount: 'shell.updatePreparingMount', package: 'shell.updatePreparingPackage', verify: 'shell.updatePreparingVerify' }
      return keys[this.update && this.update.progress && this.update.progress.stage] || 'shell.updatePreparing'
    },
    /**
     * 「关于」首行：产品名 + 版本 + 版权。
     * 版本取自 loadUpdateStatus() 拉回的桌面端状态；浏览器端拿不到，就只显示产品名。
     */
    legalProductLine() {
      const v = this.update.effectiveVersion || this.update.appVersion || ''
      const name = this.$t('common.productName')
      return (v ? name + ' ' + v : name) + ' · ' + (UPSTREAM_NOTICE ? `© 2026 ${this.$t('admin.legalOwner')}` : this.$t('admin.legalCopyright'))
    },
    isDesktop() {
      return !!(host.model)
    },
    permissionsSupported() {
      return !!(this.permissionsState && this.permissionsState.supported)
    },
    permissionDisplayRows() {
      const normalized = normalizePermissionItems(this.permissionsState && this.permissionsState.items, { wechat: this.isCnSite })
      const metaById = {
        fullDiskAccess: {
          title: this.$t('admin.permFullDiskAccessTitle'),
          description: this.$t(this.isCnSite ? 'admin.permFullDiskAccessDesc' : 'admin.permFullDiskAccessDescIntl'),
        },
        screenRecording: {
          title: this.$t('admin.permScreenRecordingTitle'),
          description: this.$t('admin.permScreenRecordingDesc'),
        },
        microphone: {
          title: this.$t('admin.permMicrophoneTitle'),
          description: this.$t('admin.permMicrophoneDesc'),
        },
        accessibility: {
          title: this.$t('admin.permAccessibilityTitle'),
          description: this.$t('admin.permAccessibilityDesc'),
        },
      }
      return normalized.map((item) => ({
        ...item,
        ...(metaById[item.id] || { title: item.id, description: '' }),
      }))
    },
    // 可切换的目标站点（不含当前站点）。钉定或单站时为空数组，界面上就没有切换入口
    siteSwitchTargets() {
      if (this.site.pinned || !this.site.multiSite) return []
      return (this.site.sites || []).filter((s) => s.id !== this.site.current)
    },
    // 可见性只有这一处：desktopOnly（浏览器端没有的能力）+ 系统组要管理员。
    // 个人组对所有人可见，客户视图也一样——他也有自己的工作记录与账号安全。
    visibleNavItems() {
      return this.navItems
        .filter((n) => {
          if (n.desktopOnly && !this.isDesktop) return false
          if (n.macOnly && !this.permissionsSupported) return false
          if (n.group === 'system' && !this.isAdminUser) return false
          if (n.firmAdminOnly && !this.firmAuditAvailable) return false
          if (n.remoteAccessOnly && !this.remoteAccessAvailable) return false
          return true
        })
        .map((n) => ({
          ...n,
          label: NAV_LABEL_KEYS[n.key] ? this.$t(NAV_LABEL_KEYS[n.key]) : n.label,
        }))
    },
    navGroups() {
      const groups = [
        { key: 'personal', label: this.$t('admin.navGroupPersonal') },
        { key: 'system', label: this.$t('admin.navGroupSystem') },
        { key: 'mywork', label: this.$t('admin.navGroupMyWork') },
      ]
      return groups
        .map((g) => ({ ...g, items: this.visibleNavItems.filter((n) => n.group === g.key) }))
        .filter((g) => g.items.length > 0)
    },
    activeNavLabel() {
      const hit = this.visibleNavItems.find((n) => n.key === this.activeNav)
      return (hit && hit.label) || this.$t('admin.navCardTitle')
    },
    /**
     * 「有 ¥N 正被转写占用」的提示。
     *
     * 只在**确知**有未结算预扣时出现：`pendingHoldCents` 为 null 表示单价表没取到
     * （网关不可达/未连账户），那是「不知道」不是「零」，不能拿它编一个数出来。
     */
    pendingHoldNotice() {
      const cents = this.platformRemote.pendingHoldCents
      if (!this.siteInUse || typeof cents !== 'number' || cents <= 0) return ''
      return this.$t('platform.holdNotice', { amount: amount(cents, this.siteInUse) })
    },
    /**
     * 「余额已经低于你设的线」。
     *
     * 三个条件缺一不可：用户启用了这条提醒（阈值 > 0）、余额是**确知**的、并且确实低了。
     * 余额读不到时给 null，那是「不知道」不是「零」——拿它去比大小会在每次网关抖动时
     * 弹一句「余额不足」，而用户账上可能还有好几百。
     */
    lowBalanceNotice() {
      const threshold = this.platformState.budget.lowBalanceCents
      const balance = this.platformRemote.balanceCents
      if (!this.siteInUse || !threshold || threshold <= 0) return ''
      if (typeof balance !== 'number' || balance >= threshold) return ''
      return this.$t('platform.lowBalanceNotice', {
        amount: amount(balance, this.siteInUse),
        threshold: amount(threshold, this.siteInUse),
      })
    },
    // 本月合计。读不到时整句不显示——摆一个「合计 —」只是在占位置。
    usageTotalText() {
      const usage = this.platformRemote.usage
      if (!usage || !this.siteInUse) return ''
      return this.$t('platform.usageTotal', {
        amount: amount(usage.totalCents || 0, this.siteInUse),
        month: usage.month || '',
      })
    },
    // 后端回来的 activeProvider 不是官方通道也不是用户自己的 AI 账户（dev-board#2863）。
    // '' 是还没拉到，不算旧设置。
    legacyProvider() {
      const p = this.form.ai.activeProvider
      return !!p && p !== 'AWD_CLOUD' && p !== 'OWN_ACCOUNT'
    },
    ownAiFocusProvider() {
      const svc = String(this.initialService || '')
      return svc.startsWith('own-ai:') ? svc.slice('own-ai:'.length) : ''
    },
    // 已同意 = 本次刚勾选，或服务端有记录且本次没撤回
    /** 整台服务器共用的那份同意由管理员撤回，非管理员看到的勾选框是灰的；自己那份自己撤。桌面端本机用户就是管理员。 */
    consentLocked() {
      return this.crossBorderConsented && this.crossBorderConsentShared && !this.isAdminUser
    },
    crossBorderConsented() {
      return !!this.crossBorderConsentAt
    },
    formatConsentAt() {
      if (!this.crossBorderConsentAt) return ''
      const d = new Date(this.crossBorderConsentAt)
      return Number.isNaN(d.getTime()) ? this.crossBorderConsentAt : d.toLocaleString()
    },
    // 平台结算段：官网不可达时 available=false，其余字段不可信
    subscription() {
      return this.walletData.available !== false ? this.walletData.subscription : null
    },
    pro() {
      return proPrices(this.walletData, this.siteInUse)
    },
    proContents() {
      return proIncludes(this.prices, this.siteInUse)
    },
    accountPlatform() {
      return (this.accountUsage && this.accountUsage.platform) || null
    },
    accountPlatformReachable() {
      return !!(this.accountPlatform && this.accountPlatform.available)
    },
    // ---------- 会员钱包卡（dev-board#183） ----------
    // 货币符号按站点：cn 人民币，其余美元。站点还没查到时是 ''，那时不显示任何金额，绝不猜一个币种
    siteInUse() {
      return this.site.current || activeSite()
    },
    isCnSite() {
      return this.siteInUse === 'cn'
    },
    /** 品牌在当前站点卖的套餐与充值（pricing.json），没有就不显示 */
    plan() {
      return planOf(this.siteInUse, this.$t, this.$i18n.locale)
    },
    sellsAnything() {
      return sellsAnything(this.siteInUse)
    },
    topUpOffered() {
      // 站点还不知道时按钮照出，窗口自己会等站点
      return !this.siteInUse || canTopUp(this.siteInUse)
    },
    walletCurrencySymbol() {
      return currencySymbol(this.siteInUse)
    },
    // 余额大字：分→元两位小数；官网不可达 / 还没拉到时「—」，绝不拿 0 冒充
    walletBalanceText() {
      if (!this.siteInUse || !this.walletData.loaded || this.walletData.available === false) return '—'
      const cents = this.walletData.balanceCents
      return Number.isFinite(cents) ? this.walletCurrencySymbol + (cents / 100).toFixed(2) : '—'
    },
    membershipTierName() {
      const tier = this.membershipData && this.membershipData.tier
      return tier ? this.tierDisplayName(tier) : ''
    },
    nextTierName() {
      const next = this.membershipData && this.membershipData.nextTier
      return next ? this.tierDisplayName(next) : ''
    },
    // 当前档区间内的进度：下限=本档门槛（从 tiers 表按 key 找），上限=下一档门槛
    tierProgressPercent() {
      const m = this.membershipData
      if (!m || !m.nextTier) return 100
      const points = Number(m.growthPoints) || 0
      const upper = Number(m.nextTier.threshold) || 0
      const currentKey = m.tier && m.tier.key
      const current = (m.tiers || []).find((t) => t.key === currentKey)
      const lower = Number(current && current.threshold) || 0
      if (upper <= lower) return 0
      const pct = ((points - lower) / (upper - lower)) * 100
      return Math.max(0, Math.min(100, Math.round(pct)))
    },
    tierBonusPermille() {
      const tier = this.membershipData && this.membershipData.tier
      return Number(tier && tier.bonusPermille) || 0
    },
    membershipTiers() {
      const tiers = this.membershipData && this.membershipData.tiers
      return Array.isArray(tiers) ? tiers : []
    },
    // 「未加入」/「团队名」/「团队名 · 律所名」。三种都是问到之后的事实，
    // 「没问到」由 teamLine.loaded=false 表达，不混进这里
    teamLineText() {
      if (!this.teamLine.teamName) return this.$t('team.accountRowNone')
      if (this.teamLine.firmName) return `${this.teamLine.teamName} · ${this.teamLine.firmName}`
      return this.teamLine.teamName
    },
    accountPlanLabel() {
      const plan = this.accountPlatform && this.accountPlatform.plan
      if (plan === 'paid') return this.$t('admin.paidPlan')
      if (plan === 'free') return this.$t('admin.freePlan')
      return ''
    },
    // 实时用量口径是否可得。现在只用于判断余额兜底路径。
    accountUsageRows() {
      const rows = this.accountUsage && this.accountUsage.local && this.accountUsage.local.recent
      return Array.isArray(rows) ? rows : []
    },
    catalogModels() {
      const models = this.modelCatalog && this.modelCatalog.models
      return Array.isArray(models) ? models : []
    },
    feedbackFilters() {
      return [
        { key: '', label: this.$t('admin.filterAll') },
        { key: 'NEW', label: this.$t('admin.pendingLabel') },
        { key: 'PR_OPENED', label: this.$t('admin.prOpened') },
        { key: 'EMAILED', label: this.$t('admin.emailed') },
        { key: 'FAILED', label: this.$t('admin.filterFailed') },
      ]
    },
    // 后端解析出的「当前真正会用的默认模型」（DB 的 ai.defaultModel 优先于 yml）。
    // 展示它是为了让「跟随内置默认」这个选项有可核对的落点。
    catalogDefaultModel() {
      return (this.modelCatalog && this.modelCatalog.defaultModel) || ''
    },
    // 只说默认模型会误导：对话框选了具体模型或「智能模式」时，聊天根本不用它。
    // 两者不一致时把对话框的实际选择一并写出来，看设置页核对费用的人才拿得到真话。
    defaultModelHint() {
      const lines = []
      if (this.catalogDefaultModel) {
        const defHit = this.catalogModels.find((m) => m.id === this.catalogDefaultModel)
        lines.push(this.$t('admin.effectiveDefaultModel', { model: (defHit && defHit.name) || this.catalogDefaultModel }))
      }
      const picked = this.composerModelId
      if (picked === 'auto') {
        lines.push(this.$t('admin.composerAutoOverride'))
      } else if (picked && picked !== this.catalogDefaultModel) {
        const hit = this.catalogModels.find((m) => m.id === picked)
        lines.push(this.$t('admin.composerModelOverride', { model: hit ? hit.name : picked }))
      }
      return lines.join('\n')
    },
    walletCircleFirm() {
      return (this.walletData && this.walletData.circleFirm)
        || (this.accountPlatform && this.accountPlatform.circleFirm)
        || null
    },
    // 包晴天积分通道（billingLine=bqt）：余额由积分折算，充值/续费只在包晴天 App。
    // 旧后端/旧官网没有 billingLine，按普通账户处理。
    isBqtBilling() {
      return isBqtBillingLine(this.walletData) || isBqtBillingLine(this.accountPlatform)
    },
    walletBqtMember() {
      return bqtMemberView((this.walletData && this.walletData.bqtMember)
        || (this.accountPlatform && this.accountPlatform.bqtMember))
    },
    walletBqtQingtian() {
      // 新的积分通道快照取代旧的晴天币月度额度，两块不同时显示
      if (this.walletBqtMember) return null
      return (this.walletData && this.walletData.bqtQingtian)
        || (this.accountPlatform && this.accountPlatform.bqtQingtian)
        || null
    },

  },
  watch: {
    // Q9：「个人资料与登录」顶部的登录卡要知道是否已登录；账户状态原本只在进「账户与余额」时才拉
    activeNav: {
      immediate: true,
      handler(key) {
        if (key === 'personal_settings' && this.isDesktop && this.accountLoadState !== 'ready' && typeof this.loadAccount === 'function') this.loadAccount()
        // 嵌在工作台里时整页是一个滚动容器：换分区不回顶，短页面整块落在视口上方，看着像空白（巡检 1205-0250）
        if (this.embedded && this.$el && this.$el.scrollTop) this.$el.scrollTop = 0
      },
    },
    /*
     * 工作台里的「系统设置」标签是单例：已经开着时再从别处带深链进来（顶栏
     * 「已连接账户」chip → nav=account、网关错误提示 → nav=platform&service=ocr），
     * 宿主只会改这两个 prop，组件不会重建。没有这两个 watcher 的话，第二次深链
     * 会停在用户上次看的那个面板上——「点了没反应」。
     */
    initialNav(v) {
      const target = resolveAdminNavKey(v)
      if (target && this.visibleNavItems.some((n) => n.key === target)) this.onNavTap({ key: target })
    },
    /** 插件桥 ui.openSettings({section:'ocr'}) → nav=ai&service=ocr：滚到「扫描件识别」（film round 2 #7） */
    initialService(v) {
      if (v === 'ocr') this.scrollToOcr()
    },
  },
  mounted() {
    this.loadUserInfo()
    this.probeFirmAudit()
    this.probeRemoteAccess()
    // 深链定位面板（顶栏「已连接账户」chip → ?nav=account）；只认当前可见的本页面板。
    // 明确带深链进来时窄屏也直接进目标项（与 initialNav 监听保持一致）；无深链时保持停在栏目列表。
    const nav = resolveAdminNavKey(this.initialNav)
    if (nav && this.visibleNavItems.some((n) => n.key === nav)) {
      this.onNavTap({ key: nav })
    }
    if (this.initialService === 'ocr') this.scrollToOcr()
    // 系统组的三条初始加载只有管理员打得动（/api/admin/* 对普通账号是 403，
    // 会弹一条「请用 admin 账号登录」的 toast）。个人中心并进来之后，非管理员
    // 也会打开这一页，不能让他一进来就吃这条提示。真值到手后在 loadUserInfo()
    // 里补跑一次。
    this.loadAdminSections()
    // 非管理员在「隐私与数据」里也要看到服务器上的真实状态
    if (!this.isAdminUser) {
      this.loadTelemetry()
      this.loadConsent()
    }
    // 官网链接预热：本页多处「跳官网」（取 Key、解锁提示、广场购买）都是同步取地址，
    // 而 siteLinks 的模块缓存不会被面板自己的 getSiteStatus 顺带填上。
    // 不预热时第一次点击只能拿到兜底站点，国际站用户会被送到没有他账户的站
    loadSiteLinks()
    // 充值成功（awd:wallet-refresh）后刷新「账户与用量」分区：
    // 余额、会员进度、权益都可能变了。mounted 挂、
    // beforeUnmount 必须按引用 $off（工作台标签可以反复开关，不摘会累积订阅）
    this._onWalletRefresh = (payload) => {
      if (this.activeNav !== 'account') return
      this.loadWallet(!!(payload && payload.fresh))
      if (this.account.connected) {
        this.loadAccountUsage()
      }
    }
    uni.$on('awd:wallet-refresh', this._onWalletRefresh)
    this.readComposerModel()
    this._onComposerModelChanged = () => this.readComposerModel()
    uni.$on('awd:composer-model-changed', this._onComposerModelChanged)
    // 个人设置那边改了昵称/头像：侧栏用户卡与账户卡都要跟着变（同一份权威源）
    this._onIdentityUpdated = () => {
      this.loadUserInfo()
      this.loadAccountProfile()
      // 账户卡的名字读的是 /api/account/status，不重拉就一直显示改名前的（dev-board#2054）
      if (this.isDesktop) this.loadAccount()
    }
    uni.$on('awd:identity-updated', this._onIdentityUpdated)
    // 登录弹层 / 退出登录之后（任何地方触发的）：账户分区、钱包、资料一起刷新（登录后置，dev-board#1046）
    this._onAccountChanged = () => this.onAccountChanged()
    uni.$on(ACCOUNT_CHANGED_EVENT, this._onAccountChanged)
    this._onConsentChanged = (at, shared) => {
      this._consentSeq = (this._consentSeq || 0) + 1
      this.crossBorderConsentAt = at || ''
      this.crossBorderConsentShared = shared === true
    }
    uni.$on('awd:consent-changed', this._onConsentChanged)
    uni.$on(CLOUD_CONSENT_CHANGED_EVENT, this.showCloudConsent)
    if (this.isDesktop) {
      this.loadStorageLocation()
      // AI 面板的「产品云端」选项是否可选，取决于是否已连接账户。
      // status 是后端纯本地读盘，不打官网，可以随页面加载
      this.loadPlatformAiAvailability()
      // 名字与头像归谁管 + 默认名时引导一次（每个 accountId 只弹一次）
      this.loadAccountProfile().then(() => this.maybePromptNameNudge())
      // 模型下载进度不在这里单独订阅：控制器的 installModel 自己挂同一条流，
      // 并把百分比写进卡片的 item.percent（两处订阅只会互相覆盖同一个数字）。
      this.loadComponents()
      // 软件更新：拉初始状态 + 订阅主进程推送（快照全量携带，直接覆盖本地态）
      this.loadUpdateStatus()
      if (host.update) {
        this._updateEventUnsub = host.update.onEvent((evt) => {
          if (evt && evt.state) this.update = { ...this.update, ...evt.state }
        })
      }
      if (host.permissions && typeof host.permissions.getStatus === 'function') {
        this.loadPermissionsStatus()
        if (typeof host.permissions.onUpdated === 'function') {
          this._permissionsUnsub = host.permissions.onUpdated((st) => {
            if (st && typeof st === 'object') {
              this.permissionsState = { ...this.permissionsState, ...st }
            }
          })
        }
      }
    }
  },
  beforeUnmount() {
    this.usageRequest = (this.usageRequest || 0) + 1
    clearTimeout(this.usageTimer)
    this._modelCatalogDisposed = true
    if (this._permissionsUnsub) {
      this._permissionsUnsub()
      this._permissionsUnsub = null
    }
    // 记忆改为内嵌后本组件不再持有全局 overlay（dev-board#879）；弹窗态的
    // MemoryBrowser 自己按实例键释放，这里不能再无条件清空别的浮层的持有。
    if (this._onComposerModelChanged) {
      uni.$off('awd:composer-model-changed', this._onComposerModelChanged)
      this._onComposerModelChanged = null
    }
    if (this._onWalletRefresh) {
      uni.$off('awd:wallet-refresh', this._onWalletRefresh)
      this._onWalletRefresh = null
    }
    if (this._onAccountChanged) {
      uni.$off(ACCOUNT_CHANGED_EVENT, this._onAccountChanged)
      this._onAccountChanged = null
    }
    if (this._onConsentChanged) {
      uni.$off(CLOUD_CONSENT_CHANGED_EVENT, this.showCloudConsent)
      uni.$off('awd:consent-changed', this._onConsentChanged)
      this._onConsentChanged = null
    }
    if (this._onIdentityUpdated) {
      uni.$off('awd:identity-updated', this._onIdentityUpdated)
      this._onIdentityUpdated = null
    }
    if (this._updateEventUnsub) {
      this._updateEventUnsub()
      this._updateEventUnsub = null
    }
  },
  methods: {
    hasWeeklyLimit,
    isReferencePrice,
    scrollToOcr() {
      this.$nextTick(() => setTimeout(() => {
        const c = this.$refs.ocrRouting
        const el = c && (c.$el || c)
        if (el && typeof el.scrollIntoView === 'function') el.scrollIntoView({ block: 'start', behavior: 'smooth' })
      }, 120))
    },
    onOwnAiActiveChanged({ active } = {}) {
      const prev = this.ownAiActiveProvider
      this.ownAiActiveProvider = active || null
      if (prev !== this.ownAiActiveProvider) {
        this.loadConfig()
        this.loadModelCatalog()
      }
    },
    // 自己的名字：邮箱、手机号、免登占位名都不当名字显示，与顶栏同一条规则、同一个兜底（dev-board#2054）
    shownName(name) {
      return personalName(name) || this.$t('account.defaultUserName')
    },
    // 律所审计日志（S20）：问一次服务端「我是不是律所管理员」。未连接账户、不在律所、
    // 服务器没开名录都只是不显示这一栏，不提示、不弹登录层。
    probeFirmAudit() {
      firmCloudAction('cloud.settings.get')
        .then((d) => { this.firmAuditAvailable = !!(d && d.firmAdmin) })
        .catch(() => { this.firmAuditAvailable = false })
    },
    /** 没开放、旧后端都只是不显示这一栏。 */
    probeRemoteAccess() {
      if (!this.isDesktop) return
      getRemoteAccess()
        .then((d) => { this.remoteAccessAvailable = !!(d && d.available) })
        .catch(() => { this.remoteAccessAvailable = false })
    },
    // 本机用量统计：事项类别存的是后端中文类别名、工具是内部代号，按界面语言显示（英文 QA 2026-11-14 第 4 条）
    matterTypeLabel,
    toolDisplayName,
    // 能力槽名：后端给的是中文配置名，已知槽按 id 换词条；新槽未收录前原样显示
    capabilitySlotName(slot) {
      const key = { 'litigation.diagram': 'admin.capabilitySlotLitigationDiagram' }[slot && slot.id]
      return key ? this.$t(key) : ((slot && slot.name) || '')
    },
    goBackToWorkbench() {
      const url = '/pages/project-overview/project-overview'
      // 按钮只在整页形态（!embedded）渲染，此时没有工作台注入；有注入就照规矩先落盘（dev-board#576）
      if (this.leaveWorkbench) return this.leaveWorkbench(url)
      uni.reLaunch({ url })
    },
    resolveAdminNavKey(key) {
      return resolveAdminNavKey(key)
    },
    /** 「关于」区块的外链。与页内其他外链同一条出口：桌面端走系统浏览器。 */
    openLegalLink(url) {
      openExternalUrl(url)
    },
    openContributors() {
      openExternalUrl(`${siteBaseUrl()}/contributors`)
    },
    async loadPermissionsStatus() {
      if (!host.permissions || typeof host.permissions.getStatus !== 'function') return
      try {
        const st = await host.permissions.getStatus()
        if (st && typeof st === 'object') {
          this.permissionsState = { ...this.permissionsState, ...st }
        }
      } catch (e) {
        console.warn('loadPermissionsStatus failed', e)
      }
    },
    openPermissionGuideModal() {
      openPermissionOnboarding({ reason: 'settings' })
    },
    async onRequestPermissionRow(perm) {
      if (!perm || !perm.id || !host.permissions) return
      try {
        if (perm.status === 'granted' && typeof host.permissions.openSettings === 'function') {
          await host.permissions.openSettings(perm.id, { showFloatingHelper: true })
        } else if (typeof host.permissions.request === 'function') {
          await host.permissions.request(perm.id, { showFloatingHelper: true })
        }
        await this.loadPermissionsStatus()
      } catch (e) {
        console.warn('onRequestPermissionRow failed', e)
      }
    },
    // ---------- 数据统计 ----------
    async loadTelemetry() {
      try {
        const s = await getTelemetrySettings()
        if (s) {
          this.telemetrySettings.rollupEnabled = !!s.rollupEnabled
          this.telemetrySettings.eventsEnabled = !!s.eventsEnabled
        }
      } catch (e) {
        console.warn('loadTelemetry settings failed', e)
      }
      await this.loadTelemetrySummary()
    },
    async loadTelemetrySummary() {
      if (!this.isAdminUser) return
      try {
        const r = await getTelemetrySummary(this.telemetryDays)
        if (r && r.code === 0) {
          const hasData = r.counters && Object.keys(r.counters).length > 0
          this.telemetrySummary = hasData ? {
            counters: r.counters || {},
            byTool: r.byTool || [],
            bySkill: r.bySkill || [],
            byMatterCategory: r.byMatterCategory || [],
            editorActions: r.editorActions || { agent: 0, human: 0 },
            tokens: r.tokens || {},
          } : null
        }
      } catch (e) {
        console.warn('loadTelemetrySummary failed', e)
      }
    },
    setTelemetryDays(d) {
      this.telemetryDays = d
      this.loadTelemetrySummary()
    },
    // AwdSwitch 直接抛布尔值
    async onToggleTelemetry(key, value) {
      this.telemetryBusy = true
      try {
        const r = await updateTelemetrySettings({ [key]: value })
        if (r) {
          this.telemetrySettings.rollupEnabled = !!r.rollupEnabled
          this.telemetrySettings.eventsEnabled = !!r.eventsEnabled
        }
      } catch (e) {
        uni.showToast({ title: this.$t('admin.saveFailedPleaseRetry'), icon: 'none' })
        // 回读真实状态，避免开关显示与后端不一致
        this.loadTelemetry()
      } finally {
        this.telemetryBusy = false
      }
    },
    async loadUpdateStatus() {
      if (!this.isDesktop || !host.update) return
      try {
        const s = await host.update.status()
        if (s) this.update = { ...this.update, ...s }
      } catch (e) {
        console.error('loadUpdateStatus failed', e)
      }
    },
    async handleUpdateCheck() {
      try {
        const s = await host.update.check()
        if (s) {
          this.update = { ...this.update, ...s }
          if (s.phase === 'error') {
            uni.showToast({ title: s.error || this.$t('admin.updateCheckToastFailed'), icon: 'none' })
          } else if (s.majorAvailable) {
            uni.showToast({
              title: this.$t('admin.majorReleased', { version: s.majorAvailable.major }),
              icon: 'none',
            })
          } else if (s.phase === 'ready' && s.available) {
            uni.showToast({
              title: this.$t('admin.updateReady', { version: s.available.version }),
              icon: 'none',
            })
          } else if (s.phase === 'idle') {
            uni.showToast({ title: this.$t('admin.upToDate'), icon: 'none' })
          }
        }
      } catch (e) {
        uni.showToast({ title: this.$t('admin.updateCheckToastFailed'), icon: 'none' })
      }
    },
    async handleUpdateRestart() {
      if (await checkUpdateHold()) return
      uni.showModal({
        title: this.$t('admin.restartAppTitle'),
        content: this.$t('admin.restartAppContent', {
          version: this.update.available ? this.update.available.version : this.$t('admin.newVersionFallback'),
        }),
        success: (r) => {
          if (r.confirm) restartForUpdate()
        },
      })
    },
    handleUpdateOpenDownload() {
      const page = (this.update.majorAvailable && this.update.majorAvailable.page) || DOWNLOAD_PAGE
      host.shell.openExternal(page)
    },
    formatUpdateTime(iso) {
      try {
        const d = new Date(iso)
        const p = (n) => (n < 10 ? '0' + n : '' + n)
        return `${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}`
      } catch (e) {
        return ''
      }
    },
    async loadComponents() {
      if (!this.isDesktop) return
      await this.optional.load()
      for (const item of this.optional.state.items) {
        await this.optional.fillSizes(item)
      }
    },
    /**
     * 一张卡一个按钮，底层仍是顺序三段：pack → 模型 → ensure(service)。
     * 旧的「下载 / 启用」两个按钮的语义都并进了这里——分开摆只会让用户在
     * 「下完了为什么还不能用」上多绕一圈。
     */
    async onInstallComponent(packId, options) {
      const item = this.optional.state.items.find((i) => i.packId === packId)
      // 在途数由应用级下载管理记（首次登录面板、AI 对话发起的也算）：一次只装一个
      if (!item || this.optional.state.activeCount > 0) return
      await this.optional.installOne(item, options)
    },
    /** dev-board#2266: update an installed component in place; its running service restarts onto the new version. */
    async onUpdateComponent(packId) {
      const item = this.optional.state.items.find((i) => i.packId === packId)
      if (!item || this.optional.state.activeCount > 0) return
      if (await this.optional.installOne(item, { update: true })) await this.optional.load()
    },
    async onCancelComponent(packId) {
      const item = this.optional.state.items.find((i) => i.packId === packId)
      if (!item?.modelId || item.phase !== 'model') return
      try {
        const result = await host.model.cancel(item.modelId)
        if (result?.ok === false) throw new Error(result.error || this.$t('components.errorServiceUnavailable'))
      }
      catch (e) { uni.showToast({ title: errorText(e), icon: 'none' }) }
    },
    /** 卸载 = 删模型 + 删 pack 目录（规范 §6：确认框注明可释放体积） */
    handleComponentRemove(item) {
      const mb = Math.round(((item.downloadBytes || 0) + (item.modelBytes || 0)) / (1024 * 1024))
      uni.showModal({
        title: this.$t('admin.removeComponentTitle'),
        content: this.$t('admin.removeComponentContent', {
          name: this.$t('components.' + item.localeKey + '.name'),
          size: mb ? mb + ' MB' : this.$t('components.sizeUnknown'),
        }),
        success: async (r) => {
          if (!r.confirm) return
          try {
            if (item.modelId) await host.model.remove(item.modelId)
            await packUninstall(item.packId)
          } finally {
            this.loadComponents()
          }
        },
      })
    },
    /**
     * 侧栏用户卡的数据 + 「系统」组的可见性。先用缓存的登录用户渲染，再拉
     * /api/auth/me 校正（缓存的登录响应里没有 isAdmin 这类字段）。
     */
    async loadUserInfo() {
      const cached = getCurrentUser()
      if (cached) {
        this.userInfo = { ...this.userInfo, ...cached }
      }
      try {
        const res = await fetchCurrentUser()
        if (res.code === 0 && res.data) {
          this.userInfo = { ...this.userInfo, ...res.data }
          const wasAdmin = this.isAdminUser
          this.isAdminUser = res.data.isAdmin === true || this.userInfo.username === 'admin'
          // 缓存说不是管理员、服务端说是：把先前跳过的那三条初始加载补上
          if (!wasAdmin && this.isAdminUser) this.loadAdminSections()
          // 当前栏目对这个账号不可见（如缓存说是管理员、服务端说不是）等于空白页，
          // 落回个人组的「工作记录」栏（不是组内第一栏，第一栏是「语言」）
          if (!this.visibleNavItems.some((n) => n.key === this.activeNav)) {
            this.onNavTap({ key: 'work_log' })
          }
        }
      } catch (e) {
        console.error('获取用户信息失败:', e)
      }
    },
    /** 「系统」组的初始加载。只有管理员打得动，非管理员一律跳过（见 mounted 的注释） */
    loadAdminSections() {
      if (!this.isAdminUser) return
      this.loadConfig()
      this.loadModelCatalog()
      this.loadTelemetry()
    },
    /**
     * 侧栏用户卡的头像。路由规则与个人设置那处必须一致（Spec §6）：
     * local-mode 且已连接账户 → 写官网（唯一权威源），本机 User 行由后端随写入刷新，
     * 所以这里重新拉一次 /api/auth/me 就能让侧栏跟上；否则（自建服务器）走本机上传。
     */
    triggerAvatarUpload() {
      uni.chooseImage({
        count: 1,
        sizeType: ['compressed'],
        sourceType: ['album', 'camera'],
        success: async (res) => {
          const tempFilePath = res.tempFilePaths[0]
          try {
            uni.showLoading({ title: this.$t('account.uploadingTitle') })
            if (this.accountProfile.source === PROFILE_SOURCE.ACCOUNT) {
              await uploadAccountAvatar(tempFilePath)
              await this.loadUserInfo()
              await this.loadAccountProfile()
            } else {
              const result = await uploadAvatar(tempFilePath)
              if (result.data && result.data.avatarUrl) {
                this.userInfo = { ...this.userInfo, avatarUrl: result.data.avatarUrl }
                // Update local storage/session
                setSessionUser(this.userInfo)
              }
            }
            // 与个人设置那处对齐（dev-board#603）：从侧栏用户卡传的头像同样要广播，
            // 否则顶栏与个人设置面板要等下次重开才跟上。本组件自己的
            // _onIdentityUpdated 会被同一次广播打中，重复拉一次本地 GET，无副作用。
            uni.$emit('awd:identity-updated')
            uni.showToast({ title: this.$t('account.avatarUpdateSuccess'), icon: 'success' })
          } catch (e) {
            console.error('Avatar upload failed', e)
            uni.showToast({ title: this.$t('account.avatarUploadFailed', { message: errorText(e) }), icon: 'none' })
          } finally {
            uni.hideLoading()
          }
        },
      })
    },
    /**
     * 「名字与头像归谁管」。头像点击与账户卡那条姓名引导都读它，
     * 拉不到一律降级成 LOCAL（老后端还没上这四个端点时就是这条路）。
     */
    async loadAccountProfile() {
      const { source, profile } = await loadIdentityProfile()
      this.accountProfile = {
        source,
        accountId: (profile && profile.accountId) || '',
        displayNameIsDefault: !!(profile && profile.displayNameIsDefault),
      }
      return this.accountProfile
    },
    /**
     * 「填写你的姓名」弹窗：点「稍后」后隔 3 天（仍是默认昵称）再提醒，最多再提醒 2 次；
     * 点「去填写」后不再提醒。弹出来就记一次（含时间），落 storage。
     */
    maybePromptNameNudge() {
      const p = this.accountProfile
      if (!shouldPromptNameNudge({
        displayNameIsDefault: p.displayNameIsDefault,
        accountId: p.accountId,
        records: readNudgeRecords(),
      })) return
      markNudgeShown(p.accountId)
      uni.showModal({
        title: this.$t('account.nameNudgeTitle'),
        content: this.$t('account.nameNudgeText'),
        confirmText: this.$t('account.nameNudgeConfirm'),
        cancelText: this.$t('common.later'),
        success: (r) => { if (r.confirm) { markNudgeShown(p.accountId, true); this.goFillName() } },
      })
    },
    /**
     * 去个人设置填名字。个人设置面板是 v-else-if 挂上来的，切栏这一帧它还不存在，
     * 所以聚焦事件要等它挂完再发（nextTick 之后 PersonalSettingsPanel 的 mounted 已订阅）。
     */
    goFillName() {
      this.onNavTap({ key: 'personal_settings' })
      this.$nextTick(() => uni.$emit('awd:focus-display-name'))
    },
    onNavTap(nav) {
      if (!nav || !nav.key) return
      this.activeNav = nav.key
      this.narrowShowContent = true
      if (nav.key === 'account') {
        this.loadSite()
        this.loadAccount()
        this.loadWallet(true) // 会员钱包卡：余额 + 等级/成长值
        this.loadIdentityCandidates()
        refreshEntitlements()
        // 花费闸门 + 预扣/低余额提醒（原「平台服务」分区搬来的部分）
        this.loadPlatformServices()
      }
      if (nav.key === 'storage') {
        this.loadStorageLocation()
        if (typeof uni !== 'undefined' && uni.$emit) uni.$emit('awd:settings-activated')
      }
      if (nav.key === 'feedback') {
        this.reloadFeedbackPanel()
      }
      if (nav.key === 'capabilities') {
        this.loadCapabilities()
      }
    },

    // ---- 能力升级（dev-board#497）----

    async loadCapabilities() {
      try {
        const res = await getCapabilities()
        this.capabilitySlots = Array.isArray(res.slots) ? res.slots : []
        this.capabilityDevMode = !!res.devMode
        this.capabilityError = ''
      } catch (e) {
        this.capabilitySlots = []
        this.capabilityError = e.message || this.$t('admin.capabilityLoadFailed')
        uni.showToast({ title: this.capabilityError, icon: 'none' })
      }
    },

    /** 候选项的来源标签：内置 / 签名包 / 已签名插件 / 未签名（本机开发） */
    capabilitySourceLabel(candidate) {
      if (!candidate) return ''
      if (candidate.source === 'builtin') return this.$t('admin.capabilitySourceBuiltin')
      if (candidate.source === 'pack') return this.$t('admin.capabilitySourcePack')
      return candidate.unsigned
        ? this.$t('admin.capabilitySourceUnsigned')
        : this.$t('admin.capabilitySourcePlugin')
    },

    capabilityOptionLabels(slot) {
      return (slot.candidates || []).map((c) => {
        const source = this.capabilitySourceLabel(c)
        const name = c.source === 'builtin' ? source : `${c.label || c.ref}（${source}）`
        return c.available ? name : `${name} · ${this.$t('admin.capabilityUnavailable')}`
      })
    },

    capabilitySelectedIndex(slot) {
      const i = (slot.candidates || []).findIndex((c) => c.ref === slot.selected)
      return i < 0 ? 0 : i
    },

    capabilityCurrentLabel(slot) {
      const c = (slot.candidates || []).find((x) => x.ref === slot.selected)
      return c ? this.capabilityOptionLabels(slot)[this.capabilitySelectedIndex(slot)] : slot.selected
    },

    async onCapabilitySelect(slot, index) {
      const candidate = (slot.candidates || [])[index]
      if (!candidate || candidate.ref === slot.selected) return
      // 不可用的候选不发请求：后端也会拒，但先给出它自己的 reason 更有用
      if (!candidate.available) {
        uni.showToast({ title: candidate.reason || this.$t('admin.capabilityUnavailable'), icon: 'none' })
        return
      }
      try {
        await selectCapability(slot.id, candidate.ref)
        await this.loadCapabilities()
      } catch (e) {
        uni.showToast({ title: errorText(e, this.$t('admin.capabilitySwitchFailed')), icon: 'none' })
      }
    },

    async onCapabilityRollback(slot) {
      if (!slot.previous) return
      try {
        await rollbackCapability(slot.id)
        await this.loadCapabilities()
      } catch (e) {
        uni.showToast({ title: errorText(e, this.$t('admin.capabilityRollbackFailed')), icon: 'none' })
      }
    },

    /**
     * 开发者模式二次确认：打开它 = 允许把从 GitHub 拉来的、未签名的 process 型实现
     * 装到本机并由宿主起进程执行。这句风险必须在打开之前说清楚。
     */
    onToggleCapabilityDevMode(on) {
      if (!on) {
        this.applyCapabilityDevMode(false)
        return
      }
      uni.showModal({
        title: this.$t('admin.capabilityDevModeConfirmTitle'),
        content: this.$t('admin.capabilityDevModeConfirmBody'),
        confirmText: this.$t('admin.capabilityDevModeConfirmOk'),
        cancelText: this.$t('common.cancel'),
        success: (res) => {
          if (res.confirm) this.applyCapabilityDevMode(true)
          else this.capabilityDevMode = false
        },
      })
    },

    async applyCapabilityDevMode(on) {
      this.capabilityBusy = true
      try {
        const res = await setCapabilityDevMode(on)
        this.capabilityDevMode = !!res.enabled
      } catch (e) {
        uni.showToast({ title: errorText(e, this.$t('admin.capabilityDevModeFailed')), icon: 'none' })
        await this.loadCapabilities()
      } finally {
        this.capabilityBusy = false
      }
    },

    /**
     * 「让 AI 升级」：把链接与一句话拼成一句中文发进当前对话。
     * 工作台标签形态（embedded）走 ai-prompt 事件 → project-overview 的
     * resolveChatInterface().sendExternalPrompt；薄壳页没有对话面板，退化为复制到剪贴板。
     */
    onCapabilityAskAi() {
      const url = this.capabilityUrl.trim()
      if (!url) return
      const note = this.capabilityNote.trim() || this.$t('admin.capabilityAiPromptDefaultNote')
      const noteClause = note ? this.$t('admin.capabilityAiPromptNoteClause', { note }) : ''
      const prompt = this.$t('admin.capabilityAiPrompt', { url, note: noteClause })
      if (this.embedded) {
        this.$emit('ai-prompt', { prompt })
        return
      }
      uni.setClipboardData({
        data: prompt,
        success: () => uni.showToast({ title: this.$t('admin.capabilityPromptCopied'), icon: 'none' }),
      })
    },

    // ---- 用户反馈 / 优化者 ----
    async reloadFeedbackPanel() {
      await Promise.all([this.loadFeedbackList(), this.loadOptimizerStatus()])
    },
    // 切筛选档 A->B 太快时，A、B 两个 getFeedbackList 请求会同时在飞；到达顺序不
    // 保证跟点击顺序一致。先点的 A 若后回，会把已经渲染好的 B 筛选结果盖成 A 的，
    // 界面显示的高亮筛选档跟列表内容对不上。只认"此刻最新一次"发出的那份响应。
    async loadFeedbackList() {
      const seq = ++this.feedbackListSeq
      this.feedbackLoading = true
      try {
        const res = await getFeedbackList(this.feedbackFilter, 100)
        if (!shouldAcceptResponse(seq, this.feedbackListSeq)) return
        this.feedbackList = ((res && res.data && res.data.items) || [])
      } catch (e) {
        if (!shouldAcceptResponse(seq, this.feedbackListSeq)) return
        uni.showToast({ title: errorText(e, this.$t('admin.loadFeedbackFailed')), icon: 'none' })
      } finally {
        if (shouldAcceptResponse(seq, this.feedbackListSeq)) this.feedbackLoading = false
      }
    },
    async loadOptimizerStatus() {
      try {
        const res = await getOptimizerStatus()
        const d = (res && res.data) || {}
        this.optimizer = {
          enabled: !!d.enabled,
          running: !!d.running,
          cron: d.cron || '',
          pending: d.pending || 0,
          notifyChannel: d.notifyChannel || '',
          notifyReady: !!d.notifyReady,
          notifyIssue: d.notifyIssue || '',
          lastRunAt: d.lastRunAt ? String(d.lastRunAt).replace('T', ' ').slice(0, 19) : '',
          lastReportText: d.lastReport
            ? this.$t('admin.lastReport', {
              picked: d.lastReport.picked,
              prOpened: d.lastReport.prOpened,
              emailed: d.lastReport.emailed,
              skipped: d.lastReport.skipped,
              failed: d.lastReport.failed,
            }) + (d.lastReport.note ? this.$t('admin.lastReportNote', { note: d.lastReport.note }) : '')
            : '',
        }
      } catch (e) {
        // 团队服务器上没开优化者时读不到，不拦整个面板
        this.optimizer.enabled = false
      }
    },
    setFeedbackFilter(key) {
      this.feedbackFilter = key
      this.feedbackDetail = null
      this.feedbackDetailPendingId = null
      this.loadFeedbackList()
    },
    async triggerOptimizer() {
      if (!this.optimizer.enabled || this.optimizer.running) return
      try {
        await runOptimizer()
        uni.showToast({ title: this.$t('admin.optimizerStarted'), icon: 'none' })
        this.optimizer.running = true
      } catch (e) {
        uni.showToast({ title: errorText(e, this.$t('admin.triggerFailed')), icon: 'none' })
      }
    },
    async toggleFeedbackDetail(id) {
      if (this.feedbackDetail && this.feedbackDetail.id === id) {
        this.feedbackDetail = null
        this.feedbackDetailPendingId = null
        return
      }
      this.feedbackDetailPendingId = id
      try {
        const res = await getFeedbackDetail(id)
        // 先点 A 再点 B、A 的响应后到时直接丢弃，否则会把 B 的详情顶掉、A 自己弹开
        if (this.feedbackDetailPendingId !== id) return
        const d = (res && res.data) || {}
        this.feedbackDetail = {
          id,
          attachments: d.attachments || [],
          triageText: this.formatTriage(d.triageJson),
          contextText: this.formatContext(d.contextJson),
        }
      } catch (e) {
        if (this.feedbackDetailPendingId !== id) return
        uni.showToast({ title: errorText(e, this.$t('admin.loadDetailFailed')), icon: 'none' })
      }
    },
    formatTriage(json) {
      if (!json) return ''
      try {
        const t = JSON.parse(json)
        return this.$t('admin.triageSummary', {
          verdict: this.verdictLabel(t.verdict),
          confidence: Number(t.confidence || 0).toFixed(2),
        })
          + `${t.summary ? ' · ' + t.summary : ''}`
          + `${t.reason ? ' · ' + this.$t('admin.triageBasis', { reason: t.reason }) : ''}`
      } catch (e) {
        return ''
      }
    },
    formatContext(json) {
      if (!json) return this.$t('admin.ctxNone')
      try {
        const c = JSON.parse(json)
        const lines = []
        const rt = c.runtime || {}
        lines.push(this.$t('admin.ctxVersion', { version: rt.appVersion || '—', platform: rt.platform || '—', java: rt.java || '—' }))
        const cl = c.client || {}
        if (cl.window) lines.push(this.$t('admin.ctxWindow', { w: cl.window.w, h: cl.window.h, dpr: cl.window.dpr }))
        if (cl.localTime) lines.push(this.$t('admin.ctxLocalTime', { time: cl.localTime }))
        if (cl.recentErrors && cl.recentErrors.length) {
          lines.push(this.$t('admin.ctxRecentErrors', { count: cl.recentErrors.length }))
          cl.recentErrors.slice(-5).forEach((e) => lines.push(`  · ${e.message}`))
        }
        if (c.backendLogTail) {
          lines.push(this.$t('admin.ctxBackendLog'))
          String(c.backendLogTail).trim().split('\n').slice(-20).forEach((l) => lines.push('  ' + l))
        }
        return lines.join('\n')
      } catch (e) {
        return json.slice(0, 2000)
      }
    },
    attachmentUrl(feedbackId, attachmentId) {
      const sid = getSessionId()
      return `${getApiBaseUrl()}/api/feedback/${feedbackId}/attachment/${attachmentId}`
        + (sid ? `?token=${encodeURIComponent(sid)}` : '')
    },
    previewAttachment(feedbackId, attachmentId) {
      const url = this.attachmentUrl(feedbackId, attachmentId)
      // 图片走系统预览、语音交给系统浏览器：后台面板不自带播放器
      uni.previewImage({ urls: [url], fail: () => openExternalUrl(url) })
    },
    openPr(url) {
      openExternalUrl(url)
    },
    statusLabel(s) {
      return ({
        NEW: this.$t('admin.pendingLabel'), PR_OPENED: this.$t('admin.prOpened'), EMAILED: this.$t('admin.emailed'),
        SKIPPED: this.$t('admin.skipped'), FAILED: this.$t('admin.processFailed'),
      })[s] || s
    },
    verdictLabel(v) {
      return ({ BUG: this.$t('admin.verdictBug'), SUGGESTION: this.$t('admin.kindIdea'), UNCLEAR: this.$t('admin.verdictUnclear'), NOISE: this.$t('admin.verdictNoise') })[v] || v || '—'
    },
    shortTime(t) {
      return t ? String(t).replace('T', ' ').slice(0, 16) : ''
    },
    async loadIdentityCandidates() {
      try {
        const res = await getLocalIdentityCandidates()
        this.identityCandidates = (res && res.candidates) || []
        this.identityCurrentId = (res && res.currentUserId) || null
      } catch (e) {
        // 团队服务器部署没有本机工作区概念，读不到就整块不显示
        this.identityCandidates = []
        this.identityCurrentId = null
      }
    },
    // 切到另一个本机身份（不跳页）：全站几乎每个页面都缓存着上一个身份的数据，就地刷新不干净，
    // 调用方随后回启动链重走一遍
    async applyLocalIdentity(item) {
      await selectLocalIdentity(item.userId)
      uni.removeStorageSync('checkba_last_project_id')
    },
    async onSwitchIdentity(item) {
      const ok = await new Promise((r) => uni.showModal({
        title: this.$t('admin.switchIdentityTitle'),
        content: this.$t('admin.switchIdentityContent', { name: item.displayName || item.username }),
        confirmText: this.$t('admin.switchButton'),
        success: (res) => r(res.confirm),
      }))
      if (!ok) return
      this.identityBusy = true
      try {
        // 工作台里（dev-board#576）：先用当前身份把编辑器里没落盘的改动存掉，再切身份、回启动链。
        // 顺序不能反——selectLocalIdentity 之后再保存，要么记到另一个人名下、要么被拒。落不下来就不切
        // （leaveWorkbench 已提示）。
        if (this.leaveWorkbench) {
          await this.leaveWorkbench('/pages/launch/launch', { beforeNavigate: () => this.applyLocalIdentity(item) })
          return
        }
        await this.applyLocalIdentity(item)
        uni.reLaunch({ url: '/pages/launch/launch' })
      } catch (e) {
        uni.showToast({ title: errorText(e, this.$t('admin.switchFailed')), icon: 'none' })
      } finally {
        this.identityBusy = false
      }
    },
    async loadPlatformAiAvailability() {
      try {
        const s = await getAccountStatus()
        this.platformAiAvailable = !!(s && s.platformAiAvailable)
      } catch (e) {
        this.platformAiAvailable = false
      }
      // 「已连接但 Credits 为空」也会让平台通道打不通，判据在用量接口的 creditsCents 里。
      // 设置页不是热路径，多这一次请求换来单选项如实标注，好过发消息时才报错。
      if (this.platformAiAvailable) {
        await this.loadAccountUsage()
      }
    },
    // ---------- 模型目录与区域 ----------
    readComposerModel() {
      try {
        const v = uni.getStorageSync('ai_selected_model')
        this.composerModelId = typeof v === 'string' ? v.trim() : ''
      } catch (e) {
        this.composerModelId = ''
      }
    },
    async loadModelCatalog() {
      if (this._modelCatalogDisposed) return
      try {
        const catalog = await fetchAiModels({ accountPrompt: false })
        if (this._modelCatalogDisposed) return
        this.modelCatalog = catalog
        this.modelCatalogError = ''
        this.modelCatalogNeedsSignIn = false
      } catch (e) {
        if (this._modelCatalogDisposed) return
        this.modelCatalog = null
        this.modelCatalogNeedsSignIn = !!(e && e.accountRequired)
        // 拿不到清单时下拉只剩「跟随内置默认」与已保存的值：宁可少给选项，
        // 也不要在这里塞一份硬编码清单当兜底（那正是三份清单互不同步的来源）
        this.modelCatalogError = (e && e.message)
          ? this.$t('admin.catalogLoadFailedWithMsg', { msg: e.message })
          : this.$t('admin.catalogLoadFailedRetry')
      }
    },
    effectiveModel(field) {
      return effectiveModelSetting(field, this.form.ai[field], this.modelCatalog)
    },
    // 某个模型字段的可选项。第一项是「自动 / 继承后台小任务」（空串）；
    // 已保存但清单里没有的模型如实列出并标注；国际站平台通道例外：后端已改用站点默认，
    // 这里显示实际生效的那个（effectiveModel），再列旧模型反而与发出去的不一致。
    modelOptionsFor(field) {
      const options = [{
        value: '',
        label: field === 'subagentModel' ? this.$t('admin.inheritAux') : this.$t('admin.followBuiltIn'),
      }]
      this.catalogModels.forEach((m) => {
        const price = (m.inputPricePerM != null && m.outputPricePerM != null)
          ? this.$t('admin.modelPrice', { currency: this.modelCatalog?.priceDisplay?.currency === 'CNY' ? '¥' : '$', in: m.displayInputPerM ?? m.inputPricePerM, out: m.displayOutputPerM ?? m.outputPricePerM })
          : ''
        options.push({
          value: m.id,
          label: this.$t('admin.modelOption', { name: m.name, vendor: m.vendor })
            + price + (price && isReferencePrice(m) ? ' · ' + this.$t('chat.modelPriceReference') : '') + (m.tiered ? this.$t('admin.tieredSuffix') : '')
            // 只有默认模型会接到用户贴的图，辅助模型与子 Agent 这两档拿不到图片附件——
            // 给它们也标视觉，只会让人以为那两档的选择会影响读图。
            // 严格判 false：缺字段是「未知」（旧后端 / 清单没读到），不许标成不支持。
            + (field === 'defaultModel' && m.vision === false ? this.$t('admin.noVisionSuffix') : ''),
        })
      })
      const current = this.effectiveModel(field)
      if (current && !this.catalogModels.some((m) => m.id === current)) {
        // 清单没读到时不要说成「区域不可用」，那是两回事
        options.push({
          value: current,
          label: this.$t('admin.modelSaved', { model: current }),
        })
      }
      return options
    },
    modelLabels(field) {
      return this.modelOptionsFor(field).map((o) => o.label)
    },
    modelIndex(field) {
      const current = this.effectiveModel(field)
      const idx = this.modelOptionsFor(field).findIndex((o) => o.value === current)
      return idx < 0 ? 0 : idx
    },
    // AwdSelect 直接抛下标（不是 uni picker 那个 event.detail.value 的形状）
    onModelPick(field, idx) {
      const opt = this.modelOptionsFor(field)[Number(idx)]
      if (opt) this.form.ai[field] = opt.value
    },
    // 供应商单选：不可选项给出下一步，而不是静默不响应
    // 勾选与撤回都当场生效，不等「保存配置」（撤回要和给予一样容易，个保法第十五条）。没记上就保持原样并说明
    async toggleCrossBorderConsent() {
      if (this.consentBusy) return
      // 整台服务器共用的那份：谁都能给，撤回只有管理员能做，这时勾选框是灰的
      if (this.consentLocked) return
      this.consentBusy = true
      try {
        // 新状态由 awd:consent-changed 写回（_onConsentChanged）
        await (this.crossBorderConsented ? withdrawCrossBorderConsent() : acceptCrossBorderConsent())
      } catch (e) {
        uni.showToast({ title: this.$t('onboarding.unlock.consentFailed'), icon: 'none' })
      } finally {
        this.consentBusy = false
      }
    },
    openPrivacyCrossBorder() {
      // 隐私政策是**按站点**的：两站缔约主体、适用法、出境路径都不同。
      // 写死国内站地址会把国际站用户送去一份不适用于他的文本，
      // 而这个入口恰恰是在向他征求出境同意。cross-border 是两站共用的锚点 id。
      openExternalUrl(siteBaseUrl() + '/legal/privacy#cross-border')
    },
    // 老用户「切换到官方通道」：置 AWD_CLOUD 后走既有保存路径。
    async switchToOfficialChannel() {
      const prev = this.form.ai.activeProvider
      this.form.ai.activeProvider = 'AWD_CLOUD'
      const ok = await this.handleSave()
      if (!ok) this.form.ai.activeProvider = prev
    },
    // ---------- 当前站点（双主站） ----------
    async loadSite() {
      try {
        const s = await getSiteStatus()
        const sites = localizeSites((s && s.sites) || [], this.$t.bind(this))
        const current = sites.find((x) => x.id === (s && s.current))
        this.site = {
          current: (s && s.current) || '',
          displayName: (current && current.displayName) || '',
          pinned: !!(s && s.pinned),
          multiSite: !!(s && s.multiSite),
          sites,
        }
      } catch (e) {
        // 旧后端没有该端点：整块不渲染，不打断账户面板的其余内容
        this.site = { current: '', displayName: '', pinned: false, multiSite: false, sites: [] }
      }
    },
    // 切站是破坏性动作：旧站凭据一律清掉。用户多半只是想「换个站看看」，
    // 不会预期账户被断开，所以弹窗必须逐条念出被清的东西，也必须说清什么不受影响。
    async onSwitchSite(target) {
      if (this.siteBusy) return
      const ok = await new Promise((r) => uni.showModal({
        title: this.$t('admin.switchToSite', { name: target.displayName }),
        content: this.$t('admin.siteSwitchConfirmContent', { name: target.displayName }),
        confirmText: this.$t('admin.siteSwitchConfirm'),
        success: (res) => r(res.confirm),
      }))
      if (!ok) return

      this.siteBusy = true
      try {
        const res = await selectSite(target.id)
        // 链接缓存里还是旧站地址，不清掉「前往官网」会把人送到一个没有他账户的站
        resetSiteLinks()
        // 旧站的余额和价格不许挂上新站的币种
        this.prices = null
        this.membershipData = null
        this.walletData = { loaded: false, available: true, balanceCents: null, circleFirm: null, bqtQingtian: null }
        await this.loadSite()
        await this.loadAccount()
        await refreshEntitlements(true)
        await this.loadStorageLocation()
        const lines = [this.$t('admin.siteSwitchedLine', { name: target.displayName })]
        // 平台通道此刻必然没有密钥，后端会把 AI 供应商降级，不说一声用户会以为是自己改的
        if (res && res.aiProviderFallback) {
          lines.push(this.$t('admin.siteAiFallbackLine'))
        }
        // 广场地址与统计上报地址在后端属性层固化，本次启动内不会变
        lines.push(this.$t('admin.siteNextLaunchLine'))
        uni.showModal({ title: this.$t('admin.siteSwitchedTitle'), content: lines.join('\n\n'), showCancel: false })
      } catch (e) {
        uni.showModal({
          title: this.$t('admin.siteSwitchFailedTitle'),
          content: (e && e.message) || this.$t('admin.siteSwitchFailedContent'),
          showCancel: false,
        })
      } finally {
        this.siteBusy = false
      }
    },
    // ---------- 账户与用量 ----------
    // 拉状态；已连接才继续拉用量（未连接时后端没有可查的账户）
    async loadAccount() {
      const requestId = this._accountRequestId = (this._accountRequestId || 0) + 1
      this.accountLoadState = 'loading'
      try {
        const s = await getAccountStatus()
        if (requestId !== this._accountRequestId) return
        if (!s || typeof s.connected !== 'boolean') throw new Error('Invalid account status')
        this.platformAiAvailable = !!(s && s.platformAiAvailable)
        // 可能换了账户：新账户的名字下面不能先挂着上一个账户的扣费（keyMasked 只有末四位，认不出是不是同一个）
        this.clearAccountUsage()
        this.account = {
          connected: !!(s && s.connected),
          displayName: (s && s.displayName) || '',
          keyMasked: (s && s.keyMasked) || '',
        }
        this.accountLoadState = 'ready'
      } catch (e) {
        if (requestId !== this._accountRequestId) return
        // 读取失败不是退出登录；保留身份，提供重试而不是要求用户重新登录。
        this.accountLoadState = 'error'
        return
      }
      if (this.account.connected) {
        await this.loadAccountUsage()
        this.loadTeamLine()
        this.loadAccountProfile()
      } else {
        this.clearAccountUsage()
        this.teamLine = { loaded: false, teamName: '', firmName: '' }
      }
    },
    /**
     * 账户卡的「团队」一行。刻意不 await 进 loadAccount 的主链：它要打一次官网，
     * 慢或失败都不该拖住余额与用量的渲染；失败时这一行整块不出现。
     */
    async loadTeamLine() {
      try {
        const data = await getTeam()
        const team = (data && data.team) || null
        const firm = (data && data.firm) || null
        this.teamLine = {
          loaded: true,
          teamName: (team && team.name) || '',
          firmName: (firm && firm.name) || '',
        }
      } catch (e) {
        this.teamLine = { loaded: false, teamName: '', firmName: '' }
      }
    },
    /** 清掉用量，并让还在路上的读取作废。 */
    clearAccountUsage() {
      this.usageRequest = (this.usageRequest || 0) + 1
      clearTimeout(this.usageTimer)
      this.accountUsage = null
    },
    async loadAccountUsage(again) {
      const request = this.usageRequest = (this.usageRequest || 0) + 1
      clearTimeout(this.usageTimer)
      let usage = null
      try {
        usage = await getAccountUsage()
      } catch (e) {
        // 账户已连但 Credits 为空时后端会报错，此处按「无额度」展示
      }
      // 换账户、断开、关页或更晚的一次读取之后，迟到的回包不算数
      if (request !== this.usageRequest) return
      this.accountUsage = usage
      // 页面一直开着时「待结算」也要自己更新；后端 20 分钟后不再给这个状态，所以会停
      // 官网的回答还在路上：几秒后只补读一次
      const soon = !again && !!(usage && usage.local && usage.local.chargesOnTheWay)
      if (soon || this.accountUsageRows.some(row => row.state === 'settling')) {
        this.usageTimer = setTimeout(() => {
          if (this.activeNav !== 'account') return
          this.loadAccountUsage(soon)
        }, soon ? 4000 : 60000)
      }
    },
    // 会员钱包卡（dev-board#183）：余额与会员数据分开取、分开失败——
    // membership 拿不到时余额那半照常显示，反之亦然
    subscriptionAmount(cents) {
      return typeof cents === 'number' && Number.isFinite(cents) ? amount(cents, this.siteInUse) : '—'
    },
    openSubscriptionAccount() {
      openExternalUrl(accountPageUrl())
    },
    async onSubscribePro() {
      const ok = await requireSubscription()
      if (ok) {
        await this.loadWallet()
        await this.loadAccountUsage()
      }
    },
    async loadWallet(fresh = false) {
      // 晚到的回答只属于发起时的站点、账户和这一次读取（dev-board#2827）
      const request = this._walletRequest = (this._walletRequest || 0) + 1
      const account = getCloudAccountGeneration(), site = this.siteInUse
      const current = () => request === this._walletRequest && account === getCloudAccountGeneration() && (!site || site === this.siteInUse)
      const setPrices = (prices) => { if (current()) this.prices = prices }
      getPlatformPrices().then(setPrices, () => setPrices(null))
      try {
        const b = await getAccountBalance({ fresh })
        if (!current()) return
        if (b && b.connected) {
          this.walletData = {
            loaded: true,
            available: b.available !== false,
            balanceCents: b.balanceCents,
            subscription: b.subscription || null,
            circleFirm: b.circleFirm || null,
            bqtQingtian: b.bqtQingtian || null,
            billingLine: b.billingLine || 'standard',
            bqtMember: b.bqtMember || null,
          }
        } else {
          this.walletData = { loaded: false, available: true, balanceCents: null, circleFirm: null, bqtQingtian: null }
        }
      } catch (e) {
        if (!current()) return
        this.walletData = { loaded: false, available: true, balanceCents: null, circleFirm: null, bqtQingtian: null }
      }
      if (!this.showTiers) return // the brand has no member levels: do not even ask for them
      try {
        const membership = await getAccountMembership()
        if (current()) this.membershipData = membership
      } catch (e) {
        if (!current()) return
        // 旧后端/官网不可达：右半（等级/成长值）整块不渲染，余额与充值按钮不受影响
        this.membershipData = null
      }
    },
    async onRedeemCode() {
      const code = (this.redeemCodeInput || '').trim()
      if (!code || this.redeemBusy) return
      this.redeemBusy = true
      try {
        const res = await redeemAccountCode(code)
        this.redeemCodeInput = ''
        await this.loadAccount()
        await this.loadWallet()
        await this.loadUserInfo()
        uni.$emit('awd:identity-updated')
        if (res && res.kind === 'circle_firm') {
          uni.showToast({
            title: this.$t('admin.walletRedeemSuccessCircle', {
              firm: res.firmName || res.code,
              suffix: res.suffix || '',
              amount: amount(res.amountCents || 0, this.siteInUse),
            }),
            icon: 'none',
            duration: 2600,
          })
        } else if (res && res.kind === 'feature') {
          uni.showToast({ title: this.$t('admin.walletRedeemSuccessFeature'), icon: 'none' })
        } else {
          uni.showToast({ title: this.$t('admin.walletRedeemSuccessGift', { amount: amount((res && res.amountCents) || 0, this.siteInUse) }), icon: 'none' })
        }
      } catch (e) {
        uni.showToast({
          title: errorText(e, this.$t('admin.walletRedeemFailed')),
          icon: 'none',
        })
      } finally {
        this.redeemBusy = false
      }
    },
    /** 七档表里一档的展示名，优先按 tier.key 取当前语言词条，兜底按语言取 nameZh/nameEn。 */
    tierDisplayName(tier) {
      if (!tier) return ''
      if (tier.key && typeof this.$t === 'function') {
        const i18nKey = 'admin.membershipTiers.' + tier.key
        const translated = this.$t(i18nKey)
        if (translated && translated !== i18nKey) return translated
      }
      const locale = (this.$i18n && this.$i18n.locale) || ''
      const zh = !locale || locale.startsWith('zh')
      return (zh ? tier.nameZh : tier.nameEn) || tier.nameEn || tier.nameZh || tier.key || ''
    },
    /** 官网会员规则页，语言按当前 locale。 */
    openMembershipRules() {
      const locale = (this.$i18n && this.$i18n.locale) || 'zh-CN'
      const lang = locale.startsWith('zh') ? 'zh' : 'en'
      openExternalUrl(siteBaseUrl() + '/' + lang + '/membership')
    },
    // 官网账户页：生成账户 Key 与充值都在这里。
    // 地址在点击时才取——siteLinks 首帧可能还是兜底值，固化成常量就纠正不回来了
    openAccountSite() {
      openExternalUrl(accountPageUrl())
    },
    // 购买在官网完成。这里强制重取一次权益（refresh=true 会让后端先同步官网），
    // 让刚买完回到桌面的用户不用重启就看到解锁结果。
    async onRefreshEntitlements() {
      this.entitlementBusy = true
      try {
        const before = await refreshEntitlements()
        const now = await refreshEntitlements(true)
        uni.showToast({
          title: now.some((feature) => !before.includes(feature)) ? this.$t('admin.entitlementsUpdated') : this.$t('admin.entitlementsNoNew'),
          icon: 'none',
        })
      } catch (e) {
        uni.showToast({ title: this.$t('admin.refreshFailedRetry'), icon: 'none' })
      } finally {
        this.entitlementBusy = false
      }
    },
    // ---------- 文件缓存区存储位置 ----------
    async loadStorageLocation() {
      this.storageLocationError = false
      try {
        const loc = await getStorageLocation()
        if (loc && typeof loc === 'object' && loc.path) {
          this.storageLocation = loc
        } else {
          this.storageLocationError = true
        }
      } catch (e) {
        this.storageLocationError = true
      }
    },
    // 恢复默认位置：只换指针，不搬也不删文件。自选目录里的东西原样留在那里，
    // 所以弹窗必须把原路径念给用户听——否则会以为「数据没了」。
    async onResetStorageLocation() {
      const previous = this.storageLocation.path
      const ok = await new Promise((r) => uni.showModal({
        title: this.$t('admin.resetLocationButton'),
        content: this.$t('admin.resetLocationContent', {
          defaultPath: this.storageLocation.defaultPath || '',
          previous,
        }),
        confirmText: this.$t('admin.restoreDefaultConfirm'),
        success: (res) => r(res.confirm),
      }))
      if (!ok) return

      this.storageBusy = true
      try {
        await resetStorageLocation()
        await this.loadStorageLocation()
        uni.showModal({
          title: this.$t('admin.resetDoneTitle'),
          content: this.$t('admin.resetDoneContent', { previous }),
          showCancel: false,
        })
      } catch (e) {
        uni.showModal({
          title: this.$t('admin.resetFailedTitle'),
          content: (e && e.message) || this.$t('admin.resetFailedContent'),
          showCancel: false,
        })
      } finally {
        this.storageBusy = false
      }
    },
    async onChangeStorageLocation() {
      const desktop = host.fs && typeof host.fs.showOpenDialog === 'function' ? host : null
      if (!desktop) {
        uni.showToast({ title: this.$t('admin.desktopOnlyDirPicker'), icon: 'none' })
        return
      }
      let picked
      try {
        const res = await desktop.fs.showOpenDialog({
          title: this.$t('admin.storagePickerTitle'),
          properties: ['openDirectory', 'createDirectory'],
        })
        if (!res || res.canceled || !res.filePaths || !res.filePaths.length) return
        picked = res.filePaths[0]
      } catch (e) {
        uni.showToast({ title: this.$t('admin.openDirPickerFailed'), icon: 'none' })
        return
      }

      const ok = await new Promise((r) => uni.showModal({
        title: this.$t('admin.migrateTitle'),
        content: this.$t('admin.migrateContent', { path: picked }),
        confirmText: this.$t('admin.migrateConfirm'),
        success: (res) => r(res.confirm),
      }))
      if (!ok) return

      this.storageBusy = true
      try {
        const res = await moveStorageLocation(picked)
        await this.loadStorageLocation()
        const data = (res && res.data) || {}
        uni.showModal({
          title: this.$t('admin.migrateDoneTitle'),
          content: this.$t('admin.migrateDoneContent', {
            count: data.movedFiles || 0,
            previous: data.previousPath || '',
          }),
          showCancel: false,
        })
      } catch (e) {
        // 失败即回滚：存储位置维持原样，用户数据一个字节没动
        uni.showModal({
          title: this.$t('admin.migrateFailedTitle'),
          content: (e && e.message) || this.$t('admin.migrateFailedContent'),
          showCancel: false,
        })
      } finally {
        this.storageBusy = false
      }
    },
    /**
     * 「登录 产品账户」（登录后置，dev-board#1046）：与各功能触发点同一个就地登录弹层。
     * 成功后的刷新走 awd:account-changed 广播（onAccountChanged），这里不再重复一遍。
     */
    async onLoginAccount() {
      await requireAccount({ reason: 'settings' })
    },
    async onLoginForMobile() {
      await requireAccount({ reason: 'mobile' })
    },
    /** 任何地方登录/退出之后：账户分区、钱包、AI 通道可选性、资料一起按新状态刷新。 */
    async onAccountChanged() {
      this._consentSeq = (this._consentSeq || 0) + 1   // 上一个账户还没读完的响应作废
      this.loadConsent()
      await this.loadAccount()
      this.loadWallet()
      if (this.isDesktop) this.loadPlatformAiAvailability()
      // 目录可能正因为没登录而拉不到（Q3）：账户一变就重拉
      if (this.modelCatalogError || this.modelCatalogNeedsSignIn) this.loadModelCatalog()
      if (this.account.connected) {
        this.maybePromptNameNudge()
      }
    },
    async onConnectAccount() {
      const key = (this.accountKeyInput || '').trim()
      if (!key) {
        uni.showToast({ title: this.$t('admin.pasteKeyFirst'), icon: 'none' })
        return
      }
      // 与登录弹层同一道协议同意
      if (!this.keyAgreementChecked) {
        uni.showToast({ title: this.$t('onboarding.unlock.agreementRequired'), icon: 'none' })
        return
      }
      this.accountBusy = true
      try {
        await recordAccountConsents()
        const res = await connectAccount(key)
        this.accountKeyInput = ''
        this.keyPasteOpen = false
        uni.showToast({ title: this.$t('admin.accountConnectedToast'), icon: 'none' })
        // 换了一个账户：与登录弹层同一句一次性说明（后端 previousAccountDiffers）
        if (res && res.previousAccountDiffers) {
          uni.showModal({
            title: this.$t('account.loginDialog.switchedTitle'),
            content: this.$t('account.loginDialog.switchedBody'),
            showCancel: false,
            confirmText: this.$t('account.loginDialog.gotIt'),
          })
        }
        // 刷新走统一广播：本页的 onAccountChanged、广场按钮、权益缓存都在里面
        broadcastAccountChanged({ connected: true, ...(res || {}) })
      } catch (e) {
        uni.showToast({ title: errorText(e, this.$t('admin.connectFailed')), icon: 'none' })
      } finally {
        this.accountBusy = false
      }
    },
    /**
     * 「退出登录」（dev-board#205 统一入口）：统一走 signOut() 唯一编排。
     * 登录后置之后（dev-board#1046）signOut 不再回启动页、停在原地，刷新由它发的
     * awd:account-changed 广播驱动（本页 onAccountChanged + 广场按钮 + 权益），这里不重复。
     */
    async onSignOut() {
      await signOut()
    },
    // 费用口径标注（Spec §3：本地估算与平台结算两套数字必须分得开）
    usageSourceLabel(row) {
      const src = row && row.costSource
      if (src === 'platform') {
        if (row.state === 'charged') {
          return this.$t(row.paidBy === 'subscription' ? 'admin.usagePaidSubscription'
            : row.paidBy === 'bqt' ? 'admin.usagePaidBqt' : 'admin.usagePlatform')
        }
        return row.state === 'estimate' ? this.$t('admin.usagePlatformEstimate') : ''
      }
      if (src === 'estimate') return this.$t('admin.usageEstimate')
      return ''
    },
    // 一行是一轮对话（dev-board#2632）。状态由后端按时间算：刚结束还没有数的写「待结算」，过后写「暂无金额」，
    // 绝不能拿 $0.00 顶替，那会让用户以为这次调用不花钱
    usageCostText(row) {
      const cost = usageCost(row)
      if (!cost) {
        if (!row || row.costSource !== 'platform') return '—'
        return this.$t(row.state === 'settling' ? 'admin.pendingSettlement' : 'admin.usageNoAmount')
      }
      return isolateAmount(cost.amount)
    },
    // 金额之外要说清的两件事：不是钱包付的部分，以及没算进来的演示文稿生成
    usageNotes(row) {
      const label = this.usageSourceLabel(row)
      const notes = label ? [label] : []
      if (row && row.costSource === 'platform') {
        const other = usageOtherAmount(row)
        if (other) notes.push(this.$t('admin.usagePlusOther', { amount: isolateAmount(other) }))
        if (row.partial) notes.push(this.$t('admin.usageNoPresentation'))
      }
      return notes.map(note => ' · ' + note).join('')
    },
    usageCostExact(row) {
      const cost = usageCost(row)
      return (cost && cost.exactAmount) || ''
    },
    // 后端 LocalDateTime 序列化成 "2026-08-05T12:34:56"，只取到分钟。
    // 刻意不过 Date 解析：无时区后缀的串在不同实现下会被当本地/UTC，反而错位。
    formatUsageTime(ts) {
      if (!ts) return ''
      return String(ts).replace('T', ' ').slice(0, 16)
    },
    // ---------- 花费闸门（原「平台服务」分区） ----------
    // 阈值以元 / 美元编辑、以分存库。空串按 0（不启用）处理；
    // 负数与非数字交给后端拒绝，不在这里静默改成 0——那等于替用户做决定。
    amountToCents(input) {
      const raw = String(input === undefined || input === null ? '' : input).trim()
      if (!raw) return 0
      const value = Number(raw)
      if (!Number.isFinite(value)) return -1
      return Math.round(value * 100)
    },
    async onSaveBudget() {
      if (this.budgetBusy) return
      const lowBalanceCents = this.amountToCents(this.budgetForm.lowBalance)
      if (lowBalanceCents < 0) {
        uni.showToast({ title: this.$t('platform.budgetInvalid'), icon: 'none' })
        return
      }
      this.budgetBusy = true
      try {
        // 「单次任务花费上限」2026-08-21 撤出界面：后端从没有执行点，文案却承诺「花到这个数会问一句」。
        // 端点仍收两个字段，这里恒传 0（= 不启用）保持兼容。
        await savePlatformBudget(0, lowBalanceCents)
        uni.showToast({ title: this.$t('platform.budgetSaved'), icon: 'none' })
      } catch (e) {
        uni.showToast({ title: errorText(e, this.$t('platform.budgetSaveFailed')), icon: 'none' })
      } finally {
        this.budgetBusy = false
        // 无论成败都重拉：写失败时界面必须回到库里的真相，而不是停在用户以为的值上
        await this.loadPlatformServices()
      }
    },
    async loadPlatformServices() {
      try {
        const s = (await getPlatformServices()) || {}
        this.platformState = {
          budget: {
            lowBalanceCents: Number((s.budget && s.budget.lowBalanceCents) || 0),
          },
        }
        // 输入框跟着库里的值走。旧后端不返回 budget 时这里落成 0 = 不启用，
        // 与后端默认值一致，不会凭空冒出一个用户没设过的阈值。
        this.budgetForm = {
          lowBalance: (this.platformState.budget.lowBalanceCents / 100).toFixed(2),
        }
      } catch (e) {
        console.error('加载花费闸门失败', e)
      }
      // 远端那一半**故意不 await**：官网挂着的时候这一页照样要能打开，
      // 而它恰恰是用户切回自备 Key 的唯一入口。取不到就一直是「—」。
      this.loadPlatformRemote()
    },
    /**
     * 开放状态 / 余额 / 预扣 / 本月用量。慢，且随时可能取不到。
     *
     * 失败时<b>把上一次的值原样留着还是清掉</b>是个真问题：这里选择清掉（回到「不知道」），
     * 与余额闸那条「网络失败不保留上一次的 0」同口径——留着一个过期的余额去驱动
     * 「余额不足」的提醒，比不提醒更糟。
     */
    async loadPlatformRemote() {
      try {
        const r = (await getPlatformServiceRemote()) || {}
        this.platformRemote = {
          pricingAvailable: !!r.pricingAvailable,
          enabled: r.enabled && typeof r.enabled === 'object' ? r.enabled : {},
          // 这几个刻意**不**用 `!!` / `|| 0` 归一化：后端取不到单价表时给的是 null，
          // 而 null 的意思是「不知道」不是「未开放 / 余额为零」。归一化会把一次网络抖动
          // 变成「六项服务全部未开放」，比不显示这个状态更糟。
          balanceCents: typeof r.balanceCents === 'number' ? r.balanceCents : null,
          pendingHoldCents: typeof r.pendingHoldCents === 'number' ? r.pendingHoldCents : null,
          usage: r.usage && typeof r.usage === 'object' ? r.usage : null,
        }
      } catch (e) {
        this.platformRemote = {
          pricingAvailable: false, enabled: {}, balanceCents: null,
          pendingHoldCents: null, usage: null,
        }
      }
    },
    async loadCloudConsent() {
      const seq = this._consentSeq
      try { const status = await cloudConsent(); if (seq === this._consentSeq) this.showCloudConsent(status) } catch (e) { if (seq === this._consentSeq) this.cloudConsentAnswer = null }
    },
    /** 没有要问的、也没有回答过（模型留在内地、国际站）就不显示 */
    showCloudConsent({ state, answer } = {}) {
      this.cloudConsentAnswer = answer || state === 'ask' ? answer || '' : null
    },
    // 登录、换账户后同意状态会变；读得慢时不许盖掉刚做的勾选
    async loadConsent() {
      const seq = this._consentSeq
      this.loadCloudConsent()
      try {
        const res = await getCrossBorderConsent()
        const now = (res && (res.data || res)) || {}
        // 有留在内地的模型时，撤回只影响可能离开的那些（dev-board#2650）
        this.modelsLabelled = !!now.mainlandModel
        if (seq !== this._consentSeq) return
        this.crossBorderConsentAt = now.consentAt || ''
        this.crossBorderConsentShared = now.shared === true
      } catch (e) { /* 保留上次的状态 */ }
    },
    async loadConfig() {
      const consentSeq = this._consentSeq
      this.loadCloudConsent()
      try {
        const data = await getAdminConfig()
        if (data && data.ai) {
          this.form.ai.activeProvider = data.ai.activeProvider || ''
          // 三个模型键留空是合法值（跟随内置默认 / 继承辅助模型），不要在这里塞默认模型 id
          this.form.ai.defaultModel = data.ai.defaultModel || ''
          this.form.ai.auxModel = data.ai.auxModel || ''
          this.form.ai.subagentModel = data.ai.subagentModel || ''
          this.storedModels = {
            defaultModel: this.form.ai.defaultModel,
            auxModel: this.form.ai.auxModel,
            subagentModel: this.form.ai.subagentModel,
          }
          this.form.ai.networkRegion = data.ai.networkRegion || 'auto'
          if (consentSeq === this._consentSeq) this.crossBorderConsentAt = data.ai.crossBorderConsentAt || ''
          // 站点表 cross-border-consent: false 的站点不征求跨境同意，同意区与相关闸一并隐藏
          this.crossBorderApplies = data.ai.crossBorderConsentApplies !== false
        }
      } catch (e) {
        console.error('加载后台配置失败', e)
        // 403（非 admin 账号）时把后端原因带给用户：请用 admin 账号登录后配置
        uni.showToast({ title: errorText(e, this.$t('admin.loadConfigFailed')), icon: 'none' })
      }
    },
    async handleSave() {
      // 按钮只绑了 :loading，没绑 :disabled，uni-app 的 loading 态本身不拦 tap；
      // 同文件其它写操作（onSaveBudget/onSwitchSite 等）都在方法体开头挡一道，这里补齐。
      if (this.saving) return false
      this.saving = true
      try {
        // 没动过的模型不带上，后端对缺省字段不写：因地区暂时不显示的模型不能被一次无关的保存换掉（dev-board#2835）
        const { defaultModel, auxModel, subagentModel, ...ai } = this.form.ai
        const models = modelFieldsToSave({ defaultModel, auxModel, subagentModel }, this.storedModels, this.modelCatalog)
        const picked = { defaultModel, auxModel, subagentModel }
        await saveAdminConfig({ ...this.form, ai: { ...ai, ...models } })
        // 请求在飞时又改了选择的，不拿这次写入的值盖回去；它与已存的不同，下次保存照常写入
        for (const field of Object.keys(models)) if (this.form.ai[field] === picked[field]) this.form.ai[field] = models[field]
        Object.assign(this.storedModels, models)
        uni.$emit?.('awd:ai-config-changed')
        uni.showToast({ title: this.$t('admin.saveSuccess'), icon: 'success' })
        // 区域一改，可用模型清单跟着变；默认模型也可能因此落到清单外，
        // 保存后重新拉一次目录，让页面上显示的就是新口径
        this.loadModelCatalog()
        return true
      } catch (e) {
        console.error('保存后台配置失败', e)
        uni.showToast({
          title: errorText(e, this.$t('admin.saveFailed')),
          icon: 'none',
        })
        return false
      } finally {
        this.saving = false
      }
    },
  },
}
</script>

<style lang="scss" scoped>
@import '@/components/settings/settings.scss';

/* Colour system */
$brand-mint: var(--awd-mint);

$brand-accent: $brand-mint;

.page-admin {
  --awd-font-size-avatar: 14px;
  --awd-font-size-kpi: 22px;
  --awd-font-size-balance: 28px;
  min-height: 100vh;
  /* Palette background */
  background: linear-gradient(135deg, var(--awd-bg) 0%, var(--awd-halo-page) 100%);
  display: flex;
  flex-direction: column;
  padding: 40px 24px;
  box-sizing: border-box;
}

/* 嵌在工作台中栏的标签里：铺满标签内容区并自己滚动。
   100vh 在这里是错的——标签内容区已经在 workbench 的高度约束之内，
   写 min-height:100vh 会让整块比容器高，把滚动条推给外层。 */
.page-admin.is-embedded {
  min-height: 0;
  height: 100%;
  overflow-y: auto;
  padding: 20px 16px;
}

.mcp-settings .admin-container { flex-wrap: wrap; }
.mcp-settings .admin-main { flex-basis: 320px; }

.admin-container {
  max-width: 1200px;
  margin: 0 auto;
  width: 100%;
  display: flex;
  flex-direction: row;
  align-items: flex-start;
  gap: 24px;
}

.admin-sidebar {
  width: 260px;
  flex-shrink: 0;
  display: flex;
  flex-direction: column;
}

/* 紧凑用户行（dev-board#892），取代原来单独一张大居中头像卡——头像 36px +
   展示名 13px/600 + 角色小胶囊，坐在导航卡顶部，对齐插件广场侧栏的密度。 */
.nav-back {
    padding: 8px 14px;
    font-size: var(--awd-font-size-body);
    color: var(--awd-text-2);
    cursor: pointer;

    &:hover { color: var(--awd-accent-text); background: var(--awd-surface-2); }
}

.sidebar-user-row {
    display: flex;
    align-items: center;
    gap: 10px;
    padding: 12px 14px;
    margin-bottom: 8px;
    border-bottom: 1px solid var(--awd-border);
    cursor: pointer;

    &:hover {
        background: var(--awd-surface-2);
    }
}

.user-avatar-wrapper {
    width: 36px;
    height: 36px;
    flex-shrink: 0;
    border-radius: 50%;
    overflow: hidden;
    background-color: var(--awd-bg);
    cursor: pointer;
}

.user-avatar {
    width: 100%;
    height: 100%;
}

.user-avatar-placeholder {
    width: 100%;
    height: 100%;
    background: var(--awd-accent);
    color: var(--awd-text-on-accent);
    display: flex;
    align-items: center;
    justify-content: center;
}

.avatar-text {
    font-size: var(--awd-font-size-avatar);
    color: var(--awd-text-on-accent);
    font-weight: 500;
}

.sidebar-user-info {
    flex: 1;
    min-width: 0;
    display: flex;
    flex-direction: column;
    gap: 3px;
}

.user-name {
    font-size: var(--awd-font-size-body);
    font-weight: 600;
    color: var(--awd-text);
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
}

/* 关于（AGPL §0 告示）。次级文字色 + 小字：不抢眼，但常在、不可关闭、可选中可点。
   外壳保持浅色，颜色一律走既有令牌，不自带任何深色 chrome。 */
.legal-notice {
  margin-top: 12px;
  padding: 10px 12px;
  border-radius: var(--awd-radius-dialog);
  border: 1px solid var(--awd-border);
  background: var(--awd-surface);
  display: flex;
  flex-direction: column;
  gap: 5px;
}

.legal-line {
  font-size: var(--awd-panel-fs-meta);
  line-height: 1.6;
  color: var(--awd-text-3);
  /* 英文按词换行（break-all 会把 Affero、WorkDeck 拆成两半）；只有长 URL 这类无空格串才在任意处断开 */
  overflow-wrap: anywhere;
}

.legal-strong {
  color: var(--awd-text-2);
}

.legal-links {
  display: block;
}

.legal-link {
  color: var(--awd-accent-text);
  text-decoration: underline;
  cursor: pointer;
}

.nav-card {
  background: var(--awd-surface);
  border-radius: var(--awd-radius-dialog);
  border: 1px solid var(--awd-border);
  overflow: hidden;
  padding: 4px 0 8px;
  display: flex;
  flex-direction: column;
}

/* 分组（个人 / 系统）。组标题只是排版，别把它做成可点的东西 */
.nav-group + .nav-group {
    margin-top: 10px;
}

.nav-group-title {
    display: block;
    padding: 8px 14px 4px;
    font-size: var(--awd-panel-fs-sec);
    font-weight: 700;
    color: var(--awd-text-3);
    letter-spacing: 0.04em;
}

.nav-list {
    padding: 0 6px;
    display: flex;
    flex-direction: column;
}

.nav-item {
  height: 28px;
  padding: 0 10px 0 12px;
  border-left: 2px solid transparent;
  border-radius: var(--awd-radius-sm);
  transition: background-color 0.15s ease;
  cursor: pointer;
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.nav-item:hover {
    background-color: var(--awd-surface-2);
}

.nav-item.active {
  background: var(--awd-accent-soft);
  border-left-color: var(--awd-accent);
}

.nav-text {
  font-size: var(--awd-font-size-body);
  color: var(--awd-text-2);
  font-weight: 500;
}

.nav-item.active .nav-text {
  color: var(--awd-accent-text);
  font-weight: 600;
}

.admin-main {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
}

.config-scroll {
  height: calc(100vh - 140px);
}

.provider-card {
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-md);
  padding: 12px;
  margin-bottom: 10px;
  background-color: var(--awd-bg);
}

.provider-header {
  margin-bottom: 10px;
}

.provider-name {
  font-size: var(--awd-font-size-body);
  font-weight: 600;
  color: var(--awd-text);
}

.form-input {
  flex: 1;
  height: 30px;
  padding: 0 10px;
  border-radius: var(--awd-radius-md);
  border: 1px solid var(--awd-border);
  font-size: var(--awd-panel-fs);
  background-color: var(--awd-surface);
  transition: border-color 0.2s;
  
  &:focus {
      border-color: var(--awd-accent);
      outline: none;
  }
}

/* 字段旁的说明行：模型/区域这几项的取舍必须写清楚，否则用户只能靠猜 */
.field-note {
  display: block;
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);
  line-height: 1.7;
  margin: -4px 0 12px;
}

/* 判定方式行下面的状态说明：紧跟在 SettingsRow 的底边线之后，不能沿用
   .field-note 给标题用的负上边距——那是为了贴紧标题，贴在一条分隔线下方
   反而会顶到线上。 */
.region-summary-note {
  margin: 8px 0 0;
}

.field-note-warn {
  color: var(--awd-warning-text);
}

/* 模型下拉：形制在 AwdSelect 里，这里只管它在表单行里占多宽
   （原来那份 .mode-value/.mode-caret 是给 uni <picker> 的收起态用的，
   换成自绘下拉后没人引用了，一并删掉） */
.mode-picker {
  flex: 1;
  min-width: 0;
}

.provider-radio-group {
  flex: 1;
  display: flex;
  flex-wrap: wrap;
  gap: 12px;
}

.radio-item {
  display: flex;
  align-items: center;
  padding: 6px 16px;
  border-radius: 999px;
  border: 1px solid var(--awd-border);
  background: var(--awd-surface);
  cursor: pointer;
  transition: all 0.2s;
}

.radio-item:hover {
    border-color: var(--awd-border-strong);
}

.radio-item.checked {
  border-color: var(--awd-accent);
  background: var(--awd-accent-soft);
}

.radio-dot {
  width: 14px;
  height: 14px;
  border-radius: 50%;
  border: 4px solid var(--awd-surface);
  box-shadow: 0 0 0 1px var(--awd-border-strong);
  margin-right: 8px;
}

.section-header-inline {
    display: flex;
    flex-direction: row; /* Ensure row layout */
    justify-content: flex-start;
    align-items: center;
    gap: 12px;
    margin-bottom: 8px;
}
.section-title-sm {
    font-size: var(--awd-font-size-body);
    font-weight: 600;
    color: var(--awd-text);
}

.section-divider {
    height: 1px;
    background: var(--awd-surface-3);
    margin: 14px 0;
}

.btn-primary {
    height: 28px;
    font-size: var(--awd-panel-fs);
    font-weight: 500;
    background: var(--awd-accent);
    color: var(--awd-text-on-accent);
    border: none;
    padding: 0 14px;
    border-radius: var(--awd-radius-md);
    line-height: 28px;
     &:after { border: none; }
}

.radio-item.checked .radio-dot {
  background: var(--awd-accent);
  box-shadow: 0 0 0 1px var(--awd-accent);
}

.radio-label {
  font-size: var(--awd-font-size-body);
  color: var(--awd-text);
}

.fixed-footer {
  padding: 12px 0 0;
  display: flex;
  justify-content: flex-end;
}

.btn-save {
  margin: 0;
  min-width: 120px;
  height: 28px;
  line-height: 28px;
  background: var(--awd-accent);
  color: var(--awd-text-on-accent);
  border-radius: var(--awd-radius-md);
  font-size: var(--awd-panel-fs);
  font-weight: 500;
  border: none;
  cursor: pointer;
  transition: background 0.2s;

  &:active {
      background: var(--awd-accent-hover);
  }

  &[loading] {
      opacity: 0.8;
  }
}

.loading,
.empty {
  padding: 40px 0;
  text-align: center;
}

.loading-text,
.empty-text {
  font-size: var(--awd-font-size-body);
  color: var(--awd-text-2);
}

/* 组件管理（桌面端）。卡片本身的样式在 OptionalComponentCard 里，这里只负责
   把「卸载」按钮贴在卡片下沿——卸载是本页独有的动作，不进共用卡片。 */
.comp-item {
  margin-bottom: 6px;
}

.comp-item .comp-actions {
  margin: 0 0 12px;
  justify-content: flex-end;
}

.comp-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 14px 0;
  border-bottom: 1px solid var(--awd-border-subtle);
}

.comp-main {
  flex: 1;
  min-width: 0;
}

.comp-name {
  display: block;
  font-size: var(--awd-font-size-body);
  font-weight: 600;
}

.comp-sub {
  display: block;
  margin-top: 4px;
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);
}

.comp-error {
  color: var(--awd-danger-text);
}

.comp-progress {
  margin-top: 8px;
  height: 6px;
  border-radius: var(--awd-radius-sm);
  background: var(--awd-surface-3);
  overflow: hidden;
}

.comp-progress-fill {
  height: 100%;
  border-radius: var(--awd-radius-sm);
  background: var(--awd-accent);
  transition: width 0.3s ease;
}

.comp-actions {
  display: flex;
  gap: 8px;
  margin-left: 16px;
}

/* uni-button 自带 margin-left/right: auto 且是块级：在块容器里会撑满整行，
   在 flex 行里会被挤到中间。清掉，让按钮按内容宽、跟随容器对齐。 */
.comp-btn {
  display: inline-block;
  margin: 0;
  height: 28px;
  line-height: 26px;
  font-size: var(--awd-panel-fs);
  padding: 0 12px;
  border-radius: var(--awd-radius-md);
  border: 1px solid var(--awd-border);
  background: var(--awd-surface);
  color: var(--awd-text);
}

.comp-btn.primary {
  border-color: var(--awd-accent);
  background: var(--awd-accent);
  color: var(--awd-text-on-accent);
}

.comp-btn.danger {
  border: none;
  background: transparent;
  color: var(--awd-danger-text);
}

/* 候选只有一个时不给个假装能选的下拉，直接摆当前实现名（dev-board#497） */
.comp-readonly {
  font-size: var(--awd-panel-fs);
  line-height: 1;
  padding: 8px 14px;
  color: var(--awd-text-2);
}

/* 能力升级（dev-board#497）。按钮/行/开关全部复用上面 components 分区那套类，
   这里只补输入表单与提示行；配色一律走令牌，外壳保持浅色 */
.cap-form {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.cap-input {
  flex: 1 1 220px;
  min-width: 180px;
  height: 32px;
  padding: 0 10px;
  font-size: var(--awd-font-size-body);
  color: var(--awd-text);
  background: var(--awd-bg);
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-md);
}

.cap-hint {
  display: block;
  margin-top: 10px;
  font-size: var(--awd-panel-fs);
  line-height: 1.6;
  color: var(--awd-text-2);
}

.comp-btn[disabled] {
  opacity: 0.5;
}

.btn-primary:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

/* 当前站点 */
.site-name {
  flex: 1;
  font-size: var(--awd-font-size-body);
  font-weight: 600;
  color: var(--awd-text);
}

/* 账户与用量 */
.account-intro {
  display: block;
  margin-bottom: 14px;
  font-size: var(--awd-font-size-body);
  line-height: 21px;
  color: var(--awd-text-2);
}

.account-link-row {
  display: flex;
  margin-bottom: 16px;
}

.account-connect-actions {
  display: flex;
  justify-content: flex-end;
  margin-top: 8px;
}

/* 登录后置（dev-board#1046）：「登录」是主动作，靠左放在说明下面；粘 Key 折成一行文字链接 */
.account-connect-actions.is-start {
  justify-content: flex-start;
  margin-top: 0;
}

/* uni-button 自带 margin-left/right: auto，放在 flex 容器里会被挤到中间；清掉才真正靠左 */
.account-login-btn {
  margin-left: 0;
  margin-right: 0;
}

.account-advanced-toggle {
  display: inline-block;
  margin-top: 14px;
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);
  cursor: pointer;

  &:hover {
    color: var(--awd-accent-text);
  }
}

.account-consent {
  display: flex;
  flex-direction: column;
  gap: 8px;
  margin-top: 4px;
}

.account-consent-row {
  display: flex;
  align-items: flex-start;
  gap: 9px;
  cursor: pointer;
}

.account-consent-mark {
  flex-shrink: 0;
  width: 15px;
  height: 15px;
  margin-top: 2px;
  box-sizing: border-box;
  border: 1.5px solid var(--awd-border-strong);
  border-radius: var(--awd-radius-sm);
  background: var(--awd-surface);

  &.checked {
    border-color: var(--awd-accent);
    background: var(--awd-accent) url("data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 16 16'%3E%3Cpath fill='none' stroke='%23fff' stroke-width='2.2' stroke-linecap='round' stroke-linejoin='round' d='M3.5 8.5l3 3 6-7'/%3E%3C/svg%3E") center / 11px no-repeat;
  }
}

.account-consent-text {
  font-size: var(--awd-panel-fs);
  line-height: 1.55;
  color: var(--awd-text-2);
}

/* ---------- 账户卡（dev-board#200）：身份一行 + 动作按齐 ---------- */
.account-row {
  display: flex;
  align-items: center;
  gap: 12px;
}

.account-avatar {
  width: 40px;
  height: 40px;
  border-radius: 50%;
  background: var(--awd-accent);
  color: var(--awd-text-on-accent);
  display: flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
}

.account-avatar-text {
  font-size: var(--awd-font-size-title);
  font-weight: 600;
  color: var(--awd-text-on-accent);
}

.account-identity {
  flex: 1;
  display: flex;
  flex-direction: column;
  gap: 4px;
  min-width: 0;
}

.account-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}

.account-sub {
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);
}

/* 姓名引导条：与「不可达提示」同一档的弱强调，不抢账户卡主体 */
.account-name-nudge {
  margin-bottom: 12px;
  padding: 8px 12px;
  border: 1px solid var(--awd-accent-soft);
  border-radius: var(--awd-radius-md);
  background: var(--awd-accent-wash);
  cursor: pointer;
}

.account-name-nudge-text {
  font-size: var(--awd-panel-fs);
  line-height: 18px;
  color: var(--awd-text);
}

.account-team-row {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-top: 8px;
  padding-top: 8px;
  border-top: 1px solid var(--awd-border-subtle);
}

.account-team-text {
  flex: 1;
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);
}

/* 只靠强调色的一小段文字看不出能点（走查 C 第 10 条）：加下划线，
   offset 2px 免得压住中文字的下缘。 */
.account-team-link {
  font-size: var(--awd-panel-fs);
  color: var(--awd-accent-text);
  text-decoration: underline;
  text-underline-offset: 2px;
  cursor: pointer;
}

.account-hint {
  display: block;
  margin-top: 10px;
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);
}

/* ---------- 会员钱包卡（dev-board#183） ---------- */
.wallet-main {
  display: flex;
  flex-wrap: wrap;
  gap: 20px;
  align-items: stretch;
}

.wallet-left {
  flex: 0 0 auto;
  min-width: 160px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.wallet-balance-label {
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);
}

.wallet-balance-value {
  font-size: var(--awd-font-size-balance);
  font-weight: 700;
  color: var(--awd-accent-text);
  font-family: system-ui, var(--awd-font-sans);
  font-variant-numeric: tabular-nums;
}

.wallet-circle-badge {
  margin-top: var(--awd-space-3);
  padding: 10px 12px;
  border-radius: var(--awd-radius-md);
  background: var(--awd-accent-soft);
}

.wallet-circle-badge-text {
  font-size: var(--awd-font-size-body);
  font-weight: 600;
  color: var(--awd-accent-text);
}

.wallet-qingtian-card {
  margin-top: var(--awd-space-3);
  padding: 10px 12px;
  border-radius: var(--awd-radius-md);
  background: var(--awd-warning-soft);
  display: flex;
  flex-direction: column;
  gap: var(--awd-space-1);
}

.wallet-qingtian-title {
  font-size: var(--awd-font-size-body);
  font-weight: 600;
  color: var(--awd-warning-text);
}

.wallet-qingtian-balance {
  font-size: var(--awd-font-size-body);
  font-family: system-ui, var(--awd-font-sans);
  font-variant-numeric: tabular-nums;
}

.wallet-qingtian-ratio {
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);
}

.wallet-redeem-box {
  margin-top: 14px;
  padding-top: var(--awd-space-3);
  border-top: 1px solid var(--awd-border-subtle);
}

.wallet-redeem-label {
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);
  display: block;
  margin-bottom: 6px;
}

.perm-status-actions {
  align-items: center;
  gap: 10px;
}

.perm-status-text {
  font-size: var(--awd-panel-fs);
  font-weight: 600;
  color: var(--awd-warning-text);

  &.is-granted {
    color: var(--awd-accent-text);
  }
}

.bqt-member-card {
  margin-top: 12px; padding: 10px 12px; border-radius: var(--awd-radius-md);
  background: var(--awd-gold-soft);
  display: flex; flex-direction: column; gap: 4px;
}
.bqt-member-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.bqt-member-title { font-size: var(--awd-font-size-body); font-weight: 600; color: var(--awd-gold-text); }
.bqt-member-status { font-size: var(--awd-panel-fs-meta); color: var(--awd-accent-text); }
.bqt-member-status.is-expired { color: var(--awd-danger-text); }
.bqt-member-warn { font-size: var(--awd-panel-fs-meta); color: var(--awd-danger-text); }
.wallet-recharge-btn {
  margin-top: 4px;
  align-self: flex-start;
}

.wallet-right {
  flex: 1 1 220px;
  min-width: 200px;
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 12px 14px;
  border: 1px solid var(--awd-border-subtle);
  border-radius: var(--awd-radius-md);
  background: var(--awd-bg);
}

.wallet-tier-row {
  display: flex;
  align-items: center;
  gap: 10px;
}

.wallet-tier-badge {
  font-size: var(--awd-panel-fs);
  font-weight: 600;
  color: var(--awd-text-on-accent);
  background: var(--awd-accent);
  border-radius: var(--awd-radius-sm);
  padding: 2px 8px;
}

.wallet-growth {
  font-size: var(--awd-panel-fs);
  color: var(--awd-text);
}

.wallet-progress-bar {
  height: 6px;
  border-radius: var(--awd-radius-sm);
  background: var(--awd-surface-3);
  overflow: hidden;
}

.wallet-progress-fill {
  height: 100%;
  border-radius: var(--awd-radius-sm);
  background: var(--awd-accent);
}

.wallet-progress-text {
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);
}

.wallet-bonus {
  font-size: var(--awd-panel-fs);
  color: var(--awd-text);
}

.wallet-rules {
  margin-top: 14px;
  border-top: 1px solid var(--awd-border);
  padding-top: 10px;
}

.wallet-rules-head {
  display: flex;
  align-items: center;
  gap: 14px;
}

.wallet-rules-toggle {
  font-size: var(--awd-panel-fs);
  font-weight: 500;
  color: var(--awd-accent-text);
  cursor: pointer;
}

.wallet-rules-link {
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);
  cursor: pointer;
  text-decoration: underline;
}

.wallet-tier-table {
  margin-top: 10px;
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-md);
  overflow: hidden;
}

.wallet-tier-tr {
  display: flex;
  border-bottom: 1px solid var(--awd-border);

  &:last-child {
    border-bottom: none;
  }

  &.is-current {
    background: var(--awd-accent-soft);
  }
}

.wallet-tier-th {
  background: var(--awd-bg);

  .wallet-tier-td {
    font-weight: 600;
    color: var(--awd-text);
  }
}

.wallet-tier-td {
  flex: 1;
  padding: 6px 10px;
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);
  font-family: system-ui, var(--awd-font-sans);
  font-variant-numeric: tabular-nums;

  &:not(:first-child) {
    text-align: right;
  }
}

.account-note {
  display: block;
  margin-top: 14px;
  font-size: var(--awd-panel-fs);
  line-height: 18px;
  color: var(--awd-text-2);
}

.account-refresh-row {
  display: flex;
  justify-content: flex-end;
  margin-top: 10px;
}

/* 存储位置：路径要能整段看清，故等宽字体 + 允许换行；「更改位置」紧跟当前路径同行或折行（dev-board#3060） */
.storage-location-control {
  width: 100%;
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 8px 12px;
}

.storage-location-actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}

.storage-location-note {
  display: block;
  margin-top: 8px;
}

.storage-path {
  flex: 1 1 220px;
  min-width: 0;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: var(--awd-panel-fs);
  line-height: 18px;
  color: var(--awd-text);
  word-break: break-all;
  direction: ltr;
  unicode-bidi: isolate;
}

.storage-load-error {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 4px 0;
}

.storage-warn {
  display: block;
  margin-top: 10px;
  padding: 6px 10px;
  border-radius: var(--awd-radius-sm);
  background: var(--awd-bg);
  border: 1px solid var(--awd-warning);
  font-size: var(--awd-panel-fs);
  line-height: 18px;
  color: var(--awd-warning-text);
}

.storage-emph {
  font-weight: 600;
  color: var(--awd-text);
}

.usage-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 12px 0;
  border-bottom: 1px solid var(--awd-border-subtle);
}

.usage-main {
  display: flex;
  flex-direction: column;
  gap: 4px;
  min-width: 0;
}

.usage-model {
  font-size: var(--awd-font-size-body);
  font-weight: 500;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.usage-time {
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);
}

.usage-numbers {
  display: flex;
  align-items: baseline;
  gap: 14px;
  margin-left: 16px;
  flex-shrink: 0;
}

.usage-tokens {
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);
  font-family: system-ui, var(--awd-font-sans);
  font-variant-numeric: tabular-nums;
  text-align: right;
}

.usage-cost {
  font-size: var(--awd-font-size-body);
  font-weight: 600;
  font-family: system-ui, var(--awd-font-sans);
  font-variant-numeric: tabular-nums;
  text-align: right;
}

/* 平台服务（P5 配置面收敛） */
.catalog-signin {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  align-items: baseline;
}
.platform-link {
  align-self: flex-start;
  font-size: var(--awd-panel-fs);
  color: var(--awd-accent-text);
  cursor: pointer;

  &:hover {
    text-decoration: underline;
  }
}

.platform-row-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
}

.platform-row-info {
  display: flex;
  flex-direction: column;
  gap: 4px;
  min-width: 0;
}

.platform-row-desc {
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);
  line-height: 1.5;
}

/* 本月消耗：一句附注而不是一个数字块——它是参考值，不该抢档位的位置 */
.platform-usage {
  font-size: var(--awd-panel-fs-sec);
  color: var(--awd-text-2);
  white-space: nowrap;
  font-family: system-ui, var(--awd-font-sans);
  font-variant-numeric: tabular-nums;
}

.platform-budget-actions {
  margin-top: 14px;
  display: flex;
  justify-content: flex-end;
}

/* 数据统计 */
.telemetry-switch-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
}

.telemetry-switch-info {
  display: flex;
  flex-direction: column;
  gap: 4px;
  min-width: 0;
}

.telemetry-switch-desc {
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);
  line-height: 1.5;
}

.telemetry-privacy-note {
  margin-top: 12px;
  padding: 12px 14px;
  background: var(--awd-accent-soft);
  border-radius: var(--awd-radius-dialog);
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.telemetry-privacy-title {
  font-size: var(--awd-panel-fs);
  font-weight: 600;
  color: var(--awd-accent-text);
}

.telemetry-privacy-line {
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);
  line-height: 1.6;
}

.telemetry-days-row {
  display: flex;
  gap: 8px;
  margin-top: 10px;
}

.telemetry-days-btn {
  font-size: var(--awd-panel-fs);
  padding: 4px 12px;
  border-radius: 999px;
  border: 1px solid var(--awd-border);
  color: var(--awd-text-2);
  cursor: pointer;
}

.telemetry-days-btn.active {
  background: var(--awd-accent);
  border-color: var(--awd-border);
  color: var(--awd-text-on-accent);
}

.telemetry-kpi-row {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(120px, 1fr));
  grid-auto-rows: 1fr;
  gap: 12px;
  margin-bottom: 16px;
}

.telemetry-kpi {
  min-height: 76px;
  padding: 14px 16px;
  background: var(--awd-surface);
  border: 1px solid var(--awd-accent-soft);
  border-radius: var(--awd-radius-dialog);
  display: flex;
  flex-direction: column;
  justify-content: center;
  gap: 4px;
}

.telemetry-kpi-num {
  font-size: var(--awd-font-size-kpi);
  font-weight: 700;
  color: var(--awd-accent-text);
  font-family: system-ui, var(--awd-font-sans);
  font-variant-numeric: tabular-nums;
}

.telemetry-kpi-label {
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);
}

/* 左右两列（本部门/常用工具）等高对齐，避免一栏条目多、一栏条目少时看着一高一矮 */
.telemetry-list-columns {
  display: flex;
  align-items: stretch;
  gap: 20px;
  margin-top: 14px;
}

.telemetry-list-columns .telemetry-list {
  flex: 1;
  min-width: 0;
  margin-top: 0;
}

.telemetry-list {
  margin-top: 14px;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.telemetry-list-title {
  font-size: var(--awd-font-size-body);
  font-weight: 600;
  margin-bottom: 4px;
}

.telemetry-list-row {
  display: flex;
  justify-content: space-between;
  padding: 6px 2px;
  border-bottom: 1px solid var(--awd-border-subtle);
}

.telemetry-list-name {
  font-size: var(--awd-font-size-body);
}

.telemetry-list-count {
  font-size: var(--awd-font-size-body);
  font-weight: 600;
  color: var(--awd-accent-text);
}

.telemetry-empty {
  font-size: var(--awd-font-size-body);
  color: var(--awd-text-2);
}

/* ---- 用户反馈 / 优化者 ---- */
.fb-status-row {
  display: flex;
  flex-wrap: wrap;
  gap: 20px;
  margin-bottom: 14px;
}

.fb-status-cell {
  display: flex;
  flex-direction: column;
  gap: 3px;
  min-width: 120px;
}

.fb-status-label {
  font-size: var(--awd-panel-fs-sec);
  color: var(--awd-text-2);
}

.fb-status-value {
  font-size: var(--awd-font-size-body);
  color: var(--awd-text);
}

/* cron 表达式在正文衬线字体下星号会飘起来，读不出「0 0 9 * * *」的结构 */
.fb-status-value.mono {
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: var(--awd-panel-fs);
}

.fb-actions {
  display: flex;
  gap: 10px;
  align-items: center;
}

.fb-btn {
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-md);
  padding: 6px 14px;
  font-size: var(--awd-panel-fs);
  color: var(--awd-text);
  cursor: pointer;
}

.fb-btn.primary {
  background: var(--awd-accent);
  border-color: var(--awd-accent);
  color: var(--awd-text-on-accent);
}

.fb-btn.disabled {
  opacity: 0.5;
  cursor: default;
}

.fb-report {
  display: block;
  margin-top: 10px;
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);
}

.fb-item {
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-dialog);
  padding: 10px 12px;
  margin-bottom: 8px;
  cursor: pointer;
}

.fb-item:hover {
  border-color: var(--awd-accent);
}

.fb-item-head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.fb-chip {
  font-size: var(--awd-panel-fs-sec);
  padding: 1px 8px;
  border-radius: 999px;
  background: var(--awd-bg);
  color: var(--awd-text-2);
}

.fb-chip-new { background: var(--awd-warning-soft); color: var(--awd-warning-text); }
.fb-chip-pr_opened { background: var(--awd-accent-soft); color: var(--awd-accent-text); }
.fb-chip-emailed { background: var(--awd-info-soft); color: var(--awd-info-text); }
.fb-chip-failed { background: var(--awd-danger-soft); color: var(--awd-danger-text); }

.fb-item-title {
  font-size: var(--awd-font-size-body);
  font-weight: 600;
  color: var(--awd-text);
}

.fb-item-meta {
  font-size: var(--awd-panel-fs-sec);
  color: var(--awd-text-2);
  margin-left: auto;
}

.fb-item-text {
  display: block;
  margin-top: 6px;
  font-size: var(--awd-font-size-body);
  line-height: 1.6;
  color: var(--awd-text);
}

.fb-item-sub {
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
  margin-top: 6px;
}

.fb-item-tag {
  font-size: var(--awd-panel-fs-sec);
  color: var(--awd-text-2);
  background: var(--awd-bg);
  border-radius: var(--awd-radius-sm);
  padding: 1px 7px;
}

.fb-item-tag.link {
  color: var(--awd-accent-text);
  cursor: pointer;
  text-decoration: underline;
}

.fb-detail {
  margin-top: 10px;
  padding-top: 10px;
  border-top: 1px dashed var(--awd-border);
}

.fb-atts {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
  align-items: center;
  margin-bottom: 8px;
}

.fb-att-img {
  width: 132px;
  height: 88px;
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-md);
  background: var(--awd-bg);
}

.fb-detail-line {
  display: block;
  font-size: var(--awd-panel-fs);
  line-height: 1.7;
  color: var(--awd-text);
}

.fb-detail-line.err {
  color: var(--awd-danger-text);
}

.fb-detail-label {
  display: block;
  margin-top: 8px;
  font-size: var(--awd-panel-fs-sec);
  color: var(--awd-text-2);
}

.fb-detail-pre {
  display: block;
  margin-top: 4px;
  padding: 8px;
  background: var(--awd-bg);
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-md);
  font-size: var(--awd-panel-fs-sec);
  line-height: 1.6;
  color: var(--awd-text-2);
  white-space: pre-wrap;
  word-break: normal; overflow-wrap: anywhere;
  max-height: 260px;
  overflow: auto;
}

/* 跨境单独同意（个保法第三十九条）。刻意做得可读而不刺眼：
   它不该吓退用户，但必须在做决定时看得见、看得懂。 */
.consent-row {
  margin-top: var(--awd-space-3);
}
.consent-box {
  border: 1px solid var(--awd-border);
  border-left: 4px solid var(--awd-accent);
  border-radius: var(--awd-radius-sm);
  padding: var(--awd-space-3) var(--awd-space-4);
  background: var(--awd-surface);
}
.consent-title {
  display: block;
  font-size: var(--awd-font-size-body);
  font-weight: 600;
  color: var(--awd-text);
  margin-bottom: var(--awd-space-2);
}
.consent-body {
  display: block;
  font-size: var(--awd-panel-fs);
  line-height: 1.7;
  color: var(--awd-text-2);
}
.consent-em {
  color: var(--awd-text);
  font-weight: 600;
}
.consent-check {
  display: flex;
  align-items: flex-start;
  gap: var(--awd-space-2);
  margin-top: var(--awd-space-3);
  cursor: pointer;
}
.consent-check.is-locked {
  opacity: 0.5;
  cursor: not-allowed;
}
.consent-box-mark {
  width: 14px;
  height: 14px;
  flex-shrink: 0;
  margin-top: 2px;
  border: 1px solid var(--awd-border-strong);
  border-radius: var(--awd-radius-sm);
  background: var(--awd-surface);
  transition: all 0.15s;
}
.consent-box-mark.checked {
  background: var(--awd-accent);
  border-color: var(--awd-accent);
}
.consent-check-label {
  font-size: var(--awd-panel-fs);
  line-height: 1.6;
  color: var(--awd-text);
}
.consent-meta {
  display: block;
  margin-top: var(--awd-space-2);
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-text-2);
}
.consent-link {
  display: inline-block;
  margin-top: var(--awd-space-2);
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-accent-text);
  text-decoration: underline;
}
.admin-builtin-workflow-wrap {
  border: 1px solid var(--awd-border-subtle);
  border-radius: var(--awd-radius-lg);
  overflow: hidden;
  min-height: 560px;
  height: 620px;
  display: flex;
  flex-direction: column;
}

.narrow-back-bar {
  display: none;
}

@media (max-width: 768px) {
  .page-admin {
    padding: var(--awd-space-4) var(--awd-space-3);
  }

  .page-admin.is-embedded {
    padding: var(--awd-space-3);
  }

  .admin-container {
    flex-direction: column;
    gap: 0;
  }

  .admin-sidebar {
    width: 100%;
  }

  .admin-main {
    display: none;
    width: 100%;
    min-width: 0;
    flex-basis: auto;
  }

  .page-admin.narrow-show-content .admin-sidebar {
    display: none;
  }

  .page-admin.narrow-show-content .admin-main {
    display: block;
  }

  .narrow-back-bar {
    display: flex;
    position: sticky;
    top: 0;
    z-index: 10;
    background: var(--awd-bg);
    align-items: center;
    gap: var(--awd-space-2);
    padding: var(--awd-space-2) 0 var(--awd-space-3);
    margin-bottom: var(--awd-space-3);
    border-bottom: 1px solid var(--awd-border);
    cursor: pointer;
  }

  .narrow-back-btn {
    font-size: var(--awd-font-size-body);
    font-weight: 500;
    color: var(--awd-accent-text);
    white-space: nowrap;
    flex-shrink: 0;
  }

  .narrow-back-title {
    font-size: var(--awd-font-size-body);
    font-weight: 600;
    color: var(--awd-text);
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
}

</style>
