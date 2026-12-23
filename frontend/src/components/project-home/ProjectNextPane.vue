<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!--
  项目概览的中间主列（dev-board#2641）：打开案子，我现在该做什么。
  顺序固定：主角 → 之后的任务 → 最近文件 → 最近对话。

  两个宿主：工作台中栏（没有打开任何标签时，取代「选择文件开始工作」），以及 pages/project-home 直链页。
  规则（谁当主角、给哪些按钮、切几行、时间怎么说）全在 overviewNext.js；数据读 projectOverviewStore 与
  taskStore，与左栏 ProjectHomePane 共用，不各取一遍。组件自己不跳页、不开弹窗，一律 emit 给宿主。

  权限：canEdit 为假时不出现任何写操作，投放区与拖入导入一并没有；isClient 时没有主角，
  任务只列标题与日期、点不开，不取文件树与对话，任何地方不出现文件名、负责人与对话标题。宿主还没确认身份（accessReady=false）时先不画，
  确认过之后身份重查期间沿用上一次的结论，按钮不闪。
-->
<template>
  <view
    class="project-next-pane awd-hairline-scroll"
    :data-awd-file-drop="acceptsDrop ? '' : null"
    @dragenter="onDragOver"
    @dragover="onDragOver"
    @dragleave="onDragLeave"
    @drop="onDrop"
  >
    <view class="next-column">
      <!-- 主角 -->
      <view v-if="hero && hero.kind !== 'empty'" class="next-hero" :data-hero="hero.kind">
        <view :key="heroKey" class="next-hero-text">
          <text class="next-hero-eyebrow">{{ $t(hero.kind === 'file' ? 'projects.next.recentEyebrow' : 'projects.next.eyebrow') }}</text>
          <component
            :is="'button'"
            v-if="hero.kind === 'task' && rules.canEdit"
            type="button"
            class="next-hero-title is-link"
            :title="heroTitle"
            @click="$emit('open-task', hero.task)"
          ><span class="next-hero-title-text" dir="auto">{{ heroTitle }}</span></component>
          <view v-else-if="hero.kind === 'file'" class="next-hero-title" :title="heroTitle"><FileNameText :name="heroTitle" /></view>
          <view v-else class="next-hero-title" :title="heroTitle"><span class="next-hero-title-text" dir="auto">{{ heroTitle }}</span></view>

          <view v-if="heroTime" class="next-hero-meta">
            <text class="next-hero-when" :class="heroTime.tone && 'is-' + heroTime.tone">{{ heroTime.lead }}</text>
            <text v-if="heroTime.rest" class="next-hero-date">{{ '· ' + heroTime.rest }}</text>
            <component :is="'button'" v-if="peersLabel" type="button" class="next-link next-hero-peers" @click="expandPeers">{{ peersLabel }}</component>
          </view>
        </view>

        <view v-if="addingNext" class="next-hero-actions">
          <component
            :is="'input'"
            ref="nextInput"
            class="next-input"
            type="text"
            maxlength="2048"
            :value="nextDraft"
            :placeholder="$t('projects.placeholderNextStep')"
            :aria-label="$t('projects.next.addNextStep')"
            @input="nextDraft = $event.target.value"
            @keydown.enter="submitNextStep"
            @keydown.esc.stop="cancelNextStep"
          />
        </view>
        <view v-else-if="actions.length" class="next-hero-actions">
          <template v-for="action in actions" :key="action.key">
            <component
              :is="'button'"
              v-if="action.key === 'open'"
              type="button"
              class="next-btn is-primary next-open"
              :title="action.file.fileName"
              :aria-label="$t('projects.next.open', { name: action.file.fileName })"
              @click="$emit('open-file', { fileId: action.file.fileId })"
            ><template v-if="action.short">{{ $t('projects.next.openShort') }}</template><template v-else><span v-if="openLabel[0]" class="next-open-verb">{{ openLabel[0] }}</span><FileNameText :name="action.file.fileName" /><span v-if="openLabel[1]" class="next-open-verb">{{ openLabel[1] }}</span></template></component>
            <component
              :is="'button'"
              v-else-if="action.key === 'complete'"
              type="button"
              class="next-btn next-complete"
              @click="complete(hero.kind === 'next' ? null : hero.task)"
            >{{ $t('projects.next.complete') }}</component>
            <component
              :is="'button'"
              v-else
              type="button"
              class="next-link next-add-next"
              @click="startNextStep"
            ><LinkGlyph name="plus" />{{ $t('projects.next.addNextStep') }}</component>
          </template>
        </view>
      </view>

      <!-- 刚完成的那件：撤销 -->
      <Transition name="next-undo">
      <view v-if="undoBar" class="next-undo" role="status" @mouseenter="holdUndo" @mouseleave="releaseUndo">
        <text class="next-undo-text" :title="undoBar.title">{{ undoBar.blocked ? $t('projects.next.undoBlocked') : $t('projects.next.completed', { title: undoBar.title }) }}</text>
        <component :is="'button'" v-if="!undoBar.blocked" ref="undoButton" type="button" class="next-link next-undo-btn" @click="undo">{{ $t('projects.next.undo') }}</component>
      </view>
      </Transition>

      <AwdInlineError v-if="settled && loadError" :error="loadError" @retry="refresh" @refresh="refresh" />

      <!-- 空项目 -->
      <template v-if="showDropZone">
        <view class="next-drop" :class="{ 'is-active': dropActive || importing }" :aria-busy="importing ? 'true' : null">
          <text class="next-drop-title">{{ $t('projects.next.dropTitle') }}</text>
          <component :is="'button'" type="button" class="next-btn next-choose" :disabled="importing" @click="$emit('choose-files')">{{ $t('projects.next.chooseFiles') }}</component>
        </view>
      </template>
      <text v-else-if="showNothing" class="next-nothing">{{ $t('projects.next.nothingYet') }}</text>

      <!-- 之后的任务 -->
      <view v-if="showTasks" class="next-group next-tasks">
        <view class="next-group-head">
          <text class="next-group-title" role="heading" aria-level="2">{{ $t(hero && (hero.kind === 'task' || hero.kind === 'next') ? 'projects.next.tasksTitle' : 'projects.next.tasksTitlePlain') }}</text>
          <component :is="'button'" v-if="rules.canEdit" type="button" class="next-link next-add-task" @click="$emit('open-task', null)"><LinkGlyph name="plus" />{{ $t('projects.next.addTask') }}</component>
        </view>
        <TransitionGroup name="next-row" tag="div" class="next-rows">
          <view v-for="row in taskRows" :key="row.key" class="next-row next-task-row" :data-row-key="row.key">
            <component
              :is="'button'"
              v-if="rules.canEdit"
              type="button"
              class="next-check"
              :title="$t('projects.next.complete')"
              :aria-label="$t('projects.next.complete') + ' ' + row.title"
              @click="complete(row.task)"
            ><svg viewBox="0 0 24 24" fill="none" aria-hidden="true"><path v-for="d in GLYPHS.check" :key="d" :d="d" stroke="currentColor" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round" /></svg></component>
            <component
              :is="rules.canEdit && row.task ? 'button' : 'div'"
              :type="rules.canEdit && row.task ? 'button' : null"
              class="next-row-main"
              :class="{ 'is-static': !rules.canEdit || !row.task }"
              @click="rules.canEdit && row.task && $emit('open-task', row.task)"
            >
              <span class="next-row-title" :title="row.title"><span class="next-row-title-text" dir="auto">{{ row.title }}</span></span>
              <span v-if="row.assignee" class="next-row-meta next-row-assignee" :title="row.assignee">{{ row.assignee }}</span>
              <span v-if="row.when.text" class="next-row-meta next-row-when" :class="row.when.tone && 'is-' + row.when.tone">{{ row.when.text }}</span>
            </component>
          </view>
        </TransitionGroup>
        <component :is="'button'" v-if="taskList.more" type="button" class="next-link next-view-all" @click="$emit('view-all', 'tasks')">{{ $t('projects.next.viewAllCount', { count: taskList.total }) }}</component>
      </view>

      <!-- 最近文件；案子里还没有文件时，这个位置是一条矮的投放行 -->
      <view v-if="showFiles" class="next-group next-files">
        <view class="next-group-head">
          <text class="next-group-title" role="heading" aria-level="2">{{ $t(hero && hero.kind === 'file' ? 'projects.next.otherFilesTitle' : 'projects.next.filesTitle') }}</text>
          <component :is="'button'" v-if="rules.canEdit" type="button" class="next-link next-new-doc" aria-haspopup="menu" @click="$emit('new-document', $event.currentTarget)"><LinkGlyph name="plus" />{{ $t('projects.next.newDocument') }}</component>
        </view>
        <TransitionGroup name="next-row" tag="div" class="next-rows">
          <view v-for="f in fileList.rows" :key="f.id" class="next-row next-file-row">
            <component :is="'button'" type="button" class="next-row-main" :title="f.name" :aria-label="f.name" @click="$emit('open-file', { fileId: f.id })">
              <svg class="next-row-icon" :class="fileKindClass(f.fileType)" viewBox="0 0 24 24" fill="none" aria-hidden="true"><path v-for="d in fileGlyph(f.fileType)" :key="d" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" /></svg>
              <span class="next-row-title"><FileNameText :name="f.name" /></span>
              <span class="next-row-meta">{{ formatActivityTime(f.updatedAt, now) }}</span>
            </component>
          </view>
        </TransitionGroup>
        <component :is="'button'" v-if="fileList.more" type="button" class="next-link next-view-all" @click="$emit('view-all', 'files')">{{ $t('projects.next.viewAll') }}</component>
      </view>
      <view v-else-if="showDropStrip" class="next-drop is-strip" :class="{ 'is-active': dropActive || importing }" :aria-busy="importing ? 'true' : null">
        <text class="next-drop-title">{{ $t('projects.next.dropTitle') }}</text>
        <component :is="'button'" type="button" class="next-btn next-choose" :disabled="importing" @click="$emit('choose-files')">{{ $t('projects.next.chooseFiles') }}</component>
      </view>

      <!-- 最近对话 -->
      <view v-if="showConversations" class="next-group next-conversations">
        <view class="next-group-head">
          <text class="next-group-title" role="heading" aria-level="2">{{ $t('projects.next.conversationsTitle') }}</text>
        </view>
        <view class="next-rows">
          <view v-for="c in conversations.rows" :key="c.conversationId" class="next-row next-conversation-row">
            <component :is="'button'" type="button" class="next-row-main" @click="$emit('open-conversation', c.conversationId)">
              <svg class="next-row-icon" viewBox="0 0 24 24" fill="none" aria-hidden="true"><path v-for="d in GLYPHS.chat" :key="d" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" /></svg>
              <span class="next-row-title" :title="c.title"><span class="next-row-title-text" dir="auto">{{ c.title }}</span></span>
              <span class="next-row-meta">{{ formatActivityTime(c.updatedAt, now) }}</span>
            </component>
          </view>
        </view>
        <component :is="'button'" v-if="conversations.more" type="button" class="next-link next-view-all" @click="$emit('view-all', 'conversations')">{{ $t('projects.next.viewAll') }}</component>
      </view>

      <!-- 页脚：哪一组没画出来，它的入口就落到这里；空项目时居中排在投放区下面 -->
      <view v-if="settled && (footerAddTask || footerNewDoc)" class="next-footer" :class="{ 'is-centered': showDropZone }">
        <component :is="'button'" v-if="footerAddTask" type="button" class="next-link next-add-task" @click="$emit('open-task', null)"><LinkGlyph name="plus" />{{ $t('projects.next.addTask') }}</component>
        <component :is="'button'" v-if="footerNewDoc" type="button" class="next-link next-new-doc" aria-haspopup="menu" @click="$emit('new-document', $event.currentTarget)"><LinkGlyph name="plus" />{{ $t('projects.next.newDocument') }}</component>
      </view>
    </view>
  </view>
</template>

<script>
import AwdInlineError from '@/components/AwdInlineError.vue'
import FileNameText from '@/components/project-home/FileNameText.vue'
import LinkGlyph from '@/components/project-home/LinkGlyph.vue'
import { ICONS, fileGlyph } from '@/config/icons.js'
import { fileKindClass } from '@/pages/project-overview/fileKind.js'
import { host } from '@/services/host.js'
import { errorText } from '@/utils/errorToast.js'
import { personalName } from '@/utils/editorAuthor.js'
import { formatActivityTime } from '@/utils/projectHomeFormat.js'
import { nativeEvent, nativeDataTransfer, isExternalFileDrag, claimExternalDrop, captureDroppedFiles } from '@/utils/fileTreeExternalDrop.js'
import { taskStore, loadProjectTasks, createTask, updateTask, deleteTask, subscribe } from '@/utils/taskStore.js'
import { loadOverview, overviewPart, profileField, saveProfileField, rereadProfile } from '@/utils/projectOverviewStore.js'
import { chooseHero, urgentTask, heroActions, heroPeers, peersText, heroTimeLine, taskWhen, buildTaskRows, isMine, fileRows, msToNextMidnight } from '@/components/project-home/overviewNext.js'
import { completeNextStep, undoNextStep } from '@/components/project-home/nextStepFlow.js'

const UNDO_MS = 6000
/** 连点只算一次：完成后主角立刻换成下一件，第二下会落在下一件的同一个按钮上。 */
const DOUBLE_CLICK_MS = 600
const NO_FILES = { recent: [], total: 0, templateFileId: null, rootNames: [] }
const NO_CONVERSATIONS = { rows: [], more: false }

export default {
  name: 'ProjectNextPane',
  components: { AwdInlineError, FileNameText, LinkGlyph },
  props: {
    projectId: { type: [Number, String], required: true },
    /** 当前用户的本机 id；拿不到时有负责人的任务一律不算「我的」 */
    userId: { type: [Number, String], default: null },
    canEdit: { type: Boolean, default: false },
    isClient: { type: Boolean, default: false },
    /** 宿主已经知道当前用户在这份案卷里的身份 */
    accessReady: { type: Boolean, default: true },
    /**
     * 案卷里有没有客户成员：true / false / null（还不知道）。任务客户看得见，下一步是律师写给自己的，
     * 所以只有明确为 false 时，完成手填的下一步才会记成一条任务
     */
    hasClientMembers: { type: Boolean, default: null },
    /** 宿主正在导入文件 */
    importing: { type: Boolean, default: false },
    /** 右侧面板此刻正列着「近期对话」：同屏不列第二遍 */
    hideConversations: { type: Boolean, default: false },
  },
  // open-task(task | null=新建)；open-file({fileId})；view-all('tasks'|'files'|'conversations')；
  // import-files(File[]) 在 drop 同步阶段就已捕获；new-document(触发按钮的 DOM，菜单贴着它弹)
  emits: ['open-task', 'open-file', 'open-conversation', 'view-all', 'new-document', 'choose-files', 'import-files'],
  data() {
    return {
      now: new Date(),
      /** 最近一次确认过的身份 { userId, canEdit, isClient }；null = 还没确认 */
      access: null,
      tasksSettled: false,
      tasksError: null,
      /** 乐观更新：点了完成、请求还没回来的任务 id / 手填的下一步 */
      completingId: null,
      completingNext: false,
      /** { kind:'task'|'next', taskId, title, text, blocked } */
      undoBar: null,
      expandTier: '',
      addingNext: false,
      nextDraft: '',
      dropActive: false,
    }
  },
  computed: {
    GLYPHS() {
      return ICONS
    },
    locale() {
      return (this.$i18n && this.$i18n.locale) || 'zh-CN'
    },
    rules() {
      return this.access || { userId: null, canEdit: false, isClient: true }
    },
    /** 三份核心数据各自到了没有（取失败也算到了，由 loadError 说话） */
    tasksReady() {
      return this.tasksSettled || !!(this.taskEntry && this.taskEntry.loadedAt)
    },
    profileReady() {
      return !!overviewPart(this.projectId, 'profile')
    },
    filesReady() {
      return this.rules.isClient || !!overviewPart(this.projectId, 'files')
    },
    settled() {
      return !!this.access && this.tasksReady && this.profileReady && this.filesReady
    },
    /** 没有旧数据可用的那种失败。客户身份下不打扰：他没有可做的重试 */
    loadError() {
      if (this.rules.isClient) return null
      const failed = (name) => {
        const part = overviewPart(this.projectId, name)
        return part && part.error && !part.data ? part.error : null
      }
      return (this.tasksError && !(this.taskEntry && this.taskEntry.loadedAt) && this.tasksError) || failed('profile') || failed('files')
    },
    taskEntry() {
      return taskStore.byProject[String(this.projectId)] || null
    },
    tasks() {
      const list = (this.taskEntry && this.taskEntry.list) || []
      return this.completingId == null ? list : list.filter((t) => t.id !== this.completingId)
    },
    nextStep() {
      return this.completingNext ? '' : profileField(this.projectId, 'nextStep')
    },
    files() {
      const part = this.rules.isClient ? null : overviewPart(this.projectId, 'files')
      return (part && part.data) || NO_FILES
    },
    conversations() {
      const part = overviewPart(this.projectId, 'conversations')
      return (part && part.data) || NO_CONVERSATIONS
    },
    hero() {
      if (!this.access || !this.tasksReady) return null
      // 有到点的任务就不等别的数据；其余情况要等更优先的那几份到齐，不闪错的主角
      const urgent = urgentTask(this.tasks, this.rules, this.now)
      if (urgent) return { kind: 'task', task: urgent }
      if (this.loadError || !this.profileReady) return null
      const hero = chooseHero({ tasks: this.tasks, nextStep: this.nextStep, files: this.files.recent, access: this.rules, now: this.now })
      return hero && (hero.kind === 'file' || hero.kind === 'empty') && !this.filesReady ? null : hero
    },
    heroKey() {
      const hero = this.hero
      return hero ? hero.kind + ':' + (hero.kind === 'task' ? hero.task.id : hero.kind === 'file' ? hero.file.id : '') : ''
    },
    heroTitle() {
      const hero = this.hero
      if (!hero) return ''
      return hero.kind === 'task' ? hero.task.title || '' : hero.kind === 'next' ? hero.text : hero.kind === 'file' ? hero.file.name || '' : ''
    },
    heroTime() {
      return this.hero && this.hero.kind === 'task' ? heroTimeLine(this.hero.task, this.tr, this.now, this.locale) : null
    },
    peers() {
      return heroPeers({ tasks: this.tasks, hero: this.hero, access: this.rules, now: this.now })
    },
    peersLabel() {
      return peersText(this.peers, this.tr)
    },
    actions() {
      return heroActions(this.hero, this.rules)
    },
    /** 「打开 X」按语言拆成 X 前后两段，X 自己做中间省略 */
    openLabel() {
      const mark = '\u0001'
      return this.$t('projects.next.open', { name: mark }).split(mark).map((s) => s.trim())
    },
    taskList() {
      return buildTaskRows({ tasks: this.tasks, nextStep: this.nextStep, hero: this.hero, access: this.rules, now: this.now, expandTier: this.expandTier })
    },
    taskRows() {
      return this.taskList.rows.map((row) => {
        if (row.kind === 'next') return { key: row.key, task: null, title: row.text, assignee: '', when: { text: '', tone: '' } }
        const task = row.task
        const others = !this.rules.isClient && task.assigneeId != null && !isMine(task, this.rules)
        return { key: row.key, task, title: task.title || '', assignee: others ? personalName(task.assigneeName) : '', when: taskWhen(task, this.tr, this.now, this.locale) }
      })
    },
    fileList() {
      return fileRows(this.files, this.hero)
    },
    isEmptyProject() {
      return this.settled && !!this.hero && this.hero.kind === 'empty'
    },
    showDropZone() {
      return this.isEmptyProject && this.rules.canEdit
    },
    showDropStrip() {
      return this.settled && this.rules.canEdit && !this.isEmptyProject && !this.loadError && !this.files.recent.length
    },
    showTasks() {
      return this.settled && this.taskList.rows.length > 0
    },
    showFiles() {
      return this.settled && !this.rules.isClient && this.fileList.rows.length > 0
    },
    // 对话是律师的工作记录，客户身份下不列
    showConversations() {
      return this.settled && !this.rules.isClient && !this.hideConversations && this.conversations.rows.length > 0
    },
    footerAddTask() {
      return this.rules.canEdit && !this.showTasks
    },
    footerNewDoc() {
      return this.rules.canEdit && !this.showFiles
    },
    showNothing() {
      return this.settled && !this.rules.canEdit && !this.loadError && (!this.hero || this.hero.kind === 'empty')
        && !this.taskList.rows.length && !this.files.recent.length && !this.showConversations
    },
    acceptsDrop() {
      return (this.showDropZone || this.showDropStrip) && !this.importing
    },
  },
  watch: {
    // 工作台里换项目不会重建组件：半截的状态不许带到另一份案卷
    projectId() {
      this.resetLocal()
      this.load()
    },
    accessReady: 'syncAccess',
    canEdit: 'syncAccess',
    isClient: 'syncAccess',
    userId: 'syncAccess',
    hideConversations(hidden) {
      if (!hidden && this.access && !this.access.isClient) loadOverview(this.projectId, ['conversations'])
    },
  },
  created() {
    // 不进响应式：定时器、在途标志
    this.lockedUntil = 0
    this.undoing = false
    this.savingNext = false
    this.completion = null
    this.undoTimer = null
    this.midnightTimer = null
  },
  mounted() {
    this.syncAccess()
    this.load()
    this.unsubscribe = subscribe((event) => {
      // AI 或别处改了任务：缓存已作废，重取
      if (event && event.kind === 'external') this.loadTasks()
    })
    this.scheduleMidnight()
    window.addEventListener('focus', this.touchNow)
    document.addEventListener('visibilitychange', this.onVisible)
  },
  beforeUnmount() {
    if (this.unsubscribe) this.unsubscribe()
    clearTimeout(this.undoTimer)
    clearTimeout(this.midnightTimer)
    window.removeEventListener('focus', this.touchNow)
    document.removeEventListener('visibilitychange', this.onVisible)
  },
  methods: {
    fileGlyph,
    fileKindClass,
    formatActivityTime,
    tr(key, params, plural) {
      return plural === undefined ? this.$t(key, params || {}) : this.$t(key, params, plural)
    },
    /** 宿主显式刷新（页面重新可见） */
    refresh() {
      this.touchNow()
      this.load({ force: true })
    },
    load(options) {
      loadOverview(this.projectId, ['profile', ...this.lawyerParts()], options)
      this.loadTasks(options)
    },
    /** 只给律师一方的两份：客户身份不取文件树与对话，身份没确认之前也先不取 */
    lawyerParts() {
      if (!this.access || this.access.isClient) return []
      return this.hideConversations ? ['files'] : ['files', 'conversations']
    },
    async loadTasks(options) {
      const pid = this.projectId
      try {
        await loadProjectTasks(pid, options)
        if (pid === this.projectId) this.tasksError = null
      } catch (e) {
        console.warn('[ProjectNextPane] 读取任务失败', e)
        if (pid === this.projectId) this.tasksError = e || new Error('tasks')
      }
      if (pid === this.projectId) this.tasksSettled = true
    },
    syncAccess() {
      if (!this.accessReady) return
      const before = this.access
      this.access = { userId: this.userId, canEdit: this.canEdit && !this.isClient, isClient: this.isClient }
      if (!this.isClient && (!before || before.isClient)) loadOverview(this.projectId, this.lawyerParts())
    },
    resetLocal() {
      clearTimeout(this.undoTimer)
      this.access = null
      this.syncAccess()
      this.tasksSettled = false
      this.tasksError = null
      this.completingId = null
      this.completingNext = false
      this.undoBar = null
      this.expandTier = ''
      this.addingNext = false
      this.nextDraft = ''
      this.dropActive = false
      this.lockedUntil = 0
      this.undoing = false
      this.completion = null
    },

    // ---- 现在几点：主角按本机日期算，跨过零点要重选 ----
    touchNow() {
      this.now = new Date()
      this.scheduleMidnight()
    },
    onVisible() {
      if (document.visibilityState === 'visible') this.touchNow()
    },
    scheduleMidnight() {
      clearTimeout(this.midnightTimer)
      this.midnightTimer = setTimeout(this.touchNow, msToNextMidnight(new Date()) + 50)
    },

    // ---- 完成 / 撤销 ----
    /** task 为空 = 手填的下一步 */
    complete(task) {
      if (!this.rules.canEdit || this.completion || Date.now() < this.lockedUntil) return
      this.lockedUntil = Date.now() + DOUBLE_CLICK_MS
      const pid = this.projectId
      const text = this.nextStep
      const bar = task
        ? { kind: 'task', taskId: task.id, title: task.title || '', text: '', blocked: false }
        : { kind: 'next', taskId: null, title: text, text, blocked: false }
      if (task) this.completingId = task.id
      else this.completingNext = true
      this.undoBar = bar
      this.armUndo()
      this.keepFocus()
      this.completion = (async () => {
        try {
          if (task) await updateTask(task.id, { status: 'DONE' })
          else bar.taskId = await completeNextStep({ projectId: pid, text, now: new Date(), recordTask: this.hasClientMembers === false }, this.nextStepDeps(pid))
          return true
        } catch (e) {
          if (pid === this.projectId) this.undoBar = null
          uni.showToast({ title: errorText(e, this.$t('projects.saveFailed')), icon: 'none' })
          return false
        } finally {
          // 换了项目的话这几样已经重置过，不动新项目的
          if (pid === this.projectId) {
            this.completingId = null
            this.completingNext = false
            this.completion = null
          }
        }
      })()
      return this.completion
    },
    async undo() {
      const bar = this.undoBar
      if (!bar || bar.blocked || this.undoing) return
      this.undoing = true
      const pid = this.projectId
      clearTimeout(this.undoTimer)
      try {
        // 手太快：完成还没落定就点了撤销，等它落定再撤
        if (this.completion && !(await this.completion)) return
        let changed = false
        if (bar.kind === 'task') await updateTask(bar.taskId, { status: 'OPEN' })
        else changed = (await undoNextStep({ taskId: bar.taskId, text: bar.text }, this.nextStepDeps(pid))) === 'changed'
        if (pid !== this.projectId) return
        this.undoBar = changed ? { ...bar, blocked: true } : null
        if (changed) this.armUndo()
      } catch (e) {
        uni.showToast({ title: errorText(e, this.$t('projects.saveFailed')), icon: 'none' })
        if (pid === this.projectId) this.armUndo()
      } finally {
        if (pid === this.projectId) this.undoing = false
      }
    },
    nextStepDeps(pid) {
      return {
        createTask: async (draft) => {
          const task = await createTask(draft)
          // 标完成之前它是一条今天到期的未完成任务：先藏起来，免得它闪成主角
          if (pid === this.projectId) this.completingId = task.id
          return task
        },
        updateTask,
        deleteTask,
        saveNextStep: (value) => saveProfileField(pid, 'nextStep', value),
        rereadProfile: () => rereadProfile(pid),
      }
    },
    armUndo() {
      clearTimeout(this.undoTimer)
      this.undoTimer = setTimeout(() => { this.undoBar = null }, UNDO_MS)
    },
    // 指针停在撤销条上时不让它从手底下消失
    holdUndo() {
      clearTimeout(this.undoTimer)
    },
    releaseUndo() {
      if (this.undoBar && !this.undoing) this.armUndo()
    },
    /** 被点的按钮随那一件消失时，焦点落到「撤销」，不掉回页面开头 */
    async keepFocus() {
      const before = document.activeElement
      await this.$nextTick()
      if (before && before !== document.body && !before.isConnected && this.$refs.undoButton) this.$refs.undoButton.focus()
    },

    // ---- 主角块里的其余动作 ----
    async expandPeers() {
      this.expandTier = this.peers.tier
      await this.$nextTick()
      const row = this.$el.querySelector(`[data-row-key="${this.taskList.focusKey}"] .next-row-main`)
      if (!row) return
      row.focus({ preventScroll: true })
      row.scrollIntoView({ block: 'nearest' })
    },
    async startNextStep() {
      this.addingNext = true
      await this.$nextTick()
      if (this.$refs.nextInput) this.$refs.nextInput.focus()
    },
    async cancelNextStep() {
      this.addingNext = false
      this.nextDraft = ''
      await this.$nextTick()
      const again = this.$el.querySelector('.next-add-next')
      if (again) again.focus()
    },
    async submitNextStep(event) {
      // 输入法上屏的回车不是提交
      if (event && (event.isComposing || event.keyCode === 229)) return
      const value = this.nextDraft.trim()
      if (this.savingNext) return
      if (!value) return this.cancelNextStep()
      this.savingNext = true
      const pid = this.projectId
      try {
        await saveProfileField(pid, 'nextStep', value)
        if (pid !== this.projectId) return
        this.addingNext = false
        this.nextDraft = ''
        await this.$nextTick()
        const done = this.$el.querySelector('.next-complete')
        if (done) done.focus()
      } catch (e) {
        // 输入框与刚敲的字都留着
        uni.showToast({ title: errorText(e, this.$t('projects.saveFailed')), icon: 'none' })
      } finally {
        this.savingNext = false
      }
    },

    // ---- 拖文件进来：与资源管理器同一条导入链路（utils/fileTreeExternalDrop.js） ----
    onDragOver(e) {
      const dt = nativeDataTransfer(e)
      if (!this.acceptsDrop || !isExternalFileDrag(dt)) return
      if (e.preventDefault) e.preventDefault()
      try { dt.dropEffect = 'copy' } catch (_) { /* 只读的 DataTransfer */ }
      this.dropActive = true
    },
    onDragLeave(e) {
      // dragleave 在每个子元素边界都会来；relatedTarget 还在本页里就不算离开
      const native = nativeEvent(e)
      const to = native && native.relatedTarget
      if (to && this.$el.contains(to)) return
      this.dropActive = false
    },
    onDrop(e) {
      const dt = nativeDataTransfer(e)
      this.dropActive = false
      if (!this.acceptsDrop || !isExternalFileDrag(dt)) return
      if (e.preventDefault) e.preventDefault()
      if (!claimExternalDrop(nativeEvent(e))) return
      // files / items 只在派发期间可读：这里同步取，宿主再去导入
      const dropped = captureDroppedFiles(dt, host.fs)
      if (!dropped.length) {
        uni.showToast({ title: this.$t('fileTree.importDropUnreadable'), icon: 'none' })
        return
      }
      this.$emit('import-files', dropped)
    },
  },
}
</script>

<style lang="scss" scoped src="./project-next-pane.scss"></style>
