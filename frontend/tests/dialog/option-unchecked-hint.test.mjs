// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// PR #3161 follow-up (dev-board#2143): mount the real AwdDialog / AwdDialogHost in jsdom and verify
// that the unchecked option hint carries an id referenced by both the dialog and option checkbox via
// aria-describedby while visible, with no dangling references when hidden or on plain / hintless dialogs.
// Run: npm run test:dialog

import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { JSDOM } from 'jsdom'
import { parse } from '@vue/compiler-sfc'
import { compile } from '@vue/compiler-dom'

const dom = new JSDOM('<body></body>')
for (const key of ['window', 'document', 'Element', 'HTMLElement', 'SVGElement', 'Node', 'Event']) {
  globalThis[key] = dom.window[key]
}
const Vue = await import('vue')

function compileSfc(relPath, bindings) {
  const source = readFileSync(new URL(relPath, import.meta.url), 'utf8')
  const { descriptor } = parse(source)
  const script = descriptor.script.content.replace(/import[^\n]+\n/g, '').replace('export default', 'return')
  const comp = new Function(...Object.keys(bindings), script)(...Object.values(bindings))
  comp.render = new Function('Vue', compile(descriptor.template.content, { mode: 'function' }).code)(Vue)
  return comp
}

const AwdDialog = compileSfc('../../src/components/AwdDialog.vue', { resolveDialogKey: () => null })
const AwdDialogHost = compileSfc('../../src/components/AwdDialogHost.vue', { AwdDialog })

function mountDialog(props) {
  const root = document.createElement('div')
  document.body.append(root)
  const closed = []
  const app = Vue.createApp(AwdDialog, { ...props, onClose: (r) => closed.push(r) })
  app.config.warnHandler = () => {}
  app.mount(root)
  return { root, closed, close: () => { app.unmount(); root.remove() } }
}

function idsOf(el, attr = 'aria-describedby') {
  const raw = el.getAttribute(attr)
  return raw ? raw.trim().split(/\s+/).filter(Boolean) : []
}

function toggleCheckbox(cb, checked) {
  cb.checked = checked
  cb.dispatchEvent(new dom.window.Event('change', { bubbles: true }))
}

test('default-unchecked hint has an id referenced by both dialog and checkbox, and clears on check', async () => {
  const v = mountDialog({
    kind: 'modal',
    title: '确认删除',
    content: '确定要删除这个项目吗？',
    confirmText: '确定',
    cancelText: '取消',
    optionLabel: '同时从团队案件库移除',
    optionChecked: false,
    optionUncheckedHint: '不勾选时只删除本机的项目，团队案件库里的项目会保留。',
  })
  try {
    const dlg = v.root.querySelector('[role="dialog"]')
    const body = v.root.querySelector('.awd-dlg__body')
    const cb = v.root.querySelector('.awd-dlg__option input[type="checkbox"]')
    const hint = v.root.querySelector('.awd-dlg__option-hint')
    assert.ok(hint, 'hint is visible when unchecked')
    assert.ok(hint.id, 'hint must carry a non-empty id')
    assert.equal(hint.getAttribute('role'), 'status')
    assert.deepEqual(idsOf(dlg), [body.id, hint.id])
    assert.deepEqual(idsOf(cb), [hint.id])
    for (const id of [...idsOf(dlg), ...idsOf(cb)]) {
      assert.ok(document.getElementById(id), `referenced id ${id} must exist in DOM`)
    }

    // Check the option -> hint hides and no dangling aria-describedby remains
    toggleCheckbox(cb, true)
    await Vue.nextTick()
    assert.equal(v.root.querySelector('.awd-dlg__option-hint'), null)
    assert.deepEqual(idsOf(dlg), [body.id])
    assert.equal(cb.getAttribute('aria-describedby'), null)
    assert.equal(document.getElementById(hint.id), null)

    // Uncheck again -> hint returns and aria-describedby relinks
    toggleCheckbox(cb, false)
    await Vue.nextTick()
    const hintAgain = v.root.querySelector('.awd-dlg__option-hint')
    assert.ok(hintAgain && hintAgain.id)
    assert.deepEqual(idsOf(dlg), [body.id, hintAgain.id])
    assert.deepEqual(idsOf(cb), [hintAgain.id])
  } finally {
    v.close()
  }
})

test('default-checked option starts without hint or dangling aria-describedby, and links when unchecked', async () => {
  const v = mountDialog({
    kind: 'modal',
    title: '确认删除',
    content: '确定要删除这个项目吗？',
    confirmText: '确定',
    cancelText: '取消',
    optionLabel: '同时从团队案件库移除',
    optionChecked: true,
    optionUncheckedHint: '不勾选时只删除本机的项目。',
  })
  try {
    const dlg = v.root.querySelector('[role="dialog"]')
    const body = v.root.querySelector('.awd-dlg__body')
    const cb = v.root.querySelector('.awd-dlg__option input[type="checkbox"]')
    assert.equal(v.root.querySelector('.awd-dlg__option-hint'), null)
    assert.deepEqual(idsOf(dlg), [body.id])
    assert.equal(cb.getAttribute('aria-describedby'), null)

    toggleCheckbox(cb, false)
    await Vue.nextTick()
    const hint = v.root.querySelector('.awd-dlg__option-hint')
    assert.ok(hint && hint.id)
    assert.deepEqual(idsOf(dlg), [body.id, hint.id])
    assert.deepEqual(idsOf(cb), [hint.id])
  } finally {
    v.close()
  }
})

test('plain modal and option-without-hint modal are unchanged and have no dangling aria-describedby', () => {
  const plain = mountDialog({ kind: 'modal', title: '标题', content: '正文', confirmText: '确定', cancelText: '取消' })
  try {
    const dlg = plain.root.querySelector('[role="dialog"]')
    const body = plain.root.querySelector('.awd-dlg__body')
    assert.deepEqual(idsOf(dlg), [body.id])
    assert.equal(plain.root.querySelector('.awd-dlg__option'), null)
    assert.equal(plain.root.querySelector('.awd-dlg__option-hint'), null)
  } finally {
    plain.close()
  }

  const titleOnly = mountDialog({ kind: 'modal', title: '仅标题', confirmText: '确定', cancelText: '取消' })
  try {
    assert.equal(titleOnly.root.querySelector('[role="dialog"]').getAttribute('aria-describedby'), null)
  } finally {
    titleOnly.close()
  }

  const optionNoHint = mountDialog({
    kind: 'modal',
    title: '标题',
    content: '正文',
    confirmText: '确定',
    cancelText: '取消',
    optionLabel: '附带选项',
    optionChecked: false,
  })
  try {
    const dlg = optionNoHint.root.querySelector('[role="dialog"]')
    const body = optionNoHint.root.querySelector('.awd-dlg__body')
    const cb = optionNoHint.root.querySelector('.awd-dlg__option input[type="checkbox"]')
    assert.deepEqual(idsOf(dlg), [body.id])
    assert.equal(cb.getAttribute('aria-describedby'), null)
    assert.equal(optionNoHint.root.querySelector('.awd-dlg__option-hint'), null)
  } finally {
    optionNoHint.close()
  }
})

test('AwdDialogHost transitions cleanly from hint dialog to plain dialog with no leftover description', async () => {
  const root = document.createElement('div')
  document.body.append(root)
  const state = Vue.reactive({
    queue: [
      {
        id: 1,
        kind: 'modal',
        opts: {
          title: '删除',
          content: '正文一',
          confirmText: '确定',
          cancelText: '取消',
          optionLabel: '同时移除',
          optionChecked: false,
          optionUncheckedHint: '保留提示',
        },
        resolve: () => {},
      },
      {
        id: 2,
        kind: 'modal',
        opts: { title: '普通', content: '正文二', confirmText: '确定', cancelText: '取消' },
        resolve: () => {},
      },
    ],
  })
  const app = Vue.createApp(AwdDialogHost, { state })
  app.config.warnHandler = () => {}
  app.mount(root)
  try {
    const firstHint = root.querySelector('.awd-dlg__option-hint')
    assert.ok(firstHint && firstHint.id)
    assert.ok(idsOf(root.querySelector('[role="dialog"]')).includes(firstHint.id))

    root.querySelector('.awd-dlg__cancel').click()
    await Vue.nextTick()

    assert.equal(root.querySelector('.awd-dlg__option-hint'), null)
    const dlg2 = root.querySelector('[role="dialog"]')
    const body2 = root.querySelector('.awd-dlg__body')
    assert.deepEqual(idsOf(dlg2), [body2.id])
  } finally {
    app.unmount()
    root.remove()
  }
})
