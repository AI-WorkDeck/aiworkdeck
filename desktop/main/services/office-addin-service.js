// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Built-in Microsoft Office (Word / Excel / PowerPoint) add-in installer for the desktop app (dev-board#71).
//
// - macOS: writes the brand's site-matched manifest atomically into each Office app's wef folder
//   (`~/Library/Containers/com.microsoft.{Word,Excel,Powerpoint}/Data/Documents/wef/<name>-manifest.xml`),
//   matching office-addin/installer/mac/main.swift. Never touches ~/Library/Containers on passive status
//   checks before the user has initiated an install, so browsing Settings never triggers surprise TCC dialogs.
//   On TCC denial, keeps already-installed hosts intact and opens Privacy & Security (never Full Disk Access).
// - Windows: writes `%LOCALAPPDATA%\<asciiName>\OfficeAddin\manifest.xml` and sets
//   `HKCU\Software\Microsoft\Office\16.0\WEF\Developer\<addinId>` via `reg.exe` (zero UAC / zero SmartScreen),
//   matching office-addin/installer/win/installer.nsi.
// - Uninstall deletes only our own manifest file and our own registry value; legacy standalone uninstaller
//   cleanup runs only after verifying Publisher, DisplayName, and UninstallString all match our brand and path.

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
    // Non-fatal: on-disk Office files and registry remain authoritative
  }
}

function removeStateFile(dataDir, fsMod) {
  try {
    fsMod.rmSync(path.join(dataDir, STATE_FILE_NAME), { force: true })
  } catch (_) {
    // ignore
  }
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

/**
 * Parse `reg.exe query` output into `{ [valueName]: { type, value } }`.
 * Handles paths containing spaces and standard Windows REG_SZ / REG_EXPAND_SZ / REG_DWORD lines.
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
  const publisher = regValues.Publisher && regValues.Publisher.value
  const displayName = regValues.DisplayName && regValues.DisplayName.value
  const uninstallStr = regValues.UninstallString && stripSurroundingQuotes(regValues.UninstallString.value)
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
  const manifestFileName = manifestFileNameOf(brand)
  const winDirName = winDirNameOf(brand)

  function resolveSiteState(opts = {}) {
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
    const apiSite = typeof opts.apiCurrentSite === 'string' ? opts.apiCurrentSite.trim() : ''
    if (opts.pinned === true && apiSite && sites.includes(apiSite)) {
      return { multiSite: true, siteChosen: true, targetSiteId: apiSite }
    }
    return { multiSite: true, siteChosen: false, targetSiteId: null }
  }

  function manifestPathForSite(siteId) {
    if (!siteId || !sites.includes(siteId)) return null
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
    if (!xml.includes(`<Id>${addinId}</Id>`)) {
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
    return { container, documents, wef, manifest }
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

  async function queryWinRegistryValue(key, valueName) {
    try {
      const { stdout } = await runReg(['query', key, '/v', valueName])
      const values = parseRegQueryValues(stdout)
      return values[valueName] ? values[valueName].value : null
    } catch (_) {
      return null
    }
  }

  async function queryWinRegistryKey(key) {
    try {
      const { stdout } = await runReg(['query', key])
      return parseRegQueryValues(stdout)
    } catch (_) {
      return null
    }
  }

  async function getMacStatus({ siteState, expected, probeDisk }) {
    const savedState = readStateFile(dataDir, fsMod)
    // Never touch ~/Library/Containers on passive status load if the user has never installed from desktop.
    const shouldProbe = Boolean(probeDisk || (savedState && savedState.installed))
    const hosts = []
    let anyInstalled = false
    let allInstalled = true
    let anyPermDenied = false
    let installedSiteId = null
    let anyNeedsUpdate = false
    let officeDetected = false

    for (const host of MAC_HOSTS) {
      const appInstalled = detectMacOfficeApp(host)
      if (appInstalled) officeDetected = true
      const paths = macHostPaths(host)

      if (!shouldProbe) {
        allInstalled = false
        hosts.push({
          id: host.id,
          name: host.name,
          appInstalled,
          status: 'not-installed',
          installedSiteId: null,
        })
        continue
      }

      try {
        const xml = fsMod.readFileSync(paths.manifest, 'utf8')
        const hostSite = detectSiteFromXml(xml, brand)
        const hostHash = sha256(xml)
        anyInstalled = true
        if (!installedSiteId && hostSite) installedSiteId = hostSite
        if (expected && hostHash !== expected.sha256) anyNeedsUpdate = true
        hosts.push({
          id: host.id,
          name: host.name,
          appInstalled,
          status: 'installed',
          installedSiteId: hostSite,
        })
      } catch (err) {
        allInstalled = false
        if (isPermError(err)) {
          anyPermDenied = true
          hosts.push({
            id: host.id,
            name: host.name,
            appInstalled,
            status: 'permission-denied',
            installedSiteId: null,
          })
        } else {
          hosts.push({
            id: host.id,
            name: host.name,
            appInstalled,
            status: 'not-installed',
            installedSiteId: null,
          })
        }
      }
    }

    const siteMismatch = Boolean(
      anyInstalled &&
      installedSiteId &&
      siteState.targetSiteId &&
      installedSiteId !== siteState.targetSiteId
    )
    const needsUpdate = Boolean(anyInstalled && !siteMismatch && anyNeedsUpdate)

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
      installedSiteId,
      siteMismatch,
      needsUpdate,
      hosts,
    }
  }

  async function getWinStatus({ siteState, expected }) {
    const officeDetected = await detectWinOfficeInstalled()
    const regPath = await queryWinRegistryValue(WIN_WEF_DEV_KEY, addinId)
    let installed = false
    let installedSiteId = null
    let needsUpdate = false

    if (regPath) {
      try {
        const xml = fsMod.readFileSync(regPath, 'utf8')
        installed = true
        installedSiteId = detectSiteFromXml(xml, brand)
        if (expected && sha256(xml) !== expected.sha256) needsUpdate = true
      } catch (_) {
        installed = false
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
    if (platform !== 'darwin' && platform !== 'win32') {
      return { supported: false, platform }
    }
    const siteState = resolveSiteState(opts)
    let expected = null
    if (siteState.targetSiteId) {
      try { expected = loadBundledManifest(siteState.targetSiteId) } catch (_) { expected = null }
    }
    if (platform === 'darwin') {
      return getMacStatus({ siteState, expected, probeDisk: Boolean(opts.probeDisk) })
    }
    return getWinStatus({ siteState, expected })
  }

  async function install(opts = {}) {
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
      const hosts = []
      let succeededCount = 0
      let permDeniedCount = 0
      let errorCount = 0

      // Write each Office app independently; never roll back hosts that succeeded.
      for (const host of MAC_HOSTS) {
        const appInstalled = detectMacOfficeApp(host)
        const paths = macHostPaths(host)
        try {
          atomicWriteUtf8(paths.manifest, bundle.xml, fsMod)
          succeededCount += 1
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
            hosts.push({
              id: host.id,
              name: host.name,
              appInstalled,
              status: 'permission-denied',
              installedSiteId: null,
            })
          } else {
            errorCount += 1
            hosts.push({
              id: host.id,
              name: host.name,
              appInstalled,
              status: 'error',
              installedSiteId: null,
              errorCode: err && err.code ? String(err.code) : 'WRITE_FAILED',
            })
          }
        }
      }

      if (succeededCount > 0) {
        writeStateFile(dataDir, {
          installed: true,
          siteId: siteState.targetSiteId,
          sha256: bundle.sha256,
          updatedAt: new Date().toISOString(),
        }, fsMod)
      }

      const allOk = succeededCount === MAC_HOSTS.length
      const code = allOk
        ? 'OK'
        : permDeniedCount > 0
          ? 'PERMISSION_DENIED'
          : 'WRITE_FAILED'

      return {
        ok: allOk,
        code,
        partial: succeededCount > 0 && !allOk,
        permissionDenied: permDeniedCount > 0,
        siteId: siteState.targetSiteId,
        hosts,
        status: await getMacStatus({ siteState, expected: bundle, probeDisk: true }),
      }
    }

    // Windows
    const wp = winPaths()
    try {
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
    if (platform !== 'darwin' && platform !== 'win32') {
      return { ok: false, code: 'UNSUPPORTED_PLATFORM', platform }
    }
    const siteState = resolveSiteState(opts)
    let expected = null
    if (siteState.targetSiteId) {
      try { expected = loadBundledManifest(siteState.targetSiteId) } catch (_) { expected = null }
    }

    if (platform === 'darwin') {
      const hosts = []
      let permDeniedCount = 0
      let errorCount = 0

      // Remove ONLY our own manifest file from each host's wef folder; never touch other files.
      for (const host of MAC_HOSTS) {
        const paths = macHostPaths(host)
        try {
          fsMod.unlinkSync(paths.manifest)
          hosts.push({ id: host.id, name: host.name, status: 'removed' })
        } catch (err) {
          if (err && err.code === 'ENOENT') {
            hosts.push({ id: host.id, name: host.name, status: 'removed' })
          } else if (isPermError(err)) {
            permDeniedCount += 1
            hosts.push({ id: host.id, name: host.name, status: 'permission-denied' })
          } else {
            errorCount += 1
            hosts.push({ id: host.id, name: host.name, status: 'error', errorCode: err && err.code })
          }
        }
      }

      if (permDeniedCount === 0 && errorCount === 0) {
        removeStateFile(dataDir, fsMod)
      }

      return {
        ok: permDeniedCount === 0 && errorCount === 0,
        code: permDeniedCount > 0 ? 'PERMISSION_DENIED' : errorCount > 0 ? 'REMOVE_FAILED' : 'OK',
        permissionDenied: permDeniedCount > 0,
        hosts,
        status: await getMacStatus({ siteState, expected, probeDisk: true }),
      }
    }

    // Windows: delete ONLY our own registry value and our own manifest.xml.
    const wp = winPaths()
    let regDeleted = true
    const currentRegVal = await queryWinRegistryValue(WIN_WEF_DEV_KEY, addinId)
    if (currentRegVal !== null) {
      try {
        await runReg(['delete', WIN_WEF_DEV_KEY, '/v', addinId, '/f'])
      } catch (_) {
        regDeleted = false
      }
    }

    let fileDeleted = true
    try {
      const st = fsMod.lstatSync(wp.manifest)
      if (st.isFile()) fsMod.unlinkSync(wp.manifest)
    } catch (err) {
      if (!err || err.code !== 'ENOENT') fileDeleted = false
    }

    // Clean legacy standalone installer entry ONLY after verifying it truly belongs to this brand and path.
    let legacyCleaned = false
    try {
      const regValues = await queryWinRegistryKey(wp.legacyUninstallRegKey)
      if (isVerifiedLegacyStandaloneUninstaller(regValues, { brand, expectedUninstallExe: wp.legacyUninstallExe })) {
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
    if (platform !== 'darwin') return { ok: false, code: 'UNSUPPORTED_PLATFORM' }
    const siteState = resolveSiteState(opts)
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

    const wantedIds = Array.isArray(opts.hostIds) && opts.hostIds.length
      ? new Set(opts.hostIds)
      : new Set(MAC_HOSTS.map((h) => h.id))

    const openedFolders = []
    for (const host of MAC_HOSTS) {
      if (!wantedIds.has(host.id)) continue
      const paths = macHostPaths(host)
      const target = fsMod.existsSync(paths.wef) ? paths.wef : paths.documents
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
    return { ok: true, exportPath, openedFolders }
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
      extractSourceLocation,
      detectSiteFromXml,
      parseRegQueryValues,
      isVerifiedLegacyStandaloneUninstaller,
      winPaths,
      macHostPaths,
    },
  }
}

module.exports = {
  createOfficeAddinService,
  MAC_HOSTS,
  MAC_PRIVACY_URLS,
  WIN_WEF_DEV_KEY,
  extractSourceLocation,
  detectSiteFromXml,
  parseRegQueryValues,
  isVerifiedLegacyStandaloneUninstaller,
}
