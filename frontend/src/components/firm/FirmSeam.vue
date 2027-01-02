<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 两栏之间能拖的线：放在后一栏里，贴着它的起始边。拖动调宽，双击回到默认，方向键也能调。
     move 给的是沿阅读方向的位移：从右往左的语言里已经反过来。 -->
<template>
  <div
    class="firm-seam" :class="{ 'is-held': held }" role="separator" tabindex="0" aria-orientation="vertical"
    :aria-label="$t('workbench.resizePanel')" :title="$t('workbench.resizePanel')"
    @pointerdown="hold" @dblclick="$emit('reset')" @keydown="onKey"
  ></div>
</template>

<script>
const KEY_STEP = 16
export default {
  emits: ['start', 'move', 'end', 'reset'],
  data: () => ({ held: false }),
  beforeUnmount() { this._release?.() },
  methods: {
    direction() { return getComputedStyle(this.$el).direction === 'rtl' ? -1 : 1 },
    hold(event) {
      if (this.held || event.button) return
      event.preventDefault()
      const { pointerId, clientX, currentTarget: seam } = event
      const direction = this.direction()
      let frame = 0
      let at = clientX
      const apply = () => { frame = 0; this.$emit('move', (at - clientX) * direction) }
      const move = (next) => {
        if (next.pointerId !== pointerId) return
        // 在窗口外面松的手，回来时只剩一次没按着键的移动
        if (!next.buttons) return this._release()
        at = next.clientX
        if (!frame) frame = requestAnimationFrame(apply)
      }
      const up = (next) => {
        if (next.pointerId !== pointerId) return
        if (next.type === 'pointerup' && next.clientX !== at) {
          at = next.clientX
          if (!frame) apply()
        }
        this._release()
      }
      this._release = () => {
        this._release = null
        if (frame) { cancelAnimationFrame(frame); apply() }
        seam.removeEventListener('pointermove', move)
        seam.removeEventListener('pointerup', up)
        seam.removeEventListener('pointercancel', up)
        seam.removeEventListener('lostpointercapture', up)
        window.removeEventListener('blur', this._blur)
        this.held = false
        this.$emit('end')
      }
      this._blur = () => this._release?.()
      seam.setPointerCapture(pointerId)
      seam.addEventListener('pointermove', move)
      seam.addEventListener('pointerup', up)
      seam.addEventListener('pointercancel', up)
      seam.addEventListener('lostpointercapture', up)
      window.addEventListener('blur', this._blur)
      this.held = true
      this.$emit('start')
    },
    onKey(event) {
      const step = { ArrowLeft: -KEY_STEP, ArrowRight: KEY_STEP }[event.key]
      if (!step || this.held) return
      event.preventDefault()
      this.$emit('start')
      this.$emit('move', step * this.direction())
      this.$emit('end')
    },
  },
}
</script>

<style scoped>
.firm-seam { position: absolute; inset-block: 0; inset-inline-start: 0; z-index: 20; width: 7px; cursor: col-resize; touch-action: none; outline: none; }
.firm-seam::after { content: ''; position: absolute; inset-block: 0; inset-inline-start: 0; width: 2px; background: var(--awd-accent); opacity: 0; transition: opacity var(--awd-motion-fast) ease; }
.firm-seam:hover::after { opacity: .45; transition-delay: 120ms; }
.firm-seam.is-held::after, .firm-seam:focus-visible::after { opacity: 1; transition-delay: 0ms; }
</style>
