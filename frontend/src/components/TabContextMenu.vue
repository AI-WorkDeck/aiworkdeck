<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 标签右键菜单（patrol 1205-0150）：关闭 / 关闭其他 / 关闭右侧 / 全部关闭。
     交互与样式同 TabsPlusMenu（遮罩关闭、方向键/Home/End/Enter/Esc）。真正的关闭由宿主逐个走 closeFile，
     未保存的文档照旧先落盘或询问。 -->
<template>
  <div v-if="visible" class="tab-ctx-layer" @mousedown.stop @click.stop @contextmenu.prevent.stop="close()">
    <div class="tab-ctx-mask" @click="close()"></div>
    <div ref="menu" class="tab-ctx-menu" role="menu" :aria-label="$t('workbenchOps.tabMenu.aria')"
      :style="{ left: position.x + 'px', top: position.y + 'px' }" @keydown.stop="onKey">
      <div v-for="item in items" :key="item.key" role="menuitem" tabindex="-1" :data-key="item.key"
        :aria-disabled="item.disabled ? 'true' : undefined" :class="{ disabled: item.disabled }" @click="choose(item)">
        <span>{{ item.label }}</span>
      </div>
    </div>
  </div>
</template>

<script>
import { setGlobalOverlay } from '@/utils/overlayState.js'

let menuSequence = 0

export default {
  name: 'TabContextMenu',
  emits: ['select'],
  data() {
    return { visible: false, position: { x: 0, y: 0 }, count: 0, index: 0 }
  },
  computed: {
    items() {
      return [
        { key: 'close', label: this.$t('workbenchOps.tabMenu.close') },
        { key: 'others', label: this.$t('workbenchOps.tabMenu.closeOthers'), disabled: this.count < 2 },
        { key: 'right', label: this.$t('workbenchOps.tabMenu.closeRight'), disabled: this.index >= this.count - 1 },
        { key: 'all', label: this.$t('workbenchOps.tabMenu.closeAll') },
      ]
    },
  },
  created() { this.overlayHolder = `tab-ctx-${++menuSequence}` },
  beforeUnmount() { this.visible = false; this.detach(); setGlobalOverlay(false, this.overlayHolder) },
  methods: {
    /** 在鼠标位置打开；count / index = 这一侧标签总数与被点标签的位置（决定哪几项可用）。 */
    async open({ x, y, count, index }) {
      this.detach()
      this.count = count
      this.index = index
      this.position = { x, y }
      this.visible = true
      setGlobalOverlay(true, this.overlayHolder)
      await this.$nextTick()
      if (!this.visible || !this.$refs.menu) return
      const rect = this.$refs.menu.getBoundingClientRect()
      this.position = {
        x: Math.max(8, Math.min(x, window.innerWidth - rect.width - 8)),
        y: Math.max(8, Math.min(y, window.innerHeight - rect.height - 8)),
      }
      window.addEventListener('resize', this.close)
      window.addEventListener('scroll', this.close, true)
      this.focusItem(0)
    },
    detach() {
      window.removeEventListener('resize', this.close)
      window.removeEventListener('scroll', this.close, true)
    },
    close() {
      this.detach()
      this.visible = false
      setGlobalOverlay(false, this.overlayHolder)
    },
    choose(item) {
      if (!item || item.disabled) return
      this.close()
      this.$emit('select', item.key)
    },
    focusItem(index) {
      this.$refs.menu?.querySelectorAll('[role=menuitem]')?.[index]?.focus({ preventScroll: true })
    },
    onKey(event) {
      const nodes = Array.from(this.$refs.menu.querySelectorAll('[role=menuitem]'))
      const index = nodes.indexOf(document.activeElement)
      if (['ArrowDown', 'ArrowUp', 'Home', 'End', 'Escape', 'Enter', ' '].includes(event.key)) event.preventDefault()
      if ((event.key === 'Enter' || event.key === ' ') && nodes[index]) this.choose(this.items[index])
      else if (event.key === 'ArrowDown') this.focusItem((index + 1) % nodes.length)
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
  position: fixed; min-width: 200px; max-width: calc(100vw - 16px); padding: 4px;
  background: var(--awd-surface); color: var(--awd-text); border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-dialog, 8px); box-shadow: var(--awd-shadow-lg); box-sizing: border-box;
}
.tab-ctx-menu [role=menuitem] {
  display: flex; align-items: center; box-sizing: border-box; width: 100%; min-height: 32px; margin: 0; padding: 6px 10px;
  border-radius: var(--awd-radius-sm, 4px); background: transparent; color: inherit;
  font-size: var(--awd-panel-fs, 13px); line-height: 20px; text-align: start; cursor: pointer; white-space: nowrap;
}
.tab-ctx-menu [role=menuitem]:not(.disabled):hover,
.tab-ctx-menu [role=menuitem]:not(.disabled):focus-visible { background: var(--awd-accent); color: var(--awd-text-on-accent); }
.tab-ctx-menu [role=menuitem]:focus-visible { outline: var(--awd-focus-width, 2px) solid var(--awd-accent); outline-offset: -2px; }
.tab-ctx-menu [role=menuitem].disabled { color: var(--awd-text-3, var(--awd-text-2)); cursor: default; }
</style>
