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
 * A saved pick that is no longer offered falls back to the default. For a closed-weight model that is a region
 * decision and the fallback is silent (the menu line explains it); any other model keeps the existing toast.
 */
export function announceSavedModelFallback(savedId) {
  return !!savedId && !isClosedWeightModelId(savedId)
}
