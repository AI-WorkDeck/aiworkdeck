// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Contract tests for OfficeAddinSection.vue, menu command registration, brand gating, and user-facing copy discipline (dev-board#71).

import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { COMMANDS, COMMAND_BY_ID, buildMenuPayload, commandLabel, isEnabled } from '../../src/config/commands/index.js'

const __dirname = path.dirname(fileURLToPath(import.meta.url))
const FRONTEND = path.resolve(__dirname, '../..')

const read = (rel) => fs.readFileSync(path.join(FRONTEND, rel), 'utf8')

function loadMenuBridge({ hasOfficeAddin, role = 'LAWYER' }) {
  const src = read('src/utils/appMenuBridge.js')
    .replace(/^import .*$/gm, '')
    .replace(/export /g, '')
  const emitted = []
  const pushedPayloads = []
  const navigated = []
  const uni = {
    $emit: (ev, payload) => emitted.push({ ev, payload }),
    $on: () => {},
    reLaunch: (opts) => navigated.push({ kind: 'reLaunch', url: opts.url }),
    navigateTo: (opts) => navigated.push({ kind: 'navigateTo', url: opts.url }),
    showToast: () => {},
    showModal: () => {},
  }
  const host = {
    menu: {
      setState: (payload) => pushedPayloads.push(payload),
      onAction: () => {},
    },
  }
  // Execute immediately without waiting on 100ms debounce timer
  const immediateSetTimeout = (fn) => { fn(); return 1 }
  const bridge = new Function(
    'DOWNLOAD_PAGE', 'HAS_OFFICE_ADDIN', 'host', 'isDesktopHost', 'hostPlatform',
    'COMMAND_BY_ID', 'COMMANDS', 'buildMenuPayload', 'commandLabel', 'isEnabled',
    'getAppLanguage', 'getAppLanguagePreference', 'setAppLanguage', 'APP_LANGUAGE_EVENT',
    't', 'applyI18nLocale', 'runMenuUndoRedo', 'uni', 'setTimeout',
    `${src}; return { setMenuPage, listAvailableCommands, runCommandById };`
  )(
    'https://example.invalid', hasOfficeAddin, host, () => true, () => 'darwin',
    COMMAND_BY_ID, COMMANDS, buildMenuPayload, commandLabel, isEnabled,
    () => 'zh-CN', () => 'zh-CN', () => 'zh-CN', 'awd:lang',
    (k) => k, () => {}, () => {}, uni, immediateSetTimeout
  )
  bridge.setMenuPage('workbench', { role })
  return { bridge, emitted, pushedPayloads, navigated }
}

function loadOfficeAddinComponent({ hasOfficeAddin, officeAddinApi }) {
  const vueSrc = read('src/components/settings/OfficeAddinSection.vue').replace(/\r\n/g, '\n')
  const openTag = '\n<script>\n'
  const closeTag = '\n</script>'
  const startIdx = vueSrc.indexOf(openTag)
  const endIdx = startIdx >= 0 ? vueSrc.indexOf(closeTag, startIdx + openTag.length) : -1
  assert.ok(startIdx >= 0 && endIdx > startIdx, 'OfficeAddinSection.vue must have a <script> block')
  const body = vueSrc.slice(startIdx + openTag.length, endIdx)
    .replace(/^import .*$/gm, '')
    .replace(/export\s+default\s+/, 'return ')
  const toasts = []
  const modals = []
  const uni = {
    showToast: (o) => toasts.push(o),
    showModal: (o) => modals.push(o),
  }
  const host = { officeAddin: officeAddinApi, chrome: { platform: 'darwin' } }
  const def = new Function(
    'SettingsSection', 'HAS_OFFICE_ADDIN', 'host', 'getSiteStatus', 'selectSite',
    'resetSiteLinks', 'openExternalUrl', 'officeAddinDownloadUrl', 'getAppLanguage', 'uni',
    body
  )(
    {}, hasOfficeAddin, host, async () => null, async () => {},
    () => {}, () => {}, () => 'https://example.invalid', () => 'zh-CN', uni
  )
  const vm = { ...def.data(), $t: (k) => k }
  for (const [k, fn] of Object.entries(def.computed || {})) {
    Object.defineProperty(vm, k, { get: () => fn.call(vm), enumerable: true, configurable: true })
  }
  for (const [k, fn] of Object.entries(def.methods || {})) {
    vm[k] = fn.bind(vm)
  }
  return { vm, toasts, modals, vueSrc }
}

test('Tools menu includes tools.officeAddin routing to Settings -> Components, hidden from CLIENT and brands without ids.office (finding E)', () => {
  const cmd = COMMAND_BY_ID.get('tools.officeAddin')
  assert.ok(cmd, 'tools.officeAddin must be registered')
  assert.equal(cmd.menu, 'tools')
  assert.equal(cmd.run, 'app:openSettings:components')
  assert.equal(isEnabled(cmd, { page: 'workbench', role: 'LAWYER', flags: { hasOfficeAddin: true } }), true)
  assert.equal(isEnabled(cmd, { page: 'workbench', role: 'CLIENT', flags: { hasOfficeAddin: true } }), false)
  assert.equal(isEnabled(cmd, { page: 'workbench', role: 'LAWYER', flags: { hasOfficeAddin: false } }), false)

  const withAddin = buildMenuPayload({ page: 'workbench', role: 'LAWYER', flags: { hasOfficeAddin: true } }, 'zh-CN')
  const toolsWith = withAddin.menus.find((m) => m.id === 'tools')
  assert.ok(toolsWith.items.some((i) => i.id === 'tools.officeAddin'))

  const withoutAddin = buildMenuPayload({ page: 'workbench', role: 'LAWYER', flags: { hasOfficeAddin: false } }, 'zh-CN')
  const toolsWithout = withoutAddin.menus.find((m) => m.id === 'tools')
  assert.equal(toolsWithout.items.some((i) => i.id === 'tools.officeAddin'), false, 'brands without ids.office must hide the menu item')
})

test('OfficeAddinSection mounts in AdminPane components view and PersonalSettingsPanel links to it with brand gating', () => {
  const admin = read('src/components/admin/AdminPane.vue')
  assert.match(admin, /<OfficeAddinSection\s*\/>/)
  assert.match(admin, /<PersonalSettingsPanel\s+@open-office-addin="onNavTap\(\{ key: 'components' \}\)"\s*\/>/)

  const personal = read('src/components/userprofile/PersonalSettingsPanel.vue')
  assert.match(personal, /emits:\s*\['open-office-addin'\]/)
  assert.match(personal, /HAS_OFFICE_ADDIN/)
  assert.match(personal, /officeAddin\.manageAction/)
})

test('appMenuBridge hides and blocks tools.officeAddin when HAS_OFFICE_ADDIN is false, and routes it when true (finding E)', async () => {
  const withoutBrand = loadMenuBridge({ hasOfficeAddin: false, role: 'LAWYER' })
  assert.equal(withoutBrand.bridge.listAvailableCommands().some((c) => c.id === 'tools.officeAddin'), false)
  const toolsWithout = withoutBrand.pushedPayloads.at(-1).menus.find((m) => m.id === 'tools')
  assert.equal(toolsWithout.items.some((i) => i.id === 'tools.officeAddin'), false)
  await withoutBrand.bridge.runCommandById('tools.officeAddin')
  assert.deepEqual(withoutBrand.emitted, [], 'disabled brand must not execute tools.officeAddin')

  const withBrand = loadMenuBridge({ hasOfficeAddin: true, role: 'LAWYER' })
  assert.equal(withBrand.bridge.listAvailableCommands().some((c) => c.id === 'tools.officeAddin'), true)
  const toolsWith = withBrand.pushedPayloads.at(-1).menus.find((m) => m.id === 'tools')
  assert.equal(toolsWith.items.some((i) => i.id === 'tools.officeAddin'), true)
  await withBrand.bridge.runCommandById('tools.officeAddin')
  assert.deepEqual(withBrand.emitted, [{ ev: 'awd:command', payload: { verb: 'openSettings', arg: 'components' } }])

  const clientRole = loadMenuBridge({ hasOfficeAddin: true, role: 'CLIENT' })
  await clientRole.bridge.runCommandById('tools.officeAddin')
  assert.deepEqual(clientRole.emitted, [], 'CLIENT role must not execute tools.officeAddin')
})

test('OfficeAddinSection honors HAS_OFFICE_ADDIN=false and retries uninstall (not install) after macOS uninstall denial (finding E & r2 minor 1)', async () => {
  // 1. Finding E: brand without ids.office -> supported stays false and refresh() does not probe IPC
  let statusCalls = 0
  const noBrand = loadOfficeAddinComponent({
    hasOfficeAddin: false,
    officeAddinApi: { getStatus: async () => { statusCalls += 1; return { supported: true } } },
  })
  noBrand.vm.status.supported = true
  assert.equal(noBrand.vm.supported, false, 'OfficeAddinSection must not render when HAS_OFFICE_ADDIN is false')
  await noBrand.vm.refresh()
  assert.equal(statusCalls, 0, 'refresh() must not invoke IPC when HAS_OFFICE_ADDIN is false')

  // 2. Minor 1 (round 2): macOS uninstall denied -> Retry calls uninstall(), NEVER install()
  const calls = []
  const withBrand = loadOfficeAddinComponent({
    hasOfficeAddin: true,
    officeAddinApi: {
      getStatus: async () => ({
        supported: true,
        platform: 'darwin',
        permissionDenied: true,
        pendingAction: 'uninstall',
        anyInstalled: false,
        hosts: [
          { id: 'word', name: 'Word', status: 'not-installed' },
          { id: 'excel', name: 'Excel', status: 'permission-denied' },
          { id: 'powerpoint', name: 'PowerPoint', status: 'not-installed' },
        ],
      }),
      install: async () => { calls.push('install'); return { ok: true } },
      uninstall: async () => {
        calls.push('uninstall')
        return {
          ok: true,
          code: 'OK',
          status: {
            supported: true,
            platform: 'darwin',
            permissionDenied: false,
            pendingAction: null,
            anyInstalled: false,
            installed: false,
            hosts: [
              { id: 'word', name: 'Word', status: 'not-installed' },
              { id: 'excel', name: 'Excel', status: 'not-installed' },
              { id: 'powerpoint', name: 'PowerPoint', status: 'not-installed' },
            ],
          },
        }
      },
    },
  })
  await withBrand.vm.refresh()
  assert.equal(withBrand.vm.supported, true)
  assert.equal(withBrand.vm.isPendingUninstall, true)
  assert.equal(withBrand.vm.primaryActionLabel, 'officeAddin.retryBtn')
  await withBrand.vm.handlePrimaryAction()
  assert.deepEqual(calls, ['uninstall'], 'top Retry button after uninstall denial must call uninstall, never install')

  // Also verify banner Retry button calls uninstall when pendingAction === 'uninstall'
  calls.length = 0
  withBrand.vm.status.permissionDenied = true
  withBrand.vm.status.pendingAction = 'uninstall'
  await withBrand.vm.handleRetry()
  assert.deepEqual(calls, ['uninstall'], 'banner Retry button after uninstall denial must call uninstall, never install')

  // And when pendingAction === 'install', Retry still calls install()
  calls.length = 0
  withBrand.vm.status.permissionDenied = true
  withBrand.vm.status.pendingAction = 'install'
  assert.equal(withBrand.vm.isPendingUninstall, false)
  await withBrand.vm.handleRetry()
  assert.deepEqual(calls, ['install'])

  // Template wiring check for uninstall permission-denied controls
  assert.match(withBrand.vueSrc, /@click="handlePrimaryAction"/)
  assert.match(withBrand.vueSrc, /@click="handleRetry"/)
  assert.match(withBrand.vueSrc, /macUninstallPermissionNote/)
  assert.match(withBrand.vueSrc, /v-if="!isPendingUninstall"/)
})

test('OfficeAddinSection ordinary failure Retry remembers lastFailedAction (uninstall vs install)', async () => {
  const calls = []
  let failUninstall = true
  let failInstall = true
  const comp = loadOfficeAddinComponent({
    hasOfficeAddin: true,
    officeAddinApi: {
      getStatus: async () => ({ supported: true, platform: 'win32', installed: true, anyInstalled: true }),
      install: async () => {
        calls.push('install')
        if (failInstall) return { ok: false, code: 'INSTALL_FAILED', status: { supported: true, platform: 'win32', installed: false, anyInstalled: false } }
        return { ok: true, code: 'OK', status: { supported: true, platform: 'win32', installed: true, anyInstalled: true } }
      },
      uninstall: async () => {
        calls.push('uninstall')
        if (failUninstall) return { ok: false, code: 'REGISTRY_READ_FAILED', status: { supported: true, platform: 'win32', installed: true, anyInstalled: true } }
        return { ok: true, code: 'OK', status: { supported: true, platform: 'win32', installed: false, anyInstalled: false } }
      },
    },
  })
  await comp.vm.refresh()

  // Ordinary uninstall failure sets lastFailedAction = 'uninstall'; Retry must call uninstall(), NEVER install()
  await comp.vm.performUninstall()
  assert.equal(comp.vm.lastFailedAction, 'uninstall')
  assert.equal(comp.vm.errorMessage, 'officeAddin.uninstallFailed')
  calls.length = 0
  failUninstall = false
  await comp.vm.handleErrorRetry()
  assert.deepEqual(calls, ['uninstall'], 'Retry after ordinary uninstall failure must call uninstall, never install')
  assert.equal(comp.vm.lastFailedAction, null)
  assert.equal(comp.vm.errorMessage, '')

  // Ordinary install failure sets lastFailedAction = 'install'; Retry calls install()
  calls.length = 0
  await comp.vm.handleInstall()
  assert.equal(comp.vm.lastFailedAction, 'install')
  assert.equal(comp.vm.errorMessage, 'officeAddin.installFailedWin')
  calls.length = 0
  failInstall = false
  await comp.vm.handleErrorRetry()
  assert.deepEqual(calls, ['install'], 'Retry after ordinary install failure must call install')
  assert.equal(comp.vm.lastFailedAction, null)
  assert.equal(comp.vm.errorMessage, '')

  // Template wiring: error banner Retry uses handleErrorRetry and hides download fallback after uninstall failure
  assert.match(comp.vueSrc, /@click="handleErrorRetry"/)
  assert.match(comp.vueSrc, /v-if="lastFailedAction !== 'uninstall'"/)
})

test('OfficeAddinSection enforces plain user-facing copy, parent-folder wef guidance, external registration notice, and brand gating', () => {
  const src = read('src/components/settings/OfficeAddinSection.vue')
  // Uses SettingsSection directly (no nested cards), no literal <button>, and pure --awd-* tokens
  assert.match(src, /<SettingsSection/)
  assert.doesNotMatch(src, /<button\b/)
  assert.doesNotMatch(src, /#[0-9a-fA-F]{3,8}/, 'no hardcoded hex colors')
  // Brand gating (finding E)
  assert.match(src, /HAS_OFFICE_ADDIN/)
  // Site mismatch banner only renders when status.siteMismatch is true
  assert.match(src, /v-if="status\.siteMismatch"/)
  // External registration banner renders when Windows points elsewhere (minor 3)
  assert.match(src, /v-if="status\.externalRegistration"/)
  // Unchosen multi-site brand prompts site choice instead of defaulting to cn
  assert.match(src, /v-if="needsSiteSelection"/)
  // Manual fallback switches to create-wef instructions when parent folder is opened (finding C)
  assert.match(src, /manualOpenedParent/)
  assert.match(src, /manualSetupCreateWefHint/)
  // macOS permission guidance uses openPermissionSettings (never mentions Full Disk Access)
  assert.match(src, /handleOpenPermissionSettings/)
  assert.doesNotMatch(src, /Privacy_AllFiles|fullDiskAccess|完全磁盘访问|Full Disk Access/i)
})

test('all 20 locales avoid internal engineering jargon and include parent-folder wef guidance (finding C & minor 8)', async () => {
  const localesDir = path.join(FRONTEND, 'src/locales')
  const locales = fs.readdirSync(localesDir).filter((d) => fs.statSync(path.join(localesDir, d)).isDirectory())
  assert.equal(locales.length, 20)

  const forbiddenAll = /\b(manifest|registry|sideload|tcc|full disk access)\b|注册表|清单|容器|完全磁盘访问|完整磁碟取用/i
  const forbiddenWef = /\bwef\b/i
  for (const locale of locales) {
    const mod = await import(pathToFileURL(path.join(localesDir, locale, 'officeAddin.js')).href)
    const section = mod.default
    assert.ok(section && typeof section === 'object', `${locale}/officeAddin.js missing default export`)
    for (const reqKey of ['manageAction', 'macUninstallPermissionNote', 'manualSetupCreateWefHint', 'externalRegistrationNote', 'statusExternal', 'statusConflict', 'errorFileConflict']) {
      assert.ok(section[reqKey], `${locale}/officeAddin.js missing ${reqKey}`)
    }
    assert.match(section.macUninstallPermissionNote, /\{apps\}/, `${locale}.officeAddin.macUninstallPermissionNote must include {apps}`)
    assert.match(section.manualSetupCreateWefHint, /\bwef\b/, `${locale}.officeAddin.manualSetupCreateWefHint must name the wef folder`)
    for (const [k, v] of Object.entries(section)) {
      assert.equal(typeof v, 'string', `${locale}.officeAddin.${k} must be string`)
      assert.doesNotMatch(v, forbiddenAll, `${locale}.officeAddin.${k} contains forbidden jargon: ${v}`)
      if (k !== 'manualSetupCreateWefHint') {
        assert.doesNotMatch(v, forbiddenWef, `${locale}.officeAddin.${k} must not expose "wef": ${v}`)
      }
    }
  }
})
