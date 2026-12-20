// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Team Vault 内置公开合同模板库（dev-board#2563）：清单校验、筛选分组、导入状态机与 UI 契约测试。

import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { verifyStarterTemplatesCatalog } from '../../../scripts/verify-vault-starter-templates.mjs'
import {
  isZhLocale,
  templateTitle,
  templateSummary,
  publisherDisplayName,
  formatFileSize,
  isOpenableVaultDocument,
  filterAndGroupTemplates,
  applyImportResults,
  seedImportedState,
} from '../../src/components/vault/vaultStarterTemplates.js'

const read = (p) => readFileSync(new URL(p, import.meta.url), 'utf8')

test('bundled starter templates manifest and files pass full SHA-256 and license verification', () => {
  const res = verifyStarterTemplatesCatalog()
  assert.equal(res.ok, true, `integrity errors:\n${(res.errors || []).join('\n')}`)
  assert.ok(res.count >= 20, `expected >= 20 templates, got ${res.count}`)
  assert.ok(res.totalBytes < 3 * 1024 * 1024, `bundle too large: ${res.totalBytes}`)
})

test('filterAndGroupTemplates orders CN first for zh locales and Intl first for non-zh locales', () => {
  const catalog = {
    publishers: [
      { id: 'common-paper', name: 'Common Paper', nameZh: 'Common Paper（国际）', jurisdiction: 'intl' },
      { id: 'prc-public', name: 'PRC Public Model Contracts', nameZh: '中国公开示范文本', jurisdiction: 'cn' },
    ],
    templates: [
      {
        id: 'intl/common-paper/mutual-nda',
        title: 'Mutual NDA (v1.1)',
        titleZh: '双向保密协议（Common Paper v1.1）',
        summary: 'Balanced mutual NDA',
        summaryZh: '双方对等保密协议',
        publisherId: 'common-paper',
        publisher: 'Common Paper',
        jurisdiction: 'intl',
        category: 'nda',
        filename: 'Common Paper - Mutual NDA (v1.1).docx',
      },
      {
        id: 'cn/prc-public/employment-contract',
        title: 'Employment Contract',
        titleZh: '劳动合同（全日制通用示范文本）',
        summary: 'PRC employment contract',
        summaryZh: '参照人社部劳动合同示范文本',
        publisherId: 'prc-public',
        publisher: 'PRC Public Model Contracts',
        jurisdiction: 'cn',
        category: 'employment',
        filename: '劳动合同（全日制通用示范文本）.docx',
      },
    ],
  }

  const enGroups = filterAndGroupTemplates(catalog, { jurisdiction: 'all', query: '', locale: 'en-US' })
  assert.deepEqual(enGroups.map((g) => g.publisher.id), ['common-paper', 'prc-public'])

  const zhGroups = filterAndGroupTemplates(catalog, { jurisdiction: 'all', query: '', locale: 'zh-CN' })
  assert.deepEqual(zhGroups.map((g) => g.publisher.id), ['prc-public', 'common-paper'])

  const cnOnly = filterAndGroupTemplates(catalog, { jurisdiction: 'cn', query: '', locale: 'en-US' })
  assert.equal(cnOnly.length, 1)
  assert.equal(cnOnly[0].publisher.id, 'prc-public')

  const searched = filterAndGroupTemplates(catalog, { jurisdiction: 'all', query: '劳动合同', locale: 'zh-CN' })
  assert.equal(searched.length, 1)
  assert.equal(searched[0].items[0].id, 'cn/prc-public/employment-contract')
})

test('applyImportResults and seedImportedState track imported, skipped, copied and failed states safely', () => {
  let state = seedImportedState({ 'intl/common-paper/mutual-nda': 'Templates/Common Paper/Mutual NDA.docx' })
  assert.equal(state['intl/common-paper/mutual-nda'].status, 'existing')

  state = applyImportResults(state, [
    { id: 'cn/prc-public/mutual-nda', status: 'imported', path: '范本/中国公开示范文本/双向保密协议（NDA）.docx', absPath: '/tmp/a.docx' },
    { id: 'intl/bonterms/cloud-terms-cover', status: 'copied', path: 'Templates/Bonterms/Cloud (1).docx', absPath: '/tmp/b.docx' },
    { id: 'intl/bonterms/baa-cover', status: 'failed', error: 'folder_locked' },
  ])
  assert.equal(state['cn/prc-public/mutual-nda'].status, 'imported')
  assert.equal(state['intl/bonterms/cloud-terms-cover'].status, 'copied')
  assert.equal(state['intl/bonterms/baa-cover'].status, 'failed')
  assert.equal(state['intl/bonterms/baa-cover'].error, 'folder_locked')
  assert.equal(state['intl/common-paper/mutual-nda'].status, 'existing')
})

test('locale helpers and document openness detection work as expected', () => {
  assert.equal(isZhLocale('zh-CN'), true)
  assert.equal(isZhLocale('zh-TW'), true)
  assert.equal(isZhLocale('en-US'), false)
  assert.equal(templateTitle({ title: 'NDA', titleZh: '保密协议' }, 'zh-CN'), '保密协议')
  assert.equal(templateTitle({ title: 'NDA', titleZh: '保密协议' }, 'en-US'), 'NDA')
  assert.equal(templateSummary({ summary: 'EN', summaryZh: '中文' }, 'zh-CN'), '中文')
  assert.equal(publisherDisplayName({ name: 'PRC', nameZh: '中国' }, 'zh-CN'), '中国')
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
