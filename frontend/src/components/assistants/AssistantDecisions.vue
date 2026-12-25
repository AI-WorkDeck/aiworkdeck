<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 助理的「待你决定」（dev-board#2588）：列表在左，详情直接用消息中心的那一份。窄的时候一次只看一边。 -->
<template>
  <div class="adc" :class="{ 'has-open': opened }">
    <div class="adc-list">
      <div class="adc-filter" role="group">
        <component :is="'button'" v-for="key in ['pending', 'handled']" :key="key" type="button" class="adc-filter-btn" :aria-pressed="status === key ? 'true' : 'false'" @click="changeStatus(key)">{{ $t(key === 'pending' ? 'assistants.page.decisions' : 'assistants.decisions.handled') }}</component>
      </div>
      <AwdLoadingBlock v-if="loading && !entries.length" :rows="4" />
      <AwdInlineError v-else-if="error && !entries.length" class="adc-error" :error="error" @action="load()" />
      <AwdEmptyState v-else-if="!entries.length" :title="$t(status === 'pending' ? 'assistants.decisions.emptyPending' : 'assistants.decisions.emptyHandled')" />
      <TransitionGroup v-else name="adc-row" tag="ul" class="adc-rows">
        <li v-for="entry in entries" :key="entry.id">
          <component :is="'button'" type="button" class="adc-row" :class="{ 'is-selected': same(entry.id, selectedId) }" :aria-current="same(entry.id, selectedId) ? 'true' : null" @click="select(entry.id)">
            <span class="adc-title"><span dir="auto">{{ entry.title || entry.assignmentTitle }}</span></span>
            <span class="adc-meta"><span class="adc-place">{{ entry.projectName }}</span><span v-if="stateOf(entry)" :class="{ 'is-failed': entry.status === 'FAILED' }">{{ stateOf(entry) }}</span><span v-if="costOf(entry)">{{ costOf(entry) }}</span></span>
          </component>
        </li>
      </TransitionGroup>
    </div>
    <div class="adc-detail">
      <template v-if="notice">
        <component :is="'button'" type="button" class="adc-back" @click="opened = false"><span class="rtl-flip" aria-hidden="true">‹</span>{{ $t('assistants.decisions.back') }}</component>
        <AssignmentEntryDetail ref="detail" :notice="notice" :opening="opening" can-open-assignments quiet-state @open-file="openFile" @open-assignments="$emit('open-assignments')" @decided="onDecided" />
        <p v-if="openError" class="adc-open-error" role="alert">{{ openError }}</p>
      </template>
    </div>
  </div>
</template>

<script>
import AwdEmptyState from '@/components/AwdEmptyState.vue'
import AwdLoadingBlock from '@/components/AwdLoadingBlock.vue'
import AwdInlineError from '@/components/AwdInlineError.vue'
import AssignmentEntryDetail from '@/components/messages/AssignmentEntryDetail.vue'
import { listAssistantEntries } from '@/services/assistants.js'
import { getAssignmentEntry } from '@/services/assignments.js'
import { costText, entryStateLabel } from '@/utils/assignmentFormat.js'
import { errorText } from '@/utils/errorToast.js'

export default {
  name: 'AssistantDecisions',
  components: { AwdEmptyState, AwdLoadingBlock, AwdInlineError, AssignmentEntryDetail },
  inject: { host: { from: 'assistantHost' } },
  props: {
    assistantId: { type: [String, Number], required: true },
    // 从交办行「上次 …」点进来：直接看那一次
    initialId: { type: [String, Number], default: null },
  },
  emits: ['open-assignments'],
  data: () => ({ status: 'pending', entries: [], loading: false, error: null, selected: null, opened: false, opening: false, openError: '' }),
  computed: {
    selectedId() { return this.selected ? this.selected.id : null },
    // 选中的那条留着整份数据：决定之后它离开列表，右边照样看得到结果、能撤销
    notice() {
      const entry = this.selected
      return entry && {
        id: 'local:assignment:' + entry.id, sourceId: 'assignment', title: entry.title || entry.assignmentTitle,
        sourceName: this.$t('assignments.title'), target: { kind: 'assignment', projectId: entry.projectId, recordId: entry.id },
      }
    },
  },
  watch: {
    initialId: { immediate: true, handler(id) { if (id != null) this.openById(id) } },
  },
  mounted() {
    this._alive = true
    this._onChanged = () => this.load(true)
    uni.$on('awd:message-center-changed', this._onChanged)
    this.load()
  },
  beforeUnmount() {
    this._alive = false
    uni.$off('awd:message-center-changed', this._onChanged)
  },
  methods: {
    same(a, b) { return b != null && String(a) === String(b) },
    stateOf(entry) {
      const label = entryStateLabel(entry, this.$t.bind(this))
      return label.tone === 'pending' ? '' : label.text
    },
    costOf(entry) { return costText(entry.cost, this.$t.bind(this)) },
    /** 返回有没有读到，定时重读据此放慢 */
    async load(quiet = false) {
      const ticket = this._loading = {}
      if (!quiet) { this.loading = true; this.error = null }
      try {
        const result = await listAssistantEntries(this.assistantId, this.status)
        if (!this._alive || ticket !== this._loading) return
        this.entries = Array.isArray(result && result.entries) ? result.entries : []
        this.error = null
        this.showFirst()
        // 打开着的那条花费结算了、状态变了：详情跟着变，看到哪还在哪
        const current = this.entries.find(entry => this.same(entry.id, this.selectedId))
        if (current && this.$refs.detail) this.$refs.detail.sync(current)
        return true
      } catch (error) {
        if (this._alive && ticket === this._loading) this.error = error
        return false
      } finally {
        if (this._alive && ticket === this._loading) this.loading = false
      }
    },
    // 宽的时候右边不留空：没有选中的就看第一条（指定的那一条还在读时等它）
    showFirst() { if (!this.selected && !this._opening) this.selected = this.entries[0] || null },
    changeStatus(status) {
      if (status === this.status) return
      this._opening = null
      this.status = status
      this.entries = []; this.selected = null; this.opened = false
      this.load()
    },
    select(id) {
      this._opening = null
      this.openError = ''
      this.selected = this.entries.find(entry => this.same(entry.id, id)) || this.selected
      this.opened = true
    },
    // 读到了才翻到详情：窄窗格里没有详情也就没有返回按钮
    async openById(id) {
      const ticket = this._opening = {}
      let entry = null
      try {
        entry = await getAssignmentEntry(id)
      } catch (error) {
        if (ticket === this._opening) uni.showToast({ title: errorText(error, this.$t('assignments.entry.loadFailed')), icon: 'none' })
      }
      if (ticket !== this._opening) return
      this._opening = null
      if (entry) { this.selected = entry; this.opened = true } else this.showFirst()
    },
    // id 是决定了的那一条；回包到的时候可能已经在看别的了
    onDecided({ id, decision, retried } = {}) {
      const seen = this._seen ||= new Map()
      const known = this.entries.find(entry => this.same(entry.id, id)) || (this.same(id, this.selectedId) ? this.selected : null) || seen.get(String(id))
      if (known) seen.set(String(id), known)
      const index = this.entries.findIndex(entry => this.same(entry.id, id))
      const settled = retried || decision !== 'PENDING'
      // 在途的重读是决定之前的样子，作废
      this._loading = null; this.loading = false
      this.host.adjustPending(this.assistantId, settled ? -1 : 1)
      // 当场离开（或回到）这一页的列表，随后的重读以后端为准
      if (index >= 0 && settled === (this.status === 'pending')) this.entries.splice(index, 1)
      else if (index < 0 && !settled && this.status === 'pending' && known) this.entries.unshift({ ...known, decision })
    },
    async openFile(payload) {
      if (this.opening || !this.selected) return
      this.opening = true; this.openError = ''
      try {
        await this.host.openEntryFile(this.selected, payload)
      } catch (error) {
        if (this._alive) this.openError = errorText(error, this.$t('messageCenter.openFailed'))
      } finally {
        if (this._alive) this.opening = false
      }
    },
  },
}
</script>

<style scoped>
/* 列表从整页那条左边线起，详情到同一条右边线止 */
.adc { display: grid; grid-template-columns: calc(var(--ast-gutter) + 256px) minmax(0, 1fr); min-height: 0; }
.adc-list { display: flex; flex-direction: column; min-width: 0; min-height: 0; padding-block: 20px; padding-inline: var(--ast-gutter) 16px; box-sizing: border-box; border-inline-end: 1px solid var(--awd-border-subtle); overflow-y: auto; }
.adc-filter { display: flex; gap: 12px; padding: 0 0 8px; }
.adc-filter-btn { margin: 0; padding: 2px 0; border: 0; background: transparent; color: var(--awd-text-2); font: inherit; font-size: 12px; line-height: 1.6; cursor: pointer; }
.adc-filter-btn::after { border: 0; }
.adc-filter-btn:hover { color: var(--awd-text); }
.adc-filter-btn[aria-pressed=true] { color: var(--awd-accent-text); font-weight: 600; }
.adc-filter-btn:focus-visible, .adc-row:focus-visible, .adc-back:focus-visible { outline: var(--awd-focus-width) solid var(--awd-accent-text); outline-offset: 1px; }
.adc-error { margin: 4px 0; }
.adc-rows { position: relative; list-style: none; margin: 0; margin-inline: -8px; padding: 0; }
.adc-row { display: flex; flex-direction: column; gap: 4px; width: 100%; margin: 0 0 2px; padding: 9px 8px; box-sizing: border-box; border: 0; border-radius: var(--awd-radius-md); background: transparent; color: var(--awd-text); font: inherit; font-size: var(--awd-font-size-body); line-height: 1.5; text-align: start; cursor: pointer; transition: background-color var(--awd-motion-fast) ease; }
.adc-row::after { border: 0; }
.adc-row:hover { background: var(--awd-surface-2); }
.adc-row.is-selected { background: var(--awd-accent-wash); }
.adc-title { display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden; overflow-wrap: anywhere; }
.adc-meta { display: flex; gap: 10px; min-width: 0; color: var(--awd-text-3); font-size: 11px; line-height: 1.5; font-variant-numeric: tabular-nums; }
.adc-meta > span { flex: none; }
.adc-meta > .adc-place { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.adc-meta .is-failed { color: var(--awd-danger-text); }
.adc-detail { min-width: 0; min-height: 0; padding-block: 20px 0; padding-inline: 24px var(--ast-gutter); box-sizing: border-box; overflow-y: auto; }
.adc-back { display: none; align-items: center; gap: 4px; margin: 0 0 12px; padding: 2px 6px 2px 0; border: 0; background: transparent; color: var(--awd-accent-text); font: inherit; font-size: 12px; cursor: pointer; }
.adc-back::after { border: 0; }
.adc-open-error { margin: 0 0 16px; font-size: 12px; color: var(--awd-danger-text); overflow-wrap: anywhere; }
.adc-row-leave-active { position: absolute; width: 100%; transition: opacity var(--awd-motion-fast) ease; }
.adc-row-enter-active { transition: opacity var(--awd-motion-base) ease; }
.adc-row-move { transition: transform var(--awd-motion-base) ease; }
.adc-row-enter-from, .adc-row-leave-to { opacity: 0; }
@container assistant-page (max-width: 620px) {
  .adc { grid-template-columns: minmax(0, 1fr); }
  .adc-list { border: 0; }
  .adc:not(.has-open) .adc-detail, .adc.has-open .adc-list { display: none; }
  .adc-list, .adc-detail { padding-inline: var(--ast-gutter); }
  .adc-back { display: inline-flex; }
}
@media (prefers-reduced-motion: reduce) { .adc-row-leave-active, .adc-row-enter-active, .adc-row-move { transition: none; } }
</style>
