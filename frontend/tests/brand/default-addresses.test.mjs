// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// The addresses the default brand gives in frontend code, as literals taken from the code before it read the brand
// folder. A change of brand/aiworkdeck/brand.json that moves one of them must show up here.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import * as brand from '../../src/config/brand.js'
import { officeAddinDownloadUrl } from '../../src/utils/officeAddinDownload.js'
import { HELP_COMMANDS } from '../../src/config/commands/help.js'

const read = (rel) => readFileSync(new URL('../../src/' + rel, import.meta.url), 'utf8')

test('Office add-in download', () => {
  assert.equal(officeAddinDownloadUrl('cn', 'darwin'), 'https://addin.aiworkdeck.com/office-addin/dl/AI-WorkDeck-Office-Addin.dmg')
  assert.equal(officeAddinDownloadUrl('cn', 'win32'), 'https://addin.aiworkdeck.com/office-addin/dl/AI-WorkDeck-Office-Addin.exe')
  assert.equal(officeAddinDownloadUrl('intl', 'darwin'), 'https://addin.workdeck.ai/office-addin/dl/AI-WorkDeck-Office-Addin.dmg')
  assert.equal(officeAddinDownloadUrl('', 'win32'), 'https://addin.aiworkdeck.com/office-addin/dl/AI-WorkDeck-Office-Addin.exe')
})

test('Help menu', () => {
  const run = (id) => HELP_COMMANDS.find((c) => c.id === id).run
  assert.equal(run('help.manual'), 'app:openUrl:https://aiworkdeck.com/start')
  assert.equal(run('help.website'), 'app:openUrl:https://aiworkdeck.com')
})

test('website, account page and download page when the backend does not answer', () => {
  const source = read('utils/siteLinks.js')
  const fallback = new Function('DEFAULT_SITE', 't', source.match(/const FALLBACK = \{[\s\S]*?\n\}/)[0] + '\nreturn FALLBACK')(brand.DEFAULT_SITE, () => 'name')
  assert.deepEqual({ ...fallback }, { current: 'cn', baseUrl: 'https://www.aiworkdeck.com', accountPageUrl: 'https://www.aiworkdeck.com/zh/account', displayName: 'name' })
  assert.equal(brand.DOWNLOAD_PAGE, 'https://www.aiworkdeck.com')
})

test('source, licence, trademark and trial-code links', () => {
  const source = read('components/admin/AdminPane.vue').match(/LEGAL_URLS: (SOURCE_URL \? \{[\s\S]*?\} : null)/)[1]
  assert.deepEqual(new Function('SOURCE_URL', 'return ' + source)(brand.SOURCE_URL), {
    source: 'https://github.com/AI-WorkDeck/aiworkdeck',
    license: 'https://github.com/AI-WorkDeck/aiworkdeck/blob/master/LICENSE',
    trademarks: 'https://github.com/AI-WorkDeck/aiworkdeck/blob/master/legal/TRADEMARKS.md',
  })
  const trial = read('components/account/AccountLoginDialog.vue').match(/const TRIAL_CODE_URL = (.*)/)[1]
  assert.equal(new Function('SOURCE_URL', 'return ' + trial)(brand.SOURCE_URL), 'https://github.com/AI-WorkDeck/aiworkdeck#readme')
})

test('names written into documents and settings of other programs', () => {
  assert.equal(brand.AI_AUTHOR, 'AI WorkDeck')
  assert.equal(brand.BRAND_ID, 'aiworkdeck')
})
