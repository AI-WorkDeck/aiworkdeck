<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 选头像（dev-board#2588）：五个色调加一个字。设定页与新建表单共用。v-model = 'tone:字'。 -->
<template>
  <div class="ast-picker">
    <div class="ast-tones" role="radiogroup" :aria-label="$t('assistants.profile.avatar')" @keydown="onKey">
      <component :is="'button'" v-for="tone in tones" :key="tone" type="button" class="ast-tone" role="radio" :data-tone="tone"
        :class="{ 'is-on': tone === look.tone }" :aria-checked="tone === look.tone ? 'true' : 'false'" :tabindex="tone === look.tone ? 0 : -1"
        :title="$t('assistants.profile.tone.' + tone)" :aria-label="$t('assistants.profile.tone.' + tone)" @click="pick({ tone })">
        <AssistantAvatar :avatar="tone + ':' + (look.glyph || sample)" large />
      </component>
    </div>
    <component :is="'input'" class="ast-glyph" type="text" maxlength="8" :value="look.glyph" :aria-label="$t('assistants.profile.glyph')" :title="$t('assistants.profile.glyph')"
      @input="onGlyph" @compositionend="onGlyph" />
  </div>
</template>

<script>
import AssistantAvatar from './AssistantAvatar.vue'
import { AVATAR_TONES, firstGlyph, parseAvatar, formatAvatar } from '@/utils/assistantAvatar.js'

export default {
  name: 'AssistantAvatarPicker',
  components: { AssistantAvatar },
  props: { modelValue: { type: String, default: '' }, name: { type: String, default: '' } },
  emits: ['update:modelValue'],
  data: () => ({ tones: AVATAR_TONES }),
  computed: {
    look() { return parseAvatar(this.modelValue, this.name) },
    // 还没写名字时圆里也有字，看得出头像是什么样
    sample() { return firstGlyph(this.$t('assistants.title')) },
  },
  methods: {
    pick(change) { this.$emit('update:modelValue', formatAvatar({ ...this.look, ...change })) },
    // 只留一个字：在已有的字后面接着打，就换成新打的那个。输入法选字过程中不动它。
    onGlyph(event) {
      if (event.isComposing) return
      const glyph = [...event.target.value.trim()].pop()
      if (!glyph) return
      this.pick({ glyph })
      event.target.value = parseAvatar('pine:' + glyph).glyph
    },
    onKey(event) {
      const step = { ArrowRight: 1, ArrowDown: 1, ArrowLeft: -1, ArrowUp: -1 }[event.key]
      if (!step) return
      event.preventDefault()
      const next = (this.tones.indexOf(this.look.tone) + step + this.tones.length) % this.tones.length
      this.pick({ tone: this.tones[next] })
      event.currentTarget.querySelectorAll('.ast-tone')[next].focus()
    },
  },
}
</script>

<style scoped>
.ast-picker { display: flex; align-items: center; flex-wrap: wrap; gap: 12px; }
/* 圆的外沿对齐左边线，选中的圈伸出去 */
.ast-tones { display: flex; gap: 4px; margin-inline-start: -4px; }
.ast-tone { display: grid; place-items: center; margin: 0; padding: 3px; border: 1px solid transparent; border-radius: 50%; background: transparent; line-height: 1; cursor: pointer; transition: border-color var(--awd-motion-fast) ease; }
.ast-tone::after { border: 0; }
.ast-tone:hover { border-color: var(--awd-border); }
.ast-tone.is-on { border-color: var(--awd-accent-text); }
.ast-tone:focus-visible { outline: var(--awd-focus-width) solid var(--awd-accent-text); outline-offset: 1px; }
.ast-glyph { box-sizing: border-box; width: 44px; height: var(--awd-control-height); padding: 0 6px; border: 1px solid var(--awd-border); border-radius: var(--awd-radius-md); background: var(--awd-surface); color: var(--awd-text); font: inherit; text-align: center; }
.ast-glyph:focus { outline: none; border-color: var(--awd-accent); }
</style>
