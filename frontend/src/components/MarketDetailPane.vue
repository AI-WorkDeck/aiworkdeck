<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<template>
  <scroll-view scroll-y class="mdp">
    <view class="mdp-inner">
      <!-- 头部：图标 + 名称 + 元信息 + 动作（VS Code 扩展详情页结构） -->
      <view class="mdp-head">
        <view class="mdp-glyph" :class="{ 'is-plugin': spec.kind === 'plugin', 'has-avatar': !!headAvatarUrl }">
          <image v-if="headAvatarUrl" :src="headAvatarUrl" class="mdp-avatar" mode="aspectFill" @error="iconBroken(headAvatarUrl)" />
          <svg v-else viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
            <path v-for="(d, gi) in headGlyph" :key="gi" :d="d" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round" />
          </svg>
        </view>
        <view class="mdp-head-main">
          <view class="mdp-title-row">
            <text class="mdp-title">{{ display.name }}</text>
            <text class="mdp-kind-badge">{{ spec.kind === 'plugin' ? $t('market.pluginLabel') : (isPanel ? $t('market.panelPluginLabel') : $t('market.kindBadgeSkill')) }}</text>
            <text v-if="installedInfo" class="mdp-installed-badge">{{ $t('market.installedTag') }}</text>
            <text v-if="marketInfo && priceBadge" class="mdp-price-badge" :class="{ paid: isPaidItem }">{{ priceBadge }}</text>
          </view>
          <view class="mdp-byline">
            <text v-if="display.author" class="mdp-byline-item mdp-author">{{ display.author }}</text>
            <text v-if="display.version" class="mdp-byline-item">{{ installedInfo ? $t('market.installedVersion') + ' ' : '' }}v{{ display.version }}</text>
            <text v-if="pluginUpdateAvailable" class="mdp-byline-item mdp-update-note">{{ $t('market.updateToVersion', { version: marketInfo.version }) }}</text>
            <text v-if="display.downloads" class="mdp-byline-item">{{ $t('market.downloadsCount', { count: display.downloads }, display.downloadsRaw) }}</text>
            <text v-if="display.categoryLabel" class="mdp-byline-item">{{ display.categoryLabel }}</text>
          </view>
          <!-- 性质说明：Skill 与插件是两种东西，用户不该靠猜 -->
          <text class="mdp-kind-note">{{ kindNote }}</text>
          <text v-if="display.description" class="mdp-summary">{{ display.description }}</text>

          <!-- 动作区 -->
          <view class="mdp-actions">
            <!-- 付费未购（Skill 与插件同款）：先去官网买，本机不给安装按钮——点了也只会拿到 402 -->
            <template v-if="marketInfo && (!installedInfo || pluginUpdateAvailable) && needsPurchase">
              <view class="mdp-btn primary" @tap="openPurchase">
                <text>{{ priceText ? $t('market.buyWithPrice', { price: priceText }) : $t('market.buy') }}</text>
              </view>
              <view v-if="paidStateValue === 'need-account'" class="mdp-btn" :class="{ busy }" @tap="loginThenContinue">
                <text>{{ $t('account.accountEntry.loginAccountButton') }}</text>
              </view>
              <view v-else class="mdp-btn" :class="{ busy }" @tap="onPurchasedRefresh">
                <text>{{ busy ? $t('market.refreshing') : $t('market.alreadyPurchasedRefresh') }}</text>
              </view>
            </template>

            <template v-if="isBuiltinRedaction">
              <text class="mdp-action-hint">{{ $t('market.redactionEngineUpdateNotice') }}</text>
              <view class="mdp-btn primary" @tap="goToBuiltinUpdates">
                <text>{{ $t('market.redactionEngineUpdateButton') }}</text>
              </view>
            </template>
            <!-- Skill：安装 / 更新 / 卸载 + 生效方式三档 -->
            <template v-if="spec.kind === 'skill'">
              <view
                v-if="marketInfo && !installedInfo && !needsPurchase"
                class="mdp-btn primary"
                :class="{ busy }"
                @tap="doInstallSkill"
              >
                <text>{{ busy ? $t('market.installingEllipsis') : $t('market.install') }}</text>
              </view>
              <!-- 本机创建的 Skill 不给「重新安装」：那会用广场里的副本覆盖本机原稿 -->
              <view
                v-else-if="marketInfo && installedInfo && !isBuiltinRedaction && !installedInfo.authoredLocally"
                class="mdp-btn"
                :class="{ busy }"
                @tap="doInstallSkill"
              >
                <text>{{ busy ? $t('market.processingEllipsis') : $t('market.reinstallOrUpdate') }}</text>
              </view>
              <!-- 一句话写 Skill：本机创建的可一键发布到官网 Marketplace，供其他律师安装 -->
              <template v-if="installedInfo && installedInfo.authoredLocally">
                <view class="mdp-btn primary" :class="{ busy }" @tap="doPublishSkill">
                  <text>{{ busy ? $t('market.publishingEllipsis') : (skillPublishState === 'published' ? $t('market.publishUpdateBtn') : $t('market.publishBtn')) }}</text>
                </view>
                <text class="mdp-action-hint">{{ skillPublishState === 'published'
                  ? (installedInfo.publishedVersion ? $t('market.publishedVersionHint', { version: installedInfo.publishedVersion }) : $t('market.publishedHint'))
                  : $t('market.publishHint') }}</text>
              </template>
              <!-- 面板型 skill（背后挂着左栏面板）按插件呈现：只有启用/停用。
                   「生效方式三档」是对话型 skill 的概念，对面板讲不通——设成 manual
                   会让面板里的 kick-off 按钮点了没反应。判据见 leftSidebarPlugins.js。
                   挂着原生资源包（packId 非空）的再加一层：包没就绪前不给开关，
                   见 docs/NATIVE_PACK_DISTRIBUTION.md §4.3/§7.1。 -->
              <template v-if="installedInfo && !installedInfo.sourcePluginId && (isPanel || packId)">
                <text v-if="packRevokedState" class="mdp-pack-revoked">{{ $t('market.packRevokedNotice') }}</text>
                <view v-else-if="packId && packDownloading" class="mdp-pack-progress">
                  <text>{{ packProgressText }}</text>
                </view>
                <template v-else-if="packId && packFailed">
                  <text class="mdp-pack-error">{{ packFailureText($t, packStatusInfo) }}</text>
                  <view class="mdp-btn" :class="{ busy: packBusy }" @tap="doInstallPack">
                    <text>{{ $t('common.retry') }}</text>
                  </view>
                </template>
                <view v-else-if="packId && !packReady" class="mdp-btn primary" :class="{ busy: packBusy }" @tap="doInstallPack">
                  <text>{{ packBusy ? $t('market.installingEllipsis') : packInstallLabel }}</text>
                </view>
                <template v-else>
                  <view class="mdp-switch-row">
                    <text class="mdp-switch-label">{{ installedInfo.enabled ? $t('market.enabledTag') : $t('market.disabledTag') }}</text>
                    <AwdSwitch :checked="!!installedInfo.enabled" @change="onPanelSkillToggle" />
                  </view>
                  <!-- 资源包追新（dev-board#499）：应用更新不等于资源包更新，
                       后台每天自动追一次，这里给的是手动的那条路 -->
                  <template v-if="packUpdateAvailable">
                    <text class="mdp-pack-update">{{ $t('market.packUpdateAvailable', { version: packLatestVersion }) }}</text>
                    <view class="mdp-btn primary" :class="{ busy: packBusy }" @tap="doUpgradePack">
                      <text>{{ packBusy ? $t('market.packUpgradingEllipsis') : $t('market.packUpgradeBtn') }}</text>
                    </view>
                  </template>
                </template>
              </template>
              <AwdSelect
                v-else-if="installedInfo && !installedInfo.sourcePluginId"
                :range="ACTIVATION_LABELS"
                :value="activationIndex"
                @change="onActivationChange"
              >
                <view class="mdp-btn">
                  <text>{{ $t('market.activationModeLabel', { mode: ACTIVATION_LABELS[activationIndex] }) }}</text>
                </view>
              </AwdSelect>
              <component
                :is="'button'"
                v-if="installedInfo && !isPanel"
                type="button"
                class="mdp-btn"
                :class="{ busy: exportingSkillMd }"
                :disabled="exportingSkillMd"
                @click="doExportSkillMd"
              >
                <text>{{ exportingSkillMd ? $t('market.exportingSkillMd') : $t('market.exportSkillMdBtn') }}</text>
              </component>
              <text v-if="installedInfo && installedInfo.sourcePluginId" class="mdp-action-hint">{{ $t('market.activationHintSourcePlugin') }}</text>
              <view
                v-if="installedInfo && (marketInfo || installedInfo.authoredLocally || installedInfo.importedFormat === 'skill-md') && !installedInfo.sourcePluginId"
                class="mdp-btn danger"
                :class="{ busy }"
                @tap="doUninstallSkill"
              >
                <text>{{ $t('market.uninstallBtn') }}</text>
              </view>
              <view
                v-else-if="installedInfo && packId && !installedInfo.sourcePluginId"
                class="mdp-btn danger"
                :class="{ busy }"
                @tap="doUninstallPack"
              >
                <text>{{ $t('market.uninstallBtn') }}</text>
              </view>
            </template>

            <!-- 插件：安装（带权限确认）/ 启停 / 卸载 -->
            <template v-else>
              <view
                v-if="marketInfo && !installedInfo && !needsPurchase && !hostUpdateNeeded && !marketInfo.notIncluded"
                class="mdp-btn primary"
                :class="{ busy }"
                @tap="doInstallPlugin"
              >
                <text>{{ busy ? $t('market.installingEllipsis') : $t('market.install') }}</text>
              </view>
              <component
                :is="'button'"
                v-else-if="pluginUpdateAvailable && !needsPurchase"
                type="button"
                class="mdp-btn primary"
                :class="{ busy }"
                :disabled="busy"
                @click="doInstallPlugin"
              >
                <text>{{ busy ? $t('market.updatingEllipsis') : $t('market.updateToVersion', { version: marketInfo.version }) }}</text>
              </component>
              <view v-if="installedInfo" class="mdp-switch-row">
                <text class="mdp-switch-label">{{ installedInfo.enabled ? $t('market.enabledTag') : $t('market.disabledTag') }}</text>
                <AwdSwitch :checked="!!installedInfo.enabled" :disabled="busy || !!installedInfo.revokedReason || !!installedInfo.incompatibleReason" @change="onPluginToggle" />
              </view>
              <view
                v-if="installedInfo && marketInfo"
                class="mdp-btn danger"
                :class="{ busy }"
                @tap="doUninstallPlugin"
              >
                <text>{{ $t('market.uninstallBtn') }}</text>
              </view>
            </template>
          </view>

          <!-- W39: this version needs a newer app; installing would be refused by the install gate anyway -->
          <!-- dev-board#1941: the Clean Enterprise Build leaves this plugin out; the install gate refuses it too -->
          <text v-if="spec.kind === 'plugin' && marketInfo && marketInfo.notIncluded && !installedInfo" class="mdp-purchase-hint" role="note">{{ $t('components.notIncludedState') }}</text>
          <text v-if="hostUpdateNeeded" class="mdp-purchase-hint mdp-host-update" role="note">{{ installedInfo ? $t('market.updateNeedsNewerApp', { version: marketInfo.version, app: marketInfo.requiresHostVersion }) : $t('market.installNeedsNewerApp', { app: marketInfo.requiresHostVersion }) }}</text>
          <text v-if="pluginActionError" class="mdp-purchase-hint" role="alert">{{ pluginActionError }}</text>
          <text v-if="pluginActionHint" class="mdp-purchase-hint" role="status">{{ pluginActionHint }}</text>
          <view v-if="spec.kind === 'plugin' && pendingToolChangeCount" class="mdp-tool-approval" role="alert">
            <text class="mdp-purchase-hint">{{ $t('market.toolApprovalBanner', { count: pendingToolChangeCount }) }}</text>
            <view class="mdp-btn" :class="{ busy }" @tap="reviewToolChanges"><text>{{ $t('market.toolApprovalReview') }}</text></view>
          </view>
          <text v-if="spec.kind === 'plugin' && installedInfo && (installedInfo.revokedReason || installedInfo.incompatibleReason)" class="mdp-purchase-hint">{{ installedInfo.revokedReason || installedInfo.incompatibleReason }}</text>
          <text v-if="purchaseHint" class="mdp-purchase-hint">{{ purchaseHint }}</text>
        </view>
      </view>

      <view class="mdp-divider"></view>

      <view v-if="loading" class="mdp-loading"><text>{{ $t('market.loadingEllipsis') }}</text></view>
      <view v-else-if="!marketInfo && !installedInfo" class="mdp-loading">
        <text>{{ busy ? $t('market.installingEllipsis') : loadError ? $t('market.loadFailedPrefix', { error: loadError }) : $t('market.itemNotFound') }}</text>
      </view>

      <template v-else>
        <!-- 适用场景（Skill）：把触发词翻译成「什么时候找它」，工具清单不在这里刷存在感 -->
        <view v-if="spec.kind === 'skill' && triggerList.length" class="mdp-section">
          <text class="mdp-sec-title">{{ $t('market.whenToUse') }}</text>
          <view class="mdp-scenario">
            <text class="mdp-scenario-lead">{{ $t('market.scenarioLead') }}</text>
            <view class="mdp-triggers">
              <text v-for="(t, i) in triggerList" :key="i" class="mdp-trigger">{{ $t('market.triggerWrap', { trigger: t }) }}</text>
            </view>
            <text class="mdp-sec-note">{{ $t('market.scenarioNote') }}</text>
          </view>
        </view>

        <!-- 声明能力（插件）：安全相关，保持显眼 -->
        <view v-if="spec.kind === 'plugin'" class="mdp-section">
          <text class="mdp-sec-title">{{ $t('market.declaredCapability') }}</text>
          <text class="mdp-sec-body">{{ pluginPermissionText }}</text>
          <text class="mdp-sec-note">{{ $t('market.pluginPermissionNote') }}</text>
        </view>

        <!-- 插件设置（规范 v2.9 P4）：manifest.settings 声明的配置项，写入只经这张表单 -->
        <view v-if="spec.kind === 'plugin' && installedInfo && pluginSettings.length" class="mdp-section">
          <text class="mdp-sec-title">{{ $t('market.pluginSettingsTitle') }}</text>
          <view v-for="s in pluginSettings" :key="s.key" class="mdp-set-row">
            <view class="mdp-set-head">
              <text class="mdp-set-label">{{ s.label || s.key }}</text>
              <AwdSwitch
                v-if="s.type === 'boolean'"
                :checked="settingsDraft[s.key] === 'true'"
                @change="v => { settingsDraft[s.key] = v ? 'true' : 'false' }"
              />
            </view>
            <view v-if="s.type === 'select'" class="mdp-set-options">
              <text
                v-for="o in (s.options || [])"
                :key="o"
                class="mdp-set-opt"
                :class="{ on: settingsDraft[s.key] === o }"
                @tap="settingsDraft[s.key] = o"
              >{{ o }}</text>
            </view>
            <input
              v-else-if="s.type !== 'boolean'"
              class="mdp-set-input"
              :password="!!s.secret"
              v-model="settingsDraft[s.key]"
              :placeholder="s.description || ''"
            />
            <text v-if="s.description && (s.type === 'boolean' || s.type === 'select')" class="mdp-sec-note">{{ s.description }}</text>
          </view>
          <view class="mdp-btn primary mdp-set-save" :class="{ busy: settingsBusy }" @tap="doSaveSettings">
            <text>{{ settingsBusy ? $t('market.savingEllipsis') : $t('market.saveSettings') }}</text>
          </view>
        </view>

        <PluginConnectionSettings v-if="spec.kind === 'plugin' && installedInfo && installedInfo.enabled && (installedInfo.permissions || []).includes('network')"
          :key="spec.id" :plugin-id="spec.id" />

        <!-- 样式画像（规范 v2.9 P4）：插件贡献的画像可设为全局默认（写端导出走它） -->
        <view v-if="spec.kind === 'plugin' && installedInfo && ownStyleProfiles.length" class="mdp-section">
          <text class="mdp-sec-title">{{ $t('market.styleProfilesTitle') }}</text>
          <view v-for="p in ownStyleProfiles" :key="p.id" class="mdp-kv-row">
            <text class="mdp-k">{{ p.name || p.id }}</text>
            <text class="mdp-v mdp-link" @tap="toggleStyleProfile(p)">
              {{ p.selected ? $t('market.profileSelected') : $t('market.profileSelect') }}
            </text>
          </view>
          <text class="mdp-sec-note">{{ $t('market.styleProfileNote') }}</text>
        </view>

        <!-- 外观皮肤（contributes.themes）：插件贡献的双模式色彩令牌，一键切换工作台皮肤 -->
        <view v-if="spec.kind === 'plugin' && installedInfo && ownThemes.length" class="mdp-section">
          <text class="mdp-sec-title">{{ $t('market.themesTitle') }}</text>
          <view v-for="th in ownThemes" :key="th.id" class="mdp-theme-row">
            <view class="mdp-theme-main">
              <view class="mdp-theme-head">
                <text class="mdp-theme-name">{{ th.name || th.id }}</text>
                <view v-if="th.previewSwatches && th.previewSwatches.length" class="mdp-theme-swatches">
                  <view
                    v-for="(sw, si) in th.previewSwatches"
                    :key="si"
                    class="mdp-theme-dot"
                    :style="{ background: sw }"
                  ></view>
                </view>
              </view>
              <text v-if="th.description" class="mdp-sec-note">{{ th.description }}</text>
            </view>
            <text class="mdp-v mdp-link" @tap="toggleTheme(th)">
              {{ th.selected ? $t('market.themeSelected') : $t('market.themeSelect') }}
            </text>
          </view>
          <text class="mdp-sec-note">{{ $t('market.themeNote') }}</text>
          <iframe
            v-if="themePreviewUrl"
            ref="themePreview"
            :src="themePreviewUrl"
            @load="pushThemePreview"
            class="mdp-theme-preview-frame"
            sandbox="allow-scripts"
          ></iframe>
        </view>

        <!-- 详细信息：工具权限压缩为一行人话摘要，不再枚举内部工具名 -->
        <view class="mdp-section">
          <text class="mdp-sec-title">{{ $t('market.detailInfo') }}</text>
          <view class="mdp-kv">
            <view v-if="spec.kind === 'skill' && toolSummary" class="mdp-kv-row">
              <text class="mdp-k">{{ $t('market.kvToolPermission') }}</text><text class="mdp-v">{{ toolSummary }}</text>
            </view>
            <view v-if="marketInfo" class="mdp-kv-row">
              <text class="mdp-k">{{ $t('market.kvPrice') }}</text><text class="mdp-v">{{ priceDetailText }}</text>
            </view>
            <view class="mdp-kv-row"><text class="mdp-k">{{ $t('market.kvId') }}</text><text class="mdp-v mono">{{ spec.id }}</text></view>
            <view v-if="display.version" class="mdp-kv-row"><text class="mdp-k">{{ installedInfo ? $t('market.installedVersion') : $t('market.kvVersion') }}</text><text class="mdp-v">v{{ display.version }}</text></view>
            <view v-if="installedInfo && marketInfo && marketInfo.version && !marketInfo.bundled && !isBuiltinRedaction" class="mdp-kv-row"><text class="mdp-k">{{ $t('market.latestVersion') }}</text><text class="mdp-v">{{ latestVersionText }}</text></view>
            <view v-if="display.author" class="mdp-kv-row"><text class="mdp-k">{{ $t('market.kvAuthor') }}</text><text class="mdp-v">{{ display.author }}</text></view>
            <view v-if="display.license" class="mdp-kv-row"><text class="mdp-k">{{ $t('market.kvLicense') }}</text><text class="mdp-v">{{ display.license }}</text></view>
            <view v-if="installedInfo && installedInfo.provenance" class="mdp-kv-row"><text class="mdp-k">{{ $t('market.kvProvenance') }}</text><text class="mdp-v">{{ installedInfo.provenance }}</text></view>
            <view v-if="display.updatedAt" class="mdp-kv-row"><text class="mdp-k">{{ $t('market.kvUpdatedAt') }}</text><text class="mdp-v">{{ display.updatedAt }}</text></view>
            <view class="mdp-kv-row"><text class="mdp-k">{{ $t('market.kvSource') }}</text><text class="mdp-v">{{ sourceText }}</text></view>
            <view v-if="display.homepage" class="mdp-kv-row">
              <text class="mdp-k">{{ $t('market.kvHomepage') }}</text>
              <text class="mdp-v mdp-link" @tap="$emit('open-url', display.homepage)">{{ display.homepage }}</text>
            </view>
            <!-- 第三方内容署名（如随 skill 分发的 vendor 引擎）：MIT 等许可要求保留的版权声明 -->
            <view v-for="(c, ci) in display.credits" :key="ci" class="mdp-kv-row">
              <text class="mdp-k">{{ $t('market.kvCredits') }}</text><text class="mdp-v">{{ c }}</text>
            </view>
          </view>
        </view>
      </template>
    </view>
  </scroll-view>
</template>

<script>
import { errorText } from '@/utils/errorToast.js'
import { packFailureText } from '@/utils/packFailureText.js'
import { isVerdictless, marketFailureText } from '@/utils/marketActionFailure.js'
// 插件广场详情 tab（VS Code 扩展详情页形态）。spec = { kind: 'skill'|'plugin', id, name }
// 由左栏 MarketSidebarPanel 点行打开。自行拉取市场与已安装两份数据合成视图，
// 装/卸/启停后通过 uni.$emit('awd:market-changed') 通知左栏刷新。
import { getBundledPlugins, installBundledPlugin, getPlugins, getSkills, getSkillMarket, getPluginMarket, installMarketSkill, uninstallMarketSkill, publishSkill, exportSkillMd, installMarketPlugin, uninstallMarketPlugin, setPluginEnabled, setSkillActivation, packStatus, packInfo, packInstall, packUpgrade, packUninstall, getPluginSettings, savePluginSettings, getContributedStyleProfiles, selectContributedStyleProfile, getContributedThemes, selectContributedTheme, resolvePluginEntryUrl, resolvePluginIconUrl } from '@/services/api.js'
import { APP_LANGUAGE_EVENT, getAppLanguage } from '@/utils/appLanguage.js'
import { setActiveSkin, getResolvedTheme, collectThemeTokens, APP_THEME_EVENT } from '@/utils/appTheme.js'
import { ICONS } from '@/config/icons.js'
import { getPluginAvatarUrl, getPluginGlyphPaths, usablePluginAvatar, markPluginIconBroken } from '@/config/pluginIcons.js'
import { buildVoiceGroupSkill } from '@/config/leftSidebarPlugins.js'
import { isAiWorkflowSkill } from '@/utils/chatSelectableSkills.mjs'
import { formatPrice, isPaid, paidState, priceCentsOf, priceLabel, purchaseUrl } from '@/utils/marketPricing.js'
import { mergePluginCatalog, isPluginUpdateAvailable, isNewerVersion } from '@/utils/marketUpdates.js'
import { pendingToolChanges, promptToolApproval } from '@/utils/pluginToolApproval.js'
import PluginConnectionSettings from '@/components/PluginConnectionSettings.vue'
import { openExternalUrl } from '@/utils/externalLink.js'
import { refreshEntitlements } from '@/composables/useEntitlement.js'
import { requireAccount } from '@/utils/requireAccount.js'
import { publishState } from '@/utils/authoredSkills.mjs'
import { t } from '@/i18n'
import AwdSelect from '@/components/AwdSelect.vue'
import AwdSwitch from '@/components/AwdSwitch.vue'
import { formatDownloads } from '@/utils/marketContent.js'

const CATEGORY_GLYPHS = {
  contract: ICONS.catContract,
  litigation: ICONS.catLitigation,
  compliance: ICONS.catCompliance,
  research: ICONS.catResearch,
  corporate: ICONS.catCorporate,
  office: ICONS.catOffice,
  other: ICONS.catOther,
}

const CATEGORY_LABELS = {
  get contract() { return t('market.catContract') },
  get litigation() { return t('market.catLitigation') },
  get compliance() { return t('market.catCompliance') },
  get research() { return t('market.catResearch') },
  get corporate() { return t('market.catCorporate') },
  get office() { return t('market.catOffice') },
  get other() { return t('market.catOther') },
}

const PERMISSION_LABELS = {
  get file_read() { return t('market.permFileRead') },
  get file_write() { return t('market.permFileWrite') },
  get network() { return t('market.permNetwork') },
  get im() { return t('market.permIm') },
  get notifications() { return t('market.permNotifications') },
  get editor() { return t('market.permEditor') },
  get ai() { return t('market.permAi') },
  get speech() { return t('market.permSpeech') },
  get tasks() { return t('market.permTasks') },
  get clipboard() { return t('market.permClipboard') },
  get lawfirm() { return t('market.permLawfirm') },
  get worklog_read() { return t('market.permWorklogRead') },
  get project_create() { return t('market.permProjectCreate') },
}

/**
 * 三段版本号比较（与后端 NativePackService.compareSemver 同口径）：
 * 只比 major.minor.patch，段里的非数字后缀截掉。用来判「资源包有没有新版」。
 */
function compareVersions(a, b) {
  const parse = (v) => String(v || '0').split('.')
  const pa = parse(a)
  const pb = parse(b)
  for (let i = 0; i < 3; i++) {
    const na = parseInt(pa[i], 10) || 0
    const nb = parseInt(pb[i], 10) || 0
    if (na !== nb) return na > nb ? 1 : -1
  }
  return 0
}

const ACTIVATION_MODES = ['auto', 'manual', 'disabled']
const BUILTIN_PLUGIN_NAME_KEYS = {
  search: 'config.sidebar.search',
  voice: 'config.sidebar.voice',
  desensitize: 'config.sidebar.desensitize',
  'litigation-visual': 'config.sidebar.litigationVisual',
  calendar: 'calendar.railSchedule',
  favorites: 'config.tools.favorites',
  clipboard: 'config.tools.clipboard',
  insight: 'insight.title',
  'tencent-meeting': 'workbench.pluginLabels.tencentMeeting',
  baoqingtian: 'workbench.pluginLabels.baoqingtian',
  'dpia-workbench': 'workbench.pluginLabels.dpiaWorkbench',
  'lawfirm-management': 'workbench.pluginLabels.lawfirmManagement',
  'project-im': 'workbench.pluginLabels.projectIm',
}

export default {
  name: 'MarketDetailPane',
  components: { AwdSelect, AwdSwitch, PluginConnectionSettings },
  props: {
    spec: {
      type: Object,
      required: true,
    },
  },
  emits: ['open-url', 'title-change'],
  // 工作台 provide 的设置标签入口；宿主不是工作台时为 null
  inject: { openSettingsTab: { default: null } },
  data() {
    return {
      loading: true,
      reloadGeneration: 0,
      loadError: '',
      marketInfo: null,
      installedInfo: null,
      busy: false,
      exportingSkillMd: false,
      pluginActionError: '',
      // dev-board#2153 R3: the version a failed install was for; once a reload shows it installed, the error is stale
      installFailedTarget: '',
      // another surface (left list, Marketplace page) is installing this item: show progress here, not the old failure
      otherSurfaceBusy: false,
      pluginActionHint: '',
      // 是否已连接官网账户；随广场列表响应下发（付费未购项据此在「购买」与「需连接账户」之间选）
      accountConnected: false,
      // 原生资源包（native pack）状态，见 docs/NATIVE_PACK_DISTRIBUTION.md §4.3
      packMeta: null,       // packInfo() 结果 {latestVersion, totalSize}，懒加载
      packStatusInfo: null, // packStatus() 结果 {state, bytesDownloaded, bytesTotal, error}
      packBusy: false,
      packTimer: null,
      // 声明式贡献点（规范 v2.9 P4）
      pluginSettings: [],   // manifest.settings 声明 + 当前值（secret 已掩码）
      settingsDraft: {},    // 表单草稿；secret 项只保存被用户改过的（掩码值原样 = 未改）
      settingsBusy: false,
      contributionGeneration: 0,
      settingsGeneration: 0,
      ownStyleProfiles: [], // 本插件贡献的样式画像 + 是否被选为全局默认
      ownThemes: [],        // 本插件贡献的外观皮肤 + 是否当前启用
    }
  },
  computed: {
    /** 本机创建的 Skill 的发布状态：'none'（非本机创建）/'unpublished'/'published'。 */
    skillPublishState() {
      return this.spec && this.spec.kind === 'skill' ? publishState(this.installedInfo) : 'none'
    },
    ACTIVATION_LABELS() {
      return [
        this.$t('market.activationAuto'),
        this.$t('market.activationManual'),
        this.$t('market.activationDisabled'),
      ]
    },
    isPaidItem() {
      return isPaid(this.marketInfo)
    },
    /** 'free' | 'purchased' | 'buy' | 'need-account'；marketInfo 为空（本机项）按免费 */
    paidStateValue() {
      return paidState(this.marketInfo, this.accountConnected)
    },
    /** 付费且未购：动作区换成购买引导，不给安装按钮 */
    needsPurchase() {
      return this.paidStateValue === 'buy' || this.paidStateValue === 'need-account'
    },
    /** 标题行徽章：免费 / 金额 / 已购买 */
    priceBadge() {
      return priceLabel(this.marketInfo)
    },
    priceText() {
      return formatPrice(priceCentsOf(this.marketInfo))
    },
    priceDetailText() {
      if (!this.isPaidItem) return this.$t('market.free')
      if (!this.priceText) return '—'
      const base = this.priceText + this.$t('market.onetimePurchase')
      return this.marketInfo && this.marketInfo.purchased ? base + this.$t('market.purchasedSuffix') : base
    },
    purchaseHint() {
      if (!this.needsPurchase) return ''
      if (this.paidStateValue === 'need-account') {
        return this.$t('market.needAccountHint')
      }
      return this.$t('market.buyHint')
    },
    headAvatarUrl() {
      if (this.spec.kind !== 'plugin') return null
      const mapped = typeof getPluginAvatarUrl === 'function' ? getPluginAvatarUrl(this.spec.id) : null
      // dev-board#2134: installed copy's own manifest icon when there is no host glyph
      return usablePluginAvatar(mapped || resolvePluginIconUrl(this.spec.id, this.installedInfo && this.installedInfo.icon))
    },
    headGlyph() {
      if (this.spec.kind === 'plugin') {
        return typeof getPluginGlyphPaths === 'function' ? getPluginGlyphPaths(this.spec.id) : ICONS.blocks
      }
      const cat = (this.marketInfo?.category || this.installedInfo?.category) || 'other'
      return CATEGORY_GLYPHS[cat] || CATEGORY_GLYPHS.other
    },
    isBuiltinRedaction() {
      return this.spec.kind === 'skill' && this.spec.id === 'desensitize'
        && !!this.installedInfo && !this.installedInfo.sourcePluginId
    },
    pendingToolChangeCount() {
      return this.spec.kind === 'plugin' ? pendingToolChanges(this.installedInfo).length : 0
    },
    hostUpdateNeeded() {
      // Not installed: the install itself needs a newer app. Installed: only when the listed version is newer.
      const m = this.marketInfo
      if (this.spec.kind !== 'plugin' || !m || !m.requiresHostVersion) return false
      return !this.installedInfo || m.version !== this.installedInfo.version
    },
    // dev-board#2170: a registry entry older than (or equal to) the installed version is not "latest"; same comparison as the badges and Update all
    latestVersionText() {
      const latest = this.marketInfo && this.marketInfo.version
      return isNewerVersion(latest, this.installedInfo && this.installedInfo.version) ? 'v' + latest : this.$t('market.upToDate')
    },
    pluginUpdateAvailable() {
      return this.spec.kind === 'plugin' && isPluginUpdateAvailable(this.marketInfo, this.installedInfo)
    },
    display() {
      // An unrelated catalogue entry with the same ID is not the installed package.
      const localPlugin = this.spec.kind === 'plugin' && this.installedInfo
        && this.installedInfo.installationSource !== 'market'
      const m = localPlugin ? {} : (this.marketInfo || {})
      const i = this.installedInfo || {}
      const downloads = m.downloads
      const cat = m.category || i.category
      const builtinName = typeof this.builtinPluginName === 'function' ? this.builtinPluginName() : ''
      return {
        name: builtinName || m.name || i.name || this.spec.name || this.spec.id,
        description: (this.isBuiltinRedaction ? i.description : m.description) || i.description || '',
        author: m.authorDisplayName || m.author || i.author || '',
        version: this.installedInfo ? (i.version || '') : (m.version || ''),
        license: m.license || i.license || '',
        // credits（第三方引擎署名）目前只有本机 skill 会带；官网 registry 契约暂未收录该字段
        credits: i.credits || m.credits || [],
        downloads: formatDownloads(downloads, this.$i18n && this.$i18n.locale),
        downloadsRaw: Number(downloads) || 0,
        categoryLabel: this.spec.kind === 'skill' && cat ? (CATEGORY_LABELS[cat] || this.$t('market.catOther')) : '',
        updatedAt: m.updatedAt ? String(m.updatedAt).slice(0, 10) : '',
        homepage: m.homepage || i.homepage || '',
      }
    },
    triggerList() {
      return this.marketInfo?.triggers || this.installedInfo?.triggers || []
    },
    /** Skill 与插件是两种东西：一句话讲清性质，别让用户靠徽章猜 */
    kindNote() {
      if (this.spec.kind === 'plugin') {
        return this.$t('market.kindNotePlugin')
      }
      if (this.isPanel) return this.$t('market.panelPluginHint')
      return this.$t('market.kindNoteSkill')
    },
    /** 工具名是给机器看的；给用户压缩成能力域的人话摘要 */
    toolSummary() {
      const item = this.marketInfo || this.installedInfo || {}
      const tools = item.allowedTools || []
      if (!tools.length) return ''
      const domains = []
      const has = (re) => tools.some(t => re.test(t))
      if (has(/^doc_|^read_document|^write_docx|_docx$/)) domains.push(this.$t('market.domainDoc'))
      if (has(/^sheet_/)) domains.push(this.$t('market.domainSheet'))
      if (has(/^pptx_/)) domains.push(this.$t('market.domainSlides'))
      if (has(/^pdf_/)) domains.push(this.$t('market.domainPdf'))
      if (has(/^law_|^get_law_/)) domains.push(this.$t('market.domainLaw'))
      if (has(/search_web|browse_url|deep_search/)) domains.push(this.$t('market.domainWeb'))
      if (has(/^read_file$|^write_file$|^list_files$|project_files|extract_file_text/)) domains.push(this.$t('market.domainFiles'))
      if (has(/memory/)) domains.push(this.$t('market.domainMemory'))
      if (has(/evidence/)) domains.push(this.$t('market.domainEvidence'))
      const head = domains.length ? domains.join(this.$t('market.listSeparator')) : this.$t('market.domainGeneral')
      return this.$t('market.toolSummaryText', { domains: head, count: tools.length })
    },
    pluginPermissionText() {
      const item = this.installedInfo || this.marketInfo || {}
      const parts = []
      const toolCount = item.toolCount != null ? item.toolCount : (item.tools || []).length
      if (toolCount) parts.push(this.$t('market.providesTools', { count: toolCount }))
      const perms = (item.permissions || []).map(p => PERMISSION_LABELS[p] || p)
      parts.push(perms.length ? this.$t('market.requiresPerms', { perms: perms.join(this.$t('market.listSeparator')) }) : this.$t('market.noSensitiveCapability'))
      return parts.join(' · ')
    },
    activationIndex() {
      const s = this.installedInfo
      if (!s) return 0
      const mode = s.activationMode || (s.enabled ? 'auto' : 'disabled')
      const idx = ACTIVATION_MODES.indexOf(mode)
      return idx >= 0 ? idx : 0
    },
    /** 背后挂着左栏面板的 skill：详情页也按插件呈现（开关，而不是生效方式三档）。
        「语音」合并插件条目（spec.group）同理——它就是一个面板。 */
    isPanel() {
      return this.spec && this.spec.kind === 'skill' && (this.spec.group || !isAiWorkflowSkill(this.spec))
    },
    /** 该 skill 挂着的原生资源包 id；来自 /api/skills/list 的 packId 字段，没有就是普通 skill */
    packId() {
      return (this.installedInfo && this.installedInfo.packId) || (this.marketInfo && this.marketInfo.packId) || null
    },
    packReady() {
      return !!(this.installedInfo && this.installedInfo.packReady)
    },
    packDownloading() {
      const state = this.packStatusInfo && this.packStatusInfo.state
      return state === 'downloading' || state === 'verifying' || state === 'installing'
    },
    packFailed() {
      return !!this.packStatusInfo && this.packStatusInfo.state === 'failed'
    },
    packRevokedState() {
      return !!this.packStatusInfo && this.packStatusInfo.state === 'revoked'
    },
    /** registry 上的最新版本号：优先用懒加载的 packInfo（实时拉的），退回 status 里的内存快照 */
    packLatestVersion() {
      return (this.packMeta && this.packMeta.latestVersion)
        || (this.packStatusInfo && this.packStatusInfo.latestVersion)
        || ''
    },
    /**
     * 本机装的这版落后于 registry。两个版本号都拿到才判——拿不到就什么都不显示
     * （「不知道」不等于「已是最新」，更不等于「有更新」）。
     */
    packUpdateAvailable() {
      if (!this.packId || !this.packReady || this.packDownloading || this.packRevokedState) return false
      const installed = this.packStatusInfo && this.packStatusInfo.installedVersion
      if (!installed || !this.packLatestVersion) return false
      return compareVersions(this.packLatestVersion, installed) > 0
    },
    /** 资源包体积（MB，一位小数），来自懒加载的 packInfo 或已有的 status 快照；两边都没有就留空 */
    packSizeMB() {
      const bytes = (this.packMeta && this.packMeta.totalSize) || (this.packStatusInfo && this.packStatusInfo.bytesTotal) || 0
      if (!bytes) return ''
      return (bytes / (1024 * 1024)).toFixed(1)
    },
    packInstallLabel() {
      return this.packSizeMB
        ? this.$t('market.installNeedsPackSized', { size: this.packSizeMB })
        : this.$t('market.installNeedsPackNoSize')
    },
    packProgressText() {
      const s = this.packStatusInfo
      if (!s) return ''
      const total = s.bytesTotal || 0
      if (total > 0) {
        return this.$t('market.packDownloadingProgress', {
          downloaded: ((s.bytesDownloaded || 0) / (1024 * 1024)).toFixed(1),
          total: (total / (1024 * 1024)).toFixed(1),
        })
      }
      return this.$t('market.packDownloadingEllipsis')
    },
    uninstallPackHint() {
      return this.packSizeMB
        ? this.$t('market.uninstallPackConfirmSized', { size: this.packSizeMB })
        : this.$t('market.uninstallPackConfirmPlain')
    },
    sourceText() {
      if (this.installedInfo?.sourcePluginId) return this.$t('market.sourceBuiltinPlugin', { id: this.installedInfo.sourcePluginId })
      if (this.installedInfo?.importedFormat === 'skill-md') return this.$t('market.sourceImportedSkillMd')
      if (this.spec.kind === 'plugin' && this.installedInfo) {
        if (this.installedInfo.installationSource === 'market') return this.$t('market.sourceOfficialMarket')
        if (this.installedInfo.installationSource === 'bundled') return this.$t('pluginPlatform.bundled')
        return this.$t('market.sourceLocal')
      }
      if (this.marketInfo?.bundled) return this.$t('pluginPlatform.bundled')
      if (this.marketInfo) return this.$t('market.sourceOfficialMarket')
      return this.$t('market.sourceLocal')
    },
    themePreviewUrl() {
      if (this.spec.kind !== 'plugin' || !this.installedInfo || !this.installedInfo.enabled || !this.ownThemes.length) return ''
      const entry = this.installedInfo.frontendEntry || this.marketInfo?.frontendEntry || ''
      return entry ? resolvePluginEntryUrl(this.spec.id, entry) : ''
    },
  },
  watch: {
    'spec.projectId'() { this.loadContribution() },
    '$i18n.locale'() {
      if (typeof this.$emit === 'function' && this.display && this.display.name) {
        this.$emit('title-change', this.display.name)
      }
    },
  },
  mounted() {
    uni.$on(APP_THEME_EVENT, this.pushThemePreview)
    uni.$on(APP_LANGUAGE_EVENT, this.pushThemePreview)
    uni.$on('awd:account-changed', this.loadContribution)
    this.reload()
    uni.$on('awd:market-changed-from-sidebar', this.reload)
    uni.$on('awd:market-update-checked', this.onUpdatesChecked)
    uni.$on('awd:market-action', this.onOtherSurfaceAction)
  },
  beforeUnmount() {
    this.reloadGeneration++
    this.contributionGeneration++
    this.settingsGeneration++
    uni.$off(APP_THEME_EVENT, this.pushThemePreview)
    uni.$off(APP_LANGUAGE_EVENT, this.pushThemePreview)
    uni.$off('awd:account-changed', this.loadContribution)
    uni.$off('awd:market-changed-from-sidebar', this.reload)
    uni.$off('awd:market-update-checked', this.onUpdatesChecked)
    uni.$off('awd:market-action', this.onOtherSurfaceAction)
    this.stopPackPoll()
  },
  methods: {
    packFailureText(t, status) { return packFailureText(t, status) },
    iconBroken(url) {
      markPluginIconBroken(url)
    },
    builtinPluginName() {
      const builtinKey = this.spec && this.spec.kind === 'plugin' && this.spec.id
        ? BUILTIN_PLUGIN_NAME_KEYS[this.spec.id]
        : ''
      if (!builtinKey || typeof this.$t !== 'function') return ''
      const val = this.$t(builtinKey)
      return val && val !== builtinKey ? val : ''
    },
    pushThemePreview() {
      this.$refs.themePreview?.contentWindow?.postMessage({
        awd: 1, type: 'theme', theme: getResolvedTheme(), tokens: collectThemeTokens(), language: getAppLanguage(),
      }, '*')
    },
    onOtherSurfaceAction(p) {
      if (!p || p.id !== this.spec.id) return
      if (p.busy) {
        if (this.busy) return
        this.busy = true
        this.otherSurfaceBusy = true
        this.pluginActionError = ''
        this.pluginActionHint = ''
        this.installFailedTarget = ''
        return
      }
      if (!this.otherSurfaceBusy) return
      this.otherSurfaceBusy = false
      this.busy = false
      return this.reload()
    },
    onUpdatesChecked() {
      if (this.loading || this.busy) return
      return this.reload(false)
    },
    async reload(refreshContributions = true) {
      const generation = ++this.reloadGeneration
      if (refreshContributions) this.loading = true
      this.loadError = ''
      // 广场不可达要如实说：本页没有市场数据时按钮区是空的，若再不给原因，
      // 用户看到的就是「有标题、没价格、没按钮」的哑页面——尤其付费项本来也没有安装按钮
      let marketError = null
      const keepMarketError = (e) => { marketError = e; return null }
      try {
        if (this.spec.group) {
          // 「语音」合并插件（dev-board#66）：本机成员 skill 合成一个视图。
          // 'voice' 不是 registry 条目，不去在线广场查——marketInfo 恒空，
          // 动作区因此只剩启停开关（没有安装/卸载，内置插件本就不可卸载）。
          const iRes = await getSkills().catch(() => null)
          if (generation !== this.reloadGeneration) return
          const installedList = Array.isArray(iRes) ? iRes : (iRes?.data || [])
          this.marketInfo = null
          this.installedInfo = buildVoiceGroupSkill(installedList)
        } else if (this.spec.kind === 'skill') {
          const [mRes, iRes] = await Promise.all([
            getSkillMarket().catch(keepMarketError),
            getSkills().catch(() => null),
          ])
          if (generation !== this.reloadGeneration) return
          const marketList = mRes?.skills || []
          const installedList = Array.isArray(iRes) ? iRes : (iRes?.data || [])
          if (typeof mRes?.accountConnected === 'boolean') this.accountConnected = mRes.accountConnected
          this.marketInfo = marketList.find(s => s.id === this.spec.id) || null
          this.installedInfo = installedList.find(s => s.id === this.spec.id) || null
        } else {
          const [mRes, iRes, bundledRes] = await Promise.all([
            getPluginMarket().catch(keepMarketError),
            getPlugins().catch(() => null),
            getBundledPlugins().catch(() => null),
          ])
          if (generation !== this.reloadGeneration) return
          const marketList = mergePluginCatalog(mRes?.plugins || [], bundledRes?.plugins || [])
          const installedList = Array.isArray(iRes) ? iRes : iRes?.data
          if (typeof mRes?.accountConnected === 'boolean') this.accountConnected = mRes.accountConnected
          this.marketInfo = marketList.find(p => p.id === this.spec.id) || null
          if (Array.isArray(installedList)) this.installedInfo = installedList.find(p => p.id === this.spec.id) || null
        }
        // 本机已装的项即使广场挂了也照常展示（信息来自本地），不必报错打扰
        if (!this.marketInfo && !this.installedInfo && marketError) {
          this.loadError = marketError.message || this.$t('market.marketUnavailableShort')
        }
        if (this.installFailedTarget && this.installedInfo &&
          (this.installFailedTarget === '*' || this.installedInfo.version === this.installFailedTarget)) {
          this.pluginActionError = ''
          this.installFailedTarget = ''
        }
      } catch (e) {
        console.error('加载详情失败:', e)
        this.loadError = e?.message || this.$t('market.networkUnavailable')
      } finally {
        if (generation === this.reloadGeneration) this.loading = false
      }
      if (generation !== this.reloadGeneration) return
      if (typeof this.$emit === 'function' && this.display && this.display.name) {
        this.$emit('title-change', this.display.name)
      }
      // 声明式贡献点（规范 v2.9）：设置表单与画像清单随详情一起拉
      if (refreshContributions) await this.loadContribution()
      // 挂着资源包的面板型 skill：拉一次现状——可能是用户上次没装完，也可能是
      // 老版本升级后端自动补下载中，两种都要接着轮询而不是回到「安装」按钮
      if (this.packId) {
        await this.refreshPackStatus()
        const state = this.packStatusInfo && this.packStatusInfo.state
        if (state === 'downloading' || state === 'verifying' || state === 'installing') {
          this.packBusy = true
          this.startPackPoll()
        } else if (state !== 'revoked' && !this.packMeta) {
          // 已就绪的包也拉：latestVersion 是「有没有新版」的唯一判据（dev-board#499）
          this.loadPackMetaLazy()
        }
      } else {
        this.stopPackPoll()
      }
    },
    notifyChanged() {
      uni.$emit('awd:market-changed')
    },
    // 工具权限升级的重新授权：批准前后端对 Agent 屏蔽这些工具，这里只展示变更并提交批准
    async reviewToolChanges() {
      if (this.busy || !this.installedInfo) return
      this.busy = true
      try {
        if (await promptToolApproval(this.installedInfo, this.display && this.display.name)) {
          uni.showToast({ title: this.$t('market.toolApprovalDone'), icon: 'none' })
          this.notifyChanged()
        }
      } catch (e) {
        this.pluginActionError = e?.message || this.$t('market.toolApprovalFailed')
        uni.showToast({ title: this.pluginActionError, icon: 'none' })
      } finally {
        this.busy = false
      }
      await this.reload(false)
    },

    // ---- 声明式贡献点（规范 v2.9 P4）：设置表单 + 样式画像 ----

    async loadContribution(refreshSettings = true) {
      const generation = ++this.contributionGeneration
      const settingsGeneration = refreshSettings ? ++this.settingsGeneration : this.settingsGeneration
      const { id, projectId } = this.spec
      this.ownStyleProfiles = []; this.ownThemes = []
      if (refreshSettings) { this.pluginSettings = []; this.settingsDraft = {} }
      if (this.spec.kind !== 'plugin' || !this.installedInfo) {
        this.pluginSettings = []
        this.settingsDraft = {}
        this.ownStyleProfiles = []
        this.ownThemes = []
        return
      }
      if (refreshSettings) {
        try {
          const res = await getPluginSettings(id, projectId)
          if (settingsGeneration !== this.settingsGeneration) return
          const body = res && res.settings !== undefined ? res : (res && res.data) || {}
          this.pluginSettings = Array.isArray(body.settings) ? body.settings : []
          const draft = {}
          this.pluginSettings.forEach(s => { draft[s.key] = s.value == null ? '' : String(s.value) })
          this.settingsDraft = draft
        } catch (e) {
          if (settingsGeneration !== this.settingsGeneration) return
          this.pluginSettings = []
        }
      }
      if (generation !== this.contributionGeneration) return
      try {
        const res = await getContributedStyleProfiles()
        if (generation !== this.contributionGeneration) return
        const body = res && res.profiles !== undefined ? res : (res && res.data) || {}
        const all = Array.isArray(body.profiles) ? body.profiles : []
        this.ownStyleProfiles = all.filter(p => p.pluginId === id)
      } catch (e) {
        if (generation !== this.contributionGeneration) return
        this.ownStyleProfiles = []
      }
      try {
        const res = await getContributedThemes()
        if (generation !== this.contributionGeneration) return
        const body = res && res.themes !== undefined ? res : (res && res.data) || {}
        const all = Array.isArray(body.themes) ? body.themes : []
        this.ownThemes = all.filter(t => t.pluginId === id)
      } catch (e) {
        if (generation !== this.contributionGeneration) return
        this.ownThemes = []
      }
    },

    async doSaveSettings() {
      if (this.settingsBusy) return
      this.settingsBusy = true
      try {
        const values = {}
        this.pluginSettings.forEach(s => {
          const v = this.settingsDraft[s.key]
          // secret 项的掩码回显（****xxxx）原样未动 = 用户没改，不回写
          if (String(v == null ? '' : v) === String(s.value == null ? '' : s.value)) return
          values[s.key] = v == null ? '' : String(v)
        })
        const res = await savePluginSettings(this.spec.id, values, this.spec.projectId)
        const body = res && res.code !== undefined ? res : (res && res.data) || {}
        if (body.code !== 0) throw new Error(body.message || this.$t('market.saveFailed'))
        uni.showToast({ title: this.$t('market.settingsSaved'), icon: 'none' })
        // 通知打开中的插件面板（PluginPane 只转发给设置所属的插件）
        uni.$emit('awd:plugin-settings-changed', { pluginId: this.spec.id })
        await this.loadContribution()
      } catch (e) {
        uni.showToast({ title: errorText(e, this.$t('market.saveFailed')), icon: 'none' })
      } finally {
        this.settingsBusy = false
      }
    },

    async toggleStyleProfile(p) {
      try {
        const ref = p.selected ? '' : (p.pluginId + ':' + p.id)
        const res = await selectContributedStyleProfile(ref)
        const body = res && res.code !== undefined ? res : (res && res.data) || {}
        if (body.code !== 0) throw new Error(body.message || this.$t('market.saveFailed'))
        await this.loadContribution()
      } catch (e) {
        uni.showToast({ title: errorText(e, this.$t('market.saveFailed')), icon: 'none' })
      }
    },

    async toggleTheme(th) {
      try {
        const ref = th.selected ? '' : (th.pluginId + ':' + th.id)
        const res = await selectContributedTheme(ref)
        const body = res && res.code !== undefined ? res : (res && res.data) || {}
        if (body.code !== 0) throw new Error(body.message || this.$t('market.saveFailed'))
        setActiveSkin(ref ? { ...th, ref } : null)
        try { uni.$emit('awd:skin-changed') } catch (e) { /* ignore */ }
        await this.loadContribution()
      } catch (e) {
        uni.showToast({ title: errorText(e, this.$t('market.saveFailed')), icon: 'none' })
      }
    },
    // ---- 原生资源包（native pack）：见 docs/NATIVE_PACK_DISTRIBUTION.md §4.3 ----
    async loadPackMetaLazy() {
      if (this.packMeta || !this.packId) return
      try {
        const res = await packInfo(this.packId)
        if (res) this.packMeta = res
      } catch (e) {
        // 静默失败：安装按钮文案退化为不带大小的版本
      }
    },
    async refreshPackStatus() {
      if (!this.packId) return
      const generation = this.reloadGeneration
      try {
        const res = await packStatus(this.packId)
        if (generation !== this.reloadGeneration) return
        this.packStatusInfo = (res && res.status) || null
      } catch (e) {
        // 轮询途中网络抖动很常见，不中止——下一拍再试
        return
      }
      const state = this.packStatusInfo && this.packStatusInfo.state
      if (state === 'ready') {
        this.stopPackPoll()
        this.packBusy = false
        if (this.installedInfo) this.installedInfo.packReady = true
        // 到 ready 才走现有 enable 流程；已经启用（如老版本升级自动补下载）则不重复调用
        if (this.installedInfo && !this.installedInfo.enabled) {
          await this.onPanelSkillToggle(true)
        }
      } else if (state === 'failed' || state === 'revoked') {
        this.stopPackPoll()
        this.packBusy = false
      }
    },
    startPackPoll() {
      this.stopPackPoll()
      this.packTimer = setInterval(() => { this.refreshPackStatus() }, 1000)
    },
    stopPackPoll() {
      if (this.packTimer) { clearInterval(this.packTimer); this.packTimer = null }
    },
    async doInstallPack() {
      if (this.packBusy || !this.packId) return
      this.packBusy = true
      this.packStatusInfo = null
      try {
        await packInstall(this.packId)
        await this.refreshPackStatus()
        const state = this.packStatusInfo && this.packStatusInfo.state
        if (state && state !== 'ready' && state !== 'failed') this.startPackPoll()
      } catch (e) {
        this.packBusy = false
        console.error('安装资源包失败:', e)
        uni.showToast({ title: this.actionFailureText(e, 'market.installFailedNeedAdmin'), icon: 'none' })
      }
    },
    /**
     * 手动追新。后端同步查一次 registry：真有新版才开始下载并回 upgrading:true，
     * 这时才摆忙态并轮询；已是最新就直接告诉用户，不留一个空转的按钮。
     */
    async doUpgradePack() {
      if (this.packBusy || !this.packId) return
      this.packBusy = true
      try {
        const res = await packUpgrade(this.packId)
        if (res && res.upgrading) {
          await this.refreshPackStatus()
          this.startPackPoll()
        } else {
          this.packBusy = false
          if (res && res.latestVersion) this.packMeta = { ...(this.packMeta || {}), latestVersion: res.latestVersion }
          uni.showToast({ title: this.$t('market.packAlreadyLatest'), icon: 'none' })
        }
      } catch (e) {
        this.packBusy = false
        console.error('资源包追新失败:', e)
        uni.showToast({ title: errorText(e, this.$t('market.packUpgradeFailed')), icon: 'none' })
      }
    },
    async doUninstallPack() {
      if (this.busy || !this.packId) return
      if (!this.packMeta) await this.loadPackMetaLazy()
      const ok = await new Promise(resolve => {
        uni.showModal({
          title: this.$t('market.confirmUninstallPackTitle'),
          content: this.uninstallPackHint,
          confirmText: this.$t('market.uninstallBtn'),
          cancelText: this.$t('market.cancelBtn'),
          success: r => resolve(r.confirm),
          fail: () => resolve(false),
        })
      })
      if (!ok) return
      this.busy = true
      // Invalidate pending ready responses before uninstall can change native state.
      this.reloadGeneration++
      this.stopPackPoll()
      try {
        // 先走现有停用流程，再删资源包目录（§6：卸载 = 停用 + 删 packs/<id>/）
        await setSkillActivation(this.spec.id, 'disabled')
        await packUninstall(this.packId)
        this.stopPackPoll()
        this.packStatusInfo = null
        uni.showToast({ title: this.$t('market.uninstalledToast'), icon: 'none' })
        await this.reload()
        this.notifyChanged()
      } catch (e) {
        console.error('卸载资源包失败:', e)
        await this.reload()
        uni.showToast({ title: this.actionFailureText(e, 'market.uninstallFailedNeedAdmin'), icon: 'none' })
      } finally {
        this.busy = false
      }
    },
    // 购买走系统浏览器：支付要用用户已登录的浏览器会话，内嵌 tab 里付不了
    openPurchase() {
      openExternalUrl(purchaseUrl(this.spec.kind, this.spec.id))
    },
    goToBuiltinUpdates() {
      if (this.openSettingsTab) return this.openSettingsTab({ nav: 'updates' })
      if (this.leaveWorkbench) return this.leaveWorkbench('/pages/admin/admin?nav=updates')
      uni.navigateTo({ url: '/pages/admin/admin?nav=updates' })
    },
    /**
     * 付费项 + 未登录 → 就地登录后继续（登录后置，dev-board#1046）。登录成功之后与
     * 「我已购买，刷新」是同一件事：同步权益、重拉，已购就顺手装上；没买过就停在「购买」。
     */
    async loginThenContinue() {
      if (this.busy) return
      const ok = await requireAccount({ reason: 'market' })
      if (!ok) return
      await this.onPurchasedRefresh()
    },
    /**
     * 「我已购买，刷新」：先让后端同步一次官网权益（本地缓存不刷新是看不到刚买的东西的），
     * 再重拉广场；确认已购就顺手把安装接上，省得用户再点一次。
     */
    async onPurchasedRefresh() {
      if (this.busy) return
      this.busy = true
      try {
        await refreshEntitlements(true)
        await this.reload()
        this.notifyChanged()
      } finally {
        this.busy = false
      }
      if (this.needsPurchase) {
        uni.showToast({ title: this.$t('market.purchaseNotFoundHint'), icon: 'none' })
        return
      }
      if (this.installedInfo && !this.pluginUpdateAvailable) return
      if (this.spec.kind === 'skill') await this.doInstallSkill()
      else await this.doInstallPlugin()
    },
    async doInstallSkill() {
      if (this.busy) return
      this.busy = true
      const wasInstalled = !!this.installedInfo
      const confirmedVersion = this.marketInfo?.version
      try {
        try {
          await installMarketSkill(this.spec.id)
        } catch (e) {
          // Landed = the market version is installed; without a known version, only a fresh install can be judged
          if (!await this.installLandedDespite(e, () => (confirmedVersion
            ? this.installedInfo?.version === confirmedVersion
            : !wasInstalled && !!this.installedInfo))) throw e
        }
        uni.showToast({ title: wasInstalled ? this.$t('market.updatedToast') : this.$t('market.genericInstalledToast'), icon: 'none' })
        await this.reload()
        this.notifyChanged()
      } catch (e) {
        console.error('安装 Skill 失败:', e)
        // 后端 4011 已由 api.js 就地弹过登录层：登录成功就重拉详情，按钮按新账户的已购状态显示；其余失败也重拉，显示真实状态
        await this.reload()
        uni.showToast({ title: this.actionFailureText(e, 'market.installFailedNeedAdmin'), icon: 'none' })
      } finally {
        this.busy = false
      }
    },
    async doPublishSkill(retried = false) {
      if (this.busy) return
      this.busy = true
      try {
        const res = await publishSkill(this.spec.id)
        const data = (res && res.data) || {}
        uni.showToast({
          title: data.updated ? this.$t('market.publishUpdatedToast') : this.$t('market.publishedToast'),
          icon: 'none',
        })
        await this.reload()
        this.notifyChanged()
      } catch (e) {
        console.error('发布 Skill 失败:', e)
        if (e && e.reason === 'not_connected' && !retried) {
          this.busy = false
          // 去连账户；连上了就接着发，省得用户再点一次
          if (await requireAccount({ reason: 'market' })) await this.doPublishSkill(true)
          return
        }
        uni.showToast({ title: errorText(e, this.$t('market.publishFailed')), icon: 'none' })
      } finally {
        this.busy = false
      }
    },
    async doExportSkillMd() {
      if (this.exportingSkillMd || !this.spec || !this.spec.id) return
      this.exportingSkillMd = true
      try {
        const res = await exportSkillMd(this.spec.id, getAppLanguage())
        const content = res && res.content
        const fileName = (res && res.fileName) || `${this.spec.id}-SKILL.md`
        if (!content) throw new Error(this.$t('market.exportSkillMdFailed'))
        if (typeof document !== 'undefined' && typeof Blob !== 'undefined' && typeof URL !== 'undefined') {
          const blob = new Blob([content], { type: 'text/markdown;charset=utf-8' })
          const url = URL.createObjectURL(blob)
          const a = document.createElement('a')
          a.href = url
          a.download = fileName
          document.body.appendChild(a)
          a.click()
          document.body.removeChild(a)
          setTimeout(() => URL.revokeObjectURL(url), 1000)
        }
        uni.showToast({ title: this.$t('market.exportedSkillMdToast', { file: fileName }), icon: 'none' })
      } catch (e) {
        console.error('导出 SKILL.md 失败:', e)
        uni.showToast({ title: errorText(e, this.$t('market.exportSkillMdFailed')), icon: 'none' })
      } finally {
        this.exportingSkillMd = false
      }
    },
    async doUninstallSkill() {
      if (this.busy) return
      this.busy = true
      try {
        await uninstallMarketSkill(this.spec.id)
        uni.showToast({ title: this.$t('market.uninstalledToast'), icon: 'none' })
        await this.reload()
        this.notifyChanged()
      } catch (e) {
        console.error('卸载 Skill 失败:', e)
        await this.reload()
        uni.showToast({ title: this.actionFailureText(e, 'market.uninstallFailedNeedAdmin'), icon: 'none' })
      } finally {
        this.busy = false
      }
    },
    /**
     * dev-board#2153: 「需要管理员权限」 only for an actual refusal (HTTP 403). A timeout or a failure without a
     * message used to fall back to it, so a slow network read as a permissions problem.
     */
    actionFailureText(e, needAdminKey) {
      return marketFailureText(e, { needAdminText: this.$t(needAdminKey), errorText, fallbackText: this.$t('common.serviceErrorRetryLater') })
    },
    /**
     * The request failed without a verdict (timeout, dropped connection, no HTTP status): reload and report whether
     * the install is there anyway. A backend refusal (HTTP status, business code, account prompt) is a verdict.
     */
    async installLandedDespite(e, landed) {
      if (!isVerdictless(e)) return false
      await this.reload()
      return !!landed()
    },
    async doInstallPlugin() {
      if (this.busy || this.needsPurchase) return
      const m = this.marketInfo || {}
      const isUpdate = !!this.installedInfo
      if (isUpdate && !this.pluginUpdateAvailable) return
      const wasEnabled = this.installedInfo?.enabled === true
      const confirmedVersion = m.version
      const confirmedPermissions = [...new Set(m.permissions || [])].sort().join('\n')
      this.busy = true
      const perms = (m.permissions || []).map(p => PERMISSION_LABELS[p] || p).join(this.$t('market.listSeparator')) || this.$t('market.noSensitiveCapability')
      const ok = await new Promise(resolve => {
        uni.showModal({
          title: this.$t(isUpdate ? 'market.confirmUpdatePluginTitle' : 'market.confirmInstallPluginTitle'),
          content: this.$t(isUpdate ? 'market.confirmUpdatePluginContent' : 'market.confirmInstallPluginContent', {
            name: m.name || this.spec.id,
            version: m.version,
            author: m.authorDisplayName || m.author || this.$t('market.unknownAuthor'),
            perms,
          }),
          confirmText: this.$t(isUpdate ? 'market.update' : 'market.install'),
          cancelText: this.$t('market.cancelBtn'),
          success: r => resolve(r.confirm),
          fail: () => resolve(false),
        })
      })
      if (!ok) { this.busy = false; return }
      this.pluginActionError = ''
      this.pluginActionHint = ''
      this.installFailedTarget = ''
      try {
        try {
          await (m.bundled ? installBundledPlugin(this.spec.id) : installMarketPlugin(this.spec.id))
        } catch (e) {
          // dev-board#2153: a timeout or dropped connection says nothing about the install; the backend may have
          // finished it. Ask for the real state; only an install that is not there is a failure.
          if (!await this.installLandedDespite(e, () => !!confirmedVersion && this.installedInfo?.version === confirmedVersion)) throw e
        }
        if (isUpdate) this.installedInfo = { ...this.installedInfo, enabled: false, version: '' }
        // 验签安装始终先禁用；确认新版能力后，只恢复更新前已经启用的插件。
        if (isUpdate && wasEnabled) {
          try {
            const installedRes = await getPlugins()
            const installedList = Array.isArray(installedRes) ? installedRes : installedRes?.data
            const actual = Array.isArray(installedList) ? installedList.find(p => p.id === this.spec.id) : null
            if (actual) this.installedInfo = actual
            if (!actual || actual.version !== confirmedVersion
              || [...new Set(actual.permissions || [])].sort().join('\n') !== confirmedPermissions) {
              this.pluginActionHint = this.$t('market.updateConfirmationChangedHint')
            }
          } catch (e) {
            this.pluginActionHint = this.$t('market.updateVerificationFailedHint') + (e?.message ? ' ' + e.message : '')
          }
          if (!this.pluginActionHint) {
            try {
              await setPluginEnabled(this.spec.id, true)
              this.installedInfo.enabled = true
            } catch (e) {
              this.pluginActionHint = this.$t('market.updatedDisabledHint') + (e?.message ? ' ' + e.message : '')
            }
          }
        }
        await this.reload()
        this.notifyChanged()
        uni.showToast({ title: this.pluginActionHint || this.$t(isUpdate ? 'market.updatedToast' : (this.installedInfo?.enabled ? 'market.genericInstalledToast' : 'market.installedUsableHint')), icon: 'none' })
        // 新版里有权限升高的工具：更新确认框只列了插件级权限，这里再逐个工具征得同意
        if (this.pendingToolChangeCount) {
          this.busy = false
          await this.reviewToolChanges()
        }
      } catch (e) {
        console.error('安装插件失败:', e)
        await this.reload()
        this.pluginActionError = isUpdate
          ? this.$t('market.updateFailed') + ' ' + this.actionFailureText(e, 'market.installFailedNeedAdmin')
          : this.actionFailureText(e, 'market.installFailedNeedAdmin')
        this.installFailedTarget = confirmedVersion || '*'
        uni.showToast({ title: this.pluginActionError, icon: 'none' })
      } finally {
        this.busy = false
      }
    },
    async doUninstallPlugin() {
      if (this.busy) return
      // patrol 20261202-1130: uninstall used to run on one click (install asks first); plugin data in settings is kept
      const ok = await new Promise(resolve => {
        uni.showModal({
          title: this.$t('market.confirmUninstallPluginTitle'),
          content: this.$t('market.confirmUninstallPluginContent', { name: this.display.name || this.spec.id }),
          confirmText: this.$t('market.uninstallBtn'),
          cancelText: this.$t('market.cancelBtn'),
          success: r => resolve(r.confirm),
          fail: () => resolve(false),
        })
      })
      if (!ok) return
      this.busy = true
      try {
        await uninstallMarketPlugin(this.spec.id)
        uni.showToast({ title: this.$t('market.uninstalledToast'), icon: 'none' })
        await this.reload()
        this.notifyChanged()
      } catch (e) {
        console.error('卸载插件失败:', e)
        await this.reload()
        uni.showToast({ title: this.actionFailureText(e, 'market.uninstallFailedNeedAdmin'), icon: 'none' })
      } finally {
        this.busy = false
      }
    },
    // AwdSwitch 直接抛布尔值
    async onPluginToggle(enabled) {
      if (this.busy || this.installedInfo?.revokedReason || this.installedInfo?.incompatibleReason) return
      try {
        await setPluginEnabled(this.spec.id, enabled)
        if (this.installedInfo) this.installedInfo.enabled = enabled
        this.pluginActionHint = ''
        uni.showToast({ title: enabled ? this.$t('market.enabledToast') : this.$t('market.disabledToggleToast'), icon: 'none' })
        this.notifyChanged()
        await this.loadContribution(false)
      } catch (e) {
        console.error('切换插件状态失败:', e)
        uni.showToast({ title: errorText(e, this.$t('market.operationFailedNeedAdmin')), icon: 'none' })
        await this.reload()
      }
    },
    // AwdSelect 直接抛下标
    // 面板型：开 = auto（面板 kick-off prompt 要靠触发词命中），关 = disabled。
    // 「语音」合并插件一次作用于全部成员 skill（启停一体，dev-board#66）。
    async onPanelSkillToggle(enabled) {
      const mode = enabled ? 'auto' : 'disabled'
      const ids = (this.installedInfo && this.installedInfo.groupMemberIds) || [this.spec.id]
      try {
        for (const id of ids) {
          await setSkillActivation(id, mode)
        }
        if (this.installedInfo) {
          this.installedInfo.activationMode = mode
          this.installedInfo.enabled = enabled
        }
        uni.showToast({ title: enabled ? this.$t('market.enabledToast') : this.$t('market.disabledToggleToast'), icon: 'none' })
        this.notifyChanged()
      } catch (e) {
        uni.showToast({ title: errorText(e, this.$t('market.operationFailedNeedAdmin')), icon: 'none' })
        this.reload()
      }
    },
    async onActivationChange(idx) {
      const mode = ACTIVATION_MODES[Number(idx)]
      if (!mode || !this.installedInfo || mode === ACTIVATION_MODES[this.activationIndex]) return
      try {
        await setSkillActivation(this.spec.id, mode)
        this.installedInfo.activationMode = mode
        this.installedInfo.enabled = mode !== 'disabled'
        uni.showToast({ title: this.$t('market.setActivationTo', { mode: ACTIVATION_LABELS[idx] }), icon: 'none' })
        this.notifyChanged()
      } catch (e) {
        console.error('设置生效方式失败:', e)
        uni.showToast({ title: errorText(e, this.$t('market.operationFailedNeedAdmin')), icon: 'none' })
        await this.reload()
      }
    },
  },
}
</script>

<style lang="scss" scoped>
/* VS Code 扩展详情页结构 + 产品浅色编辑排版（衬线标题按官网 DESIGN.md 只用于展示位） */
.mdp {
  --awd-glyph-radius: 14px;
  --awd-font-size-kpi: 22px;
  --awd-font-size-badge: 10px;
  width: 100%;
  height: 100%;
  background: var(--awd-surface);
}

.mdp-inner {
  max-width: 760px;
  padding: 28px 36px 48px;
}

.mdp-head {
  display: flex;
  gap: 18px;
  align-items: flex-start;
}

.mdp-glyph {
  width: 72px;
  height: 72px;
  flex-shrink: 0;
  border-radius: var(--awd-glyph-radius);
  background: var(--awd-accent-soft);
  display: flex;
  align-items: center;
  justify-content: center;
  color: var(--awd-accent-text);
  overflow: hidden;

  svg {
    width: 34px;
    height: 34px;
  }

  /* 插件 = 可执行扩展：深底，与 Skill（浅底）一眼区分（同左栏列表约定） */
  &.is-plugin {
    background: var(--awd-accent-hover);
    color: var(--awd-text-on-accent);
  }

  &.has-avatar {
    background: var(--awd-surface);
    border: 1.5px solid var(--awd-border);
    border-radius: 50%;
    box-shadow: var(--awd-shadow-md);
  }
}

.mdp-avatar {
  width: 100%;
  height: 100%;
  border-radius: 50%;
  display: block;
}

.mdp-head-main {
  flex: 1;
  min-width: 0;
}

.mdp-title-row {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.mdp-title {
  font-family: 'Noto Serif SC', 'Source Han Serif SC', 'Songti SC', 'STSong', serif;
  font-size: var(--awd-font-size-kpi);
  font-weight: 700;
  color: var(--awd-text);
  line-height: 1.25;
}

.mdp-kind-badge {
  font-size: var(--awd-font-size-badge);
  font-weight: 600;
  color: var(--awd-accent-text);
  background: var(--awd-accent-soft);
  border-radius: var(--awd-radius-sm);
  padding: 1px 6px;
}

.mdp-installed-badge {
  font-size: var(--awd-font-size-badge);
  font-weight: 600;
  color: var(--awd-text-on-accent);
  background: var(--awd-accent);
  border-radius: var(--awd-radius-sm);
  padding: 1px 6px;
}

/* 价格徽章：免费用中性灰，付费用暖色（与「试用版」chip 同族），不做成促销红 */
.mdp-price-badge {
  font-size: var(--awd-font-size-badge);
  font-weight: 600;
  color: var(--awd-text-2);
  background: var(--awd-surface-2);
  border-radius: var(--awd-radius-sm);
  padding: 1px 6px;

  &.paid {
    color: var(--awd-warning-text);
    background: var(--awd-bg);
  }
}

.mdp-tool-approval {
  margin-top: 8px;
}

.mdp-tool-approval .mdp-btn {
  margin-top: 6px;
}

.mdp-purchase-hint {
  display: block;
  margin-top: 8px;
  font-size: var(--awd-panel-fs-sec);
  line-height: 17px;
  color: var(--awd-warning-text);
}

.mdp-update-note {
  color: var(--awd-accent);
  font-weight: 600;
}

.mdp-byline {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-top: 4px;
  flex-wrap: wrap;
}

.mdp-byline-item {
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);

  & + .mdp-byline-item::before {
    content: '·';
    margin-right: 6px;
    color: var(--awd-text-3);
  }
}

.mdp-author {
  color: var(--awd-accent-text);
  font-weight: 600;
}

.mdp-kind-note {
  display: block;
  margin-top: 6px;
  font-size: var(--awd-panel-fs-sec);
  line-height: 16px;
  color: var(--awd-text-2);
}

.mdp-summary {
  display: block;
  margin-top: 8px;
  font-size: var(--awd-font-size-body);
  line-height: 20px;
  color: var(--awd-text);
}

.mdp-scenario {
  margin-top: 10px;
}

.mdp-scenario-lead {
  display: block;
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);
  margin-bottom: 6px;
}

.mdp-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 14px;
  flex-wrap: wrap;
}

.mdp-btn {
  margin: 0;
  font-family: inherit;
  height: 28px;
  line-height: 26px;
  padding: 0 14px;
  border-radius: var(--awd-radius-md);
  border: 1px solid var(--awd-border-strong);
  background: var(--awd-surface);
  cursor: pointer;

  &:focus-visible {
    outline: 2px solid var(--awd-accent);
    outline-offset: 2px;
  }

  text {
    font-size: var(--awd-panel-fs);
    font-weight: 600;
    color: var(--awd-text);
  }

  &:hover {
    border-color: var(--awd-accent);

    text {
      color: var(--awd-accent-text);
    }
  }

  &.primary {
    background: var(--awd-accent);
    border-color: var(--awd-accent);

    text {
      color: var(--awd-text-on-accent);
    }

    &:hover {
      background: var(--awd-accent-hover);

      text {
        color: var(--awd-text-on-accent);
      }
    }
  }

  &.danger:hover {
    border-color: var(--awd-danger);

    text {
      color: var(--awd-danger-text);
    }
  }

  &.busy {
    opacity: 0.6;
    pointer-events: none;
  }
}

.mdp-switch-row {
  display: flex;
  align-items: center;
  gap: 2px;
}

.mdp-switch-label {
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);
}

.mdp-action-hint {
  font-size: var(--awd-panel-fs-sec);
  color: var(--awd-text-3);
}

/* 原生资源包状态：下架标红、下载中用中性进度条、失败态错误文案 + 重试按钮 */
.mdp-pack-revoked {
  font-size: var(--awd-panel-fs);
  font-weight: 600;
  color: var(--awd-danger-text);
}

.mdp-pack-progress {
  height: 28px;
  line-height: 28px;
  padding: 0 12px;
  border-radius: var(--awd-radius-md);
  background: var(--awd-surface-2);
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);
}

.mdp-pack-error {
  font-size: var(--awd-panel-fs);
  color: var(--awd-danger-text);
}

.mdp-pack-update {
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);
}

.mdp-divider {
  height: 1px;
  background: var(--awd-surface-3);
  margin: 22px 0 18px;
}

.mdp-loading {
  padding: 24px 0;
  font-size: var(--awd-font-size-body);
  color: var(--awd-text-2);
}

.mdp-section {
  margin-bottom: 22px;
}

.mdp-sec-title {
  display: block;
  font-size: var(--awd-font-size-body);
  font-weight: 700;
  color: var(--awd-text);
  margin-bottom: 8px;
}

.mdp-sec-body {
  display: block;
  font-size: var(--awd-font-size-body);
  line-height: 20px;
  color: var(--awd-text);
}

/* 插件设置表单（规范 v2.9 P4） */
.mdp-set-row {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 8px 0;
  border-bottom: 1px solid var(--awd-border-subtle);
}
.mdp-set-row:last-of-type { border-bottom: 0; }
.mdp-set-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
}
.mdp-set-label {
  font-size: var(--awd-font-size-body);
  font-weight: 600;
  color: var(--awd-text);
}
.mdp-set-input {
  font-size: var(--awd-font-size-body);
  padding: 6px 10px;
  border: 1px solid var(--awd-border-strong);
  border-radius: var(--awd-radius-md);
  background: var(--awd-surface);
  color: var(--awd-text);
}
.mdp-set-options {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}
.mdp-set-opt {
  font-size: var(--awd-panel-fs);
  padding: 4px 12px;
  border: 1px solid var(--awd-border-strong);
  border-radius: 999px;
  color: var(--awd-text-2);
  cursor: pointer;
}
.mdp-set-opt.on {
  border-color: var(--awd-accent);
  color: var(--awd-accent-text);
  font-weight: 600;
}
.mdp-set-save {
  margin-top: 10px;
  align-self: flex-start;
}

.mdp-sec-note {
  display: block;
  margin-top: 6px;
  font-size: var(--awd-panel-fs-sec);
  line-height: 17px;
  color: var(--awd-text-3);
}

.mdp-triggers {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 10px;
}

.mdp-trigger {
  font-size: var(--awd-font-size-body);
  color: var(--awd-accent-text);
}

.mdp-kv {
  display: grid;
  grid-template-columns: minmax(96px, auto) minmax(0, 1fr);
  gap: 6px 14px;
  align-items: baseline;
}

.mdp-kv > .mdp-kv-row {
  display: contents;
}

.mdp-kv > .mdp-kv-row > .mdp-k {
  width: auto;
  min-width: 96px;
  max-width: 220px;
}

.mdp-kv-row {
  display: flex;
  align-items: baseline;
  gap: 12px;
}

.mdp-k {
  flex: 0 0 auto;
  min-width: 96px;
  max-width: 45%;
  word-break: normal;
  overflow-wrap: break-word;
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);
}

.mdp-v {
  flex: 1 1 0;
  min-width: 0;
  font-size: var(--awd-panel-fs);
  color: var(--awd-text);
  word-break: normal; overflow-wrap: anywhere;

  &.mono {
    font-family: 'JetBrains Mono', Menlo, Consolas, monospace;
    word-break: break-all;
  }
}

.mdp-link {
  color: var(--awd-accent-text);
  text-decoration: underline;
  cursor: pointer;
}

.mdp-theme-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 8px 0;
  border-bottom: 1px solid var(--awd-border-subtle);
}

.mdp-theme-row:last-of-type {
  border-bottom: 0;
}

.mdp-theme-main {
  display: flex;
  flex-direction: column;
  gap: 2px;
  flex: 1;
  min-width: 0;
}

.mdp-theme-head {
  display: flex;
  align-items: center;
  gap: 8px;
}

.mdp-theme-name {
  font-size: var(--awd-font-size-body);
  font-weight: 600;
  color: var(--awd-text);
}

.mdp-theme-swatches {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.mdp-theme-dot {
  width: 12px;
  height: 12px;
  border-radius: 50%;
  border: 1px solid var(--awd-border);
}

.mdp-theme-preview-frame {
  width: 100%;
  height: 184px;
  margin-top: 10px;
  border: 0;
  border-radius: var(--awd-radius-md);
  background: transparent;
  display: block;
}
</style>
