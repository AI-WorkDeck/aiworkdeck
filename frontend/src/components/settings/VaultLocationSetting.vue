<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!--
  团队 vault 的位置（dev-board#1895）。vault 是本机上一个普通的 Markdown 文件夹，可同时用 Obsidian 打开；
  可以指向任意已有文件夹（例如现成的 Obsidian vault），原样接管，不搬动文件。仅桌面端显示。
-->
<template>
  <SettingsSection v-if="visible" :title="$t('vault.settingsTitle')" :description="$t('vault.settingsDescription')">
    <view v-if="info && info.path" class="vault-setting-loc">
      <text class="vault-setting-label">{{ $t('vault.settingsCurrent') }}</text>
      <text class="vault-setting-path">{{ info.path }}</text>
      <text v-if="!info.custom" class="vault-setting-note">{{ $t('vault.settingsDefaultNote') }}</text>
    </view>
    <VaultLearnMore />
    <!-- 首次引导（dev-board#2007）：先问有没有知识库。有 → 选文件夹原样使用；没有 → 打开知识库标签里的 AI 整理引导 -->
    <text class="vault-setting-ask">{{ $t('vault.obAskTitle') }}</text>
    <view class="vault-setting-actions">
      <button class="vault-setting-btn" :disabled="busy" @tap="onChange">{{ $t('vault.obSettingsHave') }}</button>
      <button v-if="openVaultOnboarding" class="vault-setting-btn vault-setting-btn-primary" :disabled="busy" @tap="openVaultOnboarding()">{{ $t('vault.obSettingsNew') }}</button>
      <button v-if="info && info.custom" class="vault-setting-btn" :disabled="busy" @tap="onReset">{{ $t('vault.settingsReset') }}</button>
    </view>
  </SettingsSection>
</template>

<script>
import { getVaultInfo, setVaultLocation } from '@/services/api.js'
import { host, isDesktopHost } from '@/services/host.js'
import SettingsSection from '@/components/settings/SettingsSection.vue'
import VaultLearnMore from '@/components/vault/VaultLearnMore.vue'
import { vaultErrorText } from '@/components/vault/vaultTree.js'
import { showDialog } from '@/utils/dialog.js'

export default {
  name: 'VaultLocationSetting',
  components: { SettingsSection, VaultLearnMore },
  // 工作台里的设置标签才有注入（整页设置没有工作台，也就没有打开的笔记）
  inject: { flushVaultEditor: { default: null }, openVaultOnboarding: { default: null } },
  data() {
    return { visible: isDesktopHost(), info: null, busy: false }
  },
  mounted() {
    if (this.visible) this.load()
  },
  methods: {
    async load() {
      try { this.info = await getVaultInfo(true) } catch (e) { this.info = null }
    },
    async onChange() {
      if (!host.fs || typeof host.fs.showOpenDialog !== 'function') return
      let picked
      try {
        const res = await host.fs.showOpenDialog({ title: this.$t('vault.settingsPickerTitle'), properties: ['openDirectory', 'createDirectory'] })
        if (!res || res.canceled || !res.filePaths || !res.filePaths.length) return
        picked = res.filePaths[0]
      } catch (e) {
        return
      }
      await this.apply(picked)
    },
    onReset() {
      return this.apply('')
    },
    async apply(path, confirmed = false) {
      this.busy = true
      try {
        // 先把知识库里打开的笔记存下来（同 dev-board#576 切身份先落盘）：换位置会拆掉编辑器，
        // 没落盘的修改会写进新位置或撞冲突丢掉。存不进去就不换，让用户先处理那篇笔记
        if (this.flushVaultEditor && !(await this.flushVaultEditor())) {
          uni.showToast({ title: this.$t('vault.settingsSaveNoteFirst'), icon: 'none', duration: 4000 })
          return
        }
        this.info = await setVaultLocation(path, confirmed)
        uni.showToast({ title: this.$t('vault.settingsSaved'), icon: 'none' })
      } catch (e) {
        if (e && e.data && e.data.error === 'confirm_non_empty' && !confirmed) {
          // 已有内容的文件夹（例如现成的 Obsidian vault）：原样接管，不移动文件，但先让用户确认
          this.busy = false
          const r = await showDialog({ title: this.$t('vault.settingsTitle'), content: this.$t('vault.confirmAdoptFolder', { path }) })
          if (r && r.confirm) await this.apply(path, true)
          return
        }
        uni.showToast({ title: vaultErrorText(e, this.$t), icon: 'none' })
      } finally {
        this.busy = false
      }
    },
  },
}
</script>

<style scoped>
.vault-setting-loc { display: flex; flex-direction: column; gap: 2px; margin-bottom: 6px; }
.vault-setting-label { display: block; font-size: 12px; color: var(--awd-text-2); }
.vault-setting-path { display: block; font-size: 12px; color: var(--awd-text); overflow-wrap: anywhere; direction: ltr; unicode-bidi: isolate; }
.vault-setting-note { display: block; font-size: 12px; color: var(--awd-text-3); margin-top: 2px; }
.vault-setting-actions { display: flex; gap: 8px; margin-top: 8px; }
.vault-setting-ask { display: block; font-size: var(--awd-panel-fs); color: var(--awd-text); margin-top: 10px; }
.vault-setting-btn { display: inline-block; margin: 0; height: 28px; line-height: 26px; font-size: var(--awd-panel-fs); padding: 0 12px; border-radius: var(--awd-radius-md); border: 1px solid var(--awd-border); background: var(--awd-surface); color: var(--awd-text); }
.vault-setting-btn-primary { background: var(--awd-accent); border-color: var(--awd-accent); color: var(--awd-text-on-accent); }
</style>
