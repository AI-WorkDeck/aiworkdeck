// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// For aiworkdeck-website. Needs its checkout, not its node_modules.
import { execFileSync } from 'node:child_process'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { flatten } from './common.mjs'

/** One real setting each; snapshot.mjs --self-test changes it and the comparison must notice. The first edit that fits is made. */
export const mutations = [
  { name: 'website origin', edits: [['lib/site-config.ts', /  origin: 'https:\/\/www\.aiworkdeck\.com'/, "  origin: 'https://changed.example'"], ['lib/site-config.ts', /    origin: site\.web\.origin/, "    origin: 'https://changed.example'"]] },
  { name: 'backend host', edits: [['lib/site-config.ts', /  addinOrigin: [^,\n;]+,/, "  addinOrigin: 'https://changed.example',"]] },
  { name: 'colour', edits: [['app/globals.css', /--king-gold: #D7C5A1/, '--king-gold: #FF0000']] },
  { name: 'phone privacy text', edits: [['brand-assets/legal/cn/mobile-privacy.en.json', /"title": ?"[^"]+"/, '"title":"Changed"'], ['content/legal/mobile-privacy.ts', /'Photo library: /, "'Changed: "]] },
  { name: 'name in the generated file', edits: [['lib/brand-tokens.generated.json', /"brand": ?"AI WorkDeck"/, '"brand":"Changed"'], ['dictionaries/zh.json', /AI WorkDeck/, 'Changed']] },
  { name: 'text', edits: [['dictionaries/en.json', /AI WorkDeck|\[\[brand\]\]/, 'Changed']] },
]

/**
 * All texts of the mainland site, and for the international site those that differ; null where it lacks one. Before the
 * brand folder both sites had the same texts, so a site token in the wrong place, or a text left out, shows up here.
 */
export function textsOfSites({ cn, intl }) {
  const differs = {}
  for (const locale of new Set([...Object.keys(cn), ...Object.keys(intl)])) {
    const [a, b] = [cn[locale] || {}, intl[locale] || {}]
    for (const k of new Set([...Object.keys(a), ...Object.keys(b)])) if (a[k] !== b[k]) (differs[locale] ??= {})[k] = b[k] ?? null
  }
  return { strings: cn, differs }
}

export default async function collect({ root }) {
  const out = { 'css.json': cssVariables([fs.readFileSync(path.join(root, 'app/globals.css'), 'utf8'), ...['app/brand.generated.css'].map((f) => path.join(root, f)).filter(fs.existsSync).map((f) => fs.readFileSync(f, 'utf8'))].join('\n')) }
  const texts = {}
  for (const site of ['cn', 'intl']) {
    const env = { PATH: process.env.PATH, NEXT_PUBLIC_AWD_SITE: site, NODE_ENV: 'production', NODE_NO_WARNINGS: '1' }
    const probe = JSON.parse(execFileSync(process.execPath, [fileURLToPath(new URL('./website-probe.mjs', import.meta.url)), root], { cwd: root, env, maxBuffer: 256 * 1024 * 1024 }))
    const { legal, dictionaries, ...rest } = probe
    texts[site] = Object.fromEntries(Object.entries(dictionaries).map(([locale, d]) => [locale, flatten(d)]))
    out[`site-${site}.json`] = rest
    out[`legal-${site}.json`] = legal
  }
  const { strings, differs } = textsOfSites(texts)
  return { 'strings.json': strings, ...out, 'texts-only-intl.json': differs }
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
