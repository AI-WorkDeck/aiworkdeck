<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 助理的对话（dev-board#2588）：现有 ChatInterface 挂在助理自己的隐藏工作区（homeProjectId）上。
     它与右栏的案件对话是两个独立实例：消息、SSE、运行状态都在各自的 useAgentStream() 里，同一条会话才共用传输。
     这里只接会话切换、历史、打开文件；要案件或正文的入口由 assistantMode 在里面一处关掉。 -->
<template>
  <div class="ast-chat" @dragover.prevent @drop.prevent @input="host.draftChanged()">
    <AwdLoadingBlock v-if="restoring" class="ast-chat-loading" />
    <ChatInterface
      v-show="!restoring"
      ref="chat"
      assistant-mode
      :visible="visible"
      :project-id="projectId"
      :project-name="assistant.name"
      :conversation-title="title"
      :recent-history="history.slice(0, 3)"
      :openers="openers"
      @toggle-history="toggleHistory"
      @load-history="openConversation"
      @refresh-history="loadHistory"
      @new-chat="historyOpen = false"
      @conversation-changed="conversationId = $event"
      @menu-state="host.chatChanged()"
      @client-action="refuseEditorCommand"
      @message-action="host.messageAction($event)"
      @artifact-open-tab="host.openArtifact($event)"
      @open-file="host.openFile(assistant.id, $event)"
      @file-action="host.fileAction(assistant.id, $event)"
    />
    <template v-if="historyOpen">
      <div class="ast-history-mask" v-awd-outside @click="historyOpen = false"></div>
      <div class="ast-history awd-float" role="dialog" :aria-label="$t('workbench.historyConversations')" @keydown.esc.stop="historyOpen = false">
        <AwdEmptyState v-if="!history.length" :title="$t('workbench.noHistory')" />
        <component :is="'button'" v-for="item in history" v-else :key="item.id" type="button" class="ast-history-row" :class="{ 'is-current': item.id === conversationId }" @click="openConversation(item)">
          <span class="ast-history-title"><span dir="auto">{{ item.title || $t('workbench.unnamedConversation') }}</span></span>
          <span class="ast-history-time">{{ timeOf(item) }}</span>
        </component>
      </div>
    </template>
  </div>
</template>

<script>
import ChatInterface from '@/components/ChatInterface.vue'
import AwdLoadingBlock from '@/components/AwdLoadingBlock.vue'
import AwdEmptyState from '@/components/AwdEmptyState.vue'
import { getAiConversations, getAiHistory, sendEditorResult } from '@/services/api.js'
import { getAssistantMatters } from '@/services/assistants.js'
import { loadLastConversation } from '@/utils/lastConversation.js'
import { uniStorage } from '@/utils/uniStorage.js'
import { shortDateTime } from '@/utils/assignmentFormat.js'
import { getAppLanguage } from '@/utils/appLanguage.js'
import { errorText } from '@/utils/errorToast.js'

export default {
  name: 'AssistantChat',
  components: { ChatInterface, AwdLoadingBlock, AwdEmptyState },
  inject: { host: { from: 'assistantHost' } },
  props: {
    assistant: { type: Object, required: true },
    tab: { type: Object, required: true },
    visible: { type: Boolean, default: true },
  },
  data: () => ({ restoring: true, history: [], historyRead: false, historyOpen: false, conversationId: null, recentMatter: '' }),
  computed: {
    projectId() { return String(this.assistant.homeProjectId) },
    title() { return (this.history.find(item => item.id === this.conversationId) || {}).title || '' },
    openers() {
      return [
        this.$t('assistants.opener.dates'),
        ...(this.recentMatter ? [this.$t('assistants.opener.newFiles', { name: this.recentMatter })] : []),
        this.$t('assistants.opener.standing'),
      ]
    },
  },
  created() { this._ready = new Promise(resolve => { this._setReady = resolve }) },
  async mounted() {
    this._alive = true
    await Promise.all([this.loadHistory(), this.findRecentMatter()])
    if (!this._alive) return
    // 回到上次那段对话（ChatInterface 按 projectId 记着）；还在跑的一轮由它重连续上。历史读不到时照样试。
    // 指定了要看哪一段（消息、重启后继续）就只开那一段。
    const last = loadLastConversation(uniStorage, this.projectId)
    if (this.tab.assistantConversation) await this.openWanted()
    else if (last && (!this.historyRead || this.history.some(item => item.id === last))) await this.openConversation({ id: last })
    if (!this._alive) return
    this.restoring = false
    this.$nextTick(() => {
      this.openWanted()
      const draft = this.tab.assistantDraft
      if (draft && this.$refs.chat && !this.$refs.chat.composerText()) this.$refs.chat.fillComposer(draft)
      this._setReady()
    })
  },
  beforeUnmount() {
    // 切到别的标签会卸载这里：没发出去的字留在标签上，回来再填
    this.keepDraft()
    this._alive = false
    this._setReady()
  },
  methods: {
    /** 对话接回来、可以操作了才给；已经离开给 null */
    async whenReady() {
      await this._ready
      return this._alive ? this.$refs.chat : null
    },
    keepDraft() { if (!this.restoring && this.$refs.chat) this.tab.assistantDraft = this.$refs.chat.unsentText() },
    // 填一句现成的话。输入框里已经有字就不动它，只把光标放回去
    fill(text) {
      if (this.restoring || !this.$refs.chat) { this.tab.assistantDraft ||= text; return }
      if (this.$refs.chat.composerText()) this.$refs.chat.focusComposer()
      else this.$refs.chat.fillComposer(text)
    },
    /** 打开标签上点名的那段对话；带 resume 的接着跑被重启打断的那一轮，结果告诉发起的人 */
    async openWanted() {
      const wanted = this.tab.assistantConversation
      if (!wanted) return
      this.tab.assistantConversation = null
      const loaded = await this.openConversation({ id: wanted.id })
      if (!wanted.resume) return
      let resumed = false
      try { resumed = !!loaded && !!await this.$refs.chat.resumeAfterRestart(null, wanted.resume.live) } catch (error) { console.warn('[AssistantChat] resume', error) }
      wanted.resume.settle(resumed)
    },
    async loadHistory() {
      try {
        const list = await getAiConversations(this.projectId)
        this.history = (Array.isArray(list) ? list : []).filter(item => item && item.conversationId)
          .map(item => ({ id: item.conversationId, conversationId: item.conversationId, title: String(item.title || '').trim(), updatedAt: item.updatedAt, runStatus: item.runStatus || null }))
        this.historyRead = true
      } catch (error) {
        console.warn('[AssistantChat] history', error)
      }
    },
    // 开场第二句点名最近打开过、且归它负责的案件；没有就不出这一句
    async findRecentMatter() {
      try {
        const covered = (((await getAssistantMatters(this.assistant.id)) || {}).matters || []).filter(matter => matter.covered)
        const recent = this.host.recentProjectIds().map(id => covered.find(matter => Number(matter.projectId) === Number(id))).find(Boolean)
        this.recentMatter = (recent || covered[0] || {}).name || ''
      } catch (_) { this.recentMatter = '' }
    },
    toggleHistory(open) {
      this.historyOpen = open === true || !this.historyOpen
      if (this.historyOpen) this.loadHistory()
    },
    async openConversation(item) {
      const id = item.conversationId || item.id
      this.historyOpen = false
      const ticket = this._opening = {}
      try {
        const page = await getAiHistory({ projectId: this.projectId, conversationId: id, limit: 60 })
        if (!this._alive || ticket !== this._opening) return
        this.$refs.chat.loadMessages(id, page)
        this.$refs.chat.loadConversationMetadata(id)
        return true
      } catch (error) {
        if (this._alive) uni.showToast({ title: errorText(error, this.$t('workbench.loadConversationFailed')), icon: 'none' })
      }
    },
    // 这里没有打开的文档。编辑器指令不能落到旁边窗格的案件文档上，立刻回绝，免得后端等到超时。
    refuseEditorCommand(action) {
      if (!action || action.tool !== 'editor_command' || !action.requestId) return
      sendEditorResult(action.conversationId, action.requestId, false, null, this.$t('assistants.noDocument')).catch(() => {})
    },
    timeOf(item) { return shortDateTime(item.updatedAt, this.$t.bind(this), getAppLanguage()) },
  },
}
</script>

<style scoped>
/* 输入卡片的外沿对齐整页那条左边线：ChatInterface 自己两边各留了 16 */
.ast-chat { position: relative; display: flex; justify-content: center; min-height: 0; padding: 8px max(0px, calc(var(--ast-gutter) - 16px)) 0; }
.ast-chat-loading { margin-top: 24px; }
.ast-chat :deep(.chat-header) { padding-inline: 16px; background: transparent; border-bottom-color: transparent; }
.ast-chat :deep(.home-task) { padding-inline: 0; }
/* 正文也从同一条线起：不给滚动条预留左边那一份 */
.ast-chat :deep(.message-list) { padding-inline: 16px; scrollbar-gutter: auto; }
.ast-chat :deep(.input-area-wrapper) { border-top-color: transparent; }
.ast-history-mask { position: absolute; inset: 0; z-index: 20; }
.ast-history { position: absolute; inset-block-start: 46px; inset-inline-end: var(--ast-gutter); z-index: 21; width: min(320px, calc(100% - 24px)); max-height: min(400px, calc(100% - 60px)); overflow-y: auto; box-sizing: border-box; padding: 4px; border: 1px solid var(--awd-border); border-radius: var(--awd-radius-dialog); background: var(--awd-surface); box-shadow: var(--awd-shadow-lg); animation: ast-history-in var(--awd-motion-fast) ease-out; }
.ast-history-row { display: flex; align-items: baseline; gap: 12px; width: 100%; margin: 0; padding: 7px 8px; border: 0; border-radius: var(--awd-radius-sm); background: transparent; color: var(--awd-text); font: inherit; font-size: var(--awd-font-size-body); line-height: 1.5; text-align: start; cursor: pointer; }
.ast-history-row::after { border: 0; }
.ast-history-row:hover { background: var(--awd-surface-2); }
.ast-history-row.is-current { background: var(--awd-accent-wash); color: var(--awd-accent-text); }
.ast-history-row:focus-visible { outline: var(--awd-focus-width) solid var(--awd-accent-text); outline-offset: -2px; }
.ast-history-title { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.ast-history-time { flex: none; font-size: 11px; color: var(--awd-text-3); font-variant-numeric: tabular-nums; }
@keyframes ast-history-in { from { opacity: 0; transform: translateY(-5px); } to { opacity: 1; transform: none; } }
@media (prefers-reduced-motion: reduce) { .ast-history { animation: none; } }
</style>
