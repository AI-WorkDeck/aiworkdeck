// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2253: one press of the toolbar's Accept/Reject "at the cursor". The worker resolves at once a change the
// caret is strictly inside (or the user's own change that alone touches the caret); otherwise it selects the nearest
// change and returns its identifier. The next press sends that identifier back; the worker resolves it only if the
// caret, the undo stack and the document are unchanged since (it keeps that state itself).
const TOASTS = {
  MOVED_TO_NEXT_REVISION: 'editor.toolbar.resolveCurrentMovedToNext',
  HIDDEN_IN_FINAL_VIEW: 'editor.toolbar.resolveCurrentHiddenInFinal',
  NO_REVISION_AT_CURSOR: 'editor.toolbar.resolveCurrentFailed',
}

// The second click of a double click lands well inside this gap after press 1's answer (Q, #2288): ignore it, so
// press 2 is always a deliberate press made after the selection and toast were shown.
export const CONFIRM_GAP_MS = 700
export function pressTooSoon(pendingAt, now) { return pendingAt != null && now - pendingAt < CONFIRM_GAP_MS }

// call(action, params) -> worker result. Returns { result, pending, toastKey, message }: `pending` is the identifier
// to send with the next press (null: none); on failure the toast is toastKey (i18n key) or else the worker's message.
// A selection over several changes resolves them all (dev-board#2257); in Final view the deletions it hides stay, and
// the toast says so.
export async function resolveAtCursorPress(call, action, pending) {
  const params = pending ? { action, expectedIdentifier: pending } : { action }
  const result = await call('resolve_revision_at_cursor', params)
  if (result && result.success === true) return { result, pending: null, toastKey: result.hiddenSkipped ? TOASTS.HIDDEN_IN_FINAL_VIEW : null, message: null }
  const code = result && result.code
  return {
    result,
    pending: code === 'MOVED_TO_NEXT_REVISION' && result.identifier ? result.identifier : null,
    toastKey: TOASTS[code] || (result && result.message ? null : TOASTS.NO_REVISION_AT_CURSOR),
    message: TOASTS[code] ? null : (result && result.message) || null,
  }
}
