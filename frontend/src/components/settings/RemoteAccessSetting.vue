<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!--
  设置 → 远程访问（dev-board#1918）：总开关、「添加设备」、等待允许的新设备（名称 + 6 位核对码）、已允许的设备。
  核对码由电脑自己算出，只在这里显示；名称是对方报的，不可信，以核对码为准。
-->
<template>
  <SettingsSection v-if="info" :title="$t('remoteAccess.title')" :description="$t('remoteAccess.description')">
    <SettingsRow :label="$t('remoteAccess.toggle')">
      <AwdSwitch :checked="info.enabled" :aria-label="$t('remoteAccess.toggle')" :disabled="busy" @change="onToggle" />
    </SettingsRow>
    <text class="ra-note">{{ $t('remoteAccess.signOutNote') }}</text>
    <view class="ra-block"><ConnectionCheck /></view>
    <view v-if="info.enabled" class="ra-block">
      <view class="ra-item">
        <view class="ra-main" role="status">
          <text v-if="info.addingUsedUp" class="ra-warn">{{ $t('remoteAccess.addingUsedUp') }}</text>
          <text v-else class="ra-note">{{ info.addingUntil ? $t('remoteAccess.addingOpen', { time: formatDateTime(info.addingUntil) }) : $t('remoteAccess.addNote') }}</text>
        </view>
        <component :is="'button'" type="button" class="awd-btn awd-btn-secondary" :disabled="busy" @click="onAdd">{{ $t('remoteAccess.add') }}</component>
      </view>
    </view>
    <view v-if="info.enabled && info.pending.length" class="ra-block" role="status">
      <text class="ra-heading">{{ $t('remoteAccess.pendingTitle') }}</text>
      <text class="ra-note">{{ $t('remoteAccess.codeHint') }}</text>
      <view v-for="p in info.pending" :key="p.id" class="ra-item">
        <view class="ra-main">
          <text class="ra-name">{{ nameOf(p) }}</text>
          <text class="ra-note">{{ $t('remoteAccess.codeLabel') }}</text>
          <text class="ra-code">{{ p.code }}</text>
        </view>
        <component :is="'button'" type="button" class="awd-btn awd-btn-secondary" :disabled="busy" @click="onDecide(p, false)">{{ $t('remoteAccess.deny') }}</component>
        <component :is="'button'" type="button" class="awd-btn awd-btn-primary" :disabled="busy" @click="onDecide(p, true)">{{ $t('remoteAccess.allow') }}</component>
      </view>
    </view>
    <view v-if="info.enabled" class="ra-block">
      <text class="ra-heading">{{ $t('remoteAccess.devicesTitle') }}</text>
      <text class="ra-note">{{ $t(info.devices.length ? 'remoteAccess.unusedNote' : 'remoteAccess.noDevices') }}</text>
      <view v-for="d in info.devices" :key="d.id" class="ra-item">
        <view class="ra-main">
          <text class="ra-name">{{ nameOf(d) }}</text>
          <text class="ra-note">{{ $t('remoteAccess.lastUsed', { time: formatDateTime(d.lastUsedAt) }) }}</text>
        </view>
        <component :is="'button'" type="button" class="awd-btn awd-btn-danger" :disabled="busy" @click="onRevoke(d)">{{ $t('remoteAccess.revoke') }}</component>
      </view>
    </view>
  </SettingsSection>
</template>

<script>
import { getRemoteAccess, setRemoteAccessEnabled, startAddingRemoteDevice, decideRemoteDevice, revokeRemoteDevice } from '@/services/api.js'
import AwdSwitch from '@/components/AwdSwitch.vue'
import ConnectionCheck from '@/components/settings/ConnectionCheck.vue'
import SettingsSection from '@/components/settings/SettingsSection.vue'
import SettingsRow from '@/components/settings/SettingsRow.vue'
import { formatDateTime } from '@/utils/projectHomeFormat.js'
import { showDialog } from '@/utils/dialog.js'
import { errorText } from '@/utils/errorToast.js'

const REFRESH_MS = 3000

export default {
  name: 'RemoteAccessSetting',
  components: { AwdSwitch, ConnectionCheck, SettingsSection, SettingsRow },
  data() {
    return { info: null, busy: false }
  },
  mounted() {
    this.refresh()
    // 新设备的申请随时会来，主人正拿着那台设备在等
    this.timer = setInterval(() => this.refresh(), REFRESH_MS)
  },
  beforeUnmount() {
    clearInterval(this.timer)
  },
  methods: {
    formatDateTime,
    nameOf(item) {
      return item.name || this.$t('remoteAccess.unnamed')
    },
    async refresh() {
      if (this.busy || this.refreshing) return
      this.refreshing = true
      const seq = this.seq
      try {
        const info = await getRemoteAccess()
        // 操作发出之前问的旧结果，不许盖掉操作之后的
        if (seq === this.seq) this.info = info
      } catch (e) {
        // 下一轮再问；已经显示的保持不动
      } finally {
        this.refreshing = false
      }
    },
    async run(call) {
      if (this.busy) return
      this.busy = true
      this.seq = (this.seq || 0) + 1
      try {
        this.info = await call()
      } catch (e) {
        uni.showToast({ title: errorText(e, this.$t('remoteAccess.failed')), icon: 'none', duration: 4000 })
      } finally {
        this.busy = false
      }
      this.refresh()
    },
    onToggle(on) {
      return this.run(() => setRemoteAccessEnabled(on))
    },
    onAdd() {
      return this.run(() => startAddingRemoteDevice())
    },
    onDecide(pending, allow) {
      return this.run(() => decideRemoteDevice(pending.id, allow))
    },
    async onRevoke(device) {
      const r = await showDialog({
        title: this.$t('remoteAccess.revokeTitle'),
        content: this.$t('remoteAccess.revokeContent', { name: this.nameOf(device) }),
        confirmText: this.$t('remoteAccess.revoke'),
      })
      if (r && r.confirm) await this.run(() => revokeRemoteDevice(device.id))
    },
  },
}
</script>

<style scoped>
.ra-block { margin-top: 16px; }
.ra-heading { display: block; font-size: 13px; font-weight: 600; color: var(--awd-text); }
.ra-note { display: block; font-size: 12px; line-height: 1.5; color: var(--awd-text-3); }
.ra-warn { display: block; font-size: 13px; line-height: 1.5; color: var(--awd-text); }
.ra-item { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; padding: 10px 0; border-bottom: 1px solid var(--awd-border); }
.ra-item:last-child { border-bottom: none; padding-bottom: 0; }
.ra-main { flex: 1 1 200px; min-width: 0; }
.ra-name { display: block; font-size: 13px; color: var(--awd-text); overflow-wrap: anywhere; unicode-bidi: isolate; }
.ra-code { display: inline-block; font-size: 24px; font-weight: 600; letter-spacing: 4px; color: var(--awd-text); font-variant-numeric: tabular-nums; direction: ltr; unicode-bidi: isolate; user-select: text; }
</style>
