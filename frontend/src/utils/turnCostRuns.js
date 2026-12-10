// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Reopen-cost (D36 follow-up): the footer looks up a turn's charge by its platform runId, but the conversation
// metadata a reopened chat loads only carries token sums. Remember the last platform runId per conversation on
// this computer so a reopened chat can ask again. Pure module (storage injected) so node --test can run it.

export const TURN_RUNS_SLOT = 'awd.turnCostRuns.v1'
export const TURN_RUNS_MAX = 200
/** uni storage adapter (lazy: node tests import this module without uni). */
export const uniTurnRunStore = { get: (k) => uni.getStorageSync(k), set: (k, v) => uni.setStorageSync(k, v) }

const ID = /^[A-Za-z0-9_-]{1,128}$/
const RUN = /^[A-Za-z0-9-]{1,64}$/

function read(storage) {
  try {
    const raw = storage.get(TURN_RUNS_SLOT)
    return Array.isArray(raw) ? raw.filter(e => Array.isArray(e) && ID.test(e[0]) && RUN.test(e[1])) : []
  } catch (e) {
    return []
  }
}

/** Records the platform runId of the latest turn in a conversation (most recent first, bounded). */
export function rememberTurnRun(storage, conversationId, runId) {
  if (!ID.test(String(conversationId || '')) || !RUN.test(String(runId || ''))) return
  const next = [[conversationId, runId], ...read(storage).filter(e => e[0] !== conversationId)].slice(0, TURN_RUNS_MAX)
  try { storage.set(TURN_RUNS_SLOT, next) } catch (e) { /* storage full or unavailable: the footer keeps 查看用量 */ }
}

/** The remembered platform runId for a conversation, or ''. */
export function recallTurnRun(storage, conversationId) {
  const hit = read(storage).find(e => e[0] === conversationId)
  return hit ? hit[1] : ''
}

/** Drops the remembered runId (rollback removed that turn, so a reopen must not show its charge as the last turn's). */
export function forgetTurnRun(storage, conversationId) {
  const all = read(storage)
  const next = all.filter(e => e[0] !== conversationId)
  if (next.length === all.length) return
  try { storage.set(TURN_RUNS_SLOT, next) } catch (e) { /* unavailable storage: nothing to forget */ }
}

/**
 * Footer usage for a reopened conversation (patrol 1204-0900). The metadata carries token sums for the WHOLE
 * conversation, so they must never be shown as "N tokens this turn": with a remembered platform runId the footer
 * looks up that turn's charge; without one it stays empty until the next turn runs.
 */
export function restoredTurnUsage(conversationUsage, runId) {
  const zero = { promptTokens: 0, completionTokens: 0, totalTokens: 0 }
  return runId && conversationUsage ? { ...conversationUsage, platform: true, runId } : zero
}
