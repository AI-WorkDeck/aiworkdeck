// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// ui.openFile 的定位符契约（PLUGIN_SPEC §8.4）：sanitizePluginLocator 保留 pdf 页码与引文第几处（occurrence），
// 其余字段丢弃。occurrence 曾在这里被丢掉，宿主 consumeLocator / pdf-locate 的「第 n 处」形同虚设。
// 把 PluginPane.vue 里的函数原文抠出来真跑。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const SRC = readFileSync(new URL('../../src/components/PluginPane.vue', import.meta.url), 'utf8')
const m = SRC.match(/\nfunction sanitizePluginLocator\(raw\) \{\n[\s\S]*?\n\}\n/)
assert.ok(m, 'PluginPane.vue 里找不到 sanitizePluginLocator')
const sanitizePluginLocator = new Function(m[0] + '\nreturn sanitizePluginLocator')()

test('pdf：保留引文、页码与 occurrence', () => {
  assert.deepEqual(sanitizePluginLocator({ type: 'pdf', quote: ' 第 4.1 条\n利率 ', page: 3, occurrence: 2 }),
    { type: 'pdf', quote: '第 4.1 条 利率', page: 3, occurrence: 2 })
})

test('docx：保留引文与 occurrence，页码不认（编辑器不消费）', () => {
  assert.deepEqual(sanitizePluginLocator({ type: 'docx', quote: '违约金', page: 3, occurrence: 3 }),
    { type: 'docx', quote: '违约金', occurrence: 3 })
})

test('非法 occurrence 丢弃；没有引文时 occurrence 没有意义也丢弃；其余字段一律丢弃', () => {
  for (const bad of [0, -1, 1.5, '2', null, NaN]) {
    assert.deepEqual(sanitizePluginLocator({ type: 'docx', quote: 'q', occurrence: bad }), { type: 'docx', quote: 'q' })
  }
  assert.deepEqual(sanitizePluginLocator({ type: 'pdf', page: 2, occurrence: 2 }), { type: 'pdf', page: 2 })
  assert.deepEqual(sanitizePluginLocator({ type: 'pdf', quote: 'q', bookmark: 'x', rects: [{}], anchor: 'a' }), { type: 'pdf', quote: 'q' })
  assert.equal(sanitizePluginLocator({ type: 'xlsx', quote: 'q', occurrence: 1 }), null)
  assert.equal(sanitizePluginLocator({ type: 'docx', occurrence: 1 }), null)
})
