<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 输入框右下角的模型名和思考深度，点开换。清单与价格由 ChatInterface 传入。 -->
<template>
  <div ref="root" class="composer-model" @keydown.esc.stop="open = false">
    <component :is="'button'" type="button" class="composer-model-btn" :title="$t('chat.moreModel')" aria-haspopup="listbox" :aria-expanded="open ? 'true' : 'false'" @click="toggle">
      <span class="composer-model-name">{{ name || $t('chat.modelsLoading') }}</span>
      <span v-if="effort" class="composer-model-effort">{{ effortName(effort) }}</span>
      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M6 9l6 6 6-6" /></svg>
    </component>
    <ModelSelectorDropdown v-if="open" class="composer-model-menu" v-bind="$attrs" @select="pick" @retry="$emit('retry')">
      <template v-if="efforts.length" #foot>
        <div class="composer-effort" role="group" :aria-label="$t('chat.effort')">
          <span class="composer-effort-label" aria-hidden="true">{{ $t('chat.effort') }}</span>
          <component :is="'button'" v-for="level in ['', ...efforts]" :key="level" type="button" class="composer-effort-btn" :class="{ 'is-on': level === effort }"
            :aria-pressed="level === effort ? 'true' : 'false'" @click="$emit('effort', level)">{{ effortName(level) }}</component>
        </div>
      </template>
    </ModelSelectorDropdown>
  </div>
</template>

<script>
import ModelSelectorDropdown from '../ModelSelectorDropdown.vue'

export default {
  name: 'ComposerModel',
  components: { ModelSelectorDropdown },
  inheritAttrs: false,
  props: {
    name: { type: String, default: '' },
    efforts: { type: Array, default: () => [] }, // 当前模型能选的思考深度；空 = 没得选，那一行不出现
    effort: { type: String, default: '' }, // 空 = 自动
  },
  emits: ['open', 'select', 'effort', 'retry'],
  data: () => ({ open: false }),
  mounted() { document.addEventListener('pointerdown', this.closeOutside) },
  beforeUnmount() { document.removeEventListener('pointerdown', this.closeOutside) },
  methods: {
    effortName(level) {
      const key = { low: 'chat.effortLow', medium: 'chat.effortMedium', high: 'chat.effortHigh' }[level]
      return key ? this.$t(key) : level || this.$t('chat.effortAuto')
    },
    toggle() {
      this.open = !this.open
      if (this.open) this.$emit('open')
    },
    pick(model) {
      this.open = false
      this.$emit('select', model)
    },
    closeOutside(event) {
      if (this.open && !this.$refs.root.contains(event.target)) this.open = false
    },
  },
}
</script>

<style scoped>
.composer-model { min-width: 0; }
.composer-model-menu { min-width: 220px; }
.composer-model-btn { display: flex; align-items: center; gap: 4px; max-width: min(200px, 100%); height: 28px; margin: 0; padding: 0 8px; border: 0; border-radius: var(--awd-radius-md); background: transparent; color: var(--awd-text-2); font: inherit; font-size: var(--awd-panel-fs); line-height: 1.4; cursor: pointer; }
.composer-model-btn::after { border: 0; }
.composer-model-btn:hover, .composer-model-btn[aria-expanded='true'] { background: var(--awd-surface-2); color: var(--awd-text); }
.composer-model-btn:focus-visible { outline: var(--awd-focus-width) solid var(--awd-accent-text); outline-offset: 1px; }
.composer-model-btn svg { flex: none; width: 12px; height: 12px; }
.composer-model-name { min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.composer-model-effort { flex: none; color: var(--awd-text-3); }
/* 吸在清单底部，模型再多也不用滚到头才找得到；-4px 抵掉菜单自己的下内边距 */
.composer-effort { position: sticky; bottom: -4px; display: flex; align-items: center; gap: 2px; margin: 4px 0 -4px; padding-block: 6px; padding-inline: 14px 8px; border-top: 1px solid var(--awd-border-subtle); background: var(--awd-surface); }
.composer-effort-label { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; font-size: var(--awd-panel-fs); color: var(--awd-text-2); }
.composer-effort-btn { flex: none; height: 26px; margin: 0; padding: 0 9px; border: 0; border-radius: var(--awd-radius-md); background: transparent; color: var(--awd-text-2); font: inherit; font-size: var(--awd-panel-fs); line-height: 26px; cursor: pointer; }
.composer-effort-btn::after { display: none; }
.composer-effort-btn:hover { background: var(--awd-surface-2); color: var(--awd-text); }
.composer-effort-btn.is-on { background: var(--awd-accent-soft); color: var(--awd-accent-text); font-weight: 500; }
.composer-effort-btn:focus-visible { outline: var(--awd-focus-width) solid var(--awd-accent-text); outline-offset: -1px; }
</style>
