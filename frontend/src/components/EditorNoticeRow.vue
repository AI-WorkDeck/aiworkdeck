<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- The one row between the toolbar and the document: save state at the end, every notice at the start.
     Its height never changes, whatever comes, goes or wraps: a click whose press and release saw the document at two
     heights is a drag selection, and the next typed letter replaces what it selected. What does not fit opens over
     the document only when asked for, and closes once the user is back in the document, so it never hides the caret. -->
<template>
  <view class="enr" :class="{ 'is-empty': !count }">
    <component :is="'button'" v-if="count || detail" type="button" class="enr-toggle" :aria-expanded="open ? 'true' : 'false'" @click="toggle">
      {{ $t(open ? 'workbench.shellStart.hideDetails' : 'workbench.shellStart.details') }}{{ count > 1 ? ' (' + count + ')' : '' }}
    </component>
    <view class="enr-body" :class="open ? 'is-panel' : 'is-line'">
      <text v-if="open && detail" class="enr-detail" user-select>{{ detail }}</text>
      <slot></slot>
    </view>
    <view class="enr-state" :class="{ 'beside-notices': count }"><slot name="state"></slot></view>
  </view>
</template>

<script>
const DOUBLE_CLICK_MS = 500

export default {
  name: 'EditorNoticeRow',
  emits: ['return-focus'],
  provide() { return { editorNotices: this } },
  // count: notices there are now; detail: the save state when the row is too narrow for it
  data: () => ({ open: false, count: 0, detail: '' }),
  watch: {
    count: 'closeWhenEmpty',
    detail: 'closeWhenEmpty',
  },
  mounted() {
    const body = this.$el.querySelector('.enr-body')
    this._mutations = new MutationObserver(() => this.measure())
    this._mutations.observe(this.$el, { childList: true, subtree: true, characterData: true })
    this._sizes = new ResizeObserver(() => this.measure())
    this._sizes.observe(this.$el)
    // the keyboard reached a button the single line has no room for
    body.addEventListener('focusin', event => {
      const row = this.$el.getBoundingClientRect(), at = event.target.getBoundingClientRect()
      if (!this.open && (at.top >= row.bottom || at.right > row.right)) this.show()
    })
    // native listeners: uni's template events carry no DOM target
    document.addEventListener('mousedown', this.onMouseDown, true)
    document.addEventListener('mouseup', this.onMouseUp, true)
    this.measure()
  },
  beforeUnmount() {
    document.removeEventListener('mousedown', this.onMouseDown, true)
    document.removeEventListener('mouseup', this.onMouseUp, true)
    clearTimeout(this._returnFocus)
    this._mutations?.disconnect()
    this._sizes?.disconnect()
    clearTimeout(this._release)
  },
  methods: {
    measure() {
      const body = this.$el.querySelector('.enr-body'), label = this.$el.querySelector('.libre-save-label')
      // the recovery bar lists one notice per row
      this.count = [...body.querySelectorAll('.enr-body > :not(.enr-detail, .office-recovery), .office-recovery > *')].filter(el => el.offsetHeight).length
      this.detail = label && label.scrollWidth > label.clientWidth + 1 ? label.textContent : ''
    },
    closeWhenEmpty() { if (!this._pressed && !this.count && !this.detail) this.open = false },
    onMouseDown(event) {
      clearTimeout(this._returnFocus) // pressed somewhere else before the keyboard went back: it stays there
      this._returnFocus = null
      this._clicking = event.button === 0 && this.$el.contains(event.target) && !event.target.closest('input, textarea')
    },
    /** A button pressed with the mouse took the keyboard, and what was typed next went nowhere: typing goes on in the
     *  document. Reached with Tab it keeps the keyboard, and so does text selected here to be copied. */
    onMouseUp() {
      if (!this._clicking) return
      this._clicking = false
      const selection = getSelection(), active = document.activeElement
      if (!selection.isCollapsed && this.$el.contains(selection.anchorNode)) return
      if (this.$el.contains(active)) active.blur() // before its click: a dialog that opens then does not come back to it
      this._returnFocus = setTimeout(() => { this._returnFocus = null; this.$emit('return-focus') }, 0) // after the click did its work
    },
    /** On a busy page the next keys arrive before the document has the keyboard: the editor takes them for the document. */
    isReturningFocus() { return !!this._returnFocus },
    /** Asked for by hand: an earlier click in the document that is still waiting for its second half no longer closes it. */
    toggle() {
      clearTimeout(this._release)
      this._pressed = this._showAfter = false
      this.open = !this.open
    },
    /** A notice was asked for in full. Not while the mouse is down in the document, or between two clicks. */
    show() {
      if (this._pressed) this._showAfter = true
      else this.open = true
    },
    /** What the editor page reports of the user's own mouse and keyboard. */
    documentInput(msg) {
      if (msg.type === 'user-input' && msg.edit) this.open = false
      if (msg.type !== 'pointer') return
      clearTimeout(this._release)
      if (msg.down) { this._pressed = true; return }
      this._release = setTimeout(() => {
        this.open = !!this._showAfter
        this._pressed = this._showAfter = false
      }, DOUBLE_CLICK_MS)
    },
  },
}
</script>

<style scoped>
.enr { position: relative; display: flex; align-items: center; flex: none; box-sizing: border-box; height: 28px; width: 100%;
  background: var(--awd-bg); border-bottom: 1px solid var(--awd-border-subtle); color: var(--awd-text); font-size: 12px; }
/* Nothing to say: no line between the toolbar and this row, so that it reads as the toolbar's own lower edge. Painted
   over the toolbar's border, which keeps its place. */
.etb-wrap + .enr.is-empty::before { content: ''; position: absolute; top: -1px; inset-inline: 0; height: 1px; background: var(--awd-bg); pointer-events: none; }
.enr-toggle { flex: none; margin: 0; margin-inline-start: 8px; padding: 0 6px; max-width: 120px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap;
  border: 1px solid var(--awd-border); border-radius: var(--awd-radius-sm, 4px); background: var(--awd-surface); color: var(--awd-accent-text); font: inherit; line-height: 18px; cursor: pointer; }
.enr-toggle:hover { background: var(--awd-surface-2); }
.enr-toggle:focus-visible { outline: var(--awd-focus-width, 2px) solid var(--awd-accent); outline-offset: 1px; }
/* Not narrower for the toggle being there: otherwise showing it could be what makes the text not fit. */
.enr-state { flex: 0 1 auto; min-width: 0; max-width: calc(100% - 130px); margin-inline-start: auto; }
.enr-state.beside-notices { max-width: 40%; }

.enr .enr-body.is-line { display: flex; flex-direction: column; flex: 1 1 0; min-width: 0; height: 27px; overflow: clip; white-space: nowrap; }
.enr .enr-body.is-line > :deep(*) { flex: none; box-sizing: border-box; width: 100%; height: 27px; min-height: 0; padding-block: 0; border: 0; background: transparent; flex-wrap: nowrap; overflow: clip; }
.enr .enr-body.is-line :deep(.office-recovery-row),
.enr .enr-body.is-line :deep(.prb-main),
.enr .enr-body.is-line :deep(.esb-main) { height: 27px; padding-block: 0; flex-wrap: nowrap; }
.enr .enr-body.is-line > :deep(.libre-not-applied) { align-items: center; }
.enr .enr-body.is-line :deep(.libre-not-applied-text) { flex-direction: row; gap: 8px; overflow: hidden; }
.enr .enr-body.is-line :deep(.libre-not-applied-title) { flex: none; max-width: 60%; }
.enr .enr-body.is-line :deep(.libre-not-applied-reason ~ .libre-not-applied-reason) { display: none; }
.enr .enr-body.is-line > :deep(.office-recovery) { display: flex; flex-direction: column; }
.enr .enr-body.is-line :deep(.office-recovery > *) { flex: none; }
/* words that were not saved come before an older copy that was kept */
.enr .enr-body.is-line :deep(.office-input-recovery) { order: -1; height: 27px; padding-block: 0; }
.enr .enr-body.is-line :deep(text) { min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.enr .enr-body.is-line :deep(button) { flex: none; line-height: 20px; font-size: 12px; white-space: nowrap; }
/* real buttons with a frame of their own: the whole frame fits in the line */
.enr .enr-body.is-line :deep(.office-recovery-btn),
.enr .enr-body.is-line :deep(.libre-office-loss button) { box-sizing: border-box; height: 21px; padding-block: 0; line-height: 19px; font-size: 12px; }
.enr .enr-body.is-line :deep(.office-recovery > .office-recovery-btn) { align-self: flex-start; margin-block: 3px; }
.enr .enr-body.is-line :deep(.libre-open-notice-text) { display: block; height: 27px; line-height: 27px; overflow: hidden; }
.enr .enr-body.is-line :deep(.libre-loss-detail) { display: none; }
/* "the editor is not responding" shares the line with one other notice; where two do not fit, and for the third, the line wraps
   out of sight, so the first is never squeezed (the state at the end of the row still says "not responding") */
.enr .enr-body.is-line:has(> .libre-engine-silent) { flex-flow: row wrap; align-content: flex-start; }
.enr .enr-body.is-line:has(> .libre-engine-silent) > :deep(*) { flex: 1 1 50%; width: auto; min-width: min(260px, 100%); }
/* the one the single line shows when there are several: first what was just typed and is not in the file */
.enr .enr-body :deep(.libre-not-applied) { order: -4; }
.enr .enr-body :deep(.libre-disk-conflict), .enr .enr-body :deep(.libre-text-loss) { order: -3; }
.enr .enr-body :deep(.libre-office-loss) { order: -2; }
.enr .enr-body :deep(.libre-input-error) { order: -1; }
.enr .enr-body :deep(.libre-engine-silent) { order: -3; } /* after .libre-input-error, which it also is; before the two above, which come later in the editor */
.enr .enr-body :deep(.libre-author-prompt) { order: 1; }

/* above the review overview (30) and the canvas notices (28), below the toolbar's own menus (40) */
.enr .enr-body.is-panel { position: absolute; top: 100%; inset-inline: 0; z-index: 32; display: flex; flex-direction: column; box-sizing: border-box;
  max-height: min(320px, 50vh); overflow-y: auto; background: var(--awd-surface); border-bottom: 1px solid var(--awd-border); box-shadow: var(--awd-shadow-md); }
.enr .enr-body.is-panel > :deep(*) { flex: none; }
.enr-detail { display: block; padding: 6px 12px; line-height: 1.5; overflow-wrap: anywhere; }
</style>
