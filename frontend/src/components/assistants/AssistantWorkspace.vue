<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 助理页（dev-board#2588）：头部、分页条、六个分页。每个助理一个标签；对话与设定切走只隐藏不卸载
     （进行中的一轮、没写完的字都在），其余分页每次打开重读。 -->
<template>
  <section class="ast-page" :aria-label="tab.name">
    <template v-if="assistant">
      <header class="ast-head">
        <AssistantAvatar :avatar="assistant.avatar" :name="assistant.name" large />
        <h2 dir="auto">{{ assistant.name }}</h2>
        <template v-if="noMatters">
          <span class="ast-none">{{ $t('assistants.matters.empty') }}</span>
          <component :is="'button'" type="button" class="ast-scope is-action" @click="host.createMatter(assistant.id)">{{ $t('assistants.matters.create') }}</component>
        </template>
        <component :is="'button'" v-else type="button" class="ast-scope" @click="show('matters')">{{ $t('assistants.matterCount', { count: matterCount }, matterCount) }}</component>
      </header>
      <div class="ast-tabs" role="tablist" :aria-label="assistant.name">
        <component :is="'button'" v-for="item in pages" :key="item.key" type="button" role="tab" class="ast-tab" :data-page="item.key"
          :aria-selected="page === item.key ? 'true' : 'false'" @click="show(item.key)">{{ $t('assistants.page.' + item.key) }}<span v-if="item.count" class="ast-tab-count" :class="{ 'is-bumped': bumped && item.key === 'decisions' }">{{ item.count > 99 ? '99+' : item.count }}</span></component>
      </div>
      <div class="ast-body" role="tabpanel" :aria-label="$t('assistants.page.' + page)">
        <AssistantChat v-if="opened.chat" v-show="page === 'chat'" ref="chat" class="ast-section" :assistant="assistant" :visible="page === 'chat'" :tab="tab" />
        <AssistantProfile v-if="opened.profile" v-show="page === 'profile'" class="ast-section" :assistant="assistant" :visible="page === 'profile'" :fallback-name="fallbackName" />
        <div v-if="page === 'assignments'" class="ast-section ast-scroll">
          <AssignmentsPanel ref="assignments" class="ast-column" :assistant-id="assistant.id" :month-spent="assistant.monthSpent" @open-entry="openEntry" @open-menu="$refs.rowMenu.open($event)">
            <template #empty>
              <div class="ast-empty">
                <p>{{ $t('assignments.emptyTitle') }}</p>
                <component :is="'button'" v-for="text in examples" :key="text" type="button" class="ast-example" @click="useExample(text)"><span>{{ text }}</span></component>
              </div>
            </template>
          </AssignmentsPanel>
          <Teleport to="body"><TabContextMenu ref="rowMenu" @select="$refs.assignments.runMenu($event)" /></Teleport>
        </div>
        <AssistantDecisions v-else-if="page === 'decisions'" ref="decisions" class="ast-section" :assistant-id="assistant.id" :initial-id="entryId" @open-assignments="show('assignments')" />
        <AssistantMemory v-else-if="page === 'memory'" class="ast-section" :assistant-id="assistant.id" />
        <AssistantMatters v-else-if="page === 'matters'" class="ast-section" :assistant-id="assistant.id" />
      </div>
    </template>
    <div v-else-if="state.error" class="ast-status"><AwdInlineError :error="state.error" @action="host.refresh()" /></div>
    <AwdLoadingBlock v-else class="ast-status" />
  </section>
</template>

<script>
import AwdLoadingBlock from '@/components/AwdLoadingBlock.vue'
import AwdInlineError from '@/components/AwdInlineError.vue'
import AssignmentsPanel from '@/components/assignments/AssignmentsPanel.vue'
import TabContextMenu from '@/components/TabContextMenu.vue'
import AssistantAvatar from './AssistantAvatar.vue'
import AssistantChat from './AssistantChat.vue'
import AssistantDecisions from './AssistantDecisions.vue'
import AssistantMemory from './AssistantMemory.vue'
import AssistantProfile from './AssistantProfile.vue'
import AssistantMatters from './AssistantMatters.vue'
import { createPollGate } from '@/utils/pollGate.js'

// 「交办」「待你决定」看得见时这么勤地重读：后台随时可能开跑、跑完（清单与角标由 assistantTab.js 用同一节拍刷新）
const POLL_MS = 5000
const BUMP_MS = 1200
const PAGES = ['chat', 'assignments', 'decisions', 'memory', 'profile', 'matters']

export default {
  name: 'AssistantWorkspace',
  components: { AwdLoadingBlock, AwdInlineError, AssignmentsPanel, TabContextMenu, AssistantAvatar, AssistantChat, AssistantDecisions, AssistantMemory, AssistantProfile, AssistantMatters },
  inject: { host: { from: 'assistantHost' } },
  props: {
    // 工作台的标签对象：assistantId、assistantTarget（要去的分页与草稿），以及切走再回来要用的 assistantPage / assistantDraft / assistantConversation
    tab: { type: Object, required: true },
    state: { type: Object, required: true },
  },
  data() {
    const page = PAGES.includes(this.tab.assistantPage) ? this.tab.assistantPage : 'chat'
    return { page, opened: { [page]: true }, entryId: null, bumped: false }
  },
  computed: {
    assistant() { return this.state.items.find(item => String(item.id) === String(this.tab.assistantId)) || null },
    matterCount() { return Number(this.assistant.matterCount) || 0 },
    noMatters() { return !!this.assistant.coversAll && !this.matterCount },
    // 没有助理负责那个案件时，交办转给谁
    fallbackName() { return (this.state.items.find(item => item.isDefault) || {}).name || '' },
    // 三种触发各一句：来了文件、日期临近、定时
    examples() { return ['opener.standing', 'example.date', 'example.schedule'].map(key => this.$t('assistants.' + key)) },
    pages() {
      const counts = { assignments: this.assistant.activeAssignmentCount, decisions: this.assistant.pendingCount }
      return PAGES.map(key => ({ key, count: Number(counts[key]) || 0 }))
    },
  },
  watch: {
    // 来了要你决定的事：数字轻轻亮一下，不另弹提示
    'assistant.pendingCount'(count, before) {
      if (!(Number(count) > Number(before))) return
      this.bumped = true
      clearTimeout(this._bumpTimer)
      this._bumpTimer = setTimeout(() => { this.bumped = false }, BUMP_MS)
    },
    'tab.assistantTarget': {
      immediate: true,
      handler(target) {
        if (!target) return
        // 用过就清掉，切走再回来不会又跳一次
        this.tab.assistantTarget = null
        if (target.conversation) this.tab.assistantConversation = target.conversation
        this.show(PAGES.includes(target.page) ? target.page : 'chat')
        // 对话已经挂着就直接打开；还没挂上时它挂好后自己取
        if (target.conversation && this.$refs.chat) this.$refs.chat.whenReady().then(chat => { if (chat) this.$refs.chat?.openWanted() })
        if (target.draft) this.fillChat(target.draft)
      },
    },
  },
  mounted() {
    this._beat ||= createPollGate()
    this._poll = setInterval(() => {
      if (document.hidden) return
      const list = this.page === 'assignments' ? this.$refs.assignments : this.page === 'decisions' ? this.$refs.decisions : null
      if (list) this._beat(() => list.load(true))
    }, POLL_MS)
  },
  beforeUnmount() {
    clearInterval(this._poll)
    clearTimeout(this._bumpTimer)
  },
  methods: {
    show(page) {
      // 换了一页就是另一份清单，不接着上一页的快慢
      if (page !== this.page || !this._beat) this._beat = createPollGate()
      if (page !== 'decisions') this.entryId = null
      this.page = page
      this.opened[page] = true
      this.tab.assistantPage = page
    },
    fillChat(text) {
      // 对话已经挂着就直接填；还没挂上时它挂好后自己取 assistantDraft。没发出去的字不覆盖
      if (this.$refs.chat) this.$refs.chat.fill(text)
      else this.tab.assistantDraft ||= text
    },
    useExample(text) {
      const mounted = !!this.$refs.chat
      if (!mounted) this.fillChat(text)
      this.show('chat')
      if (mounted) this.$nextTick(() => this.fillChat(text))
    },
    // 以下给工作台：AI 菜单命令与标签快照
    chat() { return this.$refs.chat ? this.$refs.chat.$refs.chat : null },
    async openChat() {
      this.show('chat')
      await this.$nextTick()
      return this.$refs.chat ? this.$refs.chat.whenReady() : null
    },
    openHistory() { this.$refs.chat.toggleHistory(true) },
    keepDraft() { if (this.$refs.chat) this.$refs.chat.keepDraft() },
    openEntry(id) {
      this.show('decisions')
      this.entryId = id
    },
  },
}
</script>

<style scoped>
/* 一页一条左边线：头部、分页条、各分页正文都从 --ast-gutter 起（760 的内容栏居中，窄了就贴边） */
.ast-page { --ast-gutter: max(min(20px, 4cqi), calc(50cqi - 380px)); display: flex; flex-direction: column; height: 100%; min-height: 0; container: assistant-page / inline-size; background: var(--awd-surface); color: var(--awd-text); font-size: var(--awd-font-size-body); }
.ast-head { display: flex; align-items: center; gap: 10px; padding: 16px var(--ast-gutter) 8px; }
.ast-head h2 { margin: 0; min-width: 0; font-size: var(--awd-font-size-title); font-weight: 600; line-height: 1.4; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.ast-scope { flex: none; margin: 0; padding: 2px 0; border: 0; background: transparent; color: var(--awd-text-2); font: inherit; font-size: 12px; line-height: 1.6; font-variant-numeric: tabular-nums; cursor: pointer; transition: color var(--awd-motion-fast) ease; }
.ast-none { flex: none; color: var(--awd-text-2); font-size: 12px; line-height: 1.6; }
.ast-scope.is-action { color: var(--awd-accent-text); }
.ast-scope::after { border: 0; }
.ast-scope:hover { color: var(--awd-accent-text); }
.ast-scope:focus-visible { outline: var(--awd-focus-width) solid var(--awd-accent-text); outline-offset: 2px; }
/* 分页条沿用消息中心 .center-tabs 的样子 */
.ast-tabs { display: flex; flex: none; gap: 4px; padding: 0 var(--ast-gutter) 8px; border-bottom: 1px solid var(--awd-border-subtle); overflow-x: auto; scrollbar-width: none; }
.ast-tabs::-webkit-scrollbar { display: none; }
.ast-tab { display: flex; align-items: center; justify-content: center; flex: none; gap: 5px; margin: 0; min-height: 32px; padding: 5px 10px; border: 0; border-radius: var(--awd-radius-md); background: transparent; color: var(--awd-text); font: inherit; line-height: 1.5; white-space: nowrap; cursor: pointer; transition: background-color var(--awd-motion-fast) ease, color var(--awd-motion-fast) ease; }
/* 字对齐左边线，底色伸出去 */
.ast-tab:first-child { margin-inline-start: -10px; }
.ast-tab::after { border: 0; }
.ast-tab:hover { background: var(--awd-accent-wash); }
.ast-tab[aria-selected=true] { background: var(--awd-surface-3); color: var(--awd-accent-text); font-weight: 600; }
.ast-tab:focus-visible { outline: var(--awd-focus-width) solid var(--awd-accent-text); outline-offset: -2px; }
.ast-tab-count { min-width: 16px; padding: 0 3px; box-sizing: border-box; border-radius: 8px; background: var(--awd-surface-2); font-size: 10px; line-height: 16px; font-variant-numeric: tabular-nums; }
[aria-selected=true] .ast-tab-count { background: var(--awd-surface); }
.ast-tab-count.is-bumped { animation: ast-bump 1.2s ease-out; }
@keyframes ast-bump { 0% { background: var(--awd-accent); color: var(--awd-text-on-accent); transform: scale(1); } 20% { background: var(--awd-accent); color: var(--awd-text-on-accent); transform: scale(1.2); } 45% { background: var(--awd-accent); color: var(--awd-text-on-accent); transform: scale(1); } }
.ast-body { position: relative; flex: 1; min-height: 0; }
.ast-section { height: 100%; box-sizing: border-box; animation: ast-in var(--awd-motion-fast) ease-out; }
.ast-scroll { overflow-y: auto; }
.ast-column { padding: 20px var(--ast-gutter) 24px; }
.ast-empty { display: flex; flex-direction: column; align-items: flex-start; }
.ast-empty p { margin: 0 0 8px; color: var(--awd-text-2); }
.ast-example { max-width: 100%; margin: 0; padding: 7px 0; border: 0; background: transparent; color: var(--awd-text); font: inherit; line-height: 1.5; text-align: start; cursor: pointer; transition: color var(--awd-motion-fast) ease; }
.ast-example::after { border: 0; }
/* 一句可以照说的话：引号随语言走 */
.ast-example span { quotes: auto; }
.ast-example span::before { content: open-quote; }
.ast-example span::after { content: close-quote; }
.ast-example:hover { color: var(--awd-accent-text); }
.ast-example:focus-visible { outline: var(--awd-focus-width) solid var(--awd-accent-text); outline-offset: 2px; }
.ast-status { padding: 20px; }
@keyframes ast-in { from { opacity: 0; } to { opacity: 1; } }
@media (prefers-reduced-motion: reduce) { .ast-section, .ast-tab-count.is-bumped { animation: none; } }
</style>
