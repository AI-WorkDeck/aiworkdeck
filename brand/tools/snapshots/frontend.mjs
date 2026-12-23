// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { spawnSync } from 'node:child_process'
import fs from 'node:fs'
import path from 'node:path'
import { flatten, importFile, list } from './common.mjs'

const TOKEN_FILES = ['frontend/src/App.vue', 'frontend/src/uni.scss', 'frontend/src/zetaoffice/editor.html', 'office-addin/taskpane/styles.css']
const SHAPE = /^\s*(--awd-(?:font|radius|shadow|island-radius)[\w-]*|\$awd-font[\w-]*)\s*:\s*(.+);/

export default async function collect({ root, resolve }) {
  const strings = {}
  const dir = path.join(root, 'frontend/src/locales')
  for (const locale of list(dir, /^[a-z]{2}-[A-Z]{2}$/)) {
    for (const file of list(path.join(dir, locale), /\.js$/)) {
      strings[`${locale}/${file.slice(0, -3)}`] = resolve(flatten((await importFile(path.join(dir, locale, file))).default), locale)
    }
  }
  const tokens = {}
  for (const rel of TOKEN_FILES) {
    const text = fs.readFileSync(path.join(root, rel), 'utf8')
    for (const m of text.matchAll(/AWD-TOKENS:BEGIN ([\w-]+)[^\n]*\n([\s\S]*?)\n[^\n]*AWD-TOKENS:END \1/g)) {
      const at = `${rel}#${m[1]}`
      // Fonts, radius and extra shadows are recorded below, wherever they are written.
      if (m[1] !== 'app-shape') tokens[at] = m[2].split('\n').map((l) => l.trim()).filter((l) => /^(--|\$)[\w-]+:/.test(l))
    }
    tokens[`${rel}#shape`] = text.split('\n').map((l) => SHAPE.exec(l)).filter(Boolean).map((m) => `${m[1]}: ${m[2]};`)
  }
  tokens['generate-tokens --check'] = spawnSync(process.execPath, [path.join(root, 'scripts/generate-tokens.mjs'), '--check'], { cwd: root }).status
  return { 'strings.json': strings, 'tokens.json': tokens }
}
