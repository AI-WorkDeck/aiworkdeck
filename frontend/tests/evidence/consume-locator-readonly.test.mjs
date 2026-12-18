// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 只看不写（dev-board#2506）：带定位符打开 Word/Excel/PPT（插件「在原文中打开」、依据窗格、
// 文件链接、AI 引用）只许发只动视图光标的命令。
//
// 病灶：consumeLocator 用 find_text_locations 找引文，那条原语给每处匹配插一个 __ai_anchor_
// 书签，文档被标成已修改，自动保存把原件重新导出（走查 T-B-hash-02：39975 → 24215 字节）。
// 这里把 LibreOfficeEditor.vue 里的 consumeLocator 方法体抠出来真跑，换上假执行器，
// 断言它发出的每一条命令。把修复回退成 find_text_locations + set_selection，本文件转红。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { DOC_READONLY_ACTIONS } from '../../src/utils/docEvents.js'

const SRC = readFileSync(new URL('../../src/components/LibreOfficeEditor.vue', import.meta.url), 'utf8')
const AsyncFunction = Object.getPrototypeOf(async function () {}).constructor

function pickAsyncMethod(name) {
  const m = SRC.match(new RegExp('\\n    async ' + name + '\\(\\) \\{\\n([\\s\\S]*?)\\n    \\},'))
  assert.ok(m, 'LibreOfficeEditor.vue 里找不到方法 ' + name)
  return new AsyncFunction(m[1])
}
const consumeLocator = pickAsyncMethod('consumeLocator')

// 只读定位允许的命令：书签跳转与只动视图光标的查找
const ALLOWED = new Set(['goto_bookmark', 'find_navigate'])

function makeVm(locator, respond = () => ({ success: true, found: true })) {
  const calls = []
  const emitted = []
  const logs = []
  const vm = {
    file: { id: 42, pendingLocator: locator },
    ready: true,
    _consumingLocator: false,
    executor: { executeCommand: async (action, params) => { calls.push([action, params]); return respond(action, params) } },
    $emit: (...a) => emitted.push(a),
    appendLog: (s) => logs.push(s),
  }
  return { vm, calls, emitted, logs, run: () => consumeLocator.call(vm) }
}

function assertReadOnly(calls) {
  assert.ok(calls.length > 0, '定位至少要发一条命令')
  for (const [action, params] of calls) {
    assert.ok(ALLOWED.has(action), '定位发了非只读定位命令 ' + action + ' ' + JSON.stringify(params))
    assert.ok(DOC_READONLY_ACTIONS.has(action), action + ' 不在 DOC_READONLY_ACTIONS 里')
    assert.notEqual(action, 'find_text_locations', 'find_text_locations 会插锚点书签、把文档标成已修改')
    assert.ok(!(params && params.anchor), '不许按锚点选中（锚点就是写进文档的书签）')
  }
}

test('引文定位符：只发 find_navigate（从文档开头数），不插书签、不按锚点选中', async () => {
  const t = makeVm({ type: 'docx', quote: '甲方应于十日内付款' })
  await t.run()
  assertReadOnly(t.calls)
  assert.deepEqual(t.calls, [['find_navigate', { keyword: '甲方应于十日内付款', direction: 'next', fromStart: true, occurrence: undefined, extendToWordEnd: true, contextAbove: true }]])
  assert.deepEqual(t.emitted, [['locator-consumed', 42]])
})

test('occurrence 原样带给 find_navigate（第 n 处），非法值不带', async () => {
  const t = makeVm({ type: 'docx', quote: '违约金', occurrence: 2 })
  await t.run()
  assertReadOnly(t.calls)
  assert.equal(t.calls[0][1].occurrence, 2)
  assert.equal(t.calls[0][1].fromStart, true)
  const bad = makeVm({ type: 'docx', quote: '违约金', occurrence: 0 })
  await bad.run()
  assert.equal(bad.calls[0][1].occurrence, undefined)
})

test('先查整句引文（至多 500 字），找不到再退前 200 字；跨段引文找不到时退用第一段', async () => {
  const long = '甲'.repeat(260)
  const t = makeVm({ type: 'docx', quote: long }, (a, p) => ({ success: true, found: p.keyword.length === 200 }))
  await t.run()
  assert.deepEqual(t.calls.map(([, p]) => p.keyword.length), [260, 200])
  const multi = makeVm({ type: 'docx', quote: '第四条 付款\n  甲方应于十日内付款' }, (a, p) => ({ success: true, found: !p.keyword.includes('\n') }))
  await multi.run()
  assertReadOnly(multi.calls)
  assert.deepEqual(multi.calls.map(([, p]) => p.keyword), ['第四条 付款\n  甲方应于十日内付款', '第四条 付款'])
})

test('插件引文换行已压成空格、整句跨段找不到：退用第一句（至多 40 字）', async () => {
  // sanitizePluginLocator 把 \n 压成空格，「第一段」那一步不会触发，只能靠第一句
  const quote = '第四条 付款。 甲方应于收到发票后十日内支付全部价款。'
  const t = makeVm({ type: 'docx', quote }, (a, p) => ({ success: true, found: p.keyword === '第四条 付款。' }))
  await t.run()
  assertReadOnly(t.calls)
  assert.deepEqual(t.calls.map(([, p]) => p.keyword), [quote, '第四条 付款。'])
  // 没有句号的长引文：截前 40 字，截在词边界（dev-board#2513，locator-quote-cut.test.mjs）
  const long = 'Clause twelve covers the limitation of liability for indirect losses arising'
  const l = makeVm({ type: 'docx', quote: long }, (a, p) => ({ success: true, found: p.keyword.length <= 40 }))
  await l.run()
  assert.deepEqual(l.calls.map(([, p]) => p.keyword), [long, 'Clause twelve covers the limitation of'])
  // 英文句点：句末的点才算，小数点不算
  const en = makeVm({ type: 'docx', quote: 'Rate is 4.5 per cent. The Buyer shall pay.' }, () => ({ success: true, found: false }))
  await en.run()
  assert.deepEqual(en.calls.map(([, p]) => p.keyword), ['Rate is 4.5 per cent. The Buyer shall pay.', 'Rate is 4.5 per cent.'])
})

test('书签定位符：goto_bookmark 成功就不再查找', async () => {
  const t = makeVm({ type: 'docx', bookmark: 'awd_ev_1', quote: '引文' })
  await t.run()
  assertReadOnly(t.calls)
  assert.deepEqual(t.calls.map(([a]) => a), ['goto_bookmark'])
})

test('书签失效：回落到 find_navigate，仍然只读', async () => {
  const t = makeVm({ type: 'docx', bookmark: 'gone', quote: '引文' }, (a) => (a === 'goto_bookmark' ? { success: false } : { success: true, found: true }))
  await t.run()
  assertReadOnly(t.calls)
  assert.deepEqual(t.calls.map(([a]) => a), ['goto_bookmark', 'find_navigate'])
})

test('执行器报错：记日志、照样通知宿主消费掉，不重试别的命令', async () => {
  const t = makeVm({ type: 'docx', quote: '引文' }, () => { throw new Error('boom') })
  await t.run()
  assertReadOnly(t.calls)
  assert.equal(t.calls.length, 1)
  assert.match(t.logs[0], /locator failed: boom/)
  assert.deepEqual(t.emitted, [['locator-consumed', 42]])
  assert.equal(t.vm._consumingLocator, false)
})

test('源码契约：LibreOfficeEditor.vue 不再以命令名调用 find_text_locations / 锚点选区', () => {
  // 注释里可以提这个名字（解释为什么不用），代码里不许出现带引号的命令名
  assert.ok(!/['"`]find_text_locations['"`]/.test(SRC), 'LibreOfficeEditor.vue 又在发 find_text_locations')
  assert.ok(!/set_selection['"`]\s*,\s*\{\s*anchor/.test(SRC), 'LibreOfficeEditor.vue 又在按锚点 set_selection')
})
