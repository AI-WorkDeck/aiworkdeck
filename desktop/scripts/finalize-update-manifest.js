// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Called only after both platform artifacts exist. The only step that signs: the manifest from the build is unsigned,
// is checked here against the previous manifest and the files about to be published, and is signed after that.
// Usage: node scripts/finalize-update-manifest.js <artifacts dir> <version> <previous manifest, with its .sig next to it>
const fs = require('fs')
const path = require('path')
const crypto = require('crypto')
const { isDeepStrictEqual } = require('util')
const { parseVersion } = require('../main/services/overlay')
const { loadPrevManifest, checkOrigins, buildManifest, releaseUrls } = require('./build-patch-assets')

const INSTALLERS = { 'mac-arm64': ['darwin-arm64', '-arm64.dmg'], 'win-x64': ['win32', '.exe'] }

// Our releases always have both platforms; make-update-feed.mjs can name one for another brand, and passes the
// profile and the installed parts that it gave the build.
async function finalize(dir, version, signingKey, { prev = null, signingKeyNext = null, platforms = Object.keys(INSTALLERS), profile, installed } = {}) {
  if (!parseVersion(version)) throw new Error('Invalid release version')
  if (!signingKey) throw new Error('The signing key is missing')
  // With a second key every manifest also gets a .sig2, which apps read when .sig fits none of their keys.
  const keys = [signingKey, signingKeyNext].filter(Boolean).map((pem) => crypto.createPrivateKey(pem))
  const patchDir = path.join(dir, 'patch')
  const manifestPath = path.join(patchDir, 'manifest.json')
  const manifest = JSON.parse(fs.readFileSync(manifestPath))
  const major = version.split('.').slice(0, 2).join('.')
  const channel = manifest.channels && manifest.channels[major]
  if (!channel || channel.latest !== version) throw new Error('Manifest does not match release')
  checkOrigins(manifest, { version, major, dir: patchDir, prev })
  const expected = buildManifest({ version, components: channel.components, prev, generatedAt: manifest.generatedAt, profile, installed })
  if (!isDeepStrictEqual(manifest, JSON.parse(JSON.stringify(expected)))) throw new Error('Manifest differs from the one this version and the previous manifest give')
  const extra = fs.readdirSync(patchDir).filter((name) => name !== 'manifest.json' && !/^patch-.*\.tar\.gz$/.test(name))
  if (extra.length) throw new Error(`Unexpected files next to the manifest: ${extra.join(', ')}`)
  const installers = {}
  for (const [platform, suffix] of platforms.map((p) => INSTALLERS[p])) {
    const names = fs.readdirSync(dir).filter((n) => n.endsWith(version + suffix) && /[ -]$/.test(n.slice(0, -(version + suffix).length)))
    if (names.length !== 1) throw new Error(`Expected one ${platform} installer`)
    const name = names[0]
    const file = path.join(dir, name)
    // GitHub release uploads and sync-mirror both replace spaces with dots.
    const assetName = name.replace(/ /g, '.')
    const hash = crypto.createHash('sha256')
    for await (const chunk of fs.createReadStream(file)) hash.update(chunk)
    installers[platform] = { version, size: fs.statSync(file).size, sha256: hash.digest('hex'), urls: releaseUrls('installers', version, encodeURIComponent(assetName)) }
  }
  channel.installers = installers
  // Two signed views of the same release (0.91.1 finding): the cn mirror serves manifest-cn.json (mirror first)
  // as its manifest.json; the GitHub Release's manifest.json, which intl clients read, lists GitHub first, so
  // intl users no longer download patches from the cn host. Same components, sizes and hashes in both.
  writeSigned(path.join(dir, 'patch', 'manifest-cn.json'), manifest, keys)
  writeSigned(manifestPath, githubFirst(manifest), keys)
}

function writeSigned(file, manifest, keys) {
  const output = Buffer.from(JSON.stringify(manifest, null, 2))
  fs.writeFileSync(file, output)
  keys.forEach((key, i) => fs.writeFileSync(file + ['.sig', '.sig2'][i], crypto.sign(null, output, key).toString('base64') + '\n'))
}

const GITHUB_HOSTS = new Set(['github.com', 'objects.githubusercontent.com'])
function isGithub(url) {
  try { return GITHUB_HOSTS.has(new URL(url).host) } catch { return false }
}

/** Deep copy with every `urls` list reordered GitHub first (stable; nothing added or removed). */
function githubFirst(value) {
  if (Array.isArray(value)) return value.map(githubFirst)
  if (!value || typeof value !== 'object') return value
  const out = {}
  for (const [k, v] of Object.entries(value)) {
    out[k] = k === 'urls' && Array.isArray(v) && v.every((u) => typeof u === 'string')
      ? [...v.filter(isGithub), ...v.filter((u) => !isGithub(u))]
      : githubFirst(v)
  }
  return out
}
if (require.main === module) (async () => {
  if (!process.argv[4]) throw new Error('The previous manifest is missing')
  const prev = await loadPrevManifest(process.argv[4])
  await finalize(process.argv[2], process.argv[3], process.env.UPDATE_SIGNING_KEY, { prev, signingKeyNext: process.env.UPDATE_SIGNING_KEY_NEXT })
})().catch((e) => { console.error(e.message); process.exitCode = 1 })
module.exports = { finalize, githubFirst }
