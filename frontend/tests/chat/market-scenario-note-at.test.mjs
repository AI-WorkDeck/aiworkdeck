// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// market.scenarioNote 写的是「用 @ 手动选用」。vue-i18n 里裸 @ 是链接消息语法，整句编译失败、渲染为空
// （#2129 的营销截图里这行字消失了）。每个语种都必须渲染出字面的 @。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readdirSync } from 'node:fs'
import { createI18n } from 'vue-i18n'

const dir = new URL('../../src/locales/', import.meta.url)
const locales = readdirSync(dir).filter(name => /^[a-z]{2}-[A-Z]{2}$/.test(name))

test('every locale renders the market scenario note with a literal @', async () => {
  assert.equal(locales.length, 20)
  for (const locale of locales) {
    const market = (await import(new URL(`${locale}/market.js`, dir))).default
    const i18n = createI18n({ legacy: false, locale, messages: { [locale]: { market } }, missingWarn: false, fallbackWarn: false, warnHtmlMessage: false })
    const text = i18n.global.t('market.scenarioNote')
    assert.notEqual(text, 'market.scenarioNote', locale)
    assert.match(text, /@/, locale)
    assert.doesNotMatch(text, /\{'@'\}/, locale)
  }
})
