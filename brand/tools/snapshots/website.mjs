// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// For aiworkdeck-website. Needs its checkout, not its node_modules.
import { execFileSync } from 'node:child_process'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { flatten, list, readJson } from './common.mjs'

/** One real setting each; snapshot.mjs --self-test changes it and the comparison must notice. The first edit that fits is made. */
export const mutations = [
  { name: 'website origin', edits: [['lib/site-config.ts', /  origin: 'https:\/\/www\.aiworkdeck\.com'/, "  origin: 'https://changed.example'"], ['lib/site-config.ts', /    origin: site\.web\.origin/, "    origin: 'https://changed.example'"]] },
  { name: 'backend host', edits: [['lib/site-config.ts', /  addinOrigin: [^,\n;]+,/, "  addinOrigin: 'https://changed.example',"]] },
  { name: 'colour', edits: [['app/globals.css', /--king-gold: #D7C5A1/, '--king-gold: #FF0000']] },
  { name: 'text', edits: [['dictionaries/en.json', /AI WorkDeck|\[\[brand\]\]/, 'Changed']] },
]

export default async function collect({ root, resolve }) {
  const strings = {}
  for (const file of list(path.join(root, 'dictionaries'), /\.json$/)) strings[file.slice(0, -5)] = resolve(flatten(readJson(path.join(root, 'dictionaries', file))), file.slice(0, -5))

  const out = { 'strings.json': strings, 'css.json': cssVariables([fs.readFileSync(path.join(root, 'app/globals.css'), 'utf8'), ...['app/brand.generated.css'].map((f) => path.join(root, f)).filter(fs.existsSync).map((f) => fs.readFileSync(f, 'utf8'))].join('\n')) }
  for (const site of ['cn', 'intl']) {
    const env = { PATH: process.env.PATH, NEXT_PUBLIC_AWD_SITE: site, NODE_ENV: 'production', NODE_NO_WARNINGS: '1' }
    const probe = JSON.parse(execFileSync(process.execPath, [fileURLToPath(new URL('./website-probe.mjs', import.meta.url)), root], { cwd: root, env, maxBuffer: 256 * 1024 * 1024 }))
    const { legal, ...rest } = probe
    out[`site-${site}.json`] = rest
    out[`legal-${site}.json`] = legal
  }
  return out
}

/** Every custom property with the block it stands in. The last value for one name in one block wins, as in CSS. */
function cssVariables(css) {
  const out = {}
  const stack = []
  let from = 0
  const text = css.replace(/\/\*[\s\S]*?\*\//g, '')
  for (let i = 0; i < text.length; i += 1) {
    if (text[i] === '{') { stack.push(text.slice(from, i).trim().replace(/\s+/g, ' ')); from = i + 1 }
    else if (text[i] === ';' || text[i] === '}') {
      const m = /^\s*(--[\w-]+)\s*:\s*([\s\S]+)$/.exec(text.slice(from, i))
      if (m) (out[stack.join(' / ')] ??= {})[m[1]] = m[2].trim().replace(/\s+/g, ' ')
      from = i + 1
      if (text[i] === '}') stack.pop()
    }
  }
  return out
}
