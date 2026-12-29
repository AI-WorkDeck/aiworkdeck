<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!--
  「检查连接」（dev-board#1918）：点一下，说明这台电脑能不能连到服务器、为什么不能，并给出可以转给网管的地址。
  放在「账户」与「远程访问」两处：远程访问默认不开放，只放那里的话，公司网络受限、还登录不了的人找不到它。
-->
<template>
  <view>
    <view class="cc-item">
      <text class="cc-note cc-main">{{ $t('connectionCheck.note') }}</text>
      <component :is="'button'" type="button" class="awd-btn awd-btn-secondary" :disabled="busy" @click="onCheck">{{ $t(busy ? 'connectionCheck.checking' : 'connectionCheck.title') }}</component>
    </view>
    <view role="status">
      <text v-if="failed" class="cc-text">{{ $t('connectionCheck.failed') }}</text>
      <text v-else-if="addresses.length && !troubled.length" class="cc-text">{{ $t('connectionCheck.ok') }}</text>
      <view v-for="a in troubled" :key="a.address" class="cc-result">
        <view><text class="cc-address">{{ a.address }}</text></view>
        <text class="cc-text">{{ $t(`connectionCheck.${a.result}`) }}</text>
      </view>
    </view>
    <view v-if="blockedByNetwork" class="cc-result">
      <text class="cc-text">{{ $t('connectionCheck.askIt') }}</text>
      <view v-for="a in addresses" :key="a.address"><text class="cc-address">{{ a.address }}</text></view>
      <component :is="'button'" type="button" class="awd-btn awd-btn-secondary cc-copy" @click="onCopy">{{ $t('connectionCheck.copy') }}</component>
    </view>
  </view>
</template>

<script>
import { checkConnection } from '@/services/api.js'

export default {
  name: 'ConnectionCheck',
  data() {
    return { busy: false, failed: false, addresses: [] }
  },
  computed: {
    troubled() {
      return this.addresses.filter((a) => a.result !== 'ok')
    },
    // 服务自己出问题时找网管没有用
    blockedByNetwork() {
      return this.troubled.some((a) => a.result !== 'serverTrouble')
    },
  },
  methods: {
    async onCheck() {
      if (this.busy) return
      this.busy = true
      this.failed = false
      this.addresses = []
      try {
        this.addresses = (await checkConnection()).addresses
      } catch (e) {
        this.failed = true
      } finally {
        this.busy = false
      }
    },
    async onCopy() {
      const text = this.$t('connectionCheck.itMessage', { addresses: this.addresses.map((a) => a.address).join('\n') })
      try {
        await navigator.clipboard.writeText(text)
        uni.showToast({ title: this.$t('common.copied'), icon: 'success' })
      } catch (e) {
        uni.setClipboardData({ data: text })
      }
    },
  },
}
</script>

<style scoped>
.cc-item { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.cc-main { flex: 1 1 200px; min-width: 0; }
.cc-note { display: block; font-size: 12px; line-height: 1.5; color: var(--awd-text-3); }
.cc-text { display: block; margin-top: 4px; font-size: 13px; line-height: 1.5; color: var(--awd-text); }
.cc-result { margin-top: 12px; }
.cc-address { direction: ltr; unicode-bidi: isolate; font-size: 13px; line-height: 1.6; color: var(--awd-text); overflow-wrap: anywhere; user-select: text; }
.cc-copy { margin-top: 8px; }
</style>
