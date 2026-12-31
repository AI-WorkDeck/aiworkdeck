<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 事务所布局右侧的文件清单：这个案件里的全部文件，点开就在这一侧打开 -->
<template>
  <section class="firm-files" :aria-label="$t('workbench.firm.files')">
    <div class="firm-files-bar">
      <input
        class="firm-files-search" type="text" :value="query" :placeholder="$t('workbench.firm.searchFiles')" :aria-label="$t('workbench.firm.searchFiles')"
        @input="query = $event.target ? $event.target.value : $event.detail.value">
      <component
        :is="'button'" v-if="canAdd" type="button" class="firm-files-btn"
        :title="$t('workbench.chatMode.newDocument')" :aria-label="$t('workbench.chatMode.newDocument')" @click="$emit('create')">
        <svg viewBox="0 0 24 24" fill="none" aria-hidden="true"><path d="M14 3H7a2 2 0 0 0-2 2v14a2 2 0 0 0 2 2h10a2 2 0 0 0 2-2V8Zm0 0v5h5M12 11.5v6M9 14.5h6" /></svg>
      </component>
      <component
        :is="'button'" v-if="canAdd" type="button" class="firm-files-btn"
        :title="$t('workbench.firm.addFiles')" :aria-label="$t('workbench.firm.addFiles')" @click="$emit('add')">
        <svg viewBox="0 0 24 24" fill="none" aria-hidden="true"><path d="M12 15.5V4.5M7.5 9 12 4.5 16.5 9M4.5 15.5v3a1.5 1.5 0 0 0 1.5 1.5h12a1.5 1.5 0 0 0 1.5-1.5v-3" /></svg>
      </component>
    </div>
    <div class="firm-files-list awd-hairline-scroll" @scroll.passive="more">
      <component
        :is="'button'" v-for="file in found.slice(0, limit)" :key="file.id" type="button" class="firm-file" :class="{ 'is-open': openIds.includes(String(file.id)) }"
        @click="$emit('open', file)">
        <FileTypeIcon :type="extension(file)" />
        <span class="firm-file-name" dir="auto">{{ file.name }}</span>
        <span v-if="folder(file)" class="firm-file-folder" dir="auto">{{ folder(file) }}</span>
      </component>
      <p v-if="!found.length" class="firm-files-empty">{{ query ? $t('workbench.chatMode.noMatchingFiles') : $t('workbench.firm.noFiles') }}</p>
    </div>
  </section>
</template>

<script>
import FileTypeIcon from '@/components/FileTypeIcon.vue'

const PAGE = 100

export default {
  name: 'FirmFiles',
  components: { FileTypeIcon },
  props: {
    files: { type: Array, default: () => [] },
    openIds: { type: Array, default: () => [] },
    canAdd: { type: Boolean, default: true },
  },
  emits: ['open', 'create', 'add'],
  data: () => ({ query: '', limit: PAGE }),
  computed: {
    found() {
      const words = this.query.trim().toLowerCase().split(/\s+/).filter(Boolean)
      return words.length ? this.files.filter(file => words.every(word => String(file.relativePath || file.name).toLowerCase().includes(word))) : this.files
    },
  },
  watch: { query() { this.limit = PAGE } },
  methods: {
    extension(file) { return String(file.name || '').includes('.') ? file.name.split('.').pop().toLowerCase() : (file.fileType || '') },
    folder(file) { return String(file.relativePath || '').split('/').slice(0, -1).join(' / ') },
    // 案卷可以有上千份文件：滚到底再接着画
    more({ target }) { if (this.limit < this.found.length && target.scrollTop + target.clientHeight > target.scrollHeight - 200) this.limit += PAGE },
  },
}
</script>

<style scoped>
.firm-files { display: flex; flex-direction: column; height: 100%; min-height: 0; background: var(--awd-surface); }
.firm-files-bar { display: flex; align-items: center; gap: 2px; padding: 8px 8px 6px 12px; }
.firm-files-search { flex: 1; min-width: 0; height: 28px; padding: 0 8px; border: 0; border-radius: var(--awd-radius-md); outline: none; background: var(--awd-surface-2); color: var(--awd-text); font: inherit; font-size: var(--awd-panel-fs); box-sizing: border-box; }
.firm-files-search::placeholder { color: var(--awd-text-3); }
.firm-files-search:focus-visible { box-shadow: inset 0 0 0 1px var(--awd-accent); }
.firm-files [type='button'] { margin: 0; border: 0; background: none; color: inherit; font: inherit; line-height: 1.4; cursor: pointer; }
.firm-files [type='button']::after { display: none; }
.firm-files .firm-files-btn { flex: 0 0 28px; display: grid; place-items: center; width: 28px; height: 28px; padding: 0; border-radius: var(--awd-radius-md); color: var(--awd-text-2); }
.firm-files-btn svg { width: 16px; height: 16px; stroke: currentColor; stroke-width: 1.7; stroke-linecap: round; stroke-linejoin: round; }
.firm-files-list { flex: 1; min-height: 0; overflow-y: auto; padding: 0 6px 12px; }
.firm-files .firm-file { display: flex; align-items: center; gap: 8px; width: 100%; height: 32px; padding: 0 8px; border-radius: var(--awd-radius-md); box-sizing: border-box; text-align: start; font-size: var(--awd-panel-fs); transition: background var(--awd-motion-fast) ease; }
.firm-files .firm-file:hover, .firm-files .firm-files-btn:hover { background: var(--awd-surface-2); color: var(--awd-text); }
.firm-files .firm-file:focus-visible, .firm-files .firm-files-btn:focus-visible { outline: 2px solid var(--awd-accent); outline-offset: -2px; }
.firm-file-name { flex: 0 1 auto; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.firm-file.is-open .firm-file-name { font-weight: 600; }
.firm-file-folder { flex: 1 2 0; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; color: var(--awd-text-3); font-size: var(--awd-panel-fs-meta); }
.firm-files-empty { margin: 24px 8px; text-align: center; color: var(--awd-text-3); font-size: var(--awd-panel-fs); }
</style>
