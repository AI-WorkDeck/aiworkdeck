// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-FileCopyrightText: 2026 Lovecast Inc.
// SPDX-License-Identifier: AGPL-3.0-or-later AND MIT
/*
 * Ported from Orca (https://github.com/stablyai/orca), commit a976dd5a0f49b003dd15ee8c0f565bb45d609e12:
 *   src/main/codex-cli/command.ts
 *   src/shared/shell/command-resolution/node-cli-command-resolution.ts
 *   src/shared/shell/command-resolution/system-cli-install-dirs.ts
 *   src/shared/shell/command-resolution/nvm-version-directories.ts
 *   src/shared/shell/command-resolution/fnm-default-alias-dirs.ts
 *   src/shared/shell/command-resolution/windows-append-only-seed-dirs.ts
 *   src/shared/shell/command-resolution/codex-app-launcher.ts
 *   src/shared/shell/command-resolution/windows-codex-app-dirs.ts
 *   src/shared/shell/command-resolution/windows-codex-msix-parsing.ts
 *   src/shared/shell/command-resolution/windows-app-execution-alias.ts
 *   src/shared/shell/command-resolution/packaged-command-file.ts
 *   src/packages/process-host/src/windows-cmd-shim-parser.ts
 *   src/packages/process-host/src/windows-cmd-shim-resolution.ts
 *   src/shared/shell/launch/windows-batch-spawn.ts
 *   src/shared/shell/launch/cli-runtime-pairing-inputs.ts
 *   src/shared/agent-launch/startup/parent-agent-session-env.ts
 * Local changes are listed in the root UPSTREAM.md. The upstream notice follows.
 *
 * MIT License
 *
 * Copyright (c) 2026 Lovecast Inc.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

// Program discovery and version probing for ChatGPT / Claude subscription plans (dev-board#2863).
const { spawn } = require('node:child_process')
const { constants: fsConstants } = require('node:fs')
const fsp = require('node:fs/promises')
const os = require('node:os')
const path = require('node:path')
const { posix, win32 } = path

const PLAN_PROVIDERS = Object.freeze(['chatgpt-plan', 'claude-plan'])

const PLAN_SPECS = Object.freeze({
  'chatgpt-plan': Object.freeze({ cli: 'codex', minVersion: '0.177.4', homeDirName: 'codex' }),
  'claude-plan': Object.freeze({ cli: 'claude', minVersion: '2.1.355', homeDirName: 'claude' }),
})

const NATIVE_EXECUTABLE_MAGIC = [
  [0x7f, 0x45, 0x4c, 0x46], // ELF
  [0xcf, 0xfa, 0xed, 0xfe], // Mach-O 64-bit
  [0xce, 0xfa, 0xed, 0xfe], // Mach-O 32-bit
  [0xca, 0xfe, 0xba, 0xbe], // Mach-O universal
  [0x4d, 0x5a], // Windows PE
]
const NATIVE_EXECUTABLE_HEAD_BYTES = 4
const PE_HEADER_PROBE_BYTES = 1024
const PE_SIGNATURE = 0x00004550
const IMAGE_SUBSYSTEM_WINDOWS_CUI = 3
const PYTHON_STORE_REDIRECTOR = 'appinstallerpythonredirector.exe'

const MAX_SHIM_BYTES = 64 * 1024
const DIRECT_TARGET_EXTENSIONS = ['.exe', '.com']
const DEFAULT_PATHEXT = '.COM;.EXE;.BAT;.CMD;.VBS;.VBE;.JS;.JSE;.WSF;.WSH;.MSC'
const NVM_ALIAS_CHAIN_LIMIT = 10
const DEFAULT_PROBE_TIMEOUT_MS = 10_000
const REG_QUERY_TIMEOUT_MS = 2_000

const WINDOWS_CODEX_PACKAGE_FAMILIES = [
  'OpenAI.Codex_2p2nqsd0c76g0',
  'OpenAI.ChatGPT-Desktop_2p2nqsd0c76g0',
]
const WINDOWS_CODEX_FAMILY_DIR_PATTERN = /^OpenAI\.(?:Codex|ChatGPT-Desktop)_2p2nqsd0c76g0$/i
const WINDOWS_CODEX_PACKAGE_DIR_PATTERN =
  /^OpenAI\.(?:Codex|ChatGPT-Desktop)_(\d+(?:\.\d+){1,3})_([A-Za-z0-9-]+)__2p2nqsd0c76g0$/i
const WINDOWS_PACKAGE_ROOT_LINE = /^\s*PackageRootFolder\s+REG_(?:EXPAND_)?SZ\s+(.+?)\s*$/im
const WINDOWS_DRIVE_PATH_PATTERN = /^[A-Za-z]:[\\/]/
const APPMODEL_ROOT =
  'Software\\Classes\\Local Settings\\Software\\Microsoft\\Windows\\CurrentVersion\\AppModel\\Repository'

const MACOS_CODEX_APPS = ['ChatGPT.app', 'Codex.app']
const MACOS_CODEX_SUBDIRS = ['Contents/Resources/codex-cli/bin', 'Contents/Resources']

// Exact Windows npm/pnpm .cmd shim patterns (from Orca windows-cmd-shim-parser.ts).
const DP0 = String.raw`(?:%~dp0|%dp0%)\\?`
const DP0_NODE_EXE = `"${DP0}node\\.exe"`
const dp0Path = (group) => `"${DP0}(?<${group}>[^"\\r\\n]+)"`
const ECHO_OFF = String.raw`@echo off\n`
const FIND_DP0 = String.raw`GOTO start\n:find_dp0\nSET dp0=%~dp0\nEXIT /b\n:start\nSETLOCAL\nCALL :find_dp0\n`
const NODE_PATH_BLOCK = String.raw`(?:@IF NOT DEFINED NODE_PATH \(\n@SET "NODE_PATH=(?<nodePath>[^"\r\n]*)"\n\) ELSE \(\n@SET "NODE_PATH=(?<nodePathElse>[^"\r\n]*)"\n\)\n)?`
const PATHEXT_STRIP = String.raw`SET PATHEXT=%PATHEXT:;\.JS;=;%`

const NPM_PROG_NODE_SHIM = new RegExp(
  String.raw`^${ECHO_OFF}${FIND_DP0}IF EXIST ${DP0_NODE_EXE} \(\nSET "_prog=${DP0}node\.exe"\n\) ELSE \(\nSET "_prog=node"\n${PATHEXT_STRIP}\n\)\nendLocal & goto #_undefined_# 2>NUL \|\| title %COMSPEC% & "%_prog%" +${dp0Path('script')} +%\*$`,
  'i'
)
const BRANCHED_NODE_SHIM = new RegExp(
  String.raw`^(?:@SETLOCAL\n)?${NODE_PATH_BLOCK}@?IF EXIST ${DP0_NODE_EXE} \(\n${DP0_NODE_EXE} +${dp0Path('script')} +%\*\n\) ELSE \(\n(?:@?SETLOCAL\n)?@?${PATHEXT_STRIP}\nnode +${dp0Path('scriptElse')} +%\*\n\)$`,
  'i'
)
const NPM_DIRECT_SHIM = new RegExp(String.raw`^${ECHO_OFF}(?:${FIND_DP0})?${dp0Path('target')} +%\*$`, 'i')
const PNPM_DIRECT_SHIM = new RegExp(String.raw`^(?:@SETLOCAL\n)?@?${dp0Path('target')} +%\*$`, 'i')
const UNSAFE_SHIM_PATH = /[%^&|<>":\r\n]/

const WINDOWS_BATCH_UNSAFE_CHARACTERS = ['&', '|', '<', '>', '^', '"', '%', '!']
const UNSAFE_WINDOWS_BATCH_SYNTAX = new RegExp(
  `[${WINDOWS_BATCH_UNSAFE_CHARACTERS.map((c) => c.replace(/[\\^\]-]/g, '\\$&')).join('')}\\r\\n]`
)
const WINDOWS_BATCH_UNSAFE_ARGUMENTS_ERROR = 'UNSAFE_WINDOWS_BATCH_ARGUMENTS'

const STRIPPED_ENV_PREFIXES = ['ANTHROPIC_', 'CLAUDE_CODE_', 'OPENAI_', 'CODEX_']
const PRESERVED_ENV_EXACT = new Set([
  'CODEX_CA_CERTIFICATE',
  'CLAUDE_CODE_GIT_BASH_PATH',
])
const STRIPPED_ENV_EXACT = new Set([
  'CLAUDE_CONFIG_DIR',
  'CLAUDE_SECURESTORAGE_CONFIG_DIR',
  'OPENAI_API_KEY',
  'NODE_OPTIONS',
  'CLAUDECODE',
  'CLAUDE_ENTRYPOINT',
  'CLAUDE_PID',
  'CLAUDE_EFFORT',
  'CLAUDE_AGENT_SDK_VERSION',
])

const NODE_ENV_SHEBANG_RE = /^#!\s*\/usr\/bin\/env\s+node\s*(?:\r?\n|$)/

function isPlanProvider(provider) {
  return Object.prototype.hasOwnProperty.call(PLAN_SPECS, provider)
}

function getPlanSpec(provider) {
  return isPlanProvider(provider) ? PLAN_SPECS[provider] : null
}

function getPlanHomeDir(dataDir, provider, platform = process.platform) {
  const spec = getPlanSpec(provider)
  if (!spec) throw Object.assign(new Error(`unknown plan provider: ${provider}`), { code: 'unknown-provider' })
  return joinForPlatform(platform, dataDir, 'ai-plans', spec.homeDirName)
}

function isLocalWindowsDrivePath(value) {
  return typeof value === 'string' && WINDOWS_DRIVE_PATH_PATTERN.test(value) && !value.startsWith('\\\\')
}

function pathApiFor(platform, samplePath = '') {
  if (platform === 'win32' && (!samplePath || WINDOWS_DRIVE_PATH_PATTERN.test(samplePath) || samplePath.startsWith('\\\\'))) {
    return win32
  }
  return posix
}

function joinForPlatform(platform, root, ...segments) {
  return pathApiFor(platform, root).join(root, ...segments)
}

function dirnameForPlatform(platform, targetPath) {
  return pathApiFor(platform, targetPath).dirname(targetPath)
}

function resolveForPlatform(platform, ...segments) {
  return pathApiFor(platform, segments[0] || '').resolve(...segments)
}

function isAbsoluteForPlatform(platform, value) {
  return pathApiFor(platform, value).isAbsolute(value)
}

function defaultFsOps() {
  return {
    stat: (p) => fsp.stat(p),
    lstat: (p) => fsp.lstat(p),
    access: (p, mode) => fsp.access(p, mode),
    readdir: (p, opts) => fsp.readdir(p, opts),
    readFile: (p, opts) => fsp.readFile(p, opts),
    readlink: (p) => fsp.readlink(p),
    realpath: (p) => fsp.realpath(p),
    readHead: async (p, maxBytes) => {
      const handle = await fsp.open(p, 'r')
      try {
        const buf = Buffer.alloc(maxBytes)
        const { bytesRead } = await handle.read(buf, 0, maxBytes, 0)
        return buf.subarray(0, bytesRead)
      } finally {
        await handle.close().catch(() => {})
      }
    },
  }
}

function firstEnvKey(env, name) {
  const lower = name.toLowerCase()
  let winner
  for (const key of Object.keys(env || {})) {
    if (key.toLowerCase() === lower && env[key] !== undefined && (winner === undefined || key < winner)) {
      winner = key
    }
  }
  return winner
}

function readEnvValue(env, names) {
  for (const name of names) {
    const key = firstEnvKey(env, name)
    const value = key ? env[key] : undefined
    if (typeof value === 'string' && value.trim()) return value.trim()
  }
  return undefined
}

/** Strip inherited AI account / parent-agent variables so plan processes never leak into another account. */
function buildCleanPlanEnv(baseEnv = process.env, overrides = {}, platform = process.platform) {
  const out = {}
  for (const [key, value] of Object.entries(baseEnv || {})) {
    if (value === undefined) continue
    const upper = key.toUpperCase()
    if (!PRESERVED_ENV_EXACT.has(upper)) {
      if (STRIPPED_ENV_EXACT.has(upper)) continue
      if (STRIPPED_ENV_PREFIXES.some((prefix) => upper.startsWith(prefix))) continue
    }
    out[key] = value
  }
  for (const [key, value] of Object.entries(overrides || {})) {
    if (platform === 'win32') {
      const lower = key.toLowerCase()
      for (const existing of Object.keys(out)) {
        if (existing.toLowerCase() === lower && existing !== key) delete out[existing]
      }
    }
    if (value === undefined || value === null) {
      delete out[key]
    } else {
      out[key] = String(value)
    }
  }
  return out
}

function stripWindowsPathQuotes(entry) {
  return entry.replace(/^"(.*)"$/, '$1')
}

function normalizePathEntry(platform, entry) {
  return platform === 'win32' ? stripWindowsPathQuotes(entry.trim()).trim() : entry
}

function isStrictAbsolutePath(platform, entry) {
  if (typeof entry !== 'string' || !entry) return false
  if (platform === 'win32') {
    // Reject ".", "./node_modules/.bin", drive-relative "C:foo", and root-relative "\foo".
    return isLocalWindowsDrivePath(entry) || /^\\\\[^\\]+\\[^\\]+/.test(entry)
  }
  return posix.isAbsolute(entry)
}

function splitPath(pathEnv, platform, pathDelimiter = platform === 'win32' ? ';' : ':') {
  if (!pathEnv) return []
  return String(pathEnv)
    .split(pathDelimiter)
    .map((entry) => normalizePathEntry(platform, entry.trim()))
    .filter(Boolean)
}

/** Strict PATH split: only absolute directories are ever searched (rejects ".", "./node_modules/.bin", "C:foo"). */
function splitAbsolutePath(pathEnv, platform, pathDelimiter = platform === 'win32' ? ';' : ':') {
  return splitPath(pathEnv, platform, pathDelimiter).filter((entry) => isStrictAbsolutePath(platform, entry))
}

function getExecutableNames(platform, commandName) {
  if (platform === 'win32') {
    // Only spawnable Windows extensions: npm installs extensionless POSIX sh scripts beside .cmd.
    return [`${commandName}.cmd`, `${commandName}.exe`, `${commandName}.bat`]
  }
  return [commandName]
}

function hasNativeExecutableMagic(head) {
  if (!head || !head.length) return false
  return NATIVE_EXECUTABLE_MAGIC.some(
    (magic) => head.length >= magic.length && magic.every((byte, idx) => head[idx] === byte)
  )
}

function isConsoleSubsystemPe(head) {
  if (!head || head.length < 0x40 || head[0] !== 0x4d || head[1] !== 0x5a) return false
  const view = new DataView(head.buffer, head.byteOffset, head.byteLength)
  const peOffset = view.getUint32(0x3c, true)
  const subsystemOffset = peOffset + 24 + 68
  return (
    subsystemOffset + 2 <= head.length &&
    view.getUint32(peOffset, true) === PE_SIGNATURE &&
    view.getUint16(subsystemOffset, true) === IMAGE_SUBSYSTEM_WINDOWS_CUI
  )
}

async function isRunnableWindowsAppExecutionAlias(candidate, statError, fsOps) {
  if (statError?.code !== 'EACCES') return false
  try {
    const info = await fsOps.lstat(candidate)
    if (!info.isSymbolicLink()) return false
    const link = await fsOps.readlink(candidate)
    const target = resolveForPlatform('win32', dirnameForPlatform('win32', candidate), link)
    if (pathApiFor('win32', target).basename(target).toLowerCase() === PYTHON_STORE_REDIRECTOR) {
      return false
    }
    const head = await fsOps.readHead(target, PE_HEADER_PROBE_BYTES)
    return isConsoleSubsystemPe(head)
  } catch {
    return false
  }
}

async function isRunnableCommandAsync(platform, candidate, fsOps) {
  try {
    const info = await fsOps.stat(candidate)
    if (!info.isFile()) return false
    if (platform !== 'win32') {
      await fsOps.access(candidate, fsConstants.X_OK)
    }
    return true
  } catch (error) {
    if (platform === 'win32') {
      return isRunnableWindowsAppExecutionAlias(candidate, error, fsOps)
    }
    return false
  }
}

async function firstRunnableAsync(platform, directories, executableNames, fsOps) {
  for (const directory of directories) {
    for (const executableName of executableNames) {
      const candidate = joinForPlatform(platform, directory, executableName)
      if (await isRunnableCommandAsync(platform, candidate, fsOps)) {
        return candidate
      }
    }
  }
  return null
}

function parseVersionSegments(raw) {
  return String(raw)
    .replace(/^v/i, '')
    .split('.')
    .map((segment) => Number.parseInt(segment, 10))
    .map((segment) => (Number.isFinite(segment) ? segment : 0))
}

function compareNvmVersionDesc(left, right) {
  const leftParts = parseVersionSegments(left)
  const rightParts = parseVersionSegments(right)
  const length = Math.max(leftParts.length, rightParts.length)
  for (let i = 0; i < length; i++) {
    const delta = (rightParts[i] ?? 0) - (leftParts[i] ?? 0)
    if (delta !== 0) return delta
  }
  return right.localeCompare(left)
}

function matchNvmVersion(token, installed) {
  if (!/^v?(0|[1-9]\d*)(\.(0|[1-9]\d*))*$/.test(token)) return null
  const wanted = parseVersionSegments(token)
  const matches = installed.filter((entry) => {
    const parts = parseVersionSegments(entry)
    return wanted.every((segment, index) => parts[index] === segment)
  })
  return matches.sort(compareNvmVersionDesc)[0] ?? null
}

async function readNvmAlias(aliasDir, aliasName, fsOps) {
  if (!aliasName || posix.isAbsolute(aliasName)) return null
  const baseDir = posix.resolve(aliasDir)
  const target = posix.resolve(baseDir, aliasName)
  const rel = posix.relative(baseDir, target)
  if (!rel || rel === '..' || rel.startsWith('../') || posix.isAbsolute(rel)) return null
  try {
    const filePath = posix.join(aliasDir, rel)
    if (!(await fsOps.stat(filePath)).isFile()) return null
    const value = String(await fsOps.readFile(filePath, 'utf8')).trim()
    return value.length > 0 ? value : null
  } catch {
    return null
  }
}

async function resolveNvmDefaultVersion(nvmVersionsDir, installed, fsOps) {
  const aliasDir = posix.join(nvmVersionsDir, '..', '..', 'alias')
  let token = await readNvmAlias(aliasDir, 'default', fsOps)
  const seen = new Set()
  for (let hop = 0; token && hop < NVM_ALIAS_CHAIN_LIMIT; hop++) {
    if (seen.has(token)) return null
    seen.add(token)
    const next = await readNvmAlias(aliasDir, token, fsOps)
    if (!next) break
    token = next
  }
  if (!token || token === 'system' || token === 'node' || token === 'stable') return null
  return matchNvmVersion(token, installed)
}

async function nvmVersionDirectoriesAsync(platform, homePath, fsOps) {
  if (platform === 'win32') return []
  const nvmVersionsDir = joinForPlatform(platform, homePath, '.nvm', 'versions', 'node')
  let entries
  try {
    const raw = await fsOps.readdir(nvmVersionsDir, { withFileTypes: true })
    entries = raw.filter((e) => e.isDirectory()).map((e) => e.name)
  } catch {
    return []
  }
  if (!entries.length) return []
  const installed = entries.sort(compareNvmVersionDesc)
  const preferred = await resolveNvmDefaultVersion(nvmVersionsDir, installed, fsOps)
  const ordered = preferred ? [preferred, ...installed.filter((e) => e !== preferred)] : installed
  return ordered.map((entry) => joinForPlatform(platform, nvmVersionsDir, entry, 'bin'))
}

async function fnmDefaultAliasDirectoriesAsync(platform, homePath, env, fsOps) {
  if (platform === 'win32') {
    const fnmDir = readEnvValue(env, ['FNM_DIR'])
    const appData = readEnvValue(env, ['APPDATA']) || joinForPlatform('win32', homePath, 'AppData', 'Roaming')
    const baseDirs = fnmDir
      ? [fnmDir]
      : [joinForPlatform('win32', appData, 'fnm'), joinForPlatform('win32', homePath, '.fnm')]
    return baseDirs.map((baseDir) => joinForPlatform('win32', baseDir, 'aliases', 'default'))
  }
  const absEnv = (name) => {
    const v = env?.[name]
    return typeof v === 'string' && posix.isAbsolute(v) ? v : undefined
  }
  const dataHome = absEnv('XDG_DATA_HOME') || joinForPlatform(platform, homePath, '.local', 'share')
  const fnmDir = absEnv('FNM_DIR')
  const baseDirs = [
    ...(fnmDir ? [fnmDir] : []),
    joinForPlatform(platform, dataHome, 'fnm'),
    joinForPlatform(platform, homePath, '.fnm'),
  ]
  if (platform === 'darwin') {
    baseDirs.push(joinForPlatform(platform, homePath, 'Library', 'Application Support', 'fnm'))
  }
  const dirs = []
  for (const baseDir of new Set(baseDirs)) {
    try {
      await fsOps.readdir(baseDir, { withFileTypes: true })
      dirs.push(joinForPlatform(platform, baseDir, 'aliases', 'default', 'bin'))
    } catch {
      // Base dir absent; skip.
    }
  }
  return dirs
}

function getBaseVersionManagerDirectories(platform, homePath, env, fnmDirs) {
  const dirs = [
    joinForPlatform(platform, homePath, '.volta', 'bin'),
    joinForPlatform(platform, homePath, '.asdf', 'shims'),
    ...fnmDirs,
    joinForPlatform(platform, homePath, '.local', 'share', 'mise', 'shims'),
    joinForPlatform(platform, homePath, '.local', 'bin'),
  ]
  if (platform === 'win32') {
    const localAppData =
      readEnvValue(env, ['LOCALAPPDATA', 'LocalAppData']) ||
      joinForPlatform('win32', homePath, 'AppData', 'Local')
    const appData =
      readEnvValue(env, ['APPDATA', 'AppData']) ||
      joinForPlatform('win32', homePath, 'AppData', 'Roaming')
    dirs.push(
      joinForPlatform('win32', localAppData, 'Programs', 'OpenAI', 'Codex', 'bin'),
      joinForPlatform('win32', appData, 'npm'),
      joinForPlatform('win32', localAppData, 'pnpm'),
      joinForPlatform('win32', localAppData, 'Yarn', 'bin')
    )
  } else {
    dirs.push(
      platform === 'darwin'
        ? joinForPlatform(platform, homePath, 'Library', 'pnpm')
        : joinForPlatform(platform, homePath, '.local', 'share', 'pnpm'),
      joinForPlatform(platform, homePath, '.yarn', 'bin')
    )
  }
  dirs.push(joinForPlatform(platform, homePath, '.bun', 'bin'))
  return dirs
}

function getSystemCliInstallDirectories(platform, homePath) {
  if (platform === 'win32') return []
  const dirs = []
  if (platform === 'darwin') dirs.push('/opt/homebrew/bin')
  dirs.push('/usr/local/bin')
  if (platform === 'linux') {
    dirs.push('/snap/bin', '/home/linuxbrew/.linuxbrew/bin')
  }
  dirs.push('/nix/var/nix/profiles/default/bin', joinForPlatform(platform, homePath, '.nix-profile', 'bin'))
  if (platform === 'darwin') dirs.push('/opt/local/bin')
  return dirs
}

function sortWindowsCodexPackageFullNames(names, hostArch = process.arch) {
  const rank = (pkg) =>
    pkg.toLowerCase() === hostArch.toLowerCase() ? 2 : pkg.toLowerCase() === 'neutral' ? 1 : 0
  return [...new Set(names)]
    .flatMap((name) => {
      const m = WINDOWS_CODEX_PACKAGE_DIR_PATTERN.exec(name)
      return m
        ? [{ name, ver: m[1].split('.').map((p) => Number.parseInt(p, 10) || 0), arch: m[2] }]
        : []
    })
    .sort((a, b) => {
      for (let i = 0; i < Math.max(a.ver.length, b.ver.length); i++) {
        const diff = (b.ver[i] ?? 0) - (a.ver[i] ?? 0)
        if (diff !== 0) return diff
      }
      return rank(b.arch) - rank(a.arch) || b.name.localeCompare(a.name)
    })
    .map((e) => e.name)
}

function parseWindowsAppModelFamilySubkeys(output, family) {
  const suffix = `\\${family}\\`.toLowerCase()
  return String(output || '')
    .split(/\r?\n/)
    .flatMap((raw) => {
      const line = raw.trim()
      const idx = /^HKEY_/i.test(line) ? line.toLowerCase().lastIndexOf(suffix) : -1
      const name = idx === -1 ? '' : line.slice(idx + suffix.length)
      return name && !name.includes('\\') && WINDOWS_CODEX_PACKAGE_DIR_PATTERN.test(name) ? [name] : []
    })
}

function parseWindowsPackageRootFolder(output) {
  const raw = WINDOWS_PACKAGE_ROOT_LINE.exec(String(output || ''))?.[1]
    ?.trim()
    .replace(/^"(.*)"$/, '$1')
    .trim()
  return raw && !/[\0\r\n]/.test(raw) && isLocalWindowsDrivePath(raw) ? raw.replace(/[\\/]+$/, '') : null
}

function windowsCodexAppBinDirectoriesFromInstallLocations(locations) {
  const seen = new Set()
  return locations.flatMap((location) => {
    const root = String(location || '').trim().replace(/[\\/]+$/, '')
    if (!root) return []
    return [
      joinForPlatform('win32', root, 'app', 'resources'),
      joinForPlatform('win32', root, 'app', 'resources', 'codex-cli', 'bin'),
    ].filter((dir) => {
      const key = dir.toLowerCase()
      if (seen.has(key)) return false
      seen.add(key)
      return true
    })
  })
}

function defaultWindowsRegQuery(env) {
  return async (args) => {
    if (process.platform !== 'win32') return { code: 1, stdout: '' }
    const systemRoot = readEnvValue(env, ['SystemRoot', 'WINDIR']) || 'C:\\Windows'
    const regExe = win32.join(systemRoot, 'System32', 'reg.exe')
    return runShortProcess(regExe, args, { env, timeoutMs: REG_QUERY_TIMEOUT_MS })
  }
}

async function discoverWindowsCodexAppDirs(homePath, { env, arch, regQuery, fsOps }) {
  const localAppData =
    readEnvValue(env, ['LOCALAPPDATA', 'LocalAppData']) ||
    joinForPlatform('win32', homePath, 'AppData', 'Local')
  const rawProgramFiles = [
    readEnvValue(env, ['ProgramW6432', 'PROGRAMW6432']),
    readEnvValue(env, ['ProgramFiles', 'PROGRAMFILES']),
  ].filter(Boolean)
  const programFilesRoots = [
    ...new Map((rawProgramFiles.length ? rawProgramFiles : ['C:\\Program Files']).map((r) => [r.toLowerCase(), r])).values(),
  ]

  // 1. Check WindowsApps aliases first.
  const aliasBase = joinForPlatform('win32', localAppData, 'Microsoft', 'WindowsApps')
  const aliasLocations = []
  const resolvedFamilies = new Set()
  let familyDirs = []
  try {
    const entries = await fsOps.readdir(aliasBase, { withFileTypes: true })
    familyDirs = entries.filter((e) => e.isDirectory() && WINDOWS_CODEX_FAMILY_DIR_PATTERN.test(e.name)).map((e) => e.name)
  } catch {
    familyDirs = []
  }
  for (const family of familyDirs) {
    const dir = joinForPlatform('win32', aliasBase, family)
    let entries = []
    try {
      const raw = await fsOps.readdir(dir)
      entries = raw.map((e) => (typeof e === 'string' ? e : e.name))
    } catch {
      entries = []
    }
    for (const entry of entries) {
      if (!entry.toLowerCase().endsWith('.exe')) continue
      let link
      try {
        link = await fsOps.readlink(joinForPlatform('win32', dir, entry))
      } catch {
        continue
      }
      const target = resolveForPlatform('win32', dir, link)
      const match = /^(.*[\\/]WindowsApps[\\/]([^\\/]+))(?:[\\/]|$)/i.exec(target)
      if (match && WINDOWS_CODEX_PACKAGE_DIR_PATTERN.test(match[2])) {
        aliasLocations.push(match[1])
        resolvedFamilies.add(family.toLowerCase())
      }
    }
  }
  const aliasBinDirs = windowsCodexAppBinDirectoriesFromInstallLocations(aliasLocations)
  const runnableAlias = []
  for (const dir of aliasBinDirs) {
    if (await isRunnableCommandAsync('win32', joinForPlatform('win32', dir, 'codex.exe'), fsOps)) {
      runnableAlias.push(dir)
    }
  }
  if (runnableAlias.length > 0) return runnableAlias

  // 2. Registry fallback via reg.exe (or injected regQuery).
  const query = regQuery || defaultWindowsRegQuery(env)
  const regLocations = []
  const hostArch = arch || process.arch
  for (const family of WINDOWS_CODEX_PACKAGE_FAMILIES) {
    if (resolvedFamilies.has(family.toLowerCase())) continue
    const familySubkey = `${APPMODEL_ROOT}\\Families\\${family}`
    const res = await query(['query', `HKCU\\${familySubkey}`]).catch(() => ({ code: null, stdout: '' }))
    if (res.code !== 0) continue
    const names = sortWindowsCodexPackageFullNames(parseWindowsAppModelFamilySubkeys(res.stdout, family), hostArch)
    for (const fullName of names) {
      const pkgSubkey = `${APPMODEL_ROOT}\\Packages\\${fullName}`
      const q = await query(['query', `HKCU\\${pkgSubkey}`, '/v', 'PackageRootFolder']).catch(() => ({ code: null, stdout: '' }))
      const root = q.code === 0 ? parseWindowsPackageRootFolder(q.stdout) : null
      if (root && win32.basename(root).toLowerCase() === fullName.toLowerCase()) {
        regLocations.push(root)
      } else {
        for (const pf of programFilesRoots) {
          regLocations.push(joinForPlatform('win32', pf, 'WindowsApps', fullName))
        }
      }
    }
  }
  return windowsCodexAppBinDirectoriesFromInstallLocations([...aliasLocations, ...regLocations])
}

async function readCodexAppBinDirectoriesAsync(platform, homePath, options) {
  if (platform === 'darwin') {
    const roots = [joinForPlatform('darwin', homePath, 'Applications'), '/Applications']
    return MACOS_CODEX_SUBDIRS.flatMap((sub) =>
      roots.flatMap((root) => MACOS_CODEX_APPS.map((app) => joinForPlatform('darwin', root, app, sub)))
    )
  }
  if (platform === 'win32') {
    return discoverWindowsCodexAppDirs(homePath, options)
  }
  return []
}

function canonicalizeShim(contents) {
  return String(contents || '')
    .replace(/^\uFEFF/, '')
    .split(/\r?\n/)
    .map((line) => line.trim())
    .filter((line) => line.length > 0)
    .join('\n')
}

function isPlainRelativeShimPath(spelled) {
  return !UNSAFE_SHIM_PATH.test(spelled) && !win32.isAbsolute(spelled)
}

/** Exact port of Orca's parseWindowsCmdShim: only exact known npm/pnpm shims are rewritten. */
function parseWindowsCmdShim(contents) {
  const canonical = canonicalizeShim(contents)
  const prog = NPM_PROG_NODE_SHIM.exec(canonical)?.groups
  if (prog?.script) {
    return isPlainRelativeShimPath(prog.script) ? { kind: 'node', script: prog.script } : null
  }
  const branched = BRANCHED_NODE_SHIM.exec(canonical)?.groups
  if (branched?.script) {
    if (branched.script !== branched.scriptElse || !isPlainRelativeShimPath(branched.script)) return null
    const nodePath = branched.nodePath
    if (nodePath === undefined) return { kind: 'node', script: branched.script }
    if (nodePath.includes('%') || branched.nodePathElse !== `${nodePath};%NODE_PATH%`) return null
    return { kind: 'node', script: branched.script, nodePathPrefix: nodePath }
  }
  for (const pattern of [NPM_DIRECT_SHIM, PNPM_DIRECT_SHIM]) {
    const target = pattern.exec(canonical)?.groups?.target
    if (target) {
      return isPlainRelativeShimPath(target) ? { kind: 'direct', target } : null
    }
  }
  return null
}

async function statFileAsync(filePath, fsOps) {
  try {
    const info = await fsOps.stat(filePath)
    return info.isFile() ? info : null
  } catch {
    return null
  }
}

async function probeWindowsShimNodeAsync(directory, env, fsOps) {
  const sibling = joinForPlatform('win32', directory, 'node.exe')
  if (await statFileAsync(sibling, fsOps)) return { found: sibling, nonExeWinner: false }

  const pathKey = firstEnvKey(env, 'PATH')
  const pathValue = (pathKey ? env[pathKey] : '') || ''
  const pathExtKey = firstEnvKey(env, 'PATHEXT')
  const pathExtValue = (pathExtKey ? env[pathExtKey] : '') || DEFAULT_PATHEXT
  const extensions = pathExtValue
    .split(';')
    .map((e) => e.trim().toLowerCase())
    .filter((e) => e.startsWith('.'))

  for (const entry of splitAbsolutePath(pathValue, 'win32', ';')) {
    for (const extension of extensions) {
      const candidate = joinForPlatform('win32', entry, `node${extension}`)
      if (!(await statFileAsync(candidate, fsOps))) continue
      if (extension === '.exe') return { found: candidate, nonExeWinner: false }
      return { found: null, nonExeWinner: true }
    }
  }
  return { found: null, nonExeWinner: false }
}

function getWindowsComSpec(env = process.env) {
  const comSpec = readEnvValue(env, ['ComSpec', 'COMSPEC'])
  if (comSpec && isLocalWindowsDrivePath(comSpec)) return comSpec
  const systemRoot = readEnvValue(env, ['SystemRoot', 'WINDIR']) || 'C:\\Windows'
  return win32.join(systemRoot, 'System32', 'cmd.exe')
}

function hasUnsafeWindowsBatchSyntax(value) {
  return UNSAFE_WINDOWS_BATCH_SYNTAX.test(String(value))
}

function assertWindowsCmdSafeTokens(values) {
  if (values.some(hasUnsafeWindowsBatchSyntax)) {
    throw Object.assign(new Error(WINDOWS_BATCH_UNSAFE_ARGUMENTS_ERROR), {
      code: WINDOWS_BATCH_UNSAFE_ARGUMENTS_ERROR,
    })
  }
}

/** Exact port of Orca's getSpawnArgsForWindows (no shell:true; cmd /d /c @ protects spaced paths). */
function getSpawnArgsForWindows(command, args = [], options = {}) {
  const platform = options.platform ?? process.platform
  if (platform === 'win32' && /\.(cmd|bat)$/i.test(command)) {
    assertWindowsCmdSafeTokens([command, ...args])
    return {
      spawnCmd: getWindowsComSpec(options.env),
      spawnArgs: ['/d', '/c', '@', command, ...args],
    }
  }
  return { spawnCmd: command, spawnArgs: [...args] }
}

/** Pair a script CLI with its sibling node directory on PATH (from Orca cliRuntimePathPairing). */
async function withCliRuntimeOnPathAsync(commandPath, env, options = {}) {
  const platform = options.platform ?? process.platform
  const fsOps = options.fsOps ?? defaultFsOps()
  if (!isAbsoluteForPlatform(platform, commandPath)) return env
  const commandDir = dirnameForPlatform(platform, commandPath)
  const siblingNode = await firstRunnableAsync(platform, [commandDir], getExecutableNames(platform, 'node'), fsOps)
  if (!siblingNode) return env
  const head = await fsOps.readHead(commandPath, NATIVE_EXECUTABLE_HEAD_BYTES).catch(() => null)
  if (hasNativeExecutableMagic(head)) return env

  const pathKey = platform === 'win32' ? (firstEnvKey(env, 'PATH') || 'Path') : 'PATH'
  const delim = platform === 'win32' ? ';' : ':'
  const segments = splitPath(env[pathKey], platform, delim)
  const altKeys = platform === 'win32'
    ? Object.keys(env).filter((k) => k !== pathKey && k.toLowerCase() === pathKey.toLowerCase())
    : []
  if (segments[0] === commandDir && altKeys.length === 0) return env
  const next = [commandDir, ...segments.filter((s) => s !== commandDir)].join(delim)
  const paired = { ...env, [pathKey]: next }
  for (const k of altKeys) delete paired[k]
  return paired
}

async function resolveNodeBinaryPosixAsync(scriptPath, { platform, homePath, env, pathEnv, systemDirs, fsOps }) {
  const scriptDir = dirnameForPlatform(platform, scriptPath)
  const sibling = await firstRunnableAsync(platform, [scriptDir], ['node'], fsOps)
  if (sibling) return sibling

  const pathDirs = splitAbsolutePath(pathEnv ?? env?.PATH ?? null, platform)
  const fromPath = await firstRunnableAsync(platform, pathDirs, ['node'], fsOps)
  if (fromPath) return fromPath

  const fnmDirs = await fnmDefaultAliasDirectoriesAsync(platform, homePath, env, fsOps)
  const fallbackDirs = [
    ...(await nvmVersionDirectoriesAsync(platform, homePath, fsOps)),
    ...getBaseVersionManagerDirectories(platform, homePath, env, fnmDirs),
    ...(systemDirs !== undefined ? systemDirs : getSystemCliInstallDirectories(platform, homePath)),
  ]
  return firstRunnableAsync(platform, fallbackDirs, ['node'], fsOps)
}

/**
 * Find the CLI executable for `chatgpt-plan` or `claude-plan` and resolve it into a direct argv array.
 * Handles macOS/Linux version managers + Homebrew + desktop app fallback, and Windows PATH + npm/pnpm/Codex
 * desktop app + .cmd shim unwrapping (falling back to windows-batch-spawn.ts when unrecognized).
 */
async function resolvePlanExecutable(provider, options = {}) {
  const spec = getPlanSpec(provider)
  if (!spec) throw Object.assign(new Error(`unknown plan provider: ${provider}`), { code: 'unknown-provider' })

  const platform = options.platform ?? process.platform
  const env = options.env ?? process.env
  const homePath = options.homePath ?? os.homedir()
  const fsOps = options.fsOps ?? defaultFsOps()
  const pathEnv =
    options.pathEnv !== undefined
      ? options.pathEnv
      : readEnvValue(env, ['PATH', 'Path']) ?? ''
  const names = getExecutableNames(platform, spec.cli)

  // 1. PATH (strictly absolute entries only — never search cwd or relative folders like ./node_modules/.bin).
  let foundPath = await firstRunnableAsync(platform, splitAbsolutePath(pathEnv, platform), names, fsOps)

  // 2. Version managers, package managers, and system install dirs (Dock/GUI apps miss terminal PATH).
  if (!foundPath) {
    const fnmDirs = await fnmDefaultAliasDirectoriesAsync(platform, homePath, env, fsOps)
    const nvmDirs = await nvmVersionDirectoriesAsync(platform, homePath, fsOps)
    const vmDirs = getBaseVersionManagerDirectories(platform, homePath, env, fnmDirs)
    const sysDirs = options.systemDirs !== undefined ? options.systemDirs : getSystemCliInstallDirectories(platform, homePath)
    foundPath = await firstRunnableAsync(platform, [...nvmDirs, ...vmDirs, ...sysDirs], names, fsOps)
  }

  // 3. Codex desktop app bundle fallback (macOS ChatGPT.app / Codex.app, Windows MSIX).
  if (!foundPath && spec.cli === 'codex') {
    const appDirs =
      options.codexAppDirs !== undefined
        ? options.codexAppDirs
        : await readCodexAppBinDirectoriesAsync(platform, homePath, {
            env,
            arch: options.arch,
            regQuery: options.regQuery,
            fsOps,
          })
    foundPath = await firstRunnableAsync(platform, appDirs, names, fsOps)
  }

  if (!foundPath) {
    return { foundPath: null, command: [], envPatch: {}, isBatchWrapper: false, brokenReason: null }
  }

  // 4. Resolve .cmd/.bat shims on Windows, or Node shebangs on POSIX.
  if (platform === 'win32') {
    if (/\.cmd$/i.test(foundPath)) {
      const info = await statFileAsync(foundPath, fsOps)
      if (info && info.size <= MAX_SHIM_BYTES) {
        const contents = await fsOps.readFile(foundPath, 'utf8').catch(() => '')
        const parsed = parseWindowsCmdShim(contents)
        if (parsed) {
          const dir = dirnameForPlatform('win32', foundPath)
          if (parsed.kind === 'direct') {
            const target = resolveForPlatform('win32', dir, parsed.target)
            const lower = target.toLowerCase()
            if (DIRECT_TARGET_EXTENSIONS.some((ext) => lower.endsWith(ext)) && (await statFileAsync(target, fsOps))) {
              return { foundPath, command: [target], envPatch: {}, isBatchWrapper: false, brokenReason: null }
            }
            return { foundPath, command: [], envPatch: {}, isBatchWrapper: false, brokenReason: 'missing-shim-target' }
          }
          // Node JS shim
          const script = resolveForPlatform('win32', dir, parsed.script)
          if (!(await statFileAsync(script, fsOps))) {
            return { foundPath, command: [], envPatch: {}, isBatchWrapper: false, brokenReason: 'missing-shim-target' }
          }
          const nodeProbe = await probeWindowsShimNodeAsync(dir, env, fsOps)
          if (nodeProbe.found) {
            const envPatch = {}
            if (parsed.nodePathPrefix) {
              const existingKey = firstEnvKey(env, 'NODE_PATH')
              const existing = existingKey ? env[existingKey] : ''
              envPatch.NODE_PATH = existing ? `${parsed.nodePathPrefix};${existing}` : parsed.nodePathPrefix
            }
            return {
              foundPath,
              command: [nodeProbe.found, script],
              envPatch,
              isBatchWrapper: false,
              brokenReason: null,
            }
          }
          if (!nodeProbe.nonExeWinner) {
            // Known npm/pnpm Node shim with no node.exe anywhere on sibling dir or PATH.
            return { foundPath, command: [], envPatch: {}, isBatchWrapper: false, brokenReason: 'missing-node' }
          }
        }
      }
    }
    if (/\.(cmd|bat)$/i.test(foundPath)) {
      try {
        const { spawnCmd, spawnArgs } = getSpawnArgsForWindows(foundPath, [], { platform: 'win32', env })
        return {
          foundPath,
          command: [spawnCmd, ...spawnArgs],
          envPatch: {},
          isBatchWrapper: true,
          brokenReason: null,
        }
      } catch (err) {
        return {
          foundPath,
          command: [],
          envPatch: {},
          isBatchWrapper: false,
          brokenReason: err?.code || 'unsafe-batch-path',
        }
      }
    }
    return { foundPath, command: [foundPath], envPatch: {}, isBatchWrapper: false, brokenReason: null }
  }

  // POSIX: if it's a `#!/usr/bin/env node` script, resolve its node binary explicitly so
  // both desktop and Java backend (launched from macOS Dock without shell PATH) can run it.
  const head = await fsOps.readHead(foundPath, 128).catch(() => null)
  if (head && !hasNativeExecutableMagic(head)) {
    const firstLine = Buffer.from(head).toString('utf8')
    if (NODE_ENV_SHEBANG_RE.test(firstLine)) {
      const nodeBin = await resolveNodeBinaryPosixAsync(foundPath, {
        platform,
        homePath,
        env,
        pathEnv,
        systemDirs: options.systemDirs,
        fsOps,
      })
      if (!nodeBin) {
        return { foundPath, command: [], envPatch: {}, isBatchWrapper: false, brokenReason: 'missing-node' }
      }
      return { foundPath, command: [nodeBin, foundPath], envPatch: {}, isBatchWrapper: false, brokenReason: null }
    }
  }

  return { foundPath, command: [foundPath], envPatch: {}, isBatchWrapper: false, brokenReason: null }
}

/** Parse the first semver `X.Y.Z[-pre]` from CLI `--version` output. */
function parseVersionFromOutput(text) {
  const m = /\b(\d+\.\d+\.\d+(?:-[0-9A-Za-z.-]+)?)\b/.exec(String(text || ''))
  return m ? m[1] : null
}

/** Compare semver strings `a` and `b`. Returns -1, 0, or 1. */
function compareSemver(a, b) {
  const parse = (v) => {
    const [core, pre = ''] = String(v).trim().replace(/^v/i, '').split('-', 2)
    const parts = core.split('.').map((n) => Number.parseInt(n, 10) || 0)
    return { parts: [parts[0] || 0, parts[1] || 0, parts[2] || 0], pre }
  }
  const pa = parse(a)
  const pb = parse(b)
  for (let i = 0; i < 3; i++) {
    if (pa.parts[i] !== pb.parts[i]) return pa.parts[i] < pb.parts[i] ? -1 : 1
  }
  if (!pa.pre && !pb.pre) return 0
  if (!pa.pre) return 1
  if (!pb.pre) return -1
  const aIds = pa.pre.split('.')
  const bIds = pb.pre.split('.')
  for (let i = 0; i < Math.max(aIds.length, bIds.length); i++) {
    if (aIds[i] === undefined) return -1
    if (bIds[i] === undefined) return 1
    const aNum = /^\d+$/.test(aIds[i]) ? Number(aIds[i]) : null
    const bNum = /^\d+$/.test(bIds[i]) ? Number(bIds[i]) : null
    if (aNum !== null && bNum !== null) {
      if (aNum !== bNum) return aNum < bNum ? -1 : 1
    } else if (aNum !== null) {
      return -1
    } else if (bNum !== null) {
      return 1
    } else if (aIds[i] !== bIds[i]) {
      return aIds[i] < bIds[i] ? -1 : 1
    }
  }
  return 0
}

function buildPlanSpawnArgs(resolved, extraArgs = []) {
  if (!resolved?.command?.length) {
    throw Object.assign(new Error('plan command not available'), { code: 'not_installed' })
  }
  if (resolved.isBatchWrapper) {
    assertWindowsCmdSafeTokens(extraArgs)
  }
  return {
    spawnCmd: resolved.command[0],
    spawnArgs: [...resolved.command.slice(1), ...extraArgs],
  }
}

function isProcessGroupAlive(pgid) {
  if (!pgid || !Number.isInteger(pgid) || pgid <= 0) return false
  try {
    process.kill(-pgid, 0)
    return true
  } catch (err) {
    return err?.code === 'EPERM'
  }
}

/**
 * Create and verify the isolated per-plan home directory.
 * Rejects symlinks (without touching symlink targets) and enforces 0o700 on POSIX.
 */
async function ensureIsolatedHome(dir, platform = process.platform) {
  if (!dir || typeof dir !== 'string') {
    throw Object.assign(new Error('own AI plan: broken'), { code: 'broken' })
  }
  const parentDir = path.dirname(dir)
  for (const checkPath of [parentDir, dir]) {
    try {
      const info = await fsp.lstat(checkPath)
      if (info.isSymbolicLink() || !info.isDirectory()) {
        throw Object.assign(new Error('own AI plan: broken'), { code: 'broken' })
      }
    } catch (err) {
      if (err?.code === 'broken') throw err
      if (err?.code !== 'ENOENT') {
        throw Object.assign(new Error('own AI plan: broken'), { code: 'broken' })
      }
    }
  }
  await fsp.mkdir(dir, { recursive: true, mode: 0o700 })
  const info = await fsp.lstat(dir)
  if (info.isSymbolicLink() || !info.isDirectory()) {
    throw Object.assign(new Error('own AI plan: broken'), { code: 'broken' })
  }
  if (platform !== 'win32') {
    await fsp.chmod(dir, 0o700)
    const after = await fsp.lstat(dir)
    if ((after.mode & 0o777) !== 0o700) {
      throw Object.assign(new Error('own AI plan: broken'), { code: 'broken' })
    }
  }
}

/**
 * Stop a spawned child and its entire process group (POSIX) or tree (Windows).
 * On POSIX, checks the process group even if the leader already exited, escalates to SIGKILL
 * after graceMs if any member survived SIGTERM, and waits until the group is confirmed gone (ESRCH).
 */
async function terminateProcessTree(
  target,
  platform = process.platform,
  { spawnImpl = spawn, graceMs = 350, killWaitMs = 1000 } = {}
) {
  if (!target) return
  const child = target.child || target
  const pid = target.pid ?? child?.pid ?? null
  const pgid = target.pgid ?? (platform !== 'win32' ? pid : null)

  if (platform === 'win32') {
    // Once the program has ended, Windows may give its number to an unrelated one: never kill by number then.
    const ended = Boolean(child) && (child.exitCode != null || child.signalCode != null)
    if (pid && !ended) {
      await new Promise((resolve) => {
        try {
          const systemRoot = process.env.SystemRoot || process.env.WINDIR || 'C:\\Windows'
          const killer = spawnImpl(
            win32.join(systemRoot, 'System32', 'taskkill.exe'),
            ['/pid', String(pid), '/T', '/F'],
            { stdio: 'ignore', windowsHide: true }
          )
          killer.on('error', () => resolve())
          killer.on('close', () => resolve())
        } catch {
          resolve()
        }
      })
    }
    try { child?.kill?.() } catch { /* already exited */ }
    return
  }

  const leaderAlive = Boolean(child && child.exitCode === null && child.signalCode === null)
  const groupAlive = () => (pgid ? isProcessGroupAlive(pgid) : (child && child.exitCode === null && child.signalCode === null))

  if (!leaderAlive && !groupAlive()) return

  const sendSignal = (sig) => {
    if (pgid) {
      try {
        process.kill(-pgid, sig)
        return
      } catch {
        // Process group already gone or not a group leader; fall back to direct child.
      }
    }
    try { child?.kill?.(sig) } catch { /* already exited */ }
  }

  sendSignal('SIGTERM')

  const waitUntilDead = async (maxMs) => {
    const deadline = Date.now() + maxMs
    while (Date.now() < deadline) {
      if (!groupAlive() && (!child || child.exitCode !== null || child.signalCode !== null)) return true
      // eslint-disable-next-line no-await-in-loop
      await new Promise((resolve) => setTimeout(resolve, 20))
    }
    return !groupAlive() && (!child || child.exitCode !== null || child.signalCode !== null)
  }

  if (await waitUntilDead(graceMs)) return

  sendSignal('SIGKILL')
  await waitUntilDead(killWaitMs)
}

/**
 * Report the end of a child once: normally on `close` (all output read), or graceMs after `exit` when something the
 * child started still holds its output open and `close` would never come.
 */
function onProcessEnd(child, done, graceMs = 300) {
  let ended = false
  let timer = null
  const end = (code) => {
    if (ended) return
    ended = true
    clearTimeout(timer)
    done(code)
  }
  child.on('close', end)
  child.on('exit', (code) => { if (!ended) timer = setTimeout(() => end(code), graceMs) })
}

function runShortProcess(
  spawnCmd,
  spawnArgs,
  {
    env,
    cwd,
    timeoutMs = DEFAULT_PROBE_TIMEOUT_MS,
    spawnImpl = spawn,
    platform = process.platform,
    signal = null,
    onTrackProcess = null,
  } = {}
) {
  if (signal?.aborted) {
    return Promise.resolve({ code: null, stdout: '', stderr: '', aborted: true })
  }
  return new Promise((resolvePromise) => {
    let settled = false
    let stdout = ''
    let stderr = ''
    let child
    try {
      child = spawnImpl(spawnCmd, spawnArgs, {
        env,
        ...(cwd ? { cwd } : {}),
        stdio: ['ignore', 'pipe', 'pipe'],
        windowsHide: true,
        detached: platform !== 'win32',
      })
    } catch (error) {
      resolvePromise({ code: null, stdout: '', stderr: '', error })
      return
    }
    const entry = { child, pid: child.pid ?? null, pgid: platform !== 'win32' ? (child.pid ?? null) : null }
    const untrack = onTrackProcess ? onTrackProcess(entry) : null
    child.stdout?.setEncoding('utf8')
    child.stderr?.setEncoding('utf8')

    const finish = async (result, shouldKill = false) => {
      if (settled) return
      settled = true
      clearTimeout(timer)
      signal?.removeEventListener('abort', onAbort)
      try { child.stdout?.destroy?.() } catch { /* ignore */ }
      try { child.stderr?.destroy?.() } catch { /* ignore */ }
      if (shouldKill || (entry.pgid && isProcessGroupAlive(entry.pgid))) {
        await terminateProcessTree(entry, platform, { spawnImpl })
      }
      untrack?.()
      resolvePromise(result)
    }

    const onAbort = () => {
      void finish({ code: null, stdout, stderr, aborted: true }, true)
    }

    const timer = setTimeout(() => {
      void finish({ code: null, stdout, stderr, timedOut: true }, true)
    }, timeoutMs)

    child.stdout?.on('data', (chunk) => {
      if (stdout.length < 8192) stdout += chunk
    })
    child.stderr?.on('data', (chunk) => {
      if (stderr.length < 8192) stderr += chunk
    })
    child.on('error', (error) => { void finish({ code: null, stdout, stderr, error }, true) })
    onProcessEnd(child, (code) => { void finish({ code, stdout, stderr }, false) })

    if (signal?.aborted) onAbort()
    else signal?.addEventListener('abort', onAbort, { once: true })
  })
}

/**
 * Discover and version-check one plan CLI (`chatgpt-plan` or `claude-plan`).
 * Never reads any credentials or touches `~/.codex` / `~/.claude`.
 */
async function probePlanProgram(provider, options = {}) {
  const spec = getPlanSpec(provider)
  if (!spec) throw Object.assign(new Error(`unknown plan provider: ${provider}`), { code: 'unknown-provider' })

  const platform = options.platform ?? process.platform
  const dataDir = options.dataDir ?? ''
  const home = options.profileHome || (dataDir ? getPlanHomeDir(dataDir, provider, platform) : '')
  const resolved = await resolvePlanExecutable(provider, options)

  if (!resolved.foundPath) {
    return {
      provider,
      program: 'not_installed',
      minVersion: spec.minVersion,
      command: [],
      home,
    }
  }
  if (resolved.brokenReason || !resolved.command.length) {
    return {
      provider,
      program: 'broken',
      minVersion: spec.minVersion,
      command: [],
      home,
    }
  }

  let spawnCmd
  let spawnArgs
  try {
    ;({ spawnCmd, spawnArgs } = buildPlanSpawnArgs(resolved, ['--version']))
  } catch {
    return {
      provider,
      program: 'broken',
      minVersion: spec.minVersion,
      command: [],
      home,
    }
  }

  if (home) {
    try {
      await ensureIsolatedHome(home, platform)
    } catch {
      return {
        provider,
        program: 'broken',
        minVersion: spec.minVersion,
        command: [],
        home,
      }
    }
  }

  const isolatedOverride = home
    ? (provider === 'chatgpt-plan' ? { CODEX_HOME: home } : { CLAUDE_CONFIG_DIR: home })
    : {}
  const baseEnv = buildCleanPlanEnv(options.env ?? process.env, {
    ...(resolved.envPatch || {}),
    ...(options.pathEnv !== undefined ? { [platform === 'win32' ? 'Path' : 'PATH']: options.pathEnv } : {}),
    ...isolatedOverride,
  }, platform)
  const probeEnv = await withCliRuntimeOnPathAsync(resolved.foundPath, baseEnv, {
    platform,
    fsOps: options.fsOps,
  })

  const runVersion = options.runVersion || ((cmd, args, env) =>
    runShortProcess(cmd, args, {
      env,
      cwd: home || undefined,
      timeoutMs: options.probeTimeoutMs ?? DEFAULT_PROBE_TIMEOUT_MS,
      spawnImpl: options.spawnImpl,
      platform,
      signal: options.signal,
      onTrackProcess: options.onTrackProcess,
    }))

  const result = await runVersion(spawnCmd, spawnArgs, probeEnv)
  if (result.aborted) {
    throw Object.assign(new Error('own AI plan: cancelled'), { code: 'cancelled' })
  }
  if (result.error || result.timedOut || result.code !== 0) {
    return {
      provider,
      program: 'broken',
      minVersion: spec.minVersion,
      command: [],
      home,
      ...(result.timedOut && !result.error
        ? {
            timedOut: true,
            foundPath: resolved.foundPath,
            resolvedCommand: resolved.command,
          }
        : {}),
    }
  }

  const version = parseVersionFromOutput(result.stdout) || parseVersionFromOutput(result.stderr)
  if (!version) {
    return {
      provider,
      program: 'broken',
      minVersion: spec.minVersion,
      command: [],
      home,
    }
  }

  const program = compareSemver(version, spec.minVersion) < 0 ? 'outdated' : 'ok'
  return {
    provider,
    program,
    version,
    minVersion: spec.minVersion,
    foundPath: resolved.foundPath,
    command: resolved.command,
    home,
    ...(resolved.envPatch && Object.keys(resolved.envPatch).length ? { envPatch: resolved.envPatch } : {}),
    ...(resolved.isBatchWrapper ? { isBatchWrapper: true } : {}),
  }
}

async function probeAllPlanPrograms(options = {}) {
  const entries = await Promise.all(
    PLAN_PROVIDERS.map(async (provider) => [provider, await probePlanProgram(provider, options)])
  )
  return Object.fromEntries(entries)
}

module.exports = {
  PLAN_PROVIDERS,
  PLAN_SPECS,
  WINDOWS_BATCH_UNSAFE_ARGUMENTS_ERROR,
  isPlanProvider,
  getPlanSpec,
  getPlanHomeDir,
  buildCleanPlanEnv,
  isStrictAbsolutePath,
  splitPath,
  splitAbsolutePath,
  getExecutableNames,
  parseWindowsCmdShim,
  getSpawnArgsForWindows,
  assertWindowsCmdSafeTokens,
  withCliRuntimeOnPathAsync,
  parseVersionFromOutput,
  compareSemver,
  sortWindowsCodexPackageFullNames,
  parseWindowsAppModelFamilySubkeys,
  parseWindowsPackageRootFolder,
  isProcessGroupAlive,
  onProcessEnd,
  ensureIsolatedHome,
  terminateProcessTree,
  resolvePlanExecutable,
  buildPlanSpawnArgs,
  probePlanProgram,
  probeAllPlanPrograms,
}
