// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import fs from 'node:fs'
import path from 'node:path'
import vm from 'node:vm'
import { listTokens } from '../lib/tokens.mjs'
import { codeMatches, flatten, importFile, list, readJson, walk } from './common.mjs'

/** One real setting each; snapshot.mjs --self-test changes it and the comparison must notice. The first edit that fits is made. */
export const mutations = [
  { name: 'manifest', edits: [['official-plugins/voice/manifest.json', /"author": "[^"]+"/, '"author": "Changed"']] },
  { name: 'text', edits: [['official-plugins/aifirm-partner/l10n/tr-TR.json', /AI WorkDeck|\[\[brand\]\]/, 'Changed']] },
  { name: 'panel text', edits: [['official-plugins/project-im/l10n/tr-TR.json', /("panel\.inviteJoinHow": "[^"\n]*?)\[\[brand[^\]]*\]\]/, '$1Changed']] },
  { name: 'way the plugin SDK fills a panel text', edits: [['sdk/plugin-sdk/awd-plugin-sdk.js', /return values\[key\];/, "return 'Changed';"]] },
  { name: 'text in the file a panel ships', edits: [['official-plugins/project-im/web/panel-l10n.js', /("panel\.inviteJoinHow": "[^"\n]*?)\[\[brand[^\]]*\]\]/, '$1Changed']] },
  { name: 'plugin SDK a panel ships', edits: [['official-plugins/tencent-meeting/web/awd-plugin-sdk.js', /return values\[key\];/, "return 'Changed';"]] },
  { name: 'name a panel shows in an older app', edits: [['official-plugins/tencent-meeting/web/awd-plugin-sdk.js', /packaged\[context\.language\]/, 'packaged.none']] },
  { name: 'text function of a panel', edits: [['official-plugins/project-im/web/panel.js', /const t = (\(key, vars = \{\}\) => )\(window\.awd\?\.brandText \|\| String\)/, 'const t = $1String']] },
  { name: 'dictionary that lacks a language', edits: [['official-plugins/project-im/web/panel-l10n.js', /"en-US": \{/, '"en-XX": {']] },
]

/** The panel's own scripts: not its dictionary, not the SDK, not the bundles. */
const OWN_SCRIPT = /^(?!.*(-l10n|awd-plugin-sdk|awd-brand)\.js$).*\.js$/
/** The function a panel looks its texts up with, at the top level of its script: t(key, vars), or tx(chineseText). */
const TEXT_FUNCTION = /^ {2}(?:const (t) = \(.*$|function (tx?)\([\s\S]*?\n {2}\}$)/gm

/**
 * Opens a panel the way it ships, without its page: the SDK in its web folder (or the shared one, which is added when the
 * plugin is packed), the first message of the workbench, its dictionary, and its own text functions. An older app sends no
 * brand; the name then comes from the package.
 */
async function panelOpener(root) {
  const shared = path.join(root, 'sdk/plugin-sdk/awd-plugin-sdk.js')
  const host = path.join(root, 'frontend/src/config/brand.js')
  const { panelBrand } = fs.existsSync(host) ? await importFile(host) : {}
  const fills = (sdk) => Boolean(panelBrand) && fs.existsSync(sdk) && codeMatches(sdk, /\bbrandText\(/)
  return (web) => {
    const own = path.join(web, 'awd-plugin-sdk.js')
    const sdk = fs.existsSync(own) ? own : shared
    const read = (file) => ({ name: path.basename(file), code: fs.readFileSync(file, 'utf8') })
    const dictionaries = walk(web, /-l10n\.js$/).map(read)
    const scripts = list(web, OWN_SCRIPT).map((name) => read(path.join(web, name)))
    return (language, olderApp) => {
      let receive
      const parent = { postMessage() {} }
      const window = { parent, addEventListener(type, listener) { if (type === 'message') receive = listener } }
      const context = vm.createContext({ window, setTimeout, clearTimeout })
      if (fills(sdk)) {
        const brand = panelBrand(language)
        if (olderApp) window.AWD_PACKAGED_BRAND = { [language]: brand.texts }
        vm.runInContext(fs.readFileSync(sdk, 'utf8'), context)
        receive({ source: parent, data: { awd: 1, type: 'init', context: olderApp ? { language } : { language, brand } } })
      }
      const before = new Set(Object.keys(window))
      for (const { code } of dictionaries) vm.runInContext(code, context)
      const texts = Object.assign({}, ...Object.entries(window).filter(([k]) => !before.has(k)).map(([, v]) => v))
      const functions = !dictionaries.length ? [] : scripts.flatMap(({ name, code }) => [...code.matchAll(TEXT_FUNCTION)].filter(([source]) => /L10N|TABLE|\bdict\b/.test(source)).map(([source, a, b]) => {
        // What the function finds around it in the panel, for this language.
        context.around = { texts, language }
        const call = vm.runInContext(`(() => {
          const { texts, language: lang } = around, L10N = texts, TABLE = texts
          let locale = lang, uiLocale = lang, language = lang.startsWith('zh') ? 'zh' : 'en', dict = texts[lang] || {}, zhToKey = null
          const state = { context: { language: lang } }, copy = { zh: {}, en: {} }
          ${source}
          return ${a || b}
        })()`, context)
        return { name: `web/${name}`, call, takesText: b === 'tx', short: source.includes("'panel.' + k") }
      }))
      return { texts, functions, brandText: window.awd?.brandText ?? String }
    }
  }
}

/** What is wrong with a panel in one language: { where: what }. written: the texts of l10n/<locale>.json. */
function panelProblems(open, locale, written, groups) {
  const out = {}
  const variables = new Proxy({}, { get: (_, name) => (typeof name === 'string' ? `{${name}}` : undefined), ownKeys: () => [] })
  const { brandText } = open(locale) // an older app has to show the same
  for (const olderApp of [false, true]) {
    const { texts, functions } = open(locale, olderApp)
    if (!groups.size) return out
    const where = (key, by = '') => `${locale} ${key}${by && ` in ${by}`}${olderApp ? ' in an older app' : ''}`
    if (!texts[locale]) return { [locale]: 'no texts for this language in web/*-l10n.js' }
    const keys = new Set([...Object.keys(texts[locale]), ...Object.keys(written).filter((k) => groups.has(k.split('.')[0]))])
    if (!functions.length && [...keys].some((k) => listTokens(`${written[k]} ${texts[locale][k]}`).length)) return { [locale]: 'no text function t(...) found in web/*.js, so the texts cannot be compared; see TEXT_FUNCTION in brand/tools/snapshots/plugins.mjs' }
    const chinese = Object.values(texts['zh-CN'] ?? {})
    for (const key of keys) {
      if (!(key in texts[locale])) { out[where(key)] = 'missing in web/*-l10n.js'; continue }
      const expected = key in written ? brandText(written[key]) : '(not in l10n)'
      if (!functions.length && texts[locale][key] !== written[key]) out[where(key)] = texts[locale][key]
      for (const { name, call, takesText, short } of functions) {
        if (short && !key.startsWith('panel.')) continue
        const source = texts['zh-CN']?.[key]
        // tx() turns a Chinese text of the page into the language of the app; two keys with the same Chinese are not told apart.
        if (takesText && (!key.startsWith('panel.s.') || locale === 'zh-CN' || chinese.indexOf(source) !== chinese.lastIndexOf(source))) continue
        const text = takesText ? call(source) : call(short ? key.slice(6) : key, variables)
        if (text !== expected || listTokens(text).length) out[where(key, name)] = text
      }
    }
  }
  return out
}

/** A bundled panel fills its texts through one small function around brandText(); a token outside of it would show. */
function bundleProblems(web) {
  const out = {}
  for (const file of walk(path.join(web, 'assets'), /\.js$/)) {
    const code = fs.readFileSync(file, 'utf8')
    if (!listTokens(code).length) continue
    const [, name] = code.match(/([\w$]+)=\(?[\w$]+\)?=>window\.awd\.brandText\(/) ?? []
    const rest = name ? code.replaceAll(new RegExp(`(?<![\\w$])${name.replaceAll('$', '\\$')}\\((?:"(?:[^"\\\\]|\\\\.)*"|\`(?:[^\`\\\\]|\\\\.)*\`|'(?:[^'\\\\]|\\\\.)*')\\)`, 'g'), '') : code
    const raw = listTokens(rest)
    if (raw.length) out[`web/assets/${path.basename(file).replace(/-[\w-]{8}\.js$/, '.js')}`] = `shows ${[...new Set(raw)].map((t) => `[[${t}]]`).join(', ')}`
  }
  return out
}

export default async function collect(ctx) {
  const { root } = ctx
  // The backend replaces tokens in plugin texts from the PR on that brings this to the plugin host; before that they would show.
  const { resolve } = ctx.when(walk(path.join(root, 'backend/src/main/java'), /^\w*(Plugin|Manifest)\w*\.java$/).some((f) => codeMatches(f, /\bBrandConfig\.get\(\)\.resolve\w*\(/, /"[^"\n]*l10n[^"\n]*"/)))
  const opener = await panelOpener(root)
  const strings = {}
  const manifests = {}
  const dir = path.join(root, 'official-plugins')
  for (const id of list(dir).filter((d) => fs.existsSync(path.join(dir, d, 'manifest.json')))) {
    const { version, minHostVersion, ...manifest } = resolve(readJson(path.join(dir, id, 'manifest.json')))
    manifests[id] = manifest
    const web = path.join(dir, id, 'web')
    const open = opener(web)
    const groups = new Set(Object.values(open('en-US').texts).flatMap(Object.keys).map((key) => key.split('.')[0]))
    const problems = bundleProblems(web)
    for (const file of list(path.join(dir, id, 'l10n'), /\.json$/)) {
      const locale = file.slice(0, -5)
      const written = flatten(readJson(path.join(dir, id, 'l10n', file)))
      const own = (yes) => Object.fromEntries(Object.entries(written).filter(([key]) => /^(panel|cloud)\./.test(key) === yes))
      // The panel fills its own texts, the backend all the others; neither helps the other out.
      const { brandText } = open(locale)
      strings[`${id}/${locale}`] = { ...Object.fromEntries(Object.entries(own(true)).map(([key, text]) => [key, brandText(text)])), ...resolve(own(false), locale) }
      Object.assign(problems, panelProblems(open, locale, written, groups))
    }
    // Never part of the golden files: a panel that does not show the texts above is always a difference.
    if (Object.keys(problems).length) manifest['the panel shows something else'] = problems
  }
  return { 'strings.json': strings, 'manifests.json': manifests }
}
