<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<template>
  <view class="market-pane" :class="{ 'is-embedded': !standalone }">
    <!-- Hero：深林绿编辑排版，与官网 /skills 同一套语言（见 aiworkdeckweb/DESIGN.md）。
         嵌入设置页时（standalone=false）由 .is-embedded 样式收成与其余设置分区一致的
         浅色页头，见 <style> 末尾「嵌入态」覆盖块。 -->
    <view class="hero">
      <view class="hero-grain"></view>
      <text class="hero-watermark">{{ $t('market.heroWatermark') }}</text>
      <view class="hero-inner">
        <view class="hero-main">
          <view class="eyebrow">
            <text class="eyebrow-line"></text>
            <text class="eyebrow-text">{{ $t('market.heroEyebrow') }}</text>
          </view>
          <text class="hero-title">{{ $t('market.heroTitle') }}</text>
          <text class="hero-sub">{{ $t('market.heroSub') }}</text>
          <view class="hero-stats">
            <view class="stat">
              <text class="stat-num">{{ marketError ? '–' : marketSkills.length }}</text>
              <text class="stat-label">{{ $t('market.statOnlineSkills') }}</text>
            </view>
            <text class="stat-sep"></text>
            <view class="stat">
              <text class="stat-num">{{ marketPluginError ? '–' : marketPlugins.length }}</text>
              <text class="stat-label">{{ $t('market.statOnlinePlugins') }}</text>
            </view>
            <text class="stat-sep"></text>
            <view class="stat">
              <text class="stat-num">{{ installedCount }}</text>
              <text class="stat-label">{{ $t('market.statInstalledLocal') }}</text>
            </view>
          </view>
        </view>
        <view class="hero-actions">
          <!-- 返回位仅整页（standalone）时渲染；嵌入 workbench 时由外壳的 tab 负责关闭 -->
          <view v-if="standalone" class="btn-ghost" @tap="goBack">
            <svg class="btn-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
              <path v-for="(d, i) in ICONS.arrowLeft" :key="i" :d="d" stroke="currentColor" stroke-width="1.75" stroke-linecap="round" stroke-linejoin="round" />
            </svg>
            <text>{{ $t('market.back') }}</text>
          </view>
          <view class="btn-light" :class="{ 'is-busy': rescanning }" @tap="rescan">
            <svg class="btn-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
              <path v-for="(d, i) in ICONS.refresh" :key="i" :d="d" stroke="currentColor" stroke-width="1.75" stroke-linecap="round" stroke-linejoin="round" />
            </svg>
            <text>{{ rescanning ? $t('market.rescanningLabel') : $t('market.rescan') }}</text>
          </view>
        </view>
      </view>
    </view>

    <!-- 主页签：编辑式下划线，不用胶囊 -->
    <view class="tab-bar">
      <view class="tab-inner">
        <view
          v-for="t in TABS"
          :key="t.key"
          class="tab-item"
          :class="{ active: activeTab === t.key }"
          @tap="activeTab = t.key"
        >
          <text>{{ t.label }}</text>
          <text class="tab-count">{{ tabCount(t.key) }}</text>
        </view>
      </view>
    </view>

    <scroll-view class="content" scroll-y="true">
      <view class="content-inner">

        <!-- ============ Skill 广场 ============ -->
        <template v-if="activeTab === 'skill'">
          <view class="filter-bar">
            <view class="cat-nav">
              <view
                v-for="c in visibleCategories"
                :key="c.id"
                class="cat-item"
                :class="{ active: activeCategory === c.id }"
                @tap="activeCategory = c.id"
              >
                <text>{{ c.label }}</text>
                <text v-if="!marketError" class="cat-num">{{ c.count }}</text>
              </view>
            </view>
            <view class="search-box">
              <svg class="search-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                <path v-for="(d, i) in ICONS.search" :key="i" :d="d" stroke="currentColor" stroke-width="1.75" stroke-linecap="round" stroke-linejoin="round" />
              </svg>
              <input class="search-input" v-model="searchText" :placeholder="$t('market.searchSkillPlaceholder')" confirm-type="search" />
            </view>
          </view>

          <view class="builtin-workflow-banner">
            <text>{{ $t('market.builtinWorkflowsMarketNotice') }}</text>
            <view class="builtin-workflow-banner-actions">
              <text class="builtin-workflow-banner-link" @tap="openBuiltinWorkflowSettings">{{ $t('chat.builtinWorkflowsAdvancedBtn') }}</text>
              <component :is="'button'" type="button" class="import-skillmd-btn" @click="showSkillMdImport = true">{{ $t('market.importSkillMdBtn') }}</component>
            </view>
          </view>

          <view v-if="marketError" class="empty">
            <svg class="empty-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
              <path v-for="(d, i) in ICONS.offline" :key="i" :d="d" stroke="currentColor" stroke-width="1.25" stroke-linecap="round" stroke-linejoin="round" />
            </svg>
            <text class="empty-title">{{ $t('market.marketUnavailableTitle') }}</text>
            <AwdInlineError class="market-inline-error" :error="marketError" :context="{ area: 'marketplace', fallbackKey: 'marketplaceUnavailable' }" @refresh="loadMarket" @retry="loadMarket" />
          </view>
          <view v-else-if="filteredMarketSkills.length === 0" class="empty">
            <svg class="empty-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
              <path v-for="(d, i) in ICONS.search" :key="i" :d="d" stroke="currentColor" stroke-width="1.25" stroke-linecap="round" stroke-linejoin="round" />
            </svg>
            <text class="empty-title">{{ marketLoading ? $t('market.loadingMarket') : (marketSkills.length ? $t('market.noMatchingSkill') : $t('market.marketEmptySkill')) }}</text>
            <text v-if="!marketLoading" class="empty-hint">{{ marketSkills.length ? $t('market.tryOtherKeyword') : $t('market.submitFirstSkill') }}</text>
          </view>

          <view v-else class="card-grid">
            <view v-for="m in filteredMarketSkills" :key="m.id" class="ed-card">
              <view class="card-head">
                <view class="head-text">
                  <view class="kicker">
                    <svg class="kicker-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                      <path v-for="(d, i) in categoryGlyph(m.category)" :key="i" :d="d" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round" />
                    </svg>
                    <text>{{ categoryLabel(m.category) }}</text>
                    <template v-if="chineseOnly(m)">
                      <text class="kicker-sep"></text>
                      <text class="kicker-off">{{ $t('market.contentInChinese') }}</text>
                    </template>
                    <template v-if="m.installed">
                      <text class="kicker-sep"></text>
                      <text class="kicker-on">{{ $t('market.installedTag') }}</text>
                    </template>
                  </view>
                  <text class="card-title">{{ m.name || m.id }}</text>
                  <text class="card-id">v{{ m.version || '1.0.0' }}{{ priceTag(m) && ' · ' + priceTag(m) }}</text>
                </view>
                <view class="card-actions">
                  <view
                    v-if="marketAction(m) === 'install'"
                    class="act-primary"
                    :class="{ 'is-busy': !!marketBusyId }"
                    @tap="installSkill(m)"
                  >
                    {{ marketBusyId === m.id ? $t('market.processing') : (m.installed ? $t('market.update') : $t('market.install')) }}
                  </view>
                  <view v-else-if="marketAction(m) === 'buy'" class="act-primary" @tap="openPurchase('skill', m.id)">{{ $t('market.buy') }}</view>
                  <view v-else class="act-primary" @tap="loginThenInstall('skill', m)">{{ $t('market.needAccount') }}</view>
                  <view v-if="m.installed" class="act-remove" @tap="uninstallSkill(m)">{{ $t('market.uninstallBtn') }}</view>
                </view>
              </view>

              <text class="card-desc">{{ m.description || $t('market.noDescription') }}</text>
              <text v-if="triggerLine(m.triggers)" class="card-triggers">{{ triggerLine(m.triggers) }}</text>

              <view class="card-foot">
                <text class="foot-author">{{ m.authorDisplayName || m.author || $t('market.anonymousAuthor') }}</text>
                <view class="foot-meta">
                  <svg class="foot-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                    <path v-for="(d, i) in ICONS.download" :key="i" :d="d" stroke="currentColor" stroke-width="1.75" stroke-linecap="round" stroke-linejoin="round" />
                  </svg>
                  <text>{{ m.downloads || 0 }}</text>
                </view>
              </view>
            </view>
          </view>
        </template>

        <!-- ============ 插件广场：经平台审核并签名，安装时验签，见 docs/PLUGIN_DISTRIBUTION.md ============ -->
        <template v-else-if="activeTab === 'plugin'">
          <AwdInlineError v-if="marketPluginError && marketPlugins.length" class="market-inline-error" :error="marketPluginError" :context="{ area: 'marketplace', fallbackKey: 'marketplaceUnavailable' }" @refresh="loadPluginMarket" @retry="loadPluginMarket" />
          <view v-if="marketPluginError && !marketPlugins.length" class="empty">
            <svg class="empty-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
              <path v-for="(d, i) in ICONS.offline" :key="i" :d="d" stroke="currentColor" stroke-width="1.25" stroke-linecap="round" stroke-linejoin="round" />
            </svg>
            <text class="empty-title">{{ $t('market.pluginMarketUnavailableTitle') }}</text>
            <AwdInlineError class="market-inline-error" :error="marketPluginError" :context="{ area: 'marketplace', fallbackKey: 'marketplaceUnavailable' }" @refresh="loadPluginMarket" @retry="loadPluginMarket" />
          </view>
          <view v-else-if="marketPlugins.length === 0" class="empty">
            <svg class="empty-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
              <path v-for="(d, i) in ICONS.blocks" :key="i" :d="d" stroke="currentColor" stroke-width="1.25" stroke-linecap="round" stroke-linejoin="round" />
            </svg>
            <text class="empty-title">{{ marketPluginLoading ? $t('market.loadingMarket') : $t('market.noPluginsYet') }}</text>
            <text v-if="!marketPluginLoading" class="empty-hint">{{ $t('market.localInstallHint') }}</text>
          </view>

          <view v-else class="card-grid">
            <view v-for="m in pluginCards" :key="m.id" class="ed-card">
              <view class="card-head">
                <view class="head-text">
                  <view class="kicker">
                    <svg class="kicker-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                      <path v-for="(d, i) in ICONS.blocks" :key="i" :d="d" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round" />
                    </svg>
                    <text>{{ $t('market.pluginLabel') }}</text>
                    <template v-if="chineseOnly(m)">
                      <text class="kicker-sep"></text>
                      <text class="kicker-off">{{ $t('market.contentInChinese') }}</text>
                    </template>
                    <template v-if="m.installed">
                      <text class="kicker-sep"></text>
                      <text class="kicker-on">{{ $t('market.installedTag') }}</text>
                    </template>
                  </view>
                  <text class="card-title">{{ m.name || m.id }}</text>
                  <text class="card-id">{{ m.id }}{{ installedPluginVersion(m) ? '' : ' · v' + (m.version || '1.0.0') }} · {{ formatSize(m.size) }}{{ priceTag(m) && ' · ' + priceTag(m) }}</text>
                  <text v-if="installedPluginVersion(m)" class="card-note">{{ $t('market.installedVersion') }} v{{ installedPluginVersion(m) }} · {{ $t('market.latestVersion') }} {{ latestVersionText(m) }}</text>
                  <text v-if="m.notIncluded && !m.installed" class="card-note">{{ $t('components.notIncludedState') }}</text>
                  <text v-if="m.requiresHostVersion" class="card-note">{{ m.installed ? $t('market.updateNeedsNewerApp', { version: m.version, app: m.requiresHostVersion }) : $t('market.installNeedsNewerApp', { app: m.requiresHostVersion }) }}</text>
                </view>
                <view class="card-actions">
                  <component
                    :is="'button'"
                    v-if="marketAction(m, pluginUpdateAvailable(m)) === 'install' && (!m.installed || pluginUpdateAvailable(m)) && !(m.requiresHostVersion && !m.installed) && !m.notIncluded"
                    type="button"
                    class="act-primary"
                    :class="{ 'is-busy': !!pluginBusyId }"
                    :disabled="!!pluginBusyId"
                    @click="installPlugin(m)"
                  >{{ pluginBusyId === m.id ? $t(m.installed ? 'market.updatingEllipsis' : 'market.installingShort') : (pluginUpdateAvailable(m) ? $t('market.updateToVersion', { version: m.version }) : $t('market.install')) }}</component>
                  <view v-else-if="marketAction(m, pluginUpdateAvailable(m)) === 'buy'" class="act-primary" @tap="openPurchase('plugin', m.id)">{{ $t('market.buy') }}</view>
                  <view v-else-if="marketAction(m, pluginUpdateAvailable(m)) === 'need-account'" class="act-primary" @tap="loginThenInstall('plugin', m)">{{ $t('market.needAccount') }}</view>
                  <view v-if="marketAction(m, pluginUpdateAvailable(m)) === 'buy'" class="act-remove" :class="{ 'is-busy': !!pluginBusyId }" @tap="refreshPluginPurchase(m)">{{ $t('market.alreadyPurchasedRefresh') }}</view>
                  <view v-if="m.installed" class="act-remove" @tap="uninstallPlugin(m)">{{ $t('market.uninstallBtn') }}</view>
                </view>
              </view>

              <text class="card-desc">{{ m.description || $t('market.noDescription') }}</text>
              <text class="card-caps">{{ capabilityLine(m) }}</text>
              <text v-if="pluginActionErrors[m.id]" class="card-update-message" role="alert">{{ pluginActionErrors[m.id] }}</text>
              <text v-if="pluginActionHints[m.id]" class="card-update-message" role="status">{{ pluginActionHints[m.id] }}</text>

              <view class="card-foot">
                <text class="foot-author">{{ m.authorDisplayName || m.author || $t('market.anonymousAuthor') }}</text>
                <view class="foot-meta">
                  <svg class="foot-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                    <path v-for="(d, i) in ICONS.download" :key="i" :d="d" stroke="currentColor" stroke-width="1.75" stroke-linecap="round" stroke-linejoin="round" />
                  </svg>
                  <text>{{ m.downloads || 0 }}</text>
                </view>
              </view>
            </view>
          </view>

          <!-- 插件与本机应用同权限，这句不能省 -->
          <view v-if="marketPlugins.length" class="market-note">
            <svg class="note-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
              <path v-for="(d, i) in ICONS.warning" :key="i" :d="d" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round" />
            </svg>
            <text class="note-text">{{ $t('market.pluginTrustNote') }}</text>
          </view>
        </template>

        <!-- ============ 已安装 ============ -->
        <template v-else-if="activeTab === 'mcp'"><McpConnectionsPanel /></template>
        <template v-else>
          <view class="section-head">
            <text class="section-title">{{ $t('market.sectionPluginTitle') }}</text>
            <text class="section-sub">{{ $t('market.sectionPluginSub') }}</text>
          </view>

          <view v-if="loading" class="empty">
            <text class="empty-title">{{ $t('market.loadingLocalPlugins') }}</text>
          </view>
          <view v-else-if="plugins.length === 0" class="empty">
            <svg class="empty-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
              <path v-for="(d, i) in ICONS.blocks" :key="i" :d="d" stroke="currentColor" stroke-width="1.25" stroke-linecap="round" stroke-linejoin="round" />
            </svg>
            <text class="empty-title">{{ $t('market.noLocalPlugins') }}</text>
            <text class="empty-hint">{{ $t('market.noLocalPluginsHint') }}</text>
          </view>
          <view v-else class="card-grid">
            <view v-for="p in plugins" :key="p.id" class="ed-card" :class="{ off: !p.enabled }">
              <view class="card-head">
                <view class="head-text">
                  <view class="kicker">
                    <svg class="kicker-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                      <path v-for="(d, i) in ICONS.blocks" :key="i" :d="d" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round" />
                    </svg>
                    <text>{{ $t('market.pluginLabel') }}</text>
                    <text class="kicker-sep"></text>
                    <text :class="p.enabled ? 'kicker-on' : 'kicker-off'">{{ p.enabled ? $t('market.enabledTag') : $t('market.disabledTag') }}</text>
                  </view>
                  <text class="card-title">{{ p.name || p.id }}</text>
                  <text class="card-id">{{ p.id }}<template v-if="p.version"> · v{{ p.version }}</template><template v-if="p.author"> · {{ p.author }}</template></text>
                </view>
                <AwdSwitch
                  class="plugin-switch"
                  :checked="p.enabled"
                  :disabled="switching || !!pluginBusyId || !!p.revokedReason || !!p.incompatibleReason"
                  @change="onToggle(p, $event)"
                />
              </view>

              <text class="card-desc">{{ p.description || $t('market.noDescription') }}</text>
              <!-- 治理提示（规范 v2.7 P0）：平台封禁与宿主版本不兼容都在这里说清原因，
                   否则用户只看到一个翻不动的开关 -->
              <text v-if="p.revokedReason" class="card-blocked">{{ $t('market.revokedPrefix') }}{{ p.revokedReason }}</text>
              <text v-else-if="p.incompatibleReason" class="card-blocked">{{ p.incompatibleReason }}</text>
              <text v-if="pluginActionHints[p.id]" class="card-update-message" role="status">{{ pluginActionHints[p.id] }}</text>
              <text class="card-caps">{{ capabilityLine(p) }}</text>

              <view class="tool-list" v-if="p.tools && p.tools.length">
                <view v-for="t in p.tools" :key="t.name" class="tool-item">
                  <text class="tool-name">{{ t.name }}</text>
                  <text class="tool-desc">{{ t.description }}</text>
                </view>
              </view>
            </view>
          </view>

          <!-- Skill 区块（规范见 docs/SKILL_SPEC.md） -->
          <view class="section-head">
            <text class="section-title">{{ $t('market.sectionSkillTitle') }}</text>
            <text class="section-sub">{{ $t('market.sectionSkillSub') }}</text>
          </view>
          <view class="builtin-workflow-banner">
            <text>{{ $t('market.builtinWorkflowsMarketNotice') }}</text>
            <view class="builtin-workflow-banner-actions">
              <text class="builtin-workflow-banner-link" @tap="openBuiltinWorkflowSettings">{{ $t('chat.builtinWorkflowsAdvancedBtn') }}</text>
              <component :is="'button'" type="button" class="import-skillmd-btn" @click="showSkillMdImport = true">{{ $t('market.importSkillMdBtn') }}</component>
            </view>
          </view>
          <view v-if="conversationSkills.length === 0" class="empty">
            <svg class="empty-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
              <path v-for="(d, i) in ICONS.skill" :key="i" :d="d" stroke="currentColor" stroke-width="1.25" stroke-linecap="round" stroke-linejoin="round" />
            </svg>
            <text class="empty-title">{{ $t('market.noLocalSkills') }}</text>
            <text class="empty-hint">{{ $t('market.noLocalSkillsHint') }}</text>
          </view>
          <view v-else class="card-grid">
            <view v-for="s in conversationSkills" :key="s.id" class="ed-card" :class="{ off: !s.enabled }">
              <view class="card-head">
                <view class="head-text">
                  <view class="kicker">
                    <svg class="kicker-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                      <path v-for="(d, i) in categoryGlyph(s.category)" :key="i" :d="d" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round" />
                    </svg>
                    <text>{{ categoryLabel(s.category) }}</text>
                    <template v-if="s.sourcePluginId">
                      <text class="kicker-sep"></text>
                      <text>{{ $t('market.fromPlugin', { pluginId: s.sourcePluginId }) }}</text>
                    </template>
                  </view>
                  <text class="card-title">{{ s.name || s.id }}</text>
                  <text class="card-note">{{ activationHint(s) }}</text>
                </view>
                <!-- 插件携带的 Skill 跟随插件启停，不单独设生效方式 -->
                <AwdSelect
                  v-if="!s.sourcePluginId"
                  class="mode-picker"
                  :range="ACTIVATION_LABELS"
                  :value="activationIndex(s)"
                  :disabled="switching"
                  @change="onActivationChange(s, $event)"
                />
                <AwdSwitch v-else class="plugin-switch" :checked="s.enabled" disabled />
              </view>

              <text class="card-desc">{{ s.description || $t('market.noDescription') }}</text>
              <text v-if="triggerLine(s.triggers)" class="card-triggers">{{ triggerLine(s.triggers) }}</text>
            </view>
          </view>
        </template>

      </view>
    </scroll-view>
    <SkillMdImportModal
      :visible="showSkillMdImport"
      @close="showSkillMdImport = false"
      @imported="onSkillMdImported"
    />
  </view>
</template>

<script>
import { errorText } from '@/utils/errorToast.js'
import { pendingToolChanges, promptToolApproval } from '@/utils/pluginToolApproval.js'
import AwdInlineError from './AwdInlineError.vue'
import SkillMdImportModal from './SkillMdImportModal.vue'
import { getPlugins, setPluginEnabled, rescanPlugins, getSkills, setSkillActivation, rescanSkills, getSkillMarket, installMarketSkill, uninstallMarketSkill, getPluginMarket, installMarketPlugin, uninstallMarketPlugin, getBundledPlugins, installBundledPlugin } from '@/services/api.js'
import { canInstall, paidState, priceLabel, purchaseUrl } from '@/utils/marketPricing.js'
import { isChineseOnly, marketSearchMatches } from '@/utils/marketContent.js'
import { applyPluginUpdate } from '@/utils/pluginUpdateFlow.js'
import { marketFailureText } from '@/utils/marketActionFailure.js'
import { mergePluginCatalog, isPluginUpdateAvailable, isNewerVersion } from '@/utils/marketUpdates.js'
import { requireAccount, isAccountLoginRetry } from '@/utils/requireAccount.js'
import { refreshEntitlements } from '@/composables/useEntitlement.js'
import { openExternalUrl } from '@/utils/externalLink.js'
import { ICONS } from '@/config/icons.js'
import { isAiWorkflowSkill } from '@/utils/chatSelectableSkills.mjs'
import { APP_LANGUAGE_EVENT } from '@/utils/appLanguage.js'
import { t } from '@/i18n'
import AwdSelect from '@/components/AwdSelect.vue'
import McpConnectionsPanel from '@/components/admin/McpConnectionsPanel.vue'
import AwdSwitch from '@/components/AwdSwitch.vue'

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

// 分类沿用官网 SKILL_CATEGORIES（aiworkdeckweb lib/skill-categories）；registry 未返回 category 时归入"其他"
const SKILL_CATEGORIES = [
  { id: 'all', get label() { return t('market.catAll') } },
  { id: 'contract', get label() { return t('market.catContract') } },
  { id: 'litigation', get label() { return t('market.catLitigation') } },
  { id: 'compliance', get label() { return t('market.catCompliance') } },
  { id: 'research', get label() { return t('market.catResearch') } },
  { id: 'corporate', get label() { return t('market.catCorporate') } },
  { id: 'office', get label() { return t('market.catOffice') } },
  { id: 'other', get label() { return t('market.catOther') } },
]

// 分类 → 线性图标，与官网 CategoryIcon.tsx 同一套映射
const CATEGORY_GLYPHS = {
  contract: ICONS.catContract,
  litigation: ICONS.catLitigation,
  compliance: ICONS.catCompliance,
  research: ICONS.catResearch,
  corporate: ICONS.catCorporate,
  office: ICONS.catOffice,
  other: ICONS.catOther,
}

const TABS = [
  { key: 'skill', get label() { return t('market.tabSkillMarket') } },
  { key: 'plugin', get label() { return t('market.tabPluginMarket') } },
  { key: 'mcp', get label() { return t('mcp.label') } },
  { key: 'installed', get label() { return t('market.tabInstalled') } },
]

// Skill 生效方式三档，顺序与 picker 下标一一对应
const ACTIVATION_MODES = ['auto', 'manual', 'disabled']

// 卡片上最多平铺 3 个触发词，其余折成 +N
const TRIGGER_PREVIEW = 3

export default {
  name: 'MarketPane',
  components: { AwdSelect, AwdSwitch, McpConnectionsPanel, AwdInlineError, SkillMdImportModal },
  inject: { openWorkflowEditorTab: { default: null }, openSettingsTab: { default: null } },
  props: {
    /** true=独立页面（渲染返回按钮，返回走 uni.navigateBack）；false=嵌入 workbench 窗格 */
    standalone: {
      type: Boolean,
      default: false,
    },
  },
  data() {
    return {
      activeTab: 'skill',
      searchText: '',
      activeCategory: 'all',
      plugins: [],
      skills: [],
      marketSkills: [],
      marketLoading: false,
      marketError: '',
      marketBusyId: '',
      marketPlugins: [],
      marketPluginLoading: false,
      marketPluginError: '',
      pluginBusyId: '',
      pluginActionErrors: {},
      // dev-board#2153 R3: version each failed install was for; a reload that shows it installed clears the error
      pluginFailedTargets: {},
      pluginActionHints: {},
      // 是否已连接官网账户；随广场列表响应下发（付费未购项据此在「购买」与「需连接账户」之间选）
      accountConnected: false,
      loading: false,
      switching: false,
      rescanning: false,
      showSkillMdImport: false,
    }
  },
  computed: {
    // Plugin cards: an entry is installed when the local plugin list has it, even if the
    // catalogue entry (bundled list offline, or the registry) leaves installed unset (dev-board#2170).
    pluginCards() {
      const local = new Set((this.plugins || []).map(p => p.id))
      return this.marketPlugins.map(m => (m.installed === true || !local.has(m.id) ? m : { ...m, installed: true }))
    },
    TABS() {
      return TABS.map(tab => ({ key: tab.key, label: tab.label }))
    },
    ACTIVATION_LABELS() {
      return [
        this.$t('market.activationAuto'),
        this.$t('market.activationManual'),
        this.$t('market.activationDisabled'),
      ]
    },
    ICONS() {
      return ICONS
    },
    conversationSkills() {
      return this.skills.filter(s => !s.builtinWorkflow && isAiWorkflowSkill(s) && !(s.id === 'tencent-meeting' && this.skills.some(row => row.sourcePluginId === 'tencent-meeting')))
    },
    installedCount() {
      return this.plugins.length + this.skills.filter(s => !s.builtinWorkflow).length
    },
    /** 分类导航带计数，空分类不占位（与官网 catCount 过滤一致） */
    visibleCategories() {
      return SKILL_CATEGORIES
        .map(c => ({
          id: c.id,
          label: c.label,
          count: c.id === 'all'
            ? this.marketSkills.length
            : this.marketSkills.filter(m => (m.category || 'other') === c.id).length,
        }))
        .filter(c => c.id === 'all' || c.count > 0)
    },
    filteredMarketSkills() {
      const kw = this.searchText.trim().toLowerCase()
      return this.marketSkills.filter(m => {
        if (!isAiWorkflowSkill(m)) return false
        if (this.activeCategory !== 'all' && (m.category || 'other') !== this.activeCategory) return false
        return marketSearchMatches(kw, m)
      })
    },
  },
  // 原页面在 onLoad 里拉取（无路由参数依赖）；组件化后等价迁到 mounted，
  // 嵌入态每次挂载（含 :key 变化触发的重挂）都会重新拉取四组数据
  mounted() {
    this.reloadAll()
    // 设置页连接/断开账户后广播回来：付费项的按钮形态跟着账户状态变，
    // 而设置页是 navigateTo 打开的、本页并不销毁，不订阅就会停在旧状态转不出去
    uni.$on('awd:market-changed', this.reloadAll)
    uni.$on(APP_LANGUAGE_EVENT, this.reloadAll)
  },
  beforeUnmount() {
    uni.$off('awd:market-changed', this.reloadAll)
    uni.$off(APP_LANGUAGE_EVENT, this.reloadAll)
  },
  methods: {
    openBuiltinWorkflowSettings() {
      if (this.openWorkflowEditorTab) {
        this.openWorkflowEditorTab({ workflowId: 'contract-review', versionId: 'default' })
        return
      }
      if (this.openSettingsTab) {
        this.openSettingsTab({ nav: 'workflows' })
        return
      }
      uni.navigateTo({ url: '/pages/admin/admin?nav=workflows' })
    },
    async onSkillMdImported() {
      this.activeTab = 'installed'
      await this.reloadAll()
      uni.$emit('awd:market-changed')
    },
    reloadAll() {
      return Promise.all([this.loadPlugins(), this.loadSkills(), this.loadMarket(), this.loadPluginMarket()]).then((r) => {
        for (const [id, target] of Object.entries(this.pluginFailedTargets)) {
          const now = this.plugins.find(p => p.id === id)
          if (now && (target === '*' || now.version === target)) { this.pluginActionErrors[id] = ''; delete this.pluginFailedTargets[id] }
        }
        return r
      })
    },
    tabCount(key) {
      // X57: an unreachable catalogue has no count; the plugin tab still lists the bundled plugins it shows
      if (key === 'skill') return this.marketError ? '–' : this.marketSkills.length
      if (key === 'plugin') return this.marketPlugins.length
      return this.installedCount
    },
    permissionLabel(perm) {
      return PERMISSION_LABELS[perm] || perm
    },
    /** 工具数 + 声明能力合成一行正文，替代原来一排橙色胶囊 */
    capabilityLine(item) {
      const parts = []
      const toolCount = item.toolCount != null ? item.toolCount : (item.tools || []).length
      if (toolCount) parts.push(this.$t('market.toolCount', { count: toolCount }))
      const perms = (item.permissions || []).map(p => this.permissionLabel(p))
      parts.push(perms.length ? this.$t('market.requiresPerms', { perms: perms.join(this.$t('market.listSeparator')) }) : this.$t('market.noSensitiveCapability'))
      return parts.join(' · ')
    },
    /** 触发词按官网排版收成一行「引号」，超出折为 +N */
    // Q1: Chinese-only registry entries are tagged outside a Chinese UI (utils/marketContent.js).
    chineseOnly(m) {
      return isChineseOnly(m, this.$i18n && this.$i18n.locale)
    },
    triggerLine(triggers) {
      const list = triggers || []
      if (!list.length) return ''
      const head = list.slice(0, TRIGGER_PREVIEW).map(trigger => this.$t('market.triggerWrap', { trigger })).join(' ')
      return list.length > TRIGGER_PREVIEW ? `${head} +${list.length - TRIGGER_PREVIEW}` : head
    },
    categoryGlyph(id) {
      return CATEGORY_GLYPHS[id] || CATEGORY_GLYPHS.other
    },
    // 与导入的 priceLabel 重名会让人误以为递归，模板里统一叫 priceTag
    priceTag(m) {
      return priceLabel(m)
    },
    /**
     * 卡片主按钮形态：'install'（免费 / 已购 / 已安装，行为不变）｜'buy'｜'need-account'。
     * 插件更新同样需要当前账户的购买权益；卸载和已安装 Skill 保持原有行为。
     */
    marketAction(m, updating = false) {
      if (m.installed && !updating) return 'install'
      const state = paidState(m, this.accountConnected)
      return state === 'buy' || state === 'need-account' ? state : 'install'
    },
    // 购买走系统浏览器：支付要用用户已登录的浏览器会话
    openPurchase(kind, id) {
      openExternalUrl(purchaseUrl(kind, id))
    },
    /**
     * 「需连接账户」→ 就地登录后继续安装（登录后置，dev-board#1046）。
     * 登录成功后先重拉列表（已购标记是后端按新账户的权益算的），已购/免费就直接装；
     * 没买过则按钮自然变成「购买」，不替用户打开支付页。取消就停在原地。
     */
    async loginThenInstall(kind, item) {
      const ok = await requireAccount({ reason: 'market' })
      if (!ok) return
      await refreshEntitlements(true).catch(() => {})
      if (kind === 'skill') await this.loadMarket()
      else await this.loadPluginMarket()
      const list = kind === 'skill' ? this.marketSkills : this.marketPlugins
      const fresh = (list || []).find((x) => x && x.id === item.id) || item
      if (!canInstall(paidState(fresh, this.accountConnected))) return
      if (kind === 'skill') await this.installSkill(fresh)
      else await this.installPlugin(fresh)
    },
    async refreshPluginPurchase(plugin) {
      if (this.pluginBusyId) return
      this.pluginBusyId = plugin.id
      try {
        await refreshEntitlements(true)
        await this.loadPluginMarket()
      } finally {
        this.pluginBusyId = ''
      }
      const fresh = this.marketPlugins.find(p => p.id === plugin.id)
      if (fresh && canInstall(paidState(fresh, this.accountConnected))) await this.installPlugin(fresh)
      else uni.showToast({ title: this.$t('market.purchaseNotFoundHint'), icon: 'none' })
    },
    formatSize(bytes) {
      if (!bytes) return this.$t('market.unknownSize')
      if (bytes < 1024) return bytes + ' B'
      if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + ' KB'
      return (bytes / 1024 / 1024).toFixed(2) + ' MB'
    },
    // dev-board#2170: never print a registry version lower than (or equal to) the installed one as "latest"
    latestVersionText(plugin) {
      return isNewerVersion(plugin.version, this.installedPluginVersion(plugin)) ? 'v' + plugin.version : this.$t('market.upToDate')
    },
    installedPluginVersion(plugin) {
      return this.plugins.find(p => p.id === plugin.id)?.version || plugin.installedVersion || ''
    },
    pluginUpdateAvailable(plugin) {
      return isPluginUpdateAvailable(plugin, this.plugins.find(p => p.id === plugin.id))
    },
    async loadPluginMarket() {
      this.marketPluginLoading = true
      this.marketPluginError = ''
      try {
        const [res, bundled] = await Promise.all([
          getPluginMarket().catch(e => { this.marketPluginError = e?.message || this.$t('market.networkUnavailable'); return null }),
          getBundledPlugins().catch(() => null),
        ])
        this.marketPlugins = mergePluginCatalog(res?.plugins || [], bundled?.plugins || [])
        if (typeof res?.accountConnected === 'boolean') this.accountConnected = res.accountConnected
      } catch (e) {
        // 注册表不可达只在区块内提示，不影响本地插件与 Skill
        console.warn('在线插件广场不可用:', e)
        this.marketPluginError = e?.message || this.$t('market.networkUnavailable')
        this.marketPlugins = []
      } finally {
        this.marketPluginLoading = false
      }
    },
    async installPlugin(plugin) {
      if (this.pluginBusyId || this.marketAction(plugin, true) !== 'install') return
      const installed = this.plugins.find(p => p.id === plugin.id)
      const isUpdate = !!installed || plugin.installed === true
      if (isUpdate && !this.pluginUpdateAvailable(plugin)) return
      const confirmedVersion = plugin.version
      this.pluginBusyId = plugin.id
      const perms = (plugin.permissions || []).map(p => this.permissionLabel(p)).join(this.$t('market.listSeparator')) || this.$t('market.noSensitiveCapability')
      const ok = await new Promise(resolve => {
        uni.showModal({
          title: this.$t(isUpdate ? 'market.confirmUpdatePluginTitle' : 'market.confirmInstallPluginTitle'),
          content: this.$t(isUpdate ? 'market.confirmUpdatePluginContent' : 'market.confirmInstallPluginContent', {
            name: plugin.name || plugin.id,
            version: plugin.version,
            author: plugin.authorDisplayName || plugin.author || this.$t('market.unknownAuthor'),
            perms,
          }),
          confirmText: this.$t(isUpdate ? 'market.update' : 'market.install'),
          cancelText: this.$t('market.cancelBtn'),
          success: r => resolve(r.confirm),
          fail: () => resolve(false)
        })
      })
      if (!ok) { this.pluginBusyId = ''; return }
      this.pluginActionErrors[plugin.id] = ''
      this.pluginActionHints[plugin.id] = ''
      delete this.pluginFailedTargets[plugin.id]
      uni.$emit('awd:market-action', { id: plugin.id, busy: true })
      try {
        // dev-board#2034: same path as Update all / automatic updates (utils/pluginUpdateFlow.js)
        const { actual, hint } = await applyPluginUpdate({ ...plugin, version: confirmedVersion, permissions: [...(plugin.permissions || [])] }, isUpdate ? installed || { enabled: false } : null, {
          install: m => (m.bundled ? installBundledPlugin(m.id) : installMarketPlugin(m.id)),
          getPlugins,
          setEnabled: setPluginEnabled,
        })
        if (installed) Object.assign(installed, actual || { enabled: false, version: '' })
        if (hint) this.pluginActionHints[plugin.id] = this.$t(hint.key) + (hint.detail ? ' ' + hint.detail : '')
        await this.reloadAll()
        this.notifyMarketChanged()
        const refreshed = this.plugins.find(p => p.id === plugin.id)
        uni.showToast({ title: this.pluginActionHints[plugin.id] || this.$t(isUpdate ? 'market.updatedToast' : refreshed?.enabled ? 'market.genericInstalledToast' : 'market.installedEnableHint'), icon: 'none' })
        // 新版里有权限升高的工具：更新确认框只列插件级权限，这里再逐个工具征得同意（批准前后端对 Agent 屏蔽它们）
        if (pendingToolChanges(refreshed).length) {
          try {
            if (await promptToolApproval(refreshed, plugin.name)) {
              uni.showToast({ title: this.$t('market.toolApprovalDone'), icon: 'none' })
              await this.reloadAll()
            }
          } catch (e) {
            this.pluginActionHints[plugin.id] = e?.message || this.$t('market.toolApprovalFailed')
          }
        }
      } catch (e) {
        console.error('安装插件失败:', e)
        // 后端 4011（价格没查到的降级路径）：api.js 已就地弹过登录层；登录成功就重拉列表，
        // 按钮按新账户的已购状态刷新，toast 里是「已登录，请再操作一次」
        // dev-board#2153: always re-read, so the list shows the real state (a timed-out install may have landed;
        // applyPluginUpdate already continued in that case)
        await this.reloadAll()
        const why = marketFailureText(e, { needAdminText: this.$t('market.installFailedNeedAdmin'), errorText, fallbackText: this.$t('common.serviceErrorRetryLater') })
        this.pluginActionErrors[plugin.id] = isUpdate ? this.$t('market.updateFailed') + ' ' + why : why
        this.pluginFailedTargets[plugin.id] = confirmedVersion || '*'
        uni.showToast({ title: this.pluginActionErrors[plugin.id], icon: 'none' })
      } finally {
        this.pluginBusyId = ''
        uni.$emit('awd:market-action', { id: plugin.id, busy: false })
      }
    },
    async uninstallPlugin(plugin) {
      if (this.pluginBusyId) return
      // patrol 20261202-1130: uninstall used to run on one click (install asks first); plugin data in settings is kept
      const ok = await new Promise(resolve => {
        uni.showModal({
          title: this.$t('market.confirmUninstallPluginTitle'),
          content: this.$t('market.confirmUninstallPluginContent', { name: plugin.name || plugin.id }),
          confirmText: this.$t('market.uninstallBtn'),
          cancelText: this.$t('market.cancelBtn'),
          success: r => resolve(r.confirm),
          fail: () => resolve(false),
        })
      })
      if (!ok) return
      this.pluginBusyId = plugin.id
      try {
        await uninstallMarketPlugin(plugin.id)
        uni.showToast({ title: this.$t('market.uninstalledToast'), icon: 'none' })
        await this.loadPlugins()
        await this.loadPluginMarket()
        this.notifyMarketChanged()
      } catch (e) {
        console.error('卸载插件失败:', e)
        uni.showToast({ title: errorText(e, this.$t('market.uninstallFailedNeedAdmin')), icon: 'none' })
      } finally {
        this.pluginBusyId = ''
      }
    },
    categoryLabel(id) {
      const c = SKILL_CATEGORIES.find(c => c.id === (id || 'other'))
      return c ? c.label : this.$t('market.catOther')
    },
    async loadPlugins() {
      this.loading = true
      try {
        const res = await getPlugins()
        this.plugins = Array.isArray(res) ? res : (res?.data || [])
      } catch (e) {
        console.error('加载插件列表失败:', e)
        uni.showToast({ title: this.$t('market.loadPluginListFailed'), icon: 'none' })
      } finally {
        this.loading = false
      }
    },
    // AwdSwitch 直接抛布尔值
    async onToggle(plugin, enabled) {
      if (this.switching || this.pluginBusyId || plugin.revokedReason || plugin.incompatibleReason) return
      this.switching = true
      try {
        await setPluginEnabled(plugin.id, enabled)
        plugin.enabled = enabled
        this.pluginActionHints[plugin.id] = ''
        uni.showToast({ title: enabled ? this.$t('market.enabledToast') : this.$t('market.disabledToggleToast'), icon: 'none' })
        this.notifyMarketChanged()
      } catch (e) {
        console.error('切换插件状态失败:', e)
        // 回滚开关显示
        plugin.enabled = !enabled
        uni.showToast({ title: errorText(e, this.$t('market.operationFailedNeedAdmin')), icon: 'none' })
        await this.loadPlugins()
      } finally {
        this.switching = false
      }
    },
    async loadSkills() {
      try {
        const res = await getSkills()
        this.skills = Array.isArray(res) ? res : (res?.data || [])
      } catch (e) {
        console.error('加载 Skill 列表失败:', e)
        uni.showToast({ title: this.$t('market.loadSkillListFailed'), icon: 'none' })
      }
    },
    // 装/卸/启停改的是全局安装状态：面板型 skill 的启停决定左栏有没有那个图标，
    // 装卸决定左栏广场面板那一行是「安装」还是「已安装」——都必须立刻通知外部重算，
    // 否则同屏的 MarketSidebarPanel 会一直停在旧状态（本页嵌在设置 tab 里时两者共存）。
    // 两个事件都发：广场有两个宿主（左栏列表面板、中栏详情 tab），工作台两个都订。
    notifyMarketChanged() {
      uni.$emit('awd:market-changed')
      uni.$emit('awd:market-changed-from-sidebar')
    },
    activationIndex(skill) {
      const mode = skill.activationMode || (skill.enabled ? 'auto' : 'disabled')
      const idx = ACTIVATION_MODES.indexOf(mode)
      return idx >= 0 ? idx : 0
    },
    activationHint(skill) {
      if (skill.sourcePluginId) return this.$t('market.activationHintSourcePlugin')
      const mode = ACTIVATION_MODES[this.activationIndex(skill)]
      if (mode === 'manual') return this.$t('market.activationHintManual')
      if (mode === 'disabled') return this.$t('market.disabledTag')
      return this.$t('market.activationHintAuto')
    },
    // AwdSelect 直接抛下标
    async onActivationChange(skill, idx) {
      const mode = ACTIVATION_MODES[Number(idx)]
      if (!mode || mode === ACTIVATION_MODES[this.activationIndex(skill)]) return
      const previous = skill.activationMode
      this.switching = true
      try {
        await setSkillActivation(skill.id, mode)
        skill.activationMode = mode
        skill.enabled = mode !== 'disabled'
        uni.showToast({ title: this.$t('market.setActivationTo', { mode: ACTIVATION_LABELS[idx] }), icon: 'none' })
      } catch (e) {
        console.error('设置 Skill 生效方式失败:', e)
        skill.activationMode = previous
        uni.showToast({ title: errorText(e, this.$t('market.operationFailedNeedAdmin')), icon: 'none' })
        await this.loadSkills()
      } finally {
        this.switching = false
      }
    },
    async loadMarket() {
      this.marketLoading = true
      this.marketError = ''
      try {
        const res = await getSkillMarket()
        this.marketSkills = res?.skills || []
        if (typeof res?.accountConnected === 'boolean') this.accountConnected = res.accountConnected
      } catch (e) {
        // 注册表不可达只在区块内提示，不弹 toast、不影响本地插件 / Skill 区块
        console.warn('在线广场不可用:', e)
        this.marketError = e?.message || this.$t('market.networkUnavailable')
        this.marketSkills = []
      } finally {
        this.marketLoading = false
      }
    },
    async installSkill(skill) {
      if (this.marketBusyId) return
      this.marketBusyId = skill.id
      uni.$emit('awd:market-action', { id: skill.id, busy: true })
      try {
        await installMarketSkill(skill.id)
        uni.showToast({ title: skill.installed ? this.$t('market.updatedToast') : this.$t('market.genericInstalledToast'), icon: 'none' })
        await this.loadSkills()
        await this.loadMarket()
        this.notifyMarketChanged()
      } catch (e) {
        console.error('安装 Skill 失败:', e)
        if (isAccountLoginRetry(e)) await this.loadMarket()
        uni.showToast({ title: errorText(e, this.$t('market.installFailedNeedAdmin')), icon: 'none' })
      } finally {
        this.marketBusyId = ''
        uni.$emit('awd:market-action', { id: skill.id, busy: false })
      }
    },
    async uninstallSkill(skill) {
      if (this.marketBusyId) return
      this.marketBusyId = skill.id
      try {
        await uninstallMarketSkill(skill.id)
        uni.showToast({ title: this.$t('market.uninstalledToast'), icon: 'none' })
        await this.loadSkills()
        await this.loadMarket()
        this.notifyMarketChanged()
      } catch (e) {
        console.error('卸载 Skill 失败:', e)
        uni.showToast({ title: errorText(e, this.$t('market.uninstallFailedNeedAdmin')), icon: 'none' })
      } finally {
        this.marketBusyId = ''
      }
    },
    async rescan() {
      if (this.rescanning) return
      this.rescanning = true
      try {
        const res = await rescanPlugins()
        const skillRes = await rescanSkills().catch(() => null)
        uni.showToast({
          title: this.$t('market.scanComplete', { pluginCount: res?.pluginCount ?? 0, skillCount: skillRes?.skillCount ?? 0 }),
          icon: 'none'
        })
        await this.loadPlugins()
        await this.loadSkills()
        await this.loadPluginMarket()
      } catch (e) {
        console.error('重新扫描失败:', e)
        uni.showToast({ title: errorText(e, this.$t('market.scanFailedNeedAdmin')), icon: 'none' })
      } finally {
        this.rescanning = false
      }
    },
    goBack() {
      // 直接打开本页（没有历史栈）时 navigateBack 会静默失败，回工作台
      const toWorkbench = () => uni.reLaunch({ url: '/pages/project-overview/project-overview' })
      if (getCurrentPages().length <= 1) return toWorkbench()
      uni.navigateBack({ fail: toWorkbench })
    },
  }
}
</script>

<style lang="scss" scoped>
/* 视觉规范：aiworkdeckweb/DESIGN.md（法律刊物式编辑排版）。
   色值与官网 globals.css 的 CSS 变量一一对应，改这里先去改官网。 */

$gray-dark: var(--awd-text);
$gray-medium: var(--awd-text-2);
$gray-light: var(--awd-surface-3);

/* 展示级衬线：大标题 / 区块题名 / 卡片题名 / 统计数字。
   桌面端不打包 Noto Serif SC，回落到系统宋体栈（与官网 .font-display 同一条链） */
@mixin display-serif {
  font-family: 'Noto Serif SC', 'Source Han Serif SC', 'Songti SC', 'STSong', 'SimSun', Georgia, serif;
}

@mixin mono {
  font-family: ui-monospace, 'SF Mono', Menlo, Consolas, monospace;
}

/* 组件根：占满宿主（整页壳或 workbench 窗格），滚动收在内部 scroll-view */
.market-pane {
  --awd-font-size-watermark: 220px;
  --awd-font-size-hero: 38px;
  --awd-font-size-hero-sm: 30px;
  --awd-font-size-stat: 24px;
  --awd-font-size-kpi: 22px;
  --awd-font-size-card-title: 19px;
  --awd-font-size-section: 17px;
  /* Q8: these referred to themselves (invalid), so the watermark rendered as a solid dark "E"; values from before f654e058b */
  --awd-hero-watermark-color: rgba(255, 255, 255, 0.035);
  --awd-hero-sep-color: rgba(255, 255, 255, 0.15);
  --awd-hero-ghost-border: rgba(255, 255, 255, 0.22);
  --awd-hero-ghost-hover-border: rgba(255, 255, 255, 0.45);
  --awd-hero-ghost-hover-bg: rgba(255, 255, 255, 0.06);
  height: 100%;
  min-height: 0;
  background: var(--awd-bg);
  display: flex;
  flex-direction: column;
  box-sizing: border-box;
  overflow: hidden;
}

/* ---------- Hero ---------- */
.hero {
  position: relative;
  overflow: hidden;
  flex-shrink: 0;
  background: linear-gradient(135deg, var(--awd-accent-hover) 0%, var(--awd-accent-hover) 55%, var(--awd-accent-hover) 100%);
}

/* 细颗粒噪点，压住大面积色块的塑料感 */
.hero-grain {
  position: absolute;
  top: 0;
  left: 0;
  right: 0;
  bottom: 0;
  opacity: 0.05;
  mix-blend-mode: overlay;
  pointer-events: none;
  background-image: url("data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' width='160' height='160'%3E%3Cfilter id='n'%3E%3CfeTurbulence type='fractalNoise' baseFrequency='0.9' numOctaves='2' stitchTiles='stitch'/%3E%3C/filter%3E%3Crect width='160' height='160' filter='url(%23n)' opacity='0.5'/%3E%3C/svg%3E");
}

/* 巨型衬线字水印，做非对称构图 */
.hero-watermark {
  @include display-serif;
  position: absolute;
  right: 24px;
  bottom: -56px;
  font-size: var(--awd-font-size-watermark);
  font-weight: 900;
  line-height: 1;
  color: var(--awd-hero-watermark-color);
  pointer-events: none;
  user-select: none;
}

.hero-inner {
  position: relative;
  max-width: 1140px;
  margin: 0 auto;
  width: 100%;
  box-sizing: border-box;
  padding: 38px 32px 30px;
  display: flex;
  flex-direction: row;
  align-items: flex-start;
  justify-content: space-between;
  gap: 24px;
}

.hero-main {
  display: flex;
  flex-direction: column;
  min-width: 0;
}

/* 眉标：细线 + 全大写字距 */
.eyebrow {
  display: flex;
  flex-direction: row;
  align-items: center;
  gap: 12px;
  margin-bottom: 14px;
}

.eyebrow-line {
  width: 32px;
  height: 1px;
  background: var(--awd-mint);
}

.eyebrow-text {
  font-size: var(--awd-panel-fs-sec);
  letter-spacing: 0.22em;
  text-transform: uppercase;
  /* Q8: accent-text was dark green on the dark-green hero (invisible); mint measured 3.83:1 light / 1.66:1 dark */
  color: var(--awd-text-on-accent);
}

.hero-title {
  @include display-serif;
  font-size: var(--awd-font-size-hero);
  font-weight: 700;
  line-height: 1.2;
  letter-spacing: -0.01em;
  color: var(--awd-text-on-accent);
  margin-bottom: 10px;
}

.hero-sub {
  font-size: var(--awd-font-size-body);
  line-height: 1.7;
  color: var(--awd-text-on-accent);
  max-width: 560px;
}

.hero-stats {
  display: flex;
  flex-direction: row;
  align-items: center;
  gap: 22px;
  margin-top: 26px;
}

.stat {
  display: flex;
  flex-direction: row;
  align-items: baseline;
  gap: 7px;
}

.stat-num {
  @include display-serif;
  font-size: var(--awd-font-size-stat);
  font-weight: 700;
  color: var(--awd-text-on-accent);
}

.stat-label {
  font-size: var(--awd-font-size-body);
  color: var(--awd-text-on-accent);
}

.stat-sep {
  width: 1px;
  height: 18px;
  background: var(--awd-hero-sep-color);
}

.hero-actions {
  display: flex;
  flex-direction: row;
  align-items: center;
  gap: 10px;
  flex-shrink: 0;
}

.btn-icon {
  width: 14px;
  height: 14px;
  flex-shrink: 0;
}

/* 深色底上：主按钮白底深绿字，次按钮描边幽灵（DESIGN.md 七） */
.btn-ghost,
.btn-light {
  display: flex;
  flex-direction: row;
  align-items: center;
  gap: 7px;
  font-size: var(--awd-font-size-body);
  font-weight: 500;
  padding: 8px 16px;
  border-radius: var(--awd-radius-md);
  cursor: pointer;
  transition: all 0.2s ease;
  white-space: nowrap;
}

.btn-ghost {
  color: var(--awd-text-on-accent);
  border: 1px solid var(--awd-hero-ghost-border);

  &:hover {
    color: var(--awd-text-on-accent);
    border-color: var(--awd-hero-ghost-hover-border);
    background: var(--awd-hero-ghost-hover-bg);
  }
}

.btn-light {
  color: var(--awd-text);
  background: var(--awd-surface);
  border: 1px solid var(--awd-surface);
  font-weight: 600;

  &:hover { background: var(--awd-accent-soft); }

  &.is-busy {
    opacity: 0.6;
    pointer-events: none;
  }
}

/* ---------- 主页签：编辑式下划线 ---------- */
.tab-bar {
  flex-shrink: 0;
  background: var(--awd-surface);
  backdrop-filter: blur(20px);
  border-bottom: 1px solid var(--awd-border);
}

.tab-inner {
  max-width: 1140px;
  margin: 0 auto;
  width: 100%;
  box-sizing: border-box;
  padding: 0 32px;
  display: flex;
  flex-direction: row;
  align-items: center;
  gap: 28px;
}

.tab-item {
  display: flex;
  flex-direction: row;
  align-items: baseline;
  gap: 6px;
  font-size: var(--awd-font-size-body);
  color: var(--awd-text-2);
  padding: 14px 0;
  margin-bottom: -1px;
  border-bottom: 2px solid transparent;
  cursor: pointer;
  transition: color 0.2s;
  white-space: nowrap;

  &:hover { color: var(--awd-text); }

  &.active {
    color: var(--awd-accent-text);
    font-weight: 600;
    border-bottom-color: var(--awd-accent);
  }
}

.tab-count {
  @include mono;
  font-size: var(--awd-panel-fs-meta);
  opacity: 0.6;
}

/* ---------- 内容区 ---------- */
.content {
  flex: 1;
  min-height: 0;
}

.content-inner {
  max-width: 1140px;
  margin: 0 auto;
  width: 100%;
  box-sizing: border-box;
  padding: 26px 32px 48px;
}

/* 分类导航（下划线）+ 搜索 */
.filter-bar {
  display: flex;
  flex-direction: row;
  align-items: flex-end;
  justify-content: space-between;
  gap: 24px;
  margin-bottom: 24px;
  border-bottom: 1px solid var(--awd-border);
}

.cat-nav {
  display: flex;
  flex-direction: row;
  align-items: center;
  gap: 20px;
  flex-wrap: wrap;
  min-width: 0;
}

.cat-item {
  display: flex;
  flex-direction: row;
  align-items: baseline;
  gap: 5px;
  font-size: var(--awd-font-size-body);
  color: var(--awd-text-2);
  padding: 8px 0 11px;
  margin-bottom: -1px;
  border-bottom: 2px solid transparent;
  cursor: pointer;
  transition: color 0.2s;
  white-space: nowrap;

  &:hover { color: var(--awd-text); }

  &.active {
    color: var(--awd-accent-text);
    font-weight: 600;
    border-bottom-color: var(--awd-accent);
  }
}

.cat-num {
  @include mono;
  font-size: var(--awd-panel-fs-meta);
  opacity: 0.6;
}

.search-box {
  display: flex;
  flex-direction: row;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
  /* Q8: 240px cut off the placeholder; 420px fits the longest locale (fr, 58 chars) */
  width: 420px;
  max-width: 100%;
  background: var(--awd-surface);
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-md);
  padding: 7px 12px;
  margin-bottom: 8px;
  transition: border-color 0.2s, box-shadow 0.2s;

  &:hover { border-color: var(--awd-border); }

  &:focus-within {
    border-color: var(--awd-mint);
    box-shadow: 0 0 0 3px var(--awd-accent-soft);
  }
}

.search-icon {
  width: 14px;
  height: 14px;
  flex-shrink: 0;
  color: var(--awd-text-2);
}

.search-input {
  font-size: var(--awd-font-size-body);
  color: var(--awd-text);
  flex: 1;
  min-width: 0;
}

/* 区块标题（已安装 tab） */
.section-head {
  display: flex;
  flex-direction: row;
  align-items: baseline;
  gap: 12px;
  padding-bottom: 12px;
  margin-bottom: 20px;
  border-bottom: 1px solid var(--awd-border);

  &:not(:first-child) { margin-top: 36px; }
}

.section-title {
  @include display-serif;
  font-size: var(--awd-font-size-kpi);
  font-weight: 700;
  color: var(--awd-text);
}

.section-sub {
  font-size: var(--awd-font-size-body);
  color: var(--awd-text-2);
}

/* ---------- 卡片 ---------- */
.card-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(320px, 1fr));
  gap: 20px;
}

.ed-card {
  position: relative;
  display: flex;
  flex-direction: column;
  overflow: hidden;
  box-sizing: border-box;
  padding: 22px;
  border-radius: var(--awd-radius-dialog);
  background: var(--awd-surface);
  backdrop-filter: blur(20px);
  border: 1px solid var(--awd-border);
  transition: transform 0.3s ease, border-color 0.3s ease, box-shadow 0.3s ease;

  /* hover 时顶部浮起一条品牌色细线 */
  &::before {
    content: '';
    position: absolute;
    left: 0;
    right: 0;
    top: 0;
    height: 1px;
    background: linear-gradient(90deg, transparent, var(--awd-accent), transparent);
    opacity: 0;
    transition: opacity 0.3s ease;
  }

  &:hover {
    transform: translateY(-4px);
    border-color: var(--awd-accent-soft);
    box-shadow: var(--awd-shadow-lg);

    &::before { opacity: 1; }
  }

  &.off {
    opacity: 0.55;

    &:hover {
      transform: none;
      box-shadow: none;
      border-color: var(--awd-border);

      &::before { opacity: 0; }
    }
  }
}

.card-head {
  display: flex;
  flex-direction: row;
  align-items: flex-start;
  justify-content: space-between;
  gap: 14px;
  margin-bottom: 14px;
}

.head-text {
  display: flex;
  flex-direction: column;
  min-width: 0;
  flex: 1;
}

/* 分类眉标：小图标 + 分类名，替代原来的彩色胶囊 */
.kicker {
  display: flex;
  flex-direction: row;
  flex-wrap: wrap;
  align-items: center;
  gap: 2px 6px;
  margin-bottom: 8px;
  font-size: var(--awd-panel-fs-sec);
  letter-spacing: 0.14em;
  color: var(--awd-text-2);
}

/* Q1: a long category plus "In Chinese" wraps as whole phrases, never mid-phrase */
.kicker > text {
  white-space: nowrap;
}

.market-inline-error {
  margin-top: 8px;
  max-width: 460px;
  text-align: start;
}

.kicker-icon {
  width: 13px;
  height: 13px;
  color: var(--awd-accent-text);
  flex-shrink: 0;
}

.kicker-sep {
  width: 1px;
  height: 11px;
  background: var(--awd-surface-3);
}

.kicker-on {
  color: var(--awd-accent-text);
  font-weight: 600;
}

.kicker-off {
  color: var(--awd-text-3);
}

/* 治理提示（规范 v2.7 P0）：封禁/版本不兼容的原因行 */
.card-blocked {
  display: block;
  margin-top: 6px;
  font-size: var(--awd-panel-fs);
  line-height: 1.5;
  color: var(--awd-danger);
}

.card-title {
  @include display-serif;
  font-size: var(--awd-font-size-card-title);
  font-weight: 700;
  line-height: 1.35;
  color: var(--awd-text);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.card-id {
  @include mono;
  font-size: var(--awd-panel-fs-sec);
  color: var(--awd-text-2);
  margin-top: 4px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* 中文说明句：与 card-id 同位同色，但不用等宽 */
.card-note {
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);
  margin-top: 4px;
  /* Wraps: the Installed/Latest versions and the "needs a newer app" note must stay readable (dev-board#2170). */
  white-space: normal;
  overflow-wrap: break-word;
}

.card-actions {
  display: flex;
  flex-direction: column;
  align-items: stretch;
  gap: 6px;
  flex-shrink: 0;
}

.act-primary {
  margin: 0;
  font-family: inherit;
  line-height: 1.5;
  font-size: var(--awd-panel-fs);
  font-weight: 600;
  text-align: center;
  color: var(--awd-text-on-accent);
  background: var(--awd-accent);
  border: 1px solid var(--awd-accent);
  border-radius: var(--awd-radius-md);
  padding: 5px 16px;
  cursor: pointer;
  transition: background 0.2s;

  &:hover { background: var(--awd-accent-hover); }
  &:focus-visible { outline: 2px solid var(--awd-accent); outline-offset: 2px; }

  &.is-busy {
    opacity: 0.5;
    pointer-events: none;
  }
}

.act-remove {
  font-size: var(--awd-panel-fs);
  text-align: center;
  color: var(--awd-text-2);
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-md);
  padding: 5px 16px;
  cursor: pointer;
  transition: all 0.2s;

  &:hover {
    color: var(--awd-danger-text);
    border-color: var(--awd-danger);
  }
}

.card-desc {
  font-size: var(--awd-font-size-body);
  line-height: 1.7;
  color: var(--awd-text-2);
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
  margin-bottom: 14px;
}

/* 触发词：中文「引号」排版，不用满屏 pill */
.card-triggers {
  font-size: var(--awd-font-size-body);
  line-height: 1.7;
  color: var(--awd-accent-text);
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
  margin-bottom: 18px;
}

/* 工具数与声明能力：一行正文，敏感能力靠文案而非配色喊话 */
.card-update-message {
  display: block;
  margin-top: 8px;
  font-size: var(--awd-panel-fs-sec);
  line-height: 1.5;
  color: var(--awd-warning-text);
}

.card-caps {
  font-size: var(--awd-panel-fs);
  line-height: 1.6;
  color: var(--awd-text-2);
  margin-bottom: 18px;
}

.card-foot {
  display: flex;
  flex-direction: row;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin-top: auto;
  padding-top: 14px;
  border-top: 1px solid var(--awd-border);
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);
}

.foot-author {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.foot-meta {
  display: flex;
  flex-direction: row;
  align-items: center;
  gap: 5px;
  flex-shrink: 0;
}

.foot-icon {
  width: 13px;
  height: 13px;
}

/* 已安装卡片上的控件。AwdSwitch 自己就是小尺寸，不再需要 transform: scale
   （缩放会把描边和圆角一起缩变形，跟旁边的按钮对不齐）。 */
.plugin-switch {
  flex-shrink: 0;
}

.mode-picker {
  flex-shrink: 0;
}

/* 工具清单 */
.tool-list {
  border-top: 1px solid var(--awd-border);
  padding-top: 12px;
  margin-top: auto;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.tool-item {
  display: flex;
  flex-direction: row;
  align-items: baseline;
  gap: 10px;
}

.tool-name {
  @include mono;
  font-size: var(--awd-panel-fs-sec);
  color: var(--awd-accent-text);
  flex-shrink: 0;
}

.tool-desc {
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* ---------- 空状态：留白 + 衬线题名，不用虚线框 ---------- */
.empty {
  padding: 44px 24px;
  text-align: center;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 8px;
}

.empty-icon {
  width: 38px;
  height: 38px;
  color: var(--awd-text-3);
  margin-bottom: 10px;
}

.empty-title {
  @include display-serif;
  font-size: var(--awd-font-size-section);
  font-weight: 700;
  color: var(--awd-text);
}

.empty-hint {
  font-size: var(--awd-font-size-body);
  line-height: 1.7;
  color: var(--awd-text-2);
  max-width: 460px;
}

/* 在线插件区块底部的信任提示：插件与本机应用同权限，这句不能省 */
.market-note {
  display: flex;
  flex-direction: row;
  align-items: flex-start;
  gap: 10px;
  margin-top: 28px;
  padding-top: 18px;
  border-top: 1px solid var(--awd-border);
}

.note-icon {
  width: 15px;
  height: 15px;
  flex-shrink: 0;
  margin-top: 2px;
  color: var(--awd-warning-text);
}

.note-text {
  font-size: var(--awd-panel-fs);
  line-height: 1.8;
  color: var(--awd-text-2);
  max-width: 760px;
}

/* 窄窗口（嵌入 workbench 窗格时以组件自身宽度为准的媒体查询仍按视口触发，
   窄窗格下卡片栅格靠 minmax 自适应） */
@media (max-width: 900px) {
  .hero-inner,
  .tab-inner,
  .content-inner {
    padding-left: 20px;
    padding-right: 20px;
  }

  .hero-inner {
    flex-direction: column;
  }

  .hero-title { font-size: var(--awd-font-size-hero-sm); }
  .hero-watermark { display: none; }

  .filter-bar {
    flex-direction: column;
    align-items: stretch;
  }

  .search-box { width: auto; }

  .card-grid {
    grid-template-columns: 1fr;
  }
}

/* ---------- 嵌入态（standalone=false）：收掉独立页的大 hero/超宽版式，
   与 AdminPane.vue 其余设置分区（.section-card/.section-header/.section-title）
   的卡片式、浅色、统一留白语言对齐。standalone=true 的独立页（/pages/plugin-market）
   不带 .is-embedded，一字不变。色值对照：$gray-dark(var(--awd-text)) = admin 的 $text-main，
   $gray-medium(var(--awd-text-2)) = admin 的 $text-secondary，$gray-light(var(--awd-surface-3)) = admin 的
   $border-color，写法不同是因为两个组件的 scss 变量各自 scoped，数值特意保持一致。 */
.market-pane.is-embedded {
  background: transparent;
}

/* 大 hero 收成与 .section-header 同尺寸的浅色页头：去掉深色渐变、噪点纹理、
   巨型衬线水印与超宽 1140px 版式 */
.market-pane.is-embedded .hero {
  background: var(--awd-surface);
  border-bottom: 1px solid var(--awd-border);
}

.market-pane.is-embedded .hero-grain,
.market-pane.is-embedded .hero-watermark {
  display: none;
}

.market-pane.is-embedded .hero-inner {
  max-width: none;
  padding: 24px 24px 16px;
  align-items: center;
}

.market-pane.is-embedded .hero-title {
  font-family: inherit;
  font-size: var(--awd-font-size-title);
  font-weight: 600;
  color: var(--awd-text);
  margin-bottom: 4px;
}

.market-pane.is-embedded .hero-sub {
  font-size: var(--awd-font-size-body);
  color: var(--awd-text-2);
  max-width: none;
}

.market-pane.is-embedded .hero-stats {
  margin-top: 10px;
  gap: 16px;
}

.market-pane.is-embedded .stat-num {
  font-family: inherit;
  font-size: var(--awd-font-size-reading);
  font-weight: 600;
  color: var(--awd-text);
}

.market-pane.is-embedded .stat-sep {
  background: var(--awd-surface-3);
}

.market-pane.is-embedded .btn-light {
  color: var(--awd-text);
  background: var(--awd-surface);
  border: 1px solid var(--awd-border);

  &:hover { background: var(--awd-bg); }
}

/* 主页签条与内容区：去掉与 hero 呼应的 1140px 超宽版式，改为跟随嵌入容器的实际宽度，
   内边距对齐 .section-body(24px) */
.market-pane.is-embedded .tab-inner,
.market-pane.is-embedded .content-inner {
  max-width: none;
  padding-left: 24px;
  padding-right: 24px;
}

.market-pane.is-embedded .content-inner {
  padding-top: 20px;
  padding-bottom: 32px;
}

/* 「已安装」子页签内的区块标题：22px 展示衬线收成与 admin 分区小标题同级 */
.market-pane.is-embedded .section-title {
  font-family: inherit;
  font-size: var(--awd-font-size-reading);
  font-weight: 600;
  color: var(--awd-text);
}

.builtin-workflow-banner {
  margin-bottom: 16px;
  padding: 10px 14px;
  border-radius: var(--awd-radius-md);
  background: var(--awd-accent-wash);
  border: 1px solid var(--awd-accent-soft);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;

  text {
    font-size: var(--awd-font-size-body);
    color: var(--awd-text-2);
    line-height: 1.5;
  }

  .builtin-workflow-banner-actions {
    display: flex;
    align-items: center;
    gap: 12px;
    flex-wrap: wrap;
  }

  .builtin-workflow-banner-link {
    color: var(--awd-accent-text);
    font-weight: 600;
    cursor: pointer;
    flex-shrink: 0;

    &:hover {
      text-decoration: underline;
    }
  }

  .import-skillmd-btn {
    border: 1px solid var(--awd-accent);
    background: var(--awd-surface);
    color: var(--awd-accent-text);
    font-size: var(--awd-font-size-body);
    font-weight: 600;
    padding: 4px 12px;
    border-radius: var(--awd-radius-md);
    cursor: pointer;

    &:hover {
      background: var(--awd-accent-soft);
    }
  }
}
</style>
