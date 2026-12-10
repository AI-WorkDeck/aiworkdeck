// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 巡检 1205-0250：设置页嵌在工作台里时，向下滚到「我的待办」等靠下的导航再点，
// 新分区停在旧的滚动位置，短页面整块在视口上方、右栏看着是空的。换分区要回到顶部。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const src = readFileSync(new URL('../../src/components/admin/AdminPane.vue', import.meta.url), 'utf8')
const start = src.indexOf('    activeNav: {\n      immediate: true,')
const body = src.slice(src.indexOf('handler(key) {', start) + 'handler(key) {'.length, src.indexOf('\n      },\n    },', start))
const handler = new Function('key', body)

test('switching sections scrolls the embedded settings page back to the top', () => {
  const vm = { embedded: true, $el: { scrollTop: 294 }, isDesktop: false }
  handler.call(vm, 'todos')
  assert.equal(vm.$el.scrollTop, 0)
})

test('the immediate first call (before mount) and the standalone page are left alone', () => {
  handler.call({ embedded: true, $el: undefined, isDesktop: false }, 'ai')
  const page = { embedded: false, $el: { scrollTop: 120 }, isDesktop: false }
  handler.call(page, 'todos')
  assert.equal(page.$el.scrollTop, 120, 'the standalone page scrolls the window, not this element')
})
