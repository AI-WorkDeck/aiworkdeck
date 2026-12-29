<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 新建助理（dev-board#2588）：一张表单。建好就打开它的标签，落在「对话」。 -->
<template>
  <Teleport to="body">
    <div v-awd-modal="close" class="acd-mask awd-scrim" @mousedown.self="close">
      <div class="acd" role="dialog" aria-modal="true" aria-labelledby="acd-title">
        <h2 id="acd-title" class="acd-title">{{ $t('assistants.create') }}</h2>
        <div class="acd-body">
          <template v-if="templates.length">
            <span id="acd-template" class="acd-label">{{ $t('assistants.template') }}</span>
            <div class="acd-templates" role="radiogroup" aria-labelledby="acd-template">
              <component :is="'label'" v-for="item in templates" :key="item.key" class="acd-template">
                <component :is="'input'" type="radio" class="acd-radio" name="acd-template" :value="item.key" :checked="item.key === templateKey" @change="chooseTemplate(item)" />
                <span>{{ nameOf(item) }}</span>
              </component>
            </div>
          </template>
          <label class="acd-label" for="acd-name">{{ $t('assistants.profile.name') }}</label>
          <component :is="'input'" id="acd-name" ref="name" class="acd-input" type="text" maxlength="40" :value="name"
            @input="name = $event.target.value; nameTouched = true" @keydown.enter="onEnter" />
          <span class="acd-label">{{ $t('assistants.profile.avatar') }}</span>
          <AssistantAvatarPicker v-model="avatar" :name="name" />
          <p class="acd-scope">{{ $t('assistants.createScope') }}</p>
          <p v-if="error" class="acd-error" role="alert">{{ error }}</p>
        </div>
        <div class="acd-foot">
          <component :is="'button'" type="button" class="awd-btn awd-btn-secondary" @click="close">{{ $t('common.cancel') }}</component>
          <component :is="'button'" type="button" class="awd-btn awd-btn-primary acd-submit" :disabled="!name.trim() || saving" @click="submit">{{ $t(saving ? 'common.saving' : 'assistants.createAction') }}</component>
        </div>
      </div>
    </div>
  </Teleport>
</template>

<script>
import AssistantAvatarPicker from './AssistantAvatarPicker.vue'
import { listAssistantTemplates } from '@/services/assistants.js'
import { templateName } from '@/utils/assistantNames.js'
import { formatAvatar, parseAvatar } from '@/utils/assistantAvatar.js'
import { errorText } from '@/utils/errorToast.js'
import { setGlobalOverlay } from '@/utils/overlayState.js'

const OVERLAY_KEY = 'assistant-create'

export default {
  name: 'AssistantCreateDialog',
  components: { AssistantAvatarPicker },
  inject: { host: { from: 'assistantHost' } },
  props: {
    // 已有助理的名字：模板名重了就加序号
    names: { type: Array, default: () => [] },
  },
  emits: ['close'],
  data: () => ({ name: '', nameTouched: false, avatar: '', templates: [], templateKey: 'blank', saving: false, error: '' }),
  async mounted() {
    setGlobalOverlay(true, OVERLAY_KEY)
    this.$nextTick(() => this.$refs.name && this.$refs.name.focus())
    try {
      const list = await listAssistantTemplates()
      this.templates = Array.isArray(list) ? list : []
    } catch (_) { /* 模板只是预填设定，读不到照样能建一个空白的 */ }
  },
  beforeUnmount() { setGlobalOverlay(false, OVERLAY_KEY) },
  methods: {
    close() { if (!this.saving) this.$emit('close') },
    onEnter(event) { if (!event.isComposing && event.keyCode !== 229) this.submit() },
    nameOf(item) { return templateName(item, key => this.$t(key)) },
    freeName(name) {
      let free = name
      for (let n = 2; this.names.includes(free); n++) free = name + ' ' + n
      return free
    },
    // 名字还没自己写过时，跟着模板走
    chooseTemplate(item) {
      this.templateKey = item.key
      if (!this.nameTouched || !this.name.trim()) { this.name = item.key === 'blank' ? '' : this.freeName(this.nameOf(item)); this.nameTouched = false }
    },
    async submit() {
      const name = this.name.trim()
      if (!name || this.saving) return
      this.saving = true; this.error = ''
      try {
        await this.host.create({ name, avatar: formatAvatar(parseAvatar(this.avatar, name)), templateKey: this.templateKey })
        this.$emit('close')
      } catch (error) {
        this.error = errorText(error, this.$t('assistants.saveFailed'))
      } finally {
        this.saving = false
      }
    },
  },
}
</script>

<style scoped>
.acd-mask { position: fixed; inset: 0; z-index: 10010; display: flex; align-items: center; justify-content: center; background: var(--awd-overlay); }
.acd { width: 420px; max-width: calc(100vw - 32px); max-height: calc(100vh - 32px); overflow-y: auto; box-sizing: border-box; background: var(--awd-surface); color: var(--awd-text); border-radius: var(--awd-radius-dialog); box-shadow: var(--awd-shadow-lg); animation: acd-in var(--awd-motion-fast) ease-out; }
.acd-title { margin: 0; padding: 18px 20px 8px; font-size: var(--awd-font-size-title); font-weight: 600; }
.acd-body { display: flex; flex-direction: column; gap: 6px; padding: 0 20px 8px; }
.acd-label { margin-top: 10px; font-size: 12px; color: var(--awd-text-2); }
.acd-input { box-sizing: border-box; width: 100%; height: var(--awd-control-height); padding: 0 10px; border: 1px solid var(--awd-border); border-radius: var(--awd-radius-md); background: var(--awd-surface); color: var(--awd-text); font: inherit; font-size: var(--awd-font-size-body); }
.acd-input:focus { outline: none; border-color: var(--awd-accent); }
.acd-templates { display: flex; flex-direction: column; }
.acd-template { display: flex; align-items: center; gap: 8px; min-height: 30px; font-size: var(--awd-font-size-body); cursor: pointer; }
/* uni 会把样式里的 input 标签选择器改写成 uni-input，原生控件一律用类名 */
.acd-radio { margin: 0; accent-color: var(--awd-accent); }
.acd-scope { margin: 12px 0 0; font-size: 12px; line-height: 1.6; color: var(--awd-text-2); }
.acd-error { margin: 6px 0 0; font-size: 12px; color: var(--awd-danger-text); overflow-wrap: anywhere; }
.acd-foot { display: flex; justify-content: flex-end; gap: 8px; padding: 12px 20px 18px; }
.acd-foot .awd-btn { margin: 0; min-width: 72px; }
.acd-foot .awd-btn:disabled { opacity: .6; cursor: default; }
@keyframes acd-in { from { opacity: 0; transform: translateY(6px); } to { opacity: 1; transform: none; } }
@media (prefers-reduced-motion: reduce) { .acd { animation: none; } }
</style>
