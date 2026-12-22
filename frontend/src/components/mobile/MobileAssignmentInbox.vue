<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 手机端「待你决定」交办回报收件箱（dev-board#2509 Slice 3）：Obsidian Pine 令牌 + 标准手机/iPhone Duo 自适应双栏，零嵌套卡片。 -->
<template>
  <section class="mbi-root" :class="{ 'has-detail': !!activeEntry, 'is-offline': isOffline }" :aria-label="$t('mobileInbox.title')">
    <header class="mbi-topbar">
      <div class="mbi-topbar-title">
        <component
          :is="'button'"
          v-if="activeEntry"
          type="button"
          class="mbi-back-btn"
          :aria-label="$t('mobileInbox.backToList')"
          @click="closeDetail"
        >
          <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M15 18 9 12l6-6" /></svg>
        </component>
        <h1 class="mbi-heading">{{ $t('mobileInbox.title') }}</h1>
        <span
          v-if="desktopOnline && pendingBadgeText"
          class="mbi-badge"
          :aria-label="$t('mobileInbox.pendingBadge', { count: pendingCount })"
        >{{ pendingBadgeText }}</span>
      </div>
      <div class="mbi-topbar-actions">
        <span v-if="!desktopOnline && !loading" class="mbi-offline-pill" role="status">
          <span class="mbi-offline-dot" aria-hidden="true"></span>
          <span>{{ $t('mobileInbox.offlinePill') }}</span>
        </span>
        <component
          :is="'button'"
          type="button"
          class="mbi-icon-btn"
          :disabled="loading"
          :aria-label="$t('mobileInbox.refresh')"
          @click="loadInbox"
        >
          <svg :class="{ 'is-spinning': loading }" viewBox="0 0 24 24" aria-hidden="true">
            <path d="M20 7v5h-5M4 17v-5h5M6.1 7a7 7 0 0 1 11.5-1L20 9M4 15l2.4 3A7 7 0 0 0 17.9 17" />
          </svg>
        </component>
      </div>
    </header>

    <div class="mbi-workspace">
      <aside class="mbi-list-pane" :aria-label="$t('mobileInbox.listLabel')">
        <div v-if="!isOffline" class="mbi-filters">
          <div class="mbi-segments" role="tablist" :aria-label="$t('mobileInbox.statusFilterLabel')">
            <component
              :is="'button'"
              v-for="tab in statusTabs"
              :key="tab.key"
              type="button"
              role="tab"
              class="mbi-segment"
              :class="{ 'is-active': statusFilter === tab.key }"
              :aria-selected="statusFilter === tab.key ? 'true' : 'false'"
              @click="changeStatus(tab.key)"
            >
              <span>{{ $t('mobileInbox.filter.' + tab.key) }}</span>
            </component>
          </div>
          <label v-if="projects.length > 1 || selectedProjectId" class="mbi-matter-filter">
            <span class="mbi-sr-only">{{ $t('mobileInbox.matterFilterLabel') }}</span>
            <select v-model="selectedProjectId" class="mbi-matter-select" @change="loadInbox">
              <option value="">{{ $t('mobileInbox.allMatters') }}</option>
              <option v-for="project in projects" :key="project.projectId" :value="String(project.projectId)">
                {{ matterOptionLabel(project) }}
              </option>
            </select>
            <svg class="mbi-matter-chevron" viewBox="0 0 24 24" aria-hidden="true"><path d="m6 9 6 6 6-6" /></svg>
          </label>
        </div>

        <div v-if="loading && !hasLoaded" class="mbi-state" role="status">
          <p class="mbi-state-title">{{ $t('common.loading') }}</p>
        </div>

        <div v-else-if="isOffline" class="mbi-state mbi-state-offline" role="status">
          <div class="mbi-state-icon" aria-hidden="true">
            <svg viewBox="0 0 24 24"><rect x="3" y="4" width="18" height="12" rx="2" /><path d="M8 20h8M12 16v4" /></svg>
          </div>
          <h2 class="mbi-state-title">{{ offlineHeading }}</h2>
          <p class="mbi-state-body">{{ offlineBody }}</p>
          <p v-if="offlineLastSeenText" class="mbi-state-meta">{{ offlineLastSeenText }}</p>
          <component :is="'button'" type="button" class="mbi-btn mbi-btn-secondary" :disabled="loading" @click="loadInbox">
            {{ $t('mobileInbox.recheck') }}
          </component>
        </div>

        <div v-else-if="loadError" class="mbi-state" role="alert">
          <h2 class="mbi-state-title">{{ $t('mobileInbox.loadFailedTitle') }}</h2>
          <p class="mbi-state-body">{{ loadError }}</p>
          <component :is="'button'" type="button" class="mbi-btn mbi-btn-secondary" :disabled="loading" @click="loadInbox">
            {{ $t('common.retry') }}
          </component>
        </div>

        <div v-else-if="!entries.length" class="mbi-state" role="status">
          <div class="mbi-state-icon" aria-hidden="true">
            <svg viewBox="0 0 24 24"><path d="M5 13l4 4L19 7" /></svg>
          </div>
          <h2 class="mbi-state-title">{{ emptyHeading }}</h2>
          <p class="mbi-state-body">{{ emptyBody }}</p>
          <component
            :is="'button'"
            v-if="statusFilter === 'pending'"
            type="button"
            class="mbi-btn mbi-btn-ghost"
            @click="changeStatus('all')"
          >{{ $t('mobileInbox.viewAll') }}</component>
        </div>

        <div v-else class="mbi-list-scroll">
          <component
            :is="'button'"
            v-for="item in entries"
            :key="item.id"
            type="button"
            class="mbi-row"
            :class="{
              'is-selected': activeEntry && String(activeEntry.id) === String(item.id),
              'is-unread': !item.read && item.decision === 'PENDING',
            }"
            :aria-current="activeEntry && String(activeEntry.id) === String(item.id) ? 'true' : undefined"
            @click="selectEntry(item)"
          >
            <div class="mbi-row-top">
              <span class="mbi-row-matter">{{ item.projectName || $t('assignments.title') }}</span>
              <span class="mbi-row-right">
                <span v-if="!item.read && item.decision === 'PENDING'" class="mbi-unread-dot" aria-hidden="true"></span>
                <time class="mbi-row-time">{{ formatTime(item.finishedAt || item.createdAt) }}</time>
              </span>
            </div>
            <p class="mbi-row-title">{{ item.title || item.assignmentTitle || $t('assignments.title') }}</p>
            <p v-if="rowSummary(item)" class="mbi-row-preview">{{ rowSummary(item) }}</p>
            <div class="mbi-row-foot">
              <span class="mbi-chip" :class="'is-' + chipOf(item).tone">{{ chipOf(item).text }}</span>
              <span v-if="formatCost(item.cost)" class="mbi-row-cost">{{ formatCost(item.cost) }}</span>
            </div>
          </component>
        </div>
      </aside>

      <main class="mbi-detail-pane" :aria-label="$t('mobileInbox.detailLabel')">
        <article v-if="activeEntry" class="mbi-detail-article">
          <div class="mbi-detail-scroll">
            <header class="mbi-detail-header">
              <div class="mbi-detail-eyebrow">
                <span class="mbi-detail-source">{{ detailSourceText(activeEntry) }}</span>
                <span class="mbi-chip" :class="'is-' + chipOf(activeEntry).tone">{{ chipOf(activeEntry).text }}</span>
              </div>
              <h2 class="mbi-detail-title">{{ activeEntry.title || activeEntry.assignmentTitle }}</h2>
              <p v-if="activeEntry.projectName" class="mbi-detail-matter">{{ activeEntry.projectName }}</p>
            </header>

            <section v-if="activeEntry.status === 'FAILED'" class="mbi-section">
              <p class="mbi-prose">{{ (activeEntry.failure && activeEntry.failure.message) || $t('assignments.entry.failed') }}</p>
              <p v-if="activeEntry.pausedAssignment" class="mbi-note">{{ $t('mobileInbox.desktopResumeHint') }}</p>
            </section>

            <template v-else>
              <section v-if="activeEntry.did" class="mbi-section">
                <h3 class="mbi-section-label">{{ $t('mobileInbox.whatItDid') }}</h3>
                <p class="mbi-prose">{{ activeEntry.did }}</p>
              </section>

              <section v-if="activeEntry.outputFile" class="mbi-section">
                <h3 class="mbi-section-label">{{ $t('mobileInbox.draftLabel') }}</h3>
                <div class="mbi-draft-row">
                  <svg class="mbi-draft-icon" viewBox="0 0 24 24" aria-hidden="true">
                    <path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8zM14 2v6h6M8 13h8M8 17h5" />
                  </svg>
                  <div class="mbi-draft-meta">
                    <span class="mbi-draft-name" dir="auto"><span class="mbi-draft-stem">{{ draftNameParts(activeEntry.outputFile.name).stem }}</span><span v-if="draftNameParts(activeEntry.outputFile.name).tail" class="mbi-draft-tail">{{ draftNameParts(activeEntry.outputFile.name).tail }}</span></span>
                    <span class="mbi-draft-sub">{{ $t('mobileInbox.draftLocationNote') }}</span>
                  </div>
                </div>
              </section>

              <section v-if="activeEntry.needs" class="mbi-section">
                <h3 class="mbi-section-label">{{ $t('mobileInbox.whatItNeeds') }}</h3>
                <p class="mbi-prose">{{ activeEntry.needs }}</p>
              </section>
            </template>

            <section v-if="trimmedRemarks(activeEntry)" class="mbi-remarks">
              <h3 class="mbi-remarks-label">{{ $t('mobileInbox.assistantRemarks') }}</h3>
              <p class="mbi-remarks-text" :class="{ 'is-clamped': remarksIsLong(activeEntry) && !remarksExpanded }">
                {{ trimmedRemarks(activeEntry) }}
              </p>
              <component
                :is="'button'"
                v-if="remarksIsLong(activeEntry)"
                type="button"
                class="mbi-link-btn"
                :aria-expanded="remarksExpanded ? 'true' : 'false'"
                @click="remarksExpanded = !remarksExpanded"
              >
                {{ remarksExpanded ? $t('assignments.entry.remarksLess') : $t('assignments.entry.remarksMore') }}
              </component>
            </section>

            <p v-if="activeEntry.stoppedReadingAtLimit" class="mbi-note">{{ $t(stoppedReadingKey(activeEntry)) }}</p>
            <p v-if="activeEntry.waitingFiles > 0" class="mbi-note">{{ $t('assignments.entry.waitingFiles', { count: activeEntry.waitingFiles }, activeEntry.waitingFiles) }}</p>
            <p v-if="activeEntry.unreadableFiles > 0" class="mbi-note">{{ $t('assignments.entry.unreadableFiles', { count: activeEntry.unreadableFiles }, activeEntry.unreadableFiles) }}</p>

            <div class="mbi-meta-strip">
              <span v-if="entryMetaText(activeEntry)" class="mbi-meta-text">{{ entryMetaText(activeEntry) }}</span>
              <p class="mbi-assurance">{{ $t('mobileInbox.nonDestructiveNote') }}</p>
            </div>

            <p v-if="actionError" class="mbi-inline-error" role="alert">{{ actionError }}</p>
          </div>

          <footer class="mbi-action-bar">
            <template v-if="activeEntry.decision === 'PENDING'">
              <template v-if="activeEntry.status === 'FAILED'">
                <p class="mbi-action-hint">{{ $t('mobileInbox.failedDesktopHint') }}</p>
                <div class="mbi-action-buttons">
                  <component
                    :is="'button'"
                    type="button"
                    class="mbi-btn mbi-btn-secondary"
                    :disabled="busy"
                    @click="submitDecision(activeEntry, 'IGNORED')"
                  >{{ $t('assignments.entry.ignore') }}</component>
                </div>
              </template>
              <template v-else>
                <div class="mbi-action-buttons">
                  <component
                    :is="'button'"
                    type="button"
                    class="mbi-btn mbi-btn-primary"
                    :disabled="busy"
                    @click="submitDecision(activeEntry, 'ACCEPTED')"
                  >{{ $t('assignments.entry.accept') }}</component>
                  <component
                    :is="'button'"
                    type="button"
                    class="mbi-btn mbi-btn-secondary"
                    :disabled="busy"
                    @click="submitDecision(activeEntry, 'IGNORED')"
                  >{{ $t('assignments.entry.ignore') }}</component>
                </div>
              </template>
            </template>

            <div v-else-if="activeEntry.decision === 'ACCEPTED'" class="mbi-settled is-accepted" role="status">
              <span class="mbi-settled-mark" aria-hidden="true">✓</span>
              <span class="mbi-settled-text">{{ $t('assignments.entry.acceptedCue') }}</span>
            </div>

            <div v-else-if="activeEntry.decision === 'IGNORED'" class="mbi-settled is-ignored" role="status">
              <span class="mbi-settled-text">{{ $t('assignments.entry.ignored') }}</span>
              <component
                :is="'button'"
                v-if="activeEntry.status !== 'FAILED'"
                type="button"
                class="mbi-btn mbi-btn-ghost mbi-btn-compact"
                :disabled="busy"
                @click="submitDecision(activeEntry, 'PENDING')"
              >{{ $t('assignments.entry.undoIgnore') }}</component>
            </div>
          </footer>
        </article>

        <div v-else class="mbi-detail-placeholder">
          <div class="mbi-state-icon" aria-hidden="true">
            <svg viewBox="0 0 24 24"><path d="M8 6h13M8 12h13M8 18h13M3 6h.01M3 12h.01M3 18h.01" /></svg>
          </div>
          <p class="mbi-placeholder-text">{{ isOffline ? offlineHeading : $t('mobileInbox.selectPrompt') }}</p>
        </div>
      </main>
    </div>
  </section>
</template>

<script>
import {
  fetchMobileAssignmentInbox,
  fetchMobileAssignmentEntry,
  decideMobileAssignmentEntry,
  applyOptimisticDecision,
  isOfflineStatus,
  formatOfflineTimestamp,
} from '@/services/mobileAssignmentInbox.js'
import { entryStateLabel, entryTriggerText, costText, shortDateTime, splitFilenameSuffix } from '@/utils/assignmentFormat.js'
import { errorText } from '@/utils/errorToast.js'
import { getAppLanguage } from '@/utils/appLanguage.js'

const STATUS_TABS = [
  { key: 'pending' },
  { key: 'handled' },
  { key: 'all' },
]

export default {
  name: 'MobileAssignmentInbox',
  props: {
    initialProjectId: { type: [String, Number], default: '' },
    initialEntryId: { type: [String, Number], default: '' },
    initialStatus: { type: String, default: 'pending' },
    deviceId: { type: String, default: '' },
  },
  data() {
    const validStatus = ['pending', 'handled', 'all'].includes(this.initialStatus) ? this.initialStatus : 'pending'
    return {
      statusTabs: STATUS_TABS,
      statusFilter: validStatus,
      selectedProjectId: this.initialProjectId != null ? String(this.initialProjectId) : '',
      desktopOnline: true,
      desktopStatus: 'ONLINE',
      lastSeenAt: null,
      pendingCount: null,
      projects: [],
      entries: [],
      selectedId: this.initialEntryId != null && String(this.initialEntryId) !== '' ? String(this.initialEntryId) : '',
      loading: false,
      hasLoaded: false,
      loadError: '',
      busy: false,
      actionError: '',
      remarksExpanded: false,
    }
  },
  computed: {
    t() { return this.$t.bind(this) },
    isOffline() { return !this.desktopOnline || isOfflineStatus(this.desktopStatus) },
    pendingBadgeText() {
      const n = Number(this.pendingCount)
      if (!Number.isFinite(n) || n <= 0) return ''
      return n > 99 ? '99+' : String(n)
    },
    activeEntry() {
      if (!this.selectedId) return null
      return this.entries.find(item => item && String(item.id) === String(this.selectedId)) || null
    },
    offlineHeading() {
      if (this.desktopStatus === 'NO_DESKTOP') return this.$t('mobileInbox.offline.noDesktopTitle')
      if (this.desktopStatus === 'TIMEOUT') return this.$t('mobileInbox.offline.timeoutTitle')
      return this.$t('mobileInbox.offline.offlineTitle')
    },
    offlineBody() {
      if (this.desktopStatus === 'NO_DESKTOP') return this.$t('mobileInbox.offline.noDesktopBody')
      if (this.desktopStatus === 'TIMEOUT') return this.$t('mobileInbox.offline.timeoutBody')
      return this.$t('mobileInbox.offline.offlineBody')
    },
    offlineLastSeenText() {
      const formatted = formatOfflineTimestamp(this.lastSeenAt, getAppLanguage())
      return formatted ? this.$t('mobileInbox.offline.lastSeen', { time: formatted }) : ''
    },
    emptyHeading() {
      return this.statusFilter === 'pending'
        ? this.$t('mobileInbox.emptyPendingTitle')
        : this.$t('mobileInbox.emptyAllTitle')
    },
    emptyBody() {
      return this.statusFilter === 'pending'
        ? this.$t('mobileInbox.emptyPendingBody')
        : this.$t('mobileInbox.emptyAllBody')
    },
  },
  mounted() {
    this._alive = true
    this._serial = 0
    this.loadInbox()
  },
  beforeUnmount() {
    this._alive = false
    this._serial = (this._serial || 0) + 1
  },
  methods: {
    async loadInbox() {
      const serial = ++this._serial
      this.loading = true
      this.loadError = ''
      try {
        const data = await fetchMobileAssignmentInbox({
          projectId: this.selectedProjectId || null,
          status: this.statusFilter,
          deviceId: this.deviceId,
        })
        if (!this._alive || serial !== this._serial) return
        this.hasLoaded = true
        this.desktopOnline = data ? data.desktopOnline !== false : false
        this.desktopStatus = (data && data.desktopStatus) || (this.desktopOnline ? 'ONLINE' : 'OFFLINE')
        this.lastSeenAt = data && data.lastSeenAt ? data.lastSeenAt : null
        this.pendingCount = data && typeof data.pendingCount === 'number' ? data.pendingCount : null
        this.projects = Array.isArray(data && data.projects) ? data.projects : []
        this.entries = Array.isArray(data && data.entries) ? data.entries : []

        if (this.selectedId && !this.entries.some(e => String(e.id) === String(this.selectedId))) {
          this.selectedId = ''
        }
        // On wide Duo viewports, auto-select the first entry so the right reading canvas is immediately useful.
        if (!this.selectedId && this.entries.length && this.isWideViewport()) {
          this.selectedId = String(this.entries[0].id)
        }
      } catch (error) {
        if (!this._alive || serial !== this._serial) return
        this.hasLoaded = true
        this.loadError = errorText(error, this.$t('mobileInbox.loadFailedBody'))
      } finally {
        if (this._alive && serial === this._serial) this.loading = false
      }
    },
    isWideViewport() {
      return typeof window !== 'undefined' && window.innerWidth >= 720
    },
    changeStatus(key) {
      if (this.statusFilter === key) return
      this.statusFilter = key
      this.selectedId = ''
      this.actionError = ''
      this.loadInbox()
    },
    async selectEntry(item) {
      if (!item) return
      this.selectedId = String(item.id)
      this.actionError = ''
      this.remarksExpanded = false
      try {
        const res = await fetchMobileAssignmentEntry(item.id, { deviceId: this.deviceId })
        if (!this._alive || String(this.selectedId) !== String(item.id)) return
        if (res && res.desktopOnline === false) {
          this.desktopOnline = false
          this.desktopStatus = res.desktopStatus || 'OFFLINE'
          this.lastSeenAt = res.lastSeenAt || this.lastSeenAt
          return
        }
        if (res && res.entry && String(res.entry.id) === String(item.id)) {
          Object.assign(item, res.entry)
        }
      } catch (_) {
        // Keep the list snapshot visible if background detail refresh fails transiently.
      }
    },
    closeDetail() {
      this.selectedId = ''
      this.actionError = ''
    },
    async submitDecision(entry, decision) {
      if (!entry || this.busy) return
      this.actionError = ''
      const optimistic = applyOptimisticDecision(this.entries, entry.id, decision, this.pendingCount)
      if (!optimistic.ok) {
        this.actionError = this.$t(optimistic.errorKey || 'mobileInbox.actionFailed')
        return
      }
      this.busy = true
      this.pendingCount = optimistic.nextPendingCount
      const undo = () => {
        entry.decision = optimistic.snapshot.decision
        entry.read = optimistic.snapshot.read
        this.pendingCount = optimistic.snapshot.pendingCount
      }
      try {
        const res = await decideMobileAssignmentEntry(entry.id, decision, { deviceId: this.deviceId })
        if (!this._alive) return
        if (res && res.desktopOnline === false) {
          // Not recorded: the computer is away.
          undo()
          this.desktopOnline = false
          this.desktopStatus = res.desktopStatus || 'OFFLINE'
          this.lastSeenAt = res.lastSeenAt || this.lastSeenAt
          return
        }
        if (res && res.entry && String(res.entry.id) === String(entry.id)) {
          Object.assign(entry, res.entry, { decision })
        }
        if (res && typeof res.pendingCount === 'number') {
          this.pendingCount = res.pendingCount
        }
        if (typeof uni !== 'undefined' && typeof uni.$emit === 'function') {
          uni.$emit('awd:message-center-changed')
        }
      } catch (error) {
        if (!this._alive) return
        undo()
        this.actionError = errorText(error, this.$t('mobileInbox.actionFailed'))
      } finally {
        if (this._alive) this.busy = false
      }
    },
    chipOf(item) {
      return entryStateLabel(item, this.t)
    },
    formatCost(cost) {
      return costText(cost, this.t)
    },
    formatTime(value) {
      return shortDateTime(value, this.t, getAppLanguage())
    },
    draftNameParts(name) {
      return splitFilenameSuffix(name)
    },
    matterOptionLabel(project) {
      const count = Number(project && project.pendingCount)
      return count > 0
        ? this.$t('mobileInbox.matterWithCount', { name: project.projectName || '', count })
        : (project.projectName || '')
    },
    rowSummary(item) {
      if (!item) return ''
      if (item.status === 'FAILED') return (item.failure && item.failure.message) || ''
      return item.did || item.needs || ''
    },
    detailSourceText(entry) {
      const name = this.$t('assignments.title')
      const title = entry && typeof entry.assignmentTitle === 'string' ? entry.assignmentTitle.trim() : ''
      return title && title !== entry.title
        ? this.$t('assignments.entry.sourceWithTitle', { name, title })
        : this.$t('messageCenter.source', { name })
    },
    trimmedRemarks(entry) {
      return entry && typeof entry.remarks === 'string' ? entry.remarks.trim() : ''
    },
    remarksIsLong(entry) {
      const text = this.trimmedRemarks(entry)
      return text.length > 120 || text.split('\n').length > 2
    },
    stoppedReadingKey(entry) {
      const reason = String((entry && entry.stoppedReadingReason) || '').toUpperCase()
      return reason === 'ROUNDS' ? 'assignments.entry.stoppedReadingRounds'
        : reason === 'REVIEW' ? 'assignments.entry.stoppedReadingReview'
          : 'assignments.entry.stoppedReading'
    },
    entryMetaText(entry) {
      if (!entry) return ''
      const locale = getAppLanguage()
      const trigger = typeof entry.triggerLabel === 'string' && entry.triggerLabel.trim()
        ? entry.triggerLabel.trim()
        : entryTriggerText(entry.trigger, this.t, locale)
      return [
        trigger,
        costText(entry.cost, this.t),
        shortDateTime(entry.finishedAt || entry.createdAt, this.t, locale),
      ].filter(Boolean).join(' · ')
    },
  },
}
</script>

<style scoped>
.mbi-root {
  display: flex;
  flex-direction: column;
  height: 100vh;
  height: 100dvh;
  background: var(--awd-surface);
  color: var(--awd-text);
  font-size: 14px;
  line-height: 1.5;
  overflow: hidden;
  padding-top: env(safe-area-inset-top, 0px);
  box-sizing: border-box;
}

.mbi-root.is-offline {
  background: var(--awd-surface);
}

.mbi-topbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  min-height: 56px;
  padding-block: 8px;
  padding-inline: 20px;
  border-bottom: 1px solid var(--awd-border-subtle);
  background: var(--awd-surface);
  flex: none;
}

.mbi-topbar-title {
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
}

.mbi-heading {
  margin: 0;
  font-size: 20px;
  font-weight: 600;
  line-height: 1.3;
  letter-spacing: -0.01em;
  color: var(--awd-text);
}

.mbi-badge {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 22px;
  height: 22px;
  padding-inline: 7px;
  border-radius: 999px;
  background: var(--awd-accent);
  color: var(--awd-text-on-accent);
  font-size: 12px;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
  flex: none;
}

.mbi-topbar-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex: none;
}

.mbi-offline-pill {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding-block: 5px;
  padding-inline: 10px;
  border-radius: 999px;
  background: var(--awd-surface-2);
  color: var(--awd-text-2);
  font-size: 12px;
  font-weight: 500;
}

.mbi-offline-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--awd-bamboo);
}

.mbi-back-btn,
.mbi-icon-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 44px;
  min-height: 44px;
  padding: 0;
  margin: 0;
  border: 0;
  border-radius: 10px;
  background: transparent;
  color: var(--awd-text);
  cursor: pointer;
  transition: background-color 0.2s cubic-bezier(0.22, 1, 0.36, 1);
}

.mbi-back-btn::after,
.mbi-icon-btn::after {
  border: 0;
}

.mbi-back-btn:hover,
.mbi-icon-btn:hover {
  background: var(--awd-surface-2);
}

.mbi-back-btn:focus-visible,
.mbi-icon-btn:focus-visible {
  outline: 2px solid var(--awd-accent);
  outline-offset: 2px;
}

.mbi-back-btn svg,
.mbi-icon-btn svg {
  width: 20px;
  height: 20px;
  fill: none;
  stroke: currentColor;
  stroke-width: 1.8;
  stroke-linecap: round;
  stroke-linejoin: round;
}

:global([dir="rtl"]) .mbi-back-btn svg {
  transform: scaleX(-1);
}

.is-spinning {
  animation: mbi-spin 0.9s linear infinite;
}

@keyframes mbi-spin {
  to { transform: rotate(360deg); }
}

.mbi-workspace {
  display: flex;
  flex: 1;
  min-height: 0;
  overflow: hidden;
  position: relative;
}

.mbi-list-pane {
  display: flex;
  flex-direction: column;
  width: 100%;
  min-width: 0;
  min-height: 0;
  background: var(--awd-surface);
  transition: opacity 0.22s cubic-bezier(0.22, 1, 0.36, 1);
}

.mbi-detail-pane {
  display: none;
  flex-direction: column;
  flex: 1;
  min-width: 0;
  min-height: 0;
  background: var(--awd-surface);
}

.mbi-root.has-detail .mbi-list-pane {
  display: none;
}

.mbi-root.has-detail .mbi-detail-pane {
  display: flex;
  animation: mbi-detail-enter 0.24s cubic-bezier(0.22, 1, 0.36, 1);
}

:global([dir="rtl"]) .mbi-root.has-detail .mbi-detail-pane {
  animation-name: mbi-detail-enter-rtl;
}

@keyframes mbi-detail-enter {
  from {
    opacity: 0;
    transform: translateX(12px);
  }
  to {
    opacity: 1;
    transform: translateX(0);
  }
}

@keyframes mbi-detail-enter-rtl {
  from {
    opacity: 0;
    transform: translateX(-12px);
  }
  to {
    opacity: 1;
    transform: translateX(0);
  }
}

.mbi-filters {
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding-block: 14px;
  padding-inline: 20px;
  border-bottom: 1px solid var(--awd-border-subtle);
  flex: none;
}

.mbi-segments {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 4px;
  padding: 4px;
  border-radius: 12px;
  background: var(--awd-surface-2);
}

.mbi-segment {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  min-height: 44px;
  padding-block: 6px;
  padding-inline: 8px;
  margin: 0;
  border: 0;
  border-radius: 9px;
  background: transparent;
  color: var(--awd-text-2);
  font: inherit;
  font-size: 13px;
  font-weight: 500;
  cursor: pointer;
  transition: background-color 0.2s cubic-bezier(0.22, 1, 0.36, 1), color 0.2s cubic-bezier(0.22, 1, 0.36, 1);
}

.mbi-segment::after {
  border: 0;
}

.mbi-segment.is-active {
  background: var(--awd-surface);
  color: var(--awd-accent-text);
  font-weight: 600;
  box-shadow: var(--awd-shadow-sm);
}

.mbi-segment:focus-visible {
  outline: 2px solid var(--awd-accent);
  outline-offset: 2px;
}

.mbi-matter-filter {
  position: relative;
  display: flex;
  align-items: center;
}

.mbi-matter-select {
  appearance: none;
  -webkit-appearance: none;
  width: 100%;
  min-height: 44px;
  padding-block: 8px;
  padding-inline-start: 12px;
  padding-inline-end: 36px;
  border: 1px solid var(--awd-border);
  border-radius: 10px;
  background: var(--awd-surface);
  color: var(--awd-text);
  font: inherit;
  font-size: 13px;
  box-sizing: border-box;
  cursor: pointer;
}

.mbi-matter-chevron {
  position: absolute;
  inset-inline-end: 12px;
  width: 16px;
  height: 16px;
  fill: none;
  stroke: var(--awd-text-2);
  stroke-width: 1.8;
  stroke-linecap: round;
  stroke-linejoin: round;
  pointer-events: none;
}

.mbi-matter-select:focus-visible {
  outline: 2px solid var(--awd-accent);
  outline-offset: 2px;
}

.mbi-sr-only {
  position: absolute;
  width: 1px;
  height: 1px;
  overflow: hidden;
  clip-path: inset(50%);
  white-space: nowrap;
}

.mbi-list-scroll {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  -webkit-overflow-scrolling: touch;
  padding-bottom: max(20px, env(safe-area-inset-bottom, 0px));
}

.mbi-row {
  display: flex;
  flex-direction: column;
  gap: 6px;
  width: 100%;
  margin: 0;
  padding-block: 16px;
  padding-inline: 20px;
  text-align: start;
  border: 0;
  border-bottom: 1px solid var(--awd-border-subtle);
  border-radius: 0;
  background: transparent;
  color: var(--awd-text);
  font: inherit;
  cursor: pointer;
  box-sizing: border-box;
  transition: background-color 0.18s cubic-bezier(0.22, 1, 0.36, 1);
}

.mbi-row::after {
  border: 0;
}

.mbi-row:hover {
  background: var(--awd-accent-wash);
}

.mbi-row.is-selected {
  background: var(--awd-accent-soft);
}

.mbi-row:focus-visible {
  outline: 2px solid var(--awd-accent);
  outline-offset: -2px;
}

.mbi-row-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  font-size: 12px;
  color: var(--awd-text-2);
}

.mbi-row-matter {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.mbi-row-right {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  flex: none;
}

.mbi-unread-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--awd-accent);
}

.mbi-row-time {
  font-size: 12px;
  color: var(--awd-text-3);
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
}

.mbi-row-title {
  margin: 0;
  font-size: 15px;
  font-weight: 600;
  line-height: 1.4;
  color: var(--awd-text);
  overflow-wrap: anywhere;
}

.mbi-row.is-unread .mbi-row-title {
  color: var(--awd-text);
}

.mbi-row-preview {
  margin: 0;
  font-size: 13px;
  line-height: 1.5;
  color: var(--awd-text-2);
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
  overflow-wrap: anywhere;
}

.mbi-row-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-top: 2px;
}

.mbi-row-cost {
  font-size: 12px;
  color: var(--awd-text-3);
  font-variant-numeric: tabular-nums;
}

.mbi-chip {
  display: inline-flex;
  align-items: center;
  padding-block: 2px;
  padding-inline: 8px;
  border-radius: 6px;
  font-size: 12px;
  font-weight: 500;
  line-height: 1.4;
  background: var(--awd-surface-2);
  color: var(--awd-text-2);
}

.mbi-chip.is-pending {
  background: var(--awd-accent-soft);
  color: var(--awd-accent-text);
}

.mbi-chip.is-done {
  background: var(--awd-accent-soft);
  color: var(--awd-accent-text);
  font-weight: 600;
}

.mbi-chip.is-danger {
  background: var(--awd-danger-soft);
  color: var(--awd-danger-text);
}

.mbi-chip.is-muted {
  background: var(--awd-surface-2);
  color: var(--awd-text-2);
}

.mbi-state {
  flex: 1;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  text-align: center;
  padding-block: 48px;
  padding-inline: 28px;
  gap: 12px;
}

.mbi-state-offline {
  background: var(--awd-surface);
}

.mbi-state-icon {
  display: grid;
  place-items: center;
  width: 52px;
  height: 52px;
  border-radius: 14px;
  background: var(--awd-surface-2);
  color: var(--awd-accent-text);
}

.mbi-state-icon svg {
  width: 24px;
  height: 24px;
  fill: none;
  stroke: currentColor;
  stroke-width: 1.7;
  stroke-linecap: round;
  stroke-linejoin: round;
}

.mbi-state-title {
  margin: 0;
  font-size: 17px;
  font-weight: 600;
  color: var(--awd-text);
}

.mbi-state-body {
  margin: 0;
  max-width: 320px;
  font-size: 14px;
  line-height: 1.65;
  color: var(--awd-text-2);
}

.mbi-state-meta {
  margin: 0;
  font-size: 12px;
  color: var(--awd-text-3);
  font-variant-numeric: tabular-nums;
}

.mbi-detail-article {
  display: flex;
  flex-direction: column;
  flex: 1;
  min-height: 0;
}

.mbi-detail-scroll {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  -webkit-overflow-scrolling: touch;
  padding-block: 24px;
  padding-inline: 22px;
  max-width: 680px;
  width: 100%;
  margin-inline: auto;
  box-sizing: border-box;
}

.mbi-detail-header {
  padding-bottom: 18px;
  border-bottom: 1px solid var(--awd-border-subtle);
}

.mbi-detail-eyebrow {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
}

.mbi-detail-source {
  font-size: 12px;
  color: var(--awd-text-2);
  overflow-wrap: anywhere;
}

.mbi-detail-title {
  margin: 10px 0 0;
  font-size: 21px;
  font-weight: 600;
  line-height: 1.38;
  color: var(--awd-text);
  overflow-wrap: anywhere;
}

.mbi-detail-matter {
  margin: 6px 0 0;
  font-size: 13px;
  color: var(--awd-text-2);
}

.mbi-section {
  margin-top: 20px;
}

.mbi-section-label {
  margin: 0 0 6px;
  font-size: 12px;
  font-weight: 600;
  color: var(--awd-text-2);
}

.mbi-prose {
  margin: 0;
  font-size: 15px;
  line-height: 1.72;
  color: var(--awd-text);
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}

.mbi-draft-row {
  display: flex;
  align-items: flex-start;
  gap: 12px;
  padding-block: 12px;
  padding-inline: 14px;
  border-radius: 10px;
  border: 1px solid var(--awd-border-subtle);
  background: var(--awd-surface-2);
}

.mbi-draft-icon {
  width: 20px;
  height: 20px;
  flex: none;
  margin-top: 2px;
  fill: none;
  stroke: var(--awd-accent-text);
  stroke-width: 1.7;
  stroke-linecap: round;
  stroke-linejoin: round;
}

.mbi-draft-meta {
  display: flex;
  flex-direction: column;
  gap: 3px;
  min-width: 0;
  flex: 1;
}

.mbi-draft-name {
  font-size: 14px;
  font-weight: 500;
  line-height: 1.45;
  color: var(--awd-text);
  unicode-bidi: isolate;
}

.mbi-draft-stem {
  overflow-wrap: anywhere;
  word-break: normal;
}

.mbi-draft-tail {
  white-space: nowrap;
}

.mbi-draft-sub {
  font-size: 12px;
  color: var(--awd-text-2);
}

.mbi-remarks {
  margin-top: 20px;
  padding-block: 4px;
  padding-inline-start: 14px;
  border-inline-start: 2px solid var(--awd-border-strong);
}

.mbi-remarks-label {
  margin: 0;
  font-size: 12px;
  font-weight: 600;
  color: var(--awd-text-2);
}

.mbi-remarks-text {
  margin: 4px 0 0;
  font-size: 13px;
  line-height: 1.65;
  color: var(--awd-text-2);
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}

.mbi-remarks-text.is-clamped {
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
}

.mbi-link-btn {
  display: inline-flex;
  align-items: center;
  margin-top: 4px;
  padding-block: 0;
  padding-inline: 2px;
  min-width: 44px;
  min-height: 44px;
  border: 0;
  background: transparent;
  color: var(--awd-accent-text);
  font: inherit;
  font-size: 13px;
  font-weight: 500;
  cursor: pointer;
}

.mbi-link-btn::after {
  border: 0;
}

.mbi-note {
  margin: 14px 0 0;
  font-size: 13px;
  line-height: 1.6;
  color: var(--awd-text-2);
}

.mbi-meta-strip {
  margin-top: 24px;
  padding-top: 16px;
  border-top: 1px solid var(--awd-border-subtle);
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.mbi-meta-text {
  font-size: 12px;
  color: var(--awd-text-3);
  font-variant-numeric: tabular-nums;
  overflow-wrap: anywhere;
}

.mbi-assurance {
  margin: 0;
  font-size: 12px;
  color: var(--awd-text-2);
}

.mbi-inline-error {
  margin: 16px 0 0;
  padding-block: 10px;
  padding-inline: 12px;
  border-inline-start: 3px solid var(--awd-danger-text);
  border-radius: 6px;
  background: var(--awd-danger-soft);
  color: var(--awd-danger-text);
  font-size: 13px;
}

.mbi-action-bar {
  flex: none;
  padding-top: 12px;
  padding-bottom: max(14px, env(safe-area-inset-bottom, 0px));
  padding-inline: 22px;
  border-top: 1px solid var(--awd-border-subtle);
  background: var(--awd-surface);
}

.mbi-action-hint {
  margin: 0 0 10px;
  font-size: 12px;
  color: var(--awd-text-2);
  max-width: 680px;
  margin-inline: auto;
}

.mbi-action-buttons {
  display: flex;
  gap: 10px;
  max-width: 680px;
  margin-inline: auto;
}

.mbi-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-height: 44px;
  padding-block: 10px;
  padding-inline: 18px;
  margin: 0;
  border-radius: 10px;
  border: 1px solid transparent;
  font: inherit;
  font-size: 15px;
  font-weight: 600;
  cursor: pointer;
  box-sizing: border-box;
  transition: background-color 0.18s cubic-bezier(0.22, 1, 0.36, 1), opacity 0.18s ease;
}

.mbi-btn::after {
  border: 0;
}

.mbi-action-buttons .mbi-btn {
  flex: 1;
}

.mbi-btn-primary {
  background: var(--awd-accent);
  color: var(--awd-text-on-accent);
}

.mbi-btn-primary:hover {
  background: var(--awd-accent-hover);
}

.mbi-btn-secondary {
  background: var(--awd-surface-2);
  color: var(--awd-text);
  border-color: var(--awd-border);
}

.mbi-btn-secondary:hover {
  background: var(--awd-surface-3);
}

.mbi-btn-ghost {
  background: transparent;
  color: var(--awd-accent-text);
  border-color: var(--awd-border);
}

.mbi-btn-ghost:hover {
  background: var(--awd-accent-wash);
}

.mbi-btn-compact {
  flex: none;
  padding-inline: 14px;
  font-size: 13px;
}

.mbi-btn:disabled {
  opacity: 0.5;
  cursor: default;
}

.mbi-btn:focus-visible {
  outline: 2px solid var(--awd-accent);
  outline-offset: 2px;
}

.mbi-settled {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  min-height: 44px;
  max-width: 680px;
  margin-inline: auto;
  font-size: 14px;
  font-weight: 500;
}

.mbi-settled.is-accepted {
  justify-content: flex-start;
  color: var(--awd-accent-text);
}

.mbi-settled.is-ignored {
  color: var(--awd-text-2);
}

.mbi-settled-mark {
  font-weight: 700;
}

.mbi-settled-text {
  line-height: 1.5;
}

.mbi-detail-placeholder {
  flex: 1;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 14px;
  padding: 32px;
  color: var(--awd-text-2);
  text-align: center;
}

.mbi-placeholder-text {
  margin: 0;
  font-size: 14px;
  color: var(--awd-text-2);
}

/* iPhone Duo / Wide Mobile (>= 720px): clean split master-detail workspace */
@media (min-width: 720px) {
  .mbi-back-btn {
    display: none;
  }

  .mbi-list-pane {
    width: clamp(310px, 38%, 370px);
    flex: none;
    border-inline-end: 1px solid var(--awd-border-subtle);
  }

  .mbi-root.has-detail .mbi-list-pane {
    display: flex;
  }

  .mbi-detail-pane {
    display: flex;
  }

  .mbi-root.has-detail .mbi-detail-pane {
    animation: none;
  }

  .mbi-detail-scroll {
    padding-block: 28px;
    padding-inline: 32px;
  }

  .mbi-action-bar {
    padding-inline: 32px;
  }
}

@media (prefers-reduced-motion: reduce) {
  .is-spinning,
  .mbi-root.has-detail .mbi-detail-pane {
    animation: none;
  }

  .mbi-back-btn,
  .mbi-icon-btn,
  .mbi-segment,
  .mbi-row,
  .mbi-btn {
    transition: none;
  }
}
</style>
