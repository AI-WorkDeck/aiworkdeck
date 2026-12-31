<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- Client portal: the lawyer's AI Q&A assistant (dev-board#1896). Always labelled as AI; "ask my lawyer" on every answer. -->
<template>
  <section class="agent-chat" :aria-label="info.name || $t('clientAgent.portal.tab')">
    <header class="agent-head">
      <h3 class="agent-title">{{ info.name || $t('clientAgent.portal.tab') }} <span class="agent-badge">{{ $t('clientAgent.portal.badge') }}</span></h3>
      <p class="agent-disclaimer" role="note">{{ $t('clientAgent.portal.disclaimer') }}</p>
    </header>

    <p v-if="error" class="agent-error" role="alert">{{ error }}</p>

    <div ref="list" class="agent-list" role="log" aria-live="polite">
      <article v-if="info.greeting" class="agent-msg ai">
        <div class="agent-meta"><strong>{{ $t('clientAgent.portal.aiLabel', { name: info.name }) }}</strong></div>
        <p class="agent-text">{{ info.greeting }}</p>
      </article>
      <article v-for="m in messages" :key="m.id" class="agent-msg" :class="kind(m)">
        <div class="agent-meta">
          <strong>{{ author(m) }}</strong>
          <time :datetime="m.createdAt">{{ formatTime(m.createdAt) }}</time>
          <span v-if="m.role === 'AI' && m.escalated" class="agent-chip">{{ $t('clientAgent.portal.askedLawyer') }}</span>
        </div>
        <p v-if="m.status === 'pending'" class="agent-text agent-pending">{{ $t('clientAgent.portal.thinking') }}</p>
        <p v-else-if="m.status === 'failed'" class="agent-text agent-pending">{{ $t('clientAgent.portal.failed') }}</p>
        <p v-else class="agent-text">{{ m.text }}</p>
        <p v-if="m.sources && m.sources.length" class="agent-sources">{{ $t('clientAgent.sources', { list: m.sources.join(' · ') }) }}</p>
        <div v-if="m.role === 'AI' && m.status === 'done' && !m.escalated" class="agent-actions">
          <button type="button" class="text-button" :disabled="escalating === m.id || stopped" @click="askLawyer(m)">{{ $t('clientAgent.portal.askLawyer') }}</button>
        </div>
      </article>
    </div>

    <form v-if="!stopped" class="agent-compose" @submit.prevent="send">
      <textarea
        v-model="draft"
        class="agent-input"
        rows="2"
        :maxlength="maxChars"
        :placeholder="$t('clientAgent.portal.placeholder')"
        :aria-label="$t('clientAgent.portal.placeholder')"
        :disabled="sending || waiting"
        @keydown.enter.exact.prevent="send"
      ></textarea>
      <div class="agent-compose-actions">
        <button type="button" class="primary" :disabled="sending || waiting || !draft.trim()" @click="send">{{ sending ? $t('clientAgent.portal.sending') : $t('clientAgent.portal.send') }}</button>
      </div>
    </form>
  </section>
</template>

<script>
import { portalAgentMessages, portalAgentAsk, portalAgentEscalate } from '@/services/clientAgent.js'
import { getAppLanguage } from '@/utils/appLanguage.js'
import { errorTextFor, isRawTechnicalText } from '@/utils/userMessage.js'

const FAST_MS = 2000
const SLOW_MS = 15000
const MAX_CHARS = 1000
const REFUSALS = new Set(['CODE_INACTIVE', 'ACCESS_REVOKED', 'GENERIC_CODE', 'OUT_OF_SCOPE', 'ACTION_NOT_ALLOWED', 'CASE_CLOSED'])

export default {
  name: 'ClientAgentChat',
  emits: ['access-revoked'],
  props: {
    connectionId: { type: String, required: true },
    info: { type: Object, required: true },
  },
  data: () => ({ messages: [], draft: '', sending: false, escalating: null, error: '', stopped: false, timer: null, maxChars: MAX_CHARS }),
  computed: {
    waiting() { return this.messages.some(m => m.status === 'pending') },
  },
  async mounted() {
    try {
      const page = await portalAgentMessages(this.connectionId)
      this.messages = page.messages || []
      this.scrollToEnd()
    } catch (e) { this.stop(e) }
    this.schedule()
  },
  beforeUnmount() { clearTimeout(this.timer) },
  methods: {
    schedule() {
      clearTimeout(this.timer)
      if (!this.stopped) this.timer = setTimeout(() => this.poll(), this.waiting ? FAST_MS : SLOW_MS)
    },
    lastId() { return this.messages.reduce((max, m) => Math.max(max, m.id || 0), 0) },
    merge(rows) {
      let added = false
      for (const row of rows || []) {
        const i = this.messages.findIndex(m => m.id === row.id)
        if (i >= 0) this.messages.splice(i, 1, row)
        else { this.messages.push(row); added = true }
      }
      if (added) this.messages.sort((a, b) => a.id - b.id)
      return added
    },
    async poll() {
      if (this.stopped) return
      try {
        const pending = this.messages.filter(m => m.status === 'pending').map(m => m.id)
        const page = await portalAgentMessages(this.connectionId, this.lastId(), pending)
        const before = this.messages.length
        this.merge(page.updated)
        this.merge(page.messages)
        if (this.messages.length !== before || pending.length) this.scrollToEnd()
        if (this.error && !this.stopped) this.error = ''
      } catch (e) { this.stop(e) }
      this.schedule()
    },
    async send() {
      const text = this.draft.trim()
      if (!text || this.sending || this.waiting || this.stopped) return
      if (text.length > MAX_CHARS) { this.error = this.$t('clientAgent.portal.tooLong', { count: MAX_CHARS }); return }
      this.sending = true; this.error = ''
      try {
        const r = await portalAgentAsk(this.connectionId, text, crypto.randomUUID())
        this.draft = ''
        this.merge([r.question, r.answer].filter(Boolean))
        this.scrollToEnd()
      } catch (e) { this.stop(e) } finally { this.sending = false; this.schedule() }
    },
    async askLawyer(m) {
      this.escalating = m.id
      try { this.merge([await portalAgentEscalate(this.connectionId, m.id)]) } catch (e) { this.stop(e) } finally { this.escalating = null }
    },
    stop(e) {
      this.error = this.describe(e)
      const refused = REFUSALS.has(e?.reason) || e?.code === 4010 || e?.status === 401 || e?.status === 403
      if (refused) { this.stopped = true; clearTimeout(this.timer) }
      if (e?.reason === 'ACCESS_REVOKED') this.$emit('access-revoked', e)
    },
    describe(e) {
      if (e?.reason === 'ACCESS_REVOKED') return this.$t('ddWorkflow.client.errors.accessRevoked')
      if (e?.reason === 'CASE_CLOSED') return this.$t('clientAgent.portal.caseClosed')
      const msg = typeof e?.message === 'string' ? e.message.trim() : ''
      if (msg && !isRawTechnicalText(msg) && !/NetworkError|Load failed|net::/i.test(msg)) return msg
      return errorTextFor(e, this.$t('clientAgent.portal.unavailable'), (k, p) => this.$t(k, p))
    },
    kind(m) { return m.role === 'CLIENT' ? 'mine' : m.role === 'LAWYER' ? 'lawyer' : 'ai' },
    author(m) {
      if (m.role === 'CLIENT') return this.$t('clientAgent.portal.you')
      if (m.role === 'LAWYER') {
        // dev-board#2142: the server never sends a phone/email here; with no name the reply is signed neutrally.
        const name = m.authorName || this.info.lawyerSignature || ''
        return name ? this.$t('clientAgent.portal.lawyerLabel', { name }) : this.$t('clientAgent.portal.lawyerOnly')
      }
      return this.$t('clientAgent.portal.aiLabel', { name: m.authorName || this.info.name || '' })
    },
    scrollToEnd() { this.$nextTick(() => { const el = this.$refs.list; if (el) el.scrollTop = el.scrollHeight }) },
    formatTime(value) {
      const date = new Date(value)
      return Number.isNaN(date.getTime()) ? '' : date.toLocaleString(getAppLanguage(), { month: 'numeric', day: 'numeric', hour: '2-digit', minute: '2-digit', hour12: false })
    },
  },
}
</script>

<style scoped>
.agent-chat { display: flex; flex-direction: column; min-height: 0; height: 100%; gap: 10px; padding: 16px; box-sizing: border-box; }
.agent-head { flex: 0 0 auto; }
.agent-title { margin: 0; font-size: var(--awd-font-size-body); display: flex; gap: 8px; align-items: center; }
.agent-badge { padding: 0 8px; border-radius: 999px; border: 1px solid var(--awd-accent); color: var(--awd-accent-text); font-size: 0.8em; font-weight: 600; }
.agent-disclaimer { margin: 6px 0 0; padding: 8px 10px; border-radius: var(--awd-radius-sm); background: var(--awd-warning-soft); color: var(--awd-warning-text); font-size: 0.9em; line-height: 1.5; }
.agent-error { margin: 0; padding: 8px 10px; border-radius: var(--awd-radius-sm); background: var(--awd-danger-soft); color: var(--awd-danger-text); font-size: 0.92em; }
.agent-list { flex: 1 1 auto; min-height: 240px; overflow-y: auto; display: flex; flex-direction: column; gap: 10px; padding: 4px 2px; }
.agent-msg { max-width: 82%; align-self: flex-start; padding: 8px 10px; border-radius: var(--awd-radius-md); background: var(--awd-surface-2); }
.agent-msg.mine { align-self: flex-end; background: var(--awd-accent-soft); }
.agent-msg.lawyer { border-inline-start: 3px solid var(--awd-accent); background: var(--awd-surface); }
.agent-meta { display: flex; gap: 8px; align-items: baseline; flex-wrap: wrap; font-size: 0.85em; color: var(--awd-text-2); }
.agent-meta strong { color: var(--awd-text); }
.agent-chip { padding: 0 8px; border-radius: 999px; background: var(--awd-warning-soft); color: var(--awd-warning-text); }
.agent-text { margin: 4px 0 0; white-space: pre-wrap; overflow-wrap: anywhere; }
.agent-pending { color: var(--awd-text-2); }
.agent-sources { margin: 4px 0 0; color: var(--awd-text-3); font-size: 0.85em; }
.agent-actions { margin-top: 4px; }
.agent-compose { display: flex; flex-direction: column; gap: 8px; }
.agent-input { width: 100%; box-sizing: border-box; resize: vertical; padding: 8px 10px; font: inherit; border: 1px solid var(--awd-border); border-radius: var(--awd-radius-sm); }
.agent-compose-actions { display: flex; justify-content: flex-end; }
.agent-chat button { margin: 0; min-height: var(--awd-control-height); padding: 6px 14px; line-height: 1.4; cursor: pointer;
  border: 1px solid var(--awd-border); border-radius: var(--awd-radius-sm); background: var(--awd-surface); color: var(--awd-text); font: inherit; }
.agent-chat button:disabled { opacity: 0.45; cursor: default; }
.agent-chat button.primary { background: var(--awd-accent); color: var(--awd-text-on-accent); border-color: var(--awd-accent); font-weight: 600; }
.agent-chat button.text-button { min-height: 0; padding: 2px 6px; border: 0; background: transparent; color: var(--awd-accent-text); }
</style>
