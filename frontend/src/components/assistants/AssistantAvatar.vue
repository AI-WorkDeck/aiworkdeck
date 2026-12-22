<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 助理头像（dev-board#2588）：一个色调加一个字，avatar 形如 'pine:我'。 -->
<template>
  <span class="ast-avatar" :class="['is-' + look.tone, { 'is-large': large, 'is-small': small }]" aria-hidden="true">{{ look.glyph }}</span>
</template>

<script>
import { parseAvatar } from '@/utils/assistantAvatar.js'

export default {
  name: 'AssistantAvatar',
  props: {
    avatar: { type: String, default: '' },
    name: { type: String, default: '' },
    large: { type: Boolean, default: false },
    small: { type: Boolean, default: false },
  },
  computed: {
    look() { return parseAvatar(this.avatar, this.name) },
  },
}
</script>

<style scoped>
.ast-avatar { display: inline-grid; place-items: center; flex: none; width: 24px; height: 24px; border-radius: 50%; font-size: 12px; font-weight: 600; line-height: 1; }
.ast-avatar.is-large { width: 32px; height: 32px; font-size: 15px; }
.ast-avatar.is-small { width: 16px; height: 16px; font-size: 9px; }
/* 五个色调同一个配方：一种现有的语义色兑进底色。梅色没有现成令牌，用暗红兑石蓝；底色不透明，选中行上也看得清 */
.ast-avatar { --tone: var(--awd-accent); --ink: var(--awd-accent-text); background: color-mix(in srgb, var(--tone) var(--mix, 20%), var(--awd-surface)); color: var(--ink); }
.is-slate { --tone: var(--awd-info); --ink: var(--awd-info-text); }
.is-sand { --mix: 36%; --tone: var(--awd-gold-line); --ink: var(--awd-gold-text); }
.is-plum { --tone: color-mix(in srgb, var(--awd-danger) 45%, var(--awd-info)); --ink: color-mix(in srgb, var(--awd-danger-text) 45%, var(--awd-info-text)); }
.is-ink { --tone: var(--awd-text-2); --ink: var(--awd-text); }
</style>
