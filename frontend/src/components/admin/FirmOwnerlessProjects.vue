<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!--
  负责人已注销的律所案卷：律所管理员在这里指定新的负责人（dev-board#2715）。
  走律所云端统一入口，网页与桌面端同一份；能不能做由服务器按名录判。没有这样的案卷、
  或服务器还不认识这个动作时整块不出现。
-->
<template>
  <view v-if="projects.length" class="firm-ownerless">
    <text class="handover-title">{{ $t('projectHandover.firmTitle') }}</text>
    <text class="handover-note">{{ $t('projectHandover.firmHint') }}</text>
    <view v-for="p in projects" :key="p.id" class="ownerless-project">
      <text class="handover-title">{{ p.name }}</text>
      <text v-if="!p.candidates.length" class="handover-note">{{ $t('projectHandover.noCandidate') }}</text>
      <view v-for="c in p.candidates" :key="c.userId" class="ownerless-row">
        <text class="handover-name ownerless-who">{{ c.name }}</text>
        <text class="handover-note">{{ $t(c.role === 'ADMIN' ? 'projectHandover.roleAdmin' : 'projectHandover.roleEditor') }}</text>
        <component :is="'button'" type="button" class="handover-btn ownerless-assign" :disabled="busy" :aria-label="$t('projectHandover.assign') + ' · ' + c.name" @click="ask(p, c)">{{ $t('projectHandover.assign') }}</component>
      </view>

      <view v-if="picked && picked.project === p.id" class="handover-confirm-box" role="dialog" :aria-label="title(p)" :aria-busy="busy" @keydown.esc.stop="close">
        <text class="handover-title">{{ title(p) }}</text>
        <text class="handover-note">{{ $t('projectHandover.assignBody', { name: picked.name }) }}</text>
        <text v-if="reason" class="handover-reason" role="alert">{{ reason }}</text>
        <view class="handover-actions">
          <component :is="'button'" type="button" class="handover-btn handover-cancel" :disabled="busy" @click="close">{{ $t('projectHandover.cancel') }}</component>
          <component :is="'button'" type="button" class="handover-btn handover-confirm is-primary" :disabled="busy" @click="assign(p)">{{ confirmText }}</component>
        </view>
      </view>

      <view class="ownerless-row">
        <input v-model="drafts[p.id]" class="ownerless-input" :disabled="busy" :placeholder="$t('projectHandover.addPlaceholder')" :aria-label="$t('projectHandover.addPlaceholder')" />
        <component :is="'button'" type="button" class="handover-btn ownerless-add" :disabled="busy" @click="add(p)">{{ $t('projectHandover.addMember') }}</component>
      </view>
      <text v-if="addFailed[p.id]" class="handover-reason" role="alert">{{ addFailed[p.id] }}</text>
    </view>
  </view>
</template>

<script>
import { firmCloudAction } from '@/services/api.js'
import { errorText } from '@/utils/errorToast.js'

export default {
  name: 'FirmOwnerlessProjects',
  data() {
    return { projects: [], busy: false, /** 正在确认的人选 { project, userId, name } */ picked: null, reason: '', drafts: {}, addFailed: {} }
  },
  computed: {
    confirmText() {
      if (this.busy) return this.$t('projectHandover.working')
      return this.$t(this.reason ? 'errors.actions.retry' : 'projectHandover.assignConfirm')
    },
  },
  mounted() {
    this.load()
  },
  methods: {
    title(p) {
      return this.$t('projectHandover.assignTitle', { name: this.picked.name, project: p.name })
    },
    /** 读不到就保留手上那份：第一次读不到即整块不出现 */
    async load() {
      try {
        const data = await firmCloudAction('cloud.ownerless.list')
        this.projects = (data && data.projects) || []
      } catch (e) {
        console.warn('[firm-ownerless] list failed', e && e.message)
      }
    },
    async ask(p, c) {
      Object.assign(this, { picked: { project: p.id, userId: c.userId, name: c.name }, reason: '' })
      await this.$nextTick()
      const cancel = this.$el.querySelector('.handover-cancel')
      if (cancel) cancel.focus()
    },
    close() {
      if (!this.busy) Object.assign(this, { picked: null, reason: '' })
    },
    async assign(p) {
      if (this.busy) return
      const { userId, name } = this.picked
      Object.assign(this, { busy: true, reason: '' })
      let refused = ''
      try {
        await firmCloudAction('cloud.ownerless.assign', { projectId: p.id, targetUserId: userId, expectedOwnerRevision: p.ownerRevision, confirmed: true })
      } catch (e) {
        refused = (e && e.message) || errorText(e, this.$t('common.failed'))
      }
      await this.load()
      this.busy = false
      // 被拒而人选还在：原因留在框里，重试时用刚读到的那一版；案卷或人选已经不在了，框没有意义
      const now = this.projects.find((x) => x.id === p.id)
      if (refused && now && now.candidates.some((c) => c.userId === userId)) {
        this.reason = refused
        return
      }
      this.picked = null
      uni.showToast({ title: refused || this.$t('projectHandover.assigned', { name }), icon: 'none' })
    },
    async add(p) {
      const identifier = (this.drafts[p.id] || '').trim()
      if (this.busy || !identifier) return
      this.busy = true
      this.addFailed[p.id] = ''
      try {
        await firmCloudAction('cloud.ownerless.addMember', { projectId: p.id, identifier })
        this.drafts[p.id] = ''
        uni.showToast({ title: this.$t('projectHandover.added'), icon: 'none' })
        await this.load()
      } catch (e) {
        this.addFailed[p.id] = (e && e.message) || errorText(e, this.$t('common.failed'))
      } finally {
        this.busy = false
      }
    },
  },
}
</script>

<style lang="scss" scoped src="../project-home/project-handover.scss"></style>
<style lang="scss" scoped>
.firm-ownerless,
.ownerless-project {
  display: grid;
  gap: var(--awd-space-2);
}

.firm-ownerless { margin-block: var(--awd-space-4); }

.ownerless-project {
  padding-block: var(--awd-space-3);
  border-block-start: 1px solid var(--awd-border);
}

.ownerless-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--awd-space-2);
}

.ownerless-who { flex: 1 1 8em; min-width: 0; }

.ownerless-input {
  flex: 1 1 12em;
  box-sizing: border-box;
  min-width: 0;
  min-height: var(--awd-control-height);
  padding: var(--awd-space-1) var(--awd-space-3);
  border: 1px solid var(--awd-border-strong);
  border-radius: var(--awd-radius-md);
  background: var(--awd-surface);
  color: var(--awd-text);
  font-size: var(--awd-font-size-body);
}
</style>
