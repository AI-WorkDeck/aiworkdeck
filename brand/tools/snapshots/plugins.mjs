// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import fs from 'node:fs'
import path from 'node:path'
import { flatten, list, readJson, walk } from './common.mjs'

/** One real setting each; snapshot.mjs --self-test changes it and the comparison must notice. The first edit that fits is made. */
export const mutations = [
  { name: 'manifest', edits: [['official-plugins/voice/manifest.json', /"author": "[^"]+"/, '"author": "Changed"']] },
  { name: 'text', edits: [['official-plugins/aifirm-partner/l10n/tr-TR.json', /AI WorkDeck|\[\[brand\]\]/, 'Changed']] },
]

export default async function collect(ctx) {
  const { root } = ctx
  // The backend replaces tokens in plugin texts from the PR on that brings this to the plugin host; before that they would show.
  const { resolve } = ctx.when(walk(path.join(root, 'backend/src/main/java'), /^\w*(Plugin|Manifest)\w*\.java$/).some((f) => /BrandConfig|LangText\.brand/.test(fs.readFileSync(f, 'utf8')) && /l10n/i.test(fs.readFileSync(f, 'utf8'))))
  const strings = {}
  const manifests = {}
  const dir = path.join(root, 'official-plugins')
  for (const id of list(dir).filter((d) => fs.existsSync(path.join(dir, d, 'manifest.json')))) {
    const { version, minHostVersion, ...manifest } = resolve(readJson(path.join(dir, id, 'manifest.json')))
    manifests[id] = manifest
    for (const file of list(path.join(dir, id, 'l10n'), /\.json$/)) strings[`${id}/${file.slice(0, -5)}`] = resolve(flatten(readJson(path.join(dir, id, 'l10n', file))), file.slice(0, -5))
  }
  return { 'strings.json': strings, 'manifests.json': manifests }
}
