// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#1915：深色主题下「扫描件识别」三个选项按钮仍是浅色。AdminPane 以 scoped 方式引入
// settings.scss，样式够不到子组件；子组件里的裸 <button> 透出 uni-app 默认的浅色按钮皮。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { join, dirname } from 'node:path'
import { fileURLToPath } from 'node:url'

const SRC = join(dirname(fileURLToPath(import.meta.url)), '../../src')
const vue = readFileSync(join(SRC, 'components/admin/OcrRoutingSettings.vue'), 'utf8')
const style = vue.slice(vue.indexOf('<style'))

test('扫描件识别按钮用设置页的令牌化按钮皮', () => {
  assert.match(style, /@import '@\/components\/settings\/settings\.scss'/)
  const buttons = vue.slice(0, vue.indexOf('<script')).match(/<button[^>]*>/g) || []
  assert.ok(buttons.length >= 2)
  for (const b of buttons) assert.match(b, /class="awd-set-btn"/, b)
})

test('选中态只用主题令牌，不写死浅色主题色值', () => {
  const rules = style.replace(/^\s*\/\/.*$/gm, '').replace(/\/\*[\s\S]*?\*\//g, '')
  assert.doesNotMatch(rules, /:[^;{}]*#[0-9a-fA-F]{3,8}\b/)
})
