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
//   node desktop/scripts/release-channel.js after-full 0.99.3 -> prints 0.99.2 and exits 0 if an unregistered release
//                                                               comes after a registered one of the same X.Y, else 1

// 0.99.2 carries the batch planned as 0.100.0 (new shell, LOWA engine, dependencies, fonts, built-in skills).
// Installed 0.99.0 / 0.99.1 apps must take it as a full installer, so it is published in channel 0.100; channel 0.99
// stays at 0.99.1. 0.100.0 later uses the same channel.
//
// A later 0.99.x release (0.99.3, ...) must go the same way: add it here before tagging, e.g. '0.99.3': '0.100'.
// Then 0.99.0, 0.99.1 and 0.99.2 apps all get it as a full installer from channel 0.100, and it takes 0.100.0 the
// same way later (desktop/tests/release-channel-later.test.js). Unregistered, the pipeline refuses it: in channel
// 0.99 it would reach 0.99.0 / 0.99.1 apps as a patch without the new shell.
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

const compare = (a, b) => {
  const pa = a.split('.').map(Number), pb = b.split('.').map(Number)
  for (let i = 0; i < 3; i++) if (pa[i] !== pb[i]) return pa[i] > pb[i] ? 1 : -1
  return 0
}

/** The rules for a given table of full-installer releases. Tests pass a table with releases not yet registered. */
function createReleaseChannel(releases) {
  /** The channel a release is written into. */
  function channelOf(version) {
    const t = triple(version)
    if (!t) return null
    return releases[t] || ownMajor(version)
  }

  /** True when this release reaches installed apps of its own X.Y as a full installer, not as a patch. */
  function isFullInstallerRelease(version) {
    const t = triple(version)
    return !!t && Object.prototype.hasOwnProperty.call(releases, t)
  }

  /**
   * For an unregistered X.Y.Z above a registered full-installer release of the same X.Y (0.99.3 after 0.99.2), that
   * registered release; otherwise null. Such a release would reach installed X.Y apps as a patch without the newer
   * shell, so patch-gate.sh refuses it before anything is built.
   */
  function fullInstallerBefore(version) {
    const t = triple(version)
    if (!t || isFullInstallerRelease(version)) return null
    const below = Object.keys(releases).filter((r) => ownMajor(r) === ownMajor(t) && compare(r, t) < 0)
    return below.sort(compare).pop() || null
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
    for (const [version, target] of Object.entries(releases)) {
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

  return { channelOf, isFullInstallerRelease, fullInstallerBefore, assertChannels }
}

module.exports = { FULL_INSTALLER_RELEASES, createReleaseChannel, ...createReleaseChannel(FULL_INSTALLER_RELEASES) }

if (require.main === module) {
  const { channelOf, isFullInstallerRelease, fullInstallerBefore } = module.exports
  const [cmd, version] = process.argv.slice(2)
  if (cmd === 'channel' && channelOf(version)) console.log(channelOf(version))
  else if (cmd === 'full') process.exitCode = isFullInstallerRelease(version) ? 0 : 1
  else if (cmd === 'after-full') {
    const before = fullInstallerBefore(version)
    if (before) console.log(before)
    process.exitCode = before ? 0 : 1
  } else { console.error('usage: release-channel.js channel|full|after-full <X.Y.Z>'); process.exitCode = 2 }
}
