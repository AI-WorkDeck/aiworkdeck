<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- A small link to the one video that answers the question of the place it stands in (utils/videoGuides.js). -->
<template>
  <text class="video-guide-link" role="link" tabindex="0" @tap.stop="open" @keydown.enter.prevent="open">{{ $t('welcome.watchVideoGuide') }}</text>
</template>

<script>
import { VIDEO_GUIDES, openVideoGuide } from '@/utils/videoGuides.js'

export default {
  name: 'VideoGuideLink',
  props: { guide: { type: String, required: true, validator: (key) => key in VIDEO_GUIDES } },
  methods: {
    open() { openVideoGuide(VIDEO_GUIDES[this.guide]) },
  },
}
</script>

<style scoped>
.video-guide-link { font-size: var(--awd-panel-fs); line-height: 1.5; color: var(--awd-accent-text); cursor: pointer; }
.video-guide-link:hover { text-decoration: underline; }
</style>
