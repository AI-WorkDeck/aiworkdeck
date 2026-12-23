// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { createI18n } from 'vue-i18n'
import messages from 'virtual:business-messages'
import { resolveTokens } from '../../../brand/tools/lib/tokens.mjs'
import { SUPPORTED_LOCALE_CODES, normalizeLocaleCode } from '../../src/locales/registry.js'
// The bundle names the product with tokens ([[brand]]); the host sends their values with the panel context.
let brandTexts = {}
export const setBrandTexts = (texts) => { brandTexts = texts || {} }
// Messages are compiled at build time. The plugin CSP intentionally forbids
// unsafe-eval, including vue-i18n's normal runtime message compiler.
export const i18n = createI18n({
  legacy: true,
  locale: 'zh-CN',
  fallbackLocale: {
    'zh-TW': ['zh-CN'],
    'en-US': ['zh-CN'],
    default: ['en-US', 'zh-CN'],
  },
  silentFallbackWarn: true,
  silentTranslationWarn: true,
  postTranslation: (text) => resolveTokens(text, brandTexts),
  messages,
})
export const t = (key, params) => i18n.global.t(key, params)
export const applyI18nLocale = (language) => {
  const normalized = normalizeLocaleCode(language)
  i18n.global.locale = SUPPORTED_LOCALE_CODES.includes(normalized) ? normalized : 'en-US'
}
