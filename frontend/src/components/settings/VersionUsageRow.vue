<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!--
  Disk space used by version history (dev-board#2792). The backend counts in the background, so opening Settings
  never waits for it: the last result stays on screen until the new one is ready.
-->
<template>
  <view v-if="usage">
    <SettingsRow :label="$t('admin.versionUsageLabel')" :hint="$t('admin.versionUsageHint')">
      <text v-if="!usage.counted" class="version-usage-size">{{ $t('admin.versionUsageCounting') }}</text>
      <text v-else-if="usage.incomplete && !usage.projects.length" class="version-usage-size">{{ $t('admin.versionUsageUnknown') }}</text>
      <text v-else-if="!usage.projects.length" class="version-usage-size">{{ $t('admin.versionUsageNone') }}</text>
      <text v-else class="version-usage-size">{{ sizeText(usage.totalBytes, usage.upTo, usage.approximate) }}</text>
      <text v-if="usage.projects.length" class="version-usage-toggle" @tap="open = !open">
        {{ open ? $t('admin.versionUsageHideProjects') : $t('admin.versionUsageShowProjects') }}
      </text>
    </SettingsRow>
    <view v-if="open" class="version-usage-projects">
      <view v-for="project in usage.projects" :key="project.id" class="version-usage-project">
        <text class="version-usage-name">{{ project.name }}</text>
        <text class="version-usage-size">{{ sizeText(project.bytes, project.upTo, usage.approximate) }}</text>
      </view>
    </view>
    <text v-if="usage.upTo" class="version-usage-note">{{ $t('admin.versionUsageUpToNote') }}</text>
    <text v-if="usage.incomplete" class="version-usage-note">{{ $t('admin.versionUsageIncomplete') }}</text>
    <VersionSpaceRow :size-text="sizeText" @released="load(true)" />
  </view>
</template>

<script>
import { getVersionUsage } from '@/services/api.js'
import SettingsRow from '@/components/settings/SettingsRow.vue'
import VersionSpaceRow from '@/components/settings/VersionSpaceRow.vue'

export default {
  name: 'VersionUsageRow',
  components: { SettingsRow, VersionSpaceRow },
  data() {
    return { usage: null, open: false, timer: null, gone: false }
  },
  mounted() {
    this.load(true)
  },
  beforeUnmount() {
    this.gone = true
    clearTimeout(this.timer)
  },
  methods: {
    async load(refresh) {
      try {
        const usage = await getVersionUsage(refresh)
        if (this.gone) return
        this.usage = usage
        clearTimeout(this.timer)
        if (usage.counting) this.timer = setTimeout(() => this.load(false), 1500)
      } catch (e) {
        // No number is better than an old one that looks current
        this.usage = null
      }
    },
    sizeText(bytes, upTo, approximate) {
      const n = Number(bytes) || 0
      let size = Math.ceil(n / 1024) + ' KB'
      if (n >= 1024 * 1024 * 1024) size = (n / 1024 / 1024 / 1024).toFixed(1) + ' GB'
      else if (n >= 1024 * 1024) size = Math.round(n / 1024 / 1024) + ' MB'
      if (approximate) return this.$t('admin.versionUsageAbout', { size })
      return upTo ? this.$t('admin.versionUsageUpTo', { size }) : size
    },
  },
}
</script>

<style scoped>
.version-usage-size { font-size: var(--awd-panel-fs); color: var(--awd-text); white-space: nowrap; unicode-bidi: isolate; }
.version-usage-toggle { font-size: var(--awd-panel-fs); color: var(--awd-accent); cursor: pointer; }
.version-usage-projects { max-height: 240px; overflow-y: auto; padding-block: 4px; }
.version-usage-project { display: flex; justify-content: space-between; gap: 16px; padding-block: 4px; }
.version-usage-name { min-width: 0; font-size: var(--awd-panel-fs); color: var(--awd-text-2); overflow-wrap: anywhere; unicode-bidi: isolate; }
.version-usage-note { display: block; margin-top: 4px; font-size: 12px; line-height: 1.5; color: var(--awd-text-3); }
</style>
