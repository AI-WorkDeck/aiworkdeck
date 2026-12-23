<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 单行文件名：放不下时省略中间，扩展名和末尾几个字始终看得见。title / 可访问名由外层给。 -->
<template>
  <span class="file-name-text" dir="ltr"><span class="file-name-head">{{ parts.head }}</span><span v-if="parts.tail" class="file-name-tail">{{ parts.tail }}</span></span>
</template>

<script>
import { splitFileName } from '@/components/project-home/overviewNext.js'

export default {
  name: 'FileNameText',
  props: {
    name: { type: String, default: '' },
  },
  computed: {
    parts() {
      return splitFileName(this.name)
    },
  },
}
</script>

<style scoped>
.file-name-text {
  display: inline-flex;
  min-width: 0;
  max-width: 100%;
  direction: ltr;
  unicode-bidi: isolate;
  white-space: pre;
}

.file-name-head {
  flex: 0 1 auto;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
}

.file-name-tail {
  flex: none;
}
</style>
