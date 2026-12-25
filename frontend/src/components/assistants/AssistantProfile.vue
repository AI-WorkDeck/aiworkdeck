<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 助理的「设定」（dev-board#2588）：名字、头像、怎么做事。停顿 800ms 或失焦自动保存，没有保存按钮。
     离开时还在存：回来先等它结束；没存上就说一声，写的字留着，回来接着改。 -->
<template>
  <div class="apf">
    <div class="apf-column">
      <AwdLoadingBlock v-if="!saved && !error" :rows="4" />
      <AwdInlineError v-else-if="!saved" :error="error" @action="load" />
      <template v-else>
        <p class="apf-state" role="status" :class="{ 'is-shown': justSaved || saveError, 'is-failed': saveError }">
          <span>{{ saveError || $t('assistants.profile.saved') }}</span>
          <component :is="'button'" v-if="saveError" type="button" class="apf-link" @click="save">{{ $t('common.retry') }}</component>
        </p>
        <label class="apf-label" :for="'apf-name-' + assistant.id">{{ $t('assistants.profile.name') }}</label>
        <component :is="'input'" :id="'apf-name-' + assistant.id" class="apf-input" type="text" maxlength="40" :value="draft.name" @input="edit('name', $event.target.value)" @blur="onNameBlur" />
        <span class="apf-label">{{ $t('assistants.profile.avatar') }}</span>
        <AssistantAvatarPicker :model-value="draft.avatar" :name="draft.name" @update:model-value="edit('avatar', $event)" />
        <label class="apf-label" :for="'apf-persona-' + assistant.id">{{ $t('assistants.profile.persona') }}</label>
        <component :is="'textarea'" :id="'apf-persona-' + assistant.id" class="apf-input apf-persona" maxlength="4000" dir="auto" :value="draft.persona" :placeholder="$t('assistants.profile.personaPlaceholder')" @input="edit('persona', $event.target.value)" @blur="save" />
        <component :is="'button'" v-if="!assistant.isDefault" type="button" class="apf-delete" :disabled="deleting" @click="remove">{{ $t('assistants.profile.delete') }}</component>
      </template>
    </div>
  </div>
</template>

<script>
import AwdLoadingBlock from '@/components/AwdLoadingBlock.vue'
import AwdInlineError from '@/components/AwdInlineError.vue'
import AssistantAvatarPicker from './AssistantAvatarPicker.vue'
import { getAssistant, updateAssistant } from '@/services/assistants.js'
import { swapInitial } from '@/utils/assistantAvatar.js'
import { defaultAssistantName } from '@/utils/assistantNames.js'
import { trackProfileSave, profileSaveSettled, unsavedProfile, keepUnsavedProfile } from '@/utils/assistantProfileSaves.js'
import { showDialog } from '@/utils/dialog.js'
import { errorText } from '@/utils/errorToast.js'

const SAVE_AFTER_MS = 800
const SAVED_SHOWN_MS = 1600
const FIELDS = ['name', 'avatar', 'persona']

export default {
  name: 'AssistantProfile',
  components: { AwdLoadingBlock, AwdInlineError, AssistantAvatarPicker },
  inject: { host: { from: 'assistantHost' } },
  props: {
    assistant: { type: Object, required: true },
    fallbackName: { type: String, default: '' },
    visible: { type: Boolean, default: true },
  },
  data: () => ({ saved: null, draft: null, error: null, saveError: '', justSaved: false, deleting: false }),
  watch: {
    // 切换界面语言时默认助理的名字与头像上的首字跟着变；正在改的不动
    'assistant.name'(name) {
      if (this.saved && this.draft.avatar === this.saved.avatar) this.draft.avatar = this.saved.avatar = swapInitial(this.saved.avatar, this.saved.name, name)
      if (this.saved && this.draft.name === this.saved.name) this.draft.name = this.saved.name = name
    },
  },
  mounted() { this._alive = true; this.load() },
  beforeUnmount() {
    this._alive = false
    clearTimeout(this._savedTimer)
    if (!this.deleting) this.save()
    clearTimeout(this._timer)
  },
  methods: {
    async load() {
      this.error = null
      try {
        await profileSaveSettled(this.assistant.id)
        const detail = await getAssistant(this.assistant.id)
        const unsaved = unsavedProfile(this.assistant.id)
        // 库里的名字；默认助理没改过名时，界面上是当前语言的名字与首字
        this._storedName = detail.name || ''
        const name = this.assistant.isDefault ? defaultAssistantName(this._storedName, key => this.$t(key)) : this._storedName
        const saved = { name, avatar: swapInitial(detail.avatar || '', this._storedName, name), persona: detail.persona || '' }
        this.draft = { ...saved, ...unsaved }
        this.saved = saved
        if (this.changes()) this.saveError = this.$t('assistants.saveFailed')
        else keepUnsavedProfile(this.assistant.id, null)
      } catch (error) { this.error = error }
    },
    edit(field, value) {
      this.draft[field] = value
      clearTimeout(this._timer)
      this._timer = setTimeout(() => this.save(), SAVE_AFTER_MS)
    },
    // 名字不能是空的：清空后离开，放回原来的
    onNameBlur() {
      if (!this.draft.name.trim()) this.draft.name = this.saved.name
      this.save()
    },
    changes() {
      if (!this.saved) return null
      const next = { ...this.draft, name: this.draft.name.trim() || this.saved.name }
      const patch = {}
      for (const field of FIELDS) if (next[field] !== this.saved[field]) patch[field] = next[field]
      return Object.keys(patch).length ? patch : null
    },
    save() {
      clearTimeout(this._timer)
      // 一次只存一份；存的时候又改了，存完接着存最新的
      if (this._saving) { this._again = true; return }
      if (!this.changes()) return
      this._saving = true
      trackProfileSave(this.assistant.id, this.persist())
    },
    async persist() {
      do {
        this._again = false
        await this.persistOnce()
      } while (this._again)
      this._saving = false
    },
    async persistOnce() {
      const patch = this.changes()
      if (!patch) return
      // 给没改过名的默认助理起名：头像上跟着旧名字的首字换成新名字的，不然会露出库里旧名字的首字
      if (patch.name != null && this.saved.name !== this._storedName) {
        const avatar = swapInitial(this.draft.avatar, this.saved.name, patch.name)
        if (avatar !== this.saved.avatar) patch.avatar = this.draft.avatar = avatar
      }
      try {
        // 只换了色调：首字按库里的名字存，切换语言时还能跟着变
        const sent = patch.avatar == null || patch.name != null ? patch : { ...patch, avatar: swapInitial(patch.avatar, this.saved.name, this._storedName) }
        await updateAssistant(this.assistant.id, sent)
        Object.assign(this.saved, patch)
        if (patch.name != null) this._storedName = patch.name
        keepUnsavedProfile(this.assistant.id, null)
        this.saveError = ''
        this.justSaved = true
        clearTimeout(this._savedTimer)
        this._savedTimer = setTimeout(() => { this.justSaved = false }, SAVED_SHOWN_MS)
        const { persona, ...shown } = sent
        this.host.patch({ id: this.assistant.id, ...shown })
      } catch (error) {
        if (this.deleting) return
        this.justSaved = false
        this.saveError = errorText(error, this.$t('assistants.saveFailed'))
        keepUnsavedProfile(this.assistant.id, this.changes())
        // 人已经不在这一页：页面上的提示看不到，另外说一声
        if (!this._alive || !this.visible) uni.showToast({ title: this.saveError, icon: 'none' })
      }
    },
    async remove() {
      const { confirm } = await showDialog({
        title: this.$t('assistants.profile.deleteTitle', { name: this.assistant.name }),
        content: this.$t('assistants.profile.deleteBody', { target: this.fallbackName }),
        confirmText: this.$t('common.delete'),
        danger: true,
      })
      if (!confirm) return
      this.deleting = true
      clearTimeout(this._timer)
      try {
        await this.host.remove(this.assistant.id)
      } catch (error) {
        this.deleting = false
        uni.showToast({ title: errorText(error, this.$t('assistants.profile.deleteFailed')), icon: 'none' })
      }
    },
  },
}
</script>

<style scoped>
.apf { overflow-y: auto; }
.apf-column { position: relative; display: flex; flex-direction: column; align-items: flex-start; gap: 6px; min-height: 100%; padding: 20px var(--ast-gutter) 24px; box-sizing: border-box; }
.apf-state { position: absolute; inset-block-start: 20px; inset-inline-end: var(--ast-gutter); margin: 0; font-size: 12px; line-height: 20px; color: var(--awd-text-3); opacity: 0; transition: opacity var(--awd-motion-base) ease; }
.apf-state.is-shown { opacity: 1; }
.apf-state.is-failed { color: var(--awd-danger-text); }
.apf-link { margin: 0; margin-inline-start: 8px; padding: 0; border: 0; background: transparent; color: var(--awd-accent-text); font: inherit; cursor: pointer; }
.apf-label { margin-top: 10px; font-size: 12px; color: var(--awd-text-2); }
.apf-state + .apf-label { margin-top: 0; }
.apf-input { width: 100%; max-width: 320px; height: var(--awd-control-height); padding: 0 10px; box-sizing: border-box; border: 1px solid var(--awd-border); border-radius: var(--awd-radius-md); background: var(--awd-surface); color: var(--awd-text); font: inherit; }
.apf-input:focus { outline: none; border-color: var(--awd-accent); }
.apf-input::placeholder { color: var(--awd-text-3); }
.apf-persona { flex: 1; max-width: none; min-height: 220px; padding: 10px 12px; line-height: 1.7; resize: vertical; }
.apf-delete { margin: 20px 0 0; padding: 4px 0; border: 0; background: transparent; color: var(--awd-text-3); font: inherit; font-size: 12px; line-height: 1.6; cursor: pointer; transition: color var(--awd-motion-fast) ease; }
.apf-link::after, .apf-delete::after { border: 0; }
.apf-delete:hover { color: var(--awd-danger-text); }
.apf-delete:focus-visible, .apf-link:focus-visible { outline: var(--awd-focus-width) solid var(--awd-accent-text); outline-offset: 2px; }
@media (prefers-reduced-motion: reduce) { .apf-state { transition: none; } }
</style>
