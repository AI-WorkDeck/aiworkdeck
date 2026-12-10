<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!--
  设置 › 组件里「随插件安装」一栏（1202-0650）：插件自己会补下的资源包（如诉讼可视化的出图引擎）。
  出图失败时，这是律师唯一能看到原因（还在下 / 缺失 / 失败）并点重试的地方。
  只读 + 重试，不给删除：删了插件马上又会补下。数据来自 /api/packs/optional-components 的 pluginPacks，
  与后端自动补装（PackAutoInstaller）同一个判据。
-->
<template>
  <SettingsSection v-if="packs.length" :title="$t('admin.pluginPacksTitle')" :description="$t('admin.pluginPacksDescription')">
    <view v-for="pack in packs" :key="pack.packId" class="plugin-pack-item">
      <view class="plugin-pack-main">
        <text class="plugin-pack-name">{{ (pack.plugins || []).join(' · ') }}</text>
        <text class="plugin-pack-meta" aria-live="polite">{{ statusText(pack) }}<text v-if="sizeText(pack)"> · {{ sizeText(pack) }}</text></text>
      </view>
      <component
        :is="'button'"
        v-if="pack.state === 'failed' || pack.state === 'missing'"
        type="button"
        class="awd-btn awd-btn-secondary plugin-pack-retry"
        :disabled="retrying === pack.packId"
        @click="retry(pack)"
      >{{ $t('common.retry') }}</component>
    </view>
    <text v-if="error" class="plugin-pack-error" role="alert">{{ error }}</text>
  </SettingsSection>
</template>

<script>
import SettingsSection from '@/components/settings/SettingsSection.vue'
import { optionalComponents, packInstall } from '@/services/api.js'
import { formatBytes } from '@/utils/chatContextLimits.js'
import { packFailureText } from '@/utils/packFailureText.js'

const POLL_MS = 2000

export default {
  name: 'PluginPacksPanel',
  components: { SettingsSection },
  data: () => ({ packs: [], retrying: '', error: '', alive: false, timer: null }),
  mounted() { this.alive = true; this.load() },
  beforeUnmount() { this.alive = false; clearTimeout(this.timer) },
  methods: {
    statusText(pack) {
      if (pack.state === 'ready') return this.$t('admin.compReady')
      if (pack.state === 'downloading') {
        return pack.percent >= 0 ? this.$t('admin.pluginPackDownloading', { percent: pack.percent }) : this.$t('admin.compDownloading')
      }
      if (pack.state === 'failed') return packFailureText(this.$t.bind(this), pack)
      return this.$t('admin.compNotDownloaded')
    },
    sizeText(pack) {
      const bytes = pack.state === 'ready' ? (pack.unpackedBytes || pack.downloadBytes) : pack.downloadBytes
      return bytes > 0 ? formatBytes(bytes) : ''
    },
    async load() {
      clearTimeout(this.timer)
      try {
        const res = await optionalComponents()
        if (!this.alive) return
        if (res && res.code === 0) this.packs = res.pluginPacks || []
      } catch (e) {
        // 设置页其余部分照常可用；这一栏拿不到就不显示
      }
      if (this.alive && this.packs.some((p) => p.state === 'downloading')) {
        this.timer = setTimeout(() => this.load(), POLL_MS)
      }
    },
    async retry(pack) {
      this.error = ''
      this.retrying = pack.packId
      try {
        const res = await packInstall(pack.packId)
        if (res && res.code !== 0) throw new Error(res.message || this.$t('admin.startDownloadFailed'))
      } catch (e) {
        if (this.alive) this.error = (e && e.message) || this.$t('admin.startDownloadFailed')
      } finally {
        this.retrying = ''
      }
      if (this.alive) await this.load()
    },
  },
}
</script>

<style scoped>
.plugin-pack-item { display: flex; align-items: center; justify-content: space-between; gap: 12px; padding: 10px 0; border-bottom: 1px solid var(--awd-border); }
.plugin-pack-item:last-of-type { border-bottom: none; }
.plugin-pack-main { display: flex; flex-direction: column; gap: 4px; min-width: 0; }
.plugin-pack-name { font-size: var(--awd-panel-fs); font-weight: 600; color: var(--awd-text); }
.plugin-pack-meta { font-size: var(--awd-panel-fs-meta); color: var(--awd-text-2); }
.plugin-pack-retry { flex: none; }
.plugin-pack-error { display: block; margin-top: 8px; color: var(--awd-danger-text); font-size: var(--awd-panel-fs-meta); }
</style>
