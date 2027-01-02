<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<template>
  <div v-document-mask @awd-mask-ready="$refs.panel?.focus?.()" @awd-mask-failed="$emit('close')" class="archive-dialog-mask awd-scrim" @click.self="close">
    <section
      ref="panel"
      class="archive-dialog"
      role="dialog"
      aria-modal="true"
      tabindex="-1"
      :aria-label="$t('version.archiveDialogTitle')"
    >
      <header class="archive-dialog-header">
        <view class="archive-dialog-title-wrap">
          <text class="archive-dialog-title">{{ $t('version.archiveDialogTitle') }}</text>
          <text v-if="matterName" class="archive-dialog-matter">{{ matterName }}</text>
        </view>
        <component
          :is="'button'"
          type="button"
          class="archive-close-btn"
          :aria-label="$t('common.close')"
          @click="close"
        >×</component>
      </header>

      <view class="archive-tabs" role="tablist">
        <component
          :is="'button'"
          type="button"
          role="tab"
          class="archive-tab"
          :class="{ 'is-active': activeTab === 'export' }"
          :aria-selected="activeTab === 'export' ? 'true' : 'false'"
          :disabled="!canExport"
          @click="switchTab('export')"
        >{{ $t('version.archiveTabExport') }}</component>
        <component
          :is="'button'"
          type="button"
          role="tab"
          class="archive-tab"
          :class="{ 'is-active': activeTab === 'verify' }"
          :aria-selected="activeTab === 'verify' ? 'true' : 'false'"
          @click="switchTab('verify')"
        >{{ $t('version.archiveTabVerify') }}</component>
      </view>

      <!-- Export Tab -->
      <view v-if="activeTab === 'export'" class="archive-body">
        <view class="archive-lead">{{ $t('version.archiveExportSummary') }}</view>

        <view class="archive-sign-row">
          <view class="archive-sign-info">
            <text class="archive-row-label">{{ $t('version.archiveSigningLabel') }}</text>
            <text v-if="signingLoading" class="archive-row-meta">{{ $t('version.archiveCheckingKey') }}</text>
            <text v-else-if="signingStatus && signingStatus.configured" class="archive-row-meta archive-mono">
              {{ $t('version.archiveKeyReady', { keyId: signingStatus.keyId }) }}
            </text>
            <text v-else class="archive-row-meta">{{ $t('version.archiveNoKeyHint') }}</text>
          </view>

          <view class="archive-sign-control">
            <component
              v-if="signingStatus && signingStatus.configured"
              :is="'label'"
              class="archive-toggle"
            >
              <component
                :is="'input'"
                type="checkbox"
                :checked="signArchive"
                :disabled="exporting"
                @change="signArchive = $event.target.checked"
              />
              <text>{{ $t('version.archiveSignToggle') }}</text>
            </component>
            <component
              v-else-if="!signingLoading"
              :is="'button'"
              type="button"
              class="archive-link-btn"
              :disabled="generatingKey || exporting"
              @click="onGenerateKey"
            >{{ generatingKey ? $t('version.archiveGeneratingKey') : $t('version.archiveGenerateKey') }}</component>
          </view>
        </view>

        <view v-if="signingStatus && signingStatus.configured && signingStatus.publicKeyPem" class="archive-key-disclosure">
          <component
            :is="'button'"
            type="button"
            class="archive-link-btn"
            @click="showPublicKey = !showPublicKey"
          >{{ showPublicKey ? $t('version.archiveHidePubKey') : $t('version.archiveShowPubKey') }}</component>
          <view v-if="showPublicKey" class="archive-pubkey-box">
            <text class="archive-pubkey-pem archive-mono">{{ signingStatus.publicKeyPem }}</text>
            <component
              :is="'button'"
              type="button"
              class="archive-link-btn"
              @click="copyText(signingStatus.publicKeyPem)"
            >{{ $t('version.archiveCopyPubKey') }}</component>
          </view>
        </view>

        <view v-if="exportError" class="archive-alert archive-alert-danger" role="alert">
          <text>{{ exportError }}</text>
        </view>

        <view v-if="exportDone" class="archive-result archive-result-ok" role="status">
          <view class="archive-result-head">
            <text class="archive-result-title">{{ $t('version.archiveExportDoneTitle') }}</text>
            <text class="archive-badge" :class="exportDone.signed ? 'is-signed' : 'is-unsigned'">
              {{ exportDone.signed ? $t('version.archiveBadgeSigned') : $t('version.archiveBadgeUnsigned') }}
            </text>
          </view>
          <view class="archive-kv">
            <text class="archive-k">{{ $t('version.archiveFileNameLabel') }}</text>
            <text class="archive-v archive-mono">{{ exportDone.fileName }}</text>
          </view>
          <view v-if="exportDone.manifestDigest" class="archive-kv">
            <text class="archive-k">{{ $t('version.archiveDigestLabel') }}</text>
            <view class="archive-v-copy">
              <text class="archive-v archive-mono">{{ shortDigest(exportDone.manifestDigest) }}</text>
              <component :is="'button'" type="button" class="archive-link-btn" @click="copyText(exportDone.manifestDigest)">
                {{ $t('version.archiveCopy') }}
              </component>
            </view>
          </view>
        </view>

        <footer class="archive-footer">
          <component :is="'button'" type="button" class="archive-btn archive-btn-secondary" @click="close">
            {{ $t('common.close') }}
          </component>
          <component
            :is="'button'"
            type="button"
            class="archive-btn archive-btn-primary"
            :disabled="exporting || !canExport"
            @click="onExport"
          >{{ exporting ? $t('version.archiveExporting') : $t('version.archiveExportAction') }}</component>
        </footer>
      </view>

      <!-- Verify Tab -->
      <view v-else class="archive-body">
        <view class="archive-lead">{{ $t('version.archiveVerifySummary') }}</view>

        <view class="archive-picker-row">
          <component
            :is="'input'"
            ref="fileInput"
            type="file"
            accept=".zip,application/zip"
            class="archive-file-input"
            @change="onFileSelected"
          />
          <component
            :is="'button'"
            type="button"
            class="archive-btn archive-btn-secondary"
            :disabled="verifying"
            @click="triggerFilePicker"
          >{{ $t('version.archiveChooseZip') }}</component>
          <text class="archive-selected-name archive-mono">
            {{ selectedFile ? selectedFile.name : $t('version.archiveNoFileSelected') }}
          </text>
        </view>

        <view class="archive-pubkey-toggle-row">
          <view class="archive-pubkey-actions">
            <component
              :is="'button'"
              type="button"
              class="archive-link-btn"
              @click="showExpectedPubKey = !showExpectedPubKey"
            >{{ showExpectedPubKey ? $t('version.archiveHideExpectedKey') : $t('version.archivePinExpectedKey') }}</component>
            <text v-if="hasExpectedKey && !showExpectedPubKey" class="archive-key-active-hint">
              {{ $t('version.archiveExpectedKeyActive') }}
            </text>
            <component
              v-if="hasExpectedKey"
              :is="'button'"
              type="button"
              class="archive-link-btn"
              @click="clearExpectedKey"
            >{{ $t('version.archiveClearExpectedKey') }}</component>
          </view>
          <component
            v-if="showExpectedPubKey"
            :is="'textarea'"
            class="archive-textarea archive-mono"
            rows="4"
            :value="expectedPublicKeyPem"
            :placeholder="$t('version.archiveExpectedKeyPlaceholder')"
            @input="expectedPublicKeyPem = $event.target.value"
          />
        </view>

        <view v-if="verifyError" class="archive-alert archive-alert-danger" role="alert">
          <text>{{ verifyError }}</text>
        </view>

        <view v-if="verifyReport" class="archive-result" :class="reportToneClass" role="status">
          <view class="archive-result-head">
            <text class="archive-result-title">{{ reportHeadline }}</text>
          </view>
          <text class="archive-result-desc">{{ reportDescription }}</text>
          <text v-if="verifyReport.historyTruncated || verifyReport.activityTruncated" class="archive-result-desc">
            {{ $t('version.archiveTruncatedNotice') }}
          </text>

          <view class="archive-meta-grid">
            <view v-if="verifyReport.matterName" class="archive-kv">
              <text class="archive-k">{{ $t('version.archiveMatterLabel') }}</text>
              <text class="archive-v">{{ verifyReport.matterName }}</text>
            </view>
            <view v-if="verifyReport.exportedAt" class="archive-kv">
              <text class="archive-k">{{ $t('version.archiveExportedAtLabel') }}</text>
              <text class="archive-v archive-mono">{{ verifyReport.exportedAt }}</text>
            </view>
            <view class="archive-kv">
              <text class="archive-k">{{ $t('version.archiveFilesCheckedLabel') }}</text>
              <text class="archive-v">{{ $t('version.archiveFilesCheckedValue', { active: verifyReport.checkedFileCount, deleted: (verifyReport.softDeletedFileCount || 0) + (verifyReport.historyDeletedFileCount || 0) }) }}</text>
            </view>
            <view class="archive-kv">
              <text class="archive-k">{{ $t('version.archiveHistoryCheckedLabel') }}</text>
              <text class="archive-v">{{ $t('version.archiveHistoryCheckedValue', { versions: verifyReport.versionCommitCount || 0, events: verifyReport.activityEventCount || 0 }) }}</text>
            </view>
          </view>

          <view v-if="verifyReport.issues && verifyReport.issues.length" class="archive-issues">
            <view v-for="(issue, idx) in verifyReport.issues" :key="idx" class="archive-issue-row">
              <text class="archive-issue-msg">{{ formatIssue(issue) }}</text>
            </view>
          </view>

          <view v-if="hasTechnicalDetails" class="archive-tech-disclosure">
            <component
              :is="'button'"
              type="button"
              class="archive-link-btn"
              @click="showTechDetails = !showTechDetails"
            >{{ showTechDetails ? $t('version.archiveHideTechDetails') : $t('version.archiveShowTechDetails') }}</component>
            <view v-if="showTechDetails" class="archive-tech-box">
              <view v-if="verifyReport.manifestDigest" class="archive-kv">
                <text class="archive-k">{{ $t('version.archiveDigestLabel') }}</text>
                <text class="archive-v archive-mono">{{ shortDigest(verifyReport.manifestDigest) }}</text>
              </view>
              <view v-if="verifyReport.keyId" class="archive-kv">
                <text class="archive-k">{{ $t('version.archiveKeyIdLabel') }}</text>
                <text class="archive-v archive-mono">{{ verifyReport.keyId }}</text>
              </view>
              <view v-for="(issue, idx) in (verifyReport.issues || [])" :key="'diag-' + idx" class="archive-tech-code archive-mono">
                <text>[{{ issue.code }}]{{ issue.path ? ` ${issue.path}` : '' }}</text>
              </view>
            </view>
          </view>
        </view>

        <footer class="archive-footer">
          <component :is="'button'" type="button" class="archive-btn archive-btn-secondary" @click="close">
            {{ $t('common.close') }}
          </component>
          <component
            :is="'button'"
            type="button"
            class="archive-btn archive-btn-primary"
            :disabled="verifying || !selectedFile"
            @click="onVerify"
          >{{ verifying ? $t('version.archiveVerifying') : $t('version.archiveVerifyAction') }}</component>
        </footer>
      </view>
    </section>
  </div>
</template>

<script>
import { documentMask } from '@/utils/outsidePress.js'
import {
  getMatterArchiveSigningStatus,
  generateMatterArchiveSigningKey,
  exportMatterArchive,
  verifyMatterArchive,
} from '@/services/api.js'
import { setGlobalOverlay } from '@/utils/overlayState.js'

export default {
  directives: { documentMask },
  name: 'MatterArchiveDialog',
  props: {
    projectId: { type: [Number, String], default: null },
    matterName: { type: String, default: '' },
    initialMode: { type: String, default: 'export' },
    beforeExport: { type: Function, default: null },
  },
  emits: ['close'],
  data() {
    return {
      activeTab: this.initialMode === 'verify' ? 'verify' : 'export',
      signingLoading: false,
      signingStatus: null,
      signArchive: false,
      generatingKey: false,
      showPublicKey: false,
      exporting: false,
      exportError: '',
      exportDone: null,

      selectedFile: null,
      showExpectedPubKey: false,
      expectedPublicKeyPem: '',
      showTechDetails: false,
      verifying: false,
      verifyError: '',
      verifyReport: null,
    }
  },
  computed: {
    canExport() {
      return this.projectId != null && this.projectId !== ''
    },
    hasExpectedKey() {
      return !!(this.expectedPublicKeyPem && this.expectedPublicKeyPem.trim())
    },
    hasTechnicalDetails() {
      if (!this.verifyReport) return false
      return !!(
        this.verifyReport.manifestDigest
        || this.verifyReport.keyId
        || (this.verifyReport.issues && this.verifyReport.issues.length)
      )
    },
    reportToneClass() {
      if (!this.verifyReport) return ''
      if (this.verifyReport.status === 'verified') return 'archive-result-ok'
      if (this.verifyReport.status === 'unsigned-hashes-ok') return 'archive-result-warn'
      if (this.verifyReport.status === 'tampered') return 'archive-result-danger'
      return 'archive-result-muted'
    },
    reportHeadline() {
      if (!this.verifyReport) return ''
      if (this.verifyReport.status === 'verified') {
        return this.$t(
          this.verifyReport.pinnedKeyChecked
            ? 'version.archiveStatusVerifiedPinned'
            : 'version.archiveStatusVerifiedEmbedded',
        )
      }
      const map = {
        'unsigned-hashes-ok': 'version.archiveStatusUnsignedOk',
        tampered: 'version.archiveStatusTampered',
        'unverifiable-legacy': 'version.archiveStatusUnverifiable',
      }
      return this.$t(map[this.verifyReport.status] || 'version.archiveStatusUnverifiable')
    },
    reportDescription() {
      if (!this.verifyReport) return ''
      if (this.verifyReport.status === 'verified') {
        return this.$t(
          this.verifyReport.pinnedKeyChecked
            ? 'version.archiveStatusVerifiedPinnedDesc'
            : 'version.archiveStatusVerifiedEmbeddedDesc',
        )
      }
      const map = {
        'unsigned-hashes-ok': 'version.archiveStatusUnsignedOkDesc',
        tampered: 'version.archiveStatusTamperedDesc',
        'unverifiable-legacy': 'version.archiveStatusUnverifiableDesc',
      }
      return this.$t(map[this.verifyReport.status] || 'version.archiveStatusUnverifiableDesc')
    },
  },
  mounted() {
    this._overlayHolder = Symbol('matter-archive-dialog')
    setGlobalOverlay(true, this._overlayHolder)
    if (!this.canExport) {
      this.activeTab = 'verify'
    } else {
      this.loadSigningStatus()
    }
    this._keyHandler = (e) => {
      if (e.key === 'Escape') {
        e.preventDefault()
        this.close()
      }
    }
    if (typeof window !== 'undefined') {
      window.addEventListener('keydown', this._keyHandler, true)
    }
    this.$nextTick(() => {
      if (this.$refs.panel && this.$refs.panel.focus) this.$refs.panel.focus()
    })
  },
  beforeUnmount() {
    this._disposed = true
    if (this._overlayHolder) setGlobalOverlay(false, this._overlayHolder)
    if (typeof window !== 'undefined' && this._keyHandler) {
      window.removeEventListener('keydown', this._keyHandler, true)
    }
  },
  methods: {
    close() {
      this.$emit('close')
    },
    switchTab(tab) {
      if (tab === 'export' && !this.canExport) return
      this.activeTab = tab
    },
    async loadSigningStatus() {
      if (!this.canExport) return
      this.signingLoading = true
      try {
        const res = await getMatterArchiveSigningStatus(this.projectId)
        if (this._disposed) return
        const data = (res && res.data) || null
        this.signingStatus = data
        this.signArchive = !!(data && data.configured)
      } catch {
        if (!this._disposed) this.signingStatus = { configured: false }
      } finally {
        if (!this._disposed) this.signingLoading = false
      }
    },
    async onGenerateKey() {
      if (this.generatingKey || !this.canExport) return
      this.generatingKey = true
      this.exportError = ''
      try {
        const res = await generateMatterArchiveSigningKey(this.projectId, false)
        if (this._disposed) return
        const data = (res && res.data) || null
        this.signingStatus = data
        this.signArchive = !!(data && data.configured)
      } catch (e) {
        if (!this._disposed) this.exportError = (e && e.message) || this.$t('version.archiveGenerateKeyFailed')
      } finally {
        if (!this._disposed) this.generatingKey = false
      }
    },
    async onExport() {
      if (this.exporting || !this.canExport) return
      this.exporting = true
      this.exportError = ''
      this.exportDone = null
      try {
        if (typeof this.beforeExport === 'function') {
          const prep = await this.beforeExport()
          if (prep === false || (prep && typeof prep === 'object' && prep.failed > 0)) {
            throw new Error(this.$t('version.archiveSaveBeforeExportFailed'))
          }
        }
        const shouldSign = !!(this.signingStatus && this.signingStatus.configured && this.signArchive)
        const result = await exportMatterArchive(this.projectId, { sign: shouldSign })
        if (this._disposed) return
        this.triggerDownload(result.blob, result.fileName)
        this.exportDone = {
          fileName: result.fileName,
          manifestDigest: result.manifestDigest,
          signed: result.signed,
          keyId: result.keyId,
          fileCount: result.fileCount,
        }
      } catch (e) {
        if (!this._disposed) this.exportError = (e && e.message) || this.$t('version.archiveExportFailed')
      } finally {
        if (!this._disposed) this.exporting = false
      }
    },
    triggerDownload(blob, fileName) {
      if (typeof document === 'undefined' || typeof URL === 'undefined' || !blob) return
      const url = URL.createObjectURL(blob)
      const a = document.createElement('a')
      a.href = url
      a.download = fileName
      a.style.display = 'none'
      document.body.appendChild(a)
      a.click()
      document.body.removeChild(a)
      setTimeout(() => URL.revokeObjectURL(url), 5000)
    },
    triggerFilePicker() {
      const input = this.$refs.fileInput
      if (input && input.click) input.click()
    },
    onFileSelected(event) {
      const files = event && event.target && event.target.files
      this.selectedFile = files && files.length ? files[0] : null
      this.verifyReport = null
      this.verifyError = ''
      this.showTechDetails = false
    },
    clearExpectedKey() {
      this.expectedPublicKeyPem = ''
      this.showExpectedPubKey = false
    },
    async onVerify() {
      if (this.verifying || !this.selectedFile) return
      this.verifying = true
      this.verifyError = ''
      this.verifyReport = null
      this.showTechDetails = false
      try {
        const report = await verifyMatterArchive(this.selectedFile, {
          projectId: this.canExport ? this.projectId : null,
          publicKeyPem: this.expectedPublicKeyPem ? this.expectedPublicKeyPem.trim() : '',
        })
        if (!this._disposed) this.verifyReport = report
      } catch (e) {
        if (!this._disposed) this.verifyError = (e && e.message) || this.$t('version.archiveVerifyFailed')
      } finally {
        if (!this._disposed) this.verifying = false
      }
    },
    formatIssue(issue) {
      const code = issue && issue.code ? String(issue.code) : ''
      const path = issue && issue.path ? String(issue.path) : ''
      const keyMap = {
        FILE_HASH_MISMATCH: 'version.archiveIssueFileModified',
        FILE_SIZE_MISMATCH: 'version.archiveIssueFileSizeMismatch',
        MISSING_FILE: 'version.archiveIssueMissingFile',
        UNEXPECTED_FILE: 'version.archiveIssueUnexpectedFile',
        MANIFEST_DIGEST_MISMATCH: 'version.archiveIssueManifestAltered',
        MANIFEST_MISSING: 'version.archiveIssueManifestMissing',
        MANIFEST_INVALID_JSON: 'version.archiveIssueManifestInvalid',
        MANIFEST_CANONICALIZATION_FAILED: 'version.archiveIssueManifestInvalid',
        MANIFEST_DIGEST_MISSING: 'version.archiveIssueManifestInvalid',
        MANIFEST_FILES_MISSING: 'version.archiveIssueManifestInvalid',
        MANIFEST_FILE_ENTRY_INVALID: 'version.archiveIssueManifestInvalid',
        UNSUPPORTED_CANONICALIZATION: 'version.archiveIssueManifestInvalid',
        UNKNOWN_FILE_STATUS: 'version.archiveIssueManifestInvalid',
        UNSUPPORTED_SCHEMA: 'version.archiveIssueUnsupportedSchema',
        SIGNATURE_INVALID: 'version.archiveIssueSignatureInvalid',
        SIGNATURE_MALFORMED: 'version.archiveIssueSignatureInvalid',
        UNSUPPORTED_SIGNATURE_ALGORITHM: 'version.archiveIssueSignatureInvalid',
        INVALID_DOMAIN_SEPARATOR: 'version.archiveIssueSignatureInvalid',
        SIGNATURE_UNVERIFIABLE: 'version.archiveIssueSignatureInvalid',
        SIGNATURE_KEY_MISMATCH: 'version.archiveIssueSignatureKeyMismatch',
        SIGNATURE_KEY_FINGERPRINT_MISMATCH: 'version.archiveIssueSignatureKeyMismatch',
        SIGNATURE_KEY_ID_MISMATCH: 'version.archiveIssueSignatureKeyMismatch',
        SIGNATURE_MISSING: 'version.archiveIssueSignatureMissing',
        SIGNATURE_KEY_MISSING: 'version.archiveIssuePublicKeyInvalid',
        PUBLIC_KEY_INVALID: 'version.archiveIssuePublicKeyInvalid',
        UNSAFE_ARCHIVE_PATH: 'version.archiveIssueUnsafePath',
        UNSAFE_MANIFEST_PATH: 'version.archiveIssueUnsafePath',
        DUPLICATE_ARCHIVE_ENTRY: 'version.archiveIssueDuplicateEntry',
        ARCHIVE_TOO_MANY_ENTRIES: 'version.archiveIssueArchiveLimit',
        ARCHIVE_SIZE_LIMIT_EXCEEDED: 'version.archiveIssueArchiveLimit',
        MANIFEST_TOO_LARGE: 'version.archiveIssueArchiveLimit',
        ZIP_ENTRY_SIZE_MISMATCH: 'version.archiveIssueArchiveLimit',
        DIRECTORY_HAS_PAYLOAD: 'version.archiveIssueArchiveLimit',
        INVALID_ZIP: 'version.archiveIssueInvalidZip',
        EMPTY_OR_INVALID_ZIP: 'version.archiveIssueInvalidZip',
      }
      const key = keyMap[code] || 'version.archiveIssueGeneric'
      return this.$t(key, { path: path || 'manifest.json' })
    },
    shortDigest(hex) {
      if (!hex || hex.length <= 24) return hex || ''
      return `${hex.slice(0, 12)}…${hex.slice(-12)}`
    },
    copyText(text) {
      if (!text) return
      if (typeof navigator !== 'undefined' && navigator.clipboard && navigator.clipboard.writeText) {
        navigator.clipboard.writeText(text).then(() => {
          if (typeof uni !== 'undefined' && uni.showToast) {
            uni.showToast({ title: this.$t('version.archiveCopied'), icon: 'none' })
          }
        }).catch(() => {})
      }
    },
  },
}
</script>

<style lang="scss" scoped>
.archive-dialog-mask {
  position: fixed;
  inset: 0;
  z-index: 10060;
  background: var(--awd-overlay);
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 16px;
}

.archive-dialog {
  box-sizing: border-box;
  width: min(560px, 94vw);
  max-height: 86vh;
  overflow: auto;
  background: var(--awd-surface);
  color: var(--awd-text);
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-dialog);
  box-shadow: var(--awd-shadow-lg);
  padding: 20px 24px;
  outline: none;
}

.archive-dialog-header {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 14px;
}

.archive-dialog-title-wrap {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.archive-dialog-title {
  font-size: var(--awd-font-size-title);
  font-weight: 600;
  color: var(--awd-text);
}

.archive-dialog-matter {
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-text-3);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.archive-close-btn {
  border: 0;
  background: transparent;
  color: var(--awd-text-3);
  font-size: var(--awd-font-size-title);
  line-height: 1;
  padding: 4px 8px;
  border-radius: var(--awd-radius-md);
  cursor: pointer;
}

.archive-close-btn:hover {
  background: var(--awd-surface-2);
  color: var(--awd-text);
}

.archive-tabs {
  display: flex;
  gap: 4px;
  border-bottom: 1px solid var(--awd-border);
  margin-bottom: 16px;
}

.archive-tab {
  border: 0;
  border-bottom: 2px solid transparent;
  background: transparent;
  color: var(--awd-text-2);
  font-size: var(--awd-font-size-body);
  font-weight: 500;
  padding: 8px 12px;
  cursor: pointer;
}

.archive-tab.is-active {
  color: var(--awd-accent-text);
  border-bottom-color: var(--awd-accent);
}

.archive-tab:disabled {
  opacity: 0.45;
  cursor: default;
}

.archive-body {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.archive-lead {
  font-size: var(--awd-font-size-body);
  line-height: 1.55;
  color: var(--awd-text-2);
}

.archive-sign-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 10px 12px;
  background: var(--awd-surface-2);
  border: 1px solid var(--awd-border-subtle);
  border-radius: var(--awd-radius-md);
}

.archive-sign-info {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.archive-row-label {
  font-size: var(--awd-font-size-body);
  font-weight: 500;
  color: var(--awd-text);
}

.archive-row-meta {
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-text-2);
}

.archive-sign-control {
  flex-shrink: 0;
}

.archive-toggle {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: var(--awd-font-size-body);
  color: var(--awd-text);
  cursor: pointer;
}

.archive-toggle input {
  accent-color: var(--awd-accent);
}

.archive-link-btn {
  border: 0;
  background: transparent;
  color: var(--awd-accent-text);
  font-size: var(--awd-panel-fs-meta);
  padding: 0;
  text-decoration: underline;
  cursor: pointer;
}

.archive-link-btn:disabled {
  opacity: 0.5;
  cursor: default;
}

.archive-key-disclosure {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 8px;
}

.archive-pubkey-box {
  width: 100%;
  box-sizing: border-box;
  padding: 10px 12px;
  background: var(--awd-surface-2);
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-md);
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 6px;
}

.archive-pubkey-pem {
  font-size: var(--awd-panel-fs-meta);
  line-height: 1.45;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  color: var(--awd-text-2);
}

.archive-picker-row {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.archive-file-input {
  display: none;
}

.archive-selected-name {
  flex: 1;
  min-width: 0;
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-text-2);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.archive-pubkey-toggle-row {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 8px;
}

.archive-pubkey-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
}

.archive-key-active-hint {
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-accent-text);
}

.archive-textarea {
  width: 100%;
  box-sizing: border-box;
  padding: 8px 10px;
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-md);
  background: var(--awd-surface-elevated);
  color: var(--awd-text);
  font-size: var(--awd-panel-fs-meta);
  line-height: 1.45;
  resize: vertical;
}

.archive-alert {
  padding: 10px 12px;
  border-radius: var(--awd-radius-md);
  font-size: var(--awd-font-size-body);
  line-height: 1.5;
}

.archive-alert-danger {
  background: var(--awd-danger-soft);
  color: var(--awd-danger-text);
  border: 1px solid var(--awd-danger);
}

.archive-result {
  padding: 12px 14px;
  border-radius: var(--awd-radius-md);
  border: 1px solid var(--awd-border);
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.archive-result-ok {
  background: var(--awd-accent-soft);
  border-color: var(--awd-accent);
}

.archive-result-warn {
  background: var(--awd-warning-soft);
  border-color: var(--awd-warning);
}

.archive-result-danger {
  background: var(--awd-danger-soft);
  border-color: var(--awd-danger);
}

.archive-result-muted {
  background: var(--awd-surface-2);
  border-color: var(--awd-border-strong);
}

.archive-result-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.archive-result-title {
  font-size: var(--awd-font-size-body);
  font-weight: 600;
  color: var(--awd-text);
}

.archive-result-desc {
  font-size: var(--awd-panel-fs-meta);
  line-height: 1.5;
  color: var(--awd-text-2);
}

.archive-badge {
  font-size: var(--awd-panel-fs-meta);
  font-weight: 500;
  padding: 2px 8px;
  border-radius: 999px;
}

.archive-badge.is-signed {
  background: var(--awd-accent);
  color: var(--awd-text-on-accent);
}

.archive-badge.is-unsigned {
  background: var(--awd-surface);
  color: var(--awd-text-2);
  border: 1px solid var(--awd-border);
}

.archive-meta-grid {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding-top: 4px;
  border-top: 1px solid var(--awd-border-subtle);
}

.archive-kv {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 12px;
  font-size: var(--awd-panel-fs-meta);
}

.archive-k {
  color: var(--awd-text-3);
  flex-shrink: 0;
}

.archive-v {
  color: var(--awd-text);
  text-align: end;
  word-break: break-word;
}

.archive-v-copy {
  display: inline-flex;
  align-items: center;
  gap: 8px;
}

.archive-issues {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding-top: 6px;
  border-top: 1px solid var(--awd-border-subtle);
}

.archive-issue-row {
  display: flex;
  flex-direction: column;
  gap: 2px;
  font-size: var(--awd-panel-fs-meta);
}

.archive-issue-code {
  font-weight: 600;
  color: var(--awd-danger-text);
}

.archive-issue-msg {
  color: var(--awd-danger-text);
  word-break: break-word;
}

.archive-tech-disclosure {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 6px;
  padding-top: 6px;
  border-top: 1px solid var(--awd-border-subtle);
}

.archive-tech-box {
  width: 100%;
  box-sizing: border-box;
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 8px 10px;
  border-radius: var(--awd-radius-md);
  background: var(--awd-surface);
  border: 1px solid var(--awd-border-subtle);
}

.archive-tech-code {
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-text-3);
  overflow-wrap: anywhere;
}

.archive-mono {
  font-family: var(--awd-font-mono);
  direction: ltr;
  unicode-bidi: isolate;
}

.archive-footer {
  display: flex;
  justify-content: flex-end;
  gap: 10px;
  margin-top: 4px;
}

.archive-btn {
  height: var(--awd-control-height);
  box-sizing: border-box;
  padding: 0 16px;
  border-radius: var(--awd-radius-md);
  font-size: var(--awd-font-size-body);
  font-weight: 500;
  cursor: pointer;
}

.archive-btn:disabled {
  opacity: 0.5;
  cursor: default;
}

.archive-btn-primary {
  border: 1px solid transparent;
  background: var(--awd-accent);
  color: var(--awd-text-on-accent);
}

.archive-btn-primary:hover:not(:disabled) {
  background: var(--awd-accent-hover);
}

.archive-btn-secondary {
  border: 1px solid var(--awd-border-strong);
  background: var(--awd-surface);
  color: var(--awd-text);
}

.archive-btn-secondary:hover:not(:disabled) {
  background: var(--awd-surface-2);
}
</style>
