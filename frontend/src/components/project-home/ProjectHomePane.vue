<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!--
  项目概览的左栏：案件信息与动态。「现在该做什么」（任务、文件、对话）在中间主列 ProjectNextPane，
  这里不重复（dev-board#2641）。

  两个宿主：工作台左栏的「项目概览」面板（compact：铺满并自己滚动），以及 pages/project-home 直链页的左列。
  权限与身份由宿主传入，本组件不为它们发请求；数据读 projectOverviewStore 与 taskStore，与中间主列共用。

  取数纪律：只在挂载、换项目与宿主显式 refresh() 时各取一次，不起定时器；
  **绝不调 /version/status** —— 它在 enabled 时会一路跑两次 git add，且会争 per-project 锁。
-->
<template>
  <view class="project-home-pane" :class="{ 'is-compact': compact }">
    <!-- 没有写权限而没存成的字：那一格已经打不开了，原样摆着让他复制走 -->
    <view v-if="leftovers.length" class="home-leftovers" role="status">
      <view v-for="item in leftovers" :key="item.fieldKey" class="home-leftover">
        <text class="home-leftover-title">{{ $t('projects.profileField.' + item.fieldKey) }} · {{ $t('projects.saveFailed') }}</text>
        <text class="home-leftover-text" selectable dir="auto">{{ item.value }}</text>
      </view>
    </view>
    <!-- 打不开这个项目：之前读到过的也一并撤下 -->
    <text v-if="refused" class="home-refused" role="status">{{ $t('projects.next.cannotOpen') }}</text>
    <view v-else class="home-column">
      <ProfileHeader
        v-if="profileRead"
        ref="profileHeader"
        :project-id="projectId"
        :fields="profileFields"
        :can-edit="!!access && access.canEdit"
        :stale="!!profileError"
        :member-count="memberCount"
        @save="onProfileSave"
      />

      <ProjectHandover
        v-if="isLawyer"
        :project-id="projectId"
        :project-name="projectName"
        :ownership="ownership"
        :cloud="cloud"
        @changed="$emit('ownership-changed')"
      />

      <!-- 读不到就说读不到：画成「补充案件信息」会让律师以为没填过，填了就盖掉原来的 -->
      <view v-if="rowError" class="home-template-line home-error-line">
        <AwdInlineError :error="rowError" :message-text="loadErrorText(rowError, $t)" @action="retryProfile" />
      </view>

      <view v-if="templateLine" class="home-template-line">
        <text class="home-template-line-text">{{ templateLine }}</text>
      </view>

      <!-- 动态是律师一方的工作记录，客户身份下整组没有。版本时间线一回来就画，不等档案、统计和任务 -->
      <ActivityFeed
        v-if="isLawyer"
        :versions="versions"
        :background-runs="backgroundRuns"
        :tasks="tasks"
        :conversations="conversations"
        @open-conversation="$emit('open-conversation', $event)"
        @view-all="$emit('view-versions')"
      />
    </view>
  </view>
</template>

<script>
import { keepDraft, refusedDrafts, saveField, saySaveFailed } from '@/components/project-home/profileWrites.js'
import AwdInlineError from '@/components/AwdInlineError.vue'
import { dropHeldKey } from '@/components/project-home/actionGuard.js'
import ProfileHeader from '@/components/project-home/ProfileHeader.vue'
import ProjectHandover from '@/components/project-home/ProjectHandover.vue'
import ActivityFeed from '@/components/project-home/ActivityFeed.vue'
import { isLiveRun, loadErrorText } from '@/components/project-home/overviewNext.js'
import { templateProfileLine } from '@/utils/projectHomeFormat.js'
import { taskStore, loadProjectTasks } from '@/utils/taskStore.js'
import { onSessionChanged } from '@/utils/auth.js'
import { loadOverview, loadOverviewPart, overviewPart, projectRefused } from '@/utils/projectOverviewStore.js'

const IDENTITY_UNREAD = new Error('')

export default {
  name: 'ProjectHomePane',
  components: { AwdInlineError, ProfileHeader, ProjectHandover, ActivityFeed },
  props: {
    projectId: { type: Number, required: true },
    /** true = 嵌在工作台左栏里（铺满并自己滚动） */
    compact: { type: Boolean, default: false },
    canEdit: { type: Boolean, default: false },
    isClient: { type: Boolean, default: false },
    /** 宿主已经知道当前用户在这份案卷里的身份；确认之前只取案件信息 */
    accessReady: { type: Boolean, default: true },
    /** 项目信息或当前用户没读到，而中间没有主列来说（正开着文档）：这里给「重试」 */
    identityFailed: { type: Boolean, default: false },
    projectName: { type: String, default: '' },
    /** 负责人注销后的归属与能不能接手（dev-board#2715）；null = 宿主还没读到 */
    ownership: { type: Object, default: null },
    /** 归属来自案件库（桌面端），接手经本机后端转过去 */
    cloud: { type: Boolean, default: false },
    /** C16：共享案卷的参与人总数（案件库名单：律师 + 客户）；null = 用本机统计 */
    sharedMemberCount: { type: Number, default: null },
  },
  // access-refused：后端说我不能改这份案卷，请宿主重新认一次我是谁
  // retry：点了错误行的「重试」。项目信息与身份可能同一时刻也没读到，由宿主一起补
  // ownership-changed：项目换了负责人，请宿主重读归属与权限
  emits: ['open-conversation', 'view-versions', 'access-refused', 'retry', 'ownership-changed'],
  data() {
    // 最近一次确认过的身份 { canEdit, isClient }；null = 还没确认。重查期间沿用，两边都不闪
    return { access: null, /** 没有写权限而没存成的字 */ unsaved: [] }
  },
  computed: {
    isLawyer() {
      return !!this.access && !this.access.isClient
    },
    /** 又能写了就不必摆着：打开那一格会还给他。成了客户的不摆 */
    leftovers() {
      return this.refused || (this.access && !this.access.canEdit && !this.access.isClient) ? this.unsaved : []
    },
    refused() {
      return projectRefused(this.projectId)
    },
    /** 读到过（五项都空也算读到：那才是真的没填过） */
    profileRead() {
      return !!this.data('profile')
    },
    /** 最近一次没读到。只对律师说；客户与身份没确认时不打扰 */
    profileError() {
      const part = this.isLawyer ? overviewPart(this.projectId, 'profile') : null
      return (part && part.error) || null
    },
    rowError() {
      return this.profileError || (this.identityFailed ? IDENTITY_UNREAD : null)
    },
    profileFields() {
      return this.data('profile') || []
    },
    stats() {
      // 律师一方的统计；缓存里可能还有上一个身份取来的
      return (this.isLawyer && this.data('stats')) || {}
    },
    // C16：共享案卷的参与人以案件库为准（含客户），本机统计只知道本机这几位
    // 参与人数只给律师看，不管数字从哪来
    memberCount() {
      if (!this.isLawyer) return 0
      return this.sharedMemberCount == null ? Number(this.stats.memberCount) || 0 : this.sharedMemberCount
    },
    backgroundRuns() {
      return Array.isArray(this.stats.backgroundRuns) ? this.stats.backgroundRuns : []
    },
    versions() {
      return this.data('versions') || []
    },
    conversations() {
      return (this.data('conversations') || {}).rows || []
    },
    tasks() {
      const entry = this.isLawyer ? taskStore.byProject[String(this.projectId)] : null
      return (entry && entry.list) || []
    },
    /** 只有要给进行中的 AI 任务配上对话名时，才需要对话清单 */
    needsTitles() {
      return this.backgroundRuns.some((r) => r.kind !== 'assignment' && isLiveRun(r))
    },
    templateFileId() {
      return !this.isLawyer ? null : (this.data('files') || {}).templateFileId || null
    },
    templateLine() {
      return this.templateFileId ? templateProfileLine(this.data('template')) : ''
    },
  },
  watch: {
    // 编辑入口要收起时焦点正在它上面：交给错误行的「重试」
    async profileError(error) {
      if (!error || !document.activeElement?.classList.contains('profile-edit-btn') || !this.$el.contains(document.activeElement)) return
      await this.$nextTick()
      this.$el.querySelector('.awd-inline-error [tabindex="0"]')?.focus()
    },
    // 错误行撤掉时焦点还在它上面（键盘点的「重试」）：交给恢复出来的编辑入口
    async rowError(error) {
      const row = !error && this.$el.querySelector('.awd-inline-error')
      if (!row || !row.contains(document.activeElement)) return
      await this.$nextTick()
      if (document.activeElement !== document.body) return
      const next = this.$el.querySelector('.profile-edit-btn') || this.$el.querySelector('button, [tabindex="0"]')
      if (next) next.focus()
    },
    // 工作台里换项目不会重建组件，换了 id 就整轮重取
    projectId() {
      this.access = null
      this.unsaved = refusedDrafts(this.projectId)
      this.syncAccess()
      this.load()
    },
    // 打字途中失去写权限：编辑框那边刚把字留下
    access: { flush: 'post', handler() { this.unsaved = refusedDrafts(this.projectId) } },
    accessReady: 'syncAccess',
    canEdit: 'syncAccess',
    isClient: 'syncAccess',
    needsTitles: {
      immediate: true,
      handler(needed) {
        if (needed) loadOverviewPart(this.projectId, 'conversations')
      },
    },
    // 画像文件找到了才取它的正文
    templateFileId: {
      immediate: true,
      handler(id) {
        if (id) loadOverviewPart(this.projectId, 'template', { restart: true })
      },
    },
  },
  created() {
    this.loadHeld = false
    this.unsaved = refusedDrafts(this.projectId)
    this.syncAccess()
  },
  mounted() {
    this.$el.addEventListener('keydown', dropHeldKey, true)
    this.load()
    // 换了身份：身份重新确认之前（宿主会让本面板 refresh）按「还不知道」处理
    this.offSession = onSessionChanged((event) => {
      // 上一个人写到一半的不留；只是会话过期就留着，说一声
      if (this.$refs.profileHeader && this.$refs.profileHeader.discard(event)) saySaveFailed({ code: 4010 })
      this.unsaved = []
      this.access = null
    })
  },
  beforeUnmount() {
    if (this.offSession) this.offSession()
  },
  methods: {
    data(part) {
      const cached = overviewPart(this.projectId, part)
      return cached ? cached.data : null
    },
    loadErrorText,
    retryProfile() {
      this.$emit('retry')
      return loadOverviewPart(this.projectId, 'profile', { force: true })
    },
    /** 宿主显式刷新（页面重新可见） */
    refresh() {
      if (!this.access) this.syncAccess()
      this.load({ force: true })
    },
    syncAccess() {
      if (!this.accessReady) return
      const wasLawyer = this.isLawyer
      this.access = { canEdit: this.canEdit && !this.isClient, isClient: this.isClient }
      if (this.$el && (this.loadHeld || (this.isLawyer && !wasLawyer))) this.load()
    },
    load(options) {
      // 身份还没确认、缓存里又已经有档案：先不重取。新内容写进共用缓存，中间主列会照着旧身份画出来
      const cached = overviewPart(this.projectId, 'profile')
      this.loadHeld = !this.access && !!(cached && cached.data)
      if (this.loadHeld) return
      // 版本记录、统计、文件树都是律师一方的，身份没确认不发，客户永远不发。宿主在本机就能确定是律师时
      // （overviewAudience.js）accessReady 一开始就为真，时间线仍与档案在挂载的同一拍发出，排在最前
      loadOverview(this.projectId, this.isLawyer ? ['profile', 'versions', 'stats', 'files'] : ['profile'], options)
      if (!this.isLawyer) return
      loadProjectTasks(this.projectId, options).catch((e) => console.warn('[ProjectHomePane] 读取任务失败', e))
    },
    /** pid 只认事件里的：发出这次保存的那一格属于哪个项目，不是现在显示的哪个 */
    async onProfileSave({ projectId: pid, fieldKey, value, expected }) {
      const result = await saveField(pid, fieldKey, value, expected)
      if (['saved', 'superseded', 'gone'].includes(result.state)) return
      const header = () => (pid === this.projectId ? this.$refs.profileHeader : null)
      const say = () => saySaveFailed(result.error)
      if (result.state === 'expired') return say() // 字已经留好；页面马上去登录页
      if (result.state === 'forbidden') {
        keepDraft(pid, fieldKey, { value, expected: result.expected, refused: true }, { who: result.who, seq: result.seq })
        if (pid === this.projectId) this.unsaved = refusedDrafts(pid)
        if (header()) header().leaveEdit()
        this.$emit('access-refused')
        return say()
      }
      // 没存成：先把字留下（面板可能已经不在了），面板还在就放回输入框
      const changed = result.state === 'changed'
      keepDraft(pid, fieldKey, { value, expected: result.expected, changed: changed && !result.known }, { who: result.who, seq: result.seq })
      await this.$nextTick() // 现在的内容先传进去
      const back = !!header() && header().restoreEdit(fieldKey)
      // 放回去了、旁边又写着「被改过」，就不必再说一遍
      if (!back || !changed) say()
    },
  },
}
</script>

<style lang="scss" scoped src="./project-home-pane.scss"></style>
