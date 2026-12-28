// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#602：断网时 AI 对话只会甩出一句英文原文（UnknownHostException 的 getMessage()
// 常常就是一个主机名），用户看不出「是网断了」。后端在终态 error 载荷上补了
// AI_NETWORK_UNREACHABLE 标记（LlmErrorClassifier.NETWORK_UNREACHABLE_MARKER），
// 前端要像 AI_REGION_BLOCKED 那样把它换成一句中文引导。
//
// useAgentStream.js 带 @/ 别名与 uni 全局，node 直接 import 不进来（同目录既有用例同口径）。
// 但纯正则断言证明不了「这个载荷最终摆进气泡的是哪句文案」，所以把 error 分支的那段
// if/else 链原样抠出来在 new Function 里真跑一遍。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import '../_lib/our-offers.mjs'
import { isAccountRequired, isCreditsRequired } from '../../src/utils/requireAccountCore.js'
import { bqtErrorCode, bqtErrorMessage } from '../../src/utils/bqtBilling.js'
import { toUserMessage } from '../../src/utils/userMessage.js'
import { parseOwnAiError } from '../../src/utils/ownAiAccounts.js'
import zh from '../../src/locales/zh-CN/agentStream.js'
import en from '../../src/locales/en-US/agentStream.js'

const SRC = readFileSync(new URL('../../src/composables/useAgentStream.js', import.meta.url), 'utf8')

// 从 `const errMsg = dataStr || "Unknown Error"` 之后的 if 链起，按花括号配平截取
// （遇到 `else` 继续往下吃，整条链才是一个完整语句）。
function errorBranch(code) {
  const anchor = code.indexOf('let attachmentErrorKey =')
  assert.ok(anchor >= 0, '找不到 error 分支的锚点，useAgentStream 的错误处置被改过了')
  const start = code.indexOf('if (errMsg.includes(', anchor)
  assert.ok(start >= 0, '找不到 error 载荷的标记判定链')
  let i = start
  while (i < code.length) {
    let depth = 0
    let closed = -1
    for (let j = i; j < code.length; j++) {
      if (code[j] === '{') depth++
      else if (code[j] === '}') { depth--; if (depth === 0) { closed = j; break } }
    }
    assert.ok(closed > 0, '截取 if 链时花括号没配平')
    const rest = code.slice(closed + 1).trimStart()
    if (rest.startsWith('else')) { i = closed + 1; continue }
    return code.slice(anchor, closed + 1)
  }
  throw new Error('unreachable')
}

const BRANCH = errorBranch(SRC)

// 真跑这段分支：t() 原样返回 key，于是断言的是「命中了哪条文案」，而不是文案内容本身
// 账户类载荷（登录后置 4011 契约，dev-board#1046）在锚点之前由 parseAccountErrorPayload 解析好，
// 这里照源码的判据复刻一份喂进去（字符串载荷恒为 null）
function parseAccountPayload(dataStr) {
  if (typeof dataStr !== 'string' || dataStr.charAt(0) !== '{') return null
  try {
    const p = JSON.parse(dataStr)
    return p && typeof p.message === 'string' && (p.kind || p.gatewayKind) ? p : null
  } catch (e) {
    return null
  }
}

function renderError(dataStr, prompts = [], bubble = { value: { content: '' } }) {
  const run = new Function('dataStr', 'currentAssistantBubble', 't', 'accountPayload',
    'isAccountRequired', 'isCreditsRequired', 'promptAccountAction', 'bqtErrorCode', 'bqtErrorMessage', 'toUserMessage', 'parseOwnAiError', BRANCH)
  // This suite tests rendered error copy; the account dialog is verified in paid-service.mjs.
  run(dataStr, bubble, (k, args) => k + (args?.message ? ' ' + args.message : ''), parseAccountPayload(dataStr), isAccountRequired, isCreditsRequired, payload => prompts.push(payload), bqtErrorCode, bqtErrorMessage, toUserMessage, parseOwnAiError)
  lastNotice = bubble.value.errorNotice || null
  return bubble.value.content
}
// X7：未归类的错误不再把原文拼进正文，而是挂 errorNotice（目录文案；原文只进 detail）
let lastNotice = null

test('包晴天积分通道拒绝：按码给「去包晴天 App」提示，不弹本应用充值层', () => {
  const cases = {
    bqt_member_invalid: /agentStream\.bqtMemberInvalid/,
    bqt_ai_closed: /agentStream\.bqtAiClosed/,
    bqt_insufficient_points: /agentStream\.bqtInsufficientPoints/,
    bqt_outstanding_debt: /agentStream\.bqtOutstandingDebt/,
    bqt_unavailable: /agentStream\.bqtUnavailable/,
  }
  for (const [code, expected] of Object.entries(cases)) {
    const prompts = []
    const content = renderError(JSON.stringify({ message: 'server', code: 1, kind: 'REJECTED', reason: code }), prompts)
    assert.match(content, expected)
    assert.doesNotMatch(content, /executionInterrupted|quotaExhaustedNotice/)
    assert.deepEqual(prompts, [], code + ' 不能打开充值或登录弹层')
  }
  // 后端没认出、只留了原始响应体的字符串载荷也要认得
  assert.match(renderError('Stream Error: AI_QUOTA_EXHAUSTED: {"error":"bqt_insufficient_points"}'), /bqtInsufficientPoints/)
  // Q29: no_credits is a catalogued notice with a 充值 button, not the raw backend sentence in the answer
  assert.equal(renderError(JSON.stringify({ message: 'x', code: 1, kind: 'CONFLICT', reason: 'no_credits' })), '')
  assert.equal(lastNotice && lastNotice.key, 'balanceLow')
  assert.equal(lastNotice.action, 'topUp')
})

test('账户类载荷（JSON）：4011 → 登录引导；其余 kind 显示 message 原文而不是整段 JSON', () => {
  assert.ok(SRC.includes('function parseAccountErrorPayload(dataStr)'), '源码判据改了，本用例的复刻要跟着改')
  const required = renderError(JSON.stringify({ message: '需要连接账户', code: 4011, kind: 'NOT_CONNECTED', reason: 'platform_ai' }))
  assert.match(required, /account\.loginDialog\.aiNotice/)
  assert.doesNotMatch(required, /executionInterrupted/)
  const conflict = renderError(JSON.stringify({ message: '请先在官网账户页分配 AI 额度', code: 1, kind: 'CONFLICT' }))
  assert.ok(lastNotice && lastNotice.key, 'unclassified account payload gets a catalogued notice')
  assert.doesNotMatch(conflict, /"kind"/, '不能把 JSON 原样甩进气泡')
  assert.match(lastNotice.detail, /分配 AI 额度/, 'the backend text survives in Details')
})

test('断网标记 → 「网络连接异常」引导，而不是把英文主机名甩给用户', () => {
  // 后端实际形态：finishWithError 的载荷前面还拼着「Stream Error: 」
  const content = renderError('Stream Error: AI_NETWORK_UNREACHABLE: openrouter.ai')
  assert.match(content, /agentStream\.networkUnreachableNotice/,
    'AI_NETWORK_UNREACHABLE 必须映射到专门的网络异常文案')
  assert.doesNotMatch(content, /executionInterrupted/,
    '不能退回到「执行中断: <英文原文>」——那正是本卡要消灭的观感')
})

test('没有给出回答（dev-board#2894）：换成专门的文案；本轮已改过东西时是另一句', () => {
  const plain = renderError('Stream Error: AI_EMPTY_ANSWER: Stream ended without usable assistant content [AI_NOTICE:emptyAnswer]')
  assert.equal(plain.trim(), 'agentStream.emptyAnswerNotice')
  const changed = renderError('Stream Error: AI_EMPTY_ANSWER: Stream ended without usable assistant content [AI_NOTICE:emptyAnswerAfterChange]')
  assert.equal(changed.trim(), 'agentStream.emptyAnswerAfterChangeNotice')
})

test('防空断言：没有标记的错误仍走通用「执行中断」，既有四条标记不被改坏', () => {
  const raw = renderError('Stream Error: boom')
  assert.doesNotMatch(raw, /boom/, 'X7: raw backend text never goes into the answer body')
  assert.equal(lastNotice.key, 'unknown', 'unclassified errors are not passed off as network problems')
  assert.match(lastNotice.detail, /Stream Error: boom/, 'the raw text stays reachable under Details')
  assert.match(renderError('Stream Error: AI_REGION_BLOCKED: ...'), /regionBlockedNotice/)
  assert.match(renderError('Stream Error: AI_QUOTA_EXHAUSTED: ...'), /quotaExhaustedNotice/)
  assert.match(renderError('Stream Error: AI_CONTEXT_OVERFLOW: ...'), /contextOverflowNotice/)
  assert.match(renderError('Stream Error: AI_INTERNAL_ERROR: ...'), /internalErrorNotice/)
})

test('中英双语文案都在，且措辞说的是「检查网络」', () => {
  assert.ok(zh.networkUnreachableNotice, 'zh-CN/agentStream.js 缺 networkUnreachableNotice')
  assert.ok(en.networkUnreachableNotice, 'en-US/agentStream.js 缺 networkUnreachableNotice')
  assert.match(zh.networkUnreachableNotice, /网络/)
  assert.match(en.networkUnreachableNotice, /[Nn]etwork/)
})

test('attachment timeout and occupied reader produce translated actionable errors', () => {
  assert.match(renderError(JSON.stringify({ code: 'CONTEXT_PREPARATION_TIMEOUT', message: 'fallback' })), /chat\.contextPreparationTimeout/)
  assert.match(renderError(JSON.stringify({ code: 'ATTACHMENTS_REQUIRE_TOOLS', message: 'fallback' })), /chat\.attachmentsRequireTools/)
  assert.match(renderError(JSON.stringify({ code: 'ATTACHMENT_READER_BUSY', message: 'fallback' })), /chat\.attachmentReaderBusy/)
})

test('跨境同意闸（reason=cross_border_consent_required）：气泡挂同意卡，不贴后端长文案、不弹登录/充值层', () => {
  const prompts = []
  const bubble = { value: { content: '' } }
  const payload = JSON.stringify({ message: '平台 AI 通道已停用：当前账户在本站点还没有有效的跨境传输单独同意（或已撤回）。到「设置 → AI 服务配置」勾选同意后即可继续', code: 409, kind: 'CONFLICT', reason: 'cross_border_consent_required' })
  const content = renderError(payload, prompts, bubble)
  assert.equal(bubble.value.consentRequired, true)
  assert.equal(content, '', '不能再把「到设置 → AI 服务配置勾选」那段话贴进气泡')
  assert.deepEqual(prompts, [])
  // 防空断言：同为 CONFLICT、但不是这个 reason 的账户错误仍按原样显示
  const other = { value: { content: '' } }
  renderError(JSON.stringify({ message: 'x', code: 1, kind: 'CONFLICT', reason: 'other' }), [], other)
  assert.notEqual(other.value.consentRequired, true)
})
