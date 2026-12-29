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
  MAC_HOSTS,
  MAC_PRIVACY_URLS,
  WIN_WEF_DEV_KEY,
  parseRegQueryValues,
  isVerifiedLegacyStandaloneUninstaller,
} = require('../main/services/office-addin-service')

const REPO = path.join(__dirname, '..', '..')
const DEFAULT_BRAND_DIR = path.join(REPO, 'brand/aiworkdeck')
const ACME_DIR = path.join(REPO, 'brand/fixtures/acme')
const ONESITE_DIR = path.join(REPO, 'brand/fixtures/onesite')

async function prepareForBrand(t, brandDir) {
  const tmpRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-oa-svc-'))
  t.after(() => fs.rmSync(tmpRoot, { recursive: true, force: true }))
  const resourcesPath = path.join(tmpRoot, 'resources')
  const outDir = path.join(resourcesPath, 'office-addin')
  const { prepareOfficeAddinManifests } = await import(
    pathToFileURL(path.join(__dirname, '../scripts/prepare-office-addin-manifests.mjs')).href
  )
  const loaded = loadBrand({ dir: brandDir })
  const written = prepareOfficeAddinManifests({ loaded, outDir })
  const brand = appBrand(loaded)
  return { tmpRoot, resourcesPath, outDir, loaded, brand, written }
}

test('prepare-office-addin-manifests generates site-specific manifests for default, acme, and onesite brands', async (t) => {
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

test('macOS passive getStatus never probes ~/Library/Containers before first install', async (t) => {
  const { tmpRoot, resourcesPath, brand } = await prepareForBrand(t, ACME_DIR)
  const dataDir = path.join(tmpRoot, 'data')
  const homedir = path.join(tmpRoot, 'home')
  fs.mkdirSync(dataDir, { recursive: true })
  fs.writeFileSync(path.join(dataDir, 'site.json'), JSON.stringify({ site: 'intl' }))

  const probedPaths = []
  const wrappedFs = {
    ...fs,
    readFileSync(p, ...rest) {
      if (String(p).includes('Library/Containers')) probedPaths.push(String(p))
      return fs.readFileSync(p, ...rest)
    },
  }

  const svc = createOfficeAddinService({
    platform: 'darwin',
    brand,
    isPackaged: true,
    resourcesPath,
    dataDir,
    homedir,
    fs: wrappedFs,
  })

  const status = await svc.getStatus()
  assert.equal(status.supported, true)
  assert.equal(status.installed, false)
  assert.deepEqual(probedPaths, [], 'passive getStatus must not touch ~/Library/Containers')
})

test('macOS install, site mismatch detection, partial TCC denial without rollback, and safe uninstall', async (t) => {
  const { tmpRoot, resourcesPath, brand } = await prepareForBrand(t, ACME_DIR)
  const dataDir = path.join(tmpRoot, 'data')
  const homedir = path.join(tmpRoot, 'home')
  fs.mkdirSync(dataDir, { recursive: true })
  fs.writeFileSync(path.join(dataDir, 'site.json'), JSON.stringify({ site: 'cn' }))

  // Place an unrelated user file in Word's wef folder to ensure uninstall never removes it
  const wordWef = path.join(homedir, 'Library/Containers/com.microsoft.Word/Data/Documents/wef')
  fs.mkdirSync(wordWef, { recursive: true })
  const otherAddin = path.join(wordWef, 'other-vendor-manifest.xml')
  fs.writeFileSync(otherAddin, '<OfficeApp/>')

  const svc = createOfficeAddinService({
    platform: 'darwin',
    brand,
    isPackaged: true,
    resourcesPath,
    dataDir,
    homedir,
  })

  const installed = await svc.install()
  assert.equal(installed.ok, true)
  assert.equal(installed.status.installed, true)
  assert.equal(installed.status.siteMismatch, false)

  // Switch site to intl -> siteMismatch must be detected
  fs.writeFileSync(path.join(dataDir, 'site.json'), JSON.stringify({ site: 'intl' }))
  const mismatchStatus = await svc.getStatus()
  assert.equal(mismatchStatus.siteMismatch, true)
  assert.equal(mismatchStatus.installedSiteId, 'cn')
  assert.equal(mismatchStatus.targetSiteId, 'intl')

  // Simulate partial TCC denial on Excel + PowerPoint while Word succeeds: Word must NOT be rolled back
  const deniedFs = {
    ...fs,
    mkdirSync(p, opts) {
      if (String(p).includes('com.microsoft.Excel') || String(p).includes('com.microsoft.Powerpoint')) {
        const err = new Error('Operation not permitted')
        err.code = 'EPERM'
        throw err
      }
      return fs.mkdirSync(p, opts)
    },
    readFileSync(p, ...rest) {
      if (String(p).includes('com.microsoft.Excel') || String(p).includes('com.microsoft.Powerpoint')) {
        const err = new Error('Operation not permitted')
        err.code = 'EPERM'
        throw err
      }
      return fs.readFileSync(p, ...rest)
    },
  }
  const openedUrls = []
  const openedPaths = []
  const shownItems = []
  const partialSvc = createOfficeAddinService({
    platform: 'darwin',
    brand,
    isPackaged: true,
    resourcesPath,
    dataDir,
    homedir,
    fs: deniedFs,
    shell: {
      openExternal: async (url) => { openedUrls.push(url) },
      openPath: async (p) => { openedPaths.push(p); return '' },
      showItemInFolder: (p) => { shownItems.push(p) },
    },
  })

  const partial = await partialSvc.install()
  assert.equal(partial.ok, false)
  assert.equal(partial.code, 'PERMISSION_DENIED')
  assert.equal(partial.partial, true)
  assert.equal(partial.hosts.find((h) => h.id === 'word').status, 'installed')
  assert.equal(partial.hosts.find((h) => h.id === 'excel').status, 'permission-denied')
  assert.equal(partial.hosts.find((h) => h.id === 'powerpoint').status, 'permission-denied')
  // Word's manifest was updated to intl and NOT rolled back
  const wordManifest = path.join(wordWef, 'acmedesk-manifest.xml')
  assert.ok(fs.readFileSync(wordManifest, 'utf8').includes(brand.sites.intl.hosts.cloudBackend))

  // openPermissionSettings must NEVER open Privacy_AllFiles (Full Disk Access)
  const permRes = await partialSvc.openPermissionSettings()
  assert.equal(permRes.ok, true)
  assert.equal(openedUrls[0], MAC_PRIVACY_URLS[0])
  assert.ok(!openedUrls.some((u) => u.includes('Privacy_AllFiles')), 'must never steer user to Full Disk Access')

  // revealManual exports right-site manifest and opens folders for denied hosts
  const manualRes = await partialSvc.revealManual({ hostIds: ['excel', 'powerpoint'] })
  assert.equal(manualRes.ok, true)
  assert.equal(openedPaths.length, 2)
  assert.equal(shownItems.length, 1)
  assert.ok(fs.readFileSync(shownItems[0], 'utf8').includes(brand.sites.intl.hosts.cloudBackend))

  // Uninstall removes ONLY our manifest, keeping other-vendor-manifest.xml untouched
  const uninstalled = await svc.uninstall()
  assert.equal(uninstalled.ok, true)
  assert.equal(fs.existsSync(wordManifest), false)
  assert.equal(fs.existsSync(otherAddin), true, 'must never delete unrelated add-in files in wef/')
})

test('Windows install writes HKCU WEF\\Developer without admin and uninstall verifies legacy entry before removing', async (t) => {
  const { tmpRoot, resourcesPath, brand } = await prepareForBrand(t, ACME_DIR)
  const dataDir = path.join(tmpRoot, 'data')
  const localAppData = path.join(tmpRoot, 'LocalAppData')
  fs.mkdirSync(dataDir, { recursive: true })
  fs.mkdirSync(localAppData, { recursive: true })
  fs.writeFileSync(path.join(dataDir, 'site.json'), JSON.stringify({ site: 'cn' }))

  // In-memory Windows registry stub
  const regStore = new Map()
  const regLog = []
  const runReg = async (args) => {
    regLog.push(args)
    const [cmd, key] = args
    if (cmd === 'query') {
      const vIdx = args.indexOf('/v')
      const bucket = regStore.get(key)
      if (!bucket) throw Object.assign(new Error('ERROR: The system was unable to find the specified registry key'), { code: 1 })
      if (vIdx >= 0) {
        const name = args[vIdx + 1]
        if (!bucket.has(name)) throw Object.assign(new Error('ERROR: value not found'), { code: 1 })
        const entry = bucket.get(name)
        return { stdout: `\n${key}\n    ${name}    ${entry.type}    ${entry.value}\n`, stderr: '' }
      }
      const lines = [`\n${key}`]
      for (const [name, entry] of bucket.entries()) {
        lines.push(`    ${name}    ${entry.type}    ${entry.value}`)
      }
      return { stdout: lines.join('\n') + '\n', stderr: '' }
    }
    if (cmd === 'add') {
      const name = args[args.indexOf('/v') + 1]
      const type = args[args.indexOf('/t') + 1]
      const value = args[args.indexOf('/d') + 1]
      if (!regStore.has(key)) regStore.set(key, new Map())
      regStore.get(key).set(name, { type, value })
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

  // Seed Office 16.0 key + an unrelated developer add-in entry that must NEVER be touched
  regStore.set('HKCU\\Software\\Microsoft\\Office\\16.0', new Map())
  regStore.set(WIN_WEF_DEV_KEY, new Map([
    ['other-addin-guid', { type: 'REG_SZ', value: 'C:\\Other\\manifest.xml' }],
  ]))

  const svc = createOfficeAddinService({
    platform: 'win32',
    brand,
    isPackaged: true,
    resourcesPath,
    dataDir,
    env: { LOCALAPPDATA: localAppData },
    runReg,
  })

  const inst = await svc.install()
  assert.equal(inst.ok, true)
  assert.equal(inst.status.installed, true)
  assert.equal(inst.status.officeDetected, true)

  const expectedManifest = path.join(localAppData, 'AcmeDesk', 'OfficeAddin', 'manifest.xml')
  assert.ok(fs.existsSync(expectedManifest))
  assert.equal(regStore.get(WIN_WEF_DEV_KEY).get(brand.ids.office.addinId).value, expectedManifest)

  // Case A: mismatched legacy Uninstall key (wrong Publisher) -> must NOT delete uninstall.exe or key
  const legacyKey = 'HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\AcmeDeskOfficeAddin'
  const fakeUninst = path.join(localAppData, 'AcmeDesk', 'OfficeAddin', 'uninstall.exe')
  fs.writeFileSync(fakeUninst, 'not-ours')
  regStore.set(legacyKey, new Map([
    ['Publisher', { type: 'REG_SZ', value: 'Somebody Else' }],
    ['DisplayName', { type: 'REG_SZ', value: 'Acme Desk Office Add-in' }],
    ['UninstallString', { type: 'REG_SZ', value: `"${fakeUninst}"` }],
  ]))

  const uninstA = await svc.uninstall()
  assert.equal(uninstA.ok, true)
  assert.equal(uninstA.legacyCleaned, false)
  assert.equal(fs.existsSync(expectedManifest), false)
  assert.equal(regStore.get(WIN_WEF_DEV_KEY).has(brand.ids.office.addinId), false)
  assert.equal(regStore.get(WIN_WEF_DEV_KEY).has('other-addin-guid'), true, 'unrelated WEF\\Developer value must stay')
  assert.equal(fs.existsSync(fakeUninst), true, 'unverified uninstall.exe must stay untouched')
  assert.equal(regStore.has(legacyKey), true, 'unverified Uninstall key must stay untouched')

  // Case B: reinstall, then provide a verified legacy standalone entry matching brand & path -> must clean both
  await svc.install()
  regStore.set(legacyKey, new Map([
    ['Publisher', { type: 'REG_SZ', value: brand.name.full }],
    ['DisplayName', { type: 'REG_SZ', value: `${brand.name.full} Office Add-in` }],
    ['UninstallString', { type: 'REG_SZ', value: `"${fakeUninst}"` }],
  ]))

  const uninstB = await svc.uninstall()
  assert.equal(uninstB.ok, true)
  assert.equal(uninstB.legacyCleaned, true)
  assert.equal(fs.existsSync(fakeUninst), false)
  assert.equal(regStore.has(legacyKey), false)
  assert.equal(fs.existsSync(path.dirname(expectedManifest)), false, 'empty OfficeAddin dir cleaned')
})

test('parseRegQueryValues and isVerifiedLegacyStandaloneUninstaller handle Windows paths with spaces', () => {
  const sample = `
HKEY_CURRENT_USER\\Software\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\AcmeDeskOfficeAddin
    DisplayName    REG_SZ    Acme Desk Office Add-in
    Publisher    REG_SZ    Acme Desk
    UninstallString    REG_SZ    "C:\\Users\\Jane Doe\\AppData\\Local\\AcmeDesk\\OfficeAddin\\uninstall.exe"
`
  const parsed = parseRegQueryValues(sample)
  assert.equal(parsed.DisplayName.value, 'Acme Desk Office Add-in')
  assert.equal(
    isVerifiedLegacyStandaloneUninstaller(parsed, {
      brand: { name: { full: 'Acme Desk' } },
      expectedUninstallExe: 'C:\\Users\\Jane Doe\\AppData\\Local\\AcmeDesk\\OfficeAddin\\uninstall.exe',
    }),
    true
  )
  assert.equal(
    isVerifiedLegacyStandaloneUninstaller(parsed, {
      brand: { name: { full: 'Acme Desk' } },
      expectedUninstallExe: 'C:\\Other\\uninstall.exe',
    }),
    false
  )
})
