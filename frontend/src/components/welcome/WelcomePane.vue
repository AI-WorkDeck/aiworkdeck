<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!--
  中栏「欢迎」标签的内容（dev-board#1047，spec 2026-09-29-defer-login-welcome-tab-design §6；结构对齐 VS Code 的 Welcome）。

    品牌标题 + tagline / lead（文案全部取 brand/aiworkdeck/copy.json 已有的 onboarding.unlock.brand.*，不自创）
    开始：新建项目文件夹 / 打开已有文件夹 / 从团队案件库取一份案卷 / 加入或创建团队 / 凭访问码进入案卷（客户）
    最近：最多 8 条（最近打开优先，不足时按最近活动补齐，规则见 welcomeRecent.js）；「更多…」在本页展开全部目录
    上手指南：三张卡，指向官网现有页面，在工作台内置浏览器标签里打开
    底部：「启动时显示欢迎页」（本机记忆，默认开）+ 匿名使用统计的一行非阻塞提示（关掉后不再出现）

  动作的归宿：
    - 新建 / 打开文件夹：emit 给宿主，宿主先把编辑器落盘，再跑与菜单「文件」同一条命令（config/commands/file.js）；
    - 取案卷：与项目列表同一个 CloudAcceptDialog；
    - 加入或创建团队：设置标签的「团队」一栏（注入的 openSettingsTab）。文案按去向写，那一栏没有服务器地址（patrol 20261202-1810）；
    - 凭访问码进入案卷：打开完整工作台的客户协作标签，连接受邀项目而不替换主账号。
    - 进项目：注入的 leaveWorkbench（先落盘再 reLaunch 进带 id 的工作台）。
  客户视图（CLIENT）只看得到 Recent，建项目 / 取案卷 / 连服务器三项对他收起。
-->
<template>
  <view class="welcome-pane-wrap">
  <scroll-view scroll-y class="welcome-pane">
    <view class="welcome-inner">
      <view class="welcome-hero">
        <text class="welcome-brand">{{ $t('onboarding.unlock.brand.brand') }}</text>
      </view>

      <!-- C1: shown only while something waits for the lawyer (zero state would be noise; the rail button stays) -->
      <view v-if="reviewCount > 0" class="welcome-reviews" role="button" tabindex="0" data-welcome="reviews"
        @tap="$emit('open-reviews')" @keydown.enter.prevent="$emit('open-reviews')">
        <text class="welcome-reviews-title">{{ $t('workbench.reviewsEntry') }}</text>
        <text class="welcome-reviews-text">{{ $t('workbench.reviewsNeedYou', { count: reviewCount }) }}</text>
        <text class="welcome-reviews-open">{{ $t('workbench.reviewsOpen') }}</text>
      </view>

      <FirstTasks v-if="showFirstTasks" :busy="firstTaskBusy" @start="$emit('start-first-task', $event, quickPrompt)" @close="endFirstTasks" />

      <!-- 项目已打开时只留右侧 AI 面板一个提问框；这里退成一排快捷按钮（dev-board#2460 owner 定） -->
      <view v-if="!isClientUser" class="welcome-quick-chat" :class="{ 'is-tools-only': inProject }" @keydown.esc="showModelDropdown = false">
        <textarea
          v-if="!inProject"
          v-model="quickPrompt"
          class="welcome-quick-chat-input"
          :placeholder="$t('workbench.welcome.quickChatPlaceholder')"
          :maxlength="-1"
          :auto-height="true"
          @keydown.enter.exact.prevent="submitQuickChat"
        />
        <view class="welcome-quick-chat-actions">
          <view class="welcome-quick-chat-tools">
            <view v-if="!inProject" class="welcome-quick-tool" role="button" tabindex="0" data-quick="model"
              :aria-expanded="showModelDropdown ? 'true' : 'false'"
              @tap="toggleModels" @keydown.enter.stop.prevent="toggleModels" @keydown.space.stop.prevent="toggleModels">
              <text>{{ selectedModelLabel }}</text>
              <svg class="welcome-quick-caret" width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><polyline points="6 9 12 15 18 9" /></svg>
            </view>
            <view class="welcome-quick-tool" data-quick="new-docx" @tap="endFirstTasks(); $emit('quick-create-doc', 'docx')">
              <svg class="welcome-quick-tool-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                <path v-for="(d, gi) in ICONS.filePlus" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
              </svg>
              <text>{{ $t('workbench.welcome.quickNewDocx') }}</text>
            </view>
            <view class="welcome-quick-tool" data-quick="new-md" @tap="endFirstTasks(); $emit('quick-create-doc', 'md')">
              <svg class="welcome-quick-tool-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                <path v-for="(d, gi) in ICONS.docText" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
              </svg>
              <text>{{ $t('workbench.welcome.quickNewMd') }}</text>
            </view>
            <view v-if="canStartRecording" class="welcome-quick-tool" data-quick="start-recording" role="button" tabindex="0" @tap="$emit('start-recording')" @keydown.enter.prevent="$emit('start-recording')" @keydown.space.prevent="$emit('start-recording')">
              <svg class="welcome-quick-tool-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg" aria-hidden="true">
                <path v-for="(d, gi) in ICONS.record" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
              </svg>
              <text>{{ $t('meeting.startRecording') }}</text>
            </view>
          </view>
          <view v-if="!inProject" class="welcome-quick-send" data-quick="send" @tap="submitQuickChat">
            <text>{{ quickPrompt.trim() ? $t('workbench.welcome.quickChatSend') : $t('workbench.welcome.enterChatMode') }}</text>
          </view>
        </view>
      </view>

      <ModelSelectorDropdown v-if="showModelDropdown && !inProject" class="welcome-model-dropdown" placement="down"
        :groups="modelGroups" :current-model-id="selectedModel?.id || ''"
        :price-display="modelCatalog.priceDisplay" :network-region-basis="modelCatalog.networkRegionBasis || ''"
        :empty-state="modelsState" @select="selectWelcomeModel" @retry="loadModels(false)" />

      <view class="welcome-columns">
        <view class="welcome-col welcome-col-main">
          <view class="welcome-section welcome-start">
            <text class="welcome-section-title">{{ $t('welcome.start') }}</text>
            <template v-if="!isClientUser">
              <view class="welcome-action" data-action="new-project" @tap="$emit('new-project')">
                <svg class="welcome-action-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                  <path v-for="(d, gi) in ICONS.folderPlus" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
                </svg>
                <text class="welcome-action-text">{{ isDesktopFs ? $t('account.createFolderTitle') : $t('projects.newProject') }}</text>
              </view>
              <view v-if="isDesktopFs" class="welcome-action" data-action="open-folder" @tap="$emit('open-folder')">
                <svg class="welcome-action-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                  <path v-for="(d, gi) in ICONS.folderOpen" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
                </svg>
                <text class="welcome-action-text">{{ $t('account.openFolderTitle') }}</text>
              </view>
              <!-- 打开文件：以所在文件夹入项目并打开该文件（同菜单「文件 > 打开文件…」file.openFile，dev-board#1059） -->
              <view v-if="isDesktopFs" class="welcome-action" data-action="open-file" @tap="$emit('open-file')">
                <svg class="welcome-action-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                  <path v-for="(d, gi) in ICONS.doc" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
                </svg>
                <text class="welcome-action-text">{{ $t('welcome.openFile') }}</text>
              </view>
              <view class="welcome-action" data-action="pull-case" @tap="showCloudAccept = true">
                <svg class="welcome-action-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                  <path v-for="(d, gi) in ICONS.download" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
                </svg>
                <text class="welcome-action-text">{{ $t('projects.pullFromTeamLibrary') }}</text>
              </view>
              <view class="welcome-action" data-action="connect-team" @tap="onConnectTeam">
                <svg class="welcome-action-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                  <path v-for="(d, gi) in ICONS.link" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
                </svg>
                <text class="welcome-action-text">{{ $t('welcome.connectTeamServer') }}</text>
              </view>
            </template>
            <view class="welcome-action" data-action="access-code" @tap="$emit('open-client-workspace')">
              <svg class="welcome-action-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                <path v-for="(d, gi) in ICONS.logIn" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
              </svg>
              <text class="welcome-action-text">{{ $t('welcome.enterWithAccessCode') }}</text>
            </view>
          </view>

          <view class="welcome-section welcome-recent">
            <text class="welcome-section-title">{{ $t(showAllFolders ? 'projects.allProjects' : 'welcome.recent') }}</text>
            <text v-if="recentState === 'loading'" class="welcome-muted">{{ $t('welcome.recentLoading') }}</text>
            <text v-else-if="recentState === 'error'" class="welcome-muted welcome-link" @tap="loadRecent">{{ $t('welcome.recentLoadFailed') }}</text>
            <text v-else-if="!recentProjects.length" class="welcome-muted welcome-recent-empty">{{ $t('welcome.recentEmpty') }}</text>
            <template v-else-if="!showAllFolders">
              <view
                v-for="p in recentProjects"
                :key="p.id"
                class="welcome-recent-item"
                :class="{ 'is-current': isCurrent(p) }"
                @tap="openProject(p)"
              >
                <text class="welcome-recent-name">{{ p.name }}</text>
                <text class="welcome-recent-meta">{{ recentMeta(p) }}</text>
              </view>
            </template>
            <text class="welcome-link welcome-more" @tap="showAllFolders = !showAllFolders">{{ $t(showAllFolders ? 'welcome.recent' : 'welcome.more') }}</text>
            <view v-if="showAllFolders && recentState === 'ready'" class="welcome-all-folders">
              <FolderCatalog :projects="allProjects" :client="isClientUser" :remove-project="deleteWorkspaceProject" @open-project="openProject" @renamed="onFolderRenamed" @deleted="onFolderDeleted" />
            </view>
            <AccountProjectCatalog v-if="isDesktop && !isClientUser" :local-projects="allProjects" :current-project-id="currentProjectId" @imported="onCatalogImported" @open-project="openProject({ id: $event })" />
          </view>
        </view>

        <view class="welcome-col welcome-col-side">
          <view class="welcome-section welcome-guides">
            <text class="welcome-section-title">{{ $t('welcome.guides') }}</text>
            <view
              v-for="g in guides"
              :key="g.key"
              class="welcome-guide-card"
              :data-guide="g.key"
              @tap="$emit('open-url', g.url)"
            >
              <text class="welcome-guide-title">{{ g.title }}</text>
              <text class="welcome-guide-desc">{{ g.desc }}</text>
            </view>
          </view>
        </view>
      </view>

      <view class="welcome-footer">
        <view class="welcome-startup-toggle" role="checkbox" :aria-checked="showOnStartup ? 'true' : 'false'" @tap="$emit('update:show-on-startup', !showOnStartup)">
          <view class="welcome-checkbox" :class="{ checked: showOnStartup }">
            <svg v-if="showOnStartup" class="welcome-checkbox-mark" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
              <path d="M5 12.5l4.5 4.5L19 7.5" stroke="currentColor" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round" />
            </svg>
          </view>
          <text class="welcome-startup-text">{{ $t('welcome.showOnStartup') }}</text>
        </view>
        <view v-if="componentsSuggested" class="welcome-telemetry welcome-components-notice" role="status">
          <text class="welcome-telemetry-text">{{ componentsWithSlides ? $t('welcome.componentsNotice') : $t('welcome.componentsNoticeNoSlides') }}</text>
          <text class="welcome-link" @tap="$emit('open-components')">{{ $t('welcome.componentsNoticeReview') }}</text>
          <text class="welcome-telemetry-close" :title="$t('welcome.componentsNoticeDismiss')" @tap="$emit('dismiss-components')">×</text>
        </view>
        <view v-if="telemetryNoticeVisible" class="welcome-telemetry">
          <!-- 服务器上的非管理员关不了统计：只说明，不给去设置的链接 -->
          <text v-if="telemetryManagedByAdmin" class="welcome-telemetry-text">{{ $t('welcome.telemetryNoticeManaged') }}</text>
          <text v-else class="welcome-link welcome-telemetry-text" @tap="openTelemetrySettings">{{ $t('welcome.telemetryNotice') }}</text>
          <text class="welcome-telemetry-close" :title="$t('welcome.telemetryNoticeDismiss')" @tap="dismissTelemetryNotice">×</text>
        </view>
      </view>
    </view>

    <CloudAcceptDialog
      v-model:visible="showCloudAccept"
      @accepted="onCloudAccepted"
    />
  </scroll-view>
  </view>
</template>

<script>
import { getMyProjects, getTelemetrySettings, fetchAiModels } from '@/services/api.js'
import { getRecentProjectIds } from '@/utils/recentProjects.js'
import { cachedIsAdmin, getCurrentUser } from '@/utils/auth.js'
import { isDesktopHost, host } from '@/services/host.js'
import { siteBaseUrl } from '@/utils/siteLinks.js'
import { setGlobalOverlay } from '@/utils/overlayState.js'
import { ICONS } from '@/config/icons.js'
import { buildRecentProjects } from './welcomeRecent.js'
import { loadTelemetryNoticeDismissed, saveTelemetryNoticeDismissed } from '@/pages/project-overview/welcomeTab.js'
import { uniStorage } from '@/utils/uniStorage.js'
import FolderCatalog from './FolderCatalog.vue'
import FirstTasks from './FirstTasks.vue'
import { closeFirstTasks, firstTasksOver } from './firstTasks.js'
import AccountProjectCatalog from '@/components/project-list/AccountProjectCatalog.vue'
import ModelSelectorDropdown from '@/components/ModelSelectorDropdown.vue'
import { modelsSignedOut } from '@/utils/modelsEmptyState.js'
import { processingGroups } from '@/utils/modelProcessing.js'
import { ACCOUNT_CHANGED_EVENT } from '@/utils/requireAccount.js'
import CloudAcceptDialog from '@/components/CloudAcceptDialog.vue'
import { onServerRecovered } from '@/services/maintenance.js'
import { createLocalServiceRetry } from '@/utils/localServiceRetry.js'

// dev-board#2364: a list that failed while the local service was starting reloads by itself once it is healthy
const SERVICE_RETRY_DELAY_MS = 1500

let overlaySeq = 0

export default {
  name: 'WelcomePane',
  components: { FirstTasks, ModelSelectorDropdown, CloudAcceptDialog, FolderCatalog, AccountProjectCatalog },
  inject: {
    leaveWorkbench: { default: null },
    deleteWorkspaceProject: { default: null },
    openSettingsTab: { default: null },
  },
  props: {
    /** 工作台当前打开的项目（无项目态为 null）：Recent 里标「当前」，点它不重进 */
    catalogRequest: { type: Number, default: 0 },
    currentProjectId: { type: [Number, String], default: null },
    canStartRecording: { type: Boolean, default: true },
    /** 「启动时显示欢迎页」当前值（本机记忆由宿主持有） */
    showOnStartup: { type: Boolean, default: true },
    /** D6：首启有可选组件可下载——一行提示，代替自动弹窗 */
    componentsSuggested: { type: Boolean, default: false },
    // dev-board#1941: the clean build offers no slides component - the notice names only what is offered
    componentsWithSlides: { type: Boolean, default: true },
    /** C1: matters waiting for the lawyer across plugins serving the "reviews" entry; null = no such entry */
    reviewCount: { type: Number, default: null },
    /** A first task is being opened: no second click */
    firstTaskBusy: { type: Boolean, default: false },
    /** No project open, or the scratch workspace, where the samples are kept */
    firstTasksHere: { type: Boolean, default: false },
  },
  emits: ['start-first-task', 'new-project', 'open-folder', 'open-file', 'open-url', 'activate-current-project', 'project-renamed', 'open-client-workspace', 'update:show-on-startup', 'create-project', 'open-local-folder', 'open-loose-files', 'open-project', 'start-chat', 'quick-create-doc', 'start-recording', 'open-components', 'dismiss-components', 'open-reviews'],
  data() {
    return {
      quickPrompt: '',
      showModelDropdown: false,
      selectedModel: null,
      explicitModel: null,
      modelCatalog: { models: [] },
      // D38：清单为空时是哪种情况（'signin' / 'loading' / 'failed'）
      modelsState: 'loading',
      allProjects: [],
      showAllFolders: this.catalogRequest > 0,
      recentProjects: [],
      recentState: 'loading', // loading | ready | error
      showCloudAccept: false,
      telemetryEnabled: false,
      telemetryDismissed: false,
      firstTasksOver: firstTasksOver(uniStorage),
    }
  },
  computed: {
    showFirstTasks() {
      return !this.firstTasksOver && this.firstTasksHere && !this.isClientUser && this.recentState === 'ready' && !this.allProjects.length
    },
    inProject() {
      return this.currentProjectId != null
    },
    // The automatic option is a host label, not a catalogue name: translate it at render time so a language
    // switch updates the button at once (a name stored in selectedModel kept the old language until restart).
    selectedModelLabel() {
      const model = this.selectedModel
      if (!model) return this.$t('chat.selectModel')
      return model.id === 'auto' ? this.$t('chat.autoModelName') : model.name
    },
    modelGroups() {
      const byPlace = processingGroups(this.modelCatalog.models, this.$t)
      if (byPlace) return byPlace
      const groups = []
      for (const model of this.modelCatalog.models || []) {
        const key = `${model.region}|${model.vendor}`
        let group = groups.find(item => item.key === key)
        if (!group) {
          group = { key, vendor: model.vendor || this.$t('chat.vendorOther'), region: model.region, models: [] }
          groups.push(group)
        }
        group.models.push(model)
      }
      return groups.sort((a, b) => (a.region === 'INTERNATIONAL' ? 1 : 0) - (b.region === 'INTERNATIONAL' ? 1 : 0))
    },
    isDesktop() { return isDesktopHost() },
    ICONS() {
      return ICONS
    },
    isClientUser() {
      const u = getCurrentUser()
      return !!u && u.role === 'CLIENT'
    },
    // 判据同项目列表：有系统文件夹对话框才给「打开已有文件夹」（浏览器端降级为托管空白项目）
    isDesktopFs() {
      return isDesktopHost() && !!(host.fs && host.fs.showOpenDialog)
    },
    guides() {
      // patrol 20261202-1530: locale-prefixed current paths (the bare /start, /showcase, /plugins only
      // worked through redirects and always landed on English pages). Site language zh|en, as elsewhere.
      const locale = (this.$i18n && this.$i18n.locale) || 'zh-CN'
      const base = siteBaseUrl() + '/' + (String(locale).toLowerCase().startsWith('zh') ? 'zh' : 'en')
      return [
        { key: 'start', title: this.$t('welcome.guideStart'), desc: this.$t('welcome.guideStartDesc'), url: base + '/start' },
        { key: 'ai-edit', title: this.$t('welcome.guideAiEdit'), desc: this.$t('welcome.guideAiEditDesc'), url: base + '/videos' },
        { key: 'plugin', title: this.$t('welcome.guidePlugin'), desc: this.$t('welcome.guidePluginDesc'), url: base + '/marketplace/plugins' },
      ]
    },
    telemetryManagedByAdmin() {
      return !isDesktopHost() && !cachedIsAdmin()
    },
    telemetryNoticeVisible() {
      return this.telemetryEnabled && !this.telemetryDismissed
    },
    anyDialogOpen() {
      return this.showCloudAccept
    },
  },
  watch: {
    catalogRequest() { this.showAllFolders = true },
    // 全屏弹窗期间要让工作台把桌面端 BrowserView 藏起来（原生层会盖住 DOM 弹窗）
    anyDialogOpen(open) {
      setGlobalOverlay(!!open, this._overlayHolder)
    },
  },
  created() {
    overlaySeq += 1
    this._overlayHolder = 'welcome-pane-' + overlaySeq
    this.telemetryDismissed = loadTelemetryNoticeDismissed(uniStorage)
  },
  mounted() {
    this.watchServiceRecovery()
    this._stopServerWatch = onServerRecovered(() => {
      if (this.recentState === 'error') this.loadRecent()
      if (this.modelsState === 'failed') this.loadModels(false)
    })
    this.loadRecent()
    this.loadTelemetryState()
    this.loadModels(false)
    // D38：登录/退出后清单要跟着换，不能等用户再开一次菜单才拉
    this._onAccountChanged = () => this.loadModels(false)
    try { uni.$on(ACCOUNT_CHANGED_EVENT, this._onAccountChanged) } catch (e) { /* no event bus in tests */ }
  },
  beforeUnmount() {
    try { uni.$off(ACCOUNT_CHANGED_EVENT, this._onAccountChanged) } catch (e) { /* ignore */ }
    this._stopServerWatch?.()
    this._modelLoadGeneration = (this._modelLoadGeneration || 0) + 1
    setGlobalOverlay(false, this._overlayHolder)
    for (const watcher of [this._recentRetry, this._modelsRetry]) if (watcher) watcher.dispose()
    this._recentRetry = this._modelsRetry = null
  },
  methods: {
    // dev-board#2364: Recent and the model list retry once when the local service is (or becomes) healthy,
    // at most once per down → healthy; tapping 「点此重试」 still works. Browser: no host backend, no-op.
    watchServiceRecovery() {
      const backend = isDesktopHost() ? host.backend : null
      this._recentRetry = createLocalServiceRetry({
        backend, delayMs: SERVICE_RETRY_DELAY_MS, retry: () => this.loadRecent(),
        isFailed: () => this.recentState === 'error', isBusy: () => this.recentState === 'loading',
      })
      this._modelsRetry = createLocalServiceRetry({
        backend, delayMs: SERVICE_RETRY_DELAY_MS, retry: () => this.loadModels(false),
        // Only a failed request: an empty catalogue that did load is a real empty state, not a service problem.
        isFailed: () => this.modelsState === 'failed' && this._modelsLoadFailed === true, isBusy: () => this.modelsState === 'loading',
      })
    },
    async loadModels(accountPrompt) {
      const generation = this._modelLoadGeneration = (this._modelLoadGeneration || 0) + 1
      if (!(this.modelCatalog.models || []).length) this.modelsState = 'loading'
      try {
        const catalog = await fetchAiModels({ accountPrompt })
        if (generation !== this._modelLoadGeneration) return
        this._modelsLoadFailed = false
        this.modelCatalog = catalog || { models: [] }
        this.modelsState = (this.modelCatalog.models || []).length ? 'signin' : 'failed'
        const models = this.modelCatalog.models || []
        const saved = this.explicitModel?.id || uni.getStorageSync('ai_selected_model')
        const selected = models.find(model => model.id === saved || model.aliases?.includes(saved))
        const automatic = { id: 'auto', name: this.$t('chat.autoModelName'), vision: true }
        const fallback = models.find(model => model.id === this.modelCatalog.defaultModel) || models[0]
        this.selectedModel = selected || (models.length ? (!saved || saved === 'auto' ? automatic : fallback) : null)
        if (this.explicitModel) this.explicitModel = this.selectedModel
      } catch (error) {
        if (generation !== this._modelLoadGeneration) return
        this._modelsLoadFailed = true
        this.modelCatalog = { models: [] }
        // D38：没登录才说「请登录」；已登录却拿不到（网络、目录暂不可用）就给「重试」
        this.modelsState = modelsSignedOut(error) ? 'signin' : 'failed'
        this.explicitModel = null
        this.selectedModel = null
        console.warn('[WelcomePane] Model catalog unavailable', error)
        if (this.modelsState === 'failed' && this._modelsRetry) this._modelsRetry.failed()
      }
    },
    toggleModels() {
      this.showModelDropdown = !this.showModelDropdown
      if (this.showModelDropdown) this.loadModels(true)
    },
    selectWelcomeModel(model) {
      this.selectedModel = model
      this.explicitModel = model
      this.showModelDropdown = false
    },
    endFirstTasks() {
      this.firstTasksOver = true
      closeFirstTasks(uniStorage)
    },
    submitQuickChat() {
      const prompt = (this.quickPrompt || '').trim()
      if (prompt) this.endFirstTasks()
      this.showModelDropdown = false
      this.$emit('start-chat', { prompt, model: this.explicitModel })
      this.explicitModel = null
      this.quickPrompt = ''
    },
    async loadRecent() {
      this.recentState = 'loading'
      try {
        const res = await getMyProjects()
        const list = Array.isArray(res) ? res : (res && res.data) || []
        this.allProjects = list
        this.recentProjects = buildRecentProjects(list, getRecentProjectIds())
        this.recentState = 'ready'
      } catch (e) {
        console.warn('[WelcomePane] 读取项目列表失败', e)
        this.recentState = 'error'
        if (this._recentRetry) this._recentRetry.failed()
      }
    },
    async loadTelemetryState() {
      if (this.telemetryDismissed) return
      try {
        const res = await getTelemetrySettings()
        const s = (res && res.data) || res || {}
        this.telemetryEnabled = !!(s.rollupEnabled || s.eventsEnabled)
      } catch (e) {
        // 读不到（团队服务器模式 / 旧后端）就不提示，不打扰
        this.telemetryEnabled = false
      }
    },
    isCurrent(p) {
      return this.currentProjectId != null && Number(p.id) === Number(this.currentProjectId)
    },
    recentMeta(p) {
      if (this.isCurrent(p)) return this.$t('welcome.recentCurrent')
      const raw = p.lastActivityAt || p.updatedAt || p.createdAt
      const d = raw ? new Date(raw) : null
      if (!d || Number.isNaN(d.getTime())) return ''
      const pad = (n) => String(n).padStart(2, '0')
      return this.$t('welcome.recentUpdated', { date: `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}` })
    },
    // 进项目 = 离开当前工作台（带 id 重进），走注入的 leaveWorkbench 先落盘
    openProject(p) {
      if (!p) return
      if (this.isCurrent(p)) { this.$emit('activate-current-project'); return }
      const url = `/pages/project-overview/project-overview?id=${p.id}&pane=files`
      if (this.leaveWorkbench) {
        this.leaveWorkbench(url)
        return
      }
      uni.reLaunch({ url })
    },
    onFolderRenamed({ id, name }) {
      const project = this.allProjects.find(p => p.id === id)
      if (project) project.name = name
      this.$emit('project-renamed', { id, name })
    },
    onFolderDeleted(id) {
      this.allProjects = this.allProjects.filter(p => p.id !== id)
      this.recentProjects = buildRecentProjects(this.allProjects, getRecentProjectIds())
    },
    onCatalogImported(result) {
      if (!result?.projectId) return
      // 取回到当前项目时文件行已由后端建好，本机目录监听不会再报变化（dev-board#2955）：让宿主立刻重拉
      if (this.isCurrent({ id: result.projectId })) { this.$emit('activate-current-project', { refreshFiles: true }); return }
      this.openProject({ id: result.projectId })
    },
    onCloudAccepted(localProjectId) {
      if (localProjectId) this.openProject({ id: localProjectId })
      else this.loadRecent()
    },
    onConnectTeam() {
      if (this.openSettingsTab) this.openSettingsTab({ nav: 'team' })
    },
    openTelemetrySettings() {
      if (this.openSettingsTab) this.openSettingsTab({ nav: 'telemetry' })
    },
    dismissTelemetryNotice() {
      this.telemetryDismissed = true
      saveTelemetryNoticeDismissed(uniStorage)
    },
  },
}
</script>

<style lang="scss" scoped>
.welcome-components-notice { gap: 8px; }
.welcome-pane-wrap {
  position: relative;
  height: 100%;
  min-height: 0;
  overflow: hidden;
  background: var(--awd-surface);
}
.welcome-pane-wrap::after {
  content: '';
  position: absolute;
  left: 0;
  right: 0;
  bottom: 0;
  height: 28px;
  pointer-events: none;
  background: linear-gradient(to bottom, transparent, var(--awd-surface));
}
.welcome-pane {
  height: 100%;
  background: var(--awd-surface);
  color: var(--awd-text);
  container-type: inline-size;
  container-name: welcome-pane;
}

.welcome-inner {
  max-width: 960px;
  margin: 0 auto;
  padding: 36px 48px 48px;
  box-sizing: border-box;
}

.welcome-hero {
  display: flex;
  flex-direction: column;
  gap: 4px;
  margin-bottom: 20px;
}

/* C1: one line, not a card wall; opens the plugin's review view */
.welcome-reviews {
  display: flex;
  flex-direction: row;
  align-items: baseline;
  gap: 10px;
  margin: -8px 0 24px;
  padding: 8px 12px;
  border: 1px solid var(--awd-border-subtle);
  border-radius: var(--awd-radius-sm);
  cursor: pointer;
}
.welcome-reviews:hover,
.welcome-reviews:focus-visible {
  border-color: var(--awd-accent);
}
.welcome-reviews-title {
  font-weight: 600;
  color: var(--awd-text);
}
.welcome-reviews-text {
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);
}
.welcome-reviews-open {
  margin-inline-start: auto; /* logical property: correct side in ar-SA */
  font-size: var(--awd-panel-fs);
  color: var(--awd-accent);
}

.welcome-brand {
  font-size: var(--awd-font-size-title);
  font-weight: 600;
  letter-spacing: 0.2px;
  color: var(--awd-text);
}

.welcome-model-dropdown {
  position: relative;
  top: auto !important;
  margin-top: -28px;
  margin-bottom: 28px;
}

.welcome-quick-chat {
  margin: -8px 0 36px;
  padding: 12px 14px 10px;
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-dialog);
  background: var(--awd-surface);
  box-shadow: var(--awd-shadow-sm);
  transition: border-color 0.15s ease, box-shadow 0.15s ease;
}

.welcome-quick-chat.is-tools-only {
  padding: 0;
  border: none;
  background: transparent;
  box-shadow: none;
}

.welcome-quick-chat.is-tools-only .welcome-quick-chat-actions {
  margin-top: 0;
  padding-top: 0;
  border-top: none;
}

.welcome-quick-chat:not(.is-tools-only):focus-within {
  border-color: var(--awd-accent);
  box-shadow: 0 0 0 2px var(--awd-accent-soft);
}

.welcome-quick-chat-input {
  width: 100%;
  min-height: 44px;
  max-height: 140px;
  padding: 2px 0;
  box-sizing: border-box;
  border: none !important;
  outline: none !important;
  box-shadow: none !important;
  background: transparent !important;
  color: var(--awd-text);
  font-size: var(--awd-font-size-body);
  line-height: 1.6;
}

.welcome-quick-chat :deep(.uni-textarea-wrapper),
.welcome-quick-chat :deep(.uni-textarea-textarea),
.welcome-quick-chat :deep(.uni-textarea-placeholder),
.welcome-quick-chat :deep(textarea) {
  border: none !important;
  outline: none !important;
  box-shadow: none !important;
  background: transparent !important;
  padding: 0 !important;
  margin: 0 !important;
  color: var(--awd-text);
  font-size: var(--awd-font-size-body);
  line-height: 1.6;
}

.welcome-quick-chat :deep(.uni-textarea-placeholder) {
  color: var(--awd-text-3);
}

.welcome-quick-chat-actions {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin-top: 8px;
  padding-top: 8px;
  border-top: 1px solid var(--awd-border-subtle);
}

.welcome-quick-chat-tools {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px;
  min-width: 0;
}

.welcome-quick-caret {
  /* D16：与语言选择器同一个 chevron */
  flex: none;
  opacity: 0.6;
}

.welcome-quick-tool {
  display: flex;
  align-items: center;
  gap: 5px;
  height: 26px;
  padding: 0 8px;
  border-radius: var(--awd-radius-sm);
  color: var(--awd-text-2);
  font-size: var(--awd-panel-fs);
  white-space: nowrap;
  cursor: pointer;
}

.welcome-quick-tool:hover {
  background: var(--awd-surface-2);
  color: var(--awd-text);
}

.welcome-quick-tool:focus-visible {
  outline: 2px solid var(--awd-accent);
  outline-offset: 2px;
}

.welcome-quick-tool-icon {
  width: 15px;
  height: 15px;
  flex-shrink: 0;
}

.welcome-quick-send {
  flex-shrink: 0;
  display: flex;
  align-items: center;
  height: 28px;
  padding: 0 14px;
  border-radius: var(--awd-radius-sm);
  background: var(--awd-accent);
  color: var(--awd-text-on-accent);
  font-size: var(--awd-panel-fs);
  font-weight: 500;
  cursor: pointer;
}

.welcome-quick-send:hover {
  background: var(--awd-accent-hover);
}

.welcome-columns {
  display: flex;
  flex-direction: row;
  gap: 48px;
}

.welcome-col-main {
  flex: 1 1 0;
  min-width: 0;
}

.welcome-col-side {
  flex: 0 0 300px;
}

.welcome-section {
  display: flex;
  flex-direction: column;
  margin-bottom: 28px;
}

.welcome-section-title {
  font-size: var(--awd-font-size-reading);
  font-weight: 600;
  color: var(--awd-text);
  margin-bottom: 10px;
}

.welcome-action {
  display: flex;
  flex-direction: row;
  align-items: center;
  gap: 8px;
  padding: 4px 0;
  cursor: pointer;
  color: var(--awd-accent-text);

  &:hover .welcome-action-text {
    text-decoration: underline;
  }
}

.welcome-action-icon {
  width: 16px;
  height: 16px;
  flex-shrink: 0;
}

.welcome-action-text {
  font-size: var(--awd-font-size-body);
}

.welcome-muted {
  font-size: var(--awd-font-size-body);
  color: var(--awd-text-3);
  line-height: 1.6;
}

.welcome-link {
  color: var(--awd-accent-text);
  cursor: pointer;

  &:hover {
    text-decoration: underline;
  }
}

.welcome-recent-item {
  display: flex;
  flex-direction: row;
  align-items: baseline;
  gap: 12px;
  padding: 4px 0;
  cursor: pointer;
  min-width: 0;

  &:hover .welcome-recent-name {
    text-decoration: underline;
  }

  &.is-current {
    cursor: default;

    .welcome-recent-name {
      color: var(--awd-text);
      text-decoration: none;
    }
  }
}

.welcome-recent-name {
  font-size: var(--awd-font-size-body);
  color: var(--awd-accent-text);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  min-width: 0;
}

.welcome-recent-meta {
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-3);
  white-space: nowrap;
  flex-shrink: 0;
}

.welcome-all-folders { margin-top: 16px; }

.welcome-more {
  margin-top: 6px;
  font-size: var(--awd-font-size-body);
}

.welcome-guide-card {
  padding: 12px 14px;
  margin-bottom: 10px;
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-dialog);
  background: var(--awd-bg);
  cursor: pointer;
  display: flex;
  flex-direction: column;
  gap: 4px;
  transition: border-color 0.15s;

  &:hover {
    border-color: var(--awd-accent-text);
  }
}

.welcome-guide-title {
  font-size: var(--awd-font-size-body);
  font-weight: 600;
  color: var(--awd-text);
}

.welcome-guide-desc {
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);
  line-height: 1.5;
}

.welcome-footer {
  display: flex;
  flex-direction: row;
  align-items: center;
  flex-wrap: wrap;
  gap: 16px;
  margin-top: 12px;
  padding-top: 16px;
  border-top: 1px solid var(--awd-border-subtle);
}

.welcome-startup-toggle {
  display: flex;
  flex-direction: row;
  align-items: center;
  gap: 8px;
  cursor: pointer;
}

.welcome-checkbox {
  width: 14px;
  height: 14px;
  border: 1px solid var(--awd-border-strong);
  border-radius: var(--awd-radius-sm);
  display: flex;
  align-items: center;
  justify-content: center;
  background: var(--awd-surface);
  color: var(--awd-text-on-accent);

  &.checked {
    background: var(--awd-accent);
    border-color: var(--awd-accent);
  }
}

.welcome-checkbox-mark {
  width: 11px;
  height: 11px;
}

.welcome-startup-text {
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);
}

.welcome-telemetry {
  margin-left: auto;
  display: flex;
  flex-direction: row;
  align-items: center;
  gap: 8px;
}

.welcome-telemetry-text {
  font-size: var(--awd-panel-fs);
}

.welcome-telemetry-close {
  font-size: var(--awd-font-size-reading);
  line-height: 14px;
  color: var(--awd-text-3);
  cursor: pointer;

  &:hover {
    color: var(--awd-text);
  }
}

/* 窄中栏（分屏 / 左右栏拖宽）：按中栏实际宽度把两栏叠成一栏 */
@container welcome-pane (max-width: 760px) {
  .welcome-columns {
    flex-direction: column;
    gap: 8px;
  }

  .welcome-col-side {
    flex: 1 1 auto;
  }

  .welcome-inner {
    padding: 32px 28px 24px;
  }
}
</style>
