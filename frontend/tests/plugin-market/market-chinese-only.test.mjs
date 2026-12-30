// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

// POLISH Q1: registry skills are Chinese-only. Outside a Chinese UI the card says so,
// and the skill card no longer shows the pinyin slug (li-hun-xie-yi-shu-qi-cao) under the title.
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'

import { isChineseOnly } from '../../src/utils/marketContent.js'

const src = readFileSync(new URL('../../src/components/MarketPane.vue', import.meta.url), 'utf8')
const side = readFileSync(new URL('../../src/components/MarketSidebarPanel.vue', import.meta.url), 'utf8')

test('skill card: no slug under the title', () => {
  assert.match(src, /<text class="card-id">v\{\{ m\.version \|\| '1\.0\.0' \}\}\{\{ priceTag\(m\) && ' · ' \+ priceTag\(m\) \}\}<\/text>/)
  assert.doesNotMatch(src, /\{\{ m\.id \}\} · v\{\{ m\.version \|\| '1\.0\.0' \}\}/)
})

test('skill and plugin cards tag Chinese-only entries outside a Chinese UI', () => {
  assert.equal((src.match(/v-if="chineseOnly\(m\)"/g) || []).length, 2)
  assert.match(src, /chineseOnly\(m\) \{\s*return isChineseOnly\(m, this\.\$i18n && this\.\$i18n\.locale\)/)
})

test('isChineseOnly: Chinese name or description, outside zh UIs only', () => {
  assert.equal(isChineseOnly({ name: '离婚协议书起草' }, 'en-US'), true)
  assert.equal(isChineseOnly({ name: 'Drafter', description: '帮婚姻家事律师起草' }, 'de-DE'), true)
  assert.equal(isChineseOnly({ name: 'Startup drafter', description: 'Drafts a one-page agreement' }, 'en-US'), false)
  assert.equal(isChineseOnly({ name: '離婚協議書起草' }, 'zh-TW'), false)
  assert.equal(isChineseOnly({ name: '离婚协议书起草' }, 'zh-CN'), false)
  // W40: English registry name, Chinese content -> still tagged outside zh UIs
  assert.equal(isChineseOnly({ name: 'Divorce Agreement Drafter', description: 'Drafts…', contentLanguage: 'zh' }, 'en-US'), true)
  assert.equal(isChineseOnly({ name: 'Divorce Agreement Drafter', contentLanguage: 'zh' }, 'zh-TW'), false)
})

// Q1 follow-up (RC 0.91.2, Q): the Marketplace side pane's Available list showed Chinese
// skills with no tag. Both Available row builders put the tag first in the meta line.
test('side pane Available skills and plugins carry the tag first in the meta line', () => {
  for (const builder of ['skillRows() {', 'pluginRows() {']) {
    const body = side.slice(side.indexOf(builder), side.indexOf('return kw', side.indexOf(builder)))
    const tag = body.indexOf("if (isChineseOnly(m, this.$i18n && this.$i18n.locale)) metaParts.push(this.$t('market.contentInChinese'))")
    assert.ok(tag > 0, builder)
    assert.ok(tag < body.indexOf("metaParts.push('v' + shownVersion)"), builder)
  }
})

test('no CSS text leaks into the template (shipped in 0.91.0 via #1703)', () => {
  const template = src.slice(0, src.indexOf('<script'))
  assert.doesNotMatch(template, /^\s*\.[a-z-]+ \{[^}]*\}\s*$/m)
})

test('db#2203: localized plugins are not tagged In Chinese in ja-JP / ar-SA, while Chinese-only 3rd-party plugins stay tagged', () => {
  // Bundled / localized plugin with l10n for ja-JP or ar-SA (even if registry sent contentLanguage:'zh' or ja has Kanji)
  assert.equal(isChineseOnly({ id: 'litigation-visual', name: '訴訟の可視化', description: '事件資料を選択', contentLanguage: 'zh', localized: true }, 'ja-JP'), false)
  assert.equal(isChineseOnly({ id: 'litigation-visual', name: 'التصور القضائي', description: 'إنشاء مخططات قضائية', contentLanguage: 'zh', localized: true }, 'ar-SA'), false)
  assert.equal(isChineseOnly({ id: 'litigation-visual', name: '訴訟の可視化', description: '事件資料を選択' }, 'ja-JP'), false)
  // Pure-Chinese third-party plugin without localization for the current UI locale stays tagged
  assert.equal(isChineseOnly({ id: 'third-party-cn', name: '合同审查助手', description: '仅中文插件', contentLanguage: 'zh', localized: false }, 'ja-JP'), true)
  assert.equal(isChineseOnly({ id: 'third-party-cn', name: 'Contract Helper', description: 'Chinese prompts', contentLanguage: 'zh', localized: false }, 'ar-SA'), true)
})

test('db#2203: MarketDetailPane kv table does not clip/overlap long localized labels like Japanese', () => {
  const detail = readFileSync(new URL('../../src/components/MarketDetailPane.vue', import.meta.url), 'utf8')
  const kvCss = detail.slice(detail.indexOf('.mdp-kv {'), detail.indexOf('.mdp-link {'))
  assert.match(kvCss, /display:\s*grid/, 'details table uses CSS grid so column 1 adapts to long labels')
  assert.doesNotMatch(kvCss, /width:\s*96px;\s*flex-shrink:\s*0;\s*word-break:\s*keep-all;/, 'fixed 96px + keep-all causes Japanese label overlap')
})
