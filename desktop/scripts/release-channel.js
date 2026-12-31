// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Which update channel (channels[X.Y] in the signed manifest) a release is published in.
//
// Normally a release X.Y.Z goes into channel X.Y. Installed apps of X.Y read any later X.Y.Z in that channel as a
// patch, which swaps only the backend app.jar, the web UI and the editor outer layer. A release whose shell, engine,
// dependencies, fonts or built-in skills changed must reach them as a full installer instead, through a newer
// channel (latestMajor), which every installed app already reads as "full installer available".
//
// FULL_INSTALLER_RELEASES names each such release and its channel. Nothing else may leave its own channel:
// patch-gate.sh lets exactly these versions through, build-patch-assets.js and finalize-update-manifest.js write them
// into the named channel and refuse a manifest whose own channel X.Y holds them (assertChannels).
//
//   node desktop/scripts/release-channel.js channel 0.99.2   -> 0.100
//   node desktop/scripts/release-channel.js full 0.99.2      -> exit 0 if a registered full-installer release, else 1

// 0.99.2 carries the batch planned as 0.100.0 (new shell, LOWA engine, dependencies, fonts, built-in skills).
// Installed 0.99.0 / 0.99.1 apps must take it as a full installer, so it is published in channel 0.100; channel 0.99
// stays at 0.99.1. 0.100.0 later uses the same channel.
const FULL_INSTALLER_RELEASES = Object.freeze({ '0.99.2': '0.100' })

const PLAIN = /^(\d+)\.(\d+)\.(\d+)(?:-.+)?$/

function triple(version) {
  const m = PLAIN.exec(String(version || '').trim())
  return m ? `${Number(m[1])}.${Number(m[2])}.${Number(m[3])}` : null
}

function ownMajor(version) {
  const t = triple(version)
  return t ? t.split('.').slice(0, 2).join('.') : null
}

/** The channel a release is written into. */
function channelOf(version) {
  const t = triple(version)
  if (!t) return null
  return FULL_INSTALLER_RELEASES[t] || ownMajor(version)
}

/** True when this release reaches installed apps of its own X.Y as a full installer, not as a patch. */
function isFullInstallerRelease(version) {
  const t = triple(version)
  return !!t && Object.prototype.hasOwnProperty.call(FULL_INSTALLER_RELEASES, t)
}

const compare = (a, b) => {
  const pa = a.split('.').map(Number), pb = b.split('.').map(Number)
  for (let i = 0; i < 3; i++) if (pa[i] !== pb[i]) return pa[i] > pb[i] ? 1 : -1
  return 0
}

/**
 * Refuses a manifest that would offer a full-installer release as a patch: its own channel X.Y must stay below it.
 * Also refuses any channel holding a release that belongs elsewhere, and a latestMajor below a written channel.
 */
function assertChannels(manifest) {
  const channels = (manifest && manifest.channels) || {}
  for (const [key, channel] of Object.entries(channels)) {
    const latest = channel && channel.latest
    if (!triple(latest)) continue
    if (channelOf(latest) !== key) {
      throw new Error(`channels["${key}"].latest is ${latest}, which belongs in channel ${channelOf(latest)}`)
    }
  }
  for (const [version, target] of Object.entries(FULL_INSTALLER_RELEASES)) {
    const own = ownMajor(version)
    const latest = channels[own] && channels[own].latest
    if (triple(latest) && compare(triple(latest), version) >= 0) {
      throw new Error(`channels["${own}"].latest is ${latest}: ${version} ships as a full installer in channel ${target}, ` +
        `and channel ${own} must stay below it, or installed ${own}.x apps would take it as a patch`)
    }
    if (channels[target] && manifest.latestMajor) {
      const [a, b] = manifest.latestMajor.split('.').map(Number), [c, d] = target.split('.').map(Number)
      if (a < c || (a === c && b < d)) throw new Error(`latestMajor ${manifest.latestMajor} is below channel ${target}, which installed apps would then never read`)
    }
  }
  return manifest
}

module.exports = { FULL_INSTALLER_RELEASES, channelOf, isFullInstallerRelease, assertChannels }

if (require.main === module) {
  const [cmd, version] = process.argv.slice(2)
  if (cmd === 'channel' && channelOf(version)) console.log(channelOf(version))
  else if (cmd === 'full') process.exitCode = isFullInstallerRelease(version) ? 0 : 1
  else { console.error('usage: release-channel.js channel|full <X.Y.Z>'); process.exitCode = 2 }
}
