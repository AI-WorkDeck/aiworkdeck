// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#3109: after a toolbar button that acts at once (bold, alignment, undo...) typing goes on in the document.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const source = readFileSync(process.env.TOOLBAR_SOURCE || new URL('../../src/components/EditorToolbar.vue', import.meta.url), 'utf8')
function fixture() {
  const script = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>'))
  const imports = [...script.matchAll(/^import\s+([\s\S]*?)\s+from\s+'[^']+'\s*;?\s*$/gm)].flatMap(([, clause]) => clause.replace(/[{},]/g, ' ').trim().split(/\s+/))
  const options = new Function(...imports, 'document', script.replace(/^import\s[\s\S]*?from\s+'[^']+'\s*;?\s*$/gm, '').replace('export default', 'return'))(...imports.map(() => () => {}), { activeElement: null })
  const emitted = []
  const vm = { ...options.data(), docKind: 'writer', $refs: {}, $t: key => key, $emit: name => emitted.push(name) }
  for (const [name, method] of Object.entries(options.methods)) vm[name] = method.bind(vm)
  vm.setMenu = value => { const old = vm.menu; vm.menu = value; options.watch.menu.call(vm, value, old) }
  return { vm, emitted, options }
}
const target = (inside = '') => ({ target: { closest: selector => (inside && selector.includes(inside) ? {} : null) } })
const later = () => new Promise(resolve => setTimeout(resolve, 5))

test('one capture listener on the toolbar root covers every button', () => {
  // native listener: uni's template events carry no DOM target
  assert.match(source, /this\._toolbarClickRoot = this\.\$el\n\s+this\._toolbarClickRoot\?\.addEventListener\?\.\('click', this\.onToolbarClick, true\)/)
  assert.match(source, /this\._toolbarClickRoot\?\.removeEventListener\?\.\('click', this\.onToolbarClick, true\)/)
  assert.ok(fixture().options.emits.includes('return-focus'))
})

test('a button that acts at once gives the keyboard back, after its own handler has run', async () => {
  const { vm, emitted } = fixture()
  vm.onToolbarClick(target())
  assert.deepEqual(emitted, [], 'not before the button did its work')
  await later()
  assert.deepEqual(emitted, ['return-focus'])
})

test('an open menu, the find box and the fonts panel keep the keyboard', async () => {
  const { vm, emitted } = fixture()
  vm.setMenu('insert')
  vm.onToolbarClick(target())
  await later()
  vm.menu = ''
  vm.onToolbarClick(target('.etb-find-layer'))
  await later()
  vm.systemFontsOpen = true
  vm.onToolbarClick(target())
  await later()
  assert.deepEqual(emitted, [])
})

test('a menu that closes once its command is done gives the keyboard back; a click elsewhere does not', async () => {
  const { vm, emitted } = fixture()
  vm.setMenu('page')
  vm.onToolbarClick(target())
  await later()
  vm.setMenu('')
  await later()
  assert.deepEqual(emitted, ['return-focus'])

  emitted.length = 0
  vm.setMenu('page')
  vm.onToolbarClick(target())
  await later()
  vm.onDocMouseDown({ target: { closest: () => null } })
  vm.setMenu('')
  await later()
  assert.deepEqual(emitted, [], 'the user went somewhere else')
})

test('nothing is sent once the toolbar is gone', async () => {
  const { vm, emitted } = fixture()
  vm.onToolbarClick(target())
  vm._toolbarDisposed = true
  await later()
  assert.deepEqual(emitted, [])
})

test('a click elsewhere right after a button, before the keyboard went back, is respected', async () => {
  const { vm, emitted } = fixture()
  vm.onToolbarClick(target())
  vm.onDocMouseDown({ target: { closest: () => null } }) // the AI panel's Send, a dialog button
  await later()
  assert.deepEqual(emitted, [])
})

test('menus closed because the window lost the focus do not pull the keyboard back', async () => {
  const { vm, emitted, options } = fixture()
  const onBlur = [...options.mounted.toString().matchAll(/window\.addEventListener\('blur', this\.(\w+)\)/g)].map(m => m[1])
  for (const name of onBlur) assert.ok(options.beforeUnmount.toString().includes(`window.removeEventListener('blur', this.${name})`))
  vm.setMenu('page')
  vm.onToolbarClick(target())
  await later()
  for (const name of onBlur) vm[name]()
  options.watch.menu.call(vm, '', 'page')
  await later()
  assert.equal(vm.menu, '')
  assert.deepEqual(emitted, [])
})

test('until the keyboard is back the toolbar says so, but not with a menu, the fonts panel or a slide show open', async () => {
  const { vm } = fixture()
  assert.equal(vm.isReturningFocus(), false)
  vm.onToolbarClick(target())
  assert.equal(vm.isReturningFocus(), true)
  for (const [key, on, off] of [['menu', 'insert', ''], ['systemFontsOpen', true, false], ['slideshowRunning', true, false]]) {
    vm[key] = on
    assert.equal(vm.isReturningFocus(), false, key)
    vm[key] = off
  }
  await later()
  assert.equal(vm.isReturningFocus(), false)
  vm.onToolbarClick(target('.etb-find-layer'))
  assert.equal(vm.isReturningFocus(), false, 'the find box keeps its keys')
})
