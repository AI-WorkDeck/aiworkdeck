<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 文字按钮起始侧的 12px 线性图标（概览的添加 / 补充 / 编辑类入口），颜色跟着文字。 -->
<template>
  <svg class="link-glyph" viewBox="0 0 24 24" fill="none" aria-hidden="true"><path v-for="d in ICONS[name]" :key="d" :d="d" stroke="currentColor" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round" /></svg>
</template>

<script>
import { ICONS } from '@/config/icons.js'

export default {
  name: 'LinkGlyph',
  props: {
    /** config/icons.js 里的名字：plus / pencil */
    name: { type: String, default: 'plus' },
  },
  computed: {
    ICONS() {
      return ICONS
    },
  },
}
</script>

<style scoped>
.link-glyph {
  flex: none;
  width: 12px;
  height: 12px;
}
</style>
