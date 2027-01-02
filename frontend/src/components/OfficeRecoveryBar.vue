<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<template>
  <view v-if="original || drafts.length || inputRecords.length || error || inputError || managerOpen" class="office-recovery" @tap.stop>
    <view v-if="original && !originalCollapsed" class="office-recovery-row">
      <text>{{ $t('editor.officeRecovery.originalKept') }} · {{ new Date(original.keptAt).toLocaleString() }}</text>
      <component :is="'button'" type="button" class="office-recovery-btn" :aria-label="$t('common.close')" @click="originalCollapsed = true">×</component>
      <component :is="'button'" type="button" class="office-recovery-btn" v-if="canWrite" :disabled="busy" @click="openManager">{{ $t('editor.officeRecovery.manageKept') }}</component>
      <component :is="'button'" type="button" class="office-recovery-btn" v-if="canWrite" :disabled="busy" @click="restore">{{ $t('editor.officeRecovery.restoreOriginal') }}</component>
    </view>
    <component :is="'button'" type="button" class="office-recovery-btn" v-if="original && originalCollapsed" @click="originalCollapsed = false">{{ $t('editor.officeRecovery.originalKept') }}</component>
    <text v-if="restoration?.name && currentSha256 === restoration.originalSha256">{{ $t('editor.officeRecovery.restoredBy', { name: restoration.name }) }}</text>
    <view v-if="managerOpen">
      <view class="office-recovery-row"><text>{{ $t('editor.officeRecovery.manageKept') }}</text><component :is="'button'" type="button" class="office-recovery-btn" @click="managerOpen = false">{{ $t('common.close') }}</component></view>
      <view v-for="entry in keptFiles" :key="entry.fileUid + entry.id" class="office-recovery-row">
        <text>{{ entry.fileName }} · {{ $t('editor.officeRecovery.keptKinds.' + entry.kind) }} · {{ Math.ceil(entry.size / 1024) }} KB · {{ new Date(entry.keptAt).toLocaleString() }}</text>
        <component :is="'button'" type="button" class="office-recovery-btn" :disabled="busy" @click="deleteKept(entry)">{{ $t('common.delete') }}</component>
      </view>
    </view>
    <view v-for="draft in drafts" :key="draft.id" class="office-recovery-row">
      <text>{{ $t('editor.officeRecovery.draftKept') }} · {{ new Date(draft.savedAt).toLocaleString() }}</text>
      <component :is="'button'" type="button" class="office-recovery-btn" v-if="canWrite && currentSha256 === draft.sourceSha256" :disabled="busy" @click="resume(draft)">{{ $t('editor.officeRecovery.resume') }}</component>
      <component :is="'button'" type="button" class="office-recovery-btn" :disabled="busy" @click="copy(draft)">{{ $t('editor.officeRecovery.saveCopy') }}</component>
    </view>
    <view v-for="record in inputRecords" :key="record.sessionId + record.entryId" class="office-input-recovery">
      <view class="office-recovery-row">
        <text>{{ $t('editor.officeRecovery.inputKept', { file: record.fileName }) }} · {{ new Date(record.at).toLocaleString() }}</text>
        <text v-if="record.sheet || record.cell">{{ $t('editor.officeRecovery.inputLocation', { location: [record.sheet, record.cell].filter(Boolean).join(' · ') }) }}</text>
        <component :is="'button'" type="button" class="office-recovery-btn" :disabled="busy" @click="copyInput(record)">{{ $t('editor.officeRecovery.copyText') }}</component>
        <component :is="'button'" type="button" class="office-recovery-btn" :disabled="busy || record.active" @click="dismissInput(record)">{{ $t('editor.officeRecovery.dismissText') }}</component>
      </view>
      <text v-if="record.active">{{ $t('editor.officeRecovery.activeInput') }}</text>
      <text class="office-input-text" selectable>{{ record.text }}</text>
    </view>
    <view v-if="error || inputError" class="office-recovery-row" role="status">
      <text>{{ $t(error || inputError) }}</text>
      <component :is="'button'" type="button" class="office-recovery-btn" :disabled="busy" @click="refresh">{{ $t('common.retry') }}</component>
    </view>
  </view>
</template>
<script>
import { showDialog } from '@/utils/dialog.js'
import { officeInputStore } from '@/services/officeInputRecovery.js'
import { getRetainedOfficeOriginal, listOfficeRecoveryDrafts, readOfficeRecoveryDraft, listKeptOfficeFiles, deleteKeptOfficeFile } from '@/services/api.js'
export default {
  name: 'OfficeRecoveryBar',
  emits: ['restore', 'resume', 'copy'],
  // the row above the document this bar sits in; the list of kept files needs it opened
  inject: { editorNotices: { default: null } },
  props: {
    projectId: { type: [Number, String], default: null },
    file: { type: Object, default: null },
    active: { type: Boolean, default: true },
    canWrite: { type: Boolean, default: false },
    inputSession: { type: String, default: '' },
    refreshSignal: { type: Number, default: 0 },
  },
  data() { return { managerOpen: false, keptFiles: [], restoration: null, originalCollapsed: false, original: null, drafts: [], inputRecords: [], currentSha256: '', busy: false, error: '', inputError: '', refreshId: 0 } },
  watch: {
    'file.id': { immediate: true, handler() { this.originalCollapsed = false; this.refresh() } },
    // A restored tab may mount before its uid; openFile then adds it to the same object (dev-board#2891).
    'file.uid'(uid, previous) { if (uid && !previous && this.active) this.refreshInputs(this.refreshId, this.projectId, this.file.id) },
    projectId() { this.managerOpen = false; this.keptFiles = []; this.refresh() },
    refreshSignal() { this.refresh() },
    active(value) { if (value) this.refresh() },
  },
  mounted() {
    this._savedListener = event => {
      if (String(event?.fileId) === String(this.file?.id)) this.refresh()
    }
    uni.$on('awd:file-saved', this._savedListener)
  },
  beforeUnmount() { this.refreshId++; clearTimeout(this._inputRefreshTimer); uni.$off('awd:file-saved', this._savedListener) },
  methods: {
    async openManager() {
      const projectId = this.projectId
      this.managerOpen = true
      this.editorNotices?.show()
      try {
        const response = await listKeptOfficeFiles(projectId)
        if (projectId === this.projectId) this.keptFiles = response.data || []
      } catch (_) { this.error = 'editor.officeRecovery.recoveryUnavailable' }
    },
    async deleteKept(entry) {
      if (this.busy || !this.canWrite) return
      const projectId = this.projectId
      const choice = await showDialog({ content: this.$t('editor.officeRecovery.deleteKeptConfirm', { file: entry.fileName }),
        danger: true, confirmText: this.$t('common.delete') })
      if (!choice.confirm || projectId !== this.projectId) return
      this.busy = true
      try { await deleteKeptOfficeFile(projectId, entry); await this.refresh(); await this.openManager() }
      catch (_) { this.error = 'editor.officeRecovery.recoveryUnavailable' }
      finally { this.busy = false }
    },
    clearKept() { this.restoration = null; this.original = null; this.drafts = []; this.currentSha256 = '' },
    async refresh() {
      const id = ++this.refreshId, projectId = this.projectId, fileId = this.file?.id, uid = this.file?.uid
      // Every refused save refreshes this bar. The same file's notices stay up until the answer replaces them:
      // taking the bar down and putting it back moved the editor below it under a pressed mouse.
      const shown = this._shown, open = projectId && fileId && this.active
      if (!open || shown?.projectId !== projectId || shown.fileId !== fileId || (uid && shown.uid && uid !== shown.uid)) {
        this.clearKept(); this.inputRecords = []; this.error = ''; this.inputError = ''
      }
      this._shown = open ? { projectId, fileId, uid } : null
      if (!open) return
      const previousError = this.error
      const inputRead = this.refreshInputs(id, projectId, fileId)
      try {
        const [state, pending] = await Promise.all([
          getRetainedOfficeOriginal(projectId, fileId), listOfficeRecoveryDrafts(projectId, fileId),
        ])
        if (id !== this.refreshId || fileId !== this.file?.id || projectId !== this.projectId) return
        // The answer settles an earlier failure, not one from a button pressed meanwhile.
        if (this.error === previousError) this.error = ''
        if (this.file?.uid && state.data.fileUid !== this.file.uid) { this.clearKept(); return }
        this.restoration = state.data.restoration || null
        this.original = state.data.original
        this.currentSha256 = state.data.currentSha256
        this.drafts = pending.data || []
        await inputRead
        // Still no uid on the tab: the server's answer for this same file supplies it.
        if (!this.file?.uid && state.data.fileUid) await this.refreshInputs(id, projectId, fileId, state.data.fileUid)
      } catch (error) {
        if (id !== this.refreshId || fileId !== this.file?.id || projectId !== this.projectId) return
        this.clearKept()
        if (!this.file?.uid) this.inputRecords = [] // only the answer that just failed could say whose input this is
        if (Number(error?.statusCode ?? error?.status) !== 404) this.error = 'editor.officeRecovery.recoveryUnavailable'
        else if (this.error === previousError) this.error = ''
      }
    },
    async refreshInputs(id, projectId, fileId, fallbackUid = '', polling = false) {
      // A stale call must not touch the current file's poll timer.
      if (id !== this.refreshId || fileId !== this.file?.id || projectId !== this.projectId) return
      clearTimeout(this._inputRefreshTimer)
      const uid = this.file.uid || fallbackUid
      if (!uid) return
      try {
        const store = officeInputStore(projectId, { id: fileId, uid })
        const records = await store.list()
        if (id === this.refreshId && fileId === this.file?.id && projectId === this.projectId) {
          this._inputStore = store
          this.inputRecords = records.filter(record => record.sessionId !== this.inputSession)
          this.inputError = ''
          if (this.inputRecords.some(record => record.active)) {
            clearTimeout(this._inputRefreshTimer)
            this._inputRefreshTimer = setTimeout(() => this.refreshInputs(id, projectId, fileId, fallbackUid, true), 31000)
            this._inputRefreshTimer.unref?.()
          }
        }
      } catch (_) {
        if (id !== this.refreshId || fileId !== this.file?.id || projectId !== this.projectId) return
        if (!polling) this.inputRecords = []
        this.inputError = 'editor.officeRecovery.inputActionFailed'
      }
    },
    async copyInput(record) {
      try { await navigator.clipboard.writeText(record.text) }
      catch (_) { this.error = 'editor.officeRecovery.inputActionFailed' }
    },
    async dismissInput(record) {
      const id = this.refreshId, store = this._inputStore
      if (!store || this.busy || record.active) return
      this.busy = true
      try {
        await store.write({ action: 'discard', sessionId: record.sessionId, entryId: record.entryId, revision: record.revision })
        if (id === this.refreshId) this.inputRecords = this.inputRecords.filter(item => item.sessionId !== record.sessionId || item.entryId !== record.entryId)
      } catch (_) { if (id === this.refreshId) this.error = 'editor.officeRecovery.inputActionFailed' }
      finally { this.busy = false }
    },
    restore() {
      if (!this.original || !this.canWrite || this.busy) return
      this.$emit('restore', { projectId: this.projectId, fileId: this.file.id })
    },
    async read(draft) {
      const projectId = this.projectId, fileId = this.file?.id, id = this.refreshId
      const bytes = await readOfficeRecoveryDraft(projectId, fileId, draft)
      if (id !== this.refreshId || projectId !== this.projectId || fileId !== this.file?.id) return null
      return { bytes, draft, projectId, fileId }
    },
    async resume(draft) {
      if (!this.canWrite || this.busy || this.currentSha256 !== draft.sourceSha256) return false
      this.busy = true
      try {
        const payload = await this.read(draft)
        if (!payload || this.currentSha256 !== draft.sourceSha256) return false
        this.$emit('resume', payload)
        return true
      } catch (_) { this.error = 'editor.officeRecovery.recoveryUnavailable'; return false }
      finally { this.busy = false }
    },
    async copy(draft) {
      if (this.busy) return
      this.busy = true
      try { const payload = await this.read(draft); if (payload) this.$emit('copy', payload) }
      catch (_) { this.error = 'editor.officeRecovery.recoveryUnavailable' }
      finally { this.busy = false }
    },
  },
}
</script>
<style scoped>
.office-recovery { padding: 6px 16px; background: var(--awd-surface-2, #E8EFEA); color: var(--awd-text, #0B1F1C); border-bottom: 1px solid var(--awd-border, #D2DDD7); font-size: 13px; }
.office-recovery-row { display: flex; align-items: center; flex-wrap: wrap; gap: 12px; }
.office-input-recovery { padding-block: 6px; }
.office-input-text { display: block; white-space: pre-wrap; overflow-wrap: anywhere; max-height: 140px; overflow-y: auto; user-select: text; }
.office-recovery-btn { margin: 0; padding: 0 8px; border: 1px solid var(--awd-border-strong, #B3C3BB); border-radius: var(--awd-radius-sm, 4px); background: var(--awd-surface, #F9FBFA); color: var(--awd-text, #0B1F1C); font: inherit; font-size: 13px; line-height: 28px; cursor: pointer; }
.office-recovery-btn:hover:not(:disabled) { background: var(--awd-surface-3, #DAE4DE); }
.office-recovery-btn:disabled { opacity: 0.5; cursor: default; }
</style>
