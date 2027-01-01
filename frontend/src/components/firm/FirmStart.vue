<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 「事务所」布局开新对话时的上半截：一句标题，一排去处（直接聊、几个案件）；输入框下面靠边两个小按钮。
     选好的案件再点一次就改成直接聊；数字键选案件只在这一屏露着时有效。 -->
<template>
  <div ref="root" class="firm-start" @keydown.esc="open = false">
    <h1 class="firm-start-title">{{ $t('workbench.firm.startTitle') }}</h1>
    <div ref="row" class="firm-start-row" role="group" :aria-label="$t('workbench.firm.startWhere')" @keydown="onArrow">
      <component :is="'button'" type="button" class="firm-chip" :class="{ 'is-on': scratch }" :aria-pressed="scratch ? 'true' : 'false'" @click="scratch || choose(null)">
        <svg class="firm-chip-icon" viewBox="0 0 24 24" fill="none" aria-hidden="true"><path v-for="d in ICONS.chat" :key="d" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" /></svg>
        <span class="firm-chip-name">{{ $t('workbench.firm.justChat') }}</span>
      </component>
      <span v-if="chips.shown.length" class="firm-chip-rule" aria-hidden="true"></span>
      <component
        :is="'button'" v-for="(matter, index) in chips.shown" :key="matter.id" type="button" class="firm-chip" :class="{ 'is-on': isCurrent(matter) }"
        :aria-pressed="isCurrent(matter) ? 'true' : 'false'" :title="isCurrent(matter) ? $t('workbench.firm.leaveMatter', { name: matter.name }) : matter.name" @click="choose(matter)">
        <AssistantAvatar class="firm-tile" :avatar="matterAvatar(matter.id, matter.name)" small /><span class="firm-chip-name" dir="auto">{{ matter.name }}</span>
        <svg v-if="isCurrent(matter)" class="firm-chip-icon is-off" viewBox="0 0 24 24" fill="none" aria-hidden="true"><path d="M7 7l10 10M17 7 7 17" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" /></svg>
        <kbd v-else class="firm-chip-key" aria-hidden="true">{{ keyOf(index) }}</kbd>
      </component>
      <span v-if="chips.rest.length" ref="more" class="firm-chip-anchor">
        <component :is="'button'" type="button" class="firm-chip is-more" aria-haspopup="listbox" :aria-expanded="open ? 'true' : 'false'" @click="toggle">{{ $t('workbench.firm.moreMatters', { count: chips.rest.length }) }}<svg class="firm-chip-icon is-fold" viewBox="0 0 24 24" fill="none" aria-hidden="true"><path v-for="d in ICONS.chevronDown" :key="d" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" /></svg></component>
        <div v-if="open" class="firm-chip-menu awd-float">
          <component :is="'input'" v-if="chips.rest.length > 7" ref="find" class="firm-chip-find" type="text" :value="text" :placeholder="$t('workbench.firm.findMatter')" :aria-label="$t('workbench.firm.findMatter')" @input="text = $event.target.value" />
          <div class="firm-chip-list" role="listbox">
            <component :is="'button'" v-for="matter in found" :key="matter.id" type="button" role="option" class="firm-chip-option" @click="choose(matter)">
              <AssistantAvatar class="firm-tile" :avatar="matterAvatar(matter.id, matter.name)" small /><span class="firm-chip-name" dir="auto">{{ matter.name }}</span>
            </component>
            <div v-if="!found.length" class="firm-chip-none">{{ $t('workbench.firm.noMatch') }}</div>
          </div>
        </div>
      </span>
    </div>
  </div>
  <div class="firm-start-open">
    <component :is="'button'" v-for="item in quick" :key="item.key" type="button" :title="item.label" :aria-label="item.label" @click="$emit(item.key)">
      <svg viewBox="0 0 24 24" fill="none" aria-hidden="true"><path v-for="d in ICONS[item.icon]" :key="d" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" /></svg>
    </component>
  </div>
</template>

<script>
import AssistantAvatar from '@/components/assistants/AssistantAvatar.vue'
import { ICONS } from '@/config/icons.js'
import { firmMatters, matterAvatar, startMatters } from './firmModel.js'

const MAC = typeof navigator !== 'undefined' && /Mac/.test(navigator.platform || '')

export default {
  name: 'FirmStart',
  components: { AssistantAvatar },
  props: {
    projects: { type: Array, default: () => [] },
    projectId: { type: [String, Number], default: null },
    /** 现在就是直接聊（没选案件） */
    scratch: { type: Boolean, default: false },
  },
  emits: ['pick', 'new-file', 'new-page'],
  data: () => ({ open: false, text: '', ICONS }),
  computed: {
    chips() { return startMatters(firmMatters(this.projects).filter(item => item.projectType !== 'SCRATCH'), this.projectId) },
    found() {
      const text = this.text.trim().toLowerCase()
      return text ? this.chips.rest.filter(item => String(item.name || '').toLowerCase().includes(text)) : this.chips.rest
    },
    quick() {
      return [
        { key: 'new-file', icon: 'filePlus', label: this.$t('workbench.chatMode.newDocument') },
        { key: 'new-page', icon: 'browserWindow', label: this.$t('workbench.firm.openPage') },
      ]
    },
  },
  mounted() {
    document.addEventListener('pointerdown', this.closeOutside)
    window.addEventListener('keydown', this.onDigit, true)
  },
  beforeUnmount() {
    document.removeEventListener('pointerdown', this.closeOutside)
    window.removeEventListener('keydown', this.onDigit, true)
  },
  methods: {
    matterAvatar,
    isCurrent(matter) { return String(matter.id) === String(this.projectId ?? '') },
    keyOf(index) { return (MAC ? '⌘' : 'Ctrl+') + (index + 1) },
    /** 选着的案件再点一次，就是不带案件、直接聊 */
    choose(matter) {
      this.open = false
      this.$emit('pick', matter && !this.isCurrent(matter) ? matter.id : null)
    },
    async toggle() {
      this.open = !this.open
      this.text = ''
      await this.$nextTick()
      const box = this.open && this.$refs.find
      if (box) (box.$el || box).focus()
    },
    /** 光标在右边的文件里时，数字键归文件 */
    onDigit(event) {
      if (!(MAC ? event.metaKey && !event.ctrlKey : event.ctrlKey && !event.metaKey) || event.altKey || event.shiftKey) return
      const matter = this.chips.shown[Number(event.key) - 1]
      const root = this.$refs.root
      if (!matter || !root?.getClientRects().length) return
      const at = document.activeElement
      if (at && at !== document.body && !root.closest('.side-panel-ai')?.contains(at)) return
      event.preventDefault()
      event.stopPropagation()
      if (!this.isCurrent(matter)) this.choose(matter)
    },
    onArrow(event) {
      const step = { ArrowRight: 1, ArrowLeft: -1 }[event.key]
      const buttons = [...this.$refs.row.querySelectorAll('.firm-chip')]
      const at = buttons.indexOf(event.target.closest('.firm-chip'))
      if (!step || at < 0 || event.altKey || event.metaKey || event.ctrlKey) return
      event.preventDefault()
      const count = buttons.length
      buttons[(at + (document.documentElement.dir === 'rtl' ? -step : step) + count) % count].focus()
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
.firm-start .firm-chip { display: inline-flex; align-items: center; gap: 6px; min-width: 0; max-width: 240px; height: 30px; padding: 0 10px; box-sizing: border-box; border: 1px solid var(--awd-border-subtle); border-radius: var(--awd-radius-md); color: var(--awd-text-2); font-size: var(--awd-panel-fs); transition: background-color var(--awd-motion-fast) ease, border-color var(--awd-motion-fast) ease, color var(--awd-motion-fast) ease; }
.firm-start .firm-chip:hover { background: var(--awd-surface-2); color: var(--awd-text); }
.firm-start .firm-chip.is-on { border-color: var(--awd-accent); background: var(--awd-accent-wash); color: var(--awd-text); font-weight: 500; }
.firm-start .firm-chip.is-more { border-color: transparent; }
.firm-chip-icon { flex: none; width: 14px; height: 14px; }
.firm-chip-icon.is-fold { width: 12px; height: 12px; margin-inline-start: -2px; color: var(--awd-text-3); }
.firm-chip-icon.is-off { margin-inline-end: -4px; color: var(--awd-text-3); transition: color var(--awd-motion-fast) ease; }
.firm-chip:hover .firm-chip-icon.is-off { color: var(--awd-text); }
.firm-chip-key { flex: none; margin-inline-end: -2px; color: var(--awd-text-3); font: inherit; font-size: var(--awd-panel-fs-meta); direction: ltr; unicode-bidi: isolate; }
.firm-chip-rule { align-self: center; width: 1px; height: 16px; background: var(--awd-border); }
.firm-chip-name { min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.firm-tile { border-radius: var(--awd-radius-sm); }
.firm-chip-anchor { position: relative; }
.firm-chip-menu { position: absolute; top: calc(100% + 6px); inset-inline-end: 0; z-index: 60; width: 260px; padding: 6px; box-sizing: border-box; border: 1px solid var(--awd-border); border-radius: var(--awd-radius-dialog); background: var(--awd-surface); box-shadow: var(--awd-shadow-lg); animation: firm-pop 140ms cubic-bezier(.16, 1, .3, 1); }
.firm-start .firm-chip-option { display: flex; align-items: center; gap: 8px; width: 100%; height: 32px; padding: 0 8px; border-radius: var(--awd-radius-md); font-size: var(--awd-panel-fs); }
.firm-start .firm-chip-option:hover { background: var(--awd-surface-2); }
.firm-chip-list { max-height: 268px; overflow-y: auto; }
.firm-chip-find { display: block; width: 100%; height: 30px; margin: 0 0 6px; padding: 0 8px; box-sizing: border-box; border: 1px solid var(--awd-border-subtle); border-radius: var(--awd-radius-md); outline: 0; background: transparent; color: var(--awd-text); font: inherit; font-size: var(--awd-panel-fs); }
.firm-chip-find:focus { border-color: var(--awd-accent); }
.firm-chip-none { padding: 8px; color: var(--awd-text-3); font-size: var(--awd-panel-fs); }
.firm-start-open { display: flex; justify-content: flex-end; gap: 4px; }
.firm-start-open [type='button'] { display: grid; place-items: center; width: 28px; height: 28px; margin: 0; padding: 0; border: 0; border-radius: var(--awd-radius-md); background: transparent; color: var(--awd-text-3); cursor: pointer; transition: background-color var(--awd-motion-fast) ease, color var(--awd-motion-fast) ease; }
.firm-start-open [type='button']::after { border: 0; }
.firm-start-open [type='button']:hover { background: var(--awd-surface-2); color: var(--awd-text); }
.firm-start-open [type='button']:focus-visible { outline: var(--awd-focus-width) solid var(--awd-accent-text); outline-offset: 1px; }
.firm-start-open svg { width: 15px; height: 15px; }
@keyframes firm-pop { from { opacity: 0; transform: translateY(-4px); } }
@media (prefers-reduced-motion: reduce) { .firm-chip-menu { animation: none; } }
</style>
