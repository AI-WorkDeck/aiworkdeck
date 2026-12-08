// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// patrol 20261202-0150: in Manage Tags, typing a tag and pressing Enter or Done discarded it.
// Runs the real TagSelector methods and the FileTree Done handler against a fake vm.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const selector = readFileSync(new URL('../../src/components/TagSelector.vue', import.meta.url), 'utf8')
const tree = readFileSync(new URL('../../src/components/FileTree.vue', import.meta.url), 'utf8')

const DEPS = { TAG_TYPE_NORMAL: 'NORMAL', TAG_TYPE_DEFAULT_COLORS: { NORMAL: '#default' } }
function method(source, name) {
  const match = new RegExp(`\\n    (?:async )?${name}\\([^\\n]*\\) \\{`).exec(source)
  assert.ok(match, `SFC method ${name} exists`)
  const end = source.indexOf('\n    },', match.index)
  return new Function(...Object.keys(DEPS), `return ({${source.slice(match.index, end + 6)}}).${name}`)(...Object.values(DEPS))
}

const names = ['commitPending', 'selectTag', 'confirmCreate']
function vm({ text = '', available = [], existing = [], creating = false } = {}) {
  const emitted = []
  const v = {
    searchText: text, showDropdown: true, isCreatingTag: creating, pendingTagName: creating ? text : '',
    selectedType: creating ? 'PARTY' : 'NORMAL', selectedColor: creating ? '#955B5A' : '#default',
    availableTags: available, existingTagIds: existing,
    get filteredTags() {
      const un = this.availableTags.filter(t => !this.existingTagIds.includes(t.id))
      if (!this.searchText) return un
      const lower = this.searchText.toLowerCase()
      return un.filter(t => t.name.toLowerCase().includes(lower))
    },
    $emit: (ev, payload) => emitted.push([ev, payload]),
    $nextTick() {},
  }
  for (const n of names) v[n] = method(selector, n).bind(v)
  return { v, emitted }
}

test('Enter on the tag box is wired to commitPending', () => {
  assert.match(selector, /<input[^>]*@confirm="commitPending"/s)
})

test('a new name is created with the default type and colour, and the box clears', () => {
  const { v, emitted } = vm({ text: ' 证据 ' })
  assert.equal(v.commitPending(), true)
  assert.equal(emitted.length, 1)
  assert.equal(emitted[0][0], 'create')
  assert.equal(emitted[0][1].name, '证据')
  assert.equal(emitted[0][1].type, 'NORMAL')
  assert.equal(v.searchText, '')
})

test('an exact existing name (any case) is applied, not duplicated', () => {
  const tag = { id: 7, name: 'Evidence' }
  const { v, emitted } = vm({ text: 'evidence', available: [tag] })
  assert.equal(v.commitPending(), true)
  assert.deepEqual(emitted, [['select', tag]])
})

test('partial matches stay a choice: nothing is created', () => {
  const { v, emitted } = vm({ text: '证', available: [{ id: 1, name: '证据' }] })
  assert.equal(v.commitPending(), false)
  assert.deepEqual(emitted, [])
  assert.equal(v.searchText, '证')
})

test('a name already on the file is not re-created', () => {
  const { v, emitted } = vm({ text: '证据', available: [{ id: 1, name: '证据' }], existing: [1] })
  assert.equal(v.commitPending(), false)
  assert.deepEqual(emitted, [])
})

test('with the create form open, commit finishes it with the chosen type and colour', () => {
  const { v, emitted } = vm({ text: '当事人甲', creating: true })
  assert.equal(v.commitPending(), true)
  assert.deepEqual(emitted, [['create', { name: '当事人甲', color: '#955B5A', type: 'PARTY' }]])
})

test('empty box: nothing happens', () => {
  const { v, emitted } = vm()
  assert.equal(v.commitPending(), false)
  assert.deepEqual(emitted, [])
})

test('FileTree Done commits pending input before closing', () => {
  assert.match(tree, /@tap="finishTagEdit">\{\{ \$t\('fileTree\.done'\) \}\}/)
  const finish = method(tree, 'finishTagEdit')
  const calls = []
  const v = { showTagEditDialog: true, $refs: { tagSelector: { commitPending: () => calls.push('commit') } } }
  finish.call(v)
  assert.deepEqual(calls, ['commit'])
  assert.equal(v.showTagEditDialog, false)
})
