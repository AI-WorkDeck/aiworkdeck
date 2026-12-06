// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#1984: the Calc Insert menu has a visible Image section (not a chip hidden in the
// card header next to a title that only names charts, pivots and comments), and a failed
// insert is shown in that menu instead of vanishing.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'

const source = readFileSync(new URL('../../src/components/EditorToolbar.vue', import.meta.url), 'utf8')
const start = source.indexOf("<view v-if=\"menu === 'calcInsert'\"")
const menu = source.slice(start, source.indexOf('<!-- 工作表与视图', start))

test('Calc Insert menu has its own Image section wired to the image picker', () => {
  assert.ok(start > 0, 'calcInsert menu not found')
  const head = menu.slice(0, menu.indexOf('</view>'))
  assert.ok(!head.includes('pickImage'), 'image entry must not hide in the card header')
  const sec = menu.indexOf("editor.toolbar.calcImageSection")
  assert.ok(sec > 0, 'Image section heading missing')
  const pick = menu.indexOf('@tap.stop="pickImage"')
  assert.ok(pick > sec && pick < menu.indexOf('editor.toolbar.calcChartSection'), 'image button belongs to the Image section, before charts')
  assert.match(menu, /editor\.toolbar\.calcImageHint/)
})

test('a failed image insert is visible in the Calc Insert menu', () => {
  assert.match(menu, /<text v-if="calcErr \|\| insertErr" class="etb-err">\{\{ calcErr \|\| insertErr \}\}<\/text>/)
})

const root = new URL('../../src/locales/', import.meta.url)
for (const locale of readdirSync(root).filter(n => n.includes('-'))) {
  test(`${locale}: Calc insert image strings are tokenised and the menu title names images`, async () => {
    const { default: editor } = await import(new URL(locale + '/editor.js', root))
    const tb = editor.toolbar
    for (const k of ['calcImageSection', 'calcImageHint', 'calcInsertTitle', 'insertImage']) assert.ok(tb[k] && tb[k] !== k, k)
    // the old title listed only charts, pivots and comments; the new one leads with the image entry
    assert.ok(tb.calcInsertTitle.length > tb.calcChartSection.length, tb.calcInsertTitle)
  })
}
