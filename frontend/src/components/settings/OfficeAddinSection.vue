<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!--
  桌面端内置 Microsoft Office 插件（Word / Excel / PowerPoint）一键安装与管理卡片（dev-board#71）。
  挂在「设置 → 系统 → 组件管理」顶部，菜单「工具 → 安装 Office 插件…」直达此处。
  文案约定：只写用户要做什么，不出现底层工程词；「国内站 / 国际站」仅在已装站点与当前站点
  不一致（或尚未选站）时才显示；macOS 授权引导只指向系统设置对应隐私页，不诱导开启全局磁盘权限。
-->
<template>
  <SettingsSection
    v-if="supported"
    :title="$t('officeAddin.title')"
    :description="$t('officeAddin.subtitle')"
  >
    <template #actions>
      <template v-if="needsSiteSelection">
        <text class="oa-pending-tag">{{ $t('officeAddin.chooseSiteTag') }}</text>
      </template>
      <template v-else>
        <component
          :is="'button'"
          type="button"
          class="oa-btn oa-btn-primary"
          :disabled="busy || loading || status.externalRegistration"
          @click="handlePrimaryAction"
        >
          {{ primaryActionLabel }}
        </component>
        <component
          :is="'button'"
          v-if="status.anyInstalled && !isPendingUninstall"
          type="button"
          class="oa-btn oa-btn-danger"
          :disabled="busy || loading"
          @click="handleUninstall"
        >
          {{ uninstalling ? $t('officeAddin.uninstalling') : $t('officeAddin.uninstallBtn') }}
        </component>
      </template>
    </template>

    <!-- 多站品牌尚未选站：不默认装国内站，先让用户就地选好 -->
    <view v-if="needsSiteSelection" class="oa-banner oa-banner-info">
      <text class="oa-banner-text">{{ $t('officeAddin.chooseSitePrompt') }}</text>
      <view class="oa-inline-actions">
        <component
          :is="'button'"
          v-for="s in siteChoices"
          :key="s.id"
          type="button"
          class="oa-btn oa-btn-primary"
          :disabled="busy"
          @click="handleChooseSite(s)"
        >
          {{ s.label }}
        </component>
      </view>
    </view>

    <!-- 站点不一致：只在已装插件与当前站点不同才显示国内站 / 国际站 -->
    <view v-if="status.siteMismatch" class="oa-banner oa-banner-warn" role="status">
      <text class="oa-banner-text">
        {{ $t('officeAddin.siteMismatchNote', { installedSite: installedSiteLabel, currentSite: currentSiteLabel }) }}
      </text>
    </view>

    <!-- Windows 已指向其他自定义位置：先不动，在界面说明由其他方式管理 -->
    <view v-if="status.externalRegistration" class="oa-banner oa-banner-warn" role="status">
      <text class="oa-banner-text">
        {{ $t('officeAddin.externalRegistrationNote') }}
      </text>
    </view>

    <!-- macOS：三宿主逐行状态（无嵌套卡片，1px 细线分隔） -->
    <view v-if="isMac" class="oa-host-list">
      <view v-for="item in status.hosts" :key="item.id" class="oa-host-row">
        <view class="oa-host-left">
          <view class="oa-dot" :class="dotClass(item.status)" />
          <text class="oa-host-name">{{ item.name }}</text>
        </view>
        <text class="oa-host-status" :class="statusTextClass(item.status)">
          {{ hostStatusLabel(item.status) }}
        </text>
      </view>
    </view>

    <!-- Windows：简洁单行状态 -->
    <view v-else class="oa-win-row">
      <view class="oa-host-left">
        <view class="oa-dot" :class="winDotClass" />
        <text class="oa-host-name">{{ $t('officeAddin.winAppsLabel') }}</text>
      </view>
      <text class="oa-host-status" :class="winStatusTextClass">
        {{ winStatusLabel }}
      </text>
    </view>

    <!-- 未检测到本机 Office（温和提示，不阻断提前安装） -->
    <text v-if="!loading && !status.officeDetected && !status.anyInstalled" class="oa-note">
      {{ $t('officeAddin.officeNotDetected') }}
    </text>

    <!-- macOS 系统拒绝访问：保留已处理的结果，只引导这一项需要的权限，不诱导开启全局磁盘权限 -->
    <view v-if="isMac && status.permissionDenied" class="oa-banner oa-banner-warn" role="alert">
      <text class="oa-banner-text">
        {{ $t(isPendingUninstall ? 'officeAddin.macUninstallPermissionNote' : 'officeAddin.macPermissionNote', { apps: deniedAppsLabel }) }}
      </text>
      <view class="oa-inline-actions">
        <component
          :is="'button'"
          type="button"
          class="oa-btn oa-btn-primary"
          :disabled="busy"
          @click="handleOpenPermissionSettings"
        >
          {{ $t('officeAddin.openSystemSettingsBtn') }}
        </component>
        <component
          :is="'button'"
          type="button"
          class="oa-btn"
          :disabled="busy"
          @click="handleRetry"
        >
          {{ $t('officeAddin.retryBtn') }}
        </component>
        <component
          :is="'button'"
          v-if="!isPendingUninstall"
          type="button"
          class="oa-btn"
          :disabled="busy"
          @click="handleRevealManual"
        >
          {{ $t('officeAddin.manualSetupBtn') }}
        </component>
      </view>
      <text v-if="manualOpened && !isPendingUninstall" class="oa-subnote">
        {{ manualOpenedParent ? $t('officeAddin.manualSetupCreateWefHint') : $t('officeAddin.manualSetupHint') }}
      </text>
    </view>

    <!-- 其它失败态（如 Windows 被安全软件或策略拦截） -->
    <view v-else-if="errorMessage" class="oa-banner oa-banner-danger" role="alert">
      <text class="oa-banner-text">{{ errorMessage }}</text>
      <view class="oa-inline-actions">
        <component :is="'button'" type="button" class="oa-btn" :disabled="busy" @click="handleErrorRetry">
          {{ $t('officeAddin.retryBtn') }}
        </component>
        <component
          :is="'button'"
          v-if="lastFailedAction !== 'uninstall'"
          type="button"
          class="oa-btn"
          :disabled="busy"
          @click="handleDownloadFallback"
        >
          {{ $t('officeAddin.downloadInstallerBtn') }}
        </component>
      </view>
    </view>

    <!-- 安装完成后的清晰指引 -->
    <view v-if="status.anyInstalled && !status.permissionDenied && !status.siteMismatch" class="oa-guidance">
      <text class="oa-note">{{ $t('officeAddin.restartHint') }}</text>
      <text v-if="isMac" class="oa-note">{{ $t('officeAddin.macRibbonHint') }}</text>
    </view>
  </SettingsSection>
</template>

<script>
import SettingsSection from '@/components/settings/SettingsSection.vue'
import { HAS_OFFICE_ADDIN } from '@/config/brand.js'
import { host } from '@/services/host.js'
import { getSiteStatus, selectSite } from '@/services/api.js'
import { resetSiteLinks } from '@/utils/siteLinks.js'
import { openExternalUrl } from '@/utils/externalLink.js'
import { officeAddinDownloadUrl } from '@/utils/officeAddinDownload.js'
import { getAppLanguage } from '@/utils/appLanguage.js'

const EMPTY_STATUS = () => ({
  supported: false,
  platform: '',
  officeDetected: true,
  multiSite: false,
  siteChosen: true,
  targetSiteId: null,
  availableSites: [],
  installed: false,
  partial: false,
  anyInstalled: false,
  permissionDenied: false,
  pendingAction: null,
  fileConflict: false,
  externalRegistration: false,
  installedSiteId: null,
  siteMismatch: false,
  needsUpdate: false,
  hosts: [],
})

export default {
  name: 'OfficeAddinSection',
  components: { SettingsSection },
  data() {
    return {
      loading: true,
      installing: false,
      uninstalling: false,
      selectingSite: false,
      manualOpened: false,
      manualOpenedParent: false,
      lastFailedAction: null,
      errorMessage: '',
      apiSite: null,
      status: EMPTY_STATUS(),
    }
  },
  computed: {
    supported() {
      return Boolean(HAS_OFFICE_ADDIN && host.officeAddin && this.status && this.status.supported)
    },
    busy() {
      return this.installing || this.uninstalling || this.selectingSite
    },
    isMac() {
      return this.status.platform === 'darwin'
    },
    isPendingUninstall() {
      return Boolean(this.status.permissionDenied && this.status.pendingAction === 'uninstall')
    },
    needsSiteSelection() {
      return Boolean(this.status.multiSite && !this.status.siteChosen)
    },
    siteChoices() {
      const apiSites = (this.apiSite && Array.isArray(this.apiSite.sites) && this.apiSite.sites) || []
      const list = apiSites.length ? apiSites : (this.status.availableSites || [])
      return list.map((s) => ({
        id: s.id,
        label: this.formatSiteName(s.id, s.displayName),
      }))
    },
    installedSiteLabel() {
      return this.formatSiteName(this.status.installedSiteId)
    },
    currentSiteLabel() {
      return this.formatSiteName(this.status.targetSiteId)
    },
    deniedAppsLabel() {
      const denied = (this.status.hosts || [])
        .filter((h) => h.status === 'permission-denied')
        .map((h) => h.name)
      const list = denied.length ? denied : ['Word', 'Excel', 'PowerPoint']
      const sep = getAppLanguage().startsWith('zh') ? '、' : ', '
      return list.join(sep)
    },
    primaryActionLabel() {
      if (this.isPendingUninstall) {
        return this.uninstalling ? this.$t('officeAddin.uninstalling') : this.$t('officeAddin.retryBtn')
      }
      if (this.installing) return this.$t('officeAddin.installing')
      if (this.status.siteMismatch) {
        return this.$t('officeAddin.switchSiteBtn', { currentSite: this.currentSiteLabel })
      }
      if (this.status.permissionDenied) return this.$t('officeAddin.retryBtn')
      if (this.status.needsUpdate) return this.$t('officeAddin.updateBtn')
      if (this.status.installed) return this.$t('officeAddin.reinstallBtn')
      if (this.status.partial) return this.$t('officeAddin.completeInstallBtn')
      return this.$t('officeAddin.installBtn')
    },
    winDotClass() {
      if (this.status.siteMismatch || this.status.externalRegistration || this.status.fileConflict) return 'is-warn'
      if (this.status.installed) return 'is-ok'
      return 'is-idle'
    },
    winStatusTextClass() {
      if (this.status.siteMismatch || this.status.externalRegistration || this.status.fileConflict) return 'is-warn'
      if (this.status.installed) return 'is-ok'
      return 'is-idle'
    },
    winStatusLabel() {
      if (this.status.externalRegistration) return this.$t('officeAddin.statusExternal')
      if (this.status.fileConflict) return this.$t('officeAddin.statusConflict')
      if (this.status.siteMismatch) return this.$t('officeAddin.statusMismatch')
      if (this.status.needsUpdate) return this.$t('officeAddin.statusUpdateAvailable')
      if (this.status.installed) return this.$t('officeAddin.statusInstalled')
      return this.$t('officeAddin.statusNotInstalled')
    },
  },
  mounted() {
    this.refresh()
  },
  methods: {
    formatSiteName(siteId, rawDisplayName) {
      if (!siteId || siteId === 'unknown') return this.$t('officeAddin.unknownSite')
      const apiMatch = (this.apiSite && Array.isArray(this.apiSite.sites))
        ? this.apiSite.sites.find((s) => s.id === siteId)
        : null
      if (apiMatch && typeof apiMatch.displayName === 'string' && apiMatch.displayName) {
        return apiMatch.displayName
      }
      const brandMatch = (this.status.availableSites || []).find((s) => s.id === siteId)
      const dn = rawDisplayName || (brandMatch && brandMatch.displayName)
      if (typeof dn === 'string' && dn) return dn
      if (dn && typeof dn === 'object') {
        const lang = getAppLanguage()
        return (lang.startsWith('zh') ? dn.zh : dn.en) || dn.en || dn.zh || siteId
      }
      return siteId
    },
    dotClass(st) {
      if (st === 'installed') return this.status.siteMismatch ? 'is-warn' : 'is-ok'
      if (st === 'permission-denied' || st === 'conflict' || st === 'error') return 'is-warn'
      return 'is-idle'
    },
    statusTextClass(st) {
      if (st === 'installed') return this.status.siteMismatch ? 'is-warn' : 'is-ok'
      if (st === 'permission-denied' || st === 'conflict' || st === 'error') return 'is-warn'
      return 'is-idle'
    },
    hostStatusLabel(st) {
      if (st === 'installed') return this.$t('officeAddin.statusInstalled')
      if (st === 'permission-denied') return this.$t('officeAddin.statusNeedsPermission')
      if (st === 'conflict') return this.$t('officeAddin.statusConflict')
      if (st === 'error') return this.$t('officeAddin.statusFailed')
      return this.$t('officeAddin.statusNotInstalled')
    },
    siteOpts() {
      return {
        pinned: Boolean(this.apiSite && this.apiSite.pinned),
        apiCurrentSite: (this.apiSite && this.apiSite.current) || '',
      }
    },
    async refresh() {
      if (!HAS_OFFICE_ADDIN || !host.officeAddin || typeof host.officeAddin.getStatus !== 'function') {
        this.loading = false
        return
      }
      this.loading = true
      try {
        try {
          this.apiSite = await getSiteStatus()
        } catch (_) {
          this.apiSite = null
        }
        const st = await host.officeAddin.getStatus(this.siteOpts())
        if (st && typeof st === 'object') {
          this.status = { ...EMPTY_STATUS(), ...st }
        }
      } catch (_) {
        // Keep previous state cleanly
      } finally {
        this.loading = false
      }
    },
    async handleChooseSite(site) {
      if (!site || !site.id || this.busy) return
      this.selectingSite = true
      this.errorMessage = ''
      try {
        await selectSite(site.id)
        resetSiteLinks()
        await this.refresh()
      } catch (_) {
        this.errorMessage = this.$t('officeAddin.siteSelectFailed')
      } finally {
        this.selectingSite = false
      }
    },
    handlePrimaryAction() {
      if (this.isPendingUninstall) return this.performUninstall()
      return this.handleInstall()
    },
    handleRetry() {
      if (this.isPendingUninstall) return this.performUninstall()
      return this.handleInstall()
    },
    handleErrorRetry() {
      if (this.lastFailedAction === 'uninstall') return this.performUninstall()
      return this.handleInstall()
    },
    async handleInstall() {
      if (!host.officeAddin || this.busy) return
      this.installing = true
      this.errorMessage = ''
      this.lastFailedAction = null
      this.manualOpened = false
      this.manualOpenedParent = false
      try {
        const res = await host.officeAddin.install(this.siteOpts())
        if (res && res.status) {
          this.status = { ...EMPTY_STATUS(), ...res.status }
        } else {
          await this.refresh()
        }
        if (res && res.ok) {
          uni.showToast({ title: this.$t('officeAddin.installedToast'), icon: 'none' })
        } else if (res && res.code === 'SITE_NOT_CHOSEN') {
          this.status.siteChosen = false
        } else if (res && res.code === 'PERMISSION_DENIED') {
          // Handled inline by the macOS permission guidance banner
        } else if (res && res.code === 'EXTERNAL_REGISTRATION') {
          // Handled inline by the externalRegistration warning banner
        } else if (res && res.code === 'FOREIGN_FILE_CONFLICT') {
          this.lastFailedAction = 'install'
          this.errorMessage = this.$t('officeAddin.errorFileConflict')
        } else {
          this.lastFailedAction = 'install'
          this.errorMessage = this.isMac
            ? this.$t('officeAddin.installFailedMac')
            : this.$t('officeAddin.installFailedWin')
        }
      } catch (_) {
        this.lastFailedAction = 'install'
        this.errorMessage = this.isMac
          ? this.$t('officeAddin.installFailedMac')
          : this.$t('officeAddin.installFailedWin')
      } finally {
        this.installing = false
      }
    },
    handleUninstall() {
      if (!host.officeAddin || this.busy) return
      uni.showModal({
        title: this.$t('officeAddin.uninstallConfirmTitle'),
        content: this.$t('officeAddin.uninstallConfirmBody'),
        confirmText: this.$t('officeAddin.uninstallBtn'),
        cancelText: this.$t('common.cancel'),
        success: (r) => {
          if (r && r.confirm) this.performUninstall()
        },
      })
    },
    async performUninstall() {
      if (!host.officeAddin || this.busy) return
      this.uninstalling = true
      this.errorMessage = ''
      this.lastFailedAction = null
      this.manualOpened = false
      this.manualOpenedParent = false
      try {
        const res = await host.officeAddin.uninstall(this.siteOpts())
        if (res && res.status) {
          this.status = { ...EMPTY_STATUS(), ...res.status }
        } else {
          await this.refresh()
        }
        if (res && res.ok) {
          uni.showToast({ title: this.$t('officeAddin.uninstalledToast'), icon: 'none' })
        } else if (res && res.code === 'EXTERNAL_REGISTRATION') {
          // Handled inline by the externalRegistration warning banner
        } else if (res && res.code === 'FOREIGN_FILE_CONFLICT') {
          this.lastFailedAction = 'uninstall'
          this.errorMessage = this.$t('officeAddin.errorFileConflict')
        } else if (!res || res.code !== 'PERMISSION_DENIED') {
          this.lastFailedAction = 'uninstall'
          this.errorMessage = this.$t('officeAddin.uninstallFailed')
        }
      } catch (_) {
        this.lastFailedAction = 'uninstall'
        this.errorMessage = this.$t('officeAddin.uninstallFailed')
      } finally {
        this.uninstalling = false
      }
    },
    async handleOpenPermissionSettings() {
      if (!host.officeAddin || typeof host.officeAddin.openPermissionSettings !== 'function') return
      await host.officeAddin.openPermissionSettings()
    },
    async handleRevealManual() {
      if (!host.officeAddin || typeof host.officeAddin.revealManual !== 'function') return
      const deniedIds = (this.status.hosts || [])
        .filter((h) => h.status === 'permission-denied' || h.status === 'error')
        .map((h) => h.id)
      const res = await host.officeAddin.revealManual({ ...this.siteOpts(), hostIds: deniedIds })
      if (res && res.ok) {
        this.manualOpened = true
        this.manualOpenedParent = Boolean(res.openedParentFolder)
      }
    },
    handleDownloadFallback() {
      const siteId = this.status.targetSiteId || (this.apiSite && this.apiSite.current) || ''
      const platform = this.status.platform || (host.chrome && host.chrome.platform) || ''
      openExternalUrl(officeAddinDownloadUrl(siteId, platform))
    },
  },
}
</script>

<style lang="scss" scoped>
.oa-host-list {
  display: flex;
  flex-direction: column;
}

.oa-host-row,
.oa-win-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  min-height: 38px;
  padding: 6px 0;
  border-bottom: 1px solid var(--awd-border);
}

.oa-host-row:last-child,
.oa-win-row {
  border-bottom: none;
}

.oa-host-left {
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
}

.oa-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  flex-shrink: 0;
  background: var(--awd-text-3);
}

.oa-dot.is-ok {
  background: var(--awd-accent);
}

.oa-dot.is-warn {
  background: var(--awd-warning);
}

.oa-host-name {
  font-size: 13px;
  font-weight: 500;
  color: var(--awd-text);
}

.oa-host-status {
  font-size: 12px;
  font-weight: 500;
  color: var(--awd-text-3);
  white-space: nowrap;
}

.oa-host-status.is-ok {
  color: var(--awd-accent-text);
}

.oa-host-status.is-warn {
  color: var(--awd-warning-text);
}

.oa-pending-tag {
  font-size: 12px;
  color: var(--awd-text-2);
}

.oa-banner {
  padding: 10px 12px;
  border-radius: var(--awd-radius-md);
  border: 1px solid var(--awd-border);
  margin-bottom: 10px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.oa-banner-info {
  background: var(--awd-surface-2);
}

.oa-banner-warn {
  background: var(--awd-warning-soft);
  border-color: var(--awd-warning);
}

.oa-banner-danger {
  background: var(--awd-surface-2);
  border-color: var(--awd-danger-text);
}

.oa-banner-text {
  display: block;
  font-size: 12.5px;
  line-height: 1.55;
  color: var(--awd-text);
}

.oa-banner-danger .oa-banner-text {
  color: var(--awd-danger-text);
}

.oa-inline-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}

.oa-btn {
  margin: 0;
  padding: 5px 12px;
  min-height: 30px;
  border-radius: var(--awd-radius-md);
  border: 1px solid var(--awd-border-strong);
  background: var(--awd-surface);
  color: var(--awd-text);
  font-size: 12px;
  font-weight: 500;
  line-height: 1.4;
  cursor: pointer;
}

.oa-btn:hover:not(:disabled) {
  background: var(--awd-panel-hover);
}

.oa-btn:disabled {
  opacity: 0.5;
  cursor: default;
}

.oa-btn-primary {
  background: var(--awd-accent);
  border-color: var(--awd-accent);
  color: var(--awd-text-on-accent);
}

.oa-btn-primary:hover:not(:disabled) {
  background: var(--awd-accent-hover);
  border-color: var(--awd-accent-hover);
}

.oa-btn-danger {
  color: var(--awd-danger-text);
  border-color: var(--awd-border-strong);
  background: transparent;
}

.oa-btn-danger:hover:not(:disabled) {
  background: var(--awd-panel-hover);
}

.oa-guidance {
  margin-top: 10px;
  padding-top: 10px;
  border-top: 1px solid var(--awd-border);
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.oa-note,
.oa-subnote {
  display: block;
  font-size: 12px;
  line-height: 1.6;
  color: var(--awd-text-2);
}

.oa-note + .oa-note {
  margin-top: 2px;
}
</style>
