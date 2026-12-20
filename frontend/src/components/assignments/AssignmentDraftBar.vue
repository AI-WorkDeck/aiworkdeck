<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 交办待处理草稿的文档内决定条（Round-5 P1 #4c）：仅当打开的 .docx 匹配本案待处理（PENDING）交办产出时显示，普通文档零占位。 -->
<template>
  <view v-if="entry" class="adb" role="region" :aria-label="$t('assignments.draftBar.label')" @tap.stop>
    <view class="adb-left">
      <view class="adb-dot" aria-hidden="true"></view>
      <text class="adb-label">{{ $t('assignments.draftBar.label') }}</text>
      <text v-if="actionError" class="adb-error" role="alert">{{ actionError }}</text>
    </view>
    <view class="adb-actions">
      <component :is="'button'" type="button" class="adb-btn primary" :disabled="busy" @click="decide('ACCEPTED')">{{ $t('assignments.entry.accept') }}</component>
      <component :is="'button'" type="button" class="adb-btn" :disabled="busy" @click="decide('IGNORED')">{{ $t('assignments.entry.ignore') }}</component>
    </view>
  </view>
</template>

<script>
import { getPendingAssignmentEntryForFile, decideAssignmentEntry } from '@/services/assignments.js'
import { isDesktopHost } from '@/services/host.js'
import { errorText } from '@/utils/errorToast.js'

export default {
  name: 'AssignmentDraftBar',
  props: {
    projectId: { type: [Number, String], default: null },
    fileId: { type: [Number, String], default: null },
  },
  data: () => ({ entry: null, busy: false, actionError: '' }),
  watch: {
    projectId() { this.refresh() },
    fileId() { this.refresh() },
  },
  mounted() {
    this._alive = true
    this._serial = 0
    this._suppressSelfRefresh = false
    this._onChanged = () => { if (!this._suppressSelfRefresh) this.refresh() }
    uni.$on('awd:message-center-changed', this._onChanged)
    uni.$on('awd:assignments-changed', this._onChanged)
    this.refresh()
  },
  beforeUnmount() {
    this._alive = false
    this._serial = (this._serial || 0) + 1
    uni.$off('awd:message-center-changed', this._onChanged)
    uni.$off('awd:assignments-changed', this._onChanged)
  },
  methods: {
    async refresh() {
      const pid = this.projectId, fid = this.fileId
      const serial = this._serial = (this._serial || 0) + 1
      if (!pid || !fid || !isDesktopHost()) {
        this.entry = null
        this.actionError = ''
        return
      }
      try {
        const res = await getPendingAssignmentEntryForFile(pid, fid)
        if (!this._alive || serial !== this._serial) return
        this.entry = res && res.id != null && res.decision === 'PENDING' ? res : null
        this.actionError = ''
      } catch (e) {
        if (!this._alive || serial !== this._serial) return
        this.entry = null
      }
    },
    async decide(decision) {
      const current = this.entry
      if (!current || this.busy) return
      this.busy = true
      this.actionError = ''
      try {
        await decideAssignmentEntry(current.id, decision)
        if (!this._alive) return
        this.entry = null
        if (decision === 'ACCEPTED' && typeof uni !== 'undefined' && typeof uni.showToast === 'function') {
          uni.showToast({ title: this.$t('assignments.entry.acceptedToast'), icon: 'none' })
        }
        this._suppressSelfRefresh = true
        try {
          uni.$emit('awd:message-center-changed')
          uni.$emit('awd:assignments-changed', { projectId: this.projectId, source: 'draft-bar' })
        } finally {
          this._suppressSelfRefresh = false
        }
      } catch (error) {
        if (!this._alive) return
        this.actionError = errorText(error, this.$t('assignments.actionFailed'))
      } finally {
        if (this._alive) this.busy = false
      }
    },
  },
}
</script>

<style scoped>
.adb {
  flex: none;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding-block: 5px;
  padding-inline: 12px;
  background: var(--awd-accent-wash);
  border-bottom: 1px solid var(--awd-border-subtle);
  font-size: 12px;
  line-height: 1.4;
  color: var(--awd-text);
}
.adb-left {
  display: flex;
  align-items: center;
  gap: 7px;
  min-width: 0;
  flex: 1;
}
.adb-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--awd-accent);
  flex-shrink: 0;
}
.adb-label {
  color: var(--awd-text-2);
  font-weight: 500;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.adb-error {
  color: var(--awd-danger-text);
  font-size: 11px;
  margin-inline-start: 4px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.adb-actions {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
}
.adb-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  margin: 0;
  padding-block: 2px;
  padding-inline: 10px;
  min-height: 24px;
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-sm, 4px);
  background: var(--awd-surface);
  color: var(--awd-text);
  font: inherit;
  font-size: 12px;
  line-height: 1.4;
  cursor: pointer;
  white-space: nowrap;
  transition: background-color 0.15s ease, border-color 0.15s ease;
}
.adb-btn::after { border: 0; }
.adb-btn:hover { background: var(--awd-surface-2); border-color: var(--awd-border-strong); }
.adb-btn.primary {
  background: var(--awd-accent);
  border-color: var(--awd-accent);
  color: var(--awd-text-on-accent);
}
.adb-btn.primary:hover { background: var(--awd-accent-hover, var(--awd-accent)); }
.adb-btn:disabled { cursor: default; opacity: 0.5; }
.adb-btn:focus-visible { outline: var(--awd-focus-width, 2px) solid var(--awd-accent); outline-offset: 1px; }
</style>
