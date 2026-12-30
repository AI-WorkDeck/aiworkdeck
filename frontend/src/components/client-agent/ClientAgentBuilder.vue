<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- Client Q&A Assistant builder (dev-board#1896): interview steps, test chat, publish, and the to-dos clients send. -->
<template>
  <section class="ca-builder" :aria-label="$t('clientAgent.title')">
    <header class="ca-head">
      <div class="ca-head-text">
        <h2 class="ca-title">{{ $t('clientAgent.title') }}</h2>
        <p class="ca-sub">{{ $t('clientAgent.subtitle') }}</p>
      </div>
      <div class="ca-head-actions">
        <span class="ca-status" :class="'is-' + statusKey">{{ $t('clientAgent.status.' + statusKey) }}</span>
        <component :is="'button'" v-if="remote && remote.exists" type="button" class="ca-btn" :disabled="busy" @click="toggleStatus">
          {{ remote.status === 'ACTIVE' ? $t('clientAgent.pause') : $t('clientAgent.resume') }}
        </component>
        <component :is="'button'" type="button" class="ca-btn primary" :disabled="busy || !canPublish" @click="publish">
          {{ publishing ? $t('clientAgent.publishing') : (remote && remote.exists ? $t('clientAgent.republish') : $t('clientAgent.publish')) }}
        </component>
      </div>
    </header>

    <div v-if="consentNeeded" class="ca-notice"><CloudAiConsentCard blocked inline @answered="consentNeeded = !$event" /></div>
    <p v-if="loadError" class="ca-notice is-danger" role="alert">{{ loadError }}</p>
    <div v-if="outdated" class="ca-notice is-warning ca-updates" role="status">
      <p v-if="updates.blocked" class="ca-blocked">{{ $t('clientAgent.updates.blocked', { count: updates.blocked }) }}</p>
      <p v-if="updates.updates">{{ $t('clientAgent.updates.count', { count: updates.updates, time: formatTime(remote.publishedAt) }) }}</p>
      <component :is="'button'" type="button" class="ca-btn" :disabled="busy || !canPublish" @click="publish">{{ publishing ? $t('clientAgent.publishing') : $t('clientAgent.republish') }}</component>
      <component :is="'button'" v-if="updates.blocked" type="button" class="ca-btn" :disabled="busy" @click="toggleStatus">{{ $t('clientAgent.pause') }}</component>
    </div>
    <p v-if="unreadable" class="ca-notice is-warning" role="status">{{ $t('clientAgent.updates.unreadable', { count: unreadable }) }}</p>
    <p v-if="updatesFailed" class="ca-notice is-warning" role="status">{{ outdated || unreadable ? $t('clientAgent.updates.failedKept') : $t('clientAgent.updates.failed') }}</p>
    <p v-if="!linked && loaded" class="ca-notice">{{ $t('clientAgent.notLinked') }}</p>
    <p v-else-if="remoteError === 'unsupported'" class="ca-notice">{{ $t('clientAgent.remoteUnsupported') }}</p>
    <p v-else-if="remoteError" class="ca-notice">{{ $t('clientAgent.remoteUnreachable') }}</p>
    <p v-if="remote && remote.exists && remote.billingReady === false" class="ca-notice is-warning" role="status">
      <template v-if="remote.publishedByMe">
        {{ $t('clientAgent.billingNotReady') }}
        <component :is="'button'" type="button" class="ca-btn" :disabled="busy" @click="reconnect">{{ reconnecting ? $t('clientAgent.reconnecting') : $t('clientAgent.reconnect') }}</component>
      </template>
      <template v-else>{{ $t('clientAgent.billingNotReadyOther', { name: personalName(remote.publishedBy) || $t('account.defaultUserName') }) }}</template>
    </p>
    <p v-if="remote && remote.exists" class="ca-meta">
      {{ $t('clientAgent.publishedInfo', { count: remote.docCount, time: formatTime(remote.publishedAt), name: personalName(remote.publishedBy) || $t('account.defaultUserName') }) }}
      · {{ $t('clientAgent.billingNote') }}
    </p>

    <p v-if="unknown" class="ca-meta">{{ $t('clientAgent.updates.unknown') }}</p>
    <p v-if="remote && remote.exists && remote.noBalanceAt" class="ca-notice is-warning" role="status">
      {{ noBalanceText }}
    </p>
    <p v-if="limitState === 'unsupported'" class="ca-notice is-warning" role="status">{{ $t('clientAgent.limit.unsupported') }}</p>
    <p v-else-if="limitState === 'before'" class="ca-meta">{{ $t('clientAgent.limit.before', { amount: money(remote.limit.monthlyCents) }) }}</p>
    <div v-else-if="limitState === 'on'" class="ca-card ca-limit">
      <h3 class="ca-h3">{{ $t('clientAgent.limit.title') }}</h3>
      <div class="ca-row ca-limit-form">
        <component :is="'label'" for="ca-limit">{{ $t('clientAgent.limit.label') }}</component>
        <bdi>{{ remote.limit.currency === 'CNY' ? '¥' : '$' }}</bdi>
        <component :is="'input'" id="ca-limit" class="ca-input ca-limit-input" type="text" inputmode="decimal" dir="ltr" maxlength="9" :value="limitDraft" @input="limitDraft = $event.target.value" @keydown.enter="limitDraft !== savedLimit && saveLimit()" />
        <component :is="'button'" type="button" class="ca-btn" :disabled="busy || limitDraft === savedLimit" @click="saveLimit">{{ $t('clientAgent.limit.save') }}</component>
      </div>
      <p class="ca-hint">{{ $t('clientAgent.limit.total', { count: remote.limit.clients, amount: money(remote.limit.monthlyCents * remote.limit.clients) }) }}</p>
      <ul v-if="remote.limit.spent.length" class="ca-spent" :aria-label="$t('clientAgent.limit.thisMonth')">
        <li v-for="(row, i) in remote.limit.spent" :key="i">
          {{ $t('clientAgent.limit.spent', { name: row.clientName || $t('clientAgent.todo.unknownClient'), amount: money(row.cents) }) }}
          <span v-if="row.heldCents" class="ca-meta">{{ $t('clientAgent.limit.held', { amount: money(row.heldCents) }) }}</span>
          <span v-if="row.level" class="ca-chip is-open">{{ $t('clientAgent.limit.' + (row.level >= 100 ? 'reached' : row.level >= 90 ? 'short' : 'near')) }}</span>
        </li>
      </ul>
      <p v-else class="ca-hint">{{ $t('clientAgent.limit.none') }}</p>
      <p class="ca-hint">{{ $t('clientAgent.limit.hint') }}</p>
    </div>

    <div class="ca-body">
      <div class="ca-col ca-interview">
        <nav class="ca-steps" :aria-label="$t('clientAgent.stepOf', { n: step + 1, total: steps.length })">
          <component :is="'button'" v-for="(s, i) in steps" :key="s" type="button" class="ca-btn ca-step" :class="{ active: i === step }" :aria-current="i === step ? 'step' : undefined" @click="goStep(i)">
            <span class="ca-step-n">{{ i + 1 }}</span>{{ $t('clientAgent.steps.' + s) }}
          </component>
        </nav>

        <div class="ca-card">
          <p class="ca-stepof">{{ $t('clientAgent.stepOf', { n: step + 1, total: steps.length }) }}</p>
          <template v-if="steps[step] === 'identity'">
            <label class="ca-q" for="ca-name">{{ $t('clientAgent.q.name') }}</label>
            <component :is="'input'" id="ca-name" class="ca-input" maxlength="40" :value="def.name" :placeholder="$t('clientAgent.q.namePlaceholder')" @input="def.name = $event.target.value" />
            <label class="ca-q" for="ca-lawyer">{{ $t('clientAgent.q.lawyerName') }}</label>
            <component :is="'input'" id="ca-lawyer" class="ca-input" maxlength="60" :value="def.lawyerName" :placeholder="$t('clientAgent.q.lawyerNamePlaceholder')" @input="def.lawyerName = $event.target.value" />
            <label class="ca-q" for="ca-greeting">{{ $t('clientAgent.q.greeting') }}</label>
            <textarea id="ca-greeting" v-model="def.greeting" class="ca-input" rows="3" maxlength="500" :placeholder="$t('clientAgent.q.greetingPlaceholder')"></textarea>
          </template>
          <template v-else-if="steps[step] === 'knowledge'">
            <p class="ca-q">{{ $t('clientAgent.q.folders') }}</p>
            <p class="ca-hint">{{ $t('clientAgent.q.foldersHint') }}</p>
            <p v-if="vaultName" class="ca-hint">{{ $t('clientAgent.vault.current', { name: vaultName }) }}</p>
            <p v-if="foldersLoading" class="ca-hint" role="status">{{ $t('clientAgent.vault.loading') }}</p>
            <p v-else-if="foldersError" class="ca-notice is-danger">{{ foldersError }}</p>
            <p v-else-if="!folders.length" class="ca-hint">{{ $t('clientAgent.vault.empty') }}</p>
            <ul v-else class="ca-folders">
              <li v-for="f in folders" :key="f.path" :style="{ paddingInlineStart: depth(f.path) + 'em' }">
                <label class="ca-folder">
                  <component :is="'input'" type="checkbox" :checked="def.folders.includes(f.path)" @change="toggleFolder(f.path, $event.target.checked)" />
                  <span class="ca-folder-name">{{ leaf(f.path) }}</span>
                  <span class="ca-folder-count">{{ $t('clientAgent.vault.notes', { count: f.notes }) }}</span>
                </label>
              </li>
            </ul>
            <p v-if="def.folders.length" class="ca-hint">{{ $t('clientAgent.vault.selected', { count: def.folders.length }) }}</p>
          </template>
          <template v-else-if="steps[step] === 'scope'">
            <label class="ca-q" for="ca-audience">{{ $t('clientAgent.q.audience') }}</label>
            <textarea id="ca-audience" v-model="def.audience" class="ca-input" rows="3" maxlength="1000" :placeholder="$t('clientAgent.q.audiencePlaceholder')"></textarea>
            <label class="ca-q" for="ca-scope">{{ $t('clientAgent.q.scope') }}</label>
            <textarea id="ca-scope" v-model="def.scope" class="ca-input" rows="4" maxlength="2000" :placeholder="$t('clientAgent.q.scopePlaceholder')"></textarea>
          </template>
          <template v-else-if="steps[step] === 'escalate'">
            <label class="ca-q" for="ca-escalate">{{ $t('clientAgent.q.escalate') }}</label>
            <textarea id="ca-escalate" v-model="def.escalate" class="ca-input" rows="5" maxlength="2000" :placeholder="$t('clientAgent.q.escalatePlaceholder')"></textarea>
            <p class="ca-hint">{{ $t('clientAgent.q.escalateBuiltIn') }}</p>
          </template>
          <template v-else>
            <label class="ca-q" for="ca-tone">{{ $t('clientAgent.q.tone') }}</label>
            <textarea id="ca-tone" v-model="def.tone" class="ca-input" rows="2" maxlength="300" :placeholder="$t('clientAgent.q.tonePlaceholder')"></textarea>
          </template>
          <div class="ca-card-actions">
            <component :is="'button'" type="button" class="ca-btn" :disabled="step === 0" @click="goStep(step - 1)">{{ $t('clientAgent.prev') }}</component>
            <component :is="'button'" type="button" class="ca-btn" :disabled="busy" @click="saveDraft(true)">{{ $t('clientAgent.saveDraft') }}</component>
            <component :is="'button'" type="button" class="ca-btn primary" :disabled="step === steps.length - 1" @click="goStep(step + 1)">{{ $t('clientAgent.next') }}</component>
          </div>
        </div>

        <div v-if="remote && remote.exists" class="ca-card ca-todos">
          <div class="ca-row">
            <h3 class="ca-h3">{{ $t('clientAgent.todo.title') }}</h3>
            <span v-if="openCount" class="ca-pill">{{ $t('clientAgent.todo.count', { count: openCount }) }}</span>
            <component :is="'button'" type="button" class="ca-btn link" @click="loadTodos">{{ $t('clientAgent.todo.refresh') }}</component>
          </div>
          <p v-if="!todos.length" class="ca-hint">{{ $t('clientAgent.todo.empty') }}</p>
          <article v-for="item in todos" :key="item.id" class="ca-todo" :class="{ done: item.status === 'DONE' }">
            <div class="ca-todo-meta">
              <strong>{{ item.clientName || $t('clientAgent.todo.unknownClient') }}</strong>
              <time :datetime="item.createdAt">{{ formatTime(item.createdAt) }}</time>
              <span class="ca-chip" :class="item.status === 'DONE' ? 'is-done' : 'is-open'">{{ item.status === 'DONE' ? $t('clientAgent.todo.done') : $t('clientAgent.todo.open') }}</span>
              <span class="ca-reason">{{ reasonText(item.reasonCode || item.reason) }}</span>
            </div>
            <p class="ca-todo-q">{{ item.question }}</p>
            <p v-if="item.reply" class="ca-hint">{{ $t('clientAgent.todo.yourReply', { text: item.reply }) }}</p>
            <div v-if="item.status !== 'DONE'" class="ca-todo-reply">
              <textarea v-model="replies[item.id]" class="ca-input" rows="2" maxlength="4000" :placeholder="$t('clientAgent.todo.replyPlaceholder')"></textarea>
              <div class="ca-card-actions">
                <component :is="'button'" type="button" class="ca-btn" :disabled="busy" @click="resolve(item, false)">{{ $t('clientAgent.todo.markDone') }}</component>
                <component :is="'button'" type="button" class="ca-btn primary" :disabled="busy || !(replies[item.id] || '').trim()" @click="resolve(item, true)">{{ $t('clientAgent.todo.replyAndDone') }}</component>
              </div>
            </div>
          </article>
          <div class="ca-danger-zone">
            <component :is="'button'" type="button" class="ca-btn link danger" :disabled="busy" @click="remove">{{ $t('clientAgent.remove') }}</component>
          </div>
        </div>
      </div>

      <div class="ca-col ca-test">
        <div class="ca-row">
          <h3 class="ca-h3">{{ $t('clientAgent.test.title') }}</h3>
          <component :is="'button'" type="button" class="ca-btn link" :disabled="testing || !testTurns.length" @click="testTurns = []">{{ $t('clientAgent.test.clear') }}</component>
        </div>
        <p class="ca-hint">{{ $t('clientAgent.test.hint') }}</p>
        <div ref="testList" class="ca-chat" role="log" aria-live="polite">
          <p v-if="def.greeting" class="ca-bubble ai">{{ def.greeting }}</p>
          <p v-if="!testTurns.length" class="ca-hint ca-center">{{ $t('clientAgent.test.empty') }}</p>
          <template v-for="(turn, i) in testTurns" :key="i">
            <div class="ca-bubble mine"><span class="ca-who">{{ $t('clientAgent.test.you') }}</span>{{ turn.question }}</div>
            <div v-if="turn.pending" class="ca-bubble ai pending">{{ $t('clientAgent.test.sending') }}</div>
            <div v-else-if="turn.error" class="ca-bubble ai error" role="alert">{{ turn.error }}</div>
            <div v-else class="ca-bubble ai">
              <span class="ca-who">{{ displayName }} <span class="ca-ai">{{ $t('clientAgent.portal.badge') }}</span>
                <span class="ca-chip" :class="turn.outcome === 'ANSWERED' ? 'is-done' : 'is-open'">{{ turn.outcome === 'ANSWERED' ? $t('clientAgent.test.answered') : $t('clientAgent.test.escalated') }}</span>
              </span>
              <span class="ca-text">{{ turn.answer }}</span>
              <span v-if="turn.outcome !== 'ANSWERED' && turn.reason" class="ca-reason">{{ reasonText(turn.reason) }}</span>
              <span v-if="turn.sources && turn.sources.length" class="ca-sources">{{ $t('clientAgent.sources', { list: turn.sources.join(' · ') }) }}</span>
            </div>
          </template>
        </div>
        <p v-if="!def.folders.length" class="ca-hint">{{ $t('clientAgent.test.needFolders') }}</p>
        <div class="ca-compose">
          <textarea v-model="testDraft" class="ca-input" rows="2" maxlength="1000" :placeholder="$t('clientAgent.test.placeholder')" :aria-label="$t('clientAgent.test.placeholder')" @keydown.enter.exact.prevent="sendTest"></textarea>
          <component :is="'button'" type="button" class="ca-btn primary" :disabled="testing || !testDraft.trim()" @click="sendTest">{{ testing ? $t('clientAgent.test.sending') : $t('clientAgent.test.send') }}</component>
        </div>
      </div>
    </div>
  </section>
</template>

<script>
import { personalName } from '@/utils/editorAuthor.js'
import {
  clientAgentFolders, clientAgentProject, clientAgentUpdates, saveClientAgentDraft, testClientAgent, publishClientAgent,
  setClientAgentStatus, setClientAgentLimit, deleteClientAgent, clientAgentEscalations, resolveClientAgentEscalation,
} from '@/services/clientAgent.js'
import { reconnectOfficialCloud } from '@/services/api.js'
import { getAppLanguage } from '@/utils/appLanguage.js'
import { formatMoney } from '@/utils/assignmentFormat.js'
import { errorText } from '@/utils/errorToast.js'
import { topUpClosed } from '@/utils/siteLinks.js'
import { requireCloudConsent } from '@/services/cloudAiConsent.js'
import CloudAiConsentCard from '@/components/account/CloudAiConsentCard.vue'

const STEPS = ['identity', 'knowledge', 'scope', 'escalate', 'tone']
const EMPTY = () => ({ name: '', greeting: '', audience: '', scope: '', escalate: '', tone: '', lawyerName: '', folders: [] })

export default {
  name: 'ClientAgentBuilder',
  components: { CloudAiConsentCard },
  props: {
    projectId: { type: [Number, String], required: true },
  },
  data: () => ({
    steps: STEPS, step: 0, def: EMPTY(), loaded: false, loadError: '', linked: false, remote: null, remoteError: '',
    folders: [], foldersLoading: false, foldersError: '', vaultName: '', busy: false, publishing: false, reconnecting: false,
    testTurns: [], testDraft: '', testing: false, todos: [], replies: {}, savedJson: '', todoTimer: null, consentNeeded: false, limitDraft: '', updates: null, updatesFailed: false,
  }),
  computed: {
    // 站点不卖充值时换第二套说法：请联系运营方（与 TopUp.java 同一条规则）
    noBalanceText() {
      const closed = topUpClosed()
      if (this.remote.publishedByMe) return this.$t(closed ? 'clientAgent.noBalanceNoTopUp' : 'clientAgent.noBalance')
      const name = personalName(this.remote.publishedBy) || this.$t('account.defaultUserName')
      return this.$t(closed ? 'clientAgent.noBalanceOtherNoTopUp' : 'clientAgent.noBalanceOther', { name })
    },
    statusKey() { return this.remote && this.remote.exists ? this.remote.status : 'draft' },
    canPublish() { return this.linked && !this.remoteError && this.def.folders.length > 0 },
    // An older case library sends no limit at all: say that nothing holds the cost back yet (dev-board#3010).
    limitState() {
      if (!this.remote) return ''
      if (this.remote.limit) return this.remote.exists ? 'on' : 'before'
      return this.remote.exists ? 'unsupported' : ''
    },
    // Notes changed after publishing while clients still get the old copy (dev-board#3010); a paused assistant shows them nothing.
    outdated() { return !!(this.remote && this.remote.exists && this.remote.status === 'ACTIVE' && this.updates && this.updates.known && (this.updates.updates || this.updates.blocked)) },
    unreadable() { return (this.remote && this.remote.exists && this.remote.status === 'ACTIVE' && this.updates && this.updates.known && this.updates.unreadable) || 0 },
    // An older case library cannot tell which version clients see: "not upgraded" already says it, publishing again would not help.
    unknown() { return !!(this.remote && this.remote.exists && this.updates && !this.updates.known) && this.limitState !== 'unsupported' },
    savedLimit() { return this.remote && this.remote.limit ? String(this.remote.limit.monthlyCents / 100) : '' },
    openCount() { return this.todos.filter(t => t.status !== 'DONE').length },
    displayName() { return this.def.name || this.$t('clientAgent.portal.tab') },
  },
  watch: { projectId() { this.load() }, savedLimit: { immediate: true, handler(value) { this.limitDraft = value } } },
  mounted() {
    this.load()
    this.agreed({ opening: true })
    this.loadFolders()
    this.todoTimer = setInterval(() => { if (this.remote && this.remote.exists && !this.busy) { this.loadTodos(); this.loadUpdates() } }, 30000)
  },
  beforeUnmount() { clearInterval(this.todoTimer); this.saveDraft(false) },
  methods: {
    personalName,
    // 助手在云端用 AI：打开时问一次；没有同意就在页顶留一句话和「同意」（dev-board#2650）
    async agreed(options) {
      try { await requireCloudConsent(options); this.consentNeeded = false; return true } catch (e) { this.consentNeeded = true; return false }
    },
    async load() {
      this.loadError = ''
      try {
        const r = await clientAgentProject(this.projectId)
        this.linked = !!r.linked
        this.remote = r.remote || null
        this.remoteError = r.remoteError || ''
        const source = r.draft || (r.remote && r.remote.definition) || null
        this.def = { ...EMPTY(), ...(source || {}), folders: [...((source && source.folders) || [])] }
        this.savedJson = JSON.stringify(this.def)
        this.updates = null; this.updatesFailed = false
        if (this.remote && this.remote.exists) { this.loadTodos(); this.loadUpdates() }
      } catch (e) {
        this.loadError = errorText(e, this.$t('clientAgent.errors.loadFailed'))
      } finally { this.loaded = true }
    },
    async loadFolders() {
      this.foldersLoading = true; this.foldersError = ''
      try {
        const r = await clientAgentFolders()
        this.folders = r.folders || []
        this.vaultName = r.scopeName || ''
      } catch (e) { this.foldersError = this.$t('clientAgent.vault.unavailable') } finally { this.foldersLoading = false }
    },
    async loadTodos() {
      try { this.todos = await clientAgentEscalations(this.projectId) || [] } catch (e) { /* the next refresh says what's wrong */ }
    },
    async loadUpdates() {
      const projectId = this.projectId, { agentId, version } = this.remote
      let updates = null
      try { updates = await clientAgentUpdates(projectId, agentId, version) } catch (e) { /* said below; the next refresh tries again */ }
      if (projectId !== this.projectId || !this.remote || agentId !== this.remote.agentId || version !== this.remote.version) return
      this.updatesFailed = !updates
      if (updates) this.updates = updates
    },
    depth(path) { return (path.split('/').length - 1) * 1.2 },
    leaf(path) { return path.split('/').pop() },
    toggleFolder(path, on) {
      const set = new Set(this.def.folders)
      if (on) set.add(path); else set.delete(path)
      this.def.folders = [...set]
    },
    goStep(i) { if (i < 0 || i >= this.steps.length) return; this.step = i; this.saveDraft(false) },
    async saveDraft(announce) {
      const json = JSON.stringify(this.def)
      if (!announce && json === this.savedJson) return
      try {
        await saveClientAgentDraft(this.projectId, this.def)
        this.savedJson = json
        if (announce) uni.showToast({ title: this.$t('clientAgent.savedToast'), icon: 'none' })
      } catch (e) { if (announce) this.toastError(e) }
    },
    async sendTest() {
      const question = this.testDraft.trim()
      if (!question || this.testing || !await this.agreed() || this.testing) return
      const history = this.testTurns.filter(t => t.outcome === 'ANSWERED').map(t => ({ question: t.question, answer: t.answer }))
      const turn = { question, pending: true }
      this.testTurns.push(turn); this.testDraft = ''; this.testing = true; this.scrollTest()
      try {
        const r = await testClientAgent(this.projectId, this.def, question, history)
        Object.assign(turn, { pending: false, outcome: r.outcome, answer: r.answer, reason: r.reason, sources: r.sources || [] })
      } catch (e) {
        Object.assign(turn, { pending: false, error: errorText(e, this.$t('clientAgent.errors.actionFailed')) })
      } finally { this.testing = false; this.scrollTest() }
    },
    async publish() {
      if (this.busy || !this.canPublish || !await this.agreed() || this.busy) return
      this.busy = true; this.publishing = true
      try {
        this.remote = await publishClientAgent(this.projectId, this.def)
        this.savedJson = JSON.stringify(this.def)
        uni.showToast({ title: this.$t('clientAgent.publishedToast'), icon: 'none' })
        this.updates = null; this.updatesFailed = false
        this.loadTodos(); this.loadUpdates()
      } catch (e) { this.toastError(e) } finally { this.busy = false; this.publishing = false }
    },
    // dev-board#2001: the case library gets the publisher's AI channel when the account is bridged; signing in
    // again does not re-bridge, an explicit reconnect does. Then re-read billingReady (computed live on the server).
    async reconnect() {
      this.busy = true; this.reconnecting = true
      try {
        await reconnectOfficialCloud()
      } catch (e) {
        uni.showToast({ title: errorText(e, this.$t('clientAgent.errors.reconnectFailed')), icon: 'none' })
        return
      } finally { this.busy = false; this.reconnecting = false }
      await this.load()
      const ready = !(this.remote && this.remote.exists && this.remote.billingReady === false)
      uni.showToast({ title: this.$t(ready ? 'clientAgent.reconnectedReady' : 'clientAgent.reconnectedNotReady'), icon: 'none' })
    },
    async toggleStatus() {
      if (this.busy || !this.remote) return
      this.busy = true
      try { this.remote = await setClientAgentStatus(this.projectId, this.remote.status === 'ACTIVE' ? 'PAUSED' : 'ACTIVE') }
      catch (e) { this.toastError(e) } finally { this.busy = false }
    },
    money(cents) { return formatMoney(cents, this.remote.limit.currency) },
    async saveLimit() {
      if (this.busy) return
      const text = this.limitDraft.trim().replace(',', '.')
      const cents = /^\d+(\.\d{1,2})?$/.test(text) ? Math.round(Number(text) * 100) : -1
      const max = this.remote.limit.maxCents
      if (cents < 0 || cents > max) { uni.showToast({ title: this.$t('clientAgent.limit.invalid', { max: max / 100 }), icon: 'none' }); return }
      this.busy = true
      try {
        this.remote = await setClientAgentLimit(this.projectId, cents)
        this.limitDraft = this.savedLimit
        uni.showToast({ title: this.$t('clientAgent.limit.saved'), icon: 'none' })
      } catch (e) { this.toastError(e) } finally { this.busy = false }
    },
    remove() {
      uni.showModal({
        title: this.$t('clientAgent.remove'), content: this.$t('clientAgent.removeConfirm'),
        success: async res => {
          if (!res.confirm) return
          this.busy = true
          try { await deleteClientAgent(this.projectId); this.remote = { exists: false }; this.updates = null; this.updatesFailed = false; this.todos = []; uni.showToast({ title: this.$t('clientAgent.removedToast'), icon: 'none' }) }
          catch (e) { this.toastError(e) } finally { this.busy = false }
        },
      })
    },
    async resolve(item, withReply) {
      if (this.busy) return
      this.busy = true
      try {
        const updated = await resolveClientAgentEscalation(this.projectId, item.id, withReply ? (this.replies[item.id] || '').trim() : '')
        Object.assign(item, updated || { status: 'DONE' })
        delete this.replies[item.id]
      } catch (e) { this.toastError(e) } finally { this.busy = false }
    },
    reasonText(reason) { return reason ? this.$t('clientAgent.reasons.' + reason) : '' },
    toastError(e) { uni.showToast({ title: errorText(e, this.$t('clientAgent.errors.actionFailed')), icon: 'none' }) },
    scrollTest() { this.$nextTick(() => { const el = this.$refs.testList; if (el) el.scrollTop = el.scrollHeight }) },
    formatTime(value) {
      const date = new Date(value)
      return Number.isNaN(date.getTime()) ? '' : date.toLocaleString(getAppLanguage(), { month: 'numeric', day: 'numeric', hour: '2-digit', minute: '2-digit', hour12: false })
    },
  },
}
</script>

<style scoped>
.ca-builder { height: 100%; overflow-y: auto; box-sizing: border-box; padding: var(--awd-space-5); display: flex; flex-direction: column; gap: var(--awd-space-3); background: var(--awd-bg); color: var(--awd-text); }
.ca-head { display: flex; flex-wrap: wrap; gap: var(--awd-space-3); align-items: flex-start; justify-content: space-between; }
.ca-head-text { flex: 1 1 320px; min-width: 0; }
.ca-title { margin: 0; font-size: var(--awd-font-size-title); }
.ca-sub, .ca-hint, .ca-meta, .ca-stepof { margin: var(--awd-space-1) 0 0; color: var(--awd-text-2); font-size: 0.92em; line-height: 1.5; }
.ca-center { text-align: center; }
.ca-head-actions { display: flex; gap: var(--awd-space-2); align-items: center; flex-wrap: wrap; }
.ca-status { padding: 2px 10px; border-radius: 999px; background: var(--awd-surface-2); color: var(--awd-text-2); font-size: 0.92em; }
.ca-status.is-ACTIVE { background: var(--awd-accent-soft); color: var(--awd-accent-text); }
.ca-status.is-PAUSED { background: var(--awd-warning-soft); color: var(--awd-warning-text); }
.ca-notice { margin: 0; padding: var(--awd-space-2) var(--awd-space-3); border-radius: var(--awd-radius-sm); background: var(--awd-surface-2); font-size: 0.92em; }
.ca-notice.is-warning { background: var(--awd-warning-soft); color: var(--awd-warning-text); }
.ca-updates { display: flex; flex-wrap: wrap; align-items: center; gap: var(--awd-space-2); }
.ca-updates p { margin: 0; flex: 1 1 100%; }
.ca-blocked { font-weight: 600; }
.ca-notice.is-danger { background: var(--awd-danger-soft); color: var(--awd-danger-text); }
.ca-body { display: flex; flex-wrap: wrap; gap: var(--awd-space-4); align-items: stretch; }
.ca-col { flex: 1 1 360px; min-width: 0; display: flex; flex-direction: column; gap: var(--awd-space-3); }
.ca-steps { display: flex; flex-wrap: wrap; gap: var(--awd-space-1); }
.ca-step { display: inline-flex; align-items: center; gap: var(--awd-space-1); }
.ca-step.active { border-color: var(--awd-accent); color: var(--awd-accent-text); background: var(--awd-accent-wash); }
.ca-step-n { display: inline-flex; width: 1.5em; height: 1.5em; align-items: center; justify-content: center; border-radius: 999px; background: var(--awd-surface-3); font-size: 0.85em; }
.ca-card { padding: var(--awd-space-4); border: 1px solid var(--awd-border); border-radius: var(--awd-radius-md); background: var(--awd-surface); display: flex; flex-direction: column; gap: var(--awd-space-2); }
.ca-q { margin: var(--awd-space-2) 0 0; font-weight: 600; }
.ca-input { width: 100%; box-sizing: border-box; padding: var(--awd-space-2) var(--awd-space-3); font: inherit; color: var(--awd-text); background: var(--awd-surface); border: 1px solid var(--awd-border); border-radius: var(--awd-radius-sm); resize: vertical; }
.ca-card-actions { display: flex; gap: var(--awd-space-2); justify-content: flex-end; flex-wrap: wrap; margin-top: var(--awd-space-2); }
.ca-limit-form { flex-wrap: wrap; }
.ca-limit-input { width: 8em; }
.ca-spent { list-style: none; margin: 0; padding: 0; line-height: 1.6; overflow-wrap: anywhere; }
.ca-folders { list-style: none; margin: 0; padding: 0; max-height: 280px; overflow-y: auto; border: 1px solid var(--awd-border-subtle); border-radius: var(--awd-radius-sm); }
.ca-folder { display: flex; gap: var(--awd-space-2); align-items: center; padding: var(--awd-space-1) var(--awd-space-2); cursor: pointer; }
.ca-folder-name { flex: 1 1 auto; min-width: 0; overflow-wrap: anywhere; }
.ca-folder-count { color: var(--awd-text-3); font-size: 0.85em; }
.ca-row { display: flex; align-items: center; gap: var(--awd-space-2); }
.ca-h3 { margin: 0; font-size: var(--awd-font-size-body); flex: 1 1 auto; }
.ca-pill { padding: 0 8px; border-radius: 999px; background: var(--awd-warning-soft); color: var(--awd-warning-text); font-size: 0.85em; }
.ca-todo { padding: var(--awd-space-3) 0; border-top: 1px solid var(--awd-border-subtle); }
.ca-todo.done { opacity: 0.75; }
.ca-todo-meta { display: flex; flex-wrap: wrap; gap: var(--awd-space-2); align-items: baseline; font-size: 0.92em; color: var(--awd-text-2); }
.ca-todo-meta strong { color: var(--awd-text); }
.ca-todo-q { margin: var(--awd-space-1) 0; white-space: pre-wrap; overflow-wrap: anywhere; }
.ca-chip { padding: 0 8px; border-radius: 999px; font-size: 0.85em; }
.ca-chip.is-open { background: var(--awd-warning-soft); color: var(--awd-warning-text); }
.ca-chip.is-done { background: var(--awd-accent-soft); color: var(--awd-accent-text); }
.ca-reason { color: var(--awd-text-3); font-size: 0.85em; }
.ca-danger-zone { display: flex; justify-content: flex-end; padding-top: var(--awd-space-2); }
.ca-test { border: 1px solid var(--awd-border); border-radius: var(--awd-radius-md); background: var(--awd-surface); padding: var(--awd-space-4); }
.ca-chat { flex: 1 1 auto; min-height: 280px; max-height: 520px; overflow-y: auto; display: flex; flex-direction: column; gap: var(--awd-space-2); padding: var(--awd-space-1); }
.ca-bubble { margin: 0; max-width: 88%; align-self: flex-start; padding: var(--awd-space-2) var(--awd-space-3); border-radius: var(--awd-radius-md); background: var(--awd-surface-2); display: flex; flex-direction: column; gap: var(--awd-space-1); white-space: pre-wrap; overflow-wrap: anywhere; }
.ca-bubble.mine { align-self: flex-end; background: var(--awd-accent-soft); }
.ca-bubble.pending { color: var(--awd-text-2); }
.ca-bubble.error { background: var(--awd-danger-soft); color: var(--awd-danger-text); }
.ca-who { font-size: 0.85em; color: var(--awd-text-2); display: inline-flex; gap: var(--awd-space-1); align-items: center; flex-wrap: wrap; }
.ca-ai { padding: 0 6px; border-radius: 999px; border: 1px solid var(--awd-border-strong); font-size: 0.8em; }

.ca-text { display: block; }
.ca-todo-reply { margin-top: var(--awd-space-1); }
.ca-todo-reply .ca-input, .ca-compose .ca-input { height: 4.5em; }
.ca-sources { font-size: 0.85em; color: var(--awd-text-3); }
.ca-compose { display: flex; gap: var(--awd-space-2); align-items: flex-end; }
.ca-btn { margin: 0; font-size: var(--awd-font-size-body); min-height: var(--awd-control-height); padding: 4px 14px; line-height: 1.4; cursor: pointer; border: 1px solid var(--awd-border-strong); border-radius: var(--awd-radius-sm); background: var(--awd-surface); color: var(--awd-text); font-family: inherit; white-space: nowrap; }
.ca-btn:disabled { opacity: 0.45; cursor: default; }
.ca-btn.primary { background: var(--awd-accent); color: var(--awd-text-on-accent); border-color: var(--awd-accent); font-weight: 600; }
.ca-btn.link { min-height: 0; padding: 2px 6px; border: 0; background: transparent; color: var(--awd-accent-text); }
.ca-btn.link.danger { color: var(--awd-danger-text); }
</style>
