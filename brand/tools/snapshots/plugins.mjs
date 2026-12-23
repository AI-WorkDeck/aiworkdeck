// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import fs from 'node:fs'
import path from 'node:path'
import { flatten, list, readJson } from './common.mjs'

export default async function collect({ root, resolve }) {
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
