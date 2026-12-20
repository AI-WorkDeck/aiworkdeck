// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2519: the font box shows the East Asian font for Chinese text and
// picking a font changes only the font of that script.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const source = readFileSync(process.env.TOOLBAR_SOURCE || new URL('../../src/components/EditorToolbar.vue', import.meta.url), 'utf8')
function toolbar(docKind = 'writer') {
  const script = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>'))
  const imports = [...script.matchAll(/^import\s+([\s\S]*?)\s+from\s+'[^']+'\s*;?\s*$/gm)].flatMap(([, clause]) => clause.replace(/[{},]/g, ' ').trim().split(/\s+/))
  const options = new Function(...imports, 'document', script.replace(/^import\s[\s\S]*?from\s+'[^']+'\s*;?\s*$/gm, '').replace('export default', 'return'))(...imports.map(() => () => {}), {})
  const vm = { ...options.data(), docKind, $refs: {}, $t: (k) => k }
  for (const [name, method] of Object.entries(options.methods)) vm[name] = method.bind(vm)
  for (const [name, getter] of Object.entries(options.computed)) Object.defineProperty(vm, name, { get: () => getter.call(vm) })
  vm.sent = []
  vm.charFormat = (params) => { vm.sent.push(params); return Promise.resolve({ success: true }) }
  return vm
}
const at = (vm, script) => { vm.state.character = { font: 'Arial', fontAsian: '楷体_GB2312', script }; return vm }

for (const kind of ['writer', 'calc', 'impress']) {
  test(`${kind}: Chinese text shows the East Asian font (friendly display label), Latin text the Western font`, () => {
    const vm = at(toolbar(kind), 'asian')
    assert.equal(vm.shownFont, '楷体_GB2312')
    assert.equal(vm.fontLabel, '楷体')
    assert.equal(at(toolbar(kind), 'latin').fontLabel, 'Arial')
  })

  test(`${kind}: picking a font in Chinese text sets only the East Asian font`, async () => {
    const vm = at(toolbar(kind), 'asian')
    await vm.applyFont('黑体')
    assert.deepEqual(vm.sent, [{ fontNameAsian: '黑体' }])
  })

  test(`${kind}: picking a font in Latin text sets only the Western font`, async () => {
    const vm = at(toolbar(kind), 'latin')
    await vm.applyFont('Times New Roman')
    assert.deepEqual(vm.sent, [{ fontNameWestern: 'Times New Roman' }])
  })
}

test('a selection with Chinese and Latin text keeps today\'s behaviour: Western name shown, all scripts set', async () => {
  for (const script of ['mixed', '', undefined, 'complex']) {
    const vm = at(toolbar(), script)
    assert.equal(vm.fontLabel, 'Arial')
    await vm.applyFont('黑体')
    assert.deepEqual(vm.sent, [{ fontName: '黑体' }])
  }
})

test('the dropdown highlight follows the font the box shows', () => {
  const m = source.match(/v-for="f in fontOptions"[\s\S]*?:class="\{ on: ([^}]+) \}"/)
  assert.ok(m, 'font option highlight exists')
  const vm = at(toolbar(), 'asian')
  const expr = m[1].trim()
  const on = (f) => new Function('f', 'vm', 'with (vm) { return ' + expr + ' }')(f, vm)
  assert.equal(on('楷体_GB2312'), true)
  assert.equal(on('Arial'), false)
})

test('Chinese selection with more than one Chinese font shows the placeholder, not the Western name', () => {
  const vm = toolbar()
  vm.state.character = { font: 'Arial', script: 'asian' }
  assert.equal(vm.fontLabel, 'editor.toolbar.fontFallback')
  assert.equal(vm.shownFont, '')
})
