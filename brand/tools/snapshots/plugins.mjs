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
]

/**
 * A panel's own texts (panel.*, cloud.*) as the panel shows them: through brandText() of the plugin SDK, with the context
 * the workbench sends. Texts stay as written for a panel that does not call it, and in a commit that has no brandText().
 */
async function panelTexts(root) {
  const sdk = path.join(root, 'sdk/plugin-sdk/awd-plugin-sdk.js')
  const host = path.join(root, 'frontend/src/config/brand.js')
  const { panelBrand } = fs.existsSync(host) ? await importFile(host) : {}
  if (!panelBrand || !codeMatches(sdk, /\bbrandText\(/)) return () => (texts) => texts
  const window = { parent: {}, addEventListener() {} }
  vm.runInNewContext(fs.readFileSync(sdk, 'utf8'), { window })
  return (web) => {
    if (!walk(web, /\.js$/).some((f) => !f.endsWith('awd-plugin-sdk.js') && codeMatches(f, /\bawd\??\.brandText\s*\|\|\s*String\)\(/))) return (texts) => texts
    return (texts, language) => {
      window.awd.context = { language, brand: panelBrand(language) }
      return Object.fromEntries(Object.entries(texts).map(([key, text]) => [key, window.awd.brandText(text)]))
    }
  }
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
    const panel = shown(path.join(dir, id, 'web'))
    for (const file of list(path.join(dir, id, 'l10n'), /\.json$/)) {
      const locale = file.slice(0, -5)
      const texts = Object.entries(flatten(readJson(path.join(dir, id, 'l10n', file))))
      const own = (yes) => Object.fromEntries(texts.filter(([key]) => /^(panel|cloud)\./.test(key) === yes))
      // The panel fills its own texts, the backend all the others; neither helps the other out.
      strings[`${id}/${locale}`] = { ...panel(own(true), locale), ...resolve(own(false), locale) }
    }
  }
  return { 'strings.json': strings, 'manifests.json': manifests }
}
