<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!--
  项目概览的中间主列（dev-board#2641）：打开案子，我现在该做什么。
  顺序固定：主角 → 其他任务 → 最近文件 → 最近对话。

  两个宿主：工作台中栏（没有打开任何标签时，取代「选择文件开始工作」），以及 pages/project-home 直链页。
  规则（谁当主角、给哪些按钮、切几行、时间怎么说）全在 overviewNext.js；数据读 projectOverviewStore 与
  taskStore，与左栏 ProjectHomePane 共用，不各取一遍。组件自己不跳页、不开弹窗，一律 emit 给宿主。

  拖文件进来：能写的案卷整个主列都接（平时不显示投放区，拖到上面才整列高亮）。

  权限：canEdit 为假时不出现任何写操作，投放区与拖入导入一并没有；isClient 时没有主角，
  任务只列标题与日期、点不开，不取文件树与对话，任何地方不出现文件名、负责人与对话标题。宿主还没确认身份（accessReady=false）时先不画，
  确认过之后身份重查期间沿用上一次的结论，按钮不闪。
-->
<template>
  <!-- 内容到齐之前整块不露面：宿主的底色与原来的空态相同，不先冒出一块空白面板 -->
  <view
    v-show="ready || refused || onlyIdentityError"
    class="project-next-pane awd-hairline-scroll"
    :class="{ 'is-dropping': dropLit }"
    :data-awd-file-drop="dropTaken ? '' : null"
    @dragenter="onDragOver"
    @dragover="onDragOver"
    @dragleave="onDragLeave"
    @drop="onDrop"
  >
    <!-- 打不开这个项目：只有这一句，没有引导、没有按钮 -->
    <view v-if="refused" class="next-column"><text class="next-nothing next-refused" role="status">{{ $t('projects.next.cannotOpen') }}</text></view>
    <!-- 客户的首屏本来没有主列；此刻是还不知道他是谁，只给「重试」，不把任务先画出来 -->
    <view v-else-if="onlyIdentityError" class="next-column"><AwdInlineError :error="shownError" :message-text="loadErrorText(shownError, tr)" @action="retry" /></view>
    <view v-else class="next-column">
      <!-- 主角 -->
      <view v-if="hero && hero.kind !== 'empty'" class="next-hero" :data-hero="hero.kind">
        <view :key="heroKey" class="next-hero-text" :class="{ 'is-swapped': heroSwapped }">
          <text class="next-hero-eyebrow">{{ $t(hero.kind === 'file' ? 'projects.next.recentEyebrow' : 'projects.next.eyebrow') }}</text>
          <component
            :is="'button'"
            v-if="hero.kind === 'task' && rules.canEdit"
            type="button"
            class="next-hero-title is-link"
            :title="heroTitle"
            @click="openTask(hero.task)"
          ><span class="next-hero-title-text" dir="auto">{{ heroTitle }}</span></component>
          <view v-else-if="hero.kind === 'file'" class="next-hero-title" tabindex="-1" :title="heroTitle"><FileNameText :name="heroTitle" /></view>
          <view v-else class="next-hero-title" tabindex="-1" :title="heroTitle"><span class="next-hero-title-text" dir="auto">{{ heroTitle }}</span></view>

          <view v-if="heroTime" class="next-hero-meta">
            <text class="next-hero-when" :class="heroTime.tone && 'is-' + heroTime.tone">{{ heroTime.lead }}</text>
            <text v-if="heroTime.rest" class="next-hero-date">{{ '· ' + heroTime.rest }}</text>
            <component :is="'button'" v-if="peersLabel" type="button" class="next-link next-hero-peers" @click="expandPeers">{{ peersLabel }}</component>
          </view>
        </view>

        <!-- 按主角分：换了人按钮就是新的，停在旧按钮上的焦点不会接着作用到下一件 -->
        <view v-if="actions.length" :key="heroKey" class="next-hero-actions">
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
              @click="complete(hero.kind === 'next' ? null : hero.task, $event)"
            >{{ $t('projects.next.complete') }}</component>
            <component
              :is="'button'"
              v-else
              type="button"
              class="next-link next-add-task"
              @click="openTask(null)"
            ><LinkGlyph name="plus" />{{ $t('projects.next.addTask') }}</component>
          </template>
        </view>
      </view>

      <!-- 刚完成的那件：撤销 -->
      <Transition name="next-undo">
      <view v-if="undoBar" class="next-undo" role="status" @mouseenter="holdUndo('pointer')" @mouseleave="releaseUndo('pointer')" @focusin="holdUndo('focus')" @focusout="releaseUndo('focus')">
        <text class="next-undo-text" :title="undoBar.title">{{ undoText }}</text>
        <component :is="'button'" v-if="!undoBar.blocked" ref="undoButton" type="button" class="next-link next-undo-btn" @click="undo">{{ $t('projects.next.undo') }}</component>
      </view>
      </Transition>

      <AwdInlineError v-if="settled && shownError" :error="shownError" :message-text="loadErrorText(shownError, tr)" @action="retry" />

      <!-- 空项目 -->
      <template v-if="showDropZone">
        <view class="next-drop" :class="{ 'is-active': dropActive || importing }" :aria-busy="importing ? 'true' : null">
          <text class="next-drop-title">{{ $t('projects.next.dropTitle') }}</text>
          <component :is="'button'" type="button" class="next-btn next-choose" :disabled="importing" @click="$emit('choose-files')">{{ $t('projects.next.chooseFiles') }}</component>
        </view>
      </template>
      <text v-else-if="showNothing" class="next-nothing">{{ $t('projects.next.nothingYet') }}</text>

      <!-- 主角之外的任务 -->
      <!-- 换成客户版时整组重画：不让撤下来的行（含空位）自己再淡出一段 -->
      <view v-if="showTasks" :key="rules.isClient ? 'client' : 'lawyer'" class="next-group next-tasks">
        <view class="next-group-head">
          <text class="next-group-title" role="heading" aria-level="2">{{ $t(hero && (hero.kind === 'task' || hero.kind === 'next') ? 'projects.next.tasksTitle' : 'projects.next.tasksTitlePlain') }}</text>
          <component :is="'button'" v-if="rules.canEdit && !heroIsFile" type="button" class="next-link next-add-task" @click="openTask(null)"><LinkGlyph name="plus" />{{ $t('projects.next.addTask') }}</component>
        </view>
        <!-- TransitionGroup 每次重画都要逐行量位置，强制整页布局（资源管理器那几百行也算在内）。
             所以它里面只读内容不变就不变的值：taskRows / fileRowList / mayEdit，不直接读 rules、fileList -->
        <TransitionGroup name="next-row" tag="div" class="next-rows">
          <view v-for="row in taskRows" :key="row.key" class="next-row next-task-row" :class="{ 'is-reserved': row.reserved, 'is-revealed': row.revealed }" :data-row-key="row.key" :aria-hidden="row.reserved ? 'true' : null">
            <template v-if="!row.reserved">
            <component
              :is="'button'"
              v-if="mayEdit"
              type="button"
              class="next-check"
              :title="$t('projects.next.complete')"
              :aria-label="$t('projects.next.complete') + ' ' + row.title"
              @click="completeRow(row, $event)"
            ><svg viewBox="0 0 24 24" fill="none" aria-hidden="true"><path v-for="d in GLYPHS.check" :key="d" :d="d" stroke="currentColor" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round" /></svg></component>
            <component
              :is="mayEdit && row.taskId != null ? 'button' : 'div'"
              :type="mayEdit && row.taskId != null ? 'button' : null"
              :tabindex="mayEdit && row.taskId == null ? -1 : null"
              class="next-row-main"
              :class="{ 'is-static': !mayEdit || row.taskId == null }"
              @click="mayEdit && openRow(row)"
            >
              <span class="next-row-title" :title="row.title"><span class="next-row-title-text" dir="auto">{{ row.title }}</span></span>
              <span v-if="row.assignee" class="next-row-meta next-row-assignee" :title="row.assignee">{{ row.assignee }}</span>
              <span v-if="row.when.text" class="next-row-meta next-row-when" :class="row.when.tone && 'is-' + row.when.tone">{{ row.when.text }}</span>
            </component>
            </template>
          </view>
        </TransitionGroup>
        <component :is="'button'" v-if="tasksToggle" type="button" class="next-link next-view-all" :aria-expanded="taskList.more ? 'false' : 'true'" @click="toggleAllTasks">{{ tasksToggle }}</component>
      </view>

      <!-- 最近文件；案子里还没有文件时，这个位置是一条矮的投放行 -->
      <view v-if="showFiles" class="next-group next-files">
        <view class="next-group-head">
          <text class="next-group-title" role="heading" aria-level="2">{{ $t(heroIsFile ? 'projects.next.otherFilesTitle' : 'projects.next.filesTitle') }}</text>
          <component :is="'button'" v-if="rules.canEdit" type="button" class="next-link next-new-doc" aria-haspopup="menu" @click="newDocument($event.currentTarget)"><LinkGlyph name="plus" />{{ $t('projects.next.newDocument') }}</component>
        </view>
        <TransitionGroup name="next-row" tag="div" class="next-rows">
          <view v-for="f in fileRowList" :key="f.id" class="next-row next-file-row">
            <component :is="'button'" type="button" class="next-row-main" :title="f.name" :aria-label="f.name" @click="$emit('open-file', { fileId: f.id })">
              <svg class="next-row-icon" :class="fileKindClass(f.fileType)" viewBox="0 0 24 24" fill="none" aria-hidden="true"><path v-for="d in fileGlyph(f.fileType)" :key="d" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" /></svg>
              <span class="next-row-title"><FileNameText :name="f.name" /></span>
              <span class="next-row-meta">{{ f.when }}</span>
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
      <view v-if="settled && conversationsReady && (footerAddTask || footerNewDoc)" class="next-footer" :class="{ 'is-centered': showDropZone }">
        <component :is="'button'" v-if="footerAddTask" type="button" class="next-link next-add-task" @click="openTask(null)"><LinkGlyph name="plus" />{{ $t('projects.next.addTask') }}</component>
        <component :is="'button'" v-if="footerNewDoc" type="button" class="next-link next-new-doc" aria-haspopup="menu" @click="newDocument($event.currentTarget)"><LinkGlyph name="plus" />{{ $t('projects.next.newDocument') }}</component>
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
import { onSessionChanged } from '@/utils/auth.js'
import { personalName } from '@/utils/editorAuthor.js'
import { formatActivityTime } from '@/utils/projectHomeFormat.js'
import { nativeEvent, nativeDataTransfer, isExternalFileDrag, claimExternalDrop, captureDroppedFiles } from '@/utils/fileTreeExternalDrop.js'
import { isDone } from '@/components/calendar/taskUtils.js'
import { taskStore, loadProjectTasks, updateTask, subscribe } from '@/utils/taskStore.js'
import { SLOW_MS, loadOverview, overviewPart, profileField, projectRefused } from '@/utils/projectOverviewStore.js'
import { GROUP_LIMIT, chooseHero, urgentTask, heroActions, heroPeers, peersText, heroTimeLine, taskWhen, buildTaskRows, isMine, fileRows, loadErrorText, msToNextMidnight } from '@/components/project-home/overviewNext.js'
import { t } from '@/i18n'
import { DOUBLE_CLICK_MS, clickedJustNow, createActionGuard, dropHeldKey, dropKey, pressedOnCover, shieldEnter } from '@/components/project-home/actionGuard.js'
import { completeNextStep, restoreNextStep, saySaveFailed } from '@/components/project-home/profileWrites.js'

const UNDO_MS = 6000
/** 占位行只要「有这一行」：算行时就不把下一步的文字带进来 */
const RESERVED = 'reserved'
/** 没有照他按的做，或只做了一半：说明为什么 */
const BLOCKED_TEXT = { undo: 'projects.next.undoBlocked', complete: 'projects.next.completeBlocked', kept: 'projects.next.taskKept' }
const NO_FILES = { recent: [], total: 0, templateFileId: null, rootNames: [] }
/** 宿主只说没读到；为什么没读到不重要，说「加载失败，请稍后重试」 */
const IDENTITY_UNREAD = new Error('')
const NO_CONVERSATIONS = { rows: [], more: false }

export default {
  name: 'ProjectNextPane',
  components: { AwdInlineError, FileNameText, LinkGlyph },
  props: {
    projectId: { type: [Number, String], required: true },
    /** 当前用户的本机 id。null = 还没读到（有负责人的任务先不判断归谁）；'' = 读不到，那些任务一律不算「我的」 */
    userId: { type: [Number, String], default: null },
    canEdit: { type: Boolean, default: false },
    isClient: { type: Boolean, default: false },
    /** 宿主已经知道当前用户在这份案卷里的身份 */
    accessReady: { type: Boolean, default: true },
    /**
     * 这个身份只是上次的记录、这次还没确认：先画任务、文件与按钮，手填的下一步、负责人、对话等确认后再补
     */
    provisional: { type: Boolean, default: false },
    /** 项目信息或当前用户没读到：别的都读到了也要给「重试」，不然按钮、项目名没有办法回来 */
    identityFailed: { type: Boolean, default: false },
    /** 左栏的概览面板正开着（它会显示档案读不到） */
    homeOpen: { type: Boolean, default: false },
    /** 宿主的任务弹窗正开着：它没有焦点圈，Tab 能走到底下来，这期间主列一律不收写动作 */
    dialogOpen: { type: Boolean, default: false },
    /** 宿主正在导入文件 */
    importing: { type: Boolean, default: false },
    /** 右侧面板此刻正列着「近期对话」：同屏不列第二遍 */
    hideConversations: { type: Boolean, default: false },
  },
  // open-task(task | null=新建)；open-file({fileId})；view-all('files'|'conversations')，任务就地展开；
  // access-refused：后端说我不能改这份案卷，请宿主重新认一次我是谁；
  // retry：点了错误行的「重试」。项目信息与身份可能同一时刻也没读到，由宿主一起补；
  // ready-change(有没有可见内容)：没有时宿主别收标签栏；
  // import-files(File[]) 在 drop 同步阶段就已捕获；new-document(触发按钮的 DOM，菜单贴着它弹)
  emits: ['open-task', 'open-file', 'open-conversation', 'view-all', 'new-document', 'choose-files', 'import-files', 'ready-change', 'access-refused', 'retry'],
  data() {
    return {
      now: new Date(),
      /** 最近一次确认过的身份 { userId, canEdit, isClient, provisional }；null = 还没有 */
      access: null,
      tasksSettled: false,
      tasksError: null,
      /** 乐观更新：点了完成、请求还没回来的任务 id / 手填的下一步 */
      completingId: null,
      completingNext: false,
      /**
       * 列表请求在途时落地的写操作：{ [任务 id]: 写后的任务 | null=不在这份案卷里了 }。那份响应可能是写之前的，
       * 用这里的盖住，等写后重取回来就清空
       */
      written: {},
      /** { seq, kind:'task'|'next', taskId, taskUid, title, text, oldServer, blocked: ''|'undo'|'complete'|'kept' } */
      undoBar: null,
      expandTier: '',
      expandAll: false,
      dropActive: false,
      /** 手填的下一步先占着一个空行、身份确认后才露出来：露出来的那一下淡入 */
      nextRevealed: false,
      /** 主角在眼前换过人：换的那一下淡入，第一次出现不淡 */
      heroSwapped: false,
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
    /** 有任务指派给了某个人，而我还不知道自己是谁：这时挑主角会挑错 */
    whoAmIPending() {
      return !!this.access && !this.access.isClient && this.access.userId == null
        && this.tasks.some((t) => t && !isDone(t) && t.assigneeId != null)
    },
    /** 主角要不要等文件：轮到「最近的文件」或空项目时才要 */
    heroNeedsFiles() {
      const hero = chooseHero({ tasks: this.tasks, nextStep: this.nextStep, files: [], access: this.rules, now: this.now })
      return !hero || hero.kind === 'empty'
    },
    /** 主角与任务列表一起出现；只有文件、对话可以晚到，它们排在下面，不推动上面 */
    ready() {
      return !!this.access && !this.whoAmIPending && !this.heroWithheld && this.tasksReady && this.profileReady && (this.filesReady || !this.heroNeedsFiles)
    },
    refused() {
      return projectRefused(this.projectId)
    },
    settled() {
      return this.ready && this.filesReady
    },
    /** 页脚排在对话之后：对话到了（或不列）才画 */
    conversationsReady() {
      return this.rules.isClient || this.rules.provisional || this.hideConversations || !!overviewPart(this.projectId, 'conversations')
    },
    /** 没有旧数据可用的那种失败。客户身份下不打扰：他没有可做的重试 */
    loadError() {
      return this.coreError || this.partError('files')
    },
    /**
     * 画出来的那条。档案读不到时左栏也会说：它正说着、而主角是到点的任务（与档案无关）时，这里不重复。
     * 没有到点的任务时一定要说：主角本该可能是手填的下一步，不能拿别的事顶上。
     */
    shownError() {
      const identity = this.identityFailed ? IDENTITY_UNREAD : null
      if (this.tasksUnread) return this.tasksUnread
      if (this.rules.isClient) return this.clientUnread || identity
      const told = this.homeOpen && !this.rules.provisional && !!urgentTask(this.tasks, this.rules, this.now)
      return (!told && this.partError('profile')) || this.partError('files') || identity
    },
    onlyIdentityError() {
      return this.identityFailed && this.rules.isClient && !this.homeOpen
    },
    /** 客户（或身份读不到、先按客户处理的人）平时不拿错误打扰他；但一样都没读到时要说，不能说成「还没有内容」 */
    clientUnread() {
      const { error, data } = overviewPart(this.projectId, 'profile') || {}
      return !this.taskList.rows.length && ((!data && error) || (!(this.taskEntry && this.taskEntry.loadedAt) && this.tasksError)) || null
    },
    tasksUnread() {
      return this.rules.isClient || (this.taskEntry && this.taskEntry.loadedAt) ? null : this.tasksError
    },
    /** 任务或档案没取到：除了到点的任务，谁当主角说不准 */
    coreError() {
      return this.tasksUnread || this.partError('profile')
    },
    taskEntry() {
      return taskStore.byProject[String(this.projectId)] || null
    },
    tasks() {
      const written = this.written
      const list = ((this.taskEntry && this.taskEntry.list) || []).filter((t) => !(t.id in written)).concat(Object.values(written).filter(Boolean))
      return list.filter((t) => t.id !== this.completingId) // 完成途中：点掉的那条先藏起来
    },
    nextStep() {
      return this.completingNext || this.rules.provisional ? '' : profileField(this.projectId, 'nextStep')
    },
    /** 主角该是手填的下一步，而身份还没确认：整列等一等，不先画别的主角再换掉，也不让列表先出来再被推下去 */
    heroWithheld() {
      return this.rules.provisional && !!profileField(this.projectId, 'nextStep') && !urgentTask(this.tasks, this.rules, this.now)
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
      if (!this.ready) return null
      const urgent = urgentTask(this.tasks, this.rules, this.now)
      if (urgent) return { kind: 'task', task: urgent }
      if (this.coreError) return null
      const hero = chooseHero({ tasks: this.tasks, nextStep: this.nextStep, files: this.files.recent, access: this.rules, now: this.now })
      return this.loadError && hero && (hero.kind === 'file' || hero.kind === 'empty') ? null : hero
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
    undoText() {
      const { blocked, title, oldServer } = this.undoBar
      if (blocked) return this.$t(BLOCKED_TEXT[blocked])
      return this.$t(oldServer ? 'projects.next.completedOldServer' : 'projects.next.completed', { title })
    },
    actions() {
      return heroActions(this.hero, this.rules)
    },
    /** 「打开 X」按语言拆成 X 前后两段，X 自己做中间省略 */
    openLabel() {
      const mark = '\u0001'
      return this.$t('projects.next.open', { name: mark }).split(mark).map((s) => s.trim())
    },
    /**
     * 只凭记录先画时，列表里给手填的下一步留一个等高的空行：确认后原位换成它，已经显示的都不动。
     * 它该当主角时整列还没画（heroWithheld）；主角是任务时 buildTaskRows 一定把它放在可见行里，所以留的位都用得上
     */
    nextReserved() {
      return this.rules.provisional && !!profileField(this.projectId, 'nextStep')
    },
    taskList() {
      return buildTaskRows({ tasks: this.tasks, nextStep: this.nextReserved ? RESERVED : this.nextStep, hero: this.hero, access: this.rules, now: this.now, expandTier: this.expandTier, expandAll: this.expandAll })
    },
    /** 列表末尾那一行：还有没列出来的就「查看全部」，已经展开过上限就「收起」 */
    tasksToggle() {
      const { rows, more, total } = this.taskList
      if (more) return this.$t('projects.next.viewAllCount', { count: total })
      return rows.length > GROUP_LIMIT ? this.$t('projects.next.showLess') : ''
    },
    heroIsFile() {
      return !!this.hero && this.hero.kind === 'file'
    },
    taskRows() {
      const rows = this.taskList.rows.map((row) => {
        if (row.kind === 'next') return { key: row.key, taskId: null, reserved: this.nextReserved, revealed: this.nextRevealed, title: row.text, assignee: '', when: { text: '', tone: '' } }
        const task = row.task
        const others = !this.rules.isClient && !this.rules.provisional && task.assigneeId != null && !isMine(task, this.rules)
        return { key: row.key, taskId: task.id, title: task.title || '', assignee: others ? personalName(task.assigneeName) : '', when: taskWhen(task, this.tr, this.now, this.locale) }
      })
      return this.keepRows('tasks', rows, (r) => [r.key, r.reserved, r.revealed, r.title, r.assignee, r.when.text, r.when.tone])
    },
    fileList() {
      return fileRows(this.files, this.hero)
    },
    fileRowList() {
      const rows = this.fileList.rows.map((f) => ({ id: f.id, name: f.name, fileType: f.fileType, when: formatActivityTime(f.updatedAt, this.now) }))
      return this.keepRows('files', rows, (f) => [f.id, f.name, f.fileType, f.when])
    },
    mayEdit() {
      return this.rules.canEdit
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
      return this.ready && this.taskList.rows.length > 0
    },
    showFiles() {
      return this.settled && !this.rules.isClient && this.fileList.rows.length > 0
    },
    // 对话是律师的工作记录，客户身份下不列
    showConversations() {
      return this.settled && !this.rules.isClient && !this.rules.provisional && !this.hideConversations && this.conversations.rows.length > 0
    },
    footerAddTask() {
      return this.rules.canEdit && !this.showTasks && !this.heroIsFile // 主角是文件时，按钮就在主角块里
    },
    footerNewDoc() {
      return this.rules.canEdit && !this.showFiles
    },
    showNothing() {
      return this.settled && !this.rules.canEdit && !this.loadError && !this.shownError && (!this.hero || this.hero.kind === 'empty')
        && !this.taskList.rows.length && !this.files.recent.length && !this.showConversations
    },
    /** 投放区露着 */
    dropShown() {
      return this.showDropZone || this.showDropStrip
    },
    /** 拖进来的文件归主列：App.vue 据此不把文件夹当成「打开为项目」，导入进行中也一样 */
    dropTaken() {
      return !this.refused && this.rules.canEdit
    },
    /** 整列高亮：正拖着文件停在上面；没有投放区可亮时，导入进行中也亮着 */
    dropLit() {
      return this.dropTaken && (this.dropActive || (this.importing && !this.dropShown))
    },
  },
  watch: {
    // 工作台里换项目不会重建组件：半截的状态不许带到另一份案卷
    projectId() {
      this.access = null
      this.syncAccess()
      this.resetLocal()
      this.guard.cool()
      this.switched = true
      this.load()
    },
    accessReady: 'syncAccess',
    provisional: 'syncAccess',
    canEdit: 'syncAccess',
    isClient: 'syncAccess',
    userId: 'syncAccess',
    ready(value) {
      this.$emit('ready-change', value)
      // 换到新项目后第一次画出来：手底下已经是另一份案卷
      if (value && this.switched) this.guard.cool()
      if (value) this.switched = false
    },
    heroKey(key, before) {
      if (key && before) this.heroSwapped = true
      if (before) this.guard.cool()
    },
    // 手填的下一步换了一句：按钮还是那个按钮，要完成的已经不是刚才看到的那句
    nextStep(text, before) {
      if (before) this.guard.cool()
    },
    undoBar() {
      this.guard.cool()
    },
    dialogOpen(open) {
      this.guard.cool()
      if (!open) this.dropShield()
    },
    hideConversations(hidden) {
      if (!hidden && this.access && !this.access.isClient) loadOverview(this.projectId, ['conversations'])
    },
  },
  created() {
    // 不进响应式：上一次的行、定时器、写动作的闸
    this.keptRows = {}
    this.forgotten = false
    this.left = false
    this.guard = createActionGuard()
    this.switched = false
    this.shield = null
    this.tasksRun = { loading: 0, stale: false }
    this.barSeq = 0
    this.barHeld = { pointer: false, focus: false }
    this.undoTimer = null
    this.midnightTimer = null
    // 赶在第一次渲染之前：数据在缓存里时，第一帧就是完整的一列
    this.syncAccess()
    this.$emit('ready-change', this.ready)
  },
  mounted() {
    this.load()
    this.offSession = onSessionChanged(() => this.forget())
    this.$el.addEventListener('keydown', dropHeldKey, true)
    this.$el.addEventListener('click', this.dropEarlyClick, true)
    if (clickedJustNow()) this.guard.cool() // 关掉最后一个标签、从别处点进来：手底下刚换成这一页
    window.addEventListener('click', this.onCoverPress, true)
    window.addEventListener('keydown', this.onCoverPress, true)
    this.unsubscribe = subscribe((event) => {
      // AI 或别处改了任务：缓存已作废，重取
      if (event.kind === 'external') this.loadTasks()
      else if (event.kind === 'project-loaded') this.noteListLoaded(event)
      else if (['created', 'updated', 'deleted'].includes(event.kind)) this.noteWritten(event)
    })
    this.scheduleMidnight()
    window.addEventListener('focus', this.touchNow)
    document.addEventListener('visibilitychange', this.onVisible)
  },
  beforeUnmount() {
    this.left = true
    if (this.unsubscribe) this.unsubscribe()
    if (this.offSession) this.offSession()
    this.dropShield()
    clearTimeout(this.undoTimer)
    clearTimeout(this.midnightTimer)
    window.removeEventListener('focus', this.touchNow)
    window.removeEventListener('click', this.onCoverPress, true)
    window.removeEventListener('keydown', this.onCoverPress, true)
    document.removeEventListener('visibilitychange', this.onVisible)
  },
  methods: {
    fileGlyph,
    fileKindClass,
    formatActivityTime,
    loadErrorText,
    tr(key, params, plural) {
      return plural === undefined ? this.$t(key, params || {}) : this.$t(key, params, plural)
    },
    /** 重算出来的行与上一次逐项相同，就还给上一次那个数组：读它的 TransitionGroup 不必重画 */
    keepRows(name, rows, parts) {
      const next = rows.flatMap(parts)
      const kept = this.keptRows[name]
      if (kept && kept.parts.length === next.length && next.every((v, i) => v === kept.parts[i])) return kept.rows
      this.keptRows[name] = { rows, parts: next }
      return rows
    },
    /** 行里只记编号：重取回来的任务是新对象，点的时候再按编号拿最新的那份。已经不在了就什么都不做 */
    taskOf(id) {
      return this.tasks.find((t) => t.id === id)
    },
    completeRow(row, event) {
      if (row.taskId == null) return this.complete(null, event, row.key)
      const task = this.taskOf(row.taskId)
      if (task) this.complete(task, event, row.key)
    },
    openRow(row) {
      const task = row.taskId != null && this.taskOf(row.taskId)
      if (task) this.openTask(task)
    },
    /** 这一份没取到、也没有旧数据可用 */
    partError(name) {
      const part = this.rules.isClient ? null : overviewPart(this.projectId, name)
      return part && part.error && !part.data ? part.error : null
    },
    retry() {
      this.$emit('retry')
      this.refresh()
    },
    /** 宿主显式刷新（页面重新可见） */
    refresh() {
      this.touchNow()
      if (!this.access) this.syncAccess()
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
      const run = this.tasksRun // 换了项目或身份就换一个；旧的那次回来不算数
      // 上次写后重取没成功：这次不能用缓存
      let force = !!(options && options.force) || run.stale
      run.stale = false
      run.loading++
      const slow = setTimeout(() => {
        if (run !== this.tasksRun) return
        this.tasksError = new Error('timeout')
        this.tasksSettled = true
      }, SLOW_MS)
      try {
        do {
          await loadProjectTasks(pid, { force })
          // 在途期间有写操作落地：刚回来的可能是写之前的，再取一次
          // 在途时缓存被作废（换了身份、别处改过）也一样：这份不算数
          force = run.stale || !(this.taskEntry && this.taskEntry.loadedAt)
          run.stale = false
        } while (force && run === this.tasksRun)
        if (run === this.tasksRun && run.loading === 1) this.written = {}
        if (run === this.tasksRun) this.tasksError = null
      } catch (e) {
        console.warn('[ProjectNextPane] 读取任务失败', e)
        if (Object.keys(this.written).length) run.stale = true
        if (run === this.tasksRun) this.tasksError = e || new Error('tasks')
      }
      clearTimeout(slow)
      run.loading--
      if (run === this.tasksRun) this.tasksSettled = true
    },
    /** 别处取回了完整的列表（左栏、资源管理器、日程），自己没有请求在途：它就是最新的，不再盖着 */
    noteListLoaded({ projectId }) {
      if (this.tasksRun.loading || String(projectId) !== String(this.projectId)) return
      this.written = {}
      this.tasksRun.stale = false
      this.tasksError = null
    },
    /**
     * 一次写操作落地（taskStore 在更新缓存的同一拍通知）。两种情况要自己记：列表请求在途；
     * 或缓存已作废（loadedAt 为 0，重取又失败了），taskStore 这时不更新列表，页面还显示着旧的
     */
    noteWritten({ kind, id, task }) {
      const key = kind === 'deleted' ? id : task.id
      if (!this.tasksRun.loading && this.taskEntry && this.taskEntry.loadedAt) {
        if (!(key in this.written)) return
        const { [key]: _, ...rest } = this.written
        this.written = rest
        return
      }
      const here = kind !== 'deleted' && String(task.projectId) === String(this.projectId)
      this.tasksRun.stale = true
      this.written = { ...this.written, [key]: here ? task : null }
    },
    /** 取写之后的列表：已有请求在途的话，它可能是写之前发的，等它回来再取一次 */
    async reloadTasks(pid) {
      const pending = this.tasksRun.loading > 0
      const list = await loadProjectTasks(pid, { force: true })
      return pending ? loadProjectTasks(pid, { force: true }) : list
    },
    syncAccess() {
      if (!this.accessReady) return
      const before = this.access
      // 确认过一次就不再退回「只凭记录」：身份重查期间那三样不闪
      const provisional = this.provisional && (!before || before.provisional)
      if (this.nextReserved && !provisional) this.nextRevealed = true
      this.access = { userId: this.userId, canEdit: this.canEdit && !this.isClient, isClient: this.isClient, provisional }
      // 变成客户或失去写权限：撤销条里有刚完成的那句话，也撤不了了
      if (!this.access.canEdit) {
        clearTimeout(this.undoTimer)
        this.undoBar = null
      }
      if (!this.$el) return
      if (this.forgotten) {
        // 换过身份，之前取的都清掉了：整轮重取
        this.forgotten = false
        this.load()
      } else if (!this.isClient && (!before || before.isClient)) loadOverview(this.projectId, this.lawyerParts())
    },
    /** 换了身份：上一个人的一概不留。不重取——会话刚没，页面马上要离开，再发请求只会又收到一次「未登录」 */
    forget() {
      this.access = null
      this.forgotten = true
      this.resetLocal()
    },
    resetLocal() {
      clearTimeout(this.undoTimer)
      this.tasksSettled = false
      this.tasksError = null
      this.completingId = null
      this.completingNext = false
      this.written = {}
      this.tasksRun = { loading: 0, stale: false }
      this.undoBar = null
      this.expandTier = ''
      this.expandAll = false
      this.dropActive = false
      this.heroSwapped = false
      this.nextRevealed = false
      this.guard = createActionGuard()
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

    /** task 为空 = 新建。打开之前先把回车挡好，见 shieldEnter */
    openTask(task) {
      this.dropShield()
      this.shield = shieldEnter({ untilTouched: true })
      this.$emit('open-task', task)
      // 宿主没有打开弹窗：不留着
      setTimeout(() => { if (!this.dialogOpen) this.dropShield() }, DOUBLE_CLICK_MS)
    },
    /** 菜单一打开焦点就在第一项上：连按两下回车不能替他新建一份 Word */
    newDocument(trigger) {
      this.dropShield()
      this.shield = shieldEnter({ within: '[role=menu]' }) // 只管菜单里的回车，松开过之后就不再拦，留着也无妨
      this.$emit('new-document', trigger)
    },
    dropShield() {
      if (this.shield) this.shield()
      this.shield = null
    },

    // ---- 完成 / 撤销 ----
    /** 冷却期内整个主列的点击都不算（回车也是点击）：不写数据的「打开文件」「打开任务」「查看全部」同样会点错 */
    dropEarlyClick(event) {
      if (this.guard.cooling()) dropKey(event)
    },
    onCoverPress(event) {
      if (pressedOnCover(event, this.$el)) this.guard.cool()
    },
    /** 所有写动作的唯一入口 */
    beginWrite() {
      return this.rules.canEdit && !this.refused && !this.dialogOpen && this.guard.begin()
    },
    /** task 为空 = 手填的下一步；event 只用来分辨键盘触发（click.detail 为 0）；rowKey = 从列表哪一行点的，主角上点的为空 */
    async complete(task, event, rowKey = '') {
      const guard = this.guard
      if (!this.beginWrite()) return
      const pid = this.projectId
      const pressed = event && event.detail === 0 ? document.activeElement : null // 键盘点的：之后要替他接住焦点
      const text = this.nextStep
      const bar = { seq: ++this.barSeq, pid, kind: task ? 'task' : 'next', taskId: task ? task.id : null, taskUid: '', title: task ? task.title || '' : text, text: task ? '' : text, oldServer: false, blocked: '', rowKey }
      if (task) {
        this.completingId = task.id
        this.showBar(bar)
        if (pressed) this.followFocus(bar, pressed)
      } else {
        this.completingNext = true
        this.undoBar = null // 有了结果才能撤销，见下
      }
      try {
        if (task) await this.setStatus(pid, task.id, 'DONE')
        else {
          const result = await completeNextStep(pid, text)
          if (result.state === 'changed') bar.blocked = 'complete'
          else if (result.state !== 'done') throw result
          Object.assign(bar, { taskUid: result.taskUid, oldServer: !!result.oldServer })
        }
      } catch (e) {
        if (task) this.replaceBar(bar, null)
        this.failed(e)
        bar.failed = true
      } finally {
        guard.end()
        // 换了项目、换了账号的话这几样已经重置过，不动新的
        if (guard === this.guard) {
          this.completingId = null
          this.completingNext = false
          if (task) this.armUndo() // 6 秒从能撤的时候算起
          else {
            // 手填的下一步：办成了（或发现已被更新）才出现撤销条
            if (!bar.failed && this.rules.canEdit && !this.left) this.showBar(bar)
            if (pressed) this.followFocus(bar, pressed)
          }
        }
        if (bar.blocked && (this.left || guard !== this.guard)) this.sayBlocked(bar.blocked)
      }
    },
    /** 按下之后马上离开了（开了标签、换了项目）：撤销条没有地方可放，改用提示说。用全局的 t，见 saveErrorText */
    sayBlocked(blocked) {
      uni.showToast({ title: t(BLOCKED_TEXT[blocked]), icon: 'none' })
    },
    /** 没办成：说一声；后端说我不能改这份案卷，请宿主重新认一次我是谁。e 是错误，或 profileWrites 的结果 */
    failed(e) {
      if (e.state === 'gone') return
      const error = e.state ? e.error : e
      saySaveFailed(error)
      if (error.reason === 'FORBIDDEN') this.$emit('access-refused')
    },
    /** 改状态。失败可能只是回包丢了、服务端已经改好：重取一次，已经是要的样子就算成了 */
    async setStatus(pid, id, status) {
      try {
        await updateTask(id, { status })
      } catch (e) {
        const list = await this.reloadTasks(pid).catch(() => [])
        const now = list.find((t) => t.id === id)
        if (!now || isDone(now) !== (status === 'DONE')) throw e
      }
    },
    async undo(event) {
      const bar = this.undoBar, guard = this.guard
      if (event && event.detail === 0 && Date.now() < guard.keyUndoAt) return
      if (!bar || bar.blocked || !this.beginWrite()) return
      const pid = bar.pid // 撤的是哪个项目里的，不是现在显示的哪个
      const held = this.barHasFocus() // 收尾时再看就晚了：主角重新画出来的那一下会把焦点弄丢
      clearTimeout(this.undoTimer)
      try {
        let blocked = ''
        if (bar.kind === 'task') await this.setStatus(pid, bar.taskId, 'OPEN')
        else {
          const result = await restoreNextStep(pid, bar)
          if (result.state === 'changed') blocked = 'undo'
          else if (result.state !== 'done') throw result
          else if (result.taskKept) blocked = 'kept'
        }
        if (blocked && (this.left || guard !== this.guard)) this.sayBlocked(blocked)
        else this.replaceBar(bar, blocked ? { ...bar, blocked } : null, held)
      } catch (e) {
        this.failed(e)
      } finally {
        guard.end()
        if (guard === this.guard) this.armUndo()
      }
    },

    // ---- 撤销条：6 秒；指针停在上面或焦点在里面时不走 ----
    showBar(bar) {
      this.barHeld = { pointer: false, focus: false }
      this.undoBar = bar
      this.armUndo()
    },
    /** 只动自己那一条：期间换成了别的（换项目、完成了下一件）就不碰 */
    async replaceBar(bar, next, held = this.barHasFocus()) {
      if (!this.undoBar || this.undoBar.seq !== bar.seq) return
      if (next) this.showBar(next)
      else this.undoBar = null
      if (!held) return
      await this.$nextTick()
      // 等的时候他已经去别处了（比如在对话框里打字）：不把焦点抢回来，否则接着一个回车又完成了一件
      const at = document.activeElement
      if (at && at !== document.body && !at.closest('.next-undo')) return
      this.focusBack(bar)
    },
    barHasFocus() {
      const bar = this.$el && this.$el.querySelector('.next-undo')
      return !!bar && bar.contains(document.activeElement)
    },
    armUndo() {
      clearTimeout(this.undoTimer)
      const bar = this.undoBar
      if (!bar || this.guard.busy || this.barHeld.pointer || this.barHeld.focus) return
      this.undoTimer = setTimeout(() => this.replaceBar(bar, null), UNDO_MS)
    },
    holdUndo(by) {
      this.barHeld[by] = true
      clearTimeout(this.undoTimer)
    },
    releaseUndo(by) {
      this.barHeld[by] = false
      this.armUndo()
    },
    /**
     * 键盘完成之后焦点落到「撤销」：列表行没了会掉回页面开头；主角的按钮还在，但已经是下一件的了
     */
    async followFocus(bar, pressed) {
      await this.$nextTick()
      const at = document.activeElement
      if (at && at !== document.body && at !== pressed) return // 已经去别处了
      if (this.$refs.undoButton) this.$refs.undoButton.focus()
      else this.focusBack(bar)
    },
    /** 撤销条没了：从哪一行来的回哪一行，否则到主角标题。都不是会写数据的按钮，接着按回车不会又完成一件 */
    focusBack(bar) {
      for (const s of [bar.rowKey && `[data-row-key="${bar.rowKey}"] .next-row-main`, '.next-hero-title', 'button.next-row-main', '.next-footer button, .next-choose']) {
        const el = s && this.$el.querySelector(s)
        if (el) return el.focus()
      }
    },

    // ---- 主角块里的其余动作 ----
    async expandPeers() {
      this.guard.cool()
      this.expandTier = this.peers.tier
      await this.$nextTick()
      const row = this.$el.querySelector(`[data-row-key="${this.taskList.focusKey}"] .next-row-main`)
      if (!row) return
      row.focus({ preventScroll: true })
      row.scrollIntoView({ block: 'nearest' })
    },
    /** 就地展开成全部；再点收起。展开后焦点到新露出来的第一行，键盘接着往下走 */
    async toggleAllTasks() {
      this.guard.cool()
      const { more, rows } = this.taskList
      this.expandAll = more
      if (!more) this.expandTier = ''
      await this.$nextTick()
      if (more) {
        // 落在行的主体上，不落在勾选圈上：连按两下「查看全部」不会替他完成一件没选过的
        const fresh = this.taskList.rows.find((row) => !rows.some((r) => r.key === row.key))
        const target = fresh && this.$el.querySelector(`[data-row-key="${fresh.key}"] .next-row-main`)
        if (target) target.focus({ preventScroll: true })
      } else this.$el.querySelector('.next-tasks').scrollIntoView({ block: 'nearest' })
    },

    // ---- 拖文件进来：与资源管理器同一条导入链路（utils/fileTreeExternalDrop.js） ----
    /** 拖的是不是文件。整列都接，所以比资源管理器严：只带网址的（网页链接）不算，路过时不亮 */
    carriesFiles(dt) {
      return isExternalFileDrag(dt) && ([...(dt.types || [])].includes('Files')
        || [...(dt.items || [])].some((item) => item && item.kind === 'file'))
    },
    onDragOver(e) {
      const dt = nativeDataTransfer(e)
      if (!this.dropTaken || !this.carriesFiles(dt)) return
      if (e.preventDefault) e.preventDefault()
      try { dt.dropEffect = this.importing ? 'none' : 'copy' } catch (_) { /* 只读的 DataTransfer */ }
      this.dropActive = !this.importing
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
      if (!this.dropTaken || !this.carriesFiles(dt)) return
      if (e.preventDefault) e.preventDefault()
      if (!claimExternalDrop(nativeEvent(e))) return
      if (this.importing) return // 上一批还在导入：这次不收，也不让它落到别处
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
