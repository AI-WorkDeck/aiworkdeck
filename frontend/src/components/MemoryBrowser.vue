<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<template>
  <view v-awd-modal="inline ? false : onBackdropTap" v-if="open" :class="inline ? 'memory-inline' : 'memory-mask'" @tap="onBackdropTap">
    <view :class="inline ? 'memory-panel-inline' : 'memory-dialog'" @tap.stop>
      <view v-if="!inline" class="memory-header">
        <view>
          <text class="memory-title">{{ $t('chat.memoryTitle') }}</text>
          <text class="memory-subtitle">{{ $t('chat.memorySubtitle') }}</text>
        </view>
        <text :title="$t('common.close')" class="memory-close" @tap="$emit('close')">×</text>
      </view>

      <view class="memory-spaces">
        <view
          v-for="space in spaces"
          :key="space.id || space.scope"
          class="memory-space"
          :class="{ active: activeSpace && activeSpace.id === space.id, unavailable: !space.available }"
          @tap="space.available && selectSpace(space)"
        >
          <text>{{ spaceLabel(space) }}</text>
          <text v-if="!space.available" class="space-reason">{{ reasonText(space.reason, 'chat.memoryUnavailable') }}</text>
        </view>
      </view>

      <view v-if="loading" class="memory-loading">{{ $t('chat.memoryLoading') }}</view>
      <view v-else-if="loadError" class="memory-error">
        <text>{{ loadError }}</text>
        <text class="memory-link" @tap="loadSpaces">{{ $t('chat.memoryRetry') }}</text>
      </view>
      <!-- 多人项目：核心信息卡与项目记忆别人也看得到（dev-board#2669）；单人项目与个人记忆不显示 -->
      <view v-if="!loading && !loadError && showSharedNotice" class="memory-shared-notice" role="note" data-shared-notice>{{ $t('chat.memorySharedNotice') }}</view>
      <view v-if="!loading && !loadError && facts" class="memory-facts">
        <view class="memory-facts-head">
          <text class="memory-facts-title">{{ $t('fileTree.aiFactsTitle') }}</text>
          <text v-if="activeSpace && activeSpace.writable" class="memory-button danger" role="button" tabindex="0" @click="confirmClearFacts" @keydown.enter="confirmClearFacts">{{ $t('fileTree.aiFactsClear') }}</text>
        </view>
        <text class="memory-hint">{{ $t('fileTree.aiFactsNote') }}</text>
        <text class="memory-facts-text">{{ facts }}</text>
      </view>
      <view v-if="!loading && !loadError" :class="inline ? 'memory-body memory-body-inline' : 'memory-body'">
        <view class="memory-files">
          <view class="memory-files-head">
            <text>{{ $t('chat.memoryFiles') }}</text>
            <text v-if="activeSpace && activeSpace.writable" class="memory-link" @tap="showCreate = true">{{ $t('chat.memoryNewTopic') }}</text>
          </view>
          <view v-if="showCreate" class="memory-create">
            <input ref="topicInput" v-model="newTopic" class="memory-create-input" :maxlength="-1" :placeholder="$t('chat.memoryTopicPlaceholder')" @confirm="createTopic" />
            <text class="memory-link" @tap="createTopic">{{ $t('chat.memoryCreate') }}</text>
          </view>
          <view
            v-for="file in files"
            :key="file.path"
            class="memory-file"
            :class="{ active: current && current.path === file.path }"
            @tap="openFile(file.path)"
          >
            <!-- 标题取自文件的一级标题：在中文界面建的个人记忆是「个人记忆」，英文界面按界面语言显示（文件内容不改） -->
            <text class="memory-file-title">{{ serverLabel(file.title) || file.path }}</text>
            <text class="memory-file-path">{{ file.path }}</text>
          </view>
        </view>

        <view class="memory-editor">
          <template v-if="current">
            <view class="memory-meta">
              <text>{{ spaceLabel(activeSpace) }} / {{ current.path }}</text>
              <text>
                <text v-if="hasUnsavedChanges" class="memory-unsaved">{{ $t('chat.memoryUnsaved') }} · </text>{{ $t('chat.memoryRevision', { revision: current.revision }) }} · {{ formatUpdated(current.updatedAt) }}
              </text>
            </view>
            <view v-if="draftTooLarge" class="memory-conflict">{{ $t('chat.memoryTooLarge') }}</view>
            <view v-if="!canWrite" class="memory-readonly">
              {{ reasonText(activeSpace.reason, 'chat.memoryReadOnly') }}
            </view>
            <view v-if="conflict" class="memory-conflict">
              <text>{{ $t('chat.memoryConflict') }}</text>
              <view class="memory-conflict-actions">
                <text class="memory-link" @tap="useServerVersion">{{ $t('chat.memoryUseServer') }}</text>
                <text class="memory-link" @tap="saveCurrent">{{ $t('chat.memorySaveMine') }}</text>
              </view>
            </view>
            <view v-if="current.path === 'remember.md'" class="memory-hint">{{ $t('chat.memoryRememberHint') }}</view>
            <!-- maxlength=-1：uni-h5 的 textarea 缺省只许 140 字；上限按契约 128 KiB 在保存时校验 -->
            <textarea ref="editor" v-model="draft" class="memory-textarea" :maxlength="-1" :disabled="!canWrite"></textarea>
            <view v-if="relativeLinks.length" class="memory-related">
              <text class="memory-related-label">{{ $t('chat.memoryLinkedFiles') }}</text>
              <text v-for="link in relativeLinks" :key="link.path" class="memory-link" @tap="openFile(link.path)">{{ link.label }}</text>
            </view>
            <view class="memory-actions">
              <text class="memory-button" @tap="downloadCurrent">{{ $t('chat.memoryDownload') }}</text>
              <text v-if="current.path !== 'remember.md'" class="memory-button danger" :class="{ disabled: !canWrite }" @tap="canWrite && confirmDelete()">{{ $t('chat.memoryDelete') }}</text>
              <text class="memory-button primary" :class="{ disabled: !canWrite || saving }" @tap="canWrite && !saving && saveCurrent()">{{ saving ? $t('chat.memorySaving') : $t('chat.save') }}</text>
            </view>
          </template>
          <text v-else class="memory-empty">{{ $t('chat.memorySelectFile') }}</text>
        </view>
      </view>
    </view>
  </view>
</template>

<script>
import { errorText } from '@/utils/errorToast.js'
import { displayServerLabel } from '@/utils/serverLabels.js'
import { PROJECT_MEMBERS_CHANGED, readProjectSharing } from '@/utils/projectSharing.js'
import {
  checkCloud,
  clearMemoryFacts,
  deleteMemoryFile,
  downloadMemoryFile,
  getCloudMembers,
  getMemoryFacts,
  getMemoryFile,
  getMemoryFiles,
  getMemorySpaces,
  getProjectMembers,
  saveMemoryFile,
} from '@/services/api.js'
import { joinManagedBlock, markdownFileLinks, memoryReasonText, splitManagedBlock } from '@/composables/memoryBrowserState.mjs'
import { setGlobalOverlay } from '@/utils/overlayState.js'

const MAX_MEMORY_BYTES = 128 * 1024
// 弹窗态持有全局 overlay 的实例键序号（每个 MemoryBrowser 实例一个）
let overlayInstanceSeq = 0

export default {
  name: 'MemoryBrowser',
  emits: ['close'],
  props: {
    open: { type: Boolean, default: false },
    projectId: { type: [String, Number], default: null },
    // 内嵌态（设置页「记忆」栏目直接嵌入）：不带遮罩、不带关闭钮，也不接管桌面端
    // BrowserView 遮挡——它不是全屏浮层，本来就不挡任何东西。
    // 弹窗态保留给独立宿主；工作台聊天入口统一打开设置标签。
    inline: { type: Boolean, default: false },
    // 'project'：从「查看并清理」进来，先停在本项目的记忆（dev-board#2801）
    scope: { type: String, default: '' },
    // 「AI 记住的」已经一条条列在前一页，这里只放较长的笔记（dev-board#2816）
    hideKept: { type: Boolean, default: false },
  },
  data() {
    return {
      spaces: [], activeSpace: null, facts: '', files: [], current: null, draft: '', serverDraft: '',
      // remember.md's server-managed topic block, kept out of the editable text (see splitManagedBlock)
      managedBlock: null,
      loading: false, saving: false, loadError: '', conflict: false,
      showCreate: false, newTopic: '',
      viewGeneration: 0, currentSpaceId: null,
      // 项目里有没有别的成员：决定上方那句「项目成员都能看到」显示与否
      sharedProject: false, sharingTurn: 0, sharingProjectId: null,
      // 弹窗态是否正持有全局 overlay：只在这个标志与目标状态不同的那一刻才调用
      // setGlobalOverlay。持有者键按实例唯一，
      // 见 utils/overlayState.js 的按持有者记账。
      overlayHeld: false,
      overlayKey: `memory-browser:${++overlayInstanceSeq}`,
    }
  },
  computed: {
    showSharedNotice() {
      return !!(this.sharedProject && this.activeSpace && this.activeSpace.scope === 'project'
        && this.activeSpace.available !== false && String(this.sharingProjectId) === String(this.projectId))
    },
    canWrite() {
      return !!(this.activeSpace && this.activeSpace.writable && this.current
        && this.currentSpaceId === this.activeSpace.id && this.current.writable !== false)
    },
    hasUnsavedChanges() {
      return !!this.current && this.draft !== this.serverDraft
    },
    // 与后端 MemoryDocumentService 同一口径：UTF-8 字节数不超过 128 KiB
    draftTooLarge() {
      return new TextEncoder().encode(this.fullDraft).length > MAX_MEMORY_BYTES
    },
    // What gets saved: the edited text with the hidden topic block put back.
    fullDraft() {
      return joinManagedBlock(this.draft, this.managedBlock)
    },
    // Includes the hidden topic list, so its topics stay one click away.
    relativeLinks() {
      return this.current
        ? markdownFileLinks(this.fullDraft, this.current.path, this.files.map((file) => file.path))
        : []
    },
  },
  watch: {
    open(value) {
      if (value) this.loadSpaces()
      else this.viewGeneration += 1
      this.syncOverlay(value)
    },
    projectId() {
      if (this.open) this.loadSpaces()
    },
    scope(value) {
      const space = value && this.spaces.find((item) => item.available && item.scope === value)
      if (this.open && space && !this.hasUnsavedChanges) this.selectSpace(space)
    },
  },
  mounted() {
    if (this.open) this.loadSpaces()
    this.syncOverlay(this.open)
    if (typeof uni !== 'undefined' && typeof uni.$on === 'function') uni.$on(PROJECT_MEMBERS_CHANGED, this.onMembersChanged)
  },
  beforeUnmount() {
    if (typeof uni !== 'undefined' && typeof uni.$off === 'function') uni.$off(PROJECT_MEMBERS_CHANGED, this.onMembersChanged)
    // 面板卸载时弹窗仍开着的话（切标签/切会话把组件整个销毁），持有的那一份
    // 计数必须还回去，否则 BrowserView 会永远被藏着。
    this.syncOverlay(false)
  },
  methods: {
    serverLabel(text) { return displayServerLabel(this.$t.bind(this), text) },
    reasonText(reason, fallbackKey) { return memoryReasonText(this.$t.bind(this), reason, fallbackKey) },
    // Server content -> editable text; remembers the managed block for the next save.
    takeServerContent(content) {
      const split = splitManagedBlock(content)
      this.managedBlock = split.block ? split : null
      return split.text
    },
    // 内嵌态从不接触全局 overlay；弹窗态只在目标值与当前持有状态不同时才调用
    // setGlobalOverlay，天然幂等——重复的 open→open 或 close→close 不会
    // 误多算/误多减一次引用计数（见 utils/overlayState.js）。
    syncOverlay(active) {
      if (this.inline) return
      const want = !!active
      if (want === this.overlayHeld) return
      setGlobalOverlay(want, this.overlayKey)
      this.overlayHeld = want
    },
    onBackdropTap() {
      if (!this.inline) this.$emit('close')
    },
    scopeLabel(scope) {
      return this.$t(`chat.memoryScope${String(scope || '').replace(/^./, (c) => c.toUpperCase())}`)
    },
    // BUG-44：user/team/firm 是固定词汇，一律走 i18n（忽略后端下发的中文
    // label），跟随界面语言切换；project 空间的 label 是真实项目名，原样展示。
    spaceLabel(space) {
      if (!space) return ''
      // 项目空间没有项目名时服务端写的是「项目记忆」，同样按界面语言显示；
      // 不可用的项目页签（没开项目 / 无权访问）没有真实项目名，一律用页签词汇（dev-board#2139）
      if (space.scope !== 'project' || space.available === false) return this.scopeLabel(space.scope)
      return displayServerLabel(this.$t.bind(this), space.label) || this.scopeLabel(space.scope)
    },
    formatUpdated(value) {
      if (!value) return this.$t('chat.memoryUnknownTime')
      try { return new Intl.DateTimeFormat(this.$i18n?.locale || 'zh-CN', { calendar: 'gregory', dateStyle: 'medium', timeStyle: 'short' }).format(new Date(value)) } catch (e) { return String(value) }
    },
    listed(data) {
      const files = Array.isArray(data) ? data : []
      return this.hideKept ? files.filter((file) => !file.path.startsWith('kept/')) : files
    },
    // 加人、移人、案件库名单版本变了时工作台会广播（见 utils/projectSharing.js）：页面开着也立刻跟上
    onMembersChanged(payload) {
      if (this.open && payload && String(payload.projectId) === String(this.projectId)) this.refreshSharing()
    },
    async refreshSharing() {
      const turn = ++this.sharingTurn
      const projectId = this.projectId
      if (String(this.sharingProjectId) !== String(projectId)) this.sharedProject = false
      let shared = false
      try {
        shared = await readProjectSharing(projectId, { getProjectMembers, checkCloud, getCloudMembers })
      } catch (e) {
        shared = false
      }
      if (turn !== this.sharingTurn || String(projectId) !== String(this.projectId)) return
      this.sharedProject = shared
      this.sharingProjectId = projectId
    },
    async loadSpaces() {
      this.refreshSharing()
      const generation = ++this.viewGeneration
      this.loading = true
      this.loadError = ''
      try {
        const data = await getMemorySpaces(this.projectId || undefined)
        if (!this.isActiveRequest(null, generation)) return
        this.spaces = Array.isArray(data) ? data : []
        const preferred = (this.scope && this.spaces.find((space) => space.available && space.scope === this.scope))
          || this.spaces.find((space) => space.available && space.id === this.activeSpace?.id)
          || this.spaces.find((space) => space.available)
        if (preferred) await this.selectSpace(preferred, generation)
      } catch (e) {
        if (this.isActiveRequest(null, generation)) {
          this.loadError = e.message || this.$t('chat.memoryLoadFailed')
        }
      } finally {
        if (this.viewGeneration === generation) this.loading = false
      }
    },
    isActiveRequest(spaceId, generation) {
      return this.open && this.viewGeneration === generation
        && (spaceId == null || this.activeSpace?.id === spaceId)
    },
    isCurrentFile(spaceId, path, generation) {
      return this.isActiveRequest(spaceId, generation)
        && this.currentSpaceId === spaceId && this.current?.path === path
    },
    currentTarget() {
      if (!this.activeSpace || !this.current || this.currentSpaceId !== this.activeSpace.id) return null
      return {
        spaceId: this.activeSpace.id,
        path: this.current.path,
        revision: this.current.revision,
        generation: this.viewGeneration,
      }
    },
    async selectSpace(space, inheritedGeneration = null) {
      const generation = inheritedGeneration == null ? ++this.viewGeneration : inheritedGeneration
      if (generation !== this.viewGeneration) return
      this.loading = true
      this.loadError = ''
      this.activeSpace = space
      this.facts = ''
      this.files = []
      this.current = null
      this.currentSpaceId = null
      this.draft = ''
      this.conflict = false
      try {
        const data = await getMemoryFiles(space.id)
        const facts = space.scope === 'project' ? await getMemoryFacts(space.id) : null
        if (!this.isActiveRequest(space.id, generation)) return
        this.facts = facts?.content || ''
        this.files = this.listed(data)
        const first = this.files.find((file) => file.path === 'remember.md') || this.files[0]
        if (first) await this.openFile(first.path, generation)
      } catch (e) {
        if (this.isActiveRequest(space.id, generation)) {
          this.loadError = e.message || this.$t('chat.memoryLoadFailed')
        }
      } finally {
        if (this.viewGeneration === generation) this.loading = false
      }
    },
    async openFile(path, inheritedGeneration = null) {
      if (!this.activeSpace || !path) return
      const spaceId = this.activeSpace.id
      const generation = inheritedGeneration == null ? ++this.viewGeneration : inheritedGeneration
      try {
        const file = await getMemoryFile(spaceId, path)
        if (!this.isActiveRequest(spaceId, generation)) return
        this.current = file
        this.currentSpaceId = spaceId
        this.draft = this.takeServerContent(file.content)
        this.serverDraft = this.draft
        this.conflict = false
      } catch (e) {
        if (this.isActiveRequest(spaceId, generation)) {
          uni.showToast({ title: errorText(e, this.$t('chat.memoryLoadFailed')), icon: 'none' })
        }
      }
    },
    // uni 的 v-model 有 100ms 节流：打完字立刻点保存/创建时 data 里还是旧值，末尾几个字会丢。
    // 取值优先级：confirm 事件自带的值（同 utils/identityProfile.js 的 submittedInputValue）
    // → 控件当下的 DOM 值 → v-model 的值。
    liveFieldValue(refName, fallback, event) {
      const submitted = event && event.detail ? event.detail.value : undefined
      if (typeof submitted === 'string') return submitted
      const ref = this.$refs && this.$refs[refName]
      const root = ref && (ref.$el || ref)
      const field = !root ? null
        : typeof root.matches === 'function' && root.matches('textarea, input') ? root
          : typeof root.querySelector === 'function' ? root.querySelector('textarea, input') : null
      return field && typeof field.value === 'string' ? field.value : fallback
    },
    async createTopic(event) {
      if (!this.activeSpace || !this.activeSpace.writable) return
      this.newTopic = this.liveFieldValue('topicInput', this.newTopic, event)
      let path = this.newTopic.trim().replace(/\\/g, '/')
      if (!path) return
      if (!path.toLowerCase().endsWith('.md')) path += '.md'
      if (path.startsWith('/') || path.split('/').includes('..')) {
        uni.showToast({ title: this.$t('chat.memoryInvalidPath'), icon: 'none' })
        return
      }
      const spaceId = this.activeSpace.id
      const generation = this.viewGeneration
      try {
        const file = await saveMemoryFile({ spaceId, path, content: `# ${path.replace(/\.md$/i, '')}\n`, expectedRevision: 0 })
        if (!this.isActiveRequest(spaceId, generation)) return
        this.showCreate = false
        this.newTopic = ''
        await this.refreshFiles(spaceId, generation)
        if (this.isActiveRequest(spaceId, generation)) await this.openFile(file.path, generation)
      } catch (e) {
        if (this.isActiveRequest(spaceId, generation)) {
          uni.showToast({ title: errorText(e, this.$t('chat.memorySaveFailed')), icon: 'none' })
        }
      }
    },
    async refreshFiles(spaceId = this.activeSpace?.id, generation = this.viewGeneration) {
      if (!spaceId) return
      const data = await getMemoryFiles(spaceId)
      if (!this.isActiveRequest(spaceId, generation)) return
      this.files = this.listed(data)
    },
    async saveCurrent() {
      if (!this.canWrite || this.saving) return
      const target = this.currentTarget()
      if (!target) return
      this.draft = this.liveFieldValue('editor', this.draft)
      if (this.draftTooLarge) {
        uni.showToast({ title: this.$t('chat.memoryTooLarge'), icon: 'none' })
        return
      }
      const edited = this.draft
      const content = this.fullDraft
      this.saving = true
      try {
        const file = await saveMemoryFile({
          spaceId: target.spaceId,
          path: target.path,
          content,
          expectedRevision: target.revision,
        })
        if (!this.isCurrentFile(target.spaceId, target.path, target.generation)) return
        const hasNewerDraft = this.draft !== edited
        this.current = file
        this.currentSpaceId = target.spaceId
        this.serverDraft = this.takeServerContent(file.content)
        if (!hasNewerDraft) this.draft = this.serverDraft
        this.conflict = false
        await this.refreshFiles(target.spaceId, target.generation)
        uni.showToast({ title: this.$t('chat.memorySaved'), icon: 'success' })
      } catch (e) {
        if (e && e.status === 409 && this.isCurrentFile(target.spaceId, target.path, target.generation)) {
          const latest = await getMemoryFile(target.spaceId, target.path)
          if (!this.isCurrentFile(target.spaceId, target.path, target.generation)) return
          const mine = this.draft
          this.current = latest
          this.currentSpaceId = target.spaceId
          this.serverDraft = this.takeServerContent(latest.content)
          this.draft = mine
          this.conflict = true
        } else if (this.isCurrentFile(target.spaceId, target.path, target.generation)) {
          uni.showToast({ title: errorText(e, this.$t('chat.memorySaveFailed')), icon: 'none' })
        }
      } finally {
        this.saving = false
      }
    },
    useServerVersion() {
      this.draft = this.serverDraft
      this.conflict = false
    },
    confirmClearFacts() {
      const spaceId = this.activeSpace?.id
      if (!spaceId || !this.activeSpace.writable) return
      uni.showModal({
        title: this.$t('fileTree.aiFactsClear'),
        content: this.$t('fileTree.aiFactsClearConfirm'),
        success: async (result) => {
          if (!result.confirm) return
          try {
            await clearMemoryFacts(spaceId)
            if (this.activeSpace?.id === spaceId) this.facts = ''
            uni.showToast({ title: this.$t('fileTree.aiFactsCleared'), icon: 'none' })
          } catch (e) {
            uni.showToast({ title: errorText(e, this.$t('chat.memoryDeleteFailed')), icon: 'none' })
          }
        },
      })
    },
    confirmDelete() {
      const target = this.currentTarget()
      if (!target) return
      uni.showModal({
        title: this.$t('chat.memoryDeleteTitle'),
        content: this.$t('chat.memoryDeleteConfirm', { path: target.path }),
        success: async (result) => { if (result.confirm) await this.deleteCurrent(target) },
      })
    },
    async deleteCurrent(target = this.currentTarget()) {
      if (!target) return
      try {
        await deleteMemoryFile(target.spaceId, target.path, target.revision)
        if (!this.isCurrentFile(target.spaceId, target.path, target.generation)) return
        const generation = ++this.viewGeneration
        this.current = null
        this.currentSpaceId = null
        this.draft = ''
        await this.refreshFiles(target.spaceId, generation)
        if (!this.isActiveRequest(target.spaceId, generation)) return
        const next = this.files.find((file) => file.path === 'remember.md') || this.files[0]
        if (next) await this.openFile(next.path, generation)
      } catch (e) {
        if (!this.isCurrentFile(target.spaceId, target.path, target.generation)) return
        if (e && e.status === 409) await this.openFile(target.path)
        uni.showToast({ title: errorText(e, this.$t('chat.memoryDeleteFailed')), icon: 'none' })
      }
    },
    async downloadCurrent() {
      const target = this.currentTarget()
      if (!target) return
      try {
        const bytes = await downloadMemoryFile(target.spaceId, target.path)
        const blob = new Blob([bytes], { type: 'text/markdown;charset=utf-8' })
        const url = URL.createObjectURL(blob)
        const anchor = document.createElement('a')
        anchor.href = url
        anchor.download = target.path.split('/').pop()
        anchor.click()
        setTimeout(() => URL.revokeObjectURL(url), 0)
      } catch (e) {
        uni.showToast({ title: errorText(e, this.$t('chat.memoryDownloadFailed')), icon: 'none' })
      }
    },
  },
}
</script>

<style scoped>
.memory-mask { position: fixed; inset: 0; z-index: 3200; display: flex; align-items: center; justify-content: center; padding: 24px; background: var(--awd-overlay); backdrop-filter: blur(var(--awd-blur-scrim)); }
.memory-dialog { width: min(900px, 92vw); height: min(680px, 88vh); display: flex; flex-direction: column; overflow: hidden; border-radius: 12px; background: var(--awd-surface); box-shadow: 0 20px 50px rgba(0,0,0,.18); }
/* 内嵌态：设置页「记忆」栏目直接嵌入，不是全屏浮层——不设遮罩、不设固定定位，
   高度随内容区自适应，只保证编辑器区域至少 360px 高（见 .memory-body-inline）。 */
.memory-inline { display: block; width: 100%; container: memory-panel / inline-size; }
.memory-panel-inline { width: 100%; display: flex; flex-direction: column; overflow: hidden; background: var(--awd-surface); }
.memory-body-inline { min-height: 360px; }
.memory-body-inline .memory-textarea { min-height: 360px; }
.memory-header { display: flex; justify-content: space-between; align-items: flex-start; padding: 18px 20px 12px; border-bottom: 1px solid var(--awd-border); }
.memory-title { display: block; color: var(--awd-text); font-size: 18px; font-weight: 600; }
.memory-subtitle { display: block; margin-top: 3px; color: var(--awd-text-3); font-size: 12px; }
.memory-close { padding: 0 4px; color: var(--awd-text-2); font-size: 24px; cursor: pointer; }
.memory-spaces { display: flex; gap: 8px; padding: 10px 20px; border-bottom: 1px solid var(--awd-border-subtle); }
.memory-space { display: flex; align-items: center; gap: 5px; padding: 6px 10px; border-radius: 7px; background: var(--awd-bg); color: var(--awd-text-2); font-size: 12px; cursor: pointer; }
.memory-space.active { background: var(--awd-accent-soft); color: var(--awd-accent-text); }
.memory-space.unavailable { opacity: .5; cursor: default; }
.space-reason { font-size: 10px; }
.memory-loading,.memory-error,.memory-empty { margin: auto; color: var(--awd-text-3); font-size: 13px; }
.memory-error { display: flex; gap: 10px; }
.memory-facts { flex-shrink: 0; padding: 10px 20px; border-bottom: 1px solid var(--awd-border); }
.memory-facts-head { display: flex; justify-content: space-between; align-items: center; gap: 10px; }
.memory-facts-title { color: var(--awd-text); font-size: 12px; font-weight: 600; }
.memory-facts-text { display: block; max-height: 160px; margin-top: 6px; overflow-y: auto; white-space: pre-wrap; overflow-wrap: anywhere; color: var(--awd-text-2); font-size: 12px; line-height: 1.6; }
.memory-body { min-height: 0; flex: 1; display: flex; }
.memory-files { width: 220px; flex-shrink: 0; overflow-y: auto; padding: 10px; border-right: 1px solid var(--awd-border); background: var(--awd-bg); }
.memory-files-head { display: flex; justify-content: space-between; padding: 4px 6px 9px; color: var(--awd-text-2); font-size: 12px; font-weight: 600; }
.memory-file { padding: 8px; border-radius: 6px; cursor: pointer; }
.memory-file:hover,.memory-file.active { background: var(--awd-accent-soft); }
.memory-file-title,.memory-file-path { display: block; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.memory-file-title { color: var(--awd-text); font-size: 12px; }
.memory-file-path { margin-top: 2px; color: var(--awd-text-3); font-size: 10px; }
.memory-create { display: flex; gap: 5px; align-items: center; margin-bottom: 6px; }
.memory-create-input { min-width: 0; flex: 1; height: 26px; padding: 0 6px; border: 1px solid var(--awd-border); border-radius: 5px; background: var(--awd-surface); font-size: 11px; }
.memory-editor { min-width: 0; flex: 1; display: flex; flex-direction: column; padding: 14px; }
.memory-meta { display: flex; justify-content: space-between; gap: 12px; margin-bottom: 8px; color: var(--awd-text-3); font-size: 11px; }
.memory-unsaved { color: var(--awd-accent-text); }
.memory-readonly,.memory-conflict { margin-bottom: 8px; padding: 7px 9px; border-radius: 6px; background: var(--awd-warning-soft, #fff6df); color: var(--awd-text-2); font-size: 11px; }
.memory-hint { margin-bottom: 8px; color: var(--awd-text-3); font-size: 11px; }
.memory-shared-notice { flex-shrink: 0; padding-block: 8px; padding-inline: 20px; border-bottom: 1px solid var(--awd-border); background: var(--awd-warning-soft); color: var(--awd-text-2); font-size: 12px; line-height: 1.6; text-align: start; }
.memory-conflict { display: flex; justify-content: space-between; gap: 10px; }
.memory-conflict-actions { display: flex; gap: 10px; }
.memory-textarea { width: 100%; min-height: 0; flex: 1; box-sizing: border-box; padding: 12px; border: 1px solid var(--awd-border); border-radius: 8px; background: var(--awd-bg); color: var(--awd-text); font: 12px/1.6 ui-monospace, SFMono-Regular, Menlo, monospace; }
.memory-related { display: flex; gap: 8px; align-items: center; padding-top: 8px; font-size: 11px; }
.memory-related-label { color: var(--awd-text-3); }
.memory-link { color: var(--awd-accent-text); cursor: pointer; }
.memory-actions { display: flex; justify-content: flex-end; gap: 8px; padding-top: 10px; }
.memory-button { padding: 6px 11px; border: 1px solid var(--awd-border); border-radius: 6px; color: var(--awd-text-2); font-size: 12px; cursor: pointer; }
.memory-button.primary { border-color: var(--awd-accent); background: var(--awd-accent); color: var(--awd-text-on-accent); }
.memory-button.danger { color: var(--awd-danger); }
.memory-button.disabled { opacity: .4; cursor: default; }

/* 设置页可能处于分屏或对话画布，按面板宽度而不是整窗宽度安排编辑区。 */
@container memory-panel (max-width: 620px) {
  .memory-spaces { padding: 8px 12px; overflow-x: auto; }
  .memory-space { flex-shrink: 0; }
  .memory-body-inline { flex-direction: column; }
  .memory-files { width: auto; max-height: 150px; border-right: 0; border-bottom: 1px solid var(--awd-border); }
  .memory-editor { padding: 10px; }
  .memory-meta { flex-direction: column; gap: 3px; }
  .memory-related,.memory-actions { flex-wrap: wrap; }
  .memory-button { white-space: nowrap; }
}

@media (max-width: 620px) {
  .memory-mask { padding: 8px; }
  .memory-dialog { width: 100%; height: 94vh; }
  .memory-header { padding: 12px; }
  .memory-spaces { padding: 8px 12px; overflow-x: auto; }
  .memory-space { flex-shrink: 0; }
  .memory-body,.memory-body-inline { flex-direction: column; }
  .memory-files { width: auto; max-height: 150px; border-right: 0; border-bottom: 1px solid var(--awd-border); }
  .memory-editor { padding: 10px; }
  .memory-meta { flex-direction: column; gap: 3px; }
  .memory-related,.memory-actions { flex-wrap: wrap; }
}
</style>
