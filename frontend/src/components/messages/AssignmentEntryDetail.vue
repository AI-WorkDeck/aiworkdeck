<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 交办回报（dev-board#2509）：消息中心详情区里，一次交办运行的结果。画在宿主的 notice-paper 里，自己不再套卡片。 -->
<template>
  <div class="aed">
    <header>
      <div class="aed-source">
        <span>{{ sourceText }}</span>
        <span v-if="chip.text && !(quietState && saidBelow)" class="aed-state" :class="'is-' + chip.tone">{{ chip.text }}</span>
      </div>
      <h3 dir="auto">{{ notice.title || (entry && entry.assignmentTitle) }}</h3>
    </header>

    <p v-if="loading && !entry" class="aed-status" role="status">{{ $t('common.loading') }}</p>
    <p v-else-if="loadError && !entry" class="aed-error" role="alert">
      <span>{{ loadError }}</span>
      <component :is="'button'" type="button" class="aed-btn" @click="load">{{ $t('common.retry') }}</component>
    </p>

    <template v-if="entry">
      <template v-if="entry.status === 'FAILED'">
        <p class="aed-body" dir="auto">{{ (entry.failure && entry.failure.message) || notice.body }}</p>
        <p v-if="entry.pausedAssignment && !failureSaysWhere" class="aed-note">{{ $t('assignments.entry.pausedNote') }}</p>
      </template>
      <template v-else>
        <p v-if="entry.did" class="aed-body" dir="auto">{{ entry.did }}</p>
        <component :is="'button'" v-if="entry.outputFile" type="button" class="aed-file" :disabled="opening" :title="entry.outputFile.name" @click="$emit('open-file')">
          <svg v-if="outputFileSvg" class="aed-file-icon" :viewBox="outputFileSvg.viewBox" aria-hidden="true">
            <path v-for="(p, i) in outputFileSvg.paths" :key="i" :d="p.d" :fill="p.fill" />
          </svg>
          <svg v-else class="aed-file-icon" viewBox="0 0 24 24" fill="none" aria-hidden="true"><path v-for="(d, i) in docIcon" :key="i" :d="d" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round" /></svg>
          <span class="aed-file-name" dir="auto"><span class="aed-file-stem">{{ draftNameParts.stem }}</span><span v-if="draftNameParts.tail" class="aed-file-tail">{{ draftNameParts.tail }}</span></span>
          <span class="aed-file-open">{{ $t('assignments.entry.openDraft') }}<span class="aed-file-chevron rtl-flip" aria-hidden="true">›</span></span>
        </component>
        <component :is="'button'" v-else-if="revisionProposal && revisionProposal.fileId" type="button" class="aed-file aed-revision-file" :disabled="opening" :title="revisionProposal.fileName || ''" @click="openRevisions(false)">
          <svg v-if="revisionFileSvg" class="aed-file-icon" :viewBox="revisionFileSvg.viewBox" aria-hidden="true">
            <path v-for="(p, i) in revisionFileSvg.paths" :key="i" :d="p.d" :fill="p.fill" />
          </svg>
          <svg v-else class="aed-file-icon" viewBox="0 0 24 24" fill="none" aria-hidden="true"><path v-for="(d, i) in docIcon" :key="i" :d="d" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round" /></svg>
          <span class="aed-file-name" dir="auto">
            <span class="aed-file-stem">{{ revisionProposal.fileName || $t('assignments.entry.revisionDocument') }}</span>
            <span v-if="revisionEditCount > 0" class="aed-rev-count">{{ $t('assignments.entry.revisionCount', { count: revisionEditCount }, revisionEditCount) }}</span>
          </span>
          <span class="aed-file-open">{{ $t(hasRevisionProposal ? 'assignments.entry.openRevisions' : 'assignments.entry.openFile') }}<span class="aed-file-chevron rtl-flip" aria-hidden="true">›</span></span>
        </component>
        <section v-if="previewEdits.length" class="aed-revisions">
          <p class="aed-remarks-label">{{ $t('assignments.entry.revisionPreviewLabel') }}</p>
          <ul class="aed-rev-list">
            <li v-for="(ed, idx) in previewEdits" :key="idx" class="aed-rev-item">
              <div class="aed-rev-diff">
                <span class="aed-rev-find">{{ trimEditText(ed.find) }}</span>
                <span class="aed-rev-arrow rtl-flip" aria-hidden="true">→</span>
                <span class="aed-rev-replace">{{ ed.replace ? trimEditText(ed.replace) : $t('assignments.entry.revisionDelete') }}</span>
              </div>
              <p v-if="ed.reason" class="aed-rev-reason">{{ trimEditText(ed.reason, 120) }}</p>
            </li>
          </ul>
          <component :is="'button'" v-if="allEdits.length > 5" type="button" class="aed-link" @click="editsExpanded = !editsExpanded">
            {{ editsExpanded ? $t('assignments.entry.remarksLess') : $t('assignments.entry.revisionShowAll', { count: allEdits.length }) }}
          </component>
        </section>
        <p v-if="isStaleRevision" class="aed-note aed-stale-note">{{ $t('assignments.entry.revisionStaleNote') }}</p>
        <p v-if="entry.needs" class="aed-body aed-needs" dir="auto">{{ entry.needs }}</p>
      </template>
      <!-- 助理说明（dev-board#2509 / 复审 19 跟进 2）：模型在回报块 <remarks> 里写给律师看的简短提醒，不进文件；长了先收起，原地展开 -->
      <section v-if="remarks" class="aed-remarks">
        <p class="aed-remarks-label">{{ $t('assignments.entry.remarksLabel') }}</p>
        <p :id="remarksId" class="aed-remarks-text" dir="auto" :class="{ 'is-clamped': remarksLong && !remarksOpen }">{{ remarks }}</p>
        <component :is="'button'" v-if="remarksLong" type="button" class="aed-link" :aria-expanded="remarksOpen ? 'true' : 'false'" :aria-controls="remarksId" @click="remarksOpen = !remarksOpen">{{ remarksOpen ? $t('assignments.entry.remarksLess') : $t('assignments.entry.remarksMore') }}</component>
      </section>
      <!-- 读取提前收起，没读完（后端 stoppedReadingAtLimit + stoppedReadingReason）：花费上限、步数上限、逐份核查各说各的 -->
      <p v-if="entry.stoppedReadingAtLimit" class="aed-note aed-stopped-reading">{{ $t(stoppedReadingKey(entry)) }}</p>
      <p v-if="entry.answeredModel" class="aed-note aed-answered-model">{{ $t('chat.answeredByModel', { name: entry.answeredModel }) }}</p>
      <p v-if="waitingFiles" class="aed-note">{{ $t('assignments.entry.waitingFiles', { count: waitingFiles }, waitingFiles) }}</p>
      <p v-if="unreadableFiles" class="aed-note">{{ $t('assignments.entry.unreadableFiles', { count: unreadableFiles }, unreadableFiles) }}</p>
      <p v-if="metaText" class="aed-meta">{{ metaText }}</p>

      <div v-if="actions.length" class="aed-actions-wrap">
        <footer class="aed-footer">
          <component :is="'button'" v-for="action in actions" :key="action.key" type="button" class="aed-btn" :class="{ primary: action.primary }" :disabled="busy" @click="run(action.key)">{{ action.label }}</component>
        </footer>
        <!-- 拍摄走查 s1 #22/#23 & Slice 2 SF-4：仅在有待审修订或草稿文件时说明流向；0 修订运行不误导 -->
        <p v-if="actions.some(action => action.key === 'accept' || action.key === 'acceptRevision') && (hasPendingRevision || entry.outputFile)" class="aed-note aed-decision-note">{{ $t(hasPendingRevision ? 'assignments.entry.revisionDecisionNote' : 'assignments.entry.decisionNote') }}</p>
      </div>
      <p v-else-if="entry.decision === 'ACCEPTED'" class="aed-settled-cue" role="status">
        <span class="aed-settled-check" aria-hidden="true">✓</span>
        <span>{{ $t(hasRevisionProposal ? 'assignments.entry.revisionAcceptedCue' : (entry.outputFile ? 'assignments.entry.acceptedCue' : 'assignments.entry.accepted')) }}</span>
      </p>
      <div v-else-if="entry.decision === 'IGNORED' && entry.status !== 'FAILED' && !retried" class="aed-settled-cue is-ignored" role="status">
        <span>{{ $t('assignments.entry.ignored') }}</span>
        <component :is="'button'" v-if="!revisionProposal || !revisionProposal.id" type="button" class="aed-undo-btn" :disabled="busy" @click="run('undo')">{{ $t('assignments.entry.undoIgnore') }}</component>
      </div>
      <p v-if="actionError" class="aed-error" role="alert"><span>{{ actionError }}</span></p>
    </template>
  </div>
</template>

<script>
import { ICONS } from '@/config/icons.js'
import { getAssignmentEntry, decideAssignmentEntry, retryAssignmentEntry } from '@/services/assignments.js'
import { entryStateLabel, entryTriggerText, costText, shortDateTime, splitFilenameSuffix } from '@/utils/assignmentFormat.js'
import { errorText } from '@/utils/errorToast.js'
import { topUpClosed } from '@/utils/siteLinks.js'
import { requireRecharge } from '@/utils/requireAccount.js'
import { getAppLanguage } from '@/utils/appLanguage.js'

// Failures that another try cannot fix: over the monthly cap, the chosen model is unavailable, or the instruction kept
// failing and was paused (ERROR): lead to the list, where 恢复 is.
const LIST_FIRST = ['CAP', 'CAP_LOW', 'CAP_UNCONFIRMED', 'CAP_DURING_RUN', 'COST_UNKNOWN', 'MODEL_GONE', 'ERROR']
// Their failure text already says to resume from the 交办 list; the generic paused note would say it twice.
const SAYS_WHERE_TO_RESUME = ['NO_BALANCE', 'NOT_SIGNED_IN', 'COST_UNKNOWN', 'MODEL_GONE', 'ERROR', 'CAP_DURING_RUN', 'CAP_LOW']
const failureCodeOf = entry => String(entry.failureCode || (entry.failure && entry.failure.code) || '').toUpperCase()

// The run id: the notice target carries it; older payloads only have it at the end of the notice id ('assignment:<runId>').
const entryIdOf = notice => {
  const fromTarget = notice?.target?.recordId
  if (fromTarget != null && /^\d+$/.test(String(fromTarget))) return String(fromTarget)
  const match = /(?:^|:)assignment:(\d+)$/.exec(String(notice?.id || ''))
  return match ? match[1] : ''
}

// 与 FileTypeIcon.vue 保持逐像素一致的 Office 文档图标（W/X/P），让消息中心附件条与资源管理器图标完全统一（Round-8 P1 #4b）。
const OFFICE_BODY_PATH = 'M895.969 336.015l0 575.953c0 26.497-21.498 47.995-47.998 47.995L176.028 959.963c-26.498 0-47.996-21.498-47.996-47.995L128.032 112.033c0-26.498 21.499-47.996 47.996-47.996L623.99 64.037c26.498 0 63.494 15.499 81.994 33.997l155.986 155.987C880.469 272.52 895.969 309.517 895.969 336.015zM831.973 384.011 623.99 384.011c-26.498 0-47.996-21.499-47.996-47.996L575.994 128.032 192.026 128.032l0 767.936 639.946 0L831.972 384.011zM639.99 320.016l187.984 0c-3-8.5-7.5-16.999-11-20.499L660.488 143.03c-3.5-3.5-12-7.999-20.498-10.999L639.99 320.016z'
const OFFICE_BADGE_PATHS = {
  word: { d: 'M783.309 439.426 612.254 800l-102.52 0-18.691-214.441-1.133 0L390.223 800 286.287 800l-45.596-360.574 103.652 0 11.045 227.695 1.133 0 103.936-227.695 104.219 0 16.992 224.977 1.133 0 82.412-224.977L783.309 439.426z', fill: '#7E94B3' },
  excel: { d: 'M569.09 800l-56.717-88.062L455.656 800 319.833 800l125.375-192.54L319.833 415.667 454.91 415.667l57.463 88.061 56.717-88.061 135.076 0L580.285 607.46 704.166 800 569.09 800z', fill: '#5CA67D' },
  ppt: { d: 'M458.56 832l-92.027 0L366.533 361.855l116.89 0c29.708 0 53.118 1.615 70.231 4.843 17.114 3.229 30.944 8.396 41.493 15.5 19.374 13.133 34.601 30.464 45.69 51.987 11.085 21.529 16.629 44.561 16.629 69.102 0 44.994-14.854 80.942-44.56 107.849-29.708 26.912-69.747 40.362-120.12 40.362L458.56 651.498 458.56 832zM458.56 572.064l24.217 0c25.616 0 45.257-5.54 58.93-16.63 13.668-11.085 20.505-26.962 20.505-47.628 0-21.312-6.62-37.184-19.859-47.628-13.237-10.439-33.313-15.661-60.221-15.661L458.56 444.517 458.56 572.064z', fill: '#B38F7E' },
}
const officeBadgeSvgFor = (typeOrName) => {
  const raw = String(typeOrName || '').trim().toLowerCase()
  const dot = raw.lastIndexOf('.')
  const ext = dot >= 0 ? raw.slice(dot + 1) : raw
  const badge = (ext === 'doc' || ext === 'docx') ? OFFICE_BADGE_PATHS.word
    : (ext === 'xls' || ext === 'xlsx') ? OFFICE_BADGE_PATHS.excel
      : (ext === 'ppt' || ext === 'pptx') ? OFFICE_BADGE_PATHS.ppt : null
  if (!badge) return null
  return { viewBox: '0 0 1024 1024', paths: [{ d: OFFICE_BODY_PATH, fill: 'var(--awd-text-2)' }, badge] }
}

export default {
  name: 'AssignmentEntryDetail',
  props: {
    notice: { type: Object, required: true },
    opening: { type: Boolean, default: false },
    canOpenAssignments: { type: Boolean, default: false },
    suppressAcceptToast: { type: Boolean, default: false },
    // 助理的「待你决定」（dev-board#2588）：分页名已经说了状态，结果也写在按钮的位置，标题旁不再说一遍
    quietState: { type: Boolean, default: false },
  },
  emits: ['open-file', 'open-assignments', 'decided', 'loaded'],
  data: () => ({ entry: null, loading: false, loadError: '', busy: false, actionError: '', retried: false, remarksOpen: false, editsExpanded: false }),
  computed: {
    docIcon() { return ICONS.doc },
    outputFileSvg() {
      const f = this.entry && this.entry.outputFile
      return officeBadgeSvgFor((f && (f.fileType || f.name)) || 'docx')
    },
    revisionFileSvg() {
      const rp = this.revisionProposal
      return officeBadgeSvgFor((rp && (rp.fileType || rp.fileName)) || 'docx')
    },
    draftNameParts() {
      const name = this.entry && this.entry.outputFile && this.entry.outputFile.name
      return typeof splitFilenameSuffix === 'function' ? splitFilenameSuffix(name) : { stem: String(name || ''), tail: '' }
    },
    t() { return this.$t.bind(this) },
    revisionProposal() {
      const rp = this.entry && this.entry.revisionProposal
      return rp && typeof rp === 'object' ? rp : null
    },
    revisionEditCount() {
      const rp = this.revisionProposal
      if (!rp) return 0
      const count = Number(rp.editCount)
      return Number.isFinite(count) && count > 0 ? count : (Array.isArray(rp.edits) ? rp.edits.length : 0)
    },
    allEdits() {
      const rp = this.revisionProposal
      return rp && Array.isArray(rp.edits) ? rp.edits : []
    },
    previewEdits() {
      return this.editsExpanded ? this.allEdits : this.allEdits.slice(0, 5)
    },
    hasRevisionProposal() {
      return !!(this.revisionProposal && this.revisionProposal.id != null)
    },
    hasPendingRevision() {
      return !!(this.hasRevisionProposal && this.revisionProposal.status === 'PENDING' && this.revisionEditCount > 0)
    },
    isStaleRevision() {
      return !!(this.revisionProposal && this.revisionProposal.status === 'STALE')
    },
    chip() {
      if (this.retried) return { text: this.$t('assignments.entry.retried'), tone: 'muted' }
      if (!this.entry) return { text: '', tone: 'muted' }
      return entryStateLabel(this.entry, this.t)
    },
    // 状态已经由分页名或下方那一行说了：待决定、已接受、能撤销的已忽略
    saidBelow() {
      const entry = this.entry
      if (!entry || this.retried) return false
      return entry.decision === 'ACCEPTED' || (entry.status !== 'FAILED' && ['PENDING', 'IGNORED'].includes(entry.decision))
    },
    // 「来自 交办 · <交办标题>」 once the entry carries the assignment's own title; not repeated when it is the heading.
    sourceText() {
      const name = this.notice.sourceName || this.$t('assignments.title')
      const title = this.entry && typeof this.entry.assignmentTitle === 'string' ? this.entry.assignmentTitle.trim() : ''
      return title && title !== this.notice.title ? this.$t('assignments.entry.sourceWithTitle', { name, title }) : this.$t('messageCenter.source', { name })
    },
    // New files that arrived during this run wait for the next one (backend `waitingFiles`).
    waitingFiles() {
      const count = Number(this.entry && this.entry.waitingFiles)
      return Number.isInteger(count) && count > 0 ? count : 0
    },
    // Files of this batch the assistant could not read, each with its own 没能读取 entry (backend `unreadableFiles`, review F14-3).
    unreadableFiles() {
      const count = Number(this.entry && this.entry.unreadableFiles)
      return Number.isInteger(count) && count > 0 ? count : 0
    },
    // The assistant's notes (backend `remarks`): optional caveat inside the report block; not part of the saved file.
    remarks() { const text = this.entry && typeof this.entry.remarks === 'string' ? this.entry.remarks.trim() : ''; return text },
    // Longer than a couple of lines: start collapsed.
    remarksLong() { const text = this.remarks; return text.length > 120 || text.split('\n').length > 2 },
    remarksId() { return 'aed-remarks-' + (this.entry && this.entry.id != null ? this.entry.id : 'x') },
    failureSaysWhere() { return !!this.entry && SAYS_WHERE_TO_RESUME.includes(failureCodeOf(this.entry)) },
    metaText() {
      const entry = this.entry
      if (!entry) return ''
      const locale = getAppLanguage()
      const trigger = typeof entry.triggerLabel === 'string' && entry.triggerLabel.trim() ? entry.triggerLabel.trim() : entryTriggerText(entry.trigger, this.t, locale)
      return [trigger, costText(entry.cost, this.t), shortDateTime(entry.finishedAt || entry.createdAt, this.t, locale)]
        .filter(Boolean).join(' · ')
    },
    actions() {
      const entry = this.entry
      if (!entry || entry.decision !== 'PENDING' || this.retried) return []
      const ignore = { key: 'ignore', label: this.$t('assignments.entry.ignore') }
      if (entry.status === 'FAILED') {
        // Over the monthly cap or the model is gone: retrying hits the same wall. Lead to the list to raise the cap
        // or pick a model instead.
        const code = failureCodeOf(entry)
        // Out of credit: another try fails the same way. Top up (same dialog as the chat notice's 充值), then resume
        // from the list, which picks up the waiting file.
        if (code === 'NO_BALANCE') {
          const list = this.canOpenAssignments ? [{ key: 'list', label: this.$t('assignments.entry.openList') }] : []
          const topUp = !topUpClosed() ? [{ key: 'topUp', label: this.$t('errors.actions.topUp'), primary: true }] : []
          return [...topUp, ...list, ignore]
        }
        if (LIST_FIRST.includes(code) && this.canOpenAssignments) return [{ key: 'list', label: this.$t('assignments.entry.openList'), primary: true }, ignore]
        return entry.canRetry ? [{ key: 'retry', label: this.$t('common.retry'), primary: true }, ignore] : [ignore]
      }
      if (this.isStaleRevision) {
        return [{ key: 'openRevisions', label: this.$t('assignments.entry.openRevisions') }, ignore]
      }
      if (this.hasPendingRevision) {
        return [{ key: 'acceptRevision', label: this.$t('assignments.entry.accept'), primary: true }, ignore]
      }
      return [{ key: 'accept', label: this.$t('assignments.entry.accept'), primary: true }, ignore]
    },
  },
  watch: {
    'notice.id': { immediate: true, handler() { this.entry = null; this.retried = false; this.editsExpanded = false; this.actionError = ''; this.load() } },
  },
  mounted() { this._alive = true },
  beforeUnmount() { this._alive = false; this._serial = (this._serial || 0) + 1 },
  methods: {
    trimEditText(text, max = 72) {
      const s = String(text == null ? '' : text).replace(/\s+/g, ' ').trim()
      return s.length > max ? s.slice(0, max) + '…' : s
    },
    openRevisions(autoApply = false) {
      const rp = this.revisionProposal
      if (!rp || !rp.fileId) return
      this.$emit('open-file', { fileId: rp.fileId, revisionId: rp.id, autoApply: !!autoApply })
    },
    stoppedReadingKey(entry) {
      const reason = String(entry.stoppedReadingReason || '').toUpperCase()
      return reason === 'ROUNDS' ? 'assignments.entry.stoppedReadingRounds'
        : reason === 'REVIEW' ? 'assignments.entry.stoppedReadingReview' : 'assignments.entry.stoppedReading'
    },
    async load() {
      const id = entryIdOf(this.notice)
      const serial = this._serial = (this._serial || 0) + 1
      if (!id) { this.loadError = this.$t('assignments.entry.loadFailed'); return }
      this.loading = true; this.loadError = ''
      try {
        const entry = await getAssignmentEntry(id)
        if (serial !== this._serial) return
        this.entry = entry && typeof entry === 'object' ? entry : null
        if (!this.entry) this.loadError = this.$t('assignments.entry.loadFailed')
        else this.$nextTick(() => { if (this._alive && serial === this._serial) this.$emit('loaded') })
      } catch (error) {
        if (serial === this._serial) this.loadError = errorText(error, this.$t('assignments.entry.loadFailed'))
      } finally {
        if (serial === this._serial) this.loading = false
      }
    },
    // 宿主的列表重读到了这一条：花费或状态与画面上的不同就悄悄重取，就地换掉，展开与滚动位置都不动
    async sync(latest) {
      const shown = this.entry
      if (!shown || !latest || String(shown.id) !== String(latest.id) || this.loading || this.busy || this.retried || this._syncing) return
      const key = entry => JSON.stringify([entry.status, entry.decision, costText(entry.cost, this.t)])
      const wanted = key(latest)
      if (key(shown) === wanted || this._synced === shown.id + wanted) return
      const serial = this._serial, decision = shown.decision
      this._syncing = true
      try {
        const entry = await getAssignmentEntry(shown.id)
        // 这期间换了一条，或律师刚点了接受 / 忽略：这份是旧的
        if (serial !== this._serial || this.entry !== shown || shown.decision !== decision || this.busy || this.retried || !entry || typeof entry !== 'object') return
        this._synced = shown.id + wanted
        this.entry = entry
      } catch (error) {
        // 读不到就留着现在的，下次列表重读再试
      } finally {
        this._syncing = false
      }
    },
    async run(key) {
      const entry = this.entry
      if (!entry || this.busy) return
      if (key === 'topUp') { requireRecharge(); return }
      if (key === 'list') { this.$emit('open-assignments', entry.projectId ?? (this.notice.target && this.notice.target.projectId)); return }
      if (key === 'openRevisions') { this.openRevisions(false); return }
      if (key === 'acceptRevision') { this.openRevisions(true); return }
      this.busy = true; this.actionError = ''
      const before = entry.decision
      const decision = key === 'accept' ? 'ACCEPTED' : key === 'undo' ? 'PENDING' : 'IGNORED'
      // The new state shows at once; it is put back if the server says no.
      if (key === 'retry') this.retried = true
      else entry.decision = decision
      try {
        if (key === 'retry') await retryAssignmentEntry(entry.id)
        else {
          const saved = await decideAssignmentEntry(entry.id, decision)
          // The server took this decision; a reply read before its update must not put 「待处理」 back.
          if (saved && typeof saved === 'object' && String(saved.id) === String(entry.id)) Object.assign(entry, saved, { decision })
        }
        if (!this._alive) return
        if (key === 'accept' && !this.suppressAcceptToast && typeof uni !== 'undefined' && typeof uni.showToast === 'function') {
          uni.showToast({ title: this.$t(entry && entry.outputFile ? 'assignments.entry.acceptedToast' : 'assignments.entry.accepted'), icon: 'none' })
        }
        const payload = key === 'retry'
          ? { decision, retried: true }
          : (key === 'accept' ? { decision, hasOutputFile: !!(entry && entry.outputFile) } : { decision })
        // id: the lawyer may already be looking at another entry when the reply arrives
        this.$emit('decided', { id: entry.id, ...payload })
        uni.$emit('awd:message-center-changed')
        if (key === 'ignore' && this.revisionProposal && this.revisionProposal.id != null) {
          uni.$emit('awd:pending-revisions-changed', { projectId: entry.projectId })
        }
      } catch (error) {
        if (!this._alive) return
        this.retried = false
        entry.decision = before
        this.actionError = errorText(error, this.$t('assignments.actionFailed'))
      } finally {
        if (this._alive) this.busy = false
      }
    },
  },
}
</script>

<style scoped>
.aed { padding-bottom: 20px; }
.aed:has(> .aed-actions-wrap:last-child) { padding-bottom: 0; }
.aed-source { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 10px; color: var(--awd-text-2); font-size: 12px; line-height: 1.5; overflow-wrap: anywhere; }
.aed-state { font-size: 11px; padding: 2px 9px; border-radius: var(--awd-radius-sm, 4px); background: var(--awd-bg); color: var(--awd-text-2); }
.aed-state.is-pending { color: var(--awd-accent-text); background: var(--awd-accent-wash); }
.aed-state.is-done { color: var(--awd-accent-text); background: var(--awd-accent-soft); font-weight: 500; }
.aed-state.is-danger { color: var(--awd-danger-text); background: var(--awd-danger-soft); }
.aed h3 { font-size: 19px; font-weight: 600; line-height: 1.4; margin: 10px 0 8px; overflow-wrap: anywhere; }
.aed-body { white-space: pre-wrap; overflow-wrap: anywhere; line-height: 1.7; font-size: 14px; margin: 12px 0 0; }
.aed-needs { margin-top: 10px; }
.aed-note { margin: 8px 0 0; font-size: 12px; line-height: 1.6; color: var(--awd-text-2); }
.aed-decision-note { color: var(--awd-text-3); }
.aed-status { margin: 16px 0 0; font-size: 12px; color: var(--awd-text-2); }
.aed-file { display: flex; align-items: center; gap: 8px; width: 100%; margin: 12px 0 0; padding: 9px 12px; box-sizing: border-box; border: 1px solid var(--awd-border); border-radius: var(--awd-radius-md, 6px); background: var(--awd-bg); color: var(--awd-accent-text); font: inherit; font-size: 13px; text-align: start; cursor: pointer; transition: background-color 0.15s ease, border-color 0.15s ease; }
.aed-file::after { border: 0; }
.aed-file:hover { background: var(--awd-accent-wash); border-color: var(--awd-accent); }
.aed-file:disabled { cursor: default; opacity: .6; }
.aed-file-icon { width: 18px; height: 18px; flex: none; }
.aed-file-name { display: flex; align-items: baseline; min-width: 0; flex: 0 1 auto; line-height: 1.45; white-space: nowrap; overflow: hidden; unicode-bidi: isolate; }
.aed-file-stem { min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.aed-file-tail { flex: none; white-space: nowrap; }
.aed-file-open { flex: none; margin-inline-start: auto; display: inline-flex; align-items: center; gap: 3px; font-size: 12px; font-weight: 500; color: var(--awd-accent-text); white-space: nowrap; }
.aed-file-chevron { display: inline-block; font-size: 14px; line-height: 1; }
[dir="rtl"] .aed-file-chevron { transform: scaleX(-1); }
.aed-rev-count { display: inline-block; margin-inline-start: 6px; font-size: 11px; font-weight: 500; color: var(--awd-text-2); }
.aed-revisions { margin: 12px 0 0; padding-block: 2px; padding-inline-start: 12px; padding-inline-end: 0; border-inline-start: 2px solid var(--awd-accent); }
.aed-rev-list { list-style: none; margin: 6px 0 0; padding: 0; display: flex; flex-direction: column; gap: 8px; }
.aed-rev-item { font-size: 12px; line-height: 1.55; }
.aed-rev-diff { display: flex; flex-wrap: wrap; align-items: baseline; gap: 6px; overflow-wrap: anywhere; }
.aed-rev-find { text-decoration: line-through; color: var(--awd-danger-text); }
.aed-rev-arrow { color: var(--awd-text-3); }
.aed-rev-replace { color: var(--awd-accent-text); font-weight: 500; }
.aed-rev-reason { margin: 2px 0 0; font-size: 12px; color: var(--awd-text-2); overflow-wrap: anywhere; }
.aed-stale-note { color: var(--awd-warning-text); }
.aed-remarks { margin: 12px 0 0; padding-block: 2px; padding-inline-start: 12px; padding-inline-end: 0; border-inline-start: 2px solid var(--awd-border); background: transparent; border-radius: 0; }
.aed-remarks-label { margin: 0; font-size: 12px; font-weight: 500; color: var(--awd-text-2); }
.aed-remarks-text { margin: 3px 0 0; font-size: 13px; line-height: 1.6; color: var(--awd-text-2); white-space: pre-wrap; overflow-wrap: anywhere; }
.aed-remarks-text.is-clamped { display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden; }
.aed-link { margin: 3px 0 0; padding: 0; border: 0; background: none; color: var(--awd-accent-text); font: inherit; font-size: 12px; cursor: pointer; }
.aed-link::after { border: 0; }
.aed-link:focus-visible { outline: 2px solid var(--awd-accent); outline-offset: 2px; }
.aed-meta { margin: 12px 0 0; font-size: 11px; line-height: 1.6; color: var(--awd-text-3); overflow-wrap: anywhere; }
.aed-actions-wrap { position: sticky; bottom: 0; z-index: 1; margin-top: 14px; padding: 12px 0 16px; border-top: 1px solid var(--awd-border-subtle); background: var(--awd-surface); }
.aed-footer { display: flex; gap: 8px; flex-wrap: wrap; margin: 0; padding: 0; }
.aed-settled-cue { display: flex; align-items: center; gap: 8px; margin: 14px 0 0; padding-top: 12px; border-top: 1px solid var(--awd-border-subtle); font-size: 12px; line-height: 1.6; color: var(--awd-accent-text); }
.aed-settled-cue.is-ignored { color: var(--awd-text-2); }
.aed-settled-check { font-weight: 700; }
.aed-undo-btn { margin: 0; padding: 2px 10px; min-height: 26px; border: 1px solid var(--awd-border); border-radius: var(--awd-radius-sm, 4px); background: var(--awd-surface); color: var(--awd-accent-text); font: inherit; font-size: 12px; font-weight: 500; cursor: pointer; transition: background-color 0.15s ease, border-color 0.15s ease; }
.aed-undo-btn::after { border: 0; }
.aed-undo-btn:hover { background: var(--awd-accent-wash); border-color: var(--awd-accent); }
.aed-undo-btn:focus-visible { outline: 2px solid var(--awd-accent); outline-offset: 2px; }
.aed-undo-btn:disabled { cursor: default; opacity: .5; }
.aed-btn { display: inline-flex; align-items: center; justify-content: center; min-height: 32px; margin: 0; padding: 8px 14px; box-sizing: border-box; border: 1px solid var(--awd-border); border-radius: var(--awd-radius-md, 6px); background: var(--awd-surface); color: var(--awd-text); font: inherit; line-height: 1.5; cursor: pointer; }
.aed-btn::after { border: 0; }
.aed-btn:hover { background: var(--awd-surface-2); }
.aed-btn.primary { background: var(--awd-accent); border-color: var(--awd-accent); color: var(--awd-text-on-accent); }
.aed-btn.primary:hover { background: var(--awd-accent-hover, var(--awd-accent)); }
.aed-btn:disabled { cursor: default; opacity: .5; }
.aed-btn:focus-visible, .aed-file:focus-visible { outline: 2px solid var(--awd-accent); outline-offset: 2px; }
.aed-error { display: flex; gap: 8px; align-items: center; flex-wrap: wrap; font-size: 12px; color: var(--awd-danger-text, var(--awd-danger)); padding: 8px 12px; overflow-wrap: anywhere; margin: 12px 0 0; border-inline-start: 3px solid var(--awd-danger-text, var(--awd-danger)); border-radius: var(--awd-radius-sm, 4px); background: var(--awd-danger-soft); }
.aed-error > span { flex: 1; min-width: 120px; }
.aed-error .aed-btn { min-height: 28px; padding: 3px 10px; font-size: 12px; }
@container message-center (max-width: 620px) { .aed h3 { font-size: 18px; } }
</style>
