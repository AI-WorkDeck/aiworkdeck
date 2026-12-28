<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!--
  新建/打开项目页。2026-08 起**不再是主入口**——「打开文件夹 / 新建项目文件夹」
  两个动作已经内嵌在项目列表页下方（先看见有哪些案卷，再谈新建）。本页保留两个用途：
   · 浏览器版的降级路径（没有系统文件夹对话框，只能建托管空白项目）；
   · 应用菜单「新建项目文件夹…」带 ?auto=create-folder 进来自动拉起流程。
  「单独打开一个文件」那条已经去掉：它造出的是个没有归属的临时项目，
  律师下次找不到它在哪（openFileFlow 仍留给 utils/ideOpen.js 的拖拽与 open-file 事件）。
-->
<template>
  <view class="page-new-project">
    <view class="workbench-container">
      <!-- 左侧个人信息卡片 (复用样式) -->
      <view class="user-sidebar">
        <!-- Logo Area -->
        <view class="sidebar-logo-area">
            <image :src="logo.src" class="sidebar-logo" :class="{ 'awd-brand-logo': logo.recolour }" mode="heightFix" />
        </view>

        <view class="user-card">
          <view class="card-gold-accent"></view>
          <view class="user-profile-main">
            <view class="user-avatar-wrapper">
              <image
                v-if="userAvatarUrl"
                class="user-avatar"
                :src="userAvatarUrl"
                mode="aspectFill"
              />
              <view v-else class="user-avatar-placeholder">
                <AvatarInitial :name="userDisplayName" text-class="avatar-text" />
              </view>
            </view>
            <text class="user-name">{{ userDisplayName }}</text>
          </view>

          <view class="user-actions">
            <view class="action-item" @tap="goToProjectList">
              <text class="action-text">{{ $t(assistantId ? 'shell.back' : 'account.backToProjectList') }}</text>
              <text class="action-arrow">›</text>
            </view>
          </view>
        </view>
      </view>

      <!-- 右侧主内容区 -->
      <view class="main-content">
        <view class="content-header">
           <text class="content-title">{{ $t('account.newOrOpenProjectTitle') }}</text>
           <text class="content-subtitle">{{ $t('account.newProjectSubtitle') }}</text>
        </view>

        <view class="card project-form-card">
          <template v-if="isDesktop">
            <view class="ide-action" :class="{ 'is-busy': busy }" @tap="onOpenFolder">
              <view class="ide-action-text">
                <text class="ide-action-title">{{ $t('account.openFolderTitle') }}</text>
                <text class="ide-action-desc">{{ $t('account.openFolderDesc') }}</text>
              </view>
              <text class="ide-action-arrow">›</text>
            </view>
            <view class="ide-action" :class="{ 'is-busy': busy }" @tap="onCreateFolder">
              <view class="ide-action-text">
                <text class="ide-action-title">{{ $t('account.createFolderTitle') }}</text>
                <text class="ide-action-desc">{{ $t('account.createFolderDesc') }}</text>
              </view>
              <text class="ide-action-arrow">›</text>
            </view>
            <view v-if="busy" class="ide-busy-hint">
              <text>{{ busyText }}</text>
            </view>
          </template>

          <template v-else>
            <!-- 非桌面环境（浏览器）没有系统文件夹对话框，降级为托管空白项目 -->
            <view class="form-grid">
              <view class="form-row">
                <view class="form-label">
                  <text>{{ $t('account.projectNameLabel') }}</text>
                  <text class="required-mark">*</text>
                </view>
                <view class="form-field">
                  <input
                    class="input"
                    type="text"
                    :placeholder="$t('account.projectNamePlaceholder')"
                    :value="blankName"
                    @input="e => { blankName = e.detail && e.detail.value }"
                  />
                </view>
              </view>
            </view>
            <view class="form-actions">
               <button class="btn btn-cancel" @tap="goToProjectList">{{ $t('common.cancel') }}</button>
               <button class="btn btn-create" :loading="busy" :disabled="!blankName || busy" @tap="onCreateBlank">
                  {{ busy ? $t('account.creatingEllipsis') : $t('account.createProjectBtn') }}
               </button>
            </view>
            <view class="ide-web-hint">
              <text>{{ $t('account.webHint') }}</text>
            </view>
          </template>
        </view>
      </view>
    </view>

    <!-- 新建项目文件夹：命名弹窗 -->
    <view v-awd-modal="() => (namingVisible = false)" v-if="namingVisible" class="naming-mask awd-scrim" @tap.self="namingVisible = false">
      <view class="naming-dialog">
        <text class="naming-title">{{ $t('account.createFolderDialogTitle') }}</text>
        <text class="naming-location">{{ $t('account.locationLabel', { path: namingParentDir }) }}</text>
        <input
          class="input naming-input"
          type="text"
          :placeholder="$t('account.folderNamePlaceholder')"
          :value="namingName"
          :focus="namingVisible"
          @input="e => { namingName = e.detail && e.detail.value }"
          @confirm="confirmCreateFolder"
        />
        <view class="naming-actions">
          <button class="btn btn-cancel" @tap="namingVisible = false">{{ $t('common.cancel') }}</button>
          <button class="btn btn-create" :disabled="!namingNameValid || busy" @tap="confirmCreateFolder">{{ $t('account.createBtn') }}</button>
        </view>
      </view>
    </view>
  </view>
</template>

<script>
import { brandLogo } from '@/utils/brandLogo.js'
import { errorText } from '@/utils/errorToast.js'
import { createProject, getCurrentUser as fetchCurrentUser } from '@/services/api.js'
import { ACCOUNT_CHANGED_EVENT } from '@/utils/requireAccount.js'
import { getCurrentUser } from '@/utils/auth.js'
import { openFolderFlow, createFolderFlow } from '@/utils/ideOpen.js'
import { host } from '@/services/host.js'
import AvatarInitial from '@/components/account/AvatarInitial.vue'

export default {
  components: { AvatarInitial },
  data() {
    return {
      userDisplayName: this.$t('account.defaultUserName'),
      userAvatarUrl: '',
      busy: false,
      assistantId: '', // 从助理页来的：返回时回到那个助理
      busyText: this.$t('account.busyOpeningProject'),
      blankName: '',
      namingVisible: false,
      namingParentDir: '',
      namingName: '',
    }
  },
  onLoad(query) {
    this.assistantId = (query && query.assistantId) || ''
    this.refreshUser()
    // 登录/退出/改昵称之后跟着变（英文 QA 2026-11-14 第 7 条：已登录仍显示「User」——
    // 只在 onLoad 读一次本地缓存，而桌面本地会话里缓存的用户没有昵称）
    this._onUserChanged = () => this.refreshUser()
    uni.$on(ACCOUNT_CHANGED_EVENT, this._onUserChanged)
    uni.$on('awd:identity-updated', this._onUserChanged)
    // 应用菜单「新建项目文件夹…」跳入时自动拉起流程
    if (query && query.auto === 'create-folder') {
      setTimeout(() => { if (this.isDesktop) this.onCreateFolder() }, 300)
    }
  },
  onUnload() {
    uni.$off(ACCOUNT_CHANGED_EVENT, this._onUserChanged)
    uni.$off('awd:identity-updated', this._onUserChanged)
  },
  computed: {
    logo() {
      return brandLogo(this.$i18n.locale)
    },
    isDesktop() {
      return !!(host.fs
        && host.fs.showOpenDialog)
    },
    namingNameValid() {
      const n = (this.namingName || '').trim()
      return !!n && !n.includes('/') && !n.includes('\\') && n !== '.' && n !== '..'
    },
  },
  methods: {
    // 与设置页侧栏用户卡同一来源：先用缓存渲染，再拉 /api/auth/me 校正
    async refreshUser() {
      const apply = (u) => {
        if (!u) return
        if (u.displayName) this.userDisplayName = u.displayName
        if (u.avatarUrl) this.userAvatarUrl = u.avatarUrl
      }
      apply(getCurrentUser())
      try {
        const res = await fetchCurrentUser()
        if (res && res.code === 0) apply(res.data)
      } catch (e) { /* 拉不到就保留缓存值 */ }
    },
    // 两端都不是工作台（工作台参与的跳转才 reLaunch）；与 project-home.vue 的 goProjectList 同一分流
    goToProjectList() {
      if (this.assistantId) return uni.reLaunch({ url: '/pages/project-overview/project-overview?tab=assistant&assistantId=' + encodeURIComponent(this.assistantId) })
      // 从项目列表页 navigateTo 进本页时，双向 navigateTo 会在页面栈里堆出
      // 多个列表实例（页面栈多实例地雷），全局返回键的可见性判据是「栈深度 > 1」，
      // 堆出的多余实例会让它在真正回到列表后仍然显示，点击又弹回本页——
      // 上一页就是列表时改用 navigateBack 弹出本页；否则（菜单「文件 > 新建项目…」经
      // appMenuBridge.js 用 reLaunch 进来，栈里只有本页）redirectTo 同级替换，不压栈——
      // navigateTo 会把栈变成两层，全局返回键随之出现（BUG-07 真机复现路径）。
      const pages = typeof getCurrentPages === 'function' ? getCurrentPages() : []
      const prev = pages.length >= 2 ? pages[pages.length - 2] : null
      if (prev && prev.route === 'pages/project-list/project-list') {
        uni.navigateBack({ delta: 1 })
      } else {
        uni.redirectTo({ url: '/pages/project-list/project-list' })
      }
    },

    // ---- IDE 化入口（桌面） ----

    async onOpenFolder() {
      if (this.busy) return
      await this.withBusy(this.$t('account.busyOpeningFolder'), () => openFolderFlow())
    },

    async onCreateFolder() {
      if (this.busy) return
      const res = await host.fs.showOpenDialog({
        title: this.$t('account.selectLocationTitle'),
        buttonLabel: this.$t('account.selectHereBtn'),
        properties: ['openDirectory', 'createDirectory'],
      })
      if (!res || res.canceled || !res.filePaths || !res.filePaths.length) return
      this.namingParentDir = res.filePaths[0]
      this.namingName = ''
      this.namingVisible = true
    },

    async confirmCreateFolder() {
      if (!this.namingNameValid || this.busy) return
      const parentDir = this.namingParentDir
      const name = this.namingName.trim()
      this.namingVisible = false
      await this.withBusy(this.$t('account.busyCreatingProject'), () => createFolderFlow(parentDir, name))
    },

    async withBusy(busyText, flow) {
      this.busy = true
      this.busyText = busyText || this.$t('account.busyOpeningProject')
      try {
        await flow()
      } catch (err) {
        uni.showToast({ title: errorText(err, this.$t('common.openProjectFailed')), icon: 'none' })
      } finally {
        this.busy = false
      }
    },

    // ---- 浏览器降级：托管空白项目 ----

    async onCreateBlank() {
      if (!this.blankName || this.busy) return
      this.busy = true
      try {
        const res = await createProject({ projectType: 'BLANK', name: this.blankName })
        const projectId = res && res.id
        uni.showToast({ title: this.$t('account.projectCreateSuccess'), icon: 'success' })
        // busy 一直保持到 reLaunch 真把页面带走：请求返回到跳转之间还有 500ms，
        // 这段时间里放开按钮，再点一下就会用同一个名字再建一个空白项目
        setTimeout(() => {
          uni.reLaunch({ url: `/pages/project-overview/project-overview?id=${projectId}` })
        }, 500)
      } catch (err) {
        uni.showToast({ title: errorText(err, this.$t('account.createProjectFailed')), icon: 'none' })
        this.busy = false
      }
    },
  },
}
</script>

<style lang="scss" scoped>
.page-new-project {
  --awd-radius-lg: 16px;
  --awd-radius-card: 12px;
  --awd-font-size-avatar: 32px;
  --awd-font-size-hero: 24px;
  --awd-font-size-lg: 18px;
  min-height: 100vh;
  /* Subtle Gradient Background */
  background: linear-gradient(135deg, var(--awd-bg) 0%, var(--awd-accent-soft) 100%);
  padding: 40px 24px;
  box-sizing: border-box;
}

.workbench-container {
  max-width: 1200px;
  margin: 0 auto;
  display: flex;
  flex-direction: row;
  align-items: flex-start;
  gap: 24px;
}

/* 左侧边栏 - 复用 UserProfile 样式 */
.user-sidebar {
  width: 280px;
  flex-shrink: 0;
  display: flex;
  flex-direction: column;
}

.sidebar-logo-area {
    display: flex;
    align-items: center;
    gap: 12px;
    margin-bottom: 24px;
    padding-left: 8px;
}

.sidebar-logo {
    height: 36px;
    width: auto;
}

.user-card {
  background: var(--awd-surface);
  border-radius: var(--awd-radius-lg);
  box-shadow: var(--awd-shadow-md);
  overflow: hidden;
  position: relative;
  padding-bottom: 24px;
  border: 1px solid var(--awd-border-subtle);
}

.card-gold-accent {
  height: 4px;
  width: 100%;
  background: var(--awd-accent);
}

.user-profile-main {
  display: flex;
  flex-direction: column;
  align-items: center;
  padding: 32px 24px;
  border-bottom: 1px solid var(--awd-border);
}

.user-avatar-wrapper {
  width: 80px;
  height: 80px;
  border-radius: 50%;
  overflow: hidden;
  margin-bottom: 16px;
  background-color: var(--awd-bg);
  box-shadow: var(--awd-shadow-sm);
}

.user-avatar {
  width: 100%;
  height: 100%;
}

.user-avatar-placeholder {
  width: 100%;
  height: 100%;
  background: var(--awd-accent);
  display: flex;
  align-items: center;
  justify-content: center;
}

.avatar-text {
  font-size: var(--awd-font-size-avatar);
  color: var(--awd-text-on-accent);
  font-weight: 500;
}

.user-name {
  font-size: var(--awd-font-size-hero);
  font-weight: 600;
  color: var(--awd-text);
  /* 12px 原本由 @username 那一行的下边距提供，那行随「用户名不当名字显示」去掉了 */
  margin-bottom: 12px;
}

.user-actions {
  padding: 16px 0 0;
}

.action-item {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 12px 24px;
  cursor: pointer;
  transition: background 0.2s;

  &:hover {
    background-color: var(--awd-bg);
  }
}

.action-text {
  font-size: var(--awd-font-size-body);
  color: var(--awd-text-2);
}

.action-arrow {
  font-size: var(--awd-font-size-lg);
  color: var(--awd-text-3);
  font-family: monospace;
}

/* 右侧主内容区 */
.main-content {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
}

.content-header {
    margin-bottom: 24px;
}

.content-title {
    display: block;
    font-size: var(--awd-font-size-hero);
    font-weight: 600;
    color: var(--awd-text);
    margin-bottom: 8px;
}

.content-subtitle {
    font-size: var(--awd-font-size-body);
    color: var(--awd-text-2);
}

.project-form-card {
  background: var(--awd-surface);
  border-radius: var(--awd-radius-lg);
  padding: 24px;
  box-shadow: var(--awd-shadow-md);
}

/* IDE 化动作行 */
.ide-action {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 20px;
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-card);
  cursor: pointer;
  transition: all 0.2s;

  & + .ide-action {
    margin-top: 12px;
  }

  &:hover {
    border-color: var(--awd-accent);
    background: var(--awd-accent-wash);
    transform: translateY(-1px);
    box-shadow: var(--awd-shadow-sm);
  }

  &.is-busy {
    opacity: 0.5;
    pointer-events: none;
  }
}

.ide-action-text {
  display: flex;
  flex-direction: column;
  gap: 4px;
  min-width: 0;
}

.ide-action-title {
  font-size: var(--awd-font-size-title);
  font-weight: 600;
  color: var(--awd-text);
}

.ide-action-desc {
  font-size: var(--awd-font-size-body);
  color: var(--awd-text-2);
}

.ide-action-arrow {
  font-size: var(--awd-font-size-lg);
  color: var(--awd-text-3);
  font-family: monospace;
  margin-left: 16px;
}

.ide-busy-hint {
  margin-top: 16px;
  text-align: center;
  font-size: var(--awd-font-size-body);
  color: var(--awd-text-2);
}

.ide-web-hint {
  margin-top: 16px;
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-3);
}

/* 浏览器降级表单 */
.form-grid {
  display: flex;
  flex-direction: column;
  gap: 24px;
  max-width: 600px;
}

.form-row {
  display: flex;
  flex-direction: column;
}

.form-label {
  display: flex;
  align-items: center;
  margin-bottom: 10px;
  font-size: var(--awd-font-size-body);
  font-weight: 500;
  color: var(--awd-text);
}

.required-mark {
  color: var(--awd-danger-text);
  margin-left: 4px;
  font-size: var(--awd-font-size-title);
}

.form-field {
  display: flex;
  flex-direction: column;
}

.input {
  height: var(--awd-control-height-touch);
  background-color: var(--awd-surface);
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-dialog);
  padding: 0 16px;
  font-size: var(--awd-font-size-reading);
  color: var(--awd-text);
  transition: all 0.2s;
  box-sizing: border-box;
  width: 100%;
}

.input:hover {
  border-color: var(--awd-border-strong);
}

.input:focus {
  border-color: var(--awd-accent);
  box-shadow: 0 0 0 var(--awd-focus-width) var(--awd-accent-soft);
  outline: none;
}

.form-actions {
  display: flex;
  gap: 16px;
  margin-top: 40px;
  padding-top: 24px;
  border-top: 1px solid var(--awd-border-subtle);
  max-width: 600px;
}

.btn {
  height: var(--awd-control-height-touch);
  display: flex;
  align-items: center;
  justify-content: center;
  border-radius: var(--awd-radius-dialog);
  font-size: var(--awd-font-size-reading);
  font-weight: 500;
  cursor: pointer;
  border: none;
  transition: all 0.2s;
  padding: 0 24px;
}

.btn-cancel {
    background: var(--awd-surface-2);
    color: var(--awd-text-2);
    flex: 1;

    &:hover {
        background: var(--awd-surface-3);
    }
}

.btn-create {
  background-color: var(--awd-accent);
  color: var(--awd-text-on-accent);
  flex: 2;
  box-shadow: var(--awd-shadow-sm);

  &:hover {
    background-color: var(--awd-accent-hover);
    box-shadow: var(--awd-shadow-md);
    transform: translateY(-1px);
  }

  &:active {
    transform: translateY(1px);
  }
}

.btn-create[disabled] {
  background-color: var(--awd-surface-3);
  color: var(--awd-text-3);
  box-shadow: none;
  cursor: not-allowed;
  transform: none;
}

/* 新建文件夹命名弹窗 */
.naming-mask {
  position: fixed;
  inset: 0;
  background: var(--awd-overlay);
  display: flex;
  align-items: center;
  justify-content: center;
  z-index: 1000;
}

.naming-dialog {
  width: 420px;
  max-width: calc(100vw - 48px);
  background: var(--awd-surface);
  border-radius: var(--awd-radius-card);
  padding: 24px;
  box-shadow: var(--awd-shadow-lg);
  display: flex;
  flex-direction: column;
}

.naming-title {
  font-size: var(--awd-font-size-title);
  font-weight: 600;
  color: var(--awd-text);
  margin-bottom: 8px;
}

.naming-location {
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);
  margin-bottom: 16px;
  word-break: normal; overflow-wrap: anywhere;
}

.naming-input {
  margin-bottom: 20px;
}

.naming-actions {
  display: flex;
  gap: 12px;
}

@media screen and (max-width: 768px) {
  .workbench-container {
    flex-direction: column;
  }

  .user-sidebar {
    width: 100%;
  }

  .form-actions {
      max-width: 100%;
  }

  .form-grid {
      max-width: 100%;
  }
}
</style>
