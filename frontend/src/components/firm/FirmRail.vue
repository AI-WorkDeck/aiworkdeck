<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 「事务所」最左的窄图标栏：去哪儿由页面给（items），底下的插槽放设置和账户。上下键在图标间走，Tab 只停一次。 -->
<template>
  <div class="firm-rail" :class="{ 'has-line': line }">
    <div class="firm-rail-items" role="toolbar" aria-orientation="vertical" :aria-label="$t('workbench.firm.railLabel')" @keydown="onKey">
      <component
        :is="'button'" v-for="(item, index) in items" :key="item.key" type="button" class="firm-rail-btn" :class="{ 'is-active': item.active }" :data-rail="item.key"
        :tabindex="index === stop ? 0 : -1" :aria-current="item.active ? 'page' : null" :title="item.label" :aria-label="item.hint || item.label"
        @focus="stop = index" @click="$emit('pick', item.key)">
        <svg viewBox="0 0 24 24" fill="none" aria-hidden="true"><path v-for="(d, i) in item.icon" :key="i" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" /></svg>
        <span v-if="item.count > 0" class="firm-rail-count">{{ item.count > 99 ? '99+' : item.count }}</span>
        <span v-else-if="item.partial" class="firm-rail-count is-dot"></span>
      </component>
    </div>
    <div class="firm-rail-foot"><slot /></div>
  </div>
</template>

<script>
export default {
  name: 'FirmRail',
  props: {
    items: { type: Array, default: () => [] }, // [{ key, label, hint, icon, active, count, partial }]
    line: { type: Boolean, default: false }, // 右边挨着左栏时才画那条线
  },
  emits: ['pick'],
  data() { return { stop: 0 } },
  methods: {
    onKey(event) {
      const last = this.items.length - 1
      const next = { ArrowDown: this.stop >= last ? 0 : this.stop + 1, ArrowUp: this.stop <= 0 ? last : this.stop - 1, Home: 0, End: last }[event.key]
      if (next === undefined) return
      event.preventDefault()
      this.stop = next
      event.currentTarget.querySelectorAll('.firm-rail-btn')[next]?.focus()
    },
  },
}
</script>

<style scoped>
.firm-rail { position: relative; z-index: 5; flex: none; display: flex; flex-direction: column; align-items: center; width: 40px; padding: 8px 0 10px; box-sizing: border-box; background: var(--awd-bg); }
.firm-rail.has-line::after { content: ''; position: absolute; inset-inline-end: 0; top: 10px; bottom: 10px; width: 1px; background: var(--awd-border); }
.firm-rail-items, .firm-rail-foot { display: flex; flex-direction: column; align-items: center; gap: 4px; }
.firm-rail-foot { margin-top: auto; gap: 8px; }
.firm-rail-btn { position: relative; display: grid; place-items: center; width: 30px; height: 30px; margin: 0; padding: 0; border: 0; border-radius: var(--awd-radius-md); background: transparent; color: var(--awd-text-2); line-height: 1; cursor: pointer; transition: background-color var(--awd-motion-fast) ease, color var(--awd-motion-fast) ease; }
.firm-rail-btn::after { display: none; }
.firm-rail-btn:hover { background: var(--awd-surface-2); color: var(--awd-text); }
.firm-rail-btn.is-active { background: var(--awd-surface-3); color: var(--awd-text); }
.firm-rail-btn:focus-visible { outline: var(--awd-focus-width) solid var(--awd-accent); outline-offset: -2px; }
.firm-rail-btn svg { width: 17px; height: 17px; }
.firm-rail-count { position: absolute; inset-inline-end: -2px; top: -2px; min-width: 14px; padding: 0 3px; box-sizing: border-box; border-radius: 7px; background: var(--awd-accent); color: var(--awd-text-on-accent); font-size: 9px; font-weight: 600; line-height: 14px; text-align: center; font-variant-numeric: tabular-nums; }
.firm-rail-count.is-dot { inset-inline-end: 2px; top: 2px; min-width: 7px; width: 7px; height: 7px; padding: 0; }
</style>
