#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Finds values of the default brand that are written into source code. The count per file may go down, never up.
//
//   node brand/tools/check-source.mjs [--scope desktop,frontend]    all scopes of the repo by default
//   --list          print every place found
//   --lower         write smaller counts to the baseline
//   --record        write a baseline that does not exist yet
//   --write-forms   write brand/forms.json
//   --root <repo>   --baseline <file>  (website and mobile: default <repo>/brand-baseline.json)
//
// One line is left out with a comment "brand-ok: <reason>".

import { execFileSync } from 'node:child_process'
import fs from 'node:fs'
import path from 'node:path'
import { pathToFileURL } from 'node:url'
import { DEFAULT_BRAND_DIR, KIT_DIR, LOCALES, canonicalLocale, loadBrand } from './lib/brand.mjs'
import { createScanner, readAllowList } from './lib/scan.mjs'
import { detectRepo } from './snapshot.mjs'

const FOLDERS = { desktop: 'desktop/', frontend: 'frontend/', backend: 'backend/', 'office-addin': 'office-addin/', plugins: 'official-plugins/' }
const OK_COMMENT = /brand-ok:\s*(\S[^\n]*)/

export function scopeOf(file, repo = 'main') {
  if (repo !== 'main') return repo
  return Object.keys(FOLDERS).find((s) => file.startsWith(FOLDERS[s])) || 'repo-other'
}

/** Scans the tracked files. Returns { counts: {scope: {file: n}}, hits, exempt, sealed, forms, formErrors }. */
export function scanSource(root, scopes, { repo = detectRepo(root), files = tracked(root) } = {}) {
  const def = loadBrand({ dir: DEFAULT_BRAND_DIR, env: {} })
  const scanner = createScanner(def)
  const allow = readAllowList(path.join(KIT_DIR, 'allow/source-allow.json'))
  const out = { counts: Object.fromEntries(scopes.map((s) => [s, {}])), hits: [], exempt: [], sealed: [], forms: {}, formErrors: [], searched: Object.fromEntries(scopes.map((s) => [s, 0])) }
  const useForm = formFinder(def, out)
  for (const file of files) {
    if (allow.allowsPath(file)) continue
    const abs = path.join(root, file)
    const stat = fs.lstatSync(abs, { throwIfNoEntry: false })
    if (!stat?.isFile()) continue
    const buf = fs.readFileSync(abs)
    if (!buf.includes(0)) useForm(file, buf.toString('utf8'))
    const scope = scopeOf(file, repo)
    if (!scopes.includes(scope)) continue
    const { found, sealed } = scanner.scanFile(file, buf)
    out.searched[scope] += 1
    out.sealed.push(...sealed.filter((x) => !allow.allowsSealed(x.file)))
    for (const hit of found) {
      if (allow.allows(hit)) continue
      const comment = hit.line.length < 800 && OK_COMMENT.exec(hit.line)
      if (comment) { out.exempt.push({ ...hit, reason: comment[1].replace(/\s*(\*\/|--!?>).*$/, '') }); continue }
      out.hits.push(hit)
      out.counts[scope][file] = (out.counts[scope][file] || 0) + 1
    }
  }
  return out
}

const tracked = (root) => execFileSync('git', ['ls-files', '-z'], { cwd: root, maxBuffer: 256 * 1024 * 1024 }).toString('utf8').split('\0').filter(Boolean)

/** Collects the grammar forms in use: as a token, or still written out. */
function formFinder(def, out) {
  const { locales } = def.brand.name
  const known = Object.entries(locales).flatMap(([locale, v]) => Object.entries(v.forms || {}).map(([form, text]) => ({ locale, form, text })))
  const add = (locale, form) => { (out.forms[locale] ??= new Set()).add(form) }
  const written = known.map((k) => ({ ...k, re: new RegExp(`${k.text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&').replace(/'/g, "['’]")}(?!\\p{L})`, 'u') }))
  const codes = LOCALES.flatMap((l) => [l.code, l.website, l.mobile])
  return (file, text) => {
    for (const m of text.matchAll(/\[\[brand:([a-z]{2,8})\]\]/g)) {
      const owners = known.filter((k) => k.form === m[1]).map((k) => k.locale)
      const byPath = canonicalLocale(file.split(/[/._]/).reverse().find((p) => codes.includes(p)))
      const locale = owners.length > 1 ? byPath : byPath && !owners.includes(byPath) ? null : owners[0]
      if (locale && owners.includes(locale)) add(locale, m[1])
      else out.formErrors.push(`${file}: the default brand has no form "${m[1]}"${byPath ? ` for ${byPath}` : ''}`)
    }
    // A form that does not contain the name as such (AI-WorkDeck) also stands in addresses; only that language's files count.
    const fileLocale = canonicalLocale(file.split(/[/._]/).reverse().find((p) => codes.includes(p)))
    for (const w of written) if ((w.text.includes(def.brand.name.full) || w.locale === fileLocale) && w.re.test(text)) add(w.locale, w.form)
  }
}

const sorted = (obj) => Object.fromEntries(Object.keys(obj).sort().map((k) => [k, obj[k]]))
export const renderForms = (old, forms) => `${JSON.stringify({ _note: old._note, forms: sorted(Object.fromEntries(Object.entries(forms).map(([l, f]) => [l, [...f].sort()]))), usedElsewhere: old.usedElsewhere || {} }, null, 2).replace(/\[\n\s+([^\]]*?)\n\s+\]/g, (m, body) => `[${body.replace(/\n\s+/g, ' ')}]`)}\n`

/** Compares counts with a baseline. No baseline means that every file must have zero. */
export function compareCounts(now, baseline = {}) {
  const names = [...new Set([...Object.keys(now), ...Object.keys(baseline)])].sort()
  const row = (f) => ({ file: f, now: now[f] || 0, allowed: baseline[f] || 0 })
  return { more: names.map(row).filter((r) => r.now > r.allowed), fewer: names.map(row).filter((r) => r.now < r.allowed) }
}

function main() {
  const args = process.argv.slice(2)
  const value = (name) => { const i = args.indexOf(name); if (i < 0) return null; const v = args[i + 1]; if (!v || v.startsWith('--')) throw new Error(`${name} needs a value`); args.splice(i, 2); return v }
  const [scopeArg, rootArg, baselineArg] = ['--scope', '--root', '--baseline'].map(value)
  const flags = new Set(args)
  for (const a of args) if (!['--list', '--lower', '--record', '--write-forms'].includes(a)) { console.error(`unknown option ${a}; see the first lines of this file`); process.exit(2) }

  const root = path.resolve(rootArg || execFileSync('git', ['rev-parse', '--show-toplevel'], { encoding: 'utf8' }).trim())
  const repo = detectRepo(root)
  const known = repo === 'main' ? [...Object.keys(FOLDERS), 'repo-other'] : [repo]
  const scopes = scopeArg ? scopeArg.split(',') : known
  for (const s of scopes) if (!known.includes(s)) throw new Error(`unknown scope "${s}"; this repo has ${known.join(', ')}`)
  const result = scanSource(root, scopes, { repo })
  let failed = false
  const fail = (text) => { failed = true; console.error(`FAIL  ${text}`) }

  for (const scope of scopes) {
    const file = baselineArg ? path.resolve(baselineArg) : repo === 'main' ? path.join(KIT_DIR, 'baseline', `${scope}.json`) : path.join(root, 'brand-baseline.json')
    const exists = fs.existsSync(file)
    const baseline = exists ? JSON.parse(fs.readFileSync(file, 'utf8')).files : {}
    const now = result.counts[scope]
    const write = (files) => fs.writeFileSync(file, `${JSON.stringify({ _note: 'Values of the default brand still written into source, per file. Only check-source.mjs --lower changes this file; delete it when it is empty.', files: sorted(files) }, null, 1)}\n`)
    if (flags.has('--record')) {
      if (exists) throw new Error(`${file} exists; --lower writes smaller counts`)
      write(now)
    }
    const { more, fewer } = flags.has('--record') ? { more: [], fewer: [] } : compareCounts(now, baseline)
    for (const r of more) {
      fail(`${r.file}: ${r.now} value(s) of the default brand, ${r.allowed} allowed`)
      for (const h of result.hits.filter((x) => x.file.split('!/')[0] === r.file).slice(0, 5)) console.error(`        ${h.text}   (${h.key} in brand/aiworkdeck)`)
    }
    if (flags.has('--lower') && fewer.length) write(Object.fromEntries(Object.entries(baseline).map(([f, n]) => [f, Math.min(n, now[f] || 0)]).filter(([, n]) => n)))
    const total = Object.values(now).reduce((a, b) => a + b, 0)
    if (!result.searched[scope]) fail(`${scope}: no file was searched`)
    console.log(`${scope}: ${result.searched[scope]} files searched, ${total} value(s) in ${Object.keys(now).length} file(s)${fewer.length ? `; ${fewer.length} file(s) are below the baseline${flags.has('--lower') ? ', written' : ', run --lower'}` : ''}`)
  }
  for (const s of result.sealed) fail(`${s.file}: cannot be searched (${s.kind})`)

  const formsFile = path.join(KIT_DIR, 'forms.json')
  const forms = JSON.parse(fs.readFileSync(formsFile, 'utf8'))
  for (const e of new Set(result.formErrors)) fail(e)
  if (repo === 'main') {
    if (flags.has('--write-forms')) fs.writeFileSync(formsFile, renderForms(forms, result.forms))
    else if (renderForms(forms, result.forms) !== fs.readFileSync(formsFile, 'utf8')) fail('brand/forms.json does not list the forms in use; run --write-forms')
  } else {
    for (const [l, used] of Object.entries(result.forms)) for (const f of used) if (!forms.forms[l]?.includes(f) && !forms.usedElsewhere?.[repo]?.[l]?.includes(f)) fail(`form ${l}.${f} is not in brand/forms.json; add it under usedElsewhere.${repo} in the main repo`)
  }

  if (flags.has('--list')) for (const h of result.hits) console.log(`  ${h.file}: ${h.text}   (${h.key})`)
  if (result.exempt.length) console.log(`left out by brand-ok comments:\n${result.exempt.map((e) => `  ${e.file}: ${e.text} (${e.reason})`).join('\n')}`)
  if (failed) {
    console.error('Use a token such as [[brand]] or read the value from the brand folder: brand/README.md')
    process.exit(1)
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(fs.realpathSync(process.argv[1])).href) main()
