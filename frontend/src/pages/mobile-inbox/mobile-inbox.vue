<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 手机端「待你决定」直达页（dev-board#2509 Slice 3）：薄壳路由，复用 MobileAssignmentInbox。 -->
<template>
  <view class="mobile-inbox-page">
    <MobileAssignmentInbox
      :initial-project-id="projectId"
      :initial-entry-id="entryId"
      :initial-status="status"
      :device-id="deviceId"
    />
  </view>
</template>

<script>
import MobileAssignmentInbox from '@/components/mobile/MobileAssignmentInbox.vue'

export default {
  name: 'MobileInboxPage',
  components: { MobileAssignmentInbox },
  data() {
    return {
      projectId: '',
      entryId: '',
      status: 'pending',
      deviceId: '',
    }
  },
  onLoad(options) {
    if (!options) return
    if (options.projectId != null) this.projectId = String(options.projectId)
    if (options.entryId != null) this.entryId = String(options.entryId)
    if (options.status != null && ['pending', 'handled', 'all'].includes(String(options.status))) {
      this.status = String(options.status)
    }
    if (options.deviceId != null) this.deviceId = String(options.deviceId)
  },
}
</script>

<style scoped>
.mobile-inbox-page {
  min-height: 100vh;
  min-height: 100dvh;
  background: var(--awd-surface);
}
</style>
