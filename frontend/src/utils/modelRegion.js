// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
/**
 * Closed-weight model region rule (item 302), the two bits the picker needs. The rule itself lives on the backend
 * (AiRegionPolicy); the frontend only shows what /api/ai/models returns.
 */

/** Anthropic, OpenAI and Google ids, OpenRouter `~` aliases included. */
export function isClosedWeightModelId(id) {
  if (typeof id !== 'string') return false
  return /^~*(anthropic|openai|google)\//.test(id.trim().toLowerCase())
}

/** The "Some models aren't available in your region." line shows only when the backend hid something for that reason. */
export function showRegionNotice(catalogResponse) {
  return catalogResponse?.regionLimited === true
}

/**
 * A saved pick that is no longer offered falls back to the default, and the toast says so. Silent only when the region
 * rule hides that vendor's models now (the menu line explains it): a closed-weight model can also leave the website's
 * list, which has nothing to do with the region (dev-board#2286).
 */
export function announceSavedModelFallback(savedId, catalogResponse) {
  if (!savedId) return false
  const hidden = catalogResponse?.regionHiddenVendors
  const vendor = String(savedId).trim().toLowerCase().replace(/^~+/, '').split('/')[0]
  return !(isClosedWeightModelId(savedId) && Array.isArray(hidden) && hidden.includes(vendor))
}
