// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { execFileSync, spawnSync } from 'node:child_process'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { flatten } from './common.mjs'

const TOKEN_FILES = ['frontend/src/App.vue', 'frontend/src/uni.scss', 'frontend/src/zetaoffice/editor.html', 'office-addin/taskpane/styles.css']
const SHAPE = /^\s*(--awd-(?:font|radius|shadow|island-radius)[\w-]*|\$awd-font[\w-]*)\s*:\s*(.+);/

/** One real setting each; snapshot.mjs --self-test changes it and the comparison must notice. The first edit that fits is made. */
export const mutations = [
  { name: 'colour', edits: [['frontend/src/App.vue', /--awd-accent: #1E4D45/, '--awd-accent: #FF0000']] },
  { name: 'font', edits: [['frontend/src/App.vue', /(--awd-font-sans: )[^;]+/, '$1serif']] },
  { name: 'text', edits: [['frontend/src/locales/en-US/onboarding.js', /(: '[^'\n]*)(AI WorkDeck|\[\[brand\]\])/, '$1Changed']] },
  { name: 'Vite hook that leaves a language out', edits: [['brand/tools/vite-plugin-brand.mjs', /if \(LOCALE_FILE\.test\(id\)\) return/, "if (LOCALE_FILE.test(id) && !id.includes('tr-TR')) return"]] },
]

export default async function collect({ root, brand }) {
  const strings = {}
  const messages = JSON.parse(execFileSync(process.execPath, ['--no-warnings', fileURLToPath(new URL('./frontend-probe.mjs', import.meta.url)), root, brand.dir], { maxBuffer: 256 * 1024 * 1024, env: { PATH: process.env.PATH } }))
  for (const [locale, namespaces] of Object.entries(messages)) for (const [ns, texts] of Object.entries(namespaces)) strings[`${locale}/${ns}`] = flatten(texts)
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
