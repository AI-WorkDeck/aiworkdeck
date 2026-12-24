<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!--
  团队知识库首次引导（dev-board#2007）：先问「已有知识库吗」。有 → 选文件夹原样使用；
  没有 → 选资料文件夹 → 看清会发生什么和 AI 费用 → AI 在后台整理（可暂停、可继续）→ 成果展示 → 下一步。
  后端 /api/vault/onboarding/*，原文件只读。纯逻辑在 vaultOnboarding.js。
-->
<template>
  <scroll-view scroll-y class="vob">
    <!-- 1. 已有知识库吗 -->
    <view v-if="stage === 'ask'" class="vob-card">
      <text class="vob-eyebrow">{{ $t('vault.obEyebrow') }}</text>
      <text class="vob-title">{{ $t('vault.obAskTitle') }}</text>
      <text class="vob-lead">{{ $t('vault.obAskLead') }}</text>
      <view class="vob-choices">
        <view class="vob-choice vob-choice-primary" role="button" @tap="stage = 'prepare'">
          <text class="vob-choice-title">{{ $t('vault.obNoVault') }}</text>
          <text class="vob-choice-text">{{ $t('vault.obNoVaultHint') }}</text>
        </view>
        <view class="vob-choice" role="button" @tap="adoptExisting">
          <text class="vob-choice-title">{{ $t('vault.obHaveVault') }}</text>
          <text class="vob-choice-text">{{ $t('vault.obHaveVaultHint') }}</text>
        </view>
      </view>
      <view class="vob-quiet" role="button" @tap="$emit('close')">{{ $t('vault.obSkip') }}</view>
    </view>

    <!-- 2. 把资料放进一个文件夹 -->
    <view v-else-if="stage === 'prepare'" class="vob-card">
      <text class="vob-eyebrow">{{ $t('vault.obStepOne') }}</text>
      <text class="vob-title">{{ $t('vault.obPrepareTitle') }}</text>
      <text class="vob-lead">{{ $t('vault.obPrepareLead') }}</text>
      <view class="vob-examples">
        <view v-for="k in exampleKeys" :key="k" class="vob-example">
          <view class="vob-example-mark"></view>
          <text>{{ $t(k) }}</text>
        </view>
      </view>
      <text class="vob-note">{{ $t('vault.obFormats') }}</text>
      <view class="vob-actions">
        <button class="vob-btn vob-btn-primary" :disabled="busy" @tap="pickSource">
          {{ busy ? $t('vault.obScanning') : $t('vault.obPickFolder') }}
        </button>
        <button class="vob-btn" :disabled="busy" @tap="startAt ? $emit('close') : (stage = 'ask')">{{ $t('vault.obBack') }}</button>
      </view>
    </view>

    <!-- 3. 开始前：找到了什么、AI 会做什么、费用 -->
    <view v-else-if="stage === 'confirm' && scan" class="vob-card">
      <text class="vob-eyebrow">{{ $t('vault.obStepTwo') }}</text>
      <template v-if="scan.files.length">
        <text class="vob-title">{{ $t('vault.obConfirmTitle', { count: scan.files.length }) }}</text>
        <text class="vob-lead vob-path">{{ scan.source }}</text>
        <view class="vob-chips">
          <view v-for="row in kinds" :key="row.kind" class="vob-chip">
            <text class="vob-chip-num">{{ row.count }}</text>
            <text>{{ $t(row.key) }}</text>
          </view>
        </view>
        <view v-if="scan.skipped.length" class="vob-skipped">
          <view class="vob-quiet vob-inline" role="button" @tap="showSkipped = !showSkipped">
            {{ $t('vault.obConfirmSkipped', { count: scan.skipped.length }) }} {{ showSkipped ? '▾' : '▸' }}
          </view>
          <view v-if="showSkipped" class="vob-list">
            <view v-for="s in scan.skipped" :key="s.path" class="vob-list-row">
              <text class="vob-list-name">{{ s.path }}</text>
              <text class="vob-list-why">{{ $t(reasonKey(s.reason)) }}</text>
            </view>
          </view>
        </view>
        <text class="vob-section">{{ $t('vault.obWhatTitle') }}</text>
        <view class="vob-steps">
          <view v-for="(k, i) in whatKeys" :key="k" class="vob-step">
            <text class="vob-step-num">{{ i + 1 }}</text>
            <text class="vob-step-text">{{ $t(k) }}</text>
          </view>
        </view>
        <text class="vob-note vob-place" :title="scan.destination && scan.destination.path">{{ $t('vault.obDest', { place: placeText(scan.destination) }) }}</text>
        <view class="vob-assure">
          <text>{{ $t('vault.obOriginalsSafe') }}</text>
          <text class="vob-cost">{{ cost }}</text>
        </view>
        <view class="vob-actions">
          <button class="vob-btn vob-btn-primary" :disabled="busy" @tap="start">{{ $t('vault.obStart') }}</button>
          <button class="vob-btn" :disabled="busy" @tap="pickSource">{{ $t('vault.obChooseAnother') }}</button>
        </view>
      </template>
      <template v-else>
        <text class="vob-title">{{ $t('vault.obNothingTitle') }}</text>
        <text class="vob-lead">{{ $t('vault.obNothingLead') }}</text>
        <view class="vob-actions">
          <button class="vob-btn vob-btn-primary" :disabled="busy" @tap="pickSource">{{ $t('vault.obChooseAnother') }}</button>
        </view>
      </template>
    </view>

    <!-- 4. 整理中 / 已暂停 -->
    <view v-else-if="stage === 'progress' && job" class="vob-card">
      <text class="vob-eyebrow">{{ job.sourceName }}</text>
      <text class="vob-title">{{ job.status === 'paused' ? $t('vault.obPausedTitle') : $t('vault.obRunningTitle') }}</text>
      <text class="vob-lead">{{ $t(progress.phaseKey) }}</text>
      <text v-if="job.destination" class="vob-note vob-place" :title="job.destination.path">{{ $t('vault.obDest', { place: placeText(job.destination) }) }}</text>
      <view class="vob-bar"><view class="vob-bar-fill" :style="{ width: progress.percent + '%' }"></view></view>
      <view class="vob-bar-meta">
        <text>{{ $t('vault.obProgressCount', { done: progress.done, total: progress.total }) }}</text>
        <text v-if="job.status === 'running' && progress.current" class="vob-current">{{ $t('vault.obCurrent', { name: progress.current }) }}</text>
      </view>
      <view v-if="job.status === 'paused' && job.error" class="vob-alert">
        <text>{{ errorText }}</text>
      </view>
      <view class="vob-list vob-list-live">
        <view v-for="i in liveItems" :key="i.path" class="vob-list-row">
          <text class="vob-state" :class="'s-' + i.state">{{ stateMark(i.state) }}</text>
          <text class="vob-list-name">{{ i.title || i.path }}</text>
          <text v-if="i.reason" class="vob-list-why">{{ $t(reasonKey(i.reason)) }}</text>
        </view>
      </view>
      <text v-if="job.status === 'running'" class="vob-note">{{ $t('vault.obBackground') }}</text>
      <view class="vob-actions">
        <button v-if="job.status === 'running'" class="vob-btn" :disabled="busy" @tap="pause">{{ $t('vault.obPause') }}</button>
        <button v-else class="vob-btn vob-btn-primary" :disabled="busy" @tap="resume">{{ $t('vault.obResume') }}</button>
        <button v-if="job.status === 'paused' && job.destinationChanged" class="vob-btn" :disabled="busy" @tap="pickSource">{{ $t('vault.obChooseAnother') }}</button>
      </view>
    </view>

    <!-- 5. 成果 -->
    <view v-else-if="stage === 'reveal' && job" class="vob-reveal">
      <text class="vob-eyebrow">{{ $t('vault.obDoneEyebrow') }}</text>
      <text class="vob-title vob-title-xl">{{ $t('vault.obDoneTitle') }}</text>
      <text class="vob-lead">{{ $t('vault.obDoneLead', { name: job.sourceName }) }}</text>
      <view class="vob-stats">
        <view class="vob-stat"><text class="vob-stat-num">{{ stats.notes }}</text><text class="vob-stat-label">{{ $t('vault.obStatNotes') }}</text></view>
        <view class="vob-stat"><text class="vob-stat-num">{{ stats.topics }}</text><text class="vob-stat-label">{{ $t('vault.obStatTopics') }}</text></view>
        <view class="vob-stat"><text class="vob-stat-num">{{ stats.links }}</text><text class="vob-stat-label">{{ $t('vault.obStatLinks') }}</text></view>
      </view>
      <view class="vob-chips">
        <view v-for="f in job.folders" :key="f.name" class="vob-chip vob-chip-topic">
          <text>{{ f.name }}</text><text class="vob-chip-num">{{ f.count }}</text>
        </view>
      </view>
      <view class="vob-panes">
        <view class="vob-pane">
          <text class="vob-pane-label">{{ $t('vault.obTocLabel') }}</text>
          <div class="vob-md markdown-body" @click="onPreviewClick" v-html="indexHtml"></div>
        </view>
        <view class="vob-pane">
          <text class="vob-pane-label">{{ $t('vault.obSampleLabel') }}</text>
          <div class="vob-md markdown-body" @click="onPreviewClick" v-html="sampleHtml"></div>
        </view>
      </view>
      <view v-if="failed.length" class="vob-skipped">
        <view class="vob-quiet vob-inline" role="button" @tap="showSkipped = !showSkipped">
          {{ $t('vault.obNotOrganised', { count: failed.length }) }} {{ showSkipped ? '▾' : '▸' }}
        </view>
        <view v-if="showSkipped" class="vob-list">
          <view v-for="s in failed" :key="s.path" class="vob-list-row">
            <text class="vob-list-name">{{ s.path }}</text>
            <text class="vob-list-why">{{ $t(s.reasonKey) }}</text>
          </view>
        </view>
      </view>
      <text class="vob-section">{{ $t('vault.obNextTitle') }}</text>
      <view class="vob-next">
        <view class="vob-next-item vob-next-primary" role="button" @tap="openVault">
          <text class="vob-choice-title">{{ $t('vault.obNextOpen') }}</text>
          <text class="vob-choice-text">{{ $t('vault.obNextOpenHint') }}</text>
        </view>
        <view class="vob-next-item" role="button" @tap="askAi">
          <text class="vob-choice-title">{{ $t('vault.obNextAsk') }}</text>
          <text class="vob-choice-text">{{ askPrompt }}</text>
        </view>
        <view class="vob-next-item" role="button" @tap="invite">
          <text class="vob-choice-title">{{ $t('vault.obNextInvite') }}</text>
          <text class="vob-choice-text">{{ $t('vault.obNextInviteHint') }}</text>
        </view>
      </view>
    </view>
  </scroll-view>
</template>

<script>
import MarkdownIt from 'markdown-it'
import { withExternalLinkAttrs } from '@/utils/markdownRenderer.js'
import { taskListPlugin } from '@/utils/markdownTaskList.js'
import { wikiLinkPlugin } from '@/utils/vaultLinks.js'
import { host } from '@/services/host.js'
import { showDialog } from '@/utils/dialog.js'
import {
  scanVaultOnboarding, startVaultOnboarding, resumeVaultOnboarding, pauseVaultOnboarding, getVaultOnboarding,
  dismissVaultOnboarding, setVaultLocation, readVaultNote, resolveVaultLink, vaultRawUrl,
} from '@/services/api.js'
import { vaultErrorText } from './vaultTree.js'
import {
  onboardingStage, costText, kindRows, skipReasonKey, progressOf, revealStats, failedItems, askAiPrompt,
  placeText, askDestination,
} from './vaultOnboarding.js'

const POLL_MS = 1500

export default {
  name: 'VaultOnboarding',
  emits: ['close', 'open-note', 'adopted'],
  // 首页「放入一个文件夹…」直接从选文件夹开始，不再先问「是否已有知识库」（dev-board#2472）
  props: { startAt: { type: String, default: '' } },
  // 工作台注入：「问 AI」发到当前项目的对话；「邀请同事」打开设置里的团队页。没有注入（薄壳页）就不显示这两项的效果
  inject: {
    askVaultAi: { default: null },
    openTeamSettings: { default: null },
    flushVaultEditor: { default: null },
  },
  data() {
    return {
      stage: 'loading',
      job: null,
      scan: null,
      busy: false,
      showSkipped: false,
      indexHtml: '',
      sampleHtml: '',
      samplePath: '',
      exampleKeys: ['vault.obExampleTemplates', 'vault.obExampleGuides', 'vault.obExampleMemos', 'vault.obExampleCases'],
      whatKeys: ['vault.obWhat1', 'vault.obWhat2', 'vault.obWhat3'],
    }
  },
  computed: {
    kinds() { return kindRows(this.scan && this.scan.kinds) },
    cost() { return costText(this.scan && this.scan.estimate, this.$t) },
    progress() { return progressOf(this.job) },
    stats() { return revealStats(this.job) },
    failed() { return failedItems(this.job) },
    askPrompt() { return askAiPrompt(this.samplePath, this.$t) },
    liveItems() {
      const items = (this.job && this.job.items) || []
      return items.filter((i) => !(i.state === 'skipped' && ['unsupported', 'too_large', 'limit', 'protected'].includes(i.reason)))
    },
    errorText() {
      const j = this.job || {}
      if (j.error === 'ai_unavailable') return j.errorMessage ? this.$t('vault.obErrAiDetail', { message: j.errorMessage }) : this.$t('vault.obErrAi')
      if (j.error === 'source_missing') return this.$t('vault.obErrSource')
      if (j.error === 'vault_changed') return this.$t('vault.obErrChanged')
      return this.$t('vault.obErrGeneric')
    },
  },
  created() {
    this._md = withExternalLinkAttrs(new MarkdownIt({ html: false, linkify: true, typographer: true })).use(taskListPlugin)
    this._md.use(wikiLinkPlugin, { rawUrl: (target) => vaultRawUrl(target) })
  },
  async mounted() {
    try { this.job = await getVaultOnboarding() } catch (_) { this.job = null }
    const stage = onboardingStage(this.job)
    this.enter(stage === 'ask' && this.startAt ? this.startAt : stage)
  },
  beforeUnmount() {
    clearTimeout(this._poll)
    this._gone = true
  },
  methods: {
    reasonKey: skipReasonKey,
    placeText(place) { return placeText(place, this.$t) },
    stateMark(state) {
      return { read: '✓', written: '✓', skipped: '–', failed: '!', pending: '·' }[state] || '·'
    },
    toast(e) {
      const text = e && e.data && e.data.error === 'ai_unavailable' && e.data.message ? e.data.message : vaultErrorText(e, this.$t)
      uni.showToast({ title: text, icon: 'none', duration: 4000 })
    },
    enter(stage) {
      this.stage = stage
      if (stage === 'progress') this.schedulePoll()
      if (stage === 'reveal') this.loadReveal()
    },
    schedulePoll() {
      clearTimeout(this._poll)
      if (this._gone || !this.job || this.job.status !== 'running') return
      this._poll = setTimeout(() => this.poll(), POLL_MS)
    },
    async poll() {
      try {
        const job = await getVaultOnboarding()
        if (this._gone) return
        this.job = job
        if (!job) { this.enter('ask'); return }
        if (job.status === 'done') { this.enter('reveal'); return }
      } catch (_) { /* 下一拍再看 */ }
      this.schedulePoll()
    },

    async adoptExisting() {
      if (!host.fs || typeof host.fs.showOpenDialog !== 'function') return
      let picked
      try {
        const res = await host.fs.showOpenDialog({ title: this.$t('vault.obHaveVaultPicker'), properties: ['openDirectory'] })
        if (!res || res.canceled || !res.filePaths || !res.filePaths.length) return
        picked = res.filePaths[0]
      } catch (_) { return }
      this.busy = true
      try {
        if (this.flushVaultEditor && !(await this.flushVaultEditor())) {
          uni.showToast({ title: this.$t('vault.settingsSaveNoteFirst'), icon: 'none', duration: 4000 })
          return
        }
        try {
          await setVaultLocation(picked, false)
        } catch (e) {
          if (!(e && e.data && e.data.error === 'confirm_non_empty')) throw e
          const r = await showDialog({ title: this.$t('vault.settingsTitle'), content: this.$t('vault.confirmAdoptFolder', { path: picked }) })
          if (!r || !r.confirm) return
          await setVaultLocation(picked, true)
        }
        uni.showToast({ title: this.$t('vault.obAdopted'), icon: 'none' })
        this.$emit('adopted')
      } catch (e) {
        this.toast(e)
      } finally {
        this.busy = false
      }
    },

    async pickSource() {
      if (!host.fs || typeof host.fs.showOpenDialog !== 'function') return
      let picked
      try {
        const res = await host.fs.showOpenDialog({ title: this.$t('vault.obPickerTitle'), properties: ['openDirectory', 'createDirectory'] })
        if (!res || res.canceled || !res.filePaths || !res.filePaths.length) return
        picked = res.filePaths[0]
      } catch (_) { return }
      this.busy = true
      try {
        this.scan = await scanVaultOnboarding(picked)
        this.showSkipped = false
        this.stage = 'confirm'
      } catch (e) {
        this.toast(e)
      } finally {
        this.busy = false
      }
    },

    async start() {
      if (!this.scan) return
      this.busy = true
      try {
        this.job = await startVaultOnboarding(this.scan.source, this.scan.destination && this.scan.destination.number)
        this.enter(onboardingStage(this.job))
      } catch (e) {
        this.toast(e)
        // 知识库换了：把新的目的地显示出来，由人再点一次「开始」
        if (e && e.data && e.data.error === 'vault_changed') {
          try { this.scan = await scanVaultOnboarding(this.scan.source) } catch (_) { this.stage = 'prepare' }
        }
      } finally {
        this.busy = false
      }
    },
    async pause() {
      this.busy = true
      try { this.job = (await pauseVaultOnboarding()) || this.job } catch (e) { this.toast(e) } finally { this.busy = false }
      this.schedulePoll()
    },
    async resume() {
      this.busy = true
      try {
        this.job = (await getVaultOnboarding()) || this.job
        let confirmed
        if (this.job.destinationChanged) {
          const r = await showDialog({
            title: this.$t('vault.obPausedTitle'),
            content: askDestination(this.job, this.$t),
            confirmText: this.$t(this.job.current && this.job.current.team ? 'vault.obSaveTeam' : 'vault.obSavePersonal'),
            danger: true, // 焦点落在「取消」上
          })
          if (!r || !r.confirm) return
          confirmed = this.job.current && this.job.current.number
        }
        this.job = await resumeVaultOnboarding(confirmed)
        this.enter(onboardingStage(this.job))
      } catch (e) {
        this.toast(e)
        try { this.job = await getVaultOnboarding() } catch (_) { /* 保持原样 */ }
      } finally {
        this.busy = false
      }
    },

    render(content) {
      // 属性区（标签、来源）不进预览
      const body = String(content || '').replace(/^---\n[\s\S]*?\n---\n/, '')
      return this._md.render(body)
    },
    async loadReveal() {
      const job = this.job
      if (!job) return
      try {
        if (job.indexPath) this.indexHtml = this.render((await readVaultNote(job.indexPath)).content)
      } catch (_) { this.indexHtml = '' }
      const first = (job.featured && job.featured[0]) || ''
      if (first) await this.showSample(first)
    },
    async showSample(path) {
      try {
        const note = await readVaultNote(path)
        this.samplePath = path
        this.sampleHtml = this.render(note.content)
      } catch (_) { /* 留着上一篇 */ }
    },
    /** 预览里点 [[链接]]：在右侧示例栏里打开那篇，让人顺着关联一路点下去。 */
    async onPreviewClick(event) {
      const a = event.target && event.target.closest ? event.target.closest('a.vault-link') : null
      if (!a) return
      event.preventDefault()
      try {
        const r = await resolveVaultLink(a.getAttribute('data-vault-target') || '', '')
        if (r && r.path && /\.md$/i.test(r.path)) {
          if (this.job && r.path === this.job.indexPath) this.indexHtml = this.render((await readVaultNote(r.path)).content)
          else await this.showSample(r.path)
        }
      } catch (_) { /* 解析不到就不动 */ }
    },

    async finish() {
      try { await dismissVaultOnboarding() } catch (_) { /* 只是清进度文件 */ }
    },
    async openVault() {
      const path = (this.job && this.job.indexPath) || ''
      await this.finish()
      this.$emit('open-note', path)
    },
    async askAi() {
      const prompt = this.askPrompt
      if (this.askVaultAi) await this.askVaultAi(prompt)
    },
    invite() {
      if (this.openTeamSettings) this.openTeamSettings()
    },
  },
}
</script>

<style scoped>
.vob { height: 100%; box-sizing: border-box; background: var(--awd-bg); }
.vob-card, .vob-reveal { display: flex; flex-direction: column; max-width: 720px; margin: 0 auto; padding: 48px 32px 40px; box-sizing: border-box; }
.vob-reveal { max-width: 1040px; padding-top: 36px; }
.vob-eyebrow { font-size: var(--awd-panel-fs-meta); letter-spacing: 0.08em; color: var(--awd-gold-text); margin-bottom: 10px; }
.vob-title { font-family: var(--awd-font-serif); font-size: var(--awd-font-size-title); font-weight: 600; color: var(--awd-text); line-height: 1.35; }
.vob-title-xl { font-size: calc(var(--awd-font-size-title) * 1.35); }
.vob-lead { margin-top: 10px; font-size: var(--awd-font-size-body); color: var(--awd-text-2); line-height: 1.7; }
.vob-path { direction: ltr; unicode-bidi: isolate; text-align: start; font-size: var(--awd-panel-fs-meta); color: var(--awd-text-3); word-break: break-all; }
.vob-choices { display: grid; grid-template-columns: 1fr 1fr; gap: 14px; margin-top: 28px; }
.vob-choice, .vob-next-item { display: flex; flex-direction: column; gap: 8px; padding: 20px; border: 1px solid var(--awd-border); border-radius: var(--awd-radius-lg); background: var(--awd-surface); cursor: pointer; transition: border-color var(--awd-motion-fast), box-shadow var(--awd-motion-fast); }
.vob-choice:hover, .vob-next-item:hover { border-color: var(--awd-border-strong); box-shadow: var(--awd-shadow-sm); }
.vob-choice-primary, .vob-next-primary { border-color: var(--awd-accent); box-shadow: 0 0 0 1px var(--awd-accent-soft); }
.vob-choice-title { font-size: var(--awd-font-size-body); font-weight: 600; color: var(--awd-text); }
.vob-choice-text { font-size: var(--awd-panel-fs); color: var(--awd-text-2); line-height: 1.6; }
.vob-quiet { margin-top: 20px; font-size: var(--awd-panel-fs); color: var(--awd-text-3); cursor: pointer; align-self: flex-start; }
.vob-inline { margin-top: 0; }
.vob-examples { display: grid; grid-template-columns: 1fr 1fr; gap: 10px 18px; margin-top: 24px; }
.vob-example { display: flex; align-items: center; gap: 10px; font-size: var(--awd-font-size-body); color: var(--awd-text); }
.vob-example-mark { width: 6px; height: 6px; border-radius: 50%; background: var(--awd-gold); flex: none; }
.vob-note { margin-top: 18px; font-size: var(--awd-panel-fs); color: var(--awd-text-3); line-height: 1.6; }
.vob-actions { display: flex; gap: 10px; margin-top: 28px; }
.vob-btn { margin: 0; height: var(--awd-control-height); line-height: var(--awd-control-height); padding: 0 18px; font-size: var(--awd-panel-fs); border-radius: var(--awd-radius-md); border: 1px solid var(--awd-border); background: var(--awd-surface); color: var(--awd-text); }
.vob-btn-primary { background: var(--awd-accent); border-color: var(--awd-accent); color: var(--awd-text-on-accent); }
.vob-chips { display: flex; flex-wrap: wrap; gap: 8px; margin-top: 18px; }
.vob-chip { display: flex; align-items: baseline; gap: 6px; padding: 6px 12px; border-radius: 999px; background: var(--awd-surface-2); font-size: var(--awd-panel-fs); color: var(--awd-text-2); }
.vob-chip-num { font-weight: 600; color: var(--awd-text); font-variant-numeric: tabular-nums; }
.vob-chip-topic { background: var(--awd-accent-wash); color: var(--awd-accent-text); }
.vob-skipped { margin-top: 14px; }
.vob-list { margin-top: 8px; border: 1px solid var(--awd-border-subtle); border-radius: var(--awd-radius-md); max-height: 220px; overflow-y: auto; }
.vob-list-live { margin-top: 18px; max-height: 300px; }
.vob-list-row { display: flex; align-items: center; gap: 10px; padding: 7px 12px; font-size: var(--awd-panel-fs); border-bottom: 1px solid var(--awd-border-subtle); }
.vob-list-row:last-child { border-bottom: none; }
.vob-list-name { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; color: var(--awd-text); }
.vob-list-why { color: var(--awd-text-3); flex: none; }
.vob-state { width: 14px; text-align: center; color: var(--awd-text-3); flex: none; }
.vob-state.s-read, .vob-state.s-written { color: var(--awd-accent); }
.vob-state.s-failed { color: var(--awd-warning-text); }
.vob-section { margin-top: 30px; font-size: var(--awd-panel-fs-sec); font-weight: 600; color: var(--awd-text-2); }
.vob-steps { display: flex; flex-direction: column; gap: 12px; margin-top: 12px; }
.vob-step { display: flex; align-items: flex-start; gap: 12px; }
.vob-step-num { flex: none; width: 22px; height: 22px; line-height: 22px; text-align: center; border-radius: 50%; background: var(--awd-accent-wash); color: var(--awd-accent-text); font-size: var(--awd-panel-fs-meta); font-weight: 600; }
.vob-step-text { font-size: var(--awd-font-size-body); color: var(--awd-text); line-height: 1.6; }
.vob-assure { display: flex; flex-direction: column; gap: 6px; margin-top: 24px; padding: 14px 16px; border-radius: var(--awd-radius-md); background: var(--awd-surface-2); font-size: var(--awd-panel-fs); color: var(--awd-text-2); line-height: 1.6; }
.vob-cost { color: var(--awd-text-2); font-weight: 400; }
.vob-bar { margin-top: 24px; height: 6px; border-radius: 3px; background: var(--awd-surface-3); overflow: hidden; }
.vob-bar-fill { height: 100%; background: var(--awd-accent); border-radius: 3px; transition: width var(--awd-motion-base); }
.vob-bar-meta { display: flex; justify-content: space-between; gap: 12px; margin-top: 8px; font-size: var(--awd-panel-fs); color: var(--awd-text-2); font-variant-numeric: tabular-nums; }
.vob-current { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; color: var(--awd-text-3); }
.vob-alert { margin-top: 16px; padding: 10px 14px; border-radius: var(--awd-radius-md); background: var(--awd-warning-soft); color: var(--awd-warning-text); font-size: var(--awd-panel-fs); }
.vob-stats { display: flex; gap: 40px; margin-top: 26px; }
.vob-stat { display: flex; flex-direction: column; }
.vob-stat-num { font-family: var(--awd-font-serif); font-size: calc(var(--awd-font-size-title) * 1.6); font-weight: 600; color: var(--awd-text); font-variant-numeric: tabular-nums; line-height: 1.1; }
.vob-stat-label { margin-top: 4px; font-size: var(--awd-panel-fs); color: var(--awd-text-3); }
.vob-panes { display: grid; grid-template-columns: 1fr 1fr; gap: 16px; margin-top: 22px; }
.vob-pane { display: flex; flex-direction: column; min-width: 0; border: 1px solid var(--awd-border); border-radius: var(--awd-radius-lg); background: var(--awd-surface); box-shadow: var(--awd-shadow-card); overflow: hidden; }
.vob-pane-label { padding: 10px 16px; font-size: var(--awd-panel-fs-meta); letter-spacing: 0.06em; color: var(--awd-text-3); border-bottom: 1px solid var(--awd-border-subtle); }
.vob-md { padding: 4px 18px 16px; max-height: 420px; overflow-y: auto; font-size: var(--awd-panel-fs); line-height: 1.7; color: var(--awd-text); }
.vob-md :deep(a.vault-link) { color: var(--awd-accent-text); text-decoration: none; border-bottom: 1px solid var(--awd-accent-soft); cursor: pointer; }
.vob-md :deep(h1) { font-family: var(--awd-font-serif); font-size: var(--awd-font-size-body); }
.vob-md :deep(h2) { font-size: var(--awd-panel-fs); margin-top: 16px; }
.vob-md :deep(blockquote) { margin: 8px 0; padding-inline-start: 12px; border-inline-start: 3px solid var(--awd-gold-line); color: var(--awd-text-2); }
.vob-next { display: grid; grid-template-columns: repeat(3, 1fr); gap: 12px; margin-top: 12px; }
@media (max-width: 760px) {
  .vob-choices, .vob-examples, .vob-panes, .vob-next { grid-template-columns: 1fr; }
}
</style>
