<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!--
  单行文件名：放不下时省略中间，扩展名和末尾几个字始终看得见。title / 可访问名由外层给。
  宽度由 ::before 里那份看不见的全名撑开（放不下就是可用的全部宽度），显示的那一份按它算出来，
  所以算出来的字变短不会反过来改变宽度。只在 ResizeObserver 回调里读尺寸与字体：那时布局刚算完、还没绘制，
  既不强制整页重排，也不会先闪全名；放得下的名字连字宽都不用量。
-->
<template>
  <span class="file-name-text" dir="ltr" :data-name="name"><span class="file-name-shown">{{ shown }}</span></span>
</template>

<script>
import { elideMiddle } from '@/components/project-home/overviewNext.js'

let canvas = null

export default {
  name: 'FileNameText',
  props: {
    name: { type: String, default: '' },
  },
  data() {
    return { shown: this.name }
  },
  watch: {
    // 可用宽度没变时 ResizeObserver 不回调（两个名字都放不下），自己重算
    name() {
      this.fit()
    },
  },
  created() {
    this.width = 0
    this.font = null
    this.observer = null
  },
  mounted() {
    if (typeof ResizeObserver === 'undefined') return
    this.observer = new ResizeObserver((entries) => {
      this.width = entries[entries.length - 1].contentRect.width
      const el = this.$el
      if (el.scrollWidth <= el.clientWidth) {
        this.shown = this.name
        return
      }
      this.font = getComputedStyle(el).font
      this.fit()
    })
    this.observer.observe(this.$el)
  },
  beforeUnmount() {
    if (this.observer) this.observer.disconnect()
  },
  methods: {
    fit() {
      // 还没量过，或一直放得下：交给布局之后的回调
      if (!this.width || this.font === null) {
        this.shown = this.name
        return
      }
      canvas = canvas || document.createElement('canvas').getContext('2d')
      canvas.font = this.font
      const measure = (text) => canvas.measureText(text).width
      // 画布与排版的字宽会差零点几像素：刚好放得下的不省略，要省略时留 1px 不顶到边
      this.shown = measure(this.name) <= this.width + 1 ? this.name : elideMiddle(this.name, this.width - 1, measure)
    },
  },
}
</script>

<style scoped>
.file-name-text {
  position: relative;
  display: inline-block;
  min-width: 0;
  max-width: 100%;
  overflow: hidden;
  direction: ltr;
  unicode-bidi: isolate;
  white-space: pre;
}

.file-name-text::before {
  content: attr(data-name);
  display: block;
  visibility: hidden;
}

/* 量不出来的环境（没有 ResizeObserver）退回末尾省略 */
.file-name-shown {
  position: absolute;
  inset: 0;
  overflow: hidden;
  text-overflow: ellipsis;
}
</style>
