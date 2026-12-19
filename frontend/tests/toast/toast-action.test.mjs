// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 可点的 toast（dev-board#2509 拍摄第一轮 s1 #12）：等了一阵的结果（「交办完成：…」）不能五秒就消失——
// sticky 的那条一直在，直到点「查看」（执行动作并收起）或点关闭；普通的照旧到时收起。真实组件源码 + jsdom。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { toastSemantic } from '../../src/utils/toastCore.js'
const require = createRequire(import.meta.url)
const { JSDOM } = require('jsdom'), { parse } = require('@vue/compiler-sfc')
const dom = new JSDOM('<!doctype html><body></body>', { url: 'http://localhost' })
for (const key of ['window', 'document', 'Document', 'Element', 'Node', 'HTMLElement', 'SVGElement']) globalThis[key] = dom.window[key]
globalThis.requestAnimationFrame = cb => setImmediate(cb); globalThis.getComputedStyle = dom.window.getComputedStyle
const Vue = require('vue/dist/vue.cjs.js')
const sfc = parse(readFileSync(new URL('../../src/components/AwdToastHost.vue', import.meta.url), 'utf8')).descriptor
const Host = { ...new Function('toastSemantic', sfc.script.content.replace(/^import .*$/gm, '').replace('export default', 'return'))(toastSemantic), template: sfc.template.content }
const tick = async () => { await Vue.nextTick(); await Vue.nextTick() }

function mount(t) {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  const state = Vue.reactive({ items: [], loading: null })
  const host = document.createElement('div'); document.body.append(host)
  const app = Vue.createApp(Host, { state }); app.mount(host)
  t.after(() => { app.unmount(); host.remove() })
  return { state, host }
}

test('a sticky toast stays past its duration; 查看 runs the action and closes it', async t => {
  const f = mount(t); const opened = []
  f.state.items = [{ id: 1, title: '交办完成：答辩状摘要', icon: 'success', duration: 1500, sticky: true, actionText: '查看', dismissText: '关闭', onTap: () => opened.push(1) },
    { id: 2, title: '收到新文件', icon: 'none', duration: 1500, onTap: () => {} }]
  await tick()
  t.mock.timers.tick(60000); await tick()
  assert.deepEqual(f.state.items.map(i => i.id), [1], 'the plain toast went, the sticky one stayed')
  const view = f.host.querySelector('.awd-toast__btn')
  assert.equal(view.textContent.trim(), '查看')
  assert.equal(f.host.querySelector('.awd-toast').getAttribute('role'), null, 'no button inside a button')
  view.click(); await tick()
  assert.deepEqual(opened, [1])
  assert.equal(f.state.items.length, 0)
})

test('the close button dismisses a sticky toast without running its action', async t => {
  const f = mount(t); const opened = []
  f.state.items = [{ id: 3, title: '交办没有完成：每日简报', icon: 'error', duration: 1500, sticky: true, actionText: '查看', dismissText: '关闭', onTap: () => opened.push(3) }]
  await tick()
  const close = f.host.querySelector('.awd-toast__close')
  assert.equal(close.getAttribute('aria-label'), '关闭')
  close.click(); await tick()
  assert.deepEqual(opened, [])
  assert.equal(f.state.items.length, 0)
})
