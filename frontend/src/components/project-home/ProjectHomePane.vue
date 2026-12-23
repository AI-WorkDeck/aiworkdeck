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
    <view class="home-column">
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

      <!-- 读不到就说读不到：画成「补充案件信息」会让律师以为没填过，填了就盖掉原来的 -->
      <view v-if="profileError" class="home-template-line home-error-line">
        <AwdInlineError :error="profileError" :message-text="loadErrorText(profileError, $t)" @action="retryProfile" />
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
import { nextStepIn } from '@/components/project-home/nextStepFlow.js'
import AwdInlineError from '@/components/AwdInlineError.vue'
import { dropHeldKey } from '@/components/project-home/actionGuard.js'
import { errorText } from '@/utils/errorToast.js'
import ProfileHeader from '@/components/project-home/ProfileHeader.vue'
import ActivityFeed from '@/components/project-home/ActivityFeed.vue'
import { isLiveRun, loadErrorText } from '@/components/project-home/overviewNext.js'
import { templateProfileLine } from '@/utils/projectHomeFormat.js'
import { taskStore, loadProjectTasks } from '@/utils/taskStore.js'
import { onSessionChanged } from '@/utils/auth.js'
import { loadOverview, loadOverviewPart, queueProfileWrite, rereadProfile, overviewPart, putOverviewPart, saveProfileField } from '@/utils/projectOverviewStore.js'

export default {
  name: 'ProjectHomePane',
  components: { AwdInlineError, ProfileHeader, ActivityFeed },
  props: {
    projectId: { type: Number, required: true },
    /** true = 嵌在工作台左栏里（铺满并自己滚动） */
    compact: { type: Boolean, default: false },
    canEdit: { type: Boolean, default: false },
    isClient: { type: Boolean, default: false },
    /** 宿主已经知道当前用户在这份案卷里的身份；确认之前只取案件信息 */
    accessReady: { type: Boolean, default: true },
    /** 宿主提供：重查我在这份案卷里的身份，有结论（或等够了）才返回我现在能不能改 */
    recheckAccess: { type: Function, default: null },
    /** C16：共享案卷的参与人总数（案件库名单：律师 + 客户）；null = 用本机统计 */
    sharedMemberCount: { type: Number, default: null },
  },
  emits: ['open-conversation', 'view-versions'],
  data() {
    // 最近一次确认过的身份 { canEdit, isClient }；null = 还没确认。重查期间沿用，两边都不闪
    return { access: null }
  },
  computed: {
    isLawyer() {
      return !!this.access && !this.access.isClient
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
    // 工作台里换项目不会重建组件，换了 id 就整轮重取
    projectId() {
      this.access = null
      this.syncAccess()
      this.load()
    },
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
    this.saveSeq = {}
    this.saving = {}
    this.syncAccess()
  },
  mounted() {
    this.$el.addEventListener('keydown', dropHeldKey, true)
    this.load()
    // 换了身份：身份重新确认之前（宿主会让本面板 refresh）按「还不知道」处理
    this.offSession = onSessionChanged(() => { this.access = null })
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
    async retryProfile() {
      const row = this.$el.querySelector('.awd-inline-error')
      const held = !!row && row.contains(document.activeElement)
      await loadOverviewPart(this.projectId, 'profile', { force: true })
      await this.$nextTick()
      // 错误行撤掉了，键盘焦点交给恢复出来的编辑入口
      if (!held || this.profileError || document.activeElement !== document.body) return
      const next = this.$el.querySelector('.profile-edit-btn') || this.$el.querySelector('button, [tabindex="0"]')
      if (next) next.focus()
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
    onProfileSave(payload) {
      const pid = this.projectId
      const key = payload.fieldKey
      const mine = this.saveSeq[key] = (this.saveSeq[key] || 0) + 1
      // 打开编辑时，同一个字段上一次改的可能还在路上：它落地之后不算「别人改过」
      const own = this.saving[key]
      this.saving[key] = payload.value
      const latestSave = () => this.saveSeq[key] === mine
      return queueProfileWrite(pid, () => this.saveField(pid, { ...payload, own }, latestSave))
    },
    /** latestSave()：这之后同一个字段没有再存过；payload.own：同一字段上一次还在路上的自己的内容 */
    async saveField(pid, payload, latestSave) {
      let unsure = false
      /** 把编辑框和他写的字还回去。他已经改了更新的、或正在改别的，就不还，说一声没存成 */
      const restoreEdit = (more) => {
        if (pid !== this.projectId || !this.$refs.profileHeader) return true
        return latestSave() && this.$refs.profileHeader.restoreEdit(payload.fieldKey, payload.value, more)
      }
      const failed = (e) => uni.showToast({ title: errorText(e, this.$t('projects.saveFailed')), icon: 'none' })
      try {
        if (payload.fieldKey === 'nextStep') {
          // 后端对客户把「下一步」当作没填返回，和别人清空了长得一样：动它之前先确认我还是律师
          const verdict = this.recheckAccess ? await this.recheckAccess() : undefined
          await this.$nextTick()
          if (pid !== this.projectId) return
          if (!this.access || !this.accessReady) return restoreEdit({ opened: payload.opened }) || failed() // 没弄清：只还他自己写的
          // 下一步是大家都会改的一整句话：写之前先重读，打开编辑之后别人改过就不盖掉，把新的和自己写的都摆出来
          const fields = verdict !== false && this.access.canEdit ? await rereadProfile(pid, { keep: false }) : []
          const latest = nextStepIn(fields)
          if (latest === null) return this.$refs.profileHeader && this.$refs.profileHeader.leaveEdit() // 已经是客户
          if (latest === payload.value.trim()) return putOverviewPart(pid, 'profile', fields)
          if (latest !== payload.opened && (payload.own == null || latest !== payload.own.trim())) {
            putOverviewPart(pid, 'profile', fields)
            return restoreEdit({ opened: latest, conflict: latest }) || failed()
          }
        }
        await saveProfileField(pid, payload.fieldKey, payload.value)
      } catch (e) {
        // ProfileHeader.commitEdit 是乐观退出：emit('save') 后立刻清空编辑态回退显示旧值。
        // 请求真失败时必须把编辑态和刚敲的字还给用户，否则输入静默消失。
        restoreEdit({ opened: payload.opened })
        failed(e)
        unsure = true // 也许已经存进去、只是回包丢了：再改一次时读到的若是它，不算别人改的
      } finally {
        if (!unsure && latestSave()) delete this.saving[payload.fieldKey]
      }
    },
  },
}
</script>

<style lang="scss" scoped src="./project-home-pane.scss"></style>
