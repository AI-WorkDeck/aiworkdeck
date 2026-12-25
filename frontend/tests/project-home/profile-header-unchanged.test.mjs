// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 案件信息：没有改动就不保存；按住回车不会替用户选中事项类型。挂真组件，按键与失焦走真实事件。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { JSDOM } from 'jsdom'
import { parse } from '@vue/compiler-sfc'
import { compile } from '@vue/compiler-dom'
import { MATTER_TYPES, matterTypeLabel } from '../../src/config/matterTypes.js'

const dom = new JSDOM('<body></body>')
for (const key of ['window', 'document', 'Element', 'HTMLElement', 'SVGElement', 'Node']) globalThis[key] = dom.window[key]
const Vue = await import('vue')

function component(path, bindings = {}) {
  const { descriptor } = parse(readFileSync(new URL('../../src/components/' + path, import.meta.url), 'utf8'))
  const script = descriptor.script.content.replace(/^import[^\n]+\n/gm, '').replace('export default', 'return')
  const result = new Function(...Object.keys(bindings), script)(...Object.values(bindings))
  result.render = new Function('Vue', compile(descriptor.template.content, { mode: 'function' }).code)(Vue)
  return result
}
const ProfileHeader = component('project-home/ProfileHeader.vue', {
  AwdSelect: component('AwdSelect.vue'),
  MATTER_TYPES,
  formatMatterTypeLabel: matterTypeLabel,
  isProfileEmpty: () => false,
  profileFieldHint: () => '',
  formatProfileDate: (value) => value,
  t: (key) => key,
})

const KEYS = ['client', 'matterType', 'openedAt', 'nextStep', 'counterparty']
const settle = async () => { for (let i = 0; i < 4; i++) await Vue.nextTick() }

async function mount(known) {
  const root = document.createElement('div')
  document.body.append(root)
  const saved = []
  const app = Vue.createApp(ProfileHeader, {
    projectId: 1,
    canEdit: true,
    fields: KEYS.map((fieldKey) => ({ fieldKey, label: fieldKey, fieldValue: null, source: null, ...known[fieldKey] })),
    onSave: (payload) => saved.push(payload),
  })
  app.config.globalProperties.$t = (key) => key
  app.config.globalProperties.$te = () => false
  app.config.warnHandler = () => {}
  app.mount(root)
  const open = async (fieldKey) => {
    root.querySelectorAll('.profile-field')[KEYS.indexOf(fieldKey)].querySelector('.profile-field-value')
      .dispatchEvent(new window.Event('tap', { bubbles: true }))
    await settle()
  }
  const input = () => root.querySelector('.profile-field-input')
  return {
    root, saved, open, input,
    // uni 的输入框把值放在 detail.value 里
    type: async (value) => { input().dispatchEvent(new window.CustomEvent('input', { detail: { value } })); await settle() },
    leave: async () => { input().dispatchEvent(new window.Event('blur')); await settle() },
    // 回车提交后输入框随即消失，浏览器会再补一次失焦
    enter: async () => {
      const el = input()
      el.dispatchEvent(new window.Event('confirm'))
      el.dispatchEvent(new window.Event('blur'))
      await settle()
    },
    close: () => { app.unmount(); root.remove() },
  }
}
async function press(el, key, repeat = false) {
  el.dispatchEvent(new window.KeyboardEvent('keydown', { key, repeat, bubbles: true, cancelable: true }))
  await settle()
}

const DERIVED = { openedAt: { fieldValue: '2026-08-05', source: 'default' } }
const TYPED = { client: { fieldValue: '示例公司', source: 'user' } }

for (const [name, known, key] of [['推算的值', DERIVED, 'openedAt'], ['用户填写的值', TYPED, 'client']]) {
  const original = known[key].fieldValue
  test(`${name}：不改就离开、按回车、只加首尾空格，都不保存`, async () => {
    for (const how of ['leave', 'enter']) {
      for (const text of [null, `  ${original}  `]) {
        const view = await mount(known)
        try {
          await view.open(key)
          assert.equal(view.input().value, original)
          if (text !== null) await view.type(text)
          await view[how]()
          assert.equal(view.input(), null, '应已退出编辑')
          assert.deepEqual(view.saved, [], `${how} ${JSON.stringify(text)}`)
        } finally { view.close() }
      }
    }
  })
  test(`${name}：真改了保存一次，存去掉首尾空格后的值；清空也算改动`, async () => {
    for (const [text, value] of [['  2026-07-01 ', '2026-07-01'], ['', '']]) {
      for (const how of ['leave', 'enter']) {
        const view = await mount(known)
        try {
          await view.open(key)
          await view.type(text)
          await view[how]()
          assert.deepEqual(view.saved, [{ fieldKey: key, value }])
        } finally { view.close() }
      }
    }
  })
}

test('空字段里只敲空格不保存', async () => {
  const view = await mount({})
  try {
    await view.open('nextStep')
    await view.type('   ')
    await view.leave()
    assert.deepEqual(view.saved, [])
  } finally { view.close() }
})

for (const key of ['Enter', ' ']) {
  const label = key === ' ' ? '空格' : '回车'
  test(`事项类型为空：按住${label}只打开下拉，不选中不保存`, async () => {
    const view = await mount({})
    try {
      await view.open('matterType')
      view.root.querySelector('.awd-select-trigger').focus()
      await press(document.activeElement, key)
      for (let i = 0; i < 10; i++) await press(document.activeElement, key, true)
      assert.ok(view.root.querySelector('.awd-select-menu'), '下拉应开着')
      assert.deepEqual(view.saved, [])
    } finally { view.close() }
  })
  test(`事项类型为空：单次${label}打开下拉，再选一项能保存`, async () => {
    const view = await mount({})
    try {
      await view.open('matterType')
      view.root.querySelector('.awd-select-trigger').focus()
      await press(document.activeElement, key)
      await press(document.activeElement, 'ArrowDown')
      await press(document.activeElement, 'ArrowDown', true)
      await press(document.activeElement, key)
      assert.deepEqual(view.saved, [{ fieldKey: 'matterType', value: MATTER_TYPES[2] }])
    } finally { view.close() }
  })
}
