// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 点了就消失的按钮（dev-board#2588 走查）：事件冒泡到外层 <view> 时按钮已经离开页面，uni 往上找 UNI- 元素找到 null 就抛错。
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import { createRequire } from 'node:module'

const require = createRequire(import.meta.url)

test('按钮已经离开页面：找不到 UNI- 元素时用最外面那个，不抛错；还在页面里照旧找到最近的 UNI- 元素', () => {
  for (const name of ['uni-h5.es.js', 'uni-h5.cjs.js']) {
    const source = fs.readFileSync(require.resolve('@dcloudio/uni-h5/dist/' + name), 'utf8')
    const body = /function findUniTarget\(target\) \{[\s\S]*?\n\}/.exec(source)
    assert.ok(body, name)
    const find = new Function('isBuiltInElement', body[0] + '; return findUniTarget')(el => el.tagName.indexOf('UNI-') === 0)
    const row = { tagName: 'DIV', parentElement: null }, button = { tagName: 'BUTTON', parentElement: row }
    assert.equal(find(button), row, name)
    const view = { tagName: 'UNI-VIEW', parentElement: null }
    assert.equal(find({ tagName: 'svg', parentElement: { tagName: 'BUTTON', parentElement: view } }), view, name)
  }
})
