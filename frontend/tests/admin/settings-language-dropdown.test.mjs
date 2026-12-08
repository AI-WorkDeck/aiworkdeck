// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 巡检 1203-0010：设置 › 语言的下拉被 SettingsSection 的 overflow:hidden 裁成一行。
// 展开时（LanguagePicker 根上 is-open）所在分节改为 overflow:visible；编译后的 scoped CSS 要保留这条。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { parse, compileStyle } from 'vue/compiler-sfc'

const read = (p) => readFileSync(new URL(p, import.meta.url), 'utf8')

test('an open language dropdown is not clipped by its settings section', () => {
  const { descriptor } = parse(read('../../src/components/settings/SettingsSection.vue'))
  const css = compileStyle({ source: descriptor.styles[0].content, id: 'data-v-s', scoped: true, filename: 'SettingsSection.vue' }).code
  assert.match(css, /\.awd-set-section\[data-v-s\]:has\(\.awd-lang-picker\.is-open\)\s*\{\s*overflow: visible;/)
  assert.match(css, /\.awd-set-section\[data-v-s\]\s*\{[^}]*overflow: hidden;/, 'closed sections keep clipping their rounded corners')
})

test('LanguagePicker still marks its root is-open while the list shows', () => {
  const picker = read('../../src/components/LanguagePicker.vue')
  assert.match(picker, /class="awd-lang-picker"[\s\S]{0,200}'is-open': open/)
})
