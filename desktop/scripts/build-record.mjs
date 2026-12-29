#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Writes build-<platform>.json next to the results of build-app.sh: from what the app was built, what an update inside
// it cannot carry, and the result files. make-update-feed.mjs makes a feed only from records that agree.
//   node desktop/scripts/build-record.mjs --source                                  the commit; fails when there is none
//   node desktop/scripts/build-record.mjs <release folder> <mac-arm64|win-x64> <commit or "">
//                                                                       (LOWA_BASE_URL: where the editor engine came from)
import { execFileSync } from 'node:child_process'
import crypto from 'node:crypto'
import fs from 'node:fs'
import { createRequire } from 'node:module'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { openContainer } from '../../brand/tools/lib/archive.mjs'

const require = createRequire(import.meta.url)
const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..')
const sha256 = (data) => crypto.createHash('sha256').update(data).digest('hex')
const posix = (file) => file.split(path.sep).join('/')
const filesOf = (dir) => fs.readdirSync(dir, { recursive: true, withFileTypes: true }).filter((e) => e.isFile()).map((e) => path.join(e.parentPath, e.name)).sort()

/** The commit of a source tree without changes. The brand folder may lie in it: the record holds its files. */
export function sourceCommit(root, brandDir) {
  const git = (...args) => execFileSync('git', args, { cwd: root, encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'] })
  let commit
  try { if (fs.realpathSync(git('rev-parse', '--show-toplevel').trim()) === fs.realpathSync(root)) commit = git('rev-parse', 'HEAD').trim() } catch { /* below */ }
  if (!commit) throw new Error('the source is not a git clone')
  const brand = path.relative(root, brandDir)
  const outside = brand.startsWith('..') || path.isAbsolute(brand)
  const changed = git('status', '--porcelain', '--untracked-files=all', '--', '.', ...(outside ? [] : [`:(exclude)${posix(brand)}`])).trimEnd()
  if (changed) throw new Error(`the source has files that are not committed:\n${changed}`)
  return commit
}

/** { file: hash } of a brand folder, the same on every system (line ends of text files do not count). */
export function brandFiles(dir) {
  const files = filesOf(dir).map((file) => [posix(path.relative(dir, file)), fs.readFileSync(file)]).filter(([name]) => !/(^|\/)\./.test(name))
  return Object.fromEntries(files.map(([name, data]) => [name, sha256(data.includes(0) ? data : data.toString('latin1').replaceAll('\r\n', '\n'))]))
}

// The three parts an update carries (build-patch-assets.js). Whatever else is in the app stays as it was installed.
const { zetaExcluded } = require('./build-patch-assets')
function inUpdate(name) {
  const editor = /^frontend\/dist\/zetaoffice\/([^/]+)/.exec(name)
  return name === 'backend/app.jar' || name.startsWith('frontend/dist/build/h5/') || (!!editor && !zetaExcluded(editor[1]))
}

/** The parts every complete app has: what package.json puts into its resources, the shell and Electron itself. */
export const PARTS = ['Electron', 'app.asar', ...new Set(require('../package.json').build.extraResources.map(({ to }) => to.split('/')[0]))]

/** Brands without optional `ids.office.addinId` ship no bundled Office add-in manifests (dev-board#71). */
export function requiredParts(brand) {
  const hasOffice = Boolean(brand && brand.ids && brand.ids.office && String(brand.ids.office.addinId || '').trim())
  return hasOffice ? PARTS : PARTS.filter((part) => part !== 'office-addin')
}

/**
 * What a file holds, the same for two builds of one source. An archive counts by the names and contents of its entries,
 * not by their times or order. Programs count with their name only, because signing changes them (Mach-O, Windows; a
 * Java class starts like a Mach-O for several processors, whose count is small), and so do the caches of Java and
 * Python and Java's module file (jre/release holds the version).
 */
function contentOf(name, data) {
  const magic = data.toString('hex', 0, 4)
  if (magic === 'cffaedfe' || (magic === 'cafebabe' && data.readUInt32BE(4) < 40) || magic.startsWith('4d5a')) return ''
  if (/\.(jsa|pyc)$|^jre\/lib\/modules$/.test(name)) return ''
  if (magic === '504b0304' || magic.startsWith('1f8b08')) {
    const entries = openContainer(name, data).members.map((m) => [m.name, contentOf(m.name, typeof m.data === 'function' ? m.data() : m.data)])
    return sha256(JSON.stringify(entries.sort(([a], [b]) => (a < b ? -1 : a > b ? 1 : 0))))
  }
  return sha256(data)
}

/**
 * { part: hash } of everything in the finished app that an update does not carry; a part is a file or folder of its
 * resources, the rest is "Electron".
 */
function installedParts(app, resources, version) {
  const parts = {}
  const add = (part, name, content) => (parts[part] ||= []).push([name, content])
  add('Electron', 'version', require('electron/package.json').version)
  for (const file of filesOf(app)) {
    const inResources = path.relative(resources, file)
    const own = !inResources.startsWith('..')
    const name = posix(own ? inResources : path.relative(app, file))
    if (own ? inUpdate(name) || name === 'app.asar' : /(^|\/)(_CodeSignature\/|CodeResources$)/.test(name)) continue
    const data = fs.readFileSync(file)
    let content = contentOf(name, data)
    if (name.endsWith('Info.plist')) content = data.toString().replaceAll(version, '').replace(/<key>ElectronAsarIntegrity<\/key>\s*<dict>[\s\S]*?<\/dict>\s*<\/dict>/, '')
    add(own ? name.split('/')[0] : 'Electron', name, content)
  }
  const asar = require('@electron/asar')
  const archive = path.join(resources, 'app.asar')
  for (const file of asar.listPackage(archive).map((f) => f.replace(/^[\\/]/, '')).sort()) {
    if ('files' in asar.statFile(archive, file)) continue
    const data = asar.extractFile(archive, file)
    add('app.asar', file.replaceAll('\\', '/'), file === 'package.json' ? JSON.stringify({ ...JSON.parse(data), version: '' }) : contentOf(file, data))
  }
  return Object.fromEntries(Object.entries(parts).map(([part, files]) => [part, sha256(JSON.stringify(files))]))
}

/** The folder that names the engine's version, 24.2.8-zh-r16: the same from every server and every local copy. */
export const engineName = (base) => base && decodeURIComponent(path.posix.basename(new URL(base).pathname))

export function buildRecord(dir, platform, { engine, source, brandDir }) {
  const mac = platform === 'mac-arm64'
  const apps = mac ? fs.readdirSync(path.join(dir, 'mac-arm64')).filter((n) => n.endsWith('.app')) : ['win-unpacked']
  if (apps.length !== 1) throw new Error(`Expected one app in ${dir}/mac-arm64, found ${apps.length}`)
  const app = path.join(dir, mac ? 'mac-arm64' : '', apps[0])
  const resources = path.join(app, mac ? 'Contents/Resources' : 'resources')
  const pkg = JSON.parse(require('@electron/asar').extractFile(path.join(resources, 'app.asar'), 'package.json').toString())
  const brand = JSON.parse(fs.readFileSync(path.join(resources, 'brand.json'), 'utf8'))
  const { version } = pkg

  // Names as in electron-builder.config.cjs
  const [name, setup] = brand.isDefault ? [brand.name.full, `${brand.name.full} Setup ${version}.exe`] : [brand.ids.desktop.artifactBaseName, `${brand.ids.desktop.artifactBaseName}-Setup-${version}.exe`]
  const installer = mac ? `${name}-${version}-arm64.dmg` : setup
  const found = fs.readdirSync(dir).filter((n) => /\.(dmg|exe)$/.test(n))
  const foreign = found.filter((n) => n !== installer)
  if (foreign.length) throw new Error(`${dir} holds installers that are not of this build (${installer}): ${foreign.join(', ')}`)
  const described = (file) => ({ name: file, sha256: sha256(fs.readFileSync(path.join(dir, file))) })
  return {
    platform, version, brand: brand.id, profile: brand.features.buildProfile, release: String(pkg.awdReleaseBuild) === 'true',
    source: source || null, engine: engineName(engine), feed: (brand.update.manifestUrls || {}).default || [], brandFiles: brandFiles(brandDir),
    installed: installedParts(app, resources, version),
    installer: found.length ? described(installer) : null, // none with --dir
    parts: described('update-parts.tar.gz'),
  }
}

if (process.argv[1] && fs.realpathSync(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const { brandDir } = require('../../brand/tools/lib/brand.cjs')
  const [dir, platform, before] = process.argv.slice(2)
  let source = null
  let reason = 'another commit is checked out'
  try { source = sourceCommit(ROOT, brandDir()) } catch (e) { reason = e.message; if (dir === '--source') { console.error(reason); process.exit(1) } }
  if (dir === '--source') console.log(source)
  else {
    // The commit at the start of the build and now: a switch or an edit in between leaves no known source
    if (before && source !== before) console.error(`NOTE: the source changed during the build, so make-update-feed.mjs will not accept these results: ${reason}`)
    const record = buildRecord(dir, platform, { engine: process.env.LOWA_BASE_URL, source: source === before ? source : null, brandDir: brandDir() })
    fs.writeFileSync(path.join(dir, `build-${platform}.json`), `${JSON.stringify(record, null, 2)}\n`)
    console.log(`Built: ${record.brand} ${record.version} (${record.profile}, ${record.release ? 'release' : 'development'} build)`)
  }
}
