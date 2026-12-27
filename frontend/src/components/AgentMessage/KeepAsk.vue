<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 律师说了「以后都这样」，答完以后问一句要不要记（dev-board#2816 第二步）。不弹、不抢光标；不理它就没了。 -->
<template>
  <section class="keep" :class="{ 'is-saved': ask.state === 'saved' }" data-keep-ask role="group" :aria-label="$t('chat.keepTitle')">
    <p v-if="ask.state === 'saved'" class="keep-done" role="status">
      <svg class="keep-tick" viewBox="0 0 16 16" aria-hidden="true"><path d="M3.5 8.5 6.6 11.5 12.5 5" /></svg>
      <span>{{ $t(!ask.here ? 'chat.keepSaved' : ask.here === ask.count ? 'chat.keepSavedHere' : 'chat.keepSavedSome', { n: ask.count, here: ask.here }) }}</span>
      <component :is="'button'" type="button" class="keep-btn keep-link" @click="$emit('view', ask.saved[0])">{{ $t('chat.keepView') }}</component>
      <component :is="'button'" type="button" class="keep-btn keep-link" :disabled="ask.undoing" @click="$emit('undo')">{{ $t('chat.keepUndo') }}</component>
      <span v-if="ask.undoFailed" class="keep-error" role="alert">{{ $t('chat.keepFailed') }}</span>
    </p>
    <p v-else-if="ask.state === 'none'" class="keep-done" role="status">{{ $t('chat.keepNone') }}</p>
    <template v-else>
      <p class="keep-title">{{ $t('chat.keepTitle') }}</p>
      <ul class="keep-lines">
        <li v-for="(line, i) in ask.lines" :key="i" class="keep-line" :class="{ 'is-off': !line.on }">
          <component :is="'input'" type="checkbox" class="keep-box" :checked="line.on" :disabled="busy" :aria-label="line.text" @change="line.on = $event.target.checked" />
          <div class="keep-words">
            <component :is="'textarea'" class="keep-text" rows="1" maxlength="300" spellcheck="false" :value="line.text" :disabled="busy"
              :aria-label="line.text" @input="line.text = $event.target.value.replace(/\n/g, ' ')" @keydown.enter.prevent="$event.isComposing || $event.target.blur()" />
            <span v-if="line.fixed && (ask.all || allFixed)" class="keep-here">{{ $t('chat.keepOnlyHere') }}</span>
            <div v-else-if="ask.all && line.marked" class="keep-scope keep-scope-line" role="group" :aria-label="line.text">
              <component :is="'button'" v-for="here in [true, false]" :key="String(here)" type="button" class="keep-btn keep-choice" :class="{ 'is-on': line.here === here }"
                :aria-pressed="line.here === here ? 'true' : 'false'" :disabled="busy" @click="scope(line, here)">{{ $t(here ? 'chat.keepOnlyHere' : 'chat.keepAll') }}</component>
            </div>
          </div>
        </li>
      </ul>
      <div class="keep-foot">
        <div v-if="!allFixed" class="keep-scope" role="group">
          <component :is="'button'" v-for="all in [false, true]" :key="String(all)" type="button" class="keep-btn keep-choice" :class="{ 'is-on': ask.all === all }"
            :aria-pressed="ask.all === all ? 'true' : 'false'" :disabled="busy" @click="pick(all)">{{ $t(all ? 'chat.keepAll' : 'chat.keepHere') }}</component>
        </div>
        <span v-if="ask.state === 'failed'" class="keep-error" role="alert">{{ $t('chat.keepFailed') }}</span>
        <div class="keep-answer">
          <component :is="'button'" type="button" class="keep-btn keep-skip" :disabled="busy" @click="$emit('skip')">{{ $t('chat.keepSkip') }}</component>
          <component :is="'button'" type="button" class="keep-btn keep-save" :disabled="busy || !anyOn" @click="$emit('save')">{{ $t('chat.keepSave') }}</component>
        </div>
      </div>
    </template>
  </section>
</template>

<script setup>
import { computed } from 'vue'

const props = defineProps({
  /** 见 useKeepAsk 的 ask；行里的勾选、文字与范围直接改在它上面 */
  ask: { type: Object, required: true },
})
defineEmits(['save', 'skip', 'undo', 'view'])

const busy = computed(() => props.ask.state === 'saving')
const anyOn = computed(() => props.ask.lines.some((l) => l.on && l.text.trim()))
/** 每一条都带着本案的名称、日期或金额：没有范围可选 */
const allFixed = computed(() => props.ask.lines.every((l) => l.fixed))
/** 标成「只用在本案」的这一条，律师自己改。范围是照着眼前的字定的，之后再改字才要重新核对。 */
const scope = (line, here) => {
  line.here = here
  if (!here) line.asked = line.text.trim()
}
const pick = (all) => {
  // 一条能用到别处的都没有，却选了「所有案件」：说的就是这几条
  if (all && !props.ask.all && props.ask.lines.every((l) => l.here)) props.ask.lines.filter((l) => !l.fixed).forEach((l) => scope(l, false))
  props.ask.all = all
}
</script>

<style scoped>
/* uni 会把样式里的 button 改名，原生按钮只能按类名写 */
.keep {
  margin: 14px 0 2px;
  padding-top: 12px;
  border-top: 1px solid var(--awd-border-subtle);
  color: var(--awd-text);
  font-size: var(--awd-panel-fs);
  line-height: 1.55;
  animation: keep-in 180ms ease-out both;
}
@keyframes keep-in {
  from { opacity: 0; transform: translateY(4px); }
}
@media (prefers-reduced-motion: reduce) {
  .keep { animation: none; }
}
.keep-title { margin: 0 0 6px; font-weight: 600; }
.keep-lines { margin: 0; padding: 0; list-style: none; }
.keep-line { display: flex; align-items: flex-start; gap: 9px; padding: 3px 0; }
.keep-box {
  appearance: none;
  -webkit-appearance: none;
  display: grid;
  place-content: center;
  flex-shrink: 0;
  width: 15px;
  height: 15px;
  margin: 2px 0 0;
  border: 1px solid var(--awd-border-strong);
  border-radius: 4px;
  background: transparent;
  cursor: pointer;
  transition: background-color 0.12s ease, border-color 0.12s ease;
}
.keep-box:checked {
  border-color: var(--awd-accent);
  background-color: var(--awd-accent);
}
.keep-box:checked::after {
  content: '';
  width: 4px;
  height: 7px;
  margin-bottom: 2px;
  border: solid var(--awd-text-on-accent);
  border-width: 0 1.6px 1.6px 0;
  transform: rotate(42deg);
}
.keep-words { flex: 1; min-width: 0; }
.keep-text {
  display: block;
  width: 100%;
  box-sizing: border-box;
  margin: 0;
  padding: 0 0 1px;
  border: 0;
  border-bottom: 1px solid transparent;
  border-radius: 0;
  outline: none;
  resize: none;
  field-sizing: content; /* 高度跟着字走，侧栏收着、拉窄时也对 */
  overflow: hidden;
  background: transparent;
  color: inherit;
  font: inherit;
  line-height: inherit;
}
.keep-text:hover:not(:disabled) { border-bottom-color: var(--awd-border); }
.keep-text:focus { border-bottom-color: var(--awd-accent); }
.is-off .keep-text { color: var(--awd-text-3); }
.keep-here { display: block; color: var(--awd-text-2); font-size: var(--awd-panel-fs-meta); }
.keep-foot { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; margin-top: 8px; }
.keep-answer { display: flex; align-items: center; gap: 8px; margin-inline-start: auto; }
.keep-btn {
  appearance: none;
  -webkit-appearance: none;
  margin: 0;
  font: inherit;
  line-height: 1.4;
  cursor: pointer;
}
.keep-btn:disabled { cursor: default; opacity: 0.55; }
.keep-btn:focus-visible, .keep-box:focus-visible { outline: 2px solid var(--awd-accent); outline-offset: 2px; }
.keep-scope { display: inline-flex; padding: 2px; border-radius: var(--awd-radius-md); background: var(--awd-surface-3); }
.keep-scope-line { margin: 2px 0 4px; font-size: var(--awd-panel-fs-meta); }
.keep-choice {
  padding: 3px 10px;
  border: 0;
  border-radius: calc(var(--awd-radius-md) - 2px);
  background: transparent;
  color: var(--awd-text-2);
}
.keep-choice.is-on { background: var(--awd-surface); color: var(--awd-text); box-shadow: var(--awd-shadow-sm); }
.keep-skip { padding: 5px 10px; border: 0; background: transparent; color: var(--awd-text-2); }
.keep-skip:hover:not(:disabled) { color: var(--awd-text); }
.keep-save {
  padding: 5px 14px;
  border: 1px solid var(--awd-accent);
  border-radius: var(--awd-radius-md);
  background: var(--awd-accent);
  color: var(--awd-text-on-accent);
}
.keep-save:hover:not(:disabled) { background: var(--awd-accent-hover); border-color: var(--awd-accent-hover); }
.keep-done { display: flex; margin: 0; flex-wrap: wrap; align-items: center; gap: 4px 12px; color: var(--awd-text-2); }
.keep-tick { width: 14px; height: 14px; margin-inline-end: -6px; fill: none; stroke: var(--awd-accent-text); stroke-width: 1.8; stroke-linecap: round; stroke-linejoin: round; }
.keep-link { padding: 0; border: 0; background: transparent; color: var(--awd-accent-text); }
.keep-link:hover:not(:disabled) { text-decoration: underline; }
.keep-error { color: var(--awd-danger-text); }
</style>
