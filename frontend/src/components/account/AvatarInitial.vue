<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 头像占位的内容：真名的首字，没有真名（空、邮箱、手机号、免登占位名）就画中性人像。
     外框、底色、字号由调用方的容器决定；这里只负责「写什么」（item 6）。 -->
<template>
  <text v-if="initial" :class="textClass">{{ initial }}</text>
  <svg v-else class="avatar-initial-glyph" viewBox="0 0 24 24" fill="none" aria-hidden="true">
    <path v-for="(d, i) in glyph" :key="i" :d="d" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" />
  </svg>
</template>

<script>
import { avatarInitial } from '@/utils/textInitial.js'
import { ICONS } from '@/config/icons.js'

export default {
  name: 'AvatarInitial',
  props: {
    name: { type: String, default: '' },
    textClass: { type: String, default: '' },
  },
  computed: {
    initial() { return avatarInitial(this.name) },
    glyph() { return ICONS.user },
  },
}
</script>

<style scoped>
.avatar-initial-glyph {
  display: block;
  width: 60%;
  height: 60%;
  margin: 20% auto;
  color: inherit;
}
</style>
