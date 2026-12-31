<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<template>
  <view class="version-panel">
    <view v-if="loading" class="version-empty">{{ $t('version.loadingHistory') }}</view>

    <view v-else-if="loadError" class="version-error">
      <view class="version-error-desc">{{ loadErrorLocal ? $t('errors.localServiceDown') : foreignRepoPath ? $t('version.foreignRepositoryDesc', { path: foreignRepoPath }) : $t('version.loadFailedDesc') }}</view>
      <view class="awd-btn awd-btn-primary" @tap="refresh">{{ $t('common.retry') }}</view>
    </view>

    <!-- dev-board#2536: the backend is still checking a repository it found half-made (queued, or our own repair may
         be running): no turn-on prompt meanwhile; refresh() asks again about once a second, a bounded number of times. -->
    <view v-else-if="!enabled && notStartedReason === 'CHECKING'" class="version-empty">{{ $t('version.loadingHistory') }}</view>

    <view v-else-if="!enabled" class="version-intro">
      <!-- dev-board#2536: recording could not start by itself. One plain line says so and why; nothing is shown while
           a repair may still succeed. The button stays only where pressing it can help. -->
      <view v-if="notStartedReason" class="version-intro-desc version-not-started">{{ $t(notStartedReason === 'UNSAFE' ? 'version.notStartedUnsafe' : 'version.notStartedRepairFailed') }}</view>
      <template v-else>
        <view class="version-intro-title">{{ $t('version.notEnabledTitle') }}</view>
        <view class="version-intro-desc">
          {{ $t('version.notEnabledDesc') }}
        </view>
      </template>
      <view v-if="notStartedReason !== 'UNSAFE'" class="awd-btn awd-btn-primary" @tap="enable">{{ $t('version.enable') }}</view>
    </view>

    <template v-else>
      <!-- 「完整历史」：侧栏这条时间线只看得到主线最近 50 条，中栏那个标签页才是
           `git log --graph --all` 的等价物（各稿 + 案件库最新稿 + 事件 + 筛选 + 任选两版对比）。
           没连案件库的案卷同样有用（本机历史本来就在），所以不收进协作状态行。 -->
      <view class="version-history-row">
        <text class="version-history-link" @tap="$emit('open-archive', 'export')">{{ $t('version.archiveMenuExport') }}</text>
        <text class="version-history-link" @tap="$emit('open-history')">{{ $t('version.openFullHistory') }}</text>
      </view>
      <WorkSessionBar
        :working="sessionStatus.working"
        :changed-count="sessionStatus.changedCount"
        :on-draft="sessionStatus.onDraft"
        :before-commit="beforeCommit"
        :cloud-linked="!!displayCloud?.linked"
        @ended="onVersionLanded"
        @discarded="onReload"
        @mainline-resumed="onReload"
        @draft-adopted="onReload"
        @draft-abandoned="onReload"
      />
      <CloudSyncBar
        :cloud="displayCloud"
        :has-connection="hasConnection"
        :conflict-pending="!!(sessionEndConflict || cloudConflict || adoptConflict)"
        :working="sessionStatus.working"
        @open-collab="$emit('open-collab', $event)"
      />
      <view v-if="fileFilter" class="version-file-filter">
        <text class="version-file-filter-text">{{ $t('version.filterOnlyFile', { name: fileFilter.name }) }}</text>
        <text class="version-file-filter-clear" @tap="$emit('clear-file-filter')">{{ $t('version.showAll') }}</text>
      </view>
      <DraftList
        v-if="drafts.length"
        :project-id="projectId"
        :drafts="drafts"
        @created="onReload"
        @switched="onReload"
      />
      <VersionTimeline
        :project-id="projectId"
        :file-filter="fileFilter"
        :drafts="drafts"
        :key="timelineKey"
        @reload-files="onReload"
        @compare-file="$emit('compare-file', $event)"
        @draft-created="onReload"
      />
      <view class="version-footer">
        <text class="version-footer-size">{{ $t('version.repoSize', { size: repoSizeText }) }}</text>
        <text class="version-footer-off" @tap="confirmDisable">{{ $t('version.disable') }}</text>
      </view>
      <!-- 三语境冲突弹窗：/status 判定链 sessionEndConflict > cloudConflict > adoptConflict，
           互斥挂载（后端保证命中前两者中任一个时第三个必为 null，前端按同序取。含崩溃后
           重开面板的场景。 -->
      <AdoptConflictDialog
        v-if="sessionEndConflict && mergePresentation.show"
        mode="session-end"
        :project-id="projectId"
        :session-id="sessionEndConflict.sessionId"
        :draft-name="sessionEndConflict.title"
        :conflicting-paths="sessionEndConflict.conflictingPaths"
        :mainline-tip="sessionEndConflict.mainlineTip"
        :draft-tip="sessionEndConflict.sessionTip"
        :document-merges="mergePresentation.rows"
        :sides="sessionEndConflict.sides || {}"
        :merge-base="sessionEndConflict.mergeBase"
        @resolved="onReload"
        @aborted="refresh"
        @compare-file="$emit('compare-file', $event)"
        @open-merge-review="$emit('open-merge-review', $event)"
        @retry-merge="$emit('retry-merge', $event)"
      />
      <AdoptConflictDialog
        v-else-if="!sessionEndConflict && cloudConflict && mergePresentation.show"
        mode="cloud"
        :project-id="projectId"
        :conflicting-paths="cloudConflict.conflictingPaths"
        :mainline-tip="cloudConflict.mainlineTip"
        :draft-tip="cloudConflict.cloudTip"
        :document-merges="mergePresentation.rows"
        :sides="cloudConflict.sides || {}"
        :merge-base="cloudConflict.mergeBase"
        @resolved="onReload"
        @aborted="refresh"
        @compare-file="$emit('compare-file', $event)"
        @open-merge-review="$emit('open-merge-review', $event)"
        @retry-merge="$emit('retry-merge', $event)"
      />
      <AdoptConflictDialog
        v-else-if="!sessionEndConflict && !cloudConflict && adoptConflict && mergePresentation.show"
        :project-id="projectId"
        :draft-id="adoptConflict.draftId"
        :draft-name="adoptConflict.draftName"
        :conflicting-paths="adoptConflict.conflictingPaths"
        :mainline-tip="adoptConflict.mainlineTip"
        :draft-tip="adoptConflict.draftTip"
        :document-merges="mergePresentation.rows"
        :sides="adoptConflict.sides || {}"
        :merge-base="adoptConflict.mergeBase"
        @resolved="onReload"
        @aborted="onReload"
        @compare-file="$emit('compare-file', $event)"
        @open-merge-review="$emit('open-merge-review', $event)"
        @retry-merge="$emit('retry-merge', $event)"
      />
    </template>
  </view>
</template>

<script>
import { errorText } from '@/utils/errorToast.js'
import {
  getVersionStatus, enableVersionControl, disableVersionControl, listDrafts,
  getCloudStatus, checkCloud, listCloudConnections, getOfficialCloud,
} from '@/services/api.js'
import { shouldAcceptResponse } from '@/utils/requestGeneration.js'
import { documentMergePresentation } from '@/composables/useDocumentMerge.js'
import WorkSessionBar from './WorkSessionBar.vue'
import VersionTimeline from './VersionTimeline.vue'
import DraftList from './DraftList.vue'
import AdoptConflictDialog from './AdoptConflictDialog.vue'
import CloudSyncBar from './CloudSyncBar.vue'

export default {
  name: 'VersionPanel',
  components: { WorkSessionBar, VersionTimeline, DraftList, AdoptConflictDialog, CloudSyncBar },
  props: {
    workStatus: { type: Object, default: null },
    beforeCommit: { type: Function, default: null },
    projectId: { type: [String, Number], required: true },
    fileFilter: { type: Object, default: null },
    documentMergeState: { type: Object, default: null },
    // 页面上的协作抽屉做完动作（交稿/取回/放进案件库/连案件库）后自增一次，
    // 本面板据此重拉状态——否则侧栏这行状态会停在动作之前的样子。
    collabRefreshToken: { type: Number, default: 0 },
    // Parent owns the network snapshot. Undefined keeps standalone usage working;
    // explicit null means the parent has not read this project's status yet.
    cloudSnapshot: { type: Object, default: undefined },
  },
  // adopt-conflict：把「有没有采纳等待处理」同步给页面。本面板一关（切去资源管理器
  // 等），三选一弹窗随组件卸载消失，而后端仍停在待裁决状态、版本捕获整体关闭——
  // 页面据此在面板之外挂一条固定提示条（project-overview.vue 的 .adopt-pending-bar）。
  // status-changed：面板内的结束工作/丢弃/回主线/采纳/放弃等操作都只更新面板自己的
  // 状态，不会通知页面级的顶栏/底部工作状态 chip（它们各自轮询/事件驱动，互不相通）。
  // refresh()/onReload() 每次拉完 /status 都发一次，页面据此重新拉一次自己的状态点。
  // open-merge-review / retry-merge：裁决总览里那两个按钮（「打开合并比对稿」「重试
  // 自动合并」）的出口。标签页与隐藏引擎实例都归页面管，本面板只负责往上传。
  emits: ['compare-file', 'clear-file-filter', 'reload-files', 'adopt-conflict', 'open-collab', 'open-history', 'open-archive', 'status-changed', 'open-merge-review', 'retry-merge', 'version-landed'],
  provide() {
    return { projectId: this.projectId }
  },
  data() {
    return {
      loading: true,
      loadError: false,
      // dev-board#1869: the read failed only because the local service is unreachable
      loadErrorLocal: false,
      // dev-board#2204: this project's history folder belongs to another project - say what to do, not "try later"
      foreignRepoPath: '',
      enabled: false,
      // dev-board#2536: UNSAFE / REPAIR_FAILED when recording could not start by itself, CHECKING while the backend
      // is still looking, else null
      checkingTimer: null,
      notStartedReason: null,
      checkingPolls: 0,
      working: false,
      changedCount: 0,
      onDraft: null,
      drafts: [],
      adoptConflict: null,
      cloudConflict: null,
      sessionEndConflict: null,
      cloud: null,
      hasConnection: false,
      repoSizeBytes: 0,
      timelineKey: 0,
      busy: false,
      refreshSeq: 0,
    }
  },
  computed: {
    sessionStatus() {
      return this.workStatus || { working: this.working, changedCount: this.changedCount, onDraft: this.onDraft }
    },
    displayCloud() {
      return this.cloudSnapshot === undefined ? this.cloud : this.cloudSnapshot
    },
    mergePresentation() {
      const conflict = this.sessionEndConflict || this.cloudConflict || this.adoptConflict
      const ctx = this.sessionEndConflict ? 'session-end' : this.cloudConflict ? 'cloud' : 'adopt'
      return documentMergePresentation(conflict, ctx, this.documentMergeState)
    },
    // 仓里没有公共的字节格式化工具（FilePreview/FileStagingArea/MarketPane 各写各的），
    // 这里照 FileStagingArea.formatSize 的口径写一份，不为一处新造公共模块。
    repoSizeText() {
      const n = Number(this.repoSizeBytes) || 0
      if (n >= 1024 * 1024 * 1024) return (n / 1024 / 1024 / 1024).toFixed(1) + 'GB'
      if (n >= 1024 * 1024) return Math.round(n / 1024 / 1024) + 'MB'
      if (n >= 1024) return Math.round(n / 1024) + 'KB'
      return n + 'B'
    },
  },
  watch: {
    collabRefreshToken() {
      this.refresh()
    },
    // The CHECKING asks belong to one project: a new project starts with none (today the page reLaunches instead).
    projectId() {
      this.refreshSeq += 1
      if (this.checkingTimer) clearTimeout(this.checkingTimer)
      this.checkingTimer = null
      this.checkingPolls = 0
    },
  },
  async mounted() {
    const seq = this.refreshSeq + 1
    await this.refresh()
    if (!shouldAcceptResponse(seq, this.refreshSeq)) return
    if (this.cloudSnapshot !== undefined) return
    // 静默探活一次案件库连通性（会真的 fetch 远端，不同于 refresh() 里 getCloudStatus
    // 读的本地快照）；失败不打断——状态行里的「暂时连不上案件库」已经覆盖了这种情况。
    checkCloud(this.projectId).then((res) => {
      if (shouldAcceptResponse(seq, this.refreshSeq)) this.cloud = (res && res.data) || null
    }).catch(() => {})
  },
  created() {
    // dev-board#1869: the local service came back (desktop health, see utils/localServiceRecovery.js)
    if (typeof window !== 'undefined') { window.addEventListener('awd:local-service-recovered', this.onLocalServiceRecovered); window.addEventListener('awd:server-recovered', this.onLocalServiceRecovered) }
  },
  beforeUnmount() {
    this.refreshSeq += 1
    if (this.checkingTimer) clearTimeout(this.checkingTimer)
    this.checkingTimer = null
    if (typeof window !== 'undefined') { window.removeEventListener('awd:local-service-recovered', this.onLocalServiceRecovered); window.removeEventListener('awd:server-recovered', this.onLocalServiceRecovered) }
  },
  methods: {
    // dev-board#2536: while the backend is still checking (CHECKING), ask again about once a second for the first 30
    // times, then every 30 s (our own young staging lock can take up to 5 minutes to heal), until the state resolves or
    // the panel closes (beforeUnmount drops the timer; a timer that fires anyway sees it is no longer current).
    scheduleCheckingRefresh() {
      if (this.checkingTimer) clearTimeout(this.checkingTimer)
      this.checkingTimer = null
      if (this.notStartedReason !== 'CHECKING') {
        this.checkingPolls = 0
        return
      }
      const delay = this.checkingPolls < 30 ? 1000 : 30000
      this.checkingPolls += 1
      const handle = setTimeout(() => {
        if (this.checkingTimer !== handle) return
        this.checkingTimer = null
        this.refresh()
      }, delay)
      this.checkingTimer = handle
    },
    // dev-board#1869: reload by itself once the local service is back, instead of waiting for 重试
    onLocalServiceRecovered() {
      if (this.loadError) return this.refresh()
    },
    // refresh() 的触发源很多（mounted/collabRefreshToken watcher/onReload，onReload 又被
    // WorkSessionBar 结束工作段、三选一冲突弹窗 resolved/aborted 等一堆事件各自触发），
    // 互相之间可能重叠。没有请求代次的话，先发的那次 getVersionStatus 若后回，会把
    // 后发的那次已经渲染好的更新状态覆盖回旧值——工作段/稿态/采纳冲突全部倒退，
    // 且没有任何错误提示。只认"此刻最新一次" refresh 发出的响应。
    async refresh() {
      const seq = ++this.refreshSeq
      this.loading = true
      try {
        let res
        // A cloud fetch may hold the repository lock. Retry only this transient read failure;
        // never wait for the lock on a server thread or replay a write operation.
        // C29 (lane C): after ending a session the automatic 交稿 pushes under the lock for 4–6 s on a saturated
        // link. Busy means still working, not a failed read: wait it out (0.5 s, 1 s, then 2 s steps; ~24 s).
        for (let attempt = 0; attempt < 18; attempt++) {
          if (!shouldAcceptResponse(seq, this.refreshSeq)) return
          try {
            res = await getVersionStatus(this.projectId)
            break
          } catch (e) {
            if (e.kind !== 'VERSION_BUSY' || attempt === 17) throw e
            await new Promise((resolve) => setTimeout(resolve, attempt < 4 ? 500 : attempt < 8 ? 1000 : 2000))
          }
        }
        if (!shouldAcceptResponse(seq, this.refreshSeq)) return
        const d = (res && res.data) || {}
        this.enabled = !!d.enabled
        this.notStartedReason = this.enabled ? null : (d.notStartedReason || null)
        this.scheduleCheckingRefresh()
        this.working = !!d.working
        this.changedCount = d.changedCount || 0
        this.repoSizeBytes = d.repoSizeBytes || 0
        this.onDraft = d.onDraft || null
        this.adoptConflict = d.adoptConflict || null
        this.cloudConflict = d.cloudConflict || null
        this.sessionEndConflict = d.sessionEndConflict || null
        this.$emit('adopt-conflict', !!(this.adoptConflict || this.cloudConflict || this.sessionEndConflict))
        this.$emit('status-changed', { enabled: this.enabled, working: this.working, changedCount: this.changedCount, onDraft: this.onDraft })
        this.timelineKey += 1
        this.loadError = false
        this.loadErrorLocal = false
        this.foreignRepoPath = ''
        if (this.enabled) {
          await this.fetchDrafts()
          await this.fetchCloudState()
        } else {
          this.drafts = []
          this.cloud = null
          this.hasConnection = false
        }
      } catch (e) {
        if (!shouldAcceptResponse(seq, this.refreshSeq)) return
        // 读取失败绝不能落到"未开启"引导页——那会让律师误以为从没开过版本记录，
        // 去重复点开启。宁可显示可区分的错误态，保留 enabled 的上一次已知值。
        console.warn('[Version] 读取状态失败', e)
        this.loadError = true
        // dev-board#1869: a transport failure to the local backend - the status bar and the action that hit it
        // already say so; a second toast (one toast slot) could even overwrite theirs. Name it inline only.
        this.loadErrorLocal = !!e && /request:fail/i.test(`${e.errMsg || ''} ${e.message || ''}`)
        if (this.loadErrorLocal) return
        this.foreignRepoPath = (e && e.kind === 'FOREIGN_REPOSITORY' && (e.repoPath || '…')) || ''
        if (this.foreignRepoPath) return
        // Still busy after the wait: say busy (the server's own words), never 「读取失败」
        const busyText = e && e.kind === 'VERSION_BUSY' && e.message
        uni.showToast({ title: busyText || this.$t('version.loadFailedToast'), icon: 'none' })
      } finally {
        if (shouldAcceptResponse(seq, this.refreshSeq)) this.loading = false
      }
    },
    async fetchDrafts() {
      try {
        const res = await listDrafts(this.projectId)
        this.drafts = (res && res.data && res.data.drafts) || []
      } catch (e) {
        console.warn('[Version] 读取稿列表失败', e)
        this.drafts = []
      }
    },
    // 云端状态条要用的两样东西：linked/pendingUpload/remoteAhead（本地缓存，不联网）
    // 与「设不设得出共享按钮」。两者互相独立失败，各自吞错误置默认，不拖累 refresh()
    // 主流程（离线时版本记录本地功能照常可用）。
    async fetchCloudState() {
      if (this.cloudSnapshot === undefined) {
        try {
          const res = await getCloudStatus(this.projectId)
          this.cloud = (res && res.data) || null
        } catch (e) {
          console.warn('[Version] 读取云端状态失败', e)
          this.cloud = null
        }
      }
      try {
        const res = await listCloudConnections()
        const list = (res && res.data && res.data.connections) || []
        // 官方案件库一键即连（本机已连 产品账户就够了），所以「设不设得出
        // 共享入口」的判据不只是"已经有连接"——本站提供官方案件库时同样算有。
        let officialAvailable = false
        try {
          const off = await getOfficialCloud()
          officialAvailable = !!(off && off.data && off.data.available)
        } catch (e) {
          console.warn('[Version] 读取官方案件库状态失败', e)
        }
        this.hasConnection = list.length > 0 || officialAvailable
      } catch (e) {
        console.warn('[Version] 读取云端连接失败', e)
        this.hasConnection = false
      }
    },
    // 退回/开稿/切线/采纳/放弃：都可能改变磁盘上打开中的文件，统一走这一条重载链
    // （见 fileOpenTabs.js 的 onVersionReloadFiles）；也都要重拉一次状态，
    // 工作段/稿态/稿列表/采纳冲突态全部以 /status 为准。
    onReload(affectedFileIds) {
      this.refresh()
      this.$emit('reload-files', affectedFileIds || [])
      this.$emit('version-landed')
    },
    // 「结束本次工作」不改磁盘（没有 affectedFileIds 可言），所以不走上面那条重载链；
    // 但它落定了新的一版，打开中的编辑器顶上那条溯源必须重新问一次——不问的话律师
    // 刚起的名字不会出现（一直写着「初始版本」或自动存档的标题），刚敲的那些段落也
    // 一直挂着「本机未保存的改动」，得再改一次才刷新（真机反馈 A2 / C5）。
    onVersionLanded() {
      this.refresh()
      this.$emit('version-landed')
    },
    // 二次确认照 VersionNodeDetail「退回到这一版」的写法（uni.showModal）。
    // 这一步不可撤销，且会把整条时间线一次性删掉，措辞要把后果说全。
    confirmDisable() {
      if (this.busy) return
      uni.showModal({
        title: this.$t('version.disable'),
        content: this.$t('version.disableConfirmContent'),
        confirmText: this.$t('version.disableConfirmOk'),
        // 不可撤销：红色确认键，默认焦点落在「取消」（巡检 1204-0050，原来是绿色主按钮且预先聚焦）
        danger: true,
        success: async (r) => {
          if (!r.confirm) return
          this.busy = true
          try {
            await disableVersionControl(this.projectId)
            uni.showToast({ title: this.$t('version.disabled'), icon: 'none' })
            await this.refresh()
          } catch (e) {
            uni.showToast({ title: errorText(e, this.$t('version.disableFailed')), icon: 'none' })
          } finally {
            this.busy = false
          }
        },
      })
    },
    async enable() {
      if (this.busy) return
      this.busy = true
      try {
        await enableVersionControl(this.projectId)
        await this.refresh()
      } catch (e) {
        uni.showToast({ title: errorText(e, this.$t('version.enableFailed')), icon: 'none' })
      } finally {
        this.busy = false
      }
    },
  },
}
</script>

<style lang="scss" scoped>
.version-panel { display: flex; flex-direction: column; height: 100%; }
.version-empty { padding: 12px var(--awd-panel-pad-x); color: var(--awd-text-3); font-size: var(--awd-font-size-body); }
.version-intro { padding: 16px var(--awd-panel-pad-x); }
.version-intro-title { font-size: var(--awd-font-size-title); font-weight: 600; margin-bottom: 6px; }
.version-intro-desc { font-size: var(--awd-font-size-body); color: var(--awd-text-2); line-height: 1.6; margin-bottom: 12px; }
.version-error { padding: 16px var(--awd-panel-pad-x); }
.version-error-desc { font-size: var(--awd-font-size-body); color: var(--awd-danger-text); line-height: 1.6; margin-bottom: 12px; }
.version-file-filter {
  display: flex; align-items: center; justify-content: space-between;
  padding: 6px var(--awd-panel-pad-x); background: var(--awd-accent-soft); border-bottom: 1px solid var(--awd-border);
  font-size: var(--awd-panel-fs); color: var(--awd-text-2);
}
.version-file-filter-clear { color: var(--awd-text); text-decoration: underline; }
.version-history-row {
  display: flex; justify-content: space-between; align-items: center; gap: 8px; flex-wrap: wrap;
  padding: 4px var(--awd-panel-pad-x); border-bottom: 1px solid var(--awd-border);
}
.version-history-link { font-size: var(--awd-panel-fs-meta); color: var(--awd-text); text-decoration: underline; }
.version-footer {
  display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 4px;
  padding: 6px var(--awd-panel-pad-x); border-top: 1px solid var(--awd-border);
  font-size: var(--awd-panel-fs-meta); color: var(--awd-text-3);
}
.version-footer-off { color: var(--awd-text-3); text-decoration: underline; flex-shrink: 0; }

</style>
