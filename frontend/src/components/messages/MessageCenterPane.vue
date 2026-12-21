<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<template>
  <section class="message-center" :aria-label="$t('messageCenter.title')">
    <header class="center-heading">
      <div class="center-heading-copy"><h2>{{ $t('messageCenter.title') }}</h2></div>
      <button class="refresh-button" :disabled="loading" @click="refresh()">
        <svg :class="{ spinning: loading }" viewBox="0 0 24 24" aria-hidden="true"><path d="M20 7v5h-5M4 17v-5h5M6.1 7a7 7 0 0 1 11.5-1L20 9M4 15l2.4 3A7 7 0 0 0 17.9 17" /></svg>
        <span>{{ $t(loading ? 'messageCenter.loading' : 'messageCenter.refresh') }}</span>
      </button>
    </header>
    <div v-if="error" class="center-error" role="alert"><span>{{ error }}</span><button @click="refresh()">{{ $t('messageCenter.retry') }}</button><button v-if="accountRequired" @click="connectAccount">{{ $t('messageCenter.login') }}</button></div>
    <p v-if="cloudQuiet && !error" class="center-hint cloud-quiet" role="status"><span>{{ $t('messageCenter.cloudNotConnected') }}</span><button class="text-button" :disabled="loading" @click="refresh()">{{ $t('messageCenter.retry') }}</button></p>
    <p v-if="unavailableSources.length" class="center-hint source-warning" role="status">{{ $t('messageCenter.sourcesUnavailable') }}</p>
    <div class="center-body" :class="{ 'has-selection': !!(selectedConversation || selectedNotice) }">
      <aside class="center-list" :aria-label="$t('messageCenter.title')">
        <div class="center-tabs" role="tablist" :aria-label="$t('messageCenter.title')">
          <button v-for="tab in categories" :key="tab.key" role="tab" :aria-selected="category === tab.key" @click="changeCategory(tab.key)">{{ $t('messageCenter.' + tab.key) }}<span v-if="tab.count" class="category-count">{{ tab.count > 99 ? '99+' : tab.count }}</span></button>
        </div>
        <div class="list-filters">
          <label class="project-filter"><span class="visually-hidden">{{ $t('messageCenter.projectFilter') }}</span><select v-model="projectKey" @change="changeProject"><option value="">{{ $t('messageCenter.allProjects') }}</option><option v-for="project in projects" :key="project.key" :value="project.key">{{ project.name }}</option></select><svg class="project-filter-chevron" viewBox="0 0 16 16" aria-hidden="true"><path d="M4.5 6.5 8 10l3.5-3.5" /></svg></label>
          <div class="search-field"><svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="10.5" cy="10.5" r="6.5" /><path d="m16 16 4 4" /></svg><input v-model="search" class="center-search" type="search" :placeholder="$t('messageCenter.search')" :aria-label="$t('messageCenter.search')" /></div>
        </div>
        <div v-if="category === 'conversations' && !clientWithoutIm" class="list-actions"><button v-if="currentProjectId" :disabled="creating" @click="openProjectGroup">{{ $t('messageCenter.projectGroup') }}</button><button @click="form = 'create'">{{ $t('messageCenter.newChat') }}</button><button @click="form = 'join'">{{ $t('messageCenter.joinChat') }}</button></div>
        <form v-if="form" class="create-form"><select v-if="form === 'create'" v-model="formType" :aria-label="$t('messageCenter.chatType')"><option value="DIRECT">{{ $t('messageCenter.direct') }}</option><option value="GROUP">{{ $t('messageCenter.group') }}</option></select><input v-model="formValue" :aria-label="$t(form === 'create' ? 'messageCenter.titleLabel' : 'messageCenter.inviteLabel')" :placeholder="$t(form === 'create' ? 'messageCenter.titleLabel' : 'messageCenter.inviteLabel')" maxlength="120" required @confirm="createConversation" /><button type="button" :disabled="creating || !formValue.trim()" @click="createConversation">{{ $t(form === 'create' ? 'messageCenter.create' : 'messageCenter.join') }}</button><button type="button" @click="form = ''">{{ $t('messageCenter.cancel') }}</button></form>
        <p v-if="loading && !items.length" class="list-loading" role="status">{{ $t('messageCenter.loading') }}</p>
        <div class="list-scroll">
          <template v-if="category === 'conversations'">
            <div v-if="availableAgents.length" class="scope-agents"><small>{{ $t('messageCenter.assistants') }}</small><button v-for="agent in availableAgents" :key="agent.scopeKey" :disabled="creating" @click="openAgent(agent)"><svg class="agent-avatar" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M12 3v3m-6 0h12a3 3 0 0 1 3 3v9H3V9a3 3 0 0 1 3-3Zm2 5h.01M16 11h.01M8 15h8M1 11v4m22-4v4" /></svg><span>{{ agent.title || agent.name }}</span><small>{{ $t('messageCenter.' + agent.scope) }}</small></button></div>
            <p v-if="projectReason && projectReason !== error && !clientWithoutIm" class="center-hint">{{ projectReason }}</p>
          </template>
          <button v-for="item in items" :key="itemKey(item)" class="inbox-row" :class="{ selected: selection === itemKey(item), unread: category === 'conversations' ? item.unreadCount > 0 : !isNoticeRead(item) }" :aria-current="selection === itemKey(item) ? 'true' : undefined" @click="selectItem(item)">
            <span class="row-icon" :class="{ 'is-pending': item.actionState === 'pending' && !isFailedAssignmentNotice(item), 'is-failed': isFailedAssignmentNotice(item) }" aria-hidden="true"><svg viewBox="0 0 24 24"><path v-if="item.agent" d="M12 3v3m-6 0h12a3 3 0 0 1 3 3v9H3V9a3 3 0 0 1 3-3Zm2 5h.01M16 11h.01M8 15h8M1 11v4m22-4v4" /><path v-else-if="category === 'conversations'" d="M20 11.5a7.5 7.5 0 0 1-7.5 7.5H5l-3 3V11.5a9 9 0 1 1 18 0Z" /><path v-else-if="isFailedAssignmentNotice(item)" d="M12 3 2 20h20L12 3Zm0 6v5m0 3h.01" /><path v-else-if="item.actionState === 'pending'" d="M8 4H5v17h14V4h-3M8 2h8v5H8zM8 14l3 3 5-6" /><path v-else d="M14 2H5v20h14V7l-5-5Zm0 0v6h5M8 12h8M8 16h6" /></svg></span>
            <span class="row-content">
              <span class="row-title"><span class="row-title-text">{{ item.title }}<template v-if="item.historicalDiscussion"> · {{ $t('messageCenter.historicalDiscussion') }}</template></span><span v-if="category === 'conversations' && item.unreadCount" class="unread-count">{{ item.unreadCount > 99 ? '99+' : item.unreadCount }}</span><span v-else-if="category !== 'conversations' && !isNoticeRead(item)" class="unread-dot" :aria-label="$t('messageCenter.unread')"></span></span>
              <span v-if="category === 'conversations' ? item.lastMessage : noticePreview(item)" class="row-preview">{{ category === 'conversations' ? (item.lastMessage?.text || item.lastMessage || '') : noticePreview(item) }}</span>
              <span class="row-meta"><span :title="item.projectName || item.sourceName || ''"><span class="row-meta-head">{{ metaLabelParts(item).head }}</span><span v-if="metaLabelParts(item).tail" class="row-meta-tail">{{ metaLabelParts(item).tail }}</span></span><span v-if="isFailedAssignmentNotice(item) && item.actionState === 'pending'" class="row-pending is-failed">{{ $t('assignments.entry.failed') }}</span><span v-else-if="item.actionState === 'pending'" class="row-pending">{{ $t('messageCenter.statusPending') }}</span></span>
            </span>
          </button>
          <div v-if="!loading && !error && !items.length" class="center-empty"><svg viewBox="0 0 24 24" aria-hidden="true"><path d="M4 4h16v16H4zM4 14h5l2 3h2l2-3h5" /></svg><p>{{ $t(search.trim() ? 'messageCenter.emptySearch' : category === 'pending' ? 'messageCenter.emptyPending' : 'messageCenter.empty') }}</p><button v-if="search.trim()" @click="search = ''">{{ $t('messageCenter.clearSearch') }}</button><button v-else-if="category === 'pending' && notifications.length" class="empty-view-all-btn" @click="viewAllNotifications">{{ $t('messageCenter.viewAllNotices') }}</button></div>
        </div>
        <p v-if="hasMore" class="center-hint recent-only">{{ $t('messageCenter.recentOnly') }}</p>
      </aside>
      <div class="center-detail">
        <MessageConversationPane v-if="selectedConversation && current" :conversation="selectedConversation" :messages="current.messages" :pending-messages="current.pending" :draft="current.draft" :self-id="selectedConversation.sourceId === 'dd-client' ? current.selfId : selfId" :loading="current.loading" :has-more="current.hasMore" :error="current.error" :agent-status="current.status" :agent-busy="isAgentBusy(current)" :failures="Object.values(current.failures)" :can-reply="!!lastOwnMessage(current)" @back="selection = ''" @draft="current.draft = $event" @send="sendMessage" @retry-send="sendMessage($event)" @older="loadMessages(selectedConversation, true)" @reply="askAssistant" @retry-reply="requestReply(selectedConversation, $event)" @private="openPrivate" @invite="createInvite" @download="downloadAttachment" />
        <article v-else-if="selectedNotice" ref="noticeDetail" class="notice-detail" @scroll="onNoticeDetailScroll">
          <button class="notice-back" @click="selection = ''">{{ $t('messageCenter.back') }}</button>
          <div v-if="selectedNotice.sourceId === 'assignment'" class="notice-paper is-assignment">
            <AssignmentEntryDetail :notice="selectedNotice" :opening="opening" :can-open-assignments="!!openAssignments" :suppress-accept-toast="category === 'pending' && items.length <= 1" @open-file="openNotice($event)" @open-assignments="openAssignments && openAssignments($event)" @decided="onAssignmentDecided(selectedNotice, $event)" @loaded="onAssignmentEntryLoaded" />
            <p v-if="noticeError" class="center-error" role="alert"><span>{{ noticeError }}</span><button v-if="noticeNeedsProject && openProjects" @click="openProjects()">{{ $t('messageCenter.openProjects') }}</button></p>
          </div>
          <div v-else class="notice-paper">
            <header class="notice-heading">
              <div class="notice-source"><span>{{ $t('messageCenter.source', { name: selectedNotice.sourceName || selectedNotice.sourceId }) }}</span><span v-if="selectedNotice.actionState && selectedNotice.actionState !== 'none'" class="notice-state" :class="{ 'is-pending': selectedNotice.actionState === 'pending' }">{{ $t('messageCenter.' + ({pending:'statusPending',done:'statusDone',cancelled:'statusCancelled'}[selectedNotice.actionState] || 'notifications')) }}</span></div>
              <h3>{{ selectedNotice.title }}</h3>
              <div class="notice-meta"><time>{{ displayDate(selectedNotice.createdAt) }}</time><span v-if="selectedNotice.projectName">{{ selectedNotice.projectName }}</span></div>
            </header>
            <p v-if="selectedNotice.body" class="notice-body">{{ selectedNotice.body }}</p>
            <p v-if="noticeError" class="center-error" role="alert"><span>{{ noticeError }}</span><button v-if="noticeNeedsProject && openProjects" @click="openProjects()">{{ $t('messageCenter.openProjects') }}</button></p>
            <footer v-if="selectedNotice.actionState === 'pending' || !isNoticeRead(selectedNotice) || selectedNotice.target?.kind" class="notice-footer">
              <p v-if="selectedNotice.actionState === 'pending'" class="center-hint">{{ $t('messageCenter.readNotDone') }}</p>
              <div class="notice-actions"><button v-if="!isNoticeRead(selectedNotice)" @click="markNoticeRead(selectedNotice)">{{ $t('messageCenter.markRead') }}</button><button v-if="selectedNotice.target?.kind" class="primary" :disabled="opening" @click="openNotice"><span>{{ $t(opening ? 'messageCenter.opening' : selectedNotice.actionState === 'pending' ? 'messageCenter.goHandle' : 'messageCenter.openBusiness') }}</span><svg viewBox="0 0 24 24" aria-hidden="true"><path d="M5 12h14m-6-6 6 6-6 6" /></svg></button></div>
            </footer>
          </div>
        </article>
        <div v-else-if="settledNotice" class="center-placeholder center-settled" role="status">
          <div class="placeholder-icon" :class="{ 'is-accepted': settledNotice.decision === 'ACCEPTED' }">
            <svg v-if="settledNotice.decision === 'ACCEPTED'" viewBox="0 0 24 24" aria-hidden="true"><path d="M5 13l4 4L19 7" /></svg>
            <svg v-else viewBox="0 0 24 24" aria-hidden="true"><path d="M4 5h16v14H4zM4 6l8 6 8-6" /></svg>
          </div>
          <h3>{{ $t(settledNotice.decision === 'ACCEPTED' ? 'assignments.entry.accepted' : settledNotice.decision === 'RETRIED' ? 'assignments.entry.retried' : 'assignments.entry.ignored') }}</h3>
          <p v-if="settledNotice.decision === 'ACCEPTED'">{{ $t('assignments.entry.acceptedSub') }}</p>
          <p v-else-if="settledNotice.title">{{ settledNotice.title }}</p>
          <div v-if="(settledNotice.decision === 'ACCEPTED' && settledNotice.hasOutputFile) || (settledNotice.decision === 'IGNORED' && settledNotice.canUndo !== false) || !leftShowsViewAll" class="settled-actions">
            <button v-if="settledNotice.decision === 'ACCEPTED' && settledNotice.hasOutputFile" type="button" class="primary" :disabled="settledNotice.opening" @click="openSettledFile">{{ $t(settledNotice.opening ? 'messageCenter.opening' : 'assignments.entry.openFile') }}</button>
            <button v-if="settledNotice.decision === 'IGNORED' && settledNotice.canUndo !== false" type="button" :disabled="settledNotice.undoing" @click="undoSettledNotice">{{ $t('assignments.entry.undoIgnore') }}</button>
            <button v-if="!leftShowsViewAll" type="button" @click="viewAllNotifications(settledNotice.id)">{{ $t('messageCenter.viewAllNotices') }}</button>
          </div>
          <p v-if="settledNotice.error" class="center-error" role="alert"><span>{{ settledNotice.error }}</span></p>
        </div>
        <div v-else class="center-placeholder"><div class="placeholder-icon"><svg viewBox="0 0 24 24" aria-hidden="true"><path d="M4 5h16v14H4zM4 6l8 6 8-6" /></svg></div><h3>{{ $t('messageCenter.choose') }}</h3></div>
        <form v-if="invite && selectedConversation && invite.key === selection" class="invite-result" :aria-label="$t('messageCenter.inviteTitle')">
          <strong>{{ $t('messageCenter.inviteTitle') }}</strong>
          <template v-if="!invite.result">
            <label class="invite-field"><span>{{ $t('messageCenter.inviteRole') }}</span><select v-model="invite.role" required><option value="" disabled>{{ $t('messageCenter.inviteRolePlaceholder') }}</option><option value="MEMBER">{{ $t('messageCenter.inviteRoleMember') }}</option><option value="CLIENT">{{ $t('messageCenter.inviteRoleClient') }}</option></select></label>
            <label v-if="invite.role === 'CLIENT'" class="invite-field"><span>{{ $t('messageCenter.historyScope') }}</span><select v-model="invite.history"><option value="after">{{ $t('messageCenter.historyAfterJoin') }}</option><option value="all">{{ $t('messageCenter.historyWithEarlier') }}</option></select></label>
            <p v-if="invite.role" class="invite-note"><template v-if="invite.role === 'MEMBER'">{{ $t('messageCenter.inviteNoteMember') }} </template>{{ $t('messageCenter.inviteValidity') }}</p>
            <div class="invite-actions"><button type="button" class="primary" :disabled="!invite.role || invite.busy" @click="confirmInvite">{{ $t('messageCenter.inviteGenerate') }}</button><button type="button" @click="invite = null">{{ $t('messageCenter.cancel') }}</button></div>
          </template>
          <template v-else>
            <code>{{ invite.result.code }}</code>
            <p class="invite-note">{{ invite.result.hint }} {{ $t('messageCenter.inviteJoinHow', { center: $t('messageCenter.title'), chats: $t('messageCenter.conversations'), join: $t('messageCenter.joinChat'), plugin: $t('workbench.pluginLabels.projectIm') }) }}</p>
            <div class="invite-actions"><button type="button" @click="copyInvite">{{ $t(invite.result.copied ? 'messageCenter.inviteCopied' : 'messageCenter.inviteCopy') }}</button><button type="button" @click="invite = null">{{ $t('messageCenter.inviteDone') }}</button></div>
          </template>
        </form>
      </div>
    </div>
  </section>
</template>
<script>
import { mentionsAssistant } from '@/utils/assistantMention.js'
import { getCurrentUser } from '@/utils/auth.js'
const isClientUser = () => { try { const user = getCurrentUser(); return !!(user && user.role === 'CLIENT') } catch (e) { return false } }
import MessageConversationPane from './MessageConversationPane.vue'
import AssignmentEntryDetail from './AssignmentEntryDetail.vue'
import { messageCenterRequest, messageCenterIdentity } from '@/services/messageCenter.js'
import { normalizeMessageTarget } from '@/utils/messageTargets.js'
import { isFailedAssignmentNotice, assignmentTriggerLabel } from '@/utils/assignmentNotice.js'
import { requireAccount, ACCOUNT_CHANGED_EVENT } from '@/utils/requireAccount.js'

// The backend's text when the cloud rejected the saved credential (HTTP 401): reconnecting the account does help.
const EXPIRED_CREDENTIAL = /凭据已失效|credentials have expired/i
const startCategory = (counts, fallback) => (Number(counts?.pending) > 0 ? 'pending' : Number(counts?.unreadMessages) > 0 ? 'conversations' : Number(counts?.unreadNotifications) > 0 ? 'notifications' : fallback)
const conversationKey = row => `${row.sourceId === 'dd-client' ? `dd:${row.connectionId}:` : 'im:'}${row.id}`
const historyState = () => ({ messages: [], pending: [], draft: '', failures: {}, status: null, admitting: false, loading: false, hasMore: false, error: '', humanCount: null, selfId: null })
export default {
  components: { MessageConversationPane, AssignmentEntryDetail },
  props: { activeFileIds: { type: Array, default: () => [] }, currentProjectId: { type: [String, Number], default: null }, initialConversationId: { type: String, default: '' }, initialNoticeId: { type: String, default: '' }, openAssignments: { type: Function, default: null }, startWhereNeeded: { type: Boolean, default: false }, openTarget: { type: Function, required: true }, inviteProject: { type: Function, default: null }, openProjects: { type: Function, default: null }, accountLinked: { type: Boolean, default: false }, viewState: { type: Object, default: null } },
  data: () => ({ category: 'conversations', selection: '', search: '', projectKey: '', projects: [], conversations: [], notifications: [], counts: {}, agents: [], projectReason: '', unavailableSources: [], histories: {}, selfId: null, loading: false, error: '', accountRequired: false, hasMore: false, identityLoaded: false, imUnavailable: false, form: '', formType: 'DIRECT', formValue: '', creating: false, noticeError: '', noticeNeedsProject: false, cloudQuiet: false, opening: false, invite: null, epoch: 0, listSerial: 0, handledNotice: '', handledConversation: '', detailScrollTop: 0, settledNotice: null }),
  computed: {
    // C17-4: a client (access code, no AI WorkDeck account) whose IM calls are refused gets neither the
    // connect-account hint nor the account-only actions (项目群 / 新建会话 / 邀请码加入); their matter chat still lists.
    clientWithoutIm() { return this.imUnavailable && (isClientUser() || this.conversations.some(row => row.sourceId === 'dd-client')) },
    availableAgents() { return this.agents.filter(agent => !this.conversations.some(row => row.agent && (row.agent.scopeKey === agent.scopeKey || (agent.scope === 'project' && row.agent.scopeKey === agent.legacyScopeKey)) && row.agent.scope === agent.scope && !!(row.agent.private || row.type === 'AGENT_DIRECT') === (agent.scope === 'project'))) },
    categories() { return [{ key: 'conversations', count: this.counts.unreadMessages }, { key: 'notifications', count: this.counts.unreadNotifications }, { key: 'pending', count: this.counts.pending }] },
    items() { const list = this.category === 'conversations' ? this.conversations : this.notifications.filter(row => this.category !== 'pending' || row.actionState === 'pending'); const query = this.search.trim().toLowerCase(); return query ? list.filter(row => `${row.title || ''} ${row.body || ''} ${row.projectName || ''}`.toLowerCase().includes(query)) : list },
    selectedConversation() { return this.category === 'conversations' ? this.conversations.find(row => conversationKey(row) === this.selection) : null },
    selectedNotice() { return this.category !== 'conversations' ? this.notifications.find(row => row.id === this.selection) : null },
    leftShowsViewAll() { return !this.loading && !this.error && this.category === 'pending' && !this.search.trim() && !this.items.length && this.notifications.length > 0 },
    current() { return this.selectedConversation ? this.histories[this.selection] : null },
    // F2: the workbench unmounts this pane whenever another tab of the pane is active; the host's tab object keeps the view.
    viewSnapshot() { return { category: this.category, projectKey: this.projectKey, search: this.search, selection: this.selection, handledNotice: this.handledNotice, handledConversation: this.handledConversation, detailScrollTop: this.detailScrollTop } },
  },
  watch: { initialConversationId(value) { if (value) { this.handledConversation = ''; this.focusConversation(value) } }, initialNoticeId(value) { if (value) { this.handledNotice = ''; this.focusNotice(value) } }, currentProjectId() { this.resetAccount() }, viewSnapshot(view) { if (this.viewState) this.viewState.messageCenterView = { ...view, identity: messageCenterIdentity(), projectId: String(this.currentProjectId ?? '') } } },
  mounted() {
    this._alive = true
    this._accountChanged = () => this.resetAccount()
    uni.$on(ACCOUNT_CHANGED_EVENT, this._accountChanged)
    this._onMessagesChanged = () => this.refresh()
    uni.$on('awd:message-center-changed', this._onMessagesChanged)
    this._onFocus = () => this.refresh()
    window.addEventListener('focus', this._onFocus)
    this.restoreView()
    this.refresh(true)
    this._poll = setInterval(() => { if (document.hidden) return; if (this.selectedConversation) this.loadMessages(this.selectedConversation); if (++this._pollCount % 5 === 0) this.refresh() }, 3000)
    this._pollCount = 0
  },
  beforeUnmount() { this._alive = false; this.epoch++; clearInterval(this._poll); uni.$off(ACCOUNT_CHANGED_EVENT, this._accountChanged); uni.$off('awd:message-center-changed', this._onMessagesChanged); window.removeEventListener('focus', this._onFocus) },
  methods: {
    ticket() { return { epoch: this.epoch, identity: messageCenterIdentity() } },
    valid(ticket) { return this._alive && ticket.epoch === this.epoch && ticket.identity === messageCenterIdentity() },
    im(action, params = {}, conversation = null) {
      if (conversation?.sourceId === 'dd-client') return messageCenterRequest('ddClientIm', { connectionId: conversation.connectionId, action, params })
      // A cloud project number is never a local project ID. Only a verified local association can supply private project materials.
      const project = conversation ? (conversation.localProjectId || null) : (action === 'agentScopes' || action === 'ensureAgent' || action === 'projectGroup' ? this.currentProjectId : null)
      return messageCenterRequest('im', { action, params }, project)
    },
    withProjectContext(conversation) {
      if (conversation.agent?.scope !== 'project') return conversation
      const scope = this.agents.find(agent => agent.scope === 'project' && (agent.scopeKey === conversation.agent.scopeKey || agent.legacyScopeKey === conversation.agent.scopeKey))
      if (!scope) return conversation
      return { ...conversation, ...(scope.localProjectId ? { localProjectId: scope.localProjectId } : {}), historicalDiscussion: scope.legacyScopeKey === conversation.agent.scopeKey && !conversation.agent.private && conversation.type !== 'AGENT_DIRECT' }
    },
    isFailedAssignmentNotice,
    // dev-board#2509: a failed standing-instruction run names what started it, so two interrupted runs are told apart.
    noticePreview(item) {
      const trigger = assignmentTriggerLabel(item)
      return [trigger, item.body].filter(Boolean).join(' · ')
    },
    metaLabelParts(item) {
      const raw = String(item?.projectName || item?.sourceName || (item?.agent ? this.$t('messageCenter.' + item.agent.scope) : '') || '')
      const m = /^(.+?)([（(][^）()\r\n]{1,12}[）)])$/.exec(raw)
      return m ? { head: m[1], tail: m[2] } : { head: raw, tail: '' }
    },
    // Same account and project only; a closed tab brings a new tab object and so starts fresh.
    restoreView() {
      const saved = this.viewState?.messageCenterView
      if (!saved || saved.identity !== messageCenterIdentity() || saved.projectId !== String(this.currentProjectId ?? '')) return
      this._restored = true
      Object.assign(this, { category: saved.category, projectKey: saved.projectKey, search: saved.search, selection: saved.selection, handledNotice: saved.handledNotice, handledConversation: saved.handledConversation, detailScrollTop: Number(saved.detailScrollTop) || 0 })
      this._pendingScrollRestore = this.detailScrollTop > 0
      if (this.detailScrollTop > 0) this.$nextTick(() => this.restoreDetailScroll())
    },
    onNoticeDetailScroll(event) {
      const el = event && event.target
      if (el && typeof el.scrollTop === 'number') this.detailScrollTop = el.scrollTop
    },
    restoreDetailScroll() {
      const top = Number(this.detailScrollTop) || 0
      if (top <= 0) return
      const el = this.$refs && this.$refs.noticeDetail
      if (el) el.scrollTop = top
    },
    // PR #2451 SF-1: AssignmentEntryDetail loads asynchronously; re-apply restored scrollTop once it renders.
    onAssignmentEntryLoaded() {
      if (!this._pendingScrollRestore) return
      this._pendingScrollRestore = false
      this.$nextTick(() => this.restoreDetailScroll())
    },
    viewAllNotifications(focusId) {
      const keep = (typeof focusId === 'string' && focusId) || this.selection || this.settledNotice?.id || ''
      this.settledNotice = null
      this.category = 'notifications'
      this.selection = keep
      this.invite = null
      this.noticeError = ''
      this.noticeNeedsProject = false
    },
    // Open one notice (a 「交办完成」 toast was clicked): its tab, selected and marked read.
    focusNotice(id) {
      const notice = this.notifications.find(row => row.id === id)
      if (!notice) return
      this.handledNotice = id
      this.category = notice.actionState === 'pending' ? 'pending' : 'notifications'
      this.selectItem(notice)
    },
    itemKey(item) { return this.category === 'conversations' ? conversationKey(item) : item.id },
    state(conversation) { const key = conversationKey(conversation); if (!this.histories[key]) this.histories[key] = historyState(); return this.histories[key] },
    resetAccount() { this.cloudQuiet = false; this.epoch++; this.listSerial++; this.selection = ''; this.settledNotice = null; this._pendingScrollRestore = false; this.conversations = []; this.notifications = []; this.projects = []; this.counts = {}; this.agents = []; this.histories = {}; this.selfId = null; this.projectKey = ''; this.projectReason = ''; this.unavailableSources = []; this.invite = null; this.form = ''; this.formType = 'DIRECT'; this.formValue = ''; this.error = ''; this.noticeError = ''; this.identityLoaded = false; this.imUnavailable = false; this.loading = false; this.creating = false; this.opening = false; this.refresh(true) },
    async connectAccount() { if (await requireAccount()) this.resetAccount() },
    async refresh(initial = false) {
      const ticket = this.ticket(), serial = ++this.listSerial
      this.loading = true
      try {
        const result = await messageCenterRequest('list', { ...(this.projectKey ? { projectKey: this.projectKey } : {}), limit: 100 })
        if (!this.valid(ticket) || serial !== this.listSerial) return
        this.conversations = (result.conversations || []).map(row => this.withProjectContext(row)); this.notifications = result.notifications || []; this.counts = result.counts || {}; this.hasMore = !!result.hasMore; this.unavailableSources = result.unavailableSources || []
        const known = new Map(this.projects.map(project => [project.key, project])); for (const project of result.projects || []) if (project.key) known.set(project.key, project); this.projects = [...known.values()]
        // F11-3: a restored matter filter that points at a matter no longer listed (deleted, access gone) goes back to all.
        if (initial && this.projectKey && !(result.projects || []).some(project => project.key === this.projectKey)) { this.projectKey = ''; this.selection = ''; this.loading = false; return this.refresh(true) }
        this.error = ''; this.accountRequired = false; this.cloudQuiet = false
        // C17：客户（凭访问码进来）没有 AI WorkDeck 账户，不该被要求「连接账号」——他的项目消息走受邀连接。
        // 只在不是客户、且没有任何受邀会话时提示连接账户。
        const clientOnly = isClientUser() || this.conversations.some(row => row.sourceId === 'dd-client')
        // cloudStatus 'none': the site has no case server at all; local messages simply show, nothing is said.
        // 'unavailable': the list itself came back (local sources are shown) and only the cloud part is missing. With an
        // already linked account 连接账号 would do nothing, so say it quietly. Signed out / unlinked or an expired
        // credential keep the error and its buttons.
        if (result.cloudStatus === 'unavailable' && !clientOnly) {
          if (this.accountLinked && !EXPIRED_CREDENTIAL.test(String(result.cloudError || ''))) this.cloudQuiet = true
          else { this.error = result.cloudError || this.$t('messageCenter.serviceFailed'); this.accountRequired = true }
        }
        if (!this.identityLoaded) await this.loadIdentity(ticket)
        // A focus already shown before the pane was left is not replayed over what the lawyer picked since.
        const conversationFocus = initial && this.initialConversationId && this.initialConversationId !== this.handledConversation
        const noticeFocus = initial && this.initialNoticeId && this.initialNoticeId !== this.handledNotice
        if (this.valid(ticket) && conversationFocus) await this.focusConversation(this.initialConversationId)
        if (this.valid(ticket) && noticeFocus) this.focusNotice(this.initialNoticeId)
        // Round 1 (s1 #13): opened from the avatar badge, a fresh center starts where something is: 待处理 first, then
        // unread conversations, then unread notices; not on an empty 对话.
        if (this.valid(ticket) && initial && this.startWhereNeeded && !this._restored && !conversationFocus && !noticeFocus && !this.selection) this.category = startCategory(this.counts, this.category)
        if (this.valid(ticket) && initial && !conversationFocus && !noticeFocus && this.category === 'conversations' && this.selection) { const kept = this.conversations.find(row => conversationKey(row) === this.selection); if (kept) this.selectItem(kept) }
        if (this.valid(ticket) && initial && this._restored && this.detailScrollTop > 0) this.$nextTick(() => this.restoreDetailScroll())
      } catch (error) { if (this.valid(ticket) && serial === this.listSerial) { this.error = error.message || this.$t('messageCenter.serviceFailed'); this.accountRequired = !!error.accountRequired } }
      finally { if (this.valid(ticket) && serial === this.listSerial) this.loading = false }
    },
    async loadIdentity(ticket) {
      const [identity, scopes] = await Promise.allSettled([this.im('self'), this.im('agentScopes')])
      if (!this.valid(ticket)) return
      this.identityLoaded = true
      if (identity.status === 'fulfilled') this.selfId = identity.value.id
      this.imUnavailable = scopes.status !== 'fulfilled'
      if (scopes.status === 'fulfilled') { this.agents = scopes.value.agents || []; this.projectReason = scopes.value.projectReason || ''; this.conversations = this.conversations.map(row => this.withProjectContext(row)) }
      else this.projectReason = scopes.reason?.message || this.$t('messageCenter.serviceFailed')
    },
    changeProject() { this.selection = ''; this.settledNotice = null; this.invite = null; this.refresh() },
    changeCategory(category) { this.category = category; this.selection = ''; this.settledNotice = null; this.detailScrollTop = 0; this._pendingScrollRestore = false; this.invite = null; this.noticeError = ''; this.noticeNeedsProject = false },
    async selectItem(item) {
      this.selection = this.itemKey(item); this.settledNotice = null; this.detailScrollTop = 0; this._pendingScrollRestore = false; this.invite = null; this.noticeError = ''; this.noticeNeedsProject = false
      if (this.category !== 'conversations') { await this.markNoticeRead(item); return }
      const ticket = this.ticket(), state = this.state(item)
      this.loadMessages(item)
      try { const data = await this.im('members', { conversationId: item.id }, item); if (this.valid(ticket)) state.humanCount = data.humanCount ?? data.members?.filter(member => member.actorType !== 'AGENT').length } catch (_) { /* Explicit assistant requests remain available when member lookup fails. */ }
      if (!this.valid(ticket)) return
      if (item.sourceId === 'dd-client') { try { const self = await this.im('self', {}, item); if (this.valid(ticket)) state.selfId = self.id } catch (_) { /* Never infer an invited user's identity from the official account. */ } }
    },
    async focusConversation(id) {
      const ticket = this.ticket(); this.handledConversation = id
      let conversation = this.conversations.find(row => row.sourceId !== 'dd-client' && String(row.id) === String(id))
      if (!conversation) { try { conversation = await this.im('agentInfo', { conversationId: id }); if (!this.valid(ticket)) return; this.conversations.unshift(conversation) } catch (error) { if (this.valid(ticket)) this.error = error.message; return } }
      this.category = 'conversations'; this.selectItem(conversation)
    },
    mergeMessages(state, messages) { const byId = new Map(state.messages.map(message => [String(message.id), message])); for (const message of messages || []) byId.set(String(message.id), message); state.messages = [...byId.values()].sort((a, b) => Number(a.id) - Number(b.id)); state.pending = state.pending.filter(pending => !state.messages.some(message => message.clientMessageId === pending.clientMessageId)) },
    canRequestAssistant(conversation) { return !!conversation?.agent && conversation.canRequestAgent !== false && conversation.sourceId !== 'dd-client' },
    applyStatus(state, status, conversation = null) {
      state.status = status || null
      if (!status?.messageId) return
      const id = String(status.messageId)
      if (status.status === 'failed' && (!conversation || this.canRequestAssistant(conversation))) { const source = state.messages.find(message => String(message.id) === id); if (source && source.actorType !== 'AGENT' && String(source.senderId) === String(this.selfId)) state.failures = { [id]: { messageId: status.messageId, text: source.text, error: status.error } } }
      else if (['queued', 'running', 'completed'].includes(status.status)) delete state.failures[id]
    },
    async loadMessages(conversation, older = false) {
      const ticket = this.ticket(), state = this.state(conversation)
      if (state.loading) return
      state.loading = true
      try {
        const result = await this.im('messages', { conversationId: conversation.id, limit: 100, ...(older && state.messages.length ? { beforeId: state.messages[0].id } : {}) }, conversation)
        if (!this.valid(ticket)) return
        this.mergeMessages(state, result.messages); if (older || !state.messages.length || !state.loaded) state.hasMore = !!result.hasMore; state.loaded = true
        if (!older) this.applyStatus(state, result.agentStatus, conversation)
        state.error = ''
        if (this.selection === conversationKey(conversation) && this.category === 'conversations' && state.messages.length) {
          const lastReadId = state.messages.at(-1).id
          if (state.readId !== lastReadId) { await this.im('read', { conversationId: conversation.id, lastReadId }, conversation); if (!this.valid(ticket)) return; state.readId = lastReadId; conversation.unreadCount = 0; uni.$emit('awd:message-center-changed') }
        }
      } catch (error) { if (this.valid(ticket)) state.error = error.message || this.$t('messageCenter.serviceFailed') }
      finally { if (this.valid(ticket)) state.loading = false }
    },
    lastOwnMessage(state) { const id = this.selectedConversation?.sourceId === 'dd-client' ? state.selfId : this.selfId; return id == null ? null : [...state.messages].reverse().find(message => message.actorType !== 'AGENT' && String(message.senderId) === String(id)) },
    isAgentBusy(state) { return state.admitting || ['queued', 'running'].includes(state.status?.status) },
    // C35: 「请助手回复」 with a typed question sends that question and asks about IT. Before, the typed text stayed in
    // the box and the assistant answered the previous message (the last one already sent).
    askAssistant() {
      const conversation = this.selectedConversation
      if (!conversation) return
      const state = this.state(conversation)
      if (state.draft.trim()) return this.sendMessage(undefined, { askAssistant: true })
      return this.requestReply(conversation, this.lastOwnMessage(state)?.id)
    },
    async sendMessage(pending, { askAssistant = false } = {}) {
      const conversation = this.selectedConversation
      if (!conversation) return
      const state = this.state(conversation), ticket = this.ticket()
      if (!pending?.clientMessageId) { const text = state.draft.trim(); if (!text) return; pending = { text, clientMessageId: crypto.randomUUID(), sending: false }; state.pending.push(pending); state.draft = '' }
      if (pending.sending) return
      pending.sending = true
      try {
        const message = await this.im('send', { conversationId: conversation.id, text: pending.text, clientMessageId: pending.clientMessageId }, conversation)
        if (!this.valid(ticket)) return
        this.mergeMessages(state, [message]); state.pending = state.pending.filter(item => item.clientMessageId !== pending.clientMessageId)
        // C14：多人群里助手只在被明确叫到（@助手）时回复；私聊 / 助手直聊才每条都答。原来按「群里只有我一个人」
        // 自动答，人数是旧的时候 30 条消息触发了 30 次真实计费的 AI 回复
        if (this.canRequestAssistant(conversation) && (askAssistant || conversation.agent.private || conversation.type === 'AGENT_DIRECT' || mentionsAssistant(pending.text, conversation.agent))) this.requestReply(conversation, message.id)
      } catch (error) { if (this.valid(ticket)) { pending.sending = false; state.error = error.message } }
    },
    async requestReply(conversation, messageId) {
      if (!this.canRequestAssistant(conversation) || !messageId) return
      const ticket = this.ticket(), state = this.state(conversation), id = String(messageId)
      // C14：失败只留最新一条（不在输入框上方堆一排红色重试行）
      const fail = error => { state.failures = { [id]: { messageId, text: state.messages.find(message => String(message.id) === id)?.text, error } } }
      if (conversation.agent?.scope === 'project' && (conversation.agent.private || conversation.type === 'AGENT_DIRECT') && !conversation.localProjectId) { fail(this.$t('messageCenter.openAssistantProject')); return }
      if (state.admitting) { fail(this.$t('messageCenter.admissionPending')); return }
      state.admitting = true
      try { const result = await this.im('agentReply', { conversationId: conversation.id, messageId, question: state.messages.find(message => String(message.id) === id)?.text || '', preferredFileIds: String(conversation.localProjectId) === String(this.currentProjectId) ? this.activeFileIds : [] }, conversation); if (!this.valid(ticket)) return; delete state.failures[id]; this.applyStatus(state, { status: result.status, messageId: result.messageId || messageId }) }
      catch (error) { if (this.valid(ticket)) fail(error.message) }
      finally { if (this.valid(ticket)) state.admitting = false }
    },
    async openAgent(agent, privateChat = agent.scope === 'project', source = null) {
      const ticket = this.ticket(); this.creating = true
      try { const conversation = await this.im('ensureAgent', { scope: agent.scope, scopeKey: agent.scopeKey, title: agent.title || agent.name, private: privateChat }, source); if (!this.valid(ticket)) return; this.upsertConversation(conversation); this.category = 'conversations'; this.selectItem(conversation) }
      catch (error) { if (this.valid(ticket)) this.error = error.message }
      finally { if (this.valid(ticket)) this.creating = false }
    },
    openPrivate() { const conversation = this.selectedConversation; if (!this.canRequestAssistant(conversation)) return; if (conversation.agent.scope === 'project' && !conversation.localProjectId) { this.state(conversation).error = this.$t('messageCenter.openAssistantProject'); return } this.openAgent(conversation.agent, true, conversation) },
    upsertConversation(conversation) { const index = this.conversations.findIndex(row => conversationKey(row) === conversationKey(conversation)); if (index >= 0) this.conversations.splice(index, 1, conversation); else this.conversations.unshift(conversation) },
    async openProjectGroup() {
      const ticket = this.ticket(); this.creating = true
      try { const conversation = await this.im('projectGroup'); if (!this.valid(ticket)) return; this.upsertConversation(conversation); this.category = 'conversations'; this.selectItem(conversation) }
      catch (error) { if (this.valid(ticket)) this.error = error.message }
      finally { if (this.valid(ticket)) this.creating = false }
    },
    async createConversation() {
      if (!this.formValue.trim() || this.creating) return
      const ticket = this.ticket(); this.creating = true
      try { const conversation = await this.im(this.form === 'create' ? 'create' : 'join', this.form === 'create' ? { title: this.formValue.trim(), type: this.formType } : { code: this.formValue.trim() }); if (!this.valid(ticket)) return; this.upsertConversation(conversation); this.form = ''; this.formType = 'DIRECT'; this.formValue = ''; this.category = 'conversations'; this.selectItem(conversation) }
      catch (error) { if (this.valid(ticket)) this.error = error.message }
      finally { if (this.valid(ticket)) this.creating = false }
    },
    // The lawyer chooses member or client every time; for a client, earlier messages stay closed unless explicitly opened (#1524).
    async createInvite() { const conversation = this.selectedConversation, ticket = this.ticket(); try { if (conversation.projectId) { if (!this.inviteProject) throw new Error(this.$t('messageCenter.targetUnavailable')); await this.inviteProject(conversation); return } this.invite = { key: conversationKey(conversation), role: '', history: 'after', busy: false, result: null } } catch (error) { if (this.valid(ticket)) this.state(conversation).error = error.message } },
    async confirmInvite() {
      const conversation = this.selectedConversation, draft = this.invite
      if (!conversation || !draft || draft.busy || draft.result || !['MEMBER', 'CLIENT'].includes(draft.role) || draft.key !== conversationKey(conversation)) return
      const ticket = this.ticket(), client = draft.role === 'CLIENT'
      draft.busy = true
      try {
        const result = await this.im('invite', { conversationId: conversation.id, role: draft.role, ...(client ? { shareHistory: draft.history === 'all' } : {}) }, conversation)
        if (!this.valid(ticket) || this.invite !== draft || this.selection !== draft.key) return
        // An older server that does not echo shareHistory also does not limit history: say so instead of promising it.
        const key = client && typeof result.shareHistory === 'boolean' ? (result.shareHistory ? 'inviteHintWithHistory' : 'inviteHintAfterJoin') : 'inviteHintMember'
        draft.result = { code: result.code, hint: this.$t('messageCenter.' + key, { time: this.displayDate(result.expiresAt) }), copied: false }
      } catch (error) { if (this.valid(ticket)) this.state(conversation).error = error.message }
      finally { draft.busy = false }
    },
    async copyInvite() { const result = this.invite?.result; if (!result) return; try { await navigator.clipboard.writeText(result.code); result.copied = true } catch (_) { /* The code stays selectable for manual copying. */ } },
    // dev-board#2509 / Round-4 Bug #7 / PR #2460 SF-2: accept / ignore / retry / undo settles or reopens immediately
    onAssignmentDecided(notice, { decision, retried = false, hasOutputFile } = {}) {
      if (decision === 'PENDING') {
        if (notice.actionState !== 'pending') {
          notice.actionState = 'pending'
          this.counts.pending = (this.counts.pending || 0) + 1
        }
        this.settledNotice = null
        return
      }
      if (notice.actionState === 'pending') {
        notice.actionState = decision === 'ACCEPTED' ? 'done' : 'cancelled'
        this.counts.pending = Math.max(0, (this.counts.pending || 0) - 1)
      }
      if (this.category === 'pending' && this.selection === notice.id) {
        const remaining = this.items.filter(row => row.id !== notice.id)
        if (!remaining.length) {
          this.selection = ''
          this.detailScrollTop = 0
          const failedNotice = isFailedAssignmentNotice(notice)
          const resolvedHasOutputFile = typeof hasOutputFile === 'boolean' ? hasOutputFile : !!notice?.target?.kind
          this.settledNotice = {
            id: notice.id,
            title: notice.title || '',
            decision: retried ? 'RETRIED' : decision === 'ACCEPTED' ? 'ACCEPTED' : 'IGNORED',
            canUndo: !retried && !failedNotice && decision === 'IGNORED',
            hasOutputFile: !retried && !failedNotice && decision === 'ACCEPTED' && resolvedHasOutputFile,
            recordId: notice?.target?.recordId || (/(?:^|:)assignment:(\d+)$/.exec(String(notice.id || ''))?.[1] || ''),
            notice,
            opening: false,
            undoing: false,
            error: '',
          }
        }
      }
    },
    async openSettledFile() {
      const settled = this.settledNotice
      if (!settled || settled.opening || !settled.id) return
      const ticket = this.ticket()
      settled.opening = true
      settled.error = ''
      try {
        const resolved = await messageCenterRequest('target', { id: settled.id })
        if (!this.valid(ticket) || this.settledNotice !== settled) return
        const target = normalizeMessageTarget(resolved.target || resolved)
        if (!target) throw new Error(this.$t('messageCenter.targetUnavailable'))
        const opened = await this.openTarget(target, settled.id)
        if (opened === false) throw new Error(this.$t('messageCenter.openFailed'))
      } catch (error) {
        if (this.valid(ticket) && this.settledNotice === settled) {
          settled.error = error.message || this.$t('messageCenter.openFailed')
        }
      } finally {
        if (this.valid(ticket) && this.settledNotice === settled) settled.opening = false
      }
    },
    async undoSettledNotice() {
      const settled = this.settledNotice
      if (!settled || settled.undoing || !settled.recordId) return
      settled.undoing = true
      settled.error = ''
      try {
        const { decideAssignmentEntry } = await import('@/services/assignments.js')
        await decideAssignmentEntry(settled.recordId, 'PENDING')
        if (!this._alive || this.settledNotice !== settled) return
        if (settled.notice && settled.notice.actionState !== 'pending') {
          settled.notice.actionState = 'pending'
          this.counts.pending = (this.counts.pending || 0) + 1
        }
        this.settledNotice = null
        this.category = 'pending'
        this.selection = settled.id
        uni.$emit('awd:message-center-changed')
      } catch (error) {
        if (this._alive && this.settledNotice === settled) {
          settled.undoing = false
          settled.error = error?.message || this.$t('assignments.actionFailed')
        }
      }
    },
    isNoticeRead(notice) { return typeof notice.read === 'boolean' ? notice.read : !!notice.readAt },
    async markNoticeRead(notice) { if (this.isNoticeRead(notice)) return; const ticket = this.ticket(); try { await messageCenterRequest('read', { id: notice.id }); if (this.valid(ticket)) { notice.read = true; this.counts.unreadNotifications = Math.max(0, (this.counts.unreadNotifications || 0) - 1); uni.$emit('awd:message-center-changed') } } catch (error) { if (this.valid(ticket)) this.noticeError = error.message } },
    async openNotice(payload = null) {
      const notice = this.selectedNotice, ticket = this.ticket(); if (!notice || this.opening) return; this.opening = true; this.noticeError = ''; this.noticeNeedsProject = false
      try { const resolved = await messageCenterRequest('target', { id: notice.id }); if (!this.valid(ticket) || this.selection !== notice.id) return; const target = normalizeMessageTarget(resolved.target || resolved); if (!target) throw new Error(this.$t('messageCenter.targetUnavailable')); const opened = await this.openTarget(target, notice.id, payload); if (opened === false) throw new Error(this.$t('messageCenter.openFailed')) }
      catch (error) { if (this.valid(ticket)) { this.noticeError = error.message || this.$t('messageCenter.openFailed'); this.noticeNeedsProject = !!error.projectRequired } }
      finally { if (this.valid(ticket)) this.opening = false }
    },
    async downloadAttachment(attachment) {
      const conversation = this.selectedConversation, ticket = this.ticket()
      try { const data = await this.im('download', { conversationId: conversation.id, attachmentId: attachment.id }, conversation); if (!this.valid(ticket)) return; if (typeof data.base64 !== 'string' || data.base64.length > 11184812 || !/^[A-Za-z0-9+/]*={0,2}$/.test(data.base64)) throw new Error(this.$t('messageCenter.attachmentUnavailable')); const bytes = Uint8Array.from(atob(data.base64), char => char.charCodeAt(0)); const url = URL.createObjectURL(new Blob([bytes])); const link = document.createElement('a'); link.href = url; link.download = String(data.name || attachment.name || 'attachment').replace(/[/\\\x00-\x1f]/g, '_'); link.click(); setTimeout(() => URL.revokeObjectURL(url), 1000) }
      catch (error) { if (this.valid(ticket)) this.state(conversation).error = error.message }
    },
    displayDate(date) { return date && Number.isFinite(new Date(date).getTime()) ? new Date(date).toLocaleString() : '-' },
  },
}
</script>
<style scoped>
.message-center { container: message-center / inline-size; display: flex; flex-direction: column; min-height: 0; height: 100%; background: var(--awd-surface); color: var(--awd-text); font-size: var(--awd-font-size-body, 13px); }
.message-center svg { width: 18px; height: 18px; fill: none; stroke: currentColor; stroke-width: 1.6; stroke-linecap: round; stroke-linejoin: round; flex: none; }
.center-heading { display: flex; align-items: center; justify-content: space-between; padding: 14px 20px; border-bottom: 1px solid var(--awd-border-subtle); gap: var(--awd-space-4, 16px); }
.center-heading-copy { min-width: 0; }
.center-heading h2 { font-size: 20px; line-height: 1.4; margin: 0; font-weight: 600; letter-spacing: .02em; }
.center-heading p { color: var(--awd-text-2); margin: 5px 0 0; font-size: 12px; line-height: 1.6; }
.refresh-button { display: flex; align-items: center; gap: 6px; flex: none; }
.refresh-button svg { width: 15px; height: 15px; }
.spinning { animation: refresh-spin 1s linear infinite; }
@keyframes refresh-spin { to { transform: rotate(360deg); } }
.center-body { display: grid; grid-template-columns: clamp(288px, 34%, 360px) minmax(0, 1fr); grid-template-rows: minmax(0, 1fr); min-height: 0; flex: 1; overflow: hidden; }
.center-list { display: flex; flex-direction: column; min-width: 0; min-height: 0; border-right: 1px solid var(--awd-border-subtle); }
.center-tabs { display: flex; gap: 4px; padding: var(--awd-space-4, 16px) var(--awd-space-3, 12px) 0; }
.center-tabs button { display: flex; align-items: center; justify-content: center; flex: 1; gap: 5px; padding: 7px 4px; background: transparent; border-color: transparent; white-space: nowrap; }
.center-tabs button[aria-selected=true] { background: var(--awd-accent-wash); color: var(--awd-accent-text); font-weight: 600; }
.category-count { font-size: 10px; line-height: 16px; min-width: 16px; border-radius: 8px; background: var(--awd-surface-2); padding: 0 3px; font-variant-numeric: tabular-nums; }
[aria-selected=true] .category-count { background: var(--awd-surface); }
.list-filters { padding: var(--awd-space-4, 16px); display: flex; flex-direction: column; gap: 10px; }
.project-filter { position: relative; display: block; }
.project-filter select { width: 100%; appearance: none; -webkit-appearance: none; padding-inline-end: 28px; border-color: var(--awd-border-subtle); background: var(--awd-bg); }
.project-filter .project-filter-chevron { position: absolute; inset-inline-end: 10px; top: 50%; width: 14px; height: 14px; transform: translateY(-50%); color: var(--awd-text-3); pointer-events: none; }
.search-field { position: relative; display: flex; align-items: center; }
.search-field svg { position: absolute; left: 10px; width: 15px; height: 15px; color: var(--awd-text-3); pointer-events: none; }
.center-search { padding-left: 32px; width: 100%; border-color: var(--awd-border-subtle); }
.list-actions { display: flex; gap: 6px; flex-wrap: wrap; padding: 0 var(--awd-space-4, 16px) var(--awd-space-3, 12px); }
.list-actions button { font-size: 11px; padding: 4px 7px; min-height: 28px; }
.list-scroll { min-height: 0; overflow: auto; flex: 1; padding: 0 var(--awd-space-2, 8px) var(--awd-space-2, 8px); }
.scope-agents { display: flex; flex-direction: column; gap: 4px; padding: 4px 4px 12px; border-bottom: 1px solid var(--awd-border-subtle); margin-bottom: 8px; }
.scope-agents > small { padding: 2px 8px; color: var(--awd-text-3); font-size: 11px; }
.scope-agents button { display: flex; align-items: center; justify-content: space-between; gap: 8px; border-color: transparent; background: transparent; text-align: left; }
.scope-agents button span { overflow-wrap: anywhere; min-width: 0; }
.scope-agents button small { color: var(--awd-text-2); flex: none; font-size: 11px; }
.inbox-row { display: flex; align-items: flex-start; gap: 8px; width: 100%; padding-block: 12px; padding-inline: 8px; text-align: start; border: 1px solid transparent; background: transparent; margin: 0 0 4px; }
.inbox-row:hover, .scope-agents button:hover { background: var(--awd-bg); }
.inbox-row.selected { background: var(--awd-accent-wash); border-color: var(--awd-border); }
.row-icon { display: grid; place-items: center; width: 28px; height: 28px; flex: none; border-radius: var(--awd-radius-dialog, 8px); background: var(--awd-bg); color: var(--awd-text-2); }
.row-icon.is-pending { color: var(--awd-accent-text); background: var(--awd-accent-wash); }
.row-icon.is-failed { color: var(--awd-danger-text); background: var(--awd-danger-soft); }
.selected .row-icon { background: var(--awd-surface); }
.row-content { display: flex; flex-direction: column; min-width: 0; flex: 1; gap: 6px; }
.row-title { display: flex; justify-content: space-between; gap: 8px; align-items: center; line-height: 1.55; }
.row-title-text { display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden; overflow-wrap: anywhere; }
.inbox-row.unread .row-title { font-weight: 600; }
.row-preview { overflow: hidden; white-space: nowrap; text-overflow: ellipsis; color: var(--awd-text-2); font-size: 12px; line-height: 1.5; }
.row-meta { display: flex; flex-wrap: nowrap; align-items: center; gap: 8px; min-width: 0; color: var(--awd-text-3); font-size: 11px; line-height: 1.5; }
.row-meta > span:first-child { display: flex; align-items: center; min-width: 0; flex: 1 1 auto; overflow: hidden; }
.row-meta-head { min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.row-meta-tail { flex: none; white-space: nowrap; }
.row-pending { color: var(--awd-accent-text); flex-shrink: 0; margin-inline-start: auto; white-space: nowrap; }
.row-pending.is-failed { color: var(--awd-danger-text); }
.unread-count { font-size: 10px; min-width: 17px; text-align: center; border-radius: 10px; padding: 0 4px; background: var(--awd-accent); color: var(--awd-text-on-accent); flex: none; }
.unread-dot { width: 6px; height: 6px; border-radius: 50%; background: var(--awd-accent); flex: none; }
.center-detail { position: relative; min-width: 0; min-height: 0; height: 100%; overflow: hidden; background: var(--awd-bg); }
.center-placeholder { height: 100%; display: flex; flex-direction: column; justify-content: center; align-items: center; padding: 28px; box-sizing: border-box; text-align: center; color: var(--awd-text-2); }
.placeholder-icon { display: grid; place-items: center; width: 60px; height: 60px; background: var(--awd-surface); border: 1px solid var(--awd-border-subtle); border-radius: var(--awd-radius-lg, 10px); margin-bottom: 20px; color: var(--awd-accent-text); }
.placeholder-icon svg { width: 28px; height: 28px; }
.center-placeholder h3 { font-size: 16px; font-weight: 500; margin: 0; color: var(--awd-text); }
.center-placeholder p { font-size: 12px; max-width: 260px; line-height: 1.8; margin: 10px 0 0; }
.center-settled .placeholder-icon.is-accepted { background: var(--awd-accent-soft); border-color: var(--awd-accent); color: var(--awd-accent-text); }
.settled-actions { display: flex; align-items: center; justify-content: center; flex-wrap: wrap; gap: 8px; margin-top: 16px; }
.center-empty { padding: 32px 12px; text-align: center; color: var(--awd-text-2); font-size: 12px; line-height: 1.7; }
.center-empty svg { width: 28px; height: 28px; color: var(--awd-text-3); }
.center-hint { font-size: 11px; color: var(--awd-text-2); line-height: 1.8; overflow-wrap: anywhere; margin: 0; padding: 4px 8px; }
.cloud-quiet { display: flex; align-items: center; flex-wrap: wrap; gap: 4px 8px; padding: 6px 24px; color: var(--awd-text-3); }
.cloud-quiet .text-button { min-height: 0; padding: 0; border: 0; background: transparent; color: var(--awd-accent-text); font-size: 11px; }
.cloud-quiet .text-button:hover { background: transparent; text-decoration: underline; }
.source-warning { padding: 10px 24px; margin: 0; background: var(--awd-warning-soft); color: var(--awd-warning-text); }
.recent-only { border-top: 1px solid var(--awd-border-subtle); margin: 0; padding: 10px 16px; }
.center-error { display: flex; gap: 8px; align-items: center; flex-wrap: wrap; font-size: 12px; color: var(--awd-danger-text, var(--awd-danger)); padding: 8px 12px; overflow-wrap: anywhere; margin: 12px 16px 0; border-inline-start: 3px solid var(--awd-danger-text, var(--awd-danger)); border-radius: var(--awd-radius-sm, 4px); background: var(--awd-danger-soft); }
.center-error > span { flex: 1; min-width: 120px; }
.create-form { display: flex; flex-wrap: wrap; gap: 6px; padding: 0 16px 12px; }
.create-form input { width: 100%; }
.list-loading { padding: 0 16px; color: var(--awd-text-2); font-size: 12px; }
.notice-detail { padding: 16px 20px 0; overflow: auto; box-sizing: border-box; height: 100%; }
.notice-paper { max-width: 720px; margin: 0 auto 24px; padding: var(--awd-space-6, 24px); border: 1px solid var(--awd-border-subtle); border-radius: var(--awd-radius-lg, 10px); background: var(--awd-surface); }
.notice-paper.is-assignment { display: flow-root; border: 0; padding: 20px 24px 0; }
.notice-paper.is-assignment > .center-error { margin: 0 0 16px; }
.empty-view-all-btn { margin-top: 8px; font-size: 12px; color: var(--awd-accent-text); border-color: var(--awd-border); }
.notice-source { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 12px; color: var(--awd-text-2); font-size: 12px; line-height: 1.6; overflow-wrap: anywhere; }
.notice-detail h3 { font-size: 22px; font-weight: 600; line-height: 1.5; margin: 18px 0 12px; overflow-wrap: anywhere; }
.notice-meta { display: flex; flex-wrap: wrap; gap: 4px 16px; font-size: 11px; color: var(--awd-text-3); line-height: 1.7; overflow-wrap: anywhere; }
.notice-body { white-space: pre-wrap; overflow-wrap: anywhere; line-height: 1.9; font-size: 14px; margin: 24px 0; }
.notice-state { font-size: 11px; padding: 3px 9px; border-radius: var(--awd-radius-sm, 4px); background: var(--awd-bg); }
.notice-state.is-pending { color: var(--awd-accent-text); background: var(--awd-accent-wash); }
.notice-footer { margin-top: 24px; padding-top: 20px; border-top: 1px solid var(--awd-border-subtle); }
.notice-footer .center-hint { margin: 0 0 16px; }
.notice-actions { display: flex; gap: 8px; flex-wrap: wrap; }
.notice-actions button { display: inline-flex; align-items: center; justify-content: center; gap: 8px; padding: 8px 14px; }
.notice-actions svg { width: 15px; height: 15px; }
.notice-back { display: none; }
.invite-result { position: absolute; bottom: 0; left: 0; right: 0; padding: 12px; background: var(--awd-surface); border: 1px solid var(--awd-border); display: flex; gap: 12px; align-items: center; flex-wrap: wrap; }
.invite-result code { user-select: all; overflow-wrap: anywhere; }
.invite-result strong, .invite-note { flex-basis: 100%; }
.invite-note { margin: 0; color: var(--awd-text-2); font-size: 12px; line-height: 1.6; }
.invite-field { display: flex; align-items: center; gap: 8px; }
.invite-actions { display: flex; gap: 8px; }
button, input, select { font: inherit; color: var(--awd-text); background: var(--awd-surface); border: 1px solid var(--awd-border); border-radius: var(--awd-radius-md, 6px); padding: 7px 10px; box-sizing: border-box; min-height: 32px; min-width: 0; max-width: 100%; line-height: 1.5; }
button { cursor: pointer; margin: 0; }
button::after { border: 0; }
button:hover { background: var(--awd-surface-2); }
button.primary { background: var(--awd-accent); border-color: var(--awd-accent); color: var(--awd-text-on-accent); }
button.primary:hover { background: var(--awd-accent-hover, var(--awd-accent)); }
button:disabled { cursor: default; opacity: .5; }
button:focus-visible, input:focus-visible, select:focus-visible { outline: 2px solid var(--awd-accent); outline-offset: 2px; }
input::placeholder { color: var(--awd-text-3); }
.visually-hidden { position: absolute; width: 1px; height: 1px; padding: 0; margin: -1px; overflow: hidden; clip-path: inset(50%); white-space: nowrap; }
@container message-center (max-width: 620px) {
  .center-body { grid-template-columns: minmax(0, 1fr); grid-template-rows: minmax(0, 1fr); }
  .center-list { border-right: 0; }
  .center-body:not(.has-selection) .center-detail { display: none; }
  .center-body.has-selection .center-list { display: none; }
  .notice-back { display: block; margin-bottom: 16px; }
  .notice-detail { padding: 16px 16px 0; }
  .notice-paper { margin-bottom: 16px; padding: 20px; }
  .notice-paper.is-assignment { padding: 18px 20px 0; }
  .notice-detail h3 { font-size: 18px; }
  .center-heading { padding: 16px; }
  .center-heading h2 { font-size: 18px; }
}
@container message-center (max-width: 300px) {
  .center-heading { gap: 8px; padding: 12px; }
  .center-heading p { display: none; }
  .refresh-button { padding: 6px; }
  .refresh-button svg { display: none; }
  .center-tabs { gap: 0; padding-inline: 8px; }
  .center-tabs button { font-size: 12px; gap: 3px; }
  .list-filters { padding: 12px; }
  .notice-detail { padding: 10px 10px 0; }
  .notice-paper { margin-bottom: 10px; padding: 14px; }
  .notice-paper.is-assignment { padding: 14px 14px 0; }
  .row-icon { display: none; }
}
@media (prefers-reduced-motion: reduce) { .spinning { animation: none; } }
.agent-avatar{width:30px;height:30px;flex:0 0 30px;padding:5px;box-sizing:border-box;border-radius:50%;background:var(--awd-accent-wash);color:var(--awd-accent)}.scope-agents button>span{flex:1}
</style>
