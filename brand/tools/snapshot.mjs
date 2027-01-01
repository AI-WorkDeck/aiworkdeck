#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Proves that the default brand still gives today's product. See brand/README.md, "Snapshots".
//
//   node brand/tools/snapshot.mjs --compare               compare with brand/fixtures/golden (what CI runs)
//   node brand/tools/snapshot.mjs --record                write the golden files again; the PR says why
//   node brand/tools/snapshot.mjs --against <git ref>     compare every text and value with another commit
//   node brand/tools/snapshot.mjs --self-test             change one real setting at a time in a copy; each must be noticed
//   options: --scope desktop,frontend   --root <repo>   --golden <folder>   --packaged <path to the built .app>

import { execFile, execFileSync } from 'node:child_process'
import fs from 'node:fs'
import * as nodeModule from 'node:module'
import os from 'node:os'
import path from 'node:path'
import { pathToFileURL } from 'node:url'
import { DEFAULT_BRAND_DIR, KIT_DIR, canonicalLocale, listTokens, loadBrand, resolveDeep, tokenValues } from './lib/brand.mjs'
import { blankHeaders, createScanner } from './lib/scan.mjs'

const { registerHooks } = nodeModule
const REPO_SCOPES = {
  main: ['backend', 'desktop', 'frontend', 'office-addin', 'plugins'],
  website: ['website'],
  mobile: ['mobile'],
}

export function detectRepo(root) {
  if (fs.existsSync(path.join(root, 'official-plugins'))) return 'main'
  if (fs.existsSync(path.join(root, 'contract/tools/gen.mjs'))) return 'mobile'
  if (fs.existsSync(path.join(root, 'lib/site-config.ts'))) return 'website'
  throw new Error(`${root} is none of the three repos`)
}

/** The default brand that a tree itself is built with; a tree from before the brand folder is read with this kit's. */
export function defaultBrandOf(root) {
  const own = ['brand/aiworkdeck', '.brand-kit/brand/aiworkdeck'].map((d) => path.join(root, d)).find((d) => fs.existsSync(path.join(d, 'brand.json')))
  if (!own && fs.existsSync(path.join(root, 'brand-kit.lock'))) throw new Error(`${root} pins a brand kit that is not there; run its scripts/fetch-brand-kit.mjs first`)
  return own || DEFAULT_BRAND_DIR
}

const GOLDEN = path.join(KIT_DIR, 'fixtures/golden')

/** { scope: { file: object or text } }. A collector takes from the golden folder only the time at which it reads the program. */
export async function collect(root, scopes, golden = GOLDEN) {
  const brand = loadBrand({ dir: defaultBrandOf(root), env: {} })
  // Every table knows the grammar forms of all languages, because one source file can hold texts in several.
  const forms = Object.fromEntries(Object.values(brand.brand.name.locales).flatMap((l) => Object.entries(l.forms || {}).map(([f, text]) => [`brand:${f}`, text])))
  const tables = new Map()
  const table = (locale) => {
    const code = canonicalLocale(locale) || 'en-US'
    if (!tables.has(code)) tables.set(code, { ...forms, ...tokenValues(brand, code) })
    return tables.get(code)
  }
  const isChinese = (text) => /\p{Script=Han}/u.test(text) && !/[\p{Script=Hiragana}\p{Script=Katakana}\p{Script=Hangul}]/u.test(text)
  const out = {}
  for (const scope of scopes) {
    const { default: collector } = await import(`./snapshots/${scope}.mjs`)
    const resolving = { resolve: (value, locale) => resolveDeep(value, table(locale)), resolveByText: (text) => resolveDeep(text, table(isChinese(text) ? 'zh-CN' : 'en-US')) }
    const literal = { resolve: (value) => value, resolveByText: (text) => text }
    const ctx = { root, golden, brand, ...resolving }
    // A collector that cannot run the program's own replacement says whether the program has one.
    out[scope] = await collector({ ...ctx, when: (programReplacesTokens) => ({ ...ctx, ...(programReplacesTokens ? resolving : literal) }) })
  }
  return out
}

/** Keeps the texts that name the brand; the golden files hold only those. */
export function brandTexts(snapshot) {
  const { scanText } = createScanner(loadBrand({ dir: DEFAULT_BRAND_DIR, env: {} }))
  const keep = (group, file) => Object.fromEntries(Object.entries(group).filter(([, t]) => typeof t === 'string' && (listTokens(t).length || scanText(blankHeaders(t)).some((h) => file !== 'strings-code.json' || /^(name|company|contact|copy)\./.test(h.key)))))
  const isTexts = (file) => file.startsWith('strings')
  return Object.fromEntries(Object.entries(snapshot).map(([scope, files]) => [scope, Object.fromEntries(Object.entries(files).map(([file, data]) => [file, !isTexts(file) ? data
    : Object.fromEntries(Object.entries(data).map(([g, texts]) => [g, keep(texts, file)]).filter(([, t]) => Object.keys(t).length))]))]))
}

/** Tokens that nothing replaced, anywhere in what was collected, also in texts that are new. */
export function rawTokens(snapshot) {
  const out = []
  for (const [scope, files] of Object.entries(snapshot)) for (const [file, data] of Object.entries(files)) for (const [at, text] of flat(data)) if (listTokens(text).length) out.push(`${scope}/${file} ${at}: ${text.slice(0, 200)}`)
  return out
}

const count = (snapshot, scope) => Object.values(snapshot[scope] || {}).reduce((n, data) => n + (data !== null && typeof data === 'object' && !Object.keys(data).length ? 0 : flat(data).size), 0)

const sortKeys = (v) => (Array.isArray(v) ? v.map(sortKeys) : v !== null && typeof v === 'object' ? Object.fromEntries(Object.keys(v).sort().map((k) => [k, sortKeys(v[k])])) : v)
export const render = (data) => (typeof data === 'string' ? data : `${JSON.stringify(sortKeys(data), null, 1)}\n`)

function flat(data, prefix = '', out = new Map()) {
  if (typeof data === 'string' && !prefix) data.split('\n').forEach((l, i) => out.set(`line ${i + 1}`, l))
  else if (data !== null && typeof data === 'object' && Object.keys(data).length) for (const [k, v] of Object.entries(data)) flat(v, prefix ? `${prefix} > ${k}` : k, out)
  else out.set(prefix || '(empty)', JSON.stringify(data))
  return out
}

/** The two values, long ones cut to the part where they differ. */
function excerpt(a = '(nothing)', b = '(nothing)') {
  let i = 0
  while (i < a.length && a[i] === b[i]) i += 1
  const from = Math.max(0, i - 80)
  return [a, b].map((t) => (t.length <= 300 ? t : `${from ? '...' : ''}${t.slice(from, from + 280)}${t.length > from + 280 ? '...' : ''}`))
}

/** Differences as { text, added }. An added text is not a change of the existing product. */
export function diff(before, after) {
  const out = []
  for (const scope of new Set([...Object.keys(before), ...Object.keys(after)])) {
    for (const file of new Set([...Object.keys(before[scope] || {}), ...Object.keys(after[scope] || {})])) {
      const at = `${scope}/${file}`
      const [a, b] = [before, after].map((s) => s[scope]?.[file])
      if (a === undefined || b === undefined) { out.push({ text: `${at}: ${a === undefined ? 'is new' : 'is gone'}`, added: false }); continue }
      const [x, y] = [flat(a), flat(b)]
      for (const k of new Set([...x.keys(), ...y.keys()])) {
        if (x.get(k) === y.get(k)) continue
        const added = !x.has(k)
        const [was, is] = excerpt(x.get(k), y.get(k))
        out.push({ text: `${at} ${k}\n      before: ${was}\n      after:  ${is}`, added: added && file.startsWith('strings') })
      }
    }
  }
  return out
}

export function readGolden(dir, scopes) {
  const out = {}
  for (const [file, by] of RECORDED_ELSEWHERE) if (scopes.includes(file.split('/')[0]) && !fs.existsSync(path.join(dir, file))) throw new Error(`golden file ${file}: is missing; it is recorded by ${by}`)
  for (const scope of scopes) {
    out[scope] = {}
    for (const file of fs.existsSync(path.join(dir, scope)) ? fs.readdirSync(path.join(dir, scope)).sort() : []) {
      if (RECORDED_ELSEWHERE.has(`${scope}/${file}`)) continue
      const text = fs.readFileSync(path.join(dir, scope, file), 'utf8')
      out[scope][file] = file.endsWith('.json') ? JSON.parse(text) : text
    }
  }
  return out
}
const RECORDED_ELSEWHERE = new Map([['backend/properties.json', 'BrandSnapshotTest (mvn)'], ['desktop/packaged.json', '--packaged']])

/** An old revision of the website or the phone apps needs the brand kit that it pins, and what it makes from it. */
function prepareTree(tree, root) {
  const lock = path.join(tree, 'brand-kit.lock')
  if (!fs.existsSync(lock)) return
  const { AWD_BRAND_DIR, ...env } = process.env
  const run = (...args) => execFileSync(process.execPath, args, { cwd: tree, env, stdio: ['ignore', 'ignore', 'inherit'] })
  const same = fs.existsSync(path.join(root, 'brand-kit.lock')) && fs.readFileSync(lock, 'utf8') === fs.readFileSync(path.join(root, 'brand-kit.lock'), 'utf8')
  if (same && fs.existsSync(path.join(root, '.brand-kit'))) fs.cpSync(path.join(root, '.brand-kit'), path.join(tree, '.brand-kit'), { recursive: true })
  else run('scripts/fetch-brand-kit.mjs')
  if (detectRepo(tree) === 'website') run('scripts/brand.mjs')
}

/** Shows that the comparison sees real changes: it breaks one setting at a time in a copy of the repo. */
async function selfTest(root, scopes, golden) {
  const tmp = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'awd-self-test-')))
  let failed = false
  try {
    const git = (...args) => execFileSync('git', ['ls-files', '-z', ...args], { cwd: root, maxBuffer: 256 * 1024 * 1024 }).toString('utf8').split('\0').filter(Boolean)
    // Ignored files that a collector needs: the brand kit, and what the website makes from it. Never .env files.
    const needed = { main: null, website: /brand|generated/i, mobile: /^\.brand-kit\// }[detectRepo(root)]
    const ignored = needed ? git('-o', '-i', '--exclude-standard', '--', '.', ':(exclude,glob)**/node_modules/**', ':(exclude,glob)**/.next*/**', ':(exclude,glob)**/build/**').filter((f) => !/(^|\/)\.env/.test(f) && needed.test(f)) : []
    for (const f of [...git('-co', '--exclude-standard'), ...ignored]) {
      if (!fs.lstatSync(path.join(root, f), { throwIfNoEntry: false })?.isFile()) continue
      fs.mkdirSync(path.dirname(path.join(tmp, f)), { recursive: true })
      fs.copyFileSync(path.join(root, f), path.join(tmp, f), fs.constants.COPYFILE_FICLONE)
    }
    // electron-builder.config.cjs loads a package, so the copy needs the installed ones as well.
    const packages = path.join(root, 'desktop/node_modules')
    if (fs.existsSync(packages)) fs.symlinkSync(packages, path.join(tmp, 'desktop/node_modules'), 'junction')
    const compare = (scope) => new Promise((resolve) => {
      execFile(process.execPath, ['--no-warnings', path.join(KIT_DIR, 'tools/snapshot.mjs'), '--compare', '--scope', scope, '--root', tmp, '--golden', golden], { maxBuffer: 64 * 1024 * 1024 }, (error, stdout, stderr) => resolve({ ok: !error, differs: /^DIFF /m.test(stderr), text: stderr }))
    })
    for (const scope of scopes) {
      const { mutations, prepare = () => {} } = await import(`./snapshots/${scope}.mjs`)
      if (fs.existsSync(path.join(tmp, '.brand-kit'))) prepare(tmp, '.brand-kit/')
      const control = await compare(scope)
      if (!control.ok) { failed = true; console.error(`FAIL  ${scope}: the unchanged copy already differs, so nothing can be shown:\n${control.text.slice(0, 1500)}`); continue }
      for (const { name, edits } of mutations) {
        const edit = edits.find(([file, find]) => fs.existsSync(path.join(tmp, file)) && find.test(fs.readFileSync(path.join(tmp, file), 'utf8')))
        if (!edit) { failed = true; console.error(`FAIL  ${scope}: ${name}: the setting has moved; add its new place to "mutations" in brand/tools/snapshots/${scope}.mjs`); continue }
        const [file, find, replacement] = edit
        const before = fs.readFileSync(path.join(tmp, file), 'utf8')
        fs.writeFileSync(path.join(tmp, file), before.replace(find, replacement))
        prepare(tmp, file)
        const { differs, text } = await compare(scope)
        fs.writeFileSync(path.join(tmp, file), before)
        prepare(tmp, file)
        if (differs) console.log(`ok    ${scope}: a changed ${name} is noticed (${file})`)
        else { failed = true; console.error(`FAIL  ${scope}: a changed ${name} in ${file} is NOT noticed${text ? `; the comparison stopped with: ${text.slice(0, 500)}` : ''}`) }
      }
    }
  } finally { fs.rmSync(tmp, { recursive: true, force: true }) }
  if (failed) process.exit(1)
}

async function main() {
  if (typeof registerHooks !== 'function') { console.error(`snapshot.mjs needs Node.js 22.15 or newer, this is ${process.version}`); process.exit(2) }
  const args = process.argv.slice(2)
  const value = (name) => { const i = args.indexOf(name); if (i < 0) return null; const v = args[i + 1]; if (!v || v.startsWith('--')) throw new Error(`${name} needs a value`); args.splice(i, 2); return v }
  const [scopeArg, rootArg, goldenArg, against, packaged] = ['--scope', '--root', '--golden', '--against', '--packaged'].map(value)
  const mode = against ? '--against' : args.shift()
  if (args.length || !['--compare', '--record', '--against', '--self-test'].includes(mode)) {
    console.error('usage: node brand/tools/snapshot.mjs --compare | --record | --self-test | --against <ref>  [--scope a,b] [--root dir] [--golden dir] [--packaged app]')
    process.exit(2)
  }
  const root = path.resolve(rootArg || execFileSync('git', ['rev-parse', '--show-toplevel'], { encoding: 'utf8' }).trim())
  const golden = path.resolve(goldenArg || GOLDEN)
  const known = REPO_SCOPES[detectRepo(root)]
  const scopes = packaged ? ['desktop'] : scopeArg ? scopeArg.split(',') : known
  for (const s of scopes) if (!known.includes(s)) throw new Error(`unknown scope "${s}"; this repo has ${known.join(', ')}`)

  if (mode === '--self-test') { await selfTest(root, scopes, golden); return }

  let now
  if (packaged) now = { desktop: (await import('./snapshots/desktop.mjs')).collectPackaged(path.resolve(packaged)) }
  else now = await collect(root, scopes, golden)

  const raw = rawTokens(now)
  for (const r of raw.slice(0, 50)) console.error(`RAW   ${r}`)
  if (raw.length) {
    console.error(`${raw.length} text(s) hold a token that the program does not replace; a user would see it as it stands.`)
    if (mode === '--record') { console.error('Nothing was recorded.'); process.exit(1) }
  }
  if (mode === '--record') {
    if (!packaged) now = brandTexts(now)
    for (const [scope, files] of Object.entries(now)) {
      fs.mkdirSync(path.join(golden, scope), { recursive: true })
      if (!packaged) for (const f of fs.readdirSync(path.join(golden, scope))) if (!files[f] && !RECORDED_ELSEWHERE.has(`${scope}/${f}`)) fs.rmSync(path.join(golden, scope, f))
      for (const [file, data] of Object.entries(files)) fs.writeFileSync(path.join(golden, scope, file), render(data))
      console.log(`recorded ${scope}: ${Object.keys(files).join(', ')}`)
    }
    return
  }

  let before
  if (against) {
    const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-against-'))
    const tree = path.join(tmp, 'tree')
    execFileSync('git', ['worktree', 'add', '--detach', '--quiet', tree, against], { cwd: root, stdio: 'inherit' })
    try { prepareTree(tree, root); before = await collect(tree, scopes, golden) } finally { execFileSync('git', ['worktree', 'remove', '--force', tree], { cwd: root }); fs.rmSync(tmp, { recursive: true, force: true }) }
  } else if (packaged) {
    before = { desktop: { 'packaged.json': JSON.parse(fs.readFileSync(path.join(golden, 'desktop/packaged.json'), 'utf8')) } }
  } else {
    now = JSON.parse(JSON.stringify(brandTexts(now)))
    before = readGolden(golden, scopes)
  }
  let empty = false
  for (const s of scopes) if (!count(before, s) || !count(now, s)) { empty = true; console.error(`${s}: nothing was compared; ${count(before, s) ? 'the program gave nothing' : 'there is nothing recorded'}`) }
  const looked = scopes.reduce((n, s) => n + count(now, s), 0)
  const all = diff(before, now)
  const changed = all.filter((d) => !d.added)
  const added = all.length - changed.length
  for (const d of changed.slice(0, 200)) console.error(`DIFF  ${d.text}`)
  if (changed.length > 200) console.error(`... and ${changed.length - 200} more`)
  console.log(`${scopes.join(', ')}: ${looked.toLocaleString('en-US')} texts and values compared, ${changed.length} difference(s) ${against ? `from ${against}` : 'from the golden files'}${added ? `, ${added} new text(s)` : ''}`)
  if (changed.length) {
    if (!against) console.error('The default brand must not change by accident. If a change is meant, run "node brand/tools/snapshot.mjs --record" and give the reason in the PR.')
  }
  if (changed.length || raw.length || empty) process.exit(1)
}

if (process.argv[1] && import.meta.url === pathToFileURL(fs.realpathSync(process.argv[1])).href) await main()
