// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

// POLISH Q1: registry skills and plugins are written in Chinese and the registry has no
// English yet. Outside a Chinese UI, say so instead of leaving the user to guess
// (zh-TW gets converted text, so it is not tagged).
export function isChineseOnly(item, locale) {
  const loc = String(locale || 'zh-CN')
  if (loc.startsWith('zh')) return false
  // dev-board#2203: plugins shipping l10n for the active UI locale (e.g. bundled official plugins)
  // are not Chinese-only, even if the registry carried contentLanguage:'zh' or Japanese text uses Kanji.
  if (item && item.localized === true) return false
  // W40: the registry now shows English names; the skill itself still works in Chinese
  if (item && item.contentLanguage === 'zh') return true
  const text = `${(item && item.name) || ''}${(item && item.description) || ''}`
  if (loc.startsWith('ja') && /[\u3040-\u30ff]/.test(text)) return false
  return /[\u4e00-\u9fff]/.test(text)
}

// POLISH X53: download counts in the UI language (1.2K / 1.2万), not a hard-coded 'w' / 'k'.
export function formatDownloads(n, locale) {
  const num = Number(n) || 0
  if (!num) return ''
  try {
    return new Intl.NumberFormat(String(locale || 'zh-CN'), { notation: 'compact', maximumFractionDigits: 1 }).format(num)
  } catch {
    return String(num)
  }
}

// Patrol 1204-0720: search matches every language an item carries, not only the UI language.
// `searchTerms` comes from the desktop backend (base text + every registry i18n overlay, captured
// before the list is localised); `extra` adds what the frontend localises itself (built-in plugin names).
export function marketSearchMatches(keyword, item, shown = [], extra = []) {
  const kw = String(keyword || '').trim().toLowerCase()
  if (!kw) return true
  const terms = item && Array.isArray(item.searchTerms) ? item.searchTerms : []
  const triggers = item && Array.isArray(item.triggers) ? item.triggers : []
  return [...shown, item && item.id, item && item.name, item && item.description, ...triggers, ...terms, ...extra]
    .filter(s => typeof s === 'string' && s)
    .join('\n').toLowerCase().includes(kw)
}
