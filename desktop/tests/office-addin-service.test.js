// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Unit tests for desktop/main/services/office-addin-service.js and prepare-office-addin-manifests.mjs.
// Uses isolated temp directories and injected fs/reg/shell stubs — never touches the real host Office dirs or registry.

const test = require('node:test')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const os = require('node:os')
const path = require('node:path')
const { pathToFileURL } = require('node:url')

const { loadBrand } = require('../../brand/tools/lib/brand.cjs')
const { appBrand } = require('../main/brand')
const {
  createOfficeAddinService,
  registerOfficeAddinIpc,
  MAC_HOSTS,
  MAC_PRIVACY_URLS,
  WIN_WEF_DEV_KEY,
  parseRegExportUtf16,
  parseRegQueryValues,
  isVerifiedLegacyStandaloneUninstaller,
} = require('../main/services/office-addin-service')

const REPO = path.join(__dirname, '..', '..')
const DEFAULT_BRAND_DIR = path.join(REPO, 'brand/aiworkdeck')
const ACME_DIR = path.join(REPO, 'brand/fixtures/acme')
const ONESITE_DIR = path.join(REPO, 'brand/fixtures/onesite')

async function prepareForBrand(t, brandDir, mutateLoaded = null) {
  const tmpRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-oa-svc-'))
  t.after(() => fs.rmSync(tmpRoot, { recursive: true, force: true }))
  const resourcesPath = path.join(tmpRoot, 'resources')
  const outDir = path.join(resourcesPath, 'office-addin')
  const { prepareOfficeAddinManifests } = await import(
    pathToFileURL(path.join(__dirname, '../scripts/prepare-office-addin-manifests.mjs')).href
  )
  const loaded = loadBrand({ dir: brandDir })
  if (typeof mutateLoaded === 'function') mutateLoaded(loaded)
  const written = prepareOfficeAddinManifests({ loaded, outDir })
  const brand = appBrand(loaded)
  return { tmpRoot, resourcesPath, outDir, loaded, brand, written }
}

function escapeRegStr(val) {
  return String(val).replace(/\\/g, '\\\\').replace(/"/g, '\\"')
}

function encodeUtf16LeBom(text) {
  return Buffer.concat([Buffer.from([0xff, 0xfe]), Buffer.from(text, 'utf16le')])
}

/** Build an in-memory Windows reg.exe stub supporting query, add (key-only or value), delete, and UTF-16LE BOM export. */
function createFakeWinReg(regStore, { denyExport = false, denyAdd = false, missingKeyStderr = null } = {}) {
  const log = []
  const missingMsg = missingKeyStderr || 'ERROR: The system was unable to find the specified registry key or value.'
  const runReg = async (args) => {
    log.push(args)
    const [cmd, key] = args
    if (cmd === 'query') {
      const bucket = regStore.get(key)
      if (!bucket) {
        throw Object.assign(new Error(missingMsg), { code: 1, stderr: missingMsg })
      }
      const vIdx = args.indexOf('/v')
      if (vIdx >= 0) {
        const name = args[vIdx + 1]
        if (!bucket.has(name)) {
          throw Object.assign(new Error(missingMsg), { code: 1, stderr: missingMsg })
        }
        const entry = bucket.get(name)
        return { stdout: `\n${key}\n    ${name}    ${entry.type}    ${entry.value}\n`, stderr: '' }
      }
      const lines = [`\n${key}`]
      for (const [name, entry] of bucket.entries()) {
        lines.push(`    ${name}    ${entry.type}    ${entry.value}`)
      }
      return { stdout: lines.join('\n') + '\n', stderr: '' }
    }
    if (cmd === 'export') {
      if (denyExport) {
        throw Object.assign(
          new Error('ERROR: Access is denied.'),
          { code: 1, stderr: 'ERROR: Access is denied.' }
        )
      }
      const outFile = args[2]
      const bucket = regStore.get(key)
      if (!bucket) {
        throw Object.assign(new Error(missingMsg), { code: 1, stderr: missingMsg })
      }
      const fullHeader = key.replace(/^HKCU\\/i, 'HKEY_CURRENT_USER\\').replace(/^HKLM\\/i, 'HKEY_LOCAL_MACHINE\\')
      const lines = ['Windows Registry Editor Version 5.00', '', `[${fullHeader}]`]
      for (const [name, entry] of bucket.entries()) {
        lines.push(`"${escapeRegStr(name)}"="${escapeRegStr(entry.value)}"`)
      }
      lines.push('')
      fs.writeFileSync(outFile, encodeUtf16LeBom(lines.join('\r\n')))
      return { stdout: 'The operation completed successfully.\n', stderr: '' }
    }
    if (cmd === 'add') {
      if (denyAdd) {
        throw Object.assign(
          new Error('ERROR: Access is denied.'),
          { code: 1, stderr: 'ERROR: Access is denied.' }
        )
      }
      if (!regStore.has(key)) regStore.set(key, new Map())
      const vIdx = args.indexOf('/v')
      if (vIdx >= 0) {
        const name = args[vIdx + 1]
        const type = args[args.indexOf('/t') + 1]
        const value = args[args.indexOf('/d') + 1]
        regStore.get(key).set(name, { type, value })
      }
      return { stdout: 'The operation completed successfully.\n', stderr: '' }
    }
    if (cmd === 'delete') {
      const vIdx = args.indexOf('/v')
      if (vIdx >= 0) {
        const name = args[vIdx + 1]
        regStore.get(key)?.delete(name)
      } else {
        regStore.delete(key)
      }
      return { stdout: 'The operation completed successfully.\n', stderr: '' }
    }
    throw new Error(`unexpected reg command: ${cmd}`)
  }
  return { runReg, log }
}

test('prepare-office-addin-manifests generates site-specific manifests for default, acme, onesite, and skips brands without ids.office', async (t) => {
  const def = await prepareForBrand(t, DEFAULT_BRAND_DIR)
  assert.deepEqual(def.written.map((w) => w.siteId), ['cn', 'intl'])
  const cnXml = fs.readFileSync(path.join(def.outDir, 'manifest-cn.xml'), 'utf8')
  const intlXml = fs.readFileSync(path.join(def.outDir, 'manifest-intl.xml'), 'utf8')
  assert.ok(cnXml.includes(`<Id>${def.brand.ids.office.addinId}</Id>`))
  assert.ok(cnXml.includes(`${def.brand.sites.cn.hosts.cloudBackend}/office-addin/taskpane.html`))
  assert.ok(intlXml.includes(`${def.brand.sites.intl.hosts.cloudBackend}/office-addin/taskpane.html`))
  assert.ok(cnXml.includes(`<SupportUrl DefaultValue="${def.brand.sites.cn.web.origin}"/>`))
  assert.ok(intlXml.includes(`<SupportUrl DefaultValue="${def.brand.sites.intl.web.origin}"/>`))
  assert.doesNotMatch(cnXml, /localhost:3000|\[\[brand\]\]|\{\{/)
  assert.doesNotMatch(intlXml, /localhost:3000|\[\[brand\]\]|\{\{/)

  const acme = await prepareForBrand(t, ACME_DIR)
  assert.deepEqual(acme.written.map((w) => w.siteId), ['cn', 'intl'])
  const acmeCn = fs.readFileSync(path.join(acme.outDir, 'manifest-cn.xml'), 'utf8')
  const acmeIntl = fs.readFileSync(path.join(acme.outDir, 'manifest-intl.xml'), 'utf8')
  assert.ok(acmeCn.includes(`<Id>${acme.brand.ids.office.addinId}</Id>`))
  assert.ok(acmeCn.includes('顶点案头'))
  assert.ok(acmeCn.includes('Acme Desk'))
  assert.ok(acmeCn.includes(`${acme.brand.sites.cn.hosts.cloudBackend}/office-addin/taskpane.html`))
  assert.ok(acmeIntl.includes(`${acme.brand.sites.intl.hosts.cloudBackend}/office-addin/taskpane.html`))

  const onesite = await prepareForBrand(t, ONESITE_DIR)
  assert.deepEqual(onesite.written.map((w) => w.siteId), ['cn'])
  assert.equal(fs.existsSync(path.join(onesite.outDir, 'manifest-intl.xml')), false)

  // Review finding E: brand without optional ids.office must package cleanly with 0 manifests and supported=false
  const noOffice = await prepareForBrand(t, ONESITE_DIR, (loaded) => {
    delete loaded.brand.ids.office
  })
  assert.deepEqual(noOffice.written, [])
  assert.deepEqual(fs.readdirSync(noOffice.outDir), [])
  const { requiredParts } = await import(pathToFileURL(path.join(__dirname, '../scripts/build-record.mjs')).href)
  assert.equal(requiredParts(noOffice.brand).includes('office-addin'), false)
  assert.equal(requiredParts(def.brand).includes('office-addin'), true)

  const noOfficeSvc = createOfficeAddinService({
    platform: 'darwin',
    brand: noOffice.brand,
    isPackaged: true,
    resourcesPath: noOffice.resourcesPath,
    dataDir: path.join(noOffice.tmpRoot, 'data'),
    homedir: path.join(noOffice.tmpRoot, 'home'),
  })
  assert.deepEqual(await noOfficeSvc.getStatus(), { supported: false, platform: 'darwin' })
  assert.equal((await noOfficeSvc.install()).code, 'UNSUPPORTED_BRAND')
})

test('multi-site brand refuses to default to cn when site.json has not been chosen yet', async (t) => {
  const { tmpRoot, resourcesPath, brand } = await prepareForBrand(t, ACME_DIR)
  const dataDir = path.join(tmpRoot, 'data')
  const homedir = path.join(tmpRoot, 'home')
  fs.mkdirSync(dataDir, { recursive: true })
  fs.mkdirSync(homedir, { recursive: true })

  const svc = createOfficeAddinService({
    platform: 'darwin',
    brand,
    isPackaged: true,
    resourcesPath,
    dataDir,
    homedir,
  })

  const status = await svc.getStatus()
  assert.equal(status.multiSite, true)
  assert.equal(status.siteChosen, false)
  assert.equal(status.targetSiteId, null)

  const res = await svc.install()
  assert.equal(res.ok, false)
  assert.equal(res.code, 'SITE_NOT_CHOSEN')
})

test('single-site brand resolves its only site automatically without site.json', async (t) => {
  const { tmpRoot, resourcesPath, brand } = await prepareForBrand(t, ONESITE_DIR)
  const dataDir = path.join(tmpRoot, 'data')
  const homedir = path.join(tmpRoot, 'home')
  fs.mkdirSync(dataDir, { recursive: true })
  fs.mkdirSync(homedir, { recursive: true })

  const svc = createOfficeAddinService({
    platform: 'darwin',
    brand,
    isPackaged: true,
    resourcesPath,
    dataDir,
    homedir,
  })

  const status = await svc.getStatus()
  assert.equal(status.multiSite, false)
  assert.equal(status.siteChosen, true)
  assert.equal(status.targetSiteId, 'cn')

  const res = await svc.install()
  assert.equal(res.ok, true)
  for (const host of MAC_HOSTS) {
    const file = path.join(homedir, 'Library/Containers', host.bundleId, 'Data/Documents/wef/solodesk-manifest.xml')
    assert.ok(fs.existsSync(file), `missing ${file}`)
  }
})

test('macOS passive getStatus never probes ~/Library/Containers before first install OR after restart (finding A)', async (t) => {
  const { tmpRoot, resourcesPath, brand } = await prepareForBrand(t, ACME_DIR)
  const dataDir = path.join(tmpRoot, 'data')
  const homedir = path.join(tmpRoot, 'home')
  fs.mkdirSync(dataDir, { recursive: true })
  fs.writeFileSync(path.join(dataDir, 'site.json'), JSON.stringify({ site: 'cn' }))

  const containerTouches = []
  const makeSpyFs = (denyHosts = []) => new Proxy(fs, {
    get(target, prop) {
      const val = target[prop]
      if (typeof val !== 'function') return val
      return (...args) => {
        const hit = args.find((a) => typeof a === 'string' && a.replace(/\\/g, '/').includes('Library/Containers'))
        if (hit) {
          const norm = hit.replace(/\\/g, '/')
          containerTouches.push(`${String(prop)}:${norm}`)
          if (denyHosts.some((d) => norm.includes(d))) {
            const err = new Error('Operation not permitted')
            err.code = 'EPERM'
            throw err
          }
        }
        return val.apply(target, args)
      }
    },
  })

  const mkSvc = (denyHosts = []) => createOfficeAddinService({
    platform: 'darwin',
    brand,
    isPackaged: true,
    resourcesPath,
    dataDir,
    homedir,
    fs: makeSpyFs(denyHosts),
  })

  // 1. Before first install: zero container touches
  const st0 = await mkSvc().getStatus()
  assert.equal(st0.supported, true)
  assert.equal(st0.installed, false)
  assert.deepEqual(containerTouches, [], 'must not touch ~/Library/Containers before first install')

  // 2. Full install, then simulate app restart (fresh service instance) -> passive getStatus must touch 0 container files
  const inst = await mkSvc().install()
  assert.equal(inst.ok, true)
  containerTouches.length = 0

  const restarted = mkSvc()
  const stAfterRestart = await restarted.getStatus()
  assert.equal(stAfterRestart.installed, true)
  assert.equal(stAfterRestart.installedSiteId, 'cn')
  assert.equal(stAfterRestart.siteMismatch, false)
  assert.deepEqual(containerTouches, [], 'must not touch ~/Library/Containers on getStatus after app restart')

  // 3. Switch site.json -> passive getStatus still detects siteMismatch without reading ~/Library/Containers
  fs.writeFileSync(path.join(dataDir, 'site.json'), JSON.stringify({ site: 'intl' }))
  const stMismatch = await mkSvc().getStatus()
  assert.equal(stMismatch.siteMismatch, true)
  assert.equal(stMismatch.installedSiteId, 'cn')
  assert.equal(stMismatch.targetSiteId, 'intl')
  assert.deepEqual(containerTouches, [], 'site mismatch check must rely on saved state, not ~/Library/Containers')

  // 4. Partial TCC denial, then restart -> passive getStatus preserves per-host denied state with 0 container touches
  const partial = await mkSvc(['com.microsoft.Excel', 'com.microsoft.Powerpoint']).install()
  assert.equal(partial.ok, false)
  assert.equal(partial.code, 'PERMISSION_DENIED')
  containerTouches.length = 0

  const stPartialRestart = await mkSvc(['com.microsoft.Excel', 'com.microsoft.Powerpoint']).getStatus()
  assert.equal(stPartialRestart.partial, true)
  assert.equal(stPartialRestart.permissionDenied, true)
  assert.equal(stPartialRestart.hosts.find((h) => h.id === 'word').status, 'installed')
  assert.equal(stPartialRestart.hosts.find((h) => h.id === 'excel').status, 'permission-denied')
  assert.deepEqual(containerTouches, [], 'partial install restart must still make 0 container reads on getStatus')
})

test('macOS install, ownership guard (finding D), legacy wef/manifest.xml cleanup (minor 1), manual parent hint (finding C), and safe uninstall', async (t) => {
  const { tmpRoot, resourcesPath, outDir, brand } = await prepareForBrand(t, ACME_DIR)
  const dataDir = path.join(tmpRoot, 'data')
  const homedir = path.join(tmpRoot, 'home')
  fs.mkdirSync(dataDir, { recursive: true })
  fs.writeFileSync(path.join(dataDir, 'site.json'), JSON.stringify({ site: 'cn' }))

  const wordWef = path.join(homedir, 'Library/Containers/com.microsoft.Word/Data/Documents/wef')
  const excelWef = path.join(homedir, 'Library/Containers/com.microsoft.Excel/Data/Documents/wef')
  const pptDocs = path.join(homedir, 'Library/Containers/com.microsoft.Powerpoint/Data/Documents')
  fs.mkdirSync(wordWef, { recursive: true })
  fs.mkdirSync(excelWef, { recursive: true })
  fs.mkdirSync(pptDocs, { recursive: true })

  // Unrelated vendor file in Word's wef/ must stay untouched
  const otherAddin = path.join(wordWef, 'other-vendor-manifest.xml')
  fs.writeFileSync(otherAddin, '<OfficeApp><Id>11111111-2222-4333-8444-555555555555</Id></OfficeApp>')

  // Minor 1: legacy manual wef/manifest.xml with OUR <Id> (intl brand site) in Word,
  // Minor 2: dev wef/manifest.xml with OUR <Id> pointing to localhost in PowerPoint (must be preserved!),
  // and a FOREIGN manifest.xml in Excel.
  const wordLegacyOurs = path.join(wordWef, 'manifest.xml')
  fs.copyFileSync(path.join(outDir, 'manifest-intl.xml'), wordLegacyOurs)
  const pptWef = path.join(pptDocs, 'wef')
  fs.mkdirSync(pptWef, { recursive: true })
  const pptLocalhostDev = path.join(pptWef, 'manifest.xml')
  const localhostXml = `<OfficeApp><Id>${brand.ids.office.addinId}</Id><SourceLocation DefaultValue="https://localhost:3000/taskpane.html"/></OfficeApp>`
  fs.writeFileSync(pptLocalhostDev, localhostXml)
  const excelLegacyForeign = path.join(excelWef, 'manifest.xml')
  const foreignXml = '<OfficeApp><Id>11111111-2222-4333-8444-555555555555</Id><DisplayName DefaultValue="Other"/></OfficeApp>'
  fs.writeFileSync(excelLegacyForeign, foreignXml)

  // Finding D: same-name file in Excel with a FOREIGN <Id> -> must NOT be overwritten or deleted
  const excelConflict = path.join(excelWef, 'acmedesk-manifest.xml')
  fs.writeFileSync(excelConflict, foreignXml)

  const openedUrls = []
  const openedPaths = []
  const shownItems = []
  const svc = createOfficeAddinService({
    platform: 'darwin',
    brand,
    isPackaged: true,
    resourcesPath,
    dataDir,
    homedir,
    shell: {
      openExternal: async (url) => { openedUrls.push(url) },
      openPath: async (p) => { openedPaths.push(p); return '' },
      showItemInFolder: (p) => { shownItems.push(p) },
    },
  })

  // Install: Word & PowerPoint succeed; Word's brand-site legacy manifest.xml is removed;
  // PowerPoint's localhost dev manifest.xml & Excel's foreign files are preserved.
  const inst = await svc.install()
  assert.equal(inst.ok, false)
  assert.equal(inst.code, 'FOREIGN_FILE_CONFLICT')
  assert.equal(inst.hosts.find((h) => h.id === 'word').status, 'installed')
  assert.equal(inst.hosts.find((h) => h.id === 'excel').status, 'conflict')
  assert.equal(inst.hosts.find((h) => h.id === 'powerpoint').status, 'installed')
  assert.equal(fs.readFileSync(excelConflict, 'utf8'), foreignXml, 'foreign same-name file must NOT be overwritten')
  assert.equal(fs.existsSync(wordLegacyOurs), false, 'brand-site legacy manifest.xml with our ID must be removed on install')
  assert.equal(fs.readFileSync(pptLocalhostDev, 'utf8'), localhostXml, 'localhost dev manifest.xml must stay untouched on install (r2 minor 2)')
  assert.equal(fs.readFileSync(excelLegacyForeign, 'utf8'), foreignXml, 'foreign manifest.xml must stay untouched')

  // Uninstall (minor 1 uninstall side + r2 minor 2): re-seed brand-site legacy manifest.xml in Word,
  // keep localhost dev manifest.xml in PowerPoint and foreign manifest.xml in Excel.
  fs.copyFileSync(path.join(outDir, 'manifest-cn.xml'), wordLegacyOurs)
  const uninst = await svc.uninstall()
  assert.equal(uninst.ok, false)
  assert.equal(uninst.code, 'FOREIGN_FILE_CONFLICT')
  assert.equal(fs.existsSync(path.join(wordWef, 'acmedesk-manifest.xml')), false)
  assert.equal(fs.existsSync(wordLegacyOurs), false, 'brand-site legacy manifest.xml with our ID must be removed on uninstall (minor 1 uninstall side)')
  assert.equal(fs.readFileSync(pptLocalhostDev, 'utf8'), localhostXml, 'localhost dev manifest.xml must stay untouched on uninstall (r2 minor 2)')
  assert.equal(fs.existsSync(otherAddin), true, 'unrelated add-in file must stay untouched')
  assert.equal(fs.readFileSync(excelConflict, 'utf8'), foreignXml, 'foreign same-name file must NOT be deleted on uninstall')
  assert.equal(fs.readFileSync(excelLegacyForeign, 'utf8'), foreignXml, 'foreign manifest.xml must stay untouched')

  // Finding D (corrupt/unreadable same-name file & symlink): also preserved
  fs.writeFileSync(excelConflict, 'not xml at all')
  const uninstCorrupt = await svc.uninstall()
  assert.equal(uninstCorrupt.ok, false)
  assert.equal(uninstCorrupt.code, 'FOREIGN_FILE_CONFLICT')
  assert.equal(fs.readFileSync(excelConflict, 'utf8'), 'not xml at all')
  fs.unlinkSync(excelConflict)

  // openPermissionSettings must NEVER open Privacy_AllFiles
  const permRes = await svc.openPermissionSettings()
  assert.equal(permRes.ok, true)
  assert.equal(openedUrls[0], MAC_PRIVACY_URLS[0])
  assert.ok(!openedUrls.some((u) => u.includes('Privacy_AllFiles')))

  // Finding C: revealManual reports openedParentFolder=true when wef does not exist yet
  fs.rmSync(path.join(pptDocs, 'wef'), { recursive: true, force: true })
  openedPaths.length = 0
  const manualParent = await svc.revealManual({ hostIds: ['powerpoint'] })
  assert.equal(manualParent.ok, true)
  assert.equal(manualParent.openedParentFolder, true)
  assert.equal(openedPaths[0], pptDocs)

  // And openedParentFolder=false when wef already exists
  openedPaths.length = 0
  const manualDirect = await svc.revealManual({ hostIds: ['word'] })
  assert.equal(manualDirect.ok, true)
  assert.equal(manualDirect.openedParentFolder, false)
  assert.equal(openedPaths[0], wordWef)
})

test('Windows Unicode Chinese username install/status/legacy cleanup (finding B) plus minor 2, 3, 5 guards', async (t) => {
  const { tmpRoot, resourcesPath, brand } = await prepareForBrand(t, ACME_DIR)
  const dataDir = path.join(tmpRoot, '张三数据')
  const localAppData = path.join(tmpRoot, '张三', 'AppData', 'Local')
  fs.mkdirSync(dataDir, { recursive: true })
  fs.mkdirSync(localAppData, { recursive: true })
  fs.writeFileSync(path.join(dataDir, 'site.json'), JSON.stringify({ site: 'cn' }))

  const regStore = new Map()
  regStore.set('HKCU\\Software\\Microsoft\\Office\\16.0', new Map())
  regStore.set(WIN_WEF_DEV_KEY, new Map([
    ['other-addin-guid', { type: 'REG_SZ', value: 'C:\\Other\\manifest.xml' }],
  ]))
  const fakeReg = createFakeWinReg(regStore)

  const svc = createOfficeAddinService({
    platform: 'win32',
    brand,
    isPackaged: true,
    resourcesPath,
    dataDir,
    env: { LOCALAPPDATA: localAppData },
    runReg: fakeReg.runReg,
  })

  // Finding B: Chinese username path round-trips cleanly via UTF-16LE reg export
  const inst = await svc.install()
  assert.equal(inst.ok, true)
  assert.equal(inst.status.installed, true)
  assert.equal(inst.status.installedSiteId, 'cn')

  const expectedManifest = path.join(localAppData, 'AcmeDesk', 'OfficeAddin', 'manifest.xml')
  assert.ok(fs.existsSync(expectedManifest))
  assert.equal(regStore.get(WIN_WEF_DEV_KEY).get(brand.ids.office.addinId).value, expectedManifest)

  // Minor 2: if registry read fails during uninstall, uninstall MUST fail and leave manifest intact
  const deniedReg = createFakeWinReg(regStore, { denyExport: true })
  const deniedSvc = createOfficeAddinService({
    platform: 'win32',
    brand,
    isPackaged: true,
    resourcesPath,
    dataDir,
    env: { LOCALAPPDATA: localAppData },
    runReg: deniedReg.runReg,
  })
  const failedUninst = await deniedSvc.uninstall()
  assert.equal(failedUninst.ok, false)
  assert.equal(failedUninst.code, 'REGISTRY_READ_FAILED')
  assert.equal(fs.existsSync(expectedManifest), true, 'manifest must stay when registry read failed')
  assert.equal(regStore.get(WIN_WEF_DEV_KEY).has(brand.ids.office.addinId), true)

  // Legacy standalone uninstaller verification under Chinese username: wrong Publisher kept, verified cleaned
  const legacyKey = 'HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\AcmeDeskOfficeAddin'
  const fakeUninst = path.join(localAppData, 'AcmeDesk', 'OfficeAddin', 'uninstall.exe')
  fs.writeFileSync(fakeUninst, 'legacy-exe')
  regStore.set(legacyKey, new Map([
    ['Publisher', { type: 'REG_SZ', value: 'Somebody Else' }],
    ['DisplayName', { type: 'REG_SZ', value: 'Acme Desk Office Add-in' }],
    ['UninstallString', { type: 'REG_SZ', value: `"${fakeUninst}"` }],
  ]))
  const uninstWrong = await svc.uninstall()
  assert.equal(uninstWrong.ok, true)
  assert.equal(uninstWrong.legacyCleaned, false)
  assert.equal(fs.existsSync(fakeUninst), true)
  assert.equal(regStore.has(legacyKey), true)

  await svc.install()
  regStore.set(legacyKey, new Map([
    ['Publisher', { type: 'REG_SZ', value: brand.name.full }],
    ['DisplayName', { type: 'REG_SZ', value: `${brand.name.full} Office Add-in` }],
    ['UninstallString', { type: 'REG_SZ', value: `"${fakeUninst}"` }],
  ]))
  const uninstRight = await svc.uninstall()
  assert.equal(uninstRight.ok, true)
  assert.equal(uninstRight.legacyCleaned, true)
  assert.equal(fs.existsSync(fakeUninst), false)
  assert.equal(regStore.has(legacyKey), false)
  assert.equal(regStore.get(WIN_WEF_DEV_KEY).has('other-addin-guid'), true)

  // Minor 3: external registration pointing elsewhere -> leave untouched on status, install, and uninstall
  regStore.get(WIN_WEF_DEV_KEY).set(brand.ids.office.addinId, { type: 'REG_SZ', value: 'D:\\dev\\custom-manifest.xml' })
  const stExt = await svc.getStatus()
  assert.equal(stExt.externalRegistration, true)
  assert.equal(stExt.installed, false)
  assert.equal((await svc.install()).code, 'EXTERNAL_REGISTRATION')
  assert.equal((await svc.uninstall()).code, 'EXTERNAL_REGISTRATION')
  assert.equal(regStore.get(WIN_WEF_DEV_KEY).get(brand.ids.office.addinId).value, 'D:\\dev\\custom-manifest.xml')
  regStore.get(WIN_WEF_DEV_KEY).delete(brand.ids.office.addinId)

  // Minor 5: manifest.xml is a symlink -> refuse to delete or overwrite, keep link and target intact
  fs.mkdirSync(path.dirname(expectedManifest), { recursive: true })
  const targetFile = path.join(dataDir, 'external-target.xml')
  fs.writeFileSync(targetFile, '<Other/>')
  fs.symlinkSync(targetFile, expectedManifest)
  const symUninst = await svc.uninstall()
  assert.equal(symUninst.ok, false)
  assert.equal(symUninst.code, 'FOREIGN_FILE_CONFLICT')
  assert.equal(fs.lstatSync(expectedManifest).isSymbolicLink(), true)
  const symInst = await svc.install()
  assert.equal(symInst.ok, false)
  assert.equal(symInst.code, 'FOREIGN_FILE_CONFLICT')
  assert.equal(fs.readFileSync(targetFile, 'utf8'), '<Other/>')
})

test('parseRegExportUtf16 decodes UTF-16LE BOM Chinese paths, escaped quotes, hex(2), and ignores subkeys', () => {
  const regText = [
    'Windows Registry Editor Version 5.00',
    '',
    '[HKEY_CURRENT_USER\\Software\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\AcmeDeskOfficeAddin]',
    '"DisplayName"="Acme Desk Office Add-in"',
    '"Publisher"="Acme Desk"',
    '"UninstallString"="\\"C:\\\\Users\\\\张三\\\\AppData\\\\Local\\\\AcmeDesk\\\\OfficeAddin\\\\uninstall.exe\\""',
    '"ExpandPath"=hex(2):43,00,3a,00,5c,00,61,00,00,00',
    '',
    '[HKEY_CURRENT_USER\\Software\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\AcmeDeskOfficeAddin\\SubKey]',
    '"Publisher"="Ignored Subkey Publisher"',
    '',
  ].join('\r\n')
  const parsed = parseRegExportUtf16(
    encodeUtf16LeBom(regText),
    'HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\AcmeDeskOfficeAddin'
  )
  assert.equal(parsed.Publisher.value, 'Acme Desk')
  assert.equal(parsed.ExpandPath.value, 'C:\\a')
  assert.equal(
    isVerifiedLegacyStandaloneUninstaller(parsed, {
      brand: { name: { full: 'Acme Desk' } },
      expectedUninstallExe: 'C:\\Users\\张三\\AppData\\Local\\AcmeDesk\\OfficeAddin\\uninstall.exe',
    }),
    true
  )

  // Legacy query parser still works for paths with spaces
  const sample = `
HKEY_CURRENT_USER\\Software\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\AcmeDeskOfficeAddin
    DisplayName    REG_SZ    Acme Desk Office Add-in
    Publisher    REG_SZ    Acme Desk
    UninstallString    REG_SZ    "C:\\Users\\Jane Doe\\AppData\\Local\\AcmeDesk\\OfficeAddin\\uninstall.exe"
`
  const qParsed = parseRegQueryValues(sample)
  assert.equal(qParsed.DisplayName.value, 'Acme Desk Office Add-in')
})

test('registerOfficeAddinIpc enforces main-frame caller origin guard on all 5 IPC channels (minor 9)', async () => {
  const handlers = new Map()
  const fakeIpc = { handle: (ch, fn) => handlers.set(ch, fn) }
  let calls = 0
  const fakeSvc = {
    getStatus: async () => { calls += 1; return { supported: true } },
    install: async () => { calls += 1; return { ok: true } },
    uninstall: async () => { calls += 1; return { ok: true } },
    openPermissionSettings: async () => { calls += 1; return { ok: true } },
    revealManual: async () => { calls += 1; return { ok: true } },
  }
  const mainFrame = { id: 'main' }
  registerOfficeAddinIpc(fakeIpc, () => fakeSvc, (event) => event && event.senderFrame === mainFrame)

  assert.equal(handlers.size, 5)
  for (const [ch, fn] of handlers.entries()) {
    assert.throws(() => fn({ senderFrame: { id: 'iframe' } }, {}), /only allowed from the main app frame/, ch)
    await fn({ senderFrame: mainFrame }, {})
  }
  assert.equal(calls, 5)
})

test('Windows N1: first install succeeds when WEF\\Developer is absent with GBK mojibake or non-English errors; access denied & uninstall read failures write nothing', async (t) => {
  const { tmpRoot, resourcesPath, brand } = await prepareForBrand(t, ACME_DIR)
  const dataDir = path.join(tmpRoot, 'data')
  const localAppData = path.join(tmpRoot, '王律师', 'AppData', 'Local')
  fs.mkdirSync(dataDir, { recursive: true })
  fs.mkdirSync(localAppData, { recursive: true })
  fs.writeFileSync(path.join(dataDir, 'site.json'), JSON.stringify({ site: 'cn' }))

  // Authentic GBK bytes of "错误: 系统找不到指定的注册表项或值。" decoded as UTF-8 -> mojibake
  const gbkMojibake = Buffer.from([
    0xb4, 0xed, 0xce, 0xf3, 0x3a, 0x20, 0xcf, 0xb5, 0xcd, 0xb3,
    0xd5, 0xd2, 0xb2, 0xbb, 0xb5, 0xbd, 0xd6, 0xb8, 0xb6, 0xa8,
    0xb5, 0xc4, 0xd7, 0xa2, 0xb2, 0xe1, 0xb1, 0xed, 0xcf, 0xee,
  ]).toString('utf8')

  const expectedManifest = path.join(localAppData, 'AcmeDesk', 'OfficeAddin', 'manifest.xml')

  // 1. Fresh machine WITHOUT WEF\Developer + GBK mojibake stderr:
  //    getStatus() does not create key; install() creates empty key via `reg add <key> /f` and succeeds!
  const regStoreGbk = new Map([['HKCU\\Software\\Microsoft\\Office\\16.0', new Map()]])
  const fakeGbk = createFakeWinReg(regStoreGbk, { missingKeyStderr: gbkMojibake })
  const svcGbk = createOfficeAddinService({
    platform: 'win32',
    brand,
    isPackaged: true,
    resourcesPath,
    dataDir,
    env: { LOCALAPPDATA: localAppData },
    runReg: fakeGbk.runReg,
  })

  const stBefore = await svcGbk.getStatus()
  assert.equal(stBefore.installed, false)
  assert.equal(regStoreGbk.has(WIN_WEF_DEV_KEY), false, 'getStatus must not create WEF\\Developer')

  // Uninstall when WEF\Developer is missing (GBK mojibake): must fail, NOT create key, NOT claim uninstalled
  fs.mkdirSync(path.dirname(expectedManifest), { recursive: true })
  fs.writeFileSync(expectedManifest, '<OfficeApp/>')
  const uninstMissing = await svcGbk.uninstall()
  assert.equal(uninstMissing.ok, false)
  assert.equal(uninstMissing.code, 'REGISTRY_READ_FAILED')
  assert.equal(regStoreGbk.has(WIN_WEF_DEV_KEY), false, 'uninstall must NEVER create empty WEF\\Developer key')
  assert.equal(fs.existsSync(expectedManifest), true, 'uninstall must not delete manifest when registry is unreadable')
  fs.unlinkSync(expectedManifest)

  // Install on fresh machine without WEF\Developer succeeds even though export on missing key returns GBK mojibake
  const instGbk = await svcGbk.install()
  assert.equal(instGbk.ok, true)
  assert.equal(instGbk.status.installed, true)
  assert.ok(fs.existsSync(expectedManifest))
  assert.equal(regStoreGbk.get(WIN_WEF_DEV_KEY).get(brand.ids.office.addinId).value, expectedManifest)
  // Verify `reg add <WEF\Developer> /f` (without /v) ran before export
  assert.ok(
    fakeGbk.log.some((a) => a[0] === 'add' && a[1] === WIN_WEF_DEV_KEY && a.includes('/f') && !a.includes('/v')),
    'install must ensure WEF\\Developer exists via `reg add <key> /f`'
  )

  // 2. Italian Windows missing-key stderr on fresh machine also succeeds
  const regStoreIt = new Map([['HKCU\\Software\\Microsoft\\Office\\16.0', new Map()]])
  const fakeIt = createFakeWinReg(regStoreIt, {
    missingKeyStderr: 'ERRORE: Impossibile trovare la chiave o il valore del Registro di sistema specificato.',
  })
  const localAppDataIt = path.join(tmpRoot, 'utente-it', 'AppData', 'Local')
  fs.mkdirSync(localAppDataIt, { recursive: true })
  const svcIt = createOfficeAddinService({
    platform: 'win32',
    brand,
    isPackaged: true,
    resourcesPath,
    dataDir,
    env: { LOCALAPPDATA: localAppDataIt },
    runReg: fakeIt.runReg,
  })
  const instIt = await svcIt.install()
  assert.equal(instIt.ok, true)
  assert.equal(instIt.status.installed, true)

  // 3. Real access denied on `reg add`: install fails and writes NOTHING (no manifest, no reg value)
  const localAppDataDenied = path.join(tmpRoot, 'denied', 'AppData', 'Local')
  fs.mkdirSync(localAppDataDenied, { recursive: true })
  const manifestDenied = path.join(localAppDataDenied, 'AcmeDesk', 'OfficeAddin', 'manifest.xml')
  const regStoreDenied = new Map([
    ['HKCU\\Software\\Microsoft\\Office\\16.0', new Map()],
    [WIN_WEF_DEV_KEY, new Map([['third-party-guid', { type: 'REG_SZ', value: 'C:\\Third\\manifest.xml' }]])],
  ])
  const svcAddDenied = createOfficeAddinService({
    platform: 'win32',
    brand,
    isPackaged: true,
    resourcesPath,
    dataDir,
    env: { LOCALAPPDATA: localAppDataDenied },
    runReg: createFakeWinReg(regStoreDenied, { denyAdd: true }).runReg,
  })
  const resAddDenied = await svcAddDenied.install()
  assert.equal(resAddDenied.ok, false)
  assert.equal(fs.existsSync(manifestDenied), false, 'access denied on reg add must not write manifest.xml')
  assert.equal(regStoreDenied.get(WIN_WEF_DEV_KEY).has(brand.ids.office.addinId), false)
  assert.equal(regStoreDenied.get(WIN_WEF_DEV_KEY).get('third-party-guid').value, 'C:\\Third\\manifest.xml')

  // 4. Minor 2 install side: `reg add <key> /f` succeeds, `reg export` fails -> install fails with REGISTRY_READ_FAILED
  //    and writes NOTHING while preserving third-party registrations
  const svcExportDenied = createOfficeAddinService({
    platform: 'win32',
    brand,
    isPackaged: true,
    resourcesPath,
    dataDir,
    env: { LOCALAPPDATA: localAppDataDenied },
    runReg: createFakeWinReg(regStoreDenied, { denyExport: true }).runReg,
  })
  const resExportDenied = await svcExportDenied.install()
  assert.equal(resExportDenied.ok, false)
  assert.equal(resExportDenied.code, 'REGISTRY_READ_FAILED')
  assert.equal(fs.existsSync(manifestDenied), false, 'install must not write manifest.xml when registry read fails')
  assert.equal(regStoreDenied.get(WIN_WEF_DEV_KEY).has(brand.ids.office.addinId), false)
  assert.equal(regStoreDenied.get(WIN_WEF_DEV_KEY).get('third-party-guid').value, 'C:\\Third\\manifest.xml')
})

test('macOS uninstall TCC denial records pendingAction=uninstall across restarts and retrying uninstall does not reinstall removed hosts (r2 minor 1)', async (t) => {
  const { tmpRoot, resourcesPath, brand } = await prepareForBrand(t, ACME_DIR)
  const dataDir = path.join(tmpRoot, 'data')
  const homedir = path.join(tmpRoot, 'home')
  fs.mkdirSync(dataDir, { recursive: true })
  fs.writeFileSync(path.join(dataDir, 'site.json'), JSON.stringify({ site: 'cn' }))

  const containerTouches = []
  const makeSpyFs = (denyHosts = []) => new Proxy(fs, {
    get(target, prop) {
      const val = target[prop]
      if (typeof val !== 'function') return val
      return (...args) => {
        const hit = args.find((a) => typeof a === 'string' && a.replace(/\\/g, '/').includes('Library/Containers'))
        if (hit) {
          const norm = hit.replace(/\\/g, '/')
          containerTouches.push(`${String(prop)}:${norm}`)
          if (denyHosts.some((d) => norm.includes(d))) {
            const err = new Error('Operation not permitted')
            err.code = 'EPERM'
            throw err
          }
        }
        return val.apply(target, args)
      }
    },
  })

  const mkSvc = (denyHosts = []) => createOfficeAddinService({
    platform: 'darwin',
    brand,
    isPackaged: true,
    resourcesPath,
    dataDir,
    homedir,
    fs: makeSpyFs(denyHosts),
  })

  const wordFile = path.join(homedir, 'Library/Containers/com.microsoft.Word/Data/Documents/wef/acmedesk-manifest.xml')
  const excelFile = path.join(homedir, 'Library/Containers/com.microsoft.Excel/Data/Documents/wef/acmedesk-manifest.xml')
  const pptFile = path.join(homedir, 'Library/Containers/com.microsoft.Powerpoint/Data/Documents/wef/acmedesk-manifest.xml')

  // Install all 3 first
  assert.equal((await mkSvc().install()).ok, true)
  assert.ok(fs.existsSync(wordFile) && fs.existsSync(excelFile) && fs.existsSync(pptFile))

  // Case A: All 3 apps denied during uninstall -> pendingAction === 'uninstall', persists across restart with 0 reads
  const allDenied = await mkSvc(['com.microsoft.Word', 'com.microsoft.Excel', 'com.microsoft.Powerpoint']).uninstall()
  assert.equal(allDenied.ok, false)
  assert.equal(allDenied.code, 'PERMISSION_DENIED')
  assert.equal(allDenied.pendingAction, 'uninstall')
  assert.equal(allDenied.status.permissionDenied, true)
  assert.equal(allDenied.status.pendingAction, 'uninstall')

  containerTouches.length = 0
  const stAfterAllDenied = await mkSvc().getStatus()
  assert.equal(stAfterAllDenied.permissionDenied, true)
  assert.equal(stAfterAllDenied.pendingAction, 'uninstall')
  assert.deepEqual(containerTouches, [], 'passive getStatus after uninstall denial must not probe ~/Library/Containers')

  // Case B: Partial denial during uninstall (Word & PowerPoint removed, Excel denied)
  const partialDenied = await mkSvc(['com.microsoft.Excel']).uninstall()
  assert.equal(partialDenied.ok, false)
  assert.equal(partialDenied.code, 'PERMISSION_DENIED')
  assert.equal(partialDenied.status.pendingAction, 'uninstall')
  assert.equal(partialDenied.status.hosts.find((h) => h.id === 'word').status, 'not-installed')
  assert.equal(partialDenied.status.hosts.find((h) => h.id === 'excel').status, 'permission-denied')
  assert.equal(partialDenied.status.hosts.find((h) => h.id === 'powerpoint').status, 'not-installed')
  assert.equal(fs.existsSync(wordFile), false)
  assert.equal(fs.existsSync(excelFile), true)
  assert.equal(fs.existsSync(pptFile), false)

  // Restart -> status still remembers pendingAction='uninstall' with 0 container touches
  containerTouches.length = 0
  const stRestartPartial = await mkSvc().getStatus()
  assert.equal(stRestartPartial.permissionDenied, true)
  assert.equal(stRestartPartial.pendingAction, 'uninstall')
  assert.deepEqual(containerTouches, [])

  // Grant Excel permission and retry uninstall -> removes Excel, leaves Word & PowerPoint uninstalled (never reinstalled!)
  const retried = await mkSvc().uninstall()
  assert.equal(retried.ok, true)
  assert.equal(retried.status.installed, false)
  assert.equal(retried.status.anyInstalled, false)
  assert.equal(retried.status.permissionDenied, false)
  assert.equal(retried.status.pendingAction, null)
  assert.equal(fs.existsSync(wordFile), false)
  assert.equal(fs.existsSync(excelFile), false)
  assert.equal(fs.existsSync(pptFile), false)
  assert.equal(fs.existsSync(path.join(dataDir, 'office-addin-state.json')), false)
})

test('desktop/main/main.js passes mainWindow.webContents.mainFrame caller-origin guard into registerOfficeAddinIpc (minor 9 wiring)', () => {
  const mainSrc = fs.readFileSync(path.join(__dirname, '../main/main.js'), 'utf8')
  const marker = 'registerOfficeAddinIpc('
  const start = mainSrc.indexOf(marker)
  assert.ok(start >= 0, 'main.js must call registerOfficeAddinIpc')

  // Extract balanced top-level arguments of registerOfficeAddinIpc(...)
  let depth = 0
  let cur = ''
  const args = []
  for (let i = start + marker.length; i < mainSrc.length; i++) {
    const ch = mainSrc[i]
    if (ch === '(' || ch === '{' || ch === '[') {
      depth += 1
      cur += ch
    } else if (ch === ')' || ch === '}' || ch === ']') {
      if (depth === 0 && ch === ')') {
        if (cur.trim()) args.push(cur.trim())
        break
      }
      depth -= 1
      cur += ch
    } else if (ch === ',' && depth === 0) {
      args.push(cur.trim())
      cur = ''
    } else {
      cur += ch
    }
  }

  assert.equal(args.length, 3, 'main.js must pass the 3rd caller-origin guard argument to registerOfficeAddinIpc')
  const makeGuard = new Function('mainWindow', `return (${args[2]})`)
  const mainFrame = { id: 'main-frame' }
  const guardWithWin = makeGuard({ webContents: { mainFrame } })
  assert.equal(guardWithWin({ senderFrame: mainFrame }), true)
  assert.equal(guardWithWin({ senderFrame: { id: 'iframe' } }), false)
  assert.equal(makeGuard(null)({ senderFrame: mainFrame }), false)
})
