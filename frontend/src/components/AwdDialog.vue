<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!--
  应用内对话框视图（dev-board#849，视觉定稿见设计稿 v2 的「对话框」一节）。
  两种形态：kind='modal' 确认框（接管 uni.showModal）、kind='sheet' 选项表
  （接管 uni.showActionSheet）。由 AwdDialogHost 渲染，不直接使用——业务代码调
  utils/dialog.js 的 showDialog / showSheet，或照旧调 uni.showModal。

  **标签选择不是风格问题**（同 FeedbackWidget.vue 的说明）：uni 的 H5 编译器会把模板里的
  button / input 改写成 uni 内置组件，而本组件挂在页面树之外的独立 app 上，那些组件
  在这里根本不存在。所以按钮与输入框一律写成 `<component :is="'button'">`，
  绕开标签名映射拿到真原生元素（要原生 button 的焦点与可访问性语义）。

  键位（语义见 utils/dialogCore.js 的 resolveDialogKey）：Esc 取消；Enter 按下焦点所在
  的按钮，焦点不在按钮上时等于确认；Tab 在对话框内循环。监听挂在 window 捕获段并
  截停这三个键，免得工作台自己的快捷键（document 捕获段）先把它吃掉。
-->
<template>
  <div class="awd-dlg-mask awd-scrim" :class="{ 'awd-dlg-mask--clear': clearBackdrop }" @mousedown="onMaskDown">
    <div
      ref="panel"
      class="awd-dlg"
      :class="{ 'awd-dlg--sheet': kind === 'sheet' }"
      role="dialog"
      aria-modal="true"
      tabindex="-1"
      :aria-labelledby="labelId"
      :aria-describedby="describedBy"
    >
      <template v-if="kind === 'sheet'">
        <div v-if="title" :id="titleId" class="awd-dlg__head awd-dlg__title">{{ title }}</div>
        <div class="awd-dlg__list">
          <component
            :is="'button'"
            v-for="(item, i) in itemList"
            :key="i"
            type="button"
            class="awd-dlg__item"
            :style="itemColor ? { color: itemColor } : null"
            @click="pick(i)"
          >{{ item }}</component>
        </div>
        <div class="awd-dlg__actions">
          <component
            :is="'button'"
            ref="cancelBtn"
            type="button"
            class="awd-dlg__btn awd-dlg__btn--ghost awd-dlg__cancel"
            @click="cancel"
          >{{ cancelText }}</component>
        </div>
      </template>

      <template v-else>
        <div v-if="title || danger" class="awd-dlg__head">
          <span v-if="danger" class="awd-dlg__icon" aria-hidden="true">!</span>
          <div v-if="title" :id="titleId" class="awd-dlg__title">{{ title }}</div>
        </div>
        <component
          :is="'input'"
          v-if="editable"
          ref="input"
          type="text"
          class="awd-dlg__input"
          :value="draft"
          :placeholder="placeholderText"
          :aria-labelledby="title ? titleId : null"
          @input="draft = $event.target.value"
        />
        <div v-else-if="content" :id="bodyId" class="awd-dlg__body">{{ content }}</div>
        <!-- 需要用户主动勾选才能确认的告知（如录音转写告知）：绝不预勾选 -->
        <component :is="'label'" v-if="checkLabel && !editable" class="awd-dlg__check">
          <component
            :is="'input'"
            ref="check"
            type="checkbox"
            class="awd-dlg__check-box"
            :checked="checked"
            @change="checked = $event.target.checked"
          />
          <span class="awd-dlg__check-label">{{ checkLabel }}</span>
        </component>
        <!-- 可选的附带动作（如「同时从客户案件库移除」）：不挡确认，按调用方给的初值勾选 -->
        <component :is="'label'" v-if="optionLabel && !editable" class="awd-dlg__check awd-dlg__option">
          <component
            :is="'input'"
            type="checkbox"
            class="awd-dlg__check-box"
            :checked="optionOn"
            :aria-describedby="showOptionUncheckedHint ? optionHintId : null"
            @change="optionOn = $event.target.checked"
          />
          <span class="awd-dlg__check-label">{{ optionLabel }}</span>
        </component>
        <div
          v-if="showOptionUncheckedHint"
          :id="optionHintId"
          class="awd-dlg__option-hint"
          role="status"
        >{{ optionUncheckedHint }}</div>
        <div class="awd-dlg__actions">
          <component
            :is="'button'"
            v-if="showCancel"
            ref="cancelBtn"
            type="button"
            class="awd-dlg__btn awd-dlg__btn--ghost awd-dlg__cancel"
            @click="cancel"
          >{{ cancelText }}</component>
          <component
            :is="'button'"
            v-if="secondaryText && !editable"
            ref="secondaryBtn"
            type="button"
            class="awd-dlg__btn awd-dlg__btn--ghost awd-dlg__secondary"
            @click="secondary"
          >{{ secondaryText }}</component>
          <component
            :is="'button'"
            ref="confirmBtn"
            type="button"
            class="awd-dlg__btn awd-dlg__confirm"
            :class="danger ? 'awd-dlg__btn--danger' : 'awd-dlg__btn--primary'"
            :disabled="needsCheck && !checked"
            @click="confirm"
          >{{ confirmText }}</component>
        </div>
      </template>
    </div>
  </div>
</template>

<script>
import { resolveDialogKey } from '@/utils/dialogCore.js'

let uid = 0

export default {
  name: 'AwdDialog',
  props: {
    kind: { type: String, default: 'modal' },
    title: { type: String, default: '' },
    content: { type: String, default: '' },
    showCancel: { type: Boolean, default: true },
    confirmText: { type: String, default: '' },
    cancelText: { type: String, default: '' },
    danger: { type: Boolean, default: false },
    editable: { type: Boolean, default: false },
    placeholderText: { type: String, default: '' },
    // 非空时多一个勾选项，勾上才能确认（不预勾选）
    checkLabel: { type: String, default: '' },
    // 非空时多一个可选勾选项，结果里带 option（不影响能否确认）；未勾选时按需显示 optionUncheckedHint
    optionLabel: { type: String, default: '' },
    optionChecked: { type: Boolean, default: false },
    optionUncheckedHint: { type: String, default: '' },
    // 非空时多一个次要按钮（与取消同级的描边按钮），结果里带 secondary
    secondaryText: { type: String, default: '' },
    // 遮罩只压暗、不模糊背景
    clearBackdrop: { type: Boolean, default: false },
    itemList: { type: Array, default: () => [] },
    itemColor: { type: String, default: '' },
  },
  emits: ['close'],
  data() {
    uid += 1
    return {
      // 与 uni 一致：editable 时输入框的初值就是 content
      draft: this.editable ? this.content : '',
      titleId: 'awd-dlg-title-' + uid,
      bodyId: 'awd-dlg-body-' + uid,
      optionHintId: 'awd-dlg-option-hint-' + uid,
      closed: false,
      restoreFocusTo: null,
      checked: false,
      optionOn: this.optionChecked,
    }
  },
  computed: {
    needsCheck() {
      return this.kind === 'modal' && !this.editable && !!this.checkLabel
    },
    showOptionUncheckedHint() {
      return this.kind === 'modal' && !!this.optionLabel && !this.editable && !!this.optionUncheckedHint && !this.optionOn
    },
    labelId() {
      if (this.title) return this.titleId
      if (this.kind === 'modal' && this.content && !this.editable) return this.bodyId
      return null
    },
    describedBy() {
      const ids = []
      if (this.kind === 'modal' && this.content && !this.editable && this.title) ids.push(this.bodyId)
      if (this.showOptionUncheckedHint) ids.push(this.optionHintId)
      return ids.length ? ids.join(' ') : null
    },
  },
  mounted() {
    try { this.restoreFocusTo = document.activeElement } catch (e) { /* ignore */ }
    window.addEventListener('keydown', this.onKeydown, true)
    document.addEventListener('focusin', this.onFocusIn, true)
    this.$nextTick(() => this.focusInitial())
  },
  beforeUnmount() {
    window.removeEventListener('keydown', this.onKeydown, true)
    document.removeEventListener('focusin', this.onFocusIn, true)
    const prev = this.restoreFocusTo
    // 队列里下一个对话框会自己抢焦点；这里只在它是最后一个时把焦点还回去
    setTimeout(() => {
      try {
        const active = document.activeElement
        const stillInDialog = active && active.closest && active.closest('.awd-dlg-mask')
        // A newly opened menu/dialog may already own focus while this one closes.
        if (!stillInDialog && (!active || active === document.body) && prev && prev.isConnected && typeof prev.focus === 'function') prev.focus()
      } catch (e) { /* ignore */ }
    }, 0)
  },
  methods: {
    el(ref) {
      const r = this.$refs[ref]
      return (r && r.$el) || r || null
    },
    focusInitial() {
      let target = null
      if (this.kind === 'sheet') {
        target = this.$refs.panel && this.$refs.panel.querySelector('.awd-dlg__item')
      } else if (this.editable) {
        target = this.el('input')
      } else if (this.needsCheck) {
        target = this.el('check')
      } else if (this.danger && this.showCancel) {
        // 危险动作默认落在「取消」上：回车按的是焦点所在的按钮，不会误触确认
        target = this.el('cancelBtn')
      } else {
        target = this.el('confirmBtn')
      }
      target = target || this.$refs.panel
      try {
        target.focus()
        if (this.editable && target.select) target.select()
      } catch (e) { /* ignore */ }
    },
    focusables() {
      const panel = this.$refs.panel
      if (!panel) return []
      return [...panel.querySelectorAll('button, input')].filter((n) => !n.disabled)
    },
    onKeydown(e) {
      if (this.closed) return
      const panel = this.$refs.panel
      const active = document.activeElement
      const focusOnButton = !!(active && active.tagName === 'BUTTON' && panel && panel.contains(active))
      const action = resolveDialogKey({
        key: e.key,
        isComposing: e.isComposing || e.keyCode === 229,
        kind: this.kind,
        focusOnButton,
      })
      if (!action) return
      e.preventDefault()
      e.stopPropagation()
      if (action === 'cancel') this.cancel()
      else if (action === 'confirm') this.confirm()
      else if (action === 'activate') active.click()
      else if (action === 'trap') this.cycleFocus(e.shiftKey)
    },
    cycleFocus(backward) {
      const list = this.focusables()
      if (!list.length) return
      const i = list.indexOf(document.activeElement)
      const next = backward
        ? list[(i <= 0 ? list.length : i) - 1]
        : list[(i + 1) % list.length]
      try { next.focus() } catch (e) { /* ignore */ }
    },
    onFocusIn(e) {
      // 焦点困在对话框内：点到遮罩外、或别处代码抢焦点，都拉回来
      const panel = this.$refs.panel
      if (!panel || this.closed) return
      if (e.target && panel.contains(e.target)) return
      this.$nextTick(() => this.focusInitial())
    },
    onMaskDown(e) {
      if (e.target !== e.currentTarget) return
      // 点遮罩不抢走焦点；选项表点遮罩 = 取消（与 uni 原生一致），确认框不响应
      e.preventDefault()
      if (this.kind === 'sheet') this.cancel()
    },
    finish(result) {
      if (this.closed) return
      this.closed = true
      this.$emit('close', result)
    },
    confirm() {
      if (this.needsCheck && !this.checked) return
      this.finish({ confirm: true, cancel: false, content: this.draft, option: this.optionOn })
    },
    secondary() {
      this.finish({ confirm: false, cancel: false, secondary: true })
    },
    cancel() {
      this.finish(this.kind === 'sheet' ? { tapIndex: -1 } : { confirm: false, cancel: true })
    },
    pick(i) {
      this.finish({ tapIndex: i })
    },
  },
}
</script>

<style>
/* 不 scoped：宿主是独立 app，类名全部带 awd-dlg 前缀，不会与页面冲突。
   颜色一律取 App.vue 的 --awd-* 令牌，深色主题由 html[data-theme='dark'] 那一套自动接管。
   z-index 10000 高于全仓自绘弹窗遮罩（.awd-mask 等 9999），所以在别的弹窗里再弹确认框
   也不会被压在底下；uni-toast 在 App.vue 里是 10001，仍能浮在对话框之上。 */
.awd-dlg-mask {
  position: fixed;
  inset: 0;
  z-index: 10000;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: var(--awd-space-4);
  box-sizing: border-box;
  background: var(--awd-overlay);
  -webkit-backdrop-filter: blur(var(--awd-blur-dialog));
  backdrop-filter: blur(var(--awd-blur-dialog));
  font-family: var(--awd-font-sans);
  animation: awd-dlg-fade var(--awd-motion-fast) ease-out;
}
/* 底下有还要看得清的内容时（插件 iframe 里的提示，宿主没法把它提到遮罩之上）只压暗不模糊 */
.awd-dlg-mask--clear {
  -webkit-backdrop-filter: none;
  backdrop-filter: none;
}

.awd-dlg {
  position: relative;
  width: 440px;
  max-width: calc(100vw - var(--awd-space-8));
  max-height: calc(100vh - var(--awd-space-8));
  overflow-y: auto;
  box-sizing: border-box;
  padding: var(--awd-space-5) var(--awd-space-6);
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-lg, var(--awd-radius-dialog));
  background: var(--awd-surface);
  color: var(--awd-text);
  box-shadow: var(--awd-shadow-lg), var(--awd-specular);
  text-align: left;
  outline: none;
  animation: awd-dlg-in var(--awd-motion-fast) cubic-bezier(0.2, 0.8, 0.2, 1);
}
html[data-theme='dark'] .awd-dlg {
  box-shadow: var(--awd-shadow-lg), var(--awd-specular);
}

.awd-dlg__head {
  display: flex;
  align-items: center;
  gap: var(--awd-space-2);
  margin: 0 0 var(--awd-space-2);
}

.awd-dlg__title {
  font: 600 var(--awd-font-size-title)/var(--awd-line-height-ui) var(--awd-font-sans); /* D16 */
  letter-spacing: -0.01em;
  color: var(--awd-text);
  word-break: break-word;
}

.awd-dlg__icon {
  flex: none;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: var(--awd-space-6);
  height: var(--awd-space-6);
  border-radius: 50%;
  background: var(--awd-danger-soft);
  color: var(--awd-danger);
  font: 700 var(--awd-font-size-body)/1 var(--awd-font-sans);
}

.awd-dlg__body {
  margin: 0;
  font: 400 var(--awd-font-size-body)/1.65 var(--awd-font-sans);
  color: var(--awd-text-2);
  white-space: pre-wrap;
  word-break: break-word;
}

.awd-dlg__check {
  display: flex;
  align-items: flex-start;
  gap: var(--awd-space-2);
  margin: var(--awd-space-3) 0 0;
  font: 500 var(--awd-font-size-body)/1.5 var(--awd-font-sans);
  color: var(--awd-text);
  cursor: pointer;
}
.awd-dlg__check-box {
  flex: none;
  margin: 3px 0 0;
  accent-color: var(--awd-accent);
}
.awd-dlg__check-box:focus-visible {
  outline: var(--awd-focus-width) solid var(--awd-accent);
  outline-offset: var(--awd-focus-offset);
}
.awd-dlg__option-hint {
  margin: var(--awd-space-2) 0 0;
  padding: var(--awd-space-2) var(--awd-space-3);
  border-inline-start: 2px solid var(--awd-warning);
  border-radius: var(--awd-radius-sm);
  background: var(--awd-warning-soft);
  color: var(--awd-warning-text);
  font: 400 var(--awd-font-size-body)/1.5 var(--awd-font-sans);
  word-break: break-word;
}
.awd-dlg__confirm:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.awd-dlg__input {
  display: block;
  width: 100%;
  min-height: var(--awd-control-height);
  box-sizing: border-box;
  margin: var(--awd-space-1) 0 0;
  padding: var(--awd-space-1) var(--awd-space-3);
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-md);
  background: var(--awd-bg);
  color: var(--awd-text);
  font: 400 var(--awd-font-size-body)/var(--awd-line-height-ui) var(--awd-font-sans);
  outline: none;
}
.awd-dlg__input::placeholder {
  color: var(--awd-text-2);
}
.awd-dlg__input:focus {
  border-color: var(--awd-accent);
}

.awd-dlg__actions {
  display: flex;
  flex-wrap: wrap;
  justify-content: flex-end;
  gap: var(--awd-space-2);
  margin-top: var(--awd-space-6);
}

.awd-dlg__btn {
  min-height: var(--awd-control-height);
  min-width: 88px;
  box-sizing: border-box;
  margin: 0;
  padding: var(--awd-space-1) var(--awd-space-4);
  border: 1px solid transparent;
  border-radius: var(--awd-radius-md);
  font: 500 var(--awd-font-size-body)/var(--awd-line-height-ui) var(--awd-font-sans);
  text-align: center;
  white-space: nowrap;
  cursor: pointer;
  -webkit-appearance: none;
  appearance: none;
}
.awd-dlg__btn--ghost {
  border-color: var(--awd-border);
  background: transparent;
  color: var(--awd-text);
}
.awd-dlg__btn--ghost:hover {
  background: var(--awd-surface-2);
}
.awd-dlg__btn--primary {
  background: var(--awd-accent);
  color: var(--awd-text-on-accent);
}
.awd-dlg__btn--primary:hover {
  background: var(--awd-accent-hover);
}
.awd-dlg__btn--danger {
  background: var(--awd-danger);
  color: var(--awd-text-on-accent);
}
.awd-dlg__btn--danger:hover {
  filter: brightness(0.94);
}
.awd-dlg__input:focus-visible,
.awd-dlg__btn:focus-visible,
.awd-dlg__item:focus-visible {
  outline: var(--awd-focus-width) solid var(--awd-accent-text);
  outline-offset: var(--awd-focus-offset);
}

/* 选项表：选项是整行按钮，取消单独落在底部 */
.awd-dlg--sheet .awd-dlg__list {
  display: flex;
  flex-direction: column;
  gap: calc(var(--awd-space-1) / 2);
}
.awd-dlg--sheet .awd-dlg__actions {
  margin-top: var(--awd-space-4);
}
.awd-dlg__item {
  display: block;
  width: 100%;
  min-height: var(--awd-control-height);
  box-sizing: border-box;
  margin: 0;
  padding: var(--awd-space-2) var(--awd-space-3);
  border: none;
  border-radius: var(--awd-radius-md);
  background: transparent;
  color: var(--awd-text);
  font: 400 var(--awd-font-size-body)/var(--awd-line-height-ui) var(--awd-font-sans);
  text-align: left;
  word-break: break-word;
  cursor: pointer;
  -webkit-appearance: none;
  appearance: none;
}
.awd-dlg__item:hover {
  background: var(--awd-surface-2);
}

@media (pointer: coarse) {
  .awd-dlg__input, .awd-dlg__btn, .awd-dlg__item { min-height: var(--awd-control-height-touch); }
}

@keyframes awd-dlg-fade {
  from { opacity: 0; }
  to { opacity: 1; }
}
@keyframes awd-dlg-in {
  from { opacity: 0; transform: scale(0.96); }
  to { opacity: 1; transform: scale(1); }
}

@media (prefers-reduced-motion: reduce) {
  .awd-dlg-mask,
  .awd-dlg {
    animation: none;
  }
}
</style>
