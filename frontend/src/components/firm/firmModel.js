// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 「事务所」布局左栏的判断：对话处在什么状态、案件收起时先说哪一条、哪些案件展开。纯函数，node --test 直接跑。

import { AVATAR_TONES, formatAvatar } from '../../utils/assistantAvatar.js'

/** 每个案件先列这么多条，其余收在「还有 n 条」里 */
export const FIRST_CONVERSATIONS = 5
export const SEEN_KEY = 'awd_firm_seen'
export const OPEN_MATTERS_KEY = 'awd_firm_open_matters'
export const SHUT_SECTIONS_KEY = 'awd_firm_shut_sections'
export const ASSISTANT_HEIGHT_KEY = 'awd_firm_assistant_height'
export const AI_ENTRY_HIDDEN_KEY = 'awd_firm_ai_entry_hidden'
export const ASSISTANT_ORDER_KEY = 'awd_firm_assistant_order'
export const MATTER_ORDER_KEY = 'awd_firm_matter_order'

// 收起的案件只露一个状态，越靠前越要紧
const URGENCY = ['waiting', 'error', 'running', 'unread', 'paused']

const time = value => {
  const at = value ? new Date(value).getTime() : NaN
  return Number.isNaN(at) ? 0 : at
}

/** 只有后端报的状态和「跑完还没看过」；停止、看过的不打标记。seen 只存在本机：{ since, ids: { 对话: 看到的时间 } } */
export function conversationState(conversation, { currentId = null, seen = null } = {}) {
  if (!conversation) return ''
  switch (conversation.runStatus) {
    case 'RUNNING': return 'running'
    case 'AWAITING_APPROVAL':
    case 'AWAITING_INPUT': return 'waiting'
    case 'PAUSED':
    case 'INTERRUPTED': return 'paused'
    case 'CANCELLED': return 'stopped'
    case 'ERROR': return 'error'
    case 'FINISHED': {
      if (!seen || String(conversation.conversationId) === String(currentId ?? '')) return ''
      const since = (seen.ids && seen.ids[conversation.conversationId]) || seen.since || 0
      return time(conversation.updatedAt) > since ? 'unread' : ''
    }
    default: return ''
  }
}

export function matterState(states) {
  return URGENCY.find(state => states.includes(state)) || ''
}

/** 助理头像角上的标记：等你决定的先说，再是最近一条出了错，再是正在做；都没有就不画 */
export function assistantState(item, states) {
  if (item.pendingCount > 0 || states.includes('waiting')) return 'waiting'
  if (states[0] === 'error') return 'error'
  return item.runningCount > 0 || states.includes('running') ? 'running' : ''
}

/** 助理的先后：'needs' 要你决定、出错、有新结果的提到前面，其余照原来的次序 */
export function sortAssistants(rows, order) {
  if (order !== 'needs') return rows
  const rank = row => { const at = ['waiting', 'error'].indexOf(row.state); return at >= 0 ? at : row.unread ? 2 : 3 }
  return [...rows].sort((a, b) => rank(a) - rank(b))
}

/** 案件的先后：'recent' 最近有动静的在前，'name' 按名称；临时项目总在最后 */
export function sortMatters(rows, order) {
  if (order !== 'recent' && order !== 'name') return rows
  const latest = row => Math.max(0, ...row.conversations.map(item => time(item.updatedAt)))
  const by = order === 'name' ? (a, b) => String(a.name).localeCompare(String(b.name)) : (a, b) => latest(b) - latest(a)
  return [...rows].sort((a, b) => (a.scratch ? 1 : 0) - (b.scratch ? 1 : 0) || by(a, b))
}

/** 只看某一种状态的对话（'waiting' / 'unread'）；正在看的那条留着，免得点开就从眼前消失 */
export function onlyRows(rows, only, currentId) {
  if (!only) return rows
  return rows.flatMap(row => {
    const hit = row.conversations.some(item => item.state === only)
    const shown = row.conversations.filter(item => item.state === only || String(item.conversationId) === String(currentId || ''))
    return hit || shown.length ? [{ ...row, open: true, shown, all: false, hidden: 0 }] : []
  })
}

/** 置顶在前，其余按最近更新 */
export function sortConversations(list) {
  return [...(list || [])].sort((a, b) => (b.pinned ? 1 : 0) - (a.pinned ? 1 : 0) || time(b.updatedAt) - time(a.updatedAt))
}

/** 左栏列的是案件：助理自己的工作区不在这里；临时项目排在最后 */
export function firmMatters(projects) {
  const list = (projects || []).filter(item => item && item.id != null && item.projectType !== 'ASSISTANT')
  return [...list.filter(item => item.projectType !== 'SCRATCH'), ...list.filter(item => item.projectType === 'SCRATCH')]
}

/** 把一次取回的「各案件最近几条」并进来；没回来的案件就是没有对话。whole 里的案件另取全部，手上已有的不动 */
export function mergeRecent(byMatter, recent, matterIds, whole = []) {
  const kept = new Set(whole.map(String))
  return Object.fromEntries(matterIds.map(id => {
    const got = (recent && recent[id]) || { total: 0, conversations: [] }
    return [id, kept.has(String(id)) && byMatter[id] ? byMatter[id] : { total: got.total, list: got.conversations }]
  }))
}

/** 案件的色块：同一个案件总是同一个颜色，字取名称的首字 */
export function matterAvatar(id, name) {
  return formatAvatar({ tone: AVATAR_TONES[Number(id) % AVATAR_TONES.length], glyph: name })
}

/** 开新对话时的一排案件：正在看的打头，再列两个最近的，其余收进菜单；只多一个就直接列出来 */
export function startMatters(matters, currentId) {
  const isCurrent = item => String(item.id) === String(currentId ?? '')
  const rest = matters.filter(item => !isCurrent(item))
  const others = rest.length === matters.length ? 3 : 2
  const cut = rest.length === others + 1 ? rest.length : others
  return { shown: [...matters.filter(isCurrent), ...rest.slice(0, cut)], rest: rest.slice(cut) }
}

/** 搜索：名称对上的案件整个留下；没对上的只留标题对上的对话。空词返回 null，照平常列。 */
export function searchRows(rows, query) {
  const word = String(query || '').trim().toLocaleLowerCase()
  if (!word) return null
  const hit = text => String(text || '').toLocaleLowerCase().includes(word)
  return rows.flatMap(row => {
    const shown = hit(row.name) ? row.conversations : row.conversations.filter(item => hit(item.title))
    return shown.length || hit(row.name) ? [{ ...row, open: true, shown, all: false, hidden: 0 }] : []
  })
}

/** 自己点过的按自己的；没点过的只展开正在看的那个案件 */
export function isMatterOpen(id, choices, currentProjectId) {
  const chosen = choices && choices[String(id)]
  return chosen === undefined ? String(id) === String(currentProjectId ?? '') : !!chosen
}

/** 要一直露出来的对话：前几条，加上正在看的那条。total 是案件里一共有几条，手上可能只有其中一部分 */
export function visibleConversations(list, { all = false, currentId = null, first = FIRST_CONVERSATIONS, total = list.length } = {}) {
  if (all || total <= first + 1) return list
  const head = list.slice(0, first)
  const current = list.slice(first).find(item => String(item.conversationId) === String(currentId ?? ''))
  return current ? [...head, current] : head
}

/** 助理区的高度：不少于一位助理，不超过左栏的四成；没有拖过时按内容来 */
export function clampAssistantHeight(height, total) {
  return Math.round(Math.min(Math.max(height, 88), Math.max(88, total * 0.4)))
}

const stripTags = text => {
  let out = ''
  let inTag = false
  for (const ch of String(text || '')) {
    if (ch === '<') inTag = true
    else if (ch === '>') inTag = false
    else if (!inTag) out += ch
  }
  return out.trim()
}
export function conversationTitle(item) {
  if (item.title) return stripTags(item.title)
  const last = stripTags(item.lastMessage)
  return last.length > 20 ? last.slice(0, 20) + '…' : last
}

/** 多久以前：{ key, n }，交给界面取文案 */
export function agoOf(value, now = Date.now()) {
  const at = time(value)
  if (!at) return null
  const minutes = Math.floor((now - at) / 60000)
  if (minutes < 1) return { key: 'justNow', n: 0 }
  if (minutes < 60) return { key: 'minutesAgo', n: minutes }
  if (minutes < 1440) return { key: 'hoursAgo', n: Math.floor(minutes / 60) }
  return { key: 'daysAgo', n: Math.floor(minutes / 1440) }
}
