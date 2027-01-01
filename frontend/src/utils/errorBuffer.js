// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 最近的前端报错环形缓冲，只服务于「反馈里带上下文」这一个用途。
//
// 用户点开反馈浮窗时，往往已经离刚才那声报错过去几十秒了，控制台里翻不到、
// 也不会有人去翻。App.vue 里本来就有全局 error / unhandledrejection 处理器，
// 顺手把它们记进这个缓冲，提交反馈时一并送走——这是「反馈可不可定位」的关键差别。
//
// 只留最近 20 条、每条正文截断，避免把一个刷屏的错误变成几 MB 的请求体。
const MAX_ITEMS = 20
const MAX_MESSAGE_CHARS = 500
const MAX_STACK_CHARS = 1200
const MAX_FRAMES = 12

// 这些记录会随反馈离开本机，报错说明里却可能有文件名、正文或地址里的令牌。只有浏览器与网络库自己的固定说法照写，
// 其余只记长度；定位靠调用栈（只留函数名、脚本文件名与行列号）。
const FIXED_MESSAGES = new RegExp('^(?:Uncaught )?(?:\\(in promise\\) )?(?:[A-Z][A-Za-z]{0,30}(?:Error|Exception): )?(?:' + [
  "Cannot (?:read|set) propert(?:y|ies) of (?:undefined|null)(?: \\((?:reading|setting) '[A-Za-z_$]{1,30}'\\))?",
  '[A-Za-z_$][A-Za-z_$.]{0,60} is not (?:a function|defined|iterable|a constructor)',
  'Failed to fetch(?: dynamically imported module)?', 'Importing a module script failed', 'Load failed', 'Network ?Error',
  'Loading (?:CSS )?chunk [\\w-]{1,40} failed', 'Request failed with status code [1-5]\\d\\d', 'HTTP [1-5]\\d\\d',
  '[Tt]imeout(?: of \\d+ ?ms exceeded)?', 'request:fail(?: (?:timeout|abort))?', 'net::ERR_[A-Z_]{3,40}',
  'Maximum call stack size exceeded', 'Unexpected end of JSON input', 'Invalid array length', 'The (?:user aborted a request|operation was aborted)',
].join('|') + ')(?![\\w.])')

const buffer = []

export function recordFrontendError(entry) {
  try {
    buffer.push({
      at: new Date().toISOString(),
      kind: String((entry && entry.kind) || 'error'),
      message: truncate(safeMessage(entry && entry.message), MAX_MESSAGE_CHARS),
      source: truncate(safeSource(entry && entry.source), 200),
      stack: truncate(safeStack(entry && entry.stack), MAX_STACK_CHARS),
    })
    while (buffer.length > MAX_ITEMS) buffer.shift()
  } catch (e) {
    // 记录报错本身不能再抛错
  }
}

export function getRecentErrors() {
  return buffer.slice()
}

export function recentErrorCount() {
  return buffer.length
}

function safeMessage(v) {
  if (v === undefined || v === null) return ''
  const s = String(v)
  const fixed = s.match(FIXED_MESSAGES)
  if (!fixed) return `[${s.length} chars]`
  const rest = s.length - fixed[0].length
  return rest ? `${fixed[0]} [${rest} chars]` : s
}

// 「地址:行:列」只留脚本文件名：前面的目录可能带用户名，后面的查询串可能带令牌
function safeSource(v) {
  const m = String(v || '').match(/^(.*):(\d+):(\d+)$/)
  if (!m) return ''
  const name = m[1].split(/[?#]/)[0].split(/[\\/]/).pop()
  return `${/^[\w.-]{1,80}\.(?:m?js|ts|vue|html)$/.test(name) ? name : '?'}:${m[2]}:${m[3]}`
}

// 报错说明可以有好几行，里面「名字@…:分:秒」的一行也像调用栈：位置必须是带协议的脚本地址，否则整行不要
function safeStack(v) {
  const frames = []
  for (const line of String(v || '').split('\n')) {
    const m = line.match(/^\s*at (?:(.*) \()?(?:async )?([^()\s]+:\d+:\d+)\)?$/) || line.match(/^([^@]*)@(\S+:\d+:\d+)$/)
    const at = m && /^[a-z][a-z\d+.-]*:\/\//i.test(m[2]) ? safeSource(m[2]) : '?:'
    if (at.startsWith('?:')) continue
    frames.push(`at ${safeFunction(m[1])} (${at})`)
    if (frames.length === MAX_FRAMES) break
  }
  return frames.join('\n')
}

function safeFunction(name) {
  const known = /^(?:(?:async|new|get|set) )?[\w$.<>]{1,80}$/.test(name || '') && !/(?:^|[^A-Za-z\d])(?:awd[a-z]{0,4}_|gh[a-z]_|eyJ)/.test(name)
  return known ? name : '?'
}

function truncate(v, max) {
  if (v === undefined || v === null) return ''
  const s = String(v)
  return s.length > max ? s.slice(0, max) + '…' : s
}
