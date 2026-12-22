<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 助理的「记忆」（dev-board#2588）：一行一条。点文字就地改，忘记后可以撤销。 -->
<template>
  <div class="amm">
    <div class="amm-column">
      <div class="amm-add">
        <component :is="'input'" class="amm-input amm-new" type="text" maxlength="500" :value="draft" :placeholder="$t('assistants.memory.placeholder')" :aria-label="$t('assistants.memory.placeholder')"
          @input="draft = $event.target.value" @keydown.enter="onEnter($event, add)" />
        <component :is="'button'" type="button" class="awd-btn awd-btn-secondary amm-add-btn" :disabled="!draft.trim() || adding" @click="add">{{ $t('assistants.memory.add') }}</component>
      </div>
      <AwdLoadingBlock v-if="loading" :rows="4" />
      <AwdInlineError v-else-if="error" :error="error" @action="load" />
      <AwdEmptyState v-else-if="!items.length" :title="$t('assistants.memory.empty')" />
      <TransitionGroup v-else name="amm-item" tag="ul" class="amm-list">
        <li v-for="item in items" :key="item.id" class="amm-item">
          <component :is="'input'" v-if="editingId === item.id" ref="editor" class="amm-input" type="text" maxlength="500" :value="editText" :aria-label="$t('assistants.memory.edit')"
            @input="editText = $event.target.value" @keydown.enter="onEnter($event, () => saveEdit(item))" @keydown.esc.stop="editingId = null" @blur="saveEdit(item)" />
          <component :is="'button'" v-else type="button" class="amm-text" :title="$t('assistants.memory.edit')" @click="startEdit(item)"><span dir="auto">{{ item.text }}</span></component>
          <component :is="'button'" type="button" class="amm-forget" @mousedown.prevent @click="forget(item)">{{ $t('assistants.memory.forget') }}</component>
        </li>
      </TransitionGroup>
    </div>
  </div>
</template>

<script>
import AwdEmptyState from '@/components/AwdEmptyState.vue'
import AwdLoadingBlock from '@/components/AwdLoadingBlock.vue'
import AwdInlineError from '@/components/AwdInlineError.vue'
import { listAssistantMemories, addAssistantMemory, updateAssistantMemory, deleteAssistantMemory } from '@/services/assistants.js'
import { showActionToast, dismissActionToasts } from '@/utils/toast.js'
import { errorText } from '@/utils/errorToast.js'

const TOASTS = 'assistant-memory'

export default {
  name: 'AssistantMemory',
  components: { AwdEmptyState, AwdLoadingBlock, AwdInlineError },
  props: { assistantId: { type: [String, Number], required: true } },
  data: () => ({ items: [], loading: true, error: null, draft: '', adding: false, editingId: null, editText: '' }),
  mounted() {
    this._alive = true
    // 离开这一页之后才点的撤销：字由那时的页面记回去，这里跟着重读
    this._onChanged = event => { if (event && String(event.assistantId) === String(this.assistantId)) this.load(true) }
    uni.$on('awd:assistant-memory-changed', this._onChanged)
    this.load()
  },
  beforeUnmount() {
    this._alive = false
    uni.$off('awd:assistant-memory-changed', this._onChanged)
  },
  methods: {
    onEnter(event, action) { if (!event.isComposing && event.keyCode !== 229) action() },
    toast(error) { uni.showToast({ title: errorText(error, this.$t('assistants.saveFailed')), icon: 'none' }) },
    async load(quiet = false) {
      const ticket = this._loading = {}
      if (!quiet) { this.loading = true; this.error = null }
      try {
        const list = await listAssistantMemories(this.assistantId)
        if (ticket !== this._loading) return
        this.items = Array.isArray(list) ? list : []
        this.error = null
      } catch (error) { if (ticket === this._loading && (!quiet || this.loading)) this.error = error }
      if (ticket === this._loading) this.loading = false
    },
    async add() {
      const text = this.draft.trim()
      if (!text || this.adding) return
      this.adding = true
      try {
        this.items.unshift(await addAssistantMemory(this.assistantId, text))
        this.draft = ''
      } catch (error) { this.toast(error) }
      this.adding = false
    },
    startEdit(item) {
      this.editingId = item.id
      this.editText = item.text
      this.$nextTick(() => { const el = [].concat(this.$refs.editor)[0]; if (el) el.focus() })
    },
    // 回车之后输入框消失还会来一次 blur：editingId 已清，第二次直接返回
    async saveEdit(item) {
      if (this.editingId !== item.id) return
      this.editingId = null
      const text = this.editText.trim(), before = item.text
      if (!text || text === before) return
      item.text = text
      try { await updateAssistantMemory(this.assistantId, item.id, text) } catch (error) { item.text = before; this.toast(error) }
    },
    async forget(item) {
      const index = this.items.indexOf(item)
      if (index < 0) return
      this.editingId = null
      this.items.splice(index, 1)
      try {
        await deleteAssistantMemory(this.assistantId, item.id)
      } catch (error) {
        this.items.splice(Math.min(index, this.items.length), 0, item)
        this.toast(error)
        return
      }
      dismissActionToasts(TOASTS)
      const undo = this.$t('assistants.memory.undo')
      showActionToast({ title: this.$t('assistants.memory.forgotten'), actionText: undo, group: TOASTS, onTap: () => this.restore(item, index) })
    },
    // 接口没有「恢复」：重新记一条同样的话，放回原来的位置
    async restore(item, index) {
      try {
        const back = await addAssistantMemory(this.assistantId, item.text)
        if (this._alive) this.items.splice(Math.min(index, this.items.length), 0, back)
        else uni.$emit('awd:assistant-memory-changed', { assistantId: this.assistantId })
      } catch (error) { this.toast(error) }
    },
  },
}
</script>

<style scoped>
.amm { overflow-y: auto; }
.amm-column { padding: 20px var(--ast-gutter) 24px; }
.amm-add { display: flex; gap: 8px; margin-bottom: 12px; }
.amm-input { flex: 1; min-width: 0; height: var(--awd-control-height); padding: 0 10px; box-sizing: border-box; border: 1px solid var(--awd-border); border-radius: var(--awd-radius-md); background: var(--awd-surface); color: var(--awd-text); font: inherit; }
.amm-input:focus { outline: none; border-color: var(--awd-accent); }
.amm-input::placeholder { color: var(--awd-text-3); }
.amm-add-btn { flex: none; margin: 0; }
.amm-add-btn:disabled { opacity: .5; cursor: default; }
.amm-list { position: relative; list-style: none; margin: 0; padding: 0; }
.amm-item { display: flex; align-items: center; gap: 8px; min-height: 40px; padding: 3px 0; box-sizing: border-box; border-bottom: 1px solid var(--awd-border-subtle); }
.amm-text { flex: 1; min-width: 0; margin: 0; padding: 5px 0; border: 0; border-radius: var(--awd-radius-sm); background: transparent; color: var(--awd-text); font: inherit; line-height: 1.6; text-align: start; overflow-wrap: anywhere; cursor: text; }
/* 改的时候字不挪位置：输入框的内边距伸到左边线外面 */
.amm-item .amm-input { margin-inline-start: -11px; }
.amm-forget { flex: none; margin: 0; margin-inline-end: -8px; padding: 3px 8px; border: 0; border-radius: var(--awd-radius-sm); background: transparent; color: var(--awd-text-3); font: inherit; font-size: 12px; line-height: 1.6; cursor: pointer; transition: color var(--awd-motion-fast) ease; }
.amm-text::after, .amm-forget::after { border: 0; }
.amm-forget:hover { color: var(--awd-danger-text); }
.amm-text:focus-visible, .amm-forget:focus-visible { outline: var(--awd-focus-width) solid var(--awd-accent-text); outline-offset: -1px; }
.amm-item-leave-active { position: absolute; width: 100%; transition: opacity var(--awd-motion-fast) ease; }
.amm-item-enter-active { transition: opacity var(--awd-motion-base) ease; }
.amm-item-move { transition: transform var(--awd-motion-base) ease; }
.amm-item-enter-from, .amm-item-leave-to { opacity: 0; }
@media (prefers-reduced-motion: reduce) { .amm-item-leave-active, .amm-item-enter-active, .amm-item-move { transition: none; } }
</style>
