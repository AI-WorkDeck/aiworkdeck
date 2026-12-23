// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 项目概览「我现在该做什么」的全部规则（dev-board#2641）：谁当主角、给哪些按钮、列表切几行、
// 时间怎么说、哪一组该出现。组件只负责画。
//
// 与 calendar/taskUtils.js 同一约定：不 import Vue / uni / i18n / '@/'，文案收 translate 参数，
// 当前时刻由 now 注入，node --test 直接导入（tests/project-home/overview-next.test.mjs）。
//
// access = { userId, isClient, canEdit }：
//   canEdit 只在确有写权限时为真（客户与只读成员为假），一切写操作按钮都看它；
//   isClient 时没有主角、没有手填的下一步（律师写给自己的），任何地方不得出现文件名与负责人。
// 后端给客户的任务可能干脆没有 assigneeId / assigneeName / notes / files / fileName，缺字段不许报错。
import { toUserMessage } from '../../utils/userMessage.js'
import { isDone, compareDue, daysUntil, localDateKey, timeOf, taskFiles } from '../calendar/taskUtils.js'
import { HIDDEN_SYSTEM_FOLDER_NAMES } from '../../utils/fileTreeBuild.js'

export const GROUP_LIMIT = 5
/** 任务标题上限；超出时原文全文进 notes（下一步上限 2048，notes 上限 4000，放得下）。 */
export const TASK_TITLE_MAX = 500

const TEMPLATE_FOLDER_NAME = '_模板'
const TEMPLATE_PROFILE_FILE = '画像.json'

export function sliceGroup(list, limit = GROUP_LIMIT) {
  const all = Array.isArray(list) ? list : []
  return { rows: all.slice(0, limit), more: all.length > limit }
}

// ==================== 主角 ====================

/**
 * 案卷里有没有客户成员：true / false / null（还不知道）。只有名单完整时才敢说「没有」：
 * 本机名单属于当前项目且已加载；
 * 并且确知案卷没进案件库（linked === false），或云端名单已成功并入。
 */
export function clientMembership({ localLoaded, linked, cloudMerged, clientCount }) {
  if (clientCount > 0) return true
  return localLoaded && (linked === false || cloudMerged) ? false : null
}

/** 未完成的任务里哪些算「我的」：负责人是我，或者没有负责人。 */
export function isMine(task, { userId } = {}) {
  if (task.assigneeId == null) return true
  return userId != null && userId !== '' && String(task.assigneeId) === String(userId)
}

export function dueTier(task, now = new Date()) {
  const d = daysUntil(task && task.dueDate, now)
  if (d === null) return 'none'
  if (d < 0) return 'overdue'
  return d === 0 ? 'today' : d === 1 ? 'tomorrow' : 'later'
}

const URGENT = ['overdue', 'today', 'tomorrow']
const openTasks = (tasks) => (Array.isArray(tasks) ? tasks : []).filter((t) => t && !isDone(t)).sort(compareDue)
const trimmed = (text) => String(text || '').trim()

/** 截止最近（逾期 / 今天 / 明天）的那条我的任务；有它就不必等别的数据。 */
export function urgentTask(tasks, access, now = new Date()) {
  if (access.isClient) return null
  return openTasks(tasks).find((t) => isMine(t, access) && URGENT.includes(dueTier(t, now))) || null
}

/**
 * 主角：{kind:'task',task} | {kind:'next',text} | {kind:'file',file} | {kind:'empty'} | null。
 * null = 没有主角但页面不空（比如只有别人的任务）；客户身份下恒为 null。
 */
export function chooseHero({ tasks, nextStep, files, access, now = new Date() }) {
  if (access.isClient) return null
  const urgent = urgentTask(tasks, access, now)
  if (urgent) return { kind: 'task', task: urgent }
  const text = trimmed(nextStep)
  if (text) return { kind: 'next', text }
  const open = openTasks(tasks)
  const mine = open.find((t) => isMine(t, access))
  if (mine) return { kind: 'task', task: mine }
  if (files && files.length) return { kind: 'file', file: files[0] }
  return open.length ? null : { kind: 'empty' }
}

/** 任务关联的第一份还在的文件（文件已删的 fileName 为 null）。 */
export function linkedFile(task) {
  return taskFiles(task).find((f) => f.fileName) || null
}

/**
 * 主角 → 按钮。要换主按钮规则只改这里。
 * [{ key: 'open' | 'complete' | 'add-task', primary?, file?, short? }]
 */
export function heroActions(hero, access) {
  if (!hero || access.isClient) return []
  const actions = []
  const file = hero.kind === 'task' ? linkedFile(hero.task)
    : hero.kind === 'file' ? { fileId: hero.file.id, fileName: hero.file.name } : null
  // 主角就是这份文件时标题已经是文件名，按钮只写「打开」
  if (file) actions.push({ key: 'open', primary: true, file, short: hero.kind === 'file' })
  if (access.canEdit && (hero.kind === 'task' || hero.kind === 'next')) actions.push({ key: 'complete' })
  if (access.canEdit && hero.kind === 'file') actions.push({ key: 'add-task' })
  return actions
}

/** 与主角同一档（逾期 / 今天 / 明天）的我的其他任务有几件。 */
export function heroPeers({ tasks, hero, access, now = new Date() }) {
  const tier = hero && hero.kind === 'task' ? dueTier(hero.task, now) : 'none'
  if (!URGENT.includes(tier)) return { count: 0, tier }
  const count = openTasks(tasks).filter((t) => t.id !== hero.task.id && isMine(t, access) && dueTier(t, now) === tier).length
  return { count, tier }
}

const PEER_KEYS = { overdue: 'projects.next.moreOverdue', today: 'projects.next.moreToday', tomorrow: 'projects.next.moreTomorrow' }
export function peersText({ count, tier }, translate) {
  return count ? translate(PEER_KEYS[tier], { count }, count) : ''
}

// ==================== 时间文案 ====================

/** 'YYYY-MM-DD' → 「12月24日 周四」/「Thu, Dec 24」；不在今年的带年份。 */
export function formatDay(dateKey, now = new Date(), locale = 'zh-CN') {
  const [y, m, d] = String(dateKey || '').split('-').map(Number)
  if (!y || !m || !d) return String(dateKey || '')
  const date = new Date(y, m - 1, d)
  const thisYear = y === now.getFullYear()
  if (String(locale).toLowerCase().startsWith('zh')) {
    const weekday = new Intl.DateTimeFormat(locale, { weekday: 'short' }).format(date)
    return `${thisYear ? '' : y + '年'}${m}月${d}日 ${weekday}`
  }
  return new Intl.DateTimeFormat(locale, { weekday: 'short', month: 'short', day: 'numeric', ...(thisYear ? {} : { year: 'numeric' }) }).format(date)
}

const joinTime = (text, time) => (time ? `${text} ${time}` : text)

/** 主角的时间行：{ lead, rest, tone }；没有日期返回 null。tone 只加颜色，话已经说在文字里。 */
export function heroTimeLine(task, translate, now = new Date(), locale = 'zh-CN') {
  const tier = dueTier(task, now)
  if (tier === 'none') return null
  const time = timeOf(task)
  const day = joinTime(formatDay(task.dueDate, now, locale), time)
  if (tier === 'overdue') {
    const count = -daysUntil(task.dueDate, now)
    return { lead: translate('projects.next.overdueDays', { count }, count), rest: day, tone: 'overdue' }
  }
  if (tier === 'today') return { lead: translate('projects.next.dueToday'), rest: time, tone: 'today' }
  if (tier === 'tomorrow') return { lead: translate('projects.next.dueTomorrow'), rest: day, tone: '' }
  return { lead: translate('projects.next.dueOn', { date: day }), rest: '', tone: '' }
}

/** 列表行右侧的时间：{ text, tone }。 */
export function taskWhen(task, translate, now = new Date(), locale = 'zh-CN') {
  const tier = dueTier(task, now)
  if (tier === 'none') return { text: '', tone: '' }
  if (tier === 'overdue') {
    const count = -daysUntil(task.dueDate, now)
    return { text: translate('projects.next.overdueDays', { count }, count), tone: 'overdue' }
  }
  const day = tier === 'today' ? translate('calendar.dueTodayShort')
    : tier === 'tomorrow' ? translate('calendar.dueTomorrow') : formatDay(task.dueDate, now, locale)
  return { text: joinTime(day, timeOf(task)), tone: tier === 'today' ? 'today' : '' }
}

/** 到本机下一个零点还有多少毫秒。 */
export function msToNextMidnight(now = new Date()) {
  return new Date(now.getFullYear(), now.getMonth(), now.getDate() + 1).getTime() - now.getTime()
}

// ==================== 任务列表 ====================

/**
 * 主角之外的任务，与挑主角同一个次序：已逾期 / 今天 / 明天的按截止先后 → 手填的下一步 → 以后的按截止先后。
 * { rows: [{ key, kind:'task', task } | { key:'next', kind:'next', text }], total, more, focusKey }
 *   expandAll：点了「查看全部」，不截；expandTier：点了主角里的「另有 N 件…」，展开到包含那一档的全部任务。
 * 手填的下一步会被急事挤出前 5 条时，折叠状态下第 5 行留给它，前面是最急的 4 条；完整次序在展开后看。
 */
export function buildTaskRows({ tasks, nextStep, hero, access, now = new Date(), expandTier = '', expandAll = false }) {
  const heroId = hero && hero.kind === 'task' ? hero.task.id : null
  const rowsOf = (list) => list.map((task) => ({ key: 'task-' + task.id, kind: 'task', task }))
  const open = openTasks(tasks).filter((t) => t.id !== heroId)
  const text = access.isClient || (hero && hero.kind === 'next') ? '' : trimmed(nextStep)
  const all = [
    ...rowsOf(open.filter((t) => URGENT.includes(dueTier(t, now)))),
    ...(text ? [{ key: 'next', kind: 'next', text }] : []),
    ...rowsOf(open.filter((t) => !URGENT.includes(dueTier(t, now)))),
  ]
  let limit = expandAll ? all.length : GROUP_LIMIT
  let focusKey = ''
  if (expandTier) {
    all.forEach((row, i) => {
      if (row.kind !== 'task' || dueTier(row.task, now) !== expandTier) return
      limit = Math.max(limit, i + 1)
      if (!focusKey) focusKey = row.key
    })
  }
  const rows = all.slice(0, limit)
  const next = all.find((r) => r.kind === 'next')
  if (next && !rows.includes(next)) {
    // 刚点过「另有 N 件…」时那几件一件都不能少，它接在后面，不顶掉谁
    if (!expandTier) rows.pop()
    rows.push(next)
  }
  return { rows, total: all.length, more: rows.length < all.length, focusKey }
}

/**
 * 手填的下一步点「完成」时记成的那条任务。不带提醒、负责人、文件，因此不会触发任何提醒。
 * origin 标明它是从「下一步」来的（现在的后端忽略这个字段，之后会存）。
 */
export function nextStepDraft(projectId, text, now = new Date()) {
  const full = trimmed(text)
  return {
    projectId,
    title: full.slice(0, TASK_TITLE_MAX).replace(/[\uD800-\uDBFF]$/, ''), // 不把一个表情 / 生僻字截成半个
    dueDate: localDateKey(now),
    type: 'TODO',
    origin: 'next_step',
    ...(full.length > TASK_TITLE_MAX ? { notes: full } : {}),
  }
}

// ==================== 文件 / 对话 ====================

const isRoot = (parentId) => parentId == null || Number(parentId) === 0
const isDeleted = (f) => !!(f.isDeleted || f.deleted)

const byName = new Intl.Collator('zh-CN', { numeric: true, sensitivity: 'base' })
// 界面上时间只到分钟：同一分钟的算一样新，按名字自然序（01、02、10），成批放进来的案卷不会倒着排
const minuteOf = (f) => String(f.updatedAt || '').slice(0, 16)
function newerFirst(a, b) {
  const x = minuteOf(a), y = minuteOf(b)
  if (x !== y) return x < y ? 1 : -1
  return byName.compare(String(a.name || ''), String(b.name || '')) || Number(a.id) - Number(b.id)
}

/** 只要最前面几份：扫一遍，不给几百份文件整个排序。 */
function newestFiles(files, limit) {
  const top = []
  for (const f of files) {
    if (top.length === limit && newerFirst(f, top[limit - 1]) >= 0) continue
    let i = top.length
    while (i > 0 && newerFirst(f, top[i - 1]) < 0) i--
    top.splice(i, 0, f)
    if (top.length > limit) top.pop()
  }
  return top
}

/**
 * 整棵文件树 → 概览要的那一点：最近改过的 6 个文件（最近的那份可能当主角，列表仍要够 5 行）、
 * 一共几份、`_模板/画像.json` 的 id、根级名字。
 * `_模板`、暂存区、以点开头的目录连同子树都不算案卷内容。
 */
export function summarizeFiles(list) {
  const all = (Array.isArray(list) ? list : []).filter((f) => f && !isDeleted(f))
  const folders = new Map(all.filter((f) => f.isFolder).map((f) => [String(f.id), f]))
  const internal = (name) => name.startsWith('.') || name.startsWith('~$') || HIDDEN_SYSTEM_FOLDER_NAMES.has(name)
  const memo = new Map()
  const hiddenFolder = (id) => {
    if (isRoot(id)) return false
    const key = String(id)
    if (memo.has(key)) return memo.get(key)
    memo.set(key, false) // 脏数据成环时不无限递归
    const folder = folders.get(key)
    const name = String((folder && folder.name) || '')
    // 找不到的父目录：在回收站里，或资源管理器给的清单已经滤掉了暂存区那一层
    const hidden = !folder || (internal(name) || (name === TEMPLATE_FOLDER_NAME && isRoot(folder.parentId)) || hiddenFolder(folder.parentId))
    memo.set(key, hidden)
    return hidden
  }
  const visible = all.filter((f) => !f.isFolder && !internal(String(f.name || '')) && !hiddenFolder(f.parentId))
  const template = all.find((f) => f.isFolder && f.name === TEMPLATE_FOLDER_NAME && isRoot(f.parentId))
  const profile = template && all.find((f) => !f.isFolder && f.name === TEMPLATE_PROFILE_FILE && String(f.parentId) === String(template.id))
  return {
    recent: newestFiles(visible, GROUP_LIMIT + 1),
    total: visible.length,
    templateFileId: profile ? profile.id : null,
    rootNames: all.filter((f) => isRoot(f.parentId)).map((f) => String(f.name || '')),
  }
}

/** 「最近文件」的行：主角已经是其中一份时不再列它。 */
export function fileRows(files, hero) {
  const recent = (files && files.recent) || []
  const rows = hero && hero.kind === 'file' ? recent.filter((f) => f.id !== hero.file.id) : recent
  const total = ((files && files.total) || 0) - (recent.length - rows.length)
  return { rows: rows.slice(0, GROUP_LIMIT), more: total > GROUP_LIMIT }
}

export function summarizeConversations(list) {
  return sliceGroup(list)
}

/**
 * 单行放不下的文件名：省略中间，末尾几个字与扩展名始终在。measure(text) 返回像素宽。
 * 按宽度算出一整句「前段…后段」，省略号两边没有随宽度变化的空隙。
 */
export function elideMiddle(name, width, measure) {
  const full = String(name || '')
  if (!(width > 0) || measure(full) <= width) return full
  const chars = Array.from(full)
  const dot = chars.lastIndexOf('.')
  const keep = Math.min(chars.length - 1, (dot > 0 ? chars.length - dot : 0) + 4)
  const tail = '…' + chars.slice(-keep).join('').trimStart()
  const fits = (n) => measure(chars.slice(0, n).join('').trimEnd() + tail) <= width
  let low = 0
  let high = chars.length - keep
  while (low < high) {
    const mid = Math.ceil((low + high) / 2)
    if (fits(mid)) low = mid
    else high = mid - 1
  }
  return chars.slice(0, low).join('').trimEnd() + tail
}

// ==================== 左栏 ====================

const PROFILE_ORDER = ['client', 'counterparty', 'matterType', 'openedAt']
/** 编辑状态的顺序：与平时一致，「下一步」放最后。 */
export const PROFILE_EDIT_ORDER = [...PROFILE_ORDER, 'nextStep']

/**
 * 案件信息常显哪几行。事项类型是「这是什么案子」的答案，单独放在最上面（lead），不在行里重复。
 * openedAt 只有建档时间兜底（source=default）、别的都没填时整份算空，不列。
 * 「下一步」在中间主列，这里不出现。
 */
export function profileRows(fields, memberCount) {
  const list = Array.isArray(fields) ? fields : []
  const filled = (f) => !!(f && trimmed(f.fieldValue))
  const shown = PROFILE_ORDER.map((key) => list.find((f) => f && f.fieldKey === key)).filter(filled)
  const empty = !shown.some((f) => f.source !== 'default')
  return {
    lead: !empty && shown.some((f) => f.fieldKey === 'matterType') ? 'matterType' : '',
    rows: empty ? [] : shown.map((f) => f.fieldKey).filter((key) => key !== 'matterType'),
    members: !empty && Number(memberCount) > 1 ? Number(memberCount) : 0,
    empty,
    // 「下一步」填没填在中间主列管，不影响这里是「补充」还是「编辑」
    complete: shown.length === PROFILE_ORDER.length,
  }
}

/** 还没了结的后台任务：在跑、等人、断了或出错。已经结束或取消的不算。 */
const LIVE_RUNS = ['RUNNING', 'PAUSED', 'AWAITING_APPROVAL', 'AWAITING_INPUT', 'INTERRUPTED', 'ERROR']
export function isLiveRun(run) {
  return LIVE_RUNS.includes(run && run.status)
}

function toMs(value) {
  const ms = value ? new Date(value).getTime() : NaN
  return Number.isNaN(ms) ? 0 : ms
}

/**
 * 动态：版本、后台任务、已完成的任务合成一条时间线，最近的在前。
 * 已结束的普通对话不进（它就在「最近对话」里）；交办不进对话列表，结束了也留在这里。
 */
export function mergeActivity({ versions, runs, tasks } = {}) {
  const all = [
    ...(versions || []).map((v) => ({ key: 'ver-' + v.sha, kind: 'version', at: v.when, item: v })),
    ...(runs || []).filter((r) => r && (r.kind === 'assignment' || isLiveRun(r))).map((r) => ({ key: 'run-' + r.conversationId, kind: 'run', at: r.updatedAt, item: r })),
    ...(tasks || []).filter((t) => t && isDone(t)).map((t) => ({ key: 'done-' + t.id, kind: 'done', at: t.updatedAt, item: t })),
  ].sort((a, b) => toMs(b.at) - toMs(a.at))
  return sliceGroup(all)
}

/**
 * 概览读不到时那句话。目录里「超时」与「没分出类」的说法是给上传、解析文件用的，放在这里答非所问，
 * 换成通用的「加载失败，请稍后重试」；断网、要登录、没权限这些说得清原因的照旧（返回空串）。
 */
export function loadErrorText(error, tr) {
  return ['timeout', 'serverError', 'unknown'].includes(toUserMessage(error).key) ? tr('projects.loadFailedRetry') : ''
}
