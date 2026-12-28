// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Runs the "standalone" node:test suite (npm run test:standalone): every tests/**/*.test.mjs
// except EXCLUDE, which another CI step already runs. A new test or folder runs here by default.
// `--list` prints the files; scripts/ci/test-reachability.mjs uses it to check that every test
// file is run by some CI step (dev-board#1840).
import { readdirSync } from 'node:fs'
import { spawnSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'

const frontend = fileURLToPath(new URL('..', import.meta.url))

// Folders (trailing /) and files run by their own CI step in .github/workflows/ci.yml.
const EXCLUDE = [
  'account/', 'ai-alignment/', 'assistants/', 'build/', 'calendar/', 'capabilities/', 'captcha/', 'chat/',
  'client-agent/', 'clipboard/', 'commands/', 'completion/', 'contract-review/', 'dd-workflow/',
  'desensitize/', 'design-system/', 'evidence/', 'explorer-ocr/', 'external-dependencies/',
  'feedback-widget/', 'firm-audit/', 'identity/', 'inline-review/', 'insight/', 'launch/',
  'legal-references/', 'litigation-visual/', 'lowa-unit/', 'media/', 'member-invite/', 'messages/',
  'mobile-backup/', 'ocr-overlay/', 'optional-components/', 'plugin-sdk/', 'plugins/',
  'project-home/', 'revision-view/', 'tab-visibility/', 'team/', 'tmeet/', 'tts/', 'unlock/',
  'vault/', 'version-history/', 'version-merge/', 'window-chrome/', 'zeta-relay/',
  'project-catalog.test.mjs',
  // npm run test:editor-open
  'toolbar/open-critical-path.test.mjs', 'toolbar/office-navigation.test.mjs',
  'toolbar/calc-impress-ely-toolbar.test.mjs', 'toolbar/calc-insert-image.test.mjs',
]

const excluded = (f) => EXCLUDE.some((e) => (e.endsWith('/') ? f.startsWith(e) : f === e))
const files = readdirSync(`${frontend}/tests`, { recursive: true })
  .map((f) => f.split('\\').join('/'))
  .filter((f) => f.endsWith('.test.mjs') && !excluded(f))
  .map((f) => `tests/${f}`)
  .sort()

// Printed before a run too: the CI log otherwise shows test names only, not which files ran (dev-board#2920).
console.log(files.join('\n'))
if (!process.argv.includes('--list')) {
  const { status } = spawnSync(process.execPath, ['--test', ...files], { cwd: frontend, stdio: 'inherit' })
  process.exit(status ?? 1)
}
