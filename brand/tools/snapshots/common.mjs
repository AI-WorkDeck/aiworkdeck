// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Helpers of the snapshot collectors. A collector is a function (ctx) => { 'file.json': object, 'file.txt': text }.
// ctx: { root, resolve(value, locale), resolveByText(text) }. Both replace brand tokens with the values of the default
// brand; resolveByText is for one text whose language is not known (Chinese or not decides the company name).
// Names starting with "strings" hold texts: { group: { path: text } }. Only texts that name the brand go into the
// golden files, so an ordinary wording change does not touch them. "strings-code" holds literals in program code; there
// only names, company, contact and brand copy count, because addresses and IDs move to other places and are recorded there.
import { createHash } from 'node:crypto'
import fs from 'node:fs'
import path from 'node:path'
import { pathToFileURL } from 'node:url'

export const readJson = (file) => JSON.parse(fs.readFileSync(file, 'utf8'))
export const sha = (data) => createHash('sha256').update(data).digest('hex')
export const list = (dir, re = /./) => (fs.existsSync(dir) ? fs.readdirSync(dir).filter((f) => re.test(f)).sort() : [])
export const importFile = (file) => import(pathToFileURL(file).href)

export function walk(dir, re) {
  if (!fs.existsSync(dir)) return []
  return fs.readdirSync(dir, { withFileTypes: true }).sort((a, b) => (a.name < b.name ? -1 : 1))
    .flatMap((e) => (e.name === 'node_modules' ? [] : e.isDirectory() ? walk(path.join(dir, e.name), re) : re.test(e.name) ? [path.join(dir, e.name)] : []))
}

/** Nested messages to { 'a.b.0': text }. A function is stored as its source. */
export function flatten(value, prefix = '', out = {}) {
  if (value !== null && typeof value === 'object') for (const [k, v] of Object.entries(value)) flatten(v, prefix ? `${prefix}.${k}` : k, out)
  else out[prefix] = typeof value === 'function' ? String(value) : value
  return out
}

/** String literals of JavaScript or Java source, comments left out, in order. */
export function literals(source) {
  const re = /\/\/[^\n]*|\/\*[\s\S]*?\*\/|"""([\s\S]*?)"""|"((?:[^"\\\n]|\\.)*)"|'((?:[^'\\\n]|\\.)*)'|`((?:[^`\\]|\\[\s\S])*)`/g
  return Array.from(source.matchAll(re), (m) => m.slice(1).find((x) => x !== undefined)).filter(Boolean)
}

// Texts, regular expressions and comments, in the order in which they start. A quote inside a regular expression starts no text.
const PIECES = /"""[\s\S]*?"""|"(?:[^"\\\n]|\\.)*"|'(?:[^'\\\n]|\\.)*'|`(?:[^`\\]|\\[\s\S])*`|\/\/[^\n]*|\/\*[\s\S]*?\*\/|(?<=(?:^|[(,=:;!&|?{}[\n]|\breturn|=>)[ \t]*)\/(?:[^/\\\n[]|\\.|\[(?:[^\]\\\n]|\\.)*\])+\/[a-z]*/g

/** Does the code of a file match? Comments are left out: they prove nothing. */
export function codeMatches(file, ...patterns) {
  if (!fs.existsSync(file)) return false
  const code = fs.readFileSync(file, 'utf8').replace(PIECES, (m) => (/^\/[/*]/.test(m) ? ' ' : m))
  return patterns.every((p) => p.test(code))
}

/** { file: { n: literal } } for every source file below dirs. */
export function literalStrings(ctx, dirs, re) {
  const out = {}
  for (const dir of dirs) {
    for (const file of walk(path.join(ctx.root, dir), re)) {
      const found = literals(fs.readFileSync(file, 'utf8')).map((t) => ctx.resolveByText(t.replace(/\\(['"])/g, '$1')))
      // The same text twice in a file counts once; its place does not matter.
      if (found.length) out[path.relative(ctx.root, file).split(path.sep).join('/')] = Object.fromEntries(found.map((t) => [sha(t).slice(0, 12), t]))
    }
  }
  return out
}
