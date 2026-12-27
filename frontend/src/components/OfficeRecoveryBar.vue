<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<template>
  <view v-if="original || drafts.length || error" class="office-recovery" @tap.stop>
    <view v-if="original" class="office-recovery-row">
      <text>{{ $t('editor.officeRecovery.originalKept') }} · {{ new Date(original.keptAt).toLocaleString() }}</text>
      <button v-if="canWrite" :disabled="busy" @tap="restore">{{ $t('editor.officeRecovery.restoreOriginal') }}</button>
    </view>
    <view v-for="draft in drafts" :key="draft.id" class="office-recovery-row">
      <text>{{ $t('editor.officeRecovery.draftKept') }} · {{ new Date(draft.savedAt).toLocaleString() }}</text>
      <button v-if="canWrite && currentSha256 === draft.sourceSha256" :disabled="busy" @tap="resume(draft)">{{ $t('editor.officeRecovery.resume') }}</button>
      <button :disabled="busy" @tap="copy(draft)">{{ $t('editor.officeRecovery.saveCopy') }}</button>
    </view>
    <view v-if="error" class="office-recovery-row" role="status">
      <text>{{ $t(error) }}</text>
      <button :disabled="busy" @tap="refresh">{{ $t('common.retry') }}</button>
    </view>
  </view>
</template>
<script>
import { getRetainedOfficeOriginal, listOfficeRecoveryDrafts, readOfficeRecoveryDraft } from '@/services/api.js'
export default {
  name: 'OfficeRecoveryBar',
  emits: ['restore', 'resume', 'copy'],
  props: {
    projectId: { type: [Number, String], default: null },
    file: { type: Object, default: null },
    active: { type: Boolean, default: true },
    canWrite: { type: Boolean, default: false },
    refreshSignal: { type: Number, default: 0 },
  },
  data() { return { original: null, drafts: [], currentSha256: '', busy: false, error: '', refreshId: 0 } },
  watch: {
    'file.id': { immediate: true, handler() { this.refresh() } },
    projectId() { this.refresh() },
    refreshSignal() { this.refresh() },
    active(value) { if (value) this.refresh() },
  },
  mounted() {
    this._savedListener = event => {
      if (String(event?.fileId) === String(this.file?.id)) this.refresh()
    }
    uni.$on('awd:file-saved', this._savedListener)
  },
  beforeUnmount() { this.refreshId++; uni.$off('awd:file-saved', this._savedListener) },
  methods: {
    async refresh() {
      const id = ++this.refreshId, projectId = this.projectId, fileId = this.file?.id
      this.original = null; this.drafts = []; this.currentSha256 = ''; this.error = ''
      if (!projectId || !fileId || !this.active) return
      try {
        const [state, pending] = await Promise.all([
          getRetainedOfficeOriginal(projectId, fileId), listOfficeRecoveryDrafts(projectId, fileId),
        ])
        if (id !== this.refreshId || fileId !== this.file?.id || projectId !== this.projectId) return
        if (this.file?.uid && state.data.fileUid !== this.file.uid) return
        this.original = state.data.original
        this.currentSha256 = state.data.currentSha256
        this.drafts = pending.data || []
      } catch (_) {
        if (id === this.refreshId && fileId === this.file?.id && projectId === this.projectId)
          this.error = 'editor.officeRecovery.recoveryUnavailable'
      }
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
.office-recovery { padding: 6px 16px; background: var(--bg-secondary, #f5f6f7); border-bottom: 1px solid var(--border-color, #e5e7eb); font-size: 13px; }
.office-recovery-row { display: flex; align-items: center; flex-wrap: wrap; gap: 12px; }
.office-recovery-row button { margin: 0; padding: 0 8px; font-size: 13px; line-height: 28px; }
</style>
