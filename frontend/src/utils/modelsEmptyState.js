// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// D38: an empty model list means different things. Only a failure that is about the account (no AI WorkDeck
// account connected, session gone) may say "sign in"; a signed-in lawyer whose list is still loading or could
// not be fetched gets "Loading…" or "Couldn't load… Retry". Pure module so node --test can run it.

/** True when a failed GET /api/ai/models means "not signed in" (4011 account_required, 4010 / 401 session). */
export function modelsSignedOut(error) {
  if (!error || typeof error !== 'object') return false
  const code = Number(error.code)
  const status = Number(error.statusCode ?? error.status)
  return error.accountRequired === true || code === 4011 || code === 4010 || status === 401
}
