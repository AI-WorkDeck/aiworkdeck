// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Contract tests for OfficeAddinSection.vue, menu command registration, and user-facing copy discipline (dev-board#71).

import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { COMMAND_BY_ID, isEnabled } from '../../src/config/commands/index.js'

const __dirname = path.dirname(fileURLToPath(import.meta.url))
const FRONTEND = path.resolve(__dirname, '../..')

const read = (rel) => fs.readFileSync(path.join(FRONTEND, rel), 'utf8')

test('Tools menu includes tools.officeAddin routing to Settings -> Components and hidden from CLIENT view', () => {
  const cmd = COMMAND_BY_ID.get('tools.officeAddin')
  assert.ok(cmd, 'tools.officeAddin must be registered')
  assert.equal(cmd.menu, 'tools')
  assert.equal(cmd.run, 'app:openSettings:components')
  assert.equal(isEnabled(cmd, { page: 'workbench', role: 'LAWYER' }), true)
  assert.equal(isEnabled(cmd, { page: 'workbench', role: 'CLIENT' }), false)
})

test('OfficeAddinSection mounts in AdminPane components view and PersonalSettingsPanel links to it', () => {
  const admin = read('src/components/admin/AdminPane.vue')
  assert.match(admin, /<OfficeAddinSection\s*\/>/)
  assert.match(admin, /<PersonalSettingsPanel\s+@open-office-addin="onNavTap\(\{ key: 'components' \}\)"\s*\/>/)

  const personal = read('src/components/userprofile/PersonalSettingsPanel.vue')
  assert.match(personal, /emits:\s*\['open-office-addin'\]/)
  assert.match(personal, /officeAddinManageAction/)
})

test('OfficeAddinSection enforces plain user-facing copy and hides site labels unless mismatched or unchosen', () => {
  const src = read('src/components/settings/OfficeAddinSection.vue')
  const code = src.replace(/<!--[\s\S]*?-->/g, '').replace(/\/\/[^\n]*/g, '')
  // Uses SettingsSection directly (no nested cards) and pure --awd-* tokens
  assert.match(code, /<SettingsSection/)
  assert.doesNotMatch(code, /#[0-9a-fA-F]{3,8}/, 'no hardcoded hex colors')
  // Site mismatch banner only renders when status.siteMismatch is true
  assert.match(code, /v-if="status\.siteMismatch"/)
  // Unchosen multi-site brand prompts site choice instead of defaulting to cn
  assert.match(code, /v-if="needsSiteSelection"/)
  // macOS permission guidance uses openPermissionSettings (never mentions Full Disk Access)
  assert.match(code, /handleOpenPermissionSettings/)
  assert.doesNotMatch(code, /Privacy_AllFiles|fullDiskAccess|完全磁盘访问|Full Disk Access/i)
})

test('all 20 locales avoid internal engineering jargon and Full Disk Access in Office add-in copy', async () => {
  const localesDir = path.join(FRONTEND, 'src/locales')
  const locales = fs.readdirSync(localesDir).filter((d) => fs.statSync(path.join(localesDir, d)).isDirectory())
  assert.equal(locales.length, 20)

  const forbidden = /\b(wef|manifest|registry|sideload|tcc|full disk access)\b|注册表|清单|容器|完全磁盘访问|完整磁碟取用/i
  for (const locale of locales) {
    const adminMod = await import(pathToFileURL(path.join(localesDir, locale, 'admin.js')).href)
    const section = adminMod.default && adminMod.default.officeAddin
    assert.ok(section && typeof section === 'object', `${locale}/admin.js missing officeAddin`)
    for (const [k, v] of Object.entries(section)) {
      assert.equal(typeof v, 'string', `${locale}.officeAddin.${k} must be string`)
      assert.doesNotMatch(v, forbidden, `${locale}.officeAddin.${k} contains forbidden jargon: ${v}`)
    }
    const accountMod = await import(pathToFileURL(path.join(localesDir, locale, 'account.js')).href)
    assert.ok(accountMod.default && accountMod.default.officeAddinManageAction, `${locale}/account.js missing officeAddinManageAction`)
  }
})
