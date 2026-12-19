// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 表格审阅 film round 2 #18：插件导出存完后的「已保存」框原来是选项表，「打开」看着像一行字，
// 悬停的「在访达中显示」反倒像按钮；遮罩的背景模糊又把插件 iframe 里同时弹出的提示糊掉。
// 现在确认框支持第三个次要按钮（secondaryText）与不模糊的遮罩（clearBackdrop）。
// 用真实 AwdDialog 组件（jsdom 挂载）+ dialogCore 归一化与 uni 回包验证。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { JSDOM } from 'jsdom'
import { parse } from '@vue/compiler-sfc'
import { compile } from '@vue/compiler-dom'
import { normalizeModalOptions, toUniModalResult, createModalInvoke } from '../../src/utils/dialogCore.js'

const dom = new JSDOM('<body></body>')
for (const key of ['window', 'document', 'Element', 'HTMLElement', 'SVGElement', 'Node']) globalThis[key] = dom.window[key]
const Vue = await import('vue')

function component(source, bindings) {
  const { descriptor } = parse(source)
  const script = descriptor.script.content.replace(/import[^\n]+\n/g, '').replace('export default', 'return')
  const result = new Function(...Object.keys(bindings), script)(...Object.values(bindings))
  result.render = new Function('Vue', compile(descriptor.template.content, { mode: 'function' }).code)(Vue)
  return result
}
const AwdDialog = component(readFileSync(new URL('../../src/components/AwdDialog.vue', import.meta.url), 'utf8'),
  { resolveDialogKey: () => null })

function mount(props) {
  const root = document.createElement('div'); document.body.append(root)
  const closed = []
  const app = Vue.createApp(AwdDialog, { ...props, onClose: r => closed.push(r) })
  app.config.warnHandler = () => {}
  app.mount(root)
  return { root, closed, close: () => { app.unmount(); root.remove() } }
}

const SAVED = { kind: 'modal', title: '已保存', content: '/x/表.xlsx', confirmText: '打开', secondaryText: '在访达中显示', cancelText: '关闭', clearBackdrop: true }

test('saved notice: three equal-size buttons, 打开 is the primary one, no list rows', async () => {
  const v = mount(SAVED)
  try {
    const buttons = [...v.root.querySelectorAll('.awd-dlg__actions button')]
    assert.deepEqual(buttons.map(b => b.textContent.trim()), ['关闭', '在访达中显示', '打开'])
    assert.ok(buttons.every(b => b.classList.contains('awd-dlg__btn')), 'all three are real buttons of the same size class')
    assert.ok(buttons[2].classList.contains('awd-dlg__btn--primary'), '打开 is primary')
    assert.ok(buttons[1].classList.contains('awd-dlg__btn--ghost'), '在访达中显示 is a secondary button')
    assert.equal(v.root.querySelectorAll('.awd-dlg__item').length, 0, 'no sheet rows that look like plain text')
    assert.ok(v.root.querySelector('.awd-dlg-mask').classList.contains('awd-dlg-mask--clear'), 'backdrop is not blurred')
    buttons[1].click(); await Vue.nextTick()
    assert.deepEqual(v.closed, [{ confirm: false, cancel: false, secondary: true }])
  } finally { v.close() }
})

test('without secondaryText / clearBackdrop the dialog is unchanged', () => {
  const v = mount({ kind: 'modal', title: 't', confirmText: 'OK', cancelText: 'Cancel' })
  try {
    assert.equal(v.root.querySelectorAll('.awd-dlg__actions button').length, 2)
    assert.equal(v.root.querySelector('.awd-dlg__secondary'), null)
    assert.equal(v.root.querySelector('.awd-dlg-mask').classList.contains('awd-dlg-mask--clear'), false)
  } finally { v.close() }
})

test('the clear backdrop really drops the blur in CSS', () => {
  const css = readFileSync(new URL('../../src/components/AwdDialog.vue', import.meta.url), 'utf8')
  const rule = css.slice(css.indexOf('.awd-dlg-mask--clear {'))
  assert.match(rule.slice(0, rule.indexOf('}')), /backdrop-filter:\s*none/)
})

test('uni.showModal bridge carries secondaryText / clearBackdrop and reports secondary', async () => {
  const o = normalizeModalOptions({ title: 't', secondaryText: 'Reveal', clearBackdrop: true }, k => k)
  assert.equal(o.secondaryText, 'Reveal'); assert.equal(o.clearBackdrop, true)
  assert.deepEqual(normalizeModalOptions(o, k => k), o, 'idempotent')
  assert.deepEqual(toUniModalResult({ secondary: true }, false), { errMsg: 'showModal:ok', confirm: false, cancel: false, secondary: true })
  assert.deepEqual(toUniModalResult({ confirm: false }, false), { errMsg: 'showModal:ok', confirm: false, cancel: true })
  let shown = null, got = null
  const invoke = createModalInvoke(async (opts) => { shown = opts; return { confirm: false, cancel: false, secondary: true } }, k => k)
  assert.equal(invoke({ title: 't', secondaryText: 'Reveal', clearBackdrop: true, success: r => { got = r } }), false)
  await new Promise(r => setTimeout(r, 0))
  assert.equal(shown.secondaryText, 'Reveal'); assert.equal(shown.clearBackdrop, true)
  assert.equal(got.secondary, true); assert.equal(got.cancel, false)
})
