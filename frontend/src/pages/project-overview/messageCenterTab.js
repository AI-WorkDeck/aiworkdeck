// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { normalizeMessageTarget } from '../../utils/messageTargets.js'
import { messageCenterRequest, messageCenterIdentity } from '../../services/messageCenter.js'
import { getDdRequestDetails, ensureLawFirmPlugin } from '../../services/api.js'
import { isGlobalPlugin } from '../../utils/pluginViews.js'
import { ACCOUNT_CHANGED_EVENT } from '../../utils/requireAccount.js'
import { errorText } from '@/utils/errorToast.js'
import { getAssignmentEntry, listAssignments } from '../../services/assignments.js'
import { requestRevisionFocus, loadPendingRevisions } from '../../utils/pendingRevisionStore.js'
import { assignmentTriggerLabel, isFailedAssignmentNotice, isUnreadableAssignmentNotice, messageBadgeCount, takeNewAssignmentNotices } from '../../utils/assignmentNotice.js'
import { showActionToast, dismissActionToasts } from '../../utils/toast.js'

// dev-board#2509: while a run of this matter is in flight the list is re-read this often, until none is.
const ASSIGNMENT_RUN_POLL_MS = 3000
// Right after something that may start a run (an instruction was just confirmed, a file arrived in a matter with an
// active new-file instruction) the list is read this often for this long, so the running strip shows within 2 s.
const ASSIGNMENT_WATCH_POLL_MS = 2000
const ASSIGNMENT_WATCH_WINDOW_MS = 2 * 60 * 1000
// Runs already announced, shared by every workbench instance in this window: a run is said once, whichever instance
// or poll saw it first (after 重试 two polls 6 s apart each announced the same run).
const ANNOUNCED_RUNS = new Set()
// dev-board#2588 walk: a finished run's notice leaves by itself. The entry stays in 待处理 and the badge counts it; the
// sticky ones piled up over the page the lawyer was working on.
const ASSIGNMENT_TOAST_MS = 6000
// The group of this feature's action toasts (dismissed when the workbench that showed them stops).
const ASSIGNMENT_TOASTS = 'assignment'
/** One notice of this feature at a time: a new one takes the place of the last, two never stack over the page's tabs. */
function showNotice(options) {
  if (typeof dismissActionToasts === 'function') dismissActionToasts(ASSIGNMENT_TOASTS)
  showActionToast({ group: ASSIGNMENT_TOASTS, ...options })
}
const watchesNewFiles = row => row?.state === 'ACTIVE' && row?.trigger?.type === 'NEW_FILE'
const isRunActive = row => ['RUNNING', 'QUEUED'].includes(row?.lastRun?.status)
// 拍摄走查 F1: new files arrived for an active new-file instruction and wait to settle (about 15 s) before a run starts.
const waitingOf = row => (row?.state === 'ACTIVE' && !isRunActive(row) && Number(row?.waitingFiles?.count) > 0) ? row.waitingFiles : null

/** The 交办 header label's numbers: instructions that run (ACTIVE) and all the matter has (deleted ones are not listed). */
function assignmentSummary(rows) {
  if (!Array.isArray(rows)) return null
  const live = rows.filter(row => row && row.state !== 'DELETED')
  return { active: live.filter(row => row.state === 'ACTIVE').length, total: live.length }
}

/** What the matter's instructions are waiting on, over its rows: { count, names } or null. */
function assignmentWaiting(rows) {
  if (!Array.isArray(rows)) return null
  let count = 0
  const names = [], keys = []
  for (const row of rows) {
    const waiting = waitingOf(row)
    if (!waiting) continue
    count = Math.max(count, Number(waiting.count))
    for (const name of Array.isArray(waiting.names) ? waiting.names : []) if (name && !names.includes(name)) names.push(name)
    for (const key of Array.isArray(waiting.keys) ? waiting.keys : []) if (key && !keys.includes(key)) keys.push(key)
  }
  return count > 0 ? { count, names: names.slice(0, 3), allNames: names, keys } : null
}

function parseActivityTimeMs(value) {
  if (!value) return null
  if (typeof value === 'number') return Number.isFinite(value) ? value : null
  const s = String(value).trim()
  const m = /^(\d{4})-(\d{2})-(\d{2})[ T](\d{2}):(\d{2})(?::(\d{2}))?/.exec(s)
  if (m && !/[zZ]|[+-]\d{2}:?\d{2}$/.test(s)) {
    return new Date(Number(m[1]), Number(m[2]) - 1, Number(m[3]), Number(m[4]), Number(m[5]), Number(m[6] || 0)).getTime()
  }
  const ts = Date.parse(s)
  return Number.isFinite(ts) ? ts : null
}

function earliestActivityStart(a, b) {
  const aMs = parseActivityTimeMs(a), bMs = parseActivityTimeMs(b)
  if (aMs != null && bMs != null) return aMs <= bMs ? a : b
  return aMs != null ? a : (bMs != null ? b : null)
}

/** Active background work for the persistent inline AI panel status strip (zero silent wait gap). */
function assignmentActivity(rows, waiting, waitingSince, waitingTarget = '') {
  if (Array.isArray(rows)) {
    const runningRows = rows.filter(isRunActive)
    if (runningRows.length) {
      const first = runningRows[0]
      const runStart = first.lastRun?.startedAt || first.lastRun?.queuedAt || null
      return {
        phase: 'running',
        title: String(first.title || '').trim(),
        target: String(first.lastRun?.triggerLabel || waitingTarget || '').trim(),
        startedAt: earliestActivityStart(waitingSince, runStart),
        count: runningRows.length,
      }
    }
  }
  if (waiting && waiting.count > 0) {
    const firstWaiting = Array.isArray(rows) ? rows.find(row => waitingOf(row)) : null
    return {
      phase: 'waiting',
      title: String(firstWaiting?.title || '').trim(),
      target: String((waiting.names && waiting.names[0]) || '').trim(),
      startedAt: waitingSince || null,
      count: waiting.count,
    }
  }
  return null
}

export const messageCenterTabMethods = {
  startMessageCenterBadge() {
    this._messageBadgeStopped = false
    this._messageBadgeSeq = 0
    this._assignmentWatchSince = Date.now()
    this._messageBadgeChanged = () => this.refreshMessageCenterBadge()
    this._messageBadgeTick = () => { this.refreshMessageCenterBadge(); this.refreshAssignmentRuns(); this.pollAssistants?.() }
    this._assignmentRunsChanged = event => {
      if (!event || event.projectId == null || String(event.projectId) === String(this.projectId)) this.refreshAssignmentRuns()
    }
    // The AI panel names the matter when an instruction was just created: a run may start any moment.
    this._assignmentCreated = event => {
      // The open 交办 list or in-doc draft bar settled/toggled a row: re-count without starting a 2m fast window.
      if (event && (event.source === 'list' || event.source === 'draft-bar')) this._assignmentRunsChanged(event)
      else if (event && event.projectId != null && String(event.projectId) === String(this.projectId)) this.watchAssignmentRuns()
      else this._assignmentRunsChanged(event)
    }
    this._assignmentLocalFilesChanged = event => {
      if (event && event.projectId != null && String(event.projectId) !== String(this.projectId)) return
      this._lastLocalFileWatchAt = Date.now()
      if (this._assignmentWatchesNewFiles) this.watchAssignmentRuns()
      else this.refreshAssignmentRuns()
    }
    this._assignmentFilesChanged = event => {
      if (event && event.projectId != null && String(event.projectId) !== String(this.projectId)) return
      // Parallel SSE awd:local-files-changed already triggered an immediate refresh just now.
      if (Date.now() - (this._lastLocalFileWatchAt || 0) < 350) return
      if (this._assignmentWatchesNewFiles) this.watchAssignmentRuns()
      else this.refreshAssignmentRuns()
    }
    this._messageBadgeAccount = () => {
      this._messageBadgeSeq++; this._messageBadgeBusy = false
      this.messageCenterUnread = null; this.messageCenterBadgePartial = false
      this.refreshMessageCenterBadge()
    }
    uni.$on(ACCOUNT_CHANGED_EVENT, this._messageBadgeAccount)
    uni.$on('awd:message-center-changed', this._messageBadgeChanged)
    // A new file may start a run; the AI panel says when one was just created.
    uni.$on('awd:local-files-changed', this._assignmentLocalFilesChanged)
    uni.$on('awd:files-changed', this._assignmentFilesChanged)
    uni.$on('awd:assignments-changed', this._assignmentCreated)
    document.addEventListener('visibilitychange', this._messageBadgeChanged)
    this._messageBadgeTimer = setInterval(this._messageBadgeTick, 30000)
    this.refreshMessageCenterBadge()
    this.refreshAssignmentRuns()
  },
  stopMessageCenterBadge() {
    this._messageBadgeStopped = true; this._messageBadgeSeq++
    this._assignmentWaitingSince = null
    this._assignmentWaitingTarget = ''
    this._assignmentActiveRunId = null
    // Review 16 F16-2: this matter's 交办 notices leave with it (a sticky one clicked later would reach a closed matter)
    if (typeof dismissActionToasts === 'function') dismissActionToasts(ASSIGNMENT_TOASTS)
    clearInterval(this._messageBadgeTimer)
    clearTimeout(this._assignmentRunTimer)
    uni.$off(ACCOUNT_CHANGED_EVENT, this._messageBadgeAccount)
    uni.$off('awd:message-center-changed', this._messageBadgeChanged)
    uni.$off('awd:local-files-changed', this._assignmentLocalFilesChanged)
    uni.$off('awd:files-changed', this._assignmentFilesChanged)
    uni.$off('awd:assignments-changed', this._assignmentCreated)
    document.removeEventListener('visibilitychange', this._messageBadgeChanged)
  },
  async refreshMessageCenterBadge() {
    // A change that lands while a count is in flight (accept, a new entry) is counted again right after it.
    if (this._messageBadgeBusy) { this._messageBadgeAgain = true; return }
    if (this._messageBadgeStopped || this.isClientView || document.hidden || !this.isActiveOverviewInstance()) return
    this._messageBadgeAgain = false
    this._messageBadgeBusy = true
    const sequence = ++this._messageBadgeSeq, identity = messageCenterIdentity()
    const current = () => !this._messageBadgeStopped && sequence === this._messageBadgeSeq && identity === messageCenterIdentity()
    try {
      const result = await messageCenterRequest('counts')
      if (!current() || !this.isActiveOverviewInstance()) return
      // Same sum as the message center's tabs: unread conversations plus notices that are unread or still pending.
      const count = messageBadgeCount(result)
      // A site with no case server at all (cloudStatus 'none') is not a missing source: the count is complete.
      const noCloud = result.cloudStatus === 'none' && !(Array.isArray(result.unavailableSources) && result.unavailableSources.length)
      this.messageCenterBadgePartial = !!result.partial && !noCloud
      // With the cloud part unavailable the local sources still count exactly; only an all-zero partial answer is
      // not trusted (it proves nothing about an empty inbox). Holding the maximum froze the badge for good.
      this.messageCenterUnread = this.messageCenterBadgePartial && count === 0 ? (this.messageCenterUnread || 0) : count
      const grew = this._messageBadgeLastCount != null && count > this._messageBadgeLastCount
      this._messageBadgeLastCount = count
      if (grew) this.refreshFilesForAssignments()
    } catch (_) {
      // Retain the last acknowledged count; unavailable sources are not evidence of an empty inbox.
      if (current()) this.messageCenterBadgePartial = true
    } finally {
      if (sequence === this._messageBadgeSeq) {
        this._messageBadgeBusy = false
        if (this._messageBadgeAgain) this.refreshMessageCenterBadge()
      }
    }
  },
  // dev-board#2509: the count went up or a run of this matter just ended. Look once for new standing-instruction
  // entries: say each one in a short notice that opens it, refresh the open lists, and reload the file tree when the
  // entry belongs to the open matter (the run may have saved a file there).
  async refreshFilesForAssignments() {
    if (this.isClientView) return
    const projectId = this.projectId, identity = messageCenterIdentity()
    try {
      const result = await messageCenterRequest('list', { limit: 20 })
      if (identity !== messageCenterIdentity() || !this.isActiveOverviewInstance()) return
      if (!this._assignmentNoticesSeen) this._assignmentNoticesSeen = ANNOUNCED_RUNS
      const fresh = takeNewAssignmentNotices(result?.notifications, this._assignmentNoticesSeen, this._assignmentWatchSince || 0)
      if (!fresh.length) return
      // Files the assistant could not read: one notice for the lot (twenty unreadable files are one batch, not twenty
      // toasts); every other new entry is said as before, at most three.
      const unreadable = fresh.filter(isUnreadableAssignmentNotice)
      const failed = fresh.filter(notice => !isUnreadableAssignmentNotice(notice) && isFailedAssignmentNotice(notice))
      const done = fresh.filter(notice => !isFailedAssignmentNotice(notice))
      const kinds = [unreadable, failed, done].filter(list => list.length).length
      // 复审 17 F17-6: one poll, one notice. A single kind keeps its own wording (20 unreadable files are one 没能读取
      // notice, one result is named); a mix, or several results, is one summary, so a failure is never pushed out of
      // the stack by successes.
      // dev-board#2588: on an assistant's page the entries are already there (待你决定, its count): no notice over it.
      if (this.assistantVisible) { /* the counts re-read below */ }
      else if (kinds > 1 || done.length > 1) this.announceSummary(done, [...unreadable, ...failed])
      else if (unreadable.length) this.announceUnreadable(unreadable)
      else if (failed.length > 1) this.announceFailures(failed)
      else if (failed.length === 1) this.announceAssignmentEntry(failed[0])
      else if (done.length === 1) this.announceAssignmentEntry(done[0])
      // The badge already counts the new entries; an open message center (its 待处理 tab otherwise waits for its own
      // 15 s poll, so it read one fewer than the badge) and an open 交办 list re-read now.
      uni.$emit('awd:message-center-changed')
      const here = this.hasNamedProject && String(projectId) === String(this.projectId)
        && fresh.some(notice => String(notice.target?.projectId ?? notice.projectId) === String(projectId))
      if (!here) return
      const tree = this.$refs?.fileTree
      if (tree && typeof tree.loadFiles === 'function') tree.loadFiles().then(() => this.syncOpenTabsFromFileTree && this.syncOpenTabsFromFileTree())
      else uni.$emit('awd:files-changed', { projectId })
    } catch (_) { /* The tree still refreshes on focus; a failed peek is not worth a message. */ }
  },
  announceUnreadable(notices) {
    const name = assignmentTriggerLabel(notices[0])
    showNotice({
      title: notices.length === 1 && name
        ? this.$t('assignments.notice.unreadableOne', { name })
        : this.$t('assignments.notice.unreadableMany', { count: notices.length }, notices.length),
      icon: 'error',
      duration: ASSIGNMENT_TOAST_MS,
      actionText: this.$t('assignments.notice.view'),
      dismissText: this.$t('common.close'),
      onTap: () => this.openAssignmentNotice(notices[0].id),
    })
  },
  // 「交办：2 项完成，1 项没有完成」: 查看 opens the first failure (or the first result) in 待处理.
  announceSummary(done, notDone) {
    const key = !notDone.length ? 'summaryDone' : !done.length ? 'failedMany' : 'summaryMixed'
    const first = notDone[0] || done[0]
    showNotice({
      title: this.$t('assignments.notice.' + key, { done: done.length, failed: notDone.length, count: notDone.length || done.length },
        notDone.length || done.length),
      icon: notDone.length ? 'error' : 'success',
      duration: ASSIGNMENT_TOAST_MS,
      actionText: this.$t('assignments.notice.view'),
      dismissText: this.$t('common.close'),
      onTap: () => this.openAssignmentNotice(first.id),
    })
  },
  announceFailures(notices) {
    showNotice({
      title: this.$t('assignments.notice.failedMany', { count: notices.length }, notices.length),
      icon: 'error',
      duration: ASSIGNMENT_TOAST_MS,
      actionText: this.$t('assignments.notice.view'),
      dismissText: this.$t('common.close'),
      onTap: () => this.openAssignmentNotice(notices[0].id),
    })
  },
  // Review 16 F16-2: 查看 on a notice whose matter has since closed does nothing rather than reach a stopped workbench.
  openAssignmentNotice(noticeId) {
    if (this._messageBadgeStopped || typeof this.openMessageCenterTab !== 'function') return
    try { this.openMessageCenterTab({ noticeId }) } catch (_) { /* the target is gone; the entry is still in 待处理 */ }
  },
  announceAssignmentEntry(notice) {
    const failed = isFailedAssignmentNotice(notice)
    const title = notice.title || this.$t('assignments.title')
    const trigger = assignmentTriggerLabel(notice)
    let toastTitle, toastSubtitle = ''
    if (!failed && trigger && trigger !== title) {
      toastTitle = this.$t('assignments.notice.doneFile', { file: trigger })
      toastSubtitle = this.$t('assignments.notice.doneSummary', { title })
    } else if (failed && trigger && trigger !== title) {
      toastTitle = this.$t('assignments.notice.failed', { title })
      toastSubtitle = trigger
    } else {
      toastTitle = this.$t(failed ? 'assignments.notice.failed' : 'assignments.notice.done', { title })
    }
    showNotice({
      title: toastTitle,
      subtitle: toastSubtitle,
      icon: failed ? 'error' : 'success',
      duration: ASSIGNMENT_TOAST_MS,
      actionText: this.$t('assignments.notice.view'),
      dismissText: this.$t('common.close'),
      onTap: () => this.openAssignmentNotice(notice.id),
    })
  },
  // Is a run of the open matter in flight? Drives the persistent status strip & 交办 button, and notices when it ends.
  async refreshAssignmentRuns() {
    clearTimeout(this._assignmentRunTimer)
    if (this._messageBadgeStopped || !this.assignmentsAvailable) {
      this.assignmentsRunning = false
      this.assignmentsWaiting = null
      this.assignmentsActivity = null
      this.assignmentsSummary = null
      this._assignmentWaitingSince = null
      this._assignmentWaitingTarget = ''
      this._assignmentActiveRunId = null
      return
    }
    const projectId = String(this.projectId), serial = this._assignmentRunSerial = (this._assignmentRunSerial || 0) + 1
    let rows
    try { rows = await listAssignments(projectId) } catch (_) { return }
    if (this._messageBadgeStopped || serial !== this._assignmentRunSerial || String(this.projectId) !== projectId) return
    const running = Array.isArray(rows) && rows.some(isRunActive)
    this.assignmentsSummary = assignmentSummary(rows)
    this._assignmentWatchesNewFiles = Array.isArray(rows) && rows.some(watchesNewFiles)
    const ended = this.assignmentsRunning && !running
    // Files stopped waiting without a run starting: the engine gave up on them and wrote 没能读取 entries. Look for the
    // new entries now, as when a run ends; the badge count alone (30 s tick, only when it grew) missed them.
    const waitingNow = running ? null : assignmentWaiting(rows)
    const settledWithoutRun = !!this.assignmentsWaiting && !running && !waitingNow
    const activeRunId = running ? (rows.find(isRunActive)?.lastRun?.id ?? null) : null
    if (running && this._assignmentActiveRunId != null && activeRunId != null && String(activeRunId) !== String(this._assignmentActiveRunId)) {
      this._assignmentWaitingSince = null
      this._assignmentWaitingTarget = ''
    }
    this._assignmentActiveRunId = activeRunId
    if (waitingNow) {
      if (!this._assignmentWaitingSince) this._assignmentWaitingSince = new Date().toISOString()
      if (!this._assignmentWaitingTarget && waitingNow.names && waitingNow.names[0]) this._assignmentWaitingTarget = String(waitingNow.names[0]).trim()
    } else if (!running) {
      this._assignmentWaitingSince = null
      this._assignmentWaitingTarget = ''
    }
    this.assignmentsRunning = running
    this.noteAssignmentWaiting(waitingNow)
    this.assignmentsActivity = assignmentActivity(rows, waitingNow, this._assignmentWaitingSince, this._assignmentWaitingTarget)
    if (ended || settledWithoutRun) { this.refreshMessageCenterBadge(); this.refreshFilesForAssignments() }
    if (running) this._assignmentRunTimer = setTimeout(() => this.refreshAssignmentRuns(), ASSIGNMENT_RUN_POLL_MS)
    // Still waiting for new files to settle: keep the fast rate so the strip transitions seamlessly to 「正在运行」.
    else if (this.assignmentsWaiting || Date.now() < (this._assignmentWatchUntil || 0)) this._assignmentRunTimer = setTimeout(() => this.refreshAssignmentRuns(), ASSIGNMENT_WATCH_POLL_MS)
  },
  // 拍摄走查 F1: new files are waiting to settle. The 交办 button shows it at once; one quiet notice per batch
  // (the batch ends when its run starts or nothing waits any more), which opens the list.
  noteAssignmentWaiting(waiting) {
    const before = this.assignmentsWaiting
    this.assignmentsWaiting = waiting
    if (!waiting) return
    // 实走 W-a: announce each newly arrived file once. A file that waits (or was already announced) never makes a
    // second notice, and a new file is announced even while another one is still waiting.
    if (!this._announcedWaitingNames) this._announcedWaitingNames = new Set()
    // 复审 17 F17-4: every new file counts (the backend sends one key per waiting file, its names only for the first
    // three); keyed by file, not by name, so the same name uploaded again later is a new file
    const keys = Array.isArray(waiting.keys) && waiting.keys.length ? waiting.keys
      : (Array.isArray(waiting.allNames) ? waiting.allNames : (waiting.names || []))
    const fresh = keys.filter(key => !this._announcedWaitingNames.has(key))
    if (keys.length) {
      if (!fresh.length) return
      fresh.forEach(key => this._announcedWaitingNames.add(key))
      if (this._announcedWaitingNames.size > 500) this._announcedWaitingNames = new Set(fresh)
    } else if (before) {
      return   // nothing to tell batches apart: one notice per waiting spell, as before
    }
    const names = Array.isArray(waiting.allNames) ? waiting.allNames : (waiting.names || [])
    const freshNames = waiting.keys && waiting.keys.length
      ? names.filter((name, i) => fresh.includes(waiting.keys[i]))
      : names.filter(name => fresh.includes(name))
    const shown = keys.length ? { count: fresh.length, names: freshNames.slice(0, 3) } : waiting
    // Round-9 P0 #2: keep Explorer in lockstep with the 「收到新文件」 toast / 「准备中」 strip
    // when the fast poll detects the dropped file slightly ahead of FileTree's SSE refresh.
    if (Date.now() - (this._lastLocalFileWatchAt || 0) > 300) {
      const tree = this.$refs?.fileTree
      if (tree && typeof tree.loadFiles === 'function') tree.loadFiles()
    }
    showNotice({
      title: this.assignmentWaitingText(shown),
      icon: 'none',
      duration: 5000,
      onTap: () => this.openAssignmentsList(this.projectId),
    })
  },
  // 「收到新文件「X」，交办稍后开始」 / 「收到 3 份新文件，交办稍后开始」: the notice and the 交办 button's tooltip.
  assignmentWaitingText(waiting) {
    if (!waiting) return ''
    const name = waiting.names && waiting.names[0]
    return waiting.count === 1 && name
      ? this.$t('assignments.notice.waitingOne', { name })
      : this.$t('assignments.notice.waitingMany', { count: waiting.count }, waiting.count)
  },
  // Read the list at the fast rate for the next two minutes (the 30 s tick stays the idle rate).
  watchAssignmentRuns() {
    this._assignmentWatchUntil = Date.now() + ASSIGNMENT_WATCH_WINDOW_MS
    this.refreshAssignmentRuns()
  },
  // Lead from an entry to the matter's 交办 list (raise the cap, pick another model). Another matter is opened first.
  openAssignmentsList(projectId) {
    if (projectId != null && String(projectId) !== String(this.projectId || '')) {
      return this.leaveWorkbench(`/pages/project-overview/project-overview?id=${encodeURIComponent(projectId)}&assignments=1`)
    }
    if (!this.assignmentsAvailable) return false
    if (!this.showAiPanel) this.toggleAiPanel()
    this.rightPaneKey = 'ai'
    this.showHistoryDrawer = false
    this.showAssignmentsDrawer = true
    return true
  },
  // A 交办 row's 「上次 …」: open that run's entry in the message center (the list closes; the entry is the result).
  openAssignmentEntry(runId) {
    if (runId == null || runId === '') return
    this.showAssignmentsDrawer = false
    this.openMessageCenterTab({ noticeId: 'local:assignment:' + runId })
  },
  // options.startWhereNeeded (the avatar badge): a newly opened center starts on the tab that has something in it.
  // An already open one keeps the tab the lawyer is on.
  openMessageCenterTab(options = {}) {
    // Slice 2 live-walk P2 (dev-board#2509): opening 消息中心 via bell icon / menu / jump clears active 交办完成 toasts
    // just like clicking 查看 does, so they never float over the 消息中心 header.
    if (typeof dismissActionToasts === 'function') dismissActionToasts(ASSIGNMENT_TOASTS)
    for (const pane of ['left', 'right']) {
      const existing = this[pane === 'left' ? 'leftFiles' : 'rightFiles'].find(tab => tab.tabType === 'message-center')
      if (!existing) continue
      if (options.conversationId) {
        existing.messageFocus = ''
        this.$nextTick(() => { existing.messageFocus = String(options.conversationId) })
      }
      if (options.noticeId) {
        existing.noticeFocus = ''
        this.$nextTick(() => { existing.noticeFocus = String(options.noticeId) })
      }
      this[pane === 'left' ? 'activeFileIdLeft' : 'activeFileIdRight'] = existing.id
      this.focusedPane = pane
      if (pane === 'right' && !this.splitMode) this.splitMode = true
      this.$nextTick(() => this.triggerWorkbenchResize())
      return
    }
    const pane = this.splitMode && this.focusedPane === 'right' ? 'right' : 'left'
    this[pane === 'left' ? 'leftFiles' : 'rightFiles'].push({ id: 'message-center', tabType: 'message-center', name: this.$t('messageCenter.title'), messageFocus: options.conversationId || '', noticeFocus: options.noticeId || '', messageStartWhereNeeded: !!options.startWhereNeeded })
    this[pane === 'left' ? 'activeFileIdLeft' : 'activeFileIdRight'] = 'message-center'
    this.focusedPane = pane
    this.$nextTick(() => this.triggerWorkbenchResize())
  },
  async inviteMessageProject(conversation) {
    const id = String(conversation?.localProjectId || '')
    if (!/^[1-9][0-9]{0,15}$/.test(id)) throw new Error(this.$t('messageCenter.projectUnavailable'))
    if (id !== String(this.projectId || '')) return this.leaveWorkbench(`/pages/project-overview/project-overview?id=${id}&inviteMembers=1`)
    this.showInviteModal = true
    return true
  },
  async resolveMessageTarget(notificationId) {
    if (typeof notificationId !== 'string' || !notificationId || notificationId.length > 512) return
    const identity = messageCenterIdentity()
    try {
      const result = await messageCenterRequest('target', { id: notificationId })
      if (identity !== messageCenterIdentity() || !this.isActiveOverviewInstance()) return
      await this.openMessageTarget(result.target || result, notificationId)
    } catch (error) {
      if (identity === messageCenterIdentity()) uni.showToast({ title: errorText(error, this.$t('messageCenter.openFailed')), icon: 'none' })
    }
  },
  async openMessageTarget(value, notificationId, options = null) {
    const target = normalizeMessageTarget(value)
    if (!target || !this.isActiveOverviewInstance()) throw new Error(this.$t('messageCenter.targetUnavailable'))
    const identity = messageCenterIdentity()
    const stillCurrent = () => identity === messageCenterIdentity() && this.isActiveOverviewInstance()
    if (target.kind === 'im') { this.openMessageCenterTab({ conversationId: target.conversationId }); return true }
    // Invited-client project numbers belong to the remote connection, never the local project table.
    if (target.kind === 'dd-client') { this.openDdClientTab(target); return true }
    // dev-board#2588: an assistant's own conversation lives in its hidden workspace, never opened as a project
    const elsewhere = target.projectId && String(target.projectId) !== String(this.projectId || '')
    const workspace = elsewhere ? await this.assistantWorkspaceOf?.(target.projectId) : null
    if (!stillCurrent()) return false
    if (workspace) {
      if (!workspace.assistant) throw new Error(this.$t('messageCenter.targetUnavailable'))
      return this.openAssistantTab(workspace.assistant.id, { page: 'chat', conversationId: target.kind === 'agent' ? target.conversationId : null })
    }
    if (elsewhere) {
      if (!notificationId) throw new Error(this.$t('messageCenter.targetUnavailable'))
      return this.leaveWorkbench(`/pages/project-overview/project-overview?id=${target.projectId}&messageId=${encodeURIComponent(notificationId)}`)
    }
    if (target.kind === 'dd') {
      const result = await getDdRequestDetails(target.requestId, target.projectId)
      if (!stillCurrent()) return false
      const detail = result.data || result
      const request = detail.request || detail
      if (String(request.id) !== target.requestId) throw new Error(this.$t('messageCenter.targetUnavailable'))
      this.handleOpenDdRequest({ ...request, focusItemId: target.itemId || null })
      return true
    }
    if (target.kind === 'agent') { this.openConversationInPanel(target.conversationId); return true }
    // dev-board#2509: a standing-instruction entry opens either the saved draft or the document carrying pending revisions
    if (target.kind === 'assignment') {
      const entry = await getAssignmentEntry(target.recordId)
      if (!stillCurrent()) return false
      const fileId = (options && options.fileId) || entry?.outputFile?.id || entry?.revisionProposal?.fileId
      if (!fileId || String(entry.projectId) !== String(target.projectId)) throw new Error(this.$t('messageCenter.targetUnavailable'))
      if (entry?.revisionProposal?.id || (options && options.revisionId)) {
        requestRevisionFocus({
          fileId,
          revisionId: (options && options.revisionId) || entry.revisionProposal.id,
          autoApply: !!(options && options.autoApply),
        })
        loadPendingRevisions(entry.projectId)
      }
      await this.openFileLinkTarget({ fileId }, this.focusedPane || 'left')
      return true
    }
    // dev-board#1896: a client question the Q&A assistant handed to the lawyer opens that case's builder and its to-dos
    if (target.kind === 'client-agent') { this.openClientAgentTab(); return true }
    if (target.kind === 'calendar' || target.kind === 'plugin') {
      await this.loadDynamicPlugins()
      if (!stillCurrent()) return false
      const pluginId = target.kind === 'calendar' ? 'calendar' : target.pluginId
      let plugin = this.dynamicPlugins.find(p => p.pluginId === pluginId)
      // C18：律所管理随应用内置。没启用时就地一键启用，再接着打开，不让人去插件市场找
      if (!plugin && pluginId === 'lawfirm-management') {
        if (!(await this.confirmEnableLawFirmPlugin())) return false
        await ensureLawFirmPlugin()
        uni.$emit('awd:market-changed')
        await this.loadDynamicPlugins()
        if (!stillCurrent()) return false
        plugin = this.dynamicPlugins.find(p => p.pluginId === pluginId)
      }
      if (!plugin) throw new Error(this.$t('messageCenter.pluginUnavailable'))
      // Installed but project-scoped: the user only needs to open a project, not to check the plugin center.
      if (!this.hasProject && !isGlobalPlugin(plugin)) throw Object.assign(new Error(this.$t('messageCenter.projectRequired')), { projectRequired: true })
      if (target.kind === 'calendar') this.openCalendarTab({ focus: target.recordId })
      else if (pluginId === 'lawfirm-management') await this.handleOpenLawFirmPlugin({ tab: target.view, recordId: target.recordId })
      else {
        this.openPluginTab(pluginId)
        this.$nextTick(() => { if (stillCurrent()) uni.$emit('awd:plugin-sidebar-command', { pluginId, command: 'message-open', view: target.view, recordId: target.recordId, projectId: this.projectId,
          ...(pluginId === 'tabular-review' ? { tableId: target.tableId, fileId: target.fileId, columnId: target.columnId } : {}) }) })
      }
      return true
    }
    throw new Error(this.$t('messageCenter.targetUnavailable'))
  },

  confirmEnableLawFirmPlugin() {
    return new Promise(resolve => uni.showModal({
      title: this.$t('messageCenter.enableLawFirmTitle'),
      content: this.$t('messageCenter.enableLawFirmBody'),
      confirmText: this.$t('messageCenter.enableLawFirmConfirm'),
      cancelText: this.$t('common.cancel'),
      success: res => resolve(!!res.confirm),
      fail: () => resolve(false),
    }))
  },
}
