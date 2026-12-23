// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import fs from 'node:fs'
import path from 'node:path'
import vm from 'node:vm'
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
]

/**
 * How a panel shows a text: through brandText() of the plugin SDK it ships (or the shared one, which is added when the
 * plugin is packed), after the first message of the workbench. An older app sends no brand; the name then comes from the
 * package. Texts stay as written for a panel that does not call brandText(), and in a commit that has none.
 */
async function panelTexts(root) {
  const shared = path.join(root, 'sdk/plugin-sdk/awd-plugin-sdk.js')
  const host = path.join(root, 'frontend/src/config/brand.js')
  const { panelBrand } = fs.existsSync(host) ? await importFile(host) : {}
  const asWritten = () => (text) => text
  return (web) => {
    const own = path.join(web, 'awd-plugin-sdk.js')
    const sdk = fs.existsSync(own) ? own : shared
    if (!panelBrand || !codeMatches(sdk, /\bbrandText\(/)) return asWritten
    if (!walk(web, /\.js$/).some((f) => !f.endsWith('awd-plugin-sdk.js') && codeMatches(f, /\bawd\??\.brandText\s*\|\|\s*String\)\(/))) return asWritten
    const code = fs.readFileSync(sdk, 'utf8')
    return (language, olderApp) => {
      const brand = panelBrand(language)
      let receive
      const parent = { postMessage() {} }
      const window = { parent, addEventListener(type, listener) { if (type === 'message') receive = listener } }
      if (olderApp) window.AWD_PACKAGED_BRAND = { [language]: brand.texts }
      vm.runInNewContext(code, { window, setTimeout, clearTimeout })
      receive({ source: parent, data: { awd: 1, type: 'init', context: olderApp ? { language } : { language, brand } } })
      return window.awd.brandText
    }
  }
}

/** The dictionary in web/*-l10n.js: { locale: { key: text } }. */
function shippedTexts(web) {
  const all = {}
  for (const file of walk(web, /-l10n\.js$/)) {
    const window = {}
    vm.runInNewContext(fs.readFileSync(file, 'utf8'), { window })
    for (const [locale, texts] of Object.values(window).flatMap(Object.entries)) Object.assign(all[locale] ??= {}, texts)
  }
  return all
}

export default async function collect(ctx) {
  const { root } = ctx
  // The backend replaces tokens in plugin texts from the PR on that brings this to the plugin host; before that they would show.
  const { resolve } = ctx.when(walk(path.join(root, 'backend/src/main/java'), /^\w*(Plugin|Manifest)\w*\.java$/).some((f) => codeMatches(f, /\bBrandConfig\.get\(\)\.resolve\w*\(/, /"[^"\n]*l10n[^"\n]*"/)))
  const shown = await panelTexts(root)
  const strings = {}
  const manifests = {}
  const dir = path.join(root, 'official-plugins')
  for (const id of list(dir).filter((d) => fs.existsSync(path.join(dir, d, 'manifest.json')))) {
    const { version, minHostVersion, ...manifest } = resolve(readJson(path.join(dir, id, 'manifest.json')))
    manifests[id] = manifest
    const web = path.join(dir, id, 'web')
    const panel = shown(web)
    const shipped = shippedTexts(web)
    for (const file of list(path.join(dir, id, 'l10n'), /\.json$/)) {
      const locale = file.slice(0, -5)
      const texts = Object.entries(flatten(readJson(path.join(dir, id, 'l10n', file))))
      const own = (yes) => Object.fromEntries(texts.filter(([key]) => /^(panel|cloud)\./.test(key) === yes))
      // The panel fills its own texts, the backend all the others; neither helps the other out.
      const show = panel(locale)
      const showInOlderApp = panel(locale, true)
      const written = Object.fromEntries(texts)
      const entry = { ...Object.fromEntries(Object.entries(own(true)).map(([key, text]) => [key, show(text)])), ...resolve(own(false), locale) }
      // The panel reads its texts from web/*-l10n.js. What it shows must be the text above; only a difference is recorded.
      const dictionary = shipped[locale] ?? {}
      const groups = new Set(Object.keys(dictionary).map((key) => key.split('.')[0]))
      for (const key of new Set([...Object.keys(dictionary), ...Object.keys(written).filter((k) => groups.has(k.split('.')[0]))])) {
        const expected = key in written ? show(written[key]) : undefined
        const text = dictionary[key]
        if (text === undefined || show(text) !== expected) entry[key] = `${expected} (in the panel: ${text === undefined ? 'missing' : show(text)})`
        else if (showInOlderApp(text) !== expected) entry[key] = `${expected} (in an older app: ${showInOlderApp(text)})`
      }
      strings[`${id}/${locale}`] = entry
    }
  }
  return { 'strings.json': strings, 'manifests.json': manifests }
}
