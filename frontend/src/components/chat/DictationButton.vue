<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 输入框里的麦克风。录着时两侧多两道声波，照 Orca 的做法（MIT，见 UPSTREAM.md）。按下时不抢走输入框的光标。 -->
<template>
  <component :is="'button'" type="button" class="dictation-btn" :class="`is-${state}`" :title="`${label} ${keys}`" :aria-label="label"
    :aria-pressed="state === 'recording' ? 'true' : 'false'" :aria-disabled="busy ? 'true' : null" :aria-busy="busy ? 'true' : null"
    @mousedown.prevent @click="$emit('toggle')">
    <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
      <template v-if="busy"><path class="dictation-spin" d="M12 4a8 8 0 1 1-8 8" /></template>
      <template v-else>
        <rect x="9" y="2.5" width="6" height="11.5" rx="3" />
        <path d="M5.5 11.5a6.5 6.5 0 0 0 13 0M12 18v3.5" />
        <path v-if="state === 'recording'" class="dictation-arcs" d="M4.5 1.8a3 3 0 0 0 0 4.4M19.5 1.8a3 3 0 0 1 0 4.4" />
      </template>
    </svg>
  </component>
</template>

<script>
import { DICTATION_KEYS } from '@/composables/useDictation.js'

export default {
  name: 'DictationButton',
  props: { state: { type: String, default: 'idle' } },
  emits: ['toggle'],
  computed: {
    busy() { return this.state === 'starting' || this.state === 'transcribing' },
    label() {
      return this.$t({ recording: 'chat.dictationStop', transcribing: 'chat.dictationWorking' }[this.state] || 'chat.dictationStart')
    },
    keys: () => DICTATION_KEYS,
  },
}
</script>

<style scoped>
.dictation-btn { display: flex; align-items: center; justify-content: center; flex: none; width: 28px; height: 28px; margin: 0; padding: 0; border: 0; border-radius: var(--awd-radius-md); background: transparent; color: var(--awd-text-2); cursor: pointer; transition: background var(--awd-motion-fast), color var(--awd-motion-fast); }
.dictation-btn::after { border: 0; }
.dictation-btn:hover { background: var(--awd-surface-2); color: var(--awd-text); }
.dictation-btn:focus-visible { outline: var(--awd-focus-width) solid var(--awd-accent-text); outline-offset: 1px; }
.dictation-btn.is-recording { background: var(--awd-accent-soft); color: var(--awd-accent-text); }
.dictation-arcs { opacity: 0.9; }
.dictation-btn[aria-disabled='true'] { background: transparent; color: var(--awd-text-2); cursor: default; }
.dictation-btn svg { width: 16px; height: 16px; overflow: visible; }
.dictation-spin { transform-origin: 12px 12px; animation: dictation-spin 0.9s linear infinite; }
@keyframes dictation-spin { to { transform: rotate(360deg); } }
@media (prefers-reduced-motion: reduce) { .dictation-spin { animation-duration: 3s; } }
</style>
