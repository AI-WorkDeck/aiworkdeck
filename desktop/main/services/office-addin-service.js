// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Built-in Microsoft Office (Word / Excel / PowerPoint) add-in installer for the desktop app (dev-board#71).
//
// - macOS: writes the brand's site-matched manifest atomically into each Office app's wef folder
//   (`~/Library/Containers/com.microsoft.{Word,Excel,Powerpoint}/Data/Documents/wef/<name>-manifest.xml`),
//   matching office-addin/installer/mac/main.swift.
//   Passive `getStatus()` reads ONLY `office-addin-state.json` and never touches ~/Library/Containers
//   (both before first install and after restarting the app), so opening Settings never triggers TCC
//   prompts (WWDC23 10053 resets App Data permission on quit). Only explicit user actions (install,
//   retry, uninstall) touch the Office container folders. Before overwriting or deleting a file, we
//   verify its `<Id>` matches our brand's add-in ID; foreign or unreadable files and symlinks are
//   preserved and reported as conflicts.
// - Windows: writes `%LOCALAPPDATA%\<asciiName>\OfficeAddin\manifest.xml` and sets
//   `HKCU\Software\Microsoft\Office\16.0\WEF\Developer\<addinId>` via `reg.exe` (zero UAC / zero SmartScreen).
//   Registry reads use `reg.exe export` (UTF-16LE BOM `.reg` format) so non-ASCII usernames (e.g. Chinese)
//   are decoded losslessly regardless of Windows ANSI/OEM code page. If the registry value already points
//   to another path (e.g. developer sideload), we leave it untouched and report `EXTERNAL_REGISTRATION`.
// - Brands without optional `ids.office.addinId` report `{ supported: false }` without erroring.

const crypto = require('node:crypto')
const fs = require('node:fs')
const os = require('node:os')
const path = require('node:path')
const { execFile, execFileSync } = require('node:child_process')

const MAC_HOSTS = Object.freeze([
  { id: 'word', name: 'Word', bundleId: 'com.microsoft.Word', appBundle: 'Microsoft Word.app' },
  { id: 'excel', name: 'Excel', bundleId: 'com.microsoft.Excel', appBundle: 'Microsoft Excel.app' },
  { id: 'powerpoint', name: 'PowerPoint', bundleId: 'com.microsoft.Powerpoint', appBundle: 'Microsoft PowerPoint.app' },
])

const WIN_WEF_DEV_KEY = 'HKCU\\Software\\Microsoft\\Office\\16.0\\WEF\\Developer'
const WIN_OFFICE_PROBE_KEYS = Object.freeze([
  'HKCU\\Software\\Microsoft\\Office\\16.0',
  'HKLM\\SOFTWARE\\Microsoft\\Office\\16.0',
  'HKLM\\SOFTWARE\\WOW6432Node\\Microsoft\\Office\\16.0',
])
const MAC_PRIVACY_URLS = Object.freeze([
  'x-apple.systempreferences:com.apple.preference.security?Privacy_FilesAndFolders',
  'x-apple.systempreferences:com.apple.preference.security?Privacy',
])

const STATE_FILE_NAME = 'office-addin-state.json'

function getBrandModule() {
  return require('../brand')
}

function getAwdHomeModule() {
  return require('../awd-home')
}

function getElectronShell() {
  try {
    return require('electron').shell
  } catch (_) {
    return null
  }
}

function sha256(text) {
  return crypto.createHash('sha256').update(String(text || ''), 'utf8').digest('hex')
}

function enabledSiteIds(brand) {
  const sites = (brand && brand.sites) || {}
  const order = ['cn', 'intl'].filter((id) => sites[id] && sites[id].enabled)
  const def = sites.default
  return order.sort((a, b) => (b === def ? 1 : 0) - (a === def ? 1 : 0))
}

function readChosenSiteFile(dataDir, fsMod) {
  try {
    const raw = fsMod.readFileSync(path.join(dataDir, 'site.json'), 'utf8')
    const site = JSON.parse(raw).site
    return typeof site === 'string' && /^[a-z0-9][a-z0-9_-]{0,31}$/.test(site) ? site : null
  } catch (_) {
    return null
  }
}

function readStateFile(dataDir, fsMod) {
  try {
    const raw = fsMod.readFileSync(path.join(dataDir, STATE_FILE_NAME), 'utf8')
    const parsed = JSON.parse(raw)
    return parsed && typeof parsed === 'object' ? parsed : null
  } catch (_) {
    return null
  }
}

function writeStateFile(dataDir, state, fsMod) {
  try {
    fsMod.mkdirSync(dataDir, { recursive: true })
    const file = path.join(dataDir, STATE_FILE_NAME)
    const tmp = `${file}.${process.pid}.${Date.now()}.tmp`
    fsMod.writeFileSync(tmp, JSON.stringify(state, null, 2), 'utf8')
    fsMod.renameSync(tmp, file)
  } catch (_) {
    // Non-fatal: explicit actions always reconcile against disk/registry
  }
}

function removeStateFile(dataDir, fsMod) {
  try {
    fsMod.rmSync(path.join(dataDir, STATE_FILE_NAME), { force: true })
  } catch (_) {
    // ignore
  }
}

function extractAddinId(xml) {
  const m = /<Id\b[^>]*>\s*([^<\s]+)\s*<\/Id>/i.exec(String(xml || ''))
  return m ? m[1].trim() : ''
}

function extractSourceLocation(xml) {
  const text = String(xml || '')
  const m1 = /<SourceLocation\b[^>]*\bDefaultValue="([^"]+)"/i.exec(text)
  if (m1) return m1[1]
  const m2 = /<bt:Url\b[^>]*\bid="Taskpane\.Url"[^>]*\bDefaultValue="([^"]+)"/i.exec(text)
  return m2 ? m2[1] : ''
}

function detectSiteFromXml(xml, brand) {
  const src = extractSourceLocation(xml)
  if (!src) return null
  let origin = ''
  try {
    origin = new URL(src).origin.toLowerCase()
  } catch (_) {
    return null
  }
  for (const id of enabledSiteIds(brand)) {
    const cloud = brand.sites[id] && brand.sites[id].hosts && brand.sites[id].hosts.cloudBackend
    if (!cloud) continue
    try {
      if (new URL(cloud).origin.toLowerCase() === origin) return id
    } catch (_) {
      // ignore invalid URL
    }
  }
  return 'unknown'
}

function isBrandSiteManifest(xml, brand) {
  const siteId = detectSiteFromXml(xml, brand)
  return Boolean(siteId && siteId !== 'unknown' && enabledSiteIds(brand).includes(siteId))
}

function manifestFileNameOf(brand) {
  const office = (brand && brand.ids && brand.ids.office) || {}
  return `${office.wpsAddinName || brand.id}-manifest.xml`
}

function addinIdOf(brand) {
  return String((brand && brand.ids && brand.ids.office && brand.ids.office.addinId) || '').trim()
}

function winDirNameOf(brand) {
  return String((brand && brand.name && brand.name.ascii) || brand.id || 'OfficeAddin').trim()
}

function atomicWriteUtf8(dstPath, content, fsMod) {
  const dir = path.dirname(dstPath)
  fsMod.mkdirSync(dir, { recursive: true })
  const tmp = path.join(dir, `.${path.basename(dstPath)}.${process.pid}.${Date.now()}.tmp`)
  try {
    fsMod.writeFileSync(tmp, content, 'utf8')
    fsMod.renameSync(tmp, dstPath)
  } catch (err) {
    try { fsMod.rmSync(tmp, { force: true }) } catch (_) { /* ignore */ }
    throw err
  }
}

function isPermError(err) {
  return Boolean(err && (err.code === 'EPERM' || err.code === 'EACCES'))
}

/**
 * Inspect an existing manifest file before overwriting or deleting it.
 * - Missing (`ENOENT`) -> `{ exists: false, owned: true }`
 * - Symlink / non-regular file -> `{ exists: true, owned: false, reason: 'SYMLINK' | 'NOT_A_FILE' }`
 * - Regular file whose `<Id>` matches `expectedAddinId` -> `{ exists: true, owned: true, xml }`
 * - Regular file with another `<Id>` or missing/unparseable `<Id>` -> `{ exists: true, owned: false, reason: 'FOREIGN_MANIFEST' }`
 * Permission errors (`EPERM`/`EACCES`) are rethrown so macOS TCC denial is handled accurately.
 */
function inspectManifestOwnership(filePath, expectedAddinId, fsMod) {
  let st
  try {
    st = fsMod.lstatSync(filePath)
  } catch (err) {
    if (err && err.code === 'ENOENT') return { exists: false, owned: true, xml: null }
    throw err
  }
  if (st.isSymbolicLink()) return { exists: true, owned: false, reason: 'SYMLINK', xml: null }
  if (!st.isFile()) return { exists: true, owned: false, reason: 'NOT_A_FILE', xml: null }

  let xml
  try {
    xml = fsMod.readFileSync(filePath, 'utf8')
  } catch (err) {
    if (isPermError(err)) throw err
    return { exists: true, owned: false, reason: 'UNREADABLE', xml: null }
  }
  const foundId = extractAddinId(xml)
  if (!foundId || !expectedAddinId || foundId.toLowerCase() !== expectedAddinId.toLowerCase()) {
    return { exists: true, owned: false, reason: 'FOREIGN_MANIFEST', xml: null }
  }
  return { exists: true, owned: true, xml }
}

function execFileAsync(file, args, options = {}) {
  return new Promise((resolve, reject) => {
    execFile(file, args, { windowsHide: true, timeout: 15000, ...options }, (err, stdout, stderr) => {
      if (err) {
        err.stdout = stdout
        err.stderr = stderr
        return reject(err)
      }
      resolve({ stdout: String(stdout || ''), stderr: String(stderr || '') })
    })
  })
}

const REG_HIVE_ALIASES = Object.freeze([
  ['HKCU\\', 'HKEY_CURRENT_USER\\'],
  ['HKLM\\', 'HKEY_LOCAL_MACHINE\\'],
  ['HKCR\\', 'HKEY_CLASSES_ROOT\\'],
  ['HKU\\', 'HKEY_USERS\\'],
  ['HKCC\\', 'HKEY_CURRENT_CONFIG\\'],
])

function normalizeWinRegKey(key) {
  let k = String(key || '').trim().replace(/\//g, '\\').replace(/\\+$/, '')
  const upper = k.toUpperCase()
  for (const [shortPrefix, longPrefix] of REG_HIVE_ALIASES) {
    if (upper === shortPrefix.slice(0, -1)) return longPrefix.slice(0, -1).toLowerCase()
    if (upper.startsWith(shortPrefix)) {
      k = longPrefix + k.slice(shortPrefix.length)
      break
    }
  }
  return k.toLowerCase()
}

function unescapeRegQuoted(raw) {
  let out = ''
  for (let i = 0; i < raw.length; i++) {
    if (raw[i] === '\\' && i + 1 < raw.length) {
      i += 1
      out += raw[i]
    } else {
      out += raw[i]
    }
  }
  return out
}

function decodeRegHexUtf16(hexPayload) {
  const bytes = hexPayload
    .split(',')
    .map((b) => b.trim())
    .filter(Boolean)
    .map((b) => parseInt(b, 16))
    .filter((n) => Number.isFinite(n))
  const buf = Buffer.from(bytes)
  return buf.toString('utf16le').replace(/\u0000+$/, '')
}

/**
 * Parse Windows Registry Editor Version 5.00 `.reg` export output (UTF-16LE BOM or UTF-8) into
 * `{ [valueName]: { type, value } }` for the exact `targetKey` section (ignoring subkeys).
 * Preserves full Unicode paths (e.g. Chinese usernames) regardless of Windows ANSI/OEM code page.
 */
function parseRegExportUtf16(input, targetKey = '') {
  let text = ''
  if (Buffer.isBuffer(input)) {
    if (input.length >= 2 && input[0] === 0xff && input[1] === 0xfe) {
      text = input.subarray(2).toString('utf16le')
    } else if (input.length >= 2 && input[0] === 0xfe && input[1] === 0xff) {
      const swapped = Buffer.from(input.subarray(2))
      swapped.swap16()
      text = swapped.toString('utf16le')
    } else {
      text = input.toString('utf8').replace(/^\uFEFF/, '')
    }
  } else {
    text = String(input || '').replace(/^\uFEFF/, '')
  }

  // Merge hex line continuations (lines ending with `,\\`)
  const rawLines = text.split(/\r?\n/)
  const lines = []
  for (let i = 0; i < rawLines.length; i++) {
    let cur = rawLines[i]
    while (/,\s*\\$/.test(cur) && i + 1 < rawLines.length) {
      cur = cur.replace(/\\$/, '') + rawLines[++i].trim()
    }
    lines.push(cur)
  }

  const wantedSection = targetKey ? normalizeWinRegKey(targetKey) : ''
  let activeSection = null
  const map = {}

  for (const rawLine of lines) {
    const line = rawLine.trim()
    if (!line || line.startsWith(';') || line.startsWith('Windows Registry Editor')) continue
    if (line.startsWith('[') && line.endsWith(']')) {
      const sec = normalizeWinRegKey(line.slice(1, -1))
      if (!wantedSection) {
        // If no targetKey given, capture the first section only
        activeSection = activeSection === null ? sec : '__SKIP__'
      } else {
        activeSection = sec === wantedSection ? sec : '__SKIP__'
      }
      continue
    }
    if (!activeSection || activeSection === '__SKIP__') continue

    let name = null
    let rhs = ''
    if (line.startsWith('@=')) {
      name = '(Default)'
      rhs = line.slice(2)
    } else if (line.startsWith('"')) {
      // Scan quoted value name handling escaped quotes/backslashes
      let idx = 1
      let escaped = false
      for (; idx < line.length; idx++) {
        const ch = line[idx]
        if (escaped) { escaped = false; continue }
        if (ch === '\\') { escaped = true; continue }
        if (ch === '"') break
      }
      if (idx >= line.length || line[idx + 1] !== '=') continue
      name = unescapeRegQuoted(line.slice(1, idx))
      rhs = line.slice(idx + 2)
    } else {
      continue
    }

    if (rhs.startsWith('"') && rhs.endsWith('"') && rhs.length >= 2) {
      map[name] = { type: 'REG_SZ', value: unescapeRegQuoted(rhs.slice(1, -1)) }
    } else if (/^hex\(2\):/i.test(rhs)) {
      map[name] = { type: 'REG_EXPAND_SZ', value: decodeRegHexUtf16(rhs.slice(7)) }
    } else if (/^dword:/i.test(rhs)) {
      map[name] = { type: 'REG_DWORD', value: `0x${rhs.slice(6).trim()}` }
    }
  }
  return map
}

/**
 * Legacy parser for `reg.exe query` output (retained for backwards compatibility with helpers/tests).
 * Runtime Windows code uses `reg.exe export` + `parseRegExportUtf16` for lossless Unicode support.
 */
function parseRegQueryValues(stdout) {
  const map = {}
  for (const rawLine of String(stdout || '').split(/\r?\n/)) {
    const line = rawLine.trim()
    if (!line || line.startsWith('HKEY_') || line.startsWith('End of search')) continue
    const match = /^(.+?)\s{2,}(REG_[A-Z0-9_]+)\s{2,}(.*)$/.exec(line)
    if (match) {
      map[match[1].trim()] = { type: match[2].trim(), value: match[3].trim() }
    }
  }
  return map
}

function findRegEntryCI(values, name) {
  if (!values || typeof values !== 'object' || !name) return null
  if (Object.prototype.hasOwnProperty.call(values, name)) return values[name]
  const lower = String(name).toLowerCase()
  for (const [k, v] of Object.entries(values)) {
    if (k.toLowerCase() === lower) return v
  }
  return null
}

function stripSurroundingQuotes(value) {
  const s = String(value || '').trim()
  if (s.length >= 2 && s.startsWith('"') && s.endsWith('"')) return s.slice(1, -1)
  return s
}

function normalizeWinPath(p) {
  return path.win32.normalize(String(p || '').trim().replace(/\//g, '\\')).toLowerCase()
}

/**
 * Verify that the legacy Windows Uninstall entry truly belongs to our standalone Office add-in
 * installer before removing either the Uninstall key or uninstall.exe.
 */
function isVerifiedLegacyStandaloneUninstaller(regValues, { brand, expectedUninstallExe }) {
  if (!regValues || typeof regValues !== 'object') return false
  const productName = String((brand && brand.name && brand.name.full) || '').trim()
  if (!productName || !expectedUninstallExe) return false
  const expectedDisplayName = `${productName} Office Add-in`
  const pubEntry = findRegEntryCI(regValues, 'Publisher')
  const dispEntry = findRegEntryCI(regValues, 'DisplayName')
  const uninstEntry = findRegEntryCI(regValues, 'UninstallString')
  const publisher = pubEntry && pubEntry.value
  const displayName = dispEntry && dispEntry.value
  const uninstallStr = uninstEntry && stripSurroundingQuotes(uninstEntry.value)
  if (!publisher || !displayName || !uninstallStr) return false
  return (
    publisher === productName &&
    displayName === expectedDisplayName &&
    normalizeWinPath(uninstallStr) === normalizeWinPath(expectedUninstallExe)
  )
}

function createOfficeAddinService(deps = {}) {
  const platform = deps.platform || process.platform
  const fsMod = deps.fs || fs
  const pathMod = deps.path || (platform === 'win32' && process.platform === 'win32' ? path.win32 : path)
  const homedir = deps.homedir || os.homedir()
  const env = deps.env || process.env
  const brandMod = deps.brandMod || getBrandModule()
  const brand = deps.brand || brandMod.brand
  const isPackaged = deps.isPackaged !== undefined ? Boolean(deps.isPackaged) : Boolean(brandMod.installed)
  const resourcesPath = deps.resourcesPath || process.resourcesPath || ''
  const desktopRoot = deps.desktopRoot || path.resolve(__dirname, '..', '..')
  const dataDir = deps.dataDir || getAwdHomeModule().dataDir(env)
  const runReg = deps.runReg || ((args) => execFileAsync('reg.exe', args))
  const shellApi = deps.shell || getElectronShell()
  const prepareScript = deps.prepareScript || path.join(desktopRoot, 'scripts', 'prepare-office-addin-manifests.mjs')

  const sites = enabledSiteIds(brand)
  const multiSite = sites.length > 1
  const addinId = addinIdOf(brand)
  const brandSupported = Boolean(addinId)
  const manifestFileName = manifestFileNameOf(brand)
  const winDirName = winDirNameOf(brand)

  function resolveSiteState(opts = {}) {
    const safeOpts = opts && typeof opts === 'object' ? opts : {}
    if (!sites.length) {
      return { multiSite: false, siteChosen: false, targetSiteId: null }
    }
    if (!multiSite) {
      return { multiSite: false, siteChosen: true, targetSiteId: sites[0] }
    }
    const fileSite = readChosenSiteFile(dataDir, fsMod)
    if (fileSite && sites.includes(fileSite)) {
      return { multiSite: true, siteChosen: true, targetSiteId: fileSite }
    }
    const apiSite = typeof safeOpts.apiCurrentSite === 'string' ? safeOpts.apiCurrentSite.trim() : ''
    if (safeOpts.pinned === true && apiSite && sites.includes(apiSite)) {
      return { multiSite: true, siteChosen: true, targetSiteId: apiSite }
    }
    return { multiSite: true, siteChosen: false, targetSiteId: null }
  }

  function manifestPathForSite(siteId) {
    if (!brandSupported || !siteId || !sites.includes(siteId)) return null
    if (isPackaged) {
      return path.join(resourcesPath, 'office-addin', `manifest-${siteId}.xml`)
    }
    const bundled = path.join(desktopRoot, 'bundled', 'office-addin', `manifest-${siteId}.xml`)
    if (!fsMod.existsSync(bundled) && deps.prepareManifests !== false && fsMod.existsSync(prepareScript)) {
      execFileSync(process.execPath, [prepareScript], { env, stdio: 'pipe' })
    }
    return bundled
  }

  function loadBundledManifest(siteId) {
    const file = manifestPathForSite(siteId)
    if (!file || !fsMod.existsSync(file)) return null
    const xml = fsMod.readFileSync(file, 'utf8')
    if (extractAddinId(xml).toLowerCase() !== addinId.toLowerCase()) {
      throw new Error(`Bundled Office add-in manifest mismatch for site ${siteId}`)
    }
    return { xml, sha256: sha256(xml), file }
  }

  function siteSummary(siteId) {
    if (!siteId || !brand.sites[siteId]) return null
    return {
      id: siteId,
      displayName: brand.sites[siteId].displayName || { zh: siteId, en: siteId },
    }
  }

  function macHostPaths(host) {
    const container = path.join(homedir, 'Library', 'Containers', host.bundleId)
    const documents = path.join(container, 'Data', 'Documents')
    const wef = path.join(documents, 'wef')
    const manifest = path.join(wef, manifestFileName)
    const legacyManifest = manifestFileName.toLowerCase() === 'manifest.xml'
      ? null
      : path.join(wef, 'manifest.xml')
    return { container, documents, wef, manifest, legacyManifest }
  }

  function detectMacOfficeApp(host) {
    const roots = [
      path.join('/Applications', host.appBundle),
      path.join(homedir, 'Applications', host.appBundle),
    ]
    return roots.some((p) => {
      try { return fsMod.existsSync(p) } catch (_) { return false }
    })
  }

  function winPaths() {
    const localAppData = env.LOCALAPPDATA || pathMod.join(homedir, 'AppData', 'Local')
    const dir = pathMod.join(localAppData, winDirName, 'OfficeAddin')
    return {
      dir,
      manifest: pathMod.join(dir, 'manifest.xml'),
      legacyUninstallExe: pathMod.join(dir, 'uninstall.exe'),
      legacyUninstallRegKey: `HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\${winDirName}OfficeAddin`,
    }
  }

  async function detectWinOfficeInstalled() {
    for (const key of WIN_OFFICE_PROBE_KEYS) {
      try {
        await runReg(['query', key])
        return true
      } catch (_) {
        // try next hive
      }
    }
    return false
  }

  /**
   * Read all values directly under a Windows registry key using `reg.exe export` (UTF-16LE BOM).
   * Never parses localized `reg.exe` error text (which may be GBK or non-English): any non-zero
   * exit from `reg export` returns `{ ok: false, exists: false, values: {}, error }`.
   * Callers that need to create an absent key before reading (install) run `reg add <key> /f`
   * explicitly first; callers that must fail safely when unreadable (uninstall) never create keys.
   */
  async function readWinRegistryKey(key) {
    const tmpDir = pathMod.join(dataDir, '.reg-export-tmp')
    const tmpFile = pathMod.join(tmpDir, `export-${process.pid}-${Date.now()}-${crypto.randomBytes(4).toString('hex')}.reg`)
    try {
      fsMod.mkdirSync(tmpDir, { recursive: true })
    } catch (err) {
      return { ok: false, exists: false, values: {}, error: err }
    }
    try {
      await runReg(['export', key, tmpFile, '/y'])
      const buf = fsMod.readFileSync(tmpFile)
      return { ok: true, exists: true, values: parseRegExportUtf16(buf, key) }
    } catch (err) {
      return { ok: false, exists: false, values: {}, error: err }
    } finally {
      try { fsMod.rmSync(tmpFile, { force: true }) } catch (_) { /* ignore */ }
    }
  }

  function buildMacStatusFromHosts({ hostSnapshots, siteState, expected, pendingAction = null }) {
    let anyInstalled = false
    let allInstalled = true
    let anyPermDenied = false
    let anyConflict = false
    let installedSiteId = null
    let anyNeedsUpdate = false
    let officeDetected = false

    const hosts = MAC_HOSTS.map((host) => {
      const appInstalled = detectMacOfficeApp(host)
      if (appInstalled) officeDetected = true
      const snap = hostSnapshots[host.id] || { status: 'not-installed', installedSiteId: null, sha256: null }
      const status = snap.status || 'not-installed'
      if (status === 'installed') {
        anyInstalled = true
        if (!installedSiteId && snap.installedSiteId) installedSiteId = snap.installedSiteId
        if (expected && snap.sha256 && snap.sha256 !== expected.sha256) anyNeedsUpdate = true
      } else {
        allInstalled = false
        if (status === 'permission-denied') anyPermDenied = true
        if (status === 'conflict') anyConflict = true
      }
      return {
        id: host.id,
        name: host.name,
        appInstalled,
        status,
        installedSiteId: status === 'installed' ? (snap.installedSiteId || null) : null,
        ...(snap.errorCode ? { errorCode: snap.errorCode } : {}),
      }
    })

    const siteMismatch = Boolean(
      anyInstalled &&
      installedSiteId &&
      siteState.targetSiteId &&
      installedSiteId !== siteState.targetSiteId
    )
    const needsUpdate = Boolean(anyInstalled && !siteMismatch && anyNeedsUpdate)
    const normalizedPending = anyPermDenied && (pendingAction === 'uninstall' || pendingAction === 'install')
      ? pendingAction
      : null

    return {
      supported: true,
      platform: 'darwin',
      officeDetected,
      multiSite: siteState.multiSite,
      siteChosen: siteState.siteChosen,
      targetSiteId: siteState.targetSiteId,
      availableSites: sites.map(siteSummary),
      installed: anyInstalled && allInstalled,
      partial: anyInstalled && !allInstalled,
      anyInstalled,
      permissionDenied: anyPermDenied,
      pendingAction: normalizedPending,
      fileConflict: anyConflict,
      externalRegistration: false,
      installedSiteId,
      siteMismatch,
      needsUpdate,
      hosts,
    }
  }

  /**
   * Passive macOS status: reads ONLY `office-addin-state.json` and `/Applications`, NEVER
   * `~/Library/Containers/...` (both before first install and after restarting the app).
   * Prevents unsolicited macOS TCC App Data prompts when users merely open Settings.
   */
  function getMacPassiveStatus({ siteState, expected }) {
    const savedState = readStateFile(dataDir, fsMod)
    const hostSnapshots = {}
    let pendingAction = null
    if (savedState && savedState.hosts && typeof savedState.hosts === 'object') {
      if (savedState.pendingAction === 'uninstall' || savedState.pendingAction === 'install') {
        pendingAction = savedState.pendingAction
      }
      for (const host of MAC_HOSTS) {
        const entry = savedState.hosts[host.id]
        if (entry && typeof entry === 'object') {
          hostSnapshots[host.id] = {
            status: entry.status || 'not-installed',
            installedSiteId: entry.siteId || entry.installedSiteId || null,
            sha256: entry.sha256 || null,
            errorCode: entry.errorCode || undefined,
          }
        }
      }
    } else if (savedState && savedState.installed) {
      // Backwards compatibility with state files lacking per-host snapshots
      for (const host of MAC_HOSTS) {
        hostSnapshots[host.id] = {
          status: 'installed',
          installedSiteId: savedState.siteId || null,
          sha256: savedState.sha256 || null,
        }
      }
    }
    return buildMacStatusFromHosts({ hostSnapshots, siteState, expected, pendingAction })
  }

  function persistMacState(hostSnapshots, fallbackSiteId, fallbackSha, pendingAction = null) {
    const entries = Object.values(hostSnapshots)
    const anyInstalled = entries.some((h) => h.status === 'installed')
    const anyPermDenied = entries.some((h) => h.status === 'permission-denied')
    const anyConflict = entries.some((h) => h.status === 'conflict')
    if (!anyInstalled && !anyPermDenied && !anyConflict) {
      removeStateFile(dataDir, fsMod)
      return
    }
    const firstInstalled = entries.find((h) => h.status === 'installed')
    const normalizedPending = anyPermDenied && (pendingAction === 'uninstall' || pendingAction === 'install')
      ? pendingAction
      : null
    writeStateFile(dataDir, {
      installed: anyInstalled,
      pendingAction: normalizedPending,
      siteId: (firstInstalled && firstInstalled.installedSiteId) || fallbackSiteId || null,
      sha256: (firstInstalled && firstInstalled.sha256) || fallbackSha || null,
      updatedAt: new Date().toISOString(),
      hosts: Object.fromEntries(
        MAC_HOSTS.map((h) => {
          const snap = hostSnapshots[h.id] || { status: 'not-installed', installedSiteId: null, sha256: null }
          return [h.id, {
            status: snap.status,
            siteId: snap.installedSiteId || null,
            sha256: snap.sha256 || null,
            ...(snap.errorCode ? { errorCode: snap.errorCode } : {}),
          }]
        })
      ),
    }, fsMod)
  }

  async function getWinStatus({ siteState, expected }) {
    const officeDetected = await detectWinOfficeInstalled()
    const wp = winPaths()
    const regRead = await readWinRegistryKey(WIN_WEF_DEV_KEY)
    const regEntry = regRead.ok ? findRegEntryCI(regRead.values, addinId) : null
    const regPath = regEntry ? regEntry.value : null

    let installed = false
    let externalRegistration = false
    let installedSiteId = null
    let needsUpdate = false
    let fileConflict = false

    if (regPath) {
      if (normalizeWinPath(regPath) !== normalizeWinPath(wp.manifest)) {
        externalRegistration = true
      } else {
        try {
          const own = inspectManifestOwnership(wp.manifest, addinId, fsMod)
          if (own.exists && own.owned && own.xml) {
            installed = true
            installedSiteId = detectSiteFromXml(own.xml, brand)
            if (expected && sha256(own.xml) !== expected.sha256) needsUpdate = true
          } else if (own.exists && !own.owned) {
            fileConflict = true
          }
        } catch (_) {
          installed = false
        }
      }
    }

    const siteMismatch = Boolean(
      installed &&
      installedSiteId &&
      siteState.targetSiteId &&
      installedSiteId !== siteState.targetSiteId
    )

    return {
      supported: true,
      platform: 'win32',
      officeDetected,
      multiSite: siteState.multiSite,
      siteChosen: siteState.siteChosen,
      targetSiteId: siteState.targetSiteId,
      availableSites: sites.map(siteSummary),
      installed,
      partial: false,
      anyInstalled: installed,
      permissionDenied: false,
      pendingAction: null,
      fileConflict,
      externalRegistration,
      installedSiteId,
      siteMismatch,
      needsUpdate: Boolean(installed && !siteMismatch && needsUpdate),
      hosts: MAC_HOSTS.map((h) => ({
        id: h.id,
        name: h.name,
        appInstalled: officeDetected,
        status: installed ? 'installed' : 'not-installed',
        installedSiteId,
      })),
    }
  }

  async function getStatus(opts = {}) {
    if (!brandSupported || (platform !== 'darwin' && platform !== 'win32')) {
      return { supported: false, platform }
    }
    const siteState = resolveSiteState(opts)
    let expected = null
    if (siteState.targetSiteId) {
      try { expected = loadBundledManifest(siteState.targetSiteId) } catch (_) { expected = null }
    }
    if (platform === 'darwin') {
      return getMacPassiveStatus({ siteState, expected })
    }
    return getWinStatus({ siteState, expected })
  }

  async function install(opts = {}) {
    if (!brandSupported) {
      return { ok: false, code: 'UNSUPPORTED_BRAND', platform }
    }
    if (platform !== 'darwin' && platform !== 'win32') {
      return { ok: false, code: 'UNSUPPORTED_PLATFORM', platform }
    }
    const siteState = resolveSiteState(opts)
    if (!siteState.siteChosen || !siteState.targetSiteId) {
      return {
        ok: false,
        code: 'SITE_NOT_CHOSEN',
        multiSite: siteState.multiSite,
        availableSites: sites.map(siteSummary),
      }
    }

    let bundle
    try {
      bundle = loadBundledManifest(siteState.targetSiteId)
    } catch (err) {
      return { ok: false, code: 'MANIFEST_INVALID', message: err.message }
    }
    if (!bundle) {
      return { ok: false, code: 'MANIFEST_MISSING' }
    }

    if (platform === 'darwin') {
      const hostSnapshots = {}
      const hosts = []
      let succeededCount = 0
      let permDeniedCount = 0
      let conflictCount = 0
      let errorCount = 0

      // Write each Office app independently; never roll back hosts that succeeded.
      for (const host of MAC_HOSTS) {
        const appInstalled = detectMacOfficeApp(host)
        const paths = macHostPaths(host)
        try {
          // Verify same-name target is absent or belongs to our add-in ID before overwriting.
          const own = inspectManifestOwnership(paths.manifest, addinId, fsMod)
          if (own.exists && !own.owned) {
            conflictCount += 1
            hostSnapshots[host.id] = {
              status: 'conflict',
              installedSiteId: null,
              sha256: null,
              errorCode: 'FOREIGN_FILE_CONFLICT',
            }
            hosts.push({
              id: host.id,
              name: host.name,
              appInstalled,
              status: 'conflict',
              installedSiteId: null,
              errorCode: 'FOREIGN_FILE_CONFLICT',
            })
            continue
          }

          atomicWriteUtf8(paths.manifest, bundle.xml, fsMod)

          // Remove legacy manual `wef/manifest.xml` ONLY when it is a regular file with our own <Id>
          // AND points to one of this brand's enabled sites (preserving localhost / custom dev sideloads).
          if (paths.legacyManifest) {
            try {
              const legacyOwn = inspectManifestOwnership(paths.legacyManifest, addinId, fsMod)
              if (legacyOwn.exists && legacyOwn.owned && isBrandSiteManifest(legacyOwn.xml, brand)) {
                fsMod.unlinkSync(paths.legacyManifest)
              }
            } catch (_) {
              // Non-fatal: new brand-named manifest is already written
            }
          }

          succeededCount += 1
          hostSnapshots[host.id] = {
            status: 'installed',
            installedSiteId: siteState.targetSiteId,
            sha256: bundle.sha256,
          }
          hosts.push({
            id: host.id,
            name: host.name,
            appInstalled,
            status: 'installed',
            installedSiteId: siteState.targetSiteId,
          })
        } catch (err) {
          if (isPermError(err)) {
            permDeniedCount += 1
            hostSnapshots[host.id] = { status: 'permission-denied', installedSiteId: null, sha256: null }
            hosts.push({
              id: host.id,
              name: host.name,
              appInstalled,
              status: 'permission-denied',
              installedSiteId: null,
            })
          } else {
            errorCount += 1
            const errorCode = err && err.code ? String(err.code) : 'WRITE_FAILED'
            hostSnapshots[host.id] = { status: 'error', installedSiteId: null, sha256: null, errorCode }
            hosts.push({
              id: host.id,
              name: host.name,
              appInstalled,
              status: 'error',
              installedSiteId: null,
              errorCode,
            })
          }
        }
      }

      const pendingAction = permDeniedCount > 0 ? 'install' : null
      persistMacState(hostSnapshots, siteState.targetSiteId, bundle.sha256, pendingAction)

      const allOk = succeededCount === MAC_HOSTS.length
      const code = allOk
        ? 'OK'
        : permDeniedCount > 0
          ? 'PERMISSION_DENIED'
          : conflictCount > 0
            ? 'FOREIGN_FILE_CONFLICT'
            : 'WRITE_FAILED'

      return {
        ok: allOk,
        code,
        partial: succeededCount > 0 && !allOk,
        permissionDenied: permDeniedCount > 0,
        pendingAction,
        fileConflict: conflictCount > 0,
        siteId: siteState.targetSiteId,
        hosts,
        status: buildMacStatusFromHosts({ hostSnapshots, siteState, expected: bundle, pendingAction }),
      }
    }

    // Windows: ensure HKCU\...\WEF\Developer exists via `reg add <key> /f` before exporting it,
    // avoiding locale/encoding-sensitive parsing of `reg.exe` error text when the key is absent.
    // `reg add <key> /f` without /v creates an empty key if absent and preserves all existing values.
    const wp = winPaths()
    try {
      await runReg(['add', WIN_WEF_DEV_KEY, '/f'])
    } catch (err) {
      return {
        ok: false,
        code: 'WRITE_FAILED',
        errorCode: err && err.code ? String(err.code) : 'WRITE_FAILED',
        status: await getWinStatus({ siteState, expected: bundle }),
      }
    }
    const regRead = await readWinRegistryKey(WIN_WEF_DEV_KEY)
    if (!regRead.ok) {
      return {
        ok: false,
        code: 'REGISTRY_READ_FAILED',
        status: await getWinStatus({ siteState, expected: bundle }),
      }
    }
    const existingRegEntry = findRegEntryCI(regRead.values, addinId)
    if (existingRegEntry && normalizeWinPath(existingRegEntry.value) !== normalizeWinPath(wp.manifest)) {
      return {
        ok: false,
        code: 'EXTERNAL_REGISTRATION',
        status: await getWinStatus({ siteState, expected: bundle }),
      }
    }

    try {
      const own = inspectManifestOwnership(wp.manifest, addinId, fsMod)
      if (own.exists && !own.owned) {
        return {
          ok: false,
          code: 'FOREIGN_FILE_CONFLICT',
          status: await getWinStatus({ siteState, expected: bundle }),
        }
      }
      atomicWriteUtf8(wp.manifest, bundle.xml, fsMod)
      await runReg(['add', WIN_WEF_DEV_KEY, '/v', addinId, '/t', 'REG_SZ', '/d', wp.manifest, '/f'])
    } catch (err) {
      return {
        ok: false,
        code: 'WRITE_FAILED',
        errorCode: err && err.code ? String(err.code) : 'WRITE_FAILED',
        status: await getWinStatus({ siteState, expected: bundle }),
      }
    }

    writeStateFile(dataDir, {
      installed: true,
      siteId: siteState.targetSiteId,
      sha256: bundle.sha256,
      updatedAt: new Date().toISOString(),
    }, fsMod)

    return {
      ok: true,
      code: 'OK',
      partial: false,
      permissionDenied: false,
      siteId: siteState.targetSiteId,
      status: await getWinStatus({ siteState, expected: bundle }),
    }
  }

  async function uninstall(opts = {}) {
    if (!brandSupported) {
      return { ok: false, code: 'UNSUPPORTED_BRAND', platform }
    }
    if (platform !== 'darwin' && platform !== 'win32') {
      return { ok: false, code: 'UNSUPPORTED_PLATFORM', platform }
    }
    const siteState = resolveSiteState(opts)
    let expected = null
    if (siteState.targetSiteId) {
      try { expected = loadBundledManifest(siteState.targetSiteId) } catch (_) { expected = null }
    }

    if (platform === 'darwin') {
      const hostSnapshots = {}
      const hosts = []
      let permDeniedCount = 0
      let conflictCount = 0
      let errorCount = 0

      // Remove ONLY files verified to carry our add-in <Id>; preserve foreign/unreadable files and symlinks.
      for (const host of MAC_HOSTS) {
        const paths = macHostPaths(host)
        try {
          const own = inspectManifestOwnership(paths.manifest, addinId, fsMod)
          if (own.exists && !own.owned) {
            conflictCount += 1
            hostSnapshots[host.id] = {
              status: 'conflict',
              installedSiteId: null,
              sha256: null,
              errorCode: 'FOREIGN_FILE_CONFLICT',
            }
            hosts.push({ id: host.id, name: host.name, status: 'conflict', errorCode: 'FOREIGN_FILE_CONFLICT' })
            continue
          }
          if (own.exists && own.owned) {
            fsMod.unlinkSync(paths.manifest)
          }

          // Also clean legacy manual `wef/manifest.xml` ONLY if verified to carry our <Id>
          // AND point to one of this brand's enabled sites (preserving localhost / custom dev sideloads).
          if (paths.legacyManifest) {
            const legacyOwn = inspectManifestOwnership(paths.legacyManifest, addinId, fsMod)
            if (legacyOwn.exists && legacyOwn.owned && isBrandSiteManifest(legacyOwn.xml, brand)) {
              fsMod.unlinkSync(paths.legacyManifest)
            }
          }

          hostSnapshots[host.id] = { status: 'not-installed', installedSiteId: null, sha256: null }
          hosts.push({ id: host.id, name: host.name, status: 'removed' })
        } catch (err) {
          if (err && err.code === 'ENOENT') {
            hostSnapshots[host.id] = { status: 'not-installed', installedSiteId: null, sha256: null }
            hosts.push({ id: host.id, name: host.name, status: 'removed' })
          } else if (isPermError(err)) {
            permDeniedCount += 1
            hostSnapshots[host.id] = { status: 'permission-denied', installedSiteId: null, sha256: null }
            hosts.push({ id: host.id, name: host.name, status: 'permission-denied' })
          } else {
            errorCount += 1
            const errorCode = err && err.code ? String(err.code) : 'REMOVE_FAILED'
            hostSnapshots[host.id] = { status: 'error', installedSiteId: null, sha256: null, errorCode }
            hosts.push({ id: host.id, name: host.name, status: 'error', errorCode })
          }
        }
      }

      const pendingAction = permDeniedCount > 0 ? 'uninstall' : null
      persistMacState(hostSnapshots, null, null, pendingAction)

      const ok = permDeniedCount === 0 && conflictCount === 0 && errorCount === 0
      const code = permDeniedCount > 0
        ? 'PERMISSION_DENIED'
        : conflictCount > 0
          ? 'FOREIGN_FILE_CONFLICT'
          : errorCount > 0
            ? 'REMOVE_FAILED'
            : 'OK'

      return {
        ok,
        code,
        permissionDenied: permDeniedCount > 0,
        pendingAction,
        fileConflict: conflictCount > 0,
        hosts,
        status: buildMacStatusFromHosts({ hostSnapshots, siteState, expected, pendingAction }),
      }
    }

    // Windows: read registry via UTF-16LE export first; refuse to leave a dangling registration on read failure.
    const wp = winPaths()
    const regRead = await readWinRegistryKey(WIN_WEF_DEV_KEY)
    if (!regRead.ok) {
      return {
        ok: false,
        code: 'REGISTRY_READ_FAILED',
        legacyCleaned: false,
        status: await getWinStatus({ siteState, expected }),
      }
    }

    const regEntry = findRegEntryCI(regRead.values, addinId)
    if (regEntry && normalizeWinPath(regEntry.value) !== normalizeWinPath(wp.manifest)) {
      return {
        ok: false,
        code: 'EXTERNAL_REGISTRATION',
        legacyCleaned: false,
        status: await getWinStatus({ siteState, expected }),
      }
    }

    // Verify target manifest is absent or is our own regular file (never delete symlinks or foreign files).
    let fileOwn
    try {
      fileOwn = inspectManifestOwnership(wp.manifest, addinId, fsMod)
    } catch (_) {
      fileOwn = { exists: true, owned: false, reason: 'UNREADABLE' }
    }
    if (fileOwn.exists && !fileOwn.owned) {
      return {
        ok: false,
        code: 'FOREIGN_FILE_CONFLICT',
        legacyCleaned: false,
        status: await getWinStatus({ siteState, expected }),
      }
    }

    let regDeleted = true
    if (regEntry !== null) {
      try {
        await runReg(['delete', WIN_WEF_DEV_KEY, '/v', addinId, '/f'])
      } catch (_) {
        regDeleted = false
      }
    }

    let fileDeleted = true
    if (fileOwn.exists && fileOwn.owned) {
      try {
        fsMod.unlinkSync(wp.manifest)
      } catch (err) {
        if (!err || err.code !== 'ENOENT') fileDeleted = false
      }
    }

    // Clean legacy standalone installer entry ONLY after verifying it truly belongs to this brand and path.
    let legacyCleaned = false
    try {
      const legacyRead = await readWinRegistryKey(wp.legacyUninstallRegKey)
      if (legacyRead.ok && legacyRead.exists &&
          isVerifiedLegacyStandaloneUninstaller(legacyRead.values, { brand, expectedUninstallExe: wp.legacyUninstallExe })) {
        try {
          const st = fsMod.lstatSync(wp.legacyUninstallExe)
          if (st.isFile()) fsMod.unlinkSync(wp.legacyUninstallExe)
        } catch (err) {
          if (!err || err.code !== 'ENOENT') throw err
        }
        await runReg(['delete', wp.legacyUninstallRegKey, '/f'])
        legacyCleaned = true
      }
    } catch (_) {
      // Verification failed or cleanup blocked: leave legacy standalone uninstaller untouched
    }

    // Remove the OfficeAddin directory only if it is completely empty (non-recursive).
    try {
      fsMod.rmdirSync(wp.dir)
    } catch (_) {
      // Non-empty or missing: keep as is
    }

    if (regDeleted && fileDeleted) {
      removeStateFile(dataDir, fsMod)
    }

    return {
      ok: regDeleted && fileDeleted,
      code: regDeleted && fileDeleted ? 'OK' : 'REMOVE_FAILED',
      legacyCleaned,
      status: await getWinStatus({ siteState, expected }),
    }
  }

  async function openPermissionSettings() {
    if (platform !== 'darwin') return { ok: false, code: 'UNSUPPORTED_PLATFORM' }
    if (!shellApi || typeof shellApi.openExternal !== 'function') {
      return { ok: false, code: 'UNAVAILABLE' }
    }
    // Open Privacy & Security (Files & Folders / root Privacy pane) — NEVER Full Disk Access (Privacy_AllFiles).
    for (const url of MAC_PRIVACY_URLS) {
      try {
        await shellApi.openExternal(url)
        return { ok: true, url }
      } catch (_) {
        // try fallback URL
      }
    }
    return { ok: false, code: 'OPEN_FAILED' }
  }

  async function revealManual(opts = {}) {
    if (!brandSupported) return { ok: false, code: 'UNSUPPORTED_BRAND' }
    if (platform !== 'darwin') return { ok: false, code: 'UNSUPPORTED_PLATFORM' }
    const safeOpts = opts && typeof opts === 'object' ? opts : {}
    const siteState = resolveSiteState(safeOpts)
    if (!siteState.siteChosen || !siteState.targetSiteId) {
      return { ok: false, code: 'SITE_NOT_CHOSEN' }
    }
    let bundle
    try {
      bundle = loadBundledManifest(siteState.targetSiteId)
    } catch (err) {
      return { ok: false, code: 'MANIFEST_INVALID', message: err.message }
    }
    if (!bundle) return { ok: false, code: 'MANIFEST_MISSING' }

    const exportPath = path.join(dataDir, 'office-addin', manifestFileName)
    atomicWriteUtf8(exportPath, bundle.xml, fsMod)

    const wantedIds = Array.isArray(safeOpts.hostIds) && safeOpts.hostIds.length
      ? new Set(safeOpts.hostIds)
      : new Set(MAC_HOSTS.map((h) => h.id))

    const openedFolders = []
    let openedParentFolder = false
    for (const host of MAC_HOSTS) {
      if (!wantedIds.has(host.id)) continue
      const paths = macHostPaths(host)
      let wefExists = false
      try { wefExists = fsMod.existsSync(paths.wef) } catch (_) { wefExists = false }
      const target = wefExists ? paths.wef : paths.documents
      if (!wefExists) openedParentFolder = true
      if (shellApi && typeof shellApi.openPath === 'function') {
        try {
          await shellApi.openPath(target)
          openedFolders.push(target)
        } catch (_) {
          // continue opening remaining folders
        }
      }
    }
    if (shellApi && typeof shellApi.showItemInFolder === 'function') {
      shellApi.showItemInFolder(exportPath)
    }
    return { ok: true, exportPath, openedFolders, openedParentFolder }
  }

  return {
    getStatus,
    install,
    uninstall,
    openPermissionSettings,
    revealManual,
    // Exported for targeted unit tests
    _internals: {
      MAC_HOSTS,
      MAC_PRIVACY_URLS,
      WIN_WEF_DEV_KEY,
      resolveSiteState,
      extractAddinId,
      extractSourceLocation,
      detectSiteFromXml,
      isBrandSiteManifest,
      inspectManifestOwnership,
      parseRegExportUtf16,
      parseRegQueryValues,
      isVerifiedLegacyStandaloneUninstaller,
      winPaths,
      macHostPaths,
    },
  }
}

/**
 * Register the five Office add-in IPC handlers with main-frame sender verification
 * (matches registerOwnAiIpc and registerKeepAwakeIpc in desktop/main/main.js).
 */
function registerOfficeAddinIpc(ipcMain, getService, allow) {
  const guard = (fn) => (event, ...args) => {
    if (typeof allow === 'function' && !allow(event)) {
      throw new Error('Office add-in IPC is only allowed from the main app frame')
    }
    return fn(...args)
  }
  ipcMain.handle('checkba:office-addin-status', guard((opts) => getService().getStatus(opts || {})))
  ipcMain.handle('checkba:office-addin-install', guard((opts) => getService().install(opts || {})))
  ipcMain.handle('checkba:office-addin-uninstall', guard((opts) => getService().uninstall(opts || {})))
  ipcMain.handle('checkba:office-addin-open-permission-settings', guard(() => getService().openPermissionSettings()))
  ipcMain.handle('checkba:office-addin-reveal-manual', guard((opts) => getService().revealManual(opts || {})))
}

module.exports = {
  createOfficeAddinService,
  registerOfficeAddinIpc,
  MAC_HOSTS,
  MAC_PRIVACY_URLS,
  WIN_WEF_DEV_KEY,
  extractAddinId,
  extractSourceLocation,
  detectSiteFromXml,
  isBrandSiteManifest,
  inspectManifestOwnership,
  parseRegExportUtf16,
  parseRegQueryValues,
  isVerifiedLegacyStandaloneUninstaller,
}
