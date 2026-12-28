<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<template>
  <view class="msb">
    <!-- 搜索：过滤全部分组（VS Code 扩展栏语义） -->
    <view class="msb-search">
      <svg class="msb-search-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
        <path v-for="(d, gi) in ICONS.search" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
      </svg>
      <input class="msb-search-input" v-model="searchText" :placeholder="$t('common.search') + ' · ' + $t('market.sectionSkillTitle') + ' / ' + $t('market.sectionPluginTitle') + ' / ' + $t('mcp.label')" />
      <view :title="$t('common.clear')" v-if="searchText" class="msb-search-clear" @tap="searchText = ''">×</view>
    </view>

    <view class="msb-body">
      <view class="msb-section" :class="{ expanded: sections.installed }">
      <!-- ===== 已安装 ===== -->
      <view class="msb-sec-head" @tap="toggleSection('installed')">
        <text class="msb-sec-chevron" :class="{ open: sections.installed }">›</text>
        <text class="msb-sec-title">{{ $t('market.tabInstalled') }}</text>
        <text class="msb-sec-count">{{ installedRows.length + installedMcpRows.length }}</text>
        <view class="msb-sec-spacer"></view>
        <!-- dev-board#2034：全部更新（只跑无需确认的；要新权限 / 要新版应用的留在行上「有更新」） -->
        <component :is="'button'" v-if="readyUpdateCount" type="button" class="msb-update-all" data-update-all
          :disabled="updatingAll" :title="$t('market.updateAllTitle')" @click.stop="updateAll">{{ $t('market.updateAllBtn', { n: readyUpdateCount }) }}</component>
        <view class="msb-sec-action" :title="$t('market.rescanTooltip')" @tap.stop="rescan">
          <svg class="msb-sec-action-icon" :class="{ spinning: rescanning }" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
            <path v-for="(d, gi) in ICONS.refresh" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
          </svg>
        </view>
      </view>
      <view v-if="sections.installed" class="msb-section-content">
        <!-- 「已安装」的插件/Skill 两类改为**横向标签并排**（dev-board#67）：
             竖着叠两个子分组时后一组常被推出视口，"看不全"。标签标题即类型，
             行内不再重复"面板插件/Skill"小字标签。顺序插件在前，与整页版一致。 -->
        <view class="msb-tabs">
          <view
            v-for="group in installedGroups"
            :key="group.key"
            class="msb-tab"
            :class="{ active: installedTab === group.key }"
            @tap="installedTab = group.key"
          >
            <text>{{ group.title }}</text>
            <text class="msb-tab-count">{{ group.rows.length }}</text>
          </view>
        </view>
        <scroll-view scroll-y class="msb-list">
        <view v-if="installedTab === 'skill'" class="msb-builtin-note">
          <text>{{ $t('market.builtinWorkflowsMarketNotice') }}</text>
          <view class="msb-builtin-actions">
            <text class="msb-builtin-action" @tap.stop="openBuiltinWorkflowSettings">{{ $t('chat.builtinWorkflowsAdvancedBtn') }}</text>
            <component :is="'button'" type="button" class="msb-import-skill-btn" @click.stop="showSkillMdImport = true">{{ $t('market.importSkillMdBtn') }}</component>
          </view>
        </view>
        <view v-if="!activeInstalledRows.length" class="msb-empty">
          <text>{{ installedTab === 'mcp' ? $t('common.noData') : searchText ? activeInstalledEmptyText : $t('market.noInstalledYet') }}</text>
        </view>
        <view
          v-for="row in activeInstalledRows"
          :key="'ins-' + row.kind + '-' + row.id"
          class="msb-row"
          @tap="openDetail(row)"
        >
          <view class="msb-row-glyph" :class="{ 'is-plugin': row.kind === 'plugin' || row.panel, 'has-avatar': !!usableAvatar(row.avatarUrl) }">
            <image v-if="usableAvatar(row.avatarUrl)" :src="row.avatarUrl" class="msb-row-avatar" mode="aspectFill" @error="iconBroken(row.avatarUrl)" />
            <svg v-else viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
              <path v-for="(d, gi) in row.glyph" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
            </svg>
          </view>
          <view class="msb-row-main">
            <text class="msb-row-name">{{ row.name }}</text>
            <text v-if="row.desc" class="msb-row-desc">{{ row.desc }}</text>
            <text class="msb-row-meta">{{ row.meta }}</text>
          </view>
          <view class="msb-row-state" :class="row.stateClass" :title="row.stateTitle || null">
            <text>{{ row.stateLabel }}</text>
          </view>
        </view>
        <view class="msb-list-end" />
        </scroll-view>
      </view>
      </view>

      <!-- ===== Marketplace：在线 Skill 与插件收进同一个分组，组内横向双标签
           （左 Skill 右插件，dev-board#67）===== -->
      <view class="msb-section" :class="{ expanded: sections.market }">
      <view class="msb-sec-head" @tap="toggleSection('market')">
        <text class="msb-sec-chevron" :class="{ open: sections.market }">›</text>
        <text class="msb-sec-title" :title="$t('market.tabMarketplace')">{{ $t('market.tabMarketplace') }}</text>
        <text class="msb-sec-count">{{ skillRows.length + pluginRows.length + mcpRows.length }}</text>
        <text v-if="pluginUpdateState.count" class="msb-update-count" :title="$t('market.updateAvailableCount', { count: pluginUpdateState.count })">{{ pluginUpdateState.count }}</text>
        <!-- 「正在检查」写在标题行的空位里：行高固定，出现和消失都不推动下面的列表。
             role="status" 的容器一直在，读屏才会念出后来写进去的字。
             整句放不下时（长语种、窄栏）整句不显示，看右边转动的图标；读屏照样念。
             X8：失败只在列表区出一条目录文案（AwdInlineError），这里只报「正在检查」 -->
        <view class="msb-sec-spacer msb-update-slot" role="status">
          <text v-if="marketPluginLoading" class="msb-update-status">{{ $t('market.checkingUpdates') }}</text>
        </view>
        <component :is="'button'" type="button" class="msb-sec-action msb-check-updates" :title="marketPluginLoading ? $t('market.checkingUpdates') : $t('market.checkForUpdates')" :aria-label="$t('market.checkForUpdates')" :disabled="marketPluginLoading" @click.stop="checkForUpdates">
          <svg class="msb-sec-action-icon" :class="{ spinning: marketPluginLoading }" viewBox="0 0 24 24" fill="none">
            <path v-for="(d, gi) in ICONS.refresh" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
          </svg>
        </component>
      </view>
      <view v-if="sections.market" class="msb-section-content">
        <view class="msb-tabs">
          <view class="msb-tab" :class="{ active: marketTab === 'skill' }" @tap="marketTab = 'skill'">
            <text>{{ $t('market.sectionSkillTitle') }}</text>
            <!-- X8：连不上市场时不显示假的 0 -->
            <text v-if="!marketError" class="msb-tab-count">{{ skillRows.length }}</text>
          </view>
          <view class="msb-tab" :class="{ active: marketTab === 'plugin' }" @tap="marketTab = 'plugin'">
            <text>{{ $t('market.sectionPluginTitle') }}</text>
            <text v-if="!marketPluginError" class="msb-tab-count">{{ pluginRows.length }}</text>
          </view>
          <view class="msb-tab" :class="{ active: marketTab === 'mcp' }" @tap="marketTab = 'mcp'">
            <text>{{ $t('mcp.label') }}</text><text class="msb-tab-count">{{ mcpRows.length }}</text>
          </view>
        </view>

        <scroll-view scroll-y class="msb-list">
        <template v-if="marketTab === 'mcp'">
          <view class="msb-builtin-note"><text>{{ $t('mcp.description') }}</text><text class="msb-builtin-action" @tap="openMcpSettings">{{ $t('mcp.add') }}</text></view>
          <view v-if="mcpError" class="msb-empty msb-error" role="alert">{{ mcpError }}</view>
          <view v-for="row in mcpRows" :key="row.id" class="msb-row" @tap="openMcpSettings(row)">
            <view class="msb-row-glyph"><svg viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg"><path v-for="(d, gi) in row.glyph" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" /></svg></view>
            <view class="msb-row-main"><text class="msb-row-name">{{ row.name }}</text><text class="msb-row-desc">{{ row.meta }}</text></view>
            <text class="msb-row-state">{{ $t('mcp.configure') }}</text>
          </view>
        </template>
        <template v-else-if="marketTab === 'skill'">
          <view class="msb-builtin-note">
            <text>{{ $t('market.builtinWorkflowsMarketNotice') }}</text>
            <text class="msb-builtin-action" @tap.stop="openBuiltinWorkflowSettings">{{ $t('chat.builtinWorkflowsAdvancedBtn') }}</text>
          </view>
          <!-- 已有列表时重新检查，不在上面插「加载中」，否则整个列表会下移再弹回 -->
          <view v-if="marketLoading && !skillRows.length" class="msb-empty"><text>{{ $t('market.loadingEllipsis') }}</text></view>
          <AwdInlineError v-else-if="marketError" class="msb-inline-error" :error="marketError" :context="{ area: 'marketplace', fallbackKey: 'marketplaceUnavailable' }" @refresh="loadMarketSkills" @retry="loadMarketSkills" />
          <view v-else-if="!skillRows.length" class="msb-empty">
            <text>{{ searchText ? $t('market.noMatchingSkill') : $t('market.marketEmptySkillShort') }}</text>
          </view>
          <view
            v-for="row in skillRows"
            :key="'mkt-s-' + row.id"
            class="msb-row"
            @tap="openDetail(row)"
          >
            <view class="msb-row-glyph">
              <svg viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                <path v-for="(d, gi) in row.glyph" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
              </svg>
            </view>
            <view class="msb-row-main">
              <text class="msb-row-name">{{ row.name }}</text>
              <text v-if="row.desc" class="msb-row-desc">{{ row.desc }}</text>
              <text class="msb-row-meta">{{ row.meta }}</text>
            </view>
            <view v-if="row.installed" class="msb-row-state ok"><text>{{ $t('market.installedShort') }}</text></view>
            <view
              v-else-if="row.canInstall"
              class="msb-row-install"
              :class="{ busy: marketBusyId === row.id }"
              @tap.stop="installSkillRow(row)"
            >
              <text>{{ marketBusyId === row.id ? '…' : $t('market.install') }}</text>
            </view>
            <view v-else-if="row.paidState === 'buy'" class="msb-row-install buy" @tap.stop="openPurchase(row)">
              <text>{{ $t('market.buy') }}</text>
            </view>
            <view v-else class="msb-row-state need" @tap.stop="loginThenInstall(row)">
              <text>{{ $t('market.needAccount') }}</text>
            </view>
          </view>
        </template>

        <template v-else>
          <view v-if="marketPluginLoading && !pluginRows.length" class="msb-empty"><text>{{ $t('market.loadingEllipsis') }}</text></view>
          <AwdInlineError v-else-if="marketPluginError" class="msb-inline-error" :error="marketPluginError" :context="{ area: 'marketplace', fallbackKey: 'marketplaceUnavailable' }" @refresh="checkForUpdates" @retry="checkForUpdates" />
          <view v-else-if="!pluginRows.length" class="msb-empty">
            <text>{{ searchText ? $t('market.noMatchingPlugin') : $t('market.marketEmptyPlugin') }}</text>
          </view>
          <view
            v-for="row in pluginRows"
            :key="'mkt-p-' + row.id"
            class="msb-row"
            @tap="openDetail(row)"
          >
            <view class="msb-row-glyph is-plugin" :class="{ 'has-avatar': !!usableAvatar(row.avatarUrl) }">
              <image v-if="usableAvatar(row.avatarUrl)" :src="row.avatarUrl" class="msb-row-avatar" mode="aspectFill" @error="iconBroken(row.avatarUrl)" />
              <svg v-else viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                <path v-for="(d, gi) in row.glyph" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
              </svg>
            </view>
            <view class="msb-row-main">
              <text class="msb-row-name">{{ row.name }}</text>
              <text v-if="row.desc" class="msb-row-desc">{{ row.desc }}</text>
              <text class="msb-row-meta">{{ row.meta }}</text>
            </view>
            <component :is="'button'" type="button" v-if="row.updatable" class="msb-row-install msb-row-update" :title="$t('market.updateToVersion', { version: row.raw.version })" @click.stop="openDetail(row)"><text>{{ $t('market.update') }}</text></component>
            <view v-else-if="row.installed" class="msb-row-state ok"><text>{{ $t('market.installedShort') }}</text></view>
            <view v-else-if="row.needsNewerApp" class="msb-row-state off" :title="$t('market.installNeedsNewerApp', { app: row.raw.requiresHostVersion })" @tap.stop="openDetail(row)"><text>{{ $t('market.needsNewerAppShort') }}</text></view>
            <view v-else-if="row.notIncluded" class="msb-row-state off" @tap.stop="openDetail(row)"><text>{{ $t('components.notIncludedState') }}</text></view>
            <view
              v-else-if="row.canInstall"
              class="msb-row-install"
              :class="{ busy: pluginBusyId === row.id }"
              @tap.stop="installPluginRow(row)"
            >
              <text>{{ pluginBusyId === row.id ? '…' : $t('market.install') }}</text>
            </view>
            <view v-else-if="row.paidState === 'buy'" class="msb-row-install buy" @tap.stop="openPurchase(row)">
              <text>{{ $t('market.buy') }}</text>
            </view>
            <view v-else class="msb-row-state need" @tap.stop="loginThenInstall(row)">
              <text>{{ $t('market.needAccount') }}</text>
            </view>
          </view>
        </template>
        <view class="msb-list-end" />
        </scroll-view>
      </view>
      </view>
    </view>
    <SkillMdImportModal
      :visible="showSkillMdImport"
      @close="showSkillMdImport = false"
      @imported="onSkillMdImported"
    />
  </view>
</template>

<script>
import { errorText } from '@/utils/errorToast.js'
// 插件广场左栏面板（VS Code 扩展栏形态）：搜索 + 已安装/Skill 广场/插件广场
// 两个独立滚动分组的紧凑列表；点行在中栏开详情 tab（emit open-detail），行内快捷安装。
// 数据与安装链路复用 MarketPane 同一组 services/api.js 封装。
import { isVerdictless, marketFailureText, pluginLanded } from '@/utils/marketActionFailure.js'
import { getApiBaseUrl, resolvePluginIconUrl, getCloudAccountGeneration, getMcpConnections, installBundledPlugin, getPlugins, getSkills, getSkillMarket, installMarketSkill, installMarketPlugin, rescanPlugins, rescanSkills } from '@/services/api.js'
import AwdInlineError from './AwdInlineError.vue'
import SkillMdImportModal from './SkillMdImportModal.vue'
import { pluginUpdates, refreshPluginUpdates } from '@/composables/usePluginUpdates.js'
import { isPluginUpdateAvailable } from '@/utils/marketUpdates.js'
import { planMarketUpdates } from '@/utils/marketAutoUpdate.js'
import { updateAllMarketItems } from '@/composables/useMarketAutoUpdate.js'
import { ICONS } from '@/config/icons.js'
import { getPluginAvatarUrl, getPluginGlyphPaths, usablePluginAvatar, markPluginIconBroken } from '@/config/pluginIcons.js'
import { getCurrentUser } from '@/utils/auth.js'
import { isAiWorkflowSkill } from '@/utils/chatSelectableSkills.mjs'
import { isNewlyAuthored } from '@/utils/authoredSkills.mjs'
import { canInstall, paidState, priceLabel, purchaseUrl } from '@/utils/marketPricing.js'
import { formatDownloads, isChineseOnly, marketSearchMatches } from '@/utils/marketContent.js'
import { openExternalUrl } from '@/utils/externalLink.js'
import { requireAccount, isAccountLoginRetry } from '@/utils/requireAccount.js'
import { refreshEntitlements } from '@/composables/useEntitlement.js'
import { APP_LANGUAGE_EVENT } from '@/utils/appLanguage.js'
import { t } from '@/i18n'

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

const CATEGORY_GLYPHS = {
  contract: ICONS.catContract,
  litigation: ICONS.catLitigation,
  compliance: ICONS.catCompliance,
  research: ICONS.catResearch,
  corporate: ICONS.catCorporate,
  office: ICONS.catOffice,
  other: ICONS.catOther,
}

// Plugin permission ids → the labels the install/update confirmations use (dev-board#2034 held reason)
const HELD_PERMISSION_KEYS = { file_read: 'permFileRead', file_write: 'permFileWrite', network: 'permNetwork', im: 'permIm', notifications: 'permNotifications', editor: 'permEditor', ai: 'permAi', speech: 'permSpeech', tasks: 'permTasks', clipboard: 'permClipboard', lawfirm: 'permLawfirm', worklog_read: 'permWorklogRead', project_create: 'permProjectCreate' }
const CATEGORY_KEYS = {
  contract: 'market.catContract',
  litigation: 'market.catLitigation',
  compliance: 'market.catCompliance',
  research: 'market.catResearch',
  corporate: 'market.catCorporate',
  office: 'market.catOffice',
  other: 'market.catOther',
}

const ACTIVATION_STATE = {
  auto: 'market.activationStateAuto',
  manual: 'market.activationStateManual',
  disabled: 'market.activationDisabled',
}

export default {
  components: { AwdInlineError, SkillMdImportModal },
  name: 'MarketSidebarPanel',
  inject: { openWorkflowEditorTab: { default: null }, openSettingsTab: { default: null } },
  emits: ['open-detail'],
  data() {
    return {
      searchText: '',
      sections: { installed: true, market: true },
      // 「已安装」与 Marketplace 组内的横向标签（dev-board#67）
      installedTab: 'plugin',
      marketTab: 'skill',
      showSkillMdImport: false,
      mcpConnections: [],
      mcpError: '',
      plugins: [],
      skills: [],
      marketSkills: [],
      pluginUpdateState: pluginUpdates,
      marketLoading: false,
      marketError: '',
      marketBusyId: '',
      pluginBusyId: '',
      rescanning: false,
      updatingAll: false,
      // 是否已连接官网账户；随广场列表响应一起下发（付费未购项据此显示「购买」还是「需连接账户」）
      accountConnected: false,
    }
  },
  computed: {
    marketPlugins() { return this.pluginUpdateState.catalog },
    // dev-board#2034: computed from the lists this panel already loads; no extra requests
    updatePlan() {
      return planMarketUpdates({ pluginCatalog: this.marketPlugins, installedPlugins: this.plugins, skillMarket: this.marketSkills, installedSkills: this.skills })
    },
    updatePlanById() { return Object.fromEntries(this.updatePlan.map(item => [item.id + ':' + item.kind, item])) },
    readyUpdateCount() { return this.updatePlan.filter(item => item.status === 'ready').length },
    marketPluginLoading() { return this.pluginUpdateState.checking },
    marketPluginError() { return this.pluginUpdateState.error },
    ICONS() {
      return ICONS
    },
    installedRows() {
      const kw = this.searchText.trim().toLowerCase()
      const rows = []
      // Voice UI is an installed plugin. Its legacy AI skills stay in the Skill tab.
      for (const s of this.skills) {
        if (s.builtinWorkflow || !isAiWorkflowSkill(s)) continue
        if (s.id === 'tencent-meeting' && this.skills.some(item => item.sourcePluginId === 'tencent-meeting')) continue
        const mode = s.activationMode || (s.enabled ? 'auto' : 'disabled')
        const metaParts = []
        if (s.version) metaParts.push('v' + s.version)
        if (s.author) metaParts.push(s.author)
        if (s.importedFormat === 'skill-md') metaParts.push('SKILL.md')
        if (s.sourcePluginId) metaParts.push(this.$t('market.fromPluginTag'))
        // 资源包没就绪时按真实状态标：在下就「下载中」，失败就「下载失败」，没装就照常显示启用状态（dev-board#2137）
        const packWaiting = s.packId && s.enabled && s.packReady === false
        const packPending = packWaiting && ['downloading', 'verifying', 'installing'].includes(s.packState)
        const packFailed = packWaiting && s.packState === 'failed'
        // 一句话写 Skill：本机刚创建的（24 小时内）标「新建」并排到最前
        const isNew = !packPending && !packFailed && mode !== 'disabled' && isNewlyAuthored(s)
        const update = this.updatePlanById[s.id + ':skill'] || null
        rows.push({
          kind: 'skill',
          id: s.id,
          name: s.name || s.id,
          desc: s.description || '',
          glyph: CATEGORY_GLYPHS[s.category] || ICONS.skill,
          meta: metaParts.join(' · '),
          stateLabel: packPending
            ? this.$t('market.packDownloadingShort')
            : packFailed ? this.$t('errors.packFailShort')
            : isNew ? this.$t('market.newlyCreatedTag')
            : update ? this.$t('market.updateAvailable')
            : this.$t(ACTIVATION_STATE[mode] || 'market.activationStateAuto'),
          stateClass: packPending ? 'downloading' : packFailed ? 'failed' : isNew ? 'new' : update ? 'update' : (mode === 'disabled' ? 'off' : 'ok'),
          stateTitle: update && update.status === 'held' ? this.heldReasonText(update) : '',
          isNew,
          raw: s,
        })
      }
      for (const p of this.plugins) {
        const latest = (this.marketPlugins || []).find(item => item.id === p.id)
        const updatable = isPluginUpdateAvailable(latest, p)
        const held = this.updatePlanById[p.id + ':plugin']?.status === 'held' ? this.updatePlanById[p.id + ':plugin'] : null
        const localizedName = typeof this.builtinPluginName === 'function' ? this.builtinPluginName(p.id) : ''
        rows.push({
          kind: 'plugin',
          id: p.id,
          name: localizedName || p.name || p.id,
          desc: p.description || '',
          avatarUrl: (typeof getPluginAvatarUrl === 'function' ? getPluginAvatarUrl(p.id) : null) || (typeof resolvePluginIconUrl === 'function' ? resolvePluginIconUrl(p.id, p.icon) : null),
          glyph: typeof getPluginGlyphPaths === 'function' ? getPluginGlyphPaths(p.id) : ICONS.blocks,
          meta: p.version ? ('v' + p.version) : '',
          stateLabel: updatable || held ? this.$t('market.updateAvailable') : (p.enabled ? this.$t('market.enabledTag') : this.$t('market.disabledTag')),
          stateClass: updatable || held ? 'update' : (p.enabled ? 'ok' : 'off'),
          stateTitle: held ? this.heldReasonText(held) : '',
          raw: p,
        })
      }
      return kw ? rows.filter(r => marketSearchMatches(kw, r.raw, [r.name, r.desc], r.kind === 'plugin' ? this.builtinPluginNames(r.id) : [])) : rows
    },
    /** 「已安装」子分组：插件由插件注册表提供；Skill 是 AI 工作方法。 */
    installedPluginRows() {
      return this.installedRows.filter(r => r.kind === 'plugin')
    },
    installedSkillRows() {
      const rows = this.installedRows.filter(r => r.kind === 'skill')
      return rows.filter(r => r.isNew).concat(rows.filter(r => !r.isNew))
    },
    /** 标签顺序：插件在前、Skill 在后，与 MarketPane.vue 已安装 tab 一致。 */
    installedMcpRows() {
      // 走官方通道的连接器（企查查 / 北大法宝）AI 已经在用，同样算「已安装」（patrol 1205-1710：原来显示 MCP 0）
      return this.mcpRows.filter(r => Number(r.raw.revision) > 0 || r.raw.saved || r.raw.configured || r.raw.source === 'official')
    },
    installedGroups() {
      return [
        // 与「可安装」分组和搜索框同序：技能 / 插件 / MCP（POLISH X41）
        { key: 'skill', title: this.$t('market.sectionSkillTitle'), rows: this.installedSkillRows },
        { key: 'plugin', title: this.$t('market.sectionPluginTitle'), rows: this.installedPluginRows },
        { key: 'mcp', title: this.$t('mcp.label'), rows: this.installedMcpRows },
      ]
    },
    activeInstalledRows() {
      return this.installedTab === 'mcp' ? this.installedMcpRows : this.installedTab === 'skill' ? this.installedSkillRows : this.installedPluginRows
    },
    /** dev-board BUG-51：已安装分组的空搜索文案原来永远是笼统的「没有匹配的
     * 已安装项」，跟在线广场里「没有匹配的 Skill」/「没有匹配的插件」这种
     * 按当前子分组具体命名的措辞不一致。改成跟随 installedTab 复用同一套
     * noMatchingSkill/noMatchingPlugin 文案，两边说法统一。 */
    activeInstalledEmptyText() {
      return this.installedTab === 'mcp' ? this.$t('common.noData') : this.installedTab === 'skill' ? this.$t('market.noMatchingSkill') : this.$t('market.noMatchingPlugin')
    },
    mcpRows() {
      const keyword = this.searchText.trim().toLowerCase()
      return this.mcpConnections.filter(c => (c.name + ' ' + c.id).toLowerCase().includes(keyword)).map(c => ({
        id: c.id, kind: 'mcp', name: c.name, desc: this.$t('mcp.description'), meta: this.$t('mcp.' + c.source),
        glyph: ICONS.blocks, stateLabel: this.$t('mcp.configure'), stateClass: c.enabled ? 'ok' : '', raw: c,
      }))
    },
    skillRows() {
      const kw = this.searchText.trim().toLowerCase()
      const rows = this.marketSkills.filter(m => isAiWorkflowSkill(m)).map(m => {
        const cat = m.category || 'other'
        const metaParts = []
        // Q1 follow-up: same "In Chinese" tag as the full Marketplace page, first so truncation keeps it
        if (isChineseOnly(m, this.$i18n && this.$i18n.locale)) metaParts.push(this.$t('market.contentInChinese'))
        // dev-board#2170: an installed row shows the installed version, never a lower registry one next to 已装
        const shownVersion = (m.installed && (this.skills.find(s => s.id === m.id) || {}).version) || m.version
        if (shownVersion) metaParts.push('v' + shownVersion)
        if (m.bundled) metaParts.push(this.$t('pluginPlatform.bundled'))
        // X53: plural-aware count ("1 download"), compact number in the UI language
        const dl = formatDownloads(m.downloads, this.$i18n && this.$i18n.locale)
        if (dl) metaParts.push(this.$t('market.downloadsCount', { count: dl }, Number(m.downloads)))
        metaParts.push(this.$t(CATEGORY_KEYS[cat] || 'market.catOther'))
        if (priceLabel(m)) metaParts.push(priceLabel(m))
        const state = paidState(m, this.accountConnected)
        return {
          kind: 'skill',
          id: m.id,
          name: m.name || m.id,
          desc: m.description || '',
          glyph: CATEGORY_GLYPHS[cat] || CATEGORY_GLYPHS.other,
          meta: metaParts.join(' · '),
          installed: !!m.installed,
          paidState: state,
          canInstall: canInstall(state),
          raw: m,
        }
      })
      return kw ? rows.filter(r => marketSearchMatches(kw, r.raw, [r.name, r.desc])) : rows
    },
    pluginRows() {
      const kw = this.searchText.trim().toLowerCase()
      const installedIds = new Set(this.plugins.map(p => p.id))
      const rows = this.marketPlugins.map(m => {
        const metaParts = []
        if (isChineseOnly(m, this.$i18n && this.$i18n.locale)) metaParts.push(this.$t('market.contentInChinese'))
        // dev-board#2170: an installed row shows the installed version, never a lower registry one next to 已装
        const shownVersion = ((this.plugins || []).find(p => p.id === m.id) || {}).version || m.version
        if (shownVersion) metaParts.push('v' + shownVersion)
        if (m.bundled) metaParts.push(this.$t('pluginPlatform.bundled'))
        const author = m.authorDisplayName || m.author
        if (author) metaParts.push(author)
        if (priceLabel(m)) metaParts.push(priceLabel(m))
        const state = paidState(m, this.accountConnected)
        const localizedName = typeof this.builtinPluginName === 'function' ? this.builtinPluginName(m.id) : ''
        return {
          kind: 'plugin',
          id: m.id,
          name: localizedName || m.name || m.id,
          desc: m.description || '',
          // registry `icon` is an emoji: only an installed copy's manifest icon is used (dev-board#2134)
          avatarUrl: (typeof getPluginAvatarUrl === 'function' ? getPluginAvatarUrl(m.id) : null)
            || (typeof resolvePluginIconUrl === 'function' ? resolvePluginIconUrl(m.id, ((this.plugins || []).find(p => p.id === m.id) || {}).icon) : null),
          glyph: typeof getPluginGlyphPaths === 'function' ? getPluginGlyphPaths(m.id) : ICONS.blocks,
          meta: metaParts.join(' · ') || this.$t('market.pluginLabel'),
          installed: installedIds.has(m.id) || !!m.installed,
          updatable: isPluginUpdateAvailable(m, this.plugins.find(p => p.id === m.id)),
          paidState: state,
          // W39: a version this app is too old for is not installable from the row; the detail explains why
          canInstall: canInstall(state) && !m.requiresHostVersion && !m.notIncluded,
          needsNewerApp: !!m.requiresHostVersion && !(installedIds.has(m.id) || !!m.installed),
          // dev-board#1941: the Clean Enterprise Build leaves this plugin out; listed, never installable
          notIncluded: !!m.notIncluded && !(installedIds.has(m.id) || !!m.installed),
          raw: m,
        }
      })
      return kw ? rows.filter(r => marketSearchMatches(kw, r.raw, [r.name, r.desc], this.builtinPluginNames(r.id))) : rows
    },
  },
  mounted() {
    this._mcpAlive = true
    this._mcpOwner = this.mcpIdentity()
    this._mcpIdentityTimer = setInterval(this.checkMcpIdentity, 1000)
    this.reloadAll()
    // 详情 tab 里装/卸/启停后广播回来刷新列表（组件级订阅，卸载即清理）
    uni.$on('awd:market-changed', this.reloadAll)
    uni.$on('awd:mcp-changed', this.loadMcp)
    uni.$on(APP_LANGUAGE_EVENT, this.reloadAll)
  },
  beforeUnmount() {
    this._mcpAlive = false
    clearInterval(this._mcpIdentityTimer)
    uni.$off('awd:market-changed', this.reloadAll)
    uni.$off('awd:mcp-changed', this.loadMcp)
    uni.$off(APP_LANGUAGE_EVENT, this.reloadAll)
  },
  methods: {
    usableAvatar(url) {
      return usablePluginAvatar(url)
    },
    iconBroken(url) {
      markPluginIconBroken(url)
    },
    /** 内置插件名在中英两种语言下的叫法（搜索用，patrol 1204-0720：英文界面搜「依据」也要找得到） */
    builtinPluginNames(id) {
      const labelKey = id ? BUILTIN_PLUGIN_NAME_KEYS[id] : ''
      if (!labelKey || typeof this.$t !== 'function') return []
      // vue-i18n：t(key, 'zh-CN') 在 legacy 模式下按当前界面语言取词，换语言要走第三参 { locale }
      return ['zh-CN', 'en-US'].map(locale => this.$t(labelKey, {}, { locale })).filter(val => val && val !== labelKey)
    },
    heldReasonText(item) {
      return item.reason === 'appVersion'
        ? this.$t('market.heldNeedsNewerApp')
        : this.$t('market.heldNewPermissions', { list: (item.added || []).map(p => HELD_PERMISSION_KEYS[p] ? this.$t('market.' + HELD_PERMISSION_KEYS[p]) : p).join(this.$t('market.listSeparator')) })
    },
    async updateAll() {
      if (this.updatingAll) return
      this.updatingAll = true
      try { await updateAllMarketItems() }
      catch (e) { uni.showToast({ title: errorText(e, this.$t('market.updateFailed')), icon: 'none' }) }
      finally { this.updatingAll = false; await this.reloadAll() }
    },
    builtinPluginName(id) {
      const labelKey = id ? BUILTIN_PLUGIN_NAME_KEYS[id] : ''
      if (!labelKey || typeof this.$t !== 'function') return ''
      const val = this.$t(labelKey)
      return val && val !== labelKey ? val : ''
    },
    toggleSection(key) {
      this.sections[key] = !this.sections[key]
    },
    async onSkillMdImported(res) {
      this.installedTab = 'skill'
      this.sections.installed = true
      await this.reloadAll()
      uni.$emit('awd:market-changed-from-sidebar')
      const skill = res && res.skill
      if (skill && skill.id) {
        this.$emit('open-detail', { kind: 'skill', id: skill.id, name: skill.name || skill.id, group: false })
      }
    },
    openDetail(row) {
      // group: 「语音」合并插件条目——详情页据此按本机成员 skill 合成视图，
      // 不去在线广场按这个 id 查（'voice' 不是 registry 里的条目）
      if (row.kind === 'mcp') { this.openMcpSettings(row); return }
      this.$emit('open-detail', { kind: row.kind, id: row.id, name: row.name, group: !!row.group })
    },
    // 购买走系统浏览器：支付要用用户已登录的浏览器会话，内嵌 tab 里付不了
    openPurchase(row) {
      openExternalUrl(purchaseUrl(row.kind, row.id))
      uni.showToast({ title: this.$t('market.openedPurchasePage'), icon: 'none' })
    },
    /**
     * 「需连接账户」→ 就地登录后继续安装（登录后置，dev-board#1046）：
     * 登录成功先按新账户同步一次权益、重拉列表，已购/免费就直接装；没买过按钮自然变「购买」。
     */
    async loginThenInstall(row) {
      const ok = await requireAccount({ reason: 'market' })
      if (!ok) return
      await refreshEntitlements(true).catch(() => {})
      if (row.kind === 'skill') await this.loadMarketSkills()
      else await this.loadMarketPlugins()
      const rows = row.kind === 'skill' ? this.skillRows : this.pluginRows
      const fresh = rows.find((r) => r.id === row.id)
      if (!fresh || fresh.installed || !fresh.canInstall) return
      if (fresh.kind === 'skill') await this.installSkillRow(fresh)
      else await this.installPluginRow(fresh)
    },
    // 「配置」带上连接器 id：设置页滚到那张卡并点亮它，而不是停在页顶（patrol 1205-1710）
    openMcpSettings(row) {
      const service = row && row.kind === 'mcp' ? row.id : ''
      if (this.openSettingsTab) this.openSettingsTab({ nav: 'mcp', service })
      else uni.navigateTo({ url: '/pages/admin/admin?nav=mcp' + (service ? '&service=' + encodeURIComponent(service) : '') })
    },
    mcpIdentity() { return JSON.stringify([getApiBaseUrl(), getCurrentUser()?.id, getCloudAccountGeneration()]) },
    checkMcpIdentity() {
      if (this._mcpAlive && this._mcpOwner !== this.mcpIdentity()) {
        this._mcpOwner = this.mcpIdentity(); this.mcpConnections = []; this.mcpError = ''; this.loadMcp()
      }
    },
    async loadMcp() {
      if (!this._mcpAlive) return
      const owner = this._mcpOwner
      const current = () => this._mcpAlive && this._mcpOwner === owner && this.mcpIdentity() === owner
      try { const res = await getMcpConnections(); if (!current()) return; this.mcpConnections = res.connections || []; this.mcpError = '' }
      catch (e) { if (current()) this.mcpError = e.message || this.$t('common.failed') }
    },
    async reloadAll() {
      await Promise.all([this.loadInstalled(), this.loadMarketSkills(), this.loadMarketPlugins(), this.loadMcp()])
    },
    async loadInstalled() {
      try {
        const [pRes, sRes] = await Promise.all([getPlugins(), getSkills()])
        this.plugins = Array.isArray(pRes) ? pRes : (pRes?.data || [])
        this.skills = Array.isArray(sRes) ? sRes : (sRes?.data || [])
      } catch (e) {
        console.error('加载已安装列表失败:', e)
      }
    },
    async loadMarketSkills() {
      this.marketLoading = true
      this.marketError = ''
      try {
        const res = await getSkillMarket()
        this.marketSkills = res?.skills || []
        if (typeof res?.accountConnected === 'boolean') this.accountConnected = res.accountConnected
      } catch (e) {
        console.warn('在线 Skill 广场不可用:', e)
        this.marketError = e?.message || this.$t('market.networkUnavailable')
        this.marketSkills = []
      } finally {
        this.marketLoading = false
      }
    },
    async loadMarketPlugins() {
      const state = await refreshPluginUpdates(true)
      this.accountConnected = state.accountConnected
    },
    async checkForUpdates() {
      if (this.marketPluginLoading) return
      this.marketTab = 'plugin'
      this.sections.market = true
      await Promise.all([this.loadInstalled(), this.loadMarketPlugins()])
      if (!this.marketPluginError) uni.showToast({ title: this.$t('market.updatesChecked'), icon: 'none' })
    },
    async installSkillRow(row) {
      if (this.marketBusyId) return
      this.marketBusyId = row.id
      uni.$emit('awd:market-action', { id: row.id, busy: true })
      try {
        await installMarketSkill(row.id)
        uni.showToast({ title: this.$t('market.genericInstalledToast'), icon: 'none' })
        await this.reloadAll()
        uni.$emit('awd:market-changed-from-sidebar')
      } catch (e) {
        console.error('安装 Skill 失败:', e)
        // 后端 4011 已由 api.js 就地弹过登录层：登录成功就刷新列表，按钮按新账户的状态显示
        if (isAccountLoginRetry(e)) await this.reloadAll()
        uni.showToast({ title: errorText(e, this.$t('market.installFailedNeedAdmin')), icon: 'none' })
      } finally {
        this.marketBusyId = ''
        uni.$emit('awd:market-action', { id: row.id, busy: false })
      }
    },
    async installPluginRow(row) {
      if (this.pluginBusyId) return
      const m = row.raw
      const labels = { file_read: 'permFileRead', file_write: 'permFileWrite', network: 'permNetwork', im: 'permIm', notifications: 'permNotifications', editor: 'permEditor', ai: 'permAi', speech: 'permSpeech', tasks: 'permTasks', clipboard: 'permClipboard', lawfirm: 'permLawfirm', worklog_read: 'permWorklogRead', project_create: 'permProjectCreate' }
      const perms = (m.permissions || []).map(p => labels[p] ? this.$t(`market.${labels[p]}`) : p).join(this.$t('market.listSeparator')) || this.$t('market.noSensitiveCapability')
      const ok = await new Promise(resolve => {
        uni.showModal({
          title: this.$t('market.confirmInstallPluginTitle'),
          content: this.$t('market.confirmInstallPluginContent', {
            name: m.name || m.id,
            version: m.version,
            author: m.authorDisplayName || m.author || this.$t('market.unknownAuthor'),
            perms,
          }),
          confirmText: this.$t('market.install'),
          cancelText: this.$t('market.cancelBtn'),
          success: r => resolve(r.confirm),
          fail: () => resolve(false),
        })
      })
      if (!ok) return
      this.pluginBusyId = row.id
      uni.$emit('awd:market-action', { id: row.id, busy: true })
      try {
        try {
          await (m.bundled ? installBundledPlugin(row.id) : installMarketPlugin(row.id))
        } catch (e) {
          // dev-board#2153: a timeout says nothing about the install; continue if it is there
          if (!isVerdictless(e) || !await pluginLanded(getPlugins, row.id, m.version)) throw e
        }
        await this.reloadAll()
        const enabled = this.plugins.find(p => p.id === row.id)?.enabled
        uni.showToast({ title: this.$t(enabled ? 'market.genericInstalledToast' : 'market.installedNoExecuteHint'), icon: 'none' })
        uni.$emit('awd:market-changed-from-sidebar')
      } catch (e) {
        console.error('安装插件失败:', e)
        await this.reloadAll()
        uni.showToast({ title: marketFailureText(e, { needAdminText: this.$t('market.installFailedNeedAdmin'), errorText, fallbackText: this.$t('common.serviceErrorRetryLater') }), icon: 'none' })
      } finally {
        this.pluginBusyId = ''
        uni.$emit('awd:market-action', { id: row.id, busy: false })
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
          icon: 'none',
        })
        await this.reloadAll()
        uni.$emit('awd:market-changed-from-sidebar')
      } catch (e) {
        console.error('重新扫描失败:', e)
        uni.showToast({ title: errorText(e, this.$t('market.scanFailedNeedAdmin')), icon: 'none' })
      } finally {
        this.rescanning = false
      }
    },
    openBuiltinWorkflowSettings() {
      if (this.openWorkflowEditorTab) {
        this.openWorkflowEditorTab({ workflowId: 'contract-review', versionId: 'default' })
        return
      }
      if (this.openSettingsTab) {
        this.openSettingsTab({ nav: 'workflows' })
      }
    },
  },
}
</script>

<style lang="scss" scoped>
.msb-inline-error { margin: 8px 10px; }
/* VS Code 扩展栏密度 + 产品浅色体系（墨竹青 #2E5A50 主色 / mint var(--awd-mint)（竹月青氛围色）点缀） */
.msb {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
  overflow: hidden;
  background: transparent;
}

.msb-update-all { margin-inline-end: 6px; padding: 2px 8px; border: 1px solid var(--awd-border); border-radius: var(--awd-radius-sm); background: var(--awd-surface); color: var(--awd-text); font-size: var(--awd-panel-fs-meta); line-height: 16px; cursor: pointer; white-space: nowrap; }
.msb-update-all:disabled { opacity: .55; cursor: default; }
.msb-search {
  display: flex;
  align-items: center;
  gap: 6px;
  margin: 8px var(--awd-panel-pad-x) 6px;
  flex-shrink: 0;
  height: 28px;
  padding: 0 8px;
  background: var(--awd-surface);
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-sm);

  &:focus-within {
    border-color: var(--awd-accent-text);
    box-shadow: 0 0 0 var(--awd-focus-width) var(--awd-accent-text);
  }
}

.msb-search-icon {
  width: 13px;
  height: 13px;
  color: var(--awd-text-2);
  flex-shrink: 0;
}

.msb-search-input {
  flex: 1;
  min-width: 0;
  font-size: var(--awd-panel-fs);
  color: var(--awd-text);
  background: transparent;
  border: none;
  outline: none;
  height: 26px;
  line-height: 26px;
}

.msb-search-clear {
  width: 16px;
  height: 16px;
  line-height: 15px;
  text-align: center;
  border-radius: var(--awd-radius-sm);
  color: var(--awd-text-2);
  font-size: var(--awd-font-size-body);
  cursor: pointer;

  &:hover {
    background: var(--awd-surface-2);
    color: var(--awd-text);
  }
}

.msb-body {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}

.msb-section {
  flex: 0 0 auto;
  display: flex;
  flex-direction: column;
  min-height: 0;

  &.expanded { flex: 1 1 0; }
  & + & { border-top: 1px solid var(--awd-border); }
}

.msb-section-content {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}

.msb-list {
  flex: 1;
  height: 0;
  min-height: 0;
  /* 底部淡出：两组对半分高时，被截断的行渐隐，看得出「下面还有、可滚动」，
     而不是像被下一组压住。末尾的 .msb-list-end 垫出同样高度，滚到底时最后一行完整可见。 */
  -webkit-mask-image: linear-gradient(to bottom, #000 calc(100% - 24px), transparent);
  mask-image: linear-gradient(to bottom, #000 calc(100% - 24px), transparent);
}

.msb-list-end {
  height: 24px;
}

/* 分组头：VS Code 式全大写小字 + 计数 */
.msb-sec-head {
  display: flex;
  align-items: center;
  gap: 4px;
  height: var(--awd-panel-sec-h);
  flex-shrink: 0;
  padding: 0 var(--awd-panel-pad-x) 0 6px;
  cursor: pointer;
  user-select: none;

  &:hover {
    background: var(--awd-accent-wash);
  }
}

.msb-sec-chevron {
  width: 12px;
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);
  transition: transform 0.12s ease;
  transform-origin: center;

  &.open {
    transform: rotate(90deg);
  }
}

.msb-sec-title {
  font-size: var(--awd-panel-fs-meta);
  font-weight: 700;
  color: var(--awd-text-2);
  min-width: 0;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.msb-sec-count {
  flex-shrink: 0;
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-text-2);
  background: var(--awd-surface-2);
  border-radius: 999px;
  padding: 0 6px;
  line-height: 14px;
  margin-left: 2px;
}

.msb-sec-spacer {
  flex: 1;
}

.msb-update-count {
  min-width: 14px;
  padding: 0 4px;
  border-radius: 999px;
  background: var(--awd-accent);
  color: var(--awd-text-on-accent);
  font-size: var(--awd-panel-fs-meta);
  text-align: center;
}

/* 一行高、可换行、超出裁掉：整句放得下就在这一行，放不下就整句落到第二行被裁掉，
   不露半个词。::before 占住第一行，否则唯一的一项不会换行。 */
.msb-update-slot {
  min-width: 0;
  height: 16px;
  display: flex;
  flex-wrap: wrap;
  justify-content: flex-end;
  overflow: hidden;

  &::before {
    content: '';
    height: 16px;
  }
}

.msb-update-status {
  font-size: var(--awd-panel-fs-meta);
  line-height: 16px;
  color: var(--awd-text-2);
  white-space: nowrap;
}

.msb-check-updates {
  padding: 0;
  margin: 0;
  border: 0;
  background: transparent;
  &::after { border: 0; }
  &:focus-visible { outline: 2px solid var(--awd-accent); }
}

.msb-row-update {
  margin: 0;
  line-height: 18px;
  &::after { border: 0; }
  &:focus-visible { outline: 2px solid var(--awd-accent-text); outline-offset: 2px; }
}

.msb-row-state.new {
  color: var(--awd-accent-text);
  background: var(--awd-accent-wash);
  font-weight: 600;
}

.msb-row-state.update {
  color: var(--awd-accent-text);
  background: var(--awd-accent-soft);
  font-weight: 600;
}

.msb-sec-action {
  flex-shrink: 0;
  width: 20px;
  height: 20px;
  display: flex;
  align-items: center;
  justify-content: center;
  border-radius: var(--awd-radius-sm);
  color: var(--awd-text-2);
  cursor: pointer;

  &:hover {
    background: var(--awd-accent-soft);
    color: var(--awd-accent-text);
  }
}

.msb-sec-action-icon {
  width: 12px;
  height: 12px;

  &.spinning {
    animation: msb-spin 0.9s linear infinite;
  }
}

@keyframes msb-spin {
  to { transform: rotate(360deg); }
}

/* 组内横向标签（已安装的插件/Skill、Marketplace 的 Skill/插件）：紧凑下划线，
   竖着叠分组会把后一组推出视口（dev-board#67）。 */
.msb-tabs {
  display: flex;
  align-items: center;
  gap: 4px;
  padding: 0 var(--awd-panel-pad-x) 4px 22px;
  flex-shrink: 0;
}

.msb-tab {
  display: flex;
  align-items: center;
  gap: 4px;
  height: 20px;
  padding: 0 8px;
  border-radius: 0;
  border-bottom: 1px solid transparent;
  cursor: pointer;
  background: transparent;

  text {
    font-size: var(--awd-panel-fs-meta);
    font-weight: 600;
    letter-spacing: 0.03em;
    color: var(--awd-text-2);
  }

  &:hover {
    background: var(--awd-accent-wash);
  }

  &.active {
    border-bottom-color: var(--awd-accent-text);

    text {
      color: var(--awd-accent-text);
    }
  }
}

.msb-tab-count {
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-text-2);
}

.msb-tab.active .msb-tab-count {
  color: var(--awd-accent-text);
  opacity: 0.7;
}

.msb-empty {
  padding: 8px 12px 10px 22px;
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-text-2);

  &.msb-error {
    color: var(--awd-danger-text);
  }
}

/* 三行扩展列表：名称和描述使用全宽，操作与版本信息同排。 */
.msb-row {
  display: grid;
  grid-template-columns: 36px minmax(0, 1fr) auto;
  column-gap: 10px;
  row-gap: 1px;
  padding: 8px var(--awd-panel-pad-x);
  cursor: pointer;

  &:hover {
    background: var(--awd-accent-wash);
  }
}

.msb-row-glyph {
  width: 36px;
  height: 36px;
  grid-column: 1;
  grid-row: 1 / 4;
  align-self: center;
  border-radius: var(--awd-radius-md);
  background: var(--awd-accent-soft);
  display: flex;
  align-items: center;
  justify-content: center;
  color: var(--awd-accent-text);
  overflow: hidden;

  svg {
    width: 22px;
    height: 22px;
  }

  /* 插件 = 可执行扩展：深底图标与 Skill（浅底）一眼区分 */
  &.is-plugin {
    background: var(--awd-accent-hover);
    color: var(--awd-text-on-accent);
  }

  &.has-avatar {
    background: var(--awd-surface);
    border: 1px solid var(--awd-border);
    border-radius: 50%;
    padding: 0;
  }
}

.msb-row-avatar {
  width: 100%;
  height: 100%;
  border-radius: 50%;
  display: block;
}

.msb-row-main {
  display: contents;
}

.msb-row-name {
  min-width: 0;
  grid-column: 2 / 4;
  grid-row: 1;
  line-height: 18px;
  font-size: var(--awd-font-size-body);
  font-weight: 600;
  color: var(--awd-text);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.msb-row-desc {
  min-width: 0;
  grid-column: 2 / 4;
  grid-row: 2;
  line-height: 18px;
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.msb-row-meta {
  min-width: 0;
  grid-column: 2;
  grid-row: 3;
  line-height: 18px;
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-text-2);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.msb-row-install {
  grid-column: 3;
  grid-row: 3;
  max-width: 100%;
  flex-shrink: 0;
  align-self: center;
  height: 20px;
  line-height: 18px;
  padding: 0 8px;
  border-radius: var(--awd-radius-sm);
  background: var(--awd-accent);
  border: 1px solid var(--awd-accent);
  cursor: pointer;

  text {
    font-size: var(--awd-panel-fs-meta);
    font-weight: 600;
    color: var(--awd-text-on-accent);
  }

  &:hover {
    background: var(--awd-accent-hover);
  }

  &.busy {
    opacity: 0.6;
    pointer-events: none;
  }

  /* 付费未购：描边而非实心，与「安装」区分开——点它去的是官网，不是本机动作 */
  &.buy {
    background: var(--awd-surface);
    border-color: var(--awd-accent-text);

    text {
      color: var(--awd-accent-text);
    }

    &:hover {
      background: var(--awd-accent-soft);
    }
  }
}

.msb-row-state {
  grid-column: 3;
  grid-row: 3;
  max-width: 100%;
  flex-shrink: 0;
  align-self: center;
  font-size: var(--awd-panel-fs-meta);
  padding: 1px 6px;
  border-radius: 999px;

  &.ok {
    background: var(--awd-accent-soft);

    text {
      color: var(--awd-accent-text);
      font-size: var(--awd-panel-fs-meta);
    }
  }

  &.off {
    background: var(--awd-surface-2);

    text {
      color: var(--awd-text-2);
      font-size: var(--awd-panel-fs-meta);
    }
  }

  /* 未连接账户：与顶栏「试用版」chip 同一族暖色，是引导不是报错 */
  &.need {
    background: var(--awd-bg);
    cursor: pointer;

    text {
      color: var(--awd-warning-text);
      font-size: var(--awd-panel-fs-meta);
    }

    &:hover {
      background: var(--awd-bg);
    }
  }

  /* 资源包下载中：与 .need 同一族暖色（都是「还没就绪」），不可点 */
  &.downloading {
    background: var(--awd-warning-soft);

    text {
      color: var(--awd-warning-text);
      font-size: var(--awd-panel-fs-meta);
    }
  }

  /* 资源包下载失败：详情页里有原因和「重试」 */
  &.failed text {
    color: var(--awd-danger-text);
    font-size: var(--awd-panel-fs-meta);
  }
}

.msb-builtin-note {
  margin: 6px var(--awd-panel-pad-x) 4px;
  padding: 7px 9px;
  border-radius: var(--awd-radius-sm);
  background: var(--awd-accent-wash);
  border: 1px solid var(--awd-accent-soft);
  display: flex;
  flex-direction: column;
  row-gap: 4px;

  text {
    font-size: var(--awd-panel-fs-meta);
    color: var(--awd-text-2);
    line-height: 1.45;
  }

  .msb-builtin-actions {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 8px;
    flex-wrap: wrap;
  }

  .msb-builtin-action {
    align-self: flex-start;
    color: var(--awd-accent-text);
    font-weight: 600;
    cursor: pointer;

    &:hover {
      text-decoration: underline;
    }
  }

  .msb-import-skill-btn {
    border: 1px solid var(--awd-accent);
    background: var(--awd-surface);
    color: var(--awd-accent-text);
    font-size: var(--awd-panel-fs-meta);
    font-weight: 600;
    padding: 2px 8px;
    border-radius: var(--awd-radius-sm);
    cursor: pointer;
    line-height: 1.5;

    &:hover {
      background: var(--awd-accent-soft);
    }
  }
}
</style>
