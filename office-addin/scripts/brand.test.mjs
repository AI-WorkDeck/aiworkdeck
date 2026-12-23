// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Another brand (AWD_BRAND_DIR) gets its own id, names, hosts and icons, and nothing of the default brand.
import test from 'node:test'
import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const addin = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
const brandDir = (name) => path.join(addin, '../brand/fixtures', name)
const run = (brand, args) => execFileSync(process.execPath, args, { cwd: addin, encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'], env: { ...process.env, ADDIN_BASE_URL: '', AWD_BRAND_DIR: brandDir(brand) } })
const evaluate = (brand, code) => JSON.parse(run(brand, ['--input-type=module', '-e', code]))
const DEFAULT_BRAND = /AI ?WorkDeck|aiworkdeck|workdeck\.ai|5d9024e8/i

test('the manifest of another brand holds its id, names and addresses', () => {
  const out = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-addin-'))
  try {
    run('acme', ['scripts/build-manifest.mjs', '--out', out])
    const manifest = fs.readFileSync(path.join(out, 'manifest.xml'), 'utf8').replace(/<!-- SPDX.*?-->/g, '')
    assert.match(manifest, /<Id>20733bd9-b712-41b2-9606-2d3b52bf759f<\/Id>/)
    assert.match(manifest, /<DisplayName DefaultValue="顶点案头">\s*<Override Locale="en-US" Value="Acme Desk"\/>/)
    assert.match(manifest, /<SupportUrl DefaultValue="https:\/\/www\.acmedesk\.example"\/>/)
    assert.match(manifest, /https:\/\/api\.acmedesk\.example\/office-addin\/taskpane\.html/)
    assert.doesNotMatch(manifest, DEFAULT_BRAND)
    assert.doesNotMatch(manifest, /\[\[|\{\{/)
  } finally { fs.rmSync(out, { recursive: true, force: true }) }
})

test('servers, account links, languages and texts follow the brand', () => {
  const acme = evaluate('acme', `
    import { resolveDefaultServerUrl } from './taskpane/lib/settings.js'
    import { legalUrl, rechargeUrl } from './taskpane/lib/site.js'
    import * as i18n from './taskpane/lib/i18n.js'
    i18n.setLang('fr-FR')
    console.log(JSON.stringify({
      own: resolveDefaultServerUrl('https://x.example', 'https://api.acmedesk.test'),
      ours: resolveDefaultServerUrl('https://x.example', 'https://addin.aiworkdeck.com'),
      account: rechargeUrl('https://api.acmedesk.example'), none: rechargeUrl('https://addin.aiworkdeck.com'),
      terms: legalUrl('https://api.acmedesk.test', 'terms'),
      languages: i18n.OFFERED_LOCALES.map((l) => l.code), french: i18n.getLangTag(), port: i18n.t('serverUrlPlaceholder'), name: i18n.brandName() }))`)
  assert.deepEqual(acme, {
    own: 'https://api.acmedesk.test', ours: 'https://x.example',
    account: 'https://acmedesk.example/account', none: '',
    terms: 'https://acmedesk.test/legal/terms',
    languages: ['zh-CN', 'zh-TW', 'en-US', 'ja-JP', 'ko-KR', 'tr-TR'], french: 'en-US',
    port: 'e.g. https://ai.yourfirm.com or http://127.0.0.1:5469', name: 'Acme Desk',
  })
})

test('a brand without a source address shows the copyright line only', () => {
  const html = evaluate('onesite', `
    import fs from 'node:fs'
    import { renderLegalNoticeHtml } from './legal-notice-html.mjs'
    console.log(JSON.stringify(renderLegalNoticeHtml(fs.readFileSync('taskpane.html', 'utf8'))))`)
  const footer = html.match(/<footer[\s\S]*<\/footer>/)[0]
  assert.match(footer, /独站测试有限公司/)
  assert.doesNotMatch(footer, /<a |<details|AGPL|\{\{/)
})
