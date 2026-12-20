// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Standing instructions (交办, dev-board#2509): the sentences shown in the AI panel list and in the message-center entry.
// Pure: every function takes the translator `t(key, params)` (and a locale for dates), so node tests run it directly.

const pad = n => String(n).padStart(2, '0')
// The backend sends local wall-clock times without a zone, e.g. scheduledFor "2026-12-18 09:00" or a LocalDateTime
// "2026-12-18T09:00:05". WebKit rejects the space form in `new Date(...)`, so read those fields ourselves (local time).
const LOCAL_DATE_TIME = /^(\d{4})-(\d{2})-(\d{2})(?:[ T](\d{2}):(\d{2})(?::(\d{2})(?:\.\d+)?)?)?$/
const toDate = value => {
  if (value == null || value === '') return null
  if (typeof value === 'string') {
    const m = LOCAL_DATE_TIME.exec(value.trim())
    if (m) {
      const date = new Date(Number(m[1]), Number(m[2]) - 1, Number(m[3]), Number(m[4] || 0), Number(m[5] || 0), Number(m[6] || 0))
      return Number.isFinite(date.getTime()) ? date : null
    }
  }
  const date = new Date(value)
  return Number.isFinite(date.getTime()) ? date : null
}
const hhmm = date => `${pad(date.getHours())}:${pad(date.getMinutes())}`
const sameDay = (a, b) => a.getFullYear() === b.getFullYear() && a.getMonth() === b.getMonth() && a.getDate() === b.getDate()

/** Format a YYYY-MM-DD local date into human-readable form (never raw ISO/UTC). */
export function formatHumanDate(isoDate, locale = 'zh-CN') {
  const date = toDate(isoDate)
  if (!date) return ''
  const norm = String(locale || 'zh-CN').toLowerCase()
  if (norm.startsWith('zh')) {
    return `${date.getFullYear()} 年 ${date.getMonth() + 1} 月 ${date.getDate()} 日`
  }
  try {
    return new Intl.DateTimeFormat(locale, { year: 'numeric', month: 'short', day: 'numeric' }).format(date)
  } catch (_) {
    return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}`
  }
}

/** 「新文件进入本项目时」/「每天 09:00」/「每周一 09:00」/「2027 年 1 月 15 日前 3 天」. Mon = 1 … Sun = 7. */
export function triggerSentence(trigger, t, locale = 'zh-CN') {
  if (!trigger) return ''
  if (trigger.type === 'NEW_FILE') return t('assignments.trigger.newFile')
  if (trigger.type === 'DATE_APPROACHING') {
    const date = formatHumanDate(trigger.targetDate, locale)
    if (!date) return ''
    const days = Math.max(0, Math.floor(Number(trigger.leadDays) || 0))
    const label = typeof trigger.targetLabel === 'string' ? trigger.targetLabel.trim() : ''
    if (days === 0) {
      return label
        ? t('assignments.trigger.dateApproachingOnDayLabeled', { date, label })
        : t('assignments.trigger.dateApproachingOnDay', { date })
    }
    return label
      ? t('assignments.trigger.dateApproachingLabeled', { date, label, days }, days)
      : t('assignments.trigger.dateApproaching', { date, days }, days)
  }
  if (trigger.type !== 'SCHEDULE') return ''
  const time = trigger.timeOfDay || ''
  if (trigger.frequency === 'WEEKLY') {
    const day = Number(trigger.dayOfWeek)
    if (!(day >= 1 && day <= 7)) return ''
    return t('assignments.trigger.weekly', { day: t('assignments.weekday.' + day), time })
  }
  if (trigger.frequency === 'DAILY') return t('assignments.trigger.daily', { time })
  return ''
}

/** `$0.03` / `¥0.21`. Unknown amount → '' (never shown as 0). */
export function formatMoney(cents, currency) {
  const value = Number(cents)
  if (cents == null || cents === '' || !Number.isFinite(value)) return ''
  const amount = (value / 100).toFixed(2)
  if (currency === 'USD') return '$' + amount
  if (currency === 'CNY') return '¥' + amount
  return currency ? `${amount} ${currency}` : amount
}

/**
 * Cost of one run. NONE (nothing charged) → ''; PENDING → 「结算中」; UNKNOWN (may have been charged, can no longer be
 * worked out) → 「费用未知」; NOT_BILLED (not through the AWD account) → 「不经 AWD 计费」; ESTIMATE → 「约 $0.03」; SETTLED → `$0.03`.
 */
export function costText(cost, t) {
  if (!cost || cost.state === 'NONE') return ''
  if (cost.state === 'UNKNOWN') return t('assignments.cost.unknown')
  // Usage that did not go through the AI WorkDeck account: no amount to show, and it is not 「结算中」 either.
  if (cost.state === 'NOT_BILLED') return t('assignments.cost.notBilled')
  if (cost.state === 'PENDING') return t('assignments.cost.pending')
  const money = formatMoney(cost.cents, cost.currency)
  if (!money) return t('assignments.cost.pending')
  return cost.state === 'ESTIMATE' ? t('assignments.cost.estimate', { amount: money }) : money
}

/**
 * 「本月 $0.12 / $5.00」; spend that is still partly an estimate reads 「本月约 $0.12 / $5.00」.
 * When part of the month's cost cannot be worked out (`spentMonth.unknown`) no figure is shown: 「本月花费结算中 / 上限 $5.00」.
 */
export function monthSpendText(assignment, t) {
  const cap = formatMoney(assignment?.capCents, assignment?.capCurrency)
  const spent = assignment?.spentMonth
  if (spent?.unknown) return cap ? t('assignments.month.unknownOfCap', { cap }) : t('assignments.cost.pending')
  const money = spent ? formatMoney(spent.cents, spent.currency || assignment?.capCurrency) : ''
  if (!money) return cap ? t('assignments.month.capOnly', { cap }) : ''
  if (!cap) return t(spent.pending || spent.estimate ? 'assignments.month.spentAbout' : 'assignments.month.spent', { spent: money })
  return t(spent.pending || spent.estimate ? 'assignments.month.aboutOfCap' : 'assignments.month.ofCap', { spent: money, cap })
}

/**
 * Matter-level monthly spend summary across all standing instructions in this matter.
 * Returns '' when there are no items or currencies are mixed; never sums unknown spend as 0.
 */
export function matterMonthSpendText(items, t) {
  if (!Array.isArray(items) || !items.length) return ''
  let totalCents = 0, currency = '', hasUnknown = false, hasEstimate = false, hasPending = false, hasAmount = false
  for (const item of items) {
    const spent = item && item.spentMonth
    const cur = (spent && spent.currency) || (item && item.capCurrency) || ''
    if (cur) {
      if (currency && currency !== cur) return ''
      currency = cur
    }
    if (spent?.unknown) { hasUnknown = true; continue }
    if (spent?.pending) hasPending = true
    if (spent?.estimate) hasEstimate = true
    if (spent && spent.cents != null && spent.cents !== '' && Number.isFinite(Number(spent.cents))) {
      totalCents += Number(spent.cents)
      hasAmount = true
    }
  }
  if (hasUnknown) return t('assignments.month.matterTotalPending')
  if (!hasAmount || !currency) return ''
  const money = formatMoney(totalCents, currency)
  if (!money) return ''
  return t(hasPending || hasEstimate ? 'assignments.month.matterTotalAbout' : 'assignments.month.matterTotal', { spent: money })
}

/** 「今天 09:00」/「昨天 09:00」/「12月18日 09:00」(year added when it is not this year). */
export function shortDateTime(value, t, locale = 'zh-CN', now = new Date()) {
  const date = toDate(value)
  if (!date) return ''
  const time = hhmm(date)
  if (sameDay(date, now)) return t('assignments.time.today', { time })
  const yesterday = new Date(now.getFullYear(), now.getMonth(), now.getDate() - 1)
  if (sameDay(date, yesterday)) return t('assignments.time.yesterday', { time })
  const options = { month: 'short', day: 'numeric', ...(date.getFullYear() === now.getFullYear() ? {} : { year: 'numeric' }) }
  let day
  try { day = new Intl.DateTimeFormat(locale, options).format(date) } catch (_) { day = `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}` }
  return t('assignments.time.dateTime', { date: day, time })
}

/** Last run on the list row: { text, failed }. */
export function lastRunText(lastRun, t, locale, now) {
  if (!lastRun) return { text: t('assignments.lastRun.never'), failed: false }
  if (lastRun.status === 'QUEUED' || lastRun.status === 'RUNNING') return { text: t('assignments.lastRun.running'), failed: false }
  const when = shortDateTime(lastRun.finishedAt, t, locale, now)
  if (lastRun.status === 'FAILED') return { text: when ? t('assignments.lastRun.failedAt', { time: when }) : t('assignments.lastRun.failed'), failed: true }
  if (!when) return { text: t('assignments.lastRun.never'), failed: false }
  if (lastRun.decision === 'ACCEPTED') return { text: t('assignments.lastRun.acceptedAt', { time: when }), failed: false }
  if (lastRun.decision === 'IGNORED') return { text: t('assignments.lastRun.ignoredAt', { time: when }), failed: false }
  return { text: t('assignments.lastRun.succeededAt', { time: when }), failed: false }
}

const PAUSED_KEYS = {
  USER: 'paused', CAP: 'pausedCap', CAP_LOW: 'pausedCapLow', NO_BALANCE: 'pausedNoBalance', NOT_SIGNED_IN: 'pausedNotSignedIn',
  COST_UNKNOWN: 'pausedCostUnknown', MODEL_GONE: 'pausedModelGone', NO_ACCESS: 'pausedNoAccess',
  ERROR: 'pausedError',
}

/** 「启用中」 when active; 「已完成」 when completed; 「已暂停」 or 「已暂停：本月上限已到」 etc. when paused. */
export function stateLabel(assignment, t) {
  if (!assignment) return ''
  if (assignment.state === 'ACTIVE') return t('assignments.state.active')
  if (assignment.state === 'COMPLETED') return t('assignments.state.completed')
  if (assignment.state !== 'PAUSED') return ''
  // On the cap, but the total leans on estimates for runs whose cost is not confirmed yet: say so, and how it resumes.
  if (assignment.pausedReason === 'CAP' && assignment.spentMonth?.capReachedWithUnconfirmed) return t('assignments.state.pausedCapUnconfirmed')
  return t('assignments.state.' + (PAUSED_KEYS[assignment.pausedReason] || 'paused'))
}

/** Entry chip: { text, tone: 'pending' | 'done' | 'muted' | 'danger' }. */
export function entryStateLabel(entry, t) {
  if (!entry) return { text: '', tone: 'muted' }
  if (entry.decision === 'ACCEPTED') return { text: t('assignments.entry.accepted'), tone: 'done' }
  if (entry.decision === 'IGNORED') return { text: t('assignments.entry.ignored'), tone: 'muted' }
  if (entry.status === 'FAILED') return { text: t('assignments.entry.failed'), tone: 'danger' }
  return { text: t('assignments.entry.pending'), tone: 'pending' }
}

/** What started the run: 「合同.docx」/「合同.docx 和另外 2 个文件」/「计划于 12月18日 09:00」/「2027 年 1 月 15 日前 3 天」. */
export function entryTriggerText(trigger, t, locale, now) {
  if (!trigger) return ''
  const files = Array.isArray(trigger.files) ? trigger.files.filter(f => f && f.name) : []
  if (files.length === 1) return files[0].name
  if (files.length > 1) return t('assignments.entry.files', { name: files[0].name, count: files.length - 1 })
  if (trigger.type === 'DATE_APPROACHING' && trigger.targetDate) {
    return triggerSentence(trigger, t, locale)
  }
  if (trigger.type === 'SCHEDULE' && trigger.scheduledFor) {
    const when = shortDateTime(trigger.scheduledFor, t, locale, now)
    if (when) return t('assignments.entry.scheduled', { time: when })
  }
  return trigger.type === 'NEW_FILE' ? t('assignments.trigger.newFile') : ''
}

/** Monthly cap typed by the lawyer (in account currency units) → cents, or null when not a positive amount. */
export function capFromInput(raw) {
  const text = String(raw == null ? '' : raw).trim()
  if (!/^\d{1,6}(\.\d{1,2})?$/.test(text)) return null
  const cents = Math.round(Number(text) * 100)
  return cents > 0 ? cents : null
}

/** Cents → the editable amount: 500 → '5', 250 → '2.5', 1234 → '12.34'. */
export function capToInput(cents) {
  const value = Number(cents)
  if (cents == null || !Number.isFinite(value) || value <= 0) return ''
  return String(Number((value / 100).toFixed(2)))
}

const FILE_EXT_RE = /\.[A-Za-z0-9]{1,8}$/
const TRAILING_PAREN_RE = /[（(][^）()\r\n]{1,24}[）)]$/

/**
 * Splits a draft filename into `{ stem, tail }` so trailing parenthesized markers + extension
 * (e.g. `（草稿）.docx` or `(Draft).docx`) stay inside one non-breaking span and never split mid-parentheses.
 * Scans strictly from the right (linear O(n) worst-case, zero regex backtracking).
 */
export function splitFilenameSuffix(name) {
  const raw = String(name == null ? '' : name)
  if (!raw) return { stem: '', tail: '' }
  const extMatch = FILE_EXT_RE.exec(raw)
  const ext = extMatch ? extMatch[0] : ''
  const beforeExt = ext ? raw.slice(0, raw.length - ext.length) : raw
  const parenMatch = TRAILING_PAREN_RE.exec(beforeExt)
  if (parenMatch && parenMatch.index > 0) {
    return { stem: beforeExt.slice(0, parenMatch.index), tail: parenMatch[0] + ext }
  }
  if (ext && beforeExt.length > 0) {
    return { stem: beforeExt, tail: ext }
  }
  return { stem: raw, tail: '' }
}

const CJK_RE = /[\u4E00-\u9FFF]/
const ZH_FILLER = /新文件|每次|每来|先出|先做|先|生成|整理|输出|出具|制作|写一份|出一份|一份|并且|以及|与|和|及|并|的|了|把|给|我/g
const EN_STOP = new Set(['a', 'an', 'the', 'and', 'or', 'for', 'of', 'to', 'on', 'in', 'with', 'first', 'write', 'create', 'make', 'draft', 'give', 'me', 'new', 'file', 'files', 'each', 'time', 'every', 'whenever'])

/**
 * Returns false when `instruction` duplicates or nearly duplicates `title`
 * (e.g. "新文件摘要与风险清单" vs "先出摘要和风险清单"), avoiding clumsy stacked repetition on cards.
 * Uses Unicode-aware tokenization (`\p{L}\p{N}`) so all 20 locales (incl. ar-SA, ru-RU, ko-KR, th-TH, hi-IN, el-GR, accented EU) work accurately.
 */
export function shouldShowInstructionSubtitle(title, instruction) {
  const t = String(title || '').trim()
  const ins = String(instruction || '').trim()
  if (!t || !ins || t === ins) return false
  if (CJK_RE.test(t) || CJK_RE.test(ins)) {
    const norm = s => s.replace(/[\s\p{P}\p{S}]+/gu, '').replace(ZH_FILLER, '')
    const nt = norm(t), ni = norm(ins)
    if (!ni) return false
    if (nt.includes(ni) || ni.includes(nt)) return Math.abs(ni.length - nt.length) > 6
    const setT = new Set([...nt])
    let hit = 0
    for (const ch of ni) if (setT.has(ch)) hit++
    return (hit / ni.length) < 0.72
  }
  const tokens = s => s.toLowerCase().replace(/[^\p{L}\p{N}\s]+/gu, ' ').split(/\s+/).filter(w => w && !EN_STOP.has(w))
  const tt = tokens(t), ti = tokens(ins)
  if (!ti.length) return t.toLowerCase() !== ins.toLowerCase()
  const setT = new Set(tt)
  let hit = 0
  for (const w of ti) if (setT.has(w)) hit++
  return (hit / ti.length) < 0.72
}
