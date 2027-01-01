<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<template>
  <view class="pdf-preview-slot" :class="{ 'is-standby': !active, 'has-file-bar': belowBar }">
    <FilePreview
      ref="preview"
      :file="file"
      :project-id="projectId"
      :locator="locator"
      :show-edit-btn="false"
      @extracted="$emit('extracted', $event)"
      @locator-consumed="$emit('locator-consumed', $event)"
    />
  </view>
</template>

<script>
import FilePreview from '@/components/FilePreview.vue'

export default {
  name: 'PdfPreviewPane',
  components: { FilePreview },
  props: {
    file: { type: Object, required: true },
    projectId: { type: [String, Number], default: null },
    locator: { type: Object, default: null },
    active: { type: Boolean, default: false },
    // 上方有 AssistantFileBar 时让出它的高度
    belowBar: { type: Boolean, default: false },
  },
  emits: ['extracted', 'locator-consumed'],
  methods: {
    reloadFromBackend(force = true) {
      return this.$refs.preview.reloadFromBackend(force)
    },
  },
}
</script>

<style scoped>
.pdf-preview-slot {
  position: absolute;
  inset: 0;
  visibility: visible;
  pointer-events: auto;
  text-autospace: no-autospace;
}

/* 助理写的文件：上方那一条（AssistantFileBar，高 36px）不能盖住 */
.pdf-preview-slot.has-file-bar { inset-block-start: 36px; }

.pdf-preview-slot.is-standby {
  visibility: hidden;
  pointer-events: none;
}
</style>
