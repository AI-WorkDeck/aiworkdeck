// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Prose wraps at word boundaries in every language. `word-break: break-all` splits English,
// German, French... words in the middle ("deli very", "Affero" -> "Aff ero"), so prose and mixed
// text use `word-break: normal; overflow-wrap: anywhere` (long tokens still break, min-content
// stays one character). break-all stays only on identifiers that are one long token:
// links, paths, secrets, raw dumps.
// Run: node --test tests/i18n/word-break-guard.test.mjs

import { test } from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const frontend = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..')
const IDENTIFIERS = new Set([
  '.invite-link-text', '.collab-invite-link-text', '.awd-inline-error-detail', '.cloud-accept-location-path',
  '.vault-setting-path', '.storage-path', '.ch-change-path', '.change-path', '.totp-secret', '.lib-server',
  '.vob-path', '.ip-raw', '.ieb-raw', '#vlog', '.mdp-v.mono', '.sr-meta-value.is-mono',
  // Office task pane: Git repo label (provider/owner/repo@branch). Plugin web panels: aifirm-partner pay URL.
  '.link-name', '.url',
])
// Sibling surfaces outside frontend/: the Office/WPS task pane and hand-written plugin web panels
// (business plugin bundles under web/assets are compiled from frontend/ and checked there).
const repo = path.resolve(frontend, '..')
const pluginPanels = () => fs.readdirSync(path.join(repo, 'official-plugins'))
  .map((id) => path.join(repo, 'official-plugins', id, 'web'))
  .filter((d) => fs.existsSync(d))
  .flatMap((d) => fs.readdirSync(d).filter((f) => /\.(css|html)$/.test(f)).map((f) => path.join(d, f)))

function files(dir) {
  return fs.readdirSync(dir, { recursive: true })
    .filter((f) => /\.(vue|scss|css|html)$/.test(f))
    .map((f) => path.join(dir, f))
}

test('word-break: break-all only on identifier selectors', () => {
  const offenders = []
  for (const file of [...files(path.join(frontend, 'src')), ...files(path.join(frontend, 'plugin-app')), ...files(path.join(repo, 'office-addin/taskpane')), ...pluginPanels()]) {
    // Blank out /* */ comments, keeping line breaks so line numbers still match.
    const lines = fs.readFileSync(file, 'utf8').replace(/\/\*[\s\S]*?\*\//g, (c) => c.replace(/[^\n]/g, ' ')).split('\n')
    lines.forEach((line, i) => {
      if (!/word-break:\s*break-all/.test(line)) return
      let j = i
      while (j > 0 && !lines[j].includes('{')) j--
      const selector = lines[j].split('{')[0].trim().replace(/^&/, '')
      const parent = (() => { // nested `&.mono` -> `.mdp-v.mono`
        if (!lines[j].trim().startsWith('&')) return selector
        let k = j - 1
        while (k > 0 && !lines[k].includes('{')) k--
        return lines[k].split('{')[0].trim() + selector
      })()
      if (!IDENTIFIERS.has(parent)) offenders.push(`${path.relative(frontend, file)}:${i + 1} ${parent}`)
    })
  }
  assert.deepEqual(offenders, [])
})
