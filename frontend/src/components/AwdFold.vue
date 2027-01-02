<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 展开 / 收起一段内容：高度从点的那一行往下长出来，收起时原路回去。收起后内容不留在页面里。 -->
<template>
  <Transition name="awd-fold">
    <div v-if="open" class="awd-fold"><div class="awd-fold-body"><slot /></div></div>
  </Transition>
</template>

<script>
export default {
  name: 'AwdFold',
  props: { open: { type: Boolean, default: false } },
}
</script>

<style scoped>
.awd-fold { display: grid; grid-template-rows: 1fr; grid-template-columns: minmax(0, 1fr); }
.awd-fold-body { min-width: 0; min-height: 0; }
.awd-fold-enter-active { transition: grid-template-rows 200ms ease-out, opacity 200ms ease-out; }
.awd-fold-leave-active { transition: grid-template-rows 180ms ease-out, opacity 120ms ease-out; }
/* 只在动的时候裁切，停下来不挡焦点框与吸顶标题 */
.awd-fold-enter-active > .awd-fold-body, .awd-fold-leave-active > .awd-fold-body { overflow: hidden; }
.awd-fold-enter-from, .awd-fold-leave-to { grid-template-rows: 0fr; opacity: 0; }
@media (prefers-reduced-motion: reduce) { .awd-fold-enter-active, .awd-fold-leave-active { transition: none; } }
</style>
