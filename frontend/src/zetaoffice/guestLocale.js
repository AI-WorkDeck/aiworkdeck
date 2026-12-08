// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Panels the editor page draws itself (Drafting, …) follow the app's language, not the engine's
// bilingual ?uilang= (patrol 1202-1950). Only the app locale's editor dictionary is loaded, as its own chunk.
// zh-CN and en-US are the panels' static fallbacks (picked by ?uilang=): importing them here too would
// keep their whole dictionaries in the main chunk instead of the tree-shaken panel strings (+80 kB).
const EDITOR_LOCALES = import.meta.glob(['../locales/*/editor.js', '!../locales/zh-CN/editor.js', '!../locales/en-US/editor.js'])

// `code` comes from the page URL: accept only a locale-shaped code that names one of the bundled chunks.
export function loadGuestEditorDictionary(code) {
  const key = /^[a-z]{2}-[A-Z]{2}$/.test(String(code)) ? `../locales/${code}/editor.js` : ''
  const load = key && Object.prototype.hasOwnProperty.call(EDITOR_LOCALES, key) ? EDITOR_LOCALES[key] : null
  return typeof load === 'function' ? load().then(m => m.default || null, () => null) : Promise.resolve(null)
}
