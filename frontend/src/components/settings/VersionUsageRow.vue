<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!--
  Disk space used by version history (dev-board#2792, #3059, #3060). The backend counts in the background, so opening
  Settings never waits for it: the last result stays on screen until the new one is ready, and returning to Settings,
  checking, saving space, or stopping all trigger a fresh count.
-->
<template>
  <view v-if="usage || loadError" class="version-usage-block">
    <SettingsRow :label="$t('admin.versionUsageLabel')" :hint="$t('admin.versionUsageHint')">
      <view v-if="loadError" class="version-usage-control">
        <text class="version-usage-size">{{ $t('admin.versionUsageLoadFailed') }}</text>
        <component :is="'button'" class="version-usage-btn" type="button" @click="load(true)">
          {{ $t('common.retry') }}
        </component>
      </view>
      <view v-else class="version-usage-control">
        <text v-if="!usage.counted" class="version-usage-size">{{ $t('admin.versionUsageCounting') }}</text>
        <text v-else-if="usage.incomplete && !usage.projects.length" class="version-usage-size">{{ $t('admin.versionUsageUnknown') }}</text>
        <text v-else-if="!usage.projects.length" class="version-usage-size">{{ $t('admin.versionUsageNone') }}</text>
        <text v-else class="version-usage-size">{{ sizeText(usage.totalBytes, usage.upTo, usage.approximate) }}</text>
        <text v-if="usage.counted && usage.counting" class="version-usage-refreshing">{{ $t('admin.versionUsageCounting') }}</text>
        <text v-if="usage.projects.length" class="version-usage-toggle" @tap="open = !open">
          {{ open ? $t('admin.versionUsageHideProjects') : $t('admin.versionUsageShowProjects') }}
        </text>
      </view>
    </SettingsRow>
    <view v-if="usage && open" class="version-usage-projects">
      <view v-for="project in usage.projects" :key="project.id" class="version-usage-project">
        <text class="version-usage-name">{{ project.name }}</text>
        <text class="version-usage-size">{{ sizeText(project.bytes, project.upTo, usage.approximate) }}</text>
      </view>
    </view>
    <text v-if="usage && usage.upTo && usage.projects.length" class="version-usage-note">{{ $t('admin.versionUsageUpToNote') }}</text>
    <text v-if="usage && usage.incomplete" class="version-usage-note">{{ $t('admin.versionUsageIncomplete') }}</text>
    <VersionSpaceRow :size-text="sizeText" @checked="load(true)" @released="load(true)" />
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
    return {
      usage: null,
      loadError: false,
      open: false,
      timer: null,
      gone: false,
      loading: false,
      recountPending: false,
      lastWindowRefreshAt: 0,
    }
  },
  mounted() {
    this.lastWindowRefreshAt = Date.now()
    this.load(true)
    this._onRefresh = () => this.load(true)
    this._onWindowReturn = () => {
      if (typeof document !== 'undefined' && document.hidden) return
      const now = Date.now()
      if (now - this.lastWindowRefreshAt < 5000) return
      this.lastWindowRefreshAt = now
      this.load(true)
    }
    if (typeof uni !== 'undefined' && uni.$on) uni.$on('awd:settings-activated', this._onRefresh)
    if (typeof window !== 'undefined' && window.addEventListener) window.addEventListener('focus', this._onWindowReturn)
    if (typeof document !== 'undefined' && document.addEventListener) document.addEventListener('visibilitychange', this._onWindowReturn)
  },
  beforeUnmount() {
    this.gone = true
    clearTimeout(this.timer)
    if (typeof uni !== 'undefined' && uni.$off && this._onRefresh) uni.$off('awd:settings-activated', this._onRefresh)
    if (typeof window !== 'undefined' && window.removeEventListener && this._onWindowReturn) window.removeEventListener('focus', this._onWindowReturn)
    if (typeof document !== 'undefined' && document.removeEventListener && this._onWindowReturn) document.removeEventListener('visibilitychange', this._onWindowReturn)
  },
  methods: {
    async load(refresh) {
      if (refresh && (this.loading || (this.usage && this.usage.counting))) {
        this.recountPending = true
        return
      }
      this.loading = true
      try {
        const usage = await getVersionUsage(refresh)
        if (this.gone) return
        this.usage = usage
        this.loadError = false
        clearTimeout(this.timer)
        this.timer = null
        if (usage.counting) {
          this.timer = setTimeout(() => this.load(false), 1500)
        } else if (this.recountPending) {
          this.recountPending = false
          this.loading = false
          await this.load(true)
          return
        }
      } catch (e) {
        if (this.gone) return
        // No number is better than an old one that looks current; show error + retry and keep VersionSpaceRow visible
        this.usage = null
        this.loadError = true
        this.recountPending = false
      } finally {
        this.loading = false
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
.version-usage-block { margin-top: 16px; padding-top: 14px; border-top: 1px solid var(--awd-border); }
.version-usage-block :deep(.awd-set-row) { border-bottom: none; padding-bottom: 0; }
.version-usage-control { display: flex; flex-wrap: wrap; align-items: center; gap: 6px 12px; }
.version-usage-size { font-size: var(--awd-panel-fs); color: var(--awd-text); white-space: nowrap; unicode-bidi: isolate; }
.version-usage-btn { margin: 0; height: 28px; line-height: 26px; padding: 0 12px; font-size: var(--awd-panel-fs); border: 1px solid var(--awd-border); border-radius: var(--awd-radius-md); background: var(--awd-surface); color: var(--awd-text); font-family: inherit; cursor: pointer; }
.version-usage-refreshing { font-size: 12px; color: var(--awd-text-3); white-space: nowrap; }
.version-usage-toggle { font-size: var(--awd-panel-fs); color: var(--awd-accent); cursor: pointer; }
.version-usage-projects { max-height: 240px; overflow-y: auto; padding-block: 6px; }
.version-usage-project { display: flex; justify-content: space-between; gap: 16px; padding-block: 4px; }
.version-usage-name { min-width: 0; font-size: var(--awd-panel-fs); color: var(--awd-text-2); overflow-wrap: anywhere; unicode-bidi: isolate; }
.version-usage-note { display: block; margin-top: 6px; font-size: 12px; line-height: 1.5; color: var(--awd-text-3); }
</style>
