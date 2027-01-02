<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 标签右键菜单（patrol 1205-0150）：关闭 / 关闭其他 / 关闭右侧 / 全部关闭。
     交互与样式同 TabsPlusMenu（遮罩关闭、方向键/Home/End/Enter/Esc）。真正的关闭由宿主逐个走 closeFile，
     未保存的文档照旧先落盘或询问。
     open 给了 actions（[{ key, label, title, danger, checked, note, divided }]）与 anchor（按钮）时，就是贴着那个按钮的普通小菜单（助理页的交办行）。
     再给 filter（{ label, empty }）且超过 12 项时，顶上多一个筛选框。项目多了菜单自己滚，不超出窗口。 -->
<template>
  <div v-if="visible" class="tab-ctx-layer" @mousedown.stop @click.stop @contextmenu.prevent.stop="close()">
    <div class="tab-ctx-mask" @click="close()"></div>
    <div ref="menu" class="tab-ctx-menu awd-float" :class="{ 'has-filter': filter }" role="menu" :aria-label="label || $t('workbenchOps.tabMenu.aria')"
      :style="{ left: position.x + 'px', top: position.y + 'px', ...size }" @keydown.stop="onKey">
      <component :is="'input'" v-if="filter" ref="filter" type="text" class="tab-ctx-filter" autocomplete="off" spellcheck="false"
        :placeholder="filter.label" :aria-label="filter.label" :value="query" @input="query = $event.target.value" />
      <div class="tab-ctx-items">
        <div v-for="item in shown" :key="item.key" role="menuitem" tabindex="-1" :data-key="item.key" :title="item.title"
          :aria-disabled="item.disabled ? 'true' : undefined" :aria-current="item.checked ? 'true' : undefined" :class="{ disabled: item.disabled, danger: item.danger, divided: item.divided }" @click="choose(item)">
          <svg v-if="checkable" class="tab-ctx-check" viewBox="0 0 24 24" fill="none" aria-hidden="true"><path v-if="item.checked" d="M5 12.5l4.5 4.5L19 7.5" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" /></svg>
          <span dir="auto">{{ item.label }}</span>
          <small v-if="item.note" class="tab-ctx-note">{{ item.note }}</small>
        </div>
        <p v-if="filter && !shown.length" class="tab-ctx-none" role="status">{{ filter.empty }}</p>
      </div>
    </div>
  </div>
</template>

<script>
import { setGlobalOverlay } from '@/utils/overlayState.js'

let menuSequence = 0
const FILTER_ABOVE = 12

export default {
  name: 'TabContextMenu',
  emits: ['select', 'close'],
  data() {
    return { visible: false, position: { x: 0, y: 0 }, count: 0, index: 0, actions: null, label: '', filter: null, query: '', size: null }
  },
  computed: {
    items() {
      if (this.actions) return this.actions
      return [
        { key: 'close', label: this.$t('workbenchOps.tabMenu.close') },
        { key: 'others', label: this.$t('workbenchOps.tabMenu.closeOthers'), disabled: this.count < 2 },
        { key: 'right', label: this.$t('workbenchOps.tabMenu.closeRight'), disabled: this.index >= this.count - 1 },
        { key: 'all', label: this.$t('workbenchOps.tabMenu.closeAll') },
      ]
    },
    checkable() { return this.items.some(item => item.checked) },
    shown() {
      const query = this.query.trim().toLocaleLowerCase()
      return query ? this.items.filter(item => String(item.label || '').toLocaleLowerCase().includes(query)) : this.items
    },
  },
  created() { this.overlayHolder = `tab-ctx-${++menuSequence}` },
  beforeUnmount() { this.visible = false; this.detach(); setGlobalOverlay(false, this.overlayHolder) },
  methods: {
    /** 在鼠标位置打开；count / index = 这一侧标签总数与被点标签的位置（决定哪几项可用）。 */
    async open({ x = 0, y = 0, count = 0, index = 0, actions = null, label = '', anchor = null, filter = null }) {
      this.detach()
      this.actions = actions
      this.label = label
      this.filter = filter && actions && actions.length > FILTER_ABOVE ? filter : null
      this.query = ''
      this.size = null
      this.anchor = anchor
      this.count = count
      this.index = index
      this.position = { x, y }
      this.visible = true
      setGlobalOverlay(true, this.overlayHolder)
      await this.$nextTick()
      if (!this.visible || !this.$refs.menu) return
      const rect = this.$refs.menu.getBoundingClientRect()
      let upward = false
      if (anchor) {
        // 与按钮的外侧边对齐，往下开；下面放不下就往上开
        const at = anchor.getBoundingClientRect()
        x = getComputedStyle(anchor).direction === 'rtl' ? at.left : at.right - rect.width
        upward = at.bottom + 4 + rect.height + 8 > window.innerHeight
        y = upward ? at.top - 4 - rect.height : at.bottom + 4
      }
      this.position = {
        x: Math.max(8, Math.min(x, window.innerWidth - rect.width - 8)),
        y: Math.max(8, Math.min(y, window.innerHeight - rect.height - 8)),
      }
      // 筛着筛着宽度不变；往上开的连高度也不变，否则会离开按钮
      if (this.filter) this.size = { width: rect.width + 'px', ...(upward ? { height: rect.height + 'px' } : {}) }
      window.addEventListener('resize', this.close)
      window.addEventListener('scroll', this.onScroll, true)
      if (this.filter) this.$refs.filter.focus({ preventScroll: true })
      else this.focusItem(0)
    },
    detach() {
      window.removeEventListener('resize', this.close)
      window.removeEventListener('scroll', this.onScroll, true)
    },
    // 菜单后面的东西滚走了才关；菜单自己在滚不算
    onScroll(event) {
      if (!this.$refs.menu || !this.$refs.menu.contains(event.target)) this.close()
    },
    close() {
      if (this.visible) this.$emit('close')
      this.detach()
      this.visible = false
      setGlobalOverlay(false, this.overlayHolder)
      if (this.anchor && this.anchor.isConnected) this.anchor.focus({ preventScroll: true })
      this.anchor = null
    },
    choose(item) {
      if (!item || item.disabled) return
      this.close()
      this.$emit('select', item.key)
    },
    focusItem(index) {
      const node = this.$refs.menu?.querySelectorAll('[role=menuitem]')?.[index]
      node?.focus({ preventScroll: true })
      node?.scrollIntoView?.({ block: 'nearest' })
    },
    // 在筛选框里打字：只有往下走、选第一个、关掉这三样归菜单；输入法选字时的回车不算
    onFilterKey(event) {
      if (event.isComposing || event.keyCode === 229) return
      if (event.key === 'Escape' || event.key === 'Tab') { event.preventDefault(); this.close() }
      else if (event.key === 'ArrowDown') { event.preventDefault(); this.focusItem(0) }
      else if (event.key === 'Enter') { event.preventDefault(); this.choose(this.shown[0]) }
    },
    onKey(event) {
      if (this.filter && event.target === this.$refs.filter) return this.onFilterKey(event)
      const nodes = Array.from(this.$refs.menu.querySelectorAll('[role=menuitem]'))
      const index = nodes.indexOf(document.activeElement)
      if (['ArrowDown', 'ArrowUp', 'Home', 'End', 'Escape', 'Enter', ' '].includes(event.key)) event.preventDefault()
      if ((event.key === 'Enter' || event.key === ' ') && nodes[index]) this.choose(this.shown[index])
      else if (event.key === 'ArrowDown') this.focusItem((index + 1) % nodes.length)
      else if (event.key === 'ArrowUp' && this.filter && index === 0) this.$refs.filter.focus({ preventScroll: true })
      else if (event.key === 'ArrowUp') this.focusItem((index + nodes.length - 1) % nodes.length)
      else if (event.key === 'Home') this.focusItem(0)
      else if (event.key === 'End') this.focusItem(nodes.length - 1)
      else if (event.key === 'Escape' || event.key === 'Tab') this.close()
    },
  },
}
</script>

<style scoped>
.tab-ctx-layer { position: fixed; inset: 0; z-index: 2200; }
.tab-ctx-mask { position: absolute; inset: 0; }
.tab-ctx-menu {
  position: fixed; display: flex; flex-direction: column; min-width: 200px; max-width: min(360px, calc(100vw - 16px)); max-height: calc(100vh - 16px); padding: 4px;
  background: var(--awd-surface); color: var(--awd-text); border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-dialog, 8px); box-shadow: var(--awd-shadow-lg); box-sizing: border-box;
}
/* 能筛就不必把几十项都摊开：高到十来项为止，留在按钮旁边 */
.tab-ctx-menu.has-filter { max-height: min(376px, calc(100vh - 16px)); }
.tab-ctx-items { min-height: 0; overflow-y: auto; overscroll-behavior: contain; }
.tab-ctx-menu [role=menuitem] > span { min-width: 0; overflow: hidden; text-overflow: ellipsis; }
.tab-ctx-filter { flex: none; box-sizing: border-box; width: 100%; height: 32px; margin: 0 0 4px; padding: 5px 9px; border: 1px solid var(--awd-border); border-radius: var(--awd-radius-sm, 4px); background: var(--awd-surface); color: var(--awd-text); font: inherit; font-size: var(--awd-panel-fs, 13px); line-height: 20px; }
.tab-ctx-filter:focus { outline: none; border-color: var(--awd-accent); }
.tab-ctx-filter::placeholder { color: var(--awd-text-3, var(--awd-text-2)); }
.tab-ctx-none { margin: 0; padding: 6px 10px; color: var(--awd-text-2); font-size: var(--awd-panel-fs, 13px); line-height: 20px; }
.tab-ctx-menu [role=menuitem] {
  display: flex; align-items: center; box-sizing: border-box; width: 100%; min-height: 32px; margin: 0; padding: 6px 10px;
  border-radius: var(--awd-radius-sm, 4px); background: transparent; color: inherit;
  font-size: var(--awd-panel-fs, 13px); line-height: 20px; text-align: start; cursor: pointer; white-space: nowrap;
}
.tab-ctx-menu [role=menuitem].divided { position: relative; margin-top: 9px; }
.tab-ctx-menu [role=menuitem].divided::before { content: ''; position: absolute; inset-inline: 6px; top: -5px; border-top: 1px solid var(--awd-border-subtle); }
.tab-ctx-check { flex: none; width: 16px; height: 16px; margin-inline-end: 8px; }
.tab-ctx-note { margin-inline-start: auto; padding-inline-start: 16px; font-size: var(--awd-panel-fs-meta, 12px); opacity: 0.75; }
.tab-ctx-menu [role=menuitem].danger { color: var(--awd-danger-text); }
.tab-ctx-menu [role=menuitem]:not(.disabled):hover,
.tab-ctx-menu [role=menuitem]:not(.disabled):focus-visible { background: var(--awd-accent); color: var(--awd-text-on-accent); }
.tab-ctx-menu [role=menuitem]:focus-visible { outline: var(--awd-focus-width, 2px) solid var(--awd-accent); outline-offset: -2px; }
.tab-ctx-menu [role=menuitem].disabled { color: var(--awd-text-3, var(--awd-text-2)); cursor: default; }
</style>
