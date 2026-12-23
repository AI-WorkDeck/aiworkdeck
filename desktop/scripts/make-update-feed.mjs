#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Makes the folder a brand's server offers as /update/desktop/ from the results of build-app.sh or brand-desktop.yml:
// in-app updates (manifest.json, its signature, assets/) and downloads for the website (installers/, latest.json).
//
//   AWD_BRAND_DIR=/path/to/my-brand UPDATE_SIGNING_KEY="$(cat update.pem)" \
//     node desktop/scripts/make-update-feed.mjs <folder with the build results> 0.98.0-mybrand.1 <new folder> [--first]
//
// The key is the private half of update.publicKey in brand.json. Make the pair once and keep the private half safe:
//   openssl genpkey -algorithm ed25519 -out update.pem && openssl pkey -in update.pem -pubout -out keys/update.pub.pem
// Both platforms must come from one build: the folder holds build-mac-arm64.json and build-win-x64.json next to the
// installers they describe. The feed now online is read first, so that older versions keep their updates; --first is
// for the very first release, --online <file> reads it from a file.
import { execFileSync, spawnSync } from 'node:child_process'
import crypto from 'node:crypto'
import fs from 'node:fs'
import { createRequire } from 'node:module'
import os from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const require = createRequire(import.meta.url)
const { brand } = require('../main/brand')
const { parseVersion } = require('../main/services/overlay')
const { finalize } = require('./finalize-update-manifest')

const stop = (message) => { console.error(message); process.exit(1) }
const args = process.argv.slice(2)
const first = args.includes('--first')
const online = args.includes('--online') ? args.splice(args.indexOf('--online'), 2)[1] : brand.update.enabled && brand.update.manifestUrls.default[0]
const [results, version, out] = args.filter((a) => a !== '--first')
if (!results || !version || !out) stop('usage: node desktop/scripts/make-update-feed.mjs <folder with the build results> <version> <new folder> [--first]')
if (!parseVersion(version)) stop(`The version must look like 0.98.0-${brand.id}.1, got ${version}`)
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
const [mac, win] = ['mac-arm64', 'win-x64'].map((platform) => {
  const all = records.filter((r) => r.platform === platform)
  const wanted = all.filter((r) => r.version === version)
  if (!wanted.length) stop(`${results} has no build record of ${platform} for ${version}${all.length ? `, only for ${all.map((r) => r.version).join(', ')}` : ''}. Copy the whole results of build-app.sh or of the workflow, both platforms.`)
  if (wanted.length > 1) stop(`${results} has ${wanted.length} build records of ${platform} for ${version}. Keep only the one you want to offer: ${wanted.map((r) => r.dir).join(', ')}`)
  return wanted[0]
})
for (const key of ['brand', 'profile', 'release', 'commit', 'brandContent', 'engine']) {
  if (mac[key] !== win[key]) stop(`The macOS and the Windows results are not from the same build: ${key} is ${mac[key]} and ${win[key]}`)
}
if (mac.brand !== brand.id) stop(`These results are of the brand "${mac.brand}", AWD_BRAND_DIR is "${brand.id}"`)
if (mac.profile !== brand.features.buildProfile) stop(`These results are the ${mac.profile} edition; the feed in brand.json serves the ${brand.features.buildProfile} edition`)
if (!mac.release) stop('These results are a development build. Build with a version: desktop/scripts/build-app.sh <version>')
const described = (record, { name, sha256: expected } = {}) => {
  if (!name) stop(`The build of ${record.platform} made no installer (--dir)`)
  const file = path.join(record.dir, name)
  if (!fs.existsSync(file)) stop(`${file} is missing`)
  if (sha256(file) !== expected) stop(`${file} is not the file its build record describes`)
  return file
}
const installers = [mac, win].map((record) => described(record, record.installer || undefined))
const parts = described(mac, mac.parts)

const work = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-update-feed-'))
process.on('exit', () => fs.rmSync(work, { recursive: true, force: true }))
fs.mkdirSync(path.join(work, 'parts'))
execFileSync('tar', ['-xzf', path.resolve(parts), '-C', path.join(work, 'parts')])
for (const file of installers) fs.copyFileSync(file, path.join(work, path.basename(file)))
const patch = spawnSync(process.execPath, [fileURLToPath(new URL('./build-patch-assets.js', import.meta.url)), '--version', version,
  '--backend', path.join(work, 'parts/app.jar'), '--h5', path.join(work, 'parts/h5'), '--zeta', path.join(work, 'parts/zetaoffice'),
  ...(mac.profile === 'standard' ? [] : ['--profile', mac.profile]), '--shell', mac.shell,
  ...(first ? [] : ['--prev', online]), '--out', path.join(work, 'patch')], { stdio: 'inherit' })
if (patch.status !== 0) stop('The update was not made, see above. If this brand never had a release, add --first.')
await finalize(work, version, signingKey)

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
