// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

/** In the web version served by its own API the backend address is relative; only the page knows its origin. */
export function pageUrl(address) {
  // Against a page address, an empty string would quietly become the page itself
  if (!address) throw new TypeError('Invalid URL')
  return new URL(address, globalThis.location?.href || undefined)
}
