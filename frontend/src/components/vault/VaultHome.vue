<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!--
  知识库首页（dev-board#2472，知识库方案 A）：最上面问知识库，下面按范本 / 办案指引 / 备忘录分三栏，
  每篇带「已核 / 待核」。空库时只给一句话和两个动作。纯逻辑在 vaultHome.js。
-->
<template>
  <scroll-view scroll-y class="vh">
    <view class="vh-inner">
      <view class="vh-head">
        <text class="vh-title">{{ $t(team && !team.team ? 'vault.railLabel' : 'vault.teamVault') }}</text>
        <text class="vh-scope">{{ scope }}</text>
        <text v-if="org" class="vh-org" :title="org">{{ org }}</text>
      </view>
      <!-- 云端 AI 会收到什么（dev-board#3009）：有没有笔记都显示 -->
      <text class="vh-cloud-notice" data-vault-cloud-notice>{{ $t('vault.cloudAiNotice') }}</text>

      <view v-if="loadError" class="vh-error" role="alert">
        <text>{{ loadError }}</text>
        <component :is="'button'" type="button" class="vh-btn" @click="load">{{ $t('vault.retry') }}</component>
      </view>

      <template v-else-if="loaded && !notes.length">
        <view class="vh-empty">
          <text class="vh-empty-title">{{ $t('vault.emptyHomeTitle') }}</text>
          <text class="vh-empty-text">{{ $t('vault.emptyHomeText') }}</text>
          <text class="vh-empty-text vh-muted">{{ $t('vault.emptyHomeProjectHint') }}</text>
          <view class="vh-actions">
            <component :is="'button'" type="button" class="vh-btn vh-btn-primary" @click="$emit('import-folder')">{{ $t('vault.importFolder') }}</component>
            <component :is="'button'" type="button" class="vh-btn" @click="$emit('open-starter-templates')">{{ $t('vault.addStarterTemplates') }}</component>
            <component :is="'button'" type="button" class="vh-btn" @click="$emit('new-note')">{{ $t('vault.newNote') }}</component>
          </view>
        </view>
      </template>

      <template v-else-if="loaded">
        <view class="vh-ask">
          <input
            ref="askInput"
            v-model="question"
            class="vh-ask-input"
            :placeholder="$t('vault.askPlaceholder')"
            :aria-label="$t('vault.askPlaceholder')"
            :disabled="asking"
            @confirm="ask"
            @keydown.enter.prevent="ask"
          />
          <component :is="'button'" type="button" class="vh-btn vh-btn-primary" :disabled="asking || !question.trim()" @click="ask">{{ $t('vault.askButton') }}</component>
        </view>

        <view v-if="asking" class="vh-answer vh-muted" aria-live="polite">
          <view class="vh-spinner"></view>
          <text>{{ $t('vault.asking') }}</text>
        </view>
        <view v-else-if="askError" class="vh-answer vh-answer-error" role="alert">
          <text>{{ askError }}</text>
          <component :is="'button'" type="button" class="vh-btn" @click="ask">{{ $t('vault.askAgain') }}</component>
        </view>
        <view v-else-if="answer" class="vh-answer" aria-live="polite">
          <text class="vh-coverage">{{ coverage }}</text>
          <view v-if="answer.withheld > 0" class="vh-coverage" data-vault-withheld>
            <text>{{ $t('vault.localAiWithheld', { count: answer.withheld }) }} </text>
            <text class="vh-link" role="button" tabindex="0" @tap="$emit('local-ai-setup')" @keydown.enter="$emit('local-ai-setup')">{{ $t('vault.localAiSetup') }}</text>
          </view>
          <text v-if="answer.answer" class="vh-answer-text">{{ answer.answer }}</text>
          <view v-if="answer.sources.length" class="vh-sources">
            <text class="vh-section">{{ $t('vault.sourcesTitle') }}</text>
            <view
              v-for="s in answer.sources"
              :key="s.path"
              class="vh-source"
              role="button"
              tabindex="0"
              @tap="$emit('open-note', s.path)"
              @keydown.enter="$emit('open-note', s.path)"
            >
              <text class="vh-tag" :class="s.checked ? 'is-checked' : 'is-pending'" :title="s.checked ? $t('vault.checkedHint') : $t('vault.pendingHint')">{{ s.checked ? $t('vault.checked') : $t('vault.pending') }}</text>
              <text class="vh-source-title" :title="s.title">{{ s.title }}</text>
              <text v-if="s.quote" class="vh-muted vh-source-where" :title="s.quote">{{ s.quote }}</text>
              <text v-if="s.checked && s.checkedByName" class="vh-muted vh-source-who">{{ $t('vault.metaChecked', { name: s.checkedByName, time: date(s.checkedAt) }) }}</text>
              <text class="vh-link">{{ $t('vault.openNote') }}</text>
            </view>
          </view>
          <text v-if="answer.missing" class="vh-missing">{{ answer.missing }}</text>
        </view>

        <view class="vh-cols">
          <view v-for="col in columns" :key="col.key" class="vh-col">
            <text class="vh-col-title">{{ $t(colKey(col.key)) }}<text class="vh-col-count">{{ col.notes.length }}</text></text>
            <text v-if="!col.notes.length" class="vh-muted vh-col-empty">{{ $t('vault.colEmpty') }}</text>
            <view
              v-for="n in col.notes"
              :key="n.path"
              class="vh-note"
              role="button"
              tabindex="0"
              @tap="openEntry(n)"
              @keydown.enter="openEntry(n)"
            >
              <text class="vh-note-title" :title="displayPath(n.path)">{{ n.title }}</text>
              <text v-if="isDocEntry(n)" class="vh-tag is-doc">{{ (n.format || 'docx').toUpperCase() }}</text>
              <text v-else class="vh-tag" :class="n.checked ? 'is-checked' : 'is-pending'" :title="n.checked ? $t('vault.checkedHint') : $t('vault.pendingHint')">{{ n.checked ? $t('vault.checked') : $t('vault.pending') }}</text>
            </view>
          </view>
        </view>

        <view class="vh-actions">
          <component :is="'button'" type="button" class="vh-btn" @click="$emit('import-folder')">{{ $t('vault.importFolder') }}</component>
          <component :is="'button'" type="button" class="vh-btn" @click="$emit('open-starter-templates')">{{ $t('vault.addStarterTemplates') }}</component>
        </view>
      </template>

      <view v-else class="vh-answer vh-muted"><view class="vh-spinner"></view></view>
    </view>
  </scroll-view>
</template>

<script>
import { getVaultHome, askVault } from '@/services/api.js'
import { vaultErrorText, vaultDisplayPath } from './vaultTree.js'
import { groupNotes, scopeLabel, orgLine, coverageLine, shortDate } from './vaultHome.js'

const COL_KEYS = { template: 'vault.colTemplate', guide: 'vault.colGuide', memo: 'vault.colMemo', other: 'vault.colOther' }

export default {
  name: 'VaultHome',
  props: {
    // 树一变（本机写、同步、Obsidian）宿主就加一，首页跟着重读
    refreshKey: { type: Number, default: 0 },
  },
  emits: ['open-note', 'open-file', 'import-folder', 'new-note', 'open-starter-templates', 'local-ai-setup'],
  data() {
    return { home: null, loaded: false, loadError: '', question: '', asking: false, askError: '', answer: null }
  },
  computed: {
    notes() { return (this.home && this.home.notes) || [] },
    team() { return this.home && this.home.team },
    columns() { return groupNotes(this.notes) },
    scope() { return scopeLabel(this.team, this.$t) },
    org() { return orgLine(this.team) },
    coverage() { return coverageLine(this.answer, this.$t) },
  },
  watch: {
    refreshKey() { this.load() },
  },
  mounted() {
    this.load()
  },
  methods: {
    colKey(key) { return COL_KEYS[key] },
    displayPath(path) { return vaultDisplayPath(path, this.$t) },
    isDocEntry(n) { return n && (n.format === 'docx' || n.format === 'doc') },
    openEntry(n) {
      if (this.isDocEntry(n)) this.$emit('open-file', n.path)
      else this.$emit('open-note', n.path)
    },
    date(iso) { return shortDate(iso, this.$i18n && this.$i18n.locale) },
    async load() {
      this.loadError = ''
      try {
        this.home = await getVaultHome()
        this.loaded = true
      } catch (e) {
        this.loadError = vaultErrorText(e, this.$t)
      }
    },
    async ask() {
      const q = this.question.trim()
      if (!q || this.asking) return
      this.asking = true
      this.askError = ''
      this.answer = null
      try {
        const a = await askVault(q)
        this.answer = { sources: [], ...a }
      } catch (e) {
        // 问题留在框里，再问一次即可
        const data = (e && e.data) || {}
        const reason = data.error === 'ai_unavailable' && data.message ? data.message : (data.error ? vaultErrorText(e, this.$t) : '')
        this.askError = reason ? this.$t('vault.askFailedWith', { reason }) : this.$t('vault.askFailed')
      } finally {
        this.asking = false
      }
    },
  },
}
</script>

<style scoped>
.vh { flex: 1; min-height: 0; }
.vh-inner { max-width: 880px; margin: 0 auto; padding: 24px 28px 32px; display: flex; flex-direction: column; gap: 16px; container-type: inline-size; }
.vh-head { display: flex; align-items: baseline; gap: 10px; min-width: 0; }
.vh-title { font-size: var(--awd-font-size-title, 18px); font-weight: 600; color: var(--awd-text); flex-shrink: 0; }
.vh-scope { font-size: 12px; color: var(--awd-accent-text); background: var(--awd-accent-wash); padding: 2px 8px; border-radius: 10px; flex-shrink: 0; }
.vh-org { font-size: 12px; color: var(--awd-text-3); margin-inline-start: auto; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; min-width: 0; }
.vh-muted { color: var(--awd-text-3); }
.vh-cloud-notice { font-size: 12px; line-height: 1.6; color: var(--awd-text-2); }
.vh-ask { display: flex; gap: 8px; margin: 0; }
.vh-ask-input { flex: 1; min-width: 0; height: 36px; padding: 0 12px; font-size: 14px; border: 1px solid var(--awd-border); border-radius: var(--awd-radius-md, 6px); background: var(--awd-surface); color: var(--awd-text); }
.vh-ask-input:focus { outline: var(--awd-focus-width, 2px) solid var(--awd-accent); outline-offset: 0; border-color: transparent; }
.vh-btn { font-family: inherit; height: 32px; line-height: 30px; padding: 0 14px; margin: 0; font-size: 13px; border-radius: var(--awd-radius-md, 6px); border: 1px solid var(--awd-border); background: var(--awd-surface); color: var(--awd-text); cursor: pointer; white-space: nowrap; }
.vh-btn::after { border: none; }
.vh-btn:hover { background: var(--awd-accent-wash); }
.vh-btn-primary { background: var(--awd-accent); border-color: transparent; color: var(--awd-text-on-accent); }
.vh-btn-primary:hover { background: var(--awd-accent); filter: brightness(1.06); }
.vh-btn[disabled] { opacity: 1; background: transparent; color: var(--awd-text-3); border: 1px dashed var(--awd-border); cursor: default; filter: none; }
.vh-ask .vh-btn { height: 36px; line-height: 34px; }
.vh-btn:focus-visible, .vh-note:focus-visible, .vh-source:focus-visible { outline: var(--awd-focus-width, 2px) solid var(--awd-accent-text); outline-offset: var(--awd-focus-offset, 2px); }
.vh-answer { display: flex; flex-direction: column; gap: 10px; font-size: 13px; color: var(--awd-text); animation: vh-in var(--awd-motion-base, 180ms) ease-out; }
.vh-answer.vh-muted { flex-direction: row; align-items: center; gap: 8px; color: var(--awd-text-3); }
.vh-answer-error { flex-direction: row; align-items: center; gap: 12px; color: var(--awd-danger-text); }
.vh-coverage { font-size: 12px; color: var(--awd-text-2); }
.vh-coverage .vh-link { margin-inline-start: 6px; }
.vh-answer-text { white-space: pre-wrap; line-height: 1.7; overflow-wrap: anywhere; }
.vh-section { font-size: 12px; font-weight: 600; color: var(--awd-text-2); }
.vh-sources { display: flex; flex-direction: column; gap: 2px; }
.vh-source { display: flex; align-items: center; gap: 8px; padding: 5px 6px; border-radius: 4px; cursor: pointer; min-width: 0; }
.vh-source:hover { background: var(--awd-accent-wash); }
.vh-source-title { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; flex: 0 0 auto; max-width: 50%; }
.vh-source-where, .vh-source-who { font-size: 12px; white-space: nowrap; }
.vh-source-where { flex: 0 1 auto; min-width: 0; overflow: hidden; text-overflow: ellipsis; }
.vh-source-who, .vh-source .vh-tag, .vh-source .vh-link { flex-shrink: 0; }
.vh-link { margin-inline-start: auto; font-size: 12px; color: var(--awd-accent-text); flex-shrink: 0; }
.vh-missing { font-size: 12px; color: var(--awd-text-2); }
.vh-cols { display: grid; grid-template-columns: repeat(auto-fit, minmax(200px, 1fr)); gap: 20px; }
.vh-col { display: flex; flex-direction: column; gap: 2px; min-width: 0; }
.vh-col-title { font-size: 12px; font-weight: 600; color: var(--awd-text-2); padding-bottom: 6px; border-bottom: 1px solid var(--awd-border-subtle); margin-bottom: 4px; }
.vh-col-count { font-weight: 400; color: var(--awd-text-3); margin-inline-start: 6px; }
.vh-col-empty { font-size: 12px; padding: 4px 6px; }
.vh-note { display: flex; align-items: center; gap: 8px; padding: 5px 6px; border-radius: 4px; cursor: pointer; font-size: 13px; min-width: 0; }
.vh-note:hover { background: var(--awd-accent-wash); }
.vh-note-title { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; color: var(--awd-text); }
.vh-tag { font-size: 11px; line-height: 16px; padding: 0 6px; border-radius: 3px; flex-shrink: 0; border: 1px solid transparent; }
.vh-tag.is-checked { color: var(--awd-accent-text); background: var(--awd-accent-wash); }
.vh-tag.is-pending { color: var(--awd-text-3); border: 1px dashed var(--awd-border); }
.vh-tag.is-doc { color: var(--awd-text-2); border: 1px solid var(--awd-border-subtle); letter-spacing: 0.02em; }
.vh-actions { display: flex; flex-wrap: wrap; gap: 8px; }
.vh-empty { display: flex; flex-direction: column; gap: 8px; padding-top: 24px; max-width: 520px; }
.vh-empty-title { font-size: 15px; font-weight: 600; color: var(--awd-text); }
.vh-empty-text { font-size: 13px; color: var(--awd-text-2); line-height: 1.6; }
.vh-empty-text.vh-muted { color: var(--awd-text-3); }
.vh-empty .vh-actions { margin-top: 8px; }
.vh-error { display: flex; align-items: center; gap: 12px; font-size: 13px; color: var(--awd-danger-text); }
.vh-spinner { width: 12px; height: 12px; border-radius: 50%; border: 2px solid var(--awd-border); border-top-color: var(--awd-accent); animation: vh-spin 0.8s linear infinite; flex-shrink: 0; }
@keyframes vh-spin { to { transform: rotate(360deg); } }
@keyframes vh-in { from { opacity: 0; transform: translateY(4px); } to { opacity: 1; transform: none; } }
@media (prefers-reduced-motion: reduce) {
  .vh-answer { animation: none; }
  .vh-spinner { animation-duration: 2.4s; }
}
@container (max-width: 560px) {
  .vh-head { flex-wrap: wrap; row-gap: 6px; }
  .vh-title { flex-shrink: 1; min-width: 0; overflow-wrap: break-word; }
  .vh-scope { flex-shrink: 1; min-width: 0; max-width: 100%; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .vh-org { margin-inline-start: 0; max-width: 100%; }
}
</style>
