<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<template>
  <view class="mobile-backup">
    <button v-if="state?.available" class="backup-trigger" role="button" tabindex="0" @keydown.enter.prevent="openDialog()" @keydown.space.prevent="openDialog()" @click="openDialog()">{{ $t('workbench.mobileBackup.title') }} · {{ missingCount && !missingKept ? $t('workbench.mobileBackup.missingLabel', { count: missingCount }) : $t('workbench.mobileBackup.' + backupLabel) }}</button>
    <Teleport to="body">
      <div v-if="open && state?.available" class="backup-overlay awd-scrim" v-awd-modal="close" @keydown.tab="trapFocus">
        <section class="backup-dialog" role="dialog" aria-modal="true" aria-labelledby="backup-title" tabindex="-1" ref="dialog">
          <h2 id="backup-title">{{ $t('workbench.mobileBackup.title') }}</h2>
          <!-- dev-board#3025: a file that is gone from this computer keeps its backup until the user says otherwise -->
          <section v-if="missingCount" class="backup-missing">
            <p role="status"><strong>{{ $t('workbench.mobileBackup.missingNotice', { count: missingCount }) }}</strong></p>
            <p>{{ $t('workbench.mobileBackup.missingHint') }}</p>
            <ul v-if="missingFiles?.length" class="backup-missing-list">
              <li v-for="file in missingFiles" :key="file.projectKey + ':' + file.id"><bdi>{{ file.path }}</bdi><span v-if="file.projectName"> · <bdi>{{ file.projectName }}</bdi></span></li>
            </ul>
            <p v-if="confirmingDelete" role="alert" class="backup-error">{{ $t('workbench.mobileBackup.missingConfirm', { count: missingFiles.length }) }}</p>
            <div class="backup-actions">
              <template v-if="confirmingDelete">
                <button role="button" :tabindex="saving ? -1 : 0" :aria-disabled="saving" :disabled="saving" @keydown.enter.prevent="confirmingDelete = false" @keydown.space.prevent="confirmingDelete = false" @click="confirmingDelete = false">{{ $t('workbench.mobileBackup.missingCancel') }}</button>
                <button role="button" :tabindex="saving ? -1 : 0" :aria-disabled="saving" :disabled="saving" @keydown.enter.prevent="deleteMissing" @keydown.space.prevent="deleteMissing" @click="deleteMissing">{{ $t('workbench.mobileBackup.missingConfirmDelete') }}</button>
              </template>
              <template v-else>
                <button v-if="missingFiles?.length" role="button" :tabindex="saving ? -1 : 0" :aria-disabled="saving" :disabled="saving" @keydown.enter.prevent="confirmingDelete = true" @keydown.space.prevent="confirmingDelete = true" @click="confirmingDelete = true">{{ $t('workbench.mobileBackup.missingDelete') }}</button>
                <button v-else role="button" :tabindex="saving ? -1 : 0" :aria-disabled="saving" :disabled="saving" @keydown.enter.prevent="showMissing" @keydown.space.prevent="showMissing" @click="showMissing">{{ $t('workbench.mobileBackup.missingShow') }}</button>
                <button v-if="!missingKept" class="backup-btn-primary" role="button" :tabindex="saving ? -1 : 0" :aria-disabled="saving" :disabled="saving" @keydown.enter.prevent="keepMissing" @keydown.space.prevent="keepMissing" @click="keepMissing">{{ $t('workbench.mobileBackup.missingKeep') }}</button>
              </template>
            </div>
          </section>
          <template v-if="state.enabled">
            <p>{{ $t('workbench.mobileBackup.enabledIntro') }}</p>
            <p v-if="canWrite">{{ $t('workbench.mobileBackup.pending') }}</p>
            <p v-else class="backup-notice">{{ $t('workbench.mobileBackup.' + blockedReason) }}</p>
            <p v-if="!canWrite && state.cloudAccess?.canRead === true">{{ $t('workbench.mobileBackup.existingReadable') }}</p>
            <p v-if="state.objectBackup?.state === 'quota_full'" role="status" class="backup-error">{{ state.objectBackup.lastError }}</p>
            <p v-else-if="state.objectBackup?.state === 'pending'" role="status" class="backup-error">{{ $t('workbench.mobileBackup.objectPending') }} {{ state.objectBackup.lastError }}</p>
            <p v-else-if="state.objectBackup?.state === 'syncing'" role="status">{{ $t('workbench.mobileBackup.objectSyncing') }}</p>
            <p>{{ $t('workbench.mobileBackup.disableMessage') }}</p>
          </template>
          <template v-else-if="canWrite">
            <p>{{ $t('workbench.mobileBackup.message') }}</p>
          </template>
          <template v-else>
            <p class="backup-notice">{{ $t('workbench.mobileBackup.accessRequired') }}</p>
            <p>{{ $t('workbench.mobileBackup.inactiveIntro') }}</p>
          </template>
          <template v-if="state.billing?.accepted">
            <p>{{ $t('workbench.mobileBackup.billingSummary', { debt: money(state.billing.debtCents), available: money(state.billing.availableCreditCents) }) }}</p>
            <p v-if="state.billing.cleanupAt" class="backup-notice" role="status">{{ $t('workbench.mobileBackup.cleanupDeadline', { time: deadline(state.billing.cleanupAt) }) }}</p>
            <button v-if="state.enabled || canWrite" :disabled="saving" @click="openBilling">{{ $t('workbench.mobileBackup.manageBilling') }}</button>
          </template>
          <p v-if="error" role="alert" class="backup-error">{{ error }}</p>
          <div class="backup-actions">
            <button role="button" :tabindex="saving ? -1 : 0" :aria-disabled="saving" :disabled="saving" @keydown.enter.prevent="close" @keydown.space.prevent="close" @click="close">{{ $t('workbench.mobileBackup.' + (state.decided ? 'close' : 'decline')) }}</button>
            <button v-if="state.enabled" role="button" :tabindex="saving ? -1 : 0" :aria-disabled="saving" :disabled="saving" @keydown.enter.prevent="save(false)" @keydown.space.prevent="save(false)" @click="save(false)">{{ $t('workbench.mobileBackup.disable') }}</button>
            <button v-else-if="canWrite" class="backup-btn-primary" role="button" :tabindex="saving ? -1 : 0" :aria-disabled="saving" :disabled="saving" @keydown.enter.prevent="save(true)" @keydown.space.prevent="save(true)" @click="save(true)">{{ $t('workbench.mobileBackup.enable') }}</button>
            <button v-else class="backup-btn-primary" role="button" :tabindex="saving ? -1 : 0" :aria-disabled="saving" :disabled="saving" @keydown.enter.prevent="openBilling" @keydown.space.prevent="openBilling" @click="openBilling">{{ $t('workbench.mobileBackup.manageBilling') }}</button>
          </div>
        </section>
      </div>
      <!-- C53: opened on purpose (e.g. from the large-file dialog) but the cloud service can't be reached: say so
           instead of opening nothing. No consent is implied; 重试 re-reads the state. -->
      <div v-else-if="open && unreachable" class="backup-overlay awd-scrim" v-awd-modal="closeUnreachable">
        <section class="backup-dialog" role="dialog" aria-modal="true" aria-labelledby="backup-title-unreachable" tabindex="-1">
          <h2 id="backup-title-unreachable">{{ $t('workbench.mobileBackup.title') }}</h2>
          <p role="alert" class="backup-error">{{ $t('workbench.mobileBackup.unreachable') }}</p>
          <div class="backup-actions">
            <button role="button" @click="closeUnreachable">{{ $t('workbench.mobileBackup.close') }}</button>
            <button class="backup-btn-primary" role="button" @click="refresh({ explicit: true })">{{ $t('common.retry') }}</button>
          </div>
        </section>
      </div>
    </Teleport>
  </view>
</template>
<script>
import { OPEN_BACKUP_CONSENT_EVENT } from '@/utils/largeFileBackup.js'
import { deleteMissingMobileBackups, getMissingMobileBackups, getMobileBackupConsent, setMobileBackupConsent } from '@/services/api.js'
import { ACCOUNT_CHANGED_EVENT } from '@/utils/requireAccount.js'
import { accountPageUrl } from '@/utils/siteLinks.js'
import { openExternalUrl } from '@/utils/externalLink.js'
import { errorText } from '@/utils/errorToast.js'
// Per account: the list of missing files the user chose to keep. A different list is mentioned again.
const KEPT_KEY = 'awd_missing_backups_kept:'
export default {
  data: () => ({ missingFiles: null, confirmingDelete: false, keptMissing: '', state: null, open: false, unreachable: false, saving: false, error: '', dismissedScope: '', epoch: 0, requestId: 0, stopped: false, timer: null, lastInputAt: 0 }),
  computed: {
    canWrite() {
      if (this.state?.cloudAccess != null) return this.state.cloudAccess.canWrite === true
      return this.state?.subscriptionActive === true
    },
    /** Why an enabled backup is not uploading: plan ended, writes paused over billing, or terms not accepted yet. */
    blockedReason() {
      if (this.state?.cloudAccess == null || this.state.cloudAccess.reason === 'subscription') return 'planEnded'
      return this.state.billing?.accepted ? 'writesPaused' : 'accessRequired'
    },
    missingCount() { return this.state?.enabled ? this.state.missingBackups || 0 : 0 },
    missingKept() { return this.keptMissing === this.state?.missingBackupsKey },
    backupLabel() {
      if (!this.state?.decided) return 'undecided'
      if (!this.state?.enabled) return 'disabled'
      if (!this.canWrite) return 'paused'
      if (this.state.objectBackup?.state === 'quota_full') return 'storageFull'
      if (this.state.objectBackup?.state === 'pending') return 'awaitingSync'
      if (this.state.objectBackup?.state === 'syncing') return 'syncing'
      return 'enabled'
    },
  },
  watch: { open(value) { this.forgetMissing(); if (value) this.$nextTick(() => this.$refs.dialog?.focus()) } },
  mounted() {
    // Account changes are broadcast on the uni event bus (requireAccount.broadcastAccountChanged), not on window.
    uni.$on(ACCOUNT_CHANGED_EVENT, this.accountChanged)
    // C12：交稿被大文件挡住时，说明里的「开启文件云端备份」直接打开这里
    this._openFromElsewhere = () => this.openDialog({ explicit: true })
    uni.$on(OPEN_BACKUP_CONSENT_EVENT, this._openFromElsewhere)
    document.addEventListener('pointerdown', this.noteInput, true)
    document.addEventListener('keydown', this.noteInput, true)
    this.refresh({ prompt: true })
  },
  beforeUnmount() {
    this.stopped = true; this.epoch++; clearTimeout(this.timer)
    uni.$off(ACCOUNT_CHANGED_EVENT, this.accountChanged)
    if (this._openFromElsewhere) uni.$off(OPEN_BACKUP_CONSENT_EVENT, this._openFromElsewhere)
    document.removeEventListener('pointerdown', this.noteInput, true)
    document.removeEventListener('keydown', this.noteInput, true)
  },
  methods: {
    money(value) {
      if (!Number.isFinite(value)) return '—'
      const currency = this.state?.billing?.cashCurrency
      if (!['CNY', 'USD'].includes(currency)) return '—'
      return new Intl.NumberFormat(this.$i18n?.locale || 'en-US', { style: 'currency', currency }).format(value / 100)
    },
    deadline(value) {
      const date = new Date(value)
      return Number.isNaN(date.getTime()) ? '—' : new Intl.DateTimeFormat(this.$i18n?.locale || 'en-US', { dateStyle: 'medium', timeStyle: 'short' }).format(date)
    },
    trapFocus(event) {
      const buttons = [...this.$refs.dialog.querySelectorAll('[role="button"][tabindex="0"]:not([aria-disabled="true"])')]
      if (!buttons.length) { event.preventDefault(); return }
      const index = buttons.indexOf(document.activeElement)
      if (event.shiftKey && index <= 0) { event.preventDefault(); buttons.at(-1).focus() }
      else if (!event.shiftKey && (index < 0 || index === buttons.length - 1)) { event.preventDefault(); buttons[0].focus() }
    },
    openDialog(options = {}) { this.open = true; return this.refresh({ ...options, retry: true }) },
    noteInput(event) { if (!this.$refs.dialog?.contains(event.target)) this.lastInputAt = Date.now() },
    accountChanged() { this.epoch++; this.state = null; this.forgetMissing(); this.open = false; this.error = ''; this.saving = false; this.refresh({ prompt: true }) },
    /**
     * Only the check that follows opening the workbench or signing in may ask on its own, and only
     * if the user has not started doing something meanwhile. Background re-checks never pop the
     * dialog over work in progress; an open decision stays visible as 「待选择」 in the status bar.
     */
    async refresh({ prompt = false, explicit = false, retry = false } = {}) {
      clearTimeout(this.timer)
      if (this.saving) return
      const startedAt = Date.now()
      const requestId = ++this.requestId
      const epoch = this.epoch
      try {
        const state = await getMobileBackupConsent({ retry })
        if (this.stopped || epoch !== this.epoch || requestId !== this.requestId) return
        if (this.state?.accountScope && this.state.accountScope !== state.accountScope) { this.open = false; this.error = '' }
        if (this.state?.missingBackupsKey !== state.missingBackupsKey && !this.confirmingDelete) this.forgetMissing()
        this.state = state
        try { this.keptMissing = localStorage.getItem(KEPT_KEY + state.accountScope) || '' } catch (_) {}
        if (state.available) this.unreachable = false
        if (prompt && state.available && !state.decided && this.dismissedScope !== state.accountScope && this.lastInputAt < startedAt) this.open = true
        // C53: opened on purpose → say it can't open now; a background check stays silent
        if (!state.available) { if (explicit) this.unreachable = true; else if (!this.unreachable) this.open = false }
      } catch (_) {
        // Unavailable cloud must never block local work or imply consent. Opened on purpose: say so (C53).
        if (explicit && !this.stopped && epoch === this.epoch && requestId === this.requestId) this.unreachable = true
      }
      finally { if (!this.stopped && epoch === this.epoch) this.timer = setTimeout(() => this.refresh(), 60000) }
    },
    closeUnreachable() { this.open = false; this.unreachable = false },
    async close() {
      if (this.saving) return
      if (this.error) { this.dismissedScope = this.state.accountScope; this.open = false; return }
      if (!this.state.decided) await this.save(false); else this.open = false
    },
    forgetMissing() { this.missingFiles = null; this.confirmingDelete = false },
    keepMissing() {
      this.keptMissing = this.state.missingBackupsKey
      try { localStorage.setItem(KEPT_KEY + this.state.accountScope, this.keptMissing) } catch (_) {}
      this.open = false
    },
    showMissing() { return this.loadMissing(() => getMissingMobileBackups()) },
    /** Only what was listed on screen, and only after the second question. */
    deleteMissing() {
      const accountScope = this.state.accountScope, files = this.missingFiles
      return this.loadMissing(() => deleteMissingMobileBackups({ accountScope, files }))
    },
    async loadMissing(request) {
      if (this.saving) return
      const epoch = this.epoch
      this.saving = true; this.error = ''; this.requestId++
      try {
        const { files } = await request()
        if (this.stopped || epoch !== this.epoch) return
        this.missingFiles = files; this.confirmingDelete = false
        this.state = { ...this.state, missingBackups: files.length }
      } catch (e) { if (epoch === this.epoch) this.error = errorText(e, this.$t('workbench.mobileBackup.error'), { fixed: true }) }
      finally { if (epoch === this.epoch) this.saving = false }
      // The poll that ran into `saving` stopped its own timer; a full space may have room again.
      if (!this.stopped && epoch === this.epoch) { clearTimeout(this.timer); this.timer = setTimeout(() => this.refresh(), 5000) }
    },
    openBilling() {
      openExternalUrl(accountPageUrl())
    },
    async save(enabled) {
      if (this.saving || !this.state?.accountScope) return
      const epoch = this.epoch
      const scope = this.state.accountScope
      this.saving = true; this.error = ''; this.requestId++
      try {
        const result = await setMobileBackupConsent({ enabled, consentVersion: this.state.consentVersion, accountScope: scope })
        if (this.stopped || epoch !== this.epoch) return
        this.state = { ...result, available: true, accountScope: scope }
        this.open = false
      } catch (e) { if (epoch === this.epoch) this.error = errorText(e, this.$t('workbench.mobileBackup.error'), { fixed: true }) }
      finally { if (epoch === this.epoch) this.saving = false }
    },
  },
}
</script>
<style scoped>
.backup-trigger { margin: 0; padding: 0 10px; line-height: 24px; background: transparent; border: 0; color: inherit; font: inherit; cursor: pointer; }
.backup-trigger::after { border: 0; }
.backup-overlay { position: fixed; inset: 0; z-index: 2200; display: flex; align-items: center; justify-content: center; padding: var(--awd-space-4); background: var(--awd-overlay); }
.backup-dialog { width: min(520px, 100%); max-height: 85vh; overflow: auto; box-sizing: border-box; padding: var(--awd-space-6); border: 1px solid var(--awd-border); border-radius: var(--awd-radius-dialog); background: var(--awd-surface); color: var(--awd-text); box-shadow: var(--awd-shadow-lg); font-size: var(--awd-font-size-reading); line-height: var(--awd-line-height-ui); }
.backup-dialog h2 { margin: 0 0 var(--awd-space-4); font-size: var(--awd-font-size-title); }
.backup-notice { padding: var(--awd-space-3); border: 1px solid var(--awd-border); border-radius: var(--awd-radius-md); background: var(--awd-surface-3); margin: 0 0 var(--awd-space-3); }
.backup-missing { margin: 0 0 var(--awd-space-5); padding: var(--awd-space-3); border: 1px solid var(--awd-border); border-radius: var(--awd-radius-md); }
.backup-missing p { margin: 0 0 var(--awd-space-2); }
.backup-missing-list { max-height: 30vh; overflow: auto; margin: 0; padding-inline-start: var(--awd-space-5); overflow-wrap: anywhere; }
.backup-actions { display: flex; flex-wrap: wrap; gap: var(--awd-space-3); justify-content: flex-end; margin-top: var(--awd-space-5); }
.backup-actions button { background: var(--awd-surface-3); color: var(--awd-text); border: 1px solid var(--awd-border); border-radius: var(--awd-radius-md); font: inherit; padding: var(--awd-space-2) var(--awd-space-4); cursor: pointer; }
.backup-actions button.backup-btn-primary { background: var(--awd-accent); color: #fff; border-color: var(--awd-accent); }
.backup-actions button:disabled { opacity: .5; }
.backup-actions button:focus-visible, .backup-trigger:focus-visible { outline: var(--awd-focus-width) solid var(--awd-accent); outline-offset: var(--awd-focus-offset); }
.backup-error { color: var(--awd-danger); }
</style>
