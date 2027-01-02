<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 并排开着的另一条对话：同一个 ChatInterface 再挂一份，消息、进行中的一轮都是它自己的。其余 props 和事件原样透传。 -->
<template>
  <section class="firm-pane" :aria-label="title || $t('workbench.chatMode.newChat')">
    <AwdLoadingBlock v-if="restoring && !shown" class="firm-pane-loading" />
    <div v-else-if="failed" class="firm-pane-failed" role="alert">
      <div class="firm-pane-failed-title">{{ title }}</div>
      <text>{{ $t('workbench.loadConversationFailed') }}</text>
      <component :is="'button'" type="button" class="awd-btn awd-btn-secondary" @click="load(conversationId)">{{ $t('common.retry') }}</component>
      <component :is="'button'" type="button" class="awd-btn awd-btn-secondary" @click="$emit('close')">{{ $t('common.close') }}</component>
    </div>
    <!-- 没载入成功就不露输入框：露出来的是一条空的新对话，话会进错地方 -->
    <ChatInterface
      v-show="!(restoring && !shown) && !failed" ref="chat" v-bind="$attrs"
      pane="side" :project-id="projectId" :conversation-title="title" :other-matter="otherMatter" :conversation-opening="restoring"
      @conversation-changed="changed">
      <template #title>
        <text v-if="otherMatter" class="firm-pane-matter" :title="otherMatter">{{ otherMatter }}</text>
        <FirmChatTabs :tabs="tabs" :aside="aside" close-last @select="id => $emit('select-tab', id)" @close="id => $emit('close-tab', id)" @new="newChat" @drag-tab="step => $emit('drag-tab', step)" />
      </template>
    </ChatInterface>
  </section>
</template>

<script>
import ChatInterface from '@/components/ChatInterface.vue'
import FirmChatTabs from './FirmChatTabs.vue'
import AwdLoadingBlock from '@/components/AwdLoadingBlock.vue'
import { getAiHistory } from '@/services/api.js'
import { withinOpeningLimit } from '@/pages/project-overview/chatOpening.js'
import { putDraftBack } from '@/pages/project-overview/matterHandover.js'

export default {
  name: 'FirmChatPane',
  components: { ChatInterface, FirmChatTabs, AwdLoadingBlock },
  inheritAttrs: false,
  props: {
    projectId: { type: String, required: true },
    conversationId: { type: String, default: null },
    title: { type: String, default: '' },
    matter: { type: Object, default: null },
    otherMatter: { type: String, default: '' },
    tabs: { type: Array, default: () => [] },
    aside: { type: Boolean, default: false }, // 当前格是另一格
    // 换案件时带过来的、没发出去的话；放回输入框后报 draft-back
    draft: { type: Object, default: null },
  },
  inject: {
    hostOpenFileCheckTab: { from: 'openFileCheckTab', default: null },
    hostOpenWorkflowEditorTab: { from: 'openWorkflowEditorTab', default: null },
    hostOpenTabularCell: { from: 'openTabularCell', default: null },
  },
  provide() {
    // 跨案件副栏宿主能力隔离：绝不把案件 B 的核查表、审阅规则或单元格引用落到主栏案件 A
    return {
      openFileCheckTab: (table) => {
        if (typeof this.hostOpenFileCheckTab !== 'function') return
        const scope = this.otherMatter ? (this.matter || { id: this.projectId, name: this.otherMatter }) : null
        return this.hostOpenFileCheckTab(table, scope)
      },
      openWorkflowEditorTab: (request) => {
        if (this.otherMatter) {
          uni.showToast({ title: this.$t('workbench.firm.openMatterFirst', { name: this.otherMatter }), icon: 'none' })
          return
        }
        return this.hostOpenWorkflowEditorTab?.(request)
      },
      openTabularCell: (payload) => {
        if (this.otherMatter) {
          uni.showToast({ title: this.$t('workbench.firm.openMatterFirst', { name: this.otherMatter }), icon: 'none' })
          return
        }
        return this.hostOpenTabularCell?.(payload)
      },
    }
  },
  emits: ['conversation', 'draft-back', 'select-tab', 'close-tab', 'drag-tab'],
  // 里面的 ChatInterface 一建好就会报一次「没有对话」；要恢复的这条先占住，别被它冲掉
  data() { return { restoring: !!this.conversationId, failed: false, shown: !this.conversationId } },
  watch: {
    conversationId(id) {
      if (id && id !== this.$refs.chat?.currentConversationId) this.load(id)
      else if (this.shown) this.stay()
    },
  },
  mounted() {
    this._alive = true
    if (this.conversationId) this.load(this.conversationId)
    else this.$nextTick(() => (this.draft ? this.restoreDraft(null) : this.$refs.chat?.focusComposer()))
  },
  beforeUnmount() { this._alive = false; this._opening?.abort() },
  methods: {
    chat() { return this.$refs.chat || null },
    changed(id) { if ((id || null) !== this.conversationId && !this.restoring) this.$emit('conversation', id || null) },
    restoreDraft(id) { if (this.draft && putDraftBack(this.$refs.chat, id, this.draft)) this.$emit('draft-back') },
    /** 又点回正开着的这条，或者开了新的：没打开完的那条不要了 */
    stay() { this._opening?.abort(); this._opening = null; this.restoring = false },
    newChat() {
      this.stay()
      this.$refs.chat.startNewChat()
      this.changed(this.$refs.chat.currentConversationId)
    },
    async load(id) {
      // 上一次的请求一起断开：同一地址的请求还挂着时，浏览器会让重试的那次排在它后面
      this._opening?.abort()
      const ticket = this._opening = new AbortController()
      this.restoring = true
      this.failed = false
      try {
        const page = await withinOpeningLimit(getAiHistory({ projectId: this.projectId, conversationId: id, limit: 60 }, { signal: ticket.signal }))
        if (!this._alive || ticket !== this._opening) return
        this.$refs.chat.loadMessages(id, page)
        this.$refs.chat.loadConversationMetadata(id)
        this.shown = true
        if (this.draft) this.$nextTick(() => this.restoreDraft(id))
      } catch (error) {
        if (!this._alive || ticket !== this._opening) return
        console.error('Load chat failed', error)
        if (!this.shown) { this.failed = true; return }
        // 换标签没换成：退回真正开着的那条，再点一次就是重试
        uni.showToast({ title: this.$t('workbench.loadConversationFailed'), icon: 'none' })
        this.$emit('conversation', this.$refs.chat.currentConversationId || null)
      } finally {
        ticket.abort()
        if (ticket === this._opening) this.restoring = false
      }
    },
  },
}
</script>

<style scoped>
.firm-pane { position: relative; display: flex; flex-direction: column; min-width: 0; height: 100%; overflow: hidden; }
.firm-pane-loading { flex: 1; }
.firm-pane-matter { flex: 0 1 auto; max-width: 35%; margin-inline: 4px 6px; overflow: hidden; color: var(--awd-text-3); font-size: var(--awd-panel-fs-meta); text-overflow: ellipsis; white-space: nowrap; }
.firm-pane-failed { flex: 1; display: flex; flex-wrap: wrap; align-content: center; align-items: center; justify-content: center; gap: 12px; padding: 16px; color: var(--awd-text-2); font-size: 13px; }
.firm-pane-failed-title { position: absolute; inset-inline: 0; top: 0; padding: 10px 12px; overflow: hidden; color: var(--awd-text); font-size: var(--awd-font-size-body); font-weight: 600; text-overflow: ellipsis; white-space: nowrap; }
.firm-pane-failed text { flex: 0 0 100%; text-align: center; }
</style>
