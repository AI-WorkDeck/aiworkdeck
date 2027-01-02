<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<template>
  <view class="page-project-overview" :class="{ 'quick-look-open': !!quickLookFile, 'compact-mode': isCompactLayout, 'flyout-open': projectSwitcherOpen || themeMenuOpen, 'is-resizing': resizing && resizing.active, 'rail-edit-mode': railEditMode, 'no-project': !hasProject, 'chat-mode': isChatMode, 'firm-mode': isFirmMode, 'firm-assistant': firmAssistantShown, 'firm-split': firmPanesShown, 'firm-files-only': firmFilesShown && !chatHasCanvasTabs, 'firm-side-open': isFirmMode && !chatSidebarCollapsed, 'chat-canvas-open': chatCanvasVisible, 'scratch-workspace': isScratchWorkspace }">
    <!-- 顶部固定项目信息 -->
    <view class="project-header">
      <view class="header-left">
        <!-- Windows 自绘菜单栏：那边没有系统全局菜单栏，无边框后原生菜单也一并
             消失，只能自绘（spec §6.4）。读的是与 mac 完全同一份命令表数据。
             mac 上组件内部 visible=false，不渲染。 -->
        <AppMenuBar :refresh-key="menuBarRefreshKey" />
        <view v-if="isFirmMode" class="top-bar-btn firm-side-btn" role="button" tabindex="0" :aria-expanded="chatSidebarCollapsed ? 'false' : 'true'"
          :title="$t(chatSidebarCollapsed ? 'workbench.chatMode.expandSidebar' : 'workbench.chatMode.collapseSidebar')" :aria-label="$t(chatSidebarCollapsed ? 'workbench.chatMode.expandSidebar' : 'workbench.chatMode.collapseSidebar')"
          @tap="toggleFirmSidebar" @keydown.enter.prevent="toggleFirmSidebar" @keydown.space.prevent="toggleFirmSidebar">
          <svg class="tool-icon-svg" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg"><path v-for="(d, gi) in GLYPHS.panelLeft" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" /></svg>
        </view>
        <view v-if="isFirmMode" class="top-bar-btn firm-trail-btn" :class="{ 'is-disabled': !firmTrailState.back }" role="button" :tabindex="firmTrailState.back ? 0 : -1" :aria-disabled="firmTrailState.back ? null : 'true'"
          :title="$t('workbench.firm.goBack')" :aria-label="$t('workbench.firm.goBack')" @tap="stepFirmTrail(-1)" @keydown.enter.prevent="stepFirmTrail(-1)" @keydown.space.prevent="stepFirmTrail(-1)">
          <svg class="tool-icon-svg" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg"><path v-for="(d, gi) in GLYPHS.arrowLeft" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" /></svg>
        </view>
        <view v-if="isFirmMode" class="top-bar-btn firm-trail-btn is-forward" :class="{ 'is-disabled': !firmTrailState.forward }" role="button" :tabindex="firmTrailState.forward ? 0 : -1" :aria-disabled="firmTrailState.forward ? null : 'true'"
          :title="$t('workbench.firm.goForward')" :aria-label="$t('workbench.firm.goForward')" @tap="stepFirmTrail(1)" @keydown.enter.prevent="stepFirmTrail(1)" @keydown.space.prevent="stepFirmTrail(1)">
          <svg class="tool-icon-svg" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg"><path v-for="(d, gi) in GLYPHS.arrowLeft" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" /></svg>
        </view>

        <view class="project-info" :class="{ 'no-project-info': !hasNamedProject, 'is-solo-header': soloLocalProject && !collabLinked }">
          <!-- Logo moved to center -->
          <view class="project-title-row">
            <view v-if="hasNamedProject && isRenamingProject" class="rename-container">
              <input
                class="rename-input"
                v-model="renameProjectName"
                :focus="renameProjectFocused"
                :disabled="renameProjectSaving"
                :ignore-composition-event="false"
                :confirm-hold="true"
                :aria-label="$t('workbench.renameProject')"
                :title="$t('workbench.renameProjectHint')"
                @input="updateRenameProjectDraft"
                @confirm="confirmRenameProject"
                @keydown="handleRenameProjectKeydown"
                @compositionstart="renameProjectComposing = true"
                @compositionend="renameProjectComposing = false"
                @blur="cancelRenameProject"
              />
            </view>
            <button v-else-if="hasNamedProject && canRenameProject" type="button" class="project-name project-name-edit" role="button" tabindex="0"
              :title="$t('workbench.renameProjectHint')" :aria-label="$t('workbench.renameProject')"
              @click.stop="startRenameProject" @keydown="handleProjectTitleActivation($event, 'rename')"
              @keyup="handleProjectTitleActivation($event, 'rename')">{{ project.name || $t('workbench.unnamedProject') }}</button>
            <text v-else class="project-name">{{ hasNamedProject ? (project.name || $t('workbench.unnamedProject')) : (isLooseWorkspace ? $t('workbench.looseFiles') : $t('projects.allProjects')) }}</text>
            <button type="button" class="project-switcher" role="button" tabindex="0" :title="$t('workbench.switchRecentProject')"
              :aria-label="$t('workbench.switchRecentProject')" :aria-expanded="projectSwitcherOpen"
              @click.stop="toggleProjectSwitcher" @keydown="handleProjectTitleActivation($event, 'switch')"
              @keyup="handleProjectTitleActivation($event, 'switch')">
              <svg class="switcher-arrow" :class="{ 'is-open': projectSwitcherOpen }" width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><polyline points="6 9 12 15 18 9" /></svg>
            </button>
            <view v-if="projectSwitcherOpen" class="switcher-mask" @tap.stop="projectSwitcherOpen = false"></view>
            <view v-if="projectSwitcherOpen" class="switcher-menu awd-float" v-glass-through @tap.stop @keydown="onSwitcherMenuKeydown">
              <input v-model="projectSwitcherQuery" class="switcher-search" :placeholder="$t('projects.searchPlaceholder')" :aria-label="$t('projects.searchPlaceholder')" />
              <view class="switcher-title"><text>{{ $t('projects.allProjects') }}</text></view>
              <view v-if="!switcherLoading" class="switcher-list awd-hairline-scroll">
                <view
                  v-for="p in filteredSwitcherProjects"
                  :key="p.id"
                  class="switcher-item"
                  @tap="switchToProject(p)"
                >
                  <text class="switcher-item-name">{{ p.name }}</text>
                </view>
              </view>
              <view v-if="switcherLoading" class="switcher-item switcher-empty"><text>{{ $t('welcome.recentLoading') }}</text></view>
              <view v-else-if="switcherLoadFailed" class="switcher-item switcher-error" @tap="loadSwitcherProjects">
                <text>{{ $t('workbench.recentProjectsLoadFailed') }}</text>
              </view>
              <view v-else-if="!filteredSwitcherProjects.length" class="switcher-item switcher-empty">
                <text>{{ $t('projects.noMatch') }}</text>
              </view>
              <view v-if="hasNamedProject" class="switcher-item switcher-home" role="button" tabindex="0" @tap="goProjectHome">
                <text>{{ $t('workbench.projectHome') }}</text>
              </view>
              <view v-if="hasNamedProject" class="switcher-item switcher-welcome" role="button" tabindex="0" @tap="projectSwitcherOpen = false; openWelcomeTab()">
                <text>{{ $t('welcome.openWelcome') }}</text>
              </view>
              <view v-if="hasNamedProject && !isClientView" class="switcher-item switcher-archive" role="button" tabindex="0" @tap="openMatterArchive('export')">
                <text>{{ $t('version.archiveMenuExport') }}</text>
              </view>
              <view v-if="!isClientView" class="switcher-item switcher-archive" role="button" tabindex="0" @tap="openMatterArchive('verify')">
                <text>{{ $t('version.archiveMenuVerify') }}</text>
              </view>
              <view class="switcher-item switcher-all" role="button" tabindex="0" @tap="goAllProjects">
                <text>{{ $t('workbench.allProjects') }}</text>
              </view>
              <!-- 问题 14：切换器里也能关项目，执行与菜单「文件 > 关闭项目」同一条 app:closeProject -->
              <view v-if="hasNamedProject" class="switcher-item switcher-close" role="button" tabindex="0" @tap="closeProjectFromSwitcher">
                <text>{{ $t('workbench.closeProject') }}</text>
              </view>
            </view>
            <view v-if="isScratchWorkspace" class="scratch-promote-btn" :title="$t('workbench.chatMode.promoteAction')" @click="handlePromoteScratchWorkspace">{{ $t('workbench.chatMode.promoteAction') }}</view>
            <view v-if="isScratchWorkspace" class="scratch-promote-btn scratch-copy-btn" :title="$t('workbench.scratchCopyAction')" @click="openScratchTransfer">{{ $t('workbench.scratchCopyAction') }}</view>
            <!-- 协作状态 chip：只在这份案卷真的放进过团队案件库时才渲染。
                 没连案件库的律师（绝大多数）在界面上看不到任何协作元素——
                 「以自己工作为主」的产品定位要求协作 UI 零打扰。 -->
            <!-- 点它开的是中栏「提交历史」标签（dev-board#624）：这句话说的是
                 「案件库那边发生了什么」，律师的下一步是去看发生了什么，不是去按交稿键。
                 交稿/取回/加人仍在协作抽屉里（底部状态条的同一句话还开那个）。 -->
            <view
              v-if="collabLinked"
              class="collab-chip"
              :class="'collab-chip-' + collabTone"
              @tap.stop="openCommitHistoryTab({ focus: collabCloud && collabCloud.remoteAhead ? 'remote' : '' })"
              :title="collabStateText + ' · ' + $t('version.historyTabName')"
              :aria-label="collabStateText + ' · ' + $t('version.historyTabName')"
            >
              <view class="collab-chip-dot"></view>
              <text class="collab-chip-text">{{ collabStateText }}</text>
            </view>
          </view>
          <view v-if="hasNamedProject && !isScratchWorkspace" class="project-meta">
            <!-- C43 follow-up: name first in the DOM, laid out row-reverse + wrap in a one-line box, so when room runs out
                 the 「负责人：」 label wraps onto the hidden line and the name stays (never 「负责人：…」) -->
            <view v-if="!soloLocalProject && !overviewIsClient" class="meta-item meta-lead" :title="leadParts.full">
              <text class="meta-lead-name">{{ leadParts.name }}</text>
              <text class="meta-lead-label">{{ leadParts.label }}</text>
            </view>

            <block v-if="project.listedCompanyName && project.listedCompanyName !== '-'">
                <text class="meta-divider">|</text>
                <text class="meta-item" :title="companyLine">{{ companyLine }}</text>
            </block>

            <block v-if="project.createdAt">
                <text class="meta-divider">|</text>
                <text class="meta-item" :title="$t('workbench.createdAtLabel', { time: formatTime(project.createdAt) })">{{ $t('workbench.createdAtLabel', { time: formatTime(project.createdAt) }) }}</text>
            </block>
          </view>
        </view>
      </view>

      <!-- Center Logo -->
      <view class="header-center">
        <view v-if="!isClientView" class="mode-switch-capsule" role="tablist" :aria-label="$t('workbench.chatMode.modeSwitchLabel')">
          <view class="mode-switch-item" :class="{ active: viewMode === 'chat' }" :title="$t('workbench.chatMode.modeChatTitle')" role="tab" :aria-selected="viewMode === 'chat' ? 'true' : 'false'" @click="switchViewMode('chat')">
            <text class="mode-switch-label" :data-label="$t('workbench.chatMode.modeChat')">{{ $t('workbench.chatMode.modeChat') }}</text>
          </view>
          <view class="mode-switch-item" :class="{ active: viewMode === 'ide' }" :title="$t('workbench.chatMode.modeIdeTitle')" role="tab" :aria-selected="viewMode === 'ide' ? 'true' : 'false'" @click="switchViewMode('ide')">
            <text class="mode-switch-label" :data-label="$t('workbench.chatMode.modeIde')">{{ $t('workbench.chatMode.modeIde') }}</text>
          </view>
          <view class="mode-switch-item is-firm" :class="{ active: viewMode === 'firm' }" :title="`${$t('workbench.firm.mode')} · ${$t('workbench.firm.modeTitle')}`" role="tab" :aria-selected="viewMode === 'firm' ? 'true' : 'false'" @click="switchViewMode('firm')">
            <text class="mode-switch-label" :data-label="$t('workbench.firm.mode')">{{ $t('workbench.firm.mode') }}</text>
          </view>
        </view>
        <view v-if="firmNudge" class="firm-nudge awd-float" role="status">
          <text class="firm-nudge-text">{{ $t('workbench.firm.nudge', { name: $t('workbench.firm.mode') }) }}</text>
          <button type="button" class="firm-nudge-try" @click="tryFirmLayout">{{ $t('workbench.firm.nudgeTry') }}</button>
          <button type="button" class="firm-nudge-close" :title="$t('common.close')" :aria-label="$t('common.close')" @click="firmNudge = false">×</button>
        </view>
      </view>

      <view class="header-right">
        <DesktopUpdateIndicator />
        <!-- 授权标识 chip（试用版 / 宽限预警）与余额不足 chip 已并进右上角账户入口的下拉
             （dev-board#1047 起不再单独占顶栏，spec 2026-09-29 §5.3；入口位置见 dev-board#1062）。 -->
        <!-- 顶部工具区（IDE 风格）：整理 / 分屏 / 浏览器 / 摘录 / AI / 工具 -->
        <view class="header-tools" v-if="!isClientView">
          <LanguagePicker ref="headerLangPicker" compact align="end" class="header-lang-picker" @close="onHeaderLangClose" />
          <!-- 外观主题（dev-board#223）：浅色/深色/跟随系统三选一。
               图标显示的是**当前生效**的外观（跟随系统时也显示解析后的那个）。 -->
          <!-- 键盘/辅助技术可达（v0.49.0 BUG-53）：角色 + tabindex + 上下/Enter/Esc，见 themeSwitch.js -->
          <view class="top-bar-btn theme-btn" :class="{ active: themeMenuOpen }" role="button" tabindex="0" aria-haspopup="menu" :aria-expanded="themeMenuOpen ? 'true' : 'false'" :aria-label="$t('workbench.appearance')" @tap.stop="themeMenuOpen = !themeMenuOpen" @keydown="onThemeTriggerKey" :title="$t('workbench.appearance')">
            <svg class="tool-icon-svg" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
              <path v-for="(d, gi) in (resolvedTheme === 'dark' ? GLYPHS.moon : GLYPHS.sun)" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
            </svg>
            <view v-if="themeMenuOpen" class="theme-menu awd-float" role="menu" :aria-label="$t('workbench.appearance')" @tap.stop>
              <view
                v-for="(opt, i) in themeOptions"
                :key="opt.value"
                class="theme-menu-item"
                :class="{ on: themeMode === opt.value }"
                role="menuitemradio"
                tabindex="-1"
                :aria-checked="themeMode === opt.value ? 'true' : 'false'"
                @tap="pickTheme(opt.value)"
                @keydown.stop="onThemeItemKey($event, i)"
              >
                <text class="theme-menu-text">{{ opt.label }}</text>
              </view>
              <template v-if="glassOptions.length">
                <view class="theme-menu-divider"></view>
                <text class="theme-menu-sec-title">{{ $t('workbench.glass') }}</text>
                <view
                  v-for="(opt, i) in glassOptions"
                  :key="'glass-' + opt.value"
                  class="theme-menu-item"
                  :class="{ on: glassMode === opt.value }"
                  role="menuitemradio"
                  tabindex="-1"
                  :aria-checked="glassMode === opt.value ? 'true' : 'false'"
                  @tap="pickGlass(opt.value)"
                  @keydown.stop="onThemeItemKey($event, themeOptions.length + i)"
                >
                  <text class="theme-menu-text">{{ opt.label }}</text>
                </view>
                <text v-if="glassBlocked && glassMode !== 'off'" class="theme-menu-note">{{ $t('workbench.glassBlocked') }}</text>
              </template>
              <template v-if="skinOptions && skinOptions.length > 1">
                <view class="theme-menu-divider"></view>
                <text class="theme-menu-sec-title">{{ $t('workbench.skinSectionTitle') }}</text>
                <view
                  v-for="skin in skinOptions"
                  :key="skin.ref || 'default'"
                  class="theme-menu-item theme-skin-item"
                  :class="{ on: (activeSkinRef || '') === (skin.ref || '') }"
                  role="menuitemradio"
                  tabindex="-1"
                  :aria-checked="(activeSkinRef || '') === (skin.ref || '') ? 'true' : 'false'"
                  @tap="pickSkin(skin.ref)"
                >
                  <text class="theme-menu-text">{{ skin.name }}</text>
                  <view v-if="skin.previewSwatches && skin.previewSwatches.length" class="theme-skin-swatches">
                    <view
                      v-for="(sw, si) in skin.previewSwatches.slice(0, 4)"
                      :key="si"
                      class="theme-skin-dot"
                      :style="{ background: sw }"
                    ></view>
                  </view>
                </view>
              </template>
            </view>
          </view>
          <view v-if="themeMenuOpen" class="theme-menu-mask" @tap="themeMenuOpen = false"></view>
          <!-- 1. Left Sidebar -->
          <view
            class="top-bar-btn side-panel-btn"
            :class="{ active: !sidebarCollapsed }"
            @tap="toggleSidebar"
            :title="topBarTip(sidebarCollapsed ? $t('workbench.expandSidebar') : $t('workbench.collapseSidebar'), 'view.sidebar')" :aria-label="topBarTip(sidebarCollapsed ? $t('workbench.expandSidebar') : $t('workbench.collapseSidebar'), 'view.sidebar')" role="button"
          >
            <svg class="tool-icon-svg" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
              <path v-for="(d, gi) in GLYPHS.panelLeft" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
            </svg>
          </view>

          <!-- 2. Bottom Sidebar (Tools Panel)
               三个工具面板都被搬到左/右之后底栏没东西可显示，开关一并收起（dev-board#180） -->
          <view
            v-if="bottomToolsList.length"
            class="top-bar-btn bottom-panel-btn"
            :class="{ active: showToolsPanel }"
            @tap="toggleToolsPanel"
            :title="topBarTip($t('workbench.toolsPanel'), 'view.toolsPanel')" :aria-label="topBarTip($t('workbench.toolsPanel'), 'view.toolsPanel')" role="button"
          >
            <svg class="tool-icon-svg" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
              <path v-for="(d, gi) in GLYPHS.panelBottom" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
            </svg>
          </view>

          <!-- 3. Right Sidebar (AI Panel)：无项目态右栏 AI 不渲染（会话按项目隔离） -->
          <view
            v-if="hasProject"
            class="top-bar-btn side-panel-btn"
            :class="{ active: showAiPanel }"
            @tap="toggleAiPanel"
            :title="topBarTip($t('workbench.aiAssistant'), 'view.aiPanel')" :aria-label="topBarTip($t('workbench.aiAssistant'), 'view.aiPanel')" role="button"
          >
            <svg class="tool-icon-svg" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
              <path v-for="(d, gi) in GLYPHS.panelRight" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
            </svg>
          </view>

          <!-- 3b. 对话模式的画布开关：收起画布后从这里展开（patrol 1203-0150：收起后没有回来的路） -->
          <view
            v-if="isChatMode && chatHasCanvasTabs"
            class="top-bar-btn side-panel-btn chat-canvas-toggle"
            :class="{ active: chatCanvasVisible }"
            @tap="toggleChatCanvas"
            :title="chatCanvasVisible ? $t('workbench.chatMode.closeCanvas') : $t('workbench.chatMode.showCanvas')" :aria-label="chatCanvasVisible ? $t('workbench.chatMode.closeCanvas') : $t('workbench.chatMode.showCanvas')" role="button"
          >
            <svg class="tool-icon-svg" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
              <path v-for="(d, gi) in GLYPHS.docText" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
            </svg>
          </view>

          <!-- 4. Split View -->
          <view
            class="top-bar-btn split-btn"
            :class="{ active: splitMode }"
            @tap="toggleSplitMode"
            :title="topBarTip(splitMode ? $t('workbench.closeSplit') : $t('workbench.openSplit'), 'view.split')" :aria-label="topBarTip(splitMode ? $t('workbench.closeSplit') : $t('workbench.openSplit'), 'view.split')" role="button"
          >
            <svg class="tool-icon-svg" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
              <path v-for="(d, gi) in GLYPHS.splitCols" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
            </svg>
          </view>

          <!-- D16：版面开关（左/底/右栏、分屏）与工具（截图、网页、录制）分两组 -->
          <view class="top-bar-divider" aria-hidden="true"></view>

          <!-- 右段放不下的按钮按序收进「⋯」（headerFold.js 实测宽度；先是语言名，再是这一组三个） -->
          <view class="header-tools-optional">
          <!-- 5. Screenshot (OCR)：摘录落在项目收藏里，无项目态不给 -->
          <view
            v-if="hasProject"
            class="top-bar-btn"
            @tap="startOcrCapture"
            :title="topBarTip($t('workbench.ocrCapture'), 'tools.ocrCapture')" :aria-label="topBarTip($t('workbench.ocrCapture'), 'tools.ocrCapture')" role="button"
          >
            <svg class="tool-icon-svg" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
              <path v-for="(d, gi) in GLYPHS.camera" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
            </svg>
          </view>

          <!-- 6. Browser (New Web)：这是「新建标签」动作，不是开关，
               不挂 :class="{active}"，靠 tooltip 明确语义，避免与旁边的分屏/录制开关混同 -->
          <view
            class="top-bar-btn"
            @tap="openBrowserTab()"
            :title="topBarTip($t('workbench.browserNewTabHint'), 'tools.newBrowserTab')" :aria-label="topBarTip($t('workbench.browserNewTabHint'), 'tools.newBrowserTab')" role="button"
          >
            <svg class="tool-icon-svg" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
              <path v-for="(d, gi) in GLYPHS.browserWindow" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
            </svg>
          </view>

          <!-- Activity Record Toggle：工作记录按项目记，无项目态不给 -->
          <view
            v-if="hasNamedProject"
            class="top-bar-btn"
            :class="{ active: isRecording, recording: isRecording }"
            @tap="toggleRecording"
            :title="topBarTip(recordingToggleLabel, 'tools.activityRecord')" :aria-label="topBarTip(recordingToggleLabel, 'tools.activityRecord')" role="button"
            :aria-pressed="isRecording ? 'true' : 'false'"
          >
            <svg class="tool-icon-svg" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
              <path v-for="(d, gi) in GLYPHS.record" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
            </svg>
          </view>
          </view>
          <view class="top-bar-btn header-more-btn" :class="{ active: headerMoreOpen }" role="button" tabindex="0" aria-haspopup="menu" :aria-expanded="headerMoreOpen ? 'true' : 'false'" :aria-label="$t('workbench.moreTools')" :title="$t('workbench.moreTools')" @tap.stop="headerMoreOpen = !headerMoreOpen" @keydown="onHeaderMoreKey">
            <text class="header-more-dots" aria-hidden="true">⋯</text>
            <view v-if="headerMoreOpen" class="theme-menu header-more-menu" role="menu" :aria-label="$t('workbench.moreTools')" @tap.stop>
              <view v-for="item in headerMoreItems" :key="item.key" class="theme-menu-item" :class="{ on: item.on }" :data-item="item.key" role="menuitem" tabindex="-1" @tap="runHeaderMoreItem(item)">
                <text class="theme-menu-text">{{ item.label }}</text>
              </view>
            </view>
          </view>
          <view v-if="headerMoreOpen" class="theme-menu-mask" @tap="headerMoreOpen = false"></view>
        </view>
        <view v-else>
            <!-- Client View Only Tools -->
            <view class="header-tools">
               <LanguagePicker compact align="end" class="header-lang-picker" />
               <view class="icon-btn" @tap="handleLogout" :title="$t('workbench.logout')">
                   <text class="tool-icon">×</text>
               </view>
            </view>
        </view>

        <!-- 账户入口（「活动记录」右侧）：未登录是「登录」按钮（就地弹登录层），已登录是头像 +
             下拉（账户抬头 / 宽限·试用·余额提示 / 我的日程 / 设置 / 退出登录）。
             dev-board#1047 曾把它挪到 rail 底部，dev-board#1062 维护者要求改回右上角。
             有无项目两态都渲染，也不按 isClientView 收。 -->
        <AccountEntry
          v-if="!isFirmMode"
          :logged-in="accountSignedIn"
          :pending="accountEntryPending"
          :display-name="userDisplayName || (currentUser && currentUser.displayName) || ''"
          :avatar-url="(currentUser && currentUser.avatarUrl) || ''"
          :wallet-visible="walletChipVisible"
          :wallet-low="walletLow"
          :notice-text="accountNoticeText"
          :client-view="isClientView"
          :message-unread="messageCenterUnread"
          :message-partial="messageCenterBadgePartial"
          @login="onAccountLogin"
          @account="onAvatarMenuAccount"
          @grace-info="showTrialInfo = true"
          @messages="openMessageCenterTab({ startWhereNeeded: true })"
          @schedule="onAvatarMenuSchedule"
          @settings="onAvatarMenuSettings"
          @sign-out="onAvatarMenuSignOut"
        />
        <view v-if="isFirmMode" class="top-bar-btn firm-files-toggle" :class="{ 'is-off': !hasProject || firmAssistantShown, active: chatCanvasVisible }" role="button" :tabindex="!hasProject || firmAssistantShown ? -1 : 0"
          :aria-expanded="chatCanvasVisible ? 'true' : 'false'" :title="$t(chatCanvasVisible ? 'workbench.firm.hideFiles' : 'workbench.firm.showFiles') + ' ' + firmFilesKey" :aria-label="$t(chatCanvasVisible ? 'workbench.firm.hideFiles' : 'workbench.firm.showFiles')"
          @tap="toggleChatCanvas" @keydown.enter.prevent="toggleChatCanvas" @keydown.space.prevent="toggleChatCanvas">
          <svg class="tool-icon-svg" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg"><path v-for="(d, gi) in GLYPHS.panelRight" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" /></svg>
        </view>
      </view>
    </view>

    <view v-if="restartPendingTasks.length" class="restart-recovery" role="status" aria-live="polite">
      <text>{{ restartRestoring ? $t('workbench.restartRestoring') : (restartRecoveryFailed ? $t('workbench.restartRestoreFailed') : $t('workbench.restartPending', { count: restartPendingTasks.length })) }}</text>
      <button v-if="restartRestoring" class="restart-recovery-action" @click="cancelRestartRecovery">{{ $t('workbench.restartCancel') }}</button>
      <button v-for="task in restartPendingTasks" :key="task.conversationId" class="restart-recovery-action"
        :disabled="restartRestoring" @click="recoverRestartTask(task)">
        {{ restartTaskLabel(task) }}
      </button>
    </view>
    <!-- dev-board#2055 S2a: a shell-first launch still waiting after 15 s — calm notice; the 90 s deadline and the failure page are unchanged -->
    <view v-if="shellSlowStart" class="restart-recovery shell-slow-start" role="status" aria-live="polite">
      <text>{{ $t('workbench.shellStart.slow') }}</text>
      <button class="restart-recovery-action" :aria-expanded="shellSlowDetails ? 'true' : 'false'" @click="shellSlowDetails = !shellSlowDetails">{{ $t(shellSlowDetails ? 'workbench.shellStart.hideDetails' : 'workbench.shellStart.details') }}</button>
      <text v-if="shellSlowDetails" class="shell-slow-start-detail">{{ $t('workbench.shellStart.detailsBody') }}</text>
    </view>
    <!-- dev-board#1940: quickstart 编辑器获取/校验/构建失败时降级为只读预览，绝不加载未校验引擎 -->
    <view v-if="quickstartEditorDegraded" class="restart-recovery quickstart-editor-degraded" role="status" aria-live="polite" data-testid="quickstart-editor-degraded">
      <text class="quickstart-degraded-title">{{ $t('workbench.quickstart.editorDegradedTitle') }}</text>
      <text>{{ $t('workbench.quickstart.editorDegradedBody') }}</text>
    </view>
    <!-- dev-board#1940: 演示项目内预置的修订建议、依据链接与分叉草稿均为示例，明确标注以免误认现场由 AI 生成 -->
    <view v-if="quickstartSampleProject" class="restart-recovery quickstart-sample-notice" role="note" data-testid="quickstart-sample-notice">
      <text class="quickstart-sample-badge">{{ $t('workbench.quickstart.sampleBadge') }}</text>
      <text>{{ $t('workbench.quickstart.sampleNotice') }}</text>
    </view>
    <!-- 主体布局 -->
    <view class="main-layout" :class="{ 'is-compact': isCompactLayout }">
      <!-- Cursor 风格：最左常驻栏（Activity Bar） -->
      <view class="left-rail" @contextmenu="openRailMenu($event)">
        <!-- 整理图标入口：右键 rail 空白处或任一图标 →「整理图标」；整理中这里出「完成」退出 -->
        <text v-if="railEditMode" class="rail-edit-done" role="button" tabindex="0" @tap="toggleRailEditMode" @keydown.enter.prevent="toggleRailEditMode">{{ $t('workbench.railEditDoneBtn') }}</text>
        <view class="rail-tools awd-hairline-scroll" tabindex="0">
        <!-- rail 的顺序就是 config/leftSidebarPlugins.js 里数组的顺序（项目概览 →
             资源管理器 → 插件中心 → 语音 → 脱敏 → 门控项）。
             2026-08-19 起「项目概览」和「插件中心」也在这个数组里：它们走的都是
             普通的 toggleLeftPane 语义，单独硬编码成 rail 按钮只会让顺序有两个出处。 -->
        <view
          v-for="p in railShownPlugins"
          :key="p.key"
          class="rail-btn"
          :class="{ active: railActive === p.key || (p.key === 'staging' && stagingPinned), 'is-pending': p.pending, 'is-movable': isMovablePanel(p.key), 'is-sortable': !isClientView, 'rail-dragging': draggingRailKey === p.key }"
          :title="(p.labelKey && $t(p.labelKey)) || p.label"
          :aria-busy="p.pending ? 'true' : null"
          :draggable="!isClientView && !p.pending"
          @tap="onRailBtnTap(p.key)"
          @dragstart="onRailDragStart(p.key, $event)"
          @dragover="onRailDragOver(p.key, $event)"
          @dragend="onRailDragEnd"
          @contextmenu="openDockMenu(p.key, $event, true)"
        >
          <view v-if="p.avatarUrl" class="rail-icon-wrapper rail-avatar-wrapper">
            <image :src="p.avatarUrl" class="rail-plugin-avatar" mode="aspectFill" @error="p.avatarUrl = null" />
          </view>
          <view v-else-if="p.svgPaths" class="rail-icon-wrapper">
            <svg class="rail-icon-svg" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
              <path
                v-for="(path, idx) in p.svgPaths"
                :key="idx"
                :d="typeof path === 'string' ? path : path.d"
                stroke="currentColor"
                stroke-width="2"
                stroke-linecap="round"
                stroke-linejoin="round"
                class="rail-icon-path"
              />
            </svg>
          </view>
          <image
            v-else-if="p.activeIcon && p.icon"
            :src="((leftPaneKey === p.key && !sidebarCollapsed) || (p.key === 'staging' && stagingPinned)) ? p.activeIcon : p.icon"
            class="rail-icon-img"
            mode="aspectFit"
          />
          <!-- 动态插件（registry icon 是 emoji、不当图片渲染）用统一的拼图 SVG 兜底，
               不再指向不存在的 /static/plugin_default.png（会 404 成破图）。 -->
          <view v-else-if="p.isDynamic" class="rail-icon-wrapper">
            <svg class="rail-icon-svg" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
              <path d="M14 4a2 2 0 1 1 4 0v2h1a2 2 0 0 1 2 2v3h-2a2 2 0 1 0 0 4h2v3a2 2 0 0 1-2 2h-3v-2a2 2 0 1 0-4 0v2H9a2 2 0 0 1-2-2v-3H5a2 2 0 1 1 0-4h2V8a2 2 0 0 1 2-2h1V4Z"
                stroke="currentColor" stroke-width="1.7" stroke-linejoin="round" class="rail-icon-path" />
            </svg>
          </view>
          <text v-else class="rail-icon">{{ p.icon }}</text>
          <text class="rail-label">{{ railLabelOf(p) }}</text>
          <text v-if="p.key === 'market' && pluginUpdateState.count > 0" class="rail-badge" :aria-label="$t('market.updateAvailableCount', { count: pluginUpdateState.count })" :title="$t('market.updateAvailableCount', { count: pluginUpdateState.count })">{{ pluginUpdateState.count > 99 ? '99+' : pluginUpdateState.count }}</text>
          <text v-if="p.key === HOST_REVIEWS_KEY && reviewCount > 0" class="rail-badge" :aria-label="$t('workbench.reviewsNeedYou', { count: reviewCount })">{{ reviewCount }}</text>
          <text v-else-if="p.isDynamic && reviewBadgeOf(p.pluginId) > 0" class="rail-badge" :aria-label="$t('workbench.reviewsNeedYou', { count: reviewBadgeOf(p.pluginId) })">{{ reviewBadgeOf(p.pluginId) }}</text>
          <text v-if="p.key === 'assistants' && assistantState.pendingTotal > 0" class="rail-badge" :aria-label="$t('assistants.pendingBadge', { count: assistantState.pendingTotal }, assistantState.pendingTotal)">{{ assistantState.pendingTotal > 99 ? '99+' : assistantState.pendingTotal }}</text>
          <text v-if="p.key === 'dd-client' && ddClientUnread > 0" class="rail-badge" :aria-label="$t('ddWorkflow.unreadNotifications', { count: ddClientUnread })">{{ ddClientUnread > 99 ? '99+' : ddClientUnread }}</text>
          <text v-if="p.key === 'dd-files' && ddLawyerNotifications.length > 0" class="rail-badge" :aria-label="$t('ddWorkflow.unreadNotifications', { count: ddLawyerNotifications.length })">{{ ddLawyerNotifications.length > 99 ? '99+' : ddLawyerNotifications.length }}</text>
          <!-- 日程徽标（dev-board#899）：当前项目 逾期 + 今天 的未完成事项数，0 不显；有逾期时转朱砂红 -->
          <text
            v-if="p.key === 'plugin-calendar' && railScheduleCount > 0"
            class="rail-badge"
            :class="{ 'is-overdue': railScheduleSummary.overdue > 0 }"
            :aria-label="$t('calendar.railScheduleTitle', railScheduleSummary)"
          >{{ railScheduleCount > 99 ? '99+' : railScheduleCount }}</text>
        </view>
        <!-- Q28 / X-S10：放不下的插件图标收进「更多」，不半截、不出滚动条（整理模式下照旧全列出来） -->
        <view
          v-if="railOverflowPlugins.length"
          class="rail-btn rail-more-btn"
          :class="{ active: railMoreOpen || railOverflowPlugins.some(p => leftPaneKey === p.key && !sidebarCollapsed) }"
          role="button" tabindex="0" aria-haspopup="menu" :aria-expanded="railMoreOpen ? 'true' : 'false'"
          :title="$t('workbench.railMore')"
          @tap.stop="railMoreOpen = !railMoreOpen"
        >
          <view class="rail-icon-wrapper"><text class="rail-more-dots" aria-hidden="true">⋯</text></view>
          <text class="rail-label">{{ $t('workbench.railMore') }}</text>
        </view>

        <!-- 整理模式入口：rail 右键菜单「整理图标」（原顶栏按钮已撤，见 openRailMenu） -->

        </view>

        <view v-if="railMoreOpen && railOverflowPlugins.length" class="theme-menu rail-more-menu" role="menu" :aria-label="$t('workbench.railMore')" @tap.stop>
          <view v-for="p in railOverflowPlugins" :key="'more-' + p.key" class="theme-menu-item" :class="{ on: leftPaneKey === p.key && !sidebarCollapsed }" role="menuitem" tabindex="-1" @tap="railMoreOpen = false; onRailBtnTap(p.key)">
            <text class="theme-menu-text">{{ railLabelOf(p) }}</text>
          </view>
        </view>
        <view v-if="railMoreOpen" class="theme-menu-mask" @tap="railMoreOpen = false"></view>
        <!-- 项目操作常驻底部，不随上方工具列表滚动。成员浮层须能向右展开。 -->
        <view class="rail-footer">

        <!-- Staging Area (Moved to bottom)：暂存区挂在项目下（.stagezone），无项目态不给 -->
        <view
          v-if="hasNamedProject"
          class="rail-btn"
          :class="{ active: (leftPaneKey === 'staging' && !sidebarCollapsed) || stagingPinned }"
          :title="$t('workbench.stagingArea')"
          @tap="toggleLeftPane('staging')"
        >
          <view class="rail-icon-wrapper">
            <svg class="rail-icon-svg" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
              <path v-for="(d, gi) in GLYPHS.inbox" :key="gi" :d="d" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" class="rail-icon-path" />
            </svg>
          </view>
          <text class="rail-label">{{ $t('workbench.railLabelStaging') }}</text>
        </view>

        <!-- 插件中心与系统设置都不在 rail 底部了（2026-08-19）：前者升成 rail 数组
             里的一项（排在搜索之后），后者收进顶栏右上角的头像下拉。
             rail 底部现在是「暂存区」「版本记录」「成员堆叠（协作）」三件跟当前
             案卷有关的东西——版本记录挪到这里（原先在 rail 数组里，见
             config/leftSidebarPlugins.js 的 VERSION_PLUGIN），视觉上放在项目成员
             与暂存区之间。 -->

        <!-- Version History：无项目态不给 -->
        <view
          v-if="hasNamedProject && !isClientView"
          class="rail-btn version-entry"
          :class="{ active: leftPaneKey === 'version' && !sidebarCollapsed }"
          :title="versionEntry.title"
          :aria-label="versionEntry.title"
          role="button"
          tabindex="0"
          @tap="openProjectVersionPanel"
          @keydown.enter.prevent="openProjectVersionPanel"
          @keydown.space.prevent="openProjectVersionPanel"
        >
          <view class="rail-icon-wrapper">
            <svg class="rail-icon-svg" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
              <path v-for="(path, idx) in VERSION_PLUGIN.svgPaths" :key="idx" :d="path.d" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" class="rail-icon-path" />
            </svg>
          </view>
          <text class="rail-label">{{ $t('workbench.railLabelVersion') }}</text>
          <text v-if="versionEntry.badge" class="rail-badge" :class="{ 'is-overdue': versionEntry.attention }" aria-hidden="true">{{ versionEntry.badge }}</text>
        </view>

        <!-- Project Members Stack (dev-board#2552: hide solo local 1-member avatar to avoid duplicating top-right AccountEntry) -->
        <view class="rail-members-container" v-if="hasNamedProject && !soloLocalProject && projectMembers && projectMembers.length > 0">
           <view class="members-stack-icon">
              <!-- Stacked avatars -->
              <view class="stack-preview">
                   <view
                      v-for="(member, index) in projectMembers.slice(0, 3)"
                      :key="member.id"
                      class="stack-avatar-mini"
                      :style="{
                        zIndex: 3 - index,
                        top: ((index - (Math.min(projectMembers.length, 3) - 1) / 2) * -2) + 'px',
                        left: ((index - (Math.min(projectMembers.length, 3) - 1) / 2) * 8) + 'px'
                      }"
                   >
                      <image v-if="member.avatarUrl" :src="member.avatarUrl" class="avatar-img" />
                      <view v-else class="avatar-placeholder"><AvatarInitial :name="member.displayName" /></view>
                   </view>
              </view>

              <!-- Expanded Panel (Hover) -->
              <view class="members-expand-panel-left awd-float">
                  <scroll-view scroll-y class="expand-list">
                      <view v-for="group in groupedMembers" :key="group.label" class="member-group">
                          <view class="group-label">{{ group.label }}</view>
                          <view class="members-grid">
                              <view v-for="member in group.list" :key="member.id" class="member-grid-item" :title="member.displayName">
                                   <!-- Avatar -->
                                   <view class="member-avatar-wrapper">
                                     <image v-if="member.avatarUrl" :src="member.avatarUrl" class="member-avatar-grid" />
                                     <view v-else class="member-avatar-placeholder-grid" :class="{ 'is-client': member.role === 'CLIENT' }">
                                       <text v-if="member.role === 'CLIENT'">{{ $t('workbench.clientInitial') }}</text>
                                       <AvatarInitial v-else :name="member.displayName" />
                                     </view>
                                   </view>
                              </view>

                              <!-- Add Member Button (Only in 'Client' group or at the end if you want) -->
                              <!-- User requested: "成员头像最右侧... 应该有一个空圆圈，里边显示加号" -->
                              <!-- We'll put it at the end of the last group OR as a separate item if we want -->
                              <!-- Let's put it in the last available spot of the last group to allow flow, or just append it to the grid of the last group -->
                          </view>
                      </view>

                      <!-- Add Member Trigger (Appended to the list visually) -->
                      <view class="add-member-row" style="padding: 0 12px 12px;">
                          <view class="add-member-btn" @tap.stop="showInviteModal = true" :title="$t('workbench.addMember')">
                              <text class="add-icon">＋</text>
                          </view>
                      </view>
                  </scroll-view>
              </view>
           </view>
        </view>

        <!-- 用户头像已搬到顶栏右上角（「设置」的下拉入口）。 -->

        <!-- 反馈入口（dev-board#755）：原来是右下角那颗可拖动的浮钮，维护者判词
             「整个界面浮球太多、看起来非常混乱」，收进 rail 底部做固定图标。
             面板本体仍是页面树之外的 body 级单例，这里只发事件叫它（统一出口
             utils/feedbackWidget.js 的 openFeedbackWidget）。
             不按 isClientView 收：客户也会遇到问题、也该报得出来。 -->
        <view
          class="rail-btn"
          :title="$t('feedback.launcherTitle')"
          @tap="openFeedback"
        >
          <view class="rail-icon-wrapper">
            <svg class="rail-icon-svg" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
              <path v-for="(d, gi) in GLYPHS.feedback" :key="gi" :d="d" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" class="rail-icon-path" />
            </svg>
          </view>
          <text class="rail-label">{{ $t('workbench.railLabelFeedback') }}</text>
        </view>
        </view>
      </view>

      <!-- File Picker Dialog (for EasyVoice Import) -->
      <!-- allowFolder 按调用方开关：只有诉讼可视化的「材料范围」需要选文件夹
           （画一批材料本来就是按卷宗文件夹给的），EasyVoice 导入和脱敏都只收单文件。 -->
      <FilePickerDialog
        v-model:visible="showFilePicker"
        :project-id="projectId"
        :allow-folder="filePickerAllowFolder"
        @confirm="handleFilePickerConfirm"
        @cancel="handleFilePickerCancel"
      />

      <!-- Invite Modal -->
      <!-- Invite Member Dialog -->
      <InviteMemberDialog
        v-model:visible="showInviteModal"
        :project-id="projectId"
        :cloud="collabCloud"
        :project-name="project.name || ''"
        :inviter-name="userDisplayName || (currentUser && currentUser.displayName) || ''"
        :initial-tab="inviteInitialTab"
        @update:visible="(v) => { if (!v) inviteInitialTab = 'MEMBER' }"
        @success="onInviteMemberSuccess"
      />

      <!-- 协作抽屉：顶栏 chip 与版本面板状态行共用的唯一动作入口 -->
      <CollabDialog
        v-model:visible="collabDialogVisible"
        :project-id="projectId"
        :project-name="project.name || ''"
        :cloud="collabCloud"
        :conflict-pending="adoptConflictPending"
        :working="versionUnsaved"
        :queued="collabRetryQueued"
        :initial-tab="collabInitialTab"
        :inviter-name="userDisplayName || (currentUser && currentUser.displayName) || ''"
        @changed="onCollabChanged"
        @reload-files="onVersionReloadFiles"
        @conflict="onCollabConflict"
        @open-history="onOpenHistoryFromCollab"
        @submit-guide="openSubmitGuide"
        @queued="onSubmitQueuedOffline"
        @collab-help="openCollabHelp"
        @members-changed="loadProjectMembers"
      />

      <!-- 交稿引导（dev-board#645）：三处交稿入口共用这一个实例。三份各自判断必然
           走散，而判错的后果是律师看到一句他读不懂的后端错误。 -->
      <SubmitDraftGuide
        v-model:visible="submitGuideVisible"
        :project-id="projectId"
        :working="versionUnsaved"
        :cloud="collabCloud"
        :mode="submitGuideMode"
        @changed="onCollabChanged"
        @reload-files="onVersionReloadFiles"
        @conflict="onCollabConflict"
        @queued="onSubmitQueuedOffline"
      />

      <!-- 文档比较选择对话框 -->
      <CompareDocDialog
        :visible="showCompareDialog"
        :documents="compareDocuments"
        :busy="compareSaving"
        :stage="compareStage"
        @cancel="onCompareDialogCancel"
        @confirm="onCompareDialogConfirm"
      />

    <!-- Custom Recording Toast -->
    <view class="recording-toast" :class="{ visible: showRecordingToast }">
      <view v-if="isRecording" class="recording-toast-dot"></view>
      <text>{{ recordingToastMessage }}</text>
    </view>

      <!-- 左侧文件树（可收起） -->
      <view class="sidebar-left" ref="sidebarLeft" :class="{ collapsed: sidebarCollapsed, 'as-overlay': sidebarOverlay && !sidebarCollapsed }" :style="{ width: sidebarCollapsed ? '0px' : sidebarShownWidth + 'px' }">
        <!-- 批量菜单遮罩：用于点击空白关闭下拉（不弹中间） -->
        <view v-if="showBatchMenu" class="batch-menu-mask" @tap="closeBatchMenu"></view>
        <!-- 左栏标题的唯一出处。此前各面板还各画各的 header，于是「诉讼可视化」
             「会议录音」这类面板的标题在同一屏里出现两次，而搜索面板靠把自己那份
             注释掉躲过去——四种写法并存。现在一律由这里出，面板自己只画分组头。
             dd-files 曾经是个例外（它有自己的 header 带「＋」），那个按钮已经挪进
             面板内部的分组头里，例外随之取消。 -->
        <view v-if="!sidebarCollapsed" class="sidebar-header">
          <view class="sidebar-title-row">
            <!-- 「全选」只属于资源管理器：批量模式开着切到项目概览等面板时不能留在标题位上（巡检 1202-2230） -->
            <text v-if="!fileBatchMode || leftPaneKey !== 'files'" class="sidebar-title">{{ leftPaneTitle }}</text>
            <view
              v-else
              class="btn-select-all"
              @tap="selectAllFiles"
            >
              <text>{{ $t('workbench.selectAll') }}</text>
            </view>
          </view>

          <view v-if="isExplorerPane" class="sidebar-actions-row">
            <view class="sidebar-actions">
              <view
                v-if="hasNamedProject && explorerSearchPlugin && (!fileBatchMode || leftPaneKey === 'plugin-search')"
                class="icon-btn mini explorer-search-toggle"
                :class="{ active: leftPaneKey === 'plugin-search' }"
                role="button" tabindex="0"
                :aria-pressed="leftPaneKey === 'plugin-search'"
                :title="leftPaneKey === 'plugin-search' ? $t('files.backToFiles') : $t('config.sidebar.search')"
                :aria-label="leftPaneKey === 'plugin-search' ? $t('files.backToFiles') : $t('config.sidebar.search')"
                @click.stop="toggleExplorerSearch"
                @keydown.enter.prevent="toggleExplorerSearch"
                @keydown.space.prevent="toggleExplorerSearch"
              >
                <svg class="mini-icon-svg" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                  <path v-for="(d, gi) in (leftPaneKey === 'plugin-search' ? GLYPHS.arrowLeft : GLYPHS.search)" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
                </svg>
              </view>
              <template v-if="leftPaneKey === 'files'">
              <!-- 1. 新建文件 (普通模式) -->
              <view
                v-if="!fileBatchMode"
                class="icon-btn mini"
                data-create-trigger role="button" tabindex="0" aria-haspopup="menu"
                @click.stop="onFileTreeQuickAction('newFile', $event)"
                @keydown.enter.prevent="onFileTreeQuickAction('newFile', $event)"
                @keydown.space.prevent="onFileTreeQuickAction('newFile', $event)"
                :title="$t('fileTree.newItem')" :aria-label="$t('fileTree.newItem')"
              >
                <svg class="mini-icon-svg" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                  <path v-for="(d, gi) in GLYPHS.filePlus" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
                </svg>
              </view>

              <!-- 2. 新建文件夹 (普通模式) -->
              <view
                v-if="!fileBatchMode"
                class="icon-btn mini"
                @tap="onFileTreeQuickAction('newFolder')"
                :title="$t('workbench.newFolder')"
              >
                <svg class="mini-icon-svg" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                  <path v-for="(d, gi) in GLYPHS.folderPlus" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
                </svg>
              </view>

              <!-- 3. 批量选择开关 (始终显示) -->
              <view
                class="icon-btn mini"
                :class="{ active: fileBatchMode }"
                @tap="toggleFileBatchMode"
                :title="$t('workbench.batchSelect')"
              >
                <svg class="mini-icon-svg" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                  <path v-for="(d, gi) in GLYPHS.checkSquare" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
                </svg>
              </view>

              <!-- 6. 排序 (普通模式) -->
              <view
                v-if="!fileBatchMode"
                class="icon-btn mini"
                @tap="onFileTreeQuickAction('sort')"
                :title="$t('workbench.sort')"
              >
                <svg class="mini-icon-svg" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                  <path v-for="(d, gi) in GLYPHS.sort" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
                </svg>
              </view>

              <!-- 7. 复制 (批量模式) -->
              <view
                v-if="fileBatchMode"
                class="icon-btn mini"
                @tap="onFileTreeQuickAction('copy')"
                :title="$t('workbench.batchCopy')"
                :class="{ disabled: checkedFileCount <= 0 }"
              >
                <svg class="mini-icon-svg" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                  <path v-for="(d, gi) in GLYPHS.copyDoc" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
                </svg>
              </view>

              <!-- 8. 回收站 / 删除 (始终显示，功能不同) -->
              <view
                class="icon-btn mini"
                @tap="onFileTreeQuickAction('recycleBin')"
                :title="fileBatchMode ? $t('workbench.deleteSelected') : $t('workbench.recycleBin')"
              >
                <svg class="mini-icon-svg" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                  <path v-for="(d, gi) in GLYPHS.trash" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
                </svg>
              </view>
              </template>
            </view>
          </view>
        </view>

        <!-- 插件侧视图在下方保活池里渲染（dev-board#2055 S1b）；它显示时这里只隐藏不卸载，FileTree 等照旧常驻 -->
        <view v-if="!sidebarCollapsed" class="sidebar-content" v-show="!sidePluginShown">
          <FileTree
            v-if="hasNamedProject"
            v-show="leftPaneKey === 'files'"
            ref="fileTree"
            enable-tag-view
            built-in-pdf-export
            :project-id="projectId"
            :watch-local-files="canWatchLocalProjectFiles"
            :selection-mode="fileBatchMode"
            :show-footer-actions="false"
            :hidden-file-ids="stagedFileIds"
            @checked-change="onFileTreeCheckedChange"
            @file-select="handleFileTreeSelect"
            @file-open="handleFileTreeOpen"
            @file-export-pdf="handleFileTreePdfExport"
            @file-navigate="handleFileTreeNavigate"
            @quick-look="toggleQuickLook"
            @file-drag-start="onFileLinkDragStart"
            @file-drag-end="onFileLinkDragEnd"
            @compare-documents="onCompareDocumentsRequest"
            @files-changed="loadStagingFiles"
            @file-deleted="handleFileDeleted"
            @file-restored="handleFileRestored"
            :before-soft-delete="flushEditorsBeforeDelete"
            @file-renamed="handleFileRenamed"
            @file-history="onFileHistory"
            @reveal-file="onRevealFile"
            @share-file="onShareFile"
            @save-to-vault="onSaveFileToVault"
            @add-to-ai="onAddFileToAiContext"
            @add-task="onFileTreeAddTask"
            @view-tasks="onFileTreeViewTasks"
            :transcribe-enabled="meetingRecorderEnabled"
            @transcribe-audio="onTranscribeAudio"
            @ocr-files="onExplorerOcr"
            @create-recording="onCreateRecording"
          />
          <!-- 已自动合入的相邻段落，请过目（版本面板上方；点开一次才消失，与版本入口小角标同源） -->
          <MergeNeighborNotices v-if="leftPaneKey === 'version' && hasNamedProject" :project-id="projectId" />
          <view v-if="leftPaneKey === 'dd-client'" class="dd-client-entry" :class="{ 'lawyer-first': hasNamedProject && !isClientView }">
            <!-- patrol 1202-0045：律师自己的案卷里，律师一侧（本案客户 / 客户问答助手）排在前面，「作为客户受邀的项目」排最后 -->
            <component :is="'button'" type="button" class="dd-client-nav dd-client-joined" :class="{ active: workspaceTabState('dd-client') === 'active' }" :aria-current="workspaceTabState('dd-client') === 'active' ? 'page' : undefined" @click.stop="openDdClientTab">
              <text class="dd-client-nav-label">{{ $t('ddWorkflow.client.invitedProjects') }}</text>
              <text class="dd-client-nav-state">{{ $t('panels.workspaceState.' + workspaceTabState('dd-client')) }}</text>
              <text aria-hidden="true">›</text>
            </component>
            <text class="dd-client-nav-hint dd-client-joined">{{ $t('ddWorkflow.clientWorkspaceHint') }}</text>
            <!-- C16：在自己的案卷里，这里还要能看到并管理这份案卷的客户（上面那一项是「我作为客户受邀的项目」） -->
            <!-- C45: with no client yet, 案件参与人 has nowhere to issue a code; open the invite dialog on 客户 instead -->
            <component v-if="hasNamedProject && collabLinked && !isClientView" :is="'button'" type="button" class="dd-client-nav" @click.stop="projectClientCount ? openCollab('people') : openInviteClient()">
              <text class="dd-client-nav-label">{{ $t('ddWorkflow.thisCaseClients', { count: projectClientCount }) }}</text>
              <text aria-hidden="true">›</text>
            </component>
            <!-- dev-board#1896：用知识库为这份案卷的受邀客户搭建 AI 问答助手（未放进案件库也能先搭建和测试） -->
            <component v-if="hasNamedProject && !isClientView && clientAgentAvailable" :is="'button'" type="button" class="dd-client-nav" :class="{ active: workspaceTabState('client-agent') === 'active' }" :aria-current="workspaceTabState('client-agent') === 'active' ? 'page' : undefined" @click.stop="openClientAgentTab">
              <text class="dd-client-nav-label">{{ $t('clientAgent.entry') }}</text>
              <text class="dd-client-nav-state">{{ $t('panels.workspaceState.' + workspaceTabState('client-agent')) }}</text>
              <text aria-hidden="true">›</text>
            </component>
          </view>
          <DdFilesPanel
            ref="ddFilesPanel"
            v-else-if="leftPaneKey === 'dd-files'"
            :project-id="projectId"
            :current-user="currentUser"
            :can-write="canWriteProject"
            :notifications="ddLawyerNotifications"
            @notification-read="readDdLawyerNotification"
            @open-request="handleOpenDdRequest"
          />
          <ShareholderMeetingPanel
            v-else-if="leftPaneKey === 'shareholder-meeting'"
            :project-id="projectId"
            :current-user="currentUser"
            @start-verification="handleShareholderMeetingStart"
          />
          <!-- 项目概览的左栏：案件信息与动态；任务 / 文件 / 对话在中栏的 ProjectNextPane（dev-board#2641） -->
          <ProjectHomePane
            v-else-if="leftPaneKey === 'home'"
            ref="projectHome"
            :project-id="Number(projectId)"
            :shared-member-count="overviewSharedMemberCount"
            :project-name="(project && project.name) || ''"
            :ownership="overviewOwnership"
            :cloud="collabLinked"
            compact
            :can-edit="overviewCanEdit"
            :is-client="overviewIsClient"
            :access-ready="overviewAccessReady && !overviewProvisional"
            :identity-failed="overviewIdentityFailed && !showProjectNext"
            @access-refused="onOverviewAccessRefused"
            @retry="onOverviewRetry"
            @ownership-changed="onOwnershipChanged"
            @open-conversation="openConversationInPanel"
            @view-versions="toggleLeftPane('version')"
          />
          <!-- 语音：语音合成 + 会议录音合并成一个入口，面板内部两个 tab。
               两个组件本身一行没改，这里只做宿主（tab 条 + v-if）。
               两个 tab 各自门控 text-to-speech / meeting-recorder skill 是否启用——
               门控从 rail 位挪到了这里，判据仍是同一份 enabledSkillIds；
               整个 rail 位在两者都停用时才隐藏，见 LEFT_SIDEBAR_PLUGINS 计算属性。
               实际渲染哪个 tab 走 effectiveVoiceTab（voiceTab 记的是用户选择，
               选的那个被停用时兜底落到唯一可用的那个）。 -->

          <VersionPanel
            v-else-if="leftPaneKey === 'version'"
            :project-id="projectId"
            :file-filter="versionFileFilter"
            :collab-refresh-token="collabRefreshToken"
            :cloud-snapshot="collabCloud"
            :document-merge-state="documentMergeState"
            :work-status="versionStatusLoaded ? versionWorkStatus : null"
            :before-commit="prepareVersionCommit"
            @compare-file="onVersionCompareFile"
            @clear-file-filter="versionFileFilter = null"
            @reload-files="onVersionReloadFiles"
            @adopt-conflict="adoptConflictPending = $event"
            @status-changed="onVersionPanelStatusChanged"
            @version-landed="refreshLibreProvenance"
            @open-collab="openCollab"
            @open-history="openCommitHistoryTab({})"
            @open-archive="openMatterArchive($event)"
            @open-merge-review="onOpenMergeReview"
            @retry-merge="onRetryMerge"
          />
          <AssistantsPane
            v-else-if="leftPaneKey === 'assistants'"
            :state="assistantState"
            :active-id="focusedAssistantId"
          />
          <MarketSidebarPanel
            v-else-if="leftPaneKey === 'market'"
            @open-detail="openMarketDetail"
          />

          <PluginDevPanel
            v-else-if="leftPaneKey === 'dev'"
            :project-id="projectId"
            @refresh-plugins="loadDynamicPlugins"
            @refresh-files="onArchiveExtracted"
            @open-plugin="toggleLeftPane"
            @ai-develop="onPluginDevAiDevelop"
          />

          <!-- 停靠到左栏的工具面板（dev-board#180）。三个面板组件本身一行没改，这里只做宿主：
               一条紧凑搜索行（底栏那份的等价物——这三个面板的搜索早就外置给宿主了，
               不给就等于没有搜索）+ 面板体。三个 dock 的 props/@event 逐个显式写，
               **不改成 <component :is>**：check-emit-bindings.mjs 是静态扫描，动态绑定会静默失去覆盖。 -->
          <view v-else-if="leftPaneKey === 'variables'" class="dock-tool-pane">
            <view class="dock-tool-head">
              <input class="dock-tool-search" v-model="toolsSearchKeyword" :placeholder="$t('workbench.searchVariables')" confirm-type="search" />
              <view class="dock-tool-btn" :title="$t('workbench.setAsVariable')" @tap="handleOpenCreateVariable"><text>＋</text></view>
              <view class="dock-tool-btn" :title="$t('workbench.sync')" @tap="handleSyncVariable"><text>↻</text></view>
            </view>
            <view class="dock-tool-body">
              <VariablePanel
                ref="variablePanel"
                :project-id="projectId"
                :get-editor="getLibreVariableBridge"
                :search-keyword="toolsSearchKeyword"
              />
            </view>
          </view>


          <!-- 依据被拖到左栏时（dev-board#182）。标题由外壳的 .sidebar-header 出，
               面板自己不画标题；这里也不套 .dock-tool-pane 的搜索行——它自带头部。 -->

          <!-- 动态插件左栏工作区：飞书式双栏导航（通讯录/对话列表/阶段切换/快捷动作），与中栏工作区标签联动 -->
          <!-- 插件侧视图：在下方保活池里（链外 v-show），这里只占住分支 -->
          <template v-else-if="activeDynamicPlugin && activeDynamicPlugin.sidebarView"></template>
          <PluginWorkspaceSummary
            v-else-if="activeDynamicPlugin"
            :plugin="activeDynamicPlugin"
            :project-id="projectId"
            :workspace-state="workspaceTabState('plugin', activeDynamicPlugin.pluginId)"
            @open="openPluginTab(activeDynamicPlugin.pluginId)"
            @quick-action="onPluginQuickAction"
          />
          <!-- files：FileTree 在链外用 v-show 常驻，这里只占住分支，免得落进下面的「加载中…」兜底 -->
          <template v-else-if="leftPaneKey === 'files'"></template>
          <view v-else class="sidebar-plugin-placeholder">
            <text class="placeholder-title">{{ leftPaneTitle }}</text>
            <text class="placeholder-desc">{{ $t('workbench.loadingText') }}</text>
          </view>


        </view>

        <!-- 插件侧视图保活池（dev-board#2055 S1b）：最近用过的 4 个插件侧视图常驻，切面板 / 收起再展开不重建 iframe。
             放在收起 v-if 之外，收起时只隐藏；插件停用或卸载后从 documentAvailablePlugins 消失即卸载 -->
        <view
          v-for="p in sidePluginPool"
          :key="'side-' + p.pluginId + ':' + p.version + ':' + p.sidebarView.id"
          v-show="!sidebarCollapsed && activeDynamicPlugin && activeDynamicPlugin.key === p.key"
          class="sidebar-content sidebar-plugin-kept"
        >
          <PluginPane
            :business-actions="pluginBusinessActions"
            :url="p.sidebarView.url"
            surface="sidebar"
            :plugin-id="p.pluginId"
            :permissions="p.permissions || []"
            :project-id="p.sidebarView.scope === 'global' ? null : projectId"
            :open-project-id="pluginViewProjectId"
            :get-active-editor="getPluginActiveEditor"
            :active-file-ids="messageActiveFileIds"
            :add-file-to-ai="onPluginAddFileToAi"
            :dev-installed="!!p.devInstalled"
            @files-changed="onArchiveExtracted"
          />
        </view>

          <!-- 文件拖拽关联（EvidenceLink）：投放区是编辑器画布本身（LibreOfficeEditor
               的 evidence-drop），侧栏不再放落点区。 -->
          <!-- 文件暂存区 (Visible if Staging has files OR Dragging) -->
          <FileStagingArea
            v-if="hasNamedProject"
            :visible="showStagingArea"
            :files="stagingFiles"
            @drop="onStagingDrop"
            @drop-files="onStagingDropFiles"
            @clear="handleStagingClear"
            @remove="handleStagingRemove"
            @open="handleStagingOpen"
            @compare="handleStagingCompare"
            @collapse="handleStagingCollapse"
          />

        <!-- Sidebar Footer moved to Left Rail -->

        <!-- 拖拽手柄 -->
        <view class="resize-handle" :title="$t('workbench.resizePanel')" @touchstart="startResize('left', $event)" @mousedown="startResize('left', $event)"></view>
      </view>

      <FirmRail v-if="isFirmMode" :items="firmRailItems" :line="!chatSidebarCollapsed" @pick="pickFirmRail">
        <AccountEntry
          rail
          :logged-in="accountSignedIn"
          :pending="accountEntryPending"
          :display-name="userDisplayName || (currentUser && currentUser.displayName) || ''"
          :avatar-url="(currentUser && currentUser.avatarUrl) || ''"
          :wallet-visible="walletChipVisible"
          :wallet-low="walletLow"
          :notice-text="accountNoticeText"
          :client-view="isClientView"
          :message-unread="messageCenterUnread"
          :message-partial="messageCenterBadgePartial"
          @login="onAccountLogin"
          @account="onAvatarMenuAccount"
          @grace-info="showTrialInfo = true"
          @messages="openMessageCenterTab({ startWhereNeeded: true })"
          @schedule="onAvatarMenuSchedule"
          @settings="onAvatarMenuSettings"
          @sign-out="onAvatarMenuSignOut"
        />
      </FirmRail>
      <MarketSidebarPanel v-if="isFirmMode && !chatSidebarCollapsed && firmSidePane === 'market'" class="firm-market" :style="firmSideStyle" @open-detail="openFirmMarketDetail" />
      <FirmSidebar
        v-else-if="isFirmMode && !chatSidebarCollapsed"
        ref="firmSidebar"
        :style="firmSideStyle"
        :project-id="projectId"
        :beside-ids="firmBesideIds"
        :can-split="firmCanSplit"
        :current-conversation-id="firmFrontId"
        :conversations="chatHistoryList"
        :assistant-state="assistantState"
        :assistants-available="assistantsAvailable"
        :active-assistant-id="firmAssistantShown ? focusedAssistantId : null"
        @open-assistant="openAssistantTab"
        @open-beside="openFirmBeside"
        @chat-action="onFirmChatAction"
        @select-conversation="openFirmConversation"
        @new-chat="startFirmChat"
        @create-matter="leaveWorkbench('/pages/newproject/index')"
        @open-in-workbench="openMatterInWorkbench"
        @connect-ai="openSettingsTab({ nav: 'ai', service: $event ? 'own-ai:' + $event : '' })"
      />
      <ChatModeSidebar
        v-else-if="isChatMode && !isFirmMode"
        :collapsed="chatSidebarCollapsed"
        :project="project"
        :is-scratch="isScratchWorkspace"
        :conversations="chatHistoryList"
        :current-conversation-id="currentConversationId || ''"
        :workspace-files="chatWorkspaceFiles"
        :active-file-id="activeFileIdLeft"
        @toggle-collapse="chatSidebarCollapsed = !chatSidebarCollapsed; $nextTick(() => triggerWorkbenchResize())"
        @new-chat="handleChatSidebarNewChat"
        @select-conversation="handleChatSidebarSelectConversation"
        @delete-conversation="handleChatSidebarDeleteConversation"
        @create-doc="handleChatSidebarCreateDoc"
        @open-file="openFile"
        @attach-cross-project-file="handleAttachCrossProjectFile"
        @promote-scratch="handlePromoteScratchWorkspace"
        @switch-to-ide="switchViewMode('ide')"
      />

      <view v-if="isFirmMode && !chatSidebarCollapsed" class="firm-side-seam">
        <FirmSeam @start="startFirmDrag('side')" @move="moveFirmDrag" @end="endFirmDrag" @reset="resetFirmWidth('side')" />
      </view>

      <!-- IDE 工作台：中(编辑) + 右(AI) + 底(工具) -->
      <view class="workbench">
        <view class="workbench-main">
          <!-- 中间内容区 -->
          <view class="content-area" data-column="files" :style="firmFilesStyle">
            <FirmSeam v-if="firmFilesBeside" @start="startFirmDrag('files')" @move="moveFirmDrag" @end="endFirmDrag" @reset="resetFirmWidth('files')" />
            <!-- 顶部 Tab 栏：中间是律师的项目概览（一个标签都没有）时不占一条空带，见 overviewHidesTabs。
                 用 v-show：标签条上挂着滚轮监听（rebindTabsWheel），拆掉重建会丢 -->
            <view v-show="!overviewHidesTabs && !(firmFilesShown && !chatHasCanvasTabs)" class="tabs-bar">
              <!-- 左侧窗格的 Tabs -->
              <view class="tabs-pane tabs-pane-left" :class="{ 'half-width': splitMode }">
                <scroll-view class="tabs-scroll awd-hairline-scroll" scroll-x scroll-with-animation
                  :scroll-into-view="tabsScrollIntoViewLeft">
                  <view
                    class="tabs-list"
                    @dragover.prevent="onTabDropZoneDragOver('left')"
                    @drop.prevent="onTabDropOnZone($event, 'left')"
                  >
                    <view
                      v-for="file in leftFiles"
                      :key="file.id"
                      v-show="isTabVisible(file) && !(isFirmMode && file.tabType === 'assistant')"
                      :id="tabDomId('left', file.id)"
                      class="tab-item"
                      :class="[tabKindClass(file), {
                        active: activeFileIdLeft === file.id,
                        'tab-drag-over': tabDragOver && tabDragOver.pane === 'left' && tabDragOver.fileId === file.id,
                        'tab-dual-open': isOpenInOtherPane(file.id, 'left')
                      }]"
                      :draggable="true"
                      @tap="activateTab(file, 'left')"
                      @mousedown="onTabMouseDown"
                      @auxclick="onTabAuxClick($event, file, 'left')"
                      @contextmenu.prevent.stop="onTabContextMenu($event, file, 'left')"
                      @dragstart="onTabDragStart($event, file, 'left')"
                      @dragover.prevent="onTabDragOver($event, file, 'left')"
                      @drop.prevent="onTabDropOnItem($event, file, 'left')"
                      @dragend="onTabDragEnd"
                    >
                      <image v-if="getTabAvatarUrl(file)" :src="getTabAvatarUrl(file)" class="tab-plugin-avatar" mode="aspectFill" @error="markPluginIconBroken(getTabAvatarUrl(file))" />
                      <AssistantAvatar v-else-if="file.tabType === 'assistant'" class="tab-assistant-avatar" small :avatar="(assistantById(file.assistantId) || {}).avatar" :name="file.name" />
                      <svg v-else class="tab-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                        <path v-for="(d, gi) in getFileIconPaths(file.fileType, file.tabType, file.pluginId || (file.marketSpec && file.marketSpec.id))" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
                      </svg>
                      <text class="tab-name">{{ getTabDisplayName(file) }}</text>
                      <text v-if="file.matterName" class="tab-matter">{{ file.matterName }}</text>
                      <text :title="$t('common.close')" class="tab-close" @tap.stop="closeFile(file.id, 'left')">×</text>
                    </view>
                  </view>
                </scroll-view>
                <view class="tabs-plus" role="button" tabindex="0" aria-haspopup="menu" @tap="onTabsPlusClick('left', $event)" @keydown.enter.prevent="onTabsPlusClick('left', $event)" :title="$t('workbench.plusMenu.tooltip')" :aria-label="$t('workbench.plusMenu.aria')">
                  <text class="tabs-plus-icon">＋</text>
                </view>
              </view>

              <!-- 右侧窗格的 Tabs (仅在分屏时显示) -->
              <view v-if="splitMode" class="tabs-pane tabs-pane-right">
                <scroll-view class="tabs-scroll awd-hairline-scroll" scroll-x scroll-with-animation
                  :scroll-into-view="tabsScrollIntoViewRight">
                  <view
                    class="tabs-list"
                    @dragover.prevent="onTabDropZoneDragOver('right')"
                    @drop.prevent="onTabDropOnZone($event, 'right')"
                  >
                    <view
                      v-for="file in rightFiles"
                      :key="file.id"
                      v-show="isTabVisible(file) && !(isFirmMode && file.tabType === 'assistant')"
                      :id="tabDomId('right', file.id)"
                      class="tab-item"
                      :class="[tabKindClass(file), {
                        active: activeFileIdRight === file.id,
                        'tab-drag-over': tabDragOver && tabDragOver.pane === 'right' && tabDragOver.fileId === file.id,
                        'tab-dual-open': isOpenInOtherPane(file.id, 'right')
                      }]"
                      :draggable="true"
                      @tap="activateTab(file, 'right')"
                      @mousedown="onTabMouseDown"
                      @auxclick="onTabAuxClick($event, file, 'right')"
                      @contextmenu.prevent.stop="onTabContextMenu($event, file, 'right')"
                      @dragstart="onTabDragStart($event, file, 'right')"
                      @dragover.prevent="onTabDragOver($event, file, 'right')"
                      @drop.prevent="onTabDropOnItem($event, file, 'right')"
                      @dragend="onTabDragEnd"
                    >
                      <image v-if="getTabAvatarUrl(file)" :src="getTabAvatarUrl(file)" class="tab-plugin-avatar" mode="aspectFill" @error="markPluginIconBroken(getTabAvatarUrl(file))" />
                      <AssistantAvatar v-else-if="file.tabType === 'assistant'" class="tab-assistant-avatar" small :avatar="(assistantById(file.assistantId) || {}).avatar" :name="file.name" />
                      <svg v-else class="tab-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                        <path v-for="(d, gi) in getFileIconPaths(file.fileType, file.tabType, file.pluginId || (file.marketSpec && file.marketSpec.id))" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
                      </svg>
                      <text class="tab-name">{{ getTabDisplayName(file) }}</text>
                      <text v-if="file.matterName" class="tab-matter">{{ file.matterName }}</text>
                      <text :title="$t('common.close')" class="tab-close" @tap.stop="closeFile(file.id, 'right')">×</text>
                    </view>
                  </view>
                </scroll-view>
                <view class="tabs-plus" role="button" tabindex="0" aria-haspopup="menu" @tap="onTabsPlusClick('right', $event)" @keydown.enter.prevent="onTabsPlusClick('right', $event)" :title="$t('workbench.plusMenu.tooltip')" :aria-label="$t('workbench.plusMenu.aria')">
                  <text class="tabs-plus-icon">＋</text>
                </view>
              </view>
              <view
                v-if="isFirmMode"
                class="chat-canvas-close-btn firm-files-tab" :class="{ active: firmFilesShown }"
                role="button" tabindex="0" :aria-pressed="firmFilesShown ? 'true' : 'false'"
                @click="firmFilesOpen = !firmFilesOpen" @keydown.enter.prevent="firmFilesOpen = !firmFilesOpen" @keydown.space.prevent="firmFilesOpen = !firmFilesOpen"
              >
                <svg class="chat-canvas-close-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                  <path v-for="(d, gi) in GLYPHS.folder" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
                </svg>
                <text>{{ $t('workbench.firm.files') }}</text>
              </view>
              <view
                v-else-if="isChatMode && chatCanvasVisible"
                class="chat-canvas-close-btn"
                :title="$t('workbench.chatMode.closeCanvas')"
                @click="chatCanvasOpen = false; $nextTick(() => triggerWorkbenchResize())"
              >
                <svg class="chat-canvas-close-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                  <path v-for="(d, gi) in GLYPHS.panelRight" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
                </svg>
                <text>{{ $t('workbench.chatMode.closeCanvas') }}</text>
              </view>

            </view>

            <!-- 编辑器区域（会被底部工具面板压缩） -->
            <view class="editors-container">
              <!-- 三方合并借走的隐藏引擎实例（librePool.acquireLibreHiddenInstance）
                   独立于可见标签与空态：律师在版本面板里点「取回最新稿」时可能没有文档。
                   .editors-container 本身 position:relative 且有尺寸，绝对定位的
                   .libre-spare-standby 在这里照样有画布可 boot（display:none 不行，见 scss）。 -->
              <view
                v-for="sp in libreHiddenSpares"
                :key="'libre-hidden-' + sp.key"
                class="pane-content libre-spare-standby"
              >
                <LibreOfficeEditor
                  :file="sp.file"
                  @ready="onLibreSpareReady(sp, $event)"
                  @engine-failed="releaseLibreHiddenInstance(sp)"
                  :project-id="tabProjectId(sp.file)"
                  :can-write="canWriteTab(sp.file)"
                />
              </view>
              <!-- 命名项目、一个标签都没开：项目概览的主列（dev-board#2641）。和空态同一层，只盖住下面的常驻网格 -->
              <view v-if="firmFilesShown" class="project-next-host firm-files-host">
                <FirmFiles :files="chatWorkspaceFiles" :open-ids="firmOpenFileIds" :can-add="hasProject" @open="openFirmFile" @create="handleChatSidebarCreateDoc('docx')" @add="addFirmFiles" />
              </view>
              <view v-if="overviewCenter" class="project-next-host">
                <ProjectNextPane
                  v-if="showProjectNext"
                  ref="projectNext"
                  :project-id="Number(projectId)"
                  :user-id="overviewUserId"
                  :can-edit="overviewCanEdit"
                  :is-client="overviewIsClient"
                  :access-ready="overviewAccessReady"
                  :provisional="overviewProvisional"
                  :identity-failed="overviewIdentityFailed"
                  :home-open="overviewHomeOpen"
                  :dialog-open="!!(taskDialog && taskDialog.visible)"
                  :importing="projectImporting"
                  :hide-conversations="overviewHideConversations"
                  @open-task="openTaskDialog({ mode: $event ? 'edit' : 'create', task: $event })"
                  @open-file="onTaskOpenFile"
                  @open-conversation="openConversationInPanel"
                  @view-all="onOverviewViewAll"
                  @new-document="onOverviewNewDocument"
                  @choose-files="onOverviewChooseFiles"
                  @import-files="onOverviewImportFiles"
                  @ready-change="overviewReady = $event"
                  @access-refused="onOverviewAccessRefused"
                  @retry="onOverviewRetry"
                />
                <!-- 客户的首屏：一行标题。任务要他自己打开左栏「项目概览」才出现（overviewAudience.js） -->
                <view v-else-if="overviewSettled" class="client-quiet"><text class="empty-title">{{ $t('workbench.emptyWorkspace') }}</text></view>
              </view>
              <!-- 初始空状态 (仅当左侧也没有文件时) -->
              <view v-if="!overviewCenter && leftFiles.length === 0 && !splitMode" class="empty-workspace">
                <view class="empty-content">
                  <view class="empty-logo-tile">
                    <image src="/static/iconmark_v2.png" class="empty-state-img" mode="aspectFit" />
                  </view>
                  <text class="empty-title">{{ isLooseWorkspace ? $t('workbench.looseFilesEmpty') : hasProject ? $t('workbench.emptyWorkspace') : $t('welcome.noProjectTitle') }}</text>
                  <text class="empty-sub">{{ isLooseWorkspace ? $t('workbench.looseFilesHint') : hasProject ? $t('workbench.emptyWorkspaceHint') : $t('welcome.noProjectHint') }}</text>
                  <!-- 关掉了「启动时显示欢迎页」时的空态（dev-board#1047）：一行提示 + 随手能开回来的链接 -->
                  <text v-if="!showWelcomeOnStartup" class="empty-sub empty-welcome-hint">{{ $t('welcome.startupDisabledHint') }}</text>
                  <template v-if="isLooseWorkspace">
                    <text class="empty-welcome-link" @tap="onWelcomeOpenFile">{{ $t('workbench.looseFilesOpenFile') }}</text>
                    <text class="empty-welcome-link" @tap="onWelcomeOpenFolder">{{ $t('workbench.looseFilesOpenFolder') }}</text>
                  </template>
                  <text v-else class="empty-welcome-link" @tap="openWelcomeTab">{{ $t('welcome.openWelcome') }}</text>
                </view>
              </view>

              <!-- 空态覆盖在常驻网格上：预热实例必须在首开文件前就 mount，
                   关掉最后一个非文档标签也不能拆掉它；过继沿用原容器与 key。 -->
              <view class="editors-grid">
                <!-- 左/主 窗格 -->
                <view
                  class="editor-pane pane-left"
                  :class="{
                    'pane-full': !splitMode,
                    'pane-half': splitMode,
                    focused: focusedPane === 'left'
                  }"
                  @tap="focusPane('left')"
                >
                  <AssistantFileBar v-if="hasAssistantBar(activeFileLeft)" :file="activeFileLeft" :assistant="assistantById(activeFileLeft.assistantId)" />
                  <!-- EvidenceLink method 浮动小条：拖文件到编辑器建链成功后出现，钉在窗格底部 -->
                  <EvidenceMethodBar
                    v-if="evidenceMethodBar.side === 'left'"
                    :visible="evidenceMethodBar.visible && isEvidenceBarOnActiveDoc(activeFileLeft)"
                    :file-name="evidenceMethodBar.fileName"
                    :method="evidenceMethodBar.method"
                    :target-id="evidenceMethodBar.targetId"
                    :status="evidenceMethodBar.status"
                    :error-text="evidenceMethodBar.errorText"
                    :saving="evidenceMethodBar.saving"
                    :placement="evidenceMethodBar.placement"
                    @change="onEvidenceMethodChange"
                    @close="closeEvidenceMethodBar"
                  />
                  <!-- Epic #43 Track B / #79: embedded LibreOffice is THE editor
                       for Office docs when available (desktop). Web/h5 falls
                       through to FilePreview (docx 本地只读渲染).
                       Keep-alive pool: one instance per open Office doc (active +
                       LRU 保活，见 leftLibreFiles) — switching tabs must NOT
                       re-boot the LOWA WASM engine.
                       未激活的实例用 .libre-standby（绝对定位 + visibility:hidden）
                       隐藏，**不能用 v-show**（dev-board#539）：display:none 会让
                       Chromium 把 guest 判成不可见，定时器降到 1/min、rAF 停摆，
                       LOWA 的 Emscripten/Qt 事件循环跟着冻住——久置切回来装载就撞
                       relay 的 180s 墙钟预算，落成空白页 +「文档加载失败」。
                       与备胎的 .libre-spare-standby 是同一套隐藏写法。 -->
                  <view
                    v-for="file in leftLibreFiles"
                    :key="'libre-left-' + file.id"
                    class="pane-content"
                    :class="{ 'libre-standby': !(activeFileLeft && activeFileLeft.id === file.id) }"
                  >
                    <LibreOfficeEditor
                      :ref="el => setLibreRef('left', file.id, el)"
                      :file="file"
                      @ready="onLibreReady($event, 'left', file.id)"
                      @close="onLibreClose"
                      :project-id="tabProjectId(file)"
                      :can-write="canWriteTab(file)"
                      @open-url="onLibreOpenUrl"
                      @open-evidence-target="onOpenEvidenceTarget"
                      @menu-state="pushMenuState"
                      @command-progress="onEditorCommandProgress"
                      @evidence-drop="onEvidenceDrop($event, 'left')"
                      @locator-consumed="onLocatorConsumed"
                      :insight-subscribed="insightSubscribedFor(file)"
                      :active="!!(activeFileLeft && activeFileLeft.id === file.id)"
                      @cursor-context="onEditorCursorContext"
                      @restore-original="restoreOfficeOriginal($event)"
                            @open-history="openCommitHistoryTab({ focusSha: $event && $event.sha })"
                    />
                  </view>
                  <!-- 预热备胎实例（librePool.js）：file=null 时是后台预 boot 的
                       空白引擎，首开 Office 文档时过继（file 换成文档）省去整链
                       冷启动。未激活时用绝对定位 + visibility 隐藏而非 v-show：
                       display:none 下 boot 引擎画布无尺寸，风险未验证。 -->
                  <view
                    v-for="sp in libreVisibleSpares"
                    :key="'libre-spare-' + sp.key"
                    class="pane-content"
                    :class="{ 'libre-spare-standby': !(sp.file && activeFileLeft && activeFileLeft.id === sp.file.id) }"
                  >
                    <LibreOfficeEditor
                      :ref="el => setLibreSpareRef(sp, el)"
                      :file="sp.file"
                      @ready="onLibreSpareReady(sp, $event)"
                      @close="onLibreClose"
                      :project-id="tabProjectId(sp.file)"
                      :can-write="canWriteTab(sp.file)"
                      @open-url="onLibreOpenUrl"
                      @open-evidence-target="onOpenEvidenceTarget"
                      @menu-state="pushMenuState"
                      @command-progress="onEditorCommandProgress"
                      @evidence-drop="onEvidenceDrop($event, 'left')"
                      @locator-consumed="onLocatorConsumed"
                      :insight-subscribed="insightSubscribedFor(sp.file)"
                      :active="!!(sp.file && activeFileLeft && activeFileLeft.id === sp.file.id)"
                      @cursor-context="onEditorCursorContext"
                      @restore-original="restoreOfficeOriginal($event)"
                            @open-history="openCommitHistoryTab({ focusSha: $event && $event.sha })"
                    />
                  </view>
                  <!-- 网页标签保活池（Web/H5）：与上面的编辑器保活池同形制——按标签建实例、
                       v-show 藏。BrowserPane 在 Web 下渲染的是 <iframe>，组件一卸载文档就
                       整个没了，切回来按 tab.url 重新加载（页内跳转、滚动位置、填了一半的
                       表单全丢）。桌面端这个池只留当前激活的那一个，保活由 BrowserView
                       detach 负责，见 webKeepAliveEnabled。 -->
                  <view
                    v-for="tab in leftWebTabs"
                    :key="'web-left-' + tab.id"
                    v-show="activeFileLeft && activeFileLeft.id === tab.id"
                    class="pane-content"
                  >
                    <BrowserPane
                      :tab-id="tab.id"
                      :url="tab.url"
                      :project-id="projectId"
                      @url-change="onBrowserUrlChange('left', tab.id, $event)"
                      @title-change="onBrowserTitleChange('left', tab.id, $event)"
                      @open-new-tab="openBrowserTab($event)"
                      @favorite-added="onBrowserFavoriteAdded"
                    />
                  </view>
                  <!-- 仅已打开的插件建实例；切标签只隐藏，关闭/禁用才卸载。 -->
                  <view
                    v-for="entry in leftPluginTabs"
                    :key="'plugin-left-' + entry.tab.id"
                    v-show="activeFileLeft && activeFileLeft.id === entry.tab.id"
                    class="pane-content plugin-workspace"
                  >
                    <PluginPane
                      v-if="entry.plugin.hasFrontend"
                      :key="entry.plugin.pluginId + ':' + entry.plugin.version"
                      :url="entry.plugin.workspaceView?.url || entry.plugin.frontendEntry"
                      :business-actions="pluginBusinessActions"
                      :plugin-id="entry.plugin.pluginId"
                      :permissions="entry.plugin.permissions || []"
                      :project-id="entry.plugin.workspaceView?.scope === 'global' ? null : projectId"
            :open-project-id="pluginViewProjectId"
                      :get-active-editor="getPluginActiveEditor"
                      :active-file-ids="messageActiveFileIds"
                      :add-file-to-ai="onPluginAddFileToAi"
                      @files-changed="onArchiveExtracted"
                      :dev-installed="!!entry.plugin.devInstalled"
                    />
                    <PluginGuidePane v-else :plugin="entry.plugin" @kickoff="onPluginQuickAction" />
                  </view>
                  <view v-for="tab in leftFiles.filter(item => item.tabType === 'builtin-workflow-settings')"
                    :key="'workflow-left-' + tab.id"
                    v-show="activeFileLeft && activeFileLeft.id === tab.id"
                    class="pane-content">
                    <BuiltinWorkflowEditor :project-id="projectId" :request="tab.workflowRequest"
                      @close="closeFile(tab.id, 'left')" />
                  </view>
                  <view v-if="activeFileLeft && activeFileLeft.tabType === 'plugin' && !leftPluginTabs.some(entry => entry.tab.id === activeFileLeft.id)" class="pane-content plugin-workspace-pending" :class="{ 'is-starting': backendStarting }">
                    <!-- dev-board#2055 S2a: while the backend is still starting this is a wait, not a failure -->
                    <view v-if="backendStarting" class="plugin-workspace-skeleton" role="status" aria-busy="true" :aria-label="$t('panels.ppVerifying')">
                      <view v-for="i in 6" :key="i" class="plugin-workspace-skeleton-row" :style="{ width: (92 - (i % 3) * 14) + '%' }"></view>
                    </view>
                    <template v-else>
                    <text>{{ $t('panels.pgWorkspacePending') }}</text>
                    <button @tap="loadDynamicPlugins">{{ $t('panels.pgWorkspaceRetry') }}</button>
                    </template>
                  </view>
                  <PdfPreviewPane
                    v-for="file in leftPdfFiles"
                    :key="'pdf-left-' + pdfPreviewEpoch + '-' + file.id"
                    :ref="el => setPdfPreviewRef('left', file.id, el)"
                    :file="file"
                    :project-id="file.projectId || projectId"
                    :locator="file.pendingLocator || null"
                    :active="!!(activeFileLeft && activeFileLeft.id === file.id)"
                    :below-bar="hasAssistantBar(file)"
                    @extracted="onArchiveExtracted"
                    @locator-consumed="onLocatorConsumed"
                  />
                  <view v-if="activeFileLeft && activeFileLeft.tabType !== 'plugin' && activeFileLeft.tabType !== 'builtin-workflow-settings' && !useLibreEditor(activeFileLeft) && !isBrowserTab(activeFileLeft) && !isPdfPreviewFile(activeFileLeft)" class="pane-content">
                    <MarkdownPreview
                      v-if="isMarkdownTab(activeFileLeft)"
                      :content="activeFileLeft.content"
                      :file="activeFileLeft"
                    />
                    <!-- 纯文本（txt/md/markdown）：轻量文本编辑器，不进 LOWA
                         （dev-board#37）。v-if 单实例，切标签销毁重建，无保活池。 -->
                    <PlainTextEditor
                      v-else-if="isPlainTextFile(activeFileLeft)"
                      :key="'ptx-left-' + activeFileLeft.id"
                      :ref="el => setPlainTextRef('left', el)"
                      :file="activeFileLeft"
                      :project-id="tabProjectId(activeFileLeft)"
                      :review="activeFileLeft.review || null"
                      @review-submit="onPlanReviewSubmit"
                      @review-state="onPlanReviewState"
                    />
                    <!-- key 不能省：两个对比标签命中同一个 v-else-if 分支，没有 key
                         Vue 会就地复用同一个组件实例，而 DocDiffViewer 只在 mounted()
                         里取一次文档、对 sourceId/targetId 没有 watch——标题换成了新的
                         两份文档，Monaco 里画的还是上一对（右窗格同理）。 -->
                    <DocDiffViewer
                      v-else-if="isDiffTab(activeFileLeft)"
                      :key="activeFileLeft.id"
                      :source-id="activeFileLeft.diffSource.id"
                      :target-id="activeFileLeft.diffTarget.id"
                      :source-name="activeFileLeft.diffSource.name"
                      :target-name="activeFileLeft.diffTarget.name"
                    />
                    <VersionCompareTab
                      v-else-if="isVersionCompareTab(activeFileLeft)"
                      :key="activeFileLeft.id"
                      :compare-spec="activeFileLeft.compareSpec"
                    />
                    <!-- 合并比对稿（dev-board#630）：同一段两边都改了的那几处逐处裁决。
                         key 同 VersionCompareTab——两份不同路径的合并稿命中同一个分支，
                         没有 key 会被就地复用，引擎里还是上一份稿。 -->
                    <MergeReviewTab
                      v-else-if="isMergeReviewTab(activeFileLeft)"
                      :key="activeFileLeft.id"
                      :merge-spec="activeFileLeft.mergeSpec"
                      @close-tab="closeMergeReviewTab(activeFileLeft)"
                      @open-version-compare="onVersionCompareFile($event)"
                    />
                    <DocDiffViewer
                      v-else-if="isVersionTextDiffTab(activeFileLeft)"
                      :key="activeFileLeft.id"
                      :version-spec="activeFileLeft.versionSpec"
                    />
                    <MessageCenterPane v-else-if="activeFileLeft.tabType === 'message-center'" :current-project-id="projectId" :active-file-ids="messageActiveFileIds" :initial-conversation-id="activeFileLeft.messageFocus || ''" :initial-notice-id="activeFileLeft.noticeFocus || ''" :view-state="activeFileLeft" :start-where-needed="!!activeFileLeft.messageStartWhereNeeded" :open-assignments="openAssignmentsList" :account-linked="accountConnected" :open-target="openMessageTarget" :invite-project="inviteMessageProject" :open-projects="openProjectsPane" />
                    <DdClientWorkspace v-else-if="activeFileLeft.tabType === 'dd-client'" :navigation-target="activeFileLeft.ddClientTarget || null" />
                    <ClientAgentBuilder v-else-if="activeFileLeft.tabType === 'client-agent'" :project-id="projectId" />
                    <VaultWorkspace v-else-if="activeFileLeft.tabType === 'vault'" :navigation-target="activeFileLeft.vaultTarget || null" />
                    <AssistantWorkspace v-else-if="activeFileLeft.tabType === 'assistant'" ref="assistantLeft" :key="activeFileLeft.id" :tab="activeFileLeft" :state="assistantState" />
                    <DdRequestEditor
                      v-else-if="isDdRequest(activeFileLeft)"
                      :key="activeFileLeft.id"
                      :request-id="activeFileLeft.requestId"
                      :focus-item-id="activeFileLeft.focusItemId"
                      :remote-signal="ddRequestSignals[String(activeFileLeft.requestId)]"
                      :project-id="projectId"
                      :client-view="isClientView"
                      :can-write="canWriteProject"
                      @changed="onDdRequestChanged"
                      @deleted="onDdRequestDeleted"
                      @invite-client="openInviteClient"
                      @reload-files="onVersionReloadFiles"
                      @open-file="openFile"
                    />
                    <MarketDetailPane
                      v-else-if="activeFileLeft.tabType === 'market-detail'"
                      :key="activeFileLeft.id"
                      :spec="activeFileLeft.marketSpec"
                      @open-url="openBrowserTab($event)"
                      @title-change="onMarketDetailTitleChange(activeFileLeft, $event)"
                    />
                    <!-- 核查表整宽标签（dev-board#2460）：AI 面板核查表「在标签页中打开」的落点 -->
                    <FileCheckGrid
                      v-else-if="activeFileLeft.tabType === 'file-check'"
                      :key="activeFileLeft.id"
                      :table="activeFileLeft.fileCheck"
                      @open-file="activeFileLeft.matter ? openMatterFile(activeFileLeft.matter, { name: $event.name, fileId: $event.fileId }) : handleOpenFileFromChat({ name: $event.name, fileId: $event.fileId })"
                    />
                    <!-- 实体详情标签（dev-board#541）：浮窗上「在新标签页打开」的落点。
                         照 market-detail 那套 tab 形制（单例 id、直接 push 进列表）。 -->
                    <LegalReferencePane
                      v-else-if="activeFileLeft.tabType === 'legal-reference'"
                      :key="activeFileLeft.id"
                      :reference="activeFileLeft.legalReference"
                      @open-url="openBrowserTab($event)"
                    />
                    <InsightEntityDetailPane
                      v-else-if="activeFileLeft.tabType === 'insight-entity'"
                      :key="activeFileLeft.id"
                      :spec="activeFileLeft.entitySpec"
                      :project-id="projectId"
                      @open-url="openBrowserTab($event)"
                      @open-doc-file="openInsightDocFile($event)"
                    />
                    <!-- 「提交历史」标签（dev-board#624）：主线 + 各稿 + 案件库最新稿的统一历史。
                         三个入口（顶栏协作 chip / 协作抽屉 / 版本面板「完整历史」）共用同一个单例标签。 -->
                    <CommitHistoryTab
                      v-else-if="activeFileLeft.tabType === 'commit-history'"
                      :key="activeFileLeft.id"
                      :project-id="projectId"
                      :focus="activeFileLeft.historyFocus || ''"
                      :focus-sha="activeFileLeft.historyFocusSha || ''"
                      :focus-token="activeFileLeft.historyFocusToken || 0"
                      :cloud-linked="collabLinked"
                      :refresh-token="collabRefreshToken"
                      :cloud="collabCloud"
                      :working="versionUnsaved"
                      @compare-file="onVersionCompareFile"
                      @reload-files="onVersionReloadFiles"
                      @changed="onCollabChanged"
                      @conflict="onCollabConflict"
                      @submit-guide="openSubmitGuide"
                      @queued="onSubmitQueuedOffline"
                    />
                    <!-- 「设置」标签：与 pages/admin 薄壳页共用同一个 AdminPane
                         （照插件广场 market-detail 那套 tab 形制）。个人中心 2026-08-20
                         并进了它的「个人」组，工作台里不再有第二个设置类标签。 -->
                    <!-- 「欢迎」标签（dev-board#1047）：单例，照设置标签的形制。无项目态启动时自动打开，
                         有项目态从菜单「帮助 → 欢迎」打开，两态的 Start / Recent 行为一致。 -->
                    <WelcomePane
                      v-else-if="activeFileLeft.tabType === 'welcome'"
                      :key="activeFileLeft.id"
                      :current-project-id="hasNamedProject ? projectId : null"
                      :show-on-startup="showWelcomeOnStartup"
                      :components-suggested="optionalComponentsSuggested"
                      :components-with-slides="optionalComponentsWithSlides"
                      :review-count="reviewCount"
                      @open-reviews="openReviewsEntry"
                      @open-components="openSuggestedComponents"
                      @dismiss-components="dismissSuggestedComponents"
                      :catalog-request="welcomeCatalogRequest"
                      @activate-current-project="showCurrentProjectFiles"
                      @project-renamed="onProjectRenamedFromPane"
                      @new-project="onWelcomeNewProject"
                      @open-folder="onWelcomeOpenFolder"
                      @open-file="onWelcomeOpenFile"
                      @open-url="openBrowserTab($event)"
                      @open-client-workspace="openDdClientTab"
                      @update:show-on-startup="setShowWelcomeOnStartup"
                      @start-chat="handleWelcomeStartChat"
                      :first-task-busy="firstTaskBusy"
                      :first-tasks-here="firstTasksHere"
                      @start-first-task="startFirstTask"
                      @quick-create-doc="handleWelcomeQuickCreateDoc"
                      :can-start-recording="permissionUserLoaded && !isClientView && (!hasProject || canWriteProject)"
                      @start-recording="onWelcomeStartRecording"
                    />
                    <!-- 「日程」标签（dev-board#1048）：单例，全局视图（projectId 恒传 null，跨项目事项，
                         筛选里可按项目收窄）。宿主 .pane-content 是定高 flex 列，FullCalendar 不会塌成 0；
                         窗格尺寸变化走 triggerWorkbenchResize 派发的 window resize，FullCalendar 自己响应。 -->

                    <TencentMeetingTranscriptPane
                      v-else-if="activeFileLeft.tabType === 'tmeet-transcript'"
                      :key="activeFileLeft.id"
                      :meeting="activeFileLeft.meetingSpec"
                      :project-id="projectId"
                      @generate-minutes="handleTmeetMinutesStart"
                      @generate-todos="handleTmeetTodosStart"
                    />
                    <AdminPane
                      v-else-if="activeFileLeft.tabType === 'admin-settings'"
                      :key="activeFileLeft.id"
                      embedded
                      :project-id="projectId"
                      :initial-nav="activeFileLeft.adminNav || ''"
                      :initial-service="activeFileLeft.adminService || ''"
                      @ai-prompt="onPluginQuickAction"
                    />
                    <!-- .drawio：诉讼可视化四份产物里唯一的可继续编辑版，走内嵌
                         draw.io。没有这条分支它会落进 FilePreview 的「暂不支持
                         预览」兜底，这个格式就白出了。 -->
                    <DrawioEditor
                      v-else-if="isDrawioFile(activeFileLeft)"
                      :key="'drawio-' + activeFileLeft.id"
                      :ref="el => setDrawioRef('left', el)"
                      :file="activeFileLeft"
                      :project-id="tabProjectId(activeFileLeft)"
                    />
                    <FilePreview
                      :recording-actions-enabled="!isClientView"
                      @ai-prompt="handleMeetingMinutesStart"
                      v-else
                      :file="activeFileLeft"
                      :project-id="activeFileLeft.projectId || projectId"
                      :locator="activeFileLeft.pendingLocator || null"
                      :show-edit-btn="false"
                      @extracted="onArchiveExtracted"
                      @locator-consumed="onLocatorConsumed"
                    />
                  </view>
                  <view v-else-if="!activeFileLeft" class="pane-empty">
                    <image src="/static/iconmark_v2.png" class="empty-state-img" mode="aspectFit" />
                    <text class="empty-text">{{ $t('workbench.leftPaneIdle') }}</text>
                  </view>
                </view>

                <!-- 右/副 窗格 (分屏时显示) -->
                <view
                  v-if="splitMode"
                  class="editor-pane pane-right pane-half"
                  :class="{ focused: focusedPane === 'right' }"
                  @tap="focusPane('right')"
                >
                  <AssistantFileBar v-if="hasAssistantBar(activeFileRight)" :file="activeFileRight" :assistant="assistantById(activeFileRight.assistantId)" />
                  <EvidenceMethodBar
                    v-if="evidenceMethodBar.side === 'right'"
                    :visible="evidenceMethodBar.visible && isEvidenceBarOnActiveDoc(activeFileRight)"
                    :file-name="evidenceMethodBar.fileName"
                    :method="evidenceMethodBar.method"
                    :target-id="evidenceMethodBar.targetId"
                    :status="evidenceMethodBar.status"
                    :error-text="evidenceMethodBar.errorText"
                    :saving="evidenceMethodBar.saving"
                    :placement="evidenceMethodBar.placement"
                    @change="onEvidenceMethodChange"
                    @close="closeEvidenceMethodBar"
                  />
                  <!-- Epic #43 Track B / #79: embedded LibreOffice keep-alive pool
                       （隐藏方式与左窗格同——见那边的 .libre-standby 注释）。 -->
                  <view
                    v-for="file in rightLibreFiles"
                    :key="'libre-right-' + file.id"
                    class="pane-content"
                    :class="{ 'libre-standby': !(activeFileRight && activeFileRight.id === file.id) }"
                  >
                    <LibreOfficeEditor
                      :ref="el => setLibreRef('right', file.id, el)"
                      :file="file"
                      @ready="onLibreReady($event, 'right', file.id)"
                      @close="onLibreClose"
                      :project-id="tabProjectId(file)"
                      :can-write="canWriteTab(file)"
                      @open-url="onLibreOpenUrl"
                      @open-evidence-target="onOpenEvidenceTarget"
                      @menu-state="pushMenuState"
                      @command-progress="onEditorCommandProgress"
                      @evidence-drop="onEvidenceDrop($event, 'right')"
                      @locator-consumed="onLocatorConsumed"
                      :insight-subscribed="insightSubscribedFor(file)"
                      :active="!!(activeFileRight && activeFileRight.id === file.id)"
                      @cursor-context="onEditorCursorContext"
                      @restore-original="restoreOfficeOriginal($event)"
                            @open-history="openCommitHistoryTab({ focusSha: $event && $event.sha })"
                    />
                  </view>
                  <!-- 网页标签保活池（见左窗格同名注释）。跨窗格拖拽是"在另一侧也打开同一
                       标签"（同 id、但 tabDragSplit 复制了对象），所以左右各有自己的实例
                       与自己的 tab.url，互不干扰。 -->
                  <view
                    v-for="tab in rightWebTabs"
                    :key="'web-right-' + tab.id"
                    v-show="activeFileRight && activeFileRight.id === tab.id"
                    class="pane-content"
                  >
                    <BrowserPane
                      :tab-id="tab.id"
                      :url="tab.url"
                      :project-id="projectId"
                      @url-change="onBrowserUrlChange('right', tab.id, $event)"
                      @title-change="onBrowserTitleChange('right', tab.id, $event)"
                      @open-new-tab="openBrowserTab($event)"
                      @favorite-added="onBrowserFavoriteAdded"
                    />
                  </view>
                  <!-- 仅已打开的插件建实例；切标签只隐藏，关闭/禁用才卸载。 -->
                  <view
                    v-for="entry in rightPluginTabs"
                    :key="'plugin-right-' + entry.tab.id"
                    v-show="activeFileRight && activeFileRight.id === entry.tab.id"
                    class="pane-content plugin-workspace"
                  >
                    <PluginPane
                      v-if="entry.plugin.hasFrontend"
                      :key="entry.plugin.pluginId + ':' + entry.plugin.version"
                      :url="entry.plugin.workspaceView?.url || entry.plugin.frontendEntry"
                      :business-actions="pluginBusinessActions"
                      :plugin-id="entry.plugin.pluginId"
                      :permissions="entry.plugin.permissions || []"
                      :project-id="entry.plugin.workspaceView?.scope === 'global' ? null : projectId"
            :open-project-id="pluginViewProjectId"
                      :get-active-editor="getPluginActiveEditor"
                      :active-file-ids="messageActiveFileIds"
                      :add-file-to-ai="onPluginAddFileToAi"
                      @files-changed="onArchiveExtracted"
                      :dev-installed="!!entry.plugin.devInstalled"
                    />
                    <PluginGuidePane v-else :plugin="entry.plugin" @kickoff="onPluginQuickAction" />
                  </view>
                  <view v-for="tab in rightFiles.filter(item => item.tabType === 'builtin-workflow-settings')"
                    :key="'workflow-right-' + tab.id"
                    v-show="activeFileRight && activeFileRight.id === tab.id"
                    class="pane-content">
                    <BuiltinWorkflowEditor :project-id="projectId" :request="tab.workflowRequest"
                      @close="closeFile(tab.id, 'right')" />
                  </view>
                  <view v-if="activeFileRight && activeFileRight.tabType === 'plugin' && !rightPluginTabs.some(entry => entry.tab.id === activeFileRight.id)" class="pane-content plugin-workspace-pending" :class="{ 'is-starting': backendStarting }">
                    <!-- dev-board#2055 S2a: while the backend is still starting this is a wait, not a failure -->
                    <view v-if="backendStarting" class="plugin-workspace-skeleton" role="status" aria-busy="true" :aria-label="$t('panels.ppVerifying')">
                      <view v-for="i in 6" :key="i" class="plugin-workspace-skeleton-row" :style="{ width: (92 - (i % 3) * 14) + '%' }"></view>
                    </view>
                    <template v-else>
                    <text>{{ $t('panels.pgWorkspacePending') }}</text>
                    <button @tap="loadDynamicPlugins">{{ $t('panels.pgWorkspaceRetry') }}</button>
                    </template>
                  </view>
                  <PdfPreviewPane
                    v-for="file in rightPdfFiles"
                    :key="'pdf-right-' + pdfPreviewEpoch + '-' + file.id"
                    :ref="el => setPdfPreviewRef('right', file.id, el)"
                    :file="file"
                    :project-id="file.projectId || projectId"
                    :locator="file.pendingLocator || null"
                    :active="!!(activeFileRight && activeFileRight.id === file.id)"
                    :below-bar="hasAssistantBar(file)"
                    @extracted="onArchiveExtracted"
                    @locator-consumed="onLocatorConsumed"
                  />
                  <view v-if="activeFileRight && activeFileRight.tabType !== 'plugin' && activeFileRight.tabType !== 'builtin-workflow-settings' && !useLibreEditor(activeFileRight) && !isBrowserTab(activeFileRight) && !isPdfPreviewFile(activeFileRight)" class="pane-content">
                    <MarkdownPreview
                      v-if="isMarkdownTab(activeFileRight)"
                      :content="activeFileRight.content"
                      :file="activeFileRight"
                    />
                    <!-- 纯文本轻量编辑器：见左窗格同名注释 -->
                    <PlainTextEditor
                      v-else-if="isPlainTextFile(activeFileRight)"
                      :key="'ptx-right-' + activeFileRight.id"
                      :ref="el => setPlainTextRef('right', el)"
                      :file="activeFileRight"
                      :project-id="tabProjectId(activeFileRight)"
                      :review="activeFileRight.review || null"
                      @review-submit="onPlanReviewSubmit"
                      @review-state="onPlanReviewState"
                    />
                    <DocDiffViewer
                      v-else-if="isDiffTab(activeFileRight)"
                      :key="activeFileRight.id"
                      :source-id="activeFileRight.diffSource.id"
                      :target-id="activeFileRight.diffTarget.id"
                      :source-name="activeFileRight.diffSource.name"
                      :target-name="activeFileRight.diffTarget.name"
                    />
                    <VersionCompareTab
                      v-else-if="isVersionCompareTab(activeFileRight)"
                      :key="activeFileRight.id"
                      :compare-spec="activeFileRight.compareSpec"
                    />
                    <MergeReviewTab
                      v-else-if="isMergeReviewTab(activeFileRight)"
                      :key="activeFileRight.id"
                      :merge-spec="activeFileRight.mergeSpec"
                      @close-tab="closeMergeReviewTab(activeFileRight)"
                      @open-version-compare="onVersionCompareFile($event)"
                    />
                    <DocDiffViewer
                      v-else-if="isVersionTextDiffTab(activeFileRight)"
                      :key="activeFileRight.id"
                      :version-spec="activeFileRight.versionSpec"
                    />
                    <MessageCenterPane v-else-if="activeFileRight.tabType === 'message-center'" :current-project-id="projectId" :active-file-ids="messageActiveFileIds" :initial-conversation-id="activeFileRight.messageFocus || ''" :initial-notice-id="activeFileRight.noticeFocus || ''" :view-state="activeFileRight" :start-where-needed="!!activeFileRight.messageStartWhereNeeded" :open-assignments="openAssignmentsList" :account-linked="accountConnected" :open-target="openMessageTarget" :invite-project="inviteMessageProject" :open-projects="openProjectsPane" />
                    <DdClientWorkspace v-else-if="activeFileRight.tabType === 'dd-client'" :navigation-target="activeFileRight.ddClientTarget || null" />
                    <ClientAgentBuilder v-else-if="activeFileRight.tabType === 'client-agent'" :project-id="projectId" />
                    <VaultWorkspace v-else-if="activeFileRight.tabType === 'vault'" :navigation-target="activeFileRight.vaultTarget || null" />
                    <AssistantWorkspace v-else-if="activeFileRight.tabType === 'assistant'" ref="assistantRight" :key="activeFileRight.id" :tab="activeFileRight" :state="assistantState" />
                    <DdRequestEditor
                      v-else-if="isDdRequest(activeFileRight)"
                      :key="activeFileRight.id"
                      :request-id="activeFileRight.requestId"
                      :focus-item-id="activeFileRight.focusItemId"
                      :remote-signal="ddRequestSignals[String(activeFileRight.requestId)]"
                      :project-id="projectId"
                      :client-view="isClientView"
                      :can-write="canWriteProject"
                      @changed="onDdRequestChanged"
                      @deleted="onDdRequestDeleted"
                      @invite-client="openInviteClient"
                      @reload-files="onVersionReloadFiles"
                      @open-file="openFile"
                    />
                    <MarketDetailPane
                      v-else-if="activeFileRight.tabType === 'market-detail'"
                      :key="activeFileRight.id"
                      :spec="activeFileRight.marketSpec"
                      @open-url="openBrowserTab($event)"
                      @title-change="onMarketDetailTitleChange(activeFileRight, $event)"
                    />
                    <!-- 核查表整宽标签（dev-board#2460）：AI 面板核查表「在标签页中打开」的落点 -->
                    <FileCheckGrid
                      v-else-if="activeFileRight.tabType === 'file-check'"
                      :key="activeFileRight.id"
                      :table="activeFileRight.fileCheck"
                      @open-file="activeFileRight.matter ? openMatterFile(activeFileRight.matter, { name: $event.name, fileId: $event.fileId }) : handleOpenFileFromChat({ name: $event.name, fileId: $event.fileId })"
                    />
                    <!-- 实体详情标签（dev-board#541）：浮窗上「在新标签页打开」的落点。
                         照 market-detail 那套 tab 形制（单例 id、直接 push 进列表）。 -->
                    <LegalReferencePane
                      v-else-if="activeFileRight.tabType === 'legal-reference'"
                      :key="activeFileRight.id"
                      :reference="activeFileRight.legalReference"
                      @open-url="openBrowserTab($event)"
                    />
                    <InsightEntityDetailPane
                      v-else-if="activeFileRight.tabType === 'insight-entity'"
                      :key="activeFileRight.id"
                      :spec="activeFileRight.entitySpec"
                      :project-id="projectId"
                      @open-url="openBrowserTab($event)"
                      @open-doc-file="openInsightDocFile($event)"
                    />
                    <!-- 「提交历史」标签：见左窗格同名注释 -->
                    <CommitHistoryTab
                      v-else-if="activeFileRight.tabType === 'commit-history'"
                      :key="activeFileRight.id"
                      :project-id="projectId"
                      :focus="activeFileRight.historyFocus || ''"
                      :focus-sha="activeFileRight.historyFocusSha || ''"
                      :focus-token="activeFileRight.historyFocusToken || 0"
                      :cloud-linked="collabLinked"
                      :refresh-token="collabRefreshToken"
                      :cloud="collabCloud"
                      :working="versionUnsaved"
                      @compare-file="onVersionCompareFile"
                      @reload-files="onVersionReloadFiles"
                      @changed="onCollabChanged"
                      @conflict="onCollabConflict"
                      @submit-guide="openSubmitGuide"
                      @queued="onSubmitQueuedOffline"
                    />
                    <!-- 「设置」标签：见左窗格同名注释 -->
                    <!-- 「欢迎」标签（dev-board#1047）：单例，照设置标签的形制。无项目态启动时自动打开，
                         有项目态从菜单「帮助 → 欢迎」打开，两态的 Start / Recent 行为一致。 -->
                    <WelcomePane
                      v-else-if="activeFileRight.tabType === 'welcome'"
                      :key="activeFileRight.id"
                      :current-project-id="hasNamedProject ? projectId : null"
                      :show-on-startup="showWelcomeOnStartup"
                      :components-suggested="optionalComponentsSuggested"
                      :components-with-slides="optionalComponentsWithSlides"
                      :review-count="reviewCount"
                      @open-reviews="openReviewsEntry"
                      @open-components="openSuggestedComponents"
                      @dismiss-components="dismissSuggestedComponents"
                      :catalog-request="welcomeCatalogRequest"
                      @activate-current-project="showCurrentProjectFiles"
                      @project-renamed="onProjectRenamedFromPane"
                      @new-project="onWelcomeNewProject"
                      @open-folder="onWelcomeOpenFolder"
                      @open-file="onWelcomeOpenFile"
                      @open-url="openBrowserTab($event)"
                      @open-client-workspace="openDdClientTab"
                      @update:show-on-startup="setShowWelcomeOnStartup"
                      @start-chat="handleWelcomeStartChat"
                      :first-task-busy="firstTaskBusy"
                      :first-tasks-here="firstTasksHere"
                      @start-first-task="startFirstTask"
                      @quick-create-doc="handleWelcomeQuickCreateDoc"
                      :can-start-recording="permissionUserLoaded && !isClientView && (!hasProject || canWriteProject)"
                      @start-recording="onWelcomeStartRecording"
                    />
                    <!-- 「日程」标签：见左窗格同名注释 -->

                    <TencentMeetingTranscriptPane
                      v-else-if="activeFileRight.tabType === 'tmeet-transcript'"
                      :key="activeFileRight.id"
                      :meeting="activeFileRight.meetingSpec"
                      :project-id="projectId"
                      @generate-minutes="handleTmeetMinutesStart"
                      @generate-todos="handleTmeetTodosStart"
                    />
                    <AdminPane
                      v-else-if="activeFileRight.tabType === 'admin-settings'"
                      :key="activeFileRight.id"
                      embedded
                      :project-id="projectId"
                      :initial-nav="activeFileRight.adminNav || ''"
                      :initial-service="activeFileRight.adminService || ''"
                      @ai-prompt="onPluginQuickAction"
                    />
                    <DrawioEditor
                      v-else-if="isDrawioFile(activeFileRight)"
                      :key="'drawio-' + activeFileRight.id"
                      :ref="el => setDrawioRef('right', el)"
                      :file="activeFileRight"
                      :project-id="tabProjectId(activeFileRight)"
                    />
                    <FilePreview
                      :recording-actions-enabled="!isClientView"
                      @ai-prompt="handleMeetingMinutesStart"
                      v-else
                      :file="activeFileRight"
                      :project-id="activeFileRight.projectId || projectId"
                      :locator="activeFileRight.pendingLocator || null"
                      :show-edit-btn="false"
                      @extracted="onArchiveExtracted"
                      @locator-consumed="onLocatorConsumed"
                    />
                  </view>
                  <!-- patrol 1203-0410: the idle right pane takes a dropped tab (same as its tab bar) and says how to fill it -->
                  <view v-else-if="!activeFileRight" class="pane-empty"
                    @dragover.prevent="onTabDropZoneDragOver('right')"
                    @drop.prevent="onTabDropOnZone($event, 'right')">
                    <image src="/static/iconmark_v2.png" class="empty-state-img" mode="aspectFit" />
                    <text class="empty-text">{{ $t('workbench.rightPaneIdle') }}</text>
                    <text class="empty-sub right-pane-hint">{{ $t('workbenchOps.rightPaneHint') }}</text>
                  </view>
                </view>
              </view>

              <!-- 转 PDF 的进度条（dev-board#2486）：在编辑区内贴底，不占位。外壳常驻，读屏才会念出里面后来出现的文字；
                   按钮用原生 button，uni 的 <button> 编译成 <uni-button>，键盘到不了。 -->
              <view class="pdf-export-recovery-host" role="status" aria-live="polite" aria-atomic="true">
                <view v-if="pdfRecovery" class="restart-recovery pdf-export-recovery">
                  <text class="pdf-export-recovery-text">{{ $t(pdfRecovery.phase === 'failed' ? 'fileTree.pdfResumeFailed' : 'fileTree.pdfConverting', { name: pdfRecovery.name }) }}</text>
                  <component :is="'button'" v-if="pdfRecovery.phase === 'failed'" type="button" class="restart-recovery-action" @click="retryFileTreePdfExport">{{ $t('common.retry') }}</component>
                  <component :is="'button'" type="button" class="restart-recovery-action" @click="cancelFileTreePdfExport">{{ $t('common.cancel') }}</component>
                </view>
              </view>
            </view>

            <!-- 底部常用工具面板（仅占中间工作区宽度；右侧 AI 面板优先完整显示） -->
            <view v-if="showToolsPanel && bottomToolsList.length" class="bottom-panel" ref="bottomPanel" :style="{ height: toolsPanelHeight + 'px' }">
              <view class="bottom-resize-handle" @touchstart="startResize('bottom', $event)" @mousedown="startResize('bottom', $event)"></view>
              <view class="panel-header panel-header-tools">
                <!-- Group: Tabs + Specific Actions -->
                <view class="header-content-left">
                  <view class="panel-tabs awd-style">
                    <!-- tab 可拖到左/右侧栏投放，也可右键选「移到…」（dev-board#180） -->
                    <view
                      v-for="t in bottomToolsList"
                      :key="t.key"
                      class="panel-tab is-movable"
                      :class="{ active: activeToolKey === t.key }"
                      :draggable="true"
                      @tap="switchToolTab(t.key)"
                      @dragstart="onPanelDragStart(t.key, $event)"
                      @dragend="onPanelDragEnd"
                      @contextmenu.prevent.stop="openDockMenu(t.key, $event)"
                    >
                      <text class="panel-tab-label">{{ t.label }}</text>
                      <view class="tab-indicator" v-if="activeToolKey === t.key"></view>
                    </view>
                  </view>

                  <!-- Variable Specific Actions (Moved from VariablePanel) -->
                  <view v-if="activeToolKey === 'variables'" class="tool-actions-group">
                    <view class="tool-action-btn" @tap="handleOpenCreateVariable" :title="$t('workbench.setAsVariable')">
                      <text class="btn-icon">＋</text>
                      <text class="btn-text">{{ $t('workbench.setAsVariable') }}</text>
                    </view>
                    <view class="tool-action-btn" @tap="handleSyncVariable" :title="$t('workbench.sync')">
                      <text class="btn-icon">↻</text>
                      <text class="btn-text">{{ $t('workbench.sync') }}</text>
                    </view>
                  </view>
                </view>

                <!-- Centered Search -->
                <view class="tools-search-centered" v-if="activeToolKey === 'variables' || activeToolKey === 'favorites' || activeToolKey === 'clipboard'">
                  <view class="tools-search-wrap">
                    <input
                      class="tools-search-input"
                      v-model="toolsSearchKeyword"
                      :placeholder="toolsSearchPlaceholder"
                      confirm-type="search"
                    />
                    <view :title="$t('common.clear')" v-if="toolsSearchKeyword" class="tools-search-clear" @tap="toolsSearchKeyword = ''">×</view>
                  </view>
                </view>

                <view class="panel-actions">
                  <view class="icon-btn" :title="$t('workbench.collapse')" @tap="toggleToolsPanel">
                    <text class="tool-icon">×</text>
                  </view>
                </view>
              </view>
              <view class="panel-body">
                <view class="tools-content">
                  <PluginPane
            v-if="activeBottomDynamicPlugin && activeBottomDynamicPlugin.sidebarView"
            :key="activeBottomDynamicPlugin.pluginId + ':' + activeBottomDynamicPlugin.version + ':' + activeBottomDynamicPlugin.sidebarView.id"
            :business-actions="pluginBusinessActions"
            :url="activeBottomDynamicPlugin.sidebarView.url"
            surface="sidebar"
            :plugin-id="activeBottomDynamicPlugin.pluginId"
            :permissions="activeBottomDynamicPlugin.permissions || []"
            :project-id="activeBottomDynamicPlugin.sidebarView.scope === 'global' ? null : projectId"
            :open-project-id="pluginViewProjectId"
            :get-active-editor="getPluginActiveEditor"
            :active-file-ids="messageActiveFileIds"
            :add-file-to-ai="onPluginAddFileToAi"
            :dev-installed="!!activeBottomDynamicPlugin.devInstalled"
            @files-changed="onArchiveExtracted"
          />
                  <VariablePanel
                    v-else-if="activeToolKey === 'variables'"
                    ref="variablePanel"
                    :project-id="projectId"
                    :get-editor="getLibreVariableBridge"
                    :search-keyword="toolsSearchKeyword"
                  />


                </view>
              </view>
            </view>
          </view>

          <!-- 右侧 AI 面板（可拖拽宽度） -->
          <!-- 客户成员没有这块面板，也没有对话模式：客户的 AI 助手在「客户协作」标签里，与这里无关。 -->
          <!-- 懒挂载 + v-show（v0.49.0 BUG-20）：第一次打开才挂，之后开关只切显隐。
               原来整块挂在 v-if="showAiPanel" 上，关一下右栏就把 ChatInterface 连同
               当前会话、消息和进行中的流一起卸掉，再打开是空白新对话。 -->
          <view
            v-if="aiPanelMounted && !isClientView && (hasProject || activeRightDynamicPlugin)"
            v-show="showAiPanel"
            ref="aiPanel"
            class="side-panel side-panel-ai"
            :class="{ 'as-overlay': aiPanelOverlay && showAiPanel }"
            :style="[{ width: aiPanelShownWidth + 'px' }, firmShare('main')]"
            data-column="main"
            @pointerdown="firmFrontKey = null" @focusin="firmFrontKey = null"
            @dragover.prevent="handleAiDragOver"
            @dragleave="handleAiDragLeave"
            @drop="handleAiDrop"
          >
            <!-- 右侧 dock 的 tab 条（dev-board#180）：只有真有面板被停到右侧时才渲染，
                 平时右侧仍然只有 AI 对话本体，零视觉回归。
                 问题 12：「依据」只认 Word 文稿，原来没打开文稿时整条 tab 条消失、AI 头部随开关文档
                 上下跳；现在按全部面板排（rightDockTabs），不可用的「依据」显示禁用态，Word/PPT/Excel/PDF
                 打开时 tab 条一致。 -->
            <view v-if="rightDockTabs.length && !(isFirmMode && rightPaneKey === 'ai')" class="right-dock-tabs">
              <view
                v-if="hasProject"
                class="right-dock-tab"
                :class="{ active: rightPaneKey === 'ai' }"
                @tap="switchRightPane('ai')"
              >
                <text class="right-dock-tab-text">{{ isFirmMode ? (currentConversationTitle || $t('workbench.chatMode.newChat')) : $t('workbench.aiAssistant') }}</text>
              </view>
              <view
                v-for="p in rightDockTabs"
                :key="p.key"
                class="right-dock-tab"
                :class="{ active: rightPaneKey === p.key, 'is-disabled': p.disabled, 'is-movable': !p.disabled }"
                :title="p.disabled ? $t('workbench.insightNeedsDoc') : null"
                :aria-disabled="p.disabled ? 'true' : null"
                :draggable="!p.disabled"
                @tap="!p.disabled && switchRightPane(p.key)"
                @dragstart="onPanelDragStart(p.key, $event)"
                @dragend="onPanelDragEnd"
                @contextmenu.prevent.stop="!p.disabled && openDockMenu(p.key, $event)"
              >
                <text>{{ p.label }}</text>
              </view>
            </view>

            <view v-if="firstTask && (firstTask.done || firstTask.failed) && rightPaneKey === 'ai' && !showAssignmentsDrawer" class="first-task-next" role="status">
              <component v-if="firstTask.done" :is="'button'" type="button" class="first-task-next-go" @click="startOwnTask">{{ $t(firstTask.kind === 'law' ? 'welcome.firstNextQuestion' : 'welcome.firstNextFile') }}</component>
              <text v-else class="first-task-next-title">{{ $t('welcome.firstTitle') }}</text>
              <component :is="'button'" type="button" class="first-task-next-close" :title="$t('welcome.firstClose')" :aria-label="$t('welcome.firstClose')" @click="endFirstTask">×</component>
              <view v-if="firstTask.left.length" class="first-task-next-more">
                <component :is="'button'" v-for="kind in firstTask.left" :key="kind" type="button" class="first-task-next-other" :data-first-task="kind" :disabled="firstTaskBusy" @click="startFirstTask(kind)">{{ $t(firstTaskLabels[kind]) }}</component>
              </view>
            </view>

            <!-- ChatInterface Integration -->
            <!-- Note: We leverage ChatInterface for the entire panel content. -->
            <!-- Resize handle is still here in the outer container scope -->
            <!-- v-show 不是 v-if：AI 面板挂在 v-if 上时切走一次会丢掉整段会话状态，
                 $refs.chatInterface 也会消失（resolveChatInterface 靠它）。 -->
            <!-- 复审 F11-4：交办列表铺满时，下面的对话整块 inert，Tab 进不去、按不到被盖住的确认按钮；关掉即恢复。
                 写成 '' / null：Chromium 走 el.inert 属性，'' 为真、null 为假；没有该属性的环境走特性，null 即移除 -->
            <view class="right-dock-body" v-show="rightPaneKey === 'ai'" :inert="showAssignmentsDrawer && assignmentsAvailable ? '' : null">
              <ChatInterface
                v-if="hasProject"
                ref="chatInterface"
                :carry-draft-on-leave="isScratchWorkspace || carryDraftToMatter"
                :pane="isFirmMode ? 'main' : ''"
                :can-split="firmCanSplit"
                :more-links="firmMoreLinks"
                :visible="showAiPanel && rightPaneKey === 'ai'"
                :onVnodeMounted="notifyRestartRecovery"
                :project-id="String(projectId)"
                :project-name="isLooseWorkspace ? $t('workbench.looseFiles') : project.name"
                :conversation-title="currentConversationTitle"
                :recent-history="chatHistoryList.slice(0, 3)"
                :history-badge="historyBadge"
                :assignments-available="assignmentsAvailable"
                :assignments-open="showAssignmentsDrawer"
                :assignments-running="assignmentsRunning"
                :assignments-summary="assignmentsSummary"
                :assignments-waiting="assignmentWaitingText(assignmentsWaiting)"
                :assignments-activity="assignmentsActivity"
                :active-tab="currentActiveTab"
                :active-tab-pane="focusedPane"
                :assistant-file-open="assistantFileOpen"
                :active-selection="activeSelection"
                :drag-active="dragOverAiPanel"
                :flush-active-document="flushActiveDocumentForChat"
                :read-active-pointer="readActivePointerForChat"
                :external-read-only="pluginReadOnlyLabel"
                @fork-conversation="forkPluginConversation"
                @fork-from-message="branchConversationFromMessage"
                @split="addFirmPane()"
                @open-link="openFirmLink"
                @close="toggleAiPanel"
                @toggle-history="toggleHistoryDrawer"
                @toggle-assignments="toggleAssignmentsDrawer"
                @conversation-changed="onChatConversationChanged"
                @new-chat="startNewChat"
                :conversation-opening="chatOpening"
                @load-history="loadHistoryChat"
                @message-action="handleChatInterfaceAction"
                @client-action="handleClientAction"
                @refresh-history="fetchChatHistory"
                @menu-state="pushMenuState(); noteFirstTaskProgress(); noteAiFilesDone()"
                @artifact-open-tab="handleArtifactOpenTab"
                @open-file="handleOpenFileFromChat"
                @files-imported="onChatFilesImported"
                @open-review-tab="handleOpenPlanReviewTab"
                @open-settings="openSettingsTab"
                @manage-skills="goToPluginMarket"
                @transcribe-audio="onTranscribeAudio"
              >
                <template v-if="isFirmMode" #title>
                  <FirmChatTabs :tabs="firmChatTabs" :aside="!!firmFrontPane" @select="id => loadHistoryChat({ conversationId: id })" @close="closeFirmTab" @new="startFirmChat(null)" @drag-tab="$refs.firmTabDrop?.track('main', $event)" />
                </template>
                <template v-if="isFirmMode" #home-lead>
                  <FirmStart :projects="switcherProjects" :project-id="projectId" :scratch="isScratchWorkspace" @pick="moveFirmDraft" @new-file="handleChatSidebarCreateDoc('docx')" @new-page="openBrowserTab()" />
                </template>
              </ChatInterface>
            </view>

            <!-- 停靠到右侧的面板：一个 key 一条显式分支（加新面板照此加一条，
                 见 config/panelRegistry.js 顶部的步骤清单）。
                 链头是 v-if 而不是接着上面那块的 v-else-if——上面那块挂的是 v-show，
                 v-else-if 挨着它会得到「v-else/v-else-if has no adjacent v-if」编译错。 -->

            <PluginPane
            v-if="activeRightDynamicPlugin && activeRightDynamicPlugin.sidebarView"
              :key="activeRightDynamicPlugin.pluginId + ':' + activeRightDynamicPlugin.version + ':' + activeRightDynamicPlugin.sidebarView.id"
            :business-actions="pluginBusinessActions"
            :url="activeRightDynamicPlugin.sidebarView.url"
            surface="sidebar"
            :plugin-id="activeRightDynamicPlugin.pluginId"
            :permissions="activeRightDynamicPlugin.permissions || []"
            :project-id="activeRightDynamicPlugin.sidebarView.scope === 'global' ? null : projectId"
            :open-project-id="pluginViewProjectId"
            :get-active-editor="getPluginActiveEditor"
            :active-file-ids="messageActiveFileIds"
            :add-file-to-ai="onPluginAddFileToAi"
            :dev-installed="!!activeRightDynamicPlugin.devInstalled"
            @files-changed="onArchiveExtracted"
          />
            <view v-else-if="rightPaneKey === 'variables'" class="right-dock-body dock-tool-pane">
              <view class="dock-tool-head">
                <input class="dock-tool-search" v-model="toolsSearchKeyword" :placeholder="$t('workbench.searchVariables')" confirm-type="search" />
                <view class="dock-tool-btn" :title="$t('workbench.setAsVariable')" @tap="handleOpenCreateVariable"><text>＋</text></view>
                <view class="dock-tool-btn" :title="$t('workbench.sync')" @tap="handleSyncVariable"><text>↻</text></view>
              </view>
              <view class="dock-tool-body">
                <VariablePanel
                  ref="variablePanel"
                  :project-id="projectId"
                  :get-editor="getLibreVariableBridge"
                  :search-keyword="toolsSearchKeyword"
                />
              </view>
            </view>


            <!-- 依据（dev-board#182）：默认就停在右侧——它要和正文并排看。 -->


            <view class="side-resize-handle" @touchstart="startResize('right', $event)" @mousedown="startResize('right', $event)"></view>

            <!-- History Drawer (Outside ChatInterface so it can overlay? Or ChatInterface handles it? ChatInterface has header but no drawer content? -->
            <!-- Update: The ChatInterface component I wrote DOES NOT contain the drawer content, it just emits toggle-history. -->
            <!-- The original logic had a dropdown-panel. I should perhaps keep the drawer logic here OR move it to ChatInterface. -->
            <!-- The user requirement was to 'upgrade UI'. -->
            <!-- ChatInterface.vue implementation: -->
            <!-- It has @tap="$emit('toggle-history')". -->
            <!-- It doesn't have the drawer markup. -->
            <!-- So I need to keep the History Drawer (dropdown) here, assuming they are positioned ok. -->

            <!-- 3. History Dropdown (Unified style) -->
            <view v-if="showHistoryDrawer" class="ai-dropdown-panel awd-float" @tap.stop>
                <view class="menu-item header">{{ $t('workbench.historyConversations') }}</view>
                <!-- 过滤框（dev-board#796）：纯前端，列表本来就全量在 chatHistoryList 里。
                     案子跑上几十轮之后只靠自动起的标题和时间根本认不出来是哪一次。 -->
                <view v-if="!loadingHistory && chatHistoryList.length > 0" class="history-filter-row" @tap.stop>
                    <input
                        v-model="historyFilter"
                        class="history-filter-input"
                        type="text"
                        :maxlength="60"
                        :placeholder="$t('workbench.historyFilterPlaceholder')"
                    />
                    <text :title="$t('common.clear')" v-if="historyFilter" class="history-filter-clear" @tap.stop="historyFilter = ''">×</text>
                </view>
                <scroll-view scroll-y class="drawer-list" style="max-height: 350px;">
                    <view v-if="loadingHistory" class="menu-item" style="color:var(--awd-text-3);">{{ $t('workbench.loadingText') }}</view>
                    <view v-else-if="chatHistoryList.length === 0" class="menu-item" style="color:var(--awd-text-3);">{{ $t('workbench.noHistory') }}</view>
                    <view v-else-if="filteredChatHistoryList.length === 0" class="menu-item" style="color:var(--awd-text-3);">{{ $t('workbench.historyFilterEmpty') }}</view>
                    <view v-else v-for="chat in filteredChatHistoryList" :key="chat.id" class="menu-item conv-row" @tap="loadHistoryChat(chat)">
                        <view v-if="convDotClass(chat)" class="conv-dot" :class="convDotClass(chat)"></view>
                        <view style="flex:1; overflow:hidden;">
                            <view style="display:flex; align-items:center; gap:6px; margin-bottom:2px;">
                                <!-- 行内重命名。uni 的 v-model 有 100ms 节流，打完字立刻点保存会丢改动，
                                     所以提交时优先读 confirm 事件自带的值（同 AgentInbox 的取值口径）。 -->
                                <input
                                    v-if="renamingConversationId === chat.conversationId"
                                    v-model="renameDraft"
                                    class="conv-rename-input"
                                    type="text"
                                    :maxlength="60"
                                    :focus="true"
                                    @tap.stop
                                    @confirm="commitRenameConversation(chat, $event)"
                                    @blur="commitRenameConversation(chat, $event)"
                                />
                                <text v-else-if="chat.pinned" class="conv-pin-mark">{{ $t('workbench.conversationPinnedMark') }}</text>
                                <text v-if="renamingConversationId !== chat.conversationId" class="item-title" style="font-size:13px; color:var(--awd-text); overflow:hidden; text-overflow:ellipsis; white-space:nowrap;">{{ chat.title || $t('workbench.unnamedConversation') }}</text>
                                <!-- 插件镜像会话来源角标（dev-board#298） -->
                                <text v-if="chat.sourceChannel && renamingConversationId !== chat.conversationId" class="conv-source-chip">{{ convSourceLabel(chat) }}</text>
                                <!-- 「从此分叉」产物的来源角标（dev-board#779 K18）。与来源角标一样，
                                     行内重命名时让位给输入框，否则窄行里输入框会被挤没。 -->
                                <text v-if="chat.parentConversationId && renamingConversationId !== chat.conversationId" class="conv-source-chip">{{ convBranchLabel(chat) }}</text>
                            </view>
                            <text class="item-preview" style="display:block; font-size:11px; color:var(--awd-text-3); white-space:nowrap; overflow:hidden; text-overflow:ellipsis;">{{ chat.lastMessage }}</text>
                        </view>
                        <!-- 行内操作收进常驻的「⋯」（平时淡显、行悬停提亮），点开才是重命名 / 置顶 / 删除（dev-board#796）。
                             @tap.stop 是硬要求：整行点击就是打开会话，不拦住的话点「⋯」会先把它打开一遍。 -->
                        <text v-if="renamingConversationId !== chat.conversationId" class="conv-more" role="button" :title="$t('workbench.conversationMore')" :aria-label="$t('workbench.conversationMore')" @tap.stop="openConvMenu(chat, $event)">⋯</text>
                        <view style="display:flex; flex-direction:column; align-items:flex-end; margin-left:8px; flex-shrink:0;">
                            <text class="item-time" style="font-size:var(--awd-panel-fs-sec); color:var(--awd-text-3);">{{ formatTime(chat.updatedAt) }}</text>
                            <text v-if="convStatusLabel(chat)" class="conv-status-label" :class="convDotClass(chat)">{{ convStatusLabel(chat) }}</text>
                        </view>
                    </view>
                </scroll-view>
            </view>
            <view v-if="showHistoryDrawer" class="dropdown-fixed-mask" @tap.stop="toggleHistoryDrawer"></view>
            <!-- 交办列表（dev-board#2509）：与历史下拉同一种浮层，仅桌面端正式项目 -->
            <!-- 拍摄走查 F3：交办是管理列表，打开时铺满 AI 面板头部以下（列表在上、下面是空白），不露出下面的对话；
                 对话只是被盖住、没有卸载，关掉后原样回来（滚动位置不变） -->
            <view v-if="showAssignmentsDrawer && assignmentsAvailable" class="ai-dropdown-panel is-sheet" @tap.stop>
                <AssignmentsPanel :project-id="String(projectId)" can-open-assistant @open-assistant="openAssistantTab($event, { page: 'assignments' })" @close="showAssignmentsDrawer = false" @open-entry="openAssignmentEntry" @start-in-chat="startAssignmentInChat" />
            </view>
            <view v-if="showAssignmentsDrawer && assignmentsAvailable" class="dropdown-fixed-mask" @tap.stop="showAssignmentsDrawer = false"></view>
          </view>
          <!-- 事务所：并排开着的另外几条对话。看助理、换布局时只藏不卸载，写了一半的话还在 -->
          <view
            v-for="pane in firmPanes" v-show="firmPanesShown" :key="pane.key"
            class="firm-pane-col" :class="{ 'is-drop': firmDropPane === pane.key }" :data-column="pane.key" :style="firmShare(pane.key)"
            @pointerdown="firmFrontKey = pane.key" @focusin="firmFrontKey = pane.key"
            @dragover.prevent="firmDropPane = pane.key" @dragleave="firmDropPane = null" @drop="onFirmPaneDrop(pane, $event)"
          >
            <FirmSeam @start="startFirmDrag(pane.key)" @move="moveFirmDrag" @end="endFirmDrag" @reset="resetFirmWidth(pane.key)" />
            <FirmChatPane
              :ref="(el) => setFirmPane(pane.key, el)"
              :project-id="pane.matter ? pane.matter.id : String(projectId)"
              :matter="pane.matter || null"
              :other-matter="pane.matter ? pane.matter.name || $t('workbench.firm.otherMatter') : ''"
              :more-links="firmPaneLinks(pane)"
              :conversation-id="pane.conversationId"
              :draft="pane.draft"
              :title="firmPaneTitle(pane)"
              :tabs="firmPaneTabs(pane)"
              :aside="firmFrontKey !== pane.key"
              :visible="firmPanesShown"
              :project-name="pane.matter ? pane.matter.name : isLooseWorkspace ? $t('workbench.looseFiles') : project.name"
              :can-split="firmCanSplit"
              :active-tab="pane.matter ? firmMatterTabs[pane.matter.id] || null : currentActiveTab"
              :active-tab-pane="firmPaneSide(pane)"
              :assistant-file-open="!pane.matter && assistantFileOpen"
              :active-selection="pane.matter ? firmMatterSelections[pane.matter.id] || null : activeSelection"
              :drag-active="firmDropPane === pane.key"
              :flush-active-document="(fileId, options) => flushFirmPaneDocument(pane, fileId, options)"
              :read-active-pointer="fileId => readFirmPanePointer(pane, fileId)"
              :external-read-only="firmPaneReadOnly(pane)"
              @conversation="onFirmPaneConversation(pane, $event)"
              @draft-back="pane.draft = null"
              @select-tab="pickFirmPaneTab(pane, $event)"
              @close-tab="closeFirmPaneTab(pane, $event)"
              @drag-tab="$refs.firmTabDrop?.track(pane.key, $event)"
              @split="splitFirmPane(pane)"
              @open-link="openFirmPaneLink(pane, $event)"
              @close="closeFirmPane(pane)"
              @fork-conversation="forkPluginConversation(pane)"
              @fork-from-message="branchConversationFromMessage($event, pane)"
              @load-history="openFirmConversation({ projectId: pane.matter ? pane.matter.id : projectId, conversationId: $event.conversationId })"
              @message-action="onFirmPaneMessage(pane, $event)"
              @client-action="handleFirmPaneAction(pane, $event)"
              @refresh-history="refreshFirmPane(pane)"
              @menu-state="noteAiFilesDone()"
              @artifact-open-tab="handleArtifactOpenTab"
              @open-file="openFirmPaneFile(pane, $event)"
              @files-imported="onChatFilesImported"
              @open-review-tab="pane.matter ? openFirmPaneFile(pane, $event) : handleOpenPlanReviewTab($event)"
              @open-settings="openSettingsTab"
              @manage-skills="goToPluginMarket"
              @transcribe-audio="onFirmPaneTranscribe(pane, $event)"
            />
          </view>
        </view>
      </view>

      <FirmTabDrop v-if="isFirmMode" ref="firmTabDrop" :can-split="firmCanSplit" :matter-of="firmColumnMatter" @drop-tab="dropFirmTab" />

      <!-- AI 导出为 Word 对话框 -->
      <VaultSaveDialog
        :visible="vaultSave.visible"
        :default-name="vaultSave.name"
        :source="vaultSave.source"
        @close="vaultSave = { visible: false, name: '', source: null }"
        @saved="onVaultSaved"
        @view="onVaultSavedView"
      />
      <view v-awd-modal="closeExportDialog" v-if="showExportDialog" class="form-dialog-mask awd-scrim" @tap="closeExportDialog">
        <view class="folder-modal" @tap.stop>
          <view class="form-dialog-header">
            <text class="form-dialog-title">{{ $t('workbench.exportWordTitle') }}</text>
            <text class="form-dialog-subtitle">{{ $t('workbench.exportWordSubtitle') }}</text>
          </view>
          <view class="folder-body">
            <view class="form-dialog-row">
              <text class="form-dialog-label">{{ $t('workbench.fileNameLabel') }}</text>
              <input
                v-model="exportFileName"
                class="dialog-input"
                :placeholder="$t('workbench.exportFileNamePlaceholder')"
              />
            </view>
            <view class="form-dialog-row export-folder-label-row">
              <text class="form-dialog-label">{{ $t('workbench.saveLocationLabel') }}</text>
            </view>
            <scroll-view class="export-folder-list" scroll-y>
              <view
                class="folder-item root-folder"
                :class="{ active: exportTargetParentId === null }"
                @tap="selectExportFolder(null)"
              >
                <svg class="folder-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                  <path v-for="(d, gi) in GLYPHS.folder" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
                </svg>
                <text class="folder-name">{{ $t('workbench.rootFolder') }}</text>
              </view>
              <view
                v-for="folder in exportFolderTree"
                :key="folder.id"
                class="folder-item"
                :class="{ active: exportTargetParentId === folder.id }"
                @tap="selectExportFolder(folder.id)"
              >
                <view
                  class="folder-indent"
                  :style="{ width: (folder.level * 24) + 'rpx' }"
                ></view>
                <svg class="folder-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                  <path v-for="(d, gi) in GLYPHS.folderOpen" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
                </svg>
                <text class="folder-name">{{ folder.name }}</text>
              </view>
              <view v-if="!exportFolderTree.length" class="empty-tip">
                <text>{{ $t('workbench.noOtherFolders') }}</text>
              </view>
            </scroll-view>
          </view>
          <view class="form-dialog-footer">
            <view class="form-dialog-btn form-dialog-btn-secondary" @tap="closeExportDialog">
              {{ $t('common.cancel') }}
            </view>
            <view
              class="form-dialog-btn form-dialog-btn-primary"
              :class="{ 'form-dialog-btn-disabled': exportLoading || !exportFileName.trim() }"
              @tap="!exportLoading && exportFileName.trim() && confirmExportWord()"
            >
              {{ exportLoading ? $t('workbench.exporting') : $t('workbench.confirmExport') }}
            </view>
          </view>
        </view>
      </view>

      <QuickLookDialog
        v-if="quickLookFile"
        :file="quickLookFile"
        :project-id="projectId"
        :render-slides="libreOfficePreferred ? renderSlidesForPreview : null"
        @close="closeQuickLook"
        @navigate="navigateQuickLook"
        @open="handleFileTreeOpen(quickLookFile)"
        @extracted="onArchiveExtracted"
      />
      <!-- 图片预览（剪贴板等）：桌面端 BrowserView 盖 DOM，须走 desktopOverlayActive 守卫 -->
      <view v-awd-modal="closeImagePreview" v-if="imagePreviewUrl" class="image-preview-mask" @tap="closeImagePreview">
        <image class="image-preview-img" :src="imagePreviewUrl" mode="aspectFit"></image>
        <view :title="$t('common.close')" class="image-preview-close" @tap.stop="closeImagePreview">✕</view>
      </view>

      <!-- Screenshot Save Dialog -->
      <view v-awd-modal="closeScreenshotSaveDialog" v-if="showScreenshotSaveDialog" class="form-dialog-mask awd-scrim" @tap="closeScreenshotSaveDialog">
        <view class="folder-modal" @tap.stop>
          <view class="form-dialog-header">
            <text class="form-dialog-title">{{ $t('workbench.saveScreenshotTitle') }}</text>
          </view>
          <view class="folder-content">
            <view class="form-dialog-row">
              <text class="form-dialog-label">{{ $t('workbench.fileNameLabel') }}</text>
              <input
                v-model="screenshotSaveName"
                class="dialog-input"
                :placeholder="$t('workbench.screenshotNamePlaceholder')"
              />
            </view>
            <view class="form-dialog-row export-folder-label-row">
              <text class="form-dialog-label">{{ $t('workbench.saveLocationLabel') }}</text>
            </view>
            <scroll-view scroll-y class="folder-tree-list">
              <view
                class="folder-item root-folder"
                :class="{ active: screenshotSaveParentId === null }"
                @tap="selectScreenshotFolder(null)"
              >
                <svg class="folder-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                  <path v-for="(d, gi) in GLYPHS.folderOpen" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
                </svg>
                <text class="folder-name">{{ $t('workbench.rootFolder') }}</text>
                <view v-if="!screenshotSaveParentId" class="check-icon">✓</view>
              </view>
              <template v-for="folder in screenshotFolderTree">
                  <view
                    v-if="isFolderVisible(folder)"
                    :key="folder.id"
                    class="folder-item"
                    :class="{ active: screenshotSaveParentId === folder.id }"
                    @tap="selectScreenshotFolder(folder.id)"
                  >
                    <!-- Indent -->
                    <view class="folder-indent" :style="{ width: (folder.level * 20) + 'px' }"></view>

                    <!-- Toggle Arrow -->
                    <view
                        class="folder-toggle"
                        @tap.stop="toggleExportFolder(folder)"
                        :style="{ visibility: (folder.children && folder.children.length) ? 'visible' : 'hidden' }"
                    >
                        <text :class="folder.expanded ? 'arrow-down' : 'arrow-right'">▶</text>
                    </view>

                    <svg class="folder-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                      <path v-for="(d, gi) in GLYPHS.folder" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
                    </svg>
                    <text class="folder-name">{{ folder.name }}</text>
                    <view v-if="screenshotSaveParentId === folder.id" class="check-icon">✓</view>
                  </view>
              </template>
              <view v-if="!screenshotFolderTree.length" class="empty-tip">
                <text>{{ $t('workbench.noSubfolders') }}</text>
              </view>
            </scroll-view>
          </view>
          <view class="form-dialog-footer">
            <view class="form-dialog-btn form-dialog-btn-secondary" @tap="closeScreenshotSaveDialog">
              {{ $t('common.cancel') }}
            </view>
            <view
              class="form-dialog-btn form-dialog-btn-primary"
              :class="{ 'form-dialog-btn-disabled': screenshotSaveLoading || !screenshotSaveName.trim() }"
              @tap="!screenshotSaveLoading && screenshotSaveName.trim() && confirmSaveScreenshot()"
            >
              {{ screenshotSaveLoading ? $t('workbench.savingText') : $t('workbench.confirmSave') }}
            </view>
          </view>
        </view>
      </view>

      <!-- OCR 截图：全屏浮层（单击或 ESC 退出；框选后出快捷命令条） -->
      <view
        v-if="showOcrOverlay"
        class="ocr-overlay"
      >
        <!-- #ifdef H5 -->
        <image
          v-if="ocrFrameUrl"
          class="ocr-frame-img"
          :src="ocrFrameUrl"
          mode="aspectFit"
          :style="ocrFrameImgStyle"
        />
        <view v-else class="ocr-frame-loading">
          <text>{{ $t('workbench.ocrFetchingFrame') }}</text>
        </view>
        <!-- #endif -->
        <view class="ocr-overlay-hintline">
          <text>{{ $t('workbench.ocrHint') }}</text>
        </view>
        <view class="ocr-frame-shade"></view>
        <view v-if="ocrOverlaySelecting || ocrHasSelection" class="ocr-selection" :style="ocrSelectionStyle"></view>

        <!-- 框选后的快捷命令 -->
        <view
          v-if="ocrActionBar.visible"
          class="ocr-actionbar"
          :style="{ left: ocrActionBar.x + 'px', top: ocrActionBar.y + 'px' }"
          @mousedown.stop
          @mouseup.stop
          @click.stop
          @touchstart.stop
          @touchend.stop
        >
          <view class="ocr-actionbar-row">
            <!-- 移除刷新画面 -->
            <view class="ocr-action" @tap="ocrDoCopy" :class="{ disabled: !ocrText && !ocrImageDataUrl }">{{ OCR_ACTION_LABELS.copy }}</view>
            <view class="ocr-action" @tap="ocrDoOpenSaveDialog">{{ OCR_ACTION_LABELS.download }}</view>
            <view class="ocr-action" @tap="ocrDoFavorite" :class="{ disabled: !ocrImageDataUrl || ocrLoading }">{{ OCR_ACTION_LABELS.favorite }}</view>
            <view class="ocr-action" @tap="ocrDoWebLink" :class="{ disabled: ocrLoading }">{{ OCR_ACTION_LABELS.webLink }}</view>
            <view class="ocr-action primary" @tap="ocrDoRecognize" :class="{ disabled: ocrLoading }">{{ OCR_ACTION_LABELS.recognize }}</view>
          </view>
        </view>
      </view>



      <!-- 文件关联选择弹窗：一个锚点挂了多条底稿位置（EvidenceLink target）且链接不带 t
           时，点击超链接弹出选择：文件名 + 核查方法 + 定位摘要。
           独立一套 filelink-* 类，不复用下面导出/截图对话框共用的 form-dialog-mask/
           folder-modal（那组被三处对话框复用，风险面太大，见样式区注释）。 -->
      <view v-awd-modal="closeFileLinkPicker" v-if="fileLinkPicker.visible" class="filelink-mask awd-scrim" @tap="closeFileLinkPicker">
        <view class="filelink-dialog" @tap.stop>
          <view class="filelink-header">
            <text class="filelink-title">{{ $t('workbench.chooseFileToOpen') }}</text>
          </view>
          <view class="filelink-body">
            <view
              v-for="tg in fileLinkPicker.targets"
              :key="tg.id"
              class="filelink-item"
              @tap="openFileLinkTarget(tg)"
            >
              <svg class="filelink-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                <path v-for="(d, gi) in GLYPHS.doc" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
              </svg>
              <view class="filelink-item-text">
                <text class="filelink-name">{{ tg.file && tg.file.name ? tg.file.name : ('#' + tg.fileId) }}</text>
                <text class="filelink-meta">{{ [evidenceMethodLabel(tg.method), evidenceTargetSummary(tg)].filter(Boolean).join(' · ') }}</text>
              </view>
            </view>
            <view v-if="!fileLinkPicker.targets || fileLinkPicker.targets.length === 0" class="filelink-empty">
              <text>{{ $t('workbench.noLinkedFiles') }}</text>
            </view>
          </view>
          <view class="filelink-footer">
            <view class="filelink-btn filelink-btn-secondary" @tap="closeFileLinkPicker">{{ $t('common.close') }}</view>
          </view>
        </view>
      </view>

      <!-- 网核关联拖拽：全屏透明蒙层接管鼠标事件（避免进入 WPS iframe 后 mousemove 丢失导致“卡住”） -->
      <view v-if="webLinkDrag.active" class="webmark-drag-overlay" @mousedown.stop @mouseup.stop @mousemove.stop>
        <view
          class="webmark-drag-ghost"
          :style="{ left: webLinkDrag.x + 'px', top: webLinkDrag.y + 'px' }"
        >
          <image class="webmark-ghost-img" :src="webLinkDrag.imageDataUrl" mode="aspectFill" />
          <view class="webmark-ghost-badge">{{ $t('workbench.webMark') }}</view>
        </view>
      </view>

      <!-- OCR 结果不再使用弹窗：改为框选后的快捷命令条 -->

      <!-- 采纳等待处理：AdoptConflictDialog 只活在版本面板里，律师一切去别的面板
           （资源管理器、AI……）就什么提示都没有了，而这期间后端停在待裁决状态、
           版本捕获整体关闭。这条固定条是面板之外唯一的提示与入口。 -->
      <view
        v-if="adoptConflictPending && leftPaneKey !== 'version'"
        class="adopt-pending-bar"
      >
        <text class="adopt-pending-text">{{ adoptPendingBarText }}</text>
        <text class="adopt-pending-go" @tap="goHandleAdoptConflict">{{ $t('workbench.goHandle') }}</text>
      </view>

      <!-- C8/C10：只读成员 / 已被移出——文档打开即只读，交稿入口收起；这条说明说清原因和该找谁 -->
      <view v-if="collabMemberBlocked && !collabMemberBarDismissed" class="adopt-pending-bar member-blocked-bar" role="status">
        <text class="adopt-pending-text">{{ collabMemberBarText }}</text>
        <text class="adopt-pending-go" role="button" :aria-label="$t('common.close')" @tap="collabMemberBarDismissed = true">×</text>
      </view>

      <!-- C12：版本里有大文件 / 音视频、而文件云端备份没开：保存时就说，不等交稿 -->
      <view v-if="collabLargeFilesBlocked && !collabMemberBlocked && !largeFilesBarDismissed" class="adopt-pending-bar large-files-bar" role="status">
        <text class="adopt-pending-text">{{ collabLargeFilesText }}</text>
        <text class="adopt-pending-go" @tap="openBackupConsent">{{ $t('version.largeFilesEnableBackup') }}</text>
        <text class="adopt-pending-go" role="button" :aria-label="$t('common.close')" @tap="largeFilesBarDismissed = true">×</text>
      </view>

      <!-- IDE 化 Cmd+P 快速打开 -->
      <QuickOpenPanel
        v-if="quickOpenVisible && hasNamedProject"
        :project-id="projectId"
        @open="onQuickOpenFile"
        @close="quickOpenVisible = false"
      />

      <!-- 命令面板（⌥⌘P）：与菜单栏读同一份命令表 -->
      <TabsPlusMenu ref="tabsPlusMenu" @select="onTabsPlusSelect" />
      <TabContextMenu ref="tabContextMenu" @select="onTabContextSelect" />
      <TabContextMenu ref="matterMenu" @select="onMatterPicked" />
      <CommandPalette
        v-if="commandPaletteVisible"
        @run="onCommandPaletteRun"
        @close="commandPaletteVisible = false"
      />

      <!-- 首次启动的「可选组件」面板（设计 §4.1）：随启动落点从项目列表页搬来，只在无项目态启动时判一次 -->
      <OptionalComponentsDialog
        v-if="showOptionalComponents"
        :app-version="optionalComponentsAppVersion"
        @close="showOptionalComponents = false"
      />

      <!-- 工作台唯一的事项弹窗（dev-board#899）：日程面板、文件树右键「添加事项…」、
           命令「新建事项…」共用。项目锁定为当前项目；写操作走 taskStore，
           保存/删除后面板与徽标靠它的广播自己更新，这里不用重拉。 -->
      <TaskDialog
        :visible="taskDialog.visible"
        :mode="taskDialog.mode"
        :task="taskDialog.task"
        :project-id="hasNamedProject ? projectId : null"
        :projects="taskDialogProjects"
        :preset-file-ids="taskDialog.presetFileIds"
        @open-file="onTaskOpenFile"
        @close="taskDialog.visible = false"
      />

      <!-- 平台 AI 同意已失效（告知改版 / 换账户 / 切站点）：启动时原地征求一次，别等用户提问撞上报错 -->
      <view v-awd-modal="() => (showConsentPrompt = false)" v-if="showConsentPrompt" class="awd-dialog-mask awd-scrim" @tap="showConsentPrompt = false">
        <view class="awd-dialog" @tap.stop>
          <view class="awd-dialog-body">
            <CrossBorderConsentCard bare :site="consentPromptSite" @accepted="showConsentPrompt = false; _consentAskedAfterBlock = false" />
          </view>
          <view class="awd-dialog-footer">
            <button class="awd-btn awd-btn-secondary" @tap="showConsentPrompt = false">{{ $t('onboarding.unlock.consentLater') }}</button>
          </view>
        </view>
      </view>

      <!-- 试用版 / 宽限预警说明弹窗（同一个壳，文案与主按钮随 graceKind 切换） -->
      <view v-awd-modal="() => (showTrialInfo = false)" v-if="showTrialInfo" class="awd-dialog-mask awd-scrim" @tap="showTrialInfo = false">
        <view class="awd-dialog" @tap.stop>
          <view class="awd-dialog-header">
            <text class="awd-dialog-title">{{ graceTitle }}</text>
          </view>
          <view class="awd-dialog-body">
            <text class="awd-dialog-text">{{ graceBody }}</text>
          </view>
          <view class="awd-dialog-footer">
            <button class="awd-btn awd-btn-secondary" @tap="showTrialInfo = false">{{ $t('workbench.gotIt') }}</button>
            <button class="awd-btn awd-btn-primary" @tap="graceAction">{{ graceActionLabel }}</button>
          </view>
        </view>
      </view>

    </view>

    <!-- 面板停靠：右键「移到…」小菜单（保底路径，拖拽只是增强）。dev-board#180 -->
    <view v-if="dockMenu.visible" class="dock-menu-mask" @tap="closeDockMenu" @contextmenu.prevent="closeDockMenu"></view>
    <view
      v-if="dockMenu.visible"
      class="dock-menu awd-float"
      :style="{ left: dockMenu.x + 'px', top: dockMenu.y + 'px' }"
      @tap.stop
    >
      <view v-if="dockMenuTitle" class="dock-menu-title">{{ dockMenuTitle }}</view>
      <view
        v-for="opt in dockMenuOptions"
        :key="opt.dock"
        class="dock-menu-item"
        :class="{ disabled: opt.disabled }"
        @tap="opt.disabled ? null : movePanelToDock(dockMenu.panelKey, opt.dock)"
      >
        <text>{{ opt.label }}</text>
        <text v-if="opt.disabled" class="dock-menu-cur">{{ $t('workbench.dockCurrent') }}</text>
      </view>
      <view v-if="dockMenu.rail" class="dock-menu-item" :class="{ 'dock-menu-sep': dockMenuOptions.length }" @tap="startRailEditFromMenu">
        <text>{{ $t('workbench.railEditMenuItem') }}</text>
      </view>
    </view>

    <!-- 历史对话行的「⋯」菜单：重命名 / 置顶 / 删除（复用右键菜单的样式） -->
    <view v-if="convMenu.visible" class="dock-menu-mask" @tap="closeConvMenu" @contextmenu.prevent="closeConvMenu"></view>
    <view v-if="convMenu.visible" class="dock-menu awd-float" :style="{ left: convMenu.x + 'px', top: convMenu.y + 'px' }" @tap.stop>
      <view class="dock-menu-item" @tap="runConvMenu('rename')"><text>{{ $t('workbench.conversationRename') }}</text></view>
      <view class="dock-menu-item" @tap="runConvMenu('pin')"><text>{{ convMenu.chat && convMenu.chat.pinned ? $t('workbench.conversationUnpin') : $t('workbench.conversationPin') }}</text></view>
      <view class="dock-menu-item conv-menu-danger" @tap="runConvMenu('delete')"><text>{{ $t('workbench.conversationDelete') }}</text></view>
    </view>

    <!-- 面板停靠：拖拽投放高亮层。只在拖拽期间存在，只铺三个 dock 自身的区域
         （编辑器画布是 webview，拖进去根本不会有事件，不用管）。 -->
    <view v-if="draggingPanelKey" class="dock-drop-layer">
      <view
        v-for="z in dockDropZones"
        :key="z.dock"
        class="dock-drop-zone"
        :class="['zone-' + z.dock, { 'is-over': dockDragOver === z.dock }]"
        :style="dockZoneStyle(z.dock)"
        @dragover.prevent="onDockZoneDragOver(z.dock)"
        @dragenter.prevent="onDockZoneDragOver(z.dock)"
        @dragleave="onDockZoneDragLeave(z.dock)"
        @drop.prevent="onDockZoneDrop(z.dock)"
      >
        <text class="dock-drop-label">{{ z.label }}</text>
      </view>
    </view>

    <!-- 「依据」实体浮窗（dev-board#541）：正文里 Cmd/Ctrl 点中实体后贴着点击处弹出。
         挂在页面根节点（不在面板里）——编辑器画布是独立合成层的 <webview>，
         浮层只有在根级 + 高 z-index 才压得住，同 FileTree 的右键菜单。 -->
    <DocumentLinkPreview v-if="documentLinkPreview" :preview="documentLinkPreview"
      @close="closeDocumentLinkPreview" @open="openDocumentLinkAside" />
    <InsightHoverCard
      v-if="insightHover"
      :key="insightHover.key"
      :entity="insightHover.entity"
      :x="insightHover.x"
      :y="insightHover.y"
      :project-id="projectId"
      :initial-detail="insightHover.detail || null"
      @close="closeInsightHoverCard"
      @open-tab="openInsightEntityTab($event)"
      @open-url="openBrowserTab($event)"
      @open-doc-file="openInsightDocFile($event)"
    />

    <!-- 底部状态条（IDE 化：常驻工具入口 + 真实状态信号，等宽字体） -->
    <view class="status-bar" v-if="!isClientView">
      <view
        class="status-more-btn"
        :class="{ active: statusMoreOpen }"
        role="button"
        tabindex="0"
        aria-haspopup="menu"
        :aria-expanded="statusMoreOpen ? 'true' : 'false'"
        :aria-label="statusMoreAriaLabel"
        :title="statusMoreAriaLabel"
        @tap.stop="statusMoreOpen = !statusMoreOpen"
        @keydown="onStatusMoreKey"
      >
        <view v-if="isRecording" class="status-dot recording"></view>
        <view v-else-if="hasNamedProject && versionWorkStatus.enabled && (versionWorkStatus.working || versionWorkStatus.onDraft)" class="status-dot amber"></view>
        <text class="status-more-dots" aria-hidden="true">⋯</text>
        <text class="status-more-label">{{ $t('workbench.moreTools') }}</text>
      </view>
      <view v-if="statusMoreOpen" class="theme-menu status-more-menu" role="menu" :aria-label="statusMoreAriaLabel" @tap.stop @keydown="onStatusMoreKey">
        <view
          v-for="item in statusMoreItems"
          :key="'sbm-' + item.key"
          class="theme-menu-item"
          :class="{ on: item.on }"
          :data-item="item.key"
          role="menuitem"
          tabindex="-1"
          @tap="runStatusMoreItem(item)"
        >
          <view v-if="item.dot" class="status-dot" :class="item.dot"></view>
          <text class="theme-menu-text">{{ item.label }}</text>
        </view>
        <view v-if="dailyDigest" class="theme-menu-item status-more-readonly" role="status">
          <view class="status-dot amber"></view>
          <text class="theme-menu-text">{{ dailyDigest }}</text>
        </view>
      </view>
      <view v-if="statusMoreOpen" class="theme-menu-mask" @tap="statusMoreOpen = false"></view>
      <view
        v-for="t in bottomToolsList"
        :key="'sb-' + t.key"
        class="status-tool"
        :class="{ active: showToolsPanel && activeToolKey === t.key }"
        @tap="openToolFromStatusBar(t.key)"
      >
        <text class="status-tool-label">{{ t.label }}</text>
      </view>
      <view class="status-sep"></view>
      <!-- patrol 20261204-0150: says what is logged and leads to the setting that pauses it -->
      <view v-if="isRecording" class="status-item status-recording status-clickable" role="button" :title="$t(isDesktopApp ? 'workbench.recordingActiveTip' : 'workbenchOps.recordingActiveTipWeb')" :aria-label="$t(isDesktopApp ? 'workbench.recordingActiveTip' : 'workbenchOps.recordingActiveTipWeb')" @tap="openSettingsTab({ nav: 'work_log' })">
        <view class="status-dot recording"></view>
        <text>{{ $t('workbench.recordingActive') }}</text>
      </view>
      <view v-if="hasNamedProject && versionWorkStatus.enabled && (versionWorkStatus.working || versionWorkStatus.onDraft)" class="status-item status-clickable" @tap="goHandleAdoptConflict">
        <view class="status-dot amber"></view>
        <text>{{ versionWorkStatusLabel }}</text>
      </view>
      <view v-if="collabLinked" class="status-item status-clickable" @tap="openCollab('casefile')">
        <view class="status-dot" :class="collabTone"></view>
        <text>{{ collabStateText }}</text>
      </view>
      <CloudTransferStatus v-if="collabLinked" :project-id="projectId" />
      <BackendHealthStatus />
      <MobileBackupConsent v-if="isDesktopApp" />
      <CloudAiConsentDialog v-if="isDesktopApp" />
      <MobileReceiveStatus v-if="isDesktopApp" :project-id="hasNamedProject ? projectId : null" @received="$refs.fileTree && $refs.fileTree.loadFiles()" />
      <view v-if="dailyDigest" class="status-item status-digest" role="status" :title="dailyDigest">
        <view class="status-dot amber"></view>
        <text class="status-digest-text">{{ dailyDigest }}</text>
      </view>
      <view class="status-spacer"></view>
      <view v-if="activeFileLeft" class="status-item status-file">
        <text>{{ getTabDisplayName(activeFileLeft) }}</text>
      </view>
      <view v-if="splitMode" class="status-item">
        <text>{{ $t('workbench.splitBadge') }}</text>
      </view>
      <view class="status-sep"></view>
      <view class="status-item status-brand">
        <view class="status-dot mint"></view>
        <text>{{ $t('common.productName') }}</text>
      </view>
    </view>
    <ScratchTransferDialog v-if="showScratchTransfer && isScratchWorkspace" :key="projectId" :source-project-id="projectId" :before-copy="prepareScratchCopy" :files="chatWorkspaceFiles.filter(f => !f.isDirectory)" :conversations="chatHistoryList" @close="showScratchTransfer = false" @copied="handleScratchCopied" />
    <MatterArchiveDialog v-if="matterArchiveDialog.visible" :project-id="hasNamedProject ? projectId : null" :matter-name="hasNamedProject ? (project.name || '') : ''" :initial-mode="matterArchiveDialog.mode" :before-export="prepareMatterArchiveExport" @close="matterArchiveDialog.visible = false" />
    <!-- 资源管理器「识别文字」批量进度（tutorial-series#155）：非模态，可取消；贴左下，不压编辑区里的原生网页 -->
    <view v-if="explorerOcr.running" class="explorer-ocr-progress" role="status" aria-live="polite">
      <text class="explorer-ocr-progress-title">{{ explorerOcr.starting ? $t('workbenchOps.ocrStartingEngine') : $t('workbenchOps.ocrProgress', { index: explorerOcr.index + 1, total: explorerOcr.total }) }}</text>
      <text class="explorer-ocr-progress-name">{{ explorerOcr.name }}</text>
      <view class="explorer-ocr-progress-bar"><view class="explorer-ocr-progress-fill" :style="{ width: (explorerOcr.total ? Math.round(explorerOcr.index / explorerOcr.total * 100) : 0) + '%' }"></view></view>
      <component :is="'button'" type="button" class="explorer-ocr-progress-cancel" :disabled="explorerOcr.cancelling" @click="cancelExplorerOcr">{{ explorerOcr.cancelling ? $t('workbenchOps.ocrCancelling') : $t('workbenchOps.ocrCancel') }}</component>
    </view>
  </view>
</template>

<script>
import { personalName } from '@/utils/editorAuthor.js'
import { showLargeFileBackupBlock, OPEN_BACKUP_CONSENT_EVENT } from '@/utils/largeFileBackup.js'
import { errorText } from '@/utils/errorToast.js'
import { revealFailedKey } from '@/utils/windowChrome.js'
import { showActionToast } from '@/utils/toast.js'
import { workerText } from '@/utils/editNotApplied.js'
import { readEditorChatContext } from '@/utils/chatEditorContext.js'
import { unseenMergeNeighborNotices, MERGE_NEIGHBORS_EVENT } from '@/utils/mergeNeighborNotices.js'
import CrossBorderConsentCard from '@/components/account/CrossBorderConsentCard.vue'
import ScratchTransferDialog from '@/components/project-home/ScratchTransferDialog.vue'
import { defineAsyncComponent } from 'vue'
import { registerOpenWorkbench, unregisterOpenWorkbench } from '@/utils/ideOpen.js'
import { resolveLooseWorkspace } from './looseFiles.js'
import { flushDirtyEditors } from './flushDirtyEditors.js'
import { confirmLeaveWithDrafts, leaveAttempt } from '@/components/project-home/profileWrites.js'
import { registerQuitSave, unregisterQuitSave } from '@/utils/desktopQuitGuard.js'
import { claimRestartStartup, createRestartRecovery } from './restartRecovery.js'
import { flushActiveDocument } from './flushActiveDocument.js'
import { isTabVisibleInPane } from './tabVisibility.js'
import { pickActiveContextTab, isContextEligibleTab, isAssistantFileInFront, messageContextFileIds } from './activeTabContext.js'
import { readActiveSelection, readActivePointer } from './activeSelectionContext.js'
import { nativeDataTransfer, captureDroppedFiles, isExternalFileDrag, compatibleDropEffect } from '@/utils/fileTreeExternalDrop.js'
import { consumePluginImDrag } from '@/utils/pluginImDrag.js'
import { addPluginImFileToAi } from '@/utils/pluginImAi.js'
import { saveSensitiveInput } from './sensitiveWorkflow.js'
import LibreOfficeEditor from '@/components/LibreOfficeEditor.vue'
import { host, isDesktopHost } from '@/services/host.js'
import { isQuickstartEditorDegraded, isQuickstartSampleProject } from '@/utils/quickstartNotice.js'
import { AI_CHANGES_WITHDRAWN, createWithdrawalReporter } from '@/utils/aiChangesWithdrawn.js'
import { withdrawChatSuggestions } from '@/services/api.js'
import BrowserPane from '@/components/BrowserPane.vue'
import FileTree from '@/components/FileTree.vue'
import QuickOpenPanel from '@/components/QuickOpenPanel.vue'
import CommandPalette from '@/components/CommandPalette.vue'
import TabsPlusMenu from '@/components/TabsPlusMenu.vue'
import TabContextMenu from '@/components/TabContextMenu.vue'
import AppMenuBar from '@/components/AppMenuBar.vue'
import DesktopUpdateIndicator from '@/components/DesktopUpdateIndicator.vue'
import FilePreview from '@/components/FilePreview.vue'
import PdfPreviewPane from '@/components/PdfPreviewPane.vue'
import QuickLookDialog from '@/components/QuickLookDialog.vue'
import VariablePanel from '@/components/VariablePanel.vue'
import EvidenceMethodBar from '@/components/EvidenceMethodBar.vue'
import FileStagingArea from '@/components/FileStagingArea.vue'
import BuiltinWorkflowEditor from '@/components/BuiltinWorkflowEditor.vue'
import { builtinWorkflowTabMethods } from './builtinWorkflowTab.js'
import PluginPane from '@/components/PluginPane.vue' // Added
import { pluginViews, isGlobalPlugin, hasPluginNavigation, hasPluginPanel, isLegacyThemeGallery } from '@/utils/pluginViews.js'
import { entryViewOf, qualifyingEntries } from '@/utils/hostEntries.js'
import { hostEntries, startHostEntries } from '@/composables/useHostEntries.js'
import PluginGuidePane from '@/components/PluginGuidePane.vue'
import PluginWorkspaceSummary from '@/components/PluginWorkspaceSummary.vue'
import PluginDevPanel from '@/components/PluginDevPanel.vue'
import TencentMeetingTranscriptPane from '@/components/tmeet/TencentMeetingTranscriptPane.vue'
import DrawioEditor from '@/components/DrawioEditor.vue'
import PlainTextEditor from '@/components/PlainTextEditor.vue'
// 插件广场 VS Code 形态：左栏列表面板 + 中栏详情 tab（整页 MarketPane 仅存于 admin 独立页）
import MarketSidebarPanel from '@/components/MarketSidebarPanel.vue'
import { pluginUpdates, startPluginUpdateChecks } from '@/composables/usePluginUpdates.js'
import { startMarketAutoUpdates } from '@/composables/useMarketAutoUpdate.js'
import MarketDetailPane from '@/components/MarketDetailPane.vue'
import ProjectHomePane from '@/components/project-home/ProjectHomePane.vue'
import ProjectNextPane from '@/components/project-home/ProjectNextPane.vue'
import AdminPane from '@/components/admin/AdminPane.vue'
// 正文 Cmd/Ctrl 点中实体后的浮窗 + 它的「在新标签页打开」落点（dev-board#541）。
// 浮窗必须挂在页面根节点才叠得上编辑器 <webview>，所以宿主持有它而不是面板。
import InsightHoverCard from '@/components/InsightHoverCard.vue'
import LegalReferencePane from '@/components/legal/LegalReferencePane.vue'
import FileCheckGrid from '@/components/chat/FileCheckGrid.vue'
import InsightEntityDetailPane from '@/components/InsightEntityDetailPane.vue'
import VersionPanel from '@/components/version/VersionPanel.vue'
import MatterArchiveDialog from '@/components/version/MatterArchiveDialog.vue'
import MergeNeighborNotices from '@/components/version/MergeNeighborNotices.vue'
import CommitHistoryTab from '@/components/version/CommitHistoryTab.vue'
// 异步组件：历史上是为了不把 FullCalendar 拖进工作台主 chunk；dev-board#899 重做后面板
// 已不依赖 FullCalendar，懒加载保留（只有点开「日程」面板的会话才付这份代码的成本）。
import TaskDialog from '@/components/calendar/TaskDialog.vue'
import { taskStore, loadProjectTasks } from '@/utils/taskStore.js'
import { startTaskReminders, todayDigest } from '@/utils/taskReminders.js'
// 日程标签（dev-board#1048）：CalendarPane 带着 FullCalendar，懒加载——只有开过日程标签的会话才付这份成本
import InviteMemberDialog from '@/components/InviteMemberDialog.vue'
import CollabDialog from '@/components/collab/CollabDialog.vue'
import SubmitDraftGuide from '@/components/collab/SubmitDraftGuide.vue'
import { MEMBER_GROUP_LABELS } from '@/config/memberRoles.js'
import { globalOverlayActive, setGlobalOverlay } from '@/utils/overlayState.js'
import { AI_PROMPT_EVENT } from '@/utils/paragraphFormat.js'
import CompareDocDialog from '@/components/CompareDocDialog.vue'
import DocDiffViewer from '@/components/DocDiffViewer.vue'
import VersionCompareTab from '@/components/version/VersionCompareTab.vue'
import MergeReviewTab from '@/components/version/MergeReviewTab.vue'
import MarkdownPreview from '@/components/MarkdownPreview.vue'
import FilePickerDialog from '@/components/FilePickerDialog.vue'

import {
  getProject,
  getPendingAgentRestarts,
  renameProject,
  getFileDetail,
  renameFile,
  createProjectFavorite,
  saveClipboardText,
  saveProjectVariable,
  getProjectVariables,
  getProjectFiles,
  getProjectFilesByIds,
  createFile,
  ensureScratchProject,
  promoteScratchProject,
  exportAiDocx,
  getProjectMembers,
  logActivity,
  inviteClient,
  removeProjectMember,
  getAiHistory,

  getAiConversations,
  searchAiConversations,
  forkAiConversation, // 插件镜像会话「另起分支继续」（dev-board#298）
  renameAiConversation, // 历史下拉的重命名 / 置顶 / 删除（dev-board#796）
  pinAiConversation,
  deleteAiConversation,
  getPlugins, // Added
  resolvePluginEntryUrl,
  getSkills,
  getFileText,
  getVersionStatus, // 版本面板之外也要知道「有没有采纳等待处理」
  endWorkSession,
  promptFeatureNotConfigured, // 功能未配置统一引导（#18 T7）
  getProjectLocalPath, // 在访达中显示（IDE 化）
  getFileLocalPath,
  getMyProjects, // 目录切换器
  deleteProject,
  bindShareholderMeetingConversation, // 股东大会核查：会话绑定
  getAccountStatus,
  getCrossBorderConsent,
  getLicenseStatus, // 试用版/正式版标识（含 accountConnected 组合口径）
  getAccountBalance, // 账户余额 chip（dev-board#187，后端带 TTL 缓存的轻端点）
  getCloudAccountGeneration,
  getCloudStatus, // 协作 chip：这份案卷有没有放进团队案件库、状态如何
  checkCloud, // 协作 chip 的联网刷新（cloudStatus 是不联网的本地快照）
  uploadToCloud, // C11：联网后自动交一次
  getCloudMembers, // 成员堆栈：案卷放进案件库后，同事在库那边的名单本机 /members 里没有
  getCurrentUser as getCurrentUserApi, // 顶栏头像：补一次真实接口，本地缓存只是首屏兜底
  registerMeetingFromFile, // 右键转写：音频文件注册进会议录音面板（dev-board#227）
  getDocInsight, // 「依据」实体索引预取：窗格关着也要能 Cmd 点正文（dev-board#541）
  packInfo,
  optionalComponents, // 首次启动的「可选组件」面板（随启动落点从项目列表页搬来，dev-board#1047）
  // 三方合并：逐份落盘 + 三语境收尾（useDocumentMerge 的依赖，spec §5.2）
  postMergeResolveFile,
  postMergeResolveStructured,
  resolveAdopt,
  resolveCloudMerge,
  resolveSessionEnd,
  getTaskProjectOptions, // ui.openWorkspace({ projectId }): the user's own projects (membership)
  resolveVaultLink, // AI 回答里的团队知识库引用 [[笔记名]] → 真实笔记路径（A3）
  getLocalIdentityStatus, // shell-first launch (dev-board#2055 S2a): the identity check runs once the backend is up
  resolvePluginIconUrl // dev-board#2134: manifest icon fallback for plugins without a host glyph
} from '@/services/api.js'
import { openExternalUrl } from '@/utils/externalLink.js'
import { signOut } from '@/utils/signOut.js'
import { requireAccount, ACCOUNT_CHANGED_EVENT } from '@/utils/requireAccount.js'
import { loadSiteLinks, siteBaseUrl } from '@/utils/siteLinks.js'
import { confirmPaidTranscription } from '@/utils/paidTranscribeGate.js'
import { getCurrentUser, getSessionId } from '@/utils/auth.js'
import { mergeMembers } from '@/utils/mergeMembers.js'
import { remoteAheadText, collabAgeText, COLLAB_FRESH_MS } from '@/utils/collabWording.js'
import { ownerlessText, withoutOwner } from '@/utils/projectHandover.js'
import { versionEntryState } from '@/utils/versionEntryState.js'
import { createVersionExitGuard } from '@/utils/versionExitGuard.js'
import { showSheet, showDialog } from '@/utils/dialog.js'
import { deleteProjectAndTell } from '@/utils/caseLibraryDelete.js'
import { aiBlockedFeatureOn, changeAiAccess } from '@/utils/aiAccess.js'
import AvatarInitial from '@/components/account/AvatarInitial.vue'
import { recordProjectVisit, getRecentProjectIds, syncRecentToMenuFetching } from '@/utils/recentProjects.js'
import { markdownToPlainText } from '@/utils/markdownPlain.js'
import { sourceChannelLabel } from '@/utils/conversationSource.js'
import { FILE_BATCH_ACTIONS, FILE_TREE_QUICK_ACTIONS } from '@/config/fileActions.js'
import {
  DOCKS,
  getMovablePanel,
  isDockAllowed,
  isMovablePanel,
  resolveDock,
  resolveDocks
} from '@/config/panelRegistry.js'
import { OCR_ACTION_LABELS, INTERNAL_LINK_SCHEMES, WPS_INTERNAL_HTTP_LINK_BASE } from '@/config/workbenchActions.js'
import { matchEntityAt } from '@/utils/insightMatch.js'
// 「依据」窗格只对 Writer 能开的文本文档生效（dev-board#182）：解析的是正文段落，
// 表格/演示/PDF 没有可通读的正文。这份清单是 fileOpenTabs.js 里 wpsFormats 的 Writer 子集。
const INSIGHT_DOC_TYPES = ['doc', 'docx', 'docm', 'dot', 'dotx', 'dotm', 'rtf', 'odt', 'wps', 'wpt']
import {
  LEFT_SIDEBAR_PLUGINS,
  VERSION_PLUGIN,
  filterPluginsByEnabledSkills,
  getLeftSidebarPlugin,
  getPluginsForUser,
  migrateLeftPaneKey
} from '@/config/leftSidebarPlugins.js'

import { activityTracker } from '@/utils/activityTracker.js'

import { ICONS as GLYPHS } from '@/config/icons.js'
import { accelHint } from '@/config/commands/index.js'
import { getPluginAvatarUrl, getPluginRailSvgPaths } from '@/config/pluginIcons.js'
import { readLocalMode } from '@/services/accountProfile.js'
import { resolveTrack, TRACK } from '@/utils/memberLookup.js'
import { isSoloLocalProject } from '@/utils/soloLocalProject.js'
import { openFeedbackWidget } from '@/utils/feedbackWidget.js'
import DdFilesPanel from '@/components/DdFilesPanel.vue'
import ShareholderMeetingPanel from '@/components/ShareholderMeetingPanel.vue'
import DdRequestEditor from '@/components/DdRequestEditor.vue'
import DdClientWorkspace from '@/components/dd/DdClientWorkspace.vue'
import { ddClientTabMethods } from './ddClientTab.js'
import ClientAgentBuilder from '@/components/client-agent/ClientAgentBuilder.vue'
import { clientAgentTabMethods, clientAgentBuilderAvailable } from './clientAgentTab.js'
import VaultWorkspace from '@/components/vault/VaultWorkspace.vue'
import VaultSaveDialog from '@/components/vault/VaultSaveDialog.vue'
import AssignmentsPanel from '@/components/assignments/AssignmentsPanel.vue'
import { vaultTabMethods } from './vaultTab.js'
import { vaultNoteNameFromMarkdown, stripLeadingBlankLines } from '@/components/vault/vaultTree.js'
import MessageCenterPane from '@/components/messages/MessageCenterPane.vue'
import { messageCenterTabMethods } from './messageCenterTab.js'
import AssistantsPane from '@/components/assistants/AssistantsPane.vue'
import AssistantWorkspace from '@/components/assistants/AssistantWorkspace.vue'
import AssistantAvatar from '@/components/assistants/AssistantAvatar.vue'
import AssistantFileBar from '@/components/assistants/AssistantFileBar.vue'
import { assistantTabComputed, assistantTabData, assistantTabMethods } from './assistantTab.js'
import * as assistantsApi from '@/services/assistants.js'
import { pollDdClientNotifications } from '@/services/ddClient'
import { getDdNotifications, readDdNotification } from '@/services/ddWorkflow'
import { ddRequestSignals } from '@/utils/ddWorkflow'
import ChatInterface from '@/components/ChatInterface.vue'
import ChatModeSidebar from '@/components/chat/ChatModeSidebar.vue'
import FirmRail from '@/components/firm/FirmRail.vue'
import FirmSidebar from '@/components/firm/FirmSidebar.vue'
import FirmSeam from '@/components/firm/FirmSeam.vue'
import FirmTabDrop from '@/components/firm/FirmTabDrop.vue'
import FirmChatTabs from '@/components/firm/FirmChatTabs.vue'
import FirmStart from '@/components/firm/FirmStart.vue'
import FirmChatPane from '@/components/firm/FirmChatPane.vue'
import FirmFiles from '@/components/firm/FirmFiles.vue'
import { firmWidthComputed, firmWidthData, firmWidthMethods } from './firmWidths.js'
import { firmKeyOf, keyHint, typingKeeps } from './firmKeys.js'
import { firmLayoutComputed, firmLayoutData, firmLayoutMethods } from './firmLayout.js'
import { firmMatterFilesComputed, firmMatterFilesData, firmMatterFilesMethods } from './firmMatterFiles.js'
import { chatOpeningData, chatOpeningMethods } from './chatOpening.js'
import { matterHandoverMethods } from './matterHandover.js'
import {
  STARTUP_ENTRY_MODE_KEY,
  VIEW_MODE_STORAGE_KEY,
  buildCrossProjectContextItem,
  flattenProjectFileTree,
  hasNonWelcomeOpenTabs,
  isScratchProject,
  normalizeViewMode,
  promoteScratchDefaultName,
  resolveInitialViewMode,
  shouldShowChatCanvas,
} from './chatMode.js'
import { panelSwitchingMethods } from './panelSwitching.js'
import explorerRecordingMixin from './explorerRecording.js'
import explorerOcrMixin from './explorerOcr.js'
import firstTaskRunnerMixin from './firstTaskRunner.js'
import aiMadeFilesMixin from './aiMadeFiles.js'
import { menuCommandsMethods } from './menuCommands.js'
import { agentClientActionMethods } from './agentClientActions.js'
import { librePoolMethods } from './librePool.js'
import { fileTreePdfRecoveryMethods } from './fileTreePdfRecovery.js'
import { stagingAreaMethods } from './stagingArea.js'
import { evidenceLinkData, evidenceLinkMethods } from './evidenceLinkActions.js'
import { setEvidenceProjectType } from '@/utils/evidenceTags.js'
import { tabDragSplitMethods } from './tabDragSplit.js'
import { narrowLayoutMethods } from './narrowLayout.js'
import { panelDockingData, panelDockingMethods } from './panelDocking.js'
import { railSortData, railSortMethods } from './railSort.js'
import { HOST_REVIEWS_KEY, reviewsEntryMethods } from './reviewsEntry.js'
import { loadSidebarCollapsed, saveSidebarCollapsed } from './sidebarCollapse.js'
import { loadLastConversation } from '@/utils/lastConversation.js'
import { uniStorage } from '@/utils/uniStorage.js'
import { HIDDEN_SYSTEM_FOLDER_NAMES } from '@/utils/fileTreeBuild.js'
import { themeSwitchData, themeSwitchMethods, themeSwitchComputed } from './themeSwitch.js'
import { headerFoldData, headerFoldComputed, headerFoldMethods } from './headerFold.js'
import { fileOpenTabsMethods } from './fileOpenTabs.js'
import { useDocumentMerge } from '@/composables/useDocumentMerge.js'
import { fetchMergeInputs, buildMergeDraft } from '@/services/mergeDraft.js'
import { clipboardBridgeMethods } from './clipboardBridge.js'
import { ocrActionMethods } from './ocrActions.js'
import { ocrCaptureMethods } from './ocrCapture.js'
import { legalReferenceTabMethods } from './legalReferenceTab.js'
import { fileCheckTabMethods } from './fileCheckTab.js'
import { insightEntityTabMethods } from './insightEntityTab.js'
import { welcomeTabMethods, WELCOME_TAB_ID, loadShowWelcomeOnStartup, saveShowWelcomeOnStartup } from './welcomeTab.js'
import { calendarTabMethods } from './calendarTab.js'
import { projectOverviewPaneData, projectOverviewPaneComputed, projectOverviewPaneMethods } from './projectOverviewPane.js'
import { pluginWorkspaceTabMethods } from './pluginWorkspaceTabs.js'
import { contextPluginOf, shellSideFor, railActiveKey, isContextPaneKey, touchSidePool } from './shellContext.js'
import { loadRailPluginCache, saveRailPluginCache } from './railPluginCache.js'
import { backendWait } from '../launch/shellBoot.js'
// dev-board#2055 S2a: after this long a shell-first launch tells the user it is still starting (lead: ~15 s)
const SHELL_SLOW_START_MS = 15000
import { tmeetTabMethods } from './tmeetTab.js'
import { tabSnapshotMethods, resolveLocalizedTabName, BUILTIN_PLUGIN_LABEL_KEYS } from './tabSnapshot.js'
import { APP_LANGUAGE_EVENT } from '@/utils/appLanguage.js'
import { markdownToSpeechText } from '@/utils/markdownRenderer.js'
import { isPaneAllowedWithoutProject, NO_PROJECT_DEFAULT_PANE, NO_PROJECT_PANE_KEYS, workbenchStorageKey } from './noProjectShell.js'
import WelcomePane from '@/components/welcome/WelcomePane.vue'
import AccountEntry from '@/components/account/AccountEntry.vue'
import LanguagePicker from '@/components/LanguagePicker.vue'
import OptionalComponentsDialog from '@/components/OptionalComponentsDialog.vue'
import MobileReceiveStatus from '@/components/MobileReceiveStatus.vue'
import CloudTransferStatus from '@/components/collab/CloudTransferStatus.vue'
import BackendHealthStatus from '@/components/BackendHealthStatus.vue'
import MobileBackupConsent from '@/components/MobileBackupConsent.vue'
import { HAS_PACKS, IS_DEFAULT_BRAND } from '@/config/brand.js'
import CloudAiConsentDialog from '@/components/account/CloudAiConsentDialog.vue'
import {
  shouldPromptOptionalComponents,
  offeredComponents,
  mergePromptedPackIds,
  PROMPTED_PREF_KEY,
  PROMPTED_PACKS_PREF_KEY,
} from '@/composables/useOptionalComponents.js'
import { documentLinkPreviewMethods } from './documentLinkPreview.js'
import DocumentLinkPreview from '@/components/DocumentLinkPreview.vue'
import { useLitigationGeneration } from '@/composables/useLitigationGeneration.js'
import { companyLabelKey } from '@/config/projectTypes.js'
import { visibleLabelFor } from '@/utils/visibleLabel.js'

// 网页标签保活上限（只在 Web/H5 生效，桌面端保活是 BrowserView 的活，见 leftWebTabs）。
// 为什么要有上限、而桌面端可以不要：从窗口摘下的 BrowserView 会被 Chromium 冻住渲染进程，
// 藏起来的 iframe 不会——它们跟前台页共用同一个渲染进程，定时器照跑、音视频照放。
// 5 = 一件案子同时对着看的参考页大致就这么多；再往后的尾巴是冷的，被淘汰时重新加载
// 也能回到正确的那一页（地址已经跟着导航走了），不会退回默认首页。
const WEB_KEEPALIVE_MAX = 5
// 同意框每次启动只问一次：工作台页面会重建（从设置返回），刚撤回同意的人不该一回来就被再问
let consentCheckedThisRun = false

export default {
  mixins: [explorerRecordingMixin, explorerOcrMixin, firstTaskRunnerMixin, aiMadeFilesMixin],
  setup() {
    return { requestLitigationGeneration: useLitigationGeneration() }
  },
  // 工作台里渲染的组件（协作抽屉、加人弹窗……）要跳出工作台时，也得走同一个出口：
  // 先落盘再 reLaunch。组件拿不到页面实例，只能靠注入（check:nav 钉着）。
  // 要去的是设置页时不用离开：工作台里设置是一个标签（dev-board#582），组件走 openSettingsTab。
  provide() {
    return {
      // 打开时核对挂住的 docx 借隐藏引擎补核对（dev-board#3186）
      borrowHiddenEngine: (opts) => this.borrowLibreRecheckEngine(opts),
      returnHiddenEngine: (handle) => this.returnLibreRecheckEngine(handle),
      openLegalReferenceTab: (reference) => this.openLegalReferenceTab(reference),
      // AI 面板核查表的「在标签页中打开」（dev-board#2460）；跨案件副栏会传入所属 matter 防止串案
      openFileCheckTab: (table, matter = null) => this.openFileCheckTab(table, matter),
      // AI 回答里的团队知识库引用 [[笔记名]]（A3，dev-board#1998）：点开就在知识库标签里打开那篇笔记
      openVaultNote: (target) => this.openVaultLinkFromChat(target, resolveVaultLink),
      // AI 回答里的表格审阅格级引用 [[cell:tableId:fileId:colId|...]]（dev-board#2557）：打开表格审阅并定位到精确行列与出处栏
      openTabularCell: (payload) => {
        if (!payload || !payload.fileId || !payload.colId) return
        if (this.isChatMode) this.chatCanvasOpen = true
        this.openPluginTab('tabular-review')
        this.$nextTick(() => uni.$emit('awd:plugin-sidebar-command', {
          pluginId: 'tabular-review',
          command: 'focus-cell',
          tableId: String(payload.tableId || ''),
          fileId: String(payload.fileId),
          colId: String(payload.colId)
        }))
      },
      // 团队知识库编辑器登记进 _plainTextRefs.vault：切项目 / 退出登录 / 退出应用的 flushDirtyEditors 一并落盘
      registerVaultEditor: (inst) => this.registerVaultEditor(inst),
      // 设置里改知识库位置前先存打开的笔记（同 dev-board#576 切身份先落盘）
      flushVaultEditor: () => this.flushVaultEditor(),
      // 知识库笔记的「打开原文件」（dev-board#2472）：当前项目里直接开；别的项目走 leaveWorkbench 先落盘再跳过去
      openVaultSourceFile: async (fileId, projectId) => {
        if (fileId == null) return
        if (projectId == null || String(projectId) === String(this.projectId)) return this.openPendingLocalFile(Number(fileId))
        return this.leaveWorkbench(`/pages/project-overview/project-overview?id=${encodeURIComponent(projectId)}&openFileId=${encodeURIComponent(fileId)}`)
      },
      // 团队知识库首次引导（dev-board#2007）：设置里「还没有，用 AI 整理」打开知识库标签的引导；
      // 引导完成后的下一步：问 AI 一个用得上知识库的问题、去团队页邀请同事
      openVaultOnboarding: () => {
        if (this.isChatMode) this.chatCanvasOpen = true
        this.openVaultTab({ onboarding: true })
      },
      openTeamSettings: () => this.openSettingsTab({ nav: 'team' }),
      // 助理（dev-board#2588）：左栏列表与助理页共用的宿主动作
      assistantHost: {
        open: (id, options) => this.openAssistantTab(id, options),
        refresh: () => this.refreshAssistants(),
        create: (draft) => this.createAssistant(draft),
        remove: (id) => this.removeAssistant(id),
        patch: (assistant) => this.patchAssistant(assistant),
        adjustPending: (id, delta) => this.adjustAssistantPending(id, delta),
        openFile: (id, file) => this.openAssistantFile(id, file),
        fileAction: (id, event) => this.assistantFileAction(id, event),
        openMatterFile: (fileId, projectId) => this.openFileInMatter(fileId, projectId),
        createMatter: (id) => this.leaveWorkbench('/pages/newproject/index?assistantId=' + encodeURIComponent(id)),
        openEntryFile: (entry, options) => this.openMessageTarget({ kind: 'assignment', projectId: entry.projectId, recordId: entry.id }, 'local:assignment:' + entry.id, options),
        openArtifact: (artifact) => this.handleArtifactOpenTab(artifact),
        messageAction: (action) => this.handleChatInterfaceAction(action),
        // 助理对话：输入框里的字变了；开始 / 停下了一轮（发出去后草稿也空了）
        draftChanged: () => this.scheduleTabSnapshotSave(),
        chatChanged: () => { this.pushMenuState(); this.scheduleTabSnapshotSave() },
        recentProjectIds: () => [...(this.hasNamedProject ? [Number(this.projectId)] : []), ...getRecentProjectIds()],
      },
      askVaultAi: (prompt) => this.sendToChat(prompt),
      leaveWorkbench: (url, options) => this.leaveWorkbench(url, options),
      deleteWorkspaceProject: (id) => this.deleteWorkspaceProject(id),
      openSettingsTab: (opts) => this.openSettingsTab(opts || {}),
      openWorkflowEditorTab: (request) => this.openWorkflowEditorTab(request),
      // 日程标签（dev-board#1048）：项目面板、设置里的「个人 → 事项」等子组件开日程不离开工作台
      openCalendarTab: (opts) => this.openCalendarTab(opts || {}),
    }
  },
  components: {
    AvatarInitial,
    MergeNeighborNotices,
    CrossBorderConsentCard,
    ScratchTransferDialog,
    BackendHealthStatus,
    MobileReceiveStatus,
    CloudTransferStatus,
    MobileBackupConsent,
    CloudAiConsentDialog,
    LibreOfficeEditor,
    BrowserPane,
    QuickOpenPanel,
    CommandPalette,
    TabsPlusMenu,
    TabContextMenu,
    AppMenuBar,
    DesktopUpdateIndicator,
    FileTree,
    FilePreview,
    PdfPreviewPane,
    QuickLookDialog,
    VariablePanel,
    EvidenceMethodBar,
    FileStagingArea,
    InsightHoverCard,
    DocumentLinkPreview,
    InsightEntityDetailPane,
    LegalReferencePane,
    FileCheckGrid,
    DdFilesPanel,
    ShareholderMeetingPanel,
    DdRequestEditor,
    DdClientWorkspace,
    ClientAgentBuilder,
    VaultWorkspace,
    VaultSaveDialog,
    AssignmentsPanel,
    MessageCenterPane,
    AssistantsPane,
    AssistantWorkspace,
    AssistantAvatar,
    AssistantFileBar,
    InviteMemberDialog,
    CollabDialog,
    SubmitDraftGuide,
    ChatInterface,
    ChatModeSidebar,
    FirmRail,
    FirmSidebar,
    FirmSeam,
    FirmTabDrop,
    FirmChatTabs,
    FirmStart,
    FirmChatPane,
    FirmFiles,
    MarkdownPreview,
    BuiltinWorkflowEditor,
    PluginPane, // Added
    PluginGuidePane,
    PluginWorkspaceSummary,
    PluginDevPanel,
    TencentMeetingTranscriptPane,
    DrawioEditor,
    PlainTextEditor,
    MarketSidebarPanel,
    MarketDetailPane,
    ProjectHomePane,
    ProjectNextPane,
    AdminPane,
    CompareDocDialog,
    DocDiffViewer,
    VersionCompareTab,
    MergeReviewTab,
    FilePickerDialog,
    VersionPanel,
    MatterArchiveDialog,
    CommitHistoryTab,
    TaskDialog,
    WelcomePane,
    AccountEntry,
    LanguagePicker,
    OptionalComponentsDialog
  },
  data() {
    return {
      HOST_REVIEWS_KEY,
      // 已自动合入的相邻段落还没过目的条数（mergeNeighborNotices.js），版本入口的小角标用
      mergeNeighborUnseen: 0,
      pdfRecovery: null,
      restartPendingTasks: [],
      restartTitles: {},
      restartRestoring: false,
      restartRecoveryFailed: false,
      projectId: null,
      pendingPluginWorkspace: null,
      project: {},
      matterArchiveDialog: { visible: false, mode: 'export' },
      looseWorkspaceHint: false,
      projectInfoLoaded: false,
      // 欢迎标签（dev-board#1047）：「启动时显示欢迎页」本机记忆，默认开
      showWelcomeOnStartup: true,
      // 无项目态下新建事项：TaskDialog 的项目下拉候选（全局创建形态）
      taskDialogProjects: [],
      // 首次启动的「可选组件」面板（设计 §4.1，随启动落点从项目列表页搬来）
      showOptionalComponents: false,
      // D6：欢迎页上的「可选组件」提示行（替代首启自动弹窗）
      optionalComponentsSuggested: false,
      optionalComponentsWithSlides: true,
      optionalComponentsAppVersion: '',
      // Screenshot Save Dialog
      showScreenshotSaveDialog: false,
      imagePreviewUrl: '',
      screenshotSaveName: '',
      screenshotSaveParentId: null,
      screenshotFolderTree: [],
      screenshotSaveLoading: false,
      screenshotSaveDataUrl: '', // Cached for save dialog
      projectMembers: [], // 展示名单可合并云端；本机写权限只用下面的独立快照。
      localProjectMembers: [],
      localProjectMembersLoaded: false,
      localProjectMembersProjectId: null,
      ...projectOverviewPaneData(),
      localMode: null, // 装机形态（local-mode），只用来判「单人本机项目」隐藏负责人一行
      isRenamingProject: false,
      // File Picker
      showFilePicker: false,
      // 这次打开文件选择器允不允许选文件夹。默认 false，由调用方在打开前置位——
      // 三个调用方共用同一个对话框实例，不区分的话脱敏面板也能选中文件夹了。
      filePickerAllowFolder: false,
      // 已启用的 skill id。null = 还没拉到（按全部启用处理，见 LEFT_SIDEBAR_PLUGINS）。
      enabledSkillIds: null,
      easyVoiceImportCallback: null,
      renameProjectName: '',
      renameProjectTargetId: null,
      renameProjectSaving: false,
      renameProjectComposing: false,
      renameProjectSkipConfirm: false,
      renameProjectFocused: false,
      userDisplayName: this.$t('workbench.defaultUserName'),

      // 授权状态（试用版标识，商业化解锁门）
      licenseMode: '',
      licenseSite: '',
      showTrialInfo: false,
      showConsentPrompt: false,
      consentPromptSite: '',
      // 账户连接状态（商业化 PR-B）：已连接时不再显示任何 chip（「已连接账户」标注已删，dev-board#221），
      // 仍用于压掉「试用版」chip
      accountConnected: false,
      // 账户状态至少成功读到过一次（壳先行启动时后端未就绪前为 false，顶栏账户入口显示中性占位，QA N17）
      accountStateKnown: false,
      // 宽限预警（2026-08 官方版必须账户登录）：'legacyTrial' | 'offlineReverify' | ''
      graceKind: '',
      graceDays: 0,
      // Credits 余额 chip（dev-board#187）。loaded=false 或 connected=false 时不渲染，
      // 绝不显示 0 冒充余额；available=false（官网不可达）时余额位显示「—」。
      wallet: { loaded: false, connected: false, available: true, balanceCents: null, membership: null, subscriptionAvailableCents: 0 },

      // 布局状态
      viewMode: 'ide',
      chatSidebarCollapsed: false,
      chatCanvasOpen: false,
      pendingQuickChatPrompt: '',
      showPromoteScratchModal: false,
      promoteScratchName: '',
      showScratchTransfer: false,
      chatWorkspaceFiles: [],
      sidebarWidth: 260, // 侧边栏宽度
      // rail 一屏放得下几个插件图标（ResizeObserver 量 .rail-tools；Infinity = 都放得下）
      railFitCount: Infinity,
      railMoreOpen: false,
      // 窄窗口让位（Q28，见 narrowLayout.js）：放不下时用户打开的面板以浮层抽屉显示；
      // autoCollapsed 只记窗口自动收起的，窗口变宽时只自动打开这些。
      sidebarOverlay: false,
      aiPanelOverlay: false,
      panelAutoCollapsed: { tree: false, ai: false },
      // 左栏是用户在放不下两栏时亲手点开的：AI 面板给它让位（dev-board#2884）
      panelTreeFirst: false,
      // 窄窗时显示宽的上限（0 = 不限）；sidebarWidth / aiPanelWidth 仍是用户宽，窗口变宽后还原
      narrowWidthCap: { tree: 0, ai: 0 },
      narrowLayoutApplying: false,
      sidebarCollapsed: true,
      isCompactLayout: false,
      leftPaneKey: null, // Initialize to null to prevent premature loading
      // 外壳模型（dev-board#2055）：上一个「工具」面板（资源管理器/搜索/版本…），插件标签以外的标签回到它；
      // shellAutoCollapsed 记「是外壳因当前标签没有侧视图才收的」，换到有面板的上下文时再展开，用户手动收起的不动
      lastCorePaneKey: null,
      // 插件侧视图保活池（S1b）：最近用过的插件面板 key，新的在前
      sidePluginLru: [],
      // dev-board#2055 S2a: last known rail plugins (inert) and a rail click made before the live list confirmed it
      cachedRailPlugins: [],
      pendingRailKey: null,
      backendStarting: false,
      shellSlowStart: false,
      shellSlowDetails: false,
      shellAutoCollapsed: false,
      // 「语音」面板内部的 tab（语音合成 / 会议录音）。刻意不持久化：
      // 会议录音那个 tab 是 skill 门控的，记住它会让停用 skill 之后再进来落在
      // 一个不渲染的 tab 上（v-else 兜底能救，但 tab 条上没有高亮项，看着像坏了）。
      // 工作台唯一的 TaskDialog 的状态（dev-board#899），见 openTaskDialog
      taskDialog: { visible: false, mode: 'create', task: null, presetFileIds: [] },
      // 日程面板按文件过滤（文件右键「查看事项 (N)」），null = 不过滤
      calendarWorkspaceState: null,
      calendarFileFilter: null,
      calendarFileFilterName: '',
      // 单文件历史：右键「这份文件的历史」时设置，version 面板据此只显示这份文件的版本
      versionFileFilter: null,
      // 右键转写后要在会议录音面板里定位/展开的会议 id（dev-board#227）
      meetingFocusId: null,
      // 有一次采纳停在待裁决状态（/status 的 adoptConflict）。版本面板之外也要提示，
      // 见模板里的 .adopt-pending-bar。版本面板打开时由它的 /status 拉取实时同步。
      adoptConflictPending: false,
      // 真要律师动手的份数（能自动合的已经合好了，不算在内）。算不出来时为 0，
      // 固定条退回不带数字的老文案。
      adoptPendingCount: 0,
      // useDocumentMerge 的状态容器（{rows, running, ctx, sides}）。必须在这里声明，
      // 组合函数是 Object.assign 到这个对象上的，换成 created 里现造的裸对象就不是响应式了。
      documentMergeState: { rows: [], running: false, ctx: null, sides: {} },
      mergeElapsedTick: 0,
      // 文件树批量选择模式（由页面控制开关）
      fileBatchMode: false,
      checkedFileIds: [],
      showBatchMenu: false,
      showFileMoreMenu: false,
      FILE_TREE_QUICK_ACTIONS,

      // 文档对比
      showCompareDialog: false,
      compareSaving: false,
      compareDocuments: [], // 待比较的文档列表
      compareStage: '', // 比对稿流程的用户可见阶段：reading/comparing/saving（#1120）

      // 右侧 AI 面板（IDE 右侧窗格）
      showAiPanel: false,
      // 右栏第一次打开后置真且不再回落：AI 面板懒挂载、之后只切 v-show（BUG-20）
      aiPanelMounted: false,
      aiPanelWidth: 360,
      aiContextPreview: null,
      aiContextLoading: false,

      // 底部常用工具面板（IDE 底部抽屉）
      showToolsPanel: false,
      toolsPanelHeight: 260,
      activeToolKey: 'variables',
      toolsSearchKeyword: '',

      // 拖拽调整尺寸状态（left/right/bottom）
      resizing: {
        active: false,
        target: null, // 'left' | 'right' | 'bottom'
        startX: 0,
        startY: 0,
        startSidebarWidth: 0,
        startAiWidth: 0,
        startToolsHeight: 0
      },
      _resizeRaf: null,
      _resizePendingX: 0,
      _resizePendingY: 0,
      boundResizeMove: null,
      boundStopResize: null,

      aiMessages: [], // { id, role: 'user'|'assistant', content }
      aiLoading: false,
      scrollTop: 0, // Added for scroll control
      aiInput: '',
      pastedImages: [],
      // 注：旧 AI 面板的第二份模型清单（currentModelId/availableModels/showModelDropdown）
      // 已随 v1 通道移除——它写死了 gemini-1.5-pro 与 ollama 两个非白名单 id，
      // 模型选择的唯一入口是 ChatInterface 组件 + GET /api/ai/models。
      // Context
      activeAiFileName: '',
      manualContextFiles: [], // Multi Context Support
      dragOverAiPanel: false,

      // AI New Features
      showHistoryDrawer: false,
      showAssignmentsDrawer: false,
      assignmentsRunning: false,
      assignmentsSummary: null,
      assignmentsWaiting: null,
      assignmentsActivity: null,
      convMenu: { visible: false, chat: null, x: 0, y: 0 },
      loadingHistory: false,
      chatHistoryList: [],
      // 历史下拉的过滤（dev-board#796）：标题/预览在前端匹配；正文由后端检索，
      // 命中的会话 id 放在 historyContentMatches（patrol 20261202-0450）
      historyFilter: '',
      historyContentMatches: null,
      // 正在行内重命名的会话 id（null = 没有），与它的草稿
      renamingConversationId: null,
      renameDraft: '',
      // 重命名/置顶/删除请求在飞时防连点（与 forkingConversation 同口径）
      historyActionBusy: false,
      currentConversationId: null, // Added for tracking current session
      // 刷新后只试一次「回到上次那段对话」（dev-board#779 K7④）。之后用户自己
      // 新开/切换的会话不再被抢占——关掉面板再打开不该把人拽回旧会话。
      restoredLastConversation: false,
      // 插件镜像会话只读态（dev-board#298）：当前会话的 sourceChannel（null=本地可写）。
      // 状态跟着会话走：loadHistoryChat/startNewChat 都会重设，不做全局粘住。
      pluginReadOnlySource: null,
      forkingConversation: false, // fork 请求在飞时防连点
      // 后台任务状态点：上次轮询的 {conversationId: runStatus} 快照 + 跑完未读集合
      convStatusSnapshot: {},
      unreadConversations: [],
      convStatusPollTimer: null,
      selectedContextNode: null, // Picker 中临时选中的节点
      // AI 导出 Word 相关（后端生成 docx）
      showExportDialog: false,
      // 「存入 vault」对话框（dev-board#1895）：source = { markdown } | { fileId }
      vaultSave: { visible: false, name: '', source: null },
      exportTargetParentId: null,
      exportFolderTree: [], // [{id, name, level, parentId}]
      exportFileName: '',
      exportSourceMessage: null,
      exportLoading: false,

      // OCR 摘录
      ocrLoading: false,
      ocrImageDataUrl: '',
      ocrText: '',
      ocrSourceUrl: '',
      ocrSourceTitle: '',
      // 全屏截图浮层
      showOcrOverlay: false,
      ocrStream: null,
      ocrVideo: null, // offscreen video
      ocrFrameCanvas: null, // offscreen frame canvas（vw x vh）
      ocrFrameView: null, // { vw, vh, cw, ch, dx, dy, scale }
      ocrFrameLoading: false,
      ocrFrameUrl: '',
      ocrHostRect: null, // Desktop: BrowserView bounds（用于把截图铺到网页区域，确保坐标准确）
      ocrOverlaySelecting: false,
      ocrSel: { x1: 0, y1: 0, x2: 0, y2: 0 },
      ocrActionBar: { visible: false, x: 0, y: 0 },
      ocrDebug: false,
      ocrLastPointer: { x: 0, y: 0 },

      // Invite Modal (Refactored)
      showInviteModal: false,
      relativeTimeTick: 0,
      inviteInitialTab: 'MEMBER', // C45: 'CLIENT' when opened from 「邀请客户」
      messageCenterUnread: null,
      messageCenterBadgePartial: false,
      ...assistantTabData(),
      ddClientUnread: 0,
      ddLawyerNotifications: [],
      ddRequestSignals: {},

      // 网核关联拖拽（将截图证据块拖到 WPS 文档中插入标记）
      webLinkDrag: {
        active: false,
        x: 0,
        y: 0,
        favoriteId: null,
        imageDataUrl: '',
        sourceUrl: '',
        title: ''
      },
      _webLinkMoveHandler: null,
      _webLinkUpHandler: null,
      _webLinkKeydownHandler: null,

      // 文件拖拽到 WPS 高亮文本：建立超链接关联
      fileLinkDrag: {
        active: false,
        file: null, // { id, name, fileType, wpsFileId }
        hoverSide: null // 'left' | 'right' | null
      },
      // 链接点击多 target 选择弹窗：targets = EvidenceLink TargetView[]
      fileLinkPicker: {
        visible: false,
        side: 'left',
        targets: [],
        linkKey: ''
      },
      ...evidenceLinkData(),
      // 面板停靠（dev-board#180）：panelDockOverrides / rightPaneKey / 拖拽与右键菜单状态
      ...panelDockingData(),
      ...railSortData(),
      ...themeSwitchData(),
      ...headerFoldData(),
      ...firmLayoutData(),
      ...firmWidthData(),
      ...firmMatterFilesData(),
      ...chatOpeningData(),
      // Desensitize Callback
      desensitizeFileSelectCallback: null,
      // 诉讼可视化面板的材料范围选择回调（复用同一个 FilePickerDialog）
      litigationScopeCallback: null,

      stagingFiles: [], // 文件暂存区列表
      stagingOriginalParents: {}, // 记录文件进入暂存区前的原始 parentId: { fileId: originalParentId }
      splitMode: false,
      quickLookFile: null,
      quickOpenVisible: false, // IDE 化 Cmd+P 快速打开
      commandPaletteVisible: false, // 命令面板（⌥⌘P），读命令注册表
      menuBarRefreshKey: 0, // Windows 自绘菜单栏的重建信号（跟着 pushMenuState 走）
      welcomeCatalogRequest: 0,
      projectSwitcherQuery: '',
      projectSwitcherOpen: false, // IDE 化最近项目切换器
      switcherProjects: [],
      carryDraftToMatter: false,
      switcherLoading: false,
      switcherLoadFailed: false, // 拉取最近项目失败：与"确实没有其他最近项目"的空态区分开，不能吞成同一句文案
      versionWorkStatus: { enabled: false, working: false, changedCount: 0, onDraft: null }, // 底部状态栏工作状态点（顶栏胶囊已去掉）
      versionStatusLoaded: false,
      versionStatusError: false,
      // 协作（团队案件库）状态：{linked, serverUrl, pendingUpload, remoteAhead, offline}
      collabCloud: null,
      // C5：最近一次**联网**核对团队案件库完成的时间（ms）与是否正在核对；collabNow 每 5 秒走一格，
      // 让「几秒前核对」的判断跟着时间变
      collabCheckedAt: 0,
      // C11：没联网时点了交稿：记下来，联网后自动交一次（按项目存，重启后仍在）
      collabRetryQueued: false,
      collabMemberBarDismissed: false,
      largeFilesBarDismissed: false,
      collabChecking: false,
      collabNow: Date.now(),
      collabDialogVisible: false,
      collabInitialTab: 'casefile',
      // 交稿引导（dev-board#645）：'guide' = 从「交稿」拦下来的三步清单，'help' = 只看说明
      submitGuideVisible: false,
      submitGuideMode: 'guide',
      collabRefreshToken: 0, // 自增一次 = 让版本面板重拉自己的那份状态
      focusedPane: 'left', // 'left' | 'right'
      activeSelection: null, // 当前活跃文档的选区快照 { fileId, text }（dev-board#1430）

      // 「依据」窗格（dev-board#182）。窗格是工作台级的（停右栏或左栏），绑「当前活跃的
      // writer 文档」；光标邻域与实体索引只读同步，打开窗格不发起在线核验。
      // 实体索引在 _insightIndex（非响应式，同 _libreRefs 口径）——它只在事件处理里被读。
      insightCursorContext: null,
      // 正文 Cmd/Ctrl 点中实体后的浮窗（dev-board#541）：{entity, x, y, detail}，null = 不显示。
      insightHover: null,
      documentLinkPreview: null,
      // 每份文档抽出了几个实体。_insightIndex 是非响应式的，模板要用（决定要不要
      // 给客体页开光标订阅）就得有个响应式镜像。
      insightEntityCounts: {},

      // 文件状态 - 分两组管理
      leftFiles: [], // 左侧文件列表
      rightFiles: [], // 右侧文件列表
      activeFileIdLeft: null, // 左侧当前激活ID
      activeFileIdRight: null, // 右侧当前激活ID

      // Members
      currentUser: {},
      permissionUserLoaded: false,
      pageEnterTime: 0,

      // Tabs 拖拽状态
      draggingTab: null, // { fileId, fromPane, copy }
      tabDragOver: null, // { fileId, pane }
      // 活动标签滚入视野（dev-board#543）：uni <scroll-view> 的 scroll-into-view 认
      // 元素 id，赋值即滚。两个窗格各一份，由 activeFileId* 的 watcher 统一驱动。
      tabsScrollIntoViewLeft: '',
      tabsScrollIntoViewRight: '',

      // Epic #43: embedded LibreOffice editor. When active, backend AI commands
      // route to it (handleEditorCommand).
      libreOfficeActive: false,
      libreOfficeExecutor: null,
      // 内嵌编辑器保活 LRU：'pane:fileId'（left:123），最近激活在前。在池中的
      // Office 标签切走时实例不销毁（v-show 隐藏），切回免重 boot/重载。
      libreLruKeys: [],
      // 预热备胎实例（librePool.js）：{key, file}。file=null 是后台预 boot 的
      // 空白备胎；过继后 file 为真实文档、实例转正（渲染仍在此数组）。
      libreSpares: [],
      // 网页标签保活 LRU：'pane:tabId'，最近激活在前（同 libreLruKeys 的形制）。
      // 只在 Web/H5 用得上——见 leftWebTabs 与 WEB_KEEPALIVE_MAX。
      webKeepAliveKeys: [],
      pdfKeepAliveKeys: [],
      pdfPreviewEpoch: 0,
      // 后端 doc_stream_data 流式写入的本地缓冲（#79：LibreOffice 消费端）
      _docStreamBuffer: '',
      _docStreamTimer: null,
      _docStreamBusy: false,
      // Epic #43 Track B: when true, opening an Office document uses the inline
      // embedded LibreOffice editor. Set at init from desktop embed availability
      // — install-and-use, zero config.
      libreOfficePreferred: false,

      // 文件信息轮询定时器
      fileInfoPollingIntervals: {}
      ,
      _desktopWebMarkUnsub: null
      ,
      _desktopRendererOpenUnsub: null
      ,
      _desktopOcrSelectionUnsub: null
      ,
      _desktopOcrSelectionErrUnsub: null,

      // Hover States for File Tree Icons
      hoverActionKey: null,

      // Activity Recording State
      isRecording: false,

      // Recording Toast
      showRecordingToast: false,
      recordingToastMessage: '',
      recordingToastTimer: null,

      // Mode-based active tab persistence
      lastActiveIdsByMode: {
        left: { 'files': null, 'dd-files': null },
        right: { 'files': null, 'dd-files': null }
      },
      dynamicPlugins: [],
      pluginUpdateState: pluginUpdates,
      dynamicPluginsLoaded: false,
      stagingPinned: false, // Added: keeps staging area open via sidebar button
      stagingManuallyCollapsed: false, // Track if user explicitly collapsed staging area
      stagingFolderId: null // ID of the .stagezone folder
    }
  },
  computed: {
    clientAgentAvailable() {
      return clientAgentBuilderAvailable(this.licenseSite)
    },
    quickstartEditorDegraded() {
      return isQuickstartEditorDegraded()
    },
    quickstartSampleProject() {
      return this.hasNamedProject && isQuickstartSampleProject(this.project)
    },
    companyLine() {
      return this.$t(companyLabelKey(this.project.projectType), { name: this.project.listedCompanyName })
    },
    // patrol 20261205-1210: the top-bar control pauses/resumes logging; say so (was "Activity Log")
    recordingToggleLabel() {
      return this.$t(this.isRecording ? 'workbench.pauseActivityLog' : 'workbench.resumeActivityLog')
    },
    // C16：这份案卷里凭访问码进来的客户人数（案件库名单）
    projectClientCount() {
      return (this.projectMembers || []).filter(m => typeof m?.role === 'string' && m.role.startsWith('CLIENT')).length
    },
    ...projectOverviewPaneComputed,
    // C13：手头有没存成版本的改动——进行中的工作段，或者在访达里直接改名/新增/删掉的文件
    // （没有工作段，changedCount > 0）。后者原来被当成「一致」，交稿也什么都交不上去。
    versionUnsaved() {
      const s = this.versionWorkStatus || {}
      return !!s.working || Number(s.changedCount) > 0
    },
    collabLargeFilesBlocked() {
      const c = this.collabCloud
      return !!(c && c.largeFilesNeedBackup)
    },
    collabLargeFilesText() {
      const names = ((this.collabCloud && this.collabCloud.largeFiles) || []).slice(0, 3)
      return names.length
        ? this.$t('workbench.largeFilesBar', { files: names.join(this.$t('workbench.largeFilesSep')) })
        : this.$t('workbench.largeFilesBarNoNames')
    },
    // C8/C10：案件库里的身份。只读成员与已被移出的人：只读打开、不给交稿、给一条说明。
    collabMemberBlocked() {
      const c = this.collabCloud
      return !!(c && c.linked !== false && (c.removed || c.myRole === 'READ_ONLY'))
    },
    collabMemberBarText() {
      const c = this.collabCloud || {}
      if (c.removed) return c.ownerName ? this.$t('workbench.removedMemberBar', { owner: c.ownerName }) : this.$t('workbench.removedMemberBarNoOwner')
      return c.ownerName ? this.$t('workbench.readOnlyMemberBar', { owner: c.ownerName }) : this.$t('workbench.readOnlyMemberBarNoOwner')
    },
    // C6：负责人是案件的负责人（成员名单里 role=OWNER，共享案件以案件库为准），不是本机这位。
    // 同事从案件库取回的案件，本机名单里没有负责人信息时才退回本机用户。
    projectLeadName() {
      // C6 (retest 0.91.1): the owner is the row the server marks owner=true (its role is ADMIN like any admin).
      // mergeMembers lets the library decide once the case is shared, so a colleague's clone names the partner.
      const members = (this.projectMembers || []).filter(Boolean)
      const owner = members.find(m => m.owner === true) || members.find(m => m.role === 'OWNER')
      // 打码手机号/邮箱不是名字（dev-board#2167）：每个来源都过同一条规则
      const name = owner && personalName(owner.displayName || owner.nickname)
      return name || personalName(this.project && this.project.manager) || personalName(this.userDisplayName)
    },
    sidebarShownWidth() { return this.narrowWidthCap.tree ? Math.min(this.sidebarWidth, this.narrowWidthCap.tree) : this.sidebarWidth },
    aiPanelShownWidth() { return this.narrowWidthCap.ai ? Math.min(this.aiPanelWidth, this.narrowWidthCap.ai) : this.aiPanelWidth },
    filteredSwitcherProjects() {
      const query = this.projectSwitcherQuery.trim().toLocaleLowerCase()
      return this.switcherProjects.filter(p => !query || String(p.name || '').toLocaleLowerCase().includes(query))
    },
    messageActiveFileIds() { return messageContextFileIds(this) },
    // 标签快照的变化信号（dev-board#1049）：只读快照白名单字段，所以名字、网页地址、分屏、
    // 激活标签变了会触发写，编辑器内部状态不会
    tabSnapshotSignature() {
      return JSON.stringify(this.currentTabSnapshot())
    },
    // 单人本机项目（dev-board#1026 C22）：负责人只能是本机用户自己，那一行不显示
    headerFitKey() {
      return [this.collabLinked, this.collabStateText, this.leadParts.full, this.project && this.project.listedCompanyName,
        this.project && this.project.createdAt, this.isCompactLayout, this.soloLocalProject].join('|')
    },
    // C43 follow-up: 「负责人：{name}」 split around the name, so the label can give way before the name does
    leadParts() {
      const name = this.projectLeadName || this.$t('workbench.me')
      const mark = '\u2063'
      const tpl = this.$t('workbench.managerLabel', { name: mark })
      const at = tpl.indexOf(mark)
      if (at < 0) return { label: '', name, full: this.$t('workbench.managerLabel', { name }) }
      return { label: tpl.slice(0, at), name: name + tpl.slice(at + mark.length), full: tpl.replace(mark, name) }
    },
    soloLocalProject() {
      return isSoloLocalProject({
        localMode: this.localMode,
        managerId: this.project && this.project.managerId,
        members: this.projectMembers,
      })
    },
    // 备胎分两桶渲染：可见桶（预热备胎 / 过继后的文档实例）留在左窗格里；隐藏桶
    // （三方合并借用）挂在 .editors-container 直下，不受「左栏有没有开文档」影响。
    libreVisibleSpares() { return this.libreSpares.filter((sp) => !sp.hidden) },
    libreHiddenSpares() { return this.libreSpares.filter((sp) => sp.hidden) },
    ...themeSwitchComputed,
    ...headerFoldComputed,
    ...firmLayoutComputed,
    ...firmWidthComputed,
    ...firmMatterFilesComputed,
    firmOpenFileIds() { return [...(this.leftFiles || []), ...(this.rightFiles || [])].map(tab => String(tab.id)) },
    GLYPHS() {
      return GLYPHS
    },
    /** 当前会话是插件镜像时的来源文案（如「Word 插件」），空串 = 可写本地会话。 */
    pluginReadOnlyLabel() {
      return sourceChannelLabel(this.pluginReadOnlySource)
    },
    /**
     * 顶栏宽限 chip 与说明弹窗的文案。两种宽限共用一个壳，只有文案与主按钮不同：
     * - legacyTrial：存量试用票据的过渡期，出路是登录账户（去官网注册）；
     * - offlineReverify：账户授权快到 30 天未复验，出路是联网启动一次（或找人工）。
     * graceKind 为空时这些值不会被渲染，但仍要给出合法回退——弹窗壳是共用的，
     * 试用版 chip 点开走的也是同一个弹窗。
     */
    graceChipText() {
      if (this.graceKind === 'legacyTrial') {
        return this.$t('workbench.trialCountdown', { n: this.graceDays })
      }
      return this.$t('workbench.reverifyCountdown', { n: this.graceDays })
    },
    graceTitle() {
      if (this.graceKind === 'legacyTrial') return this.$t('workbench.graceLegacyTitle')
      if (this.graceKind === 'offlineReverify') return this.$t('workbench.graceReverifyTitle')
      return this.$t('workbench.trialBadge')
    },
    graceBody() {
      if (this.graceKind === 'legacyTrial') {
        return this.$t('workbench.graceLegacyBody', { n: this.graceDays })
      }
      if (this.graceKind === 'offlineReverify') {
        return this.$t('workbench.graceReverifyBody', { n: this.graceDays })
      }
      return this.$t('workbench.trialInfoBody')
    },
    graceActionLabel() {
      if (this.graceKind === 'offlineReverify') return this.$t('workbench.openAccountPanel')
      return this.$t('workbench.learnFullVersion')
    },
    // ---------- Credits 余额 chip（dev-board#187） ----------
    walletChipVisible() {
      return this.wallet.loaded && this.wallet.connected
    },
    // ---------- rail 日程徽标（dev-board#899） ----------
    // 读 taskStore 的响应式缓存：弹窗/面板/AI 以外的写操作都经 taskStore 就地更新，
    // 徽标跟着变，不必自己订阅。项目事项在 onLoad 里 loadProjectTasks 预热。
    railScheduleSummary() {
      const entry = this.projectId != null ? taskStore.byProject[String(this.projectId)] : null
      const s = entry && entry.summary
      return { overdue: (s && s.overdue) || 0, today: (s && s.today) || 0 }
    },
    railScheduleCount() {
      return this.railScheduleSummary.overdue + this.railScheduleSummary.today
    },
    // 余额不足：低于 1 Credit（100 分）且当前无有效个人 Pro 订阅额度时才提醒。
    // 官网不可达（余额未知）不算；新户 $9.90 / Pro 订阅期内置余额也不应误报红点。
    walletLow() {
      if (this.wallet.available === false) return false
      if (Number(this.wallet.subscriptionAvailableCents) > 0) return false
      const cents = Number(this.wallet.balanceCents)
      return Number.isFinite(cents) && cents < 100
    },
    meetingRecorderEnabled() { return this.dynamicPlugins.some(plugin => plugin.pluginId === 'voice') },
    /**
     * 历史下拉里过滤后的会话（dev-board#796）。
     *
     * 纯前端子串匹配（标题 + 末条预览），不区分大小写；列表本来就全量在内存里，
     * 不值得为它加一个后端搜索端点。过滤只影响展示，chatHistoryList 本身不动——
     * historyBadge、未读判定、深链查找读的都是全量那份。
     */
    filteredChatHistoryList() {
      const list = this.chatHistoryList || []
      const keyword = (this.historyFilter || '').trim().toLowerCase()
      if (!keyword) return list
      return list.filter((chat) => {
        const title = (chat.title || '').toLowerCase()
        const preview = (chat.lastMessage || '').toLowerCase()
        return title.includes(keyword) || preview.includes(keyword)
          || !!this.historyContentMatches?.ids.has(chat.id)
      })
    },
    // 当前对话标题（Round-5 P2 #5）：右栏 AI 面板不再重复显示已被顶栏完整展示且在窄栏截断的项目名
    currentConversationTitle() {
      const id = this.currentConversationId
      if (!id) return ''
      const cur = (this.chatHistoryList || []).find(c => c && c.conversationId === id)
      return (cur && cur.title) ? String(cur.title).trim() : ''
    },
    // 历史入口的聚合状态点：只反映「其他会话」的状态（不因当前正在看的对话亮起黄点或蓝点，dev-board#2509 Round-2 P1）
    historyBadge() {
      const list = this.chatHistoryList || []
      const activeId = this.currentConversationId || (this.$refs && this.$refs.chatInterface && this.$refs.chatInterface.currentConversationId) || null
      const others = list.filter(c => c.conversationId !== activeId && !this.firmPaneOf?.(c.conversationId))
      // AWAITING_INPUT（模型反问等回答）与待审批同属「球在用户这边」，共用黄点
      if (others.some(c => c.runStatus === 'PAUSED' || c.runStatus === 'AWAITING_APPROVAL'
          || c.runStatus === 'AWAITING_INPUT' || c.runStatus === 'INTERRUPTED')) return 'dot-attention'
      if (others.some(c => c.runStatus === 'RUNNING')) return 'dot-running'
      if (others.some(c => c.unread)) return 'dot-unread'
      return ''
    },
    // 桌面端：任一全屏蒙层/弹窗打开时为 true。BrowserView 是原生层，永远盖在
    // HTML 之上，所以弹窗期间必须隐藏 BrowserView，否则弹窗会被网页挡住"点了没反应"。
    desktopOverlayActive() {
      return !!(
        // 页面树之外的浮层（反馈浮窗）也要能压住 BrowserView：它自己不调
        // setViewsVisible，只置这个全局 ref，避免和下面这一处 watcher 互相打架
        globalOverlayActive.value ||
        // 面板拖拽期间也要藏：BrowserView 是原生层，光标滑进去父窗口就收不到
        // mousemove，拖拽会冻住（iframe/webview 由 is-resizing 的 CSS 放行）
        (this.resizing && this.resizing.active) ||
        this.showScratchTransfer ||
        this.showOcrOverlay ||
        this.showScreenshotSaveDialog ||
        this.showExportDialog ||
        this.showCompareDialog ||
        this.showFilePicker ||
        this.showInviteModal ||
        !!this.imagePreviewUrl ||
        // 「依据」实体浮窗（dev-board#541）：另一侧开着浏览器标签时，BrowserView 是
        // 原生层，会把浮窗盖住——同图片预览那条，弹出期间先把 BrowserView 藏掉
        !!this.insightHover || !!this.documentLinkPreview ||
        (this.fileLinkPicker && this.fileLinkPicker.visible)
      )
    },
    // Q28：放不下时最后一格让给「更多」，其余进它的菜单；整理图标模式下全部列出（可滚动）
    railShownPlugins() {
      const all = this.LEFT_SIDEBAR_PLUGINS || []
      const fit = this.railFitCount
      if (this.railEditMode || !(fit < all.length)) return all
      return all.slice(0, Math.max(1, fit - 1))
    },
    railOverflowPlugins() {
      const all = this.LEFT_SIDEBAR_PLUGINS || []
      return all.slice(this.railShownPlugins.length)
    },
    LEFT_SIDEBAR_PLUGINS() {
      const user = getCurrentUser()
      // 无项目态（dev-board#1047）：rail 只留全局项（项目 / 日程 / 插件中心，以及被停到左栏的剪贴板），
      // 动态插件与项目面板一律不上 rail——它们都带着 projectId 干活。
      if (user?.role === 'CLIENT') return getPluginsForUser('CLIENT')
      if (!this.hasProject || this.isLooseWorkspace) {
        // 客户协作按钮无项目态不上 rail（面板本身仍可由消息中心等入口打开，见 NO_PROJECT_PANE_KEYS）
        const globals = [...LEFT_SIDEBAR_PLUGINS.filter(p => p.key !== 'dd-client' && isPaneAllowedWithoutProject(p.key) && (p.key !== 'assistants' || this.assistantsAvailable)), ...this.railDynamicPlugins.filter(p => hasPluginNavigation(p) && isGlobalPlugin(p))]
        return this.applyRailOrder([...this.applyPanelDocks(globals).filter(p => isPaneAllowedWithoutProject(p.key) || isGlobalPlugin(p)), ...this.hostReviewsRailItems()])
      }
      const base = (user && user.role === 'CLIENT')
        ? getPluginsForUser('CLIENT')
        : [...getPluginsForUser(user && user.role, { cloudTrack: this.ddCloudTrack }).filter(p => p.key !== 'assistants' || this.assistantsAvailable), ...(this.dynamicPluginsLoaded ? this.documentAvailablePlugins : this.railDynamicPlugins).filter(p => hasPluginNavigation(p))]
      // 声明了 requiresSkill 的插件位（诉讼可视化）跟着 skill 启停走：默认不安装，
      // 用户在广场里装了才出现在左栏。
      //
      // null = 还没拉到启用列表，此时不过滤。**不能当成空集合**——那会把已装的
      // 功能在每次刚进页面时先从左栏抹掉再冒出来，接口挂了更是永远不见。
      // 宁可多显示一瞬，也不要让用户以为功能没了。
      // applyPanelDocks：把搬去别的 dock 的面板（语音移到右侧）从 rail 摘掉，
      // 把搬到左侧的工具面板（变量库/收藏夹/剪贴板）追加在数组之后（dev-board#180）
      // applyRailOrder：最外层再套用户拖出来的顺序（dev-board#204），
      // 排序只改先后、不增删项，所以套在所有过滤/停靠之后
      if (this.enabledSkillIds === null) return this.applyRailOrder([...this.applyPanelDocks(base), ...this.hostReviewsRailItems()])
      const filtered = filterPluginsByEnabledSkills(base, this.enabledSkillIds)
      return this.applyRailOrder([...this.applyPanelDocks(filtered), ...this.hostReviewsRailItems()])
    },
    // 版本记录 2026-08-19 挪出 rail 数组、独立渲染在「项目成员」与「暂存区」之间，
    // 模板拿不到裸导入的 VERSION_PLUGIN，包一层 computed 才能在模板里用它的 svgPaths。
    // C1: plugins serving the host "reviews" entry that reported this account as approved (device-local state).
    reviewEntries() {
      return qualifyingEntries(this.dynamicPlugins, hostEntries.store, hostEntries.accountKey, 'reviews')
    },
    reviewCount() {
      return this.reviewEntries.length ? this.reviewEntries.reduce((n, e) => n + e.badge, 0) : null
    },
    VERSION_PLUGIN() {
      return VERSION_PLUGIN
    },
    toolsSearchPlaceholder() {
      if (this.activeToolKey === 'variables') return this.$t('workbench.searchVariables')
      if (this.activeToolKey === 'favorites') return this.$t('workbench.searchFavorites')
      if (this.activeToolKey === 'clipboard') return this.$t('workbench.searchClipboard')
      return this.$t('workbench.searchDefault')
    },
    OCR_ACTION_LABELS() {
      return OCR_ACTION_LABELS
    },
    INTERNAL_LINK_SCHEMES() {
      return INTERNAL_LINK_SCHEMES
    },
    WPS_INTERNAL_HTTP_LINK_BASE() {
      return WPS_INTERNAL_HTTP_LINK_BASE
    },
    // 身份、项目和本机成员角色确认后才开放写入。云端名单只用于展示，
    // 不能用另一用户表的 id 或合并后的角色给本机文档授权。
    canWriteProject() {
      const uid = this.currentUser && this.currentUser.id
      const role = String(this.currentUser?.role || '').toUpperCase()
      if (!this.permissionUserLoaded || !this.projectInfoLoaded || uid == null || uid === ''
          || !Number.isSafeInteger(Number(uid)) || Number(uid) <= 0
          || this.projectId == null || this.projectId === '' || !this.project || this.project.id == null
          || !['USER', 'ADMIN'].includes(role)
          || String(this.project.id) !== String(this.projectId)) return false
      // 负责人注销后，有人接手之前服务器不收任何改动（dev-board#2715）。只看这个项目自己：
      // 案件库那边没有负责人时本机副本照常能改，只是暂时交不上去
      if (this.project.ownerState === 'OWNERLESS') return false
      // C8：案件库说我是只读成员（或已被移出）时只**收紧**不放宽：本机副本照样能读，但不让改——
      // 改了也交不上去，律师会以为改动到了团队。云端角色从不用来授予写权限。
      if (this.collabMemberBlocked) return false
      if (this.project.userId != null && String(this.project.userId) === String(uid)) return true
      if (!this.localProjectMembersLoaded
          || String(this.localProjectMembersProjectId) !== String(this.projectId)) return false
      const me = (this.localProjectMembers || []).find(m => m.userId != null && String(m.userId) === String(uid))
      return !!me && (me.role === 'ADMIN' || me.role === 'PARTICIPANT')
    },
    // ProjectController.updateProject is owner-only, stricter than document write access.
    canRenameProject() {
      const uid = this.currentUser && this.currentUser.id
      return !this.isLooseWorkspace && !this.isClientView && uid != null && this.project?.userId != null
        && String(uid) === String(this.project.userId)
    },
    FILE_BATCH_ACTIONS() {
      return FILE_BATCH_ACTIONS
    },
    // 是否为“仅尽调”视图（客户）
    // 底部状态栏工作状态点文案（顶栏胶囊已去掉，见 .adopt-pending-bar 与 status-item 的用法）
    versionWorkStatusLabel() {
      const s = this.versionWorkStatus
      if (s.onDraft && s.onDraft.name) return this.$t('workbench.workingOnDraft', { name: s.onDraft.name })
      if (s.working) return s.changedCount ? this.$t('version.pendingFileCount', { count: s.changedCount }, s.changedCount) : this.$t('version.changesAutoRecorded')
      return ''
    },
    versionEntry() {
      return versionEntryState((key, params, plural) => (plural === undefined ? this.$t(key, params) : this.$t(key, params, plural)), {
        status: this.versionWorkStatus, cloud: this.collabCloud,
        conflict: this.adoptConflictPending, unavailable: this.versionStatusError,
        review: this.mergeNeighborUnseen, queued: this.collabRetryQueued,
      })
    },
    isClientView() {
      const user = getCurrentUser()
      // 必须收成布尔值：没有会话缓存时 getCurrentUser() 是 uni.getStorageSync 的空串 ''，
      // 原样传给 Boolean prop（AccountEntry 的 client-view）会被 Vue 按「空串 = 属性在场」转成 true，
      // 律师在头像下拉里就看不到「我的日程」（dev-board#1062 截图走查发现）。
      return !!(user && user.role === 'CLIENT')
    },
    /**
     * 工作台有没有打开项目（dev-board#1047）。启动一律落不带 ?id= 的外壳（无项目态）：
     * rail 只留全局项、项目面板不挂载、右栏 AI 不渲染、暂存区不建（spec 2026-09-29 §4）。
     */
    // A global plugin view sees the open, named project (not the loose scratch workspace); null without one. Every bridge
    // call against it is still checked per call (project membership in the backend and the file list).
    pluginViewProjectId() {
      return this.hasNamedProject ? this.projectId : null
    },
    isLooseWorkspace() {
      return resolveLooseWorkspace(this.project, this.projectInfoLoaded, this.looseWorkspaceHint)
    },
    hasNamedProject() {
      return this.hasProject && !this.isLooseWorkspace
    },
    // 交办（dev-board#2509）：v1 只在桌面端、正式项目（非散文件 / 临时工作区 / 客户视角）里出现
    assignmentsAvailable() {
      return isDesktopHost() && this.hasNamedProject && !this.isScratchWorkspace && !this.isClientView
    },
    // 助理（dev-board#2588）：桌面本机后端才有；属于用户本人，不要求打开项目
    assistantsAvailable() {
      return isDesktopHost() && !this.isClientView
    },
    ...assistantTabComputed,
    canWatchLocalProjectFiles() {
      return this.projectInfoLoaded && !this.isClientView
        && String(this.project?.id) === String(this.projectId)
        && !!this.project?.localRoot?.trim()
    },
    hasProject() {
      return this.projectId != null && this.projectId !== '' && !Number.isNaN(Number(this.projectId))
    },
    isScratchWorkspace() {
      return isScratchProject(this.project)
    },
    // 外壳模型（dev-board#2055）：焦点窗格的活跃标签是唯一事实源，rail 高亮与左栏跟它走
    // 保活池里的插件（只留仍可用、确有侧视图的）；sidePluginShown = 当前左栏正显示其中一个
    sidePluginPool() {
      return this.sidePluginLru.map(key => this.documentAvailablePlugins.find(p => p.key === key && p.sidebarView && hasPluginPanel(p))).filter(Boolean)
    },
    sidePluginShown() {
      return !!(this.activeDynamicPlugin && this.activeDynamicPlugin.sidebarView)
    },
    shellActiveTab() {
      return this.splitMode && this.focusedPane === 'right' ? this.activeFileRight : this.activeFileLeft
    },
    shellActiveTabKey() {
      const tab = this.shellActiveTab
      return `${this.viewMode}|${tab ? tab.id : ''}|${this.dynamicPluginsLoaded ? 1 : 0}`
    },
    shellContextKey() {
      return contextPluginOf(this.shellActiveTab, this.dynamicPlugins)?.key || null
    },
    railActive() {
      return railActiveKey({ plugins: this.dynamicPlugins, contextKey: this.shellContextKey, leftPaneKey: this.leftPaneKey, sidebarCollapsed: this.sidebarCollapsed })
    },
    isChatMode() {
      return this.viewMode !== 'ide'
    },
    /** 「事务所」：主屏与对话布局同一套，左栏换成助理 + 案件 */
    isFirmMode() {
      return this.viewMode === 'firm'
    },
    /** 事务所里点了助理：中间整片是它的页面，案件对话先让开（不卸载，进行中的一轮照跑） */
    firmFilesKey: () => keyHint('L'),
    firmAssistantShown() {
      return this.isFirmMode && this.chatCanvasVisible && this.assistantVisible
    },
    chatHasCanvasTabs() {
      return hasNonWelcomeOpenTabs([...(this.leftFiles || []), ...(this.rightFiles || [])], this.viewMode)
    },
    chatCanvasVisible() {
      return shouldShowChatCanvas({
        viewMode: this.viewMode,
        chatCanvasOpen: this.chatCanvasOpen,
        openTabs: [...(this.leftFiles || []), ...(this.rightFiles || [])],
      }) || !!this.firmFilesShown
    },
    /**
     * 顶栏账户入口的「已登录」判据。桌面端以「已连接账户」为准（spec §5.3：
     * AccountService.status().connected 是唯一判据，经授权状态的 accountConnected 组合口径带过来）；
     * 浏览器端能进到工作台就已经有会话。
     */
    accountSignedIn() {
      if (!isDesktopHost()) return true
      return !!this.accountConnected
    },
    /** 桌面端还没读到过账户状态：不能显示「登录」（用户多半已登录，只是后端还在启动），也不能先画头像 */
    accountEntryPending() {
      return isDesktopHost() && !this.accountStateKnown
    },
    // 账户下拉里的提醒行（原顶栏两枚 chip）：宽限预警优先，其次试用版
    accountNoticeText() {
      if (this.graceKind) return this.graceChipText
      if (!this.accountConnected && this.licenseMode === 'trial') return this.$t('workbench.trialBadge')
      return ''
    },
    // 协作 UI 的总闸：只有这份案卷真的放进过团队案件库才渲染任何协作元素。
    collabLinked() {
      return this.hasNamedProject && !!(this.collabCloud && this.collabCloud.linked) && !this.isClientView
    },
    // 律师的尽调清单入口（dev-board#1050）：只对云端轨道的案卷恢复，判据与加人弹窗
    // （InviteMemberDialog 的 isCloudTrack）同源。collabCloud 在「放进案件库」之后由
    // onCollabChanged / onInviteMemberSuccess 重取，rail 随之即时出现这一项，不需重进页面。
    ddCloudTrack() {
      return resolveTrack({ localMode: this.localMode, linked: this.collabLinked }) === TRACK.CLOUD
    },
    /*
     * 协作状态口径（顶栏 chip / 底部状态条 / 版本面板状态行 / 协作抽屉四处同源同序）：
     *   有文件等你做选择 > 暂时连不上案件库 > 同事交了新稿 > 有改动还没交稿 > 和大家的稿一致
     *
     * 「有改动还没交稿」同时吃两条独立信号：cloudStatus.pendingUpload（有一次交稿被拒
     * 记了待办）与 /version/status 的 working（手头这段活还没收尾）。只看前者的话，
     * 律师改了半天文件还没结束本次工作时 chip 会显示「和大家的稿一致」——技术上没错
     * （还没落成版本，确实没什么可交），律师读起来却是假绿灯。
     */
    // 面板之外那条固定提示条的字。知道份数就说份数——不重叠的那些文件早就静默合好了，
    // 这里剩下的是真要律师动手的那几份，说清楚几份他才知道要花多少功夫。
    adoptPendingBarText() {
      if (this.adoptPendingCount > 0) return this.$t('workbench.adoptPendingCount', { count: this.adoptPendingCount })
      return this.$t('workbench.adoptPendingText')
    },
    collabStateText() {
      // 自动合并进行中排在最前：这几秒里 adoptConflictPending 也是真的，但那时说
      // 「有文件等你做选择」是假的——还没轮到律师，正在替他合。
      if (this.documentMergeState.running) {
        // 一份 32 页的合同整链要二十多秒（引擎冷启动更久），一句不动的文案会让律师以为卡死；
        // 把已等秒数带上，秒数走 mergeElapsedTick（只在 running 期间每秒推一次）。
        const started = Number(this.documentMergeState.startedAt) || 0
        const seconds = started ? Math.max(0, Math.floor((this.mergeElapsedTick - started) / 1000)) : 0
        return seconds >= 5
          ? this.$t('version.mergeAutoRunningElapsed', { seconds })
          : this.$t('version.mergeAutoRunning')
      }
      if (this.adoptConflictPending) return this.$t('workbench.adoptPendingText')
      const c = this.collabCloud || {}
      if (c.removed) return this.$t('workbench.collabRemoved')
      if (c.offline) return this.$t(this.collabRetryQueued ? 'workbench.collabQueuedOffline' : 'workbench.collabOffline')
      // C50 (above): a 交稿 queued while offline lands by itself on reconnect; say so for as long as it waits, instead
      // of switching to 「暂时连不上案件库」 once the offline check comes back (the lawyer thought it was lost)
      // C8 gate：只读成员的待上传记录永远交不上去——身份排在「有改动还没交稿」之前，与协作弹窗同序
      if (c.myRole === 'READ_ONLY' && !c.remoteAhead) return this.$t('version.readOnlyMemberState')
      if (withoutOwner(c) && !c.remoteAhead) {
        return ownerlessText((k) => this.$t(k), c, c.pendingUpload || this.versionUnsaved)
      }
      if (this.collabRetryQueued && c.pendingUpload) return this.$t('workbench.collabQueuedOffline')
      // 「同事交了新稿」四处同源（utils/collabWording.js）：后端给得出作者时说清楚是
      // 本人的另一台电脑还是哪位同事、几版；给不出（老服务端）才落回这句老文案。
      if (c.remoteAhead) {
        return remoteAheadText((k, params) => this.$t(k, params), c, { fallbackKey: 'workbench.collabRemoteAhead' })
      }
      if (c.pendingUpload || this.versionUnsaved) return this.$t('workbench.collabPendingUpload')
      // C5：只有刚联网核对过（15 秒内）才说「和大家的稿一致」。更早的核对只能说明当时一致——
      // 同事可能刚交了新稿，律师据此在旧稿上动手，之后就是合并或冲突。
      if (!this.collabFresh) {
        // C30: on a saturated link the re-check can take minutes; keep the last known state (with its age)
        // and say it is checking, rather than replacing it with 「正在与团队核对…」 the whole time
        if (!this.collabCheckedAt) return this.$t(this.collabChecking ? 'workbench.collabChecking' : 'workbench.collabNotChecked')
        const asOf = this.$t('workbench.collabInSyncAsOf', { age: collabAgeText((k, p) => this.$t(k, p), this.collabNow - this.collabCheckedAt) })
        return this.collabChecking ? asOf + ' · ' + this.$t('workbench.collabChecking') : asOf
      }
      return this.$t('workbench.collabInSync')
    },
    collabFresh() {
      return !!this.collabCheckedAt && this.collabNow - this.collabCheckedAt <= COLLAB_FRESH_MS
    },
    collabTone() {
      if (this.documentMergeState.running) return 'blue'
      if (this.adoptConflictPending) return 'amber'
      const c = this.collabCloud || {}
      if (withoutOwner(c) && !c.offline && !c.remoteAhead) return 'amber'
      if (!c.removed && this.collabRetryQueued && (c.offline || c.pendingUpload)) return 'blue' // C50: queued, not a warning
      if (c.removed || c.offline) return 'amber'
      if (c.remoteAhead || c.pendingUpload || this.versionUnsaved) return 'blue'
      // 核对过时不亮绿灯（C5）
      return this.collabFresh ? 'green' : 'blue'
    },
    // 是否有权管理成员
    canManageMembers() {
      const user = getCurrentUser()
      // Simplified: Admin or owner (backend checks too)
      return user && user.role !== 'CLIENT'
    },
    // 当前左栏选中的动态插件（rail key = plugin-<id>）；决定走 iframe 还是启动面板
    pluginBusinessActions() {
      return {
        litigationGeneration: (operation, params) => this.requestLitigationGeneration(operation, params),
        sendChatPrompt: payload => this.onPluginChatPrompt(payload),
        activeFileId: () => {
          const tab = (this.focusedPane === 'left' ? this.activeFileLeft : this.activeFileRight) || this.activeFileLeft
          return tab && !tab.workspaceProjectId ? tab.id : undefined
        },
        insertContent: payload => this.insertPlainTextToWps(payload),
        previewImage: url => this.openImagePreview(url),
        copyText: text => this.insertClipboardAndCopy(text),
        copyImage: dataUrl => this.copyImageDataUrl(dataUrl),
        clipboardCapture: paused => this.clipboardCapture(paused),
        calendarWorkspace: params => this.calendarWorkspace(params),
        openProject: payload => this.onCalendarOpenProject(payload),
        openTaskFile: payload => this.onCalendarOpenFile(payload),
        insightContext: () => ({ docFileId: this.insightDocFileId, docName: this.insightDocName, canWrite: this.canWriteProject, cursorContext: this.insightCursorContext }),
        insightExecutor: () => this.getInsightExecutor(),
        prepareInsight: id => this.prepareInsightDocument(id),
        insightEntities: payload => this.onInsightEntities(payload),
        insightHover: payload => this.openInsightHoverCard(payload),
        insightOpenDoc: payload => this.openInsightDocFile(payload),
        openBrowser: url => this.openBrowserTab(url),
        openPluginWorkspace: pluginId => {
          const plugin = this.dynamicPlugins.find(p => p.pluginId === pluginId)
          return !!plugin?.workspaceView && this.openPluginTab(pluginId) === true
        },
        openPluginWorkspaceInProject: (pluginId, projectId) => this.openPluginWorkspaceInProject(pluginId, projectId, getTaskProjectOptions),
        // C1: only a plugin whose declared global workspace view serves this entry may report it.
        declaresEntryPoint: (pluginId, entry) => !!entryViewOf(this.dynamicPlugins.find(p => p.pluginId === pluginId), entry),
        openConversation: async conversation => {
          if (!await this.resolveChatInterface()) return false
          return this.loadHistoryChat(conversation)
        },
        openAccount: () => this.openSettingsTab({ nav: 'account' }),
        importVoiceText: signal => new Promise(resolve => {
          this.handleFilePickerCancel()
          const finish = (text, fileId) => {
            signal.removeEventListener('abort', cancel)
            if (this.easyVoiceImportCallback === finish) this.easyVoiceImportCallback = null
            resolve(text ? { text, fileId } : null)
          }
          const cancel = () => { if (this.easyVoiceImportCallback === finish) this.showFilePicker = false; finish(null) }
          signal.addEventListener('abort', cancel, { once: true })
          this.handleEasyVoiceDocRequest(finish)
          if (signal.aborted) cancel()
        }),
        highlightVoice: ({ sentence, fileId }) => {
          if (fileId && String(this.getPluginActiveEditor()?.fileId) === String(fileId)) return this.handleTtsHighlight(sentence, fileId)
        },
        clearVoiceHighlight: ({ fileId }) => {
          if (fileId && String(this.getPluginActiveEditor()?.fileId) === String(fileId)) return this.handleTtsClearHighlight()
        },
        prepareFile: fileId => this.prepareSensitiveFile(fileId),
        redacted: (fileId, copy, exposedNames) => this.askAiAccessAfterRedaction(fileId, copy, exposedNames),
        chooseScope: signal => new Promise(resolve => {
          this.handleFilePickerCancel()
          const finish = scope => {
            signal.removeEventListener('abort', cancel)
            if (this.litigationScopeCallback === finish) this.litigationScopeCallback = null
            resolve(scope || null)
          }
          const cancel = () => {
            if (this.litigationScopeCallback === finish) this.showFilePicker = false
            finish(null)
          }
          signal.addEventListener('abort', cancel, { once: true })
          this.handleLitigationScopeSelect(finish)
          if (signal.aborted) cancel()
        }),
        chooseFile: signal => new Promise(resolve => {
          this.handleFilePickerCancel()
          const finish = file => {
            signal.removeEventListener('abort', cancel)
            if (this.desensitizeFileSelectCallback === finish) this.desensitizeFileSelectCallback = null
            resolve(file || null)
          }
          const cancel = () => {
            if (this.desensitizeFileSelectCallback === finish) this.showFilePicker = false
            finish(null)
          }
          signal.addEventListener('abort', cancel, { once: true })
          this.handleDesensitizeSelectFile(finish)
          if (signal.aborted) cancel()
        }),
      }
    },
    // dev-board#2055 S2a: until the live list arrives the rail draws the last known plugins, inert (pending look)
    railDynamicPlugins() {
      return this.dynamicPluginsLoaded ? this.dynamicPlugins : this.cachedRailPlugins
    },
    documentAvailablePlugins() {
      return this.dynamicPlugins.filter(p => p.pluginId !== 'insight' || this.insightDocFileId)
    },
    activeRightDynamicPlugin() { return this.documentAvailablePlugins.find(p => p.key === this.rightPaneKey) || null },
    activeBottomDynamicPlugin() { return this.dynamicPlugins.find(p => p.key === this.activeToolKey) || null },
    activeDynamicPlugin() {
      if (!this.leftPaneKey) return null
      return this.documentAvailablePlugins.find(p => p.key === this.leftPaneKey && hasPluginPanel(p)) || null
    },
    isExplorerPane() {
      return this.leftPaneKey === 'files' || this.leftPaneKey === 'plugin-search'
    },
    explorerSearchPlugin() {
      return this.dynamicPlugins.find(p => p.pluginId === 'search' && p.sidebarView) || null
    },
    leftPaneTitle() {
      if (this.isExplorerPane) return this.$t('config.sidebar.files')
      if (this.leftPaneKey === 'market') return this.$t('workbench.pluginMarket')
      // 停靠到左栏的工具面板（变量库/收藏夹/剪贴板）在 leftSidebarPlugins 里查不到，
      // 会掉进兜底显示成「资源管理器」——从注册表取它的 labelKey（dev-board#180）
      const movable = getMovablePanel(this.leftPaneKey, this.dockPanels)
      if (movable) return (movable.labelKey && this.$t(movable.labelKey)) || movable.label
      // 动态插件的标题在 getLeftSidebarPlugin（只认静态 + OFF_RAIL）里查不到，
      // 会掉进兜底显示成「资源管理器」——从 dynamicPlugins 直接取它的 label。
      if (this.activeDynamicPlugin) return (this.activeDynamicPlugin.labelKey && this.$t(this.activeDynamicPlugin.labelKey)) || this.activeDynamicPlugin.label || this.$t('workbench.explorerFallback')
      try {
        return getLeftSidebarPlugin(this.leftPaneKey)?.label || this.$t('workbench.explorerFallback')
      } catch (e) {
        return this.$t('workbench.explorerFallback')
      }
    },
    groupedMembers() {
      const groups = {
        admin: { label: MEMBER_GROUP_LABELS.admin, list: [] },
        member: { label: MEMBER_GROUP_LABELS.member, list: [] },
        client: { label: MEMBER_GROUP_LABELS.client, list: [] }
      }

      this.projectMembers.forEach(m => {
        if (m.role === 'ADMIN' || m.role === 'MANAGER' || m.id === this.project.managerId) {
          groups.admin.list.push(m)
        } else if (m.role === 'CLIENT') {
          groups.client.list.push(m)
        } else {
          groups.member.list.push(m)
        }
      })

      return [groups.admin, groups.member, groups.client].filter(g => g.list.length > 0)
    },
    checkedFileCount() {
      return Array.isArray(this.checkedFileIds) ? this.checkedFileIds.length : 0
    },
    activeFileLeft() {
      const file = this.leftFiles.find(f => f.id === this.activeFileIdLeft)
      if (file && !this.isTabVisible(file)) return null
      return file
    },
    activeFileRight() {
      const file = this.rightFiles.find(f => f.id === this.activeFileIdRight)
      if (file && !this.isTabVisible(file)) return null
      return file
    },
    // ——「依据」窗格（dev-board#182）——
    // 窗格开着没有（不管它停在右栏还是被拖去了左栏）。
    insightPaneOpen() {
      if (this.showAiPanel && this.rightPaneKey === 'plugin-insight') return true
      return this.leftPaneKey === 'plugin-insight' && !this.sidebarCollapsed
    },
    // 窗格绑哪份文档：聚焦那一侧的活跃 writer 文档，聚焦侧没有就看另一侧。
    // 只认 Writer——解析的是正文，表格/演示文稿没有可通读的段落。
    insightDocFile() {
      if (this.isChatMode && !this.chatCanvasVisible) return null
      const right = this.splitMode ? this.activeFileRight : null
      const order = this.focusedPane === 'right'
        ? [right, this.activeFileLeft]
        : [this.activeFileLeft, right]
      for (const f of order) if (this.isInsightDoc(f)) return f
      return null
    },
    insightDocFileId() { return this.insightDocFile ? this.insightDocFile.id : null },
    insightDocName() { return this.insightDocFile ? (this.insightDocFile.name || '') : '' },

    // 内嵌 LibreOffice 保活池（每 pane 一组常驻实例）：当前激活的 Office 文件
    // 必进池（即使 LRU 记账未跟上），其余按 libreLruKeys 保活。文件关闭
    // （出 leftFiles/rightFiles）时自然出池 → 组件卸载走现有 close 流程。
    leftLibreFiles() {
      return this.leftFiles.filter(f => this.useLibreEditor(f) &&
        !this.libreSpares.some(sp => sp.file && sp.file.id === f.id) && // 过继实例渲染自备胎槽
        (f.id === this.activeFileIdLeft || this.libreLruKeys.includes('left:' + f.id)))
    },
    rightLibreFiles() {
      return this.rightFiles.filter(f => this.useLibreEditor(f) &&
        (f.id === this.activeFileIdRight || this.libreLruKeys.includes('right:' + f.id)))
    },
    pdfPermissionIdentity() {
      const uid = this.currentUser?.id
      const owner = uid != null && this.project?.userId != null && String(uid) === String(this.project.userId)
      const member = (this.localProjectMembers || []).find(item => uid != null && String(item.userId) === String(uid))
      return JSON.stringify([uid, this.currentUser?.role, owner ? 'OWNER' : member?.role || null])
    },
    leftPdfFiles() {
      return this.leftFiles.filter(file => this.isPdfPreviewFile(file) &&
        (file.id === this.activeFileIdLeft || this.pdfKeepAliveKeys.includes('left:' + file.id)))
    },
    rightPdfFiles() {
      return this.rightFiles.filter(file => this.isPdfPreviewFile(file) &&
        (file.id === this.activeFileIdRight || this.pdfKeepAliveKeys.includes('right:' + file.id)))
    },
    // 网页标签保活池只在没有 BrowserView 能力的宿主（Web/H5）里开。
    // 桌面端**绝不能**开：那边 BrowserPane 挂载即 browser-create，一次挂 5 个
    // 就是 5 个 BrowserView 同时挂到窗口上（后台那几个会浮到最上层盖住界面，
    // 正是 utility-tools.md「无脑挂回全部」那条地雷），而桌面端的保活早已由
    // BrowserView detach 解决了（PR#401），本来就不需要池。
    webKeepAliveEnabled() {
      try {
        return !host.browser
      } catch (e) {
        return true
      }
    },
    // 与 leftLibreFiles 同形制：当前激活的网页标签必进池，其余按 LRU 保活，
    // 都用 v-show 藏而不是卸载——BrowserPane 在 Web 下是个 <iframe>，组件一卸载
    // 文档就没了，切回来只能按 tab.url 重新加载（那正是「切走再切回来丢内容」）。
    leftPluginTabs() {
      return this.pluginWorkspaceTabs(this.leftFiles)
    },
    rightPluginTabs() {
      return this.pluginWorkspaceTabs(this.rightFiles)
    },
    leftWebTabs() {
      if (!this.webKeepAliveEnabled) {
        const active = this.activeFileLeft
        return (active && this.isBrowserTab(active)) ? [active] : []
      }
      return this.leftFiles.filter(f => this.isBrowserTab(f) &&
        (f.id === this.activeFileIdLeft || this.webKeepAliveKeys.includes('left:' + f.id)))
    },
    rightWebTabs() {
      if (!this.webKeepAliveEnabled) {
        const active = this.activeFileRight
        return (active && this.isBrowserTab(active)) ? [active] : []
      }
      return this.rightFiles.filter(f => this.isBrowserTab(f) &&
        (f.id === this.activeFileIdRight || this.webKeepAliveKeys.includes('right:' + f.id)))
    },
    // 交给 AI 的「当前活跃文档」：聚焦窗格优先，虚拟标签（浏览器 / AI 计划 artifact /
    // 设置 / 广场详情 / 版本对比…）一律不算——判据与取值规则都在 activeTabContext.js
    // （dev-board#779 K8 ①，病灶见那份文件的注释）。
    currentActiveTab() {
      return pickActiveContextTab({
        focusedPane: this.focusedPane,
        activeFileLeft: this.activeFileLeft,
        activeFileRight: this.activeFileRight
      })
    },
    assistantFileOpen() {
      return isAssistantFileInFront(this)
    },
    computedActiveToolName() {
      const target = this.getActiveAiTargetFile()
      return target && target.name ? target.name : ''
    },
    // Staging Area Visibility:
    // 1. If files exist in staging -> Resident.
    // 2. If Dragging -> Show Staging Drop（文件关联的落点已改为编辑器画布本身，
    //    侧栏不再有关联区抢位）.
    showStagingArea() {
       // 1. User explicitly collapsed - respect their choice
       if (this.stagingManuallyCollapsed) return false;

       // 2. Explicitly pinned by user via sidebar button
       if (this.stagingPinned) return true;

       // 3. If staging area has files, show it (resident behavior)
       if (this.stagingFiles && this.stagingFiles.length > 0) return true;

       return this.fileLinkDrag.active;
    },
    stagedFileIds() {
       return (this.stagingFiles || []).map(f => f.id);
    }
    ,
    ocrHasSelection() {
      const s = this.ocrSel
      return Math.abs(s.x2 - s.x1) >= 6 && Math.abs(s.y2 - s.y1) >= 6
    },
    ocrSelectionStyle() {
      const s = this.ocrSel
      const left = Math.min(s.x1, s.x2)
      const top = Math.min(s.y1, s.y2)
      const w = Math.abs(s.x2 - s.x1)
      const h = Math.abs(s.y2 - s.y1)
      return {
        left: `${left}px`,
        top: `${top}px`,
        width: `${w}px`,
        height: `${h}px`
      }
    }
    ,
    ocrFrameImgStyle() {
      const v = this.ocrFrameView
      if (!v) return {}
      const dx = Number(v.dx)
      const dy = Number(v.dy)
      const vw = Number(v.vw)
      const vh = Number(v.vh)
      const scale = Number(v.scale)
      if (!Number.isFinite(dx) || !Number.isFinite(dy) || !Number.isFinite(vw) || !Number.isFinite(vh) || !Number.isFinite(scale) || scale <= 0) {
        // 兜底：不提供 style，让图片按 inset:0 全屏显示，避免“网页消失但看不到截图底图”
        return {}
      }
      const dw = vw * scale
      const dh = vh * scale
      return {
        left: `${dx}px`,
        top: `${dy}px`,
        width: `${dw}px`,
        height: `${dh}px`
      }
    }
    ,
    // ——— 面板停靠（dev-board#180）———
    // 三个 dock 的分配，唯一出处是 config/panelRegistry.js 的纯函数 resolveDocks
    // 全部带侧栏视图的插件面板，不看「依据」此刻有没有可解析的文档（右栏 tab 条按它排，问题 12）
    allDockPanels() {
      if (this.isClientView) return []
      return this.dynamicPlugins.filter(plugin => plugin.sidebarView).map(plugin => ({
        ...plugin, defaultDock: plugin.sidebarView.defaultDock, allowedDocks: plugin.sidebarView.allowedDocks,
      }))
    },
    // 此刻可用的面板（「依据」没有 Word 文稿时不在内）：左栏、菜单、拖放都按它判定
    dockPanels() {
      const available = new Set(this.documentAvailablePlugins.map(p => p.key))
      return this.allDockPanels.filter(p => available.has(p.key))
    },
    panelDocks() {
      const docks = resolveDocks(this.panelDockOverrides, this.dockPanels)
      if (this.hasNamedProject) return docks
      // 无项目态：可停靠面板里只有剪贴板是全局的（收藏夹 / 语音 / 依据都挂在项目上）
      const keep = (list) => list.filter(p => (NO_PROJECT_PANE_KEYS.includes(p.key) || isGlobalPlugin(p)))
      return { left: keep(docks.left), right: keep(docks.right), bottom: keep(docks.bottom) }
    },
    // 底部抽屉的 tab 列表（原 WORKBENCH_TOOLS）。底栏 tab 条与状态条工具入口同源消费，
    // 面板被搬到左/右之后这里自动少一项，两处一起变。
    bottomToolsList() {
      return this.panelDocks.bottom.map(p => ({ key: p.key, label: (p.labelKey && this.$t(p.labelKey)) || p.label }))
    },
    // 停靠到右侧、此刻可用的面板（右栏 tab 条用的是下面的 rightDockTabs）
    rightDockPanels() {
      return this.panelDocks.right.map(p => ({ key: p.key, label: (p.labelKey && this.$t(p.labelKey)) || p.label }))
    },
    // 右栏 tab 条：按全部面板排，此刻不可用的（没打开 Word 文稿时的「依据」）标 disabled 而不是拿掉，
    // tab 条不随开关文档出现 / 消失，AI 头部不再跳动（问题 12）。无项目态的过滤与 panelDocks 同口径。
    rightDockTabs() {
      const docks = resolveDocks(this.panelDockOverrides, this.allDockPanels)
      const right = this.hasNamedProject
        ? docks.right
        : docks.right.filter(p => (NO_PROJECT_PANE_KEYS.includes(p.key) || isGlobalPlugin(p)))
      const available = new Set(this.rightDockPanels.map(p => p.key))
      return right.map(p => ({
        key: p.key,
        label: (p.labelKey && this.$t(p.labelKey)) || p.label,
        disabled: !available.has(p.key),
      }))
    },
    // 右键「移到…」菜单的选项：只列这个面板允许的 dock，当前所在的那一档置灰
    dockMenuOptions() {
      const key = this.dockMenu.panelKey
      if (!key) return []
      const cur = resolveDock(key, this.panelDockOverrides, this.dockPanels)
      return DOCKS
        .filter(d => isDockAllowed(key, d, this.dockPanels))
        .map(d => ({
          dock: d,
          label: this.$t('workbench.dockTo' + d.charAt(0).toUpperCase() + d.slice(1)),
          disabled: d === cur
        }))
    },
    dockMenuTitle() {
      const p = getMovablePanel(this.dockMenu.panelKey, this.dockPanels)
      return p ? (p.labelKey && this.$t(p.labelKey)) || p.label : ''
    },
    // 拖拽中的面板允许落到哪几个 dock（决定投放高亮层渲染哪几块）
    dockDropZones() {
      const key = this.draggingPanelKey
      if (!key) return []
      return DOCKS.filter(d => isDockAllowed(key, d, this.dockPanels)).map(d => ({
        dock: d,
        label: this.$t('workbench.dockTo' + d.charAt(0).toUpperCase() + d.slice(1))
      }))
    },
    isMovablePanel() {
      return key => isMovablePanel(key, this.dockPanels)
    }
    ,
    isDesktopApp() {
      try {
        return host.ocr
      } catch (e) {
        return false
      }
    },
    visibleFileActions() {
      // 显示更多操作，因为现在有单独一行了
      return this.FILE_TREE_QUICK_ACTIONS
    },
    moreFileActions() {
      return []
    }
  },
  beforeUnmount() {
    if (this._onMergeNeighbors) uni.$off(MERGE_NEIGHBORS_EVENT, this._onMergeNeighbors)
    clearTimeout(this._selectionRefreshTimer)
    this.resetPdfPreviewPool()
    this._pdfPreviewRefs = {}
    this._openWorkbenchMounted = false
    unregisterOpenWorkbench(this)
    this.leaveChat()
    this.cancelFileTreePdfExport()
    this.unbindTabsWheel()
    this._comparisonDisposed = true
    clearInterval(this._mergeElapsedTimer)
    this.stopFirmLeftRuns?.()
    clearInterval(this._relativeTimeTimer)
    this._relativeTimeTimer = null
    this.stopVersionStatusUpdates()
    this.stopMessageCenterBadge()
    this.unregisterOverviewTree?.()
    this.trapSwitcherTab?.(false)
    clearTimeout(this._dailyDigestTimer)
    this.stopAssistants()
    this._stopPluginUpdateChecks?.()
    this._stopMarketAutoUpdates?.()
    this._ddClientPollStopped = true
    clearTimeout(this._ddClientPollTimer)
    clearTimeout(this._historySearchTimer)
    this.disposeRestartRecovery()
    unregisterQuitSave(this)
    if (this._onPluginOpenSettings) uni.$off('awd:plugin-open-settings', this._onPluginOpenSettings)
    if (this._onOpenMarketDetail) uni.$off('awd:open-market-detail', this._onOpenMarketDetail)
    // 标签快照（dev-board#1049）：卸载前把节流中的那次写掉
    this.flushTabSnapshot()
    if (typeof window !== 'undefined' && this._onTabSnapshotPageHide) {
      window.removeEventListener('pagehide', this._onTabSnapshotPageHide)
    }
    this.closeDocumentLinkPreview()
    this.disposeThemeSwitch()
    clearTimeout(this._switcherWarmTimer)
    // 多实例守卫：只清掉指向自己的活跃指针；返回上一个本页实例时由其 onShow 重新接管
    if (typeof window !== 'undefined' && window.__checkbaActiveOverviewVm === this) {
      window.__checkbaActiveOverviewVm = null
    }
    // 菜单栏命令订阅必须摘掉，理由同下面的广场订阅（多实例）
    this.unregisterMenuCommands()
    // 后台任务状态轮询清理
    if (this.convStatusPollTimer) { clearInterval(this.convStatusPollTimer); this.convStatusPollTimer = null }
    this.stopCollabPolling({ dispose: true })
    // 广场变更订阅必须摘掉：本页是 navigateTo 打开的，页面栈里会存在多个实例，
    // 不退订就每回来一次多一份订阅，同一个事件被处理 N 次（剪贴板那次事故的同款）
    if (this._onMarketChanged) {
      uni.$off('awd:market-changed', this._onMarketChanged)
      uni.$off('awd:market-changed-from-sidebar', this._onMarketChanged)
      uni.$off('awd:open-evidence-target', this._onOpenEvidenceTarget)
      this._onMarketChanged = null
    }
    // 余额刷新 / 打开设置 订阅（mounted 挂的，按引用摘）
    if (this._onWalletRefresh) {
      uni.$off('awd:wallet-refresh', this._onWalletRefresh)
      this._onWalletRefresh = null
    }
    if (this._onAccountChanged) {
      uni.$off(ACCOUNT_CHANGED_EVENT, this._onAccountChanged)
      this._onAccountChanged = null
    }
    if (this._onIdentityUpdated) {
      uni.$off('awd:identity-updated', this._onIdentityUpdated)
      this._onIdentityUpdated = null
    }
    if (this._onConsentRequired) {
      uni.$off('awd:consent-required', this._onConsentRequired)
      this._onConsentRequired = null
    }
    if (this._onOpenSettings) {
      uni.$off('awd:open-settings', this._onOpenSettings)
      this._onOpenSettings = null
    }
    if (this._onOpenVault) {
      uni.$off('awd:open-vault', this._onOpenVault)
      this._onOpenVault = null
    }
    if (this._onOpenLawFirmPlugin) {
      uni.$off('awd:open-lawfirm-plugin', this._onOpenLawFirmPlugin)
      this._onOpenLawFirmPlugin = null
    }
    if (this._onCloseFileTab) { uni.$off('awd:close-file-tab', this._onCloseFileTab); this._onCloseFileTab = null }
    if (this._onFileRestored) { uni.$off('awd:file-restored', this._onFileRestored); this._onFileRestored = null }
    if (this._onFilesChangedSyncTabs) {
      uni.$off('awd:files-changed', this._onFilesChangedSyncTabs)
      this._onFilesChangedSyncTabs = null
    }
    if (this._onEditorAiPrompt) {
      uni.$off(AI_PROMPT_EVENT, this._onEditorAiPrompt)
      this._onEditorAiPrompt = null
    }
    if (this._onEditorSelectionChanged) {
      uni.$off('awd:selection-changed', this._onEditorSelectionChanged)
      this._onEditorSelectionChanged = null
    }
    if (this._onAiChangesWithdrawn) {
      uni.$off(AI_CHANGES_WITHDRAWN, this._onAiChangesWithdrawn)
      this._onAiChangesWithdrawn = null
    }
    if (this._onAppLanguageChanged) {
      uni.$off(APP_LANGUAGE_EVENT, this._onAppLanguageChanged)
      this._onAppLanguageChanged = null
    }
    // IDE 化聚焦刷新监听清理（本实例自己加的，直接摘）
    if (typeof window !== 'undefined' && this._localFocusRefresh) {
      window.removeEventListener('focus', this._localFocusRefresh)
      this._localFocusRefresh = null
    }
    if (typeof window !== 'undefined' && this._ideKeymapHandler) {
      window.removeEventListener('keydown', this._ideKeymapHandler, true)
      this._ideKeymapHandler = null
    }
    if (typeof window !== 'undefined' && this._historyEscHandler) {
      window.removeEventListener('keydown', this._historyEscHandler, true)
      this._historyEscHandler = null
    }
    clearTimeout(this._libreSpareTimer)
    clearTimeout(this._librePressureTimer)
    this.teardownResponsiveListener()
    if (this._overlayDismiss) this._overlayDismiss()
    // Epic #43: 解绑 ⌘⇧O 嵌入式编辑器监听
    // 清理轮询定时器
    if (this.fileInfoPollingIntervals) {
      Object.values(this.fileInfoPollingIntervals).forEach(intervalId => {
        if (intervalId) clearInterval(intervalId)
      })
    }
    // 清理拖拽监听
    try {
      this.stopResize()
    } catch (e) {
      // ignore
    }

    // 清理剪贴板监听
    this.unbindClipboardListener()

    // OCR 全局监听清理（防止残留导致无法点击/拖拽）
    try {
      this.unbindOcrGlobalListeners()
    } catch (e) {
      // ignore
    }
    // OCR 屏幕共享 stream 释放：startOcrCapture 里"授权一次后保持 stream"是刻意设计
    // （同一页内反复截图不用每次都弹系统的"选择要共享的窗口"选择器），所以 closeOcrOverlay
    // 关闭浮层时不停轨道；但这意味着必须在离开这个页面实例时兜底停掉，否则浏览器
    // 「正在共享屏幕」指示条会一直挂着，且产品内没有任何操作能关闭它。stopOcrCapture
    // 就是干这件事的，此前全仓没有调用点。
    try {
      this.stopOcrCapture()
    } catch (e) {
      // ignore
    }
    // Desktop：解绑网核标记监听
    try {
      if (this._desktopWebMarkUnsub) this._desktopWebMarkUnsub()
    } catch (e) {
      // ignore
    }
    this._desktopWebMarkUnsub = null

    // Desktop：解绑 window.open(id='renderer') 消费监听
    try {
      if (this._desktopRendererOpenUnsub) this._desktopRendererOpenUnsub()
    } catch (e) {
      // ignore
    }
    this._desktopRendererOpenUnsub = null

    // Desktop：解绑内部链接打开监听
    try {
      if (this._desktopOpenInternalUnsub) this._desktopOpenInternalUnsub()
    } catch (e) {
      // ignore
    }
    this._desktopOpenInternalUnsub = null

    // WPS iframe：内部链接 postMessage 监听清理
    try {
      if (this._wpsInternalMsgHandler && typeof window !== 'undefined') {
        window.removeEventListener('message', this._wpsInternalMsgHandler)
      }
    } catch (e) {
      // ignore
    }
    this._wpsInternalMsgHandler = null
    try {
      // 只删除自己安装的处理器：无条件 delete 会把栈下方旧实例还在用的处理器一并删掉
      // （A→B 再返回后 A 的 WPS 内链失效）；A 的接管在 onShow 里完成
      if (typeof window !== 'undefined' && this._wpsInternalLinkFn && window.__checkbaHandleInternalLink === this._wpsInternalLinkFn) {
        delete window.__checkbaHandleInternalLink
      }
    } catch (e) {
      // ignore
    }
    this._wpsInternalLinkFn = null

    // Desktop：解绑 OCR 选区结果监听
    try {
      if (this._desktopOcrSelectionUnsub) this._desktopOcrSelectionUnsub()
    } catch (e) {
      // ignore
    }
    this._desktopOcrSelectionUnsub = null
    try {
      if (this._desktopOcrSelectionErrUnsub) this._desktopOcrSelectionErrUnsub()
    } catch (e) {
      // ignore
    }
    this._desktopOcrSelectionErrUnsub = null

    // 网核拖拽清理
    try {
      this.stopWebLinkDrag()
    } catch (e) {
      // ignore
    }

    // Stop Activity Tracking
    this.stopActivityTracking()

    // Desktop：本页的浏览器标签随页面一起消失，对应的 BrowserView 必须销毁。
    // BrowserPane 卸载时只 detach（保活，切标签不丢内容），销毁的责任因此落在
    // 「标签真的没了」的两处：closeFile 与这里。漏掉就是主进程里的 view 泄漏。
    this.destroyAllBrowserViews()

    // Cleanup manual event listener removed
  },
  onLoad(query) {
    this.initializeChatViewMode?.(query || {})
    this.startShellFirst?.()
    this.registerOverviewTree?.()
    // 客户成员不做工作记录：挂起采集，下面三处也不再开启
    if (this.isClientView) activityTracker.stop()
    this.initRestartRecovery(query || {})
    this._restartProjectReady = Promise.resolve()
    this._collabDisposed = false
    this.pageEnterTime = Date.now()
    this.loadLicenseMode()
    this.loadWalletBalance()
    // 官网链接预热：本页有两处「跳官网」（试用 chip、缓存区满弹窗），都是同步取地址。
    // 不预热的话第一次点击只能拿到兜底站点，国际站用户会被送到没有他账户的站
    loadSiteLinks()
    if (query && query.id) {
      this.projectId = Number(query.id)
      this.recallOverviewAccess?.()
      this.looseWorkspaceHint = query.loose === '1'
      // 以服务端类型决定项目侧初始化，独立文件工作区不进最近项目。
      this._deepLinkConversation = query.conversationId || query.restartConversation || ''
      this._restartProjectReady = this.loadProjectInfo()

      // 概览页的 AI 对话列表点进来时带着 conversationId：把那条历史会话真打开。
      // 面板还没挂上也直接调：loadHistoryChat 自己会等，这期间按「正在打开」处理。
      this.restoreFirmPanes?.(query.conversationId ? String(query.conversationId) : null)
      if (query.conversationId) {
        const pendingConversationId = String(query.conversationId)
        // 深链指定了会话：它赢过「恢复上次」，否则两条路会同时调 loadHistoryChat
        this.restoredLastConversation = true
        if (!this.showAiPanel) this.toggleAiPanel()
        this.loadHistoryChat({ conversationId: pendingConversationId })
      }
      // 从别的案件点「新对话」进来：不把上次那段拉回来
      if (query.newChat === '1') {
        this.restoredLastConversation = true
        this.restoreMainDraft?.()
      }
      // 每次进入项目默认展示 AI（dev-board#1419）；只在 onLoad 打开一次，
      // 不在 onShow 或账户刷新中重开，尊重本次访问中的手动关闭。
      if (!this.showAiPanel) this.toggleAiPanel()

    } else {
      // 无项目态（dev-board#1047）：启动的落点。不建暂存区、不拉成员与协作状态；
      // 应用菜单「最近打开」原来由启动页顺手同步，启动页不再拉项目清单之后挪到这里（静默）。
      syncRecentToMenuFetching()
      // 首次启动的「可选组件」面板：原挂在项目列表页 onLoad，启动落点换了它跟着搬
      this.maybePromptOptionalComponents()
    }
    this.showWelcomeOnStartup = loadShowWelcomeOnStartup(uniStorage)

    const user = getCurrentUser()
    if (user) {
      this.userDisplayName = user.displayName || this.userDisplayName
      this.currentUser = user
    }
    // 本地缓存只是首屏兜底：local-mode 免登下 checkba_user 永远为空，头像会
    // 一直停在首字母占位符。照 project-list.vue 的 loadUserInfo 写法补一次真实接口，
    // 失败静默回退本地缓存，不阻塞首屏。
    this.loadRealUserInfo()

    // 面板初始化不能挂在登录态上：桌面免登（PR-A 去登录）后本地存储里没有
    // checkba_user，user 为 null——原先整段包在 if (user) 里，进项目左栏永远停在
    // 占位符（app-e2e J4 抓到：文件树/工具行不渲染，直到手动点一次左栏图标）。
    // CLIENT 角色默认 dd-files 的分支只对浏览器登录态（客户访问码）有意义，保留。
    // 面板停靠位（dev-board#180）是本机习惯、不分项目，必须在恢复 leftPaneKey 之前读，
    // 下面的 normalizeDockSelections 才知道存量的 leftPaneKey 还在不在左栏。
    this.loadPanelDocks()
    // rail 图标顺序（dev-board#204）：同为本机习惯，跟停靠位一起在首帧前恢复
    this.loadRailOrder()
    // 左栏收起状态（dev-board#727）：同为本机习惯，不带 projectId
    this.sidebarCollapsed = loadSidebarCollapsed(uniStorage, !this.hasNamedProject)
    this.initThemeSwitch()

    // 存储键：有项目按项目分，无项目落 global_*（此前无项目态写的是 project_null_*）
    const savedKey = uni.getStorageSync(workbenchStorageKey(this.projectId, 'leftPaneKey'))
    if (!this.hasNamedProject) {
      // 无项目态仅恢复全局面板；旧项目入口由欢迎页承接，默认收起侧栏。
      this.leftPaneKey = isPaneAllowedWithoutProject(savedKey) ? savedKey : NO_PROJECT_DEFAULT_PANE
    } else if (savedKey && user && user.role === 'CLIENT') {
        // CLIENT 只有 dd-files 这一个面板，存量值原样用（migrate 会把它映射成
        // files，那对客户是错的——他看不到资源管理器）
        this.leftPaneKey = savedKey === 'projects' ? 'dd-files' : savedKey
    } else if (savedKey) {
        // 存量值可能指向已经不存在的 key（语音合并前的 easyvoice /
        // meeting-recorder、已下线的 shareholder-meeting、对律师隐藏的 dd-files）。
        // 不映射就会落在一个没有面板分支命中的 key 上：左栏是「加载中…」占位符、
        // rail 上一个高亮的按钮都没有，看上去就是坏了。
        this.leftPaneKey = migrateLeftPaneKey(savedKey)
    } else if (user && user.role === 'CLIENT') {
        this.leftPaneKey = 'dd-files'
    } else {
        this.leftPaneKey = 'files'
    }
    // 存量 leftPaneKey 可能指向一个已经被搬去右侧/底部的面板（语音），
    // 那样左栏会渲染成「加载中…」占位符——按停靠分配校一遍，不在左栏就回落资源管理器。
    this.normalizeDockSelections()
    if (this.isLooseWorkspace || !this.leftPaneKey) this.sidebarCollapsed = true

    if (query?.pane === 'files' && this.hasNamedProject && user?.role !== 'CLIENT') {
      this.showCurrentProjectFiles()
    }

    // Restore active tabs for this project/mode
    const savedActiveTabs = uni.getStorageSync(workbenchStorageKey(this.projectId, 'activeTabsByMode'))
    if (savedActiveTabs) {
      this.lastActiveIdsByMode = savedActiveTabs
      const mode = this.leftPaneKey || 'files'
      if (savedActiveTabs.left[mode]) this.activeFileIdLeft = savedActiveTabs.left[mode]
      if (savedActiveTabs.right[mode]) this.activeFileIdRight = savedActiveTabs.right[mode]
    }
    // 登录态下启用剪贴板记录（仅记录本应用能感知到的 paste / 复制按钮）
    this.bindClipboardListener()

    // H5 按方法名编译 uni API；传裸 uni 或在方法组读全局 uni 都会拿到空壳。
    this.$tabStorage = {
      getStorageSync: (key) => uni.getStorageSync(key),
      setStorageSync: (key, value) => uni.setStorageSync(key, value),
    }
    // 标签快照（dev-board#1049）：恢复上次的标签条、激活标签与分屏（快照优先于上面 activeTabsByMode
    // 的旧记忆）。恢复完再决定要不要开欢迎页、要不要开日程深链——
    // 无项目态启动时「启动时显示欢迎页」只在什么都没恢复出来时生效（同 VS Code 的 startupEditor：
    // 恢复了编辑器就不另开欢迎页；快照里本来就有欢迎标签则照恢复）。
    this.startOverviewEarly?.(query)
    this.restoreTabSnapshot().then(async (restored) => {
      if (this._layoutUnconfirmed && await this.confirmNewUser(async () => (await getMyProjects()).filter(item => !isQuickstartSampleProject(item)))) this.initializeChatViewMode(query)
      if (!this.hasProject && !this.isChatMode && this.showWelcomeOnStartup && !restored) this.openWelcomeTab()
      // 兼容旧项目列表直链，等快照恢复后再激活欢迎页目录。
      if (query?.pane === 'projects') this.openProjectsPane()
      // 深链文件须等标签恢复完成，避免新标签被旧快照覆盖。
      if (query?.openFileId) this.openPendingLocalFile(Number(query.openFileId))
      // ui.openWorkspace({ projectId }) reloaded into this project: show the plugin's workspace here.
      if (query?.openPlugin && this.hasProject) { await this._restartProjectReady; this.openPendingPluginWorkspace(String(query.openPlugin)) }
      if (query?.inviteMembers === '1' && this.hasProject) this.showInviteModal = true
      if (query?.tab === 'messages') this.openMessageCenterTab()
      if (query?.messageId) this.resolveMessageTarget(query.messageId)
      // 交办回报「打开交办列表」跨项目进来（dev-board#2509）
      if (query?.assignments === '1' && this.hasProject) { await this._restartProjectReady; this.openAssignmentsList(this.projectId) }
      // 日历薄壳页 / 提醒通知转进来时带 ?tab=calendar&focus=&group=（dev-board#1048）
      if (query && query.tab === 'vault') this.openVaultTab()
      if (query?.tab === 'assistant') this.openAssistantTab(query.assistantId || null, { conversationId: query.conversationId || null })
      if (query && query.tab === 'calendar') {
        this.openCalendarTab({ focus: query.focus || '', group: query.group || '' })
      }
      if (this.isChatMode && !(await this.switchViewMode(this.viewMode)) && !this.hasProject) {
        // 默认的临时工作区没建成：退回工作台，别留一片空白
        this.viewMode = 'ide'
        this.openWelcomeTab()
      }
      await this.$nextTick() // 上面刚改过布局的话，先让 viewMode 的监听收完旧提示，别把这一条也收了
      this.nudgeFirmLayout()
    }).catch((error) => {
      console.error('[project-overview] 初始化对话模式失败', error)
      uni.showToast({ title: errorText(error, this.$t('workbench.chatMode.scratchFailed')), icon: 'none' })
    }).finally(() => {
      this._openWorkbenchRestored = true
      this.maybeRegisterOpenWorkbench()
      this.tabsRestored = true
      Promise.resolve(this._restartProjectReady).then(() => this._restartRecovery?.start(query || {}))
    })
    if (typeof window !== 'undefined') {
      // 刷新 / 关窗时节流中的那次写可能来不及：pagehide 同步补一次
      this._onTabSnapshotPageHide = () => this.flushTabSnapshot()
      window.addEventListener('pagehide', this._onTabSnapshotPageHide)
    }

    this.loadDynamicPlugins() // Fetch dynamic plugins
    this.loadEnabledSkills() // 左栏插件位按 skill 启停过滤（诉讼可视化默认不安装）

    // 广场安装、卸载或启停后，同时刷新 skill 门控与动态插件入口。
    // 左栏列表面板和中栏详情 tab 各发一个事件，两处操作都应立即反映到 rail。
    this._onMarketChanged = () => Promise.all([this.loadEnabledSkills(), this.loadDynamicPlugins()])
    this._onPluginOpenSettings = ({ pluginId }) => this.openMarketDetail({ kind: 'plugin', id: pluginId, projectId: this.projectId })
    uni.$on('awd:plugin-open-settings', this._onPluginOpenSettings)
    // 对话里「已创建 Skill」卡片的「查看与发布」：打开该 Skill 的广场详情标签
    this._onOpenMarketDetail = (spec) => { if (spec && spec.kind && spec.id) this.openMarketDetail(spec) }
    uni.$on('awd:open-market-detail', this._onOpenMarketDetail)
    uni.$on('awd:market-changed', this._onMarketChanged)
    uni.$on('awd:market-changed-from-sidebar', this._onMarketChanged)
    // Web 插件 evidence.locate（PluginPane）要打开底稿：整个 payload（{fileId, locator, linkKey}）
    // 交给 onOpenEvidenceTarget → openFileLinkTarget(target, side)。后者读 target.fileId，
    // 只传裸 fileId 会变成 Number(undefined) 静默返回（复核 F1）。
    this._onOpenEvidenceTarget = (p) => this.onOpenEvidenceTarget(p)
    uni.$on('awd:open-evidence-target', this._onOpenEvidenceTarget)
  },
  onShow() {
    this.maybeRegisterOpenWorkbench()
    // 多实例守卫：本实例重新可见（如从个人中心返回）时接管全局事件与 WPS 内链处理，
    // 否则全局指针仍指向已销毁/被覆盖的后进实例
    if (typeof window !== 'undefined') {
      window.__checkbaActiveOverviewVm = this
      if (this._wpsInternalLinkFn) window.__checkbaHandleInternalLink = this._wpsInternalLinkFn
    }
    // 重新成为活跃实例后确保有预热备胎（mounted 时可能因非活跃被跳过）
    this.scheduleLibreSpare()
    // 菜单栏：重新接管（页面栈里可能有别的实例刚交出去）
    this.registerMenuCommands()
    this.refreshLocalizedLabels?.()

    // 从设置页返回时刷新授权/账户 chip（用户可能刚连接或断开账户）
    this.loadLicenseMode()
    // 余额 chip 同一时机刷新（可能刚充值/购买过；后端带 TTL 缓存，不怕频繁）
    this.loadWalletBalance()

    // Sync UI state
    this.isRecording = this.hasNamedProject && !this.isClientView && activityTracker.getRecordingState()

    // Reload members to ensure up-to-date list
    if (this.projectId) {
        this.loadProjectMembers()
        this.refreshProjectOverview?.()
    }

    // Start/Resume Activity Tracking
    if (this.hasNamedProject && this.project.name) {
         this.startActivityTracking()
    }

    // Desktop：仅在工作区页面展示 BrowserView（否则会“飘”到其它页面）
    // 注意尊重弹窗状态：若返回页面时仍有全屏弹窗打开，保持隐藏
    try {
      if (this.isDesktopApp && host.browser && host.browser.setViewsVisible) {
        host.browser.setViewsVisible({ visible: !this.desktopOverlayActive }).catch(() => {})
      }
    } catch (e) {
      // ignore
    }
  },
  onHide() {
    // A minimized window still owns live editors; keep its save guard until unload.
    // 菜单栏：本页被盖住（去了个人中心/设置页）就交出去。实例还活着，
    // onShow 会重新接管——但期间菜单不能继续亮着工作台那一堆条目。
    // 窗口最小化/被遮挡/锁屏也会触发 onHide，那时本页仍是当前页，不交（见 menuCommands.js）。
    this.releaseMenuOnHide()
    // 最小化 / 锁屏 / 去设置页：只结束当前计时段，不关录制（onShow 接着记当前标签）
    activityTracker.flushActiveSession()

    // Desktop：离开工作区页面（如去个人中心）必须隐藏 BrowserView
    try {
      if (this.isDesktopApp && host.browser && host.browser.setViewsVisible) {
        host.browser.setViewsVisible({ visible: false }).catch(() => {})
      }
    } catch (e) {
      // ignore
    }
  },
  onUnload() {
    this.leaveChat()
    this.stopFirmLeftRuns?.()
    this.stopVersionStatusUpdates()
    this.cancelFileTreePdfExport()
    this.disposeRestartRecovery()
    unregisterQuitSave(this)
    this.stopCollabPolling({ dispose: true })
    this._openWorkbenchMounted = false
    unregisterOpenWorkbench(this)
    this.closeDocumentLinkPreview()
    // Replace simple page view log with ActivityTracker stop
    this.stopActivityTracking()

    // 兜底：页面销毁也隐藏
    try {
      if (this.isDesktopApp && host.browser && host.browser.setViewsVisible) {
        host.browser.setViewsVisible({ visible: false }).catch(() => {})
      }
    } catch (e) {
      // ignore
    }
  },
  mounted() {
    this.loadFirmWidths()
    // 先把项目清单取回来，第一次打开切换器也不用等
    this._switcherWarmTimer = setTimeout(() => { if (!this.switcherProjects.length) this.loadSwitcherProjects() }, 1500)
    this._onMergeNeighbors = () => this.refreshMergeNeighborUnseen()
    uni.$on(MERGE_NEIGHBORS_EVENT, this._onMergeNeighbors)
    this.refreshMergeNeighborUnseen()
    // dev-board#2034: listen before the first check fires, so automatic updates run after it
    this._stopMarketAutoUpdates = startMarketAutoUpdates()
    this._stopPluginUpdateChecks = startPluginUpdateChecks()
    startHostEntries()
    this._ddClientPollStopped = false
    this.pollDdClientInbox()
    registerQuitSave(this, async () => {
      if (this._projectVersionBusy) return { failed: 1 }
      const unsaved = new Set()
      const result = await flushDirtyEditors(this._libreRefs, [this._plainTextRefs, this._drawioRefs], { timeoutMs: 0, final: true, unsaved })
      this.flushTabSnapshot()
      return { ...result, unsaved: [...unsaved] }
    })
    // 多实例守卫：本页经 navigateTo 反复进入时页面栈里会有多个存活实例，每个都在
    // mounted 绑定了全局（ipcRenderer/window 级）监听；全局事件只让最近展示的实例
    // 处理，否则一次事件触发 N 份副作用（与 PR#148 剪贴板重复入库同源）
    if (typeof window !== 'undefined') window.__checkbaActiveOverviewVm = this
    this.startMessageCenterBadge()
    this.startAssistants()
    // 本机事项提醒（dev-board#899）：模块级单例、幂等
    startTaskReminders()
    // 当日事项摘要（每天一次，顺带写入 taskStore.global.summary，左栏「项目」面板的概览条读它）。
    // 原挂在项目列表页 mounted，启动落点换成工作台外壳之后搬来（dev-board#1047）。CLIENT 看不到事项。
    // 显示在底部状态栏：全局 toast 的位置正好盖住项目概览的主角（dev-board#2641）
    if (!this.isClientView) todayDigest({ show: (text) => this.showDailyDigest(text) }).catch((e) => console.warn('[project-overview] 事项摘要读取失败', e))
    readLocalMode().then((v) => { this.localMode = v })
    // 标签栏的滚轮横滚：只能原生挂（模板 @wheel 收到的是 uni 重建过的普通对象，
    // 见 utils/horizontalWheel.js），所以 DOM 就绪后挂一次，beforeUnmount 摘掉。
    this.$nextTick(() => this.rebindTabsWheel())
    // 三方合并的编排器（spec §5.2）。依赖全部在这里注入：引擎实例从保活池借、
    // api 与文案从本页取——组合函数自己不 import 任何东西，好让它能被 node --test 直接跑。
    this._documentMerge = useDocumentMerge({
      projectId: this.projectId,
      state: this.documentMergeState,
      isDesktop: () => isDesktopHost(),
      t: (key, params) => this.$t(key, params),
      toast: (title) => uni.showToast({ title, icon: 'none' }),
      getExecutorForHiddenInstance: () => this.acquireLibreHiddenInstance(),
      releaseHiddenInstance: (handle) => this.releaseLibreHiddenInstance(handle),
      fetchMergeInputs,
      buildMergeDraft,
      api: { postMergeResolveFile, postMergeResolveStructured, resolveAdopt, resolveCloudMerge, resolveSessionEnd },
      reloadFiles: async (ids) => {
        const reloaded = await this.onVersionReloadFiles(ids || [])
        // 自动合并收尾之后必须把版本面板也刷一次。撞冲突时 onCollabConflict 已经把人送到
        // 了版本面板（裁决弹窗随它那一次 /status 弹出来），而合并是在那之后几秒才完成的——
        // 不刷的话面板一直端着合并前那份 /status，律师面对一个说着「已合并」、点「就按我
        // 选的来」只会报错的裁决窗。collabRefreshToken 的 watcher 就是 VersionPanel 的
        // refresh()（见 VersionPanel.vue :192），这一条也是三语境通用的。
        // app-e2e J14 实测：不重叠的 xlsx+pptx 已经静默合好并落成一版，弹窗却还在。
        this.collabRefreshToken += 1
        // 顶栏协作 chip 读的是本页的 collabCloud 快照，不随 VersionPanel 的 refresh 变；
        // 不补这一趟，自动合并收尾后 chip 会继续说「同事交了新稿 · N 版」直到 120 秒轮询
        // （真机走查截图：toast 已出、面板已「和大家的稿一致」、chip 仍是旧话）。
        this.fetchCollabState({ online: false }).catch(() => {})
        return reloaded
      },
      openOverview: () => this.goHandleAdoptConflict(),
    })
    // 余额刷新事件（充值弹窗 / SKU 购买成功后 emit）。页面栈多实例地雷：mounted 挂、
    // beforeUnmount 必须按引用 $off，否则每回来一次多一份订阅。
    this._onWalletRefresh = (payload) => this.loadWalletBalance(!!(payload && payload.fresh))
    uni.$on('awd:wallet-refresh', this._onWalletRefresh)
    // 账户连上 / 断开（登录弹层成功、utils/signOut.js，dev-board#1046）：rail 账户入口的头像、余额抬头、
    // 宽限提示都读本页的授权状态与余额，就地重拉，不刷新页面。刻意不加 isActiveOverviewInstance 守卫：
    // 每个实例只刷自己的数据，栈里被压着的那个回来时也该是新状态（同 awd:wallet-refresh）。
    this._onAccountChanged = () => Promise.all([
      this.onCollabAccountChanged(), this.refreshAccountState(),
    ])
    uni.$on(ACCOUNT_CHANGED_EVENT, this._onAccountChanged)
    this._onAppLanguageChanged = () => {
      this.refreshLocalizedLabels?.()
    }
    uni.$on(APP_LANGUAGE_EVENT, this._onAppLanguageChanged)
    // 设置页/侧栏用户卡改了头像或昵称（dev-board#603）：顶栏那颗头像与参与人堆叠
    // 都是本页在画，本页不订阅就只能等下次重开工作台才跟上——用户看到的是
    // 「提示上传成功，但桌面端不显示」。刻意不加 isActiveOverviewInstance 守卫：
    // 这里只是各实例把自己那份 currentUser 拉新（幂等本地 GET，无跨实例副作用），
    // 加了守卫反而让页面栈里的旧实例一直挂着旧头像。
    this._onIdentityUpdated = () => {
      this.loadRealUserInfo()
    }
    uni.$on('awd:identity-updated', this._onIdentityUpdated)
    // 「去设置」类引导在应用内打开设置标签，不外跳官网。只让活跃实例响应——openSettingsTab 会动本实例的标签列表。
    this._onConsentRequired = () => {
      if (this.isActiveOverviewInstance()) this.checkCrossBorderConsentOnce(true)
    }
    uni.$on('awd:consent-required', this._onConsentRequired)
    this._onOpenSettings = (opts) => {
      if (!this.isActiveOverviewInstance()) return
      this.openSettingsTab(opts || {})
    }
    uni.$on('awd:open-settings', this._onOpenSettings)
    this._onOpenVault = (opts) => {
      if (!this.isActiveOverviewInstance()) return
      this.openVaultTab(opts || {})
    }
    uni.$on('awd:open-vault', this._onOpenVault)
    this._onOpenLawFirmPlugin = (opts) => {
      if (!this.isActiveOverviewInstance()) return
      this.handleOpenLawFirmPlugin(opts || {})
    }
    uni.$on('awd:open-lawfirm-plugin', this._onOpenLawFirmPlugin)
    // 外部改名（Finder 里改已打开的文档，BUG-14 / v0.49.0 C4-03）：后端对账原地改了那一行
    // 的名字（id 不变），但这条路不经过应用内的 file-renamed 广播。文件树每次重载（聚焦兜底、
    // SSE refresh_files、用户增删改）都经 awd:files-changed 汇聚，重载完按 id 把已开标签、
    // 状态栏与窗口标题对齐到新名。只让活跃实例对齐（页面栈多实例地雷）。
    this._onFilesChangedSyncTabs = (event) => {
      if (!this.isActiveOverviewInstance()) return
      this.syncOverviewFiles?.(event)
      this.syncOpenTabsFromFileTree()
      this.scheduleVersionStatusRefresh()
    }
    uni.$on('awd:files-changed', this._onFilesChangedSyncTabs)
    // 编辑器里「此文件在回收站」提示条的两个出口（dev-board#2024）：关标签 / 还原后刷新文件树。
    this._onCloseFileTab = (event) => {
      if (!this.isActiveOverviewInstance() || ![this.projectId, ...[...this.leftFiles, ...this.rightFiles].map(tab => tab.workspaceProjectId)].some(id => id != null && String(id) === String(event?.projectId))) return
      this.closeFileEverywhere(event.fileId)
    }
    uni.$on('awd:close-file-tab', this._onCloseFileTab)
    this._onFileRestored = (event) => {
      if (!this.isActiveOverviewInstance() || String(event?.projectId) !== String(this.projectId)) return
      const tree = this.$refs.fileTree
      if (tree && typeof tree.loadFiles === 'function') tree.loadFiles()
    }
    uni.$on('awd:file-restored', this._onFileRestored)
    this._onFileSavedVersion = (event) => {
      if (String(event?.projectId) !== String(this.projectId)) return
      this.scheduleVersionStatusRefresh()
    }
    uni.$on('awd:file-saved', this._onFileSavedVersion)
    // Auto-recording can finish without a file-tree event. Keep the badge current
    // even when the version panel is closed; cloud network polling stays separate.
    this._versionStatusTimer = setInterval(() => {
      if (!this.isActiveOverviewInstance() || (typeof document !== 'undefined' && document.hidden)) return
      this.checkAdoptConflict()
      this.fetchCollabState()
    }, 15000)
    // 编辑器段落面板「交给 AI 调整格式」：把编辑器拼好的那句话以 AGENT 模式发进 AI 对话，
    // 与插件一键动作（onPluginQuickAction）同一条 resolveChatInterface 路。只让活跃实例接。
    this._onEditorAiPrompt = (payload) => {
      if (!this.isActiveOverviewInstance()) return
      this.onEditorAiPrompt(payload)
    }
    uni.$on(AI_PROMPT_EVENT, this._onEditorAiPrompt)
    this._onEditorSelectionChanged = (payload) => {
      if (!this.isActiveOverviewInstance()) return
      this.refreshActiveSelection(payload)
    }
    uni.$on('awd:selection-changed', this._onEditorSelectionChanged)
    // dev-board#2793: the mark is written per matter, so it does not need an open conversation (after a restart, after New chat)
    if (isDesktopHost()) {
      const report = createWithdrawalReporter(() => this.projectId, projectId => withdrawChatSuggestions({ projectId }))
      this._onAiChangesWithdrawn = projectId => { if (this.isActiveOverviewInstance()) report(projectId) }
      uni.$on(AI_CHANGES_WITHDRAWN, this._onAiChangesWithdrawn)
    }
    this.setupResponsiveListener()
    this.setupPanelOverlayDismiss()
    // IDE 化：窗口重新聚焦时刷新文件树——外部改动（Finder 增删改）都发生在
    // 用户切出去的时候，后端 watcher 已把数据库对齐，聚焦拉一次即可见。
    // 多实例守卫：只让活跃实例刷新（页面栈多实例地雷，PR#148/#151 模式）
    if (typeof window !== 'undefined') {
      this._localFocusRefresh = () => {
        if (!this.isActiveOverviewInstance()) return
        const now = Date.now()
        if (this._lastFocusRefreshAt && now - this._lastFocusRefreshAt < 2000) return
        this._lastFocusRefreshAt = now
        if (this.$refs.fileTree && this.$refs.fileTree.loadFiles) {
          this.$refs.fileTree.loadFiles()
        }
        this.checkAdoptConflict() // 顺带刷新顶栏工作状态点（同一次 /status）
        this.refreshMatterAccess()
        if (this.collabLinked) this.fetchCollabState({ online: true }) // 切出去期间同事可能交了新稿
      }
      window.addEventListener('focus', this._localFocusRefresh)
      // IDE 化键位：Cmd+P 快速打开 / Cmd+W 关闭当前标签（活跃实例守卫；
      // 焦点在 LOWA webview 内时按键被 webview 吞掉收不到，属已知边界）
      this._ideKeymapHandler = (e) => {
        if (!this.isActiveOverviewInstance()) return
        if ((e.metaKey || e.ctrlKey) && e.altKey) return this.onFirmTrailKey(e)
        const firmKey = this.isFirmMode && firmKeyOf(e)
        if (firmKey) return typingKeeps(firmKey, e.target, { assistant: this.firmAssistantShown }) || this.onFirmKey(firmKey, e)
        if (!(e.metaKey || e.ctrlKey) || e.shiftKey || e.altKey) return
        const k = (e.key || '').toLowerCase()
        if (k === 'p') {
          e.preventDefault()
          e.stopPropagation()
          // 无项目态没有文件可快速打开：Cmd+P 开左栏「项目」面板（VS Code 无文件夹时同一键位是「打开最近」）
          if (!this.hasNamedProject) {
            this.openProjectsPane()
            return
          }
          this.quickOpenVisible = !this.quickOpenVisible
        } else if (k === 'w') {
          e.preventDefault()
          e.stopPropagation()
          if (this.quickOpenVisible) {
            this.quickOpenVisible = false
          } else if (this.activeFileIdLeft) {
            this.closeFile(this.activeFileIdLeft, 'left')
          } else if (this.splitMode && this.activeFileIdRight) {
            this.closeFile(this.activeFileIdRight, 'right')
          }
        }
      }
      window.addEventListener('keydown', this._ideKeymapHandler, true)
    }
    // 预热备胎：延迟建（避开项目打开期资源竞争），首开 Office 文档免冷启动
    this.scheduleLibreSpare()
    // 后台任务状态轮询：AI 面板打开时每 15s 刷一次会话状态（驱动历史列表状态点
    // 与入口角标；quiet 模式不弹错误 toast、不动 loading 态）
    this.convStatusPollTimer = setInterval(() => {
      if (this.showAiPanel && this.projectId && this.isActiveOverviewInstance()) {
        this.fetchChatHistory(true)
      }
    }, 15000)
    // Desktop：网页选中“加入网核收藏”（右键菜单触发）
    try {
      if (this.isDesktopApp && host.browser && host.browser.onWebMark) {
        if (!this._desktopWebMarkUnsub) {
          this._desktopWebMarkUnsub = host.browser.onWebMark(async (payload) => {
            // 页面栈里每个实例都订阅了本事件：只让活跃实例入库，否则一次“加入网核收藏”
            // 会按实例数重复 POST，且旧实例还会把收藏写进它自己的 projectId
            if (!this.isActiveOverviewInstance()) return
            try {
              const text = payload && payload.text ? String(payload.text).trim() : ''
              const url = payload && payload.url ? String(payload.url).trim() : ''
              const title = payload && payload.title ? String(payload.title).trim() : ''
              const imageBase64 = payload && payload.imageDataUrl ? String(payload.imageDataUrl) : ''
              if (!text || !this.projectId) return
              const pid = typeof this.projectId === 'string' ? Number(this.projectId) : this.projectId
              const host2 = (() => { try { return url ? new URL(url).host : '' } catch (e) { return '' } })()
              const created = await createProjectFavorite(pid, {
                title: title || host2 || this.$t('workbench.webMark'),
                sourceUrl: url,
                content: text,
                imageBase64: imageBase64 || '',
                // 卡片右下角的来源域名读的是 meta.sourceHost（与 OCR 摘录路径同口径），不写就永远空白
                meta: JSON.stringify({ kind: 'webmark', capturedAt: new Date().toISOString(), sourceUrl: url, title, sourceHost: host2 })
              })
              // 可见反馈不能只靠 toast：用户此刻正在浏览器标签里，toast 弹在 DOM 层、
              // 被原生 BrowserView 整个盖住（实测 toast 中心恒落在 view 区域内），看起来
              // 就是「点了没反应」。照 OCR 摘录收藏（ocrDoFavorite）的模式：打开收藏面板
              // 并高亮新卡片——面板参与布局，BrowserView 会让位，反馈真实可见。
              const favId = created && created.id ? created.id : (created && created.data && created.data.id ? created.data.id : null)
              this.focusFavoritePlugin(favId)
              uni.showToast({ title: this.$t('workbench.webMarkFavAdded'), icon: 'success' })
            } catch (e) {
              console.error('保存网核收藏失败:', e)
              // 失败也一样被 BrowserView 盖住 = 静默失败；桌面端走不被遮挡的原生确认弹窗
              if (host.app && host.app.confirm) {
                host.app.confirm({ title: this.$t('workbench.saveFailed'), content: e.message || '' }).catch(() => {})
              } else {
                uni.showToast({ title: errorText(e, this.$t('workbench.saveFailed')), icon: 'none' })
              }
            }
          })
        }
      }
    } catch (e) {
      // ignore
    }

    // Desktop：消费主进程拦截的 window.open（id='renderer'）。
    // 主进程会把渲染层所有 window.open(http/https) 拦截为
    // checkba:browser-open-new-tab { id: 'renderer' }，此前无人消费，
    // 导致桌面端"文件下载/查看/收藏开网页"等 window.open 全部静默失效。
    try {
      if (this.isDesktopApp && host.browser && host.browser.onOpenNewTab) {
        if (!this._desktopRendererOpenUnsub) {
          this._desktopRendererOpenUnsub = host.browser.onOpenNewTab((data) => {
            if (!this.isActiveOverviewInstance()) return
            try {
              if (!data || data.id !== 'renderer' || !data.url) return
              this.openBrowserTab(String(data.url))
            } catch (e) {
              // ignore
            }
          })
        }
      }
    } catch (e) {
      // ignore
    }

    // Manual binding removed (reverted to native modifier)

    // Epic #43 Track B / #79: 宿主提供内嵌编辑器时，它就是 Office 文档的默认
    // 编辑器（内联，零配置）。桌面壳恒为真；Web 服务器版取决于 /zetaoffice/
    // 有没有随站点部署，所以要探一次——没部署就退回原来的预览路径，而不是
    // 挂一个永远起不来的编辑器（dev server 与只部署了 h5 的站点都属此列）。
    try {
      const zo = host.zetaoffice
      if (!zo || typeof zo.getEditor !== 'function') {
        this.libreOfficePreferred = false
      } else if (isDesktopHost()) {
        // 桌面壳：引擎随包分发，同步置位——mounted 里后续逻辑与自动打开的文件
        // 都依赖它，异步落位会让首个文档按「无编辑器」渲染。
        this.libreOfficePreferred = true
      } else {
        // Web 服务器版：探一次 /zetaoffice/ 是否真部署了，回来再置位。
        zo.isAvailable().then((ok) => { this.libreOfficePreferred = !!ok }).catch(() => {})
      }
    } catch (e) {
      this.libreOfficePreferred = false
    }

    // （⌘⇧O 实验覆盖层已移除：内联编辑器就是产品默认，覆盖层只会在文档上
    // 凭空盖一条开发工具栏——用户报告。）

    // Desktop：拦截 WPS 中点击 “checkba://...” 的内部链接
    try {
      if (this.isDesktopApp && host.app && host.app.onOpenInternal) {
        if (!this._desktopOpenInternalUnsub) {
          this._desktopOpenInternalUnsub = host.app.onOpenInternal((payload) => {
            if (!this.isActiveOverviewInstance()) return
            try {
              const raw0 = payload && payload.url ? String(payload.url) : ''
              if (!raw0 || !raw0.startsWith('checkba:')) return
              const raw = raw0.replace(/^checkba:\/*/i, 'checkba://')
              const q = raw.includes('?') ? raw.split('?')[1] : ''
              const params = new URLSearchParams(q)

              // 1) webfav：定位收藏卡片
              if (raw.startsWith('checkba://webfav')) {
                const favId = params.get('id')
                if (!favId) return
                this.focusFavoritePlugin(favId)
                return
              }

              // 2) filelink：打开关联底稿（EvidenceLink；t 命中/单 target 直开，多 target 弹窗）
              if (raw.startsWith(this.INTERNAL_LINK_SCHEMES.fileLink)) {
                this.handleFileLinkClick(raw)
                return
              }
            } catch (e) {
              // ignore
            }
          })
        }
      }
    } catch (e) {
      // ignore
    }

    // WPS 官方 onHyperLinkOpen：在 iframe 内无法直接打开 checkba:，
    // 通过 postMessage 把内部链接交给宿主页面处理
    try {
      // 给 WPS SDK onHyperLinkOpen 直接调用：避免 window.open/postMessage 的不确定性
      if (typeof window !== 'undefined') {
        // 记住自己的处理器引用：onShow 重新接管 / beforeUnmount 按引用删除都靠它
        this._wpsInternalLinkFn = (url) => {
          try {
            const raw0 = url ? String(url) : ''
            if (!raw0) return
            let raw = raw0
            // 兼容：WPS 内部包装链接（https://checkba-internal... ?u=checkba://xxx）
            try {
              if (this.WPS_INTERNAL_HTTP_LINK_BASE && raw.startsWith(this.WPS_INTERNAL_HTTP_LINK_BASE)) {
                const q0 = raw.includes('?') ? raw.split('?')[1] : ''
                const p0 = new URLSearchParams(q0)
                const inner = p0.get('u') ? decodeURIComponent(String(p0.get('u'))) : ''
                if (inner) raw = inner
              }
            } catch (e) {}
            if (!raw || !raw.startsWith('checkba:')) return
            // 统一 normalize：兼容 checkba:/xxx 与 checkba://xxx
            raw = raw.replace(/^checkba:\/*/i, 'checkba://')
            const q = raw.includes('?') ? raw.split('?')[1] : ''
            const params = new URLSearchParams(q)

            // eslint-disable-next-line no-console
            console.log('[Host internalLink] received:', raw)

            if (raw.startsWith('checkba://webfav')) {
              const favId = params.get('id')
              if (!favId) return
              this.focusFavoritePlugin(favId)
              return
            }

            if (raw.startsWith(this.INTERNAL_LINK_SCHEMES.fileLink)) {
              this.handleFileLinkClick(raw)
              return
            }
          } catch (e) {
            // ignore
          }
        }
        window.__checkbaHandleInternalLink = this._wpsInternalLinkFn
        window.addEventListener('message', this._wpsInternalMsgHandler)
      }
    } catch (e) {
      // ignore
    }

    // Desktop：截图框选失败时给用户提示（避免“松手啥也没有”）
    try {
      if (this.isDesktopApp && host.ocr && host.ocr.onSelectionError) {
        if (!this._desktopOcrSelectionErrUnsub) {
          this._desktopOcrSelectionErrUnsub = host.ocr.onSelectionError((data) => {
            // 只让活跃实例弹一次 toast，避免页面栈里 N 个实例连弹 N 次
            if (!this.isActiveOverviewInstance()) return
            const msg = data && data.message ? String(data.message) : this.$t('workbench.screenshotFailed')
            uni.showToast({ title: msg, icon: 'none' })
          })
        }
      }
    } catch (e) {
      // ignore
    }
    this._openWorkbenchMounted = true
    this.maybeRegisterOpenWorkbench()
    // dev-board#2552：每分钟推动相对时间重算，避免顶栏「创建时间：刚刚」长期冻结
    if (!this._relativeTimeTimer) {
      this._relativeTimeTimer = setInterval(() => { this.relativeTimeTick += 1 }, 60000)
    }
  },
  watch: {
    // 打开或切到一份文件就看文件，不停在清单上
    activeFileIdLeft() { this.firmFilesOpen = false },
    activeFileIdRight() { this.firmFilesOpen = false },
    firmPlace: { immediate: true, handler(place) { this.noteFirmPlace(place) } },
    quickstartSampleProject: { immediate: true, handler() { this.maybeRevealQuickstartFiles() } },
    viewMode() { this.firmNudge = false; this.maybeRevealQuickstartFiles(); this.$nextTick(() => this.fitHeader()) },
    chatSidebarCollapsed() { this.$nextTick(() => this.fitHeader()) },
    activeDynamicPlugin(p) {
      if (p && p.sidebarView) this.sidePluginLru = touchSidePool(this.sidePluginLru, p.key)
    },
    shellActiveTabKey() { this.syncShellToActiveTab() },
    projectSwitcherOpen: 'trapSwitcherTab',
    overviewIsClient(client) { if (client) this.closeTaskDialog() },
    overviewAccessToRemember(signature) { this.rememberOverviewAccess(signature) },
    overviewUnread(unread) { this.onOverviewUnread(unread) },
    overviewConversationKey(key, before) { this.syncOverviewConversations(key, before) },
    // 正文检索去抖 250ms；只认最后一次输入的回包，失败时退回标题/预览过滤
    historyFilter(value) {
      clearTimeout(this._historySearchTimer)
      this.historyContentMatches = null // 上一个关键词的命中不能留给这一个
      const keyword = (value || '').trim()
      if (!keyword || !this.projectId) return
      this._historySearchTimer = setTimeout(async () => {
        try {
          const ids = await searchAiConversations(this.projectId, keyword)
          if ((this.historyFilter || '').trim() === keyword) this.historyContentMatches = { ids: new Set(Array.isArray(ids) ? ids : []) }
        } catch (e) {
          if ((this.historyFilter || '').trim() === keyword) this.historyContentMatches = null
        }
      }, 250)
    },
    // C43 follow-up 2: header content changed (sync state, lead, meta): refit the chip floor
    headerFitKey() { this.$nextTick(() => this.fitHeaderChip()) },
    // 证据标签默认组跟着项目类型走（教程反馈 77）。
    'project.projectType': { immediate: true, handler(type) { setEvidenceProjectType(type) } },
    // AI 面板「历史」下拉：开着时 Esc 收起（与点遮罩同效）
    showHistoryDrawer(open) {
      if (typeof window === 'undefined') return
      if (this._historyEscHandler) window.removeEventListener('keydown', this._historyEscHandler, true)
      this._historyEscHandler = null
      if (!open) return
      this._historyEscHandler = (e) => { if (e.key === 'Escape') { e.stopPropagation(); this.showHistoryDrawer = false } }
      window.addEventListener('keydown', this._historyEscHandler, true)
    },
    projectId() { this.ddRequestSignals = {}; this.cancelFileTreePdfExport(); this.resetPdfPreviewPool(); this.refreshMergeNeighborUnseen() },
    'currentUser.id'() { this.resetPdfPreviewPool() },
    // 成员轮询会替换数组；只在实际权限信息变化时销毁 PDF 查看器。
    pdfPermissionIdentity() { this.resetPdfPreviewPool() },
    tabSnapshotSignature() {
      this.scheduleTabSnapshotSave()
    },
    // 计划审阅：AI 面板第一次挂上时补交它不在期间编辑器回传的审阅态
    aiPanelMounted(v) {
      if (v) this.$nextTick(() => this.flushPlanReviewStates())
    },
    // 自动合并进行中每秒推一次时钟，让顶栏那句「正在合并…」带上已等秒数；结束即停。
    'documentMergeState.running'(running) {
      clearInterval(this._mergeElapsedTimer)
      this._mergeElapsedTimer = null
      if (!running) return
      this.mergeElapsedTick = Date.now()
      this._mergeElapsedTimer = setInterval(() => { this.mergeElapsedTick = Date.now() }, 1000)
    },
    // IDE 化窗口标题：「文件名 — 项目名 — 产品名」（Electron 窗口标题跟随 document.title）
    'project.name'() { this.updateWindowTitle() },
    activeFileIdLeft() { this.updateWindowTitle(); this.pushMenuState(); this.ensureActiveTabVisible('left'); this.syncFileTreeSelectionWithActiveTab(); this.recheckCollabIfStale() },
    // 菜单栏的勾选/置灰跟着这些走。编辑器与 AI 面板内部的状态走 @menu-state
    // 事件（见对应组件），这里只管工作台自己的。桥那边有浅比较+去抖，
    // 这些 watcher 只管「叫一声」，不必自己节流。
    'project.id'() { this.pushMenuState() },
    // 案卷从案件库断开（或协作状态重取后判为未上云）时，律师正开着的尽调清单面板
    // 已经不在 rail 上了——回落资源管理器，别停在一个没有按钮高亮的面板上。
    ddCloudTrack(on) {
      if (!on && this.leftPaneKey === 'dd-files' && !this.isClientView) this.leftPaneKey = 'files'
    },
    insightDocFileId: {
      immediate: true,
      handler(id) {
        if (id) return
        if (this.rightPaneKey === 'plugin-insight') {
          this.rightPaneKey = 'ai'
          if (this.assistantVisible) this.syncAiPanelForAssistant(true)
        }
        if (this.leftPaneKey === 'plugin-insight') this.leftPaneKey = 'files'
      },
    },
    activeFileIdRight() { this.pushMenuState(); this.ensureActiveTabVisible('right'); this.syncFileTreeSelectionWithActiveTab(); this.recheckCollabIfStale() },
    sidebarCollapsed(collapsed) { this.pushMenuState(); this.onPanelOpened('tree', !collapsed) },
    showToolsPanel() { this.pushMenuState() },
    showAiPanel(open) {
      // 画面里有助理时用户自己打开了右栏：离开助理时不再替他动
      if (open) this._aiPanelBeforeAssistant = false
      this.pushMenuState(); this.onPanelOpened('ai', open)
    },
    assistantVisible(visible) { this.syncAiPanelForAssistant(visible) },
    restartPendingTasks(tasks) { if (tasks.length) this.loadRestartTitles(tasks) },
    // 分屏开关会把右侧那条标签栏整个建/拆，滚轮横滚是原生挂上去的，得跟着重挂
    // （幂等，见 tabDragSplit.rebindTabsWheel）。
    splitMode() {
      this.pushMenuState()
      // 窗格宽度减半 / 恢复：文档按新宽度重新适配缩放，免得只看得到半页。
      this.$nextTick(() => {
        this.rebindTabsWheel()
        Object.values(this._libreRefs || {}).forEach(ed => ed?.fitPaneWidth?.())
      })
      // 重开分屏会重建右侧引擎，活动文件 ID 没变也必须重新核算驻留预算。
      if (this.splitMode) this.onActiveOfficeFileChanged('right', this.activeFileRight)
      else {
        this.pdfKeepAliveKeys = this.pdfKeepAliveKeys.filter(key => !key.startsWith('right:'))
        this.scheduleLibreSpare()
      }
    },
    activeToolKey() { this.pushMenuState() },
    rightPaneKey(key) {
      if (key === 'plugin-insight' && !this.insightDocFileId) this.rightPaneKey = 'ai'
    },
    leftPaneKey(key) {
      // 外壳模型（dev-board#2055）：记下上一个「工具」面板，插件标签以外的标签回到它。
      // 插件清单到之前认不出 plugin-* 是不是上下文插件，先不记
      if (key && (key.startsWith('plugin-') ? this.dynamicPluginsLoaded && !isContextPaneKey(key, this.dynamicPlugins) : true)) this.lastCorePaneKey = key
      if (key === 'plugin-insight' && !this.insightDocFileId) this.leftPaneKey = 'files'
      // Visualization owns its questions and transcript in the left pane.
      // Keep the unrelated chat mounted, but remove the competing input surface.
      if (key === 'plugin-litigation-visual' && this.showAiPanel && this.rightPaneKey === 'ai') this.toggleAiPanel()
      this.pushMenuState()
    },
    isRecording() { this.pushMenuState() },
    LEFT_SIDEBAR_PLUGINS() { this.pushMenuState() },
    '$i18n.locale'() { this.refreshLocalizedLabels() },
    // 桌面端统一守卫：弹窗/蒙层打开 → 隐藏 BrowserView；全部关闭 → 恢复并重同步 bounds
    desktopOverlayActive(open) {
      if (!this.isDesktopApp) return
      try {
        const api = host.browser
        if (!api || !api.setViewsVisible) return
        api.setViewsVisible({ visible: !open }).catch(() => {})
        if (!open) {
          // 恢复后强制一次布局同步，防止蒙层期间的布局变化（如底部面板开合）留下过期 bounds
          this.$nextTick(() => this.triggerWorkbenchResize())
        }
      } catch (e) {
        // ignore
      }
    },
    // 内嵌 LibreOffice 多实例保活：激活的 Office 标签记入 LRU（超上限触发
    // 淘汰），并把 AI 指令路由指针同步到当前活动实例（活跃实例指针，同
    // PR#151 WPS 编辑器模式）。
    activeFileLeft(f) { this.onActiveOfficeFileChanged('left', f); this.touchWebKeepAlive('left', f); this.touchPdfKeepAlive('left', f); this.prefetchInsightIndex(f) },
    activeFileRight(f) { this.onActiveOfficeFileChanged('right', f); this.touchWebKeepAlive('right', f); this.touchPdfKeepAlive('right', f); this.prefetchInsightIndex(f) },
    focusedPane() { this.wakeLibreInFront?.(); this.pushMenuState(); this.syncLibreExecutor(); this.notifyRestartRecovery(); this.syncFileTreeSelectionWithActiveTab() },
    currentActiveTab() { this.notifyRestartRecovery(); this.refreshActiveSelection() },
    // 关闭 tab 后清掉文件已不在左列表的过继备胎条目（closeFile 已 flush）
    'leftFiles.length'() { this.pruneClosedLibreSpares(); this.prunePdfKeepAlive() },
    'rightFiles.length'() { this.pruneClosedLibreSpares(); this.prunePdfKeepAlive() },
  },
  methods: {
    /** D16：顶栏图标按钮的悬停提示 / 读屏名称，有快捷键就带上（例「收起左栏 ⌥⌘B」） */
    topBarTip(text, commandId) {
      const keys = accelHint(commandId)
      return keys ? `${text} ${keys}` : text
    },
    refreshMergeNeighborUnseen() {
      this.mergeNeighborUnseen = this.projectId ? unseenMergeNeighborNotices(this.projectId).length : 0
    },
    // 批量命令（find_replace 逐命中路径 / apply_house_style）的「第 x/y 处」进度
    // （dev-board#108）。AI 过程卡没有工具内进度位，先用 toast 降级显示；一批一帧
    // （30 命中 / 500 元素），不会刷屏。total=0 表示命令不预知总数。
    onEditorCommandProgress(p) {
      if (!p || typeof p.done !== 'number') return
      const title = p.total > 0
        ? this.$t('workbench.editorProgressWithTotal', { done: p.done, total: p.total })
        : this.$t('workbench.editorProgressCount', { done: p.done })
      try { uni.showToast({ title, icon: 'none', duration: 1500 }) } catch (e) { /* ignore */ }
    },
    // 顶栏头像：本地缓存（getCurrentUser，utils/auth.js）只是首屏兜底，
    // local-mode 免登下 checkba_user 永远为空。照 project-list.vue:477-490
    // loadUserInfo 的写法补一次真实接口，成功后与本地缓存合并（接口字段更全），
    // 失败静默回退本地缓存那份，绝不阻塞首屏、绝不 toast 报错。
    async loadRealUserInfo() {
      const request = this._permissionUserRequest = (this._permissionUserRequest || 0) + 1
      this.permissionUserLoaded = false
      this.localProjectMembersLoaded = false
      this.armIdentityDeadline?.()
      this._permissionMembersRequest = (this._permissionMembersRequest || 0) + 1
      try {
        const res = await getCurrentUserApi()
        if (this._collabDisposed || request !== this._permissionUserRequest) return
        if (res && res.code === 0 && res.data) {
          this.currentUser = { ...this.currentUser, ...res.data }
          this.permissionUserLoaded = res.data.id != null && res.data.id !== ''
            && ['USER', 'ADMIN', 'CLIENT'].includes(String(res.data.role || '').toUpperCase())
          this.permissionUserFailed = !this.permissionUserLoaded
          this.userDisplayName = this.currentUser.displayName || this.userDisplayName
          // 身份刷新已作废旧成员请求；确认新身份后补齐同一项目的本机权限快照。
          if (this.permissionUserLoaded) await this.loadProjectMembers()
        }
      } catch (e) {
        // 缓存仍可显示头像，但身份未确认时不授予文档写权限。
        console.error('获取用户信息失败:', e)
      } finally {
        if (request === this._permissionUserRequest) {
          this.permissionUserSettled = true
          this.permissionUserFailed = !this.permissionUserLoaded
        }
      }
    },
    // 授权标识：桌面端查授权模式与账户连接状态
    // （已连接账户 → 不显示 chip；未连接且 mode=trial → 「试用版」chip；dev-board#221）
    // 每次启动最多问一次；查不到就不问（对话里还有同意卡兜底）
    async checkCrossBorderConsentOnce(blocked) {
      // 刚有功能被拦下时再问；用户点过「以后再说」就不追着弹，提示文字里写着去哪里勾
      if (blocked === true ? this._consentAskedAfterBlock || this.showConsentPrompt : consentCheckedThisRun) return
      if (blocked === true) this._consentAskedAfterBlock = true
      consentCheckedThisRun = true
      try {
        const res = await getCrossBorderConsent()
        const data = (res && res.data) || res || {}
        // required 只说「当前对话通道」要不要；自备 Key 的人用听写被拦时，看的是有没有这份同意
        if (blocked === true ? !data.consentAt : data.required) {
          this.consentPromptSite = data.site || ''
          this.showConsentPrompt = true
        }
      } catch (e) {
        // 网络或旧后端（没有这个端点）：静默
      }
    },
    async loadLicenseMode() {
      if (!isDesktopHost()) return
      const requestId = this._accountStateRequest = (this._accountStateRequest || 0) + 1
      const generation = getCloudAccountGeneration()
      try {
        // 账户状态会复核官网凭据；授权票据与已验证登录不是同一种状态。
        const [status, account] = await Promise.all([getLicenseStatus(), getAccountStatus()])
        if (requestId !== this._accountStateRequest || generation !== getCloudAccountGeneration()) return
        this.licenseMode = (status && status.mode) || ''
        this.licenseSite = (status && status.site) || ''
        // 只有账户状态决定是否已登录，不能用尚在宽限期的授权票据代替。
        this.accountConnected = !!account?.connected
        this.accountStateKnown = true
        if (this.accountConnected) this.checkCrossBorderConsentOnce()
        // 宽限预警：后端只在真的需要提醒时才下发这两个字段（存量试用倒计时 /
        // 账户离线复验剩 ≤7 天），不需要提醒时形状与过去一模一样。
        this.graceKind = (status && status.graceKind) || ''
        this.graceDays = Number((status && status.daysRemaining) || 0)
      } catch (e) {
        // 网络故障不等于登录失效；保留最后一次确认的状态。
        // 一次都没读到过（壳先行时请求被扣到后端就绪后才发，这里失败说明后端起来了却读不到）：
        // 不再停在占位，回到原来的未登录入口，用户至少能登录 / 进设置。
        if (requestId === this._accountStateRequest) this.accountStateKnown = true
      }
    },
    // Credits 余额 chip 数据（dev-board#187）。轻端点（后端 TTL 缓存），随 onShow /
    // awd:wallet-refresh 拉取。connected:false 或失败时置 loaded=false 让 chip 整个消失，
    // 绝不摆一个「¥0.00」冒充余额。
    async loadWalletBalance(fresh = false) {
      if (!isDesktopHost()) return
      const request = this._walletRequest = (this._walletRequest || 0) + 1
      const account = getCloudAccountGeneration()
      const current = () => request === this._walletRequest && account === getCloudAccountGeneration()
      try {
        const data = await getAccountBalance({ fresh })
        if (!current()) return
        if (data && data.connected) {
          this.wallet = {
            loaded: true,
            connected: true,
            available: data.available !== false,
            balanceCents: data.balanceCents,
            membership: data.membership || null,
            subscriptionAvailableCents: data.subscription && data.subscription.active
              ? Number(data.subscription.availableCents || 0)
              : 0,
          }
        } else {
          this.wallet = { loaded: false, connected: false, available: true, balanceCents: null, membership: null, subscriptionAvailableCents: 0 }
        }
      } catch (e) {
        if (!current()) return
        // 旧后端没有该端点 / 请求失败：chip 不渲染
        this.wallet = { loaded: false, connected: false, available: true, balanceCents: null, membership: null, subscriptionAvailableCents: 0 }
      }
    },
    /** 宽限弹窗的主按钮：联网复验那条去账户设置，其余去官网。 */
    graceAction() {
      if (this.graceKind === 'offlineReverify') {
        this.showTrialInfo = false
        this.goToAccountPanel()
        return
      }
      this.openUpgradeSite()
    },
    // chip 点击直达设置「账户与用量」面板。设置在工作台里是中栏标签，
    // 深链等价物就是 openSettingsTab 的 nav 参数。
    goToAccountPanel() {
      this.openSettingsTab({ nav: 'account' })
    },
    openUpgradeSite() {
      this.showTrialInfo = false
      openExternalUrl(siteBaseUrl())
    },
    // Phase 1 外置的方法组（纯搬移，this 即页面实例）
    ...panelSwitchingMethods,
    ...narrowLayoutMethods,
    ...menuCommandsMethods,
    ...agentClientActionMethods,
    ...librePoolMethods,
    ...fileTreePdfRecoveryMethods,
    // Phase 2 外置的方法组
    ...stagingAreaMethods,
    ...evidenceLinkMethods,
    ...tabDragSplitMethods,
    ...fileOpenTabsMethods,
    // 面板停靠（dev-board#180）
    ...panelDockingMethods,
    ...railSortMethods,
    ...reviewsEntryMethods,
    ...themeSwitchMethods,
    ...headerFoldMethods,
    ...firmLayoutMethods,
    ...firmWidthMethods,
    ...firmMatterFilesMethods,
    ...chatOpeningMethods,
    ...matterHandoverMethods,
    // Phase 3a 外置的方法组
    ...clipboardBridgeMethods,
    // Phase 3b 外置的方法组
    ...ocrActionMethods,
    // Phase 3c 外置的方法组
    ...ocrCaptureMethods,
    // 「依据」实体详情标签（dev-board#541）
    ...insightEntityTabMethods,
    ...legalReferenceTabMethods,
    ...fileCheckTabMethods,
    ...welcomeTabMethods,
    ...ddClientTabMethods,
    ...clientAgentTabMethods,
    ...vaultTabMethods,
    ...messageCenterTabMethods,
    ...assistantTabMethods,
    assistantsApi: () => ({ ...assistantsApi, getFileDetail, getProject }),
    showActionToast,
    assistantFailed(error, fallback) { uni.showToast({ title: errorText(error, this.$t(fallback)), icon: 'none' }) },
    openFileInMatter(fileId, projectId) {
      if (String(projectId) === String(this.projectId)) return this.openPendingLocalFile(Number(fileId))
      return this.leaveWorkbench(`/pages/project-overview/project-overview?id=${encodeURIComponent(projectId)}&openFileId=${encodeURIComponent(fileId)}`)
    },
    ...calendarTabMethods,
    ...projectOverviewPaneMethods,
    ...pluginWorkspaceTabMethods,
    ...tmeetTabMethods,
    ...builtinWorkflowTabMethods,
    ...tabSnapshotMethods,
    ...documentLinkPreviewMethods,
    initRestartRecovery(query) {
      if (!isDesktopHost()) return
      this._restartRecovery = createRestartRecovery(this, {
        pending: getPendingAgentRestarts,
        fileDetail: getFileDetail,
        identity: getCloudAccountGeneration,
        nextTick: () => this.$nextTick(),
        navigate: (url, canNavigate) => this.leaveWorkbench(url, { restartRecovery: true, canNavigate }),
        autoEligible: claimRestartStartup(query, true),
      })
      // User interaction wins over an in-flight automatic restoration, including
      // selecting another tab before its editor finishes loading.
      this._restartIntent = () => this.cancelRestartRecovery()
      uni.$on('awd:cancel-restart-recovery', this._restartIntent)
      if (typeof window !== 'undefined') {
        window.addEventListener('pointerdown', this._restartIntent, true)
        window.addEventListener('keydown', this._restartIntent, true)
      }
    },
    notifyRestartRecovery() { this.$nextTick(() => this._restartRecovery?.notify()) },
    cancelRestartRecovery() { this._restartRecovery?.cancel() },
    // 恢复按钮写对话标题；标题还没读到或没有标题时说一句能懂的
    restartTaskLabel(task) {
      const name = this.restartTitles[task.conversationId]
      return name ? this.$t('workbench.restartContinue', { name }) : this.$t('workbench.restartContinueLast')
    },
    async loadRestartTitles(tasks) {
      for (const projectId of new Set(tasks.map(task => task.projectId))) {
        try {
          for (const item of await getAiConversations(projectId) || []) {
            const title = String((item && item.title) || '').trim()
            if (title) this.restartTitles[item.conversationId] = title
          }
        } catch (_) { /* 读不到就用没有标题的说法 */ }
      }
    },
    recoverRestartTask(task) { return this._restartRecovery?.recover(task) },
    disposeRestartRecovery() {
      this._restartRecovery?.dispose()
      if (this._restartIntent) uni.$off('awd:cancel-restart-recovery', this._restartIntent)
      if (typeof window !== 'undefined' && this._restartIntent) {
        window.removeEventListener('pointerdown', this._restartIntent, true)
        window.removeEventListener('keydown', this._restartIntent, true)
      }
    },
    onLibreReady(executor, pane, fileId) {
      librePoolMethods.onLibreReady.call(this, executor, pane, fileId)
      this.notifyRestartRecovery()
      // 分屏中打开的文档落在半宽窗格里，同样按窗格宽度适配一次。
      if (this.splitMode) this._libreRefs?.[pane + ':' + fileId]?.fitPaneWidth?.(0)
    },
    openFile(file, options = {}) {
      if (!options.restartRecovery) this.cancelRestartRecovery()
      if (this.isChatMode) {
        this.chatCanvasOpen = true
        this.$nextTick(() => this.triggerWorkbenchResize())
      }
      return fileOpenTabsMethods.openFile.call(this, file, options)
    },
    // 右键「这份文件的历史」：切到版本面板并只显示这份文件的版本
    onFileHistory(file) {
      this.versionFileFilter = { fileId: file.id, name: file.name }
      if (this.leftPaneKey !== 'version') this.toggleLeftPane('version')
    },
    // 右键「转写」：注册成会议记录（凭证已配则后端顺手提交转写），跳会议录音面板定位到它
    // （dev-board#227）。菜单项本身已按 meetingRecorderEnabled 门控，这里不再重复判。
    // register-file 会当场提交并在平台档预扣 Credits，所以先确认；取消则什么都不做（dev-board#968）。
    // 面板先开出来并显示「正在准备…」，再确认与注册（dev-board#1713 #116）：原先两次请求都回来才开面板，
    // 首次可能很久没有任何反馈。register-file 回 noticePending 时提示去确认告知，而不是「配置转写服务」。
    async onTranscribeAudio(file) {
      const focus = (meetingId, preparing) => uni.$emit('awd:plugin-sidebar-command', { pluginId: 'voice', command: 'recording-focus', meetingId, preparing })
      this.openPanelInItsDock('voice')
      await this.$nextTick()
      focus(null, true)
      let meetingId = null
      try {
        if (!(await confirmPaidTranscription({ projectId: this.projectId, audioFileId: file.id }))) return
        const res = await registerMeetingFromFile(this.projectId, file.id)
        meetingId = res && res.meeting ? res.meeting.id : null
        this.meetingFocusId = meetingId
        uni.showToast({
          title: res && res.submitted
            ? this.$t('fileTree.transcribeSubmitted')
            : this.$t(res && res.noticePending ? 'fileTree.transcribeNoticePending' : 'fileTree.transcribeRegistered'),
          icon: 'none'
        })
      } catch (error) {
        console.error('转写发起失败:', error)
        uni.showToast({ title: errorText(error, this.$t('fileTree.transcribeFailed')), icon: 'none' })
      } finally {
        focus(meetingId, false)
      }
    },
    // DOM 挂载与标签恢复都完成后，才允许系统打开请求写入标签。
    maybeRegisterOpenWorkbench() {
      if (this._openWorkbenchMounted && this._openWorkbenchRestored && this.isActiveOverviewInstance()) {
        registerOpenWorkbench(this)
      }
    },
    // IDE 化窗口标题
    updateWindowTitle() {
      if (typeof document === 'undefined') return
      try {
        const active = (this.leftFiles || []).find((f) => f.id === this.activeFileIdLeft)
        const parts = []
        const activeTitle = active
          ? (typeof this.getTabDisplayName === 'function' ? this.getTabDisplayName(active) : active.name)
          : ''
        if (activeTitle) parts.push(activeTitle)
        if (this.hasNamedProject && this.project && this.project.name) parts.push(this.project.name)
        parts.push(this.$t('common.productName'))
        document.title = parts.join(' — ')
      } catch (e) { /* 标题失败不影响功能 */ }
    },
    // 顶部目录切换器：全部目录可搜索，最近使用的优先。
    async toggleProjectSwitcher() {
      this.projectSwitcherQuery = ''
      this.projectSwitcherOpen = !this.projectSwitcherOpen
      if (!this.projectSwitcherOpen) return
      await this.loadSwitcherProjects()
    },
    // 拉取失败时不能显示"没有其他最近项目"——那是把请求失败静默吞成了真实的
    // 空态。改成独立的失败态 + 可点重试；这里单独抽出方法是因为菜单里的重试
    // 项要能重新拉取而不去动 projectSwitcherOpen（它已经是 true）。
    // 已经有清单时先照旧显示、后台更新：菜单一打开就是完整的，下面几行不会跳。
    async loadSwitcherProjects() {
      const known = this.switcherProjects.length > 0
      this.switcherLoadFailed = false
      this.switcherLoading = !known
      try {
        const projects = await getMyProjects()
        const list = Array.isArray(projects) ? projects : (projects && projects.data) || []
        const recent = getRecentProjectIds()
        const rank = id => { const index = recent.indexOf(Number(id)); return index < 0 ? Infinity : index }
        this.switcherProjects = [...list].sort((a, b) => rank(a.id) - rank(b.id))
      } catch (e) {
        console.warn('[project-overview] failed to load recent projects for switcher', e)
        if (!known) this.switcherLoadFailed = true
      } finally {
        this.switcherLoading = false
      }
    },
    showCurrentProjectFiles(options) {
      if (!this.hasNamedProject) return
      this.leftPaneKey = this.isClientView ? 'dd-files' : 'files'
      this.sidebarCollapsed = false
      uni.setStorageSync(workbenchStorageKey(this.projectId, 'leftPaneKey'), this.leftPaneKey)
      if (options?.refreshFiles) this.$refs?.fileTree?.loadFiles?.()
    },
    switchToProject(p) {
      this.projectSwitcherOpen = false
      if (!p) return
      if (Number(p.id) === Number(this.projectId)) { this.showCurrentProjectFiles(); return }
      this.leaveWorkbench(`/pages/project-overview/project-overview?id=${p.id}&pane=files`)
    },
    // 工作台里的「项目概览」= 打开左栏的 home 面板。
    // 顶栏切换器里那一项与 rail 第一个按钮是同一个动作。
    //
    // 沿革：最早这里 reLaunch 到 pages/project-home 独立页（等于把整个工作台
    // 拆掉换成一页只读卷轴）；2026-08 改成中栏标签；2026-08-19 再改成左栏面板——
    // rail 上的按钮点了应该开左栏，这是 rail 其余每一项的语义，概览不该例外。
    goProjectHome() {
      if (!this.hasNamedProject) return
      this.projectSwitcherOpen = false
      this.toggleLeftPane('home')
    },
    /** 下拉里的动作项：回车 / 空格等于点它；Esc 收起下拉，焦点还给切换器按钮 */
    onSwitcherMenuKeydown(event) {
      // uni 会把事件换成普通对象，落在哪一项上要从原生事件取
      const e = window.event && window.event.type === 'keydown' ? window.event : event
      if (e.isComposing || e.keyCode === 229) return
      if (e.key === 'Escape') {
        e.preventDefault()
        this.projectSwitcherOpen = false
        document.querySelector('.project-switcher')?.focus()
        return
      }
      if (e.key !== 'Enter' && e.key !== ' ') return
      const item = e.target.closest('.switcher-item[tabindex]')
      if (!item) return
      e.preventDefault()
      if (!e.repeat) item.click()
    },
    /**
     * 下拉开着时 Tab 在它里面循环（同 AssignmentsPanel.onTab）。桌面端后面压着编辑器框体，
     * utils/modalFocusGuard.js 会把 Tab 圈进盖住框体的那层遮罩，而菜单是遮罩的兄弟节点、不在里面，
     * 焦点就停在空遮罩上。挂在 window 捕获段先接住，守卫看到已处理就让路。
     */
    trapSwitcherTab(open) {
      if (this._switcherKeydown) window.removeEventListener('keydown', this._switcherKeydown, true)
      this._switcherKeydown = open ? (event) => this.onSwitcherTab(event) : null
      if (open) window.addEventListener('keydown', this._switcherKeydown, true)
    },
    onSwitcherTab(event) {
      if (event.isComposing || event.keyCode === 229) return
      const menu = document.querySelector('.switcher-menu')
      if (!menu) return
      if (event.key === 'Escape' && !menu.contains(document.activeElement)) return this.onSwitcherMenuKeydown(event)
      if (event.key !== 'Tab') return
      event.preventDefault()
      event.stopPropagation()
      const stops = [...menu.querySelectorAll('input, [tabindex="0"]')]
      const at = stops.indexOf(document.activeElement)
      const next = event.shiftKey ? stops[(at <= 0 ? stops.length : at) - 1] : stops[(at + 1) % stops.length]
      next?.focus()
    },
    openMatterArchive(mode = 'export') {
      if (this.isClientView) return
      this.projectSwitcherOpen = false
      const effectiveMode = mode === 'verify' || !this.hasNamedProject ? 'verify' : 'export'
      this.matterArchiveDialog = { visible: true, mode: effectiveMode }
    },
    async prepareMatterArchiveExport() {
      const result = await flushDirtyEditors(this._libreRefs || (this._libreRefs = {}), [this._plainTextRefs, this._drawioRefs])
      if (result && result.failed > 0) {
        throw new Error(this.$t(result.copyOnly ? 'editor.copyOnlyLeave' : 'version.archiveSaveBeforeExportFailed'))
      }
      return result
    },
    /** 概览标签里点某条历史对话：已经在工作台里了，就地切会话，不跳页 */
    openConversationInPanel(conversationId) {
      if (!conversationId) return
      this.restoredLastConversation = true // 指定了要开哪一条，别让恢复再抢一次
      if (!this.showAiPanel) this.toggleAiPanel()
      this.loadHistoryChat({ conversationId }) // 面板还没挂上时它自己会等
    },
    // 离开工作台的唯一出口。
    //
    // 两件事必须在这里一起做，缺一件都出过问题：
    // 1) **先把还没落盘的编辑器内容存下来**。自动保存是防抖的，敲完最后一个字到真正
    //    落盘之间有一段窗口；reLaunch 直接销毁页面组件树，LibreOfficeEditor 的
    //    beforeUnmount 自己写着「export 需要活的 webview，从这里保存已经太晚」——
    //    于是那几秒的改动静默丢失，连个提示都没有。
    // 2) 工作台参与的跳转一律 reLaunch：navigateTo 会把工作台留在页面栈里，
    //    从列表页再进另一个项目就出现两个存活的工作台实例（全局监听多实例地雷）。
    //
    // 逐个保存；只要仍有未落盘的改动就留在工作台，让用户重试或先关闭该文档处理。
    async leaveWorkbench(url, options) {
      const { restartRecovery = false, canNavigate = () => true, beforeNavigate } = options || {}
      if (!restartRecovery) this._restartRecovery?.cancel()
      // 标签快照（dev-board#1049）：离开前同步写一次，不等节流
      if (this.flushTabSnapshot) this.flushTabSnapshot()
      if (!restartRecovery) {
        const sending = this.waitForSends?.()
        if (sending) await sending
        const going = this.confirmLeaveWhileEditing?.() ?? true
        if (going !== true && !(await going)) return false
      }
      try {
        const result = await flushDirtyEditors(
          this._libreRefs || (this._libreRefs = {}), [this._plainTextRefs, this._drawioRefs], { final: true })
        if (result.failed > 0) {
          const refused = Object.values(this._libreRefs || {}).find(inst => inst?.dirty && inst.localSaveReason === 'DOCX_INVALID_XML')
          if (refused) {
            uni.showModal({ title: this.$t('editor.unsavedCloseTitle'),
              content: refused.localContentSaveText || (refused.invalidDocxLink ? this.$t('editor.invalidDocxLink', refused.invalidDocxLink) : this.$t('editor.invalidDocxSave')),
              showCancel: false, confirmText: this.$t('editor.keepEditing') })
          } else uni.showToast({ title: this.$t(result.copyOnly ? 'editor.copyOnlyLeave' : 'editor.saveBeforeLeaving'), icon: 'none', duration: 4000 })
          return false
        }
      } catch (e) {
        console.warn('[project-overview] flush before leaving failed', e)
        uni.showToast({ title: this.$t('editor.saveBeforeLeaving'), icon: 'none', duration: 4000 })
        return false
      }
      // 概览各栏没存上的改动（dev-board#2954）：先补存，存不上点名栏位让用户选。
      // 欢迎页命令在途时沿用它那一次离开（同一个期限、同一个决定），否则这是一次单独的离开
      const attempt = (options && options.leaveAttempt) || this._leaveAttempt || leaveAttempt()
      if (!restartRecovery && !(await confirmLeaveWithDrafts(this.projectId, attempt))) return false
      if (!canNavigate()) return false
      if (beforeNavigate) await beforeNavigate()
      const undoHandover = this.saveHandover?.()
      this.leaveChat()
      try {
        await new Promise((resolve, reject) => uni.reLaunch({ url, success: resolve, fail: reject }))
      } catch (e) {
        undoHandover?.()
        this.stayInChat()
        throw e
      }
      return true
    },
    // 「全部项目…」打开欢迎页完整目录，不离开工作台。
    goAllProjects() {
      this.projectSwitcherOpen = false
      this.openProjectsPane()
    },
    // 切换器底部「关闭项目」与菜单「关闭项目」走同一个离开出口：先落盘、问一次没存上的案件信息，再关（dev-board#2954）
    async closeProjectFromSwitcher() {
      this.projectSwitcherOpen = false
      await this.leaveWorkbench('/pages/project-list/project-list')
    },
    // 日程（命令「日程」、账户下拉「我的日程」）：中栏日程标签（dev-board#1048），不再离开工作台
    goCalendar() {
      this.openCalendarTab()
    },
    // ---------- 事项（dev-board#899）：工作台唯一的 TaskDialog ----------
    openTaskDialog({ mode = 'create', task = null, presetFileIds = [] } = {}) {
      if (this.isClientView) return
      // 无项目态（dev-board#1047）：日程面板读的是全部项目的事项，新建走全局形态——
      // TaskDialog 不锁项目、给一个项目下拉（候选拉一次项目清单）
      if (!this.hasNamedProject) this.loadTaskDialogProjects()
      this.taskDialog = {
        visible: true,
        mode: mode === 'edit' && task ? 'edit' : 'create',
        task: mode === 'edit' ? task : null,
        presetFileIds: Array.isArray(presetFileIds) ? presetFileIds.filter((id) => id != null) : [],
      }
    },
    async loadTaskDialogProjects() {
      try {
        const res = await getMyProjects()
        const list = Array.isArray(res) ? res : (res && res.data) || []
        this.taskDialogProjects = list.map((p) => ({ id: p.id, name: p.name, myRole: p.myRole }))
      } catch (e) {
        this.taskDialogProjects = []
      }
    },
    onFileTreeAddTask(file) {
      if (!file || file.id == null) return
      this.openTaskDialog({ mode: 'create', presetFileIds: [file.id] })
    },
    // 文件右键「查看事项 (N)」：打开 rail 日程面板并按这份文件过滤
    onFileTreeViewTasks(file) {
      if (!file || file.id == null) return
      this.calendarFileFilter = file.id
      this.calendarFileFilterName = file.name || ''
      if (this.leftPaneKey !== 'plugin-calendar' || this.sidebarCollapsed) this.toggleLeftPane('calendar')
      this.$nextTick(() => uni.$emit('awd:plugin-sidebar-command', { pluginId: 'calendar', command: 'calendar-file', fileId: file.id, name: file.name || '' }))
    },
    // 事项上的文件芯片 → 在工作台里打开该文件。以服务端为准查文件（文件树可能没展开到那一层）；
    // 查不到（已删除/不属于本项目）就提示，不静默。
    async onTaskOpenFile(payload) {
      const fileId = payload && payload.fileId
      if (fileId == null) return
      let file = null
      try {
        file = await getFileDetail(Number(this.projectId), fileId)
      } catch (e) {
        file = null
      }
      if (!file || !file.id || file.isDeleted || file.deleted) {
        uni.showToast({ title: this.$t('calendar.fileMissing'), icon: 'none' })
        return
      }
      this.taskDialog.visible = false
      this.openFile(file)
    },
    // 标签快照恢复前只核对引用的文件（回收站里的不在其中），
    // Map<String(id), file>。只在快照里真有文件 / 对比标签时才调。
    async fetchTabSnapshotFileIndex(ids) {
      const resp = await getProjectFilesByIds(this.projectId, ids)
      const files = Array.isArray(resp) ? resp : ((resp && resp.data) || [])
      const index = new Map()
      for (const f of files) {
        if (f && !f.isFolder && f.id !== null && f.id !== undefined) index.set(String(f.id), f)
      }
      return index
    },
    // Cmd+P 快速打开面板选中文件
    onQuickOpenFile(file) {
      this.quickOpenVisible = false
      if (file) this.openFile(file)
    },
    /**
     * 命令面板选中一条：关面板，然后走和菜单栏**完全同一条**派发链
     * （appMenuBridge.handleAction）——两个入口共用一份 when 判定与一份实现。
     */
    async onCommandPaletteRun(item) {
      this.commandPaletteVisible = false
      if (!item || !item.id) return
      const { runCommandById } = await import('@/utils/appMenuBridge.js')
      await runCommandById(item.id)
    },
    // 文件树右键「在访达中显示」：后端解析物理路径（localRoot 感知），桌面壳高亮
    async onRevealFile(file) {
      if (!file) return
      const shellApi = host.fs && host.fs.showItemInFolder
      if (!shellApi) return
      try {
        let path = null
        if (file.isFolder) {
          // 文件夹没有独立物理路径记录：用项目根 + 无法精确时退回项目根
          const r = await getProjectLocalPath(this.projectId)
          path = r && r.data && r.data.path
        } else {
          const r = await getFileLocalPath(file.id)
          path = r && r.data && r.data.path
          if (!(r && r.data && r.data.exists)) {
            uni.showToast({ title: this.$t('workbench.fileNotOnDisk'), icon: 'none' })
            return
          }
        }
        if (path) await host.fs.showItemInFolder(path)
      } catch (e) {
        uni.showToast({ title: errorText(e, this.$t(revealFailedKey())), icon: 'none' })
      }
    },
    // 文件树右键「发送…」/ 菜单「文件 > 发送…」（dev-board#382）：后端解析物理路径，
    // 桌面壳分平台处理——macOS 弹系统分享面板（微信在里面，选中后微信自己弹对话选择），
    // Windows 只能把文件放进剪贴板再提示去微信里粘贴。
    async onShareFile(file) {
      if (!file || file.isFolder) return
      const shareApi = host.fs && host.fs.shareFile
      if (!shareApi) return
      try {
        const r = await getFileLocalPath(file.id)
        const path = r && r.data && r.data.path
        if (!(r && r.data && r.data.exists) || !path) {
          uni.showToast({ title: this.$t('workbench.fileNotOnDisk'), icon: 'none' })
          return
        }
        const res = await host.fs.shareFile(path)
        if (!res || !res.ok) {
          const key = res && res.reason === 'unsupported' ? 'workbench.shareUnsupported' : 'workbench.shareFailed'
          uni.showToast({ title: this.$t(key), icon: 'none' })
          return
        }
        if (res.mode === 'clipboard') {
          uni.showToast({ title: this.$t('workbench.shareClipboardHint'), icon: 'none', duration: 4000 })
        }
      } catch (e) {
        uni.showToast({ title: errorText(e, this.$t('workbench.shareFailed')), icon: 'none' })
      }
    },
    // 「有一次采纳等待处理」固定条的入口：切到版本面板，AdoptConflictDialog 会随
    // 面板的 /status 自动弹出（它本来就是这么起来的，含崩溃后重开的场景）。
    goHandleAdoptConflict() {
      this.openProjectVersionPanel()
    },
    openProjectVersionPanel() {
      this.versionFileFilter = null
      if (this.leftPaneKey !== 'version' || this.sidebarCollapsed) this.toggleLeftPane('version')
      this.checkAdoptConflict()
    },
    async prepareVersionCommit() {
      const result = await flushDirtyEditors(this._libreRefs, [this._plainTextRefs, this._drawioRefs], { timeoutMs: 0 })
      if (result.failed) {
        uni.showToast({ title: this.$t(result.copyOnly ? 'editor.copyOnlyLeave' : 'version.saveBeforeCommitFailed'), icon: 'none', duration: 4000 })
        return false
      }
      return true
    },
    confirmVersionBeforeLeaving({ isCurrent = () => true } = {}) {
      if (!this.hasNamedProject || this.isClientView) return Promise.resolve(true)
      if (!this._versionExitPromise) {
        const projectId = this.projectId
        const overlayHolder = Symbol('version-exit')
        const blockInput = event => { event.preventDefault(); event.stopImmediatePropagation() }
        const releaseProgress = () => {
          if (typeof window !== 'undefined') window.removeEventListener('keydown', blockInput, true)
          setGlobalOverlay(false, overlayHolder)
          uni.hideLoading()
        }
        const guard = createVersionExitGuard({
          isCurrent: () => isCurrent() && !this._versionStatusDisposed && projectId === this.projectId,
          save: () => this.prepareVersionCommit(),
          progress: (stage) => {
            if (stage === 'idle') { releaseProgress(); return }
            if (stage === 'saving') uni.hideToast?.()
            // A loading mask alone cannot cover native BrowserViews or stop
            // keyboard edits underneath. Hold both barriers until the receipt.
            setGlobalOverlay(true, overlayHolder)
            if (typeof window !== 'undefined') window.addEventListener('keydown', blockInput, true)
            const key = { saving: 'exitProgressSaving', committing: 'exitProgressCommitting', checking: 'exitProgressChecking' }[stage]
            uni.showLoading({ title: this.$t('version.' + key), mask: true })
          },
          readStatus: async () => {
            const result = await getVersionStatus(projectId)
            return result?.data || {}
          },
          choose: async () => {
            const result = await showSheet({
              title: this.$t('version.exitPrompt', { name: this.project?.name || '' }),
              itemList: [this.$t('version.exitCommit'), this.$t('version.exitSkip')],
              cancelText: this.$t('version.exitCancel'),
            })
            return result.tapIndex === 0 ? 'commit' : result.tapIndex === 1 ? 'skip' : 'cancel'
          },
          commit: async () => {
            const result = await endWorkSession(projectId, '')
            await this.onVersionPanelStatusChanged()
            this.collabRefreshToken += 1
            return result?.data || {}
          },
          chooseFailure: async () => {
            const result = await showSheet({
              title: this.$t('version.exitCheckFailed'),
              itemList: [this.$t('common.retry'), this.$t('version.exitSkip')],
              cancelText: this.$t('version.exitCancel'),
            })
            return result.tapIndex === 0 ? 'retry' : result.tapIndex === 1 ? 'skip' : 'cancel'
          },
          onBlocked: (reason) => {
            if (reason === 'conflict' || reason === 'new-changes') this.openProjectVersionPanel()
            const key = reason === 'conflict' ? 'exitConflict'
              : reason === 'new-changes' ? 'exitNewChanges'
                : reason === 'save-failed' ? 'saveBeforeCommitFailed' : 'exitCheckFailed'
            uni.showToast({ title: this.$t('version.' + key), icon: 'none', duration: 5000 })
          },
        })
        this._versionExitPromise = guard.confirm().finally(() => { releaseProgress(); this._versionExitPromise = null })
      }
      return this._versionExitPromise
    },
    scheduleVersionStatusRefresh() {
      if (this._versionStatusDisposed || !this.isActiveOverviewInstance()) return
      clearTimeout(this._versionStatusRefreshTimer)
      this._versionStatusRefreshTimer = setTimeout(() => this.checkAdoptConflict(), 400)
    },
    stopVersionStatusUpdates() {
      this._versionStatusDisposed = true
      this._versionStatusSeq = (this._versionStatusSeq || 0) + 1
      clearInterval(this._versionStatusTimer)
      clearTimeout(this._versionStatusRefreshTimer)
      if (this._onFileSavedVersion) uni.$off('awd:file-saved', this._onFileSavedVersion)
      this._onFileSavedVersion = null
    },
    // 裁决清单里「打开合并比对稿」/「查看合并稿」：标签页由 fileOpenTabs 开
    // （openMergeReviewTab 是同一批任务里另一件产出，并行开发期间可能还没到位——
    // 没有就退回原来的整份对比标签，不让按钮点了没反应）。
    onOpenMergeReview(spec) {
      if (typeof this.openMergeReviewTab === 'function') { this.openMergeReviewTab(spec); return }
      this.onVersionCompareFile({
        path: spec.path, name: spec.name, newRef: spec.otherRef, oldRef: spec.mainRef,
      })
    },
    // 「重试自动合并」：清掉这份文件的失败记账，再拉一次 /status 让编排器重跑它
    onRetryMerge({ path }) {
      if (this._documentMerge) this._documentMerge.retry(path)
      this.checkAdoptConflict()
    },
    // 进页面时问一次「有没有停在待裁决的采纳」：版本面板可能整个会话都没被打开过
    // （比如上次崩在裁决窗口里、这次进来直接停在资源管理器），那样就没有任何东西
    // 会去拉 /status，律师看不到任何提示。面板打开后由它的 adopt-conflict 事件接管；
    // 面板内部的结束工作/丢弃/回主线/采纳/放弃等操作完成后也会经 status-changed
    // 事件再调一次这里，否则底部状态栏会停在操作之前的样子（同步滞后 bug）。
    async checkAdoptConflict() {
      if (this._versionStatusDisposed || !this.projectInfoLoaded || !this.hasNamedProject || this.isClientView) return
      const projectId = this.projectId
      const seq = this._versionStatusSeq = (this._versionStatusSeq || 0) + 1
      try {
        const res = await getVersionStatus(projectId)
        if (this._versionStatusDisposed || projectId !== this.projectId || seq !== this._versionStatusSeq) return
        const d = (res && res.data) || {}
        this.versionStatusLoaded = true
        this.versionStatusError = false
        this.adoptConflictPending = !!(d.adoptConflict || d.cloudConflict || d.sessionEndConflict)
        // 三语境判定链的优先级由后端保证互斥（sessionEnd > cloud > adopt），这里照同序取。
        const conflict = d.sessionEndConflict || d.cloudConflict || d.adoptConflict || null
        const ctx = d.sessionEndConflict ? 'session-end' : (d.cloudConflict ? 'cloud' : 'adopt')
        this.adoptPendingCount = conflict ? (conflict.conflictingPaths || []).length : 0
        // 不重叠的那些文件在这里被静默合掉（docx 走隐藏引擎实例，xlsx/pptx 走后端 POI），
        // 全部合成功就自己收尾，不打扰律师；有一份要他动手才把人带到裁决清单。
        // 组合函数内部按 (另一侧 tip, path) 幂等，这条每 120 秒轮询一次也不会重放。
        if (this._documentMerge && !this._projectVersionBusy) {
          this._documentMerge.onConflictStatus(conflict, ctx).catch((e) => {
            console.warn('[DocumentMerge] 自动合并编排失败', e)
          })
        }
        // 底部状态栏工作状态点（同一次 /status，不多打接口）
        this.versionWorkStatus = {
          enabled: !!d.enabled,
          working: !!d.working,
          changedCount: Number(d.changedCount || 0),
          onDraft: d.onDraft || null,
        }
      } catch (e) {
        if (this._versionStatusDisposed || projectId !== this.projectId || seq !== this._versionStatusSeq) return
        if (e.kind === 'VERSION_BUSY') {
          this.scheduleVersionStatusRefresh()
          return
        }
        this.versionStatusError = true
        console.warn('[Version] 读取采纳状态失败', e)
      }
    },

    // ==================== 协作（团队案件库） ====================
    // cloudStatus 是**不联网**的本地快照：它读的 origin/master 只在有人显式取回后
    // 才前移。进页面拉一次它（便宜、立刻有结果），随后再走一次联网的 checkCloud，
    // 之后靠定时器保鲜——不刷新的话，同事交了新稿本机可能几小时都显示「和大家的稿
    // 一致」，那是比不显示更糟的假绿灯。
    async onCollabAccountChanged() {
      this.stopCollabPolling()
      this.collabCloud = null
      if (typeof this.loadQueuedSubmit === 'function') this.loadQueuedSubmit()
      const lifecycle = this._collabStateLifecycle
      const projectId = this.projectId
      const accountGeneration = getCloudAccountGeneration()
      await this.fetchCollabState({ online: true })
      if (lifecycle === this._collabStateLifecycle && projectId === this.projectId
          && accountGeneration === getCloudAccountGeneration()
          && this.projectInfoLoaded && this.hasNamedProject && (!this.collabCloud || this.collabLinked)) {
        this.startCollabPolling()
      }
    },
    // Refresh the shared snapshot after panel actions without a token/refresh loop.
    async onVersionPanelStatusChanged() {
      await Promise.all([this.checkAdoptConflict(), this.fetchCollabState()])
    },
    async fetchCollabState({ online = false } = {}) {
      if (this._collabDisposed || !this.projectInfoLoaded || !this.hasNamedProject) return
      const seq = this._collabStateSeq = (this._collabStateSeq || 0) + 1
      const projectId = this.projectId
      const sessionId = getSessionId()
      const accountGeneration = getCloudAccountGeneration()
      const lifecycle = this._collabStateLifecycle || 0
      // C37: the 「核对中」 flag belongs to the online check that set it. A cached read (or a stop) bumps
      // _collabStateSeq; keying the clear on that left the flag on for good, and the 30 s poll and the focus
      // re-check both skip while it is set, so the header never checked again after the first 交稿.
      const checkSeq = online ? (this._collabCheckSeq = (this._collabCheckSeq || 0) + 1) : 0
      if (online) this.collabChecking = true
      try {
        const res = online ? await checkCloud(projectId) : await getCloudStatus(projectId)
        if (this._collabDisposed || projectId !== this.projectId || lifecycle !== (this._collabStateLifecycle || 0)
            || sessionId !== getSessionId() || accountGeneration !== getCloudAccountGeneration()) return
        if (seq !== this._collabStateSeq) {
          // A newer cached read cannot erase a completed network observation.
          // Reproject it once; this local read never starts another online check.
          if (online) {
            await this.fetchCollabState()
            // C37: the network check still happened; the header's 「x 秒前核对」 counts it
            this.collabCheckedAt = Date.now(); this.collabNow = this.collabCheckedAt
          }
          return
        }
        this.collabCloud = (res && res.data) || null
        // C12（lane C r3）：取回把同事的录像写进来之后，占位徽标要跟着消失，不能等重开窗口
        if (this.collabCloud && this.collabCloud.linked) this.$refs?.fileTree?.loadLocalOnly?.()
        // 成员名单只在已知「放进了案件库」时才并入云端参与人；协作状态落地前跑完的那次只拿到
        // 本机名单，这里得知已关联时补读一次，否则要等下次重载才看得到同事（J11）
        if (this._membersMissingCloud && this.collabCloud && this.collabCloud.linked) this.loadProjectMembers()
        // C48: the library's member list changed (e.g. a client joined through the portal): re-read it so
        // 「这份案卷的客户（N）」 follows. Only on a change, so the 30 s check costs no extra request.
        const membersVersion = this.collabCloud && this.collabCloud.membersVersion
        if (membersVersion) {
          if (this._collabMembersVersion && membersVersion !== this._collabMembersVersion) this.loadProjectMembers()
          this._collabMembersVersion = membersVersion
        }
        if (online) { this.collabCheckedAt = Date.now(); this.collabNow = this.collabCheckedAt }
        // C5: unreachable library -> the 30 s poll backs off (see startCollabPolling)
        if (online) this._collabPollFailures = this.collabCloud && this.collabCloud.offline ? (this._collabPollFailures || 0) + 1 : 0
        if (online && typeof this.retryQueuedSubmit === 'function') this.retryQueuedSubmit()
      } catch (e) {
        if (!e.aborted) console.warn('[Collab] 读取协作状态失败', e)
        if (online && !e.aborted) this._collabPollFailures = (this._collabPollFailures || 0) + 1
      } finally {
        if (online && checkSeq === this._collabCheckSeq) this.collabChecking = false
      }
    },
    // C5：核对已经过时（> 15 秒）时立刻联网再核对一次。触发点：窗口回到前台、打开一份文件、
    // 第一次点进文档（紧接着通常就要改字）。没放进案件库、正在核对、刚核对过都不打网络。
    recheckCollabIfStale() {
      if (this._collabDisposed || !this.isActiveOverviewInstance()) return
      if (this.collabCloud && !this.collabLinked) return
      if (this.collabChecking) return
      this.collabNow = Date.now()
      if (this.collabFresh) return
      this.fetchCollabState({ online: true })
    },
    // 定时保鲜。三道守卫缺一不可：只在活跃实例上跑（页面栈多实例地雷，PR#148/#151）、
    // 窗口不可见时不打网络、没放进案件库就整个不起定时器。
    startCollabPolling() {
      if (this._collabDisposed || this._collabPollTimer) return
      this._collabPollTimer = setInterval(() => {
        if (this._collabDisposed || !this.isActiveOverviewInstance()) return
        if (typeof document !== 'undefined' && document.hidden) return
        // Unknown after an account change still needs a retry; only an explicit
        // unlinked snapshot proves that there is no remote project to poll.
        if (this.collabCloud && !this.collabLinked) return
        // C5 (retest 0.91.1): at 120 s a colleague's 交稿 went unnoticed for ~2 min while the chip said 一致.
        // A check is a small refs query; one at a time (a slow check on a saturated link is not stacked).
        if (this.collabChecking) return
        // Back off while the library is unreachable: after the first failure retry at once (30 s), then 1, 2, 4 …
        // up to 16 min between checks, so an app left open overnight with the server down does not keep knocking.
        // One success resets it.
        // C52: the back-off is for an app left unattended. While the lawyer is in front of the window (focused, input
        // in the last 10 min) every tick re-checks, so a library that comes back shows within one interval.
        const attended = typeof document !== 'undefined' && typeof document.hasFocus === 'function' && document.hasFocus()
          && (Date.now() - (this._collabLastActive || 0)) < 10 * 60 * 1000
        const failures = attended ? 0 : (this._collabPollFailures || 0)
        this._collabPollSkipped = (this._collabPollSkipped || 0) + 1
        if (this._collabPollSkipped < Math.min(2 ** Math.max(failures - 1, 0), 32)) return
        this._collabPollSkipped = 0
        this.fetchCollabState({ online: true })
      }, 30000) // C5: was 120000
      if (typeof this.startCollabFreshness === 'function') this.startCollabFreshness()
    },
    // C5：「刚核对过」的时钟与联网再核对的触发点（窗口回到前台、第一次点进文档）
    startCollabFreshness() {
      if (this._collabClockTimer) return
      // 时钟：只推进 collabNow，不打网络
      this._collabClockTimer = setInterval(() => { this.collabNow = Date.now() }, 5000)
      this._collabOnFocus = () => { this._collabLastActive = Date.now(); this.recheckCollabIfStale() }
      this._collabOnDocInteraction = () => { this._collabLastActive = Date.now(); this.recheckCollabIfStale() }
      // C52: recent input = the lawyer is here (the poll skips its failure back-off)
      this._collabLastActive = Date.now()
      this._collabOnActivity = () => { this._collabLastActive = Date.now() }
      if (typeof window !== 'undefined') {
        window.addEventListener('pointerdown', this._collabOnActivity, { passive: true, capture: true })
        window.addEventListener('keydown', this._collabOnActivity, { passive: true, capture: true })
      }
      if (typeof window !== 'undefined') window.addEventListener('focus', this._collabOnFocus)
      // C11：网络恢复时也核对一次（排着队的交稿据此自动交）
      if (typeof window !== 'undefined') window.addEventListener('online', this._collabOnFocus)
      uni.$on('awd:doc-interaction', this._collabOnDocInteraction)
      uni.$on('awd:doc-activity', this._collabOnActivity) // C52: typing in the editor counts as input
    },
    stopCollabFreshness() {
      if (this._collabClockTimer) { clearInterval(this._collabClockTimer); this._collabClockTimer = null }
      if (this._collabOnFocus && typeof window !== 'undefined') window.removeEventListener('focus', this._collabOnFocus)
      if (this._collabOnFocus && typeof window !== 'undefined') window.removeEventListener('online', this._collabOnFocus)
      if (this._collabOnDocInteraction) uni.$off('awd:doc-interaction', this._collabOnDocInteraction)
      if (this._collabOnActivity) uni.$off('awd:doc-activity', this._collabOnActivity)
      if (this._collabOnActivity && typeof window !== 'undefined') {
        window.removeEventListener('pointerdown', this._collabOnActivity, { capture: true })
        window.removeEventListener('keydown', this._collabOnActivity, { capture: true })
      }
      this._collabOnActivity = null
      this._collabOnFocus = null
      this._collabOnDocInteraction = null
    },
    stopCollabPolling({ dispose = false } = {}) {
      if (dispose) this._collabDisposed = true
      this._collabStateLifecycle = (this._collabStateLifecycle || 0) + 1
      this._collabStateSeq = (this._collabStateSeq || 0) + 1
      if (this._collabPollTimer) { clearInterval(this._collabPollTimer); this._collabPollTimer = null }
      if (typeof this.stopCollabFreshness === 'function') this.stopCollabFreshness()
    },
    // C45: 「邀请客户」 and an empty 「这份案卷的客户（0）」 land on the invite dialog's 客户 tab
    openInviteClient() {
      this.inviteInitialTab = 'CLIENT'
      this.showInviteModal = true
    },
    openCollab(tab) {
      this.collabInitialTab = typeof tab === 'string' ? tab : 'casefile'
      this.collabDialogVisible = true
    },
    // 交稿引导（dev-board#645）。页面这边只管开窗：弹窗打开后自己走一次联网的状态
    // 重读（三步清单上的勾选直接决定律师下一步点哪个按钮，用一份几分钟没刷新的快照
    // 渲染它是在骗人），读完再经 changed 事件把页面这份也带新。
    openBackupConsent() {
      uni.$emit(OPEN_BACKUP_CONSENT_EVENT)
    },
    // C11：没联网时交稿 → 记下「待交」，联网后自动交一次
    onSubmitQueuedOffline() {
      this.collabRetryQueued = true
      try { uni.setStorageSync('awd_collab_retry_' + this.projectId, '1') } catch (e) { /* storage unavailable */ }
    },
    loadQueuedSubmit() {
      try { this.collabRetryQueued = uni.getStorageSync('awd_collab_retry_' + this.projectId) === '1' } catch (e) { this.collabRetryQueued = false }
    },
    clearQueuedSubmit() {
      this.collabRetryQueued = false
      try { uni.removeStorageSync('awd_collab_retry_' + this.projectId) } catch (e) { /* storage unavailable */ }
    },
    async retryQueuedSubmit() {
      const c = this.collabCloud || {}
      if (!this.collabRetryQueued || this._collabRetrying || c.offline || c.removed || c.merging) return
      if (!c.pendingUpload || this.collabMemberBlocked) { this.clearQueuedSubmit(); return }
      // 只试一次：先清标志再交，失败也不在这里循环（律师点交稿仍可再试）
      this._collabRetrying = true
      this.clearQueuedSubmit()
      try {
        const res = await uploadToCloud(this.projectId)
        const d = (res && res.data) || {}
        if (d.status === 'UPLOADED') uni.showToast({ title: this.$t('workbench.queuedSubmitDone'), icon: 'none' })
        else if (d.status === 'CONFLICT') this.onCollabConflict()
        else if (d.message) uni.showToast({ title: d.message, icon: 'none' })
      } catch (e) {
        if (!showLargeFileBackupBlock(e, (k) => this.$t(k))) uni.showToast({ title: errorText(e, this.$t('version.submitFailed')), icon: 'none' })
      } finally {
        this._collabRetrying = false
        this.fetchCollabState()
      }
    },
    openSubmitGuide() {
      // C8：只读成员 / 已被移出：不走交稿清单（三步走完才被拒，律师会以为改动交上去了）
      if (this.collabMemberBlocked) {
        uni.showToast({ title: this.collabMemberBarText, icon: 'none', duration: 4000 })
        return
      }
      this.submitGuideMode = 'guide'
      this.submitGuideVisible = true
    },
    openCollabHelp() {
      this.submitGuideMode = 'help'
      this.submitGuideVisible = true
    },
    // 协作抽屉里的「查看提交历史」：抽屉是模态的，开完标签还挂在上面就把它挡住了。
    onOpenHistoryFromCollab() {
      this.collabDialogVisible = false
      this.openCommitHistoryTab({})
    },
    // 抽屉里做完动作：页面自己的状态、版本面板那份状态、以及「有没有等着做选择的
    // 文件」三处都要跟着走一遍。
    //
    // 补起定时器这一步不能省：onLoad 那次遇到还没放进案件库的案卷会直接 return，
    // 定时器根本没起过；律师随后在抽屉里点「放进团队案件库」，chip 就此定格在这一刻，
    // 同事再交多少稿也不会刷新——假绿灯比不显示更糟（口径见 fetchCollabState 的注释）。
    // startCollabPolling 自带 _collabPollTimer 幂等守卫，每次动作后都调一遍是安全的。
    onCollabChanged(payload) {
      const lifecycle = this._collabStateLifecycle || 0
      // C10：协作抽屉「刷新状态」刚联网核对过，直接用它的结果（再读本地快照会把它盖掉）
      if (payload && payload.cloud) {
        this.collabCloud = payload.cloud
        this.collabCheckedAt = Date.now()
        this.collabNow = this.collabCheckedAt
      }
      // C30: a landed 交稿 is itself proof that local == library — a fresh check, no waiting on the network
      if (payload && payload.submitted) {
        this.collabCheckedAt = Date.now()
        this.collabNow = this.collabCheckedAt
      }
      ;(payload && payload.cloud ? Promise.resolve() : this.fetchCollabState()).then(() => {
        if (this._collabDisposed || lifecycle !== (this._collabStateLifecycle || 0)) return
        if (this.collabLinked) this.startCollabPolling()
      })
      this.checkAdoptConflict()
      this.collabRefreshToken += 1
    },
    // 交稿/取回撞上了两边都改过同一处：把人送到裁决现场（版本面板，三选一弹窗随
    // 面板的 /status 自动弹出）。
    onCollabConflict() {
      this.checkAdoptConflict()
      this.collabRefreshToken += 1
      this.goHandleAdoptConflict()
    },

    // EasyVoice Integration
    async handleEasyVoiceDocRequest(callback) {
      console.log('[EasyVoice] Requesting doc text...')
      this.easyVoiceImportCallback = callback
      this.filePickerAllowFolder = false
      this.showFilePicker = true
    },

    // ==================== Desensitize Handlers ====================
    prepareSensitiveFile(fileId) {
        return saveSensitiveInput(fileId, this._libreRefs, this._plainTextRefs)
    },
    /** 脱敏副本刚生成（dev-board#2801）：问一次原件还给不给 AI 看，默认不给。 */
    async askAiAccessAfterRedaction(fileId, copy, exposedNames = []) {
        if (!aiBlockedFeatureOn()) return
        const projectId = this.projectId
        const isCurrent = () => String(this.projectId) === String(projectId)
        try {
            const resp = await getProjectFiles(projectId, null, true)
            const file = (Array.isArray(resp) ? resp : resp?.data || []).find(item => String(item.id) === String(fileId))
            if (!file || !isCurrent()) return
            const changed = await changeAiAccess({
                projectId, file, blocked: true, copy, exposedNames, isCurrent,
                openSettings: o => this.openSettingsTab(o),
                openVault: path => this.openVaultTab(path ? { path } : {})
            })
            if (changed) await this.$refs.fileTree?.loadFiles?.()
        } catch (error) {
            uni.showToast({ title: this.$t('fileTree.aiAccessFailed'), icon: 'none' })
        }
    },
    // 第二个参数是给面板的同步回执：没回执，面板就把「选择器打不开」显示出来，
    // 而不是让用户对着一个毫无反应的「浏览」按钮猜（dev-board B6）。
    handleDesensitizeSelectFile(callback, ack) {
        if (!this.projectId) return
        this.desensitizeFileSelectCallback = callback
        this.filePickerAllowFolder = false
        this.showFilePicker = true
        if (typeof ack === 'function') ack()
    },
    handleDesensitizeActiveFile(callback) {
        const active = this.focusedPane === 'left' ? this.activeFileLeft : this.activeFileRight
        // If no file focused but files open, pick the first one from left
        const target = active || (this.leftFiles.length > 0 ? this.activeFileLeft : null)
        callback(target)
    },
    handleDesensitizeSuccess(file) {
        if (!file) return

        // Refresh file tree to show the new file
        if (this.$refs.fileTree && this.$refs.fileTree.refresh) {
            this.$refs.fileTree.refresh()
        }

        // Open the file directly
        // The backend returns the full ProjectFile object now
        this.openFile(file)
    },

    // 三个面板（脱敏 / 诉讼可视化 / EasyVoice）共用这一个选择器，各自把 resume 回调
    // 暂存在页面字段上。用户点取消（含点遮罩、点 ×）时不清，残留的旧回调会在下一次
    // 别的面板开选择器时抢先命中 handleFilePickerConfirm 的分支——新面板的回调永远不
    // 会被调用，用户选了文件却什么都没发生。
    handleFilePickerCancel() {
        const pluginCallback = this.desensitizeFileSelectCallback
        this.desensitizeFileSelectCallback = null
        if (pluginCallback) pluginCallback(null)
        const scopeCallback = this.litigationScopeCallback
        this.litigationScopeCallback = null
        if (scopeCallback) scopeCallback(null)
        const voiceCallback = this.easyVoiceImportCallback
        this.easyVoiceImportCallback = null
        if (voiceCallback) voiceCallback(null)
    },

    async handleFilePickerConfirm(file) {
        if (!file || !file.id) return

        // Desensitize File Picker callback
        if (this.desensitizeFileSelectCallback) {
            this.desensitizeFileSelectCallback(file)
            this.desensitizeFileSelectCallback = null
            return
        }

        // 诉讼可视化的材料范围选择：只取名字，不导入内容——AI 自己会去读。
        //
        // 文件与文件夹必须分开说。以前一律拼成《名字》（fileId=N），模型读起来就是
        // 一份文档，于是拿去调 extract_file_text，撞上「这是个文件夹」的错误就卡死了。
        // 文件夹要明说是文件夹、并把下一步（先列目录再逐份读）交代清楚。
        if (this.litigationScopeCallback) {
            const isFolder = file.fileType === 'folder' || file.isFolder
            this.litigationScopeCallback({
                label: isFolder ? this.$t('workbench.folderScopeLabel', { name: file.name }) : file.name,
                isFolder,
                description: isFolder
                    ? this.$t('workbench.folderScopeDesc', { name: file.name, id: file.id })
                    : this.$t('workbench.fileScopeDesc', { name: file.name, id: file.id })
            })
            this.litigationScopeCallback = null
            return
        }

        try {
            uni.showLoading({ title: this.$t('workbench.importing') })

            // Check if it is a text file -> use content directly if available/loaded?
            // Better to call backend always for consistency, or check file extension.
            // Backend endpoint handles doc/docx decoding which is the main point.

            const res = await getFileText(file.id, 'read')
            if (res && res.code === 0) {
                // 朗读读的是文字，不是 Markdown 记号（巡检 1203-1050）
                const text = /\.(md|markdown)$/i.test(file.name || '') ? markdownToSpeechText(res.data) : res.data
                if (this.easyVoiceImportCallback) {
                    this.easyVoiceImportCallback(text, file.id)
                }
                // P0: 打开文件到右侧标签页

                // Extract fileType from name if missing
                let fileType = file.fileType
                if (!fileType && file.name) {
                  const ext = file.name.split('.').pop()
                  if (ext && ext !== file.name) {
                    fileType = ext.toLowerCase()
                  }
                }

                this.openFile({
                  id: file.id,
                  wpsFileId: file.wpsFileId,
                  name: file.name,
                  fileType: fileType,
                  filePath: file.filePath
                })
                uni.showToast({ title: this.$t('workbench.importSuccess'), icon: 'success' })
            } else {
                throw new Error(res.message || this.$t('workbench.importFailed'))
            }
        } catch (e) {
            console.error('Failed to import doc text', e)
            uni.showToast({ title: this.$t('workbench.importFailedWithMsg', { msg: errorText(e) }), icon: 'none' })
        } finally {
            uni.hideLoading()
            this.easyVoiceImportCallback = null
        }
    },

    // TTS Karaoke Highlighting（#79：经 LibreOffice 执行器 find+select 实现）
    async handleTtsHighlight(sentence, sourceFileId) {
      console.log('[TTS Highlight] Highlighting:', sentence?.substring(0, 50) + '...')

      if (!this.libreOfficeActive || !this.libreOfficeExecutor) {
        console.warn('[TTS] No embedded editor available for highlighting')
        return
      }
      try {
        const keyword = String(sentence || '').trim()
        if (!keyword) return
        const found = await this.libreOfficeExecutor.executeCommand('find_text_locations', { keyword })
        const first = found && Array.isArray(found.matches) && found.matches[0]
        const anchor = first && first.anchorId
        if (!anchor) {
          console.warn('[TTS] Sentence not found in document')
          return
        }
        if (sourceFileId && String(this.getPluginActiveEditor()?.fileId) !== String(sourceFileId)) return
        await this.libreOfficeExecutor.executeCommand('set_selection', { anchor })
      } catch (e) {
        console.warn('[TTS] Failed to highlight:', e && e.message)
      }
    },

    async handleTtsClearHighlight() {
      console.log('[TTS] Clearing highlight')

      if (!this.libreOfficeActive || !this.libreOfficeExecutor) return
      try {
        await this.libreOfficeExecutor.executeCommand('collapse_selection', { to: 'start' })
      } catch (e) {
        // 无选区时忽略
      }
    },

    async removeMember(member) {
      if (!this.projectId) return
      if (!this.canRemoveMember(member)) {
         uni.showToast({ title: this.$t('workbench.noPermissionRemoveMember'), icon: 'none' })
         return
      }
      uni.showModal({
        title: this.$t('workbench.removeMemberTitle'),
        content: this.$t('workbench.removeMemberConfirm', { name: member.displayName }),
        success: async (res) => {
          if (res.confirm) {
            try {
              await removeProjectMember(this.projectId, member.userId)
              uni.showToast({ title: this.$t('workbench.removed'), icon: 'success' })
              this.loadProjectMembers()
            } catch (e) {
              console.error(e)
              uni.showToast({ title: errorText(e, this.$t('workbench.removeFailed')), icon: 'none' })
            }
          }
        }
      })
    },
    canRemoveMember(targetMember) {
       if (!this.currentUser || !targetMember) return false
       if (this.currentUser.id === targetMember.userId) return false // Cannot remove self

       // Find my role in the project
       const myMember = this.projectMembers.find(m => m.userId === this.currentUser.id)
       if (!myMember) return false // Not a member?

       const myRole = myMember.role
       const targetRole = targetMember.role

       if (myRole === 'ADMIN') return true
       if (myRole === 'PARTICIPANT') {
           return targetRole === 'READ_ONLY' || targetRole === 'CLIENT'
       }
       return false
    },
    async pollDdClientInbox() {
      if (this._ddClientPollStopped) return
      try {
        if (this.isActiveOverviewInstance()) {
          const result = await pollDdClientNotifications({ onOpen: () => this.openDdClientTab() })
          if (!this._ddClientPollStopped) this.ddClientUnread = result.unread || 0
          if (this.ddCloudTrack && !this.isClientView) {
            const projectId = this.projectId
            const notices = await getDdNotifications(projectId)
            if (!this._ddClientPollStopped && String(projectId) === String(this.projectId)) {
              const unread = (notices || []).filter(notice => !notice.readAt)
              this.ddLawyerNotifications = unread
              // C21: a client's submission reloads the open checklist tab and the list counts.
              const signals = ddRequestSignals(this.ddRequestSignals, unread)
              if (signals !== this.ddRequestSignals) { this.ddRequestSignals = signals; this.$refs.ddFilesPanel?.fetchRequests() }
            }
          } else this.ddLawyerNotifications = []
        }
      } catch { /* The workspace keeps its own actionable connection errors. */ }
      finally { if (!this._ddClientPollStopped) this._ddClientPollTimer = setTimeout(() => this.pollDdClientInbox(), 15000) }
    },
    async readDdLawyerNotification(id) {
      try {
        await readDdNotification(id, this.projectId)
        this.ddLawyerNotifications = this.ddLawyerNotifications.filter(notice => String(notice.id) !== String(id))
      } catch { /* Keep unread until the read acknowledgement succeeds. */ }
    },
    onDdRequestChanged(request) {
      this.$refs.ddFilesPanel?.fetchRequests()
      for (const tab of [...this.leftFiles, ...this.rightFiles]) {
        if (this.isDdRequest(tab) && String(tab.requestId) === String(request?.id)) tab.name = request.name
      }
    },
    onDdRequestDeleted(requestId) {
      this.$refs.ddFilesPanel?.fetchRequests()
      for (const pane of ['left', 'right']) {
        const tabs = this[pane === 'left' ? 'leftFiles' : 'rightFiles']
        const tab = tabs.find(t => this.isDdRequest(t) && String(t.requestId) === String(requestId))
        if (tab) this.closeFile(tab.id, pane)
      }
    },
    isDdRequest(file) {
      return file && file.type === 'dd-request'
    },
    handleOpenDdRequest(req) {
      // 切换到尽调清单模式以便查看
      if (this.leftPaneKey !== 'dd-files') {
        this.toggleLeftPane('dd-files')
      }
      const file = {
        id: 'dd-' + req.id,
        requestId: req.id,
        focusItemId: req.focusItemId || null,
        name: req.name,
        type: 'dd-request',
        tabType: 'dd-request',
        fileType: 'dd',
        isFolder: false
      }
      this.openFile(file)
    },
    /**
     * 左栏面板要往 AI 面板发一句 kick-off prompt 时的统一前置。
     *
     * 此前三个面板（股东大会核查 / 会议纪要 / 诉讼可视化）各自写
     * `if (!$refs.chatInterface) toast('AI 面板未就绪')` —— 而 AI 面板默认是收起的，
     * 于是律师在面板里点「开始核查」，绝大多数情况下拿到的就是这句 toast，
     * 而且它不告诉人该怎么办。面板收着就先替他打开：
     *   1. showAiPanel 为 false 时走既有的 toggleAiPanel()（它顺带刷 AI 上下文 +
     *      拉历史，不能绕过去直接改标志位）；
     *   2. 有界轮询等 ChatInterface 挂上并暴露 sendExternalPrompt（$refs 要等一次
     *      渲染，组件内部还要初始化，$nextTick 一拍不够——实测这条路径上
     *      openConversationInPanel 用的是 600ms 的固定等待）；
     *   3. 真等不到才 toast 兜底。
     *
     * 上限 ~3s（30 × 100ms）：比固定 600ms 宽容，又不会在真出问题时把人挂住。
     */
    async resolveChatInterface() {
      // 无项目态没有 AI 面板（会话按项目隔离）：直接说清楚，不空等 3 秒
      if (!this.hasProject) {
        uni.showToast({ title: this.$t('welcome.aiNeedsProject'), icon: 'none' })
        return null
      }
      this.restoredLastConversation = true // 马上要往当前会话发 prompt，不能中途被换掉
      if (!this.showAiPanel) this.toggleAiPanel()
      // 右侧面板可能停着别的面板（dev-board#180）：要发 prompt 就得先切回对话 tab，
      // 否则消息发出去了、用户看着的还是变量库
      this.rightPaneKey = 'ai'
      // 事务所里正看着助理：同样先回到案件对话
      if (this.isFirmMode) this.leaveFirmAssistant()
      for (let i = 0; i < 30; i++) {
        await this.$nextTick()
        const chat = this.$refs.chatInterface
        if (chat && chat.sendExternalPrompt) return chat
        await new Promise((r) => setTimeout(r, 100))
      }
      uni.showToast({ title: this.$t('workbench.aiPanelNotReady'), icon: 'none' })
      return null
    },
    // 股东大会核查「开始核查」：把 kick-off prompt 交给 AI 面板以 AGENT 模式发送，
    // 并把返回的会话 ID 绑定回核查会话（面板据此展示 RUNNING 状态）
    async handleShareholderMeetingStart({ check, prompt }) {
      const conversationId = await this.sendToChat(prompt)
      if (conversationId && check && check.id) {
        try {
          await bindShareholderMeetingConversation(check.id, conversationId, 'RUNNING')
        } catch (e) {
          console.error('绑定核查会话失败', e)
        }
      }
    },

    // 会议录音「生成纪要」：prompt 由服务端拼好（触发词「会议纪要」开头才命中 skill 注入），
    // 这里只负责以 AGENT 模式发出去——与股东大会核查同一条路。
    async handleMeetingMinutesStart({ prompt }) {
      await this.sendToChat(prompt)
    },

    // 腾讯会议逐字稿与 AI 纪要/待办
    onOpenTmeetTranscript(meeting) {
      this.openTmeetTranscriptTab(meeting)
    },

    async handleTmeetMinutesStart({ prompt }) {
      await this.sendToChat(prompt)
    },

    async handleTmeetTodosStart({ prompt }) {
      await this.sendToChat(prompt)
    },

    // ==================== 诉讼可视化面板 ====================

    // 出图那句话由服务端拼好（触发词必须原样在正文里才命中 skill 注入），
    // 这里只负责以 AGENT 模式发出去——与股东大会核查同一条路。
    async handleLitigationStart({ prompt }) {
      await this.sendToChat(prompt)
    },

    // 插件开发面板「让 AI 开发」：kick-off prompt 必须以触发词「插件开发」开头才能
    // 命中 skill 注入，与股东大会核查同一条路——resolveChatInterface 负责在 AI
    // 面板收起时先打开它。
    async onPluginDevAiDevelop({ id, name, folderId }) {
      await this.sendToChat(this.$t('workbench.pluginDevAiPrompt', { id, name, folderId }))
    },

    // 插件启动面板（PluginGuidePane）的一键动作：把 manifest.guide.quickActions 里那句
    // prompt 以 AGENT 模式发进 AI 对话——与股东大会/诉讼可视化同一条 resolveChatInterface 路。
    // prompt 里含 skill 触发词才会命中注入（由插件作者在 manifest 里写对），这里只负责发出去。
    // worker 每次选区事件都会触发（拖选时一秒几十次），每次都是一轮 get_selection 往返：
    // 尾部防抖 200ms，只在停手后读一次。
    refreshActiveSelection(payload = null) {
      const other = payload && this.matterTabOf?.(payload.fileId)
      if (other) return this.refreshMatterSelection(other)
      // 别的窗格（例如 AI 正在改另一份文档）的选区事件先在这里丢掉，不能重置定时器，
      // 否则 200ms 内一条无关事件会把用户自己这一次刷新顶掉，选区标签停在旧内容。
      const tab = this.currentActiveTab
      if (payload && payload.fileId != null && tab && tab.id != null && String(payload.fileId) !== String(tab.id)) return
      clearTimeout(this._selectionRefreshTimer)
      this._selectionRefreshTimer = setTimeout(() => this.refreshActiveSelectionNow(payload), 200)
    },
    async refreshActiveSelectionNow(payload = null) {
      const tab = this.currentActiveTab
      if (!tab || tab.id == null) {
        this._selectionReadSeq = (this._selectionReadSeq || 0) + 1
        this.activeSelection = null
        return
      }
      if (payload && payload.fileId != null && String(payload.fileId) !== String(tab.id)) {
        return
      }
      const seq = this._selectionReadSeq = (this._selectionReadSeq || 0) + 1
      const targetId = tab.id
      // readActiveSelection 返回 { fileId, text }，这里要的是里面的字符串
      const read = await readActiveSelection(this._libreRefs, this._plainTextRefs, {
        side: this.focusedPane,
        fileId: targetId,
      })
      const text = read && read.text
      if (seq !== this._selectionReadSeq) return
      const curTab = this.currentActiveTab
      if (!curTab || String(curTab.id) !== String(targetId)) {
        this.activeSelection = null
        return
      }
      this.activeSelection = text ? { fileId: targetId, text } : null
    },

    async onEditorAiPrompt(payload) {
      const prompt = payload && payload.prompt
      if (!prompt) return
      const other = this.matterTabOf?.(payload.fileId)
      if (other) return this.sendMatterPrompt(other, payload)
      // 助理写的文件不在案件里，案件对话改不了它（dev-board#2588）
      if ([...this.leftFiles, ...this.rightFiles].some(tab => tab.workspaceProjectId && String(tab.id) === String(payload.fileId))) {
        uni.showToast({ title: this.$t('assistants.file.saveFirst'), icon: 'none' })
        return
      }
      if (payload && payload.selectionText && payload.fileId != null) {
        this.activeSelection = { fileId: payload.fileId, text: String(payload.selectionText) }
      }
      await this.sendToChat(prompt, {
        fileId: payload && payload.fileId,
        selectionText: payload && payload.selectionText,
      })
    },

    async onPluginChatPrompt({ prompt, projectId = this.projectId, isCurrent = () => true }) {
      if (!prompt || String(projectId) !== String(this.projectId) || !isCurrent()) return null
      return this.sendToChat(prompt, {}, () => projectId && String(projectId) === String(this.projectId) && isCurrent() && this.isActiveOverviewInstance())
    },

    async handleLitigationOpenFile({ fileId }) {
      if (!fileId) return
      const projectId = this.projectId
      const sessionId = getSessionId()
      const accountGeneration = getCloudAccountGeneration()
      const isCurrent = () => projectId === this.projectId && sessionId === getSessionId()
        && accountGeneration === getCloudAccountGeneration() && this.isActiveOverviewInstance()
      try {
        const pid = typeof projectId === 'string' ? Number(projectId) : projectId
        const file = await getFileDetail(pid, fileId)
        if (!isCurrent()) return
        if (!file?.id) throw new Error(this.$t('workbench.openFailed'))
        await this.openFile(file)
      } catch (e) {
        if (!isCurrent()) return
        uni.showToast({ title: this.$t('workbench.openFailed'), icon: 'none' })
        throw e
      }
    },

    // 材料范围选择：复用页面上那个 FilePickerDialog（与脱敏面板同一套回调约定）。
    // 只有这一个调用方开 allowFolder——律师给材料的自然单位就是卷宗文件夹。
    handleLitigationScopeSelect(callback) {
      this.litigationScopeCallback = callback
      this.filePickerAllowFolder = true
      this.showFilePicker = true
    },

    /**
     * method 小条钉在建链的那份文档上。小条不再自动收起（dev-board#138），
     * 所以必须有这一条：换标签、关文档之后，它不能还挂在别的文档上说「已关联」。
     * 用渲染期判断而不是 watch —— watch 漏一个入口（关标签/分屏挪动/退出项目）
     * 就是一条挂错文档的回执，判断放在渲染期漏不掉。
     */
    isEvidenceBarOnActiveDoc(activeFile) {
      const pinned = this.evidenceMethodBar && this.evidenceMethodBar.docFileId
      if (pinned == null) return true // 旧状态/测试桩没带 docFileId 时不收
      // Number() 出 NaN（非数值 id 文档）按未钉处理：NaN === NaN 恒 false 会让小条永久隐藏
      const pinnedNum = Number(pinned)
      if (!Number.isFinite(pinnedNum)) return true
      return !!activeFile && Number(activeFile.id) === pinnedNum
    },
    isTabVisible(file) {
      // 标签常驻，与左栏面板解耦（dev-board#394），契约与理由见 tabVisibility.js
      return isTabVisibleInPane(file, this.leftPaneKey)
    },
    startRenameProject() {
      if (this.isClientView || !this.canRenameProject || this.renameProjectSaving) return
      this.projectSwitcherOpen = false
      this.renameProjectTargetId = this.projectId
      this.renameProjectName = this.project.name || ''
      this.renameProjectComposing = false
      this.renameProjectSkipConfirm = false
      this.renameProjectFocused = true
      this.isRenamingProject = true
    },
    handleProjectTitleActivation(event, action) {
      if (event.isComposing || event.keyCode === 229 || !['Enter', ' '].includes(event.key)) return
      // Activate on release: otherwise the newly focused uni-input receives Enter keyup and confirms immediately.
      event.preventDefault()
      event.stopPropagation()
      if (event.repeat || event.type !== 'keyup') return
      if (action === 'rename') this.startRenameProject()
      else if (action === 'switch') this.toggleProjectSwitcher()
    },
    updateRenameProjectDraft(event) {
      const value = event && event.detail && event.detail.value
      if (typeof value === 'string') this.renameProjectName = value
    },
    handleRenameProjectKeydown(event) {
      if (event.isComposing || event.keyCode === 229 || this.renameProjectComposing) {
        // uni's keyup confirm drops native IME flags, even after compositionend.
        this.renameProjectSkipConfirm = true
        return
      }
      this.renameProjectSkipConfirm = false
      if (event.key === 'Escape') {
        event.preventDefault()
        this.cancelRenameProject()
      } else if (event.key === 'Enter') {
        // The uni confirm event on keyup owns submission (and the latest input value).
        event.preventDefault()
      }
    },
    async confirmRenameProject(event) {
      if (this.renameProjectSkipConfirm) {
        this.renameProjectSkipConfirm = false
        return
      }
      if (!this.isRenamingProject || this.renameProjectSaving || this.renameProjectComposing
          || event?.isComposing || event?.keyCode === 229 || this.isClientView || !this.canRenameProject) return
      // uni v-model may lag the native field by 100ms; confirm/keydown owns the latest value.
      const submitted = event?.detail?.value ?? event?.target?.value
      const newName = (typeof submitted === 'string' ? submitted : this.renameProjectName || '').trim()
      this.renameProjectName = newName
      if (!newName) {
        uni.showToast({ title: this.$t('workbench.projectNameEmpty'), icon: 'none' })
        return
      }
      const projectId = this.renameProjectTargetId
      if (String(projectId) !== String(this.projectId)) return this.cancelRenameProject()
      if (newName === this.project.name) return this.cancelRenameProject()
      this.renameProjectSaving = true
      this.renameProjectFocused = false
      try {
        await renameProject(projectId, newName)
        if (String(this.projectId) !== String(projectId)) return
        this.project.name = newName
        this.isRenamingProject = false
        uni.showToast({ title: this.$t('workbench.renameSuccess'), icon: 'success' })
      } catch (e) {
        if (String(this.projectId) !== String(projectId)) return
        // Keep the failed draft editable; Enter can retry without opening another dialog.
        uni.showToast({ title: this.$t('workbench.renameFailed'), icon: 'none' })
      } finally {
        this.renameProjectSaving = false
        if (String(this.projectId) !== String(projectId)) this.cancelRenameProject()
        else if (this.isRenamingProject) {
          // uni watches focus changes; wait until the failed field is enabled before refocusing.
          await this.$nextTick()
          if (this.isRenamingProject && String(this.projectId) === String(projectId)) this.renameProjectFocused = true
        }
      }
    },
    cancelRenameProject() {
      // confirm may trigger blur while the request is pending. Do not destroy a retryable draft.
      if (this.renameProjectSaving) return
      this.isRenamingProject = false
      this.renameProjectName = ''
      this.renameProjectTargetId = null
      this.renameProjectComposing = false
      this.renameProjectSkipConfirm = false
      this.renameProjectFocused = false
    },
    toggleFileMoreMenu() {
      this.showFileMoreMenu = !this.showFileMoreMenu
    },
    async handleLogout() {
      // 落盘必须排在 clearSession 之前：会话一清，保存请求就是未授权，
      // 用户「退出登录」等于顺手丢掉最后几秒的修改。
      try {
        const result = await flushDirtyEditors(
          this._libreRefs || (this._libreRefs = {}), [this._plainTextRefs, this._drawioRefs], { final: true })
        if (result.failed > 0) {
          uni.showToast({ title: this.$t(result.copyOnly ? 'editor.copyOnlyLeave' : 'editor.saveBeforeLeaving'), icon: 'none', duration: 4000 })
          return false
        }
      } catch (e) {
        console.warn('[project-overview] flush before logout failed', e)
        uni.showToast({ title: this.$t('editor.saveBeforeLeaving'), icon: 'none', duration: 4000 })
        return false
      }
      if (!await this.confirmVersionBeforeLeaving()) return false
      try {
         clearSession()
      } catch (e) {}
      uni.reLaunch({ url: '/pages/login/login' })
    },
    onFileTreeQuickAction(actionKey, event) {
      const tree = this.$refs.fileTree
      if (!tree) return
      if (actionKey === 'newFolder' && typeof tree.handleCreateFolder === 'function') {
        tree.handleCreateFolder()
        return
      }
      if (actionKey === 'newFile' && typeof tree.openCreateMenu === 'function') {
        tree.openCreateMenu(event)
        return
      }
      if (actionKey === 'recycleBin') {
        if (this.fileBatchMode) {
           if (typeof tree.openBatchAction === 'function') {
             tree.openBatchAction('delete')
           }
        } else {
           if (typeof tree.openRecycleBin === 'function') {
             tree.openRecycleBin()
           }
        }
        return
      }

      if (actionKey === 'copy') {
         if (typeof tree.openBatchAction === 'function') {
             tree.openBatchAction('copy')
         }
         return
      }

      if (actionKey === 'sort' && typeof tree.toggleSortOrder === 'function') {
        tree.toggleSortOrder()
        return
      }
    },
    wrapWpsInternalLink(innerUrl) {
      const inner = String(innerUrl || '').trim()
      if (!inner) return ''
      const base = this.WPS_INTERNAL_HTTP_LINK_BASE || ''
      if (!base) return inner
      // 写入到文档里的超链接必须是 http/https，才能稳定触发 onHyperLinkOpen（对照官方 demo）
      return `${base}?u=${encodeURIComponent(inner)}`
    },
    // === 文件拖拽到文档选区建立关联（超链接）===
    // #79 债已还：原 WPS 实例能力（选区轮询 + setHyperlinkAtRange）现由 LibreOffice
    // 执行器原语实现（get/set_selection_hyperlink，见 evidenceLinkActions.js）。
    onFileLinkDragStart(file) {
      if (!file || !file.id) return
      this.fileLinkDrag.active = true
      this.fileLinkDrag.file = file
      this.fileLinkDrag.hoverSide = null
      console.log('onFileLinkDragStart:', file)
    },


    onFileLinkDragEnd() {
      console.log('onFileLinkDragEnd')
      this.fileLinkDrag.active = false
      this.fileLinkDrag.file = null
      this.fileLinkDrag.hoverSide = null
    },

    // 拖到编辑器建链 / 链接点击解包 / 多 target 弹窗 / method 小条 → ./evidenceLinkActions.js

    // === Staging Area Methods ===
    // 文件暂存区方法组已外置 → ./stagingArea.js（Phase 2）

    // 审阅面板「证据」页 / 改字提示条的「查看底稿」：payload = {fileId, locator, linkKey, targetId}，
    // 形状与 TargetView 兼容，直接交给 evidenceLinkActions.js 的 openFileLinkTarget(target) 打开并定位。
    onOpenEvidenceTarget(payload) {
      if (!payload || !payload.fileId) return
      this.openFileLinkTarget(payload, this.focusedPane || 'left')
    },
    // OCR 采集与浮层生命周期方法组已外置（Phase 3c） → ./ocrCapture.js
    getActiveWebTab() {
      // 优先取当前聚焦窗格的激活 tab
      const focused = this.focusedPane === 'right' ? this.activeFileRight : this.activeFileLeft
      if (focused && focused.tabType === 'web') return focused
      // 再取另一个窗格的激活 tab
      const other = this.focusedPane === 'right' ? this.activeFileLeft : this.activeFileRight
      if (other && other.tabType === 'web') return other
      // 兜底：找任意一个 web tab（优先右侧）
      const anyRight = Array.isArray(this.rightFiles) ? this.rightFiles.find(t => t && t.tabType === 'web') : null
      if (anyRight) return anyRight
      const anyLeft = Array.isArray(this.leftFiles) ? this.leftFiles.find(t => t && t.tabType === 'web') : null
      return anyLeft || null
    },
    /** D30：「＋」打开小菜单（新建 Word / Excel / PowerPoint / 浏览器标签）；不再复制当前文档。 */
    onTabsPlusClick(pane, event) {
      this.tabsPlusPane = pane === 'right' && this.splitMode ? 'right' : 'left'
      // uni 的 tap 事件不一定带可用的 currentTarget：按窗格直接找这个「＋」
      const el = this.$el?.querySelector?.(`.tabs-pane-${this.tabsPlusPane} .tabs-plus`)
        || event?.target?.closest?.('.tabs-plus') || null
      const anchor = el?.getBoundingClientRect ? el.getBoundingClientRect() : null
      this.$refs.tabsPlusMenu?.open({ anchor, trigger: el })
    },

    async onTabsPlusSelect(kind) {
      const pane = this.tabsPlusPane || 'left'
      if (kind === 'web') {
        this.openBrowserTab(undefined, pane)
        return
      }
      if (!['docx', 'xlsx', 'pptx'].includes(kind)) return
      try {
        if (!this.hasProject) await this.ensureScratchWorkspaceLoaded()
        const name = this.nextBlankOfficeName(kind)
        const res = await createFile(this.projectId, null, name, kind, null, null)
        const createdFile = res?.data || res
        if (this.$refs.fileTree?.loadFiles) await this.$refs.fileTree.loadFiles()
        if (!createdFile || !createdFile.id) throw new Error(this.$t('fileTree.createFileFailedRetry'))
        this.focusedPane = pane
        this.openFile(createdFile)
      } catch (e) {
        console.error('新建文件失败', e)
        uni.showToast({ title: errorText(e, this.$t('fileTree.createFileFailedRetry')), icon: 'none' })
      }
    },

    /** 项目根目录下不重名的空白 Office 文件名，规则同资源管理器（重名加「 (2)」）。 */
    nextBlankOfficeName(kind) {
      const ext = '.' + kind
      const base = this.$t(kind === 'xlsx' ? 'fileTree.defaultSpreadsheetName' : kind === 'pptx' ? 'fileTree.defaultPresentationName' : 'fileTree.defaultDocumentName')
      const tree = this.$refs.fileTree
      const all = [...((tree && tree.allFiles) || []), ...((tree && tree.files) || [])]
      const used = new Set(all.filter((f) => f && (f.parentId == null)).map((f) => String(f.name || '').toLocaleLowerCase()))
      // 左栏收起时资源管理器没挂载，根目录的名字从概览那份清单里取
      for (const known of this.overviewRootNames?.() || []) used.add(known.toLocaleLowerCase())
      let name = base + ext
      let n = 2
      while (used.has(name.toLocaleLowerCase())) name = `${base} (${n++})${ext}`
      return name
    },
    focusFavoritePlugin(id) {
      this.openPanelInItsDock('favorites')
      uni.$emit('awd:favorites-changed')
      this.$nextTick(() => uni.$emit('awd:plugin-sidebar-command', { pluginId: 'favorites', command: 'favorites-focus', id: Number(id) || null }))
    },
    switchToolTab(key) {
      this.activeToolKey = migrateLeftPaneKey(key)
      this.rememberToolTab(this.activeToolKey)
      // 如果用户切到剪贴板，且之前有 pending，则立刻刷新
      this.$nextTick(() => {
        if (this.activeToolKey === 'plugin-clipboard') {
          this.triggerClipboardRefresh()
        }
      })
    },
    isActiveOverviewInstance() {
      // 多实例守卫：navigateTo 进入本页不销毁旧实例，页面栈里每个实例都持有一份
      // 全局监听。全局事件只让“最近展示的实例”处理（onShow/mounted 时登记，
      // beforeUnmount 注销）。指针缺失时放行，避免误杀单实例场景。
      if (typeof window === 'undefined') return true
      return !window.__checkbaActiveOverviewVm || window.__checkbaActiveOverviewVm === this
    },
    setupResponsiveListener() {
      if (typeof window === 'undefined') return
      if (this._windowResizeHandler) return
      // Q28：rail 放得下几个插件图标（窗口高度变了重量）
      if (typeof ResizeObserver !== 'undefined') {
        this._railFitObserver = new ResizeObserver(() => this.measureRailFit())
        this.$nextTick(() => { const el = this.$el && this.$el.querySelector && this.$el.querySelector('.rail-tools'); if (el) this._railFitObserver.observe(el) })
      }
      this._windowResizeHandler = () => this.handleResponsiveResize()
      window.addEventListener('resize', this._windowResizeHandler, { passive: true })
      this.$nextTick(() => { this.handleResponsiveResize(); this.setupHeaderFold() })
    },
    teardownResponsiveListener() {
      if (typeof window === 'undefined') return
      this.teardownHeaderFold()
      if (this._railFitObserver) { this._railFitObserver.disconnect(); this._railFitObserver = null }
      if (this._windowResizeHandler) {
        window.removeEventListener('resize', this._windowResizeHandler)
        this._windowResizeHandler = null
      }
    },
    // 一格的高度量第一个图标（含 margin-bottom）；放得下 n 格就显示 n 个，不够时最后一格让给「更多」
    measureRailFit() {
      const el = this.$el && this.$el.querySelector && this.$el.querySelector('.rail-tools')
      const first = el && el.querySelector('.rail-btn')
      if (!el || !first || !el.clientHeight) return
      const style = window.getComputedStyle(first)
      const pitch = first.offsetHeight + (parseFloat(style.marginBottom) || 0)
      if (!pitch) return
      const fit = Math.floor((el.clientHeight + (parseFloat(style.marginBottom) || 0)) / pitch)
      const total = (this.LEFT_SIDEBAR_PLUGINS || []).length
      this.railFitCount = fit >= total ? Infinity : Math.max(1, fit)
    },
    // C43 follow-up 2: give-way steps for the header, each measured in turn (inline styles: Vue never patches them):
    // 1. the collab chip at its CSS floor (readable sync state), 上市公司 / 创建时间 shrink into the rest;
    // 2. if the lead's 「负责人：」 label still drops, those two (and the dividers) go;
    // 3. if it still drops, the chip gives up its floor, only as far as needed (the meta doesn't shrink);
    // 4. only if the row then overflows does the meta shrink again: the label wraps away, then the name ellipsises.
    // Every call starts from step 1, so widening the window brings things back.
    fitHeaderChip() {
      const info = this.$el && this.$el.querySelector && this.$el.querySelector('.project-info')
      if (!info) return
      const row = info.querySelector('.project-title-row')
      const chip = info.querySelector('.collab-chip')
      const meta = info.querySelector('.project-meta')
      const lead = meta && meta.querySelector('.meta-lead')
      const label = lead && lead.querySelector('.meta-lead-label')
      const others = meta ? Array.from(meta.querySelectorAll('.meta-item:not(.meta-lead), .meta-divider')) : []
      if (chip) chip.style.minWidth = ''
      if (row) row.style.minWidth = ''
      if (meta) meta.style.flexShrink = ''
      others.forEach((e) => { e.style.display = '' })
      // Chromium counts the chip's content-box floor without its padding/border in the row's minimum, so the row
      // shrank 22 px under the chip and the chip covered 「负」 of 「负责人」: pin the row's floor explicitly
      if (row && chip) {
        const cs = getComputedStyle(chip)
        const px = (v) => parseFloat(v) || 0
        const chipFloor = px(cs.minWidth) + px(cs.paddingLeft) + px(cs.paddingRight) + px(cs.borderLeftWidth) + px(cs.borderRightWidth)
        const kids = Array.from(row.children).filter((k) => k.getClientRects().length && getComputedStyle(k).position !== 'absolute')
        const sum = kids.reduce((w, k) => w + (k === chip ? chipFloor : k.getBoundingClientRect().width), 0)
        row.style.minWidth = Math.ceil(sum + px(getComputedStyle(row).columnGap) * Math.max(0, kids.length - 1)) + 'px'
      }
      if (!label || !lead.offsetParent) return // no lead shown, or compact mode (meta hidden)
      const dropped = () => {
        const box = lead.getBoundingClientRect()
        const at = label.getBoundingClientRect()
        return at.width === 0 || at.top >= box.bottom - 1
      }
      if (!dropped()) return
      others.forEach((e) => { e.style.display = 'none' })
      if (!dropped() || !chip) return
      if (chip.offsetWidth <= 22) return // already a dot (headerFold.js): nothing left to give, it would only slide over the lead
      chip.style.minWidth = '0px'
      if (row) row.style.minWidth = ''
      meta.style.flexShrink = '0'
      if (info.scrollWidth > info.clientWidth + 1) meta.style.flexShrink = ''
    },
    handleResponsiveResize() {
      if (typeof window === 'undefined') return
      this.$nextTick(() => this.fitHeaderChip())
      const viewportWidth = window.innerWidth || 1920
      const compact = viewportWidth <= 1360
      this.isCompactLayout = compact
      if (this.resizing?.active) return
      // 窄窗口：文档列保住 480，左栏、AI 面板按序让位（Q28，见 narrowLayout.js）
      const geometry = this.narrowLayoutGeometry()
      if (!geometry) return
      this.applyNarrowLayout(geometry)
    },
    // 左栏面板切换方法组已外置 → ./panelSwitching.js（Phase 1）
    // OCR 采集与浮层生命周期方法组已外置（Phase 3c） → ./ocrCapture.js
    // 剪贴板捕获桥方法组已外置 → ./clipboardBridge.js（Phase 3a）
    // OCR 采集与浮层生命周期方法组已外置（Phase 3c） → ./ocrCapture.js
    isBrowserTab(tab) {
      return !!tab && tab.tabType === 'web'
    },
    // 销毁某个浏览器标签对应的 BrowserView。BrowserPane 卸载只 detach（保活），
    // 所以「标签关闭」必须显式销毁，否则主进程里的 view 一直留着。
    destroyBrowserView(tabId) {
      try {
        const api = host.browser
        if (api && api.destroy && tabId) {
          Promise.resolve(api.destroy({ id: String(tabId) })).catch(() => {})
        }
      } catch (e) {
        // ignore
      }
    },
    destroyAllBrowserViews() {
      const all = [...(this.leftFiles || []), ...(this.rightFiles || [])]
      for (const t of all) {
        if (this.isBrowserTab(t)) this.destroyBrowserView(t.id)
      }
    },
    // 网页标签保活之后，后台那些标签的 BrowserPane 也活着（站点自己 302、SPA 换路由
    // 都会报上来），所以这两个回调必须认 tabId——按"当前激活的那个标签"收，会把
    // 后台标签的地址写到用户正看着的标签上。
    findBrowserTab(pane, tabId) {
      const list = pane === 'left' ? this.leftFiles : this.rightFiles
      const tab = (list || []).find(f => String(f.id) === String(tabId))
      return (tab && this.isBrowserTab(tab)) ? tab : null
    },
    isActiveBrowserTab(pane, tabId) {
      const activeId = pane === 'left' ? this.activeFileIdLeft : this.activeFileIdRight
      return String(activeId) === String(tabId)
    },
    onBrowserUrlChange(pane, tabId, url) {
      const tab = this.findBrowserTab(pane, tabId)
      if (!tab) return
      tab.url = url
      // D25：空白新标签页叫「新标签页」，不显示 about:blank，也不记成一次浏览
      if (!url || String(url).startsWith('about:')) {
        tab.name = this.$t('panels.bpNewTabTitle')
        this.$forceUpdate()
        return
      }
      // 标签名称：尽量短（host）
      try {
        const u = new URL(url)
        tab.name = u.host || url
      } catch (e) {
        tab.name = url
      }
      this.$forceUpdate()

      // 工作记录只跟"用户正在看的那一页"：后台标签自己跳走不该被记成浏览行为
      if (!this.isActiveBrowserTab(pane, tabId)) return
      // Track URL Session (flush previous, start new)
      const meta = this.project && this.project.name ? `Project: ${this.project.name}` : ''
      activityTracker.trackActivePage('OPEN_URL', 0, url, this.project && this.project.id, meta)
    },
    onBrowserTitleChange(pane, tabId, title) {
      const active = this.findBrowserTab(pane, tabId)
      if (!active) return
      const t = String(title || '').trim()
      if (!t) return
      // D25：空白页的标题就是 about:blank，标签继续叫「新标签页」
      if (t.startsWith('about:') || !active.url || String(active.url).startsWith('about:')) return

      // Update session meta with title?
      // trackActivePage will flush and restart. This might be noisy if title changes often.
      // But user requested "record url and web title".
      // If we don't restart, we can't update the log meta.
      // Let's check if title is significantly different or just loaded.

      const url = active.url || ''
      const meta = (this.project && this.project.name ? `Project: ${this.project.name}. ` : '') + `Title: ${t}`
      // 同 onBrowserUrlChange：后台标签换标题不算浏览行为
      if (url && this.isActiveBrowserTab(pane, tabId)) {
          // Restart session to capture title in the new segment
          activityTracker.trackActivePage('OPEN_URL', 0, url, this.project && this.project.id, meta)
      }

      // 避免过长：保留前 18 字符
      active.name = t.length > 18 ? (t.slice(0, 18) + '…') : t
      this.$forceUpdate()
    },
    // 浏览器工具栏「收藏本页」入库成功后的可见反馈：打开收藏面板并高亮新卡片。
    // 不能只靠 toast——桌面端 toast 在 DOM 层、被原生 BrowserView 整个盖住
    // （同 onWebMark 的教训）。落库由 BrowserPane 自己做（它要维护星形实心态），
    // 这里只负责面板侧反馈。
    onBrowserFavoriteAdded(payload) {
      const favId = payload && payload.id ? Number(payload.id) : null
      this.focusFavoritePlugin(favId)
    },
    // 激活的网页标签变化：记进保活 LRU（超上限的尾巴直接出池 = 组件卸载 = iframe 收掉，
    // 不像编辑器那样需要先落盘，网页没有我们负责保存的状态）。顺带清掉已关标签的残留记账。
    touchWebKeepAlive(pane, file) {
      if (!this.webKeepAliveEnabled || !file || !this.isBrowserTab(file)) return
      const key = pane + ':' + file.id
      const stillOpen = (k) => {
        const sep = k.indexOf(':')
        const list = k.slice(0, sep) === 'right' ? this.rightFiles : this.leftFiles
        const id = k.slice(sep + 1)
        return (list || []).some(f => this.isBrowserTab(f) && String(f.id) === id)
      }
      this.webKeepAliveKeys = [key]
        .concat(this.webKeepAliveKeys.filter(k => k !== key && stillOpen(k)))
        .slice(0, WEB_KEEPALIVE_MAX)
    },
    // D25：默认打开空白新标签页（本应用的起始页），不再替用户打开百度
    openBrowserTab(url = '', pane = null) {
      // 默认在当前聚焦窗格打开；未分屏则左侧
      const targetPane = pane ? (pane === 'right' && this.splitMode ? 'right' : 'left') : (this.splitMode ? this.focusedPane : 'left')
      const list = targetPane === 'left' ? this.leftFiles : this.rightFiles
      const idProp = targetPane === 'left' ? 'activeFileIdLeft' : 'activeFileIdRight'

      const id = `web_${Date.now()}_${Math.random().toString(36).slice(2, 8)}`
      let name = url ? this.$t('workbench.browser') : this.$t('panels.bpNewTabTitle')
      try {
        const u = new URL(url)
        name = u.host || this.$t('workbench.browser')
      } catch (e) {
        // ignore
      }
      list.push({
        id,
        tabType: 'web',
        name,
        url
      })
      this[idProp] = id
      this.focusedPane = targetPane
      this.$nextTick(() => this.triggerWorkbenchResize())
    },

    // ===== OCR 摘录：屏幕共享抓帧 -> 框选 -> 后端 OCR（阿里云） =====
    // OCR 采集与浮层生命周期方法组已外置（Phase 3c） → ./ocrCapture.js

    // OCR 帧处理与动作方法组已外置（Phase 3b） → ./ocrActions.js
    // 录制开关是全局持久化的（activityTracker 自己存），这里只管本页恢复 / 挂起计时
    startActivityTracking() {
        if (!this.hasNamedProject || this.isClientView) return
        activityTracker.start()
        this.isRecording = activityTracker.getRecordingState()
        if (this.isRecording) this.trackCurrentTab()
        // 默认开启后第一次进项目：一句话告知，附一个就地关闭的勾选项（dev-board#1890；文案按 owner 定缩短，dev-board#2460）。
        // 用勾选项而不是「取消」按钮当开关：Esc / 点遮罩都算取消，不能因此把记录关掉。
        if (this.isRecording && activityTracker.takeDefaultOnNotice()) {
            showDialog({
                title: this.$t('workbench.recordingDefaultOnTitle'),
                content: this.isDesktopApp ? this.$t('workbench.recordingDefaultOnBody') : this.$t('workbenchOps.recordingDefaultOnBodyWeb'),
                showCancel: false,
                optionLabel: this.$t('workbench.recordingDefaultOnTurnOff'),
                optionChecked: false
            }).then((r) => {
                if (r && r.confirm && r.option === true && this.isRecording) this.toggleRecording()
            })
        }
    },

    stopActivityTracking() {
        activityTracker.stop()
        this.isRecording = false
    },

    trackCurrentTab() {
        const pane = this.focusedPane
        const file = pane === 'left' ? this.activeFileLeft : this.activeFileRight
        if (!file) return
        const meta = this.project && this.project.name ? `Project: ${this.project.name}` : ''
        if (this.isBrowserTab(file)) {
            const url = file.url || ''
            const title = file.name || ''
            const fullMeta = meta + (title ? `. Title: ${title}` : '')
            activityTracker.trackActivePage('OPEN_URL', 0, url, this.project && this.project.id, fullMeta)
        } else if (file.workspaceProjectId) {
            activityTracker.flushActiveSession() // 助理的文件不是这个案件的工作
        } else {
            activityTracker.trackActivePage('OPEN_FILE', file.id, file.name, this.project && this.project.id, meta)
        }
    },

    toggleRecording() {
        if (!this.hasNamedProject || this.isClientView) return
        const newState = activityTracker.toggleRecording()
        this.isRecording = newState

        // Custom Toast
        this.recordingToastMessage = newState ? this.$t('workbench.recordingStarted') : this.$t('workbench.recordingStopped')
        this.showRecordingToast = true
        if (this.recordingToastTimer) clearTimeout(this.recordingToastTimer)
        this.recordingToastTimer = setTimeout(() => {
            this.showRecordingToast = false
        }, 2000)

        if (newState) {
             // If we have an active file/tab, start tracking it immediately
             activityTracker.start()
             this.trackCurrentTab()
        }
    },

    // OCR 采集与浮层生命周期方法组已外置（Phase 3c） → ./ocrCapture.js

    // OCR 帧处理与动作方法组已外置（Phase 3b） → ./ocrActions.js
    async insertClipboardAndCopy(text, options = {}) {
      const t = (text || '').trim()
      if (!t) return
      // 记录到剪贴板历史（best-effort）
      if (options.saveToHistory) {
        try {
          const res = await saveClipboardText(t)
          // 与采集桥同一个出口：本实例面板加卡片 + 广播 awd:clipboard-saved（插件面板 / 别的坞位靠它刷新）
          this.onClipboardSaved((res && res.data) ? res.data : res)
        } catch (e) {
          // ignore
        }
      }
      // #ifdef H5
      try {
        if (navigator.clipboard && navigator.clipboard.writeText) {
          await navigator.clipboard.writeText(t)
        } else {
          uni.setClipboardData({ data: t })
        }
      } catch (e) {
        uni.setClipboardData({ data: t })
      }
      // #endif
      // #ifndef H5
      uni.setClipboardData({ data: t })
      // #endif
    },

    // copyOcrText / insertOcrToWps 已被快捷命令条替代

    async insertPlainTextToWps(payload) {
      // 兼容旧的 pure string 调用
      let text = ''
      let type = 'TEXT'
      let content = ''

      if (typeof payload === 'string') {
        text = payload
        content = payload
      } else if (payload && typeof payload === 'object') {
        type = payload.type || 'TEXT'
        content = payload.content || ''
        text = (type === 'TEXT') ? content : ''
      }

      if (type === 'TEXT') {
         const t = (text || '').trim()
         if (!t) return
         const editor = this.frontLibreExecutor ? this.frontLibreExecutor() : this.libreOfficeExecutor
         if (!editor) {
           uni.showToast({ title: this.$t('workbench.openDocFirst'), icon: 'none' })
           return
         }
         try {
           const fileId = this.resolveLibreExecutorFileId(editor)
           const result = await editor.executeCommand('insert_at_cursor', { text: t })
           if (!result || result.success === false) return this.notifyDocEditFailed('insert_at_cursor', result, 'user', fileId)
           uni.showToast({ title: this.$t('workbench.insertedToDoc'), icon: 'success' })
           // 焦点还给编辑器，Cmd+Z 才能撤掉这次插入（BUG-61）；存盘仍走正常自动保存节奏
           this.focusLibreEditorFor(editor)
         } catch (e) {
           console.error(e)
           uni.showToast({ title: this.$t('workbench.insertFailed'), icon: 'none' })
         }
      } else if (type === 'IMAGE') {
         // #79 债已还：经执行器 insert_image 在光标处插入（data URL → UNO 图形对象）
         if (!content) return
         const editor = this.frontLibreExecutor ? this.frontLibreExecutor() : this.libreOfficeExecutor
         if (!editor) {
           uni.showToast({ title: this.$t('workbench.openDocFirst'), icon: 'none' })
           return
         }
         try {
           // 剪贴板/收藏夹面板给的是图片 HTTP URL（/api/...?token=...），
           // insert_image 只认 data URL/base64，先拉字节转 data URL
           let dataUrl = content
           if (!/^data:/i.test(dataUrl)) {
             const resp = await fetch(dataUrl)
             if (!resp.ok) throw new Error(this.$t('workbench.imageDownloadFailed'))
             const blob = await resp.blob()
             dataUrl = await new Promise((resolve, reject) => {
               const reader = new FileReader()
               reader.onload = () => resolve(reader.result)
               reader.onerror = () => reject(new Error(this.$t('workbench.imageReadFailed')))
               reader.readAsDataURL(blob)
             })
           }
           const fileId = this.resolveLibreExecutorFileId(editor)
           const r = await editor.executeCommand('insert_image', { dataUrl })
           // The worker's reply goes to the editor's own notice (V01): its raw message may be Chinese in any UI language.
           if (!r || !r.success) return this.notifyDocEditFailed('insert_image', r, 'user', fileId)
           uni.showToast({ title: this.$t('workbench.imageInserted'), icon: 'success' })
           this.focusLibreEditorFor(editor)
         } catch (e) {
           console.error(e)
           uni.showToast({ title: errorText(e, this.$t('workbench.insertImageFailed')), icon: 'none' })
         }
      }
    },

    // OCR 帧处理与动作方法组已外置（Phase 3b） → ./ocrActions.js
    startWebLinkDrag(payload) {
      const p = payload || {}
      this.webLinkDrag = {
        active: true,
        x: p.x ?? (this.ocrLastPointer?.x || 0),
        y: p.y ?? (this.ocrLastPointer?.y || 0),
        favoriteId: p.favoriteId || null,
        imageDataUrl: p.imageDataUrl || '',
        sourceUrl: p.sourceUrl || '',
        title: p.title || ''
      }
      // 鼠标移动跟随
      this._webLinkMoveHandler = (ev) => {
        const p2 = this.getOcrPoint(ev)
        this.webLinkDrag.x = p2.x + 10
        this.webLinkDrag.y = p2.y + 10
      }
      this._webLinkUpHandler = (ev) => {
        const p2 = this.getOcrPoint(ev)
        this.handleWebLinkDrop(p2.x, p2.y)
      }
      this._webLinkKeydownHandler = (ev) => {
        if (ev && ev.key === 'Escape') {
          ev.preventDefault()
          this.stopWebLinkDrag()
        }
      }
      // #ifdef H5
      document.addEventListener('mousemove', this._webLinkMoveHandler, true)
      document.addEventListener('mouseup', this._webLinkUpHandler, true)
      window.addEventListener('keydown', this._webLinkKeydownHandler, true)
      // #endif
    },

    stopWebLinkDrag() {
      if (this._webLinkMoveHandler) document.removeEventListener('mousemove', this._webLinkMoveHandler, true)
      if (this._webLinkUpHandler) document.removeEventListener('mouseup', this._webLinkUpHandler, true)
      if (this._webLinkKeydownHandler) window.removeEventListener('keydown', this._webLinkKeydownHandler, true)
      this._webLinkMoveHandler = null
      this._webLinkUpHandler = null
      this._webLinkKeydownHandler = null
      this.webLinkDrag.active = false
    },

    async handleWebLinkDrop(x, y) {
      // #79 债已还：落点命中内置 LibreOffice 编辑器时，经执行器
      // insert_link_with_bookmark 在光标处插入网核标记（书签+内部超链接）。
      const hitEditor = () => {
        if (typeof document === 'undefined') return false
        const els = document.querySelectorAll('.libre-editor-wrapper')
        for (const el of els) {
          const r = el.getBoundingClientRect()
          if (x >= r.left && x <= r.right && y >= r.top && y <= r.bottom) return true
        }
        return false
      }
      try {
        if (!hitEditor()) {
          uni.showToast({ title: this.$t('workbench.dragToDocArea'), icon: 'none' })
          return
        }
        // 网页摘录存在打开着的案件里，别的案件的文件里打不开它
        if (!this.libreOfficeActive || !this.libreOfficeExecutor || (this.frontLibreExecutor && this.frontLibreExecutor() !== this.libreOfficeExecutor)) {
          uni.showToast({ title: this.$t('workbench.openDocFirst'), icon: 'none' })
          return
        }
        const favId = this.webLinkDrag.favoriteId
        const host = this.webLinkDrag.sourceUrl ? (() => { try { return new URL(this.webLinkDrag.sourceUrl).host } catch (e) { return this.$t('workbench.webMark') } })() : this.$t('workbench.webMark')
        const ts = new Date().toLocaleString()
        const text = this.$t('workbench.webMarkEvidence', { host, time: ts })
        const bookmarkName = `WEB_EVID_${favId || Date.now()}`
        const internalUrl = this.wrapWpsInternalLink(`checkba://webfav?id=${encodeURIComponent(String(favId || ''))}&projectId=${encodeURIComponent(String(this.projectId || ''))}`)
        const fileId = this.resolveLibreExecutorFileId(this.libreOfficeExecutor)
        const r = await this.libreOfficeExecutor.executeCommand('insert_link_with_bookmark', { text, bookmarkName, url: internalUrl })
        if (!r || !r.success) return this.notifyDocEditFailed('insert_link_with_bookmark', r, 'user', fileId)
        uni.showToast({ title: this.$t('workbench.webMarkInserted'), icon: 'success' })
      } catch (e) {
        console.error('插入网核标记失败:', e)
        uni.showToast({ title: errorText(e, this.$t('workbench.insertFailed')), icon: 'none' })
      } finally {
        this.stopWebLinkDrag()
      }
    },
    onFileTreeCheckedChange(ids) {
      this.checkedFileIds = Array.isArray(ids) ? ids : []
    },
    toggleFileBatchMode() {
      this.fileBatchMode = !this.fileBatchMode
      if (!this.fileBatchMode) {
        this.checkedFileIds = []
        this.showBatchMenu = false
        if (this.$refs.fileTree && typeof this.$refs.fileTree.clearChecked === 'function') {
          this.$refs.fileTree.clearChecked()
        }
      }
    },
    selectAllFiles() {
       if (this.$refs.fileTree && typeof this.$refs.fileTree.selectAll === 'function') {
         this.$refs.fileTree.selectAll()
       }
    },
    toggleBatchMenu() {
      if (!this.fileBatchMode) return
      if (this.checkedFileCount <= 0) return
      this.showBatchMenu = !this.showBatchMenu
    },
    closeBatchMenu() {
      this.showBatchMenu = false
    },
    onBatchMenuSelect(actionKey) {
      if (this.checkedFileCount <= 0) return
      this.showBatchMenu = false
      if (this.$refs.fileTree && typeof this.$refs.fileTree.openBatchAction === 'function') {
        this.$refs.fileTree.openBatchAction(actionKey)
      }
    },
    // --- 导航与初始化 ---
    async loadProjectInfo() {
      const projectId = this.projectId
      const request = this._permissionProjectRequest = (this._permissionProjectRequest || 0) + 1
      this.projectInfoLoaded = false
      this.localProjectMembersLoaded = false
      this._permissionMembersRequest = (this._permissionMembersRequest || 0) + 1
      try {
        const data = await getProject(projectId)
        if (this._collabDisposed || projectId !== this.projectId || request !== this._permissionProjectRequest) return
        if (!data || String(data.id) !== String(projectId)) return
        // 助理的隐藏工作区不是案件（dev-board#2588）：换成无项目态并打开那个助理
        if (data.projectType === 'ASSISTANT') { this.leaveHiddenWorkspace(this._deepLinkConversation); return }
        this.project = data
        this.projectInfoLoaded = true
        this.projectInfoFailed = false
        if (this.isLooseWorkspace) {
          this.projectSwitcherOpen = false
          this.projectMembers = []
          this.leftPaneKey = isPaneAllowedWithoutProject(this.leftPaneKey) ? this.leftPaneKey : NO_PROJECT_DEFAULT_PANE
          this.sidebarCollapsed = true
          this.stopActivityTracking()
          this.updateWindowTitle()
          return
        }
        recordProjectVisit(this.projectId)
        syncRecentToMenuFetching()
        this.startActivityTracking()
        this.checkAdoptConflict()
        loadProjectTasks(this.projectId).catch((e) => console.warn('[project-overview] 读取事项失败', e))
        const lifecycle = this._collabStateLifecycle || 0
        this.fetchCollabState().then(() => {
          if (this._collabDisposed || lifecycle !== (this._collabStateLifecycle || 0)) return
          // 先确认是否已关联案件库，否则首次加载会只留下本机成员。
          this.loadProjectMembers()
          if (!this.collabLinked) return
          if (typeof this.loadQueuedSubmit === 'function') this.loadQueuedSubmit()
          this.fetchCollabState({ online: true })
          this.startCollabPolling()
        })
        this.ensureStagingFolder().then(() => this.loadStagingFiles())
      } catch (e) {
        console.error('加载项目详情失败', e)
        if (projectId === this.projectId && request === this._permissionProjectRequest && !this.projectInfoLoaded) this.projectInfoFailed = true
      }
    },
    /**
     * 成员堆栈的名单。
     *
     * 本机 /members 与团队案件库那边的成员是**两张表**：案卷放进案件库之后，加同事走的
     * 是云端那张（CollabDialog 的「案件参与人」、加人弹窗的云端轨），本机表一个字不变。
     * 只读本机表的话，律师刚在库里加完人、回头看堆栈毫无变化，会第二次以为「没生效」。
     *
     * 合并纪律（实现与单测在 utils/mergeMembers.js，dev-board#625）：
     * · 去重键按可靠度试三把：accountId → username → 云端 `awd_` + 本机 username。
     *   只比 username 的老写法会让同一个官网账户（本机 luzhiwei / 案件库 awd_luzhiwei）
     *   显示成两个人；
     * · 合并后保留本机条目（它带得动本机 userId 与权限语义），role/joinedAt 以案件库为准；
     * · 云端独有条目的 id 加前缀，避免与本机 id 撞 :key；
     * · **云端条目的 userId 一律抹成 null**——它来自案件库服务器的用户表，和本机
     *   user.id 是两个 id 空间，撞上同一个数字会让 canRemoveMember
     *   把别人的角色当成「我的角色」；文档写权限另用本机独立快照；
     * · 云端读取失败静默回落到本机名单，不让工作台因此报错。
     */
    async loadProjectMembers() {
        if (!this.projectInfoLoaded || !this.hasNamedProject) return
        const projectId = this.projectId
        const request = this._permissionMembersRequest = (this._permissionMembersRequest || 0) + 1
        const current = () => !this._collabDisposed && projectId === this.projectId
          && request === this._permissionMembersRequest
        this.localProjectMembersLoaded = false
        this.armIdentityDeadline?.()
        // 上一次读失败的结论留到这次有结果再改：先清掉的话，客户的左栏会在重查期间闪出动态
        let local = []
        try {
            const res = await getProjectMembers(projectId)
            if (!current()) return
            if (!Array.isArray(res?.data) || (res.code != null && res.code !== 0)) throw Error('Invalid project members response')
            local = res.data
        } catch (e) {
            console.error('Failed to load project members', e)
            if (current()) {
              this.projectMembersFailed = true
              this.forgetOverviewAccess?.(e)
              this.onMembersConcluded?.()
            }
            return
        }
        this.localProjectMembers = local.map(member => ({ ...member }))
        this.localProjectMembersProjectId = projectId
        this.localProjectMembersLoaded = true
        this.projectMembersFailed = false
        this.onMembersConcluded?.()
        // 本机名单先落地；云端网络结果只更新展示，不改变本机权限快照。
        this.projectMembers = local
        this._membersMissingCloud = !(this.collabCloud && this.collabCloud.linked)
        if (this._membersMissingCloud) return
        try {
            const res = await getCloudMembers(projectId)
            if (!current()) return
            const cloudMembers = (res && res.data && res.data.members) || []
            this.projectMembers = mergeMembers(local, cloudMembers)
        } catch (e) {
            console.warn('[Collab] 读取案件库参与人失败，只显示本机名单', e)
        }
    },
    // 加人弹窗可能刚把案卷放进了案件库、也可能在库那边加了人：两边状态都要重取，
    // 只重取成员名单的话协作状态还停在「没放进去」，云端名单也就并不进来。
    async onInviteMemberSuccess() {
        await this.fetchCollabState()
        this.loadProjectMembers()
    },
    goBack() {
      uni.navigateBack()
    },
    /**
     * 设置：中栏开标签，不再整页跳转（2026-08-19）。
     * 整页跳转会把工作台（标签、编辑器、AI 会话）整个换掉，改个 API Key 的代价
     * 是回来重开一遍文件——照插件广场详情 tab 那套形制改成标签。
     * pages/admin 薄壳页仍在，直链与浏览器端走那条。
     */
    goToSystemSettings(opts) {
      this.openSettingsTab(opts)
    },
    /**
     * 中栏开「系统设置」标签（单例；任一窗格已开则激活）。
     * opts.nav / opts.service 等价于薄壳页的 ?nav=xxx&service=yyy 深链——
     * 网关错误提示的逃生门指着它，tab 形态下必须一样能一步定位到那一项。
     * 已开着的标签再带深链进来时就地改 props（key 不变，组件不重建）。
     */
    openSettingsTab(opts) {
      if (this.isChatMode) this.chatCanvasOpen = true
      const nav = (opts && opts.nav) || ''
      const service = (opts && opts.service) || ''
      const tabId = 'admin-settings'
      for (const pane of ['left', 'right']) {
        const list = pane === 'left' ? this.leftFiles : this.rightFiles
        const existing = list.find(f => f.id === tabId)
        if (existing) {
          if (nav && existing.adminNav === nav) {
            // 同值写回不触发 AdminPane 的 initialNav watcher：用户手动切到别的分区后再点
            // 「去团队设置」会停在原地（dev-board#582 走查实锤）。先清空、下一拍再写回。
            existing.adminNav = ''
            this.$nextTick(() => { existing.adminNav = nav })
          } else if (nav) {
            existing.adminNav = nav
          }
          if (service && existing.adminService === service) {
            // 同上：已停在「扫描件识别」后用户滚走了，再点一次也要滚回去（PR #2416 复核 #5）
            existing.adminService = ''
            this.$nextTick(() => { existing.adminService = service })
          } else if (service) {
            existing.adminService = service
          }
          this[pane === 'left' ? 'activeFileIdLeft' : 'activeFileIdRight'] = existing.id
          this.focusedPane = pane
          if (typeof uni !== 'undefined' && uni.$emit) uni.$emit('awd:settings-activated')
          this.$nextTick(() => this.triggerWorkbenchResize())
          return
        }
      }
      const targetPane = this.splitMode ? this.focusedPane : 'left'
      const list = targetPane === 'left' ? this.leftFiles : this.rightFiles
      list.push({
        id: tabId,
        tabType: 'admin-settings',
        name: this.$t('workbench.settingsTabName'),
        adminNav: nav,
        adminService: service,
      })
      this[targetPane === 'left' ? 'activeFileIdLeft' : 'activeFileIdRight'] = tabId
      this.focusedPane = targetPane
      this.$nextTick(() => this.triggerWorkbenchResize())
    },
    // 账户下拉的动作（dev-board#205；下拉在顶栏右上角的 AccountEntry 里（dev-board#1062），
    // 开合状态归组件自己，这里只接动作）。退出走 utils/signOut.js 唯一编排，确认弹窗与
    // 状态判定都在它里面。注意位置：不能插在 goToSystemSettings 与 openSettingsTab 之间——
    // check-navigation-contract 的方法提取按「call site 后第一个 {」配对，中间夹方法会截断它的窗口。
    onAvatarMenuAccount() {
      this.goToAccountPanel()
    },
    onAvatarMenuSchedule() {
      this.goCalendar()
    },
    onAvatarMenuSettings() {
      this.goToSystemSettings()
    },
    async onAvatarMenuSignOut() {
      await signOut()
    },
    // rail 底部账户入口的「登录」（dev-board#1047 / #1046）：就地弹登录层，不离开工作台。
    // 登录成功由 requireAccount 广播 awd:account-changed，本页（refreshAccountState）与入口组件都订着；
    // 这里成功后再补一次刷新，是防广播订阅还没挂上的早期点击。取消 = 什么都不变。
    async onAccountLogin() {
      const ok = await requireAccount({ reason: 'account' })
      if (ok) this.refreshAccountState()
    },
    /** 账户连接变化后重拉 rail 账户入口依赖的三样：授权状态（连接 / 宽限）、余额抬头、用户信息。 */
    refreshAccountState() {
      this.loadLicenseMode()
      this.loadWalletBalance()
      this.loadRealUserInfo()
    },
    /** 离开 / 可能离开工作台前的落盘（leaveWorkbench 的前半截）。落不下来就提示并返回 false。 */
    async flushBeforeLeaving(attempt = leaveAttempt()) {
      try {
        const result = await flushDirtyEditors(
          this._libreRefs || (this._libreRefs = {}), [this._plainTextRefs, this._drawioRefs], { final: true })
        if (result.failed > 0) {
          const refused = Object.values(this._libreRefs || {}).find(inst => inst?.dirty && inst.localSaveReason === 'DOCX_INVALID_XML')
          if (refused) {
            uni.showModal({ title: this.$t('editor.unsavedCloseTitle'),
              content: refused.localContentSaveText || (refused.invalidDocxLink ? this.$t('editor.invalidDocxLink', refused.invalidDocxLink) : this.$t('editor.invalidDocxSave')),
              showCancel: false, confirmText: this.$t('editor.keepEditing') })
          } else uni.showToast({ title: this.$t(result.copyOnly ? 'editor.copyOnlyLeave' : 'editor.saveBeforeLeaving'), icon: 'none', duration: 4000 })
          return false
        }
        return await confirmLeaveWithDrafts(this.projectId, attempt)
      } catch (e) {
        console.warn('[project-overview] flush before leaving failed', e)
        uni.showToast({ title: this.$t('editor.saveBeforeLeaving'), icon: 'none', duration: 4000 })
        return false
      }
    },
    // 当前目录删除前完成保存与版本确认，删除后不再重复可取消的离开检查。
    async deleteWorkspaceProject(id) {
      if (this.isClientView) return false
      const remove = () => deleteProjectAndTell(id, { deleteProject, dialog: showDialog, t: (k, p) => this.$t(k, p) })
      if (Number(id) === Number(this.projectId)) {
        return this.leaveWorkbench('/pages/project-overview/project-overview', {
          beforeNavigate: remove,
        })
      }
      return remove()
    },
    // ---------- 欢迎标签与旧项目入口兼容 ----------
    /** 旧项目入口统一打开欢迎标签中的完整目录。 */
    openProjectsPane() {
      this.projectSwitcherOpen = false
      this.welcomeCatalogRequest += 1
      if (this.isChatMode) this.switchViewMode('ide')
      this.openWelcomeTab()
    },
    // 欢迎标签 Start 的「新建项目文件夹 / 打开已有文件夹 / 打开文件」：与菜单「文件」同一条命令
    // （config/commands/file.js 的 file.newProject / file.openFolder / file.openFile），先把编辑器落盘——
    // 这几条命令都会 reLaunch 走，有项目态下从「帮助 → 欢迎」点进来时正开着文档。
    async onWelcomeNewProject() {
      await this.runWelcomeCommand('file.newProject')
    },
    async onWelcomeOpenFolder() {
      await this.runWelcomeCommand('file.openFolder')
    },
    // 「打开文件…」：直接打开所选文件，保留其原始位置。
    async onWelcomeOpenFile() {
      await this.runWelcomeCommand('file.openFile')
    },
    // 一次欢迎页命令是一次离开：落盘时的检查和随后 leaveWorkbench 的检查共用一个 attempt（dev-board#2954 N4/N5）。
    // 命令结束（导航了、取消了选择器、失败了）就丢掉，之后的离开、退出从头再问
    async runWelcomeCommand(commandId) {
      const attempt = leaveAttempt()
      this._leaveAttempt = attempt
      try {
        if (!(await this.flushBeforeLeaving(attempt))) return
        const { runCommandById } = await import('@/utils/appMenuBridge.js')
        await runCommandById(commandId)
      } finally {
        if (this._leaveAttempt === attempt) this._leaveAttempt = null
      }
    },
    setShowWelcomeOnStartup(on) {
      this.showWelcomeOnStartup = !!on
      saveShowWelcomeOnStartup(uniStorage, this.showWelcomeOnStartup)
    },
    // 左栏「项目」面板里改了当前项目的名字：顶栏与窗口标题跟上
    onProjectRenamedFromPane(payload) {
      if (!payload || Number(payload.id) !== Number(this.projectId)) return
      this.project = { ...this.project, name: payload.name }
    },
    /**
     * 首次启动的「可选组件」面板（设计 §4.1）。原挂在项目列表页 onLoad，启动落点换成工作台外壳后
     * 搬到这里、只在无项目态（= 启动那一次）触发；判据与写回原样照搬。
     */
    openSuggestedComponents() {
      this.optionalComponentsSuggested = false
      this.showOptionalComponents = true
    },
    async dismissSuggestedComponents() {
      this.optionalComponentsSuggested = false
      try {
        const stored = await host.prefs.get(PROMPTED_PACKS_PREF_KEY)
        const prev = stored && stored.value !== undefined ? stored.value : stored
        await host.prefs.set(PROMPTED_PACKS_PREF_KEY, mergePromptedPackIds(prev, this._optionalComponentItems || []))
        await host.prefs.set(PROMPTED_PREF_KEY, this.optionalComponentsAppVersion || '')
      } catch (e) {
        console.warn('[project-overview] 记录组件提示失败', e)
      }
    },
    async maybePromptOptionalComponents() {
      if (!isDesktopHost() || !host.prefs) return
      try {
        const [res, prompted, promptedPacks, status] = await Promise.all([
          optionalComponents(),
          host.prefs.get(PROMPTED_PREF_KEY),
          host.prefs.get(PROMPTED_PACKS_PREF_KEY),
          host.update ? host.update.status() : Promise.resolve(null),
        ])
        const unwrap = (v) => (v && v.value !== undefined ? v.value : v)
        let items = (res && res.components) || []
        if (!IS_DEFAULT_BRAND) items = await offeredComponents(items, { hasPacks: HAS_PACKS, packInfo })
        const promptedPackIds = unwrap(promptedPacks)
        this.optionalComponentsAppVersion = (status && status.appVersion) || ''
        const shouldShow = shouldPromptOptionalComponents({
          items,
          promptedVersion: unwrap(prompted),
          promptedPackIds,
          isDesktop: true,
        })
        // D6：首启不再自动弹窗盖住欢迎页（用户什么都还没做）。改为欢迎页上一行可关闭的提示，
        // 点「查看」才开同一个面板（面板关掉时照旧记「提示过」）；点 × 也记「提示过」。
        this._optionalComponentItems = items
        this.optionalComponentsSuggested = shouldShow
        this.optionalComponentsWithSlides = items.some((c) => c && c.packId === 'pptx-runtime')
        // 0.46 及以前只记了版本号。不弹的时候把「提示过哪些组件」补齐，将来真多出一个新组件
        // 时才认得出来。清单为空（后端没起来 / ai.packs 关着）时不写。
        if (!shouldShow && !Array.isArray(promptedPackIds) && items.length) {
          await host.prefs.set(PROMPTED_PACKS_PREF_KEY, mergePromptedPackIds(null, items))
        }
      } catch (e) {
        // 后端还没起来 / 离线部署关了 ai.packs：不打扰，用户仍可从设置进组件管理
        console.warn('[project-overview] 可选组件检查跳过', e)
      }
    },
    async goToPluginMarket() {
      // VS Code 扩展栏形态：rail 按钮开左栏列表面板（保留标签页与编辑区），
      // 点列表项再在中栏开详情 tab。独立页面路由仍保留给 admin 入口与直链兜底。
      if (this.isChatMode) await this.switchViewMode('ide')
      if (this.leftPaneKey !== 'market' || this.sidebarCollapsed) this.toggleLeftPane('market')
    },
    // 左栏列表点行 → 中栏开该项详情 tab（同 id 单例，任一窗格已开则激活）
    openMarketDetail(spec) {
      spec = { ...spec, projectId: Object.prototype.hasOwnProperty.call(spec, 'projectId') ? spec.projectId : (this.projectId || null) }
      const tabId = `market-detail_${spec.kind}_${spec.id}`
      const resolvedName = (spec.kind === 'plugin' && typeof this.resolveBuiltinPluginName === 'function' ? this.resolveBuiltinPluginName(spec.id) : '') || spec.name || spec.id
      for (const pane of ['left', 'right']) {
        const list = pane === 'left' ? this.leftFiles : this.rightFiles
        const existing = list.find(f => f.id === tabId)
        if (existing) {
          existing.marketSpec = spec
          existing.name = resolvedName
          const idProp = pane === 'left' ? 'activeFileIdLeft' : 'activeFileIdRight'
          this[idProp] = existing.id
          this.focusedPane = pane
          this.$nextTick(() => this.triggerWorkbenchResize())
          return
        }
      }
      const targetPane = this.splitMode ? this.focusedPane : 'left'
      const list = targetPane === 'left' ? this.leftFiles : this.rightFiles
      const idProp = targetPane === 'left' ? 'activeFileIdLeft' : 'activeFileIdRight'
      list.push({
        id: tabId,
        tabType: 'market-detail',
        name: resolvedName,
        marketSpec: spec
      })
      this[idProp] = tabId
      this.focusedPane = targetPane
      this.$nextTick(() => this.triggerWorkbenchResize())
    },
    formatTime(timeStr) {
  void this.relativeTimeTick
  if (!timeStr) return '-'

  // Parse the timestamp
  const date = new Date(timeStr)
  const now = new Date()
  const diffMs = now - date
  const diffMins = Math.floor(diffMs / (1000 * 60))
  const diffHrs = Math.floor(diffMs / (1000 * 60 * 60))
  const diffDays = Math.floor(diffMs / (1000 * 60 * 60 * 24))

  // Return relative time format
  if (diffMins < 1) {
    return this.$t('workbench.justNow')
  } else if (diffMins < 60) {
    return this.$t('workbench.minutesAgo', { n: diffMins })
  } else if (diffHrs < 24) {
    return this.$t('workbench.hoursAgo', { n: diffHrs })
  } else if (diffDays < 7) {
    return this.$t('workbench.daysAgo', { n: diffDays })
  } else {
    // Fallback to MM/DD format for older dates
    return `${date.getMonth() + 1}/${date.getDate()}`
    }
    },

    // --- 布局控制 ---
    // rail 底部的反馈图标（dev-board#755）。面板是 body 级单例，这里只能发事件叫它。
    openFeedback() {
      openFeedbackWidget()
    },

    toggleSidebar() {
      this.sidebarCollapsed = !this.sidebarCollapsed
      this.shellAutoCollapsed = false
      saveSidebarCollapsed(uniStorage, this.sidebarCollapsed)
      this.$nextTick(() => this.triggerWorkbenchResize())
    },

    toggleChatCanvas() {
      this.chatCanvasOpen = !this.chatCanvasVisible
      this.$nextTick(() => this.triggerWorkbenchResize())
    },
    toggleAiPanel() {
      // 无项目态右栏 AI 不渲染（会话按项目隔离，spec 2026-09-29 §4），菜单 / 快捷键进来也不开
      if (!this.hasProject) return
      if (this.isClientView) return // 客户成员没有这块面板
      // 对话模式下主屏就是对话，关闭按钮不收起 AI 面板
      if (this.isChatMode) return
      this.showAiPanel = !this.showAiPanel
      if (this.showAiPanel) this.aiPanelMounted = true
      this.$nextTick(() => {
        this.triggerWorkbenchResize()
        if (this.showAiPanel) {
          this.refreshAiContextPreview()
          // Auto-load recent chat history when panel opens
          this.fetchChatHistory()
          // 刷新后第一次打开面板 = 恢复上次那段对话的唯一时机（dev-board#779 K7④）：
          // 首次打开在 onLoad 中安排，等下一帧 ChatInterface 挂载后再恢复。
          this.restoreLastConversation()
        }
      })
    },

    /**
     * 刷新后回到上次那段对话（dev-board#779 K7④）。
     *
     * 病灶（实测 t4-after-reload.png）：打断一次、刷新一次，回来就是一段空会话，
     * 刚才那段上下文只能自己去历史抽屉里翻。
     *
     * 三条闸，缺一条都会变成「把人拽到不想去的地方」：
     *   1. 每个页面实例只试一次（restoredLastConversation），关掉面板再打开不再恢复；
     *   2. 会话必须还在这个项目的列表里（已删除/换账号/存量脏值一律静默放弃）；
     *   3. 等待期间用户已经自己开了一段就让开，绝不覆盖正在进行的会话。
     * 全程不弹任何提示：恢复是便利，失败就是今天的行为，不该用报错打扰人。
     */
    async restoreLastConversation() {
      if (this.restoredLastConversation) return
      this.restoredLastConversation = true
      const conversationId = loadLastConversation(uniStorage, this.projectId)
      if (!conversationId) return
      if (!this.chatHistoryList.length) await this.fetchChatHistory(true)
      if (!this.chatHistoryList.some((c) => c.conversationId === conversationId)) return
      if (this.currentConversationId) return
      // loadHistoryChat 要 $refs.chatInterface：面板刚打开时它还没挂上。有界轮询
      // （同 resolveChatInterface 的手法，上限 ~3s），等不到就静默放弃。
      for (let i = 0; i < 30; i++) {
        if (this.$refs.chatInterface && this.$refs.chatInterface.loadMessages) break
        await new Promise((r) => setTimeout(r, 100))
      }
      if (!this.$refs.chatInterface || !this.$refs.chatInterface.loadMessages) return
      // 已经开了一段，或正有一句话要发进眼前这段：都不再换
      if (this.currentConversationId || this._chatSending) return
      await this.loadHistoryChat({ conversationId })
    },

    toggleToolsPanel() {
      // 三个工具面板都被搬到左/右之后底部抽屉里没东西可显示，开关也就不该有反应
      // （顶栏那个按钮同样按 bottomToolsList 收起，见模板）
      if (!this.showToolsPanel && !this.bottomToolsList.length) return
      // 插件是异步加载的，onLoad 那次校正时底栏可能还是空的：打开前再选一次 tab（上次的 / 剪贴板）
      if (!this.showToolsPanel && !this.bottomToolsList.some(t => t.key === this.activeToolKey)) this.normalizeDockSelections()
      this.showToolsPanel = !this.showToolsPanel
      this.$nextTick(() => this.triggerWorkbenchResize())
    },

    // 底部状态条工具入口：点当前已打开的 tab 则收起抽屉，否则打开到该 tab。
    // 状态条只列停在底栏的面板，所以这里的 key 一定是底栏的（dev-board#180）。
    openToolFromStatusBar(key) {
      if (this.showToolsPanel && this.activeToolKey === key) {
        this.toggleToolsPanel()
        return
      }
      this.openPanelInItsDock(key)
    },

    triggerWorkbenchResize() {
      // WPS SDK 通常监听 window resize 来调整内部 iframe 大小
      if (typeof window !== 'undefined') {
        window.dispatchEvent(new Event('resize'))
        // 给过渡动画留时间，保证最终尺寸正确
        setTimeout(() => window.dispatchEvent(new Event('resize')), 250)
      }
    },

    // ================= Tabs 拖拽：同窗格换序 + 分屏跨窗格移动 =================
    // 标签页拖拽与分栏方法组已外置 → ./tabDragSplit.js（Phase 2）

    // --- 文件管理逻辑 ---
    // 文件打开与标签页方法组已外置 → ./fileOpenTabs.js（Phase 2）

    // 按 id 把新名同步进两侧标签与窗口标题（dev-board#882）：文件树只是「文件名」的
    // 其中一处存放点，已开的标签（leftFiles/rightFiles）、document.title、AI 面板
    // 「当前文档」chip（经 currentActiveTab → activeFileLeft/Right 这条计算属性链）
    // 都各自持有同一个响应式文件对象——直接改它的 name 就够，不需要分别处理；
    // 唯独 document.title 是命令式写入，只在 activeFileIdLeft 变化时才重算
    // （见 watch），改名不换 id，必须在这里显式补一次 updateWindowTitle()。
    // 两个入口都走它：FileTree 右键重命名成功后 emit('file-renamed', ...)；
    // AI/WPS 等其它改名路径不知道具体是哪个文件，走下面 syncOpenTabsFromFileTree 兜底。
    handleFileRenamed({ id, name } = {}) {
      if (id == null || !name) return
      let changed = false
      const sync = (files) => {
        (files || []).forEach(f => {
          if (f && String(f.id) === String(id) && f.name !== name) {
            f.name = name
            changed = true
          }
        })
      }
      sync(this.leftFiles)
      sync(this.rightFiles)
      if (changed) this.updateWindowTitle()
      this.syncFileTreeSelectionWithActiveTab()
    },

    // refresh_files（AI 工具改名/移动/新建等触发的通用刷新信号）不带具体的
    // 「谁被改成了什么」，只能等文件树重新拉完之后，拿它的最新清单把已开标签的
    // 名字整批对齐一遍——树在这一刻就是权威源。
    syncOpenTabsFromFileTree() {
      const tree = this.$refs.fileTree
      const list = tree && Array.isArray(tree.allFiles) ? tree.allFiles : null
      if (!list || !list.length) return
      const byId = new Map()
      list.forEach(f => { if (f && f.id != null) byId.set(String(f.id), f) })
      let changed = false
      const sync = (files, pane) => {
        (files || []).forEach(f => {
          if (!f) return
          const src = byId.get(String(f.id))
          if (!src) return
          if (src.name && f.name !== src.name) {
            f.name = src.name
            changed = true
          }
          if (!!f.aiBlocked !== !!src.aiBlocked) f.aiBlocked = src.aiBlocked === true
          if (!!f.aiBlockRestored !== !!src.aiBlockRestored) f.aiBlockRestored = src.aiBlockRestored === true
          if (this.isPdfPreviewFile(f) && Object.prototype.hasOwnProperty.call(src, 'fileSize')) f.fileSize = src.fileSize
          if (this.isPdfPreviewFile(f) && Object.prototype.hasOwnProperty.call(src, 'wpsFileId') && src.wpsFileId !== f.wpsFileId) {
            this.evictPdfKeepAlive(pane, f.id, { includeActive: false })
            f.wpsFileId = src.wpsFileId
          }
        })
      }
      sync(this.leftFiles, 'left')
      sync(this.rightFiles, 'right')
      if (changed) this.updateWindowTitle()
      this.syncFileTreeSelectionWithActiveTab()
    },

    // 处理文件重命名（历史：WPS 时代由文件信息轮询触发；现无调用方，保留为通用逻辑）
    async handleFileRename(pane, data) {
      const activeFile = pane === 'left' ? this.activeFileLeft : this.activeFileRight
      if (!activeFile) return

      const newName = data.name || data.fileName
      if (!newName) return

      const oldName = activeFile.name
      if (oldName === newName) return

      console.log(`文件重命名(WPS): ${oldName} -> ${newName}`)

      try {
        // 1) 先落库：调用后端重命名（同步物理文件）
        const updated = await renameFile(this.projectId, activeFile.id, newName)
        const finalName = updated?.name || newName

        // 2) 同步更新 Tabs（左右可能同时打开同一文件）
        this.leftFiles.forEach(f => {
          if (f.id === activeFile.id) f.name = finalName
        })
        this.rightFiles.forEach(f => {
          if (f.id === activeFile.id) f.name = finalName
        })

        // 3) 同步文件树（不要求整页刷新）
        if (this.$refs.fileTree) {
          // 优先局部更新（如果提供了方法），否则 fallback 重新拉取
          if (typeof this.$refs.fileTree.updateFileName === 'function') {
            this.$refs.fileTree.updateFileName(activeFile.id, finalName)
          } else {
            await this.$refs.fileTree.loadFiles()
          }
        }

        // 4) 触发响应式更新，确保 Tab 与编辑器的 fileName prop 立即刷新
        this.$forceUpdate()
      } catch (e) {
        console.error('WPS 重命名同步到后端失败:', e)
        // 回滚前端显示，避免出现“看起来改了但后端没改”
        this.leftFiles.forEach(f => {
          if (f.id === activeFile.id) f.name = oldName
        })
        this.rightFiles.forEach(f => {
          if (f.id === activeFile.id) f.name = oldName
        })
        this.$forceUpdate()
        uni.showToast({ title: this.$t('workbench.renameSyncFailed'), icon: 'none' })
      }
    },

    // 同步文件信息（从后端获取最新信息）
    async syncFileInfo(pane) {
      const activeFile = pane === 'left' ? this.activeFileLeft : this.activeFileRight
      if (!activeFile || !activeFile.id) return

      // Skip sync for virtual tabs (they have string IDs like 'artifact-xxx' or 'web_xxx')
      if (typeof activeFile.id === 'string' && (activeFile.id.startsWith('artifact-') || activeFile.id.startsWith('web_'))) {
        return
      }

      try {
        const fileDetail = await getFileDetail(this.projectId, activeFile.id)
        if (fileDetail && fileDetail.name) {
          const oldName = activeFile.name
          activeFile.name = fileDetail.name

          // 如果文件名变化了，刷新文件树
          if (oldName !== fileDetail.name) {
            console.log(`检测到文件名变化: ${oldName} -> ${fileDetail.name}`)
            if (this.$refs.fileTree) {
              await this.$refs.fileTree.loadFiles()
            }
            this.$forceUpdate()
          }
        }
      } catch (e) {
        // 如果遇到权限错误（deleted）或文件不存在，停止轮询
        const errStr = (e && e.toString()) || ''
        const shouldStop = errStr.includes('403') || errStr.includes('404') || errStr.includes('无权访问')
        if (shouldStop) {
           console.log(`[ProjectOverview] Stop polling due to error: ${errStr}`)
           if (this.fileInfoPollingIntervals && this.fileInfoPollingIntervals[pane]) {
                clearInterval(this.fileInfoPollingIntervals[pane])
                delete this.fileInfoPollingIntervals[pane]
           }
        } else {
            console.error('同步文件信息失败:', e)
        }
      }
    },

    // 启动文件信息轮询（用于检测重命名）
    startFileInfoPolling(pane) {
      // 防止重复创建
      if (this.fileInfoPollingIntervals && this.fileInfoPollingIntervals[pane]) {
        clearInterval(this.fileInfoPollingIntervals[pane])
      }

      // 每5秒轮询一次文件信息
      const intervalId = setInterval(() => {
        const activeFile = pane === 'left' ? this.activeFileLeft : this.activeFileRight
        if (!activeFile) {
          // 不清除，等待下次有文件时继续（或者也可以选择清除）
          // 这里保持原逻辑：仅仅是return，不clearInterval，
          // 因为 activeFile 可能会因为用户关闭标签变为空，但后续又打开
          // 但其实 activeFile 变化很大... 简单的做法是 keep checking
          return
        }
        this.syncFileInfo(pane)
      }, 5000)

      // 存储intervalId以便清理
      if (!this.fileInfoPollingIntervals) {
        this.fileInfoPollingIntervals = {}
      }
      this.fileInfoPollingIntervals[pane] = intervalId
    },

    // 生命周期钩子：组件销毁前清理定时器
    beforeDestroy() {
      if (this.fileInfoPollingIntervals) {
        Object.values(this.fileInfoPollingIntervals).forEach(id => clearInterval(id))
        this.fileInfoPollingIntervals = {}
      }
    },

    getActiveAiTargetFile() {
      // AI 仅对“当前激活的文档”生效，避免出现“浏览器Tab名 + 文档上下文”错配
      let candidate = null
      if (this.focusedPane === 'right' && this.splitMode) {
        candidate = this.activeFileRight || this.activeFileLeft || null
      } else {
        candidate = this.activeFileLeft || this.activeFileRight || null
      }
      if (!candidate || candidate.workspaceProjectId) return null
      // 纯文本标签（PlainTextEditor）也是合法的 AI 目标：后端按 fileType 走
      // text_* 工具口径（dev-board#37）。不放行的话，用户盯着一份 txt 问 AI，
      // 上下文里却没有这份文件。
      if (typeof this.isPlainTextFile === 'function' && this.isPlainTextFile(candidate)) {
        return candidate
      }
      if (typeof this.isEditorOpenableFile === 'function' && !this.isEditorOpenableFile(candidate)) {
        return null
      }
      return candidate
    },

    // 变量库交互：书签版实现随 WPS 移除删除（#79，本 methods 对象后部的同名方法
    // 一直是实际生效者——对象字面量后键覆盖前键）。书签/文档域的 LibreOffice 等价记债。

    normalizeContextText(text, maxLen = 8000) {
      const raw = (text || '')
        .replace(/\u00A0/g, ' ')
        .replace(/\r\n/g, '\n')
      const cleaned = raw
        .replace(/[ \t]{2,}/g, ' ')
        .replace(/\n{3,}/g, '\n\n')
        .trim()
      if (!cleaned) return ''
      if (!maxLen || cleaned.length <= maxLen) return cleaned
      return `${cleaned.slice(0, maxLen)}\n${this.$t('workbench.contextTruncatedSuffix', { count: cleaned.length - maxLen })}`
    },
    buildAiContextPreview(context) {
      if (!context) return null
      return {
        fileName: context.fileName || this.activeAiFileName || this.$t('workbench.unnamedFile'),
        selection: this.normalizeContextText(context.selectionText || '', 160),
        snippet: this.normalizeContextText(context.documentText || '', 200),
        updatedAt: Date.now()
      }
    },
    async collectAiContextForChat(options = {}) {
      const { updatePreview = false } = options

      let contexts = []

      // 1. Manual Contexts (Multiple)
      if (this.manualContextFiles && this.manualContextFiles.length > 0) {
        for (const file of this.manualContextFiles) {
             const ctx = await this.buildSingleFileContext(file, true)
             if (ctx) contexts.push(ctx)
        }
      }
      // 2. Automatic Context (Active File)
      else {
        const active = this.getActiveAiTargetFile()
        if (active) {
            const ctx = await this.buildSingleFileContext(active, false)
            if (ctx) contexts.push(ctx)
        }
      }

      if (contexts.length === 0) {
        if (updatePreview) this.aiContextPreview = null
        return null
      }

      // Update Preview (Simple count or first file)
      if (updatePreview) {
        if (contexts.length > 0) {
            this.aiContextPreview = this.buildAiContextPreview(contexts[0])
            if (contexts.length > 1) {
                // Determine logic for multi-file preview if needed, or just let UI show tags
            }
        } else {
            this.aiContextPreview = null
        }
      }

      return contexts
    },

    // Helper to build context for a single file
    async buildSingleFileContext(file, isManual) {
        if (!file) return null
        const context = {
            fileId: file.id || file.fileId || null,
            fileName: file.fileName || file.name || '',
            fileType: file.fileType || file.tabType || '',
            wpsFileId: file.wpsFileId || null,
            selectionText: '',
            documentText: ''
        }

        // 从内置 LibreOffice 编辑器读选区/正文（#79：经执行器命令，替代原 WPS 实例方法）
        let useEditor = false
        if (!isManual) {
            useEditor = true
        } else {
             const active = this.getActiveAiTargetFile()
             // Verify ID match
             const fid = file.id || file.fileId
             if (active && active.id === fid) {
                 useEditor = true
             }
        }

        // 纯文本标签：正文/选区直接从 CodeMirror 实例取（拿到的是含未保存输入的
        // 活内容）。不能落进下面的 LOWA 分支——executor 指着的是别的文档，会把
        // 那份 docx 的正文错标成这份 txt 的内容。
        if (useEditor && this.isPlainTextFile(file)) {
            for (const pane of ['left', 'right']) {
                const inst = (this._plainTextRefs || {})[pane]
                if (inst && inst.file && inst.file.id === (file.id || file.fileId)) {
                    context.selectionText = this.normalizeContextText(inst.getSelectionText(), 1500)
                    context.documentText = this.normalizeContextText(inst.getText(), 8000)
                    break
                }
            }
        }
        else if (useEditor && this.useLibreEditor(file) && this.libreOfficeActive && this.libreOfficeExecutor) {
            // 最终文本语义：修订删除的字不进对话上下文（dev-board#2127）
            const read = await readEditorChatContext((action, params) => this.libreOfficeExecutor.executeCommand(action, params))
            context.selectionText = this.normalizeContextText(read.selectionText, 1500)
            context.documentText = this.normalizeContextText(read.documentText, 8000)
        }

        // Fallback or Summary
        if (!context.selectionText && !context.documentText && file.summary) {
             context.documentText = this.normalizeContextText(file.summary, 2000)
        }

        return context
    },
    async refreshAiContextPreview(manualTrigger = false) {
      if (!this.showAiPanel) return null
      try {
        this.aiContextLoading = true
        const contexts = await this.collectAiContextForChat({ updatePreview: true })

        if (manualTrigger) {
           if (!contexts || contexts.length === 0) {
              if (this.manualContextFiles.length === 0) {
                 uni.showToast({ title: this.$t('workbench.noActiveContext'), icon: 'none' })
              }
           } else {
              uni.showToast({ title: this.$t('workbench.contextUpdated'), icon: 'none' })
           }
        }
        return contexts
      } catch (e) {
        console.error('刷新 AI 上下文失败', e)
        if (manualTrigger) {
          uni.showToast({ title: this.$t('workbench.syncFailed'), icon: 'none' })
        }
        return null
      } finally {
        this.aiContextLoading = false
      }
    },
    handleChatInterfaceAction({ type, msg, conversationId }) {
      if (type === 'insert') {
        this.insertAiMessageToDoc(msg)
      } else if (type === 'replace') {
        this.applyAiMessageToSelection(msg)
      } else if (type === 'export') {
        this.openExportDialog(msg, conversationId)
      } else if (type === 'save-vault') {
        const md = stripLeadingBlankLines((msg && msg.content) || '')
        this.openVaultSave({ markdown: md }, vaultNoteNameFromMarkdown(md))
      }
    },

    // 「存入 vault」：AI 回答（现成 Markdown）或项目文档（后端转 Markdown）
    openVaultSave(source, name) {
      this.vaultSave = { visible: true, name: name || '', source }
    },
    onSaveFileToVault(file) {
      if (!file || file.id == null || file.isFolder || file.type === 'folder') return
      this.openVaultSave({ fileId: file.id }, String(file.name || '').replace(/\.[^.]+$/, ''))
    },
    // 存好后留在原处（dev-board#2472）：对话框自己出「已存入 · 查看」提示条，点「查看」才打开知识库
    onVaultSaved() {
      this.vaultSave = { visible: false, name: '', source: null }
    },
    onVaultSavedView(entry) {
      if (entry && entry.path) this.openVaultTab({ path: entry.path })
    },

    // Handle artifact open-tab event from ChatInterface
    // Creates a virtual .md tab in the left pane with typewriter effect
    handleArtifactOpenTab(artifactInfo) {
      if (this.isChatMode) {
        this.chatCanvasOpen = true
        this.$nextTick(() => this.triggerWorkbenchResize())
      }
      console.log('[ProjectOverview] Opening artifact in tab:', artifactInfo)

      // Check if tab already exists
      const existingTab = this.leftFiles.find(f => f.artifactId === artifactInfo.id)
      if (existingTab) {
        // Activate existing tab
        this.activateTab(existingTab, 'left')
        return
      }

      // Create virtual markdown file object
      const virtualFile = {
        id: `artifact-${artifactInfo.id}`,
        artifactId: artifactInfo.id,
        name: artifactInfo.fileName || this.$t('workbench.aiWorkPlanFileName'),
        tabType: 'markdown',
        fileType: 'md',
        content: artifactInfo.content || artifactInfo.data?.content || '',

        createdAt: Date.now()
      }

      // Add to leftFiles and activate
      this.leftFiles.push(virtualFile)
      this.activeFileIdLeft = virtualFile.id

      // TODO: Persist to backend /项目根目录/AI助手工作计划/ if needed
      console.log('[ProjectOverview] Created markdown tab:', virtualFile.name)
    },
    // AI 指令路由方法组已外置 → ./agentClientActions.js（Phase 1）

    // 压缩包解压完成：刷新资源管理器，让新文件夹立即可见。
    onArchiveExtracted() {
      if (this.$refs.fileTree && this.$refs.fileTree.loadFiles) {
        this.$refs.fileTree.loadFiles()
      }
    },

    // Web 插件桥（PluginPane）的 evidence.link / evidence.locate 要在「当前聚焦的
    // Word 文档」上打书签、跳书签：给它 { executor(action, params), fileId }。
    // fileId 必须从 executor 反查（resolveLibreExecutorFileId），不能信 activeFile——
    // 指针同步与标签切换之间有窗口，落错文档的代价是锚点进了别的文件。
    getPluginActiveEditor() {
      if (!this.libreOfficeActive || !this.libreOfficeExecutor) return null
      const ex = this.libreOfficeExecutor
      const fileId = this.resolveLibreExecutorFileId(ex)
      if (!fileId || [...this.leftFiles, ...this.rightFiles].some(tab => tab.workspaceProjectId && String(tab.id) === String(fileId))) return null
      return {
        fileId: Number(fileId),
        aiBlocked: this.editorHoldsAiBlockedFile(),
        aiBlockRestored: this.aiBlockedEditorTab()?.aiBlockRestored === true,
        executor: (action, params) => ex.executeCommand(action, params || {})
      }
    },

    // ————————————————— 「依据」窗格（dev-board#182） —————————————————
    /**
     * 这份文件能不能解析：必须走内嵌编辑器，且是 Writer 能开的文本文档。
     * 表格/演示/PDF 都不进——解析的是正文段落，没有可通读的正文就没有实体可抽。
     */
    isInsightDoc(file) {
      if (!file || !file.fileType || file.workspaceProjectId || !this.useLibreEditor(file)) return false
      return INSIGHT_DOC_TYPES.includes(String(file.fileType).toLowerCase())
    },
    /**
     * 交给 InsightPane 的 executor 取值器：**按窗格绑定的那份文档取**，不用
     * libreOfficeExecutor 那个"活跃指针"——指针同步与标签切换之间有窗口，
     * 落错文档的代价是把查找替换打在别人身上。
     */
    getInsightEditorKey() {
      const id = Number(this.insightDocFileId)
      if (!id) return null
      const sides = this.focusedPane === 'right' ? ['right', 'left'] : ['left', 'right']
      for (const side of sides) {
        const file = side === 'right' ? this.activeFileRight : this.activeFileLeft
        if (file && Number(file.id) === id) return side + ':' + id
      }
      return null
    },
    getInsightExecutor() {
      const key = this.getInsightEditorKey()
      const ex = key && this.getLibreExecutorMap()[key]
      if (!ex) return null
      return (action, params) => ex.executeCommand(action, params || {})
    },
    /** 在线核验只读落盘文件，因此仅在该按钮点击后保存当前绑定的编辑器。 */
    async prepareInsightDocument(docFileId) {
      const forDoc = Number(docFileId), forProject = String(this.projectId)
      const key = this.getInsightEditorKey()
      const inst = key && (this._libreRefs || {})[key]
      const usable = () => inst && inst.ready && !inst.docLoadFailed && !inst._reloading && inst.canWrite !== false && Number(inst.file && inst.file.id) === forDoc
      if (!forDoc || forDoc !== Number(this.insightDocFileId) || !usable() || typeof inst.flushSave !== 'function') return false
      try {
        const saved = await inst.flushSave({ timeoutMs: 10000 })
        return saved !== false && String(this.projectId) === forProject && Number(this.insightDocFileId) === forDoc
          && this.getInsightEditorKey() === key && (this._libreRefs || {})[key] === inst
          && usable() && !inst.dirty && !inst.saving
      } catch (e) {
        return false
      }
    },
    /**
     * 发 AI 消息前把当前活跃文档落盘（dev-board#793 K14 ⑤）。
     *
     * 与 prepareInsightDocument 的区别只有两处：绑定的是**活跃文档**而不是解析面板那一份，
     * 超时 1.5 秒而不是 10 秒（这一步串在用户按回车到消息发出之间，等不起）。
     * 判据本身共用同一套 usable() + dirty 校验，实现在 flushActiveDocument.js。
     *
     * 返回 false 时 ChatInterface 把 activeContext 降级成「只带壳」，消息照发。
     */
    readActivePointerForChat(fileId) {
      return readActivePointer(this._libreRefs || {}, { side: this.focusedPane, fileId })
    },
    flushActiveDocumentForChat(fileId, options) {
      return flushActiveDocument(this._libreRefs || {}, {
        side: this.focusedPane,
        fileId,
        timeoutMs: (options && options.timeoutMs) || 1500,
      })
    },
    /**
     * 计划审阅（dev-board#1022）：编辑器里「按修订版推进」→ 交给 AI 面板以 AGENT 模式发出。
     * 走 resolveChatInterface：AI 面板此刻可能收着或右侧停着别的面板。
     * 先发后落库：编辑器等 payload.ack 回话才 POST submit、退出审阅态。每条早退路径都 ack(false)
     * （编辑器留在审阅态提示「没发出去」）；成功路径由 handleReviewSubmit 在 sendMessage 调用后 ack(true)。
     */
    async onPlanReviewSubmit(payload) {
      const ack = (payload && typeof payload.ack === 'function') ? payload.ack : () => {}
      try {
        const beside = this.firmPaneChat?.(this.firmPaneOf(payload && payload.conversationId))
        if (beside) { await beside.handleReviewSubmit(payload); return }
        const ticket = this.chatTicket()
        const chat = await this.resolveChatInterface()
        if (!chat || typeof chat.handleReviewSubmit !== 'function') { ack(false); return }
        // 修订版必须回到开审阅的那个会话：用户中途切到别的会话（或新对话）时先切回去，
        // 否则回喂落进错的会话，原会话的计划还停在等审批。切不回去就不发。
        const target = payload && payload.conversationId
        if (!target) {
          if (!(await this.chatTicketReady(ticket))) { ack(false); return }
        } else if (this._chatOpening || chat.currentConversationId !== target) {
          const opened = await this.loadHistoryChat({ conversationId: target })
          await this.$nextTick()
          if (opened !== true || this._chatOpening || chat.currentConversationId !== target) {
            uni.showToast({ title: this.$t('chat.reviewConversationSwitchFailed'), icon: 'none' })
            ack(false)
            return
          }
        }
        await chat.handleReviewSubmit(payload)
      } catch (e) {
        console.warn('[project-overview] plan review submit failed:', e)
        ack(false)
      }
    },
    /** 编辑器回传审阅态：转给对话里的计划卡；审阅结束后清掉标签上的 review，免得重开时再进审阅。 */
    onPlanReviewState(state) {
      if (state && (state.status === 'submitted' || state.status === 'discarded')) {
        for (const tab of [...(this.leftFiles || []), ...(this.rightFiles || [])]) {
          if (tab.review && String(tab.id) === String(state.fileId)) tab.review = null
        }
      }
      if (!state || state.fileId == null) return
      // AI 面板收着时状态也不能丢：页面上留一份最新的，面板挂上时补交（flushPlanReviewStates）。
      // 刻意不走 resolveChatInterface：审阅态每次编辑都会回传，那样会反复把用户收起的 AI 面板
      // 顶开、把右侧停靠面板切走，还会置 restoredLastConversation 打断会话恢复。
      if (!this._planReviewStates) this._planReviewStates = {}
      this._planReviewStates[state.fileId] = state
      this.flushPlanReviewStates()
    },
    /** 把页面上留存的审阅态交给 ChatInterface（它不在就等 aiPanelMounted 的 watcher 再来）。 */
    flushPlanReviewStates() {
      if (!this._planReviewStates) return
      for (const chat of (this.openChats?.() || [this.$refs.chatInterface])) {
        if (typeof chat?.handleReviewState !== 'function') continue
        for (const st of Object.values(this._planReviewStates)) chat.handleReviewState(st)
      }
    },
    /** 窗格把实体清单同步上来（宿主据此在正文点击时做匹配）。 */
    onInsightEntities(payload) {
      const id = payload && payload.docFileId
      if (!id) return
      this.setInsightIndex(id, Array.isArray(payload.entities) ? payload.entities : [])
    },
    /** 索引 + 它的响应式计数镜像的唯一写入点。 */
    setInsightIndex(docFileId, list) {
      const idx = this._insightIndex || (this._insightIndex = {})
      idx[docFileId] = list
      this.insightEntityCounts = { ...this.insightEntityCounts, [docFileId]: list.length }
    },
    /**
     * 这份文档要不要给客体页开光标订阅（dev-board#541）。
     * 原判据只有「窗格开着且绑在它上面」，于是窗格一关，正文里 Cmd 点击就没反应了。
     * 现在多一条：**已经解析出实体**的文档也订阅——没解析过的文档仍然一次
     * get_cursor_context 都不打，「没开窗格的用户零开销」那条口径对它们没变。
     */
    insightSubscribedFor(file) {
      if (!file || !file.id) return false
      if (this.insightPaneOpen && Number(this.insightDocFileId) === Number(file.id)) return true
      return !!this.insightEntityCounts[file.id]
    },
    /**
     * 文档标签激活时预取一次实体清单（dev-board#541）。窗格是 v-if 挂载的，
     * 关着时没人拉过 GET /insight，_insightIndex 就是空的——Cmd 点击匹配不到任何东西。
     * 一份文档只拉一次；失败不写缓存，下次激活会重试。非 writer 文档一次也不拉。
     */
    prefetchInsightIndex(file) {
      if (!file || !this.projectId || !this.isInsightDoc(file)) return
      const id = Number(file.id)
      if (!id) return
      if ((this._insightIndex || {})[id] !== undefined) return
      const inflight = this._insightPrefetch || (this._insightPrefetch = {})
      if (inflight[id]) return
      inflight[id] = true
      const done = () => { delete inflight[id] }
      getDocInsight(this.projectId, id)
        .then((resp) => {
          const v = (resp && typeof resp === 'object' && 'data' in resp ? resp.data : resp) || {}
          // 与窗格 emit 的索引同形：匹配用的名字 + 浮窗抬头的短标量，出处不进索引
          const list = (Array.isArray(v.entities) ? v.entities : []).map((e) => ({
            id: e.id, kind: e.kind, name: e.name, normKey: e.normKey,
            retrievalStatus: e.retrievalStatus, retrievalSource: e.retrievalSource,
            retrievalNote: e.retrievalNote, hasDetail: e.hasDetail,
          }))
          this.setInsightIndex(id, list)
        })
        .catch(() => { /* 还没解析过 / 拉不到：不写缓存，下次激活再试 */ })
        .then(done, done)
    },
    /**
     * 客体页回传的光标邻域。宿主先自己匹配一遍（索引在宿主手里，窗格可能根本没挂）：
     *   窗格开着且绑着这份文档 → 原样推给窗格（它决定被动高亮，还是上抛 open-hover）；
     *   窗格没开             → 只处理 Cmd/Ctrl 那一支，直接弹浮窗。
     * 没命中的光标移动一律不推，免得窗格每次移动都白跑一遍。
     */
    onEditorCursorContext(ctx) {
      if (!ctx) return
      const fileId = Number(ctx.fileId) || null
      if (!fileId) return
      const list = (this._insightIndex || {})[fileId] || []
      if (!list.length) return
      const hit = matchEntityAt(ctx, list)
      if (!hit) return
      if (this.insightPaneOpen && Number(this.insightDocFileId) === fileId) {
        this.insightCursorContext = ctx
        return
      }
      const meta = ctx.meta || {}
      if (meta.metaKey || meta.ctrlKey) {
        this.openInsightHoverCard({ entity: hit, x: meta.hostX, y: meta.hostY })
      }
    },
    /**
     * 弹实体浮窗（dev-board#541）。坐标是 LibreOfficeEditor 换算好的页面坐标；
     * 换算不出来（拿不到画布 rect、或客体页没带坐标）就**不弹**——
     * 弹到屏幕角落比不弹更糟，用户会以为自己点错了地方。
     */
    openInsightHoverCard(payload) {
      const entity = payload && payload.entity
      const x = Number(payload && payload.x)
      const y = Number(payload && payload.y)
      if (!entity || !entity.id) return
      if (!Number.isFinite(x) || !Number.isFinite(y)) return
      // key 带时间戳：连点两个不同实体时强制重建（详情/定位都要重来一遍）
      this.closeDocumentLinkPreview()
      this.insightHover = { entity, x, y, detail: (payload && payload.detail) || null, key: entity.id + '@' + Date.now() }
    },
    closeInsightHoverCard() { this.insightHover = null },

    // #104: getEditor() adapter for VariablePanel — the five document-field
    // methods it expects, implemented over the LibreOffice executor's var_*
    // commands. Returns null while no editor is active so the panel keeps its
    // own “请先点击激活一个编辑窗口” fallback.
    getLibreVariableBridge() {
      if (!this.libreOfficeActive || !this.libreOfficeExecutor || (this.frontLibreExecutor && this.frontLibreExecutor() !== this.libreOfficeExecutor)) return null
      const exec = (action, params) => this.libreOfficeExecutor.executeCommand(action, params)
      const t = (key) => this.$t(key)
      const locale = this.$i18n.locale // the methods below run with `this` = the bridge, not the page
      return {
        async getSelectionText() {
          const r = await exec('get_selection', {})
          return (r && r.success && r.text) || ''
        },
        async listVariableFields() {
          const r = await exec('var_list', {})
          if (!r || !r.success) throw new Error(workerText(r, t('workbench.varListFailed'), locale))
          return r.fields || []
        },
        async insertTextWithDocumentField(value, scope, name) {
          const r = await exec('var_insert', { text: value == null ? '' : String(value), scope, name })
          if (!r || !r.success) throw new Error(workerText(r, t('workbench.varInsertFailed'), locale))
        },
        async updateDocumentField(fieldId, nextText) {
          const r = await exec('var_update', { id: fieldId, text: nextText == null ? '' : String(nextText) })
          if (!r || !r.success) throw new Error(workerText(r, t('workbench.varUpdateFailed'), locale))
        },
        // resolver 是面板本地回调，无法跨 worker 传递：在这一侧枚举字段、逐个求值并回写。
        // 空值不回写——后端变量缺失时 resolver 返回 ''，同步不应清空文档里的内容。
        async syncAllDocumentFields(resolver) {
          const lr = await exec('var_list', {})
          if (!lr || !lr.success) throw new Error(workerText(lr, t('workbench.varListFailed'), locale))
          let updated = 0
          for (const f of lr.fields || []) {
            let next
            try { next = resolver(f.scope, f.varName, f.text) } catch (e) { continue }
            next = next == null ? '' : String(next)
            if (!next || next === f.text) continue
            const ur = await exec('var_update', { id: f.id, text: next })
            if (ur && ur.success) updated++
          }
          return { updated }
        },
      }
    },

    // --- 文件选择/上传 ---

    async insertAiMessageToDoc(message) {
      if (!message || !message.content) return
      if (!this.libreOfficeActive || !this.libreOfficeExecutor) {
        uni.showToast({ title: this.$t('workbench.openDocFirst'), icon: 'none' })
        return
      }
      if (this._aiMessageInsertBusy) return
      if (this._docStreamBusy || this._docStreamBuffer || this._docStreamTimer ||
          (this.openChats?.() || [this.$refs?.chatInterface]).some(chat => !!chat?.menuState?.().aiRunning)) {
        uni.showToast({ title: this.$t('workbench.waitForDocumentWrite'), icon: 'none' })
        return
      }
      this._aiMessageInsertBusy = true
      const executor = this.libreOfficeExecutor
      try {
        // 一条命令内写正文并冲出尾表，避免两次调用之间混入另一轮 Agent 流。
        const fileId = this.resolveLibreExecutorFileId(executor)
        const result = await executor.executeCommand('stream_insert', { text: message.content, complete: true })
        // e.g. 'doc_start_stream 仅支持 Word 文档…' with Excel or PPT open: the editor's notice, not the worker's text
        if (!result || result.success === false) return this.notifyDocEditFailed('stream_insert', result, 'user', fileId)
        this.notifyDocMutated()
        uni.showToast({ title: this.$t('workbench.insertedToDoc'), icon: 'success' })
      } catch (e) {
        uni.showToast({ title: errorText(e, this.$t('workbench.insertFailed')), icon: 'none' })
      } finally {
        this._aiMessageInsertBusy = false
      }
    },
    async applyAiMessageToSelection(message) {
      if (!message || !message.content) return
      if (!this.libreOfficeActive || !this.libreOfficeExecutor) {
        uni.showToast({ title: this.$t('workbench.openDocFirst'), icon: 'none' })
        return
      }
      try {
        const sel = await this.libreOfficeExecutor.executeCommand('get_selection', {})
        if (!String((sel && sel.text) || '').trim()) {
          uni.showToast({ title: this.$t('workbench.selectReplaceContentFirst'), icon: 'none' })
          return
        }
        const fileId = this.resolveLibreExecutorFileId(this.libreOfficeExecutor)
        const result = await this.libreOfficeExecutor.executeCommand('replace_selection', { text: markdownToPlainText(message.content) })
        if (!result || result.success === false) return this.notifyDocEditFailed('replace_selection', result, 'user', fileId)
        uni.showToast({ title: this.$t('workbench.selectionReplaced'), icon: 'success' })
        return
      } catch (e) {
        console.error('替换选区失败', e)
        uni.showToast({ title: errorText(e, this.$t('workbench.replaceFailed')), icon: 'none' })
      }
    },
    onPluginAddFileToAi(request) {
      return addPluginImFileToAi(this, request)
    },
    // --- AI Context Drag & Drop ---
    handleAiDragOver(e) {
        if (e && e.preventDefault) e.preventDefault()
        // rail 排序 / 面板停靠的拖拽不会被 handleAiDrop 接收，别给它亮落点
        // ——高亮画在输入框上就是一句「松手即进上下文」的承诺（dev-board#779 K6 ④）
        if (this.draggingRailKey || this.draggingPanelKey) return
        const dt = nativeDataTransfer(e)
        if (dt) {
            try { dt.dropEffect = compatibleDropEffect(dt, 'copy') } catch (_) {}
        }
        this.dragOverAiPanel = true
    },
    handleAiDragLeave(e) {
        if (e && e.preventDefault) e.preventDefault()
        this.dragOverAiPanel = false
    },
    finishInternalFileDragOnAiDrop() {
        if (typeof document !== 'undefined' && document.__checkbaDraggedFile) {
            document.__checkbaDraggedFile = null
        }
        if (typeof this.onFileLinkDragEnd === 'function') {
            this.onFileLinkDragEnd()
        }
        if (this.$refs && this.$refs.fileTree && typeof this.$refs.fileTree.handleDragEnd === 'function') {
            this.$refs.fileTree.handleDragEnd()
        }
    },
    handleAiDrop(e, target) {
        // 事务所里可以并排开几条对话：拖到哪一条上就进哪一条
        const chat = target || this.$refs.chatInterface
        if (e && e.preventDefault) e.preventDefault()
        this.dragOverAiPanel = false

        // rail 排序 / 面板停靠的拖拽松在对话区属于误落，静默忽略——
        // 否则会被当成「拖文件进对话」而弹「未获取到拖拽数据」（dev-board#220）
        if (this.draggingRailKey || this.draggingPanelKey) return

        const dt = nativeDataTransfer(e) || (e && e.dataTransfer) || null

        // Plugin iframe drags use a one-use host receipt. Recover the native event
        // before uni's wrapper drops dataTransfer; never trust plugin-supplied ids.
        const pluginDrop = consumePluginImDrag(dt, this.projectId)
        if (pluginDrop.handled) {
             if (!pluginDrop.file) {
                  uni.showToast({ title: this.$t('workbench.pluginDragExpiredToast'), icon: 'none' })
                  return
             }
             this.onPluginAddFileToAi({ projectId: this.projectId, file: pluginDrop.file, isCurrent: pluginDrop.isCurrent })
                  .catch(err => uni.showToast({ title: errorText(err, this.$t('workbench.pluginAddToAiFailedToast')), icon: 'none' }))
             return
        }

        // 0. 编辑器标签页拖过来（dev-board#779 K6 ②）。标签拖拽起手写的是 this.draggingTab
        //    与 dataTransfer 的 application/json，与下面三种文件树格式全对不上，原来一路
        //    落到 else 分支弹「未获取到拖拽数据」——而标签页恰恰是律师手边最现成的那份文件。
        //    放在最前面是因为它是「这次拖拽从哪儿起手」的确证，不依赖 dataTransfer
        //    （uni-h5 把 <view> 上的 drag 事件重建成普通对象，dataTransfer 常常是空的）。
        if (this.draggingTab) {
             const dragged = this.findOpenTab(this.draggingTab.fileId)
             this.onTabDragEnd()
             // 跨案件并排防泄密：绝不允许把别的案件的文件标签拖入当前案件对话上下文
             if (dragged && (dragged.matterName != null || (dragged.workspaceProjectId != null && String(dragged.workspaceProjectId) !== String(this.projectId)))) {
                  uni.showToast({ title: this.$t('workbench.firm.dropOtherMatter', { name: this.projectName || '' }), icon: 'none' })
                  return
             }
             // 非文件标签（浏览器 / 设置 / 广场详情 / 依据实体 / 版本对比 / AI 计划…）
             // 不是能交给模型的文档，静默忽略（同 dev-board#220 的口径，不弹错误提示）
             if (dragged && isContextEligibleTab(dragged)) {
                  this.addDraggedFileToAiContext({
                      id: dragged.id,
                      name: dragged.name,
                      fileType: dragged.fileType,
                      wpsFileId: dragged.wpsFileId,
                      isDir: false
                  }, { chat })
             }
             return
        }

        let fileData = null
        try {
             // 1. Try standard json format
             const raw = dt && typeof dt.getData === 'function' ? dt.getData('application/x-checkba-file') : ''
             if (raw) fileData = JSON.parse(raw)
        } catch(e) {}

        if (!fileData) {
             try {
                  // 2. Try fallback text format
                  const raw2 = dt && typeof dt.getData === 'function' ? dt.getData('text/checkba-file-json') : ''
                  if (raw2) fileData = JSON.parse(raw2)
             } catch(e) {}
        }

        // 3. Try global fallback (WebView/Browser safe)
        //    **消费即清**：不清的话下一次落空的 drop 会捡到上一个文件，用户拖了别的东西
        //    却看见「已添加: 上一个文件」（实测复现，dev-board#779 K6 ①）。同
        //    FileTree.vue / LibreOfficeEditor.vue 两处既有消费点的写法。
        if (!fileData && typeof document !== 'undefined' && document.__checkbaDraggedFile) {
             fileData = { ...document.__checkbaDraggedFile }
             document.__checkbaDraggedFile = null // Consume
        }

        if (fileData) {
             this.finishInternalFileDragOnAiDrop()
             // 跨案件并排防泄密（双向对称拦截）：副栏案件 B 生成的文件卡片严禁拖入主栏案件 A 对话上下文
             const sourcePid = fileData.projectId ?? fileData.workspaceProjectId ?? null
             if (sourcePid != null && String(sourcePid) !== '' && this.projectId != null && String(sourcePid) !== String(this.projectId)) {
                  uni.showToast({ title: this.$t('workbench.firm.dropOtherMatter', { name: this.projectName || '' }), icon: 'none' })
                  return
             }
             this.addDraggedFileToAiContext({
                 id: fileData.fileId || fileData.id,
                 name: fileData.name || fileData.fileName,
                 fileType: fileData.fileType,
                 wpsFileId: fileData.wpsFileId,
                 isDir: fileData.fileType === 'folder' || fileData.isDir
             }, { chat })
             return
        }

        // 4. 本机文件（Finder / 资源管理器 / 微信）拖进对话区（dev-board#779 K6 ③）。
        //    应用内三种格式都落空才轮到这里。dataTransfer 要从正在派发的原生事件上取
        //    （uni-h5 重建 <view> 事件对象时把 drag 系字段全丢了，utils/fileTreeExternalDrop.js）。
        const dropped = captureDroppedFiles(dt, host.fs)
        if (dropped.length) {
             if (chat && chat.uploadLocalFilesAndAddContext) {
                 // 落点固定项目根目录（工作台没有「当前文件夹」这个概念），先把落点说清楚
                 uni.showToast({ title: this.$t('workbench.dragUploadingToRoot'), icon: 'none' })
                 chat.uploadLocalFilesAndAddContext(dropped, dt)
             }
             return
        }

        uni.showToast({ title: this.$t(isExternalFileDrag(dt) ? 'fileTree.importDropUnreadable' : 'workbench.dragUnsupported'), icon: 'none' })
    },
    /** 把一份项目文件挂进 AI 上下文（文件树、暂存区、编辑器标签三种来源共用） */
    addDraggedFileToAiContext(file, opts = {}) {
        if (!file || !file.id) return false

        const chat = opts.chat || this.$refs.chatInterface
        if (chat && chat.addFile(file) === false) return false

        // Note: Visual tag display is now handled within ChatInterface
        if (!opts.silent) uni.showToast({ title: this.$t('workbench.fileAdded', { name: file.name }), icon: 'none' })
        return true
    },
    /** 拖进并排开着的另一个案件的对话：只收电脑里的文件，这个案件的（文件树、标签、插件）一律不收 */
    dropOnOtherMatter(e, chat, matter) {
        e?.preventDefault?.()
        if (this.draggingRailKey || this.draggingPanelKey) return
        const dt = nativeDataTransfer(e) || (e && e.dataTransfer) || null
        const internal = !!this.draggingTab || !!document.__checkbaDraggedFile || !isExternalFileDrag(dt)
        if (this.draggingTab) this.onTabDragEnd()
        document.__checkbaDraggedFile = null
        this.finishInternalFileDragOnAiDrop()
        const dropped = internal ? [] : captureDroppedFiles(dt, host.fs)
        if (dropped.length) return chat?.uploadLocalFilesAndAddContext(dropped, dt)
        uni.showToast({ title: internal ? this.$t('workbench.firm.dropOtherMatter', { name: matter.name }) : this.$t('fileTree.importDropUnreadable'), icon: 'none' })
    },
    /**
     * 文件树右键「加入 AI 对话」（dev-board#794 K15 ②）。
     * 与拖拽不同的是 AI 面板此刻可能根本没开：先 resolveChatInterface 把面板拉出来
     * 并切回对话页签，否则 $refs.chatInterface 不在，点了没有任何反应。
     */
    // 多选右键时 item 是数组（v0.49.0 BUG-73）：逐个挂进上下文，只弹一条「已加入 N 个文件」
    async onAddFileToAiContext(item) {
        const list = (Array.isArray(item) ? item : [item]).filter(it => it && it.id)
        if (!list.length) return
        const chat = await this.resolveChatInterface()
        if (!chat) return
        const multi = Array.isArray(item) && list.length > 1
        let count = 0
        list.forEach(it => {
            const ok = this.addDraggedFileToAiContext({
                id: it.id,
                name: it.name,
                fileType: it.fileType,
                wpsFileId: it.wpsFileId,
                isDir: !!(it.isFolder || it.isDir),
            }, { silent: multi })
            if (ok) count++
        })
        if (multi && count > 0) {
            uni.showToast({ title: this.$t('workbench.filesAdded', { count }, count), icon: 'none' })
        }
    },
    /** 已打开的标签（两侧窗格）按 id 查一条；id 统一按字符串比较 */
    findOpenTab(fileId) {
        const key = String(fileId)
        return this.leftFiles.find(f => String(f.id) === key)
            || this.rightFiles.find(f => String(f.id) === key)
            || null
    },
    /** 这次外部拖拽里有没有目录条目（dragover 阶段读不到，只有 drop 时可用） */
    droppedEntriesHaveDirectory(dt) {
        if (!dt || !dt.items) return false
        for (const item of Array.from(dt.items)) {
            if (!item || item.kind !== 'file' || typeof item.webkitGetAsEntry !== 'function') continue
            try {
                const entry = item.webkitGetAsEntry()
                if (entry && entry.isDirectory) return true
            } catch (err) { /* 拿不到就当文件处理，后端会拒空文件 */ }
        }
        return false
    },
    removeContextFile(index) {
        this.manualContextFiles.splice(index, 1)
    },
    removeAttachment(index) {
        this.pastedImages.splice(index, 1)
    },
    // --- Rich Input Support ---
    focusRichInput(e) {
      if (e && e.target && (e.target.classList.contains('attachment-remove') || e.target.tagName === 'IMAGE')) return
      if(this.$refs.aiRichInput) this.$refs.aiRichInput.focus()
    },
    onRichInput(e) {
       // Sync text
       const el = e.target
       this.aiInput = el.innerText
    },
    // Paste Handler
    handleRichPaste(e) {
       // Check for clipboard items (images)
       const items = (e.clipboardData || e.originalEvent.clipboardData).items
       let hasImage = false
       for (let i = 0; i < items.length; i++) {
          if (items[i].type.indexOf('image') !== -1) {
              const file = items[i].getAsFile()
              if (file) {
                 hasImage = true
                 e.preventDefault() // Stop default paste (img tag)

                 // Read file to create preview
                 const reader = new FileReader()
                 reader.onload = (evt) => {
                     // Add to pastedImages
                     this.pastedImages.push({
                         file: file, // Keep blob for sending
                         path: evt.target.result // Base64 for preview
                     })
                 }
                 reader.readAsDataURL(file)
              }
          }
       }
       // If mixed content (text + image), usually only one "paste" event fires for the primary data.
       // If no image found, let default text paste handle it.
    },
    getContextColor(type) {
       const t = (type || '').toLowerCase()
       // Colors from FileTree
       const colors = {
          word: '#7E94B3',
          doc: '#7E94B3',
          docx: '#7E94B3',

          ppt: '#B38F7E',
          pptx: '#B38F7E',

          pdf: '#B37E7E',

          excel: '#5CA67D',
          xls: '#5CA67D',
          xlsx: '#5CA67D',

          image: '#7EABB3',
          png: '#7EABB3',
          jpg: '#7EABB3',
          jpeg: '#7EABB3',

          video: '#947EB3',
          mp4: '#947EB3',

          audio: '#B3B37E',
          mp3: '#B3B37E',

          default: 'var(--awd-text-2)'
       }
       return colors[t] || colors.default
    },
    insertContextTag(file) {
       if (!this.$refs.aiRichInput) return

       const color = this.getContextColor(file.fileType)
       // Style: Italic, Serif-ish, small font, custom background (light version of color)
       // Using style string directly for contenteditable safety
       // Converting hex to rgba for background (simple approx or just use heavy opacity)
       // Actually simpler: Use the color as text color, and a very light background.
       // Let's use opacity 0.1 for bg

       // Hex to RGB helper (inline simplification)
       let r=0,g=0,b=0
       if(color.length === 7) {
           r = parseInt(color.slice(1,3), 16)
           g = parseInt(color.slice(3,5), 16)
           b = parseInt(color.slice(5,7), 16)
       }
       const bg = `rgba(${r},${g},${b},0.1)`

       // Truncate filename to max 10 characters
       const maxLen = 10
       const displayName = file.name.length > maxLen
           ? file.name.substring(0, maxLen) + '...'
           : file.name

       // Use the brand colors for the tag
       const tagHtml = `<span class="ai-tag" contenteditable="false" data-file-id="${file.id || file.fileId}" data-full-name="${file.name}" title="${file.name}" style="background: linear-gradient(135deg, var(--awd-accent) 0%, #2D7A52 100%); color: #FFFFFF; font-size: 11px; font-weight: 500; padding: 2px 8px; border-radius: 4px; box-shadow: 0 1px 3px rgba(46, 90, 80,0.2);">@${displayName}</span>&nbsp;`


       const sel = window.getSelection()
       if (sel.rangeCount > 0) {
           const range = sel.getRangeAt(0)
           // Check if range is inside our input
           if (this.$refs.aiRichInput.contains(range.commonAncestorContainer)) {
               range.deleteContents()
               const fragment = range.createContextualFragment(tagHtml)
               range.insertNode(fragment)
               range.collapse(false) // Move cursor after
           } else {
               // Append to end
               this.$refs.aiRichInput.innerHTML += tagHtml
           }
       } else {
           this.$refs.aiRichInput.innerHTML += tagHtml
       }
       // Update text model
       this.aiInput = this.$refs.aiRichInput.innerText
    },
    clearRichInput() {
       if (this.$refs.aiRichInput) {
           this.$refs.aiRichInput.innerHTML = ''
           this.aiInput = ''
       }
       this.pastedImages = [] // Clear images too
    },
    // dev-board#2055 S2a: launched shell-first, the backend may still be starting. Draw the last known rail, and when
    // the shared wait settles either run the identity check the launch page used to run, or fall back to the launch
    // failure page exactly as before. Requests made meanwhile are held by the desktop request gate, not failed.
    startShellFirst() {
      this.cachedRailPlugins = loadRailPluginCache(uniStorage, (item) => ({
        ...item,
        avatarUrl: typeof getPluginAvatarUrl === 'function' ? getPluginAvatarUrl(item.pluginId) : null,
        svgPaths: typeof getPluginRailSvgPaths === 'function' ? getPluginRailSvgPaths(item.pluginId) : null,
      }))
      const wait = backendWait()
      if (!wait) return
      this.backendStarting = true
      this._shellSlowTimer = setTimeout(() => { if (this.backendStarting) this.shellSlowStart = true }, SHELL_SLOW_START_MS)
      wait.then(async (status) => {
        this.backendStarting = false
        clearTimeout(this._shellSlowTimer)
        this.shellSlowStart = false
        if (!status) { this.leaveWorkbench('/pages/launch/launch?failed=1'); return }
        try {
          const identity = await getLocalIdentityStatus()
          if (identity && identity.needsSelection) this.leaveWorkbench('/pages/identity/identity')
        } catch (e) {
          console.warn('查询本机工作区状态失败（忽略）:', e && e.message)
        }
      })
    },
    // A cached rail item is inert: its click waits here and replays only if the live list confirms the plugin.
    replayPendingRailTap() {
      const key = this.pendingRailKey
      this.pendingRailKey = null
      if (key && this.dynamicPlugins.some(p => p.key === key)) this.onRailBtnTap(key)
    },
    async loadDynamicPlugins() {
      const loadSeq = (this._dynamicPluginsLoadSeq || 0) + 1
      this._dynamicPluginsLoadSeq = loadSeq
      try {
        const res = await getPlugins()
        // /api/plugins/list 裸返回数组（无 {code,data} 信封，request() 原样透传）；
        // 只认 res.data 会让这里恒为空 = 装了的插件永远不出现在 rail 上，
        // 与下面 loadEnabledSkills 修过的是同一个坑
        const list = Array.isArray(res) ? res : ((res && res.data) || null)
        if (loadSeq !== this._dynamicPluginsLoadSeq) return
        if (Array.isArray(list)) {
          // 迁移为插件的内置面板沿用已有翻译；第三方插件保留 manifest 自定义名称。
          const migratedLabelKeys = new Map([
            ['search', 'config.sidebar.search'],
            ['voice', 'config.sidebar.voice'],
            ['desensitize', 'config.sidebar.desensitize'],
            ['litigation-visual', 'config.sidebar.litigationVisual'],
            ['calendar', 'calendar.railSchedule'],
            ['favorites', 'config.tools.favorites'],
            ['clipboard', 'config.tools.clipboard'],
            ['insight', 'insight.title'],
            ['tencent-meeting', 'workbench.pluginLabels.tencentMeeting'],
            ['baoqingtian', 'workbench.pluginLabels.baoqingtian'],
            ['dpia-workbench', 'workbench.pluginLabels.dpiaWorkbench'],
            ['lawfirm-management', 'workbench.pluginLabels.lawfirmManagement'],
            ['project-im', 'workbench.pluginLabels.projectIm'],
          ])
          // list 同时包含停用、封禁和版本不兼容项；rail 只显示当前可用的插件。
          // 请求世代防止安装时的旧响应在禁用/卸载后迟到，把入口重新加回来。
          this.dynamicPlugins = list.filter(p => p && p.enabled === true && !p.revokedReason && !p.incompatibleReason).map(p => {
            const frontendEntry = resolvePluginEntryUrl(p.id, p.frontendEntry)
            const views = pluginViews(p, resolvePluginEntryUrl)
            const labelKey = migratedLabelKeys.get(p.id)
            const translatedLabel = labelKey && typeof this.$t === 'function' ? this.$t(labelKey) : ''
            return {
              key: `plugin-${p.id}`,
              // 左栏面板 key 是 plugin-<id>，桥要的是原始 id（握手上下文 + KV 分区键），
              // 两者别混用
              pluginId: p.id,
              version: p.version,
              labelKey: labelKey || '',
              rawName: p.name || '',
              label: (translatedLabel && translatedLabel !== labelKey)
                ? translatedLabel
                : (p.name || (typeof this.$t === 'function' ? this.$t('workbench.pluginFallbackName') : '插件')),
              // registry 的 icon 字段是 emoji（全站禁 emoji，一律不当图片渲染），
              // 且 /static/plugin_default.png 并不存在（会 404 成 HTML=破图）。所以
              // 纯工具/skill 插件不给位图，改由 rail 用统一的 SVG 兜底（见模板 svgFallback）。
              icon: null,
              activeIcon: null,
              avatarUrl: (typeof getPluginAvatarUrl === 'function' ? getPluginAvatarUrl(p.id) : null) || (typeof resolvePluginIconUrl === 'function' ? resolvePluginIconUrl(p.id, p.icon) : null),
              svgPaths: typeof getPluginRailSvgPaths === 'function' ? getPluginRailSvgPaths(p.id) : null,
              isDynamic: true,
              // 有真正的前端入口才走 iframe（PluginPane）；纯工具/skill 插件走宿主渲染的
              // 启动面板（PluginGuidePane）——否则点开只有一句「未配置入口地址」。
              hasFrontend: !!(views.find(view => view.placement === 'workspace')?.url || frontendEntry),
              hasDeclaredViews: Array.isArray(p?.contributes?.views),
              legacyThemeGallery: isLegacyThemeGallery(p),
              views,
              sidebarView: views.find(view => view.placement === 'sidebar') || null,
              workspaceView: views.find(view => view.placement === 'workspace') || null,
              description: p.description || '',
              tools: Array.isArray(p.tools) ? p.tools : [],
              guide: p.guide || null,
              triggers: Array.isArray(p.triggers) ? p.triggers : [],
              // manifest.permissions：PluginPane 的桥按它逐调用裁剪能力
              permissions: p.permissions || [],
              // 本机 dev 免签直装标记（规范 v2.7）：实验 API（x- 前缀桥方法）只对它开放
              devInstalled: !!p.devInstalled,
              // web/ 相对路径映射成后端静态服务地址；绝对 URL 原样保留（旧形态）
              frontendEntry
            }
          })
          const firstList = !this.dynamicPluginsLoaded
          this.dynamicPluginsLoaded = true
          this.cachedRailPlugins = []
          saveRailPluginCache(uniStorage, this.dynamicPlugins)
          this.reconcilePluginTabs()
          if (this.pendingCalendarOpen) { const pending = this.pendingCalendarOpen; this.pendingCalendarOpen = null; this.openCalendarTab(pending) }
          if (this.pendingPluginWorkspace) { const pending = this.pendingPluginWorkspace; this.pendingPluginWorkspace = null; this.openPluginTab(pending) }
          this.normalizeDockSelections?.()
          if (this.leftPaneKey?.startsWith('plugin-') && !this.activeDynamicPlugin) {
            this.leftPaneKey = this.hasNamedProject ? 'files' : NO_PROJECT_DEFAULT_PANE
            if (!this.leftPaneKey) this.sidebarCollapsed = true
          }
          // 外壳模型（dev-board#2055）：插件清单到了才认得出哪些标签是插件上下文，这里对齐一次 rail 与左栏。
          // 只在第一份清单时对齐：之后的重载（市场装技能、检查更新）没换标签，左栏留在用户放的地方（dev-board#2184）
          if (!this.lastCorePaneKey && this.hasNamedProject && !this.isClientView) this.lastCorePaneKey = 'files'
          if (firstList) this.syncShellToActiveTab?.()
          this.replayPendingRailTap?.()
          console.log('Dynamic plugins loaded:', this.dynamicPlugins)
        }
      } catch (e) {
        console.error('Failed to load dynamic plugins:', e)
        // Never leave unconfirmed cached items on the rail.
        this.cachedRailPlugins = []
        this.pendingRailKey = null
      }
    },

    getTabDisplayName(file) {
      if (!file) return ''
      if (typeof this.$t === 'function') {
        const pluginLabelById = new Map((this.dynamicPlugins || []).map(p => [p.pluginId, (p.labelKey && this.$t(p.labelKey)) || p.label]))
        const localized = resolveLocalizedTabName(file, (k, p) => (p === undefined ? this.$t(k) : this.$t(k, p)), pluginLabelById)
        if (localized) return localized
      }
      return file.name || ''
    },

    resolveBuiltinPluginName(pluginId) {
      const key = pluginId ? BUILTIN_PLUGIN_LABEL_KEYS[pluginId] : ''
      if (!key || typeof this.$t !== 'function') return ''
      const val = this.$t(key)
      return val && val !== key ? val : ''
    },

    onMarketDetailTitleChange(tab, nextTitle) {
      if (!tab || !nextTitle) return
      const trimmed = String(nextTitle).trim()
      if (!trimmed || tab.name === trimmed) return
      tab.name = trimmed
      if (tab.marketSpec && typeof tab.marketSpec === 'object') {
        tab.marketSpec = { ...tab.marketSpec, name: trimmed }
      }
      this.updateWindowTitle()
      this.scheduleTabSnapshotSave?.()
    },

    refreshLocalizedLabels() {
      if (typeof this.$t !== 'function') return
      this.nameAssistants()
      if (!this.currentUser || !this.currentUser.displayName) {
        this.userDisplayName = this.$t('workbench.defaultUserName')
      }
      if (Array.isArray(this.dynamicPlugins) && this.dynamicPlugins.length) {
        this.dynamicPlugins = this.dynamicPlugins.map(p => {
          if (!p) return p
          const translated = p.labelKey ? this.$t(p.labelKey) : ''
          const nextLabel = (translated && translated !== p.labelKey)
            ? translated
            : (p.rawName || p.label || this.$t('workbench.pluginFallbackName'))
          return nextLabel === p.label ? p : { ...p, label: nextLabel }
        })
      }
      const pluginLabelById = new Map((this.dynamicPlugins || []).map(p => [p.pluginId, (p.labelKey && this.$t(p.labelKey)) || p.label]))
      const translate = (k, p) => (p === undefined ? this.$t(k) : this.$t(k, p))
      let changed = false
      for (const tab of [...(this.leftFiles || []), ...(this.rightFiles || [])]) {
        if (!tab || !tab.tabType) continue
        const nextName = resolveLocalizedTabName(tab, translate, pluginLabelById)
        if (nextName && tab.name !== nextName) {
          tab.name = nextName
          changed = true
        }
        if (tab.tabType === 'version-text-diff' && tab.versionSpec && !tab.versionSpec.customLabels) {
          tab.versionSpec.oldLabel = this.$t('workbenchOps.previousVersion')
          tab.versionSpec.newLabel = this.$t('workbenchOps.currentVersion')
        }
      }
      this.updateWindowTitle?.()
      if (changed) this.scheduleTabSnapshotSave?.()
    },

    async handleOpenLawFirmPlugin(opts = {}) {
      await this.loadDynamicPlugins()
      // 全所工作台（C18b）：有没有项目都开中栏工作区；没有项目时 projectId 为空，收案不挂项目
      this.openPluginTab('lawfirm-management')
      if (opts && opts.tab) {
        setTimeout(() => {
          uni.$emit('awd:lawfirm-tab', { tab: opts.tab, ...(opts.recordId ? { recordId: opts.recordId } : {}) })
        }, 120)
      }
    },

    async onPluginQuickAction(payload = {}) {
      if (payload.pluginId) {
        this.openPluginTab(payload.pluginId)
      }
      if (payload.command) {
        setTimeout(() => {
          uni.$emit('awd:plugin-sidebar-command', payload)
        }, 80)
      }
      if (payload.aiPrompt && !this.isClientView) {
        this.showAiPanel = true
        this.aiPanelMounted = true
        this.$nextTick(() => {
          if (this.$refs.chatInterface && typeof this.$refs.chatInterface.setInputText === 'function') {
            this.$refs.chatInterface.setInputText(payload.aiPrompt)
          }
        })
      }
      if (payload.prompt) return this.onPluginChatPrompt(payload)
    },

    // 拉「哪些 skill 是启用的」，供左栏插件位过滤（诉讼可视化默认不安装，装了才显示）。
    // 失败时保持 null = 不过滤：把已装功能藏起来的代价，远大于多显示一个入口。
    async loadEnabledSkills() {
      try {
        const res = await getSkills()
        // /api/skills/list 裸返回数组（无 {code,data} 信封，request() 原样透传）；
        // 旧写法只认 res.data，导致这里恒为空数组 = requiresSkill 门控入口装了也不出现
        const list = Array.isArray(res) ? res : ((res && res.data) || [])
        if (!Array.isArray(list)) return
        this.enabledSkillIds = list.filter(s => s && s.enabled).map(s => s.id)
      } catch (e) {
        console.warn('拉取已启用 skill 失败，左栏不做过滤:', e)
      }
    },

    // --- AI 对话 ---
    // 注：旧面板的 initAiModel / toggleModelDropdown / switchModel 已移除。
    // switchModel 模板零引用，所以它写的 activeAiProvider 这个 storage 键
    // 从来没被真正写入过，无历史数据需要迁移。
    scrollToBottom() {
      this.scrollTop = this.scrollTop + 1 // trigger value change for watcher if needed?
      // Actually uni-app scroll-top works better when set to a large value
      this.$nextTick(() => {
        this.scrollTop = 99999
      })
    },

    // --- AI 导出为 Word ---
    /** matter：并排开着的另一个案件的对话，导出到它自己的案件里 */
    async openExportDialog(message, conversationId, matter = null) {
      if (!this.projectId) {
        uni.showToast({ title: this.$t('workbench.projectNotReady'), icon: 'none' })
        return
      }
      if (!message || !message.content) {
        uni.showToast({ title: this.$t('workbench.noExportContent'), icon: 'none' })
        return
      }
      this.exportSourceMessage = { content: message.content, conversationId, matter }
      // 默认文件名：项目名 + 时间
      const baseName = (matter || this.project).name || this.$t('workbench.aiReplyBaseName')
      const ts = new Date()
      const pad = n => (n < 10 ? `0${n}` : `${n}`)
      const defaultName = `${baseName}-${ts.getFullYear()}${pad(
        ts.getMonth() + 1
      )}${pad(ts.getDate())}`
      this.exportFileName = `${defaultName}.docx`
      this.exportTargetParentId = null
      this.exportFolderTree = []
      this.showExportDialog = true

      try {
        const allFiles = await getProjectFiles(matter ? matter.id : this.projectId, null, true)
        this.exportFolderTree = this.buildExportFolderTree(allFiles || [])
      } catch (e) {
        console.error('加载文件夹列表失败', e)
        uni.showToast({ title: this.$t('workbench.loadFoldersFailed'), icon: 'none' })
      }
    },

    buildExportFolderTree(allFiles) {
      if (!Array.isArray(allFiles) || !allFiles.length) return []
      // 系统文件夹（暂存区等）和它底下的一切不给选：文件树里也是隐藏的（patrol 1202-1550）
      const hidden = new Set(allFiles.filter(f => f && f.isFolder && HIDDEN_SYSTEM_FOLDER_NAMES.has(f.name)).map(f => f.id))
      for (let grew = hidden.size > 0; grew;) {
        grew = false
        for (const f of allFiles) if (f && f.isFolder && !hidden.has(f.id) && hidden.has(f.parentId)) { hidden.add(f.id); grew = true }
      }
      const folders = allFiles.filter(f => f && f.isFolder && !hidden.has(f.id))
      if (!folders.length) return []

      const map = new Map()
      // Init map
      folders.forEach(f => {
        const isRoot = !f.parentId
        map.set(f.id, {
          ...f,
          children: [],
          level: 0,
          expanded: isRoot // Default: Root expanded, others collapsed
        })
      })

      const roots = []
      // Build hierarchy
      folders.forEach(f => {
        const node = map.get(f.id)
        if (node.parentId != null && map.has(node.parentId)) {
          map.get(node.parentId).children.push(node)
        } else {
          roots.push(node)
        }
      })

      // Flatten for v-for
      const result = []
      const traverse = (nodes, level) => {
        if (!Array.isArray(nodes)) return
        nodes
          .slice()
          .sort((a, b) => (a.name || '').localeCompare(b.name || '', 'zh-CN', { numeric: true }))
          .forEach(node => {
            node.level = level
            result.push(node)
            if (node.children && node.children.length) {
              traverse(node.children, level + 1)
            }
          })
      }

      traverse(roots, 0)
      return result
    },

    toggleExportFolder(folder) {
        if (!folder) return
        folder.expanded = !folder.expanded
        this.$forceUpdate()
    },

    isFolderVisible(folder) {
        if (!folder) return false
        if (!this.screenshotFolderTree || !this.screenshotFolderTree.length) return true

        let parentId = folder.parentId
        while (parentId) {
            const parent = this.screenshotFolderTree.find(f => f.id === parentId)
            if (!parent) return true
            if (!parent.expanded) return false
            parentId = parent.parentId
        }
        return true
    },

    selectExportFolder(folderId) {
      this.exportTargetParentId = folderId
    },

    closeExportDialog() {
      if (this.exportLoading) return
      this.showExportDialog = false
      this.exportSourceMessage = null
    },

    async confirmExportWord() {
      if (!this.projectId || !this.exportSourceMessage) {
        uni.showToast({ title: this.$t('workbench.projectNotReady'), icon: 'none' })
        return
      }
      let name = (this.exportFileName || '').trim()
      if (!name) {
        uni.showToast({ title: this.$t('workbench.enterFileName'), icon: 'none' })
        return
      }
      if (!/\.docx$/i.test(name)) {
        name = `${name}.docx`
      }
      const matter = this.exportSourceMessage.matter
      const projectId = matter ? Number(matter.id) : this.projectId
      const parentId = this.exportTargetParentId

      this.exportLoading = true
      try {
        // 第一次先问要不要带「AI生成内容」（dev-board#3062）；加不加由后端按记下的回答决定
        await visibleLabelFor(this.exportSourceMessage.conversationId)
        const createdFile = await exportAiDocx({
          projectId,
          parentId,
          fileName: name,
          markdown: this.exportSourceMessage.content,
          conversationId: this.exportSourceMessage.conversationId
        })

        this.showExportDialog = false
        this.exportSourceMessage = null
        // 别的案件的文件不在这里打开
        if (matter) {
          uni.showToast({ title: this.$t('workbench.firm.exportedTo', { name: matter.name }), icon: 'none' })
          return
        }

        // 刷新文件树
        if (this.$refs.fileTree && this.$refs.fileTree.loadFiles) {
          this.$refs.fileTree.loadFiles()
        }

        // 打开到当前聚焦窗格
        if (createdFile) {
          this.openFile(createdFile)
        }
        uni.showToast({ title: this.$t('workbench.docGenerated'), icon: 'none' })
      } catch (e) {
        console.error('导出 Word 失败', e)
        uni.showToast({ title: errorText(e, this.$t('workbench.exportFailed')), icon: 'none' })
      } finally {
        this.exportLoading = false
      }
    },
    // --- AI Header Actions ---
    openConvMenu(chat, evt) {
      const native = typeof window !== 'undefined' ? window.event : null
      const rawX = (evt && Number(evt.clientX)) || (native && Number(native.clientX)) || 0
      const rawY = (evt && Number(evt.clientY)) || (native && Number(native.clientY)) || 0
      const vw = typeof window !== 'undefined' ? window.innerWidth : 0
      const vh = typeof window !== 'undefined' ? window.innerHeight : 0
      // 菜单 fixed 定位：贴右 / 下边缘时往里收，免得被顶出屏外
      const x = vw ? Math.min(rawX, Math.max(0, vw - 168)) : rawX
      const y = vh ? Math.min(rawY, Math.max(0, vh - 120)) : rawY
      this.convMenu = { visible: true, chat, x, y }
    },
    closeConvMenu() {
      if (this.convMenu.visible) this.convMenu = { visible: false, chat: null, x: 0, y: 0 }
    },
    runConvMenu(action) {
      const chat = this.convMenu.chat
      this.closeConvMenu()
      if (!chat) return
      if (action === 'rename') this.beginRenameConversation(chat)
      else if (action === 'pin') this.togglePinConversation(chat)
      else if (action === 'delete') this.confirmDeleteConversation(chat)
    },
    toggleHistoryDrawer() {
        this.showAssignmentsDrawer = false
        this.showHistoryDrawer = !this.showHistoryDrawer
        if (this.showHistoryDrawer) {
            this.fetchChatHistory()
        }
    },
    toggleAssignmentsDrawer() {
      this.showHistoryDrawer = false
      this.showAssignmentsDrawer = !this.showAssignmentsDrawer
    },
    startAssignmentInChat() {
      this.showAssignmentsDrawer = false
      this.$nextTick(() => {
        const chat = this.$refs && this.$refs.chatInterface
        if (chat && typeof chat.focusComposer === 'function') chat.focusComposer()
      })
    },
    onChatConversationChanged(id) {
      // 正在打开某一条：对话框刚挂上时报的「没有对话」不能把它冲掉
      if (this._chatOpening) return
      this.currentConversationId = id || null
    },
    startNewChat() {
      this.cancelRestartRecovery()
      this.cancelChatOpening()
      this.loadingHistory = false
      this.aiMessages = []
      this.currentConversationId = null
      this.pluginReadOnlySource = null // 新对话必然可写，清掉插件只读态
      this.scrollToBottom()
      this.aiContextPreview = null
      // Retain current assistant/model settings? Yes.
      this.showHistoryDrawer = false // Close drawer if open
    },

    handleOpenCreateVariable() {
      if (this.$refs.variablePanel) this.$refs.variablePanel.openCreateModal()
    },
    handleSyncVariable() {
      if (this.$refs.variablePanel) this.$refs.variablePanel.syncDocument()
    },
    async fetchChatHistory(quiet = false) {
      if (!this.projectId) return
      if (!quiet) this.loadingHistory = true
      // Note: Do NOT set showHistoryDrawer = true here
      // The drawer should only open when user clicks the toggle button (toggleHistoryDrawer)
      try {
          const res = await getAiConversations(this.projectId)
          this.refreshFirmPaneTabs?.()
          // 后台任务「跑完未读」检测：上次快照 RUNNING → 本次终态，且不是当前正看的
          // 会话 → 记为未读（蓝点），点开该会话时清除
          const prevStatuses = this.convStatusSnapshot || {}
          for (const item of (res || [])) {
              const cid = item.conversationId
              if (!cid) continue
              if (prevStatuses[cid] === 'RUNNING' && item.runStatus && item.runStatus !== 'RUNNING'
                      && cid !== this.currentConversationId && !this.firmPaneOf?.(cid) && !this.unreadConversations.includes(cid)) {
                  this.unreadConversations.push(cid)
              }
          }
          this.convStatusSnapshot = Object.fromEntries((res || []).filter(i => i.conversationId).map(i => [i.conversationId, i.runStatus]))
          // Map to display format
          // Backend returns: [{conversationId, updatedAt, lastMessage, runStatus}, ...]
          // We map to: { id, title, date }
          const stripHtmlTags = (s) => {
              let out = '', inTag = false
              for (let i = 0; i < s.length; i++) {
                  const ch = s[i]
                  if (ch === '<') inTag = true
                  else if (ch === '>') inTag = false
                  else if (!inTag) out += ch
              }
              return out
          }
          this.chatHistoryList = (res || []).map(item => ({
              id: item.conversationId,
              title: item.title ? stripHtmlTags(item.title).trim() : (item.lastMessage ? (item.lastMessage.substring(0, 20) + (item.lastMessage.length > 20 ? '...' : '')) : this.$t('workbench.newConversation')),
              updatedAt: item.updatedAt,
              lastMessage: item.lastMessage ? stripHtmlTags(item.lastMessage).replace(/\s+/g, ' ').substring(0, 60) + (item.lastMessage.length > 60 ? '...' : '') : '',
              conversationId: item.conversationId,
              runStatus: item.runStatus || null,
              // 插件镜像会话来源（dev-board#298）：null=本地会话，非空=office-word 等通道值
              sourceChannel: item.sourceChannel || null,
              // 置顶（dev-board#796）：后端已把置顶项排在前面，这里只保留标记用于渲染与切换
              pinned: !!item.pinned,
              // 「从此分叉」的出身（dev-board#779 K18）：非空即渲染「分支自 <父标题>」角标。
              // 父标题由服务端解析后下发，这里原样透传——不在前端再清洗一次。
              parentConversationId: item.parentConversationId || null,
              parentTitle: item.parentTitle || null,
              unread: this.unreadConversations.includes(item.conversationId)
          }))
          // 只读态跟列表刷新对齐：深链/onLoad 会先 loadHistoryChat 后拿到列表，
          // 那时查不到 sourceChannel，这里补上（不在列表里的会话不动，避免误清）
          if (this.currentConversationId) {
              const cur = this.chatHistoryList.find(c => c.conversationId === this.currentConversationId)
              if (cur) this.pluginReadOnlySource = cur.sourceChannel || null
          }
      } catch (e) {
        console.error('Fetch history failed', e)
        if (!quiet) uni.showToast({ title: this.$t('workbench.loadHistoryFailed'), icon: 'none' })
      } finally {
        if (!quiet) this.loadingHistory = false
      }
    },

    async loadHistoryChat(chat) {
        if (!chat?.restartRecovery) this.cancelRestartRecovery()
        if (!chat || !chat.conversationId) return
        if (this._chatLeft) return false
        // 正在打开的就是它（连点了两下）：还是那一次
        if (this._chatOpening?.id === chat.conversationId) return this._chatOpening.done
        const beside = this.firmPaneWith?.(chat.conversationId)
        if (beside && this.isFirmMode && !chat.restartRecovery) {
            // 已经并排开着：看那一格，不再开第二份
            this.showHistoryDrawer = false
            this.focusFirmChat(chat.conversationId)
            return true
        }
        if (beside) this.takeFromFirmPane(beside, chat.conversationId)
        const opening = this.beginChatOpening(chat.conversationId)
        let opened = false
        this.currentConversationId = chat.conversationId
        // 插件镜像会话只读态（dev-board#298）：跟着会话走。深链只带 conversationId
        // 时从历史列表补查；两处都查不到按可写处理，fetchChatHistory 回来会再对齐。
        this.pluginReadOnlySource = chat.sourceChannel !== undefined
            ? (chat.sourceChannel || null)
            : (((this.chatHistoryList || []).find(c => c.conversationId === chat.conversationId) || {}).sourceChannel || null)
        // 点开即视为已读：清掉「后台跑完未读」蓝点
        const unreadIdx = this.unreadConversations.indexOf(chat.conversationId)
        if (unreadIdx >= 0) this.unreadConversations.splice(unreadIdx, 1)
        this.loadingHistory = true // Reuse loading state or local
        try {
            // 只取最近一页（dev-board#811 K31，审查 C-12）：跑了几十轮、带大量工具过程的
            // 会话，整条正文可以是几 MB，全量拉一次既慢又白费——更早的那些由
            // ChatInterface 向上滚动时按游标补。后端不认 limit（旧版本）时仍回裸数组，
            // loadMessages 两种形状都吃。
            const msgs = await this.withinOpeningLimit(getAiHistory({
                projectId: this.projectId,
                conversationId: chat.conversationId,
                limit: 60
            }, { signal: opening.request.signal }))
            const chatUi = await this.chatForOpening(opening)
            // 竞态防护：等的时候又点了别的（或点了新对话），丢弃这份旧响应
            if (this._chatOpening !== opening) return false
            if (!chatUi) throw new Error('chat panel not ready')
            chatUi.loadMessages(chat.conversationId, msgs)
            opened = true
            // Load metadata (file changes + token usage) for historical display
            if (typeof chatUi.loadConversationMetadata === 'function') {
                chatUi.loadConversationMetadata(chat.conversationId)
            }
            this.restoreMainDraft?.(chat.conversationId)
            this.showHistoryDrawer = false
            // 计划审阅提交前要确认切会话成功了（onPlanReviewSubmit）；其余调用方不看返回值
            return true
        } catch (e) {
            if (this._chatOpening !== opening) return false
            console.error('Load chat failed', e)
            // 没换成：标题和列表退回对话框里真正开着的那条，再点一次就是重试
            this.showOpenConversation()
            uni.showToast({ title: this.$t('workbench.loadConversationFailed'), icon: 'none' })
            return false
        } finally {
            this.endChatOpening(opening, opened)
            if (!this._chatOpening) this.loadingHistory = false
        }
    },
    /** 历史抽屉里的来源角标文案（映射唯一出处：utils/conversationSource.js）。 */
    convSourceLabel(chat) {
        return sourceChannelLabel(chat && chat.sourceChannel)
    },

    // ---- 历史下拉的行内管理：重命名 / 置顶 / 删除（dev-board#796）----
    // 三个端点后端早就有（AiChatController 的 title / pin / delete），一直缺的只是前端接线。

    beginRenameConversation(chat) {
        if (!chat || !chat.conversationId) return
        this.renamingConversationId = chat.conversationId
        this.renameDraft = chat.title || ''
    },

    /**
     * 提交重命名。confirm 与 blur 都会走到这里，所以必须自己防重入——
     * 回车触发 confirm 之后紧接着就是 blur，不拦的话同一个标题会发两遍。
     *
     * uni 的 v-model 有 100ms 节流：打完字立刻回车时 renameDraft 还是旧值，改动会整个丢掉。
     * 取值优先级与 AgentInbox.saveEdit 一致：事件自带的值 → v-model 的值。
     */
    async commitRenameConversation(chat, event) {
        if (!chat || this.renamingConversationId !== chat.conversationId) return
        const submitted = event && event.detail ? event.detail.value : undefined
        const raw = typeof submitted === 'string' ? submitted : this.renameDraft
        const title = (raw || '').trim()
        this.renamingConversationId = null
        this.renameDraft = ''
        // 没改或清空了就当取消：后端对空标题回 400，把它当成「用户想清掉标题」去报错很蠢
        if (!title || title === chat.title) return
        await this.saveConversationTitle(chat, title)
    },

    async saveConversationTitle(chat, title) {
        if (title.length > 60) {
            uni.showToast({ title: this.$t('workbench.conversationTitleTooLong'), icon: 'none' })
            return
        }
        if (this.historyActionBusy) return
        this.historyActionBusy = true
        try {
            await renameAiConversation(chat.conversationId, title)
            // 本地先落，列表刷新回来会覆盖成服务端的权威值
            chat.title = title
            await this.fetchChatHistory(true)
        } catch (e) {
            console.error('Rename conversation failed', e)
            uni.showToast({ title: errorText(e, this.$t('workbench.conversationRenameFailed')), icon: 'none' })
        } finally {
            this.historyActionBusy = false
        }
    },

    async togglePinConversation(chat) {
        if (!chat || !chat.conversationId || this.historyActionBusy) return
        const next = !chat.pinned
        this.historyActionBusy = true
        try {
            await pinAiConversation(chat.conversationId, next)
            chat.pinned = next
            // 置顶要的就是列表顺序变了，必须重拉一次（排序在后端）
            await this.fetchChatHistory(true)
        } catch (e) {
            console.error('Pin conversation failed', e)
            uni.showToast({ title: errorText(e, this.$t('workbench.conversationPinFailed')), icon: 'none' })
        } finally {
            this.historyActionBusy = false
        }
    },

    /**
     * 删除整条会话。确认框要说清删掉的是什么、留下的是什么——后端只删消息本体，
     * 这条对话里生成的文件与文档检查点都还在项目里，不写明白用户不敢点。
     * 进行中的会话后端回 409（先停再删），这里把它的中文提示原样透出。
     */
    async confirmDeleteConversation(chat) {
        if (!chat || !chat.conversationId || this.historyActionBusy) return
        const confirmed = await new Promise((resolve) => {
            uni.showModal({
                title: this.$t('workbench.conversationDeleteTitle'),
                content: this.$t('workbench.conversationDeleteConfirm', {
                    name: chat.title || this.$t('workbench.unnamedConversation')
                }),
                confirmText: this.$t('workbench.conversationDelete'),
                cancelText: this.$t('common.cancel'),
                success: (res) => resolve(!!res.confirm),
                fail: () => resolve(false)
            })
        })
        if (!confirmed) return
        this.historyActionBusy = true
        try {
            await deleteAiConversation(chat.conversationId)
            // 删的是正在打开、还没换上来的那条：不再打开它，退回对话框里真正开着的
            if (this._chatOpening?.id === chat.conversationId) {
                this.cancelChatOpening()
                this.showOpenConversation()
            }
            const beside = this.firmPaneWith?.(chat.conversationId)
            if (beside) this.takeFromFirmPane(beside, chat.conversationId)
            // 新建对话的 ID 由 ChatInterface 持有，宿主只在加载历史时更新自己的 ID。
            // 删除成功后立即读取当前面板，先清理再刷新列表，避免刷新期间切换的新会话被清空。
            const activeId = this.$refs.chatInterface
                ? this.$refs.chatInterface.currentConversationId
                : this.currentConversationId
            const wasCurrent = activeId === chat.conversationId
            // 删掉的正是面板里开着的那条：留在原地会是一个指向已不存在会话的空壳，
            // 再发一条消息还会把它复活。回到空会话。
            if (wasCurrent) {
                this.startNewChat()
                if (this.$refs.chatInterface && typeof this.$refs.chatInterface.startNewChat === 'function') {
                    this.$refs.chatInterface.startNewChat()
                }
            }
            await this.fetchChatHistory(true)
        } catch (e) {
            console.error('Delete conversation failed', e)
            uni.showToast({ title: errorText(e, this.$t('workbench.conversationDeleteFailed')), icon: 'none' })
        } finally {
            this.historyActionBusy = false
        }
    },
    /**
     * 「分支自 <父标题>」角标（dev-board#779 K18）。父标题由服务端解析后随列表下发
     * （前端不许再清洗一次，仓里已经有两套并行漂移的正则）；父会话还没起标题时
     * 只说「分支」——绝不拿父会话的正文当标题显示。
     */
    convBranchLabel(chat) {
        const parentTitle = chat && chat.parentTitle
        return parentTitle
            ? this.$t('workbench.branchedFrom', { title: parentTitle })
            : this.$t('workbench.branchedFromUnknown')
    },
    /**
     * 插件镜像会话「另起分支继续」（dev-board#298）：把当前只读会话复制成一条
     * 可写本地会话，切过去并解除只读。ChatInterface 的 readonly-bar 按钮触发。
     */
    async forkPluginConversation(pane = null) {
        const sourceId = pane ? pane.conversationId : this.currentConversationId
        if (!sourceId || this.forkingConversation) return
        this.forkingConversation = true
        try {
            const data = await forkAiConversation(sourceId)
            const newId = data && data.conversationId
            if (!newId) throw new Error(this.$t('workbench.forkConversationFailed'))
            // 先刷历史列表（quiet），loadHistoryChat 会从列表查新会话的
            // sourceChannel（本地分支为 null）从而解除只读
            if (!pane?.matter) await this.fetchChatHistory(true)
            // 用户等 fork 的间隙切走了会话就不抢占（同 loadHistoryChat 的竞态口径）
            if ((pane ? pane.conversationId : this.currentConversationId) !== sourceId) return
            if (pane) return this.setFirmPaneBranch(pane, newId)
            await this.loadHistoryChat({ conversationId: newId })
        } catch (e) {
            console.error('Fork conversation failed', e)
            uni.showToast({ title: errorText(e, this.$t('workbench.forkConversationFailed')), icon: 'none' })
        } finally {
            this.forkingConversation = false
        }
    },
    /**
     * 从此分叉（dev-board#779 K18，审查 D-06/F4）：把源会话「到这条消息为止」复制成
     * 一条新会话并切过去。<b>原会话一个字都不动</b>——这正是它与回退的全部区别，
     * 所以不弹确认框、也不需要任何补救。
     *
     * 切换那一段刻意与 forkPluginConversation 同一条路（先 quiet 刷历史列表，
     * 再 loadHistoryChat），列表里要先有这条新会话，loadHistoryChat 才查得到它的
     * sourceChannel（本地分支恒为 null，即可写）。
     */
    async branchConversationFromMessage(payload, pane = null) {
        // 源会话以 ChatInterface 报上来的为准：本页的 currentConversationId 只由
        // loadHistoryChat / startNewChat 维护，**在面板里新起的对话它一直是 null**
        // （最常见的那条路）。
        const sourceId = (payload && payload.conversationId) || this.currentConversationId
        if (!sourceId || this.forkingConversation) return
        this.forkingConversation = true
        // 竞态防护要拿同一个量前后比：本页不知道会话 id 时（上面那条注释）就没有可比的东西，
        // 此时不设防——照 forkPluginConversation 那样无条件比，会把「面板里新起的对话」
        // 这条主路完全挡死（fork 成功了、界面却不切过去）。
        const knownBefore = this.currentConversationId
        try {
            const data = await forkAiConversation(sourceId, {
                messageId: payload && payload.messageId,
                clientRequestId: payload && payload.clientRequestId
            })
            const newId = data && data.conversationId
            if (!newId) throw new Error(this.$t('chat.branchFailed', { error: this.$t('workbench.forkConversationFailed') }))
            if (!pane?.matter) await this.fetchChatHistory(true)
            // 用户等 fork 的间隙切走了会话就不抢占（同 loadHistoryChat 的竞态口径）
            if (!pane && knownBefore && this.currentConversationId !== knownBefore) return
            if (pane) this.setFirmPaneBranch(pane, newId)
            else await this.loadHistoryChat({ conversationId: newId })
            uni.showToast({ title: this.$t('chat.branchDone'), icon: 'none' })
        } catch (e) {
            console.error('Branch conversation failed', e)
            uni.showToast({
                title: this.$t('chat.branchFailed', { error: errorText(e) }),
                icon: 'none'
            })
        } finally {
            this.forkingConversation = false
        }
    },
    initializeChatViewMode(query = {}) {
      this.viewMode = this.isClientView ? 'ide' : resolveInitialViewMode({
        queryMode: query.mode,
        startupEntryMode: uni.getStorageSync(STARTUP_ENTRY_MODE_KEY),
        lastViewMode: uni.getStorageSync(VIEW_MODE_STORAGE_KEY),
        layoutDefault: this.layoutDefault?.(),
      })
    },

    handleScratchCopied() {
      this.showScratchTransfer = false
      uni.showToast({ title: this.$t('common.copied'), icon: 'success' })
    },

    async prepareScratchCopy() {
      const projectId = this.projectId
      const result = await flushDirtyEditors(this._libreRefs, [this._plainTextRefs, this._drawioRefs], { timeoutMs: 0 })
      if (result.failed || String(projectId) !== String(this.projectId) || !this.isScratchWorkspace) {
        throw new Error(this.$t(result.copyOnly ? 'editor.copyOnlyLeave' : 'version.saveBeforeCommitFailed'))
      }
    },

    async openScratchTransfer() {
      const projectId = this.projectId
      try {
        await Promise.all([this.loadChatWorkspaceFiles(), this.fetchChatHistory(true)])
        if (String(projectId) === String(this.projectId) && this.isScratchWorkspace) this.showScratchTransfer = true
      } catch (e) { uni.showToast({ title: errorText(e, this.$t('common.failed')), icon: 'none' }) }
    },

    async loadChatWorkspaceFiles() {
      const requestId = this._chatFilesRequestId = (this._chatFilesRequestId || 0) + 1
      const projectId = this.projectId
      if (!this.hasProject) {
        this.chatWorkspaceFiles = []
        return []
      }
      const res = await getProjectFiles(projectId, null, true)
      if (requestId !== this._chatFilesRequestId || String(projectId) !== String(this.projectId)) return this.chatWorkspaceFiles
      const nodes = Array.isArray(res) ? res : (res?.data || [])
      this.chatWorkspaceFiles = flattenProjectFileTree(nodes)
      this.chatWorkspaceFiles.forEach(file => this.handleFileRenamed(file))
      return this.chatWorkspaceFiles
    },

    async ensureScratchWorkspaceLoaded() {
      if (this.hasProject) return true
      if (this._scratchWorkspacePromise) return this._scratchWorkspacePromise
      this._scratchWorkspacePromise = (async () => {
        const res = await ensureScratchProject()
        const scratch = res?.data || res
        if (!scratch || !scratch.id) throw new Error(this.$t('workbench.chatMode.scratchFailed'))
        this.projectId = String(scratch.id)
        this.project = scratch
        this.projectInfoLoaded = true
        this.aiPanelMounted = true
        this.showAiPanel = true
        this.rightPaneKey = 'ai'
        await this.loadChatWorkspaceFiles()
        await this.fetchChatHistory(true)
        return true
      })()
      try {
        return await this._scratchWorkspacePromise
      } finally {
        this._scratchWorkspacePromise = null
      }
    },

    async switchViewMode(targetMode, options = {}) {
      const mode = normalizeViewMode(targetMode)
      if (mode !== 'ide' && this.isClientView) return false
      if (mode !== 'ide') {
        try {
          if (!this.hasProject) await this.ensureScratchWorkspaceLoaded()
        } catch (error) {
          uni.showToast({ title: errorText(error, this.$t('workbench.chatMode.scratchFailed')), icon: 'none' })
          return false
        }
        this.aiPanelMounted = true
        this.showAiPanel = true
        this.rightPaneKey = 'ai'
        this.viewMode = mode
        if (options.openCanvas !== undefined) this.chatCanvasOpen = Boolean(options.openCanvas)
        else this.chatCanvasOpen = hasNonWelcomeOpenTabs([...(this.leftFiles || []), ...(this.rightFiles || [])], mode)
          || (mode === 'firm' && Boolean(this.firmFilesOpen))
        if (mode === 'firm') {
          this.leaveFirmAssistant()
          this.maybeRevealQuickstartFiles()
        }
        await this.loadChatWorkspaceFiles().catch(() => {})
        await this.fetchChatHistory(true)
      } else {
        this.viewMode = 'ide'
        // 事务所里正看着助理时回工作台：右栏的案件对话照样让开
        if (this.assistantVisible) this.syncAiPanelForAssistant(true)
      }
      uni.setStorageSync(VIEW_MODE_STORAGE_KEY, mode)
      this.$nextTick(() => this.triggerWorkbenchResize?.())
      return true
    },

    async handleWelcomeStartChat(payload = {}) {
      if (this._welcomeStarting) return // 连点两次只算一次
      this._welcomeStarting = true
      try {
        await this.startChatFromWelcome(payload)
      } finally {
        this._welcomeStarting = false
      }
    },
    async startChatFromWelcome(payload) {
      const prompt = (payload && payload.prompt ? String(payload.prompt) : '').trim()
      // 问题 13：项目已打开时，欢迎页提问 =「在本项目新建对话」，不能续到项目里正在进行的那段对话
      const newChatInProject = this.hasNamedProject
      const switched = await this.switchViewMode(this.isFirmMode ? 'firm' : 'chat', { openCanvas: false })
      if (!switched) return
      const ticket = this.chatTicket()
      await this.$nextTick()
      for (let i = 0; i < 30 && !this.$refs.chatInterface?.sendQuickPrompt; i++) {
        await new Promise((resolve) => setTimeout(resolve, 100))
      }
      if (newChatInProject) {
        // 「恢复上次那段对话」也别在这之后再把旧会话拉回来
        this.restoredLastConversation = true
        this.handleChatSidebarNewChat()
      } else if (!(await this.chatTicketReady(ticket))) {
        if (prompt) this.keepUnsentPrompt(prompt)
        return
      }
      if (payload.model) this.$refs.chatInterface?.selectModel?.(payload.model)
      if (prompt) {
        this.pendingQuickChatPrompt = prompt
        const sent = this.$refs.chatInterface?.sendQuickPrompt?.(prompt)
        this.pendingQuickChatPrompt = ''
        await sent
      }
    },

    async handleWelcomeQuickCreateDoc(docType = 'docx') {
      const switched = await this.switchViewMode(this.isFirmMode ? 'firm' : 'chat', { openCanvas: true })
      if (switched) await this.handleChatSidebarCreateDoc(docType)
    },

    nextChatDocumentName(docType) {
      const ext = docType === 'md' ? '.md' : '.docx'
      const base = this.$t(docType === 'md' ? 'workbench.chatMode.untitledMarkdown' : 'workbench.chatMode.untitledDocument')
      const used = new Set(this.chatWorkspaceFiles.map((file) => String(file.name || '').toLowerCase()))
      let index = 1
      let name = `${base}${ext}`
      while (used.has(name.toLowerCase())) {
        index += 1
        name = `${base} ${index}${ext}`
      }
      return name
    },

    async handleChatSidebarCreateDoc(docType = 'docx') {
      const type = docType === 'md' ? 'md' : 'docx'
      try {
        if (!this.hasProject) await this.ensureScratchWorkspaceLoaded()
        const name = this.nextChatDocumentName(type)
        const res = await createFile(this.projectId, null, name, type, null, null)
        const createdFile = res?.data || res
        await this.loadChatWorkspaceFiles()
        if (this.$refs.fileTree?.loadFiles) await this.$refs.fileTree.loadFiles()
        if (!createdFile || !createdFile.id) throw new Error(this.$t('workbench.chatMode.createFailed'))
        this.openFile(createdFile)
        this.chatCanvasOpen = true
        this.$nextTick(() => this.triggerWorkbenchResize?.())
      } catch (error) {
        uni.showToast({ title: errorText(error, this.$t('workbench.chatMode.createFailed')), icon: 'none' })
      }
    },

    /** 事务所：从助理回到案件对话。右侧还有别的文件就露出它，没有就收起。 */
    leaveFirmAssistant() {
      if (!this.assistantVisible) return
      for (const [list, active] of [['leftFiles', 'activeFileIdLeft'], ['rightFiles', 'activeFileIdRight']]) {
        const tabs = this[list] || []
        const current = tabs.find((tab) => tab.id === this[active])
        if (!current || current.tabType !== 'assistant') continue
        const other = tabs.find((tab) => tab.tabType !== 'assistant' && tab.tabType !== 'welcome')
        this[active] = other ? other.id : null
      }
      if (!this.chatHasCanvasTabs) this.chatCanvasOpen = false
      this.$nextTick(() => this.triggerWorkbenchResize?.())
    },

    openFirmConversation({ projectId, conversationId }) {
      if (this.firmPaneWith(conversationId)) return this.focusFirmChat(conversationId)
      const front = this.firmPaneFor?.(projectId)
      if (front && String(conversationId) !== String(this.currentConversationId || '')) {
        this.leaveFirmAssistant()
        return this.pickFirmPaneTab(front, String(conversationId))
      }
      if (String(projectId) !== String(this.projectId)) {
        this.leaveWorkbench(`/pages/project-overview/project-overview?id=${projectId}&mode=firm&conversationId=${encodeURIComponent(conversationId)}`)
        return
      }
      this.leaveFirmAssistant()
      this.firmFrontKey = null
      if (String(conversationId) !== String(this.currentConversationId || '')) this.loadHistoryChat({ conversationId })
    },

    /** 空对话里换案件，写了一半的话跟着过去；null 是不带案件，直接聊 */
    async moveFirmDraft(projectId) {
      let target = projectId
      if (target == null) {
        try {
          const known = this.switcherProjects.find(isScratchProject)
          const scratch = known || await ensureScratchProject()
          target = (scratch?.data || scratch).id
        } catch (error) {
          uni.showToast({ title: errorText(error, this.$t('workbench.chatMode.scratchFailed')), icon: 'none' })
          return
        }
      }
      this.carryDraftToMatter = true
      await this.$nextTick()
      if (!(await this.startFirmChat(target))) this.carryDraftToMatter = false
    },

    startFirmChat(projectId) {
      const front = this.firmPaneFor(projectId)
      if (front) {
        this.leaveFirmAssistant()
        return this._firmPaneRefs.get(front.key)?.newChat()
      }
      if (projectId != null && String(projectId) !== String(this.projectId)) {
        return this.leaveWorkbench(`/pages/project-overview/project-overview?id=${projectId}&mode=firm&newChat=1`)
      }
      this.leaveFirmAssistant()
      this.handleChatSidebarNewChat()
      this.restoreMainDraft?.()
    },

    handleChatSidebarNewChat() {
      if (this.$refs.chatInterface?.startNewChat) this.$refs.chatInterface.startNewChat()
      else this.startNewChat()
    },

    handleChatSidebarSelectConversation(conversationId) {
      if (conversationId) this.loadHistoryChat({ conversationId })
    },

    handleChatSidebarDeleteConversation(conversationId) {
      const chat = this.chatHistoryList.find((item) => String(item.conversationId) === String(conversationId))
      if (chat) this.confirmDeleteConversation(chat)
    },

    handleAttachCrossProjectFile({ file, project }) {
      const ctxItem = buildCrossProjectContextItem(file, project)
      this.showAiPanel = true
      this.rightPaneKey = 'ai'
      this.$refs.chatInterface?.attachCrossProjectFile?.(ctxItem)
    },

    async handlePromoteScratchWorkspace() {
      if (!this.isScratchWorkspace) return
      this.showPromoteScratchModal = true
      // 预填当前对话的标题，取不到再回落项目名；不再预填「临时项目」（问题 19）
      const activeConversationId = this.$refs.chatInterface?.currentConversationId || this.currentConversationId
      const activeChat = activeConversationId ? this.chatHistoryList.find((c) => c.conversationId === activeConversationId) : null
      this.promoteScratchName = promoteScratchDefaultName({
        conversationTitle: activeChat && activeChat.title,
        projectName: this.project?.name,
        extraDefaultNames: [this.$t('workbench.chatMode.scratchTitle')],
      })
      const modal = await new Promise((resolve) => {
        uni.showModal({
          title: this.$t('workbench.chatMode.promoteTitle'),
          editable: true,
          content: this.promoteScratchName,
          placeholderText: this.$t('workbench.chatMode.promotePlaceholder'),
          success: resolve,
          fail: () => resolve({ confirm: false }),
        })
      })
      this.showPromoteScratchModal = false
      if (!modal.confirm) return
      const name = String(modal.content || '').trim()
      if (!name) {
        uni.showToast({ title: this.$t('workbench.chatMode.promotePlaceholder'), icon: 'none' })
        return
      }
      try {
        const res = await promoteScratchProject(this.projectId, { name })
        this.project = res?.data || res
        this.promoteScratchName = ''
        await this.fetchChatHistory(true)
        uni.showToast({ title: this.$t('workbench.chatMode.promoteSuccess'), icon: 'success' })
      } catch (error) {
        uni.showToast({ title: errorText(error, this.$t('workbench.chatMode.promoteFailed')), icon: 'none' })
      }
    },

    // 会话状态 → 状态点样式类。黄=等用户（暂停/待审批）、蓝=后台跑完未读、
    // 动画绿=运行中、红=出错；无任务/已读完成不打点。
    convDotClass(chat) {
        if (!chat) return ''
        if (chat.runStatus === 'RUNNING') return 'dot-running'
        if (chat.runStatus === 'PAUSED' || chat.runStatus === 'AWAITING_APPROVAL'
            || chat.runStatus === 'AWAITING_INPUT' || chat.runStatus === 'INTERRUPTED') return 'dot-attention'
        if (chat.runStatus === 'ERROR') return 'dot-error'
        if (chat.unread) return 'dot-unread'
        return ''
    },
    convStatusLabel(chat) {
        if (!chat) return ''
        if (chat.runStatus === 'RUNNING') return this.$t('workbench.statusRunning')
        if (chat.runStatus === 'PAUSED') return this.$t('workbench.statusPaused')
        if (chat.runStatus === 'INTERRUPTED') return this.$t('workbench.statusInterrupted')
        if (chat.runStatus === 'AWAITING_APPROVAL') return this.$t('workbench.statusAwaitingApproval')
        // 「待回答」必须与「待审批」分开：这是新增 AWAITING_INPUT（而不复用
        // AWAITING_APPROVAL）的全部目的——用户要能在列表上分出「AI 在问我」
        // 和「AI 要我点头」两件事
        if (chat.runStatus === 'AWAITING_INPUT') return this.$t('workbench.statusAwaitingInput')
        if (chat.runStatus === 'ERROR') return this.$t('workbench.statusError')
        if (chat.unread) return this.$t('workbench.statusDone')
        return ''
    },

  }
}
</script>

<!-- 样式单一来源：./project-overview.scss（Phase 0 外置）。新增样式写进该文件，不要在此处内联。 -->
<style lang="scss" scoped src="./project-overview.scss"></style>
