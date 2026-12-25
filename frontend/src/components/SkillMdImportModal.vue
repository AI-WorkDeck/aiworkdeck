<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<template>
  <view v-if="visible" class="sm-backdrop awd-scrim" @tap.self="close" @keydown.esc="close">
    <view class="sm-dialog" role="dialog" aria-modal="true" :aria-label="$t('market.skillMdImportTitle')">
      <view class="sm-head">
        <text class="sm-title">{{ $t('market.skillMdImportTitle') }}</text>
        <component :is="'button'" type="button" class="sm-close" :aria-label="$t('common.close')" @click="close">×</component>
      </view>

      <view class="sm-mode-bar">
        <component
          :is="'button'"
          type="button"
          class="sm-mode-btn"
          :class="{ active: inputMode === 'file' }"
          @click="switchMode('file')"
        >{{ $t('market.skillMdModeFile') }}</component>
        <component
          :is="'button'"
          type="button"
          class="sm-mode-btn"
          :class="{ active: inputMode === 'paste' }"
          @click="switchMode('paste')"
        >{{ $t('market.skillMdModePaste') }}</component>
      </view>

      <view class="sm-body">
        <!-- File / ZIP drop & picker -->
        <view
          v-if="inputMode === 'file'"
          class="sm-drop"
          :class="{ dragging }"
          @dragover.prevent="dragging = true"
          @dragleave.prevent="dragging = false"
          @drop.prevent="onDrop"
          @tap="triggerFileInput"
        >
          <input
            ref="fileInput"
            type="file"
            class="sm-hidden-input"
            accept=".md,.markdown,.yaml,.yml,.zip,.txt"
            multiple
            @change="onFilesChosen"
          />
          <svg class="sm-drop-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
            <path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round" />
            <path d="M17 8l-5-5-5 5" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round" />
            <path d="M12 3v12" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round" />
          </svg>
          <text class="sm-drop-primary">{{ selectedLabel || $t('market.skillMdDropPrompt') }}</text>
          <text class="sm-drop-hint">{{ $t('market.skillMdDropHint') }}</text>
        </view>

        <!-- Paste SKILL.md directly -->
        <view v-else class="sm-paste-wrap">
          <textarea
            v-model="pastedMarkdown"
            class="sm-textarea"
            :maxlength="-1"
            :placeholder="$t('market.skillMdPastePlaceholder')"
            @input="onPastedInput"
          />
          <view class="sm-paste-actions">
            <component
              :is="'button'"
              type="button"
              class="sm-btn"
              :disabled="previewing || !pastedMarkdown.trim()"
              @click="previewPasted"
            >{{ previewing ? $t('market.skillMdParsing') : $t('market.skillMdPreviewBtn') }}</component>
          </view>
        </view>

        <view v-if="previewing" class="sm-status" role="status">
          <text>{{ $t('market.skillMdParsing') }}</text>
        </view>

        <view v-if="errorMessage" class="sm-error" role="alert">
          <text>{{ errorMessage }}</text>
        </view>

        <!-- Parsed Preview -->
        <view v-if="preview" class="sm-preview">
          <view class="sm-preview-head">
            <text class="sm-preview-name">{{ preview.name }}</text>
            <text v-if="preview.version" class="sm-preview-ver">v{{ preview.version }}</text>
            <text v-if="preview.license" class="sm-preview-badge">{{ preview.license }}</text>
          </view>
          <text v-if="preview.description" class="sm-preview-desc">{{ preview.description }}</text>

          <view class="sm-meta-grid">
            <view class="sm-meta-row">
              <text class="sm-meta-k">{{ $t('market.kvId') }}</text>
              <text class="sm-meta-v mono">{{ preview.id }}</text>
            </view>
            <view v-if="preview.author" class="sm-meta-row">
              <text class="sm-meta-k">{{ $t('market.kvAuthor') }}</text>
              <text class="sm-meta-v">{{ preview.author }}</text>
            </view>
            <view v-if="preview.provenance" class="sm-meta-row">
              <text class="sm-meta-k">{{ $t('market.kvProvenance') }}</text>
              <text class="sm-meta-v">{{ preview.provenance }}</text>
            </view>
            <view v-if="preview.referenceFiles && preview.referenceFiles.length" class="sm-meta-row">
              <text class="sm-meta-k">{{ $t('market.skillMdRefsLabel') }}</text>
              <text class="sm-meta-v">{{ preview.referenceFiles.join(', ') }}</text>
            </view>
            <view v-if="preview.tabularColumns && preview.tabularColumns.length" class="sm-meta-row">
              <text class="sm-meta-k">{{ $t('market.skillMdTabularColsLabel') }}</text>
              <text class="sm-meta-v">{{ $t('market.skillMdTabularColsCount', { count: preview.tabularColumns.length }) }}</text>
            </view>
          </view>

          <!-- Script safety notice -->
          <view v-if="preview.skippedScripts && preview.skippedScripts.length" class="sm-warn" role="status">
            <text>{{ $t('market.skillMdScriptsSkipped', { count: preview.skippedScripts.length, files: preview.skippedScripts.join(', ') }) }}</text>
          </view>

          <!-- Existing conflict handling -->
          <view v-if="preview.alreadyExists && preview.canOverwrite" class="sm-overwrite" @tap="overwrite = !overwrite">
            <text class="sm-check" :class="{ on: overwrite }">{{ overwrite ? '✓' : '' }}</text>
            <text class="sm-overwrite-text">{{ $t('market.skillMdOverwritePrompt') }}</text>
          </view>
          <view v-else-if="preview.alreadyExists && !preview.canOverwrite" class="sm-error" role="alert">
            <text>{{ $t('market.skillMdConflictBuiltin') }}</text>
          </view>
        </view>
      </view>

      <view class="sm-foot">
        <view class="sm-foot-meta">
          <text
            v-if="!(preview && preview.skippedScripts && preview.skippedScripts.length)"
            class="sm-safety-note"
          >{{ $t('market.skillMdSafetyNote') }}</text>
        </view>
        <view class="sm-foot-btns">
          <component :is="'button'" type="button" class="sm-btn" :disabled="importing" @click="close">{{ $t('market.cancelBtn') }}</component>
          <component
            :is="'button'"
            type="button"
            class="sm-btn primary"
            :disabled="!canSubmit"
            @click="submitImport"
          >{{ importing ? $t('market.skillMdImporting') : $t('market.skillMdConfirmImport') }}</component>
        </view>
      </view>
    </view>
  </view>
</template>

<script>
import { previewSkillMdImport, importSkillMd, importSkillMdZip } from '@/services/api.js'
import { errorText } from '@/utils/errorToast.js'

export default {
  name: 'SkillMdImportModal',
  props: {
    visible: { type: Boolean, default: false },
  },
  emits: ['close', 'imported'],
  data() {
    return {
      inputMode: 'file',
      dragging: false,
      selectedLabel: '',
      zipFile: null,
      payload: null,
      pastedMarkdown: '',
      previewing: false,
      importing: false,
      preview: null,
      previewSeq: 0,
      previewBoundSeq: 0,
      confirmedRequest: null,
      overwrite: false,
      errorMessage: '',
    }
  },
  computed: {
    canSubmit() {
      if (!this.preview || !this.confirmedRequest || this.previewBoundSeq !== this.previewSeq) return false
      if (this.importing || this.previewing) return false
      if (this.preview.alreadyExists) {
        return !!this.preview.canOverwrite && !!this.overwrite
      }
      return true
    },
  },
  watch: {
    visible(val) {
      if (val) this.reset()
      else this.invalidatePreview()
    },
    pastedMarkdown() {
      if (this.inputMode === 'paste') {
        this.onPastedInput()
      }
    },
  },
  methods: {
    invalidatePreview() {
      this.previewSeq += 1
      this.previewBoundSeq = 0
      this.preview = null
      this.confirmedRequest = null
      this.previewing = false
      this.overwrite = false
      this.errorMessage = ''
      return this.previewSeq
    },
    reset() {
      this.invalidatePreview()
      this.inputMode = 'file'
      this.dragging = false
      this.selectedLabel = ''
      this.zipFile = null
      this.payload = null
      this.pastedMarkdown = ''
      this.importing = false
    },
    close() {
      if (this.importing) return
      this.invalidatePreview()
      this.$emit('close')
    },
    switchMode(mode) {
      if (this.inputMode === mode) return
      this.inputMode = mode
      this.zipFile = null
      this.payload = null
      this.invalidatePreview()
    },
    onPastedInput() {
      this.zipFile = null
      this.payload = null
      this.invalidatePreview()
    },
    triggerFileInput() {
      const el = this.$refs.fileInput
      if (el && typeof el.click === 'function') {
        el.value = ''
        el.click()
      }
    },
    onDrop(e) {
      this.dragging = false
      const files = Array.from((e && e.dataTransfer && e.dataTransfer.files) || [])
      if (files.length) this.handleFiles(files)
    },
    onFilesChosen(e) {
      const files = Array.from((e && e.target && e.target.files) || [])
      if (files.length) this.handleFiles(files)
    },
    async handleFiles(files) {
      const seq = this.invalidatePreview()
      this.zipFile = null
      this.payload = null

      if (files.length === 1 && /\.zip$/i.test(files[0].name || '')) {
        const chosenZip = files[0]
        this.zipFile = chosenZip
        this.selectedLabel = chosenZip.name
        await this.runZipPreview(chosenZip, seq)
        return
      }

      const mainFile = files.find(f => /(^|\/)skill\.md$/i.test(f.webkitRelativePath || f.name))
        || files.find(f => /\.md$/i.test(f.name || ''))
      if (!mainFile) {
        this.errorMessage = this.$t('market.skillMdNoSkillFile')
        return
      }

      try {
        const markdown = await mainFile.text()
        if (seq !== this.previewSeq) return
        const companions = []
        for (const f of files) {
          if (f === mainFile) continue
          const rel = (f.webkitRelativePath || f.name || '').replace(/^[^/]+\//, '')
          const baseName = String(f.name || '').replace(/\\/g, '/').split('/').pop()
          const isReadableText = /\.(md|markdown|txt|yaml|yml)$/i.test(baseName)
            || /^(license|notice)$/i.test(baseName)
          const content = isReadableText ? await f.text() : ''
          if (seq !== this.previewSeq) return
          companions.push({ path: rel || f.name, content })
        }
        this.selectedLabel = files.length > 1
          ? `${mainFile.name} (+${files.length - 1})`
          : mainFile.name
        const nextPayload = { markdown, fileName: mainFile.name, files: companions }
        this.payload = nextPayload
        await this.runJsonPreview(nextPayload, seq)
      } catch (e) {
        if (seq !== this.previewSeq) return
        this.errorMessage = errorText(e, this.$t('market.skillMdParseFailed'))
      }
    },
    async previewPasted() {
      const text = (this.pastedMarkdown || '').trim()
      if (!text) return
      const seq = this.invalidatePreview()
      this.zipFile = null
      const nextPayload = { markdown: text, fileName: 'SKILL.md', files: [] }
      this.payload = nextPayload
      await this.runJsonPreview(nextPayload, seq)
    },
    async runJsonPreview(payload, seq) {
      const requestSeq = typeof seq === 'number' ? seq : this.invalidatePreview()
      const snapshot = {
        kind: 'json',
        payload: {
          markdown: payload.markdown,
          fileName: payload.fileName,
          files: Array.isArray(payload.files) ? payload.files.map(f => ({ ...f })) : [],
        },
      }
      this.previewing = true
      this.errorMessage = ''
      this.preview = null
      this.previewBoundSeq = 0
      this.confirmedRequest = null
      try {
        const res = await previewSkillMdImport(snapshot.payload)
        if (requestSeq !== this.previewSeq || !this.visible) return
        const nextPreview = (res && res.preview) || null
        this.preview = nextPreview
        if (nextPreview) {
          this.previewBoundSeq = requestSeq
          this.confirmedRequest = snapshot
        }
      } catch (e) {
        if (requestSeq !== this.previewSeq || !this.visible) return
        this.errorMessage = errorText(e, this.$t('market.skillMdParseFailed'))
      } finally {
        if (requestSeq === this.previewSeq) {
          this.previewing = false
        }
      }
    },
    async runZipPreview(file, seq) {
      const requestSeq = typeof seq === 'number' ? seq : this.invalidatePreview()
      const snapshot = { kind: 'zip', zipFile: file }
      this.previewing = true
      this.errorMessage = ''
      this.preview = null
      this.previewBoundSeq = 0
      this.confirmedRequest = null
      try {
        const res = await importSkillMdZip(file, { previewOnly: true })
        if (requestSeq !== this.previewSeq || !this.visible) return
        const nextPreview = (res && res.preview) || null
        this.preview = nextPreview
        if (nextPreview) {
          this.previewBoundSeq = requestSeq
          this.confirmedRequest = snapshot
        }
      } catch (e) {
        if (requestSeq !== this.previewSeq || !this.visible) return
        this.errorMessage = errorText(e, this.$t('market.skillMdParseFailed'))
      } finally {
        if (requestSeq === this.previewSeq) {
          this.previewing = false
        }
      }
    },
    async submitImport() {
      const req = this.confirmedRequest
      const boundSeq = this.previewBoundSeq
      if (!this.canSubmit || !req || boundSeq !== this.previewSeq) return
      this.importing = true
      this.errorMessage = ''
      try {
        const res = req.kind === 'zip'
          ? await importSkillMdZip(req.zipFile, { overwrite: this.overwrite, previewOnly: false })
          : await importSkillMd({ ...req.payload, overwrite: this.overwrite })
        const skill = res && res.skill
        uni.showToast({
          title: this.$t('market.skillMdImportedToast', { name: (skill && skill.name) || (this.preview && this.preview.name) || '' }),
          icon: 'none',
        })
        this.$emit('imported', res)
        this.$emit('close')
      } catch (e) {
        this.errorMessage = errorText(e, this.$t('market.skillMdImportFailed'))
      } finally {
        this.importing = false
      }
    },
  },
}
</script>

<style lang="scss" scoped>
.sm-backdrop {
  position: fixed;
  inset: 0;
  z-index: 950;
  background: var(--awd-overlay);
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 20px;
}

.sm-dialog {
  width: 100%;
  max-width: 540px;
  max-height: 86vh;
  background: var(--awd-surface);
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-lg);
  box-shadow: var(--awd-shadow-lg);
  display: flex;
  flex-direction: column;
  overflow: hidden;
  color: var(--awd-text);
}

.sm-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 16px 20px 12px;
  border-bottom: 1px solid var(--awd-border);
}

.sm-title {
  font-size: var(--awd-font-size-reading);
  font-weight: 600;
  color: var(--awd-text);
}

.sm-close {
  background: transparent;
  border: none;
  color: var(--awd-text-3);
  font-size: var(--awd-font-size-title);
  line-height: 1;
  cursor: pointer;
  padding: 2px 6px;
  border-radius: var(--awd-radius-sm);

  &:hover {
    color: var(--awd-text);
    background: var(--awd-surface-2);
  }
}

.sm-mode-bar {
  display: flex;
  gap: 8px;
  padding: 12px 20px 0;
}

.sm-mode-btn {
  background: transparent;
  border: 1px solid var(--awd-border);
  color: var(--awd-text-2);
  font-size: var(--awd-panel-fs-meta);
  padding: 5px 12px;
  border-radius: var(--awd-radius-sm);
  cursor: pointer;

  &.active {
    background: var(--awd-accent-soft);
    border-color: var(--awd-accent);
    color: var(--awd-accent-text);
    font-weight: 500;
  }
}

.sm-body {
  padding: 16px 20px;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.sm-drop {
  border: 1.5px dashed var(--awd-border);
  border-radius: var(--awd-radius-dialog);
  padding: 24px 16px;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 6px;
  cursor: pointer;
  background: var(--awd-surface-2);
  transition: border-color 150ms ease, background-color 150ms ease;

  &:hover,
  &.dragging {
    border-color: var(--awd-accent);
    background: var(--awd-accent-soft);
  }
}

.sm-hidden-input {
  display: none;
}

.sm-drop-icon {
  width: 24px;
  height: 24px;
  color: var(--awd-accent-text);
}

.sm-drop-primary {
  font-size: var(--awd-font-size-body);
  font-weight: 500;
  color: var(--awd-text);
  text-align: center;
}

.sm-drop-hint {
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-text-3);
  text-align: center;
}

.sm-paste-wrap {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.sm-textarea {
  width: 100%;
  min-height: 148px;
  padding: 10px 12px;
  box-sizing: border-box;
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-md);
  background: var(--awd-surface-2);
  color: var(--awd-text);
  font-family: var(--awd-font-mono);
  font-size: var(--awd-panel-fs-meta);
  line-height: 1.5;
  direction: ltr;
  unicode-bidi: isolate;
}

.sm-paste-actions {
  display: flex;
  justify-content: flex-end;
}

.sm-status {
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-text-2);
}

.sm-error {
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-danger);
  padding: 8px 10px;
  border-radius: var(--awd-radius-md);
  background: var(--awd-danger-soft);
}

.sm-warn {
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-gold-text);
  padding: 8px 10px;
  border-radius: var(--awd-radius-md);
  background: var(--awd-gold-soft);
}

.sm-preview {
  border-top: 1px solid var(--awd-border);
  padding-top: 12px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.sm-preview-head {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.sm-preview-name {
  font-size: var(--awd-font-size-body);
  font-weight: 600;
  color: var(--awd-text);
}

.sm-preview-ver {
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-text-3);
}

.sm-preview-badge {
  font-size: var(--awd-panel-fs-meta);
  padding: 1px 7px;
  border-radius: var(--awd-radius-sm);
  background: var(--awd-accent-soft);
  color: var(--awd-accent-text);
}

.sm-preview-desc {
  font-size: var(--awd-panel-fs-meta);
  line-height: 1.5;
  color: var(--awd-text-2);
}

.sm-meta-grid {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.sm-meta-row {
  display: flex;
  gap: 10px;
  font-size: var(--awd-panel-fs-meta);
}

.sm-meta-k {
  color: var(--awd-text-3);
  min-width: 108px;
  flex-shrink: 0;
}

.sm-meta-v {
  color: var(--awd-text);
  word-break: break-word;

  &.mono {
    font-family: var(--awd-font-mono);
    direction: ltr;
    unicode-bidi: isolate;
  }
}

.sm-overwrite {
  display: flex;
  align-items: center;
  gap: 8px;
  cursor: pointer;
  padding-top: 4px;
}

.sm-check {
  width: 16px;
  height: 16px;
  border-radius: var(--awd-radius-sm);
  border: 1.5px solid var(--awd-border);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-text-on-accent);

  &.on {
    background: var(--awd-accent);
    border-color: var(--awd-accent);
  }
}

.sm-overwrite-text {
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-text);
}

.sm-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 12px 20px;
  border-top: 1px solid var(--awd-border);
  background: var(--awd-surface-2);
}

.sm-foot-meta {
  flex: 1;
  min-width: 0;
}

.sm-safety-note {
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-text-3);
}

.sm-foot-btns {
  display: flex;
  gap: 8px;
  flex-shrink: 0;
}

.sm-btn {
  padding: 6px 14px;
  border-radius: var(--awd-radius-md);
  font-size: var(--awd-panel-fs-meta);
  font-weight: 500;
  border: 1px solid var(--awd-border);
  background: var(--awd-surface);
  color: var(--awd-text);
  cursor: pointer;

  &.primary {
    background: var(--awd-accent);
    border-color: var(--awd-accent);
    color: var(--awd-text-on-accent);
  }

  &:disabled {
    opacity: 0.45;
    cursor: not-allowed;
  }
}
</style>
