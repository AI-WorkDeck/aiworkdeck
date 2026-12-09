<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<template>
  <view v-awd-modal="close" v-if="visible" class="vsd-mask" @tap.self="close">
    <view class="vsd-box" role="dialog" :aria-label="$t('vault.saveToVault')">
      <text class="vsd-title">{{ $t('vault.saveToVault') }}</text>
      <text class="vsd-label">{{ $t('vault.noteName') }}</text>
      <input v-model="name" class="vsd-input" :placeholder="$t('vault.namePlaceholder')" />
      <text class="vsd-label">{{ $t('vault.folder') }}</text>
      <scroll-view scroll-y class="vsd-folders">
        <view class="vsd-folder" :class="{ active: folder === '' }" @tap="folder = ''">{{ $t('vault.vaultRoot') }}</view>
        <view
          v-for="f in folders"
          :key="f.path"
          class="vsd-folder"
          :class="{ active: folder === f.path }"
          :style="{ paddingInlineStart: 10 + (f.depth + 1) * 14 + 'px' }"
          @tap="folder = f.path"
        >{{ f.name }}</view>
      </scroll-view>
      <text v-if="error" class="vsd-error">{{ error }}</text>
      <view class="vsd-actions">
        <view class="vsd-btn" role="button" @tap="close">{{ $t('vault.cancel') }}</view>
        <view class="vsd-btn primary" :class="{ disabled: saving || !name.trim() }" role="button" @tap="confirm">
          {{ saving ? $t('vault.saving') : $t('vault.save') }}
        </view>
      </view>
    </view>
  </view>
</template>

<script>
import { getVaultTree, saveMarkdownToVault, importFileToVault } from '@/services/api.js'
import { buildVaultRows, vaultErrorText } from './vaultTree.js'

// 「存入 vault」：source = { markdown } 存现成 Markdown（AI 回答），或 { fileId } 由后端把项目文档转成 Markdown。
export default {
  name: 'VaultSaveDialog',
  props: {
    visible: { type: Boolean, default: false },
    defaultName: { type: String, default: '' },
    source: { type: Object, default: null },
  },
  emits: ['close', 'saved'],
  data() {
    return { name: '', folder: '', folders: [], saving: false, error: '' }
  },
  watch: {
    visible: {
      immediate: true,
      handler(v) {
        if (!v) return
        this.name = this.defaultName || ''
        this.error = ''
        this.saving = false
        this.loadFolders()
      },
    },
  },
  methods: {
    async loadFolders() {
      try {
        const entries = await getVaultTree()
        this.folders = buildVaultRows((entries || []).filter((e) => e.dir))
      } catch (e) {
        this.folders = []
        this.error = vaultErrorText(e, this.$t)
      }
    },
    close() {
      if (!this.saving) this.$emit('close')
    },
    async confirm() {
      const name = this.name.trim()
      if (!name || this.saving || !this.source) return
      this.saving = true
      this.error = ''
      try {
        const entry = this.source.fileId != null
          ? await importFileToVault(this.source.fileId, this.folder, name)
          : await saveMarkdownToVault(this.folder, name, this.source.markdown || '')
        this.$emit('saved', entry)
      } catch (e) {
        this.error = vaultErrorText(e, this.$t)
      } finally {
        this.saving = false
      }
    },
  },
}
</script>

<style scoped>
.vsd-mask { position: fixed; inset: 0; background: rgba(0, 0, 0, 0.35); display: flex; align-items: center; justify-content: center; z-index: 3000; }
.vsd-box { width: 380px; max-width: 92vw; background: var(--awd-surface); color: var(--awd-text); border-radius: 8px; padding: 16px; display: flex; flex-direction: column; gap: 8px; box-shadow: 0 8px 30px rgba(0, 0, 0, 0.25); }
.vsd-title { font-size: 15px; font-weight: 600; }
.vsd-label { font-size: 12px; color: var(--awd-text-2); }
.vsd-input { height: 30px; padding: 0 8px; border: 1px solid var(--awd-border-subtle); border-radius: 4px; background: var(--awd-surface); color: var(--awd-text); font-size: 13px; }
.vsd-folders { height: 180px; border: 1px solid var(--awd-border-subtle); border-radius: 4px; }
.vsd-folder { padding: 5px 10px; font-size: 13px; cursor: pointer; }
.vsd-folder:hover { background: var(--awd-accent-wash); }
.vsd-folder.active { background: var(--awd-accent-wash); color: var(--awd-accent-text); }
.vsd-error { color: var(--awd-danger-text); font-size: 12px; }
.vsd-actions { display: flex; justify-content: flex-end; gap: 8px; margin-top: 4px; }
.vsd-btn { padding: 6px 14px; border-radius: 4px; font-size: 13px; cursor: pointer; border: 1px solid var(--awd-border-subtle); }
.vsd-btn.primary { background: var(--awd-accent); color: var(--awd-text-on-accent); border-color: transparent; }
.vsd-btn.disabled { opacity: 0.5; pointer-events: none; }
</style>
