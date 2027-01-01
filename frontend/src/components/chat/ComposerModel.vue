<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 输入框右下角的模型名，点开换模型。清单与价格由 ChatInterface 传入。 -->
<template>
  <div ref="root" class="composer-model" @keydown.esc.stop="open = false">
    <component :is="'button'" type="button" class="composer-model-btn" :title="$t('chat.moreModel')" aria-haspopup="listbox" :aria-expanded="open ? 'true' : 'false'" @click="toggle">
      <span class="composer-model-name">{{ name || $t('chat.modelsLoading') }}</span>
      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M6 9l6 6 6-6" /></svg>
    </component>
    <ModelSelectorDropdown v-if="open" class="composer-model-menu" v-bind="$attrs" @select="pick" @retry="$emit('retry')" />
  </div>
</template>

<script>
import ModelSelectorDropdown from '../ModelSelectorDropdown.vue'

export default {
  name: 'ComposerModel',
  components: { ModelSelectorDropdown },
  inheritAttrs: false,
  props: { name: { type: String, default: '' } },
  emits: ['open', 'select', 'retry'],
  data: () => ({ open: false }),
  mounted() { document.addEventListener('pointerdown', this.closeOutside) },
  beforeUnmount() { document.removeEventListener('pointerdown', this.closeOutside) },
  methods: {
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
.composer-model-btn { display: flex; align-items: center; gap: 4px; max-width: min(200px, 100%); height: 28px; margin: 0; padding: 0 8px; border: 0; border-radius: var(--awd-radius-md); background: transparent; color: var(--awd-text-2); font: inherit; font-size: var(--awd-panel-fs); line-height: 1.4; cursor: pointer; }
.composer-model-btn::after { border: 0; }
.composer-model-btn:hover, .composer-model-btn[aria-expanded='true'] { background: var(--awd-surface-2); color: var(--awd-text); }
.composer-model-btn:focus-visible { outline: var(--awd-focus-width) solid var(--awd-accent-text); outline-offset: 1px; }
.composer-model-btn svg { flex: none; width: 12px; height: 12px; }
.composer-model-name { min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
</style>
