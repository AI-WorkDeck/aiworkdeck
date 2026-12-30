// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2939: no outbound request that the privacy texts do not declare (CLAUDE.md).
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import test from 'node:test'
import { DEFAULT_BRAND_DIR } from '../lib/brand.mjs'
import { privacyTexts, undeclaredDownloadHosts } from '../lib/download-hosts.mjs'

const ROOT = path.resolve(DEFAULT_BRAND_DIR, '..', '..')
const brand = JSON.parse(fs.readFileSync(path.join(DEFAULT_BRAND_DIR, 'brand.json'), 'utf8'))
const texts = privacyTexts(ROOT, brand)

test('every host the desktop app may download from is named in all privacy texts of its site', () => {
  assert.deepEqual(undeclaredDownloadHosts(brand.sites, texts), [])
})

test('a host that is not named is reported once for every text', () => {
  const files = Object.keys(texts.cn)
  for (const expected of ['legal/PRIVACY.md (Chinese)', 'legal/PRIVACY.md (English)', 'brand/aiworkdeck/legal/cn/zh-CN/privacy.md',
    'brand/aiworkdeck/legal/cn/en-US/mobile-privacy.md', 'brand/fixtures/golden/website/legal-cn.json']) assert.ok(files.includes(expected), expected)
  const sites = { cn: { hosts: { fileDownloads: ['files-dl.aiworkdeck.com'] } } }
  assert.equal(undeclaredDownloadHosts(sites, texts).length, files.length)
  const named = Object.fromEntries(files.map((f) => [f, 'from `files-dl.aiworkdeck.com`.']))
  assert.deepEqual(undeclaredDownloadHosts(sites, { cn: named }), [])
  for (const near of ['x.files-dl.aiworkdeck.com', 'files-dl.aiworkdeck.com.example', 'files-dlxaiworkdeck.com']) {
    assert.deepEqual(undeclaredDownloadHosts(sites, { cn: { ...named, one: near } }), ['one: does not name files-dl.aiworkdeck.com'], near)
  }
})
