// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2170 send-back (Q, build 9, type 1): in the side pane's Available list, installed plugins printed the bare
// registry version next to 已装, lower than the installed one (诉讼可视化 "v1.0.14 · … · 已装" with 1.0.26 installed).
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const side = readFileSync(new URL('../../src/components/MarketSidebarPanel.vue', import.meta.url), 'utf8')
function computed(name) {
  const start = side.indexOf('\n    ' + name + '() {')
  assert.ok(start > 0, name)
  const end = side.indexOf('\n    },', start)
  const deps = {
    isChineseOnly: () => false, priceLabel: () => 'free', paidState: () => 'free', canInstall: () => true,
    getPluginAvatarUrl: () => null, resolvePluginIconUrl: () => null, getPluginGlyphPaths: () => '', ICONS: {},
    isPluginUpdateAvailable: () => false, marketSearchMatches: () => true, formatDownloads: () => '',
    CATEGORY_KEYS: {}, CATEGORY_GLYPHS: { other: '' }, isAiWorkflowSkill: () => true,
  }
  return new Function(...Object.keys(deps), `return ({${side.slice(start, end + 6)}}).${name}`)(...Object.values(deps))
}
const vm = {
  searchText: '', accountConnected: true, $i18n: { locale: 'zh-CN' }, $t: k => k,
  plugins: [{ id: 'litigation-visual', version: '1.0.26' }],
  skills: [{ id: 'contract-drafter', version: '2.1.0' }],
  marketPlugins: [{ id: 'litigation-visual', version: '1.0.14', author: 'AI WorkDeck' }, { id: 'aifirm-partner', version: '1.0.11', author: 'AI WorkDeck' }],
  marketSkills: [{ id: 'contract-drafter', version: '2.0.0', installed: true }, { id: 'nda', version: '1.0.0' }],
}

test('Available plugins: an installed row shows the installed version; others show the registry version', () => {
  const rows = computed('pluginRows').call(vm)
  const lit = rows.find(r => r.id === 'litigation-visual')
  assert.equal(lit.installed, true)
  assert.match(lit.meta, /^v1\.0\.26 · /)
  assert.doesNotMatch(lit.meta, /1\.0\.14/)
  assert.match(rows.find(r => r.id === 'aifirm-partner').meta, /^v1\.0\.11 · /)
})

test('Available skills (sibling): the same rule', () => {
  const rows = computed('skillRows').call(vm)
  assert.match(rows.find(r => r.id === 'contract-drafter').meta, /^v2\.1\.0 · /)
  assert.match(rows.find(r => r.id === 'nda').meta, /^v1\.0\.0 · /)
})
