<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 交办待处理草稿的文档内决定条（Round-5 P1 #4c / Round-6 P1 #1）：仅当打开的 .docx 匹配本案待处理（PENDING）交办产出时显示，普通文档零占位；点击接受/忽略时原地等高切换至已处理态，不卸载条体以免画布重排黑屏闪烁，也不再叠弹工具栏 Toast。 -->
<template>
  <view
    v-if="entry || settled"
    class="adb"
    :class="{
      'is-settled': !!settled,
      'is-accepted': settled && settled.decision === 'ACCEPTED',
      'is-ignored': settled && settled.decision === 'IGNORED',
    }"
    role="region"
    :aria-label="$t('assignments.draftBar.label')"
    @tap.stop
  >
    <view class="adb-left">
      <text v-if="settled && settled.decision === 'ACCEPTED'" class="adb-check" aria-hidden="true">✓</text>
      <view v-else-if="!settled" class="adb-dot" aria-hidden="true"></view>
      <text class="adb-label" :title="statusLabel" :role="settled ? 'status' : undefined">{{ statusLabel }}</text>
      <text v-if="actionError" class="adb-error" role="alert">{{ actionError }}</text>
    </view>
    <view v-if="entry" class="adb-actions">
      <component :is="'button'" type="button" class="adb-btn primary" :disabled="busy" @click="decide('ACCEPTED')">{{ $t('assignments.entry.accept') }}</component>
      <component :is="'button'" type="button" class="adb-btn" :disabled="busy" @click="decide('IGNORED')">{{ $t('assignments.entry.ignore') }}</component>
    </view>
    <view v-else-if="settled" class="adb-actions">
      <component
        :is="'button'"
        v-if="canUndoIgnore"
        type="button"
        class="adb-btn"
        :disabled="busy"
        @click="undoIgnore"
      >{{ $t('assignments.entry.undoIgnore') }}</component>
      <component
        :is="'button'"
        type="button"
        class="adb-dismiss"
        :aria-label="$t('common.close')"
        :title="$t('common.close')"
        @click="dismiss"
      >×</component>
    </view>
  </view>
</template>

<script>
import { getPendingAssignmentEntryForFile, decideAssignmentEntry } from '@/services/assignments.js'
import { isDesktopHost } from '@/services/host.js'
import { errorText } from '@/utils/errorToast.js'

export default {
  name: 'AssignmentDraftBar',
  emits: ['draft-state'],
  props: {
    projectId: { type: [Number, String], default: null },
    fileId: { type: [Number, String], default: null },
  },
  data: () => ({ entry: null, settled: null, busy: false, actionError: '' }),
  computed: {
    draftActive() {
      return !!(this.entry || this.settled)
    },
    statusLabel() {
      if (this.settled) {
        return this.$t(this.settled.decision === 'ACCEPTED'
          ? 'assignments.draftBar.accepted'
          : 'assignments.draftBar.ignored')
      }
      return this.$t('assignments.draftBar.label')
    },
    canUndoIgnore() {
      return !!(this.settled && this.settled.decision === 'IGNORED'
        && !(this.settled.entry && this.settled.entry.revisionProposal && this.settled.entry.revisionProposal.id))
    },
  },
  watch: {
    projectId() { this.settled = null; this.refresh() },
    fileId() { this.settled = null; this.refresh() },
    draftActive: {
      immediate: true,
      handler(active) {
        this.$emit('draft-state', { active: !!active, pending: !!this.entry, settled: !!this.settled })
      },
    },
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
    emitChanged() {
      this._suppressSelfRefresh = true
      try {
        uni.$emit('awd:message-center-changed')
        uni.$emit('awd:assignments-changed', { projectId: this.projectId, source: 'draft-bar' })
      } finally {
        this._suppressSelfRefresh = false
      }
    },
    refresh() {
      const pid = this.projectId, fid = this.fileId
      const serial = this._serial = (this._serial || 0) + 1
      const run = (async () => {
        if (!pid || !fid || !isDesktopHost()) {
          this.entry = null
          this.settled = null
          this.actionError = ''
          return
        }
        try {
          const res = await getPendingAssignmentEntryForFile(pid, fid)
          if (!this._alive || serial !== this._serial) return
          if (res && res.id != null && res.decision === 'PENDING') {
            this.entry = res
            this.settled = null
          } else {
            this.entry = null
          }
          this.actionError = ''
        } catch (e) {
          if (!this._alive || serial !== this._serial) return
          this.entry = null
        }
      })()
      this._refreshPromise = run
      return run
    },
    whenSettled() {
      return this._refreshPromise || Promise.resolve()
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
        this.settled = { id: current.id, decision, entry: current }
        this.emitChanged()
      } catch (error) {
        if (!this._alive) return
        this.actionError = errorText(error, this.$t('assignments.actionFailed'))
      } finally {
        if (this._alive) this.busy = false
      }
    },
    async undoIgnore() {
      const current = this.settled
      if (!current || current.decision !== 'IGNORED' || this.busy) return
      this.busy = true
      this.actionError = ''
      try {
        await decideAssignmentEntry(current.id, 'PENDING')
        if (!this._alive) return
        this.entry = { ...current.entry, decision: 'PENDING' }
        this.settled = null
        this.emitChanged()
      } catch (error) {
        if (!this._alive) return
        this.actionError = errorText(error, this.$t('assignments.actionFailed'))
      } finally {
        if (this._alive) this.busy = false
      }
    },
    dismiss() {
      this.settled = null
      this.actionError = ''
    },
  },
}
</script>

<style scoped>
.adb {
  flex: none;
  box-sizing: border-box;
  height: 35px;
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
  transition: background-color 0.15s ease, border-color 0.15s ease;
}
.adb.is-settled {
  background: var(--awd-bg);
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
.adb-check {
  color: var(--awd-accent-text);
  font-weight: 700;
  flex-shrink: 0;
}
.adb-label {
  color: var(--awd-text-2);
  font-weight: 500;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.adb.is-accepted .adb-label {
  color: var(--awd-accent-text);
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
.adb-btn:focus-visible,
.adb-dismiss:focus-visible { outline: var(--awd-focus-width, 2px) solid var(--awd-accent); outline-offset: 1px; }
.adb-dismiss {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  margin: 0;
  padding: 0;
  min-width: 24px;
  min-height: 24px;
  border: 0;
  border-radius: var(--awd-radius-sm, 4px);
  background: transparent;
  color: var(--awd-text-3);
  font: inherit;
  font-size: 15px;
  line-height: 1;
  cursor: pointer;
  transition: background-color 0.15s ease, color 0.15s ease;
}
.adb-dismiss::after { border: 0; }
.adb-dismiss:hover { background: var(--awd-surface-2); color: var(--awd-text); }
</style>
