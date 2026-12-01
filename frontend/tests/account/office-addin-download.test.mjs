// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#1904：设置里没有 Office 插件下载入口。下载链接按当前站点（国内 / 国际）与系统（mac / Windows）区分，
// 指向插件云后端上的稳定安装包名（软链到带版本号的文件）。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { join, dirname } from 'node:path'
import { fileURLToPath } from 'node:url'
import { officeAddinDownloadUrl } from '../../src/utils/officeAddinDownload.js'

const SRC = join(dirname(fileURLToPath(import.meta.url)), '../../src')

test('国内站 / 国际站 × mac / Windows 各给对应安装包', () => {
  assert.equal(officeAddinDownloadUrl('cn', 'darwin'), 'https://addin.aiworkdeck.com/office-addin/dl/AI-WorkDeck-Office-Addin.dmg')
  assert.equal(officeAddinDownloadUrl('cn', 'win32'), 'https://addin.aiworkdeck.com/office-addin/dl/AI-WorkDeck-Office-Addin.exe')
  assert.equal(officeAddinDownloadUrl('intl', 'darwin'), 'https://addin.workdeck.ai/office-addin/dl/AI-WorkDeck-Office-Addin.dmg')
  assert.equal(officeAddinDownloadUrl('intl', 'win32'), 'https://addin.workdeck.ai/office-addin/dl/AI-WorkDeck-Office-Addin.exe')
})

test('站点未知时回落国内站（与 siteLinks 的兜底一致）', () => {
  assert.equal(officeAddinDownloadUrl(undefined, 'darwin'), 'https://addin.aiworkdeck.com/office-addin/dl/AI-WorkDeck-Office-Addin.dmg')
})

test('设置页插件访问令牌一节里有下载入口，文案走令牌', () => {
  const panel = readFileSync(join(SRC, 'components/userprofile/PersonalSettingsPanel.vue'), 'utf8')
  assert.match(panel, /\$t\('account\.officeAddinDownloadLabel'\)/)
  assert.match(panel, /@tap="openOfficeAddinDownload"/)
  assert.match(panel, /officeAddinDownloadUrl\(/)
})
