// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Runs the "standalone" node:test suite (npm run test:standalone).
// Every *.test.mjs in DIRS and directly under tests/ runs, except EXCLUDE
// (those have their own CI step). New tests in these places need no edit here.
import { readdirSync } from 'node:fs'
import { spawnSync } from 'node:child_process'
import { join } from 'node:path'

const DIRS = [
  '.', 'admin', 'auth-redirect', 'browser', 'check-emits', 'desktop-e2e', 'dialog',
  'first-frame', 'i18n', 'i18n-server-labels', 'icon-tooltips', 'markdown-table', 'market',
  'meeting-recorder', 'panel-dock', 'plan-review', 'plugin-market', 'reply-style', 'revision',
  'tag-protocol', 'toast', 'toolbar', 'ui-input', 'work-log',
]
const EXCLUDE = new Set([
  'tests/project-catalog.test.mjs', // CI "project catalog" step
  // npm run test:editor-open
  'tests/toolbar/open-critical-path.test.mjs',
  'tests/toolbar/office-navigation.test.mjs',
  'tests/toolbar/calc-impress-ely-toolbar.test.mjs',
  'tests/toolbar/calc-insert-image.test.mjs',
])

const files = DIRS.flatMap((dir) => {
  const base = dir === '.' ? 'tests' : `tests/${dir}`
  return readdirSync(base).filter((f) => f.endsWith('.test.mjs')).map((f) => join(base, f))
}).filter((f) => !EXCLUDE.has(f)).sort()

if (process.argv.includes('--list')) {
  console.log(files.join('\n'))
} else {
  const { status } = spawnSync(process.execPath, ['--test', ...files], { stdio: 'inherit' })
  process.exit(status ?? 1)
}
