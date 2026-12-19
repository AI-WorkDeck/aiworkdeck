// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2519: the paragraph style box shows names in the interface language.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import zhCN from '../../src/locales/zh-CN/editor.js'

const source = readFileSync(process.env.TOOLBAR_SOURCE || new URL('../../src/components/EditorToolbar.vue', import.meta.url), 'utf8')
const table = zhCN.toolbar.styleNames
function toolbar() {
  const script = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>'))
  const imports = [...script.matchAll(/^import\s+([\s\S]*?)\s+from\s+'[^']+'\s*;?\s*$/gm)].flatMap(([, clause]) => clause.replace(/[{},]/g, ' ').trim().split(/\s+/))
  const options = new Function(...imports, 'document', script.replace(/^import\s[\s\S]*?from\s+'[^']+'\s*;?\s*$/gm, '').replace('export default', 'return'))(...imports.map(() => () => {}), {})
  const prefix = 'editor.toolbar.styleNames.'
  const $t = (key) => key.startsWith(prefix) && Object.hasOwn(table, key.slice(prefix.length)) ? table[key.slice(prefix.length)] : key
  const vm = { ...options.data(), docKind: 'writer', $refs: {}, $t }
  for (const [name, method] of Object.entries(options.methods)) vm[name] = method.bind(vm)
  for (const [name, getter] of Object.entries(options.computed)) Object.defineProperty(vm, name, { get: () => getter.call(vm) })
  return vm
}
const label = (vm, name) => { vm.state.paragraph.styleName = name; return vm.styleLabel }

test('styles our exporter writes are translated', () => {
  const vm = toolbar()
  assert.equal(label(vm, 'Paragraph Text Body'), '正文')
  assert.equal(label(vm, 'ParagraphTextBody'), '正文')
  assert.equal(label(vm, 'TableContents'), '表格内容')
  assert.equal(label(vm, 'TableHeading'), '表格标题')
  assert.equal(label(vm, 'Text body'), '正文文本')
  assert.equal(label(vm, 'Quote'), '引用')
})

test('lookup ignores spaces and case', () => {
  const vm = toolbar()
  assert.equal(label(vm, 'Table Contents'), '表格内容')
  assert.equal(label(vm, 'Heading5'), '标题 5')
  assert.equal(label(vm, 'text Body'), '正文文本')
})

test('unmatched names show the engine display name, then the raw name', () => {
  const vm = toolbar()
  vm.styleList = [{ name: 'Footnote', display: '脚注' }, { name: '合同正文', display: '合同正文' }]
  assert.equal(label(vm, 'Footnote'), '脚注')
  assert.equal(label(vm, '合同正文'), '合同正文')
  assert.equal(label(vm, 'My Custom Style'), 'My Custom Style')
})

test('the key list in the component matches the locale table', () => {
  const m = source.match(/const STYLE_NAME_KEYS = \[([\s\S]*?)\]/)
  assert.ok(m, 'STYLE_NAME_KEYS exists')
  const keys = [...m[1].matchAll(/'([^']+)'/g)].map((x) => x[1])
  assert.deepEqual([...keys].sort(), Object.keys(table).sort())
})
