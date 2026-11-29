// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

// POLISH X53 / X56 / X57 / X58 (Q, 0.91.2 RC and #1839 passes).
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import { formatDownloads } from '../../src/utils/marketContent.js'
import enMarket from '../../src/locales/en-US/market.js'
import enWorkbench from '../../src/locales/en-US/workbench.js'

const read = (p) => readFileSync(new URL(p, import.meta.url), 'utf8')
const side = read('../../src/components/MarketSidebarPanel.vue')
const pane = read('../../src/components/MarketPane.vue')
const detail = read('../../src/components/MarketDetailPane.vue')

test('X53: download counts are compact in the UI language, never a hard-coded w/k', () => {
  assert.equal(formatDownloads(0, 'en-US'), '')
  assert.equal(formatDownloads(5, 'en-US'), '5')
  assert.equal(formatDownloads(12000, 'en-US'), '12K')
  assert.equal(formatDownloads(12000, 'zh-CN'), '1.2万')
  assert.doesNotMatch(side + detail, /toFixed\(1\) \+ 'w'/)
})

test('X53: "1 download" singular, used with the raw count as the plural selector', () => {
  assert.equal(enMarket.downloadsCount, '{count} download | {count} downloads')
  assert.match(side, /\$t\('market\.downloadsCount', \{ count: dl \}, Number\(m\.downloads\)\)/)
  assert.match(detail, /\$t\('market\.downloadsCount', \{ count: display\.downloads \}, display\.downloadsRaw\)/)
  assert.equal(enMarket.downloadsSuffix, undefined)
})

test('X56: side pane failures fall back to the Marketplace message, not the generic one', () => {
  assert.equal((side.match(/fallbackKey: 'marketplaceUnavailable'/g) || []).length, 2)
  assert.equal((pane.match(/fallbackKey: 'marketplaceUnavailable'/g) || []).length, 3)
})

test('X57: no fake zero in the hero or category counts while the catalogue is unreachable', () => {
  assert.match(pane, /\{\{ marketError \? '–' : marketSkills\.length \}\}/)
  assert.match(pane, /\{\{ marketPluginError \? '–' : marketPlugins\.length \}\}/)
  assert.match(pane, /if \(key === 'skill'\) return this\.marketError \? '–' : this\.marketSkills\.length/)
  assert.match(pane, /<text v-if="!marketError" class="cat-num">/)
})

test('X58: composer toolbar labels share Title Case', () => {
  const w = enWorkbench.welcome
  for (const label of [w.enterChatMode, w.quickNewDocx, w.quickNewMd, w.newChatInProject]) {
    assert.doesNotMatch(label, /\s[a-z]{3,}/, label)
  }
})
