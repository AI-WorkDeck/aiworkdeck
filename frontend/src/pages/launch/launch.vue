<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<template>
  <!-- 启动引导页：极简浅色 splash，只做路由分流，不承载任何业务 UI -->
  <view class="launch-page">
    <view class="launch-center">
      <image class="launch-logo" :class="{ 'awd-brand-logo': logo.recolour }" :src="logo.src" mode="heightFix" />
      <view v-if="!failed" class="launch-loading">
        <view class="launch-progress" role="progressbar" aria-valuemin="0" aria-valuemax="100" :aria-valuenow="Math.round(progress * 100)">
          <view class="launch-progress-fill" :style="{ width: (progress * 100).toFixed(1) + '%' }"></view>
        </view>
        <text class="launch-status">{{ copying ? $t('onboarding.launch.databaseCopying') : statusText }}</text>
      </view>
      <view v-else class="launch-error">
        <text class="launch-error-text">{{ database ? databaseText : errorText }}</text>
        <view v-if="database" class="launch-database">
          <text class="launch-error-detail">{{ $t('onboarding.launch.databaseFile') }}</text>
          <text class="launch-path" user-select>{{ database.file }}</text>
          <text class="launch-error-detail">{{ $t(database.backupDir ? 'onboarding.launch.databaseBackups' : 'onboarding.launch.databaseNoBackup') }}</text>
          <text v-if="database.backupDir" class="launch-path" user-select>{{ database.backupDir }}</text>
        </view>
        <text v-else-if="backendDetail" class="launch-error-detail">{{ $t('onboarding.launch.detailLabel') }}{{ backendDetail }}</text>
        <button class="launch-retry-btn" @tap="retry">{{ $t('onboarding.launch.retry') }}</button>
      </view>
    </view>
  </view>
</template>

<script>
import { brandLogo } from '@/utils/brandLogo.js'
import {
  getLicenseStatus,
  getLocalIdentityStatus,
} from '@/services/api.js'
import { isDesktopHost, host } from '@/services/host.js'
import { launchProgress, loadExpectedLaunchMs, saveLaunchMs } from './launchProgress.js'
import { resolveLaunchHost } from './launchHost.js'
import { startBackendWait, waitBackend } from './shellBoot.js'
import { hasRailPluginCache } from '../project-overview/railPluginCache.js'
import { uniStorage } from '@/utils/uniStorage.js'
import { createLocalServiceRetry } from '@/utils/localServiceRetry.js'
import { databaseMessage } from '@/utils/databaseNote.js'

// dev-board#2364: one probe may not hang longer than this (same as the desktop's own health probe), and the
// wait matches the desktop's 120 s backend start timeout (×8 on emulated Windows ARM, as there).
const PROBE_TIMEOUT_MS = 5000
const BACKEND_DEADLINE_MS = 120000

export default {
  name: 'LaunchPage',
  computed: {
    logo() {
      return brandLogo(this.$i18n.locale)
    },
    databaseText() {
      return databaseMessage(this.database, this.$t)
    },
  },
  data() {
    return {
      failed: false,
      // 桌面壳页没拿到 preload 桥：重试要重载页面让 preload 重跑
      bridgeMissing: false,
      statusText: this.$t('onboarding.launch.starting'),
      errorText: this.$t('onboarding.launch.cannotConnect'),
      // 后端启动失败的诊断信息（desktop 端 backend.onStatus 推送），浏览器态始终为空
      backendDetail: '',
      unsubscribeBackendStatus: null,
      // dev-board#3130: { file, backupDir, stopped?, missingBytes? } when the backend cannot read the local database, or
      // could not copy it before correcting it; copying while it makes that copy (desktop database-note.js)
      database: null,
      copying: false,
      // 进度条（0–1）：按本机上次启动耗时估算，后端可达才置满（见 launchProgress.js）
      progress: 0,
      progressTimer: null,
      // 本次页面加载里的第一次 boot 才记启动耗时；失败后重试的不算
      bootCount: 0,
      // boot 进行中（含失败后的自动重启），本地服务恢复时不叠加第二次
      booting: false,
    }
  },
  onLoad(query) {
    this.subscribeBackendStatus()
    this.watchServiceRecovery()
    // dev-board#2055 S2a: the workbench, launched shell-first, sends us here when the backend never came up.
    // Show the same failure page as before; Retry then takes the classic (waiting) path.
    if (query && query.failed === '1') {
      this.bootCount = 1
      this.failed = true
      // Still copying: wait here, with the progress bar, where the page can say so.
      this.readDatabaseNote().then((found) => { if (found === 'wait') this.boot() })
      if (this._serviceRetry) this._serviceRetry.failed()
      return
    }
    this.boot()
  },
  beforeUnmount() {
    if (this.unsubscribeBackendStatus) this.unsubscribeBackendStatus()
    if (this._databaseUnsubscribe) this._databaseUnsubscribe()
    if (this._serviceRetry) this._serviceRetry.dispose()
    this._serviceRetry = null
    this.stopProgress()
  },
  methods: {
    isDesktop() {
      return isDesktopHost()
    },
    // 订阅后端启动状态推送，失败态下作为诊断信息补充展示（dev-board#341）
    subscribeBackendStatus() {
      if (!this.isDesktop() || !(host.backend && host.backend.onStatus)) return
      this.unsubscribeBackendStatus = host.backend.onStatus((data) => {
        if (data && data.ok === false) this.backendDetail = data.message || ''
      })
      if (host.backend.onHealthChanged) {
        this._databaseUnsubscribe = host.backend.onHealthChanged((health) => { if (health && health.database) this.database = health.database })
      }
    },
    // True when the backend said it cannot open the local database: another two minutes of waiting would not help.
    // 'wait' while it copies the database or reads through it, however long that takes.
    async readDatabaseNote() {
      try {
        const health = await host.backend.getHealth()
        this.copying = !!(health && health.copying)
        if (this.copying || (health && health.reading)) return 'wait'
        if (!health || !health.database) return false
        this.database = health.database
        return true
      } catch (e) { return false } // browser or an older shell
    },
    // dev-board#2364: on the failure page, run the launch again by itself once the local service is healthy
    // (at most once per down → healthy, never while a boot runs; a failed reboot waits for the next one).
    // Nothing on this page takes input, so a reboot loses nothing. Browser: no host backend, no-op.
    watchServiceRecovery() {
      this._serviceRetry = createLocalServiceRetry({
        backend: this.isDesktop() ? host.backend : null,
        retry: () => this.boot(),
        isFailed: () => this.failed && !this.bridgeMissing,
        isBusy: () => this.booting,
      })
    },
    // 失败态重试：桌面端先让主进程重启后端服务，再重新走一遍启动分流
    async retry() {
      if (this.bridgeMissing) { location.reload(); return }
      if (this.isDesktop() && host.backend && host.backend.restart) {
        const restarted = Promise.resolve().then(() => host.backend.restart()).catch(() => { /* 忽略，照常重新轮询 */ })
        // The next start may copy the database for minutes: show that instead of the old failure.
        if (!this.database) await restarted
      }
      this.boot()
    },
    // 首次 boot 从页面加载起算（主窗口与后端同时起步）；重试从点击重试时起算
    startProgress(firstBoot) {
      this.stopProgress()
      const expected = loadExpectedLaunchMs(uniStorage)
      const startedAt = firstBoot ? 0 : performance.now()
      const tick = () => { this.progress = launchProgress(performance.now() - startedAt, expected) }
      tick()
      this.progressTimer = setInterval(tick, 100)
    },
    stopProgress() {
      if (this.progressTimer) clearInterval(this.progressTimer)
      this.progressTimer = null
    },
    async boot() {
      if (this.booting) return
      this.booting = true
      try {
        await this.runBoot()
      } finally {
        this.booting = false
      }
      if (this.failed && this._serviceRetry) this._serviceRetry.failed()
    },
    async runBoot() {
      this.failed = false
      this.database = null
      this.copying = false
      this.statusText = this.$t('onboarding.launch.starting')
      const firstBoot = this.bootCount++ === 0

      // 非桌面环境（浏览器访问团队服务器）：走原登录流程，一字不动。
      // file:// 页只可能是桌面壳：桥晚到就等，等不到报启动失败，不落团队服务器登录页（dev-board#2055）
      const hostKind = await resolveLaunchHost({
        hasBridge: () => this.isDesktop(),
        protocol: typeof location !== 'undefined' ? location.protocol : '',
        sleep: (ms) => new Promise((resolve) => setTimeout(resolve, ms)),
      })
      if (hostKind === 'browser') {
        uni.reLaunch({ url: '/pages/login/login' })
        return
      }
      if (hostKind === 'bridge-missing') {
        this.bridgeMissing = true
        this.failed = true
        return
      }

      // dev-board#2055 S2a (shell first): a desktop that has shown the workbench before goes there right away; the
      // workbench draws the last known rail and awaits the same backend probe and deadline. First install and
      // Retry keep waiting here with the progress bar.
      if (firstBoot && hasRailPluginCache(uniStorage)) {
        startBackendWait(this.backendWaitOptions())
        uni.reLaunch({ url: '/pages/project-overview/project-overview' })
        return
      }

      // 桌面环境：等本地服务就绪。授权状态端点在这里只当「后端起来了没有」的探针用——
      // 启动不再设解锁门（dev-board#1027 / #1047：登录后置，需要账户的功能在用到时就地登录），
      // unlocked 的真假不参与分流。
      this.startProgress(firstBoot)
      const status = await this.waitLicenseStatus()
      this.stopProgress()
      if (!status) {
        this.failed = true
        return
      }
      this.progress = 1
      if (firstBoot) saveLaunchMs(uniStorage, performance.now())

      // 本机工作区待选定：老安装的库里可能有多个都带数据的历史账号，后端不猜，
      // 在这里拦下来让用户自己选，选完才进工作区（选过一次就不会再走这条分支）。
      try {
        const identity = await getLocalIdentityStatus()
        if (identity && identity.needsSelection) {
          uni.reLaunch({ url: '/pages/identity/identity' })
          return
        }
      } catch (e) {
        // 查询失败不拦路：后端仍会落在数据量最大的候选上，工作区可用
        console.warn('查询本机工作区状态失败（忽略）:', e && e.message)
      }

      // 启动一律落工作台外壳（无项目态，不带 id），中央打开「欢迎」标签（dev-board#1047）。
      // 项目清单不再是分流条件：拉不到也照样进外壳，欢迎标签的 Recent 与左栏「项目」面板
      // 各自处理空态与错误。直达某一个项目的四条出口（应用菜单最近打开、打开本地文件夹/文件、
      // 顶栏最近项目切换器、浏览器态会话恢复）不经过这里，一条没动。
      uni.reLaunch({ url: '/pages/project-overview/project-overview' })
    },
    // 打包版后端随应用启动需要几秒，轮询直到可达（上限 120 秒，同桌面端后端启动超时，dev-board#2364）。
    // ARM 版 Windows（Mac 虚拟机）转译运行时主进程看门狗已放宽 8 倍（dev-board#340），
    // 这里同步放宽死线，否则后端还在正常预热就会被判超时（dev-board#341）
    // Shared with the shell-first launch (shellBoot.js): same probe, same deadline, same emulated-ARM allowance.
    backendWaitOptions(onWaiting) {
      const emulated = this.isDesktop() && !!host.winEmulated
      return {
        probe: () => getLicenseStatus({ timeout: PROBE_TIMEOUT_MS }),
        sleep: (ms) => new Promise((resolve) => setTimeout(resolve, ms)),
        deadlineMs: emulated ? BACKEND_DEADLINE_MS * 8 : BACKEND_DEADLINE_MS,
        stepMs: 1500,
        probeTimeoutMs: PROBE_TIMEOUT_MS,
        onWaiting,
        // The workbench (no onWaiting) cannot say that the database is being copied: hand over to this page at once.
        giveUp: async () => { const found = await this.readDatabaseNote(); return onWaiting || !this.copying ? found : true },
      }
    },
    async waitLicenseStatus() {
      const emulated = this.isDesktop() && !!host.winEmulated
      return waitBackend(this.backendWaitOptions(() => {
        this.statusText = emulated
          ? this.$t('onboarding.launch.bootingEmulated')
          : this.$t('onboarding.launch.bootingLocal')
      }))
    },
  },
}
</script>

<style lang="scss" scoped>
.launch-page {
  width: 100vw;
  height: 100vh;
  background: var(--awd-bg);
  display: flex;
  align-items: center;
  justify-content: center;
}

.launch-center {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 28px;
}

.launch-logo {
  height: 52px;
}

.launch-loading {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 14px;
  min-height: 70px;
}

.launch-progress {
  width: 200px;
  height: 3px;
  border-radius: 999px;
  background: var(--awd-border);
  overflow: hidden;
}

.launch-progress-fill {
  height: 100%;
  background: var(--awd-accent);
  border-radius: 999px;
  transition: width 0.2s linear;
}

@media (prefers-reduced-motion: reduce) {
  .launch-progress-fill {
    transition: none;
  }
}

.launch-status {
  font-size: var(--awd-font-size-body);
  color: var(--awd-text-3);
}

.launch-error {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 16px;
  min-height: 70px;
}

.launch-error-text {
  font-size: var(--awd-font-size-body);
  color: var(--awd-text-2);
}

.launch-error-detail {
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-3);
}

.launch-database {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 4px;
  max-width: min(640px, 90vw);
}

.launch-path {
  margin-bottom: 8px;
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);
  direction: ltr;
  unicode-bidi: isolate;
  overflow-wrap: anywhere;
  text-align: center;
  user-select: text;
}

.launch-retry-btn {
  height: 36px;
  line-height: 34px;
  padding: 0 28px;
  font-size: var(--awd-font-size-body);
  color: var(--awd-accent-text);
  background: var(--awd-surface);
  border: 1px solid var(--awd-border-strong);
  border-radius: var(--awd-radius-dialog);
  cursor: pointer;

  &:hover {
    border-color: var(--awd-accent);
    background: var(--awd-surface-2);
  }
}
</style>
