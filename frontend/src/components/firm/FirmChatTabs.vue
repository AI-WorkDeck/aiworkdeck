<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 「事务所」对话顶上的标签：这个案件里打开过的几条对话。关掉只是从这一排拿走，对话还在左栏里。左右键在标签间走，Tab 只停一次。 -->
<template>
  <div class="firm-tabs" :class="{ 'is-aside': aside }">
    <div ref="list" class="firm-tabs-list" role="tablist" :aria-label="$t('workbench.firm.chatTabs')" @keydown="onKey">
      <div v-for="tab in rows" :key="tab.key" class="firm-tab" :class="{ 'is-active': tab.active, 'is-unread': tab.state === 'unread' }" :data-chat-tab="tab.key" @auxclick="onMiddle($event, tab)">
        <component
          :is="'button'" type="button" role="tab" class="firm-tab-main" :aria-selected="tab.active ? 'true' : 'false'" :tabindex="tab.active ? 0 : -1"
          :title="tab.title" @click="onPick(tab)"
          @pointerdown="onDown($event, tab)" @pointermove="onMove" @pointerup="onUp" @pointercancel="stopDrag" @lostpointercapture="stopDrag">
          <span v-if="tab.state" class="firm-tab-mark" :class="'is-' + tab.state" role="img" :aria-label="$t('workbench.firm.state.' + tab.state)"></span>
          <bdi class="firm-tab-title">{{ tab.title }}</bdi>
        </component>
        <component
          :is="'button'" v-if="canClose(tab)" type="button" class="firm-tab-close" tabindex="-1"
          :title="$t('common.close')" :aria-label="$t('workbench.firm.closeTab', { name: tab.title })" @click="$emit('close', tab.id)">
          <svg viewBox="0 0 24 24" fill="none" aria-hidden="true"><path d="M7 7l10 10M17 7 7 17" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" /></svg>
        </component>
      </div>
    </div>
    <component :is="'button'" type="button" class="firm-tab-new" :title="$t('chat.newConversation')" :aria-label="$t('chat.newConversation')" @click="$emit('new')">
      <svg viewBox="0 0 24 24" fill="none" aria-hidden="true"><path d="M12 5v14M5 12h14" stroke="currentColor" stroke-width="1.75" stroke-linecap="round" /></svg>
    </component>
  </div>
</template>

<script>
import { conversationState } from './firmModel.js'

export default {
  name: 'FirmChatTabs',
  props: {
    tabs: { type: Array, default: () => [] }, // [{ id（空 = 还没说第一句）, title, active, runStatus, unread }]
    aside: { type: Boolean, default: false }, // 并排时当前格是另一格：这一排淡一点
    closeLast: { type: Boolean, default: false }, // 并排的那几格：只剩一条空的也能关，关了这一格就收起
  },
  emits: ['select', 'close', 'new', 'drag-tab'],
  computed: {
    rows() {
      return this.tabs.map(tab => ({
        ...tab, key: tab.id || 'new', title: tab.title || this.$t('workbench.chatMode.newChat'),
        state: tab.unread ? 'unread' : conversationState({ runStatus: tab.runStatus }).replace('stopped', ''),
      }))
    },
    activeKey() { return this.rows.find(tab => tab.active)?.key || '' },
  },
  watch: { activeKey: { flush: 'post', handler() { this.reveal() } } },
  mounted() {
    this.reveal()
    // 开文件栏、拖分隔线会把这一排变窄：当前那个跟着滚回来
    if (typeof ResizeObserver === 'undefined') return
    this._resized = new ResizeObserver(() => this.reveal())
    this._resized.observe(this.$refs.list)
  },
  beforeUnmount() {
    this._resized?.disconnect()
    this.stopDrag()
  },
  methods: {
    canClose(tab) { return !!tab.id || this.rows.length > 1 || this.closeLast },
    /** 放不下时整排横着滚：当前那个要看得见 */
    reveal() { this.$refs.list?.querySelector('.is-active')?.scrollIntoView({ inline: 'nearest', block: 'nearest' }) },
    onPick(tab) { if (!this._dragged && !tab.active) this.$emit('select', tab.id) },
    // ---- 拖标签：排次序、并进另一栏、在边上新开一栏。落在哪儿由页面上的 FirmTabDrop 认 ----
    onDown(event, tab) {
      this._dragged = false
      if (event.button !== 0 || event.pointerType === 'touch' || !tab.id) return // 触屏上横着划是滚动
      event.currentTarget.setPointerCapture(event.pointerId)
      this._press = { id: tab.id, title: tab.title, x: event.clientX, y: event.clientY, on: false }
    },
    onMove(event) {
      const press = this._press
      if (!press) return
      if (!event.buttons) return this.stopDrag()
      if (!press.on) {
        if (Math.hypot(event.clientX - press.x, event.clientY - press.y) < 5) return
        press.on = this._dragged = true
        window.addEventListener('keydown', this.onDragKey, true)
      }
      this.report('move', event)
    },
    onUp(event) {
      if (!this._press?.on) { this._press = null; return }
      this.report('move', event)
      this.report('end', event)
      this.stopDrag()
    },
    onDragKey(event) {
      if (event.key !== 'Escape') return
      event.preventDefault()
      event.stopPropagation()
      this.stopDrag()
    },
    report(phase, event) { this.$emit('drag-tab', { phase, id: this._press.id, title: this._press.title, x: event.clientX, y: event.clientY }) },
    stopDrag() {
      const press = this._press
      this._press = null
      window.removeEventListener('keydown', this.onDragKey, true)
      if (press?.on) this.$emit('drag-tab', { phase: 'cancel' })
    },
    onMiddle(event, tab) {
      if (event.button !== 1 || !this.canClose(tab)) return
      event.preventDefault()
      this.$emit('close', tab.id)
    },
    onKey(event) {
      const buttons = [...this.$refs.list.querySelectorAll('.firm-tab-main')]
      const at = buttons.indexOf(event.target)
      if (at < 0) return
      if (event.key === 'Delete' || event.key === 'Backspace') {
        event.preventDefault()
        if (this.canClose(this.rows[at])) this.$emit('close', this.rows[at].id)
        return
      }
      const ahead = getComputedStyle(this.$refs.list).direction === 'rtl' ? 'ArrowLeft' : 'ArrowRight'
      const last = buttons.length - 1
      const next = event.key === 'Home' ? 0 : event.key === 'End' ? last
        : event.key === 'ArrowLeft' || event.key === 'ArrowRight' ? (at + (event.key === ahead ? 1 : last)) % buttons.length : -1
      if (next < 0) return
      event.preventDefault()
      buttons[next].focus()
    },
  },
}
</script>

<style scoped>
.firm-tabs { flex: 1; display: flex; align-items: center; gap: 2px; min-width: 0; height: 28px; }
.firm-tabs-list { flex: 0 1 auto; display: flex; gap: 4px; min-width: 0; overflow-x: auto; overflow-y: hidden; scrollbar-width: none; }
.firm-tabs-list::-webkit-scrollbar { display: none; }
.firm-tab { position: relative; flex: 0 1 auto; width: max-content; min-width: 88px; max-width: 220px; height: 28px; border-radius: var(--awd-radius-md); color: var(--awd-text-2); transition: background var(--awd-motion-fast) ease; }
.firm-tab:hover { background: var(--awd-surface-2); color: var(--awd-text); }
.firm-tab.is-active { background: var(--awd-surface-3); color: var(--awd-text); }
.firm-tabs.is-aside .firm-tab.is-active { background: color-mix(in srgb, var(--awd-surface-3) 45%, transparent); color: var(--awd-text-2); }
.firm-tabs.is-aside .firm-tab-new { opacity: .6; }
.firm-tabs.is-aside .firm-tab-new:is(:hover, :focus-visible) { opacity: 1; }
.firm-tab-main, .firm-tab-close, .firm-tab-new { margin: 0; padding: 0; border: 0; background: transparent; color: inherit; font: inherit; line-height: normal; cursor: pointer; }
.firm-tab-main::after, .firm-tab-close::after, .firm-tab-new::after { display: none; }
.firm-tab-main { display: flex; align-items: center; gap: 6px; width: 100%; height: 100%; padding-inline: 10px 26px; box-sizing: border-box; border-radius: inherit; text-align: start; }
.firm-tab-title { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; font-size: var(--awd-panel-fs); }
.firm-tab.is-unread .firm-tab-title { font-weight: 600; }
.firm-tab-close { position: absolute; inset-inline-end: 6px; top: 6px; display: grid; place-items: center; width: 16px; height: 16px; border-radius: var(--awd-radius-sm); color: var(--awd-text-3); opacity: 0; }
.firm-tab:hover .firm-tab-close, .firm-tab.is-active .firm-tab-close, .firm-tab:focus-within .firm-tab-close { opacity: 1; }
.firm-tab-close:hover { background: var(--awd-border); color: var(--awd-text); }
.firm-tab-close svg { width: 12px; height: 12px; }
.firm-tab-new { flex: none; display: grid; place-items: center; width: 24px; height: 24px; border-radius: var(--awd-radius-sm); color: var(--awd-text-3); }
.firm-tab-new:hover { background: var(--awd-surface-2); color: var(--awd-text); }
.firm-tab-new svg { width: 15px; height: 15px; }
.firm-tab-main:focus-visible, .firm-tab-new:focus-visible { outline: var(--awd-focus-width) solid var(--awd-accent); outline-offset: -2px; }
.firm-tab-mark { flex: none; box-sizing: border-box; width: 7px; height: 7px; border-radius: 50%; background: var(--awd-accent); }
.firm-tab-mark.is-waiting { background: var(--awd-gold-line); }
.firm-tab-mark.is-error { background: var(--awd-danger); }
.firm-tab-mark.is-paused { background: transparent; border: 1.5px solid var(--awd-text-3); }
.firm-tab-mark.is-running { width: 11px; height: 11px; background: transparent; border: 1.5px solid var(--awd-border); border-top-color: var(--awd-accent); animation: firm-tab-spin .9s linear infinite; }
@keyframes firm-tab-spin { to { transform: rotate(360deg); } }
@media (prefers-reduced-motion: reduce) {
  .firm-tab { transition: none; }
  .firm-tab-mark.is-running { animation-duration: 3s; }
}
</style>
