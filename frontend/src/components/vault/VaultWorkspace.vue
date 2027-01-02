<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<template>
  <view class="vault-ws" :class="{ 'vault-ws-onboarding': onboarding, 'is-stacked': stacked, 'is-narrow': narrow, 'is-list-open': narrow && listOpen }" @keydown.esc="listOpen = false">
    <view class="vault-side">
      <view class="vault-side-head">
        <text class="vault-title" role="button" tabindex="0" :title="$t('vault.home')" @tap="goHome" @keydown.enter="goHome">{{ $t(info && info.scope === 'personal' ? 'vault.railLabel' : 'vault.teamVault') }}</text>
        <view class="vault-icon-btn" role="button" :title="$t('vault.newNote')" @tap="newNote('')">＋</view>
        <view class="vault-icon-btn" role="button" :title="$t('vault.newFolder')" @tap="newFolder('')">⊞</view>
        <view class="vault-icon-btn" role="button" :title="$t('vault.refresh')" @tap="reloadAll">↻</view>
        <view class="vault-more-wrap">
          <view
            class="vault-icon-btn"
            role="button"
            tabindex="0"
            :aria-expanded="moreMenuOpen ? 'true' : 'false'"
            :title="$t('vault.moreActions')"
            @tap.stop="moreMenuOpen = !moreMenuOpen"
            @keydown.enter.stop="moreMenuOpen = !moreMenuOpen"
          >⋯</view>
          <view v-if="moreMenuOpen" class="vault-more-menu awd-float" role="menu" @tap.stop>
            <component :is="'button'" type="button" role="menuitem" class="vault-more-item" @click="openStarterTemplates">{{ $t('vault.addStarterTemplates') }}</component>
            <component :is="'button'" type="button" role="menuitem" class="vault-more-item" @click="openImportFolderFromMenu">{{ $t('vault.importFolder') }}</component>
            <component :is="'button'" type="button" role="menuitem" class="vault-more-item" @click="openLocalAiSetup">{{ $t('vault.localAiSetup') }}</component>
          </view>
        </view>
      </view>
      <view v-if="syncShown" class="vault-sync">
        <view class="vault-sync-dot" :class="'s-' + (syncStatus.state || 'off')"></view>
        <text class="vault-sync-text" :title="syncTitle">{{ $t(syncKey) }}</text>
        <view v-if="syncOn" class="vault-icon-btn" role="button" :title="$t('vault.syncNow')" @tap="onSyncNow">⇅</view>
        <view v-if="syncOn" class="vault-icon-btn" role="button"
          :title="syncStatus.paused ? $t('vault.syncResume') : $t('vault.syncPause')" @tap="onTogglePause">{{ syncStatus.paused ? '▶' : '❚❚' }}</view>
      </view>
      <view v-if="syncOn && (syncStatus.conflicts.length || syncStatus.problems.length)" class="vault-sync-issues">
        <view v-for="c in syncStatus.conflicts" :key="'c:' + c" class="vault-sync-issue" @tap="openNote(c)">
          <text>{{ $t('vault.conflictCopy', { name: displayPath(c) }) }}</text>
        </view>
        <view v-for="p in syncStatus.problems" :key="'p:' + p.path" class="vault-sync-issue warn">
          <text>{{ $t(problemKey(p.reason), { name: displayPath(p.path) }) }}</text>
        </view>
      </view>
      <!-- Folders for local AI only (dev-board#3009): what changed without anyone here confirming it. Cloud AI stays out until then. -->
      <view v-if="localAi.unreadable || localAi.unlisted.length || localAi.missing.length" class="vault-sync-issues" data-vault-local-ai>
        <view v-if="localAi.unreadable" class="vault-sync-issue warn">
          <text>{{ $t('vault.localAiUnreadable') }} </text>
          <text v-if="localAi.canRewrite" class="vault-link-btn" role="button" tabindex="0" @tap="rewriteLocalAi" @keydown.enter="rewriteLocalAi">{{ $t('vault.localAiRewrite') }}</text>
        </view>
        <view v-for="f in localAi.unlisted" :key="'u:' + f" class="vault-sync-issue warn">
          <text>{{ $t('vault.localAiUnlisted', { name: f }) }} </text>
          <template v-if="localAi.canChange">
            <text class="vault-link-btn" role="button" tabindex="0" @tap="applyLocalAi(f, true)" @keydown.enter="applyLocalAi(f, true)">{{ $t('vault.localAiKeep') }}</text>
            <text class="vault-link-btn" role="button" tabindex="0" @tap="allowCloudAi(f)" @keydown.enter="allowCloudAi(f)">{{ $t('vault.localAiOff') }}</text>
          </template>
        </view>
        <view v-for="f in localAi.missing" :key="'m:' + f" class="vault-sync-issue warn">
          <text>{{ $t('vault.localAiMissing', { name: f }) }} </text>
          <text v-if="localAi.canChange" class="vault-link-btn" role="button" tabindex="0" @tap="applyLocalAi(f, false)" @keydown.enter="applyLocalAi(f, false)">{{ $t('vault.localAiGone') }}</text>
        </view>
        <view v-if="!localAi.canChange && !(localAi.unreadable && localAi.canRewrite)" class="vault-sync-issue warn"><text>{{ $t('vault.localAiAskAdmin') }}</text></view>
      </view>
      <input
        v-model="query"
        class="vault-search"
        :placeholder="$t('vault.searchPlaceholder')"
        @input="onQueryInput"
      />
      <text class="vault-search-hint">{{ $t('vault.searchTagHint') }}</text>
      <scroll-view scroll-y class="vault-tree">
        <view v-if="loadError" class="vault-empty">
          <text>{{ loadError }}</text>
          <view class="vault-link-btn" role="button" @tap="reloadAll">{{ $t('vault.retry') }}</view>
        </view>
        <template v-else-if="query.trim()">
          <view v-if="!searchHits.length && searching" class="vault-empty">{{ $t('vault.searching') }}</view>
          <!-- 搜不到时给下一步（dev-board#2467，走查 VA6）：搜索只做精确匹配，「控制权」搜不到「控制权变动」 -->
          <view v-else-if="!searchHits.length" class="vault-empty" data-vault-no-match>
            <text>{{ $t('vault.noExactMatch', { query: query.trim() }) }}</text>
            <view class="vault-link-btn" role="button" tabindex="0" @tap="askByMeaning" @keydown.enter="askByMeaning">{{ $t('vault.askVaultByMeaning') }}</view>
          </view>
          <view v-for="hit in searchHits" :key="hit.path" class="vault-hit" @tap="openNote(hit.path)">
            <text class="vault-hit-name">{{ displayPath(hit.path) }}</text>
            <text v-if="hit.snippet && displaySnippet(hit.snippet)" class="vault-hit-snip">{{ displaySnippet(hit.snippet) }}</text>
          </view>
        </template>
        <template v-else>
          <view
            v-for="row in visibleRows"
            :key="row.path"
            class="vault-row"
            :class="{ active: row.path === openPath, dir: row.dir }"
            :style="{ paddingInlineStart: 8 + row.depth * 14 + 'px' }"
            @tap="onRowTap(row)"
          >
            <text class="vault-row-icon">{{ row.dir ? (collapsed[row.path] ? (isRtl ? '◂' : '▸') : '▾') : (isNote(row.path) ? '·' : '▫') }}</text>
            <text class="vault-row-name" :title="isSystemTeamRules(row) ? $t('vault.teamRulesHint') : undefined">{{ displayName(row) }}</text>
            <view v-if="isSystemTeamRules(row)" class="vault-row-sys" :title="$t('vault.teamRulesHint')" :aria-label="$t('vault.teamRulesHint')" data-vault-system-rules><svg width="11" height="11" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M12 22s8-4 8-10V5l-8-3-8 3v7c0 6 8 10 8 10z"/></svg></view>
            <view v-if="rowLocked(row)" class="vault-row-lock" :title="$t('vault.lockedHint')"><svg width="11" height="11" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><rect x="5" y="11" width="14" height="10" rx="2"/><path d="M8 11V7a4 4 0 0 1 8 0v4"/></svg></view>
            <view v-if="rowLocalAi(row)" class="vault-row-lock" :title="$t('vault.localAiHint')" :aria-label="$t('vault.localAiOnly')" data-vault-local-ai-row><svg width="11" height="11" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><rect x="3" y="4" width="18" height="12" rx="2"/><path d="M8 20h8"/></svg></view>
            <view class="vault-row-actions">
              <view v-if="row.dir && localAi.canChange && !localAi.unreadable && (folderLocalAi(row.path) || !inLocalAi(row.path))" class="vault-row-act" role="button"
                :title="folderLocalAi(row.path) ? $t('vault.localAiOff') : $t('vault.localAiOnly')" data-vault-local-ai-toggle
                @tap.stop="toggleLocalAi(row.path)"><template v-if="folderLocalAi(row.path)"><svg width="11" height="11" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><rect x="3" y="4" width="18" height="12" rx="2"/><path d="M8 20h8"/><path d="M4 21L20 2"/></svg></template><template v-else><svg width="11" height="11" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><rect x="3" y="4" width="18" height="12" rx="2"/><path d="M8 20h8"/></svg></template></view>
              <view v-if="row.dir && isAdmin" class="vault-row-act" role="button"
                :title="folderLocked(row.path) ? $t('vault.unlockFolder') : $t('vault.lockFolder')"
                @tap.stop="toggleLock(row.path)"><template v-if="folderLocked(row.path)"><svg width="11" height="11" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><rect x="5" y="11" width="14" height="10" rx="2"/><path d="M8 11V7a4 4 0 0 1 7.5-2"/></svg></template><template v-else><svg width="11" height="11" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><rect x="5" y="11" width="14" height="10" rx="2"/><path d="M8 11V7a4 4 0 0 1 8 0v4"/></svg></template></view>
              <view v-if="row.dir" class="vault-row-act" role="button" :title="$t('vault.newNote')" @tap.stop="newNote(row.path)">＋</view>
              <view v-if="!isSystemTeamRules(row)" class="vault-row-act" role="button" :title="$t('vault.rename')" @tap.stop="renameEntry(row)">✎</view>
              <view class="vault-row-act" role="button" :title="$t('vault.delete')" @tap.stop="deleteEntry(row)">✕</view>
            </view>
          </view>
        </template>
      </scroll-view>
      <view v-if="info && info.truncated" class="vault-foot vault-warn">
        <text>{{ $t('vault.tooLarge') }}</text>
      </view>
      <view v-if="info && info.leftPath" class="vault-foot vault-warn" :title="info.leftPath">
        <text>{{ $t('vault.leftTeam') }}</text>
      </view>
      <view v-if="info" class="vault-foot">
        <VaultLearnMore :path="info.path" />
      </view>
    </view>

    <view v-if="narrow && listOpen" class="vault-list-mask" @tap="listOpen = false"></view>
    <view class="vault-main">
      <!-- 窄列里清单先收起，正文占满；点这里把清单叫出来 -->
      <view v-if="narrow" class="vault-list-bar">
        <component :is="'button'" type="button" class="vault-list-btn" :aria-expanded="listOpen ? 'true' : 'false'" @click="listOpen = !listOpen"><svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"><path d="M4 6h16M4 12h16M4 18h16"/></svg><text>{{ $t('vault.noteList') }}</text></component>
      </view>
      <!-- 首次引导（dev-board#2007）：知识库还没有笔记、或有进行中/刚完成的整理、或从设置里点进来时显示 -->
      <VaultOnboarding
        v-if="onboarding"
        :start-at="onboardingStart"
        @close="onboarding = false"
        @open-note="onOnboardingOpen"
        @adopted="onOnboardingAdopted"
      />
      <template v-else>
      <view v-if="banner" class="vault-banner">
        <text>{{ banner === 'conflict' ? $t('vault.conflictBanner') : $t('vault.deletedBanner') }}</text>
        <view class="vault-link-btn" role="button" @tap="loadTheirs">{{ $t('vault.loadDisk') }}</view>
        <view class="vault-link-btn" role="button" @tap="keepMine">{{ $t('vault.keepMine') }}</view>
      </view>
      <view v-if="readOnlyReason" class="vault-banner">
        <text>{{ readOnlyReason === 'folder_locked' ? $t('vault.readOnlyLocked') : $t('vault.readOnlyNotUtf8') }}</text>
      </view>
      <!-- 笔记头（dev-board#2472）：已核 / 待核、谁存入、谁核过；能核的人才看到「标为已核」。
           「打开原文件」用的是存入人本机的项目与文件 id，团队库里只给存入人看 -->
      <view v-if="openPath && noteReview" class="vault-note-head">
        <text class="vault-tag" :class="noteReview.checked ? 'is-checked' : 'is-pending'">{{ noteReview.checked ? $t('vault.checked') : $t('vault.pending') }}</text>
        <text class="vault-note-meta" :title="noteMeta">{{ noteMeta }}</text>
        <view v-if="noteReview.sourceFileId != null && openVaultSourceFile && (!teamVault || noteReview.savedByMe)" class="vault-link-btn" role="button" tabindex="0" @tap="openVaultSourceFile(noteReview.sourceFileId, noteReview.sourceProjectId)" @keydown.enter="openVaultSourceFile(noteReview.sourceFileId, noteReview.sourceProjectId)">{{ $t('vault.openSource') }}</view>
        <component :is="'button'" type="button" v-if="noteReview.canCheck" class="vault-check-btn" :disabled="checking" @click="markChecked">{{ $t('vault.markChecked') }}</component>
        <text v-else-if="!noteReview.checked && noteReview.savedByMe && teamVault" class="vault-note-wait">{{ $t('vault.selfCheckBlocked') }}</text>
        <text v-else-if="!noteReview.checked && teamVault" class="vault-note-wait">{{ $t('vault.waitAdmin') }}</text>
      </view>
      <PlainTextEditor
        v-if="openPath && noteAdapter"
        :key="editorKey"
        :ref="setEditorRef"
        :file="editorFile"
        :vault="noteAdapter"
      />
      <VaultHome
        v-else
        :refresh-key="homeKey"
        @open-note="openNote"
        @open-file="openVaultDocument"
        @import-folder="openImportFolder"
        @open-starter-templates="openStarterTemplates"
        @new-note="newNote('')"
        @local-ai-setup="openLocalAiSetup"
      />
      </template>
    </view>

    <VaultStarterTemplatesModal
      v-if="starterOpen"
      @close="starterOpen = false"
      @imported="onStarterImported"
      @open-file="onStarterOpenFile"
    />

    <view v-if="asideShown" class="vault-aside">
      <view v-if="syncOn" class="vault-aside-tabs">
        <view class="vault-aside-tab" :class="{ active: asideTab === 'links' }" role="button" @tap="asideTab = 'links'">{{ $t('vault.backlinks') }}</view>
        <view class="vault-aside-tab" :class="{ active: asideTab === 'history' }" role="button" @tap="showHistory">{{ $t('vault.history') }}</view>
      </view>
      <template v-if="asideTab === 'history' && syncOn">
        <view v-if="!openPath" class="vault-empty">{{ $t('vault.noNoteOpen') }}</view>
        <view v-else-if="historyLoading" class="vault-empty">{{ $t('vault.searching') }}</view>
        <view v-else-if="!history.length" class="vault-empty">{{ $t('vault.noHistory') }}</view>
        <view v-for="h in history" :key="h.id" class="vault-hit">
          <text class="vault-hit-name">{{ $t(h.opKey) }} · {{ h.author }}</text>
          <text class="vault-hit-snip">{{ formatTime(h.time) }}</text>
          <view v-if="h.restorable" class="vault-link-btn" role="button" @tap="restore(h)">{{ $t('vault.restoreVersion') }}</view>
        </view>
      </template>
      <template v-else>
      <text class="vault-aside-title">{{ $t('vault.backlinks') }}</text>
      <view v-if="!openPath" class="vault-empty">{{ $t('vault.noNoteOpen') }}</view>
      <view v-else-if="!backlinks.length" class="vault-empty">{{ $t('vault.noBacklinks') }}</view>
      <view v-for="(b, i) in backlinks" :key="b.source + ':' + i" class="vault-hit" @tap="openNote(b.source)">
        <text class="vault-hit-name">{{ displayPath(b.source) }}</text>
        <text v-if="b.context && displaySnippet(b.context)" class="vault-hit-snip">{{ displaySnippet(b.context) }}</text>
      </view>
      <template v-if="unresolvedHere.length">
        <text class="vault-aside-title">{{ $t('vault.unresolvedLinks') }}</text>
        <view v-for="t in unresolvedHere" :key="t" class="vault-hit" :title="$t('vault.createFromLink')" @tap="openLink(t)">
          <text class="vault-hit-name unresolved">{{ displayPath(t) }}</text>
        </view>
      </template>
      </template>
    </view>
  </view>
</template>

<script>
import MarkdownIt from 'markdown-it'
import PlainTextEditor from '@/components/PlainTextEditor.vue'
import VaultOnboarding from './VaultOnboarding.vue'
import VaultHome from './VaultHome.vue'
import VaultStarterTemplatesModal from './VaultStarterTemplatesModal.vue'
import VaultLearnMore from './VaultLearnMore.vue'
import { vaultMetadataExtensions } from '@/utils/vaultMetadata.js'
import { withExternalLinkAttrs } from '@/utils/markdownRenderer.js'
import { taskListPlugin } from '@/utils/markdownTaskList.js'
import { showDialog } from '@/utils/dialog.js'
import { openLocalFilePath } from '@/utils/ideOpen.js'
import { wikiLinkPlugin, vaultEditorExtensions } from '@/utils/vaultLinks.js'
import {
  getVaultInfo, getVaultTree, readVaultNote, writeVaultNote, createVaultEntry, renameVaultEntry,
  deleteVaultEntry, getVaultBacklinks, resolveVaultLink, suggestVaultLinks, searchVault, vaultRawUrl,
  subscribeVaultEvents, getVaultSyncStatus, syncVaultNow, setVaultSyncPaused, getVaultHistory, revertVaultFile,
  setVaultFolderLock, getVaultOnboarding, getVaultNoteReview, markVaultNoteChecked, getVaultDiskPath,
  getVaultLocalAiFolders, setVaultLocalAiFolder, rewriteVaultLocalAiFolders, getVaultLocalAiSetup,
} from '@/services/api.js'
import { vaultErrorText, buildVaultRows, noteFileName, vaultEntryLabel, vaultDisplayPath, isSystemTeamRulesRow, vaultDisplaySnippet } from './vaultTree.js'
import { createVaultNoteAdapter } from './vaultNoteAdapter.js'
import { syncStateKey, syncActive, lockedFolderOf, isFolderLocked, localAiLocks, historyRows } from './vaultSync.js'
import { shortDate, stripFrontMatter } from './vaultHome.js'
import { isOpenableVaultDocument } from './vaultStarterTemplates.js'

const STACK_BELOW = 820
const LIST_BELOW = 600

export default {
  name: 'VaultWorkspace',
  components: { PlainTextEditor, VaultOnboarding, VaultHome, VaultStarterTemplatesModal, VaultLearnMore },
  // 宿主（工作台）把本编辑器登记进 flushDirtyEditors：切项目、退出登录、退出应用时一并落盘
  inject: { registerVaultEditor: { default: null }, askVaultAi: { default: null }, openVaultSourceFile: { default: null }, openSettingsTab: { default: null } },
  props: {
    // 从外部（存入 vault 后「打开」）要求打开的笔记；变化即打开
    navigationTarget: { type: Object, default: null },
  },
  data() {
    return {
      info: null,
      entries: [],
      loaded: false,
      loadError: '',
      collapsed: {},
      query: '',
      searching: false,
      searchHits: [],
      openPath: '',
      editorKey: 0,
      noteAdapter: null,
      readOnlyReason: null,
      syncStatus: { state: 'off', conflicts: [], problems: [], locks: [], paused: false },
      asideTab: 'links',
      history: [],
      historyLoading: false,
      noteLinks: [],
      backlinks: [],
      banner: '',
      onboarding: false,
      onboardingStart: '',
      homeKey: 0,
      noteReview: null,
      checking: false,
      moreMenuOpen: false,
      starterOpen: false,
      width: 0,
      listOpen: false,
      localAi: { folders: [], unlisted: [], missing: [], unreadable: false, team: false, canChange: false },
    }
  },
  computed: {
    // 放不下三列时先把链接栏挪到正文下面，再窄就把清单收起来，正文始终留得出一行能读的宽度
    stacked() {
      return this.width > 0 && this.width < STACK_BELOW
    },
    narrow() {
      return this.width > 0 && this.width < LIST_BELOW
    },
    teamVault() {
      return !!this.info && this.info.scope !== 'personal'
    },
    // 只有笔记打开、且有链接或同步历史可看时才出右栏；没有链接就不占一列（dev-board#2472）
    asideShown() {
      if (!this.openPath || this.onboarding) return false
      return this.syncOn || this.backlinks.length > 0 || this.unresolvedHere.length > 0
    },
    noteMeta() {
      const r = this.noteReview
      if (!r) return ''
      const locale = this.$i18n && this.$i18n.locale
      const parts = []
      if (r.savedByName) parts.push(this.$t('vault.metaSaved', { name: r.savedByName, time: shortDate(r.savedAt, locale) }))
      if (r.checked && r.checkedByName) parts.push(this.$t('vault.metaChecked', { name: r.checkedByName, time: shortDate(r.checkedAt, locale) }))
      if (r.namesReplaced) parts.push(this.$t('vault.namesReplacedTag'))
      return parts.join(' · ')
    },
    visibleRows() {
      return buildVaultRows(this.entries, this.collapsed)
    },
    editorFile() {
      return { id: null, name: this.displayPath(this.openPath), fileType: 'md' }
    },
    syncOn() {
      return syncActive(this.syncStatus)
    },
    syncShown() {
      return !!this.info && this.info.scope !== 'personal'
    },
    syncKey() {
      return syncStateKey(this.syncStatus)
    },
    syncTitle() {
      const t = this.syncStatus.lastSyncAt
      return t ? this.$t('vault.lastSynced', { time: this.formatTime(t) }) : ''
    },
    isAdmin() {
      return this.syncStatus.role === 'admin'
    },
    unresolvedHere() {
      return [...new Set(this.noteLinks.filter((l) => !l.resolved).map((l) => l.target))]
    },
    isRtl() {
      const locale = this.$i18n && this.$i18n.locale
      if (locale === 'ar-SA') return true
      return typeof document !== 'undefined' && document.documentElement?.dir === 'rtl'
    },
  },
  watch: {
    navigationTarget(v) {
      if (v && v.onboarding) this.onboarding = true
      else if (v && v.path) this.openNote(v.path)
    },
  },
  created() {
    // 每篇笔记一个适配器（makeAdapter），这里只建共用的编辑器扩展与预览渲染
    const md = withExternalLinkAttrs(new MarkdownIt({ html: false, linkify: true, typographer: true })).use(taskListPlugin)
    md.use(wikiLinkPlugin, { rawUrl: (target) => this.embedUrl(target) })
    this._embedCache = {}
    this._editor = null
    this._extras = {
      extensions: [...vaultEditorExtensions({
        suggest: (q) => suggestVaultLinks(q),
        open: (target) => this.openLink(target),
        formatPath: (p) => this.displayPath(p),
      }), ...vaultMetadataExtensions(() => this.$t('vault.metadata'))],
      // 阅读视图不显示 front-matter（已核 / 待核等属性在笔记头里显示；dev-board#2472）
      renderPreview: (text) => md.render(stripFrontMatter(text)),
      onPreviewClick: (event) => {
        const a = event.target && event.target.closest ? event.target.closest('a.vault-link') : null
        if (!a) return false
        event.preventDefault()
        this.openLink(a.getAttribute('data-vault-target') || '')
        return true
      },
    }
  },
  async mounted() {
    this._closeMoreMenu = () => { this.moreMenuOpen = false }
    if (typeof window !== 'undefined') window.addEventListener('click', this._closeMoreMenu)
    if (typeof ResizeObserver !== 'undefined' && this.$el?.getBoundingClientRect) {
      // 切到别的标签时宽度量成 0，不当成变窄
      const measure = () => { const w = this.$el?.getBoundingClientRect().width; if (w) this.width = w }
      measure()
      this._sizeObserver = new ResizeObserver(measure)
      this._sizeObserver.observe(this.$el)
    }
    await this.reloadAll(true)
    this.loadSyncStatus()
    this.checkOnboarding()
    this._unsubscribe = subscribeVaultEvents((event, data) => this.onVaultEvent(event, data))
    if (this.navigationTarget && this.navigationTarget.onboarding) this.onboarding = true
    else if (this.navigationTarget && this.navigationTarget.path) this.openNote(this.navigationTarget.path)
  },
  beforeUnmount() {
    if (typeof window !== 'undefined' && this._closeMoreMenu) window.removeEventListener('click', this._closeMoreMenu)
    if (this.registerVaultEditor) this.registerVaultEditor(null)
    if (this._sizeObserver) this._sizeObserver.disconnect()
    if (this._unsubscribe) this._unsubscribe()
    clearTimeout(this._searchTimer)
    clearTimeout(this._treeTimer)
  },
  methods: {
    // 精确搜索没命中时用同一句话问 AI（dev-board#2467，VA6）；AI 会用 vault_search 等检索团队知识库
    askByMeaning() {
      const query = this.query.trim()
      if (query && this.askVaultAi) this.askVaultAi(this.$t('vault.askVaultPrompt', { query }))
    },
    isNote(path) {
      return /\.md$/i.test(path)
    },
    isSystemTeamRules(row) {
      return isSystemTeamRulesRow(row)
    },
    displayName(row) {
      return vaultEntryLabel(row, this.$t)
    },
    displayPath(path) {
      return vaultDisplayPath(path, this.$t)
    },
    displaySnippet(text) {
      return vaultDisplaySnippet(text, this.$t)
    },
    errText(e) {
      return vaultErrorText(e, this.$t)
    },
    toast(e) {
      uni.showToast({ title: this.errText(e), icon: 'none' })
    },

    /** 首次打开：没有任何笔记、或有进行中/已完成未关闭的整理 → 显示引导（dev-board#2007）。 */
    async checkOnboarding() {
      if (this.onboarding || this.openPath) return
      let job = null
      try { job = await getVaultOnboarding() } catch (_) { job = null }
      if (this.openPath) return
      // 空库不再自动进引导：首页自己给空状态和「放入一个文件夹…」（dev-board#2472）
      if (job) this.onboarding = true
    },
    openImportFolder() {
      this.listOpen = false
      this.onboardingStart = 'prepare'
      this.onboarding = true
    },
    openImportFolderFromMenu() {
      this.moreMenuOpen = false
      this.openImportFolder()
    },
    openStarterTemplates() {
      this.moreMenuOpen = false
      this.starterOpen = true
    },
    async onStarterImported() {
      await this.refreshTree()
      this.homeKey++
    },
    async onStarterOpenFile(payload) {
      this.starterOpen = false
      if (!payload || !payload.path) return
      await this.openVaultDocument(payload.path, payload.absPath || '')
    },
    async openVaultDocument(relPath, knownAbsPath = '') {
      if (!relPath) return
      if (!(await this.flushOpenNote())) return
      try {
        let absPath = knownAbsPath
        if (!absPath) {
          const r = await getVaultDiskPath(relPath)
          absPath = r && r.absPath
        }
        if (!absPath) return
        await openLocalFilePath(absPath)
      } catch (e) {
        this.toast(e)
      }
    },
    async goHome() {
      if (!this.openPath && !this.onboarding) return
      if (!(await this.flushOpenNote())) return
      this.onboarding = false
      this.openPath = ''
      this.noteAdapter = null
      this.noteReview = null
      this.homeKey++
    },
    async loadNoteReview(path) {
      try {
        const r = await getVaultNoteReview(path)
        if (path === this.openPath) this.noteReview = r
      } catch (_) {
        if (path === this.openPath) this.noteReview = null
      }
    },
    async markChecked() {
      const path = this.openPath
      if (!path || this.checking) return
      // 先把编辑中的内容存好，再改属性：标已核是写同一篇笔记
      if (!(await this.flushOpenNote())) return
      this.checking = true
      try {
        this.noteReview = await markVaultNoteChecked(path)
        // 属性写进了文件：重新载入，适配器拿到新版本号
        if (this.noteAdapter) this.noteAdapter.discard()
        this.showNote(path)
        this.homeKey++
      } catch (e) {
        this.toast(e)
        this.loadNoteReview(path)
      } finally {
        this.checking = false
      }
    },
    onOnboardingOpen(path) {
      this.onboarding = false
      this.refreshTree()
      if (path) this.openNote(path)
    },
    onOnboardingAdopted() {
      this.onboarding = false
      this.homeKey++
      this.reloadAll(true)
    },

    async reloadAll(refreshTeam = false) {
      this.loadError = ''
      try {
        // 核对团队时知识库可能换掉，这时首页已经按换之前的读过了（打开标签时还没订阅事件）
        const shown = refreshTeam === true ? this.info || (await getVaultInfo(false)) : null
        this.info = await getVaultInfo(refreshTeam === true)
        if (shown && shown.path !== this.info.path) this.homeKey++
        this.entries = (await getVaultTree()) || []
        this.loaded = true
        this.loadLocalAi()
      } catch (e) {
        this.loadError = this.errText(e)
      }
    },
    async refreshTree() {
      try {
        this.entries = (await getVaultTree()) || []
        this.loadLocalAi()
        // 运行中越过文件数上限时「知识库过大」要跟着出现
        this.info = await getVaultInfo(false)
      } catch (_) { /* 下次事件再试 */ }
    },

    onRowTap(row) {
      if (row.dir) {
        this.collapsed = { ...this.collapsed, [row.path]: !this.collapsed[row.path] }
      } else if (this.isNote(row.path)) {
        this.openNote(row.path)
      } else if (isOpenableVaultDocument(row.path)) {
        this.openVaultDocument(row.path)
      }
    },

    setEditorRef(el) {
      // 打开笔记默认是阅读视图，「编辑」在编辑器右上角（dev-board#2472）
      if (el && el.setPreview && this._previewFor !== this.editorKey) {
        this._previewFor = this.editorKey
        this.$nextTick(() => el.setPreview(true))
      }
      this._editor = el || null
      if (this.registerVaultEditor) this.registerVaultEditor(this._editor)
    },

    makeAdapter(path) {
      return createVaultNoteAdapter(path, {
        read: readVaultNote,
        write: writeVaultNote,
        onLoaded: (p, note) => {
          if (p !== this.openPath) return
          this.noteLinks = note.links || []
          this.readOnlyReason = note.readOnlyReason || null
        },
        onConflict: (p, e) => {
          if (p === this.openPath) this.banner = e.data && e.data.exists === false ? 'deleted' : 'conflict'
        },
      }, this._extras)
    },

    async openNote(path) {
      if (!path) return
      if (path === this.openPath) return
      // 先让当前编辑器把它自己那篇存完（适配器绑定了自己的路径与版本，不会写进下一篇）
      // 存不进去（冲突、被别处删掉、断网）就留在这篇：切走会让提示条消失、卸载兜底保存再撞冲突，修改就丢了
      if (!(await this.flushOpenNote())) return
      this.showNote(path)
    },

    async flushOpenNote() {
      const editor = this._editor
      if (!editor || !editor.flushSave || (await editor.flushSave()) !== false) return true
      uni.showToast({ title: this.$t('vault.errConflict'), icon: 'none' })
      return false
    },

    showNote(path) {
      this.listOpen = false
      this.onboarding = false
      this.openPath = path
      this.banner = ''
      this.readOnlyReason = null
      this.noteAdapter = this.makeAdapter(path)
      this.editorKey++
      if (!this.noteReview || this.noteReview.path !== path) this.noteReview = null
      this.loadNoteReview(path)
      this.loadBacklinks()
      if (this.asideTab === 'history') this.loadHistory()
    },

    async loadTheirs() {
      // 放弃本地修改：旧适配器作废，卸载兜底保存不会把旧内容写回去
      if (this.noteAdapter) this.noteAdapter.discard()
      this.showNote(this.openPath)
    },
    async keepMine() {
      const editor = this._editor
      if (!editor || !this.noteAdapter) return
      try {
        const note = await readVaultNote(this.openPath).catch(() => null)
        this.noteAdapter.revision = note ? note.revision : null
        this.banner = ''
        await editor.save()
      } catch (e) {
        this.toast(e)
      }
    },

    async loadBacklinks() {
      const path = this.openPath
      if (!path) { this.backlinks = []; return }
      try {
        const list = await getVaultBacklinks(path)
        if (path === this.openPath) this.backlinks = list || []
      } catch (_) {
        this.backlinks = []
      }
    },

    async refreshOpenNoteLinks() {
      if (!this.openPath) return
      try {
        const note = await readVaultNote(this.openPath)
        this.noteLinks = note.links || []
        return note
      } catch (_) {
        return null
      }
    },

    /** 点击 [[链接]]：解析到已有文件就打开，解析不到就像 Obsidian 一样新建同名笔记。 */
    async openLink(target) {
      if (!target) return
      try {
        const r = await resolveVaultLink(target, this.openPath)
        if (r && r.path) {
          if (this.isNote(r.path)) this.openNote(r.path)
          return
        }
        // 打开后端回的真实路径：[[notes/y]] 而文件夹叫 Notes/ 时，笔记建在 Notes/y.md
        const created = await createVaultEntry(noteFileName(target), { content: '' })
        await this.refreshTree()
        this.openNote((created && created.path) || noteFileName(target))
      } catch (e) {
        this.toast(e)
      }
    },

    embedUrl(target) {
      // 渲染是同步的：先给出按名字猜的地址，异步解析后缓存真实路径并重渲染
      const cached = this._embedCache[target]
      if (cached) return vaultRawUrl(cached)
      if (cached === undefined) {
        this._embedCache[target] = null
        resolveVaultLink(target, this.openPath).then((r) => {
          if (r && r.path) {
            this._embedCache[target] = r.path
            const editor = this._editor
            if (editor && editor.previewMode) editor.renderPreview()
          }
        }).catch(() => {})
      }
      return vaultRawUrl(target)
    },

    async loadSyncStatus() {
      try {
        const s = await getVaultSyncStatus()
        this.syncStatus = { conflicts: [], problems: [], locks: [], ...s }
      } catch (_) { /* 同步不可用时保持 off */ }
    },
    async onSyncNow() {
      try { this.syncStatus = { conflicts: [], problems: [], locks: [], ...(await syncVaultNow()) } } catch (e) { this.toast(e) }
    },
    async onTogglePause() {
      try { this.syncStatus = { conflicts: [], problems: [], locks: [], ...(await setVaultSyncPaused(!this.syncStatus.paused)) } } catch (e) { this.toast(e) }
    },
    problemKey(reason) {
      const keys = { folder_locked: 'vault.problemLocked', file_too_large: 'vault.problemTooLarge', invalid_name: 'vault.problemInvalidName', quota_exceeded: 'vault.problemQuota', download_failed: 'vault.problemDownload' }
      return keys[reason] || 'vault.problemOther'
    },
    rowLocked(row) {
      return !!lockedFolderOf(row.path, this.syncStatus.locks)
    },
    folderLocked(folder) {
      return isFolderLocked(folder, this.syncStatus.locks)
    },
    async toggleLock(folder) {
      try {
        await setVaultFolderLock(folder, !this.folderLocked(folder))
        await this.onSyncNow()
      } catch (e) {
        this.toast(e)
      }
    },
    // ---- Folders only AI on this computer may read (dev-board#3009) ----
    async loadLocalAi() {
      try { this.localAi = await getVaultLocalAiFolders() } catch (_) { /* the backend keeps cloud AI out by itself; the next event reads again */ }
    },
    rowLocalAi(row) {
      // A list that cannot be read, or a folder that cannot be found, closes the whole vault
      return this.localAi.unreadable || this.localAi.missing.length > 0 || this.inLocalAi(row.path)
    },
    inLocalAi(path) {
      return !!lockedFolderOf(path, localAiLocks(this.localAi))
    },
    folderLocalAi(folder) {
      return isFolderLocked(folder, localAiLocks(this.localAi))
    },
    async toggleLocalAi(folder) {
      if (this.folderLocalAi(folder)) return this.allowCloudAi(folder)
      const r = await showDialog({
        title: this.$t('vault.localAiOnTitle', { name: folder }),
        content: this.$t('vault.localAiOnBody') + (this.localAi.team ? '\n' + this.$t('vault.localAiOnTeam') : ''),
        confirmText: this.$t('vault.localAiOnly'),
      })
      if (!r || !r.confirm) return
      const first = !this.localAi.folders.length
      if (!(await this.applyLocalAi(folder, true)) || !first) return
      // The first folder: without a local model no AI can read it, so say what is still to be done
      const setup = await getVaultLocalAiSetup().catch(() => null)
      if (setup && setup.state !== 'ready') this.showLocalAiSetup(setup.state)
    },
    async allowCloudAi(folder) {
      const r = await showDialog({
        title: this.$t('vault.localAiOff'), content: this.$t('vault.localAiOffBody', { name: folder }), confirmText: this.$t('vault.localAiOff'), danger: true,
      })
      if (r && r.confirm) await this.applyLocalAi(folder, false)
    },
    async applyLocalAi(folder, on) {
      return this.changeLocalAi(() => setVaultLocalAiFolder(folder, on))
    },
    async rewriteLocalAi() {
      return this.changeLocalAi(rewriteVaultLocalAiFolders)
    },
    async changeLocalAi(call) {
      try {
        this.localAi = await call()
        this.homeKey++
        return true
      } catch (e) {
        showDialog({ title: this.$t('vault.localAiOnly'), content: this.errText(e), showCancel: false })
        this.loadLocalAi()
        return false
      }
    },
    async openLocalAiSetup() {
      this.moreMenuOpen = false
      try { await this.showLocalAiSetup((await getVaultLocalAiSetup()).state) } catch (e) { this.toast(e) }
    },
    async showLocalAiSetup(state) {
      const key = { ready: 'vault.localAiReady', no_model: 'vault.localAiNoModel', not_chosen: 'vault.localAiNotChosen' }[state] || 'vault.localAiNoService'
      const settings = state !== 'ready' && !!this.openSettingsTab
      const r = await showDialog({
        title: this.$t('vault.localAiSetup'),
        content: this.$t(key, { tab: this.$t('admin.ownAi.customOllamaTab') }),
        showCancel: settings,
        ...(settings ? { confirmText: this.$t('vault.localAiOpenSettings') } : {}),
      })
      if (settings && r && r.confirm) this.openSettingsTab({ nav: 'ai', service: 'own-ai:custom' })
    },
    formatTime(t) {
      const d = new Date(t)
      return Number.isNaN(d.getTime()) ? '' : d.toLocaleString()
    },
    async showHistory() {
      this.asideTab = 'history'
      await this.loadHistory()
    },
    async loadHistory() {
      const path = this.openPath
      if (!path) { this.history = []; return }
      this.historyLoading = true
      try {
        const page = await getVaultHistory(path)
        if (path === this.openPath) this.history = historyRows(page && page.revisions)
      } catch (_) {
        this.history = []
      } finally {
        this.historyLoading = false
      }
    },
    async restore(h) {
      const r = await showDialog({ title: this.$t('vault.restoreVersion'), content: this.$t('vault.restoreConfirm', { time: this.formatTime(h.time) }) })
      if (!r || !r.confirm) return
      try {
        const editor = this._editor
        if (editor && editor.flushSave) await editor.flushSave()
        this.syncStatus = { conflicts: [], problems: [], locks: [], ...(await revertVaultFile(this.openPath, h.id)) }
        this.showNote(this.openPath) // 重新载入回退后的内容
        await this.loadHistory()
      } catch (e) {
        this.toast(e)
      }
    },

    async onVaultEvent(event, data) {
      if (event === 'vault_sync') {
        this.loadSyncStatus()
        this.loadLocalAi()
        return
      }
      if (event === 'vault_reset') {
        this.homeKey++ // 首页列的是换掉之前的那个知识库
        if (this.openPath && this._editor && (this._editor.dirty || this._editor.saving)) {
          // 换了知识库（例如离开了团队）而这篇还有没存的字：留着编辑器，由用户决定存进新的知识库还是放弃
          this.banner = 'deleted'
          await this.reloadAll()
          return
        }
        this.openPath = ''
        this.noteAdapter = null
        this._embedCache = {}
        await this.reloadAll()
        return
      }
      // 事件流重连（后端重启、睡眠唤醒）会先发 ready：断开期间 Obsidian 的修改没有事件，按「全部可能变了」重读
      if (event === 'ready') {
        if (!this._sawReady) { this._sawReady = true; return }
        data = { paths: [] }
      } else if (event !== 'vault_changed') return
      // 树防抖刷新；当前笔记被外部（Obsidian）改了：本地无未保存内容就就地换新，有则提示
      clearTimeout(this._treeTimer)
      this._treeTimer = setTimeout(() => { this.refreshTree(); if (!this.openPath) this.homeKey++ }, 400)
      this._embedCache = {}
      const paths = (data && data.paths) || []
      if (this.openPath && (paths.length === 0 || paths.includes(this.openPath))) {
        const editor = this._editor
        const adapter = this.noteAdapter
        const note = await this.refreshOpenNoteLinks()
        if (!adapter || adapter.path !== this.openPath) return
        if (!note) {
          if (!this.entries.some((e) => e.path === this.openPath)) this.banner = 'deleted'
        } else if (note.revision !== adapter.revision) {
          if (editor && !editor.dirty && !editor.saving) {
            adapter.revision = note.revision
            editor.applyRemoteText(note.content)
          } else {
            this.banner = 'conflict'
          }
        }
      }
      this.loadBacklinks()
    },

    onQueryInput() {
      clearTimeout(this._searchTimer)
      const q = this.query.trim()
      if (!q) { this.searchHits = []; return }
      this.searching = true
      this._searchTimer = setTimeout(async () => {
        try {
          const hits = await searchVault(q)
          if (q === this.query.trim()) this.searchHits = hits || []
        } catch (e) {
          this.searchHits = []
        } finally {
          this.searching = false
        }
      }, 250)
    },

    async askName(title, initial) {
      const r = await showDialog({ title, editable: true, content: initial || '', placeholderText: this.$t('vault.namePlaceholder') })
      if (!r || !r.confirm) return ''
      return String(r.content || '').trim()
    },

    async newNote(folder) {
      const name = await this.askName(this.$t('vault.newNote'), this.$t('vault.untitled'))
      if (!name) return
      const rel = (folder ? folder + '/' : '') + noteFileName(name)
      try {
        await createVaultEntry(rel, { content: '' })
        if (folder) this.collapsed = { ...this.collapsed, [folder]: false }
        await this.refreshTree()
        this.openNote(rel)
      } catch (e) {
        this.toast(e)
      }
    },

    async newFolder(parent) {
      const name = await this.askName(this.$t('vault.newFolder'), '')
      if (!name) return
      try {
        await createVaultEntry((parent ? parent + '/' : '') + name, { dir: true })
        await this.refreshTree()
      } catch (e) {
        this.toast(e)
      }
    },

    async renameEntry(row) {
      if (this.isSystemTeamRules && this.isSystemTeamRules(row)) return
      const current = row.dir ? row.name : this.displayName(row)
      const name = await this.askName(this.$t('vault.rename'), current)
      if (!name || name === current) return
      const parent = row.path.includes('/') ? row.path.slice(0, row.path.lastIndexOf('/') + 1) : ''
      const newName = row.dir || !this.isNote(row.path) ? name : noteFileName(name)
      const to = parent + newName
      try {
        if (!(await this.flushOpenNote())) return
        const r = await renameVaultEntry(row.path, to, true)
        const updated = (r && r.updated) || []
        if (this.openPath === row.path || this.openPath.startsWith(row.path + '/')) {
          this.showNote(to + this.openPath.slice(row.path.length))
        } else if (updated.includes(this.openPath)) {
          this.showNote(this.openPath)
        }
        await this.refreshTree()
        this.loadBacklinks()
        const skipped = (r && r.skipped) || []
        if (skipped.length) uni.showToast({ title: this.$t('vault.linksSkipped', { count: skipped.length }), icon: 'none' })
        else if (updated.length) uni.showToast({ title: this.$t('vault.linksUpdated', { count: updated.length }), icon: 'none' })
      } catch (e) {
        this.toast(e)
      }
    },

    async deleteEntry(row) {
      const r = await showDialog({
        title: this.$t('vault.delete'),
        content: this.$t('vault.deleteConfirm', { name: this.displayName(row) }),
      })
      if (!r || !r.confirm) return
      try {
        await deleteVaultEntry(row.path)
        if (this.openPath === row.path || this.openPath.startsWith(row.path + '/')) {
          if (this.noteAdapter) this.noteAdapter.discard()
          this.openPath = ''
          this.noteAdapter = null
        }
        await this.refreshTree()
      } catch (e) {
        this.toast(e)
      }
    },
  },
}
</script>

<style scoped>
.vault-ws { display: flex; height: 100%; width: 100%; background: var(--awd-surface); color: var(--awd-text); }
.vault-side { width: 272px; flex-shrink: 0; display: flex; flex-direction: column; border-inline-end: 1px solid var(--awd-border-subtle); background: var(--awd-surface-2); }
.vault-side-head { display: flex; align-items: center; gap: 4px; padding: 10px 8px 6px; }
.vault-title { flex: 1; font-weight: 600; font-size: 13px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.vault-icon-btn { width: 22px; height: 22px; display: flex; align-items: center; justify-content: center; border-radius: 4px; cursor: pointer; color: var(--awd-text-2); font-size: 13px; }
.vault-icon-btn:hover, .vault-row-act:hover { background: var(--awd-accent-wash); color: var(--awd-accent-text); }
.vault-more-wrap { position: relative; }
.vault-more-menu { position: absolute; inset-inline-end: 0; top: 26px; min-width: 168px; padding: 4px; border-radius: 6px; border: 1px solid var(--awd-border); background: var(--awd-surface); box-shadow: var(--awd-shadow-md, 0 8px 24px rgba(0, 0, 0, 0.16)); z-index: 40; display: flex; flex-direction: column; gap: 2px; }
.vault-more-item { font-family: inherit; width: 100%; text-align: start; padding: 6px 10px; margin: 0; border: none; border-radius: 4px; background: transparent; color: var(--awd-text); font-size: 12.5px; line-height: 1.4; cursor: pointer; white-space: nowrap; }
.vault-more-item::after { border: none; }
.vault-more-item:hover { background: var(--awd-accent-wash); color: var(--awd-accent-text); }
.vault-search { margin: 0 8px 3px; padding: 4px 8px; height: 26px; font-size: 12px; border: 1px solid var(--awd-border-subtle); border-radius: 4px; background: var(--awd-surface); color: var(--awd-text); }
.vault-search-hint { display: block; margin: 0 10px 6px; font-size: 11px; color: var(--awd-text-3); line-height: 1.35; }
.vault-tree { flex: 1; min-height: 0; }
.vault-row { display: flex; align-items: center; gap: 4px; height: 26px; padding-inline-end: 6px; cursor: pointer; font-size: 13px; }
.vault-row:hover { background: var(--awd-accent-wash); }
.vault-row.active { background: var(--awd-accent-wash); color: var(--awd-accent-text); }
.vault-row-icon { width: 12px; color: var(--awd-text-3); font-size: 11px; text-align: center; }
.vault-row-name { flex: 1; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.vault-row-actions { display: none; gap: 2px; }
.vault-row:hover .vault-row-actions { display: flex; }
.vault-row-act { width: 18px; height: 18px; display: flex; align-items: center; justify-content: center; border-radius: 3px; font-size: 11px; color: var(--awd-text-3); }
.vault-foot { padding: 6px 8px; border-top: 1px solid var(--awd-border-subtle); }
.vault-sync { display: flex; align-items: center; gap: 6px; padding: 0 8px 6px; font-size: 11px; color: var(--awd-text-2); }
.vault-sync-text { flex: 1; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.vault-sync-dot { width: 7px; height: 7px; border-radius: 50%; background: var(--awd-text-3); flex-shrink: 0; }
.vault-sync-dot.s-idle { background: var(--awd-accent); }
.vault-sync-dot.s-syncing { background: var(--awd-info-text); }
.vault-sync-dot.s-offline, .vault-sync-dot.s-paused { background: var(--awd-warning-text); }
.vault-sync-dot.s-error, .vault-sync-dot.s-no_access { background: var(--awd-danger-text); }
.vault-sync-issues { margin: 0 8px 6px; display: flex; flex-direction: column; gap: 2px; }
.vault-sync-issue { font-size: 11px; color: var(--awd-text-2); cursor: pointer; word-break: normal; overflow-wrap: anywhere; }
.vault-sync-issue.warn { color: var(--awd-warning-text); cursor: default; }
.vault-sync-issue > :first-child { margin-inline-end: 6px; }
.vault-sync-issue .vault-link-btn { display: inline-block; margin-inline-end: 10px; }
.vault-row-sys { display: flex; color: var(--awd-accent-text); flex-shrink: 0; }
.vault-row-lock { display: flex; color: var(--awd-text-3); }
.vault-aside-tabs { display: flex; gap: 10px; margin-bottom: 4px; }
.vault-aside-tab { font-size: 12px; color: var(--awd-text-3); cursor: pointer; padding-bottom: 2px; }
.vault-aside-tab.active { color: var(--awd-text); border-bottom: 2px solid var(--awd-accent); }
.vault-warn { color: var(--awd-warning-text); font-size: 11px; }
.vault-main { flex: 1; min-width: 0; display: flex; flex-direction: column; }
.vault-banner { display: flex; align-items: center; gap: 12px; padding: 6px 12px; font-size: 12px; background: var(--awd-warning-soft); color: var(--awd-warning-text); }
.vault-placeholder { flex: 1; display: flex; flex-direction: column; align-items: center; justify-content: center; gap: 8px; color: var(--awd-text-2); padding: 24px; text-align: center; }
.vault-placeholder-title { font-size: 16px; font-weight: 600; color: var(--awd-text); }
.vault-placeholder-text { font-size: 13px; max-width: 420px; }
.vault-ws-onboarding .vault-aside { display: none; }
.vault-ws.is-stacked { position: relative; display: grid; grid-template-columns: 272px minmax(0, 1fr); grid-template-rows: minmax(0, 1fr) auto; }
.is-stacked > .vault-side { grid-row: 1 / 3; min-height: 0; }
.is-stacked > .vault-main { grid-column: 2; grid-row: 1; min-height: 0; }
.is-stacked > .vault-aside { grid-column: 2; grid-row: 2; width: auto; max-height: 168px; border-inline-start: none; border-top: 1px solid var(--awd-border-subtle); }
.vault-ws.is-narrow { grid-template-columns: minmax(0, 1fr); overflow: hidden; }
.is-narrow > .vault-main, .is-narrow > .vault-aside { grid-column: 1; }
.is-narrow > .vault-side { position: absolute; inset-block: 0; inset-inline-start: 0; z-index: 12; width: min(272px, 88%); visibility: hidden; transform: translateX(-100%); transition: transform var(--awd-motion-fast) ease-out, visibility 0s var(--awd-motion-fast); }
[dir="rtl"] .is-narrow > .vault-side { transform: translateX(100%); }
.vault-ws.is-list-open > .vault-side { visibility: visible; transform: none; box-shadow: var(--awd-shadow-md); transition: transform var(--awd-motion-fast) ease-out, visibility 0s; }
.vault-list-mask { position: absolute; inset: 0; z-index: 11; }
.vault-list-bar { display: flex; align-items: center; flex-shrink: 0; padding: 4px 8px; border-bottom: 1px solid var(--awd-border-subtle); }
.vault-list-btn { display: flex; align-items: center; gap: 6px; height: 26px; margin: 0; padding: 0 8px; border: none; border-radius: 4px; background: transparent; color: var(--awd-text-2); font-family: inherit; font-size: 12px; line-height: 26px; cursor: pointer; }
.vault-list-btn::after { border: none; }
.vault-list-btn:hover { background: var(--awd-accent-wash); color: var(--awd-accent-text); }
.vault-list-btn:focus-visible { outline: var(--awd-focus-width) solid var(--awd-accent-text); outline-offset: 1px; }
@media (prefers-reduced-motion: reduce) { .is-narrow > .vault-side { transition: none; } }
.vault-aside { width: 220px; flex-shrink: 0; border-inline-start: 1px solid var(--awd-border-subtle); padding: 10px 8px; overflow-y: auto; display: flex; flex-direction: column; gap: 4px; }
.vault-aside-title { font-size: 12px; font-weight: 600; color: var(--awd-text-2); margin-top: 6px; }
.vault-aside-hint { margin-top: auto; font-size: 11px; color: var(--awd-text-3); padding-top: 12px; }
.vault-hit { padding: 5px 6px; border-radius: 4px; cursor: pointer; display: flex; flex-direction: column; gap: 2px; }
.vault-hit:hover { background: var(--awd-accent-wash); }
.vault-hit-name { font-size: 12px; color: var(--awd-text); word-break: normal; overflow-wrap: anywhere; }
.vault-hit-name.unresolved { color: var(--awd-text-3); font-style: italic; }
.vault-hit-snip { font-size: 11px; color: var(--awd-text-3); word-break: break-word; }
.vault-empty { padding: 12px 8px; font-size: 12px; color: var(--awd-text-3); display: flex; flex-direction: column; gap: 6px; }
.vault-link-btn { color: var(--awd-accent-text); cursor: pointer; font-size: 12px; }
.vault-title[role="button"] { cursor: pointer; }
.vault-title:focus-visible { outline: var(--awd-focus-width, 2px) solid var(--awd-accent-text); outline-offset: 1px; border-radius: 3px; }
.vault-note-head { display: flex; align-items: center; gap: 10px; padding: 6px 12px; border-bottom: 1px solid var(--awd-border-subtle); font-size: 12px; min-height: 32px; flex-wrap: wrap; }
.vault-tag { font-size: 11px; line-height: 16px; padding: 0 6px; border-radius: 3px; border: 1px solid transparent; flex-shrink: 0; }
.vault-tag.is-checked { color: var(--awd-accent-text); background: var(--awd-accent-wash); }
.vault-tag.is-pending { color: var(--awd-text-3); border: 1px dashed var(--awd-border); }
.vault-note-meta { color: var(--awd-text-2); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; min-width: 0; flex: 0 1 auto; }
.vault-note-wait { color: var(--awd-text-3); margin-inline-start: auto; }
.vault-check-btn { font-family: inherit; margin: 0; margin-inline-start: auto; height: 26px; line-height: 24px; padding: 0 12px; font-size: 12px; border-radius: 4px; border: 1px solid transparent; background: var(--awd-accent); color: var(--awd-text-on-accent); cursor: pointer; }
.vault-check-btn::after { border: none; }
.vault-check-btn[disabled] { opacity: 0.5; }
.vault-check-btn:focus-visible, .vault-link-btn:focus-visible { outline: var(--awd-focus-width, 2px) solid var(--awd-accent-text); outline-offset: var(--awd-focus-offset, 2px); }
.vault-link-btn:hover { text-decoration: underline; }
:deep(.markdown-body .vault-link) { color: var(--awd-info-text); }
:deep(.markdown-body .vault-embed) { max-width: 100%; }
</style>
