// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { execFileSync } from 'node:child_process'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { openContainer } from '../lib/archive.mjs'
import { codeMatches, flatten, literalStrings, readJson } from './common.mjs'

/** One real setting each; snapshot.mjs --self-test changes it and the comparison must notice. The first edit that fits is made. */
export const mutations = [
  { name: 'bundle id', edits: [['desktop/package.json', /"appId": "[^"]+"/, '"appId": "example.changed"'], ['desktop/electron-builder.config.cjs', /appId: [^,\n]+/, "appId: 'example.changed'"]] },
  { name: 'product name', edits: [['desktop/package.json', /"productName": "[^"]+"/, '"productName": "Changed"'], ['desktop/electron-builder.config.cjs', /productName: [^,\n]+/, "productName: 'Changed'"]] },
  { name: 'update feed', edits: [['desktop/main/services/update-service.js', /'https:\/\/www\.aiworkdeck\.com\/update\/desktop\/manifest\.json'/, "'https://changed.example/manifest.json'"], ['desktop/main/services/update-service.js', /= brand\.update\.manifestUrls\b/, "= { default: ['https://changed.example/manifest.json'] }"]] },
  { name: 'data folder', edits: [['desktop/main/awd-home.js', /(homeDir\(env\), )[^)]+\)/, "$1'.changed')"]] },
  { name: 'packaged data folder', edits: [['desktop/electron-builder.config.cjs', /(return )brand(\n)/, "$1{ ...brand, ids: { ...brand.ids, dataDirName: '.changed' } }$2"], ['desktop/electron-builder.config.cjs', /JSON\.stringify\(packagedBrand\(loaded\)/, "JSON.stringify({ ...packagedBrand(loaded), ids: { ...packagedBrand(loaded).ids, dataDirName: '.changed' } }"]] },
  { name: 'port', edits: [['desktop/main/services/backend-service.js', /DESKTOP_PORT_CHAIN = .+/, 'DESKTOP_PORT_CHAIN = [5269, 5369, 6169]']] },
  { name: 'Windows file type', edits: [['desktop/build/win/file-associations.nsh', /!define AWD_FILE_PROGID "[^"]+"/, '!define AWD_FILE_PROGID "example.changed"'], ['desktop/electron-builder.config.cjs', /AWD_FILE_PROGID: [^,\n]+/, "AWD_FILE_PROGID: 'example.changed'"]] },
]

export default async function collect(all) {
  const ctx = all.when(codeMatches(path.join(all.root, 'desktop/main/app-language.js'), /\bbrandText\(/, /require\(['"]\.\/brand['"]\)/))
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
      'nsis.json': nsisDefines(root, path.join(home, 'builder-out')),
    }
  } finally { fs.rmSync(home, { recursive: true, force: true }) }
}

/** The fixed texts of the Windows installer. */
function nsisDefines(root, buildOut) {
  const out = {}
  // The probe loaded the builder config, which wrote brand.nsh (ignored by git).
  const isolatedNsh = buildOut && path.join(buildOut, 'build/win/generated/brand.nsh')
  const files = [
    isolatedNsh && fs.existsSync(isolatedNsh) ? isolatedNsh : path.join(root, 'desktop/build/win/generated/brand.nsh'),
    path.join(root, 'desktop/build/installer.nsh'),
    path.join(root, 'desktop/build/win/file-associations.nsh'),
  ]
  for (const file of files) {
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
  // Version and release marker belong to the build, not to the brand
  const { version, awdReleaseBuild, ...pkg } = JSON.parse(asar.members.find((m) => m.name === 'package.json').data)
  const frameworks = path.join(contents, 'Frameworks')
  const helpers = Object.fromEntries(fs.readdirSync(frameworks).filter((f) => f.endsWith('.app')).sort().map((f) => [f, plist(path.join(frameworks, f, 'Contents/Info.plist')).CFBundleIdentifier]))
  // Released apps up to 0.97.2 have no brand.json: the missing block shows as a difference
  const brandFile = path.join(contents, 'Resources/brand.json')
  const { ids, update, keys, features } = fs.existsSync(brandFile) ? readJson(brandFile) : {}
  const brand = ids && { dataDir: ids.dataDirName, ports: ids.ports, manifestUrls: update.manifestUrls, publicKey: keys.update, buildProfile: features.buildProfile }
  return { 'packaged.json': { bundle: path.basename(app), info, 'package.json': pkg, helpers, ...(brand && { brand }) } }
}
