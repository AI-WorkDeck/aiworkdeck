// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Patrol 1204-0720: Plugins panel search matched only the UI language ("离婚" found nothing in an English UI,
// "Divorce" nothing in a Chinese UI). Search now covers the backend's searchTerms (every language) too.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { marketSearchMatches } from '../../src/utils/marketContent.js'

// what the desktop backend sends in an English UI for the live registry entry (name localised, searchTerms not)
const divorceEn = {
  id: 'divorce-agreement', name: 'Divorce Agreement Drafter', description: 'Helps family lawyers draft a divorce agreement',
  triggers: ['Draft a divorce agreement'],
  searchTerms: ['离婚协议书起草', '起草离婚协议书', '离婚协议', 'Divorce Agreement Drafter', '離婚協議書起草'],
}

test('market search: an English UI finds a skill by its Chinese name, a Chinese UI by its English one', () => {
  assert.ok(marketSearchMatches('离婚', divorceEn))
  assert.ok(marketSearchMatches('離婚', divorceEn), 'Traditional overlay too')
  assert.ok(marketSearchMatches('divorce', { ...divorceEn, name: '离婚协议书起草', triggers: ['离婚协议'] }))
  assert.ok(!marketSearchMatches('日程', divorceEn))
  assert.ok(marketSearchMatches('', divorceEn), 'empty search keeps everything')
  assert.ok(marketSearchMatches('日程', { id: 'schedule', name: 'Schedule' }, [], ['日程', 'Schedule']), 'built-in plugin names from the frontend dictionaries')
  assert.ok(marketSearchMatches('x', { id: 'a', searchTerms: [null, 3, 'X'] }), 'junk terms are skipped')
})

test('market search: the side panel and the full Marketplace page both use it', () => {
  const panel = readFileSync(new URL('../../src/components/MarketSidebarPanel.vue', import.meta.url), 'utf8')
  const page = readFileSync(new URL('../../src/components/MarketPane.vue', import.meta.url), 'utf8')
  assert.equal((panel.match(/marketSearchMatches\(kw, r\.raw/g) || []).length, 3, 'installed, market skills, market plugins')
  assert.match(panel, /builtinPluginNames\(id\)[\s\S]{0,300}\['zh-CN', 'en-US'\]/)
  assert.match(page, /return marketSearchMatches\(kw, m\)/)
})
