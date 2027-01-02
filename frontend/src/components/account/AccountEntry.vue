<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!--
  顶栏右上角账户入口（「活动记录」右侧；dev-board#1062 从 rail 底部改回顶栏，
  2026-09-29 13:22 维护者：「改回右上角」。#1047 那一版曾把它放在 rail 底部，对应 VS Code 的 Accounts）。

  两态：
    - 未登录（未连接账户）：「登录」按钮。点击 emit('login')，宿主就地
      `await requireAccount({ reason: 'account' })` 弹登录层（dev-board#1046），不离开工作台。
    - 已登录：头像 .avatar-btn，点击展开头像下拉——「消息中心」「账户与用量」、宽限 / 试用提示、
      「我的日程」「设置」「退出登录」。下拉里不摆余额数字与试用剩余天数（问题 113：录屏、
      投屏时会把账户余额露给旁人），要看就点「账户与用量」；余额不足只在头像上留一个小点。动作只 emit，路由与落盘由宿主做
      （宿主那三个处理器是 check:nav 盯着的 onAvatarMenuSchedule / onAvatarMenuSettings / onAvatarMenuSignOut）。

  设置入口只在这份下拉里（外加应用菜单 ⌘,），rail 上没有齿轮。
  消息未读数在头像角标提示；来源不完整时保留提示，余额提醒另用小点。未连接统一账户时
  登录按钮旁保留消息入口，受邀客户连接不依赖统一账户登录。
  有无项目两态都渲染、不按 isClientView 收——客户也有自己的账号安全与工作记录。
  顶栏整条是窗口拖拽区：本组件的按钮与下拉都在 App.vue 的 no-drag 名单里（.header-account / .account-entry-btn /
  .avatar-menu），全屏 mask .account-entry-mask 在「全屏浮层」那份名单里。

  **登录 / 退出后即时翻转**：本组件订阅 awd:account-changed（登录弹层成功与 utils/signOut.js 共用的广播），
  收到带 connected 的负载就先按它显示（signedIn），不等宿主重拉授权状态那一趟往返；宿主的 loggedIn
  prop 跟上之后以 prop 为准（watch 里清掉本地覆盖）。余额 / 宽限提示仍由宿主订同一事件后重拉。
-->
<template>
  <view class="header-account" :class="{ 'is-rail': rail }" @keydown.esc.stop="menuOpen = false">
    <!-- Shell-first launch (S2a, QA N17): until the host has read the account status once, show neither 「登录」
         nor someone's avatar; an inert placeholder of the avatar's size keeps the top bar from jumping. -->
    <view v-if="pending" class="account-entry-btn avatar-btn is-pending" aria-busy="true" :title="$t('common.loading')" :aria-label="$t('common.loading')">
      <view class="account-avatar is-pending"></view>
    </view>
    <template v-else>
    <!-- Dedicated top-bar Message Center button (dev-board#2509 Round-2 P1): always visible (signed-in & signed-out),
         separate from the user profile avatar so unread alerts never hide on the profile icon. -->
    <view
      v-if="!clientView && !rail"
      class="account-entry-btn header-messages-btn"
      :class="{ 'signed-out-messages': !signedIn, 'has-unread': showMessageBadge }"
      role="button"
      tabindex="0"
      :title="messageHint || $t('messageCenter.title')"
      :aria-label="messageHint || $t('messageCenter.title')"
      @tap.stop="emitAndClose('messages')"
      @keydown.enter.stop.prevent="emitAndClose('messages')"
      @keydown.space.stop.prevent="emitAndClose('messages')"
    >
      <svg class="account-message-icon" viewBox="0 0 24 24" fill="none" aria-hidden="true">
        <path d="M18 8a6 6 0 1 0-12 0c0 7-3 9-3 9h18s-3-2-3-9" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
        <path d="M13.73 21a2 2 0 0 1-3.46 0" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
      </svg>
      <text v-if="showMessageBadge" class="account-message-badge" :class="{ 'is-partial': messagePartial, 'is-dot': !(messageUnread > 0) }">{{ messageBadgeText }}</text>
    </view>
    <view
      v-if="!signedIn || rail"
      class="account-entry-btn signed-out-settings"
      role="button"
      tabindex="0"
      :title="$t('workbench.settingsTabName')"
      :aria-label="$t('workbench.settingsTabName')"
      @tap.stop="emitAndClose('settings')"
      @keydown.enter.stop.prevent="emitAndClose('settings')"
      @keydown.space.stop.prevent="emitAndClose('settings')"
    >
      <svg v-if="rail" class="account-rail-icon" viewBox="0 0 24 24" fill="none" aria-hidden="true"><path v-for="(d, gi) in ICONS.settings" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" /></svg>
      <text v-else class="account-entry-label">{{ $t('workbench.settingsTabName') }}</text>
    </view>
    <view
      class="account-entry-btn"
      :class="signedIn ? { 'avatar-btn': true, 'is-open': menuOpen } : { 'header-login-btn': true, 'is-signed-out': true, 'is-expired': authExpired }"
      role="button"
      tabindex="0"
      :aria-expanded="signedIn ? menuOpen : undefined"
      :title="signedIn ? (messageHint || $t('workbench.accountMenu')) : $t(authExpired ? 'common.loginExpired' : 'welcome.signInTitle')"
      :aria-label="signedIn ? (messageHint || $t('workbench.accountMenu')) : $t(authExpired ? 'common.loginExpired' : 'welcome.signInTitle')"
      @tap.stop="onTap"
      @keydown.enter.stop.prevent="onTap"
      @keydown.space.stop.prevent="onTap"
    >
      <template v-if="signedIn">
        <view class="account-avatar">
          <image v-if="avatarUrl" :src="avatarUrl" class="account-avatar-img" />
          <AvatarInitial v-else :name="displayName" text-class="account-avatar-text" />
        </view>
        <view v-if="attention" class="account-attention-dot"></view>
      </template>
      <template v-else>
        <svg class="account-entry-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
          <path v-for="(d, gi) in ICONS.logIn" :key="gi" :d="d" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" />
        </svg>
        <text v-if="!rail" class="account-entry-label">{{ $t(authExpired ? 'common.loginExpired' : 'welcome.signIn') }}</text>
      </template>
    </view>
    </template>

    <view v-if="menuOpen" class="account-entry-mask" @tap.stop="menuOpen = false"></view>
    <view v-if="menuOpen" class="avatar-menu account-entry-menu awd-float" role="group" :aria-label="$t('workbench.accountMenu')">
      <view class="avatar-menu-user">
        <text class="avatar-menu-name">{{ shownName }}</text>
      </view>
      <view v-if="!clientView" class="avatar-menu-item avatar-menu-messages" role="button" tabindex="0" @tap.stop="emitAndClose('messages')" @keydown.enter.stop.prevent="emitAndClose('messages')" @keydown.space.stop.prevent="emitAndClose('messages')">
        <text>{{ $t('messageCenter.title') }}</text>
        <text v-if="showMessageBadge" class="menu-message-badge" :class="{ 'is-partial': messagePartial }" :title="messageHint" :aria-label="messageHint">{{ messageBadgeText }}</text>
      </view>
      <!-- 「账户与用量」入口：只给入口，不摆余额数字、等级与试用剩余天数（问题 113） -->
      <view v-if="walletVisible" class="avatar-menu-item avatar-menu-account" @tap.stop="emitAndClose('account')">
        <text>{{ $t('workbench.walletMenuLabel') }}</text>
      </view>
      <!-- 宽限 / 试用提示（原顶栏 chip）：「需联网验证 · 剩 N 天」一类，点开说明弹窗 -->
      <view v-if="noticeText" class="avatar-menu-notice" @tap.stop="emitAndClose('grace-info')">
        <text class="avatar-menu-notice-text">{{ noticeText }}</text>
      </view>
      <!-- 客户视角看不到事项（dev-board#1050 #1051 起的口径），「我的日程」不给入口 -->
      <view v-if="!clientView" class="avatar-menu-item" @tap.stop="emitAndClose('schedule')">
        <text>{{ $t('calendar.mySchedule') }}</text>
      </view>
      <view class="avatar-menu-item" @tap.stop="emitAndClose('settings')">
        <text>{{ $t('workbench.settingsTabName') }}</text>
      </view>
      <view class="avatar-menu-item danger" @tap.stop="emitAndClose('sign-out')">
        <text>{{ $t('account.logoutBtn') }}</text>
      </view>
    </view>
  </view>
</template>

<script>
import { ICONS } from '@/config/icons.js'
import AvatarInitial from '@/components/account/AvatarInitial.vue'
import { ACCOUNT_CHANGED_EVENT, isAccountSessionExpired } from '@/utils/requireAccount.js'
import { setGlobalOverlay } from '@/utils/overlayState.js'
import { personalName } from '@/utils/editorAuthor.js'

let accountEntrySequence = 0

export default {
  components: { AvatarInitial },
  name: 'AccountEntry',
  props: {
    loggedIn: { type: Boolean, default: false },
    /** 宿主还没读到过账户状态（壳先行启动、后端未就绪）：显示中性占位，不显示「登录」 */
    pending: { type: Boolean, default: false },
    displayName: { type: String, default: '' },
    avatarUrl: { type: String, default: '' },
    walletVisible: { type: Boolean, default: false },
    walletLow: { type: Boolean, default: false },
    /** 宽限 / 试用提示文案（「需联网验证 · 剩 N 天」「试用版」）；空串不显示 */
    noticeText: { type: String, default: '' },
    /** 宿主的客户视角（isClientView）：客户看不到事项，下拉里不出「我的日程」 */
    clientView: { type: Boolean, default: false },
    /** 放在「事务所」窄图标栏底部：只有图标，菜单往上开；铃铛在图标栏里另有一个 */
    rail: { type: Boolean, default: false },
    messageUnread: { type: Number, default: null },
    messagePartial: { type: Boolean, default: false },
  },
  emits: ['login', 'account', 'grace-info', 'messages', 'schedule', 'settings', 'sign-out'],
  data() {
    return {
      menuOpen: false,
      // awd:account-changed 带来的连接状态；null = 以宿主 prop 为准
      connectedOverride: null,
      authExpired: isAccountSessionExpired(),
    }
  },
  computed: {
    ICONS() {
      return ICONS
    },
    // 邮箱、手机号、免登占位名都不是名字：与设置页同一条规则、同一个兜底（dev-board#2054）
    shownName() {
      return personalName(this.displayName) || this.$t('account.defaultUserName')
    },
    signedIn() {
      if (this.authExpired) return false
      return this.connectedOverride == null ? !!this.loggedIn : this.connectedOverride
    },
    // 头像右上角的小点：余额不足或有宽限 / 试用提醒——原来顶栏那两个 chip 的信号
    attention() {
      return !!(this.walletLow || this.noticeText)
    },
    showMessageBadge() {
      return !this.clientView && (this.messageUnread > 0 || this.messagePartial)
    },
    messageBadgeText() {
      return this.messageUnread > 99 ? '99+' : this.messageUnread > 0 ? String(this.messageUnread) : '·'
    },
    messageHint() {
      if (!this.showMessageBadge) return ''
      const parts = [this.$t('messageCenter.title')]
      if (this.messageUnread > 0) parts.push(this.$t('messageCenter.unreadCount', { count: this.messageUnread }))
      if (this.messagePartial) parts.push(this.$t('messageCenter.sourcesUnavailable'))
      return parts.join(' · ')
    },
  },
  watch: {
    menuOpen: {
      flush: 'sync',
      handler(open) {
        if (this._overlayHolder) setGlobalOverlay(open, this._overlayHolder)
      },
    },
    signedIn(connected) {
      if (!connected) this.menuOpen = false
    },
    // 宿主重拉授权状态后跟上了：以 prop 为准，本地覆盖作废
    loggedIn() {
      this.connectedOverride = null
    },
  },
  created() {
    this._overlayHolder = `account-entry-${++accountEntrySequence}`
    // 页面栈多实例：按引用订阅 / 退订，每个实例只管自己
    this._onAccountChanged = (payload) => this.onAccountChanged(payload)
    try { uni.$on(ACCOUNT_CHANGED_EVENT, this._onAccountChanged) } catch (e) { /* 非 uni 环境 */ }
  },
  beforeUnmount() {
    if (this._overlayHolder) setGlobalOverlay(false, this._overlayHolder)
    try { uni.$off(ACCOUNT_CHANGED_EVENT, this._onAccountChanged) } catch (e) { /* ignore */ }
  },
  methods: {
    onTap() {
      if (!this.signedIn) {
        // 宿主就地弹登录层（requireAccount({ reason: 'account' })），成功后经 awd:account-changed 翻转
        this.$emit('login')
        return
      }
      this.menuOpen = !this.menuOpen
    },
    onAccountChanged(payload) {
      if (typeof payload?.connected === 'boolean') this.authExpired = payload.authExpired === true
      if (payload && typeof payload.connected === 'boolean') this.connectedOverride = payload.connected
      // 退出登录后下拉若还开着，里面的余额与动作都已不成立
      if (!this.signedIn) this.menuOpen = false
    },
    emitAndClose(event) {
      this.menuOpen = false
      this.$emit(event)
    },
  },
}
</script>

<style lang="scss" scoped>
.header-account {
  position: relative; /* 下拉的定位锚 */
  display: flex;
  align-items: center;
  margin-left: 6px;
}

.account-entry-btn {
  position: relative;
  display: flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
}

.account-entry-btn:focus-visible,
.avatar-menu-item:focus-visible {
  outline: 2px solid var(--awd-accent);
  outline-offset: 3px;
}

.header-messages-btn {
  width: 26px;
  height: 26px;
  margin-inline-end: 6px;
  border-radius: var(--awd-radius-sm, 4px);
  color: var(--awd-text-2);
  transition: color 0.15s ease, background-color 0.15s ease;

  &:hover { color: var(--awd-accent-text); background: var(--awd-surface-2); }
  &.has-unread { color: var(--awd-accent-text); }
}

.signed-out-settings {
  height: 22px;
  margin-right: 8px;
  padding: 0 6px;
  border-radius: var(--awd-radius-sm, 4px);
  color: var(--awd-text-2);

  &:hover { color: var(--awd-accent-text); background: var(--awd-surface-2); }
}

.account-message-icon { width: 15px; height: 15px; }

.account-message-badge,
.menu-message-badge {
  min-width: 16px;
  height: 16px;
  padding: 0 4px;
  box-sizing: border-box;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border-radius: 9px;
  background: var(--awd-accent);
  color: var(--awd-text-on-accent);
  font-size: 10px;
  font-weight: 600;
  line-height: 16px;
  font-variant-numeric: tabular-nums;

  &.is-partial { outline: 1px solid var(--awd-warning-text); }
}

.account-message-badge {
  position: absolute;
  top: 0;
  inset-inline-end: 0;
  min-width: 14px;
  height: 14px;
  line-height: 14px;
  font-size: 9px;
  box-shadow: 0 0 0 1.5px var(--awd-surface);
  pointer-events: none;

  &.is-dot {
    top: 4px;
    inset-inline-end: 4px;
    min-width: 6px;
    width: 6px;
    height: 6px;
    padding: 0;
    line-height: 6px;
    font-size: 0;
    color: transparent;
  }
}

.avatar-menu-messages {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  font-weight: 600;
}

/* 已登录：头像。比 .top-bar-btn 大一圈——它是一个人的身份标识，不是又一个开关。 */
.avatar-btn {
  width: 26px;
  height: 26px;
  border-radius: 50%;
}

.avatar-btn.is-pending { cursor: default; }
.account-avatar.is-pending { background: var(--awd-surface-2); opacity: 0.6; }

/* 未登录：「登录」小按钮，与顶栏工具按钮同一套低调配色 */
.header-login-btn {
  height: 22px;
  padding: 0 8px;
  gap: 4px;
  border-radius: 4px;
  border: 1px solid var(--awd-border);
  color: var(--awd-text-2);
  background: transparent;
  transition: all 0.2s;

  &:hover {
    color: var(--awd-accent-text);
    border-color: var(--awd-accent);
    background-color: var(--awd-surface-2);
  }
}

.header-login-btn.is-expired {
  color: var(--awd-warning-text);
  border-color: var(--awd-warning-text);
  background: var(--awd-surface-2);
  .account-entry-label { max-inline-size: 260px; overflow: hidden; text-overflow: ellipsis; }
}

.account-entry-icon {
  width: 13px;
  height: 13px;
}

.account-entry-label {
  font-size: 11px;
  line-height: 14px;
  white-space: nowrap;
}

.account-avatar {
  width: 26px;
  height: 26px;
  border-radius: 50%;
  overflow: hidden;
  display: flex;
  align-items: center;
  justify-content: center;
  background: var(--awd-accent);
  color: var(--awd-text-on-accent);
  border: 2px solid transparent;
  box-sizing: border-box;
  transition: border-color 0.2s;
}

.avatar-btn:hover .account-avatar,
.avatar-btn.is-open .account-avatar {
  border-color: var(--awd-mint);
}

.account-avatar-img {
  width: 100%;
  height: 100%;
}

.account-avatar-text {
  font-size: 12px;
  font-weight: 600;
  color: var(--awd-text-on-accent);
}

.account-attention-dot {
  position: absolute;
  top: -1px;
  right: -1px;
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: var(--awd-warning-text);
  border: 1.5px solid var(--awd-surface);

  &.with-message-badge { top: auto; bottom: -1px; }
}

/* 「事务所」窄图标栏底部那一份 */
.header-account.is-rail {
  flex-direction: column;
  gap: 8px;
  margin: 0;

  .signed-out-settings,
  .header-login-btn { width: 30px; height: 30px; margin: 0; padding: 0; border: 0; border-radius: var(--awd-radius-md); }
  .account-rail-icon,
  .account-entry-icon { width: 17px; height: 17px; }
}

/* 全屏 mask 兜底收起；它是铺满视口的 fixed 浮层，App.vue 的 no-drag 名单里有它 */
.account-entry-mask {
  position: fixed;
  inset: 0;
  z-index: 1198;
}

/* 下拉从头像正下方、右对齐展开（顶栏在窗口最上方，往下有整屏空间） */
.avatar-menu {
  position: absolute;
  top: calc(100% + 8px);
  right: 0;
  min-width: 188px;
  background: var(--awd-surface);
  border: 1px solid var(--awd-border);
  border-radius: 8px;
  box-shadow: var(--awd-shadow-lg);
  padding: 4px;
  z-index: 1199;
}

.is-rail .avatar-menu {
  top: auto;
  right: auto;
  bottom: 0;
  inset-inline-start: calc(100% + 8px);
}

.avatar-menu-user {
  padding: 6px 10px 4px;
}

.avatar-menu-name {
  font-size: 13px;
  font-weight: 600;
  color: var(--awd-text);
}

.avatar-menu-notice {
  margin: 0 0 4px;
  padding: 6px 10px;
  border-radius: 5px;
  background: var(--awd-warning-soft, var(--awd-surface-2));
  cursor: pointer;
}

.avatar-menu-notice-text {
  font-size: 12px;
  color: var(--awd-warning-text);
}

.avatar-menu-item {
  padding: 7px 12px;
  border-radius: 5px;
  font-size: 13px;
  color: var(--awd-text);
  cursor: pointer;

  &:hover {
    background: var(--awd-bg);
  }

  &.danger {
    color: var(--awd-danger-text);

    &:hover {
      background: var(--awd-danger-soft);
    }
  }
}
</style>
