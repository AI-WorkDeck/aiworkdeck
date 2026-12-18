// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
'use strict'

const fs = require('fs')
const path = require('path')
const { spawn: defaultSpawn } = require('child_process')

// On macOS, Electron's built-in app.relaunch() spawns a --type=relauncher child
// directly inside the dying app's LaunchServices session/coalition and launches
// the successor via posix_spawn instead of LaunchServices. When loginwindow
// asynchronously runs quitOrKillSubordinateProcesses (~1s after appDeath), it
// can kill the newly spawned GPU Helper, Renderer, and bundled JVM children,
// leaving a blank window (dev-board#2502).
//
// For packaged macOS .app bundles, wait until the exiting PID is gone (so
// Chromium's SingletonLock sees ESRCH immediately) and launch a fresh
// LaunchServices instance via `/usr/bin/open -n`.
const MAC_WAIT_AND_OPEN_SCRIPT = [
  "trap '' HUP TERM",
  'pid="$1"',
  'shift',
  'i=0',
  'while kill -0 "$pid" 2>/dev/null; do',
  '  i=$((i + 1))',
  '  [ "$i" -ge 200 ] && break',
  '  sleep 0.05',
  'done',
  'exec /usr/bin/open "$@"',
].join('\n')

// Only forward explicit app/isolation env vars when relaunching via `open --env`
// so isolated test instances keep their home/ports without leaking arbitrary env.
const FORWARDED_ENV_KEYS = Object.freeze([
  'AWD_HOME',
  'AWD_DISABLE_UPDATES',
  'AWD_EDITOR_ENGINE',
  'AWD_NATIVE_EDITOR_CONFIG',
  'CHECKBA_BACKEND_PORT',
  'CHECKBA_UPDATE_MANIFEST_URL',
  'CHECKBA_UPDATE_PUBKEY_FILE',
])

function macAppBundlePath(execPath) {
  if (typeof execPath !== 'string' || !execPath) return null
  const normalized = path.posix.normalize(execPath)
  const macosDir = path.posix.dirname(normalized)
  if (path.posix.basename(macosDir) !== 'MacOS') return null
  const contentsDir = path.posix.dirname(macosDir)
  if (path.posix.basename(contentsDir) !== 'Contents') return null
  const bundlePath = path.posix.dirname(contentsDir)
  const bundleName = path.posix.basename(bundlePath)
  if (!bundlePath || !bundleName.endsWith('.app') || bundleName === '.app') return null
  return bundlePath
}

function filterRelaunchArgs(argv) {
  if (!Array.isArray(argv)) return []
  return argv.slice(1).filter((arg) => {
    if (typeof arg !== 'string' || !arg) return false
    if (arg.startsWith('-psn_')) return false
    if (arg === '--relaunch' || arg.startsWith('--type=')) return false
    return true
  })
}

function forwardedRelaunchEnv(env) {
  if (!env || typeof env !== 'object') return []
  const pairs = []
  for (const key of FORWARDED_ENV_KEYS) {
    const value = env[key]
    if (typeof value === 'string' && value.length > 0 && !value.includes('\0')) {
      pairs.push([key, value])
    }
  }
  return pairs
}

function buildMacOpenArgs(bundlePath, { argv = [], env = {} } = {}) {
  const args = ['-n']
  for (const [key, value] of forwardedRelaunchEnv(env)) {
    args.push('--env', `${key}=${value}`)
  }
  args.push(bundlePath)
  const passArgs = filterRelaunchArgs(argv)
  if (passArgs.length) args.push('--args', ...passArgs)
  return args
}

function relaunchApp(app, options = {}) {
  const {
    platform = process.platform,
    execPath = process.execPath,
    pid = process.pid,
    argv = process.argv,
    env = process.env,
    isPackaged = !!app?.isPackaged,
    spawn = defaultSpawn,
    existsSync = fs.existsSync,
    log = () => {},
  } = options

  if (platform === 'darwin' && isPackaged && Number.isInteger(pid) && pid > 0) {
    const bundlePath = macAppBundlePath(execPath)
    if (bundlePath && existsSync(bundlePath)) {
      const openArgs = buildMacOpenArgs(bundlePath, { argv, env })
      try {
        const child = spawn('/bin/sh', ['-c', MAC_WAIT_AND_OPEN_SCRIPT, '_', String(pid), ...openArgs], {
          detached: true,
          stdio: 'ignore',
        })
        child?.on?.('error', (error) => {
          log('relaunch-helper-error', { message: String(error?.message || error) })
        })
        child?.unref?.()
        log('relaunch-scheduled', { method: 'macos-open', bundlePath, pid })
        return { method: 'macos-open', bundlePath, openArgs }
      } catch (error) {
        log('relaunch-fallback', { reason: 'spawn-failed', message: String(error?.message || error) })
      }
    }
  }

  log('relaunch-scheduled', { method: 'electron-relaunch', platform, isPackaged })
  app.relaunch()
  return { method: 'electron-relaunch' }
}

module.exports = {
  MAC_WAIT_AND_OPEN_SCRIPT,
  FORWARDED_ENV_KEYS,
  macAppBundlePath,
  filterRelaunchArgs,
  forwardedRelaunchEnv,
  buildMacOpenArgs,
  relaunchApp,
}
