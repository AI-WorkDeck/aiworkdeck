// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { createI18n } from 'vue-i18n'
import { DEFAULT_LOCALE_CODE } from '../locales/registry.js'
import {
  getAppLanguage,
  syncDocumentLang,
  SUPPORTED_LOCALES,
  normalizeLocaleCode,
  APP_LANGUAGE_EVENT,
  registerReactiveLocaleTracker,
  registerLocaleChangeHandler,
} from '../utils/appLanguage.js'

/**
 * 国际化入口（vue-i18n v9，legacy 模式以兼容 Options API 的 `this.$t` 与模板 `$t`，dev-board#1477）：
 * - 语言包按业务域拆在 `src/locales/<locale>/<namespace>.js`，由单条 `import.meta.glob` 自动发现
 * - 容忍缺失的语言目录或命名空间文件（Phase A 仅 zh-CN / en-US 全量，其余语种按回退链兜底）
 * - 回退链：zh-TW -> zh-CN；其余语种 -> en-US -> zh-CN
 * - 热切换：调 `applyI18nLocale(lang)` 或 `setAppLanguage(lang)` 即刻切换 `i18n.global.locale` 与 `<html lang/dir>`，无需刷新页面
 */

// dev-board#2141: only the fallback chain (zh-CN, en-US) is bundled eagerly. The other 18 locales were ~8 MB of the
// client-portal first load; each is now its own chunk, loaded when it is first used (startup waits for the saved one).
let localeModules = {}
let lazyLocaleLoaders = {}
try {
  localeModules = import.meta.glob(['../locales/zh-CN/*.js', '../locales/en-US/*.js'], { eager: true })
  lazyLocaleLoaders = import.meta.glob(['../locales/*/*.js', '!../locales/zh-CN/*.js', '!../locales/en-US/*.js'])
} catch (e) {
  localeModules = globalThis.__AWD_LOCALE_GLOB__ || {}
  lazyLocaleLoaders = globalThis.__AWD_LOCALE_LAZY__ || {}
}

export const LOCALE_FALLBACK_MAP = {
  'zh-TW': ['zh-CN'],
  'en-US': ['zh-CN'],
  default: ['en-US', 'zh-CN'],
}

export function buildMessages(modules) {
  const out = {}
  for (const code of SUPPORTED_LOCALES) {
    out[code] = {}
  }
  for (const [path, mod] of Object.entries(modules || {})) {
    // path 形如 '../locales/zh-CN/common.js' -> locale = 'zh-CN', ns = 'common'
    const m = path.match(/\/locales\/([^/]+)\/([^/]+)\.js$/)
    if (!m) continue
    const [, locale, ns] = m
    if (!out[locale]) out[locale] = {}
    out[locale][ns] = mod.default || mod
  }
  return out
}

const initialLocale = getAppLanguage()
syncDocumentLang(initialLocale)

export const i18n = createI18n({
  legacy: true,
  locale: SUPPORTED_LOCALES.includes(initialLocale) ? initialLocale : DEFAULT_LOCALE_CODE,
  fallbackLocale: LOCALE_FALLBACK_MAP,
  silentFallbackWarn: true,
  silentTranslationWarn: true,
  messages: buildMessages(localeModules),
})

const localeLoads = new Map()
const loadedLocales = new Set()
let requestedLocale = null

/** Loads a lazily bundled locale into vue-i18n once; resolves at once for eager or unknown locales. */
export function ensureLocaleMessages(code) {
  if (localeLoads.has(code)) return localeLoads.get(code)
  const entries = Object.entries(lazyLocaleLoaders).filter(([path]) => path.includes(`/locales/${code}/`))
  const load = !entries.length ? Promise.resolve()
    : Promise.all(entries.map(([path, loader]) => loader().then(mod => [path, mod])))
      .then(loaded => { i18n.global.setLocaleMessage(code, buildMessages(Object.fromEntries(loaded))[code] || {}); loadedLocales.add(code) })
      .catch((e) => { localeLoads.delete(code); throw e })
  localeLoads.set(code, load)
  return load
}

function setActiveLocale(target) {
  if (i18n.global.locale && typeof i18n.global.locale === 'object' && 'value' in i18n.global.locale) {
    i18n.global.locale.value = target
  } else {
    i18n.global.locale = target
  }
}

/**
 * Settles when the saved language is ready, or after `capMs` (a slow chunk must not hold the first screen; the
 * messages then swap in reactively). main.js defers the first mount on it, so the first screen doesn't flash the
 * fallback language. Never rejects.
 */
export function initialLocaleReady(capMs = 4000) {
  const ready = ensureLocaleMessages(i18n.global.locale).catch(() => {})
  return Promise.race([ready, new Promise(resolve => setTimeout(resolve, capMs))])
}

registerReactiveLocaleTracker(() => (
  i18n.global.locale && typeof i18n.global.locale === 'object' && 'value' in i18n.global.locale
    ? i18n.global.locale.value
    : i18n.global.locale
))

/**
 * 供纯 JS 模块（services/api.js、utils/*、config/*）在组件树外取词。
 */
export function t(key, params, plural) {
  // plural：英文等有单复数的词条写成 'x file | x files'，调用方传数量选形（单数形只在 1 时用）
  return plural === undefined ? i18n.global.t(key, params) : i18n.global.t(key, params || {}, plural)
}

/**
 * 热切换 vue-i18n 当前语言，同步更新 `<html lang>` 与 `<html dir>`。
 * 无需整页 reload。
 */
export function applyI18nLocale(lang) {
  const resolved = normalizeLocaleCode(lang) || getAppLanguage()
  const target = SUPPORTED_LOCALES.includes(resolved) ? resolved : DEFAULT_LOCALE_CODE
  syncDocumentLang(target)
  // A not-yet-loaded locale switches once its chunk is in (a few ms locally); a failed load keeps the current one.
  requestedLocale = target
  const apply = () => { if (requestedLocale === target) setActiveLocale(target) }
  if (loadedLocales.has(target) || !Object.keys(lazyLocaleLoaders).some(path => path.includes(`/locales/${target}/`))) apply()
  else ensureLocaleMessages(target).then(apply, () => {})
  return target
}

registerLocaleChangeHandler((lang) => {
  applyI18nLocale(lang)
})

try {
  if (typeof uni !== 'undefined') {
    uni.$on(APP_LANGUAGE_EVENT, (lang) => {
      applyI18nLocale(lang)
    })
  }
} catch (e) { /* ignore */ }

export default i18n
