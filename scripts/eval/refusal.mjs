// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 供应商拒绝该模型（条款、没有端点、地域）：不是模型行为，重试也不会好。
// 后端日志不写报错原文，只在 `Model call refused` 一行给类别 refusal=…（LlmErrorClassifier.refusal）；
// 走接口的句子拿到的是 SSE 错误文字，仍可能带原话，所以两种都认。

export const UNREACHABLE_RE = /refusal=(?:provider_terms|no_endpoints|region)\b|prohibited due to a violation|No endpoints found|region/i

/** 这个会话流报错之前最近的一次拒绝；是「用不了这个模型」就返回类别（接在 rec.error 后面），否则空串。 */
export function refusalNote(logText, conversationId) {
  const end = logText.indexOf(`Stream error for ${conversationId}`)
  const line = logText.slice(0, end < 0 ? undefined : end).split('\n').filter(l => l.includes('Model call refused: ')).pop() || ''
  const m = /\bkind=([A-Z_]+) refusal=(provider_terms|no_endpoints|region)\b.*?\bHTTP (\d{3})\b/.exec(line)
  if (m) return ` refusal=${m[2]} kind=${m[1]} HTTP ${m[3]}`
  // --before 可以是更早的 ref：那时没有 Model call refused 这行，报错原话直接在日志里
  const old = /prohibited due to a violation|No endpoints found|not available in your region/i.exec(line ? '' : logText)
  return old ? ` ${old[0]}` : ''
}
