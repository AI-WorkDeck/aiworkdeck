<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 拖对话标签时跟着走的标签，和「会放到哪儿」的提示。单独一个组件：拖的时候只有它重画，整个工作台不动。 -->
<template>
  <Teleport to="body">
    <div v-if="drag" class="firm-tab-drop" aria-hidden="true">
      <div v-if="mark" class="firm-tab-drop-mark" :class="'is-' + target.kind" :style="mark">
        <span v-if="target.kind === 'split'" class="firm-tab-drop-label">{{ $t('workbench.firm.openBeside') }}</span>
      </div>
      <div class="firm-tab-drop-ghost" :style="{ transform: `translate(${drag.x + 10}px, ${drag.y + 8}px)` }"><bdi>{{ drag.title }}</bdi></div>
    </div>
  </Teleport>
</template>

<script>
import { dropTarget } from '@/pages/project-overview/firmTabDrag.js'

export default {
  name: 'FirmTabDrop',
  props: {
    canSplit: { type: Boolean, default: true },
    matterOf: { type: Function, required: true }, // 一栏是哪个案件的
  },
  emits: ['drop-tab'],
  data() { return { drag: null, target: null, mark: null } },
  methods: {
    /** 标签排报上来的每一步。column 是它在哪一栏 */
    track(column, { phase, id, title, x, y }) {
      if (phase === 'cancel') return this.clear()
      if (phase === 'end') {
        const target = this.target
        this.clear()
        if (target) this.$emit('drop-tab', { column, id, target })
        return
      }
      this.drag = { title, x, y }
      const columns = this.measure()
      const from = columns.find(item => item.key === column)
      const rtl = document.documentElement.dir === 'rtl'
      this.target = from ? dropTarget(columns, { x, y }, { column, matter: from.matter, count: from.tabs.length }, { canSplit: this.canSplit, rtl }) : null
      this.mark = this.target && this.markOf(columns.find(item => item.key === this.target.column), rtl)
    },
    clear() { this.drag = this.target = this.mark = null },
    measure() {
      return [...document.querySelectorAll('[data-column]')].filter(el => el.dataset.column !== 'files' && el.offsetWidth && el.querySelector('.firm-tabs')).map(el => {
        const key = el.dataset.column === 'main' ? 'main' : Number(el.dataset.column)
        const list = el.querySelector('.firm-tabs-list').getBoundingClientRect()
        return { key, matter: this.matterOf(key), rect: el.getBoundingClientRect(), strip: { top: list.top, bottom: list.bottom + 6, left: list.left, right: list.right }, tabs: [...el.querySelectorAll('.firm-tab')].map(tab => tab.getBoundingClientRect()) }
      })
    },
    markOf({ rect, strip, tabs }, rtl) {
      const { kind, index, before } = this.target
      if (kind === 'order') {
        const next = tabs[index], last = tabs[tabs.length - 1]
        const x = next ? (rtl ? next.right + 2 : next.left - 2) : last ? (rtl ? last.left - 2 : last.right + 2) : strip.left
        return { left: Math.min(Math.max(x, strip.left), strip.right) - 1 + 'px', top: strip.top + 4 + 'px', width: '2px', height: strip.bottom - strip.top - 14 + 'px' }
      }
      const top = strip.bottom, half = kind === 'split' ? rect.width / 2 : rect.width
      return { left: rect.left + (kind === 'split' && before === rtl ? half : 0) + 'px', top: top + 'px', width: half + 'px', height: rect.bottom - top + 'px' }
    },
  },
}
</script>

<style scoped>
.firm-tab-drop { position: fixed; inset: 0; z-index: 9999; pointer-events: none; }
.firm-tab-drop-mark { position: absolute; box-sizing: border-box; border: 1px solid color-mix(in srgb, var(--awd-accent) 50%, transparent); border-radius: var(--awd-radius-md); background: color-mix(in srgb, var(--awd-accent) 14%, transparent); }
.firm-tab-drop-mark.is-order { border: 0; border-radius: 1px; background: var(--awd-accent); }
.firm-tab-drop-label { position: absolute; inset-inline-start: 8px; bottom: 8px; padding: 2px 6px; border-radius: var(--awd-radius-sm); background: var(--awd-accent); color: var(--awd-text-on-accent); font-size: var(--awd-panel-fs-meta); }
.firm-tab-drop-ghost { position: absolute; top: 0; left: 0; max-width: 220px; padding: 5px 10px; box-sizing: border-box; overflow: hidden; border: 1px solid var(--awd-border); border-radius: var(--awd-radius-md); background: var(--awd-surface); color: var(--awd-text); font-size: var(--awd-panel-fs); text-overflow: ellipsis; white-space: nowrap; }
</style>
