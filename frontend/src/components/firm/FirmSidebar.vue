<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 「事务所」布局的左栏：上面是助理，下面是案件，案件下面是它的对话。只列、只选；打开哪段对话由工作台做。 -->
<template>
  <nav ref="root" class="firm-side" :aria-label="$t('workbench.firm.sidebar')">
    <div class="firm-top">
      <label class="firm-search">
        <FirmGlyph name="search" />
        <component :is="'input'" ref="searchInput" :value="query" type="text" class="firm-search-input" :placeholder="$t('common.search')" :aria-label="$t('workbench.firm.search')" @input="query = $event.target.value" @keydown.esc="query = ''" @keydown.enter="openFirst" />
      </label>
      <component :is="'button'" type="button" class="firm-icon" :title="$t('workbench.chatMode.newChat') + ' ' + keyHints.new" :aria-label="$t('workbench.chatMode.newChat')" @click="$emit('new-chat', null)"><FirmGlyph name="pencil" /></component>
    </div>
    <section v-if="assistantsShown" class="firm-section firm-assistants" :class="{ 'is-shut': !assistantsUp }" :style="assistantStyle">
      <header class="firm-head">
        <component :is="'button'" type="button" class="firm-head-toggle" :aria-expanded="assistantsUp ? 'true' : 'false'" @click="toggleSection('assistants')">
          <span>{{ $t('assistants.title') }}</span><FirmGlyph name="chevronRight" class="firm-chevron" :class="{ open: assistantsUp }" />
        </component>
        <component :is="'button'" type="button" class="firm-icon firm-hover" :class="{ 'is-on': menuFor === 'assistants' }" aria-haspopup="menu" :title="$t('workbench.firm.assistantOptions')" :aria-label="$t('workbench.firm.assistantOptions')" @click="openAssistantOptions"><FirmGlyph name="sort" /></component>
        <component :is="'button'" type="button" class="firm-icon" :title="$t('common.search') + ' ' + keyHints.search" :aria-label="$t('workbench.firm.search')" @click="focusSearch"><FirmGlyph name="search" /></component>
        <component :is="'button'" type="button" class="firm-icon" :title="$t('assistants.create')" :aria-label="$t('assistants.create')" @click="creating = true"><FirmGlyph name="plus" /></component>
      </header>
      <div v-show="assistantsUp" ref="assistantList" class="firm-scroll">
        <AwdLoadingBlock v-if="!assistantState.loaded && !assistantState.error && !assistants.length" :rows="2" />
        <AwdInlineError v-else-if="!assistantState.loaded && !assistants.length" :error="assistantState.error" @action="host.refresh()" />
        <component :is="'button'" v-else-if="!assistants.length" type="button" class="firm-invite" @click="creating = true">{{ $t('workbench.firm.assistantsEmpty') }}</component>
        <div v-for="item in assistantRows" v-else :key="item.id" class="firm-assistant-group">
          <div class="firm-assistant" :class="{ 'is-active': same(item.id, activeAssistantId), 'is-unread': item.unread, 'has-chats': item.talks.length > 0, 'is-open': item.open }">
            <component :is="'button'" type="button" class="firm-assistant-main" :data-assistant="item.id" :aria-current="same(item.id, activeAssistantId) ? 'page' : null" @click="$emit('open-assistant', item.id)">
              <span class="firm-assistant-face" :class="item.state && 'has-' + item.state">
                <AssistantAvatar :avatar="item.avatar" :name="item.name" large />
                <span v-if="item.state" class="firm-badge" :class="'is-' + item.state" role="img" :aria-label="item.state === 'running' ? $t('assistants.busy') : stateLabel(item.state)"></span>
              </span>
              <span class="firm-assistant-text">
                <span class="firm-line-row"><span class="firm-assistant-name" dir="auto">{{ item.name }}</span><span v-if="item.last && !item.pendingCount" class="firm-assistant-time">{{ ago(item.last.updatedAt) }}</span></span>
                <span v-if="assistantLine(item)" class="firm-line-row"><span class="firm-assistant-line" dir="auto">{{ assistantLine(item) }}</span></span>
              </span>
            </component>
            <component
              :is="'button'" v-if="item.pendingCount > 0" type="button" class="firm-count" :title="$t('assistants.pendingBadge', { count: item.pendingCount }, item.pendingCount)"
              :aria-label="$t('assistants.pendingBadge', { count: item.pendingCount }, item.pendingCount)" @click="openPending(item)">{{ item.pendingCount > 99 ? '99+' : item.pendingCount }}</component>
            <component
              :is="'button'" v-if="item.talks.length" type="button" class="firm-icon firm-assistant-fold" :aria-expanded="item.open ? 'true' : 'false'"
              :title="$t(item.open ? 'workbench.firm.hideChats' : 'workbench.firm.showChats')" :aria-label="$t(item.open ? 'workbench.firm.hideChats' : 'workbench.firm.showChats')" @click="toggleAssistant(item)"><FirmGlyph name="chevronRight" class="firm-chevron" :class="{ open: item.open }" /></component>
          </div>
          <AwdFold :open="item.open">
            <component
              :is="'button'" v-for="chat in item.talks" :key="chat.conversationId" type="button" class="firm-chat is-assistant" :class="{ 'is-unread': chat.state === 'unread' }"
              @click="$emit('open-assistant', item.id, { conversationId: chat.conversationId })">
              <span class="firm-chat-mark"><span v-if="chat.state && chat.state !== 'stopped'" class="firm-mark" :class="'is-' + chat.state"></span></span>
              <span class="firm-chat-title" dir="auto">{{ chat.title || $t('workbench.chatMode.newChat') }}</span>
              <span class="firm-chat-side" :class="'is-' + (chat.state || 'idle')">{{ chat.state && chat.state !== 'unread' ? stateLabel(chat.state) : ago(chat.updatedAt) }}</span>
            </component>
          </AwdFold>
        </div>
      </div>
    </section>

    <div
      v-if="assistantsShown && assistantsUp && mattersUp" class="firm-split" role="separator" tabindex="0" aria-orientation="horizontal"
      :aria-label="$t('workbench.firm.resize')" :aria-valuenow="assistantHeight || null" @pointerdown="startSplit" @dblclick="setAssistantHeight(0)" @keydown="onSplitKey"></div>

    <section class="firm-section firm-matters" :class="{ 'is-shut': !mattersUp }">
      <header class="firm-head">
        <component :is="'button'" type="button" class="firm-head-toggle" :aria-expanded="mattersUp ? 'true' : 'false'" @click="toggleSection('matters')">
          <span>{{ $t('workbench.firm.matters') }}</span><FirmGlyph name="chevronRight" class="firm-chevron" :class="{ open: mattersUp }" />
        </component>
        <component :is="'button'" type="button" class="firm-icon firm-hover" :class="{ 'is-on': menuFor === 'matters' || only }" aria-haspopup="menu" :title="$t('workbench.firm.matterOptions')" :aria-label="$t('workbench.firm.matterOptions')" @click="openMatterOptions"><FirmGlyph name="sort" /></component>
        <component :is="'button'" type="button" class="firm-icon" :title="$t('assistants.matters.create')" :aria-label="$t('assistants.matters.create')" @click="$emit('create-matter')"><FirmGlyph name="plus" /></component>
      </header>
      <div v-show="mattersUp" class="firm-scroll">
        <AwdLoadingBlock v-if="!loaded && !error" :rows="4" />
        <AwdInlineError v-else-if="!loaded" :error="error" @action="loadMatters" />
        <component :is="'button'" v-else-if="!matters.length" type="button" class="firm-invite" @click="$emit('create-matter')">{{ $t('workbench.firm.mattersEmpty') }}</component>
        <span v-else-if="searching && !shownRows.length" class="firm-none">{{ $t('workbench.firm.noMatch') }}</span>
        <component :is="'button'" v-else-if="only && !shownRows.length" type="button" class="firm-invite" @click="only = ''">{{ $t(only === 'waiting' ? 'workbench.firm.noneWaiting' : 'workbench.firm.noneUnread') }}</component>
        <div v-for="matter in shownRows" v-else :key="matter.id" class="firm-matter">
          <div class="firm-matter-head" :class="{ 'is-menu': menuFor === 'matter-' + matter.id }">
            <component :is="'button'" type="button" class="firm-matter-toggle" :aria-expanded="matter.open ? 'true' : 'false'" :title="matter.name" @click="toggleMatter(matter, $event)">
              <AssistantAvatar class="firm-tile" :avatar="matterAvatar(matter.id, matter.name)" small />
              <span class="firm-matter-name" dir="auto">{{ matter.name }}</span>
              <FirmGlyph name="chevronRight" class="firm-chevron" :class="{ open: matter.open }" />
              <span class="firm-gap"></span>
              <Transition name="firm-mark">
                <span v-if="!matter.open && matter.state" class="firm-mark" :class="'is-' + matter.state" role="img" :aria-label="stateLabel(matter.state)" :title="stateLabel(matter.state)"></span>
              </Transition>
              <span v-if="!matter.open && matter.total" class="firm-matter-count">{{ matter.total }}</span>
            </component>
            <div class="firm-matter-tools">
              <component :is="'button'" type="button" class="firm-icon firm-hover firm-matter-more" aria-haspopup="menu" :title="$t('workbench.firm.matterMore')" :aria-label="$t('workbench.firm.matterMore')" @click="openMatterMenu(matter, $event)"><FirmDots /></component>
              <component :is="'button'" type="button" class="firm-icon firm-hover" :title="$t('workbench.firm.newChatIn')" :aria-label="$t('workbench.firm.newChatIn')" @click="$emit('new-chat', matter.id)"><FirmGlyph name="plus" /></component>
            </div>
          </div>
          <AwdFold :open="matter.open">
            <span v-if="matter.ready && !matter.total" class="firm-none">{{ $t('workbench.firm.noChats') }}</span>
            <div v-for="chat in matter.shown" :key="chat.conversationId" class="firm-chat-row" :class="{ 'is-menu': menuFor === chat.conversationId }" @contextmenu.prevent="openChatMenu(matter, chat, $event)">
              <div v-if="renaming && renaming.id === chat.conversationId" class="firm-chat is-renaming">
                <span class="firm-chat-mark"></span>
                <component
                  :is="'input'" ref="renameInput" type="text" class="firm-rename" maxlength="60" :value="renaming.title" :aria-label="$t('workbench.conversationRename')"
                  @input="renaming.title = $event.target.value" @blur="finishRename(true)" @keydown.enter="onRenameEnter" @keydown.esc.stop="finishRename(false)" @contextmenu.stop />
              </div>
              <component
                :is="'button'" v-else type="button" :data-chat="chat.conversationId"
                class="firm-chat" :class="{ 'is-active': isCurrent(chat), 'is-beside': isBeside(chat), 'is-unread': chat.state === 'unread', 'is-read': !chat.state }" :aria-current="isCurrent(chat) ? 'page' : null"
                @click="$emit('select-conversation', { projectId: matter.id, conversationId: chat.conversationId })">
                <span class="firm-chat-mark"><Transition name="firm-mark"><span v-if="chat.state && chat.state !== 'stopped'" :key="chat.state" class="firm-mark" :class="'is-' + chat.state"></span></Transition></span>
                <span class="firm-chat-title" dir="auto" :title="chat.title || null">{{ chat.title || $t('workbench.chatMode.newChat') }}</span>
                <span class="firm-chat-side" :class="'is-' + (chat.state || 'idle')">{{ chat.state && chat.state !== 'unread' ? stateLabel(chat.state) : ago(chat.updatedAt) }}</span>
              </component>
              <div v-if="!renaming || renaming.id !== chat.conversationId" class="firm-chat-tools">
                <component
                  :is="'button'" v-if="canSplit && !isCurrent(chat) && !isBeside(chat)" type="button" class="firm-icon firm-hover"
                  :title="$t('workbench.firm.openBeside')" :aria-label="$t('workbench.firm.openBeside')" @click="$emit('open-beside', { projectId: matter.id, projectName: matter.name, conversationId: chat.conversationId, title: chat.title, sourceChannel: chat.sourceChannel })"><FirmGlyph name="splitCols" /></component>
                <component
                  :is="'button'" type="button" class="firm-icon firm-hover firm-chat-more" aria-haspopup="menu" :aria-expanded="menuFor === chat.conversationId ? 'true' : 'false'"
                  :title="$t('workbench.conversationMore')" :aria-label="$t('workbench.conversationMore')" @click="openChatMenu(matter, chat, $event, true)"><FirmDots /></component>
              </div>
            </div>
            <component :is="'button'" v-if="matter.hidden > 0 || matter.all" type="button" class="firm-more" @click="toggleAll(matter)">{{ matter.all ? $t('workbench.firm.showLess') : $t('workbench.firm.showMore', { count: matter.hidden }) }}</component>
          </AwdFold>
        </div>
      </div>
    </section>

    <footer v-if="assistantsAvailable ? aiEntryShown : true" v-show="!assistantsAvailable || canSwitchAi" class="firm-foot">
      <template v-if="assistantsAvailable">
        <AiAccountSwitch @settings="$emit('connect-ai', $event)" @shown="canSwitchAi = $event"><FirmGlyph name="link" /></AiAccountSwitch>
        <component :is="'button'" type="button" class="firm-icon firm-hover" :title="$t('workbench.firm.hideEntry')" :aria-label="$t('workbench.firm.hideEntry')" @click="hideAiEntry"><FirmGlyph name="close" /></component>
      </template>
      <span v-else class="firm-foot-note">{{ $t('workbench.firm.assistantsOnDesktop') }}</span>
    </footer>
    <TabContextMenu ref="chatMenu" @select="onChatMenu" @close="menuFor = null" />
    <TabContextMenu ref="listMenu" @select="key => _onListMenu(key)" @close="menuFor = null" />
    <AssistantCreateDialog v-if="creating" :names="assistantState.items.map(item => item.name)" @close="creating = false" />
  </nav>
</template>

<script>
import { h } from 'vue'
import AwdFold from '@/components/AwdFold.vue'
import AwdLoadingBlock from '@/components/AwdLoadingBlock.vue'
import AwdInlineError from '@/components/AwdInlineError.vue'
import TabContextMenu from '@/components/TabContextMenu.vue'
import AiAccountSwitch from './AiAccountSwitch.vue'
import AssistantAvatar from '@/components/assistants/AssistantAvatar.vue'
import AssistantCreateDialog from '@/components/assistants/AssistantCreateDialog.vue'
import { ICONS } from '@/config/icons.js'
import { getCurrentUser } from '@/utils/auth.js'
import { getMyProjects, getAiConversations, getRecentAiConversations } from '@/services/api.js'
import {
  FIRST_CONVERSATIONS, SEEN_KEY, OPEN_MATTERS_KEY, SHUT_SECTIONS_KEY, ASSISTANT_HEIGHT_KEY, AI_ENTRY_HIDDEN_KEY, ASSISTANT_ORDER_KEY, MATTER_ORDER_KEY,
  agoOf, assistantState, matterAvatar, onlyRows, sortAssistants, sortMatters, searchRows, clampAssistantHeight, conversationState, conversationTitle, firmMatters, isMatterOpen, matterState, mergeRecent, sortConversations, visibleConversations,
} from './firmModel.js'
import { keyHint } from '@/pages/project-overview/firmKeys.js'

const REFRESH_MS = 5000
// 正在看的和还在跑的每拍都取；其余案件隔这么多拍一起取一次
const RECENT_EVERY = 6
// 每个案件先取的条数：正好够判断要不要「还有 n 条」
const RECENT = FIRST_CONVERSATIONS + 1
// 换案件是整页重来：先摆上一页的清单，不空一下再出来。只在内存里，换了人登录不认
let lastPage = null
const owner = () => String(getCurrentUser()?.id ?? '')
// 搜索要对得上没列出来的标题，多取一些
const RECENT_SEARCHING = 200

const FirmGlyph = ({ name }) => h('svg', { class: 'firm-glyph', viewBox: '0 0 24 24', fill: 'none', 'aria-hidden': 'true' },
  ICONS[name].map(d => h('path', { d, stroke: 'currentColor', 'stroke-width': 1.7, 'stroke-linecap': 'round', 'stroke-linejoin': 'round' })))
FirmGlyph.props = ['name']
const FirmDots = () => h('svg', { class: 'firm-glyph', viewBox: '0 0 24 24', fill: 'currentColor', 'aria-hidden': 'true' }, [5, 12, 19].map(cx => h('circle', { cx, cy: 12, r: 1.6 })))

export default {
  name: 'FirmSidebar',
  components: { AiAccountSwitch, AwdFold, AwdLoadingBlock, AwdInlineError, AssistantAvatar, AssistantCreateDialog, TabContextMenu, FirmGlyph, FirmDots },
  inject: { host: { from: 'assistantHost' } },
  props: {
    projectId: { type: [String, Number], default: null },
    currentConversationId: { type: String, default: '' },
    // 并排开着的另外几条对话
    besideIds: { type: Array, default: () => [] },
    canSplit: { type: Boolean, default: false },
    // 正在看的案件的对话清单：它一变就重取，不等下一拍
    conversations: { type: Array, default: () => [] },
    assistantState: { type: Object, required: true },
    assistantsAvailable: { type: Boolean, default: false },
    activeAssistantId: { type: [String, Number], default: null },
  },
  emits: ['open-assistant', 'select-conversation', 'open-beside', 'chat-action', 'new-chat', 'create-matter', 'open-in-workbench', 'connect-ai'],
  data: () => ({
    projects: [], byMatter: {}, assistantsBefore: [], loaded: false, error: null, creating: false,
    shut: {}, choices: {}, showAll: {}, query: '', assistantTalks: {},
    assistantHeight: 0, aiEntryShown: true, canSwitchAi: true, seen: { since: 0, ids: {} }, now: Date.now(),
    menuFor: null, renaming: null, assistantOrder: '', matterOrder: '', only: '', openAssistants: {}, visited: {},
  }),
  computed: {
    keyHints: () => ({ new: keyHint('N'), search: keyHint('K') }),
    assistants() { return this.assistantState.loaded ? this.assistantState.items : this.assistantsBefore },
    matters() { return firmMatters(this.projects) },
    matterRows() {
      const rows = this.matters.map(project => {
        const held = this.byMatter[project.id]
        const total = held ? held.total : 0
        const conversations = sortConversations(held && held.list).map(item => ({
          ...item, title: conversationTitle(item), state: conversationState(item, { currentId: this.isCurrent(item) || this.isBeside(item) ? item.conversationId : null, seen: this.seen }),
        }))
        const all = !!this.showAll[project.id]
        const shown = visibleConversations(conversations, { all, total, currentId: this.currentConversationId })
        return {
          id: project.id, name: project.projectType === 'SCRATCH' ? this.$t('workbench.chatMode.scratchTitle') : project.name, scratch: project.projectType === 'SCRATCH',
          open: isMatterOpen(project.id, { ...this.visited, ...this.choices }, this.projectId), ready: !!held, conversations, total, shown, all, hidden: total - shown.length,
          state: matterState(conversations.map(item => item.state)),
        }
      })
      // 临时项目里没有对话、也不在看它时不占一行
      return rows.filter(row => !row.scratch || row.total || this.same(row.id, this.projectId))
    },
    searching() { return !!this.query.trim() },
    // 搜索时两段都摊开，收着的那段里搜到的也看得见
    assistantsUp() { return this.searching || !this.shut.assistants },
    mattersUp() { return this.searching || !this.shut.matters },
    // 搜索时助理一个都没对上，就整段收走，不留空标题。
    assistantsShown() { return this.assistantsAvailable && (!this.searching || this.assistantRows.length > 0) },
    shownRows() { return searchRows(this.matterRows, this.query) || onlyRows(sortMatters(this.matterRows, this.matterOrder), this.only, this.shownConversationId) },
    assistantRows() {
      const word = this.query.trim().toLocaleLowerCase()
      const rows = this.assistants
        .filter(item => !word || String(item.name).toLocaleLowerCase().includes(word))
        .map(item => {
          const watching = this.same(item.id, this.activeAssistantId)
          const talks = sortConversations(this.assistantTalks[item.homeProjectId]).map(chat => ({
            ...chat, title: conversationTitle(chat), state: conversationState(chat, { currentId: watching ? chat.conversationId : null, seen: this.seen }),
          }))
          return { ...item, talks, last: talks[0] || null, state: assistantState(item, talks.map(chat => chat.state)), unread: talks.some(chat => chat.state === 'unread'), open: !!this.openAssistants[item.id] && talks.length > 0 }
        })
      return sortAssistants(rows, this.assistantOrder)
    },
    assistantHomes() { return this.assistants.map(item => item.homeProjectId).filter(id => id != null) },
    /** 中间正显示助理时，案件的对话都不算正在看 */
    shownConversationId() { return this.activeAssistantId == null ? this.currentConversationId : '' },
    assistantStyle() { return this.assistantsUp && this.mattersUp && this.assistantHeight ? { height: this.assistantHeight + 'px', maxHeight: 'none' } : null },
  },
  watch: {
    projects: 'remember', byMatter: 'remember', assistantTalks: 'remember', assistants: 'remember', visited: 'remember',
    conversations(list) {
      if (this.projectId != null) this.keep(this.projectId, list.map(item => ({ ...item })))
    },
    shownConversationId: { immediate: true, handler() { this.markSeen() } },
    besideIds() { this.markSeen() },
    projectId() { this.visit(); this.loadMatters() },
    activeAssistantId() { this.markAssistantSeen() },
    searching(on) { if (on) this.loadRecent() },
    assistantHomes: { immediate: true, handler(now, before) { if (String(now) !== String(before)) this.loadAssistantTalks() } },
  },
  created() {
    if (lastPage && lastPage.owner === owner()) Object.assign(this, lastPage.shown)
    this.visit()
    this.choices = uni.getStorageSync(OPEN_MATTERS_KEY) || {}
    this.shut = uni.getStorageSync(SHUT_SECTIONS_KEY) || {}
    this.assistantHeight = Number(uni.getStorageSync(ASSISTANT_HEIGHT_KEY)) || 0
    this.assistantOrder = uni.getStorageSync(ASSISTANT_ORDER_KEY) || ''
    this.matterOrder = uni.getStorageSync(MATTER_ORDER_KEY) || ''
    this.aiEntryShown = !uni.getStorageSync(AI_ENTRY_HIDDEN_KEY)
    const seen = uni.getStorageSync(SEEN_KEY)
    // 头一次用：以前的对话都当看过，不一打开就满屏圆点
    this.seen = seen && seen.since ? seen : { since: Date.now(), ids: {} }
    if (!seen || !seen.since) uni.setStorageSync(SEEN_KEY, this.seen)
    this.markSeen()
    this.loadMatters()
  },
  mounted() { this._timer = setInterval(() => this.refresh(), REFRESH_MS) },
  beforeUnmount() { clearInterval(this._timer); this._endSplit?.() },
  methods: {
    matterAvatar,
    remember() {
      if (this.loaded) lastPage = { owner: owner(), shown: { loaded: true, projects: this.projects, byMatter: this.byMatter, assistantTalks: this.assistantTalks, assistantsBefore: this.assistants, visited: this.visited } }
    },
    /** 看过的案件换走后照旧展开，免得列表往上跳。只在这次打开软件期间算数，日子久了不会越展越长 */
    visit() { if (this.projectId != null) this.visited = { ...this.visited, [this.projectId]: true } },
    same: (a, b) => a != null && b != null && String(a) === String(b),
    isCurrent(chat) { return this.same(chat.conversationId, this.shownConversationId || null) },
    isBeside(chat) { return this.activeAssistantId == null && this.besideIds.includes(String(chat.conversationId)) },
    stateLabel(state) { return this.$t('workbench.firm.state.' + state) },
    ago(value) { const ago = agoOf(value, this.now); return ago ? this.$t('chat.' + ago.key, { n: ago.n }) : '' },
    /** 正在做的那件事最先说，其次等你决定，再次是最后一句话 */
    /** 等你决定的先说，再是正在做的那一步，都没有就是它最后说的一句 */
    assistantLine(item) {
      if (item.state === 'waiting' || item.state === 'error') return this.stateLabel(item.state)
      const doing = item.talks.find(chat => chat.state === 'running')
      if (doing && doing.runStep) return doing.runStep
      if (doing && doing.title) return this.$t('workbench.firm.assistantDoing', { title: doing.title })
      if (item.runningCount > 0) return this.$t('workbench.firm.assistantRunning', { count: item.runningCount }, item.runningCount)
      const said = item.last && conversationTitle({ title: item.last.lastMessage || item.last.title })
      if (said) return said
      return item.matterCount > 0 ? this.$t('workbench.firm.assistantMatters', { count: item.matterCount }, item.matterCount) : ''
    },
    /** 数字点下去直接到那件事：在对话里等的去那条对话，其余去「待你决定」 */
    openPending(item) {
      const chat = item.talks.find(one => one.state === 'waiting')
      this.$emit('open-assistant', item.id, chat ? { conversationId: chat.conversationId } : { page: 'decisions' })
    },
    toggleAssistant(item) { this.openAssistants = { ...this.openAssistants, [item.id]: !item.open } },
    focusSearch() {
      const input = this.$refs.searchInput?.$el || this.$refs.searchInput
      input?.focus()
      input?.select?.()
    },
    /** 左栏现在露着的助理和对话，按所见次序连成一串 */
    stops() {
      const assistants = this.assistantsShown && this.assistantsUp ? this.assistantRows : []
      const chats = this.mattersUp ? this.shownRows.filter(row => row.open).flatMap(row => row.shown.map(chat => ({ row, chat }))) : []
      return [
        ...assistants.map(item => ({ current: this.same(item.id, this.activeAssistantId), mark: `[data-assistant="${item.id}"]`, open: () => this.$emit('open-assistant', item.id) })),
        ...chats.map(({ row, chat }) => ({ current: this.isCurrent(chat), mark: `[data-chat="${chat.conversationId}"]`, open: () => this.$emit('select-conversation', { projectId: row.id, conversationId: chat.conversationId }) })),
      ]
    },
    goTo(stop) {
      stop.open()
      this.$nextTick(() => this.$refs.root?.querySelector(stop.mark)?.scrollIntoView({ block: 'nearest' }))
    },
    /** 上一条、下一条；正在看的没列出来时从头或从尾开始，到头了绕回去 */
    step(delta) {
      const stops = this.stops()
      const at = stops.findIndex(stop => stop.current)
      const next = stops.at(at < 0 ? (delta > 0 ? 0 : -1) : (at + delta) % stops.length)
      if (next && !next.current) this.goTo(next)
    },
    /** 搜索时回车打开第一条；输入法选字的回车不算 */
    openFirst(event) {
      const first = !event.isComposing && this.searching && this.stops()[0]
      if (first) this.goTo(first)
    },
    async loadMatters() {
      try {
        const res = await getMyProjects()
        this.projects = Array.isArray(res) ? res : (res?.data || [])
        this.loaded = true
        this.error = null
        await this.loadAllConversations()
      } catch (error) { this.error = error }
    },
    /** 正在看的案件和点开了「还有 n 条」的案件要全部，其余只要最近几条 */
    wholeMatters() { return this.matters.map(item => item.id).filter(id => this.same(id, this.projectId) || this.showAll[id]) },
    loadAllConversations() { return Promise.all([this.loadRecent(), ...this.wholeMatters().map(id => this.loadConversations(id))]) },
    loadBusy() {
      const busy = this.matterRows.filter(row => row.conversations.some(chat => chat.state === 'running')).map(row => row.id)
      return Promise.all([...new Set([...this.wholeMatters(), ...busy])].map(id => this.loadConversations(id)))
    },
    async loadRecent() {
      const turn = this._recentTurn = (this._recentTurn || 0) + 1
      try {
        const recent = await getRecentAiConversations(this.searching ? RECENT_SEARCHING : RECENT)
        // 后发的已经在路上：以后发的为准
        if (turn === this._recentTurn) this.byMatter = mergeRecent(this.byMatter, recent, this.matters.map(item => item.id), this.wholeMatters())
      } catch { /* 留着上一次的，下一拍再取 */ }
    },
    /** 助理最近一次说了什么、什么时候 */
    async loadAssistantTalks() {
      const got = await Promise.all(this.assistantHomes.map(id => getAiConversations(id).then(list => [id, list || []], () => null)))
      this.assistantTalks = { ...this.assistantTalks, ...Object.fromEntries(got.filter(Boolean)) }
      this.markAssistantSeen()
    },
    async loadConversations(id) {
      const turns = this._turns = this._turns || {}
      const turn = turns[id] = (turns[id] || 0) + 1
      try {
        const list = await getAiConversations(id) || []
        if (turn === turns[id]) this.keep(id, list)
      } catch { /* 留着上一次的，下一拍再取 */ }
    },
    /** 改名、置顶、删除之后：改之前发出去的请求不再作数，免得旧样子闪回来 */
    reloadConversations(id) {
      this._recentTurn = (this._recentTurn || 0) + 1
      return this.loadConversations(id)
    },

    // ---- 段标题和案件的菜单 ----
    openListMenu(key, label, event, actions, run) {
      this._onListMenu = run
      this.$refs.listMenu.open({ x: event.clientX, y: event.clientY, anchor: event.currentTarget, label, actions })
      this.menuFor = key
    },
    openAssistantOptions(event) {
      this.openListMenu('assistants', this.$t('workbench.firm.assistantOptions'), event, [
        { key: '', label: this.$t('workbench.firm.orderAdded'), checked: !this.assistantOrder },
        { key: 'needs', label: this.$t('workbench.firm.orderNeeds'), checked: this.assistantOrder === 'needs' },
      ], key => { this.assistantOrder = key; uni.setStorageSync(ASSISTANT_ORDER_KEY, key) })
    },
    openMatterOptions(event) {
      const orders = { added: ['', 'orderAdded'], recent: ['recent', 'orderRecent'], name: ['name', 'orderName'] }
      this.openListMenu('matters', this.$t('workbench.firm.matterOptions'), event, [
        ...Object.entries(orders).map(([key, [order, label]]) => ({ key, label: this.$t('workbench.firm.' + label), checked: this.matterOrder === order })),
        { key: 'waiting', label: this.$t('workbench.firm.onlyWaiting'), checked: this.only === 'waiting', divided: true },
        { key: 'unread', label: this.$t('workbench.firm.onlyUnread'), checked: this.only === 'unread' },
      ], key => {
        if (!orders[key]) { this.only = this.only === key ? '' : key; return }
        this.matterOrder = orders[key][0]
        uni.setStorageSync(MATTER_ORDER_KEY, this.matterOrder)
      })
    },
    openMatterMenu(matter, event) {
      const unread = matter.conversations.filter(chat => chat.state === 'unread').map(chat => chat.conversationId)
      this.openListMenu('matter-' + matter.id, matter.name, event, [
        { key: 'workbench', label: this.$t('workbench.firm.openInWorkbench') },
        { key: 'others', label: this.$t('workbench.firm.shutOthers') },
        ...(unread.length ? [{ key: 'seen', label: this.$t('workbench.firm.markAllSeen') }] : []),
      ], key => {
        if (key === 'workbench') return this.$emit('open-in-workbench', matter.id)
        if (key === 'seen') return this.noteSeen(unread)
        this.choices = Object.fromEntries(this.matterRows.map(row => [String(row.id), row.id === matter.id && row.open]))
        uni.setStorageSync(OPEN_MATTERS_KEY, this.choices)
      })
    },

    // ---- 对话的「⋯」和右键 ----
    openChatMenu(matter, chat, event, byButton = false) {
      if (this.renaming) return
      this._menuChat = { projectId: matter.id, chat }
      this.$refs.chatMenu.open({
        x: event.clientX, y: event.clientY, anchor: byButton ? event.currentTarget : null, label: chat.title || this.$t('workbench.chatMode.newChat'),
        actions: [
          { key: 'rename', label: this.$t('workbench.conversationRename') },
          { key: 'pin', label: this.$t(chat.pinned ? 'workbench.conversationUnpin' : 'workbench.conversationPin') },
          { key: 'delete', label: this.$t('workbench.conversationDelete'), danger: true },
        ],
      })
      this.menuFor = chat.conversationId
    },
    onChatMenu(action) {
      const { projectId, chat } = this._menuChat
      if (action !== 'rename') return this.$emit('chat-action', { action, projectId, chat })
      this.renaming = { id: chat.conversationId, title: chat.title, projectId, chat }
      this.$nextTick(() => { const input = [].concat(this.$refs.renameInput)[0]; input?.focus(); input?.select() })
    },
    onRenameEnter(event) {
      // 输入法选字时的回车不算
      if (event.isComposing || event.keyCode === 229) return
      event.preventDefault()
      this.finishRename(true)
    },
    /** 回车、点到别处都算改好；Esc 不改。收起输入框时还会再来一次失焦，那次已经没有 renaming 了 */
    finishRename(save) {
      const { id, title, projectId, chat } = this.renaming || {}
      if (!id) return
      const byKey = document.activeElement?.classList.contains('firm-rename')
      this.renaming = null
      if (byKey) this.$nextTick(() => this.rootElement().querySelector(`[data-chat="${CSS.escape(id)}"]`)?.focus({ preventScroll: true }))
      const next = title.trim()
      if (!save || !next || next === chat.title) return
      const held = this.byMatter[projectId]
      if (held) this.byMatter = { ...this.byMatter, [projectId]: { ...held, list: held.list.map(item => item.conversationId === id ? { ...item, title: next } : item) } }
      this.$emit('chat-action', { action: 'rename', projectId, chat, title: next })
    },
    keep(id, list) {
      this.byMatter = { ...this.byMatter, [id]: { total: list.length, list } }
      if (this.same(id, this.projectId)) this.markSeen()
    },
    /** 窗口看得见才取 */
    async refresh() {
      // 正在改名：清单重排会让输入框失去焦点，等改完再取
      if (document.hidden || this._refreshing || this.renaming) return
      this._refreshing = true
      this.now = Date.now()
      try {
        this._beat = (this._beat || 0) + 1
        await Promise.all([this.loadAssistantTalks(), this._beat % RECENT_EVERY ? this.loadBusy() : this.loadAllConversations()])
      } finally { this._refreshing = false }
    },
    markSeen() {
      const ids = this.activeAssistantId == null ? [this.currentConversationId, ...this.besideIds].filter(Boolean) : []
      this.noteSeen(ids)
    },
    /** 正看着一位助理：它的新结果都算看过 */
    markAssistantSeen() {
      const item = this.activeAssistantId != null && this.assistantState.items.find(one => this.same(one.id, this.activeAssistantId))
      if (item) this.noteSeen((this.assistantTalks[item.homeProjectId] || []).filter(chat => conversationState(chat, { seen: this.seen }) === 'unread').map(chat => chat.conversationId))
    },
    noteSeen(ids) {
      if (!ids.length) return
      this.seen = { ...this.seen, ids: { ...this.seen.ids, ...Object.fromEntries(ids.map(id => [id, Date.now()])) } }
      uni.setStorageSync(SEEN_KEY, this.seen)
    },
    /** Alt + 点击：全部一起展开或收起 */
    toggleMatter(matter, event) {
      const open = !matter.open
      const targets = event && event.altKey ? this.matterRows : [matter]
      this.choices = { ...this.choices, ...Object.fromEntries(targets.map(item => [String(item.id), open])) }
      uni.setStorageSync(OPEN_MATTERS_KEY, this.choices)
      if (open) targets.filter(item => !item.ready).forEach(item => this.loadConversations(item.id))
    },
    toggleAll(matter) {
      this.showAll[matter.id] = !matter.all
      if (!matter.all) this.loadConversations(matter.id)
    },
    hideAiEntry() {
      this.aiEntryShown = false
      uni.setStorageSync(AI_ENTRY_HIDDEN_KEY, true)
    },
    /** 整段收放：两段的高度一起走，收着的那段到最后一刻才隐去；中途再点，从当时的高度接着走 */
    async toggleSection(key) {
      if (this.searching) return
      const sections = [...(this.rootElement()?.querySelectorAll('.firm-section') || [])]
      const before = sections.map(section => section.offsetHeight)
      this._folds?.forEach(fold => fold.cancel())
      this._folds = []
      this.shut = { ...this.shut, [key]: !this.shut[key] }
      uni.setStorageSync(SHUT_SECTIONS_KEY, this.shut)
      if (!sections.length || window.matchMedia('(prefers-reduced-motion: reduce)').matches) return
      await this.$nextTick()
      const time = { duration: 180, easing: 'cubic-bezier(.16, 1, .3, 1)' }
      sections.forEach((section, index) => {
        const after = section.offsetHeight
        if (after === before[index]) return
        const at = height => ({ height: height + 'px', maxHeight: 'none', flex: 'none', overflow: 'hidden' })
        this._folds.push(section.animate([at(before[index]), at(after)], time))
        const list = section.querySelector('.firm-scroll')
        if (list) this._folds.push(list.animate({ display: ['block', 'block'], overflow: ['hidden', 'hidden'] }, time))
      })
    },
    rootElement() { const root = this.$refs.root; return root && (root.$el || root) },
    setAssistantHeight(height) {
      this.assistantHeight = height ? clampAssistantHeight(height, this.rootElement().clientHeight) : 0
      uni.setStorageSync(ASSISTANT_HEIGHT_KEY, this.assistantHeight)
    },
    currentAssistantHeight() { return this.rootElement().querySelector('.firm-assistants').offsetHeight },
    startSplit(event) {
      event.preventDefault()
      const from = event.clientY
      const height = this.currentAssistantHeight()
      const move = e => this.setAssistantHeight(height + e.clientY - from)
      this._endSplit = () => { window.removeEventListener('pointermove', move); window.removeEventListener('pointerup', this._endSplit); this._endSplit = null }
      window.addEventListener('pointermove', move)
      window.addEventListener('pointerup', this._endSplit)
    },
    onSplitKey(event) {
      const step = { ArrowUp: -8, ArrowDown: 8 }[event.key]
      if (!step) return
      event.preventDefault()
      this.setAssistantHeight(this.currentAssistantHeight() + step)
    },
  },
}
</script>

<style scoped>
.firm-side { flex: none; display: flex; flex-direction: column; width: 280px; min-height: 0; box-sizing: border-box; background: var(--awd-bg); border-inline-end: 1px solid var(--awd-border-subtle); color: var(--awd-text); font-size: var(--awd-font-size-body); user-select: none; }
.firm-side :where([type='button']) { margin: 0; padding: 0; border: 0; background: transparent; color: inherit; font: inherit; text-align: start; line-height: 1.4; cursor: pointer; }
.firm-side :where([type='button'])::after { border: 0; }
.firm-side :where([type='button']):focus-visible { outline: var(--awd-focus-width) solid var(--awd-accent-text); outline-offset: -2px; }

.firm-section { display: flex; flex-direction: column; min-height: 0; }
.firm-assistants { flex: none; max-height: 40%; }
.firm-matters { flex: 1 1 0; }
.firm-section.is-shut { flex: none; height: auto; }
.firm-scroll { flex: 1 1 auto; min-height: 0; overflow-y: auto; padding: 0 8px 8px; }

.firm-top { flex: none; display: flex; align-items: center; gap: 2px; padding: 8px 8px 4px; }
.firm-search { flex: 1; min-width: 0; display: flex; align-items: center; gap: 8px; height: 30px; margin-inline-end: 4px; padding-inline: 8px; box-sizing: border-box; border: 1px solid var(--awd-border-subtle); border-radius: var(--awd-radius-md); background: var(--awd-surface); color: var(--awd-text-3); cursor: text; transition: border-color var(--awd-motion-fast) ease; }
.firm-search:focus-within { border-color: var(--awd-accent); }
.firm-search-input { flex: 1; min-width: 0; width: 0; height: 100%; padding: 0; border: 0; outline: none; background: transparent; color: var(--awd-text); font: inherit; font-size: var(--awd-panel-fs); }
.firm-search-input::placeholder { color: var(--awd-text-3); }
.firm-head { flex: none; display: flex; align-items: center; gap: 2px; height: 32px; padding-inline: 16px 8px; }
.firm-head-toggle { flex: 1; display: flex; align-items: center; gap: 4px; height: 100%; min-width: 0; color: var(--awd-text-2); font-size: var(--awd-panel-fs); font-weight: 600; }
.firm-head-toggle:hover { color: var(--awd-text); }
.firm-head .firm-chevron { opacity: 0; transition: opacity var(--awd-motion-fast) ease, transform 180ms cubic-bezier(.16, 1, .3, 1); }
.firm-head:hover .firm-chevron, .firm-head-toggle:focus-visible .firm-chevron, .is-shut .firm-chevron { opacity: 1; }

.firm-glyph { flex: none; width: 15px; height: 15px; }
.firm-icon { flex: none; display: grid; place-items: center; width: 26px; height: 26px; border-radius: var(--awd-radius-md); color: var(--awd-text-2); transition: background-color var(--awd-motion-fast) ease, opacity var(--awd-motion-fast) ease; }
.firm-icon:hover { background: var(--awd-surface-3); color: var(--awd-text); }
.firm-chevron { width: 12px; height: 12px; color: var(--awd-text-3); transition: transform 180ms cubic-bezier(.16, 1, .3, 1); }
.firm-chevron.open { transform: rotate(90deg); }
[dir='rtl'] .firm-chevron:not(.open) { transform: rotate(180deg); }

.firm-assistant { position: relative; border-radius: var(--awd-radius-md); transition: background-color var(--awd-motion-fast) ease; }
.firm-assistant-main { display: flex; align-items: center; gap: 10px; width: 100%; min-height: 48px; padding: 6px 8px; border-radius: inherit; box-sizing: border-box; }
.firm-assistant:hover, .firm-chat:hover, .firm-matter-head:hover { background: var(--awd-surface-2); }
.firm-assistant.is-active, .firm-chat.is-active { background: var(--awd-accent-wash); }
/* 头像右下角挖出一圈，标记嵌在里面，行底色怎么变都干净 */
.firm-assistant-face { --at: calc(100% - 4px); position: relative; flex: none; display: grid; }
[dir='rtl'] .firm-assistant-face { --at: 4px; }
.firm-assistant-face :deep(.ast-avatar) { border-radius: var(--awd-radius-md); }
.firm-assistant-face[class*='has-'] :deep(.ast-avatar) { -webkit-mask-image: radial-gradient(circle at var(--at) calc(100% - 4px), transparent 7px, #000 7.5px); mask-image: radial-gradient(circle at var(--at) calc(100% - 4px), transparent 7px, #000 7.5px); }
.firm-badge { position: absolute; inset-inline-end: -1px; bottom: -1px; width: 10px; height: 10px; border-radius: 50%; box-sizing: border-box; background: var(--awd-gold-line); }
.firm-badge.is-error { background: var(--awd-danger); }
.firm-badge.is-running { background: transparent; border: 1.5px solid var(--awd-border); border-top-color: var(--awd-accent); animation: firm-spin .9s linear infinite; }
.firm-assistant-text { flex: 1; min-width: 0; display: flex; flex-direction: column; gap: 1px; }
.firm-line-row { display: flex; align-items: center; gap: 8px; min-width: 0; min-height: 18px; }
.firm-line-row > :first-child { flex: 1; min-width: 0; }
.firm-assistant-time { flex: none; color: var(--awd-text-3); font-size: var(--awd-panel-fs-meta); }
.firm-assistant-name, .firm-assistant-line, .firm-matter-name { text-align: -webkit-match-parent; text-align: match-parent; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.firm-assistant-name { font-weight: 500; }
.firm-assistant-line { color: var(--awd-text-2); font-size: var(--awd-panel-fs); }
.firm-assistant.is-unread .firm-assistant-name { font-weight: 600; }
.firm-assistant.is-unread .firm-assistant-line { color: var(--awd-text); }
.firm-side .firm-count { position: absolute; inset-inline-end: 8px; top: 7px; min-width: 18px; padding: 0 5px; box-sizing: border-box; border-radius: 9px; background: var(--awd-accent); color: var(--awd-text-on-accent); font-size: 11px; font-weight: 600; line-height: 18px; text-align: center; font-variant-numeric: tabular-nums; }
.firm-assistant:has(.firm-count) .firm-line-row:first-child { padding-inline-end: 32px; }
/* 一直露着：只在悬停时出现，就看不出这一行能点开 */
.firm-assistant-fold { position: absolute; inset-inline-end: 5px; bottom: 3px; width: 22px; height: 22px; }
.firm-assistant-group { display: block; }
.firm-assistant.has-chats .firm-line-row:nth-child(2) { padding-inline-end: 22px; }
.firm-chat.is-assistant { padding-inline-start: 32px; }

.firm-split { flex: none; position: relative; height: 1px; margin: 0; background: var(--awd-border-subtle); cursor: row-resize; touch-action: none; }
.firm-split::before { content: ''; position: absolute; inset: -4px 0; z-index: 3; }
.firm-split:hover, .firm-split:focus-visible { background: var(--awd-accent); outline: none; }

.firm-matter + .firm-matter { margin-top: 2px; }
.firm-matter-head { position: sticky; top: 0; z-index: 2; display: flex; align-items: center; height: 28px; border-radius: var(--awd-radius-md); background: var(--awd-bg); }
.firm-matter-toggle { flex: 1; min-width: 0; height: 100%; display: flex; align-items: center; gap: 6px; padding-inline: 6px 8px; }
.firm-matter-name { flex: 0 1 auto; min-width: 0; font-weight: 600; }
.firm-gap { flex: 1; }
.firm-tile { border-radius: var(--awd-radius-sm); }
.firm-matter-count { color: var(--awd-text-3); font-size: var(--awd-panel-fs-meta); font-variant-numeric: tabular-nums; }
.firm-hover { opacity: 0; }
.firm-head:hover .firm-hover, .firm-hover.is-on, .firm-matter-head:is(:hover, .is-menu) .firm-hover, .firm-chat-row:hover .firm-hover, .firm-foot:hover .firm-hover, .firm-hover:focus-visible { opacity: 1; }
.firm-icon.is-on { color: var(--awd-accent-text); }
.firm-matter-tools { position: absolute; inset-inline-end: 4px; display: flex; }
.firm-matter-tools .firm-icon { width: 24px; height: 24px; }
/* 悬停时两个按钮占的就是计数那块地方，名字再让出一点 */
.firm-matter-head:is(:hover, .is-menu, :has(.firm-hover:focus-visible)) .firm-matter-toggle { padding-inline-end: 56px; }
.firm-matter-head:is(:hover, .is-menu, :has(.firm-hover:focus-visible)) :is(.firm-matter-toggle > .firm-mark, .firm-matter-count) { display: none; }

.firm-chat { display: flex; align-items: flex-start; gap: 6px; width: 100%; padding-block: 6px; padding-inline: 8px; border-radius: var(--awd-radius-md); box-sizing: border-box; transition: background-color var(--awd-motion-fast) ease; }
.firm-chat-row { position: relative; margin-inline-start: 10px; }
.firm-chat-tools { position: absolute; inset-inline-end: 4px; top: 3px; display: flex; }
.firm-chat-tools .firm-icon { width: 24px; height: 24px; }
/* 工具出现时占的就是时间那块地方，两个时标题再让一点 */
.firm-chat-row:is(:hover, .is-menu, :has(.firm-hover:focus-visible)) .firm-chat-side { opacity: 0; }
.firm-chat-row:is(:hover, .is-menu, :has(.firm-hover:focus-visible)):has(.firm-hover + .firm-hover) .firm-chat-side { min-width: 42px; }
.firm-chat-row.is-menu .firm-hover { opacity: 1; }
.firm-chat-row.is-menu .firm-chat:not(.is-active) { background: var(--awd-surface-2); }
.firm-chat.is-renaming { padding-block: 2px; padding-inline-end: 4px; align-items: center; }
.firm-chat.is-renaming:hover { background: transparent; }
.firm-rename { flex: 1; min-width: 0; width: 0; height: 26px; margin-inline-start: -7px; padding: 0 6px; box-sizing: border-box; border: 1px solid var(--awd-accent); border-radius: var(--awd-radius-sm); outline: none; background: var(--awd-surface); color: var(--awd-text); font: inherit; user-select: text; }
.firm-chat.is-beside { background: var(--awd-surface-2); }
.firm-chat-mark { flex: none; display: grid; place-items: center; width: 12px; height: 18px; }
.firm-chat-title { flex: 1; min-width: 0; text-align: -webkit-match-parent; text-align: match-parent; display: -webkit-box; -webkit-box-orient: vertical; -webkit-line-clamp: 2; overflow: hidden; overflow-wrap: anywhere; line-height: 18px; }
.firm-chat.is-unread .firm-chat-title { font-weight: 600; }
.firm-chat.is-read:not(:hover, .is-active) .firm-chat-title { color: color-mix(in srgb, var(--awd-text) 80%, transparent); }
.firm-chat-side { flex: none; color: var(--awd-text-3); font-size: var(--awd-panel-fs-meta); line-height: 18px; white-space: nowrap; }
.firm-chat-side.is-waiting { color: var(--awd-gold-text); }
.firm-chat-side.is-error { color: var(--awd-danger-text); }
.firm-chat-side.is-running { color: var(--awd-accent-text); }

.firm-mark { flex: none; box-sizing: border-box; width: 7px; height: 7px; border-radius: 50%; background: var(--awd-accent); }
.firm-mark.is-waiting { background: var(--awd-gold-line); }
.firm-mark.is-error { background: var(--awd-danger); }
.firm-mark.is-paused { background: transparent; border: 1.5px solid var(--awd-text-3); }
.firm-mark.is-running { width: 11px; height: 11px; background: transparent; border: 1.5px solid var(--awd-border); border-top-color: var(--awd-accent); animation: firm-spin .9s linear infinite; }
@keyframes firm-spin { to { transform: rotate(360deg); } }
.firm-mark-enter-active { transition: opacity 150ms ease-out; }
.firm-mark-enter-from { opacity: 0; }

.firm-none, .firm-more { display: block; padding: 5px 8px; padding-inline-start: 36px; color: var(--awd-text-3); font-size: var(--awd-panel-fs); }
.firm-more:hover { color: var(--awd-text); }
.firm-invite { display: block; width: 100%; padding: 8px; border-radius: var(--awd-radius-md); box-sizing: border-box; color: var(--awd-text-2); }
.firm-invite:hover { background: var(--awd-surface-2); color: var(--awd-text); }

.firm-foot { flex: none; margin-top: auto; display: flex; align-items: center; height: 40px; padding-inline: 8px; border-top: 1px solid var(--awd-border-subtle); }
.firm-foot-note { padding-inline: 8px; color: var(--awd-text-3); font-size: var(--awd-panel-fs-meta); }

@media (prefers-reduced-motion: reduce) {
  .firm-mark.is-running, .firm-badge.is-running { animation-duration: 3s; }
  .firm-chevron, .firm-mark-enter-active { transition: none !important; }
}
</style>
