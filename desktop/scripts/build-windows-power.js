// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Builds native/windows-power (keep this computer awake, dev-board#1918) into <resources>/windows-power/<arch>/.
// Called by after-pack.js. Both architectures go into the one resources folder that the x64 and ARM64 shells share.
const fs = require('node:fs')
const path = require('node:path')
const { execFileSync } = require('node:child_process')

const SOURCE = path.join(__dirname, '..', 'native', 'windows-power')
const ADDON = 'orca_windows_power.node'

function compile(arch) {
  execFileSync(process.execPath, [require.resolve('node-gyp/bin/node-gyp.js'), 'rebuild', '--release', `--directory=${SOURCE}`,
    `--arch=${arch}`, `--target=${require('../package.json').devDependencies.electron}`, '--dist-url=https://electronjs.org/headers'],
  { stdio: 'inherit' })
  return path.join(SOURCE, 'build', 'Release', ADDON)
}

/**
 * Take and release a real request, so a build that loads but does not work never ships. In a process of its own:
 * Windows keeps a loaded file locked, and this one still has to be signed.
 */
function check(file) {
  execFileSync(process.execPath, ['-e', `const addon = require(process.argv[1])
addon.isModernStandbyCapable()
addon.releasePowerRequest(addon.acquirePowerRequest('build check', 1 | 4))`, file], { stdio: 'inherit' })
}

/**
 * CI must ship it. On someone's own computer without the C++ build tools the package is still made:
 * the app then uses Electron's own way, which may not hold with the screen locked.
 */
async function buildWindowsPower(resourcesDir, { sign, build = compile, verify = check, required = !!process.env.CI, arches = ['x64', 'arm64'] }) {
  const built = []
  for (const arch of arches) {
    try {
      const target = path.join(resourcesDir, 'windows-power', arch, ADDON)
      const file = build(arch)
      fs.mkdirSync(path.dirname(target), { recursive: true })
      fs.copyFileSync(file, target)
      built.push(target)
      if (arch === process.arch) verify(target)
    } catch (e) {
      if (required) throw e
      fs.rmSync(path.join(resourcesDir, 'windows-power'), { recursive: true, force: true })
      console.warn(`  • keep-awake component  NOT built (${arch}: ${e.message}). It needs Visual Studio Build Tools with C++ for x64 and ARM64, and Python.`)
      return []
    }
  }
  for (const file of built) await sign(file)
  return built
}

module.exports = { buildWindowsPower }
