<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!--
  负责人注销之后的项目（dev-board#2715）：说明缺负责人，有资格的内部成员就地接手。
  谁能接手由服务器判（canClaim），这里只照着画；老服务器不给 ownerState，整块不出现。
-->
<template>
  <view v-if="ownerless" class="project-handover">
    <text class="handover-name">{{ $t('workbench.managerLabel', { name: $t('projectHandover.deletedUser') }) }}</text>
    <text class="handover-note">{{ $t('projectHandover.needsOwner') }}</text>
    <text v-if="ownership.firmMatter" class="handover-note">{{ $t('projectHandover.firm') }}</text>

    <component :is="'button'" v-if="ownership.canClaim && !open" ref="claim" type="button" class="handover-btn handover-claim" @click="ask">{{ $t('projectHandover.claim') }}</component>
    <view v-if="ownership.canClaim && open" class="handover-confirm-box" role="dialog" :aria-label="title" :aria-busy="busy" @keydown.esc.stop="close">
      <text class="handover-title">{{ title }}</text>
      <text class="handover-note">{{ $t('projectHandover.confirmBody') }}</text>
      <text v-if="reason" class="handover-reason" role="alert">{{ reason }}</text>
      <view class="handover-actions">
        <component :is="'button'" ref="cancel" type="button" class="handover-btn handover-cancel" :disabled="busy" @click="close">{{ $t('projectHandover.cancel') }}</component>
        <component :is="'button'" type="button" class="handover-btn handover-confirm is-primary" :disabled="busy" @click="confirm">{{ confirmText }}</component>
      </view>
    </view>
  </view>
</template>

<script>
import { claimProjectOwnership, claimCloudOwnership } from '@/services/api.js'
import { errorText } from '@/utils/errorToast.js'
import { handoverFailure } from '@/utils/projectHandover.js'

export default {
  name: 'ProjectHandover',
  props: {
    projectId: { type: Number, required: true },
    projectName: { type: String, default: '' },
    /** { ownerState, ownerRevision, canClaim, firmMatter }，网页取自项目详情，桌面取自案件库协作状态 */
    ownership: { type: Object, default: null },
    /** true = 项目在案件库上，经本机后端转过去 */
    cloud: { type: Boolean, default: false },
  },
  // changed：负责人变了（自己接手成功，或发现别人已经接手），请宿主重新读一遍
  emits: ['changed'],
  data() {
    return { open: false, busy: false, reason: '', /** 手上这一版已经作废，重试没有意义 */ stale: false }
  },
  computed: {
    ownerless() {
      return !!this.ownership && this.ownership.ownerState === 'OWNERLESS'
    },
    title() {
      return this.$t('projectHandover.confirmTitle', { project: this.projectName })
    },
    confirmText() {
      if (this.busy) return this.$t('projectHandover.working')
      if (this.stale) return this.$t('errors.actions.refresh')
      return this.$t(this.reason ? 'errors.actions.retry' : 'projectHandover.confirm')
    },
  },
  watch: {
    projectId() {
      Object.assign(this, { open: false, busy: false, reason: '', stale: false })
    },
  },
  methods: {
    async ask() {
      this.open = true
      await this.$nextTick()
      if (this.$refs.cancel) this.$refs.cancel.focus()
    },
    async close() {
      if (this.busy) return
      Object.assign(this, { open: false, reason: '', stale: false })
      await this.$nextTick()
      if (this.$refs.claim) this.$refs.claim.focus()
    },
    async confirm() {
      if (this.busy) return
      if (this.stale) {
        this.close()
        this.$emit('changed')
        return
      }
      const projectId = this.projectId
      Object.assign(this, { busy: true, reason: '' })
      try {
        await (this.cloud ? claimCloudOwnership : claimProjectOwnership)(projectId, this.ownership.ownerRevision)
      } catch (e) {
        if (projectId !== this.projectId) return
        const { reason, stale } = handoverFailure(e)
        Object.assign(this, { busy: false, stale, reason: reason || errorText(e, this.$t('common.failed')) })
        return
      }
      if (projectId !== this.projectId) return
      Object.assign(this, { open: false, busy: false })
      uni.showToast({ title: this.$t('projectHandover.success'), icon: 'none' })
      this.$emit('changed')
    },
  },
}
</script>

<style lang="scss" scoped src="./project-handover.scss"></style>
