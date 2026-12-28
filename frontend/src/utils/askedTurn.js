// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// One question of the conversation and the answer that belongs to it, read from the chat bubbles.

/** The same question keeps this when it is sent again under a new request number (useAgentStream `askedAs`) */
export const askedId = (bubble) => bubble?.askedAs || bubble?.clientRequestId || null

/** The last question on screen, as the user sees it; null = none */
export const lastAsked = (bubbles) => {
  const bubble = bubbles.findLast((b) => b.role === 'USER')
  return bubble ? { id: askedId(bubble), text: bubble.displayContent || bubble.content || '' } : null
}

const asksBack = (answer) => String(answer?.status || '').startsWith('awaiting')

/**
 * How the question `id` stands:
 * gone (rolled back) | running | waiting (for the user) | finished | failed (also: cut short by another question).
 * Only the backend's own "finished" counts: an error, a stop or a lost connection is no result.
 */
export const turnState = (bubbles, id) => {
  const start = bubbles.findIndex((b) => b.role === 'USER' && askedId(b) === id)
  if (start < 0) return 'gone'
  let answer = null
  let another = false
  for (const bubble of bubbles.slice(start + 1)) {
    if (bubble.role !== 'USER') answer = bubble
    else if (asksBack(answer)) answer = null // the user's reply carries the same question on
    else { another = true; break }
  }
  if (answer?.isStreaming) return 'running'
  if (answer?.consentRequired) return 'waiting' // 同意卡等用户点，点完会原样重发
  if (answer?.status === 'finished' && !answer.errorNotice) return 'finished'
  if (asksBack(answer)) return 'waiting'
  // No answer at all: about to start, or dropped because another question came in before its first word
  return answer || another ? 'failed' : 'running'
}
