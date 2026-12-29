// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Contract tests for OfficeAddinSection.vue, menu command registration, brand gating, and user-facing copy discipline (dev-board#71).

import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { COMMAND_BY_ID, buildMenuPayload, isEnabled } from '../../src/config/commands/index.js'

const __dirname = path.dirname(fileURLToPath(import.meta.url))
const FRONTEND = path.resolve(__dirname, '../..')

const read = (rel) => fs.readFileSync(path.join(FRONTEND, rel), 'utf8')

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
    for (const reqKey of ['manageAction', 'manualSetupCreateWefHint', 'externalRegistrationNote', 'statusExternal', 'statusConflict', 'errorFileConflict']) {
      assert.ok(section[reqKey], `${locale}/officeAddin.js missing ${reqKey}`)
    }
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
