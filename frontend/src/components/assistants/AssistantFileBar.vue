<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 打开着助理写的文件时，文档上方的一条（dev-board#2588）：是谁写的、存到案件；存过之后说存到了哪、点开那一份，也还能再存。
     文件又改过，那句「已存到」就撤掉（assistantTab.js）。 -->
<template>
  <div v-if="assistant || saved" class="afb" role="status">
    <span class="afb-text" dir="auto">{{ saved ? $t('assistants.file.saved', { name: saved.projectName }) : $t('assistants.file.from', { name: assistant.name }) }}</span>
    <component :is="'button'" v-if="saved" type="button" class="afb-btn" @click="host.openMatterFile(saved.fileId, saved.projectId)">{{ $t('common.open') }}</component>
    <component :is="'button'" v-if="assistant" type="button" class="afb-btn" aria-haspopup="menu" @click="save">{{ $t('assistants.file.saveToMatter') }}</component>
  </div>
</template>

<script>
export default {
  name: 'AssistantFileBar',
  inject: { host: { from: 'assistantHost' } },
  props: {
    file: { type: Object, required: true },
    // 助理已经删掉时为 null：文件还能看，没有可存的案件
    assistant: { type: Object, default: null },
  },
  computed: { saved() { return this.file.savedToMatter || null } },
  methods: {
    save(event) {
      this.host.fileAction(this.assistant.id, { action: 'save-matter', file: { fileId: this.file.id, name: this.file.name }, anchor: event.currentTarget })
    },
  },
}
</script>

<style scoped>
.afb { display: flex; align-items: center; gap: 12px; flex: none; height: 36px; padding: 0 16px; box-sizing: border-box; border-bottom: 1px solid var(--awd-border-subtle); background: var(--awd-surface); color: var(--awd-text-2); font-size: 12px; line-height: 1.5; }
.afb-text { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.afb-btn { flex: none; margin: 0; padding: 2px 0; border: 0; background: transparent; color: var(--awd-accent-text); font: inherit; font-weight: 600; cursor: pointer; }
.afb-btn::after { border: 0; }
.afb-btn:hover { text-decoration: underline; text-underline-offset: 2px; }
.afb-btn:focus-visible { outline: var(--awd-focus-width) solid var(--awd-accent-text); outline-offset: 2px; }
</style>
