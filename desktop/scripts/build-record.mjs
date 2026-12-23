#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Writes build-<platform>.json next to the results of build-app.sh: what was built, read from the finished app itself.
// make-update-feed.mjs makes a feed only from two records that belong together.
//   node desktop/scripts/build-record.mjs <release folder> <mac-arm64|win-x64>     (LOWA_BASE_URL: the editor engine)
import { execFileSync } from 'node:child_process'
import crypto from 'node:crypto'
import fs from 'node:fs'
import { createRequire } from 'node:module'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const asar = createRequire(import.meta.url)('@electron/asar')
const sha256 = (data) => crypto.createHash('sha256').update(data).digest('hex')

export function buildRecord(dir, platform, { engine = '', commit = 'unknown' } = {}) {
  const mac = platform === 'mac-arm64'
  const names = fs.readdirSync(dir)
  const app = mac ? fs.readdirSync(path.join(dir, 'mac-arm64')).filter((n) => n.endsWith('.app')) : ['win-unpacked']
  if (app.length !== 1) throw new Error(`Expected one app in ${dir}/mac-arm64, found ${app.length}`)
  const resources = mac ? path.join(dir, 'mac-arm64', app[0], 'Contents/Resources') : path.join(dir, 'win-unpacked/resources')
  const archive = path.join(resources, 'app.asar')
  const pkg = JSON.parse(asar.extractFile(archive, 'package.json').toString())
  const brandText = JSON.stringify(JSON.parse(fs.readFileSync(path.join(resources, 'brand.json'), 'utf8'))).replaceAll('\\r\\n', '\\n')
  const brand = JSON.parse(brandText)

  // What an update inside the installed app cannot carry: the shell, the brand in it, skills, libraries, the engine
  const { version, ...rest } = pkg
  const shell = [['package.json', JSON.stringify(rest)], ['brand.json', brandText], ['engine', engine]]
  for (const file of asar.listPackage(archive).map((f) => f.replace(/^[\\/]/, '')).sort()) {
    if (file !== 'package.json' && !('files' in asar.statFile(archive, file))) shell.push([file.replaceAll('\\', '/'), sha256(asar.extractFile(archive, file))])
  }
  const walk = (folder) => (fs.existsSync(folder) ? fs.readdirSync(folder, { recursive: true, withFileTypes: true }).filter((e) => e.isFile()).map((e) => path.join(e.parentPath, e.name)).sort() : [])
  for (const file of walk(path.join(resources, 'skills'))) shell.push([path.relative(resources, file).replaceAll('\\', '/'), sha256(fs.readFileSync(file))])
  for (const file of walk(path.join(resources, 'backend/lib'))) shell.push([path.basename(file), '']) // signing changes the bytes, the name holds the version

  const suffix = mac ? `${version}-arm64.dmg` : `${version}.exe`
  const installer = names.filter((n) => n.endsWith(suffix) && /[ -]$/.test(n.slice(0, -suffix.length)))
  const described = (name) => ({ name, sha256: sha256(fs.readFileSync(path.join(dir, name))) })
  return {
    platform, version, brand: brand.id, profile: brand.features.buildProfile, release: String(pkg.awdReleaseBuild) === 'true', commit,
    brandContent: sha256(brandText), engine, shell: sha256(JSON.stringify(shell)),
    installer: installer.length === 1 ? described(installer[0]) : null, // none with --dir
    parts: described('update-parts.tar.gz'),
  }
}

if (process.argv[1] && fs.realpathSync(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const [dir, platform] = process.argv.slice(2)
  let commit
  try { commit = execFileSync('git', ['rev-parse', 'HEAD'], { encoding: 'utf8' }).trim() } catch { /* a source archive */ }
  const record = buildRecord(dir, platform, { engine: process.env.LOWA_BASE_URL, commit })
  fs.writeFileSync(path.join(dir, `build-${platform}.json`), `${JSON.stringify(record, null, 2)}\n`)
  console.log(`${record.brand} ${record.version} (${record.profile}, ${record.release ? 'release' : 'development'} build)`)
}
