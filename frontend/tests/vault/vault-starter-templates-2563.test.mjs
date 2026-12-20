// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Team Vault 内置公开合同模板库（dev-board#2563）：清单校验、20 语种元数据、筛选分组、导入状态机与 UI 契约测试。

import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { resolve, dirname } from 'node:path'
import { verifyStarterTemplatesCatalog } from '../../../scripts/verify-vault-starter-templates.mjs'
import {
  isZhLocale,
  templateTitle,
  templateSummary,
  publisherDisplayName,
  publisherRole,
  licenseLabel,
  publisherNotice,
  templateAuthority,
  formatFileSize,
  isOpenableVaultDocument,
  filterAndGroupTemplates,
  applyImportResults,
  seedImportedState,
} from '../../src/components/vault/vaultStarterTemplates.js'

const __dirname = dirname(fileURLToPath(import.meta.url))
const REPO_ROOT = resolve(__dirname, '../../..')
const read = (p) => readFileSync(new URL(p, import.meta.url), 'utf8')

const ALL_LOCALES = [
  'en-US', 'zh-CN', 'zh-TW', 'ja-JP', 'ko-KR',
  'de-DE', 'fr-FR', 'es-ES', 'pt-BR', 'it-IT',
  'nl-NL', 'ru-RU', 'ar-SA', 'hi-IN', 'th-TH',
  'vi-VN', 'id-ID', 'ms-MY', 'tr-TR', 'el-GR',
]

async function loadVaultLocale(locale) {
  const modPath = resolve(REPO_ROOT, 'frontend/src/locales', locale, 'vault.js')
  const mod = await import(pathToFileURL(modPath).href)
  return mod.default
}

function makeTranslator(vaultDict) {
  return (key) => {
    if (!key) return ''
    const suffix = key.startsWith('vault.') ? key.slice('vault.'.length) : key
    return Object.prototype.hasOwnProperty.call(vaultDict, suffix) ? vaultDict[suffix] : key
  }
}

test('bundled starter templates manifest and files pass full SHA-256, hierarchy, version and license verification', () => {
  const res = verifyStarterTemplatesCatalog()
  assert.equal(res.ok, true, `integrity errors:\n${(res.errors || []).join('\n')}`)
  assert.ok(res.count >= 20, `expected >= 20 templates, got ${res.count}`)
  assert.ok(res.totalBytes < 3 * 1024 * 1024, `bundle too large: ${res.totalBytes}`)
})

test('every manifest i18n key resolves across all 20 locales with real non-English localization', async () => {
  const manifestPath = resolve(REPO_ROOT, 'backend/src/main/resources/vault-starter-templates/manifest.json')
  const manifest = JSON.parse(readFileSync(manifestPath, 'utf8'))

  const dicts = {}
  for (const loc of ALL_LOCALES) {
    dicts[loc] = await loadVaultLocale(loc)
  }

  for (const loc of ALL_LOCALES) {
    const t = makeTranslator(dicts[loc])
    for (const pub of manifest.publishers) {
      if (pub.nameKey) {
        assert.notEqual(t(pub.nameKey), pub.nameKey, `${loc} missing ${pub.nameKey}`)
      }
      assert.notEqual(t(pub.roleKey), pub.roleKey, `${loc} missing ${pub.roleKey}`)
      assert.notEqual(t(pub.licenseLabelKey), pub.licenseLabelKey, `${loc} missing ${pub.licenseLabelKey}`)
      assert.notEqual(t(pub.noticeKey), pub.noticeKey, `${loc} missing ${pub.noticeKey}`)
    }
    for (const item of manifest.templates) {
      assert.notEqual(t(item.titleKey), item.titleKey, `${loc} missing ${item.titleKey}`)
      assert.notEqual(t(item.summaryKey), item.summaryKey, `${loc} missing ${item.summaryKey}`)
      assert.notEqual(t(item.licenseLabelKey), item.licenseLabelKey, `${loc} missing ${item.licenseLabelKey}`)
      if (item.authorityKey) {
        assert.notEqual(t(item.authorityKey), item.authorityKey, `${loc} missing ${item.authorityKey}`)
      }
    }
  }

  // Verify zh-CN, zh-TW, ja-JP, de-DE actually render localized copy (not English fallback or "Public Reference").
  const samrPub = manifest.publishers.find((p) => p.id === 'prc-samr')
  const bontermsPub = manifest.publishers.find((p) => p.id === 'bonterms')
  const offerItem = manifest.templates.find((x) => x.id === 'intl/general-legal/employee-offer-letter-ca-exempt')
  const leaseItem = manifest.templates.find((x) => x.id === 'cn/prc-samr/urban-housing-lease-gf-2025-2614')

  const tEn = makeTranslator(dicts['en-US'])
  const tZh = makeTranslator(dicts['zh-CN'])
  const tTw = makeTranslator(dicts['zh-TW'])
  const tJa = makeTranslator(dicts['ja-JP'])
  const tDe = makeTranslator(dicts['de-DE'])

  // Zero untranslated "Public Reference" in Chinese UI
  assert.doesNotMatch(licenseLabel(samrPub, tZh), /Public Reference/i)
  assert.match(licenseLabel(samrPub, tZh), /官方示范文本/)
  assert.match(licenseLabel(samrPub, tTw), /官方示範文本/)
  assert.notEqual(publisherDisplayName(samrPub, tZh), publisherDisplayName(samrPub, tTw))
  assert.notEqual(templateTitle(leaseItem, tJa), templateTitle(leaseItem, tEn))
  assert.notEqual(templateTitle(leaseItem, tDe), templateTitle(leaseItem, tEn))
  assert.notEqual(publisherNotice(bontermsPub, tJa), publisherNotice(bontermsPub, tEn))
  assert.notEqual(publisherNotice(bontermsPub, tDe), publisherNotice(bontermsPub, tEn))

  // Offer Letter preserves California Exempt Employees restriction across locales
  assert.match(templateTitle(offerItem, tEn), /California Exempt/i)
  assert.match(templateTitle(offerItem, tZh), /加州豁免雇员/)
  assert.match(templateTitle(offerItem, tTw), /加州豁免僱員/)
  assert.match(templateTitle(offerItem, tJa), /カリフォルニア州/)
  assert.match(templateTitle(offerItem, tDe), /kalifornische.*Exempt/i)

  // Bonterms clearly states Cover/Setup Page incorporating separately published Standard Terms
  assert.match(publisherNotice(bontermsPub, tEn), /Cover and Setup Pages.*incorporates separately published Bonterms Standard Terms/i)
  assert.match(publisherNotice(bontermsPub, tZh), /封面页|引用纳入/)
})

test('filterAndGroupTemplates orders CN first for zh locales and searches localized metadata', async () => {
  const manifestPath = resolve(REPO_ROOT, 'backend/src/main/resources/vault-starter-templates/manifest.json')
  const catalog = JSON.parse(readFileSync(manifestPath, 'utf8'))
  const tEn = makeTranslator(await loadVaultLocale('en-US'))
  const tZh = makeTranslator(await loadVaultLocale('zh-CN'))
  const tJa = makeTranslator(await loadVaultLocale('ja-JP'))

  const enGroups = filterAndGroupTemplates(catalog, { jurisdiction: 'all', query: '', locale: 'en-US', t: tEn })
  assert.equal(enGroups[0].publisher.jurisdiction, 'intl')
  assert.equal(enGroups[enGroups.length - 1].publisher.id, 'prc-samr')

  const zhGroups = filterAndGroupTemplates(catalog, { jurisdiction: 'all', query: '', locale: 'zh-CN', t: tZh })
  assert.equal(zhGroups[0].publisher.id, 'prc-samr')

  const cnOnly = filterAndGroupTemplates(catalog, { jurisdiction: 'cn', query: '', locale: 'en-US', t: tEn })
  assert.equal(cnOnly.length, 1)
  assert.equal(cnOnly[0].publisher.id, 'prc-samr')
  assert.equal(cnOnly[0].items.length, 6)

  const searchedZh = filterAndGroupTemplates(catalog, { jurisdiction: 'all', query: 'GF-2025-2614', locale: 'zh-CN', t: tZh })
  assert.equal(searchedZh.length, 1)
  assert.equal(searchedZh[0].items[0].id, 'cn/prc-samr/urban-housing-lease-gf-2025-2614')

  const searchedJa = filterAndGroupTemplates(catalog, { jurisdiction: 'all', query: 'カリフォルニア州', locale: 'ja-JP', t: tJa })
  assert.equal(searchedJa.length, 1)
  assert.equal(searchedJa[0].items[0].id, 'intl/general-legal/employee-offer-letter-ca-exempt')
})

test('applyImportResults and seedImportedState track imported, skipped, copied and failed states safely', () => {
  let state = seedImportedState({ 'intl/common-paper/mutual-nda': 'Templates/Common Paper/Mutual NDA.docx' })
  assert.equal(state['intl/common-paper/mutual-nda'].status, 'existing')

  state = applyImportResults(state, [
    { id: 'cn/prc-samr/urban-housing-lease-gf-2025-2614', status: 'imported', path: '范本/市场监管总局合同示范文本库/城镇房屋租赁合同（GF—2025—2614）.docx', absPath: '/tmp/a.docx' },
    { id: 'intl/bonterms/cloud-terms-cover', status: 'copied', path: 'Templates/Bonterms/Cloud (1).docx', absPath: '/tmp/b.docx' },
    { id: 'intl/bonterms/baa-cover', status: 'failed', error: 'folder_locked' },
  ])
  assert.equal(state['cn/prc-samr/urban-housing-lease-gf-2025-2614'].status, 'imported')
  assert.equal(state['intl/bonterms/cloud-terms-cover'].status, 'copied')
  assert.equal(state['intl/bonterms/baa-cover'].status, 'failed')
  assert.equal(state['intl/bonterms/baa-cover'].error, 'folder_locked')
  assert.equal(state['intl/common-paper/mutual-nda'].status, 'existing')
})

test('locale helpers and document openness detection work as expected', () => {
  assert.equal(isZhLocale('zh-CN'), true)
  assert.equal(isZhLocale('zh-TW'), true)
  assert.equal(isZhLocale('en-US'), false)
  const mockT = (k) => ({ 'vault.t1': 'Localized Title', 'vault.auth': 'SAMR', 'vault.role': 'Role Label' }[k] || k)
  assert.equal(templateTitle({ title: 'Fallback', titleKey: 'vault.t1' }, mockT), 'Localized Title')
  assert.equal(templateTitle({ title: 'Fallback' }, mockT), 'Fallback')
  assert.equal(publisherRole({ roleKey: 'vault.role' }, mockT), 'Role Label')
  assert.equal(templateAuthority({ authorityKey: 'vault.auth', version: 'GF-2025-2614' }, mockT), 'SAMR (GF-2025-2614)')
  assert.equal(formatFileSize(512), '512 B')
  assert.equal(formatFileSize(28672), '28 KB')
  assert.equal(isOpenableVaultDocument('Templates/Common Paper/Mutual NDA.docx'), true)
  assert.equal(isOpenableVaultDocument('Templates/a.DOC'), true)
  assert.equal(isOpenableVaultDocument('Notes/a.md'), false)
})

test('UI components adhere to Obsidian Pine tokens, no-literal-button rule, and clean Vault wiring', () => {
  const modal = read('../../src/components/vault/VaultStarterTemplatesModal.vue')
  assert.doesNotMatch(modal, /<button[\s>]/, 'uni-h5 forbids literal <button> elements')
  assert.match(modal, /role="dialog"/)
  assert.match(modal, /vault\.starterImport/)
  assert.match(modal, /vault\.starterOpenInWord/)
  assert.match(modal, /vault\.starterLicense/)
  assert.match(modal, /licenseLabel/)
  assert.match(modal, /publisherRole/)
  assert.match(modal, /--awd-surface/)
  assert.match(modal, /--awd-accent/)
  assert.match(modal, /Escape/)

  const home = read('../../src/components/vault/VaultHome.vue')
  assert.match(home, /open-starter-templates/)
  assert.match(home, /vault\.addStarterTemplates/)
  assert.match(home, /open-file/)

  const ws = read('../../src/components/vault/VaultWorkspace.vue')
  assert.match(ws, /VaultStarterTemplatesModal/)
  assert.match(ws, /getVaultDiskPath/)
  assert.match(ws, /openLocalFilePath/)
  assert.match(ws, /isOpenableVaultDocument/)
})
