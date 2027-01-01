<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- dev-board#3198: one quiet line in the status bar while a server is under maintenance; no dialog, nothing is interrupted. -->
<template>
  <view class="maintenance-status-host" role="status" aria-live="polite">
    <view v-if="state.active" class="maintenance-status">
      <view class="maintenance-dot" aria-hidden="true"></view>
      <text class="maintenance-label" :title="text">{{ text }}</text>
      <view class="maintenance-retry" role="button" :tabindex="checking ? -1 : 0" :aria-disabled="checking"
        @tap="retry" @keydown.enter.prevent="retry" @keydown.space.prevent="retry">
        <text>{{ $t('errors.actions.retry') }}</text>
      </view>
    </view>
  </view>
</template>

<script>
import { checkRemoteMaintenance, maintenanceText, retryMaintenance, serverMaintenance } from '@/services/maintenance.js'

const RECHECK_MS = 30000
export default {
  name: 'MaintenanceStatus',
  data: () => ({ state: serverMaintenance, checking: false }),
  computed: {
    text() { return maintenanceText() },
  },
  mounted() {
    checkRemoteMaintenance()
    this._timer = setInterval(() => { if (!document.hidden) checkRemoteMaintenance() }, RECHECK_MS)
  },
  beforeUnmount() { clearInterval(this._timer) },
  methods: {
    async retry() {
      if (this.checking) return
      this.checking = true
      try { await retryMaintenance() } finally { this.checking = false }
    },
  },
}
</script>

<style scoped>
.maintenance-status-host { min-width: 0; }
.maintenance-status { display: flex; align-items: center; gap: var(--awd-space-1); min-width: 0; color: var(--awd-warning-text); font-size: var(--awd-panel-fs-meta); }
.maintenance-dot { flex: none; width: 6px; height: 6px; border-radius: 50%; background: var(--awd-warning-text); }
.maintenance-label { min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.maintenance-retry { flex: none; display: flex; align-items: center; min-height: var(--awd-panel-sec-h); padding: 0 var(--awd-space-1); border-radius: var(--awd-radius-sm); color: var(--awd-accent-text); cursor: pointer; }
.maintenance-retry:hover { background: var(--awd-surface-2); }
.maintenance-retry:focus-visible { outline: var(--awd-focus-width) solid var(--awd-accent-text); outline-offset: var(--awd-focus-offset); }
.maintenance-retry[aria-disabled="true"] { opacity: .5; cursor: wait; }
</style>
