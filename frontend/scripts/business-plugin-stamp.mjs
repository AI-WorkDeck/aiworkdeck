// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Business-plugin bundles (official-plugins/<id>/web) are built from shared frontend source
// (npm run build:plugins). A fix in frontend/src does not reach users until the bundle is rebuilt
// and the plugin version bumped (dev-board#2044: calendar 1.1.7 missed #1972's expectedUpdatedAt).
// The build stamps frontend/business-plugin-stamps/<id>.json with every source file Vite bundled, the
// locale files inlined into it, dependency versions from package-lock.json and the output hashes;
// checkBundle() recomputes them so CI fails when the source moved but the bundle did not.
import { createHash } from 'node:crypto'
import { existsSync, readFileSync, readdirSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { dirname, relative, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

export const BUSINESS_PLUGINS = ['search', 'voice', 'desensitize', 'litigation-visual', 'calendar', 'favorites', 'clipboard', 'insight']
export const REPO = resolve(dirname(fileURLToPath(import.meta.url)), '../..')
// Inputs every bundle depends on besides its module graph.
export const BUILD_FILES = ['frontend/vite.business-plugins.config.js', 'frontend/scripts/panel-messages.mjs', 'frontend/scripts/build-business-plugins.mjs', 'frontend/scripts/vue-shared-gate.mjs', 'frontend/scripts/check-vue-shared.cjs', 'frontend/scripts/patch-uni-compiler-shared.mjs']
// Kept outside official-plugins/<id> so plugin packaging does not ship it.
export const stampPath = id => resolve(REPO, 'frontend/business-plugin-stamps', id + '.json')
export const tmpInputsPath = id => resolve(tmpdir(), `awd-business-plugin-inputs-${id}-${process.env.AWD_BUILD_STAMP_RUN || 'manual'}.json`)

const sha = file => createHash('sha256').update(readFileSync(file)).digest('hex')
const posix = p => p.replace(/\\/g, '/')
const rel = file => posix(relative(REPO, file))
// Hash lists use sha256sum lines ("<hex>  <path>"): a JSON object of path -> hash reads as
// "api.js": "<hex>" to secret scanners (gitleaks generic-api-key).
const toLines = map => Object.keys(map).sort().map(k => `${map[k]}  ${k}`)
const fromLines = lines => Object.fromEntries((lines || []).map(l => [l.slice(66), l.slice(0, 64)]))

function lockVersions() {
  const lock = JSON.parse(readFileSync(resolve(REPO, 'frontend/package-lock.json'), 'utf8'))
  return key => lock.packages?.[key]?.version ?? null
}
// .../node_modules/a/node_modules/b/x.js -> package-lock.json key "node_modules/a/node_modules/b" and its
// installed directory (absolute, so a node_modules symlinked from another checkout is checked too).
const packageOf = file => {
  const p = posix(file)
  const at = p.indexOf('/node_modules/')
  if (at < 0) return null
  const m = p.slice(at + 1).match(/^((?:node_modules\/(?:@[^/]+\/)?[^/]+\/)*node_modules\/(?:@[^/]+\/)?[^/]+)\//)
  return m ? { key: m[1], dir: p.slice(0, at + 1) + m[1] } : null
}

/** Inputs of one build, from Vite module ids (+ extra source files read by the config). */
export function collectInputs(moduleIds, extraFiles = []) {
  const version = lockVersions()
  const sources = new Set(BUILD_FILES)
  const deps = {}
  for (const raw of [...moduleIds, ...extraFiles]) {
    if (!raw || raw.startsWith('\0')) continue
    const file = raw.split('?')[0]
    if (!file.startsWith('/') && !/^[A-Za-z]:[\\/]/.test(file)) continue
    const pkg = packageOf(file)
    if (pkg) {
      const { key, dir } = pkg
      if (!(key in deps)) {
        const installed = JSON.parse(readFileSync(resolve(dir, 'package.json'), 'utf8')).version
        // A bundle built from drifted node_modules is not reproducible from the lockfile (dev-board#2044).
        if (installed !== version(key)) throw new Error(`${key} ${installed} installed, package-lock.json has ${version(key)}: run npm ci in frontend/`)
        deps[key] = installed
      }
      continue
    }
    if (!existsSync(file)) continue
    const r = rel(file)
    if (!r.startsWith('..')) sources.add(r)
  }
  return {
    sources: toLines(Object.fromEntries([...sources].map(r => [r, sha(resolve(REPO, r))]))),
    deps: Object.fromEntries(Object.keys(deps).sort().map(k => [k, deps[k]])),
  }
}

export function hashOutputs(id) {
  const web = resolve(REPO, 'official-plugins', id, 'web')
  const out = {}
  const walk = dir => {
    for (const e of readdirSync(dir, { withFileTypes: true })) {
      const f = resolve(dir, e.name)
      if (e.isDirectory()) walk(f)
      else out[rel(f)] = sha(f)
    }
  }
  walk(web)
  return toLines(out)
}

/** Problems that make the committed bundle of `id` stale or unverifiable; empty = fresh. */
export function checkBundle(id) {
  const file = stampPath(id)
  if (!existsSync(file)) return [`${id}: no build stamp (rebuild with npm run build:plugins -- ${id})`]
  const stamp = JSON.parse(readFileSync(file, 'utf8'))
  const problems = []
  const sources = fromLines(stamp.sources)
  for (const [r, h] of Object.entries(sources)) {
    // Panels take the brand from the app they run in. A brand file here is left over from a merge, or makes the bundle differ per brand.
    if (r.startsWith('brand/')) problems.push(`${id}: stamp lists a brand file (rebuild with npm run build:plugins -- ${id}): ${r}`)
    const f = resolve(REPO, r)
    if (!existsSync(f)) problems.push(`${id}: source removed: ${r}`)
    else if (sha(f) !== h) problems.push(`${id}: source changed since the bundle was built: ${r}`)
  }
  for (const b of BUILD_FILES) if (!(b in sources)) problems.push(`${id}: stamp lacks build input ${b}`)
  const version = lockVersions()
  for (const [pkg, v] of Object.entries(stamp.deps || {})) {
    if (version(pkg) !== v) problems.push(`${id}: dependency ${pkg} ${v} -> ${version(pkg)} in package-lock.json`)
  }
  const now = fromLines(hashOutputs(id))
  const was = fromLines(stamp.outputs)
  for (const r of new Set([...Object.keys(now), ...Object.keys(was)])) {
    if (now[r] !== was[r]) problems.push(`${id}: committed bundle file differs from the stamped build: ${r}`)
  }
  return problems
}
