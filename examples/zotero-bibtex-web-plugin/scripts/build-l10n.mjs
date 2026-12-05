// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Regenerates web/l10n.js from l10n/*.json (the source of truth). Run after editing a string:
//   node examples/zotero-bibtex-web-plugin/scripts/build-l10n.mjs
// tests/l10n.test.mjs fails when the two drift apart.
import { readdirSync, readFileSync, writeFileSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'

const root = join(dirname(fileURLToPath(import.meta.url)), '..')

export function renderL10n() {
  const tables = {}
  for (const file of readdirSync(join(root, 'l10n')).filter((f) => f.endsWith('.json')).sort()) {
    tables[file.slice(0, -5)] = JSON.parse(readFileSync(join(root, 'l10n', file), 'utf8'))
  }
  return '// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors\n' +
    '// SPDX-License-Identifier: AGPL-3.0-or-later\n' +
    '// Generated from l10n/*.json by scripts/build-l10n.mjs. Do not edit by hand.\n' +
    'window.PANEL_L10N = ' + JSON.stringify(tables, null, 2) + ';\n'
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  writeFileSync(join(root, 'web', 'l10n.js'), renderL10n())
}
