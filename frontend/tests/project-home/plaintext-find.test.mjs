// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// patrol 20261204-1540: .txt/.md tabs had no Find. ⌘F did nothing in the editor and
// Edit › Find and Replace was greyed out (enabled for Word only).
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'
import { isEnabled, COMMAND_BY_ID } from '../../src/config/commands/index.js'

const menuSrc = readFileSync(new URL('../../src/pages/project-overview/menuCommands.js', import.meta.url), 'utf8')
// menuCommands.js imports '@/…' aliases, so pull single methods out of the object literal and run them
function method(name) {
  const match = new RegExp(`\\n  (?:async )?${name}\\([^\\n]*\\) \\{`).exec(menuSrc)
  assert.ok(match, `method ${name} exists`)
  const end = menuSrc.indexOf('\n  },', match.index)
  return new Function('WORD_EXT', `return ({${menuSrc.slice(match.index, end + 5)}}).${name}`)(/\.(doc|docx|wps)$/i)
}
const editor = readFileSync(new URL('../../src/components/PlainTextEditor.vue', import.meta.url), 'utf8')

test('Edit › Find is enabled on a Word tab and on a text tab, not elsewhere', () => {
  const find = COMMAND_BY_ID['edit.find'] || COMMAND_BY_ID.get?.('edit.find')
  assert.ok(find, 'edit.find exists')
  const st = flags => ({ page: 'workbench', flags })
  assert.equal(isEnabled(find, st({ isDocTab: true })), true)
  assert.equal(isEnabled(find, st({ isTextTab: true })), true)
  assert.equal(isEnabled(find, st({})), false)
  assert.equal(isEnabled(find, { page: 'settings', flags: { isTextTab: true } }), false)
})

test('wb:find routes to a ready text editor of the active pane before the Word path', () => {
  const active = method('activePlainTextEditor')
  const ptx = { phase: 'ready', file: { id: 5 }, openSearch() {} }
  assert.equal(active.call({ splitMode: false, activeFileIdLeft: 5, _plainTextRefs: { left: ptx } }), ptx)
  // stale ref (another file) or not ready → no text editor, Word path decides
  assert.equal(active.call({ splitMode: false, activeFileIdLeft: 9, _plainTextRefs: { left: ptx } }), null)
  assert.equal(active.call({ splitMode: false, activeFileIdLeft: 5, _plainTextRefs: { left: { ...ptx, phase: 'loading' } } }), null)
  // split: right pane first
  const right = { phase: 'ready', file: { id: 7 }, openSearch() {} }
  assert.equal(active.call({ splitMode: true, activeFileIdLeft: 5, activeFileIdRight: 7, _plainTextRefs: { left: ptx, right } }), right)
  const findCase = /case 'find': \{[\s\S]*?\n      \}/.exec(menuSrc)[0]
  assert.ok(findCase.indexOf('activePlainTextEditor()') < findCase.indexOf('requireEditor()'), 'text editor checked before Word')
  assert.match(findCase, /ptx\.openSearch\(\)/)
})

test('menu flags report isTextTab for .txt/.md tabs', () => {
  const base = { project: { id: 1 }, isLooseWorkspace: false, _libreRefs: {}, $refs: {}, isPanelOpenIn: () => false, isPlainTextFile: f => /\.(txt|md)$/i.test(f.name) }
  const build = method('buildMenuFlags')
  const flags = f => build.call({ ...base, activeLibreEditor: () => null, activeFileLeft: f, activeFileIdLeft: f && f.id })
  assert.equal(flags({ id: 1, name: 'notes.md' }).isTextTab, true)
  assert.equal(flags({ id: 2, name: 'contract.docx' }).isTextTab, false)
})

test('the text editor has CodeMirror search with ⌘F and translated panel text', () => {
  assert.match(editor, /search\(\{ top: true \}\)/)
  assert.match(editor, /keymap\.of\(\[\.\.\.searchKeymap,/)
  assert.match(editor, /EditorState\.phrases\.of\(this\.searchPhrases\(\)\)/)
  // every phrase the installed @codemirror/search asks for is mapped
  const dist = readFileSync(new URL('../../node_modules/@codemirror/search/dist/index.js', import.meta.url), 'utf8')
  const wanted = new Set([...dist.matchAll(/phrase\((?:view, )?"([^"]+)"/g)].map(m => m[1]))
  assert.ok(wanted.size >= 15)
  for (const p of wanted) assert.ok(editor.includes(`'${p}':`), `phrase "${p}" mapped`)
})

test('every locale has the 17 search strings', async () => {
  const dir = new URL('../../src/locales/', import.meta.url)
  const locales = readdirSync(dir, { withFileTypes: true }).filter(e => e.isDirectory()).map(e => e.name)
  const en = (await import(new URL('en-US/editor.js', dir))).default.plainText.search
  for (const loc of locales) {
    const s = (await import(new URL(`${loc}/editor.js`, dir))).default.plainText.search
    assert.deepEqual(Object.keys(s).sort(), Object.keys(en).sort(), loc)
    assert.match(s.replacedMatches, /\{count\}/, loc)
    assert.match(s.replacedMatchOnLine, /\{line\}/, loc)
  }
})
