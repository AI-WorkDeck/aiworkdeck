<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!--
  "Duplicate Space" (dev-board#2792, #3058, #3059, #3060, #3061): lets unchanged large files share disk space with
  their stored versions without deleting any version. Upfront copy states both the non-destructive promise and the
  backup reminder before checking; checking only reads, and the action button appears after the number does.
  The work goes on in the backend when Settings is closed, and this row picks it up again. Not shown on disks where
  sharing is impossible.
-->
<template>
  <view v-if="space && (space.available || space.problems.length)" class="version-space-wrap">
    <SettingsRow v-if="space.available" :label="$t('admin.versionSpaceLabel')" :hint="$t('admin.versionSpaceHint')">
      <view class="version-space-control">
        <text v-if="message" class="version-space-text">{{ message }}</text>
        <component :is="'button'" v-if="running" class="version-space-btn" :disabled="busy || space.stopping" type="button" @click="act(stopVersionSpace)">
          {{ $t('admin.versionSpaceStop') }}
        </component>
        <component :is="'button'" v-else-if="offered" class="version-space-btn" :disabled="busy" type="button" @click="act(releaseVersionSpace)">
          {{ $t('admin.versionSpaceRelease') }}
        </component>
        <component :is="'button'" v-else class="version-space-btn" :disabled="busy" type="button" @click="act(checkVersionSpace)">
          {{ $t('admin.versionSpaceCheck') }}
        </component>
        <text v-if="offered" class="version-space-toggle" @tap="open = !open">
          {{ open ? $t('admin.versionUsageHideProjects') : $t('admin.versionUsageShowProjects') }}
        </text>
      </view>
    </SettingsRow>
    <view v-if="open && offered" class="version-space-projects">
      <view v-for="project in space.projects" :key="project.id" class="version-space-project">
        <text class="version-space-name">{{ project.name }}</text>
        <text class="version-space-size">{{ sizeText(project.bytes, true) }}</text>
      </view>
    </view>
    <text v-if="space.available" class="version-space-note">{{ $t('admin.versionSpaceBackupNote') }}</text>
    <text v-for="(problem, index) in space.problems" :key="index" class="version-space-note">{{ problemText(problem) }}</text>
  </view>
</template>

<script>
import { getVersionSpace, checkVersionSpace, releaseVersionSpace, stopVersionSpace } from '@/services/api.js'
import SettingsRow from '@/components/settings/SettingsRow.vue'

const PROBLEMS = {
  UNREAD: 'admin.versionSpaceUnread',
  DAMAGED: 'admin.versionSpaceDamaged',
  SKIPPED: 'admin.versionSpaceSkipped',
  RESTORED: 'admin.versionSpaceRestored',
  UNFINISHED: 'admin.versionSpaceUnfinished',
  NO_ROOM: 'admin.versionSpaceNoRoom',
  DISK_FULL: 'admin.versionSpaceDiskFull',
}

export default {
  name: 'VersionSpaceRow',
  components: { SettingsRow },
  props: { sizeText: { type: Function, required: true } },
  emits: ['checked', 'released'],
  data() {
    return { space: null, open: false, busy: false, timer: null, turn: 0, gone: false }
  },
  computed: {
    running() { return this.space.phase === 'CHECKING' || this.space.phase === 'RELEASING' },
    // After a full disk the backend goes on by itself, once a minute, also when the job is over
    resuming() { return this.space.problems.some((problem) => problem.kind === 'DISK_FULL') },
    offered() { return this.space.phase === 'CHECKED' && this.space.bytes > 0 },
    message() {
      const { phase, stopping, position, total, bytes } = this.space
      if (this.running && stopping) return this.$t('admin.versionSpaceStopping')
      if (this.running && !(position > 0 && total > 0)) return this.$t('admin.versionSpacePreparing')
      if (phase === 'CHECKING') return this.$t('admin.versionSpaceChecking', { position, total })
      if (phase === 'RELEASING') return this.$t('admin.versionSpaceReleasing', { position, total })
      if (phase === 'CHECKED') {
        return bytes ? this.$t('admin.versionSpaceUpTo', { size: this.sizeText(bytes) }) : this.$t('admin.versionSpaceNone')
      }
      if (phase === 'DONE') {
        return bytes ? this.$t('admin.versionSpaceDone', { size: this.sizeText(bytes) }) : this.$t('admin.versionSpaceNothing')
      }
      return ''
    },
  },
  mounted() {
    this.ask(getVersionSpace)
  },
  beforeUnmount() {
    this.gone = true
    clearTimeout(this.timer)
  },
  methods: {
    checkVersionSpace,
    releaseVersionSpace,
    stopVersionSpace,
    async act(request) {
      if (this.busy) return
      this.busy = true
      await this.ask(request)
      this.busy = false
    },
    async ask(request) {
      clearTimeout(this.timer)
      const before = this.space
      const turn = ++this.turn
      try {
        const space = await request()
        if (this.gone || turn !== this.turn) return   // a button was pressed meanwhile; its answer counts
        this.space = space
      } catch (e) {
        // Keep what is shown. The work goes on without us, so keep asking about it.
        if (this.gone || turn !== this.turn) return
      }
      if (!this.space) return
      if (this.running || this.resuming) {
        this.timer = setTimeout(() => this.ask(getVersionSpace), this.running ? 1500 : 10000)
      }
      if (!this.running && ((before && before.phase === 'CHECKING') || request === this.checkVersionSpace)) {
        this.$emit('checked')
      }
      if (!this.running && ((before && before.phase === 'RELEASING') || request === this.releaseVersionSpace)) {
        this.$emit('released')
      }
    },
    problemText(problem) {
      // A name can run in the other direction than the sentence around it
      return this.$t(PROBLEMS[problem.kind], { name: `\u2068${problem.name}\u2069`, count: problem.count })
    },
  },
}
</script>

<style scoped>
.version-space-wrap { margin-top: 12px; padding-top: 12px; border-top: 1px solid var(--awd-border); }
.version-space-wrap :deep(.awd-set-row) { border-bottom: none; padding-bottom: 0; }
.version-space-control { display: flex; flex-wrap: wrap; align-items: center; gap: 8px 12px; }
.version-space-text { font-size: var(--awd-panel-fs); line-height: 1.5; color: var(--awd-text); }
.version-space-btn { margin: 0; height: 28px; line-height: 26px; padding: 0 12px; font-size: var(--awd-panel-fs); border: 1px solid var(--awd-border); border-radius: var(--awd-radius-md); background: var(--awd-surface); color: var(--awd-text); font-family: inherit; cursor: pointer; }
.version-space-btn[disabled] { opacity: 0.5; cursor: default; }
.version-space-toggle { font-size: var(--awd-panel-fs); color: var(--awd-accent); cursor: pointer; }
.version-space-projects { max-height: 240px; overflow-y: auto; padding-block: 6px; }
.version-space-project { display: flex; justify-content: space-between; gap: 16px; padding-block: 4px; }
.version-space-name { min-width: 0; font-size: var(--awd-panel-fs); color: var(--awd-text-2); overflow-wrap: anywhere; unicode-bidi: isolate; }
.version-space-size { font-size: var(--awd-panel-fs); color: var(--awd-text); white-space: nowrap; unicode-bidi: isolate; }
.version-space-note { display: block; margin-top: 6px; font-size: 12px; line-height: 1.5; color: var(--awd-text-3); }
</style>
