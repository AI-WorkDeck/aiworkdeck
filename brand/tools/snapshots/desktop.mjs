// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { execFileSync } from 'node:child_process'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { openContainer } from '../lib/archive.mjs'
import { flatten, literalStrings, readJson } from './common.mjs'

export default async function collect(ctx) {
  const { root, resolve } = ctx
  const home = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-snapshot-'))
  try {
    // The main process modules run in their own Node with a stand-in for Electron and a clean environment.
    const env = { PATH: process.env.PATH, HOME: home, TMPDIR: os.tmpdir(), ...(process.env.SystemRoot ? { SystemRoot: process.env.SystemRoot } : {}) }
    const probe = JSON.parse(execFileSync(process.execPath, [fileURLToPath(new URL('./desktop-probe.cjs', import.meta.url)), root, home], { env, maxBuffer: 64 * 1024 * 1024 }))
    const { strings, ...rest } = probe
    const notices = flatten(Object.fromEntries(Object.entries(readJson(path.join(root, 'desktop/main/legal-notices.json'))).map(([k, byLocale]) => [k, Object.fromEntries(Object.entries(byLocale).map(([l, text]) => [l, resolve(text, l)]))])))
    return {
      'strings.json': { ...strings, 'legal-notices.json': notices },
      'strings-code.json': literalStrings(ctx, ['desktop/main', 'desktop/preload'], /\.js$/),
      'app.json': rest,
      'nsis.json': nsisDefines(root),
    }
  } finally { fs.rmSync(home, { recursive: true, force: true }) }
}

/** The fixed texts of the Windows installer. */
function nsisDefines(root) {
  const out = {}
  // The probe loaded the builder config, which wrote brand.nsh (ignored by git).
  for (const rel of ['desktop/build/win/generated/brand.nsh', 'desktop/build/installer.nsh', 'desktop/build/win/file-associations.nsh']) {
    const file = path.join(root, rel)
    if (!fs.existsSync(file)) continue // trees from before the brand folder (--against)
    for (const m of fs.readFileSync(file, 'utf8').matchAll(/^\s*!define (AWD_\w+) "([^"]*)"/gm)) out[m[1]] = m[2].replaceAll('${AWD_BRAND_NAME}', out.AWD_BRAND_NAME)
  }
  delete out.AWD_BRAND_NAME // only a helper for the values above
  return out
}

/** What a packaged macOS app says about itself: snapshot.mjs --packaged <path to the .app>. */
export function collectPackaged(app) {
  const contents = path.join(app, 'Contents')
  const plist = (file) => JSON.parse(execFileSync('plutil', ['-convert', 'json', '-o', '-', file]))
  const info = plist(path.join(contents, 'Info.plist'))
  for (const k of ['CFBundleVersion', 'CFBundleShortVersionString', 'ElectronAsarIntegrity', ...Object.keys(info).filter((k) => /^(DT|BuildMachine)/.test(k))]) delete info[k]
  const asar = openContainer('app.asar', fs.readFileSync(path.join(contents, 'Resources/app.asar')))
  const { version, ...pkg } = JSON.parse(asar.members.find((m) => m.name === 'package.json').data)
  const frameworks = path.join(contents, 'Frameworks')
  const helpers = Object.fromEntries(fs.readdirSync(frameworks).filter((f) => f.endsWith('.app')).sort().map((f) => [f, plist(path.join(frameworks, f, 'Contents/Info.plist')).CFBundleIdentifier]))
  return { 'packaged.json': { bundle: path.basename(app), info, 'package.json': pkg, helpers } }
}
