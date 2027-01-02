<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<template>
  <view v-if="items.length" class="prb" @tap.stop>
    <view class="prb-main">
      <view class="prb-dot"></view>
      <text class="prb-text">{{ $t('revision.bannerCount', { count: items.length }) }}</text>
      <text class="prb-link" @tap="listShown ? expanded = false : showList()">{{ listShown ? $t('revision.collapse') : $t('revision.review') }}</text>
    </view>
    <view v-if="listShown" class="prb-list">
      <view v-for="r in items" :key="r.id" class="prb-item">
        <view class="prb-head">
          <text class="prb-source">{{ $t('revision.source', { source: sourceLabel(r.source) }) }}</text>
          <text v-if="isStale(r)" class="prb-stale">{{ $t('revision.stale') }}</text>
        </view>
        <text v-if="isStale(r)" class="prb-hint">{{ $t('revision.staleHint') }}</text>
        <text v-if="r.appliedCount > 0" class="prb-hint">{{ $t('revision.progress', { done: r.appliedCount, total: r.edits.length }) }}</text>
        <view v-for="(e, i) in r.edits" :key="i" class="prb-edit" :class="{ done: i < (r.appliedCount || 0), mismatch: r.mismatchIndex === i }">
          <text class="prb-find">{{ preview(e.find) }}</text>
          <text class="prb-arrow">→</text>
          <text class="prb-replace">{{ preview(e.replace) }}</text>
          <text v-if="e.reason" class="prb-reason">{{ $t('revision.reason', { reason: preview(e.reason, 100) }) }}</text>
        </view>
        <view class="prb-acts">
          <text v-if="!isStale(r)" class="prb-btn ok" @tap="onAccept(r)">{{ $t('revision.accept') }}</text>
          <text class="prb-btn" @tap="onReject(r)">{{ $t('revision.reject') }}</text>
        </view>
      </view>
    </view>
  </view>
</template>

<script>
// PendingRevisionBar.vue — 编辑器顶栏的「N 条外部修订待审」提示条与审阅列表。
// 只展示 + 触发接受/拒绝；接受后修订痕迹由编辑器侧逐条落入文档，用户在文档里照常接受/拒绝。
import { pendingRevisionStore, pendingRevisionsOf, startRevisionRefresh, acceptRevision, rejectRevision, clearRevisionFocus } from '@/utils/pendingRevisionStore.js'
import { forFile, previewText, isStale } from '@/utils/pendingRevision.js'

export default {
  name: 'PendingRevisionBar',
  props: {
    projectId: { type: [Number, String], default: null },
    fileId: { type: [Number, String], default: null },
    // 编辑器的 executeCommand(action, params)；文档未就绪或只读时为 null，接受按钮不可用
    executor: { type: Function, default: null },
  },
  // the row above the document this bar sits in; the list needs it opened
  inject: { editorNotices: { default: null } },
  data() {
    return { expanded: false, busy: false, stopRefresh: null }
  },
  computed: {
    items() {
      return forFile(pendingRevisionsOf(this.projectId), this.fileId)
    },
    listShown() { return this.expanded && (!this.editorNotices || this.editorNotices.open) },
    focusRequest() {
      return pendingRevisionStore.focusRequest
    },
  },
  watch: {
    focusRequest: { immediate: true, handler() { this.consumeFocusRequest() } },
    items() { this.consumeFocusRequest() },
    executor() { this.consumeFocusRequest() },
  },
  mounted() {
    this.stopRefresh = startRevisionRefresh(this.projectId)
    this.consumeFocusRequest()
  },
  beforeUnmount() {
    if (this.stopRefresh) this.stopRefresh()
  },
  methods: {
    isStale,
    preview: previewText,
    sourceLabel(source) {
      if (typeof source === 'string' && source.startsWith('assignment:')) {
        return this.$t('assignments.title')
      }
      return source
    },
    showList() { this.expanded = true; this.editorNotices?.show() },
    consumeFocusRequest() {
      const req = this.focusRequest
      if (!req || this.fileId == null || String(req.fileId) !== String(this.fileId)) return
      if (Date.now() - Number(req.at || 0) > 60000) { clearRevisionFocus(); return }
      this.showList()
      if (!req.autoApply) { clearRevisionFocus(); return }
      const target = req.revisionId
        ? this.items.find(r => String(r.id) === String(req.revisionId))
        : this.items[0]
      if (!target || !this.executor || this.busy) return
      clearRevisionFocus()
      if (!isStale(target)) this.onAccept(target)
    },
    toast(title) { uni.showToast({ title, icon: 'none', duration: 3500 }) },
    async onAccept(r) {
      if (this.busy) return
      if (!this.executor) { this.toast(this.$t('revision.editorNotReady')); return }
      this.busy = true
      try {
        const res = await acceptRevision(r, this.executor)
        if (res.ok) this.toast(this.$t('revision.applied'))
        else if (res.stale) this.toast(this.$t('revision.staleHint'))
        else if (res.mismatch) { this.showList(); this.toast(this.$t('revision.noMatch', { index: res.mismatchIndex + 1 })) }
        else if (res.applied > 0) this.toast(this.$t('revision.partial', { done: res.applied, total: res.total, message: res.message || '' }))
        else this.toast(this.$t('revision.failed', { message: res.message || '' }))
      } catch (e) {
        this.toast(this.$t('revision.failed', { message: (e && e.message) || '' }))
      } finally { this.busy = false }
    },
    async onReject(r) {
      if (this.busy) return
      this.busy = true
      try {
        const res = await rejectRevision(r)
        if (!res.ok) this.toast(this.$t('revision.failed', { message: res.message || '' }))
      } catch (e) {
        this.toast(this.$t('revision.failed', { message: (e && e.message) || '' }))
      } finally { this.busy = false }
    },
  },
}
</script>

<style scoped>
.prb { flex: none; padding: 6px 12px; background: var(--awd-warning-soft); color: var(--awd-warning-text);
  border-bottom: 1px solid var(--awd-border); font-size: 12px; }
.prb-main { display: flex; align-items: center; gap: 8px; }
.prb-dot { width: 6px; height: 6px; border-radius: 50%; background: var(--awd-warning-text); }
.prb-link, .prb-btn { cursor: pointer; text-decoration: underline; }
.prb-list { margin-top: 6px; max-height: 240px; overflow-y: auto; display: flex; flex-direction: column; gap: 8px; }
.prb-item { padding: 6px 8px; border-radius: var(--awd-radius-sm); background: var(--awd-surface); color: var(--awd-text); }
.prb-head { display: flex; gap: 8px; align-items: center; }
.prb-source { color: var(--awd-text-2); }
.prb-stale { padding: 0 5px; border-radius: var(--awd-radius-sm); background: var(--awd-danger-soft); color: var(--awd-danger-text); }
.prb-hint { display: block; color: var(--awd-text-2); margin: 2px 0; }
.prb-edit { display: flex; flex-wrap: wrap; gap: 6px; margin-top: 4px; }
.prb-edit.done { opacity: 0.55; }
.prb-edit.mismatch { outline: 1px solid var(--awd-danger-text); border-radius: var(--awd-radius-sm); }
.prb-find { text-decoration: line-through; color: var(--awd-danger-text); }
.prb-replace { color: var(--awd-accent-text); }
.prb-reason { flex-basis: 100%; color: var(--awd-text-2); }
.prb-acts { display: flex; gap: 12px; margin-top: 6px; }
.prb-btn.ok { color: var(--awd-accent-text); font-weight: 600; }
</style>
