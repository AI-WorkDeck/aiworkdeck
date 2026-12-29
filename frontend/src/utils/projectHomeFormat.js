// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
/**
 * 项目概览页（pages/project-home）的纯展示逻辑。
 *
 * 抽出来的理由：这几条口径全部是硬约束（localRoot 措辞、时间线 6 种文案形状、
 * source=default 弱化、空预览兜底），而 .vue 模板在本仓没有单测手段。
 * 本文件不做任何静态 import、不碰 uni.*，才能被 node --test 直接跑。
 * i18n 走下面的守卫式动态 import：node 下解析不到 '@/i18n' 会静默失败，
 * 各函数回落到 zh 字面量（与单测断言逐字节一致）；应用里 i18n 模块早已在
 * 图里，首个异步数据到达前动态 import 必已 resolve。
 *
 * 与工作台 project-overview.vue:4769-4790 的 convStatusLabel/convDotClass 形状相同
 * 但不共用：概览页是新页面，重构工作台不在本次范围内。两边的取值表必须一起改。
 */

let _t = null
try {
  import('@/i18n').then((m) => { _t = m.t }).catch(() => {})
} catch (e) {
  // node --test 环境：保持 zh 回落
}

/** t() 可用则翻译，否则返回 zh 回落串（node --test 环境）。 */
function tr(key, params, zhFallback, plural) {
  if (_t) {
    try { return plural !== undefined ? _t(key, params, plural) : params ? _t(key, params) : _t(key) } catch (e) { /* 回落 */ }
  }
  return zhFallback
}

function pad2(n) {
  return String(n).padStart(2, '0')
}

function currentUiLocale(override) {
  if (override) return String(override)
  try {
    const l = (typeof localStorage !== 'undefined' && localStorage.getItem('checkba_app_language'))
      || (typeof document !== 'undefined' && document.documentElement?.lang)
      || ''
    if (l) return l
  } catch (_) { /* ignore */ }
  return 'zh-CN'
}

const LOCAL_DATE_TIME_RE = /^(\d{4})-(\d{2})-(\d{2})(?:[ T](\d{2}):(\d{2})(?::(\d{2})(?:\.\d+)?)?)?$/
const ISO_DATE_ONLY_RE = /^(\d{4})-(\d{2})-(\d{2})$/

function parseLocalOrIsoDate(value) {
  if (!value) return null
  if (typeof value === 'string') {
    const m = LOCAL_DATE_TIME_RE.exec(value.trim())
    if (m) {
      const d = new Date(Number(m[1]), Number(m[2]) - 1, Number(m[3]), Number(m[4] || 0), Number(m[5] || 0), Number(m[6] || 0))
      return Number.isNaN(d.getTime()) ? null : d
    }
  }
  const d = new Date(value)
  return Number.isNaN(d.getTime()) ? null : d
}

/**
 * ISO 串（Instant 带 Z 或 LocalDateTime 不带 Z）→「2026-08-08 10:11」；坏值返回空串。
 * 保留供版本时间线与合并比对（VersionTimeline / MergeReviewTab）继续使用。
 */
export function formatDateTime(value) {
  if (!value) return ''
  const d = new Date(value)
  if (Number.isNaN(d.getTime())) return ''
  const year = d.getFullYear()
  const month = pad2(d.getMonth() + 1)
  const day = pad2(d.getDate())
  const time = `${pad2(d.getHours())}:${pad2(d.getMinutes())}`
  return tr('common.dateTimeMdHm', { year, month, day, time }, `${year}-${month}-${day} ${time}`)
}

/**
 * 项目概览「立项时间」等纯日期字段：YYYY-MM-DD → 本机自然日期（如「2026年12月20日」/「Dec 20, 2026」），
 * 非 ISO 自由文本（律师手填的「2026年12月」）原样返回（Round-6 P1 #2）。
 */
export function formatProfileDate(value, localeOverride) {
  if (!value) return ''
  const raw = String(value).trim()
  const m = ISO_DATE_ONLY_RE.exec(raw)
  if (!m) return raw
  const year = Number(m[1]), month = Number(m[2]), day = Number(m[3])
  const d = new Date(year, month - 1, day)
  if (Number.isNaN(d.getTime())) return raw
  const locale = currentUiLocale(localeOverride)
  if (locale.toLowerCase().startsWith('zh')) {
    return `${year}年${month}月${day}日`
  }
  try {
    return new Intl.DateTimeFormat(locale, { year: 'numeric', month: 'short', day: 'numeric' }).format(d)
  } catch (_) {
    return raw
  }
}

/** 只到哪一天：「12月27日」，跨年带年份；各语言都按公历。 */
export function formatDay(value, now = new Date(), localeOverride) {
  const d = parseLocalOrIsoDate(value)
  return d ? dayText(d, now, localeOverride, { calendar: 'gregory' }) : ''
}

function dayText(d, now, localeOverride, more) {
  const locale = currentUiLocale(localeOverride)
  if (locale.toLowerCase().startsWith('zh')) {
    return d.getFullYear() === now.getFullYear()
      ? `${d.getMonth() + 1}月${d.getDate()}日`
      : `${d.getFullYear()}年${d.getMonth() + 1}月${d.getDate()}日`
  }
  try {
    const options = { ...more, month: 'short', day: 'numeric', ...(d.getFullYear() === now.getFullYear() ? {} : { year: 'numeric' }) }
    return new Intl.DateTimeFormat(locale, options).format(d)
  } catch (_) {
    return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`
  }
}

/**
 * 项目概览「动态」与「AI 对话」时间：本机自然格式（「今天 22:31」「昨天 09:05」「12月20日 22:31」），
 * 与「消息中心」「交办」一致，不露原始 ISO 时间戳（Round-6 P1 #2）。
 */
export function formatActivityTime(value, now = new Date(), localeOverride) {
  const d = parseLocalOrIsoDate(value)
  if (!d) return ''
  const time = `${pad2(d.getHours())}:${pad2(d.getMinutes())}`
  const sameDay = (a, b) => a.getFullYear() === b.getFullYear() && a.getMonth() === b.getMonth() && a.getDate() === b.getDate()
  if (sameDay(d, now)) {
    return tr('assignments.time.today', { time }, `今天 ${time}`)
  }
  const yesterday = new Date(now.getFullYear(), now.getMonth(), now.getDate() - 1)
  if (sameDay(d, yesterday)) {
    return tr('assignments.time.yesterday', { time }, `昨天 ${time}`)
  }
  const day = dayText(d, now, localeOverride)
  return tr('assignments.time.dateTime', { date: day, time }, `${day} ${time}`)
}

/**
 * 时间线条目标题。note 优先于 message（同 VersionTimeline.vue:111-113 的 titleOf）。
 * 原样返回，不做任何空白归一——未命名工作的默认名是「8 月 8 日下午的工作」，
 * 空格来自 WorkSessionService 的 TITLE_FMT "M 月 d 日"，压掉就是错别字。
 */
export function versionTitle(entry) {
  if (!entry) return ''
  return entry.note || entry.message || ''
}

/**
 * 统计条的文件计数措辞。localRoot 项目说「已登记 N 项」而不是「共 N 个文件」：
 * 3000 条上限 + 20 层深度 + 隐藏项跳过，外置盘拔出时数字还会冻结在最后一次
 * 成功对账的快照上。
 */
export function fileCountLabel(stats) {
  const n = Number((stats && stats.fileCount) || 0)
  return stats && stats.isLocalRoot
    ? tr('common.registeredItems', { count: n }, `共 ${n} 份文件`, n)
    : tr('common.filesCount', { count: n }, `${n} 个文件`, n)
}

/**
 * 后台 AI 任务状态文案。取值是 AgentRunStateService.RunStatus 的 8 个枚举值
 * （service/ai/AgentRunStateService.java:30-57）。
 * 「待回答」(AWAITING_INPUT) 必须与「待审批」(AWAITING_APPROVAL) 分开：
 * 前者是模型缺信息在问你，后者是有草案等你点头。
 */
export function runStatusLabel(status) {
  if (status === 'RUNNING') return tr('common.statusRunning', null, '运行中')
  if (status === 'PAUSED') return tr('common.statusPaused', null, '待继续')
  if (status === 'INTERRUPTED') return tr('common.statusInterrupted', null, '已中断')
  if (status === 'AWAITING_APPROVAL') return tr('common.statusAwaitingApproval', null, '待审批')
  if (status === 'AWAITING_INPUT') return tr('common.statusAwaitingInput', null, '待回答')
  if (status === 'ERROR') return tr('common.statusError', null, '出错')
  return ''
}

/** 状态点样式类。跑完/取消不打点。 */
export function runStatusDotClass(status) {
  if (status === 'RUNNING') return 'dot-running'
  if (status === 'PAUSED' || status === 'AWAITING_APPROVAL'
    || status === 'AWAITING_INPUT' || status === 'INTERRUPTED') return 'dot-attention'
  if (status === 'ERROR') return 'dot-error'
  return ''
}

/**
 * 档案是否全空。source==='default' 的 openedAt 是服务端用建档时间派生的，
 * 不算有人填过——否则新建项目永远进不了引导态。
 */
export function isProfileEmpty(fields) {
  if (!Array.isArray(fields)) return true
  return !fields.some((f) => f && f.fieldValue && f.source !== 'default')
}

/** 字段值下方的弱化说明。律师不能把模型猜的立项日期当事实。 */
export function profileFieldHint(field) {
  if (!field) return ''
  if (field.source === 'default') return tr('common.hintFromCreationTime', null, '取自建档时间')
  if (field.source === 'ai') return tr('common.hintAiInferred', null, 'AI 读文件得出，请核对')
  return ''
}

/**
 * 会话预览是否有内容。extractPreview 对以 import/def/function/class/const/let/var/
 * public/private 开头的正文直接返回空串，此时不要留一个空行。
 */
export function hasConversationPreview(conversation) {
  return !!(conversation && typeof conversation.lastMessage === 'string' && conversation.lastMessage.trim())
}

/**
 * 当前用户在这个项目里能不能改档案。myRole 取自 ProjectCardDTO（model/dto/ProjectCardDTO.java:19）。
 *
 * 集合对应后端 hasWritePermission（ProjectMemberService.java:159-169，放行 owner + ADMIN + PARTICIPANT）。
 * MANAGER 是**前端侧的历史键**：全仓 grep 后端无一处产生这个值（ProjectService.java:175 给
 * owner 写死 "OWNER"，:179 从 project_member 行取），memberRoles.js:18-19 里它与 OWNER 同为
 * 「负责人」，project-overview.vue:1905 也按管理员待遇。这里放行它是与既有前端口径一致；
 * 万一将来真出现一个非 owner 的 MANAGER，写入会被后端拒，概览页 onProfileSave 的 catch 会 toast。
 */
export function canEditProfile(myRole) {
  return ['OWNER', 'MANAGER', 'ADMIN', 'PARTICIPANT'].indexOf(myRole) !== -1
}

/**
 * `_模板/画像.json`（styleProfile v1，spec 2026-08-21-dd-p1-drafting-design §3）→ 概览页一行的四个数。
 * 只认 body.font.eastAsia / body.size / headings[] / table.samples 这四处；长度字段可能带 unit
 * （{value, unit}）也可能是裸数字。正文字体或字号缺一个就当没学过（返回 null），
 * 避免渲染出「已学习模板：undefined NaNpt」。
 */
export function summarizeTemplateProfile(profile) {
  if (!profile || typeof profile !== 'object') return null
  const body = profile.body || {}
  const fontSlot = body.font && typeof body.font === 'object' ? body.font : {}
  const font = String(fontSlot.eastAsia || '').trim()
  const rawSize = body.size && typeof body.size === 'object' ? body.size.value : body.size
  const size = Number(rawSize)
  if (!font || !Number.isFinite(size) || size <= 0) return null
  const levels = Array.isArray(profile.headings) ? profile.headings.length : 0
  const samples = profile.table && profile.table.samples
  const tables = Array.isArray(samples) ? samples.length : Math.max(0, Number(samples) || 0)
  return { font, size: Number.isInteger(size) ? size : Math.round(size * 10) / 10, levels, tables }
}

/** 概览页「已学习模板」一行的文案；summary 为 null 时返回空串（不渲染）。 */
export function templateProfileLine(summary) {
  if (!summary) return ''
  const { font, size, levels, tables } = summary
  let isEn = false
  try {
    const l = (typeof localStorage !== 'undefined' && localStorage.getItem('checkba_app_language'))
      || (typeof document !== 'undefined' && document.documentElement?.lang)
      || ''
    if (l && !l.startsWith('zh')) isEn = true
  } catch (_) { /* ignore */ }
  const fallback = isEn
    ? `Learned template: ${font} ${size}pt / ${levels} heading levels / ${tables} table styles`
    : `已学习模板：${font} ${size}pt / ${levels} 级编号 / ${tables} 类表格`
  return tr('projects.learnedTemplateLine', { font, size, levels, tables }, fallback)
}
