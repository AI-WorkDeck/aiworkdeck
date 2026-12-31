<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 「事务所」布局开新对话时的上半截：一句标题，一排案件。点别的案件就到那个案件里开新对话。 -->
<template>
  <div class="firm-start" @keydown.esc="open = false">
    <h1 class="firm-start-title">{{ $t('workbench.firm.startTitle') }}</h1>
    <div class="firm-start-row">
      <component
        :is="'button'" v-for="matter in chips.shown" :key="matter.id" type="button" class="firm-chip" :class="{ 'is-on': isCurrent(matter) }"
        :aria-pressed="isCurrent(matter) ? 'true' : 'false'" :title="nameOf(matter)" @click="pick(matter)">
        <AssistantAvatar class="firm-tile" :avatar="matterAvatar(matter.id, nameOf(matter))" small /><span class="firm-chip-name" dir="auto">{{ nameOf(matter) }}</span>
      </component>
      <span v-if="chips.rest.length" ref="more" class="firm-chip-anchor">
        <component :is="'button'" type="button" class="firm-chip is-more" aria-haspopup="listbox" :aria-expanded="open ? 'true' : 'false'" @click="open = !open">{{ $t('workbench.firm.moreMatters', { count: chips.rest.length }) }}</component>
        <Transition name="firm-pop">
          <div v-if="open" class="firm-chip-menu awd-float" role="listbox">
            <component :is="'button'" v-for="matter in chips.rest" :key="matter.id" type="button" role="option" class="firm-chip-option" @click="pick(matter)">
              <AssistantAvatar class="firm-tile" :avatar="matterAvatar(matter.id, nameOf(matter))" small /><span class="firm-chip-name" dir="auto">{{ nameOf(matter) }}</span>
            </component>
          </div>
        </Transition>
      </span>
    </div>
  </div>
</template>

<script>
import AssistantAvatar from '@/components/assistants/AssistantAvatar.vue'
import { firmMatters, matterAvatar, startMatters } from './firmModel.js'

export default {
  name: 'FirmStart',
  components: { AssistantAvatar },
  props: {
    projects: { type: Array, default: () => [] },
    projectId: { type: [String, Number], default: null },
  },
  emits: ['pick'],
  data: () => ({ open: false }),
  computed: {
    chips() { return startMatters(firmMatters(this.projects), this.projectId) },
  },
  mounted() { document.addEventListener('pointerdown', this.closeOutside) },
  beforeUnmount() { document.removeEventListener('pointerdown', this.closeOutside) },
  methods: {
    matterAvatar,
    isCurrent(matter) { return String(matter.id) === String(this.projectId ?? '') },
    nameOf(matter) { return matter.projectType === 'SCRATCH' ? this.$t('workbench.chatMode.scratchTitle') : matter.name },
    pick(matter) {
      this.open = false
      if (!this.isCurrent(matter)) this.$emit('pick', matter.id)
    },
    closeOutside(event) {
      if (this.open && !this.$refs.more?.contains(event.target)) this.open = false
    },
  },
}
</script>

<style scoped>
.firm-start { display: flex; flex-direction: column; align-items: center; gap: 24px; width: 100%; }
.firm-start-title { margin: 0; color: var(--awd-text); font-family: var(--awd-font-sans); font-size: 26px; font-weight: 600; line-height: 1.3; text-align: center; }
.firm-start-row { display: flex; flex-wrap: wrap; justify-content: center; gap: 8px; max-width: 100%; }
.firm-start :where([type='button']) { margin: 0; border: 0; background: transparent; color: inherit; font: inherit; text-align: start; line-height: 1.4; cursor: pointer; }
.firm-start :where([type='button'])::after { border: 0; }
.firm-start :where([type='button']):focus-visible { outline: var(--awd-focus-width) solid var(--awd-accent-text); outline-offset: 1px; }
.firm-start .firm-chip { display: inline-flex; align-items: center; gap: 6px; min-width: 0; max-width: 220px; height: 30px; padding: 0 10px; box-sizing: border-box; border: 1px solid var(--awd-border-subtle); border-radius: var(--awd-radius-md); color: var(--awd-text-2); font-size: var(--awd-panel-fs); transition: background-color var(--awd-motion-fast) ease, border-color var(--awd-motion-fast) ease, color var(--awd-motion-fast) ease; }
.firm-start .firm-chip:hover { background: var(--awd-surface-2); color: var(--awd-text); }
.firm-start .firm-chip.is-on { border-color: var(--awd-accent); background: var(--awd-accent-wash); color: var(--awd-text); font-weight: 500; cursor: default; }
.firm-start .firm-chip.is-more { border-color: transparent; }
.firm-chip-name { min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.firm-tile { border-radius: var(--awd-radius-sm); }
.firm-chip-anchor { position: relative; }
.firm-chip-menu { position: absolute; top: calc(100% + 6px); inset-inline-end: 0; z-index: 60; width: 260px; max-height: 280px; padding: 6px; box-sizing: border-box; overflow-y: auto; border: 1px solid var(--awd-border); border-radius: var(--awd-radius-dialog); background: var(--awd-surface-elevated, var(--awd-surface)); box-shadow: var(--awd-shadow-lg); }
.firm-start .firm-chip-option { display: flex; align-items: center; gap: 8px; width: 100%; height: 32px; padding: 0 8px; border-radius: var(--awd-radius-md); font-size: var(--awd-panel-fs); }
.firm-start .firm-chip-option:hover { background: var(--awd-surface-2); }
.firm-pop-enter-active { transition: opacity 140ms ease-out, transform 140ms cubic-bezier(.16, 1, .3, 1); }
.firm-pop-leave-active { transition: opacity 100ms ease-in; }
.firm-pop-enter-from { opacity: 0; transform: translateY(-4px); }
.firm-pop-leave-to { opacity: 0; }
@media (prefers-reduced-motion: reduce) { .firm-pop-enter-active, .firm-pop-leave-active { transition: none; } }
</style>
