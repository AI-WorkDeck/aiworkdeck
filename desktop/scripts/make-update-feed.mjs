#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Makes the folder a brand's server offers as /update/desktop/ from the results of build-app.sh or brand-desktop.yml:
// in-app updates (manifest.json, its signature, assets/) and downloads for the website (installers/, latest.json).
//
//   AWD_BRAND_DIR=/path/to/my-brand UPDATE_SIGNING_KEY="$(cat update.pem)" \
//     node desktop/scripts/make-update-feed.mjs <folder with the build results> 0.99.2-mybrand.1 <new folder> [--first]
//       [--platforms win-x64]
//
// The key is the private half of update.publicKey in brand.json. Make the pair once and keep the private half safe:
//   openssl genpkey -algorithm ed25519 -out update.pem && openssl pkey -in update.pem -pubout -out keys/update.pub.pem
// Keep update.pem outside the brand folder.
// Each build leaves a record (build-<platform>.json, see build-record.mjs). A feed is made only when the records of both
// platforms are complete and agree with each other, with their files, with the brand folder and with the feed that is
// online now, which is read first (--online <file> reads it, and its .sig, from a file; --first: there is none yet).
// --platforms mac-arm64 or --platforms win-x64 publishes a release for one system only: apps on the other system get no
// update and the website no download for it, until a release has both again. The default brand always needs both.
import { execFileSync, spawnSync } from 'node:child_process'
import crypto from 'node:crypto'
import fs from 'node:fs'
import { createRequire } from 'node:module'
import os from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { brandFiles, PARTS } from './build-record.mjs'

const require = createRequire(import.meta.url)
const { brand } = require('../main/brand')
const { brandDir, DEFAULT_BRAND_ID } = require('../../brand/tools/lib/brand.cjs')
const { parseVersion, compareVersions } = require('../main/services/overlay')
const { channelOf } = require('./release-channel')
const { finalize } = require('./finalize-update-manifest')

const stop = (message) => { console.error(message); process.exit(1) }
const args = process.argv.slice(2)
const first = args.includes('--first')
const online = args.includes('--online') ? args.splice(args.indexOf('--online'), 2)[1] : brand.update.enabled && brand.update.manifestUrls.default[0]
const both = ['mac-arm64', 'win-x64']
const named = args.includes('--platforms') ? String(args.splice(args.indexOf('--platforms'), 2)[1]).split(',') : both
const [results, version, out] = args.filter((a) => a !== '--first')
if (!results || !version || !out) stop('usage: node desktop/scripts/make-update-feed.mjs <folder with the build results> <version> <new folder> [--first] [--platforms win-x64]')
if (!named.every((p) => both.includes(p))) stop(`--platforms takes ${both.join(' or ')}, got ${named.join(',')}`)
const platforms = both.filter((p) => named.includes(p))
const left = both.filter((p) => !platforms.includes(p))
if (left.length && brand.isDefault) stop(`A release of ${brand.name.full} needs both platforms, --platforms is for other brands`)
if (!parseVersion(version)) stop(`The version must look like 0.99.2-${brand.id}.1, got ${version}`)
if (!brand.update.enabled) stop('update.enabled is false in brand.json: apps of this brand never ask for updates')
if (fs.existsSync(out) && fs.readdirSync(out).length) stop(`${out} is not empty`)
const signingKey = process.env.UPDATE_SIGNING_KEY
if (!signingKey) stop('Set UPDATE_SIGNING_KEY to the text of the private key that belongs to update.publicKey in brand.json')
let own
try { own = crypto.createPublicKey(crypto.createPrivateKey(signingKey)) } catch (e) { stop(`UPDATE_SIGNING_KEY is not a private key in PEM form: ${e.message}`) }
if (!own.equals(crypto.createPublicKey(brand.keys.update))) stop('UPDATE_SIGNING_KEY does not belong to update.publicKey in brand.json: installed apps would refuse the update')

const sha256 = (file) => crypto.createHash('sha256').update(fs.readFileSync(file)).digest('hex')
const records = fs.readdirSync(results, { recursive: true, withFileTypes: true }).filter((f) => f.isFile() && /^build-(mac-arm64|win-x64)\.json$/.test(f.name))
  .map((f) => ({ dir: f.parentPath, ...JSON.parse(fs.readFileSync(path.join(f.parentPath, f.name), 'utf8')) }))
const chosen = platforms.map((platform) => {
  const all = records.filter((r) => r.platform === platform)
  const wanted = all.filter((r) => r.version === version)
  if (!wanted.length) stop(`${results} has no build record of ${platform} for ${version}${all.length ? `, only for ${all.map((r) => r.version).join(', ')}` : ''}. Copy the whole results of build-app.sh or of the workflow, both platforms.${brand.isDefault || left.length ? '' : ` To publish without it, name the other one: --platforms ${both.find((p) => p !== platform)}. Users of ${platform} then get no update.`}`)
  if (wanted.length > 1) stop(`${results} has ${wanted.length} build records of ${platform} for ${version}. Keep only the one you want to offer: ${wanted.map((r) => r.dir).join(', ')}`)
  return wanted[0]
})
// Each record is complete
for (const record of chosen) {
  const fail = (what) => stop(`The ${record.platform} result cannot become an update: ${what}`)
  if (record.source === null) fail('its source is not known. Build it from a git clone in which every change is committed')
  if (record.installer === null) fail('it has no installer (built with --dir)')
  if (record.release === false) fail('it is a development build. Build with a version: desktop/scripts/build-app.sh <version>')
  const missing = ['brand', 'profile', 'release', 'source', 'engine', 'feed', 'brandFiles', 'installed', 'installer', 'parts'].filter((key) => !record[key])
  missing.push(...PARTS.filter((part) => !/^[0-9a-f]{64}$/.test((record.installed || {})[part])).map((part) => `installed ${part}`))
  if (missing.length) fail(`its build record lacks ${missing.join(', ')}. Build it again`)
}
const [one, other = one] = chosen
// The records agree with each other, and with the brand folder this feed is for
const differences = (a, b) => [...new Set([...Object.keys(a), ...Object.keys(b)])].filter((key) => JSON.stringify(a[key]) !== JSON.stringify(b[key]))
for (const key of ['brand', 'profile', 'source', 'engine', 'feed', 'brandFiles']) {
  if (JSON.stringify(one[key]) === JSON.stringify(other[key])) continue
  stop(`The macOS and the Windows results are not from the same build: ${key} ${key === 'brandFiles' ? `(${differences(one[key], other[key]).join(', ')})` : `is ${one[key]} and ${other[key]}`}`)
}
if (one.brand !== brand.id) stop(`These results are of the brand "${one.brand}", AWD_BRAND_DIR is "${brand.id}"`)
const changed = differences(one.brandFiles, brandFiles(brandDir()))
if (changed.length) stop(`The brand folder is not the one these results were built from: ${changed.join(', ')}. Build again, or use the folder as it was`)
if (one.profile !== brand.features.buildProfile || JSON.stringify(one.feed) !== JSON.stringify(brand.update.manifestUrls.default)) {
  stop(`These results are the ${one.profile} edition with the feed ${one.feed}; this feed is for the ${brand.features.buildProfile} edition at ${brand.update.manifestUrls.default}`)
}
// They agree with the files
const described = (record, { name, sha256: expected }) => {
  const file = path.join(record.dir, name)
  if (!fs.existsSync(file)) stop(`${file} is missing`)
  if (sha256(file) !== expected) stop(`${file} is not the file its build record describes`)
  return file
}
const installers = chosen.map((record) => described(record, record.installer))
const [parts] = chosen.map((record) => described(record, record.parts)) // the same for both platforms

// The channel this release goes into, when installed apps take it as a patch: only apps whose own X.Y is that channel
// do. A channel can hold a release of a lower X.Y (0.99.2 in channel 0.100, release-channel.js); its installed apps
// get every later release there as a full installer, so what they hold is no limit and no base for the next one.
const ownChannel = (v) => (/^(\d+)\.(\d+)\./.exec(String(v)) || []).slice(1, 3).map(Number).join('.')
const patchedFrom = (channels) => {
  const channel = (channels || {})[channelOf(version)]
  return channel && ownChannel(channel.latest) === channelOf(version) ? channel : null
}

// They agree with the feed that is online
let published = null
let signature = null
if (!first) {
  const read = async (address) => {
    if (!/^https?:/.test(address)) return fs.readFileSync(address)
    const answer = await fetch(address, { signal: AbortSignal.timeout(30000) })
    if (!answer.ok) throw new Error(`HTTP ${answer.status}`)
    return Buffer.from(await answer.arrayBuffer())
  }
  try {
    published = await read(online)
    signature = await read(`${online}.sig`)
  } catch (e) { stop(`The feed that is online could not be read from ${online} and ${online}.sig: ${e.message}. Only if this brand never had a release, add --first`) }
  const fail = (what) => stop(`${online} is not the feed this release continues: ${what}`)
  if (!crypto.verify(null, published, own, Buffer.from(signature.toString(), 'base64'))) fail('its signature does not belong to update.publicKey in brand.json')
  const { brand: of = DEFAULT_BRAND_ID, profile = 'standard', channels } = JSON.parse(published)
  if (of !== brand.id) fail(`it is of the brand "${of}"`)
  if (profile !== one.profile) fail(`it is of the ${profile} edition, these results are the ${one.profile} edition`)
  const newer = Object.values(channels).map((c) => c.latest).find((v) => compareVersions(v, version) >= 0)
  if (newer) stop(`${newer} is already published: ${version} must be higher`)
  const channel = patchedFrom(channels)
  for (const { platform, installed } of channel ? chosen : []) {
    if (channel.installed && !channel.installed[platform]) continue // this X.Y was never offered for it
    const stay = differences((channel.installed || {})[platform] || {}, installed)
    if (stay.length) stop(`Installed ${platform} apps of ${channelOf(version)} would not get all of ${version}: ${stay.join(', ')} changed since ${channel.latest}, and an update carries only our backend code (app.jar), the web UI and the editor pages. Give it a higher X.Y`)
  }
}

// A platform that is left out keeps what its installed apps have, for the next release that has it again
const before = published && (patchedFrom(JSON.parse(published).channels) || {}).installed
const installed = { ...before, ...Object.fromEntries(chosen.map((r) => [r.platform, r.installed])) }

const work = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-update-feed-'))
process.on('exit', () => fs.rmSync(work, { recursive: true, force: true }))
fs.mkdirSync(path.join(work, 'parts'))
execFileSync('tar', ['-xzf', path.resolve(parts), '-C', path.join(work, 'parts')])
for (const file of installers) fs.copyFileSync(file, path.join(work, path.basename(file)))
if (published) {
  fs.writeFileSync(path.join(work, 'online.json'), published)
  fs.writeFileSync(path.join(work, 'online.json.sig'), signature)
}
const patch = spawnSync(process.execPath, [fileURLToPath(new URL('./build-patch-assets.js', import.meta.url)), '--version', version,
  '--backend', path.join(work, 'parts/app.jar'), '--h5', path.join(work, 'parts/h5'), '--zeta', path.join(work, 'parts/zetaoffice'),
  ...(one.profile === 'standard' ? [] : ['--profile', one.profile]), '--installed', JSON.stringify(installed),
  ...(published ? ['--prev', path.join(work, 'online.json')] : []), '--out', path.join(work, 'patch')], { stdio: 'inherit' })
if (patch.status !== 0) stop('The update was not made, see above')
await finalize(work, version, signingKey, { prev: published && JSON.parse(published), platforms, profile: one.profile === 'standard' ? undefined : one.profile, installed })

for (const dir of ['assets', 'installers']) fs.mkdirSync(path.join(out, dir), { recursive: true })
for (const name of fs.readdirSync(path.join(work, 'patch')).filter((n) => n.startsWith('patch-'))) fs.copyFileSync(path.join(work, 'patch', name), path.join(out, 'assets', name))
const offered = installers.map((file) => {
  const name = path.basename(file).replace(/ /g, '.') // the name in the manifest, see finalize-update-manifest.js
  fs.copyFileSync(file, path.join(out, 'installers', name))
  return { name, size: fs.statSync(file).size }
})
fs.writeFileSync(path.join(out, 'installers/latest.json'), `${JSON.stringify({ tag: `v${version}`, assets: offered }, null, 2)}\n`)
// manifest-cn.json names the addresses in the order of brand.json
for (const ext of ['', '.sig']) fs.copyFileSync(path.join(work, `patch/manifest-cn.json${ext}`), path.join(out, `manifest.json${ext}`))
console.log(`\n${out} is ready for ${new URL('.', brand.update.manifestUrls.default[0])}\nKeep the files that are already there. Copy assets/ and installers/ first, latest.json and manifest.json* last.`)
for (const platform of left) console.log(`NOTE: this release is not for ${platform}. ${platform === 'mac-arm64' ? 'Mac' : 'Windows'} users get no update, and the website offers them no download, until you publish a release with ${platform}.`)
