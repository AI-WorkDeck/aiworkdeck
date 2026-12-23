// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { ZH as ZH_TEXTS } from './taskpane/locales/zh-CN.js'
import { EN as EN_TEXTS } from './taskpane/locales/en-US.js'
import { HAS_TRADEMARK_NOTICE, SOURCE_URL, brandDictionary } from './taskpane/lib/brand.js'

const dictionaries = { zh: brandDictionary('zh-CN', ZH_TEXTS), en: brandDictionary('en-US', EN_TEXTS) }
const escapeHtml = (value) => String(value).replace(/[&<>"']/g,
  (char) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[char])

// Render the dictionary fallback before delivery so the AGPL notice remains
// readable when Office.js or the application fails to load.
// A brand without a source address keeps the copyright line and the licence text, without links.
export function renderLegalNoticeHtml(html, sourceUrl = SOURCE_URL) {
  if (!sourceUrl) html = html.replace(/<details class="legal-details">[\s\S]*?<\/details>/, (block) => block.match(/<div [^>]*legal(?:Copyright|LicenseTrademark)[^\n]*/g).join('\n    '))
  if (!HAS_TRADEMARK_NOTICE) html = html.replace(/\n[^\n]*legalTrademarkLink[^\n]*<\/a>/g, '')
  return html.replaceAll('{{sourceUrl}}', escapeHtml(sourceUrl)).replace(/\{\{legal\.(zh|en)\.(\w+)\}\}/g,
    (_, locale, key) => escapeHtml(dictionaries[locale][key]))
}
