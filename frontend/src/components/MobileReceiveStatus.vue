<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<template>
  <!-- D14 / CEO 11-25：只在确实有事（正在收、刚收到、需要用户处理的失败）时占状态栏。
       dev-board#2517：后台每分钟一次的例行检查、会自动重试的连接失败都不是用户的事，
       不占状态栏也不变红——已连账户但从没用过手机的律师会看到它每分钟闪一次、无故变红。
       灰色只说事实不催人：下载待重试的件数；本机用过手机收件的账户连续五次检查失败时的「连接中断」。 -->
  <view v-if="visible" class="mobile-receive">
    <button class="receive-trigger" :class="{ attention: hasFailure }" @click="open = !open" :aria-expanded="open">
      <span class="receive-dot" :class="{ busy, failed: hasFailure, quiet }"></span>
      {{ inactive ? $t('workbench.mobileReceive.inactiveLabel') : $t('workbench.mobileReceive.title') + ' · ' + summary }}
    </button>
    <view v-if="open" class="receive-panel awd-float" role="dialog" :aria-label="$t('workbench.mobileReceive.title')">
      <view class="receive-header">
        <strong>{{ $t('workbench.mobileReceive.title') }}</strong>
        <button :title="$t('workbench.mobileReceive.close')" class="receive-close" @click="open = false" :aria-label="$t('workbench.mobileReceive.close')">×</button>
      </view>
      <p v-if="!status.active">{{ $t('workbench.mobileReceive.connect') }}</p>
      <p v-else-if="hasFailure" class="receive-error">{{ $t('workbench.mobileReceive.needsActionHint') }}</p>
      <p v-else-if="connectionTrouble">{{ connectionText }}</p>
      <p v-else>{{ $t('workbench.mobileReceive.schedule') }}</p>
      <!-- 收文件不受影响，所以不说「需要同意才能继续」 -->
      <CloudAiConsentCard v-if="consentNeeded" class="receive-consent" inline @answered="consentNeeded = !$event" />
      <view class="receive-identity">
        <strong>{{ status.deviceName }}</strong>
        <span>{{ $t('workbench.mobileReceive.device') }}: {{ status.deviceId }}</span>
        <template v-if="projectId">
          <strong>{{ status.project?.name || $t('workbench.mobileReceive.missingProject') }}</strong>
          <span>{{ $t('workbench.mobileReceive.project') }}: {{ status.project?.key || projectId }}</span>
          <span class="receive-path">{{ status.project?.path || $t('workbench.mobileReceive.managedPath') }}</span>
        </template>
        <small>{{ $t('workbench.mobileReceive.matchHint') }}</small>
      </view>
      <view class="receive-controls">
        <span>{{ $t('workbench.mobileReceive.lastCheck') }}: {{ time(status.lastCheckedAt) }}</span>
        <button class="receive-check" :disabled="!status.active || status.checking || requesting" @click="checkNow">{{ $t('workbench.mobileReceive.checkNow') }}</button>
      </view>
      <view class="receive-list">
        <p v-if="!items.length">{{ $t('workbench.mobileReceive.empty') }}</p>
        <view v-for="item in items" :key="item.id" class="receive-item">
          <view class="receive-item-title"><strong class="receive-file-name">{{ item.fileName }}</strong><span :class="{ 'receive-error': mustFix(item) }">{{ $t('workbench.mobileReceive.' + item.phase) }}</span></view>
          <span>{{ item.project.name || $t('workbench.mobileReceive.missingProject') }} · {{ $t('workbench.mobileReceive.project') }} {{ item.project.key }}</span>
          <span v-if="item.phase === 'saved' || item.phase === 'savedPendingAck'" class="receive-path">{{ item.savedPath }}</span>
          <span v-if="item.message" :class="{ 'receive-error': mustFix(item) }">{{ $t('workbench.mobileReceive.error_' + item.message) }}</span>
          <small>{{ $t('workbench.mobileReceive.updated') }}: {{ dateTime(item.updatedAt) }}</small>
        </view>
      </view>
      <small>{{ $t('workbench.mobileReceive.history') }}</small>
    </view>
  </view>
</template>

<script>
import { getMobileReceiveStatus, checkMobileReceive } from '@/services/api.js'
import { unreachableText } from '@/services/maintenance.js'
import { requireCloudConsent } from '@/services/cloudAiConsent.js'
import CloudAiConsentCard from '@/components/account/CloudAiConsentCard.vue'
export default {
  components: { CloudAiConsentCard },
  props: { projectId: { type: [String, Number], default: '' } },
  emits: ['received'],
  data: () => ({ open: false, consentNeeded: false, status: { active: false, items: [] }, loadError: false, requesting: false, timer: null, stopped: false, savedIds: new Set(), requestId: 0 }),
  computed: {
    items() { return [...(this.status.items || [])].reverse() },
    // 开通过：最近一次成功读到的状态里 active 为真（读失败时保留上一次的状态）
    configured() { return !!this.status.active },
    // 只有用户能处理的失败才变红：项目找不到（核对项目编号）、本机保存失败（查空间与目录）。
    // 连接/下载失败与读不到本机状态都会下一轮自动重试，不是用户的事（dev-board#2517）。
    hasFailure() { return this.configured && this.items.some(this.mustFix) },
    // 只在面板里平实说明，不变红、不主动出现。连接中断期间每轮重试开始时后端会先清掉上次的错误，
    // 但 connectionLost 要到成功一次才消失，所以把它算进来，面板不会在重试中途闪回正常说明。
    connectionTrouble() { return this.configured && (this.loadError || !!this.status.error || !!this.status.connectionLost || !!this.status.connectionReason) },
    // 公司网络挡在中间不会自己好：说清是哪一种、该请网管放行哪个地址（dev-board#1918）
    connectionText() {
      const reason = this.loadError ? '' : this.status.connectionReason
      if (!['proxyPassword', 'inspected'].includes(reason)) return unreachableText(this.$t('workbench.mobileReceive.error_connection'))
      return this.$t('workbench.mobileReceive.error_' + reason, { host: this.status.connectionHost })
    },
    // 下载失败、下一轮自动重试的件
    retrying() { return this.items.filter(i => i.phase === 'failed' && !this.mustFix(i)).length },
    // 后端只对本机用过手机收件的账户、且连续五次检查失败时报 connectionLost
    connectionLost() { return this.configured && !!this.status.connectionLost },
    receivingCount() { return this.items.filter(i => ['pending', 'receiving'].includes(i.phase)).length },
    // 橙色只表示真的在收文件；例行检查（每 60 秒）不改颜色，否则「已保存」每分钟闪一次橙色
    busy() { return !this.hasFailure && this.receivingCount > 0 },
    // 灰色：有事但不用用户动手
    quiet() { return !this.hasFailure && !this.receivingCount && (this.connectionLost || this.retrying > 0) },
    inactive() { return !this.configured },
    visible() {
      if (this.open) return true
      if (!this.configured) return false
      // 例行后台检查（status.checking）不占状态栏，否则每 60 秒闪一次
      return this.hasFailure || this.connectionLost || this.retrying > 0
        || this.items.some(i => ['pending', 'receiving', 'saved', 'savedPendingAck'].includes(i.phase))
    },
    summary() {
      if (this.hasFailure) return this.$t('workbench.mobileReceive.needsAttention')
      if (this.receivingCount) return this.$t('workbench.mobileReceive.receivingCount', { count: this.receivingCount })
      if (this.connectionLost) return unreachableText(this.$t('workbench.mobileReceive.connectionLost'))
      if (this.retrying) return this.$t('workbench.mobileReceive.retryingCount', { count: this.retrying }, this.retrying)
      const saved = this.items.filter(i => ['saved', 'savedPendingAck'].includes(i.phase)).length
      if (saved) return this.$t('workbench.mobileReceive.savedCount', { count: saved })
      return this.status.checking ? this.$t('workbench.mobileReceive.checking') : this.$t('workbench.mobileReceive.automatic')
    },
  },
  watch: { projectId() { this.refresh() }, open(value) { this.refresh(); if (value && this.configured) this.askConsent() } },
  mounted() { this.refresh() },
  beforeUnmount() { this.stopped = true; clearTimeout(this.timer) },
  methods: {
    // 手机采集整理在云端用 AI：打开这里时问一次（dev-board#2650）；收文件本身不受影响
    async askConsent() { try { await requireCloudConsent({ opening: true }); this.consentNeeded = false } catch (_) { this.consentNeeded = true } },
    mustFix(item) { return item.phase === 'failed' && ['project', 'save', 'gone'].includes(item.message) },
    dateTime(value) { return value ? new Date(value).toLocaleString() : '—' },
    time(value) { return value ? new Date(value).toLocaleTimeString() : this.$t('workbench.mobileReceive.notChecked') },
    async refresh() {
      clearTimeout(this.timer)
      const requestId = ++this.requestId
      try {
        const result = await getMobileReceiveStatus(this.projectId || '')
        if (this.stopped || requestId !== this.requestId) return
        this.status = result
        this.loadError = false
        const saved = this.items.filter(i => ['saved', 'savedPendingAck'].includes(i.phase))
        if (saved.some(i => !this.savedIds.has(i.id) && String(i.project.key) === String(this.projectId))) this.$emit('received')
        this.savedIds = new Set(saved.map(i => i.id))
      } catch (_) { if (!this.stopped && requestId === this.requestId) this.loadError = true }
      finally {
        if (!this.stopped && requestId === this.requestId) this.timer = setTimeout(() => this.refresh(), this.open || this.status.checking ? 2000 : 10000)
      }
    },
    async checkNow() {
      this.requesting = true
      try { await checkMobileReceive(); await this.refresh() }
      catch (_) { this.loadError = true }
      finally { this.requesting = false }
    },
  },
}
</script>

<style scoped>
.mobile-receive { position: relative; flex-shrink: 0; }
.receive-trigger { display: flex; align-items: center; gap: 6px; background: transparent; border: 0; color: inherit; font: inherit; padding: 0 10px; margin: 0; line-height: 24px; cursor: pointer; }
.receive-trigger::after { border: 0; }
.receive-dot { width: 6px; height: 6px; border-radius: 50%; background: #42a487; }
.receive-dot.busy { background: #d29636; }
.receive-dot.failed { background: #cf654f; }
.receive-dot.quiet { background: var(--awd-text-3); }
.receive-panel { position: fixed; bottom: 34px; left: 64px; width: min(480px, calc(100vw - 80px)); max-height: min(640px, calc(100vh - 80px)); overflow: auto; box-sizing: border-box; padding: 18px; z-index: 1200; border: 1px solid var(--awd-border); border-radius: 12px; background: var(--awd-surface); color: var(--awd-text); box-shadow: 0 8px 32px #0003; font-size: 12px; line-height: 1.6; white-space: normal; }
.receive-panel button { border: 1px solid var(--awd-border); border-radius: 6px; background: transparent; color: inherit; padding: 3px 10px; margin: 0; font-size: 12px; line-height: 22px; cursor: pointer; }
.receive-panel button:disabled { opacity: .5; cursor: default; }
.receive-header, .receive-controls, .receive-item-title { display: flex; align-items: center; justify-content: space-between; gap: 12px; }
.receive-header strong { font-size: 15px; }
.receive-identity { display: flex; flex-direction: column; gap: 3px; padding: 10px; background: var(--awd-surface-3); border-radius: 8px; overflow-wrap: anywhere; }
.receive-identity strong:not(:first-child) { margin-top: 6px; }
.receive-controls { margin: 12px 0; }
.receive-item { display: flex; flex-direction: column; gap: 3px; padding: 10px 0; border-top: 1px solid var(--awd-border); overflow-wrap: anywhere; }
.receive-item-title { align-items: flex-start; }
.receive-item-title span { flex-shrink: 0; }
.receive-item-title strong { min-width: 0; }
.receive-path, .receive-file-name { text-autospace: no-autospace; }
.receive-error, .attention { color: #c45843; }
.receive-consent { margin-bottom: 12px; }
.receive-panel small { opacity: .7; }
</style>
