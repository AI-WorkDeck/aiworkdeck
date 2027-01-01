<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<template>
  <view class="plugin-pane">
    <view v-if="legacyProjectCommunication || legacyLawfirmWorkflow" class="plugin-error plugin-update" role="status">
      <text>{{ $t(legacyLawfirmWorkflow ? 'panels.ppLawfirmWorkflowUpdate' : 'panels.ppCommunicationUpdate', { version: installedPluginVersion }) }}</text>
      <button type="button" @click="openPluginUpdate">{{ $t('panels.ppOpenPluginUpdate') }}</button>
    </view>
    <iframe
      v-else-if="url && (!isWebPlugin || authorizationReady)"
      :key="sessionGeneration"
      ref="pluginFrame"
      :src="url"
      :sandbox="sandboxAttr"
      class="plugin-iframe"
      frameborder="0"
      @load="onFrameLoad"
    ></iframe>
    <!-- 核验授权期间由下方骨架屏占位（dev-board#2055 S1b），不再只显示一行字 -->
    <view v-else-if="url && isWebPlugin && !authorizationInvalid" class="plugin-verifying"></view>
    <view v-else class="plugin-error">
      <text>{{ $t(authorizationInvalid ? 'panels.ppAuthorizationChanged' : 'panels.ppLoadFailed') }}</text>
    </view>
    <!-- 骨架屏（dev-board#2055 S1b）：从第一帧起盖住空白 iframe，插件发出第一个桥调用或 1.5 秒后撤掉 -->
    <view v-if="isWebPlugin && !pluginAlive && !authorizationInvalid && !legacyProjectCommunication && !legacyLawfirmWorkflow" class="plugin-skeleton">
      <!-- 同 AwdLoadingBlock 的行式骨架；不引组件：PluginPane 的源码级测试会剥掉 import 直接求值组件对象 -->
      <view class="plugin-skeleton-rows" role="status" aria-busy="true" :aria-label="$t('panels.ppVerifying')">
        <view v-for="i in 4" :key="i" class="plugin-skeleton-row" :style="{ width: (92 - (i % 3) * 14) + '%' }"></view>
      </view>
    </view>
  </view>
</template>

<script>
// 插件面板：承载 manifest.frontendEntry 指向的页面。两种形态，行为刻意不同。
//
// 1) 绝对 http(s) URL（旧形态）：iframe 直接打开，不发握手、不响应桥调用。
//    这类插件从来就是"内嵌一个外部网页"，所以保留它自己的源（allow-same-origin，登录态/存储照常）
//    与脚本、表单、弹窗、下载；sandbox 只收走顶层导航（S26：不带 sandbox 的外站 iframe 能把整个
//    工作台导航到别的页面）。它与应用页（file:// / dev server）不同源，allow-same-origin 不会让它
//    碰到宿主；下面那条「绝不能加」说的是走 /api/plugin-web/ 的 Web 插件。
// 2) web/ 相对路径（规范 v2.3 的 Web 插件）：后端 /api/plugin-web/ 静态服务，
//    iframe 带 sandbox="allow-scripts allow-forms"，与宿主只通过 postMessage 桥通信。
//
// **sandbox 绝不能加 allow-same-origin。** iframe 一旦与应用同源，插件脚本就能读到
// localStorage 里的 X-Session-Id 并打全部 /api/*，等于把宿主的全部权限白送给插件；
// 没有它，iframe 是 opaque origin，除了这座桥没有第二条路。桥上每个方法都按
// manifest.permissions 逐调用校验——权限声明在这里第一次成为真实的执行边界
// （JAR 插件同 JVM 同权限，做不到这一点）。
//
// 桥协议（与 sdk/plugin-sdk/awd-plugin-sdk.js 及官网模板/宿主模拟器同一份契约，
// 三处任何一处单独改动都会让插件跑不起来）：
//   握手  宿主 -> 插件   { awd: 1, type: 'init', context: { pluginId, projectId, language, brand, theme, themeTokens } }
//   请求  插件 -> 宿主   { awd: 1, type: 'call', seq, method, params }
//   响应  宿主 -> 插件   { awd: 1, type: 'result', seq, ok, result | error: { code, message } }
//   主题  宿主 -> 插件   { awd: 1, type: 'theme', theme, tokens }（v2.6，切换时推送；
//   老 SDK 不认识这个 type 会静默忽略，新 SDK 在老宿主上收不到推送则停在握手快照）
//   事件  宿主 -> 插件   { awd: 1, type: 'event', event, data }（v2.7，显式 events.subscribe 后才推送；
//   payload 刻意为空——事件是「该重拉了」的信号，数据由插件按各自权限闸拉取）
//
// v2.7 实验 API：x- 前缀方法只对本机 dev 免签直装的插件开放（devInstalled prop），
// 广场装的插件调用一律 experimental_not_allowed——运行时闸是真保证，受理扫描只是辅助。
import {
  getPlugins, getProjectFiles, getFileText, getAiConversations, invokePluginTool, pluginAiComplete, getPluginSettings, requestPluginIm, requestPluginNotifications,
  requestPluginLawFirm, createPluginProject, requestPluginBidLeads,
  createEvidenceLink, addEvidenceTargets, getEvidenceLink, listEvidenceLinks,
  getTeam, getProjectMembers, getCurrentUser, searchProjectContent, getProjectTags, getProjectWorklogSummary,
  getSensitiveOptions, previewSensitiveFile, desensitizeFile, restoreSensitiveFile, getSensitiveRecovery, getSensitiveMapping, saveSensitiveMapping,
  getLitigationVisualStatus, getLitigationDiagrams, getLitigationKickoffPrompt, restyleLitigationDiagram, packStatus, packInstall,
  getProjectLocalPath
} from '@/services/api.js'
import { host } from '@/services/host.js'
import { panelBrand } from '@/config/brand.js'
import { loadSiteLinks, siteLinks } from '@/utils/siteLinks.js'
import { aiBlockedFeatureOn, aiRefusalKey } from '@/utils/aiAccess.js'
import { createPluginCollectionServices } from '@/utils/pluginCollectionServices.js'
import { subscribe as subscribeTaskChanges } from '@/utils/taskStore.js'
import { createPluginInsightServices } from '@/utils/pluginInsightServices.js'
import { createPluginVoiceServices } from '@/utils/pluginVoiceServices.js'
import { createPluginBusinessServices, clonePluginData } from '@/utils/pluginBusinessServices.js'
import { createPluginPlatformServices } from '@/utils/pluginPlatformServices.js'
import { createPluginDocsBridge } from '@/utils/pluginDocsBridge.js'
import * as pluginDocsApi from '@/services/pluginDocsApi.js'
import { PLUGIN_DOC_ACTIONS } from '@/config/pluginDocActions.js'
import { announceAiChangesWithdrawn, withdrawsChanges } from '@/utils/aiChangesWithdrawn.js'
import { APP_LANGUAGE_EVENT, getAppLanguage } from '@/utils/appLanguage.js'
import { getResolvedTheme, collectThemeTokens, APP_THEME_EVENT } from '@/utils/appTheme.js'
import { resolveAnchor, toPluginLink, toTargetInputs } from '@/utils/pluginEvidence.js'
import { createEvidenceLinkForSelection } from '@/pages/project-overview/evidenceLinkCore.js'
import { WPS_INTERNAL_HTTP_LINK_BASE } from '@/config/workbenchActions.js'
import { preparePluginImDrag, endPluginImDrag } from '@/utils/pluginImDrag.js'
import { ACCOUNT_CHANGED_EVENT, requireAccount, requirePluginSubscription } from '@/utils/requireAccount.js'
import { loadImDirectory, addImFriend, removeImFriend } from '@/utils/imDirectory.js'
import { setHostEntry, hostEntries } from '@/composables/useHostEntries.js'
import { getCurrentUser as getAuthUser } from '@/utils/auth.js'
import { runHostDownload } from '@/utils/hostDownload.js'
import { revealInFolderKey } from '@/utils/windowChrome.js'

/** 桥协议版本 */
const PROTOCOL = 1
// 浏览器的一次用户激活约 5 秒失效；过了这个时间，之前的点击已经不可能还有效
const ACTIVATION_SPENT_MS = 6000
// 骨架屏最长显示时间：插件一直不发桥调用（纯静态页 / 出错）时也不能永远盖着（dev-board#2055 S1b）
const SKELETON_MAX_MS = 1500

/** files.read 的文本上限，与 SDK 契约/官网宿主模拟器一致 */
const READ_LIMIT = 5 * 1024 * 1024

/** 插件级 KV 的总量上限（序列化后字节数近似），与 SDK 契约一致 */
const STORAGE_LIMIT = 64 * 1024

/** 插件级 KV 在宿主 localStorage 里的键前缀 */
const STORAGE_PREFIX = 'awd_plugin_kv_'

/** ai.request 的 prompt+system 合计字符上限（与后端 PluginController.AI_REQUEST_MAX_CHARS 一致） */
const AI_REQUEST_MAX_CHARS = 16000
// A panel must be able to tell these two from a failure it may send again by itself (dev-board#3198)
const stopCode = (e) => e?.maybeProcessed ? 'maybe_processed' : e?.maintenance ? 'maintenance' : ''

/**
 * 事件通道（v2.7）：事件名 -> { permission: 订阅所需权限（null=不需要）, throttleMs: 转发合并窗口 }。
 * 未达权限的事件名在 subscribe 时静默剔除（回声集合里自然缺席），与老宿主 unknown_method 降级同一取向。
 */
const PLUGIN_EVENTS = {
  'speech.progress': { permission: 'speech', throttleMs: 100 },
  'speech.stopped': { permission: 'speech', throttleMs: 0 },
  'calendar.changed': { permission: 'tasks', throttleMs: 300 },
  'favorites.changed': { permission: 'file_read', throttleMs: 300 },
  'clipboard.changed': { permission: 'clipboard', throttleMs: 300 },
  'files.changed': { permission: 'file_read', throttleMs: 500 },
  'selection.changed': { permission: 'editor', throttleMs: 300 },
  'project.switched': { permission: null, throttleMs: 0 },
  'account.changed': { permission: null, throttleMs: 0 },
  // v2.9：宿主设置表单保存后推送（只推给设置所属的插件，见 mounted 里的过滤）
  'settings.changed': { permission: null, throttleMs: 0 },
  'billing.changed': { permission: null, throttleMs: 0 },
  'lawfirm.navigate': { permission: null, throttleMs: 0 },
  // 宿主左栏（PluginWorkspaceSummary）与中栏插件标签联动指令（如切换会话、发起私聊、打开对话框、切换视图）
  'sidebar.command': { permission: null, throttleMs: 0 }
}

// files.read 允许读取的扩展名。后端 /api/files/{id}/text 会对 docx/pdf 这类做文本抽取，
// 所以白名单不止纯文本；名单之外一律当二进制拒绝，避免把一份 zip 的字节当"内容"塞回插件。
const READABLE_EXTS = new Set([
  'txt', 'md', 'markdown', 'json', 'csv', 'tsv', 'log', 'xml', 'html', 'htm',
  'yml', 'yaml', 'js', 'ts', 'css', 'sql', 'ini', 'conf', 'properties',
  'doc', 'docx', 'rtf', 'pdf', 'ppt', 'pptx', 'xls', 'xlsx'
])

function extOf(name) {
  const dot = String(name || '').lastIndexOf('.')
  return dot < 0 ? '' : String(name).slice(dot + 1).toLowerCase()
}

/** ui.openSettings 可开的设置分区 → 工作台设置标签的深链（nav / service） */
const PLUGIN_SETTINGS_SECTIONS = Object.freeze({
  ocr: Object.freeze({ nav: 'ai', service: 'ocr' })
})

/** ui.openFile 的可选定位符：只放行编辑器/预览已会消费的 docx/pdf 引文、pdf 页码与第几处匹配（occurrence），其余字段丢弃 */
function sanitizePluginLocator(raw) {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return null
  const type = raw.type === 'pdf' || raw.type === 'docx' ? raw.type : ''
  if (!type) return null
  const quote = typeof raw.quote === 'string' ? raw.quote.replace(/\s+/g, ' ').trim().slice(0, 500) : ''
  const page = type === 'pdf' && Number.isInteger(raw.page) && raw.page >= 1 ? raw.page : null
  if (!quote && !page) return null
  const occurrence = quote && Number.isInteger(raw.occurrence) && raw.occurrence >= 1 && raw.occurrence <= 10000 ? raw.occurrence : null
  const out = { type }
  if (quote) out.quote = quote
  if (page) out.page = page
  if (occurrence) out.occurrence = occurrence
  return out
}

/** files.download：只允许导出办公文件，MIME 由宿主按扩展名决定，不信插件自报 */
const DOWNLOAD_TYPES = {
  xlsx: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
  docx: 'application/vnd.openxmlformats-officedocument.wordprocessingml.document',
  csv: 'text/csv'
}
const DOWNLOAD_LIMIT = 20 * 1024 * 1024

function pluginDownloadTarget(raw) {
  const name = String(raw == null ? '' : raw).replace(/[\\/:*?"<>|\u0000-\u001f\u007f\u202a-\u202e\u2066-\u2069]/g, '_').replace(/^[. ]+|[. ]+$/g, '').trim().slice(0, 120)
  const type = DOWNLOAD_TYPES[extOf(name)]
  return type && name.length > extOf(name).length + 1 ? { name, type } : null
}

// 授权指纹：判断「插件元数据变了、旧实例必须作废」时只比与权限和能力有关的字段。
// /api/plugins/list 按当前界面语言返回工具说明、视图/主题/模板/样式/依据来源的名称与说明；
// 切换语言后这些文案变了，若一并比较，下一次桥调用就会把面板当成「授权已变」重建 iframe，
// 插件回到入口地址、丢掉当前页签与路由（0.86.0 律所管理 B5）。标识、版本、入口、权限、
// 开发者安装标记、工具名与工具权限、各贡献项的 id/文件/入口等仍逐项比较。
const LOCALIZED_CONTRIBUTION_TEXT = {
  views: ['name'],
  themes: ['name', 'description'],
  templates: ['name', 'description'],
  styleProfiles: ['name'],
  evidenceSources: ['name', 'description']
}
function omitKeys(item, keys) {
  if (!item || typeof item !== 'object') return item
  const copy = { ...item }
  for (const key of keys) delete copy[key]
  return copy
}
function authorizationFingerprint(record) {
  if (!record) return 'null'
  const tools = Array.isArray(record.tools) ? record.tools.map(tool => omitKeys(tool, ['description'])) : record.tools
  let contributes = record.contributes
  if (contributes && typeof contributes === 'object') {
    contributes = { ...contributes }
    for (const [list, keys] of Object.entries(LOCALIZED_CONTRIBUTION_TEXT)) {
      if (Array.isArray(contributes[list])) contributes[list] = contributes[list].map(item => omitKeys(item, keys))
    }
  }
  // 待批准的工具变更与批准凭据只是「用户还没点批准」的状态，不是面板实例的授权：
  // 工具定义本身（access/confirm/mcp/handler/inputSchema）已在 tools 里逐项比较，升级时实例照样作废；
  // 批准动作不该再把面板重建一次。闸在后端（未批准的工具调用一律被拒）。
  return JSON.stringify({ ...omitKeys(record, ['pendingToolChanges', 'toolApprovalToken']), tools, contributes })
}

export default {
  name: 'PluginPane',
  // chat.send awaits the workbench receipt before acknowledging the visible user message.
  emits: ['files-changed'],
  props: {
    surface: { type: String, default: 'workspace' },
    activeFileIds: { type: Array, default: () => [] },
    businessActions: { type: Object, default: () => ({}) },
    url: {
      type: String,
      default: ''
    },
    /** 插件 id（不是左栏的 plugin-<id> 面板 key）：进握手上下文，也是 KV 的分区键 */
    pluginId: {
      type: String,
      default: ''
    },
    /** manifest.permissions，桥按它逐调用裁剪能力 */
    permissions: {
      type: Array,
      default: () => []
    },
    /** 当前项目 id：files.* 的作用域，同时进握手上下文 */
    projectId: {
      type: [String, Number],
      default: ''
    },
    // The workbench's open, named project, also for a global view (whose projectId stays null). Only the project-file
    // methods (files.*, ui.openFile, chat.addFile, files.prepareDrag) and tools.invoke use it, with the same per-call
    // membership checks; lawfirm/im/services/ai keep the view's own scope.
    openProjectId: {
      type: [String, Number],
      default: null
    },
    /**
     * 宿主注入的「当前聚焦的 Word 编辑器」适配器：() => { executor(action, params), fileId } | null。
     * evidence.link / evidence.locate 要打书签、跳书签，PluginPane 自己拿不到编辑器，
     * 与 VariablePanel 从 project-overview 拿 getEditor 适配器是同一做法。不给就是没有活动文档。
     */
    getActiveEditor: {
      type: Function,
      default: null
    },
    /** Add a verified project file to the visible AI composer without sending. */
    addFileToAi: {
      type: Function,
      default: null
    },
    /** 是否本机 dev 免签直装（后端按 .awd-dev 标记判定）：实验 API（x- 前缀方法）只对它开放 */
    devInstalled: {
      type: Boolean,
      default: false
    }
  },
  data() {
    return {
      // 会话代次：调用点没给 :key，同一个面板槽位换插件时组件被复用、iframe 只换 src，
      // 于是 A 发起的桥调用可能在 B 已经载入之后才 resolve。响应按 seq 匹配，而新插件的
      // 序号也从 1 起，投错窗口就是把 A 的数据（可能含 B 无权读的文件内容）兑现给 B。
      // 换插件时自增，回响应前比对，代次对不上就丢弃。
      sessionGeneration: 0,
      authorizationReady: false,
      installedPluginVersion: '',
      lawfirmWorkflowRequested: false,
      authorizationInvalid: false,
      // 插件已发出第一个桥调用（或骨架屏到时）；之前显示骨架屏
      pluginAlive: false
    }
  },
  watch: {
    permissions: { deep: true, handler() { this.disposeBusinessServices(); this.sessionGeneration++; this.resetEventChannel(); this.initializeAuthorization() } },
    url() {
      this.disposeBusinessServices()
      this.sessionGeneration++
      this.clearPreparedDrag()
      this.resetEventChannel()
      this.initializeAuthorization()
    },
    pluginId() {
      this.disposeBusinessServices()
      this.sessionGeneration++
      this.clearPreparedDrag()
      this.resetEventChannel()
      this.initializeAuthorization()
    },
    // 当前架构下切项目走 uni.reLaunch 整页重建，本 watch 极少触发；
    // 语义为未来面板持久化预留（规范 v2.7 事件表），触发了就如实推送
    projectId(val) {
      this.disposeBusinessServices()
      this.sessionGeneration++
      this.clearPreparedDrag()
      this.forwardEvent('project.switched', { projectId: val == null ? '' : String(val) })
      this.initializeAuthorization()
    }
  },
  computed: {
    legacyProjectCommunication() {
      return this.pluginId === 'project-im' && this.authorizationReady && /^0\.[01]\./.test(this.installedPluginVersion)
    },
    legacyLawfirmWorkflow() {
      if (this.pluginId !== 'lawfirm-management' || !this.authorizationReady || !this.lawfirmWorkflowRequested) return false
      const [major, minor, patch] = this.installedPluginVersion.split('.').map(Number)
      return major === 0 && (minor === 0 || (minor === 1 && patch < 2))
    },
    // 只有走 /api/plugin-web/ 的 Web 插件才握手；两种形态都带 sandbox，取值不同（见文件头）。
    isWebPlugin() {
      return String(this.url || '').indexOf('/api/plugin-web/') >= 0
    },
    sandboxAttr() {
      return this.isWebPlugin
        ? 'allow-scripts allow-forms'
        : 'allow-scripts allow-forms allow-same-origin allow-popups allow-modals allow-downloads'
    }
  },
  beforeCreate() { loadSiteLinks() }, // the panel context names the site in use
  created() {
    // 事件通道状态（v2.7）：刻意不进 data——不驱动渲染，Set/定时器也不适合响应式代理
    this._subscribedEvents = new Set()
    this._eventTimers = {}
    this._pendingSidebarCommand = null
    // 用户点进（或 Tab 进）这个插件 iframe 的时刻，见 userJustActedHere；0 表示没有可用的激活
    this._frameInputAt = 0
    this._frameFocusedAt = 0
    this._frameUsedAt = 0
    this._hostInputAt = 0
  },
  mounted() {
    this.initializeAuthorization()
    window.addEventListener('message', this.onMessage)
    window.addEventListener('blur', this.onHostBlur)
    for (const type of ['pointerdown', 'keydown']) window.addEventListener(type, this.onHostInput, true)
    this._onThemeChanged = () => this.pushTheme()
    uni.$on(APP_THEME_EVENT, this._onThemeChanged)
    uni.$on(APP_LANGUAGE_EVENT, this._onThemeChanged)
    // 事件源（v2.7）：FileTree.loadFiles 成功后与编辑器选区变化时各发一个应用级事件，
    // 这里按插件的订阅集合转发进 iframe（未订阅不推，见 forwardEvent）
    if (this.hasPermission('speech') && host.model?.onProgress) this._unsubscribeSpeech = host.model.onProgress(event => { if (['kokoro-models', 'asr-models'].includes(event?.id)) this.forwardEvent('speech.progress', event) })
    this._collectionEvents = [['awd:clipboard-saved', 'clipboard.changed'], ['awd:favorites-changed', 'favorites.changed'], ['awd:meeting-recording-stopped', 'speech.stopped']].map(([source, event]) => {
      const callback = () => this.forwardEvent(event, {})
      uni.$on(source, callback)
      return () => uni.$off(source, callback)
    })
    this._unsubscribeTasks = subscribeTaskChanges(event => { if (['created', 'updated', 'deleted', 'external'].includes(event.kind)) this.forwardEvent('calendar.changed', {}) })
    this._onFilesChanged = () => this.forwardEvent('files.changed', {})
    this._onDiagramChanged = event => {
      if (event && String(event.projectId) === String(this.projectId) && !event.failed) this.forwardEvent('files.changed', {})
    }
    this._onSelectionChanged = () => this.forwardEvent('selection.changed', {})
    // v2.9：设置变更只推给设置所属的插件——别的插件订阅了也收不到别人的
    this._onPluginSettingsChanged = (e) => {
      if (e && e.pluginId === this.pluginId) this.forwardEvent('settings.changed', {})
    }
    this._onPluginBillingChanged = (e) => {
      if (!e || !e.pluginId || e.pluginId === this.pluginId) {
        this.forwardEvent('billing.changed', { expiresAt: (e && e.expiresAt) || null })
      }
    }
    this._onSidebarCommand = (e) => {
      if (!e || (e.pluginId && e.pluginId !== this.pluginId)) return
      if (this._subscribedEvents && this._subscribedEvents.has('sidebar.command')) {
        this.forwardEvent('sidebar.command', e)
      } else {
        this._pendingSidebarCommand = e
      }
    }
    uni.$on('awd:files-changed', this._onFilesChanged)
    uni.$on('awd:litviz-restyled', this._onDiagramChanged)
    uni.$on('awd:selection-changed', this._onSelectionChanged)
    uni.$on('awd:plugin-settings-changed', this._onPluginSettingsChanged)
    uni.$on('awd:plugin-billing-changed', this._onPluginBillingChanged)
    uni.$on('awd:entitlements-changed', this._onPluginBillingChanged)
    this._onLawfirmTab = (payload) => {
      if (this.pluginId && this.pluginId !== 'lawfirm-management') return
      const tab = typeof payload === 'string' ? payload : (payload && payload.tab) || ''
      if (!tab) return
      this.lawfirmWorkflowRequested = tab === 'conflicts'
      const navigation = { tab }
      if (payload && typeof payload.recordId === 'string') navigation.recordId = payload.recordId
      if (this._subscribedEvents && this._subscribedEvents.has('lawfirm.navigate')) {
        this.forwardEvent('lawfirm.navigate', navigation)
      } else {
        this._pendingLawfirmTab = navigation
      }
    }
    uni.$on('awd:lawfirm-tab', this._onLawfirmTab)
    uni.$on('awd:plugin-sidebar-command', this._onSidebarCommand)
    this._onAccountChanged = () => {
      this.disposeBusinessServices()
      this.sessionGeneration++
      this.clearPreparedDrag()
      // 遵循事件通道空载荷约定：绝不经 postMessage('*', ...) 向沙盒 iframe 外泄账号/用户标识；
      // 宿主侧 storageKey() 已按 currentAccountScope() 分桶隔离，且 sessionGeneration++ 会重挂 iframe。
      this.forwardEvent('account.changed', {})
      this.initializeAuthorization()
    }
    uni.$on(ACCOUNT_CHANGED_EVENT, this._onAccountChanged)
    // 团队 / 律所切换（utils/orgContext.js 的 ORG_CHANGED_EVENT；此处写字面量，
    // 测试夹具会剥掉 import）：只让插件重拉通讯录，不清会话——项目沟通会话按会话成员身份保留。
    this._onOrgChanged = (e) => {
      // 未订阅的插件下次初始化会自己拉新数据，不占用 _pendingSidebarCommand（那是留给用户点击的）
      if (!this._subscribedEvents || !this._subscribedEvents.has('sidebar.command')) return
      this.forwardEvent('sidebar.command', { pluginId: this.pluginId, command: 'refresh-directory', reason: (e && e.reason) || 'org-changed' })
    }
    uni.$on('awd:org-changed', this._onOrgChanged)
  },
  beforeUnmount() {
    clearTimeout(this._skeletonTimer)
    this._authorizationDestroyed = true
    this.authorizationReady = false
    this._collectionEvents?.forEach(off => off())
    this._unsubscribeTasks?.()
    this._unsubscribeSpeech?.()
    this.disposeBusinessServices()
    this.sessionGeneration++
    this.clearPreparedDrag()
    window.removeEventListener('message', this.onMessage)
    window.removeEventListener('blur', this.onHostBlur)
    for (const type of ['pointerdown', 'keydown']) window.removeEventListener(type, this.onHostInput, true)
    if (this._onThemeChanged) { uni.$off(APP_THEME_EVENT, this._onThemeChanged); uni.$off(APP_LANGUAGE_EVENT, this._onThemeChanged); this._onThemeChanged = null }
    if (this._onFilesChanged) { uni.$off('awd:files-changed', this._onFilesChanged); this._onFilesChanged = null }
    if (this._onDiagramChanged) { uni.$off('awd:litviz-restyled', this._onDiagramChanged); this._onDiagramChanged = null }
    if (this._onSelectionChanged) { uni.$off('awd:selection-changed', this._onSelectionChanged); this._onSelectionChanged = null }
    if (this._onPluginSettingsChanged) { uni.$off('awd:plugin-settings-changed', this._onPluginSettingsChanged); this._onPluginSettingsChanged = null }
    if (this._onPluginBillingChanged) { uni.$off('awd:plugin-billing-changed', this._onPluginBillingChanged); uni.$off('awd:entitlements-changed', this._onPluginBillingChanged); this._onPluginBillingChanged = null }
    if (this._onLawfirmTab) { uni.$off('awd:lawfirm-tab', this._onLawfirmTab); this._onLawfirmTab = null }
    if (this._onSidebarCommand) { uni.$off('awd:plugin-sidebar-command', this._onSidebarCommand); this._onSidebarCommand = null }
    if (this._onAccountChanged) { uni.$off(ACCOUNT_CHANGED_EVENT, this._onAccountChanged); this._onAccountChanged = null }
    if (this._onOrgChanged) { uni.$off('awd:org-changed', this._onOrgChanged); this._onOrgChanged = null }
    this.resetEventChannel()
  },
  methods: {
    // The project the file methods and tools.invoke work on: the view's own, else the workbench's open project.
    fileProjectId() {
      return this.projectId || this.openProjectId || ''
    },
    openPluginUpdate() { uni.$emit('awd:plugin-open-settings', { pluginId: this.pluginId }) },
    // Capture authority before rendering code. Never adopt new privileges into a running iframe.
    // 每次新会话（挂载 / 换 url / 换插件 / 权限或项目变化，iframe 按代次重建）都从骨架屏开始
    armSkeleton() {
      this.pluginAlive = false
      clearTimeout(this._skeletonTimer)
      const generation = this.sessionGeneration
      this._skeletonTimer = setTimeout(() => { if (generation === this.sessionGeneration) this.pluginAlive = true }, SKELETON_MAX_MS)
    },
    async initializeAuthorization() {
      this.armSkeleton()
      this.authorizationReady = false
      this.authorizationInvalid = false
      this._pendingSidebarCommand = null
      this._pendingLawfirmTab = null
      this._authorizationSnapshot = null
      this._authorizationBlocked = false
      if (!this.isWebPlugin || this._authorizationDestroyed) return
      const generation = this.sessionGeneration
      try {
        const record = await this.readAuthorization()
        if (generation !== this.sessionGeneration || this._authorizationDestroyed) return
        const permissions = [...(this.permissions || [])].sort()
        if (!record || JSON.stringify(record.permissions) !== JSON.stringify(permissions)
            || record.devInstalled !== !!this.devInstalled) {
          this.invalidateAuthorization(record)
          return
        }
        this._authorizationSnapshot = record
        this.installedPluginVersion = String(record.version || '')
        this.authorizationReady = true
      } catch (_) {
        if (generation === this.sessionGeneration && !this._authorizationDestroyed) this.invalidateAuthorization()
      }
    },
    async readAuthorization() {
      // No TTL: a CLI reinstall/disable need not send any UI event.
      const response = await getPlugins()
      const rows = Array.isArray(response) ? response : response?.data
      if (!Array.isArray(rows)) throw new Error('Plugin authorization unavailable')
      const record = rows.find(row => row.id === this.pluginId)
      if (!record || record.enabled !== true || record.revokedReason || record.incompatibleReason) return null
      return {
        id: record.id, version: record.version, frontendEntry: record.frontendEntry,
        permissions: [...(record.permissions || [])].sort(), devInstalled: !!record.devInstalled,
        contributes: record.contributes, tools: record.tools,
      }
    },
    invalidateAuthorization(record) {
      if (this._authorizationBlocked) return
      this._authorizationBlocked = true
      this.authorizationInvalid = true
      this.authorizationReady = false
      this._authorizationSnapshot = null
      this.sessionGeneration++
      this.disposeBusinessServices()
      this.clearPreparedDrag()
      this.resetEventChannel()
      // External installs do not emit the UI event. Refresh the rail's metadata once
      // per changed state so closing/reopening cannot keep reusing stale props.
      const key = JSON.stringify(record)
      if (record !== undefined && key !== this._authorizationNotified) {
        this._authorizationNotified = key
        uni.$emit('awd:market-changed')
        uni.$emit('awd:market-changed-from-sidebar')
      }
    },
    async verifyAuthorization(generation) {
      if (!this.authorizationReady || this._authorizationBlocked || this._authorizationDestroyed
          || generation !== this.sessionGeneration) return false
      try {
        const record = await this.readAuthorization()
        if (generation !== this.sessionGeneration || this._authorizationDestroyed) return false
        if (!record || authorizationFingerprint(record) !== authorizationFingerprint(this._authorizationSnapshot)) {
          this.invalidateAuthorization(record)
          return false
        }
        return true
      } catch (_) {
        if (generation === this.sessionGeneration && !this._authorizationDestroyed) this.invalidateAuthorization()
        return false
      }
    },
    effectivePermissions() {
      return this._authorizationSnapshot?.permissions || (this._authorizationBlocked ? [] : this.permissions)
    },
    disposeBusinessServices() {
      this._businessServices?.dispose()
      this._businessServices = null
      this._platformServices?.dispose()
      this._platformServices = null
      this._docsBridge = null
    },
    businessServices() {
      if (!this._businessServices) {
        const generation = this.sessionGeneration
        const actions = { activeFileId: () => this.activeEditor()?.fileId, ...this.businessActions, emit: (name, data) => uni.$emit(name, data), download: args => this.triggerDownload(args) }
        const voice = createPluginVoiceServices({ projectId: () => this.projectId, permissions: () => this.effectivePermissions(), isCurrent: () => generation === this.sessionGeneration, actions })
        const collections = createPluginCollectionServices({ projectId: () => this.projectId, permissions: () => this.effectivePermissions(), isCurrent: () => generation === this.sessionGeneration, actions, openFile: file => uni.$emit('awd:open-evidence-target', { fileId: file.id }) })
        const insight = createPluginInsightServices({ projectId: () => this.projectId, permissions: () => this.effectivePermissions(), isCurrent: () => generation === this.sessionGeneration, actions, listFiles: () => this.listProjectFiles() })
        this._businessServices = createPluginBusinessServices({
          delegates: { ...Object.fromEntries(['calendar', 'favorites', 'clipboard'].map(service => [service, (operation, params, signal) => collections.request(service, operation, params, signal)])), voice: (operation, params, signal) => voice.request(operation, params, signal), insight: (operation, params, signal) => insight.request(operation, params, signal),
            // 工作记录汇总：只读、只含本人、只给聚合数；须声明 worklog_read（安装时向用户展示）
            worklog: async (operation) => {
              if (operation !== 'summary') throw Object.assign(new Error('Unknown service operation'), { code: 'unknown_operation' })
              if (!this.hasPermission('worklog_read')) throw Object.assign(new Error('worklog_read is required'), { code: 'permission_denied' })
              if (!this.projectId) throw Object.assign(new Error('A project is required'), { code: 'no_project' })
              const res = await getProjectWorklogSummary(this.projectId)
              return res && res.data !== undefined ? res.data : res
            },
            // 标讯检索与详情：支持全局无项目态，经官网平台网关代采，凭据完全留在宿主侧
            bidLeads: async (operation, params, signal) => {
              if (!['status', 'search', 'detail'].includes(operation)) throw Object.assign(new Error('Unknown service operation'), { code: 'unknown_operation' })
              if (!this.hasPermission('network')) throw Object.assign(new Error('network is required'), { code: 'permission_denied' })
              const body = params && typeof params === 'object' && !Array.isArray(params) ? { ...params } : {}
              delete body.requestId
              let res
              try {
                res = await requestPluginBidLeads(this.pluginId, operation, body, { signal })
              } catch (err) {
                if (err && err.name === 'AbortError') throw err
                const errorCode = stopCode(err) || err?.data?.errorCode || err?.errorCode || (typeof err?.code === 'string' ? err.code : 'invoke_failed')
                const message = err?.data?.message || err?.message || 'Bid leads request failed'
                throw Object.assign(new Error(message), { code: errorCode })
              } finally {
                if (operation === 'search' && generation === this.sessionGeneration) this.yieldPluginFocus()
              }
              if (res && res.code !== undefined && res.code !== 0) {
                throw Object.assign(new Error(res.message || 'Bid leads request failed'), { code: res.errorCode || 'invoke_failed' })
              }
              return res && res.data !== undefined ? res.data : res
            } },
          api: { searchProjectContent, getProjectTags, getSensitiveOptions, previewSensitiveFile, desensitizeFile, restoreSensitiveFile, getSensitiveRecovery, getSensitiveMapping, saveSensitiveMapping,
            getLitigationVisualStatus, getLitigationDiagrams, getLitigationKickoffPrompt, restyleLitigationDiagram, packStatus, packInstall },
          projectId: () => this.projectId,
          permissions: () => this.effectivePermissions(),
          pluginId: () => this.pluginId,
          isCurrent: () => generation === this.sessionGeneration,
          listFiles: () => this.listProjectFiles(),
          // A click on a search result asks for the document: the panel lets go of the keyboard and the document takes it (dev-board#3089)
          openFile: file => {
            const frame = this.$refs.pluginFrame
            if (frame && document.activeElement === frame) frame.blur()
            uni.$emit('awd:open-evidence-target', { fileId: file.id, locator: null, linkKey: null, takeKeyboard: true })
          },
          actions,
        })
      }
      return this._businessServices
    },
    triggerDownload({ content, name, type }) {
      const url = URL.createObjectURL(new Blob([content], { type }))
      const link = document.createElement('a')
      try { link.href = url; link.download = name; document.body.appendChild(link); link.click() }
      finally { link.remove(); setTimeout(() => URL.revokeObjectURL(url), 60000) }
    },
    // files.download：桌面端等「另存为」有了结果再回复插件；存完由宿主说明存到了哪里，
    // 并给「打开 / 在访达中显示」。不传项目目录，由主进程默认落在系统下载/桌面目录，避免把导出件落进原始数据室触发版本 1 脏标（dev-board#2556）。
    saveDownload(args) {
      const fs = typeof host !== 'undefined' && host ? host.fs : null
      return runHostDownload({
        fs, name: args.name, click: () => this.triggerDownload(args),
        resolveFolder: null,
        onSettled: outcome => this.showDownloadOutcome(outcome, fs),
      })
    },
    showDownloadOutcome(outcome, fs) {
      if (!outcome) return
      if (outcome.state === 'interrupted') {
        uni.showToast({ title: this.$t('pluginPlatform.downloadFailed'), icon: 'none' })
        return
      }
      // 取消：用户自己关了对话框，什么都不说
      if (outcome.state !== 'completed' || !outcome.savePath) return
      // 路径按从左到右隔离显示（阿拉伯语界面里不被双向算法打乱）
      const title = this.$t('pluginPlatform.downloadSavedTo', { path: '\u2068' + outcome.savePath + '\u2069' })
      if (!fs || typeof fs.actOnSavedDownload !== 'function') {
        uni.showToast({ title, icon: 'none', duration: 4000 })
        return
      }
      // film round 2 #18：三个同级按钮（打开为主按钮），不再是「打开」像一行字的选项表；遮罩不模糊，
      // 插件 iframe 里同时弹出的提示（如引文位置没取齐）仍看得清
      uni.showModal({
        title: this.$t('common.saved'),
        content: '\u2068' + outcome.savePath + '\u2069',
        confirmText: this.$t('common.open'),
        secondaryText: this.$t(revealInFolderKey()),
        cancelText: this.$t('common.close'),
        clearBackdrop: true,
        success: async (res) => {
          const action = res && res.confirm ? 'open' : res && res.secondary ? 'reveal' : null
          if (!action) return
          let result = null
          try { result = await fs.actOnSavedDownload(action, outcome.savePath) } catch (e) { result = null }
          if (!result || !result.ok) uni.showToast({ title: this.$t('pluginPlatform.downloadActionFailed'), icon: 'none' })
        },
      })
    },
    platformServices() {
      if (!this._platformServices) {
        const generation = this.sessionGeneration
        this._platformServices = createPluginPlatformServices({
          pluginId: () => this.pluginId, projectId: () => this.projectId,
          permissions: () => this.effectivePermissions(), isCurrent: () => generation === this.sessionGeneration,
          openPluginSubscribe: requirePluginSubscription,
        })
      }
      return this._platformServices
    },
    // docs.* / extract.* / ai.status / ai.signIn（dev-board#2506）。pluginId 与项目只取宿主值，插件无从指定。
    // 依赖在调用时才取：桥源码级测试会剥掉 import 再求值组件体，此时返回 null 走老路（unknown_method）。
    docsBridge() {
      if (typeof createPluginDocsBridge !== 'function' || typeof pluginDocsApi === 'undefined') return null
      if (!this._docsBridge) {
        const generation = this.sessionGeneration
        const en = () => typeof getAppLanguage === 'function' && !String(getAppLanguage() || 'zh-CN').startsWith('zh')
        this._docsBridge = createPluginDocsBridge({
          pluginId: () => this.pluginId, projectId: () => this.fileProjectId(),
          hasPermission: name => this.hasPermission(name), api: pluginDocsApi,
          confirmSpend: run => this.confirmPluginSpend(run),
          signIn: () => requireAccount({ reason: 'ai' }),
          L: (zh, enText) => (en() ? enText : zh),
          isCurrent: () => generation === this.sessionGeneration,
        })
      }
      return this._docsBridge
    },
    // 宿主自己渲染的费用确认框：插件只能发起 extract.confirm，看不到也绕不过这一步
    async confirmPluginSpend(run) {
      const language = getAppLanguage()
      const cost = (run && run.cost) || {}
      const estimate = (run && run.estimate) || {}
      const cents = Number.isFinite(cost.estimateCents) ? cost.estimateCents : estimate.cents
      const currency = cost.currency || estimate.currency
      let amount = ''
      if (Number.isFinite(cents) && typeof currency === 'string' && currency) {
        try { amount = new Intl.NumberFormat(language, { style: 'currency', currency }).format(cents / 100) } catch (_) { amount = '' }
      }
      let plugin = this.pluginId
      try {
        const response = await getPlugins()
        const rows = Array.isArray(response) ? response : response?.data
        const row = Array.isArray(rows) ? rows.find(item => item.id === this.pluginId) : null
        if (row && typeof row.name === 'string' && row.name.trim()) plugin = row.name.trim()
      } catch (_) { /* 名称取不到就显示 id */ }
      const calls = Number.isFinite(estimate.calls) ? estimate.calls : 0
      const content = cost.channel === 'own'
        // 走用户自己的 AI 账户：费用由那一家收，不报金额（dev-board#2863）
        ? this.$t('pluginPlatform.extractSpendBodyOwn', { plugin, calls })
        : amount
        ? this.$t('pluginPlatform.extractSpendBody', { plugin, calls, amount })
        : this.$t('pluginPlatform.extractSpendBodyNoAmount', { plugin, calls })
      return new Promise(resolve => uni.showModal({
        title: this.$t('pluginPlatform.extractSpendTitle'), content,
        confirmText: this.$t('pluginPlatform.extractSpendOk'), cancelText: this.$t('common.cancel'),
        success: answer => resolve(!!(answer && answer.confirm)), fail: () => resolve(false)
      }))
    },
    clearPreparedDrag() {
      endPluginImDrag(this)
    },
    async onFrameLoad() {
      if (!this.isWebPlugin || !this.authorizationReady) return
      const frame = this.$refs.pluginFrame
      if (!frame || !frame.contentWindow) return
      await loadSiteLinks() // the context carries the contact and website of the site in use, and is sent once
      if (this.$refs.pluginFrame !== frame || !frame.contentWindow) return
      // 时序：load 之后才握手。插件侧 SDK 是同步 <script>，此刻监听已就位。
      frame.contentWindow.postMessage(
        { awd: PROTOCOL, type: 'init', context: this.buildContext() },
        '*'
      )
    },

    buildContext() {
      return {
        pluginId: this.pluginId || '',
        surface: this.surface,
        projectId: this.projectId == null ? '' : String(this.projectId),
        // Host features a plugin cannot detect from its bundled SDK: openProjectId (files and tools work on it, also in
        // a global view);
        // ui.openWorkspace accepts { projectId } (older hosts ignore the argument).
        openProjectId: this.fileProjectId() ? String(this.fileProjectId()) : '',
        capabilities: ['view.openProjectId', 'ui.openWorkspace.projectId', 'ui.setEntry', 'projects.create', 'bidLeads', 'lawfirm.workflowRecovery'],
        language: getAppLanguage(),
        // The product this app is: name and shortName in the panel's language, the mark as a data: URL, and texts,
        // the values of the [[...]] tokens (brand/README.md) a panel may use in its own texts.
        brand: panelBrand(getAppLanguage(), siteLinks().current),
        // 外壳自 dev-board#223 起有深浅两态，握手把当前生效的那个告诉插件
        theme: getResolvedTheme(),
        // v2.6：语义色令牌整表随握手注入（SDK 收到即写成 iframe 里的 CSS 变量，
        // 照 VS Code 给 webview 注入 --vscode-* 的机制）。切换时走 pushTheme 推送。
        themeTokens: collectThemeTokens()
      }
    },

    /** 主题切换推送（v2.6）：插件面板开着时切深浅色，iframe 里的令牌跟着换 */
    pushTheme() {
      if (!this.isWebPlugin) return
      const frame = this.$refs.pluginFrame
      if (!frame || !frame.contentWindow) return
      frame.contentWindow.postMessage(
        { awd: PROTOCOL, type: 'theme', theme: getResolvedTheme(), tokens: collectThemeTokens(), language: getAppLanguage() },
        '*'
      )
    },

    async onMessage(event) {
      if (!this.isWebPlugin) return
      const frame = this.$refs.pluginFrame
      // 唯一的来源校验：只认本 iframe 的窗口。插件侧发的 targetOrigin 是 '*'
      // （opaque origin 拿不到宿主 origin），所以不能靠 event.origin 判断。
      if (!frame || !frame.contentWindow || event.source !== frame.contentWindow) return
      const msg = event.data
      if (!msg || msg.awd !== PROTOCOL || msg.type !== 'call') return
      // 插件的脚本已经在跑：撤掉骨架屏（在授权往返之前，免得多盖一轮）
      if (!this.pluginAlive) this.pluginAlive = true

      // 发起调用时的代次，await 之后据此判断这条响应还属不属于当前插件
      const generation = this.sessionGeneration
      if (!await this.verifyAuthorization(generation)) return
      let out
      try {
        out = await this.handleCall(String(msg.method || ''), msg.params || {})
      } catch (e) {
        out = { ok: false, error: { code: stopCode(e) || 'internal_error', message: (e && e.message) || (typeof getAppLanguage === 'function' && !String(getAppLanguage() || 'zh-CN').startsWith('zh') ? 'Invocation failed' : '调用失败') } }
      }
      if (!await this.verifyAuthorization(generation)) return
      this.reply(msg.seq, out, generation)
    },

    reply(seq, out, generation) {
      // 代次已过期：调用发出后面板换了插件，这条响应属于上一个插件，丢弃
      if (generation !== undefined && generation !== this.sessionGeneration) return
      const frame = this.$refs.pluginFrame
      if (!frame || !frame.contentWindow) return
      const msg = { awd: PROTOCOL, type: 'result', seq, ok: !!out.ok }
      if (out.ok) msg.result = out.result
      else msg.error = out.error
      frame.contentWindow.postMessage(msg, '*')
    },

    hasPermission(name) {
      return Array.isArray(this.effectivePermissions()) && this.effectivePermissions().indexOf(name) >= 0
    },

    /** 焦点从宿主移进了这个插件的 iframe（用户在插件里点击或 Tab 进去）：记下时刻，作为一次只属于这个插件的用户激活。 */
    onHostBlur() {
      if (typeof document !== 'undefined' && this.$refs.pluginFrame && document.activeElement === this.$refs.pluginFrame) this._frameInputAt = this._frameFocusedAt = Date.now()
    },

    /** 宿主自己收到的点击和按键（iframe 里的到不了这里）：这样的激活不算插件的。 */
    onHostInput() {
      this._hostInputAt = Date.now()
    },

    /** 付费检索要几秒，用户接着就会点结果里的按钮：焦点刚进来不久时先让出，下一次点击立即算数。 */
    yieldPluginFocus() {
      const frame = this.$refs.pluginFrame
      if (typeof document === 'undefined' || !frame || document.activeElement !== frame) return
      if (Date.now() - this._frameFocusedAt < ACTIVATION_SPENT_MS && typeof frame.blur === 'function') frame.blur()
    },

    /**
     * 用户刚在这个插件里点过（PR #2416 第二轮复核 #5）：焦点在这个插件的 iframe 里、宿主窗口有未过期的用户激活
     * （iframe 里的输入会传到宿主窗口；在宿主别处点击或打字焦点会离开 iframe），且焦点是约 1 秒内才移进来的，
     * 插件面板看得见。用一次就作废。焦点早已在 iframe 里时宿主看不到之后的点击：焦点停留、上次使用和宿主自己
     * 收到的输入都已超过激活的寿命，而激活仍有效，它就只能来自这个 iframe 里的新点击（dev-board#2934）；
     * 其余情况让出焦点，用户再点一次就是新的激活。
     */
    userJustActedHere() {
      const frame = this.$refs.pluginFrame
      if (typeof document === 'undefined' || !frame || document.activeElement !== frame) return false
      const ua = typeof navigator !== 'undefined' ? navigator.userActivation : null
      if (!ua || !ua.isActive || document.visibilityState === 'hidden') return false
      const el = this.$el
      if (!(el && typeof el.getClientRects === 'function' && el.getClientRects().length > 0)) return false
      const now = Date.now()
      const justEntered = this._frameInputAt && now - this._frameInputAt <= 1000
      const clickedInside = this._frameFocusedAt && [this._frameFocusedAt, this._frameUsedAt, this._hostInputAt].every(at => now - at > ACTIVATION_SPENT_MS)
      if (!justEntered && !clickedInside) {
        if (typeof frame.blur === 'function') frame.blur()
        return false
      }
      this._frameInputAt = 0
      this._frameUsedAt = now
      return true
    },

    denied(permission) {
      const en = typeof getAppLanguage === 'function' && !String(getAppLanguage() || 'zh-CN').startsWith('zh')
      return {
        ok: false,
        error: { code: 'permission_denied', message: (en ? 'Permission not declared in manifest.permissions: ' : 'manifest.permissions 未声明 ') + permission }
      }
    },

    async handleCall(method, params) {
      const en = typeof getAppLanguage === 'function' && !String(getAppLanguage() || 'zh-CN').startsWith('zh')
      const L = (zh, enText) => (en ? enText : zh)
      const generation = this.sessionGeneration
      if (/^(settings|connections|mcp|billing)\./.test(method)) {
        const platform = await this.platformServices().request(method, params)
        if (platform) return platform
      }
      if (generation !== this.sessionGeneration) return this.staleContext()
      // 实验 API 闸（v2.7）：x- 前缀方法只对 dev 免签直装插件开放。
      // dev 插件的 x- 方法继续落进 switch（当前没有任何实验方法，得到 unknown_method）。
      if (method.indexOf('x-') === 0 && !this.devInstalled) {
        return {
          ok: false,
          error: { code: 'experimental_not_allowed', message: L('实验方法仅对本机开发安装的插件开放：', 'Experimental methods are only available to locally dev-installed plugins: ') + method }
        }
      }
      if (/^(docs|extract|tabular)\./.test(method) || method === 'ai.status' || method === 'ai.signIn') {
        const bridge = this.docsBridge()
        const handled = bridge && await bridge.request(method, params)
        if (handled) {
          if (method === 'tabular.ddReport' && handled.ok) {
            try { uni.$emit('awd:files-refresh') } catch (_) {}
          }
          return handled
        }
      }
      switch (method) {
        case 'ui.openWorkspace': {
          // The caller cannot select another plugin or supply an arbitrary URL.
          // { projectId }: open that project (the workbench checks membership) and this plugin's workspace there.
          const projectId = params.projectId == null || params.projectId === '' ? '' : String(params.projectId)
          if (projectId) {
            if (!/^\d{1,18}$/.test(projectId)) return { ok: false, error: { code: 'invalid_params', message: L('projectId 无效', 'Invalid projectId') } }
            const state = await this.businessActions.openPluginWorkspaceInProject?.(this.pluginId, projectId)
            if (state === 'opened') return { ok: true, result: {} }
            if (state === 'forbidden') return { ok: false, error: { code: 'permission_denied', message: L('无权访问该项目', 'No access to this project') } }
            return { ok: false, error: { code: 'unavailable', message: L('此插件没有可用的工作区视图', 'This plugin has no available workspace view') } }
          }
          const opened = this.businessActions.openPluginWorkspace?.(this.pluginId)
          return opened === true
            ? { ok: true, result: {} }
            : { ok: false, error: { code: 'unavailable', message: L('此插件没有可用的工作区视图', 'This plugin has no available workspace view') } }
        }
        case 'services.cancel':
          return { ok: true, result: this.businessServices().cancel(params.requestId) }
        case 'services.request': {
          try {
            const data = { ...(params.params || {}), requestId: params.requestId || params.params?.requestId }
            return { ok: true, result: clonePluginData(await this.businessServices().request(params.service, params.operation, data)) }
          } catch (e) {
            return { ok: false, error: { code: stopCode(e) || e.code || (e.name === 'AbortError' ? 'cancelled' : 'invoke_failed'), message: e.message } }
          }
        }
        case 'bidLeads.status':
        case 'bidLeads.search':
        case 'bidLeads.detail': {
          try {
            const op = method.slice('bidLeads.'.length)
            return { ok: true, result: clonePluginData(await this.businessServices().request('bidLeads', op, params || {})) }
          } catch (e) {
            return { ok: false, error: { code: stopCode(e) || e.code || (e.name === 'AbortError' ? 'cancelled' : 'invoke_failed'), message: e.message } }
          }
        }
        case 'projects.create': {
          if (!this.hasPermission('project_create')) return this.denied('project_create')
          if (!this.userJustActedHere()) {
            return { ok: false, error: { code: 'permission_denied', message: L('只能在用户刚点击插件里的按钮时新建项目，请再点一次', 'Projects can only be created right after the user clicks in the plugin; click again') } }
          }
          const name = typeof params.name === 'string' ? params.name.trim() : ''
          if (!name || name.length > 120) {
            return { ok: false, error: { code: 'invalid_params', message: L('项目名称不能为空且不超过 120 字', 'Project name is required and must be at most 120 characters') } }
          }
          const clientRequestId = params.clientRequestId == null ? '' : String(params.clientRequestId).trim()
          if (clientRequestId.length > 128) {
            return { ok: false, error: { code: 'invalid_params', message: L('clientRequestId 超过 128 字符上限', 'clientRequestId exceeds 128 characters') } }
          }
          const projectType = typeof params.projectType === 'string' && params.projectType.trim() ? params.projectType.trim() : 'BLANK'
          const payload = { name, projectType }
          if (clientRequestId) payload.clientRequestId = clientRequestId
          if (typeof params.listedCompanyName === 'string' && params.listedCompanyName.trim()) payload.listedCompanyName = params.listedCompanyName.trim()
          if (typeof params.targetCompanyName === 'string' && params.targetCompanyName.trim()) payload.targetCompanyName = params.targetCompanyName.trim()
          const generation = this.sessionGeneration
          try {
            const res = await createPluginProject(this.pluginId, payload)
            if (generation !== this.sessionGeneration) return this.staleContext()
            if (!res || res.code !== 0 || !res.data?.projectId) {
              return { ok: false, error: { code: res?.errorCode || 'invoke_failed', message: res?.message || L('创建项目失败', 'Failed to create project') } }
            }
            if (res.data.created) {
              try { uni.$emit('awd:projects-changed') } catch (_) {}
            }
            return { ok: true, result: { projectId: String(res.data.projectId), name: String(res.data.name || name), created: !!res.data.created } }
          } catch (e) {
            return { ok: false, error: { code: stopCode(e) || e?.data?.errorCode || 'invoke_failed', message: e?.message || L('创建项目失败', 'Failed to create project') } }
          }
        }
        case 'im.downloadAttachment': {
          if (!this.hasPermission('im')) return this.denied('im')
          const conversationId = typeof params.conversationId === 'string' ? params.conversationId.trim() : ''
          const attachmentId = typeof params.attachmentId === 'string' ? params.attachmentId.trim() : ''
          if (!conversationId || !attachmentId || conversationId.length > 128 || attachmentId.length > 128) {
            return { ok: false, error: { code: 'invalid_params', message: L('缺少有效的会话或附件标识', 'Missing valid conversation or attachment ID') } }
          }
          const generation = this.sessionGeneration
          const projectId = this.projectId
          const current = () => generation === this.sessionGeneration && String(projectId) === String(this.projectId)
          try {
            const res = await requestPluginIm(this.pluginId, projectId, 'download', { conversationId, attachmentId })
            if (!current()) return this.staleContext()
            if (!res || res.code !== 0) return { ok: false, error: { code: 'invoke_failed', message: res?.message || L('文件下载失败', 'File download failed') } }
            const data = res.data
            const maxBytes = 8 * 1024 * 1024
            if (!data || String(data.id) !== attachmentId || typeof data.base64 !== 'string'
                || data.base64.length > Math.ceil(maxBytes / 3) * 4
                || data.base64.length % 4 !== 0 || !/^[A-Za-z0-9+/]*={0,2}$/.test(data.base64)) {
              throw new Error(L('附件数据无效或超过 8 MB，未开始下载。', 'Attachment data is invalid or exceeds 8 MB; download was not started.'))
            }
            const raw = window.atob(data.base64)
            if (raw.length > maxBytes) throw new Error(L('附件超过 8 MB，未开始下载。', 'Attachment exceeds 8 MB; download was not started.'))
            const bytes = new Uint8Array(raw.length)
            for (let index = 0; index < raw.length; index++) bytes[index] = raw.charCodeAt(index)
            let name = String(data.name || 'attachment.bin').replace(/[\\/:*?"<>|\u0000-\u001f\u007f\u202a-\u202e\u2066-\u2069]/g, '_').replace(/^[. ]+|[. ]+$/g, '').trim().slice(0, 200)
            if (!name || name === '.') name = 'attachment.bin'
            if (/^(con|prn|aux|nul|com[1-9]|lpt[1-9])(?:\.|$)/i.test(name)) name = '_' + name
            if (!current()) return this.staleContext()
            // Same Blob download path as editor Save Copy As; Electron owns the save dialog.
            const url = window.URL.createObjectURL(new window.Blob([bytes], { type: 'application/octet-stream' }))
            const link = window.document.createElement('a')
            try {
              link.href = url
              link.download = name
              window.document.body.appendChild(link)
              link.click()
            } finally {
              link.remove()
              setTimeout(() => window.URL.revokeObjectURL(url), 60000)
            }
            return { ok: true, result: { started: true, name } }
          } catch (e) {
            return { ok: false, error: { code: stopCode(e) || 'invoke_failed', message: e?.message || L('文件下载失败，请重试', 'File download failed. Please try again.') } }
          }
        }

        case 'notifications.publish':
        case 'notifications.resolve': {
          if (!this.hasPermission('notifications')) return this.denied('notifications')
          const generation = this.sessionGeneration
          try {
            const res = await requestPluginNotifications(this.pluginId, method.split('.')[1], params)
            if (generation !== this.sessionGeneration) return this.staleContext()
            if (!res || res.code !== 0) return { ok: false, error: { code: 'invoke_failed', message: res?.message || L('消息通知请求失败', 'Notification request failed') } }
            uni.$emit('awd:message-center-changed')
            return { ok: true, result: res.data }
          } catch (e) {
            return { ok: false, error: { code: stopCode(e) || 'invoke_failed', message: e?.message || L('消息中心暂不可用', 'Message Center is temporarily unavailable') } }
          }
        }

        case 'im.request': {
          if (!this.hasPermission('im')) return this.denied('im')
          const action = typeof params.action === 'string' ? params.action.trim() : ''
          if (!action || !this.projectId || (params.params != null
              && (typeof params.params !== 'object' || Array.isArray(params.params)))) {
            return { ok: false, error: { code: 'invalid_params', message: L('缺少项目、action 或有效 params', 'Missing project, action, or valid params') } }
          }
          const generation = this.sessionGeneration
          try {
            const requestParams = { ...(params.params || {}) }
            if (action === 'agentReply') requestParams.preferredFileIds = this.activeFileIds || []
            const res = await requestPluginIm(this.pluginId, this.projectId, action, requestParams)
            if (generation !== this.sessionGeneration) return this.staleContext()
            if (!res || res.code !== 0) return { ok: false, error: { code: 'invoke_failed', message: res?.message || L('沟通服务请求失败', 'Communication service request failed') } }
            if (['import', 'export', 'sendFile', 'binding'].includes(action)) this.$emit('files-changed')
            return { ok: true, result: res.data }
          } catch (e) {
            return { ok: false, error: { code: stopCode(e) || 'invoke_failed', message: e?.message || L('沟通服务暂不可用，请重试', 'Communication service is temporarily unavailable. Please try again.') } }
          }
        }

        case 'lawfirm.request': {
          if (!this.hasPermission('lawfirm')) return this.denied('lawfirm')
          const action = typeof params.action === 'string' ? params.action.trim() : ''
          if (!action || (params.params != null
              && (typeof params.params !== 'object' || Array.isArray(params.params)))) {
            return { ok: false, error: { code: 'invalid_params', message: L('缺少 action 或有效 params', 'Missing action or valid params') } }
          }
          const generation = this.sessionGeneration
          try {
            const res = await requestPluginLawFirm(this.pluginId, this.projectId, action, params.params || {})
            if (generation !== this.sessionGeneration) return this.staleContext()
            if (!res || res.code !== 0) {
              return { ok: false, error: { code: 'invoke_failed', message: res?.message || L('律所管理服务请求失败', 'Law firm management service request failed') } }
            }
            // 插件每次写入、加载样板或「刷新数据」后都会重读 overview：通知左栏摘要卡同步数字
            if (action === 'overview' || action === 'seedDemo' || action === 'seedDemoData') uni.$emit('awd:lawfirm-data-changed')
            return { ok: true, result: res.data }
          } catch (e) {
            return { ok: false, error: { code: stopCode(e) || 'invoke_failed', message: e?.message || L('律所管理服务请求失败', 'Law firm management service request failed') } }
          }
        }

        case 'chat.addFile':
        case 'files.prepareDrag': {
          if (!this.hasPermission('file_read')) return this.denied('file_read')
          const path = typeof params.path === 'string' ? params.path : ''
          if (!path) return { ok: false, error: { code: 'invalid_params', message: L('缺少项目文件路径 path', 'Missing project file path') } }
          const generation = this.sessionGeneration
          const projectId = this.fileProjectId()
          const isCurrent = () => generation === this.sessionGeneration && String(projectId) === String(this.fileProjectId())
          try {
            const hit = (await this.pluginFiles()).find(f => f.path === path)
            if (!isCurrent()) return this.staleContext()
            if (!hit) return { ok: false, error: { code: 'not_found', message: L('文件不存在：', 'File not found: ') + path } }
            if (method === 'files.prepareDrag') {
              return { ok: true, result: preparePluginImDrag(this, hit, projectId, window, { frame: this.$refs.pluginFrame, rect: params.rect }) }
            }
            if (!this.addFileToAi) return { ok: false, error: { code: 'unavailable', message: L('当前工作台无法打开 AI 对话', 'AI chat is unavailable in the current workspace') } }
            await this.addFileToAi({ projectId, file: { id: hit.id, name: hit.name, fileType: hit.fileType, isDir: false }, isCurrent })
            return isCurrent() ? { ok: true, result: {} } : this.staleContext()
          } catch (e) {
            return { ok: false, error: { code: stopCode(e) || 'invoke_failed', message: e?.message || L('文件操作失败，请重试', 'File operation failed. Please try again.') } }
          }
        }

        case 'files.endDrag':
          if (!this.hasPermission('file_read')) return this.denied('file_read')
          this.clearPreparedDrag()
          return { ok: true, result: {} }

        case 'context.get':
          return { ok: true, result: this.buildContext() }

        case 'files.list':
          if (!this.hasPermission('file_read')) return this.denied('file_read')
          return { ok: true, result: { files: (await this.pluginFiles()).map(f => ({
            id: String(f.id), path: f.path, name: f.name, size: f.size,
            ...(f.updatedAt ? { updatedAt: f.updatedAt } : {})
          })) } }

        case 'files.read':
          if (!this.hasPermission('file_read')) return this.denied('file_read')
          return await this.readProjectFile(String(params.path || ''))

        case 'ui.setEntry': {
          // C1: a host entry (today only "reviews") that this plugin's declared view serves. Strict types, no
          // coercion; the host keeps the report per account on this device only and renders the entry itself.
          const entry = params && params.entry
          if (!this.businessActions.declaresEntryPoint?.(this.pluginId, entry)) {
            return { ok: false, error: { code: 'permission_denied', message: L('此插件没有声明这个入口', 'This plugin does not declare this entry') } }
          }
          const saved = await setHostEntry(this.pluginId, params)
          if (saved.error === 'unavailable') return { ok: false, error: { code: 'unavailable', message: L('未连接账户', 'No account is connected') } }
          if (saved.error) return { ok: false, error: { code: 'invalid_params', message: L('参数无效：entry、visible（布尔）、badge（0–99 的整数）', 'Invalid params: entry, visible (boolean), badge (integer 0-99)') } }
          return { ok: true, result: saved.value }
        }

        case 'ui.toast':
          uni.showToast({
            title: String(params.message == null ? '' : params.message),
            icon: 'none'
          })
          return { ok: true, result: {} }

        case 'storage.get': {
          const store = this.readStore()
          const key = String(params.key == null ? '' : params.key)
          return { ok: true, result: { key, value: store[key] === undefined ? null : store[key] } }
        }

        case 'storage.set': {
          const store = this.readStore()
          const next = Object.assign({}, store)
          next[String(params.key == null ? '' : params.key)] = params.value
          const serialized = JSON.stringify(next)
          if (serialized.length > STORAGE_LIMIT) {
            return { ok: false, error: { code: 'quota_exceeded', message: L('插件存储超过 64 KB 上限', 'Plugin storage exceeds the 64 KB limit') } }
          }
          if (!this.writeStore(serialized)) {
            return { ok: false, error: { code: 'quota_exceeded', message: L('写入插件存储失败，请清理缓存后重试', 'Failed to persist plugin storage; clear cache and retry') } }
          }
          return { ok: true, result: {} }
        }

        // ==== 规范 v2.5 新增的三个方法 ====

        case 'tools.invoke': {
          // 直调本插件自己的 JAR 工具：权限/配额/projectId 都在后端端点与 ToolRegistry 里闸，
          // 桥这里只负责转发；插件不可能借这条路调到别的插件或宿主内置工具（端点按 manifest 校验）
          const name = String(params.name == null ? '' : params.name).trim()
          if (!name) return { ok: false, error: { code: 'invalid_params', message: L('缺少工具名 name', 'Missing tool name') } }
          let res
          try {
            res = await invokePluginTool(this.pluginId, name, this.fileProjectId() || null, params.args || {})
          } catch (e) {
            return { ok: false, error: { code: stopCode(e) || 'invoke_failed', message: (e && e.message) || L('工具调用失败', 'Tool invocation failed') } }
          }
          const body = res && res.output !== undefined ? res : (res && res.data) || {}
          if (body.code !== 0) {
            return { ok: false, error: { code: 'invoke_failed', message: String(body.output || body.message || L('工具调用失败', 'Tool invocation failed')) } }
          }
          return { ok: true, result: { output: body.output == null ? '' : String(body.output) } }
        }

        case 'chat.send': {
          const prompt = String(params.prompt == null ? '' : params.prompt).trim()
          if (!prompt) return { ok: false, error: { code: 'invalid_params', message: L('prompt 不能为空', 'prompt cannot be empty') } }
          if (prompt.length > 4000) return { ok: false, error: { code: 'quota_exceeded', message: L('prompt 超过 4000 字上限', 'prompt exceeds the 4000-character limit') } }
          if (!this.projectId) return { ok: false, error: { code: 'no_project', message: this.$t('welcome.aiNeedsProject') } }
          if (typeof this.businessActions.sendChatPrompt !== 'function') {
            return { ok: false, error: { code: 'unavailable', message: this.$t('workbench.aiPanelNotReady') } }
          }
          const projectId = this.projectId
          const isCurrent = () => generation === this.sessionGeneration && String(projectId) === String(this.projectId)
          try {
            const conversationId = await this.businessActions.sendChatPrompt({ prompt, projectId, isCurrent })
            if (!isCurrent()) return this.staleContext()
            if (conversationId) return { ok: true, result: {} }
          } catch (_) { /* A failed receiver must never become a successful bridge reply. */ }
          return { ok: false, error: { code: 'send_failed', message: this.$t('common.submitFailed') } }
        }

        case 'chat.open': {
          if (!this.hasPermission('ai')) return this.denied('ai')
          const conversationId = String(params.conversationId || '')
          if (!conversationId || conversationId.length > 200) return { ok: false, error: { code: 'invalid_params', message: L('无效的会话标识', 'Invalid conversation ID') } }
          const generation = this.sessionGeneration
          const projectId = this.projectId
          const response = await getAiConversations(projectId)
          if (generation !== this.sessionGeneration || String(projectId) !== String(this.projectId)) return this.staleContext()
          const rows = Array.isArray(response) ? response : response?.data
          const conversation = Array.isArray(rows) && rows.find(row => row.conversationId === conversationId)
          if (!conversation) return { ok: false, error: { code: 'not_found', message: L('当前项目中尚无该会话记录，请在任务开始后重试', 'Conversation record not found in the current project. Please try again after the task starts.') } }
          if (!this.businessActions.openConversation || !await this.businessActions.openConversation(conversation)) {
            return { ok: false, error: { code: 'open_failed', message: L('执行会话未能打开，请重试', 'Failed to open the execution conversation. Please try again.') } }
          }
          return { ok: true, result: {} }
        }

        case 'ui.openUrl': {
          if (!this.hasPermission('network')) return this.denied('network')
          let url
          try { url = new URL(String(params.url || '')) } catch { return { ok: false, error: { code: 'invalid_params', message: L('无效的网址', 'Invalid URL') } } }
          if (url.protocol !== 'https:' || url.username || url.password) return { ok: false, error: { code: 'invalid_params', message: L('仅支持不含登录信息的 HTTPS 网址', 'Only HTTPS URLs without credentials are supported') } }
          if (!this.businessActions.openBrowser) return { ok: false, error: { code: 'unavailable', message: L('浏览器入口暂不可用', 'Browser entry is temporarily unavailable') } }
          await this.businessActions.openBrowser(url.href)
          return { ok: true, result: {} }
        }

        case 'ui.openSettings': {
          // film round 2 #7：只开宿主设置里白名单内的一节（目前只有扫描件识别），插件看不到也改不了设置本身
          if (!this.hasPermission('ai')) return this.denied('ai')
          const section = String(params.section || '')
          const target = Object.prototype.hasOwnProperty.call(PLUGIN_SETTINGS_SECTIONS, section) ? PLUGIN_SETTINGS_SECTIONS[section] : null
          if (!target) return { ok: false, error: { code: 'invalid_params', message: L('不支持的设置分区：', 'Unsupported settings section: ') + section } }
          // 会换掉工作台当前的标签：只在用户刚在这个插件里点过、且插件面板看得见时开，一次点击开一次（PR #2416 复核 #5、第二轮 #5）
          if (!this.userJustActedHere()) {
            return { ok: false, error: { code: 'permission_denied', message: L('只能在用户刚点击插件里的按钮时打开设置，请再点一次', 'Settings open only right after the user clicks in the plugin; click again') } }
          }
          uni.$emit('awd:open-settings', { ...target })
          return { ok: true, result: {} }
        }

        case 'ui.openFile': {
          if (!this.hasPermission('file_read')) return this.denied('file_read')
          // { fileId } 与 { path } 二选一（fileId 优先）：都按当前项目文件清单解析，清单外一律 not_found
          const byId = params.fileId != null && params.fileId !== ''
          const fileId = byId ? String(params.fileId) : ''
          const path = String(params.path == null ? '' : params.path)
          const generation = this.sessionGeneration
          const hit = (await this.pluginFiles()).find(f => byId ? String(f.id) === fileId : f.path === path)
          if (generation !== this.sessionGeneration) return this.staleContext()
          if (!hit) return { ok: false, error: { code: 'not_found', message: L('文件不存在：', 'File not found: ') + (byId ? fileId : path) } }
          // 与 evidence.locate 打开底稿同一条路：工作台监听后走 openFileLinkTarget；
          // 可选 locator（docx/pdf 引文）由编辑器/预览按既有 pendingLocator 链路定位
          uni.$emit('awd:open-evidence-target', { fileId: hit.id, locator: sanitizePluginLocator(params.locator), linkKey: null })
          return { ok: true, result: {} }
        }

        case 'files.download': {
          if (!this.hasPermission('file_write')) return this.denied('file_write')
          const target = pluginDownloadTarget(params.name)
          if (!target) return { ok: false, error: { code: 'invalid_params', message: L('仅支持下载 .xlsx、.docx 或 .csv 文件', 'Only .xlsx, .docx or .csv files can be downloaded') } }
          const data = params.data
          if (!(data instanceof ArrayBuffer) && !ArrayBuffer.isView(data)) {
            return { ok: false, error: { code: 'invalid_params', message: L('data 必须是 ArrayBuffer 或字节数组', 'data must be an ArrayBuffer or byte array') } }
          }
          if (data.byteLength > DOWNLOAD_LIMIT) return { ok: false, error: { code: 'quota_exceeded', message: L('文件超过 20 MiB 上限', 'File exceeds the 20 MiB limit') } }
          // 桌面端：等另存为对话框有了结果再回复（之前回得太早，插件在对话框还开着时就说「已开始下载」）
          const outcome = await this.saveDownload({ content: data, name: target.name, type: target.type })
          if (outcome && outcome.state === 'cancelled') return { ok: false, error: { code: 'cancelled', message: L('已取消保存', 'Save cancelled') } }
          if (outcome && outcome.state === 'interrupted') return { ok: false, error: { code: 'download_failed', message: L('文件没有保存成功', 'The file was not saved') } }
          return { ok: true, result: outcome && outcome.state === 'completed' ? { started: true, name: target.name, saved: true } : { started: true, name: target.name } }
        }

        // ==== 规范 v2.7 新增：doc.* / events.* / ai.request ====

        case 'doc.exec': {
          if (!this.hasPermission('editor')) return this.denied('editor')
          const action = String(params.action == null ? '' : params.action).trim()
          if (!action) return { ok: false, error: { code: 'invalid_params', message: L('缺少 action', 'Missing action') } }
          if (!PLUGIN_DOC_ACTIONS.has(action)) {
            return { ok: false, error: { code: 'action_not_allowed', message: L('该原语不对插件开放：', 'This action is not allowed for plugins: ') + action } }
          }
          const ed = this.activeEditor()
          if (!ed) return this.noActiveDocument(L('没有打开的文档，doc.exec 只作用于当前聚焦的编辑器', 'No active document. doc.exec only operates on the currently focused editor.'))
          if (ed.aiBlocked) return this.keptFromAi(ed)
          // __agent: 修订署名 AI_AUTHOR、Writer 修订模式行为与 AI 管线一致——
          // 插件写入可被用户逐条接受/拒绝（executor 之后还有 EDITOR_ACTIONS 第二道既有闸）
          const docParams = params.params || {}
          const projectId = this.fileProjectId() || undefined
          const r = await ed.executor(action, Object.assign({}, docParams, { __agent: true }))
          // The editor keeps __agent commands silent (the AI correcting itself); a plugin's undo or reject is not that (dev-board#2793)
          if (withdrawsChanges(action, { action: docParams.action }, r)) announceAiChangesWithdrawn(projectId)
          return { ok: true, result: { result: r == null ? {} : r } }
        }

        case 'doc.active': {
          if (!this.hasPermission('editor')) return this.denied('editor')
          const ed = this.activeEditor()
          if (!ed) return { ok: true, result: { fileId: null, kind: null } }
          let kind = null
          try {
            const r = await ed.executor('get_doc_kind', {})
            kind = (r && (r.kind || (r.result && r.result.kind))) || null
          } catch (e) { /* 诊断失败不影响主返回 */ }
          return { ok: true, result: { fileId: ed.fileId, kind } }
        }

        case 'events.subscribe':
        case 'events.unsubscribe': {
          const names = Array.isArray(params.events) ? params.events.map(e => String(e || '')) : []
          names.forEach(name => {
            const def = PLUGIN_EVENTS[name]
            if (!def) return // 未知事件名静默忽略（向前兼容：新事件名在老宿主上不报错）
            if (def.permission && !this.hasPermission(def.permission)) return // 权限不足静默剔除
            if (method === 'events.subscribe') this._subscribedEvents.add(name)
            else this._subscribedEvents.delete(name)
          })
          if (method === 'events.subscribe' && this._pendingLawfirmTab && this._subscribedEvents.has('lawfirm.navigate')) {
            const pending = this._pendingLawfirmTab
            this._pendingLawfirmTab = ''
            setTimeout(() => this.forwardEvent('lawfirm.navigate', pending), 0)
          }
          if (method === 'events.subscribe' && this._subscribedEvents.has('sidebar.command') && this._pendingSidebarCommand) {
            const pending = this._pendingSidebarCommand
            this._pendingSidebarCommand = null
            setTimeout(() => this.forwardEvent('sidebar.command', pending), 0)
          }
          return { ok: true, result: { subscribed: Array.from(this._subscribedEvents) } }
        }

        case 'im.directory': {
          return await this.handleImDirectory(params || {})
        }

        case 'sidebar.sync': {
          try {
            uni.$emit('awd:plugin-state-synced', Object.assign({ pluginId: this.pluginId }, params || {}))
          } catch (e) { /* ignore */ }
          return { ok: true, result: {} }
        }

        case 'settings.get': {
          // v2.9：只读本插件声明过的设置项（secret 的键不进桥，服务端返回 null → not_found）
          const key = String(params.key == null ? '' : params.key).trim()
          if (!key) return { ok: false, error: { code: 'invalid_params', message: L('缺少 key', 'Missing key') } }
          let res
          try {
            res = await getPluginSettings(this.pluginId)
          } catch (e) {
            return { ok: false, error: { code: stopCode(e) || 'internal_error', message: (e && e.message) || L('设置读取失败', 'Failed to read plugin settings') } }
          }
          const body = res && res.settings !== undefined ? res : (res && res.data) || {}
          const rows = Array.isArray(body.settings) ? body.settings : []
          const hit = rows.find(r => r.key === key)
          if (!hit) return { ok: false, error: { code: 'not_found', message: L('未声明的设置项：', 'Undeclared setting key: ') + key } }
          if (hit.secret) return { ok: false, error: { code: 'permission_denied', message: L('secret 设置项不提供给插件页面', 'Secret settings are not exposed to plugin pages') } }
          return { ok: true, result: { key, value: hit.value == null ? '' : String(hit.value) } }
        }

        case 'ai.request': {
          if (!this.hasPermission('ai')) return this.denied('ai')
          const prompt = String(params.prompt == null ? '' : params.prompt)
          const system = params.system == null ? '' : String(params.system)
          if (!prompt.trim()) return { ok: false, error: { code: 'invalid_params', message: L('prompt 不能为空', 'prompt cannot be empty') } }
          if (prompt.length + system.length > AI_REQUEST_MAX_CHARS) {
            return { ok: false, error: { code: 'quota_exceeded', message: L('prompt+system 超过 ' + AI_REQUEST_MAX_CHARS + ' 字符上限', 'prompt+system exceeds the ' + AI_REQUEST_MAX_CHARS + '-character limit') } }
          }
          let res
          try {
            res = await pluginAiComplete(this.pluginId, this.projectId, {
              prompt, system, purpose: String(params.purpose == null ? '' : params.purpose).slice(0, 64)
            })
          } catch (e) {
            return { ok: false, error: { code: stopCode(e) || 'ai_failed', message: (e && e.message) || L('AI 请求失败', 'AI request failed') } }
          }
          const body = res && res.code !== undefined ? res : (res && res.data) || {}
          if (body.code !== 0) {
            return { ok: false, error: { code: body.errorCode || 'ai_failed', message: String(body.message || L('AI 请求失败', 'AI request failed')) } }
          }
          return { ok: true, result: { text: body.text == null ? '' : String(body.text), modelId: body.modelId || '' } }
        }

        case 'evidence.list':
          if (!this.hasPermission('file_read')) return this.denied('file_read')
          return await this.evidenceList(params)

        case 'evidence.link':
          if (!this.hasPermission('editor')) return this.denied('editor')
          return await this.evidenceLink(params)

        case 'evidence.locate':
          if (!this.hasPermission('editor')) return this.denied('editor')
          return await this.evidenceLocate(params)

        default:
          return { ok: false, error: { code: 'unknown_method', message: L('未知方法：', 'Unknown method: ') + method } }
      }
    },

    // ==== 事件通道（v2.7）====

    /** 换插件/卸载时清空订阅与在途定时器：新插件必须自己重新 subscribe */
    resetEventChannel() {
      this._subscribedEvents = new Set()
      const timers = this._eventTimers || {}
      Object.keys(timers).forEach(k => clearTimeout(timers[k]))
      this._eventTimers = {}
    },

    /**
     * 向已订阅的插件推送事件（trailing 合并：窗口内多次触发只推最后一次）。
     * payload 刻意为空/极小——事件是「该重拉了」的信号，数据由插件按各自权限闸拉取。
     */
    forwardEvent(name, data) {
      if (!this.isWebPlugin) return
      if (!this._subscribedEvents || !this._subscribedEvents.has(name)) return
      const def = PLUGIN_EVENTS[name]
      const generation = this.sessionGeneration
      const fire = async () => {
        delete this._eventTimers[name]
        // Empty account/project lifecycle signals may be delivered before resetting the frame.
        if (!['account.changed', 'project.switched'].includes(name) && !await this.verifyAuthorization(generation)) return
        // 定时器落地时可能已换插件：订阅集合在 resetEventChannel 里清过，再查一次
        if (!this._subscribedEvents || !this._subscribedEvents.has(name)) return
        const frame = this.$refs.pluginFrame
        if (!frame || !frame.contentWindow) return
        frame.contentWindow.postMessage(
          { awd: PROTOCOL, type: 'event', event: name, data: data || {} }, '*'
        )
      }
      const throttleMs = def ? def.throttleMs : 0
      if (!throttleMs) { fire(); return }
      if (this._eventTimers[name]) clearTimeout(this._eventTimers[name])
      this._eventTimers[name] = setTimeout(fire, throttleMs)
    },

    // ==== 证据链接（evidence.*）====

    noActiveDocument(message) {
      const en = typeof getAppLanguage === 'function' && !String(getAppLanguage() || 'zh-CN').startsWith('zh')
      return { ok: false, error: { code: 'no_active_document', message: message || (en ? 'No Word document is open' : '没有打开的 Word 文档') } }
    },

    activeEditor() {
      if (typeof this.getActiveEditor !== 'function') return null
      const ed = this.getActiveEditor()
      if (!ed || typeof ed.executor !== 'function' || !ed.fileId) return null
      return { executor: ed.executor, fileId: Number(ed.fileId), aiBlocked: ed.aiBlocked === true, aiBlockRestored: ed.aiBlockRestored === true }
    },

    /** 一次拉全树，同时给出 path->id 与 id->path 两张表（evidence.* 都要双向查） */
    async pathTables() {
      const files = await this.pluginFiles()
      const idByPath = new Map()
      const pathById = new Map()
      files.forEach(f => { idByPath.set(f.path, f.id); pathById.set(f.id, f.path) })
      return { idByPath, pathById, kept: new Set(files.filter(f => f.aiBlocked).map(f => String(f.id))) }
    },

    async evidenceList(params) {
      const en = typeof getAppLanguage === 'function' && !String(getAppLanguage() || 'zh-CN').startsWith('zh')
      const L = (zh, enText) => (en ? enText : zh)
      const { idByPath, pathById, kept } = await this.pathTables()
      let query
      if (params.path) {
        const fileId = idByPath.get(String(params.path))
        if (!fileId) return { ok: false, error: { code: 'not_found', message: L('文件不存在：', 'File not found: ') + params.path } }
        query = { fileId }
      } else {
        let docFileId
        if (params.docPath) {
          docFileId = idByPath.get(String(params.docPath))
          if (!docFileId) return { ok: false, error: { code: 'not_found', message: L('文件不存在：', 'File not found: ') + params.docPath } }
        } else {
          const ed = this.activeEditor()
          if (!ed) return this.noActiveDocument()
          docFileId = ed.fileId
        }
        query = { docFileId, status: params.status, sectionPath: params.sectionPath }
      }
      const res = await listEvidenceLinks(this.projectId, query)
      const links = Array.isArray(res) ? res : (res && res.data) || []
      return { ok: true, result: { links: links.map(l => toPluginLink(l, pathById, kept)) } }
    },

    async evidenceLink(params) {
      const en = typeof getAppLanguage === 'function' && !String(getAppLanguage() || 'zh-CN').startsWith('zh')
      const L = (zh, enText) => (en ? enText : zh)
      const ed = this.activeEditor()
      if (!ed) return this.noActiveDocument()
      if (ed.aiBlocked) return this.keptFromAi(ed)
      const { idByPath } = await this.pathTables()
      if (params.docPath) {
        // 书签只能打在当前聚焦的编辑器里，docPath 指向别的文档无法代劳
        const want = idByPath.get(String(params.docPath))
        if (!want) return { ok: false, error: { code: 'not_found', message: L('文件不存在：', 'File not found: ') + params.docPath } }
        if (want !== ed.fileId) return this.noActiveDocument(L('docPath 不是当前聚焦的文档，请先切到该文档', 'docPath is not the currently focused document. Please switch to that document first.'))
      }
      const ti = toTargetInputs(params.targets, idByPath)
      if (ti.error) return { ok: false, error: ti.error }

      const a = await resolveAnchor(ed.executor, params.anchor)
      if (a.error) return { ok: false, error: a.error }
      if (a.mode === 'quote') {
        const sel = await ed.executor('set_selection', { anchor: a.anchorId })
        if (!sel || !sel.success) {
          // 查找留下的 __ai_anchor_* 书签不能残留在 docx 里
          try { await ed.executor('clear_anchors', {}) } catch (e) { /* ignore */ }
          return { ok: false, error: { code: 'anchor_ambiguous', message: (sel && sel.message) || L('引文无法选中', 'Failed to select the quote') } }
        }
      }

      // 与拖放建链同一份流程（复核 F2）：选区已带 filelink?k= 则复用 linkKey 追加 target，
      // 否则 bookmark_selection + set_selection_hyperlink 成对写入，再落库。
      let res
      try {
        res = await createEvidenceLinkForSelection({
          exec: ed.executor,
          api: { createEvidenceLink, addEvidenceTargets },
          projectId: this.projectId,
          docFileId: ed.fileId,
          internalBase: WPS_INTERNAL_HTTP_LINK_BASE,
          targets: ti.targets,
          createdByKind: 'plugin'
        })
      } finally {
        if (a.mode === 'quote') {
          try { await ed.executor('clear_anchors', {}) } catch (e) { /* ignore */ }
        }
      }
      if (!res.ok) {
        return { ok: false, error: { code: 'no_selection', message: res.message || L('无法在选区上建立锚点', 'Failed to create an anchor on the selection') } }
      }
      const view = res.view && res.view.linkKey ? res.view : (res.view && res.view.data) || {}
      // 编辑器的 _evidenceCache 与证据面板都只在这个事件上刷新，不发就要重开文档才看得到
      try { uni.$emit('awd:evidence-changed', { docFileId: ed.fileId, linkKey: res.linkKey, source: 'plugin' }) } catch (e) { /* ignore */ }
      return {
        ok: true,
        result: {
          linkKey: view.linkKey || res.linkKey,
          targetIds: (Array.isArray(view.targets) ? view.targets : []).map(t => t.id)
        }
      }
    },

    async evidenceLocate(params) {
      const en = typeof getAppLanguage === 'function' && !String(getAppLanguage() || 'zh-CN').startsWith('zh')
      const L = (zh, enText) => (en ? enText : zh)
      const linkKey = String(params.linkKey || '')
      let link = null
      try {
        const res = await getEvidenceLink(this.projectId, linkKey)
        link = res && res.linkKey ? res : (res && res.data) || null
      } catch (e) {
        link = null
      }
      if (!link) return { ok: false, error: { code: 'not_found', message: L('链接不存在：', 'Link not found: ') + linkKey } }
      const targets = Array.isArray(link.targets) ? link.targets : []
      const tgt = params.targetId != null && params.targetId !== ''
        ? targets.find(t => Number(t.id) === Number(params.targetId))
        : null
      if (params.targetId != null && params.targetId !== '' && !tgt) {
        return { ok: false, error: { code: 'not_found', message: L('底稿位置不存在：', 'Target location not found: ') + params.targetId } }
      }
      if (tgt) {
        // 打开底稿并定位：由工作台（project-overview）监听后调 openFileLinkTarget
        uni.$emit('awd:open-evidence-target', { fileId: tgt.fileId, locator: tgt.locator || null, linkKey })
        return { ok: true, result: {} }
      }
      const ed = this.activeEditor()
      if (!ed || ed.fileId !== Number(link.docFileId)) {
        return this.noActiveDocument(L('该链接所在文档不是当前聚焦的文档', 'The document containing this link is not currently focused'))
      }
      const r = await ed.executor('goto_bookmark', { name: link.linkKey })
      if (!r || !r.success) {
        return { ok: false, error: { code: 'not_found', message: (r && r.message) || L('文档里找不到该锚点', 'Anchor not found in the document') } }
      }
      return { ok: true, result: {} }
    },

    // ==== 项目文件 ====

    staleContext() {
      const en = typeof getAppLanguage === 'function' && !String(getAppLanguage() || 'zh-CN').startsWith('zh')
      return { ok: false, error: { code: 'stale_context', message: en ? 'Project or account has switched. Please try again.' : '项目或账户已切换，请重试' } }
    },

    // 后端返回的是一份扁平全树（每条带 parentId），这里就地拼出项目内相对路径——
    // 插件拿到的 path 必须是人看得懂、且能原样喂回 files.read 的东西，不是数据库 id。
    async listProjectFiles() {
      if (!this.fileProjectId()) return []
      const res = await getProjectFiles(this.fileProjectId(), null, true)
      const rows = Array.isArray(res) ? res : (res && res.data) || []
      const byId = new Map()
      rows.forEach(r => byId.set(r.id, r))
      const pathOf = (row) => {
        const parts = []
        let cur = row
        let guard = 0
        while (cur && guard++ < 64) {
          parts.unshift(cur.name || String(cur.id))
          cur = cur.parentId ? byId.get(cur.parentId) : null
        }
        return parts.join('/')
      }
      return rows
        .filter(r => r && !r.isFolder)
        .map(r => ({ id: r.id, path: pathOf(r), name: r.name || '', size: r.fileSize || 0,
          updatedAt: r.updatedAt ? String(r.updatedAt) : '',
          fileType: r.fileType || extOf(r.name), ...(r.aiBlocked === true ? { aiBlocked: true } : {}),
          ...(r.aiBlockRestored === true ? { aiBlockRestored: true } : {}) }))
    },

    // 插件拿到的清单（dev-board#2801）：「不给 AI 看」的文件只留编号，名字和路径都不给；宿主自己的面板服务用上面那份全的
    async pluginFiles() {
      return (await this.listProjectFiles()).map(f => {
        if (!f.aiBlocked) return f
        const name = this.$t(aiBlockedFeatureOn() ? 'fileTree.aiAccessHiddenName' : 'fileTree.aiAccessHiddenNameOff', { id: f.id })
        return { ...f, path: name, name }
      })
    },

    keptFromAi(file) {
      return { ok: false, error: { code: 'permission_denied', message: this.$t(aiRefusalKey(file)) } }
    },

    async readProjectFile(path) {
      const en = typeof getAppLanguage === 'function' && !String(getAppLanguage() || 'zh-CN').startsWith('zh')
      const L = (zh, enText) => (en ? enText : zh)
      if (!path) {
        return { ok: false, error: { code: 'not_found', message: L('文件不存在：', 'File not found: ') + path } }
      }
      const hit = (await this.pluginFiles()).find(f => f.path === path)
      if (!hit) {
        return { ok: false, error: { code: 'not_found', message: L('文件不存在：', 'File not found: ') + path } }
      }
      if (hit.aiBlocked) return this.keptFromAi(hit)
      if (!READABLE_EXTS.has(extOf(hit.name))) {
        return {
          ok: false,
          error: {
            code: 'permission_denied',
            message: L('不是可读取的文本格式，files.read 只支持文本与可抽取文本的文档：', 'Unsupported text format. files.read only supports plain text and text-extractable documents: ') + hit.name
          }
        }
      }
      const res = await getFileText(hit.id)
      const raw = res && res.data != null ? String(res.data) : ''
      const truncated = raw.length > READ_LIMIT
      return {
        ok: true,
        result: { path: hit.path, content: truncated ? raw.slice(0, READ_LIMIT) : raw, truncated }
      }
    },

    // ==== 插件级 KV（按当前登录账号分区，防止同机切换账号串读缓存/待办）====

    currentAccountScope() {
      if (this.accountScope) return String(this.accountScope).replace(/[^a-zA-Z0-9._:-]/g, '_').slice(0, 64)
      const parts = []
      try {
        const u = typeof getAuthUser === 'function' ? getAuthUser() : null
        if (u && (u.id != null || u.accountId != null)) parts.push('u' + String(u.id ?? u.accountId))
      } catch (e) {}
      try {
        if (typeof hostEntries === 'object' && hostEntries && hostEntries.accountKey) {
          parts.push('a' + String(hostEntries.accountKey))
        }
      } catch (e) {}
      if (!parts.length) {
        try {
          const raw = typeof uni !== 'undefined' && typeof uni.getStorageSync === 'function'
            ? uni.getStorageSync('checkba_user')
            : null
          const u = typeof raw === 'string' ? JSON.parse(raw) : raw
          if (u && (u.id != null || u.accountId != null)) parts.push('u' + String(u.id ?? u.accountId))
        } catch (e) {}
      }
      return (parts.length ? parts.join('_') : 'local').replace(/[^a-zA-Z0-9._:-]/g, '_').slice(0, 64)
    },

    storageKey() {
      return STORAGE_PREFIX + this.currentAccountScope() + '_' + (this.pluginId || 'unknown')
    },

    readStore() {
      try {
        const raw = window.localStorage.getItem(this.storageKey())
        const parsed = raw ? JSON.parse(raw) : null
        return parsed && typeof parsed === 'object' ? parsed : {}
      } catch (e) {
        return {}
      }
    },

    writeStore(serialized) {
      try {
        window.localStorage.setItem(this.storageKey(), serialized)
        return true
      } catch (e) {
        console.warn('[PluginPane] 写入插件存储失败:', e)
        return false
      }
    },

    // ==== 项目沟通 · 通讯录（组织 / 律所 / 朋友）与宿主左栏同步 ====

    async handleImDirectory(params = {}) {
      const en = typeof getAppLanguage === 'function' && !String(getAppLanguage() || 'zh-CN').startsWith('zh')
      const L = (zh, enText) => (en ? enText : zh)
      // 通讯录数据统一由 utils/imDirectory.js 提供（只用真实数据）。测试夹具会剥掉 import，故先判函数存在。
      if (typeof loadImDirectory !== 'function') {
        return { ok: false, error: { code: 'unknown_method', message: L('通讯录不可用', 'Directory is unavailable') } }
      }
      const action = String(params.action || 'get')
      const deps = {
        getTeam: typeof getTeam === 'function' ? getTeam : null,
        getProjectMembers: typeof getProjectMembers === 'function' ? getProjectMembers : null,
        getCurrentUser: typeof getCurrentUser === 'function' ? getCurrentUser : null
      }
      try {
        if (action === 'openOrgSettings') {
          // 切换团队 / 律所只在宿主「设置 › 团队」完成：插件无权替用户退出团队或律所
          uni.$emit('awd:open-settings', { nav: 'team' })
          return { ok: true, result: { opened: true } }
        }
        if (action === 'addFriend' || action === 'removeFriend') {
          const dir = await loadImDirectory({ projectId: null, deps })
          if (action === 'addFriend') {
            const input = params.friend && typeof params.friend === 'object' ? params.friend : params
            addImFriend(dir.accountKey, input)
          } else {
            removeImFriend(dir.accountKey, String(params.id || ''))
          }
          uni.$emit('awd:im-directory-changed', {})
        } else if (action !== 'get') {
          return { ok: false, error: { code: 'invalid_params', message: L('未知的通讯录操作：', 'Unknown directory action: ') + action } }
        }
        const result = await loadImDirectory({ projectId: this.projectId, deps })
        return { ok: true, result }
      } catch (e) {
        return { ok: false, error: { code: (e && e.code) || 'internal_error', message: (e && e.message) || L('通讯录读取失败', 'Failed to load directory') } }
      }
    }
  }
}
</script>

<style scoped>
.plugin-pane {
  position: relative;
  width: 100%;
  height: 100%;
  background-color: var(--awd-surface);
  display: flex;
  flex-direction: column;
}

.plugin-iframe {
  flex: 1;
  width: 100%;
  height: 100%;
  border: none;
}

.plugin-update {
  flex-direction: column;
  gap: 16px;
  padding: 32px;
  line-height: 1.7;
  button { background: var(--awd-accent); color: var(--awd-text-on-accent); border: 0; border-radius: 6px; padding: 8px 16px; cursor: pointer; }
}
.plugin-error {
  padding: var(--awd-panel-gap-lg) var(--awd-panel-pad-x);
  text-align: center;
  color: var(--awd-panel-text-2);
  font-size: var(--awd-panel-fs);
  line-height: 1.5;
}
.plugin-verifying {
  flex: 1;
}

.plugin-skeleton {
  position: absolute;
  inset: 0;
  background-color: var(--awd-surface);
  pointer-events: none;
}

.plugin-skeleton-rows {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 12px;
}

.plugin-skeleton-row {
  height: 10px;
  border-radius: 4px;
  background: var(--awd-border-subtle);
  animation: plugin-skeleton-pulse 1.2s ease-in-out infinite;
}

@keyframes plugin-skeleton-pulse { 50% { opacity: 0.5; } }

@media (prefers-reduced-motion: reduce) {
  .plugin-skeleton-row { animation: none; }
}
</style>
