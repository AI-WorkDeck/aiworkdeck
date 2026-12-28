// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2793: one signal for "AI changes were rejected, undone or rolled back", whichever editor or panel did it.
// useChatSuggestions listens and voids earlier suggestions; the workbench tells the local service, with or without an open
// conversation. Framework-agnostic: the editor guest page imports it too.
export const AI_CHANGES_WITHDRAWN = 'awd:ai-changes-withdrawn'

/** projectId: the matter, where the caller knows it (a proposal may belong to another one); otherwise the open one. */
export function announceAiChangesWithdrawn(projectId) {
  if (typeof uni !== 'undefined' && typeof uni.$emit === 'function') uni.$emit(AI_CHANGES_WITHDRAWN, projectId)
}

/** The workbench's listener. Repeated undos while one report is on its way become a single further report. */
export function createWithdrawalReporter(currentProjectId, send) {
  const waiting = new Map()
  const report = async id => {
    if (waiting.has(id)) { waiting.set(id, true); return }
    waiting.set(id, false)
    try { await send(id) } catch { /* optional: never disturbs the document work */ }
    const again = waiting.get(id)
    waiting.delete(id)
    if (again) await report(id)
  }
  return projectId => {
    const id = Number(projectId ?? currentProjectId())
    return id > 0 ? report(id) : undefined
  }
}

/** Did this editor command take changes back? A timed-out one may have; a refused one did not.
 * The AI's own undo or reject is part of its turn, not the lawyer taking the work back. */
export function withdrawsChanges(action, params, result) {
  if (params?.__agent) return false
  if (action !== 'undo' && !(/^resolve_(all_)?revision/.test(action) && params?.action === 'reject')) return false
  return !!result && (result.success === true || result.outcomeUnknown === true || !!result.results?.some(r => r?.success))
}
