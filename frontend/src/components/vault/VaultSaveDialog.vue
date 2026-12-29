<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<template>
  <view v-awd-modal="close" v-if="visible" class="vsd-mask" @tap.self="close">
    <view class="vsd-box" role="dialog" aria-modal="true" :aria-label="$t('vault.saveToVault')">
      <text class="vsd-title">{{ $t('vault.saveToVault') }}</text>
      <text v-if="sourceLabel" class="vsd-from" :title="sourceLabel">{{ $t('vault.saveFrom', { source: sourceLabel }) }}</text>
      <view v-if="loading" class="vsd-loading"><view class="vsd-spinner"></view><text>{{ $t('vault.readingFile') }}</text></view>

      <template v-else>
        <view class="vsd-row">
          <text class="vsd-label">{{ $t('vault.saveTo') }}</text>
          <text class="vsd-value">{{ scopeText }}</text>
        </view>

        <view v-if="needsReplace" class="vsd-names">
          <text class="vsd-names-text">{{ $t('vault.namesFound', { names: names.join('、') }) }}</text>
          <label class="vsd-check">
            <checkbox :checked="replaceNames" color="var(--awd-accent)" @tap="replaceNames = !replaceNames" />
            <text>{{ $t('vault.replaceNames') }}</text>
          </label>
          <text v-if="!replaceNames" class="vsd-error">{{ $t('vault.replaceRequired') }}</text>
        </view>

        <view class="vsd-row">
          <text class="vsd-label">{{ $t('vault.putIn') }}</text>
          <view class="vsd-cats" role="radiogroup" :aria-label="$t('vault.putIn')">
            <view
              v-for="c in categories"
              :key="c.key"
              class="vsd-cat"
              :class="{ active: category === c.key }"
              role="radio"
              tabindex="0"
              :aria-checked="category === c.key ? 'true' : 'false'"
              @tap="category = c.key"
              @keydown.enter="category = c.key"
              @keydown.space.prevent="category = c.key"
            ><text v-if="category === c.key" class="vsd-cat-mark">✓</text>{{ $t(c.label) }}</view>
          </view>
        </view>

        <view class="vsd-row vsd-row-top">
          <text class="vsd-label">{{ $t('vault.noteName') }}</text>
          <view class="vsd-field">
            <input
              ref="nameInput"
              v-model="name"
              class="vsd-input"
              :class="{ invalid: nameTouched && !name.trim() }"
              :placeholder="$t('vault.namePlaceholder')"
              :focus="nameFocus"
              :aria-invalid="nameTouched && !name.trim() ? 'true' : 'false'"
              @blur="nameTouched = true"
              @confirm="confirm"
            />
            <text v-if="nameTouched && !name.trim()" class="vsd-error">{{ $t('vault.nameRequired') }}</text>
          </view>
        </view>

        <text class="vsd-what">{{ source && source.fileId != null ? $t('vault.saveWhatFile') : $t('vault.saveWhatText') }}</text>
      </template>

      <text v-if="error" class="vsd-error" role="alert">{{ error }}</text>
      <view class="vsd-actions">
        <component :is="'button'" type="button" class="vsd-btn" @click="close">{{ $t('vault.cancel') }}</component>
        <component :is="'button'" type="button" class="vsd-btn primary" :disabled="!saveEnabled" :title="saveBlockedReason" @click="confirm">
          {{ saving ? $t('vault.saving') : $t('vault.save') }}
        </component>
      </view>
    </view>
  </view>
  <!-- 存好后留在原处，只出一条提示 + 「查看」（dev-board#2472） -->
  <view v-if="saved" class="vsd-bar" role="status">
    <view class="vsd-bar-text">
      <text>{{ savedText }}</text>
      <text v-if="saved.localAi">{{ $t('vault.localAiOriginal', { hide: $t('fileTree.aiAccessBlock') }) }}</text>
    </view>
    <view class="vsd-bar-btn" role="button" tabindex="0" @tap="view" @keydown.enter="view">{{ $t('vault.view') }}</view>
  </view>
</template>

<script>
<<<<<<< HEAD
import { getVaultInfo, saveMarkdownToVault, importFileToVault, previewVaultImport } from '@/services/api.js'
import { vaultErrorText, stripLeadingBlankLines } from './vaultTree.js'
=======
import { getVaultInfo, saveMarkdownToVault, importFileToVault, previewVaultImport, getVaultLocalAiFolders } from '@/services/api.js'
import { vaultErrorText } from './vaultTree.js'
import { lockedFolderOf, localAiLocks } from './vaultSync.js'
>>>>>>> origin/master
import { scopeLabel, canSave } from './vaultHome.js'

// 「存入 vault」：source = { markdown } 存现成 Markdown（AI 回答），或 { fileId } 由后端把项目文档转成 Markdown。
export default {
  name: 'VaultSaveDialog',
  props: {
    visible: { type: Boolean, default: false },
    defaultName: { type: String, default: '' },
    source: { type: Object, default: null },
  },
  emits: ['close', 'saved', 'view'],
  data() {
    return {
      name: '', category: 'template', saving: false, error: '', loading: false, team: null, names: [],
      sourceLabel: '', fromProject: false, replaceNames: true, nameTouched: false, nameFocus: false, saved: null,
      categories: [
        { key: 'template', label: 'vault.colTemplate' },
        { key: 'guide', label: 'vault.colGuide' },
        { key: 'memo', label: 'vault.colMemo' },
      ],
    }
  },
  computed: {
    scopeText() {
      if (!this.team || !this.team.team) return this.$t('vault.scopeSelf')
      return this.team.members > 0 ? this.$t('vault.saveToTeam', { count: this.team.members }) : this.$t('vault.saveToTeamNoCount')
    },
    needsReplace() {
      return !!(this.team && this.team.team && this.fromProject && this.names.length)
    },
    saveEnabled() {
      return !this.loading && !!this.source && canSave({
        name: this.name, saving: this.saving, team: this.team,
        names: this.needsReplace ? this.names : [], replaceNames: this.replaceNames,
      })
    },
    saveBlockedReason() {
      if (this.saveEnabled || this.saving || this.loading) return ''
      if (!this.name.trim()) return this.$t('vault.nameRequired')
      return this.$t('vault.replaceRequired')
    },
    savedText() {
      if (!this.saved) return ''
      if (!this.saved.team) return this.$t('vault.savedBarSelf')
      return this.saved.replaced ? this.$t('vault.savedBarReplaced') : this.$t('vault.savedBar')
    },
  },
  watch: {
    visible: {
      immediate: true,
      handler(v) {
        if (!v) return
        this.name = this.defaultName || ''
        this.category = this.source && this.source.fileId != null ? 'template' : 'memo'
        this.error = ''
        this.saving = false
        this.names = []
        this.sourceLabel = ''
        this.fromProject = false
        this.team = null
        this.replaceNames = true
        this.nameTouched = false
        this.nameFocus = false
        this.load()
      },
    },
  },
  beforeUnmount() {
    clearTimeout(this._barTimer)
  },
  methods: {
    async load() {
      const source = this.source
      this.loading = true
      try {
        if (source && source.fileId != null) {
          const p = await previewVaultImport(source.fileId)
          if (source !== this.source) return
          this.team = p.team || null
          this.names = p.names || []
          this.sourceLabel = p.source || ''
          this.fromProject = !!p.fromProject
          // 存到团队要替换客户名称时，名称也用替换过的（文件名里常带客户简称）
          if ((this.needsReplace || (this.team && this.team.team)) && p.suggestedName && this.name === (this.defaultName || '')) this.name = p.suggestedName
        } else {
          const info = await getVaultInfo(false)
          this.team = { team: !!info && info.scope !== 'personal', members: 0 }
        }
      } catch (e) {
        if (source === this.source) this.error = vaultErrorText(e, this.$t)
      } finally {
        // 连续打开两次时，旧的预览回来不能提前结束新预览的加载（否则名称还没查完「保存」就可点）
        if (source === this.source) {
          this.loading = false
          // 打开后焦点在名称框（Esc 关闭由 v-awd-modal 负责）
          this.$nextTick(() => { this.nameFocus = true })
        }
      }
    },
    close() {
      if (!this.saving) this.$emit('close')
    },
    async confirm() {
      const name = this.name.trim()
      this.nameTouched = true
      if (!this.saveEnabled) return
      this.saving = true
      this.error = ''
      try {
        const replaced = this.needsReplace && this.replaceNames
        const entry = this.source.fileId != null
          ? await importFileToVault(this.source.fileId, '', name, { category: this.category, replaceNames: replaced })
          : await saveMarkdownToVault('', name, stripLeadingBlankLines(this.source.markdown || ''), this.category)
        const localAi = this.source.fileId != null && await this.inLocalAiFolder(entry)
        this.saved = { entry, replaced, team: !!(this.team && this.team.team), localAi }
        clearTimeout(this._barTimer)
        this._barTimer = setTimeout(() => { this.saved = null }, localAi ? 20000 : 8000)
        this.$emit('saved', entry)
      } catch (e) {
        this.error = vaultErrorText(e, this.$t)
      } finally {
        this.saving = false
      }
    },
    // The copy is kept from cloud AI by its folder; the original in the matter is not (dev-board#3009)
    async inLocalAiFolder(entry) {
      const s = await getVaultLocalAiFolders().catch(() => null)
      return !!s && !!entry && !!lockedFolderOf(entry.path, localAiLocks(s))
    },
    view() {
      const entry = this.saved && this.saved.entry
      this.saved = null
      clearTimeout(this._barTimer)
      if (entry) this.$emit('view', entry)
    },
  },
}
</script>

<style scoped>
.vsd-mask { position: fixed; inset: 0; background: rgba(0, 0, 0, 0.35); display: flex; align-items: center; justify-content: center; z-index: 3000; }
.vsd-box { width: 440px; max-width: 92vw; background: var(--awd-surface); color: var(--awd-text); border-radius: 8px; padding: 18px; display: flex; flex-direction: column; gap: 12px; box-shadow: 0 8px 30px rgba(0, 0, 0, 0.25); }
.vsd-title { font-size: 15px; font-weight: 600; }
.vsd-from { font-size: 12px; color: var(--awd-text-3); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; margin-top: -6px; }
.vsd-row { display: flex; align-items: center; gap: 12px; }
.vsd-row-top { align-items: flex-start; }
.vsd-row-top .vsd-label { line-height: 30px; }
.vsd-label { width: 64px; flex-shrink: 0; font-size: 12px; color: var(--awd-text-2); }
.vsd-value { font-size: 13px; }
.vsd-field { flex: 1; min-width: 0; display: flex; flex-direction: column; gap: 4px; }
.vsd-input { height: 30px; padding: 0 8px; border: 1px solid var(--awd-border); border-radius: 4px; background: var(--awd-surface); color: var(--awd-text); font-size: 13px; }
.vsd-input.invalid { border-color: var(--awd-danger-text); }
.vsd-input:focus { outline: var(--awd-focus-width, 2px) solid var(--awd-accent); outline-offset: 0; border-color: transparent; }
.vsd-cats { display: flex; gap: 6px; flex-wrap: wrap; }
.vsd-cat { padding: 4px 10px; font-size: 13px; border-radius: 4px; border: 1px solid var(--awd-border); cursor: pointer; display: flex; align-items: center; gap: 4px; }
.vsd-cat:hover { background: var(--awd-accent-wash); }
.vsd-cat.active { border-color: var(--awd-accent); background: var(--awd-accent-wash); color: var(--awd-accent-text); }
.vsd-cat-mark { font-size: 11px; }
.vsd-cat:focus-visible, .vsd-btn:focus-visible, .vsd-bar-btn:focus-visible { outline: var(--awd-focus-width, 2px) solid var(--awd-accent-text); outline-offset: var(--awd-focus-offset, 2px); }
.vsd-names { display: flex; flex-direction: column; gap: 6px; padding: 10px 12px; border-radius: 6px; background: var(--awd-warning-soft); }
.vsd-names-text { font-size: 12px; color: var(--awd-warning-text); overflow-wrap: anywhere; }
.vsd-check { display: flex; align-items: center; gap: 6px; font-size: 13px; cursor: pointer; }
.vsd-check checkbox { transform: scale(0.8); }
.vsd-what { font-size: 12px; color: var(--awd-text-3); }
.vsd-loading { display: flex; align-items: center; gap: 8px; font-size: 12px; color: var(--awd-text-3); padding: 12px 0; }
.vsd-spinner { width: 12px; height: 12px; border-radius: 50%; border: 2px solid var(--awd-border); border-top-color: var(--awd-accent); animation: vsd-spin 0.8s linear infinite; }
@keyframes vsd-spin { to { transform: rotate(360deg); } }
.vsd-error { color: var(--awd-danger-text); font-size: 12px; }
.vsd-actions { display: flex; justify-content: flex-end; gap: 8px; margin-top: 2px; }
.vsd-btn { font-family: inherit; height: 30px; line-height: 28px; margin: 0; padding: 0 14px; border-radius: 4px; font-size: 13px; cursor: pointer; border: 1px solid var(--awd-border); background: var(--awd-surface); color: var(--awd-text); }
.vsd-btn::after { border: none; }
.vsd-btn.primary { background: var(--awd-accent); color: var(--awd-text-on-accent); border-color: transparent; }
.vsd-btn[disabled] { opacity: 1; background: transparent; color: var(--awd-text-3); border: 1px dashed var(--awd-border); cursor: default; }
.vsd-bar { position: fixed; inset-inline-start: 50%; bottom: 32px; transform: translateX(-50%); z-index: 3001; display: flex; align-items: center; gap: 16px; width: max-content; max-width: min(560px, 92vw); padding: 8px 14px; border-radius: 6px; background: var(--awd-surface-elevated, var(--awd-surface)); color: var(--awd-text); font-size: 13px; box-shadow: 0 6px 24px rgba(0, 0, 0, 0.22); animation: vsd-bar-in var(--awd-motion-base, 180ms) ease-out; }
[dir="rtl"] .vsd-bar { transform: translateX(50%); }
.vsd-bar-text { display: flex; flex-direction: column; gap: 4px; line-height: 1.5; }
.vsd-bar-btn { flex-shrink: 0; color: var(--awd-accent-text); cursor: pointer; font-weight: 600; }
@keyframes vsd-bar-in { from { opacity: 0; transform: translate(-50%, 8px); } to { opacity: 1; transform: translate(-50%, 0); } }
@media (prefers-reduced-motion: reduce) { .vsd-bar { animation: none; } .vsd-spinner { animation-duration: 2.4s; } }
</style>
