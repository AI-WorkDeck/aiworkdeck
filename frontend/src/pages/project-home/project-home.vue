<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<template>
  <view class="page-project-home">
    <view class="home-topbar">
      <text class="home-back btn-project-list" @tap="goProjectList">{{ $t('projects.backToList') }}</text>
      <text class="home-topbar-title">{{ projectName || $t('projects.overviewPageTitle') }}</text>
      <view class="home-enter btn-workbench" @tap="goWorkbench">{{ $t('projects.enterWorkbench') }}</view>
    </view>

    <view v-if="projectId" class="home-body">
      <view class="home-side">
        <ProjectHomePane
          ref="pane"
          :project-id="projectId"
          :can-edit="canEdit"
          :is-client="isClient"
          :access-ready="accessReady"
          :project-name="projectName"
          :ownership="ownership"
          @access-refused="recheck"
          @retry="recheck"
          @ownership-changed="recheck"
          @open-conversation="onOpenConversation"
          @view-versions="goWorkbench"
        />
      </view>
      <view class="home-main">
        <ProjectNextPane
          ref="next"
          :project-id="projectId"
          :user-id="userId"
          :can-edit="canEdit"
          :is-client="isClient"
          :access-ready="accessReady"
          :identity-failed="accessFailed"
          home-open
          :dialog-open="dialog.visible"
          :importing="importing"
          @open-task="openTask"
          @open-file="onOpenFile"
          @open-conversation="onOpenConversation"
          @view-all="onViewAll"
          @new-document="onNewDocument"
          @choose-files="onChooseFiles"
          @import-files="onImportFiles"
          @access-refused="recheck"
          @retry="recheck"
        />
      </view>
    </view>

    <TaskDialog
      :visible="dialog.visible"
      :mode="dialog.task ? 'edit' : 'create'"
      :task="dialog.task"
      :project-id="projectId"
      @open-file="onOpenFile"
      @open-project="goWorkbench"
      @close="dialog = { visible: false, task: null }"
    />
    <TabsPlusMenu ref="newMenu" @select="onNewDocumentSelect" />
  </view>
</template>

<script>
// 项目概览页（产品语言里的「项目概览页」）。注意与 pages/project-overview 区分：
// 后者在代码里是**工作台**，同名不同物。
//
// 本页只留给直链与深链（收藏、AI 给出的链接）；产品流程里概览就在工作台：
// 左栏是 ProjectHomePane，没开标签时的中栏是 ProjectNextPane。这里是同样两块，宽屏左右两列、窄屏上下排。
// 本页做的事：读 query、确认当前用户在这份案卷里的身份（工作台那边由页面传入，这里没人知道，自己取一次）、
// 把打开文件 / 对话 / 查看全部转成进工作台的跳转。
import ProjectHomePane from '@/components/project-home/ProjectHomePane.vue'
import ProjectNextPane from '@/components/project-home/ProjectNextPane.vue'
import TaskDialog from '@/components/calendar/TaskDialog.vue'
import TabsPlusMenu from '@/components/TabsPlusMenu.vue'
import { getMyProjects, getProject, getCurrentUser as fetchCurrentUser, createFile } from '@/services/api.js'
import { getCurrentUser, getSessionId, onSessionChanged } from '@/utils/auth.js'
import { isDesktopHost } from '@/services/host.js'
import { t } from '@/i18n'
import { errorText } from '@/utils/errorToast.js'
import { canEditProfile } from '@/utils/projectHomeFormat.js'
import { SLOW_MS, loadOverviewPart, overviewPart } from '@/utils/projectOverviewStore.js'
import { importDroppedFiles, chooseAndImportFiles } from '@/utils/projectImport.js'
import { recordProjectVisit } from '@/utils/recentProjects.js'

export default {
  name: 'ProjectHome',
  components: { ProjectHomePane, ProjectNextPane, TaskDialog, TabsPlusMenu },
  data() {
    return {
      projectId: 0,
      openFileId: '',
      firstShowDone: false,
      projectName: '',
      userId: null,
      canEdit: false,
      isClient: false,
      accessReady: false,
      /** 我是谁没读到（按客户处理着）：主列给「重试」 */
      accessFailed: false,
      /** 项目详情里的归属：负责人注销后左栏据此给「接手」 */
      ownership: null,
      importing: false,
      dialog: { visible: false, task: null },
    }
  },
  onLoad(query) {
    const id = Number((query && query.id) || 0)
    if (!id) {
      uni.showToast({ title: this.$t('projects.missingProjectParam'), icon: 'none' })
      uni.redirectTo({ url: '/pages/project-list/project-list' })
      return
    }
    this.projectId = id
    // openFileId 本页自己不消费，原样透传给工作台
    this.openFileId = query && query.openFileId ? String(query.openFileId) : ''
    recordProjectVisit(id)
    this.loadAccess()
  },
  onShow() {
    if (typeof window !== 'undefined') window.__checkbaProjectHomeVm = this
    // 挂载时 pane 已经拉过一轮，第一次 onShow 跳过，之后每次切回刷一次
    if (!this.firstShowDone) {
      this.firstShowDone = true
      return
    }
    this.recheck()
  },
  watch: {
    // 正开着任务弹窗时变成了客户：里面有负责人、备注和文件名
    isClient(client) {
      if (client) this.dialog = { visible: false, task: null }
    },
  },
  mounted() {
    this.offSession = onSessionChanged((event) => {
      this.accessReady = false
      this.dialog = { visible: false, task: null }
      // 本页签自己退出：页面马上离开，不再发请求
      if (getSessionId() || isDesktopHost() || (event && event.otherTab)) this.recheck()
    })
    if (typeof window !== 'undefined') window.__checkbaProjectHomeVm = this
  },
  beforeUnmount() {
    if (this.offSession) this.offSession()
    clearTimeout(this._accessTimer)
    // 多实例守卫：只清指向自己的指针。用本页自己的指针名，复用工作台的
    // __checkbaActiveOverviewVm 会让工作台的全局事件被本页拦掉。
    if (typeof window !== 'undefined' && window.__checkbaProjectHomeVm === this) {
      window.__checkbaProjectHomeVm = null
    }
  },
  methods: {
    goWorkbench() {
      let url = `/pages/project-overview/project-overview?id=${this.projectId}`
      if (this.openFileId) url += `&openFileId=${encodeURIComponent(this.openFileId)}`
      uni.reLaunch({ url })
    },
    /** 我在这份案卷里是谁。读不到、或清单里没有这份案卷时按客户处理：宁可少给，不把下一步、负责人、对话给错人。 */
    async loadAccess() {
      const request = this._accessRequest = (this._accessRequest || 0) + 1
      // 第一次就等不到结论：先按客户露面，不无限空白；迟到的结果回来再更新
      clearTimeout(this._accessTimer)
      this._accessTimer = setTimeout(() => {
        if (request !== this._accessRequest || this.accessReady) return
        Object.assign(this, { isClient: true, canEdit: false, userId: '', accessReady: true, accessFailed: true })
      }, SLOW_MS)
      let card = null
      let failed = false
      try {
        // GET /api/projects/my 返回**裸数组**，不是信封
        const res = await getMyProjects()
        card = (Array.isArray(res) ? res : []).find((p) => Number(p.id) === this.projectId) || null
      } catch (e) {
        failed = true
        console.warn('[ProjectHome] 读取项目身份失败', e)
      }
      if (request !== this._accessRequest) return
      const user = getCurrentUser()
      const role = (card && card.myRole) || ''
      this.projectName = (card && card.name) || ''
      const isClient = !!(user && user.role === 'CLIENT') || !role || role.startsWith('CLIENT')
      // 本机免登下没有会话缓存：负责人就是我时项目卡上有我的 id，其余情况问一次后端
      let userId = (user && user.id) || (role === 'OWNER' && card.userId) || null
      if (userId == null && !isClient) {
        try {
          const me = await fetchCurrentUser()
          userId = (me && me.data && me.data.id) || null
        } catch (e) {
          failed = true
          console.warn('[ProjectHome] 读取当前用户失败', e)
        }
        if (request !== this._accessRequest) return
      }
      let ownership = null
      if (!isClient) {
        try {
          ownership = await getProject(this.projectId)
        } catch (e) {
          // 归属只决定要不要给「接手」，读不到不影响这个人是谁
          console.warn('[ProjectHome] 读取项目归属失败', e)
        }
        if (request !== this._accessRequest) return
      }
      const ownerless = !!ownership && ownership.ownerState === 'OWNERLESS'
      clearTimeout(this._accessTimer)
      // 一起赋值：等得太久时上面的定时器已经按客户放行，迟到的结论要整体盖过去
      Object.assign(this, { isClient, canEdit: canEditProfile(role) && !isClient && !ownerless, ownership, userId: userId == null ? '' : userId, accessReady: true, accessFailed: failed }) // userId '' = 读过了也不知道我是谁
    },
    /** 页面重新可见、或换了身份：先弄清我现在是谁，再取新的 */
    async recheck() {
      await this.loadAccess()
      await this.$nextTick()
      for (const pane of [this.$refs.pane, this.$refs.next]) if (pane) pane.refresh()
    },
    openTask(task) {
      this.dialog = { visible: true, task: task || null }
    },
    onViewAll(group) {
      const base = `/pages/project-overview/project-overview?id=${this.projectId}`
      uni.reLaunch({ url: base + (group === 'files' ? '&pane=files' : '') })
    },
    onOpenFile(payload) {
      if (!payload || payload.fileId == null) return
      uni.reLaunch({ url: `/pages/project-overview/project-overview?id=${this.projectId}&openFileId=${encodeURIComponent(payload.fileId)}` })
    },
    onNewDocument(trigger) {
      if (this.$refs.newMenu) this.$refs.newMenu.open({ anchor: trigger ? trigger.getBoundingClientRect() : null, trigger })
    },
    async onNewDocumentSelect(kind) {
      if (kind === 'web') return this.goWorkbench()
      const base = this.$t(kind === 'xlsx' ? 'fileTree.defaultSpreadsheetName' : kind === 'pptx' ? 'fileTree.defaultPresentationName' : 'fileTree.defaultDocumentName')
      const files = overviewPart(this.projectId, 'files')
      const used = new Set(((files && files.data && files.data.rootNames) || []).map((n) => n.toLocaleLowerCase()))
      let name = `${base}.${kind}`
      for (let n = 2; used.has(name.toLocaleLowerCase()); n++) name = `${base} (${n}).${kind}`
      try {
        const res = await createFile(this.projectId, null, name, kind, null, null)
        const file = (res && res.data) || res
        if (!file || !file.id) throw new Error('create file: empty response')
        this.onOpenFile({ fileId: file.id })
      } catch (e) {
        uni.showToast({ title: errorText(e, t('fileTree.createFileFailedRetry')), icon: 'none' })
      }
    },
    onChooseFiles() {
      return this.runImport((pid) => chooseAndImportFiles(pid, () => { this.importing = true }))
    },
    onImportFiles(files) {
      this.importing = true
      return this.runImport((pid) => importDroppedFiles(pid, files))
    },
    async runImport(run) {
      const pid = this.projectId
      try {
        if (await run(pid)) await loadOverviewPart(pid, 'files', { restart: true })
      } catch (e) {
        uni.showToast({ title: errorText(e, t('fileTree.importFileFailedRetry')), icon: 'none' })
      } finally {
        this.importing = false
      }
    },
    onOpenConversation(conversationId) {
      if (!conversationId) return
      // 把会话 id 带到工作台；工作台 onLoad 读到 conversationId 会调既有的
      // loadHistoryChat。本页绝不内嵌 ChatInterface —— loadHistoryChat 是完整
      // 切换会话，会在用户还没进工作台时就抢占当前会话。
      const url = `/pages/project-overview/project-overview?id=${this.projectId}`
        + `&conversationId=${encodeURIComponent(conversationId)}`
      uni.reLaunch({ url })
    },
    goProjectList() {
      // 列表与概览会被反复来回点：上一页就是列表时回退，否则 redirectTo 换掉本页。
      // 双向 navigateTo 会在页面栈里堆出多个列表实例（页面栈多实例地雷）。
      const pages = typeof getCurrentPages === 'function' ? getCurrentPages() : []
      const prev = pages.length >= 2 ? pages[pages.length - 2] : null
      if (prev && prev.route === 'pages/project-list/project-list') {
        uni.navigateBack({ delta: 1 })
      } else {
        uni.redirectTo({ url: '/pages/project-list/project-list' })
      }
    },
  },
}
</script>

<!-- 样式单一来源：./project-home.scss（与 project-overview.vue 同形制） -->
<style lang="scss" scoped src="./project-home.scss"></style>
