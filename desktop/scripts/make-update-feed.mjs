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
// The feed now online is read first, so that older versions keep their updates; --first is for the very first release.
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

const files = fs.readdirSync(results, { recursive: true, withFileTypes: true }).filter((f) => f.isFile()).map((f) => path.join(f.parentPath, f.name))
const find = (what, match) => files.find((f) => match(path.basename(f))) || stop(`${what} is not in ${results}`)
const installers = [
  find(`The macOS installer (…${version}-arm64.dmg)`, (n) => n.includes(version) && n.endsWith('-arm64.dmg')),
  find(`The Windows installer (…${version}.exe)`, (n) => n.includes(version) && n.endsWith('.exe')),
]
const parts = find('update-parts.tar.gz', (n) => n === 'update-parts.tar.gz')

const work = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-update-feed-'))
process.on('exit', () => fs.rmSync(work, { recursive: true, force: true }))
fs.mkdirSync(path.join(work, 'parts'))
execFileSync('tar', ['-xzf', path.resolve(parts), '-C', path.join(work, 'parts')])
for (const file of installers) fs.copyFileSync(file, path.join(work, path.basename(file)))
const patch = spawnSync(process.execPath, [fileURLToPath(new URL('./build-patch-assets.js', import.meta.url)), '--version', version,
  '--backend', path.join(work, 'parts/app.jar'), '--h5', path.join(work, 'parts/h5'), '--zeta', path.join(work, 'parts/zetaoffice'),
  ...(first ? [] : ['--prev', brand.update.manifestUrls.default[0]]), '--out', path.join(work, 'patch')], { stdio: 'inherit' })
if (patch.status !== 0) stop('The update could not be made. If this brand never had a release, add --first.')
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
