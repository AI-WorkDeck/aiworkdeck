// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
/**
 * The saved model setting as it takes effect on the international platform channel (dev-board#2835). A model the list no
 * longer has is not used: the default becomes the site default, the helper models go back to "" (follow the built-in one).
 * Everywhere else, and while the list could not be read, the saved id is returned as it is.
 */
export function effectiveModelSetting(field, saved, catalog) {
  const id = saved || ''
  if (!id || !catalog || catalog.provider !== 'openrouter') return id
  const models = Array.isArray(catalog.models) ? catalog.models : []
  if (!models.length || models.some((m) => m.id === id)) return id
  return field === 'defaultModel' && models.some((m) => m.id === catalog.defaultModel) ? catalog.defaultModel : ''
}

/**
 * The model fields a save writes; the others are left out and the server keeps what it has. Written: what the user
 * changed, and a stored model that is gone. While the list hides models for the region (regionLimited), a missing one
 * may only be hidden here, so an untouched choice is never replaced.
 */
export function modelFieldsToSave(form, stored, catalog) {
  const out = {}
  for (const field of ['defaultModel', 'auxModel', 'subagentModel']) {
    const id = form[field] || ''
    const value = id !== (stored[field] || '') || catalog?.regionLimited === true ? id : effectiveModelSetting(field, id, catalog)
    if (value !== (stored[field] || '')) out[field] = value
  }
  return out
}
