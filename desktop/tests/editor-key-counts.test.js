// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
const test = require('node:test')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')
const { editorKeyCounts } = require('../main/editor-key-counts')
const read = file => fs.readFileSync(path.join(__dirname, '..', file), 'utf8')

test('only numbers and the segment id get into the log', () => {
  const c = { n: 3, first: 10, last: 20 }
  assert.deepEqual(editorKeyCounts({ open: 'ab12', page: { ...c, key: 'z' }, editor: c, beside: { ...c, text: 'z' }, engine: null, file: 'contract.docx', text: 'z' }),
    { open: 'ab12', page: c, editor: c, beside: c, engine: null })
  for (const bad of [null, 'x', {}, { open: 'contract.docx', page: c, editor: c }, { open: 'ab', page: c }, { open: 'ab', page: { n: 'z' }, editor: c }])
    assert.equal(editorKeyCounts(bad), null)
})

test('the window can send a record, and only the checked one is written', () => {
  assert.match(read('preload/preload.js'), /editorKeys: \{\s*log: \(data\) => ipcRenderer\.send\('checkba:editor-keys', data\)/)
  assert.match(read('main/main.js'), /ipcMain\.on\('checkba:editor-keys'[^\n]*\n\s*const keys = require\('\.\/editor-key-counts'\)\.editorKeyCounts\(data\)\n\s*if \(keys\) logDesktopEvent\('editor-keys', keys\)/)
})

test('test builds count keys, release tags and the clean build do not', () => {
  const workflow = fs.readFileSync(path.join(__dirname, '../../.github/workflows/desktop-build.yml'), 'utf8')
  assert.match(workflow, /VITE_EDITOR_KEY_COUNTS: \$\{\{ !startsWith\(github\.ref, 'refs\/tags\/'\) && inputs\.build_profile != 'clean' && '1' \|\| '' \}\}/)
  assert.equal(workflow.split('VITE_EDITOR_KEY_COUNTS').length, 2)
})
