// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { markdownFileLinks, resolveMemoryLink } from '../../src/composables/memoryBrowserState.mjs'

test('relative Markdown links resolve against the current file and preserve only known files', () => {
  const files = ['remember.md', 'topics/preferences.md', 'sources.md']
  assert.equal(resolveMemoryLink('remember.md', './topics/preferences.md#writing', files), 'topics/preferences.md')
  assert.equal(resolveMemoryLink('topics/preferences.md', '../sources.md', files), 'sources.md')
  assert.equal(resolveMemoryLink('remember.md', './missing.md', files), null)
})

test('external, absolute, encoded traversal, and non-Markdown targets never become file actions', () => {
  const files = ['remember.md', 'private.md']
  for (const href of [
    'https://example.com/a.md', '/private.md', '../../private.md', '%2e%2e/private.md',
    'file:///tmp/private.md', 'javascript:alert(1)', 'notes.txt', '\\server\\private.md',
  ]) {
    assert.equal(resolveMemoryLink('remember.md', href, files), null, href)
  }
})

test('Markdown link extraction ignores images and unsafe links while retaining labels', () => {
  const content = '[Preferences](topics/preferences.md)\n![icon](icon.md)\n[Web](https://example.com/x.md)'
  assert.deepEqual(markdownFileLinks(content, 'remember.md', ['topics/preferences.md', 'icon.md']), [
    { label: 'Preferences', path: 'topics/preferences.md' },
  ])
})

// patrol 1201-2255: the server-managed topic block in remember.md is hidden from the editor
// and put back on save; reason codes show human labels.
import { joinManagedBlock, memoryReasonText, splitManagedBlock } from '../../src/composables/memoryBrowserState.mjs'

const BLOCK = '<!-- memory-topics:start -->\n- [Prefs](prefs.md) — tone\n<!-- memory-topics:end -->'

test('the managed topic block is cut out of the editable text and round-trips byte for byte', () => {
  for (const content of [
    '# Personal Memory\n' + BLOCK + '\n',
    '# Personal Memory\n\n' + BLOCK + '\n\nUser note.\n',
    '# Personal Memory\n' + BLOCK,
    BLOCK + '\n',
  ]) {
    const split = splitManagedBlock(content)
    assert.ok(!split.text.includes('memory-topics'), JSON.stringify(split.text))
    assert.equal(joinManagedBlock(split.text, split), content)
  }
  assert.equal(splitManagedBlock('# Personal Memory\n' + BLOCK + '\n').text, '# Personal Memory\n')
})

test('edits after the block keep it in place; edits in front of it move it to the end', () => {
  const split = splitManagedBlock('# Personal Memory\n' + BLOCK + '\n')
  assert.equal(joinManagedBlock('# Personal Memory\nPrefers short answers.\n', split),
    '# Personal Memory\n' + BLOCK + '\nPrefers short answers.\n')
  assert.equal(joinManagedBlock('# My Memory', split), '# My Memory\n\n' + BLOCK + '\n')
  assert.equal(joinManagedBlock('', split), '\n' + BLOCK + '\n')
})

test('files without markers, or with only half of them, are left alone', () => {
  for (const content of ['# Topic\nBody\n', '<!-- memory-topics:start -->\nno end', '', null]) {
    const split = splitManagedBlock(content)
    assert.equal(split.block, null)
    assert.equal(joinManagedBlock(split.text, split), String(content || ''))
  }
})

test('reason codes get human labels; server sentences pass through; unknown codes fall back', () => {
  const t = (key) => '[' + key + ']'
  assert.equal(memoryReasonText(t, 'no_team', 'chat.memoryUnavailable'), '[team.memoryNoTeam]')
  assert.equal(memoryReasonText(t, 'no_firm', 'chat.memoryUnavailable'), '[team.memoryNoFirm]')
  assert.equal(memoryReasonText(t, 'some_new_code', 'chat.memoryUnavailable'), '[chat.memoryUnavailable]')
  assert.equal(memoryReasonText(t, '', 'chat.memoryReadOnly'), '[chat.memoryReadOnly]')
  assert.equal(memoryReasonText(t, 'Not connected to an AI WorkDeck account', 'chat.memoryUnavailable'), 'Not connected to an AI WorkDeck account')
})
