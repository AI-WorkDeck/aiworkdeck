// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import MarkdownIt from 'markdown-it'
import { parseWikiInner, wikiQueryBefore, completionInsert, wikiLinkPlugin, isImageTarget } from '../../src/utils/vaultLinks.js'
import { buildVaultRows, noteFileName, vaultErrorText, vaultNoteNameFromMarkdown } from '../../src/components/vault/vaultTree.js'
import { vaultTabMethods } from '../../src/pages/project-overview/vaultTab.js'
import { NON_FILE_TAB_TYPES } from '../../src/pages/project-overview/fileKind.js'
import { NO_PROJECT_PANE_KEYS } from '../../src/pages/project-overview/noProjectShell.js'

test('parseWikiInner splits target, heading and alias', () => {
  assert.deepEqual(parseWikiInner('Note#Sec|Shown'), { target: 'Note', heading: 'Sec', alias: 'Shown' })
  assert.deepEqual(parseWikiInner('Deep/Path'), { target: 'Deep/Path', heading: null, alias: null })
  assert.equal(parseWikiInner('#local').target, '')
})

test('[[ completion trigger and insert text', () => {
  assert.deepEqual(wikiQueryBefore('see [[Lea'), { query: 'Lea', from: 6 })
  assert.deepEqual(wikiQueryBefore('[['), { query: '', from: 2 })
  assert.equal(wikiQueryBefore('done [[X]] and'), null)
  assert.equal(wikiQueryBefore('[[X|alias'), null)
  assert.equal(completionInsert('Lease', ''), 'Lease]]')
  assert.equal(completionInsert('Lease', ']] tail'), 'Lease')
})

test('markdown-it plugin renders links, aliases and image embeds safely', () => {
  const md = new MarkdownIt({ html: false })
  md.use(wikiLinkPlugin, { rawUrl: (t) => `http://localhost:9696/api/vault/raw?path=${encodeURIComponent(t)}` })
  const html = md.render('A [[Note#Sec|shown]] and ![[img/logo.png]] and [[<script>]]')
  assert.match(html, /<a class="vault-link" href="#" data-vault-target="Note">shown<\/a>/)
  assert.match(html, /<img class="vault-embed" src="http:\/\/localhost:9696\/api\/vault\/raw\?path=img%2Flogo\.png"/)
  assert.ok(!html.toLowerCase().includes('<script'), 'raw tags must be escaped')
  assert.ok(html.includes('&lt;script&gt;'))
  assert.ok(isImageTarget('a.JPG') && !isImageTarget('note'))
})

test('tree rows: folders first, collapsed children hidden', () => {
  const entries = [
    { path: 'b.md', name: 'b.md', dir: false },
    { path: 'A', name: 'A', dir: true },
    { path: 'A/x.md', name: 'x.md', dir: false },
  ]
  assert.deepEqual(buildVaultRows(entries).map((r) => [r.path, r.depth]), [['A', 0], ['A/x.md', 1], ['b.md', 0]])
  assert.deepEqual(buildVaultRows(entries, { A: true }).map((r) => r.path), ['A', 'b.md'])
  const list = { path: 'awd-local-ai-folders.json', name: 'awd-local-ai-folders.json', dir: false }
  assert.deepEqual(buildVaultRows([...entries, list], { A: true }).map((r) => r.path), ['A', 'b.md'], 'the program keeps this list, the tree does not show it')
})

test('names and errors', () => {
  assert.equal(noteFileName('Memo'), 'Memo.md')
  assert.equal(noteFileName('a/b.md'), 'a-b.md')
  assert.equal(vaultNoteNameFromMarkdown('## **Lease** summary\n\nbody'), 'Lease summary')
  const t = (k) => k
  assert.equal(vaultErrorText({ data: { error: 'conflict' } }, t), 'vault.errConflict')
  assert.equal(vaultErrorText(new Error('x'), t), 'vault.errGeneric')
})

function fakeWorkbench() {
  return {
    leftFiles: [], rightFiles: [], activeFileIdLeft: null, activeFileIdRight: null,
    focusedPane: 'left', splitMode: false, resized: 0,
    $t: (k) => k, $nextTick: (fn) => fn(), triggerWorkbenchResize() { this.resized++ },
    ...vaultTabMethods,
  }
}

test('vault tab is a singleton opened in the focused pane', () => {
  const wb = fakeWorkbench()
  wb.openVaultTab()
  wb.openVaultTab({ path: 'Notes/A.md' })
  assert.equal(wb.leftFiles.length, 1)
  assert.equal(wb.leftFiles[0].tabType, 'vault')
  assert.equal(wb.leftFiles[0].name, 'vault.tabName')
  assert.equal(wb.leftFiles[0].vaultTarget.path, 'Notes/A.md')
  assert.equal(wb.activeFileIdLeft, 'vault')
  assert.ok(NON_FILE_TAB_TYPES.includes('vault'))
  assert.ok(NO_PROJECT_PANE_KEYS.includes('vault'))
})

test('workbench wiring: both panes render VaultWorkspace, snapshot restores the tab', () => {
  const vue = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
  assert.match(vue, /<VaultWorkspace v-else-if="activeFileLeft.tabType === 'vault'"/)
  assert.match(vue, /<VaultWorkspace v-else-if="activeFileRight.tabType === 'vault'"/)
  assert.match(vue, /type === 'save-vault'/)
  const snap = readFileSync(new URL('../../src/pages/project-overview/tabSnapshot.js', import.meta.url), 'utf8')
  assert.match(snap, /vault: \(t\) => \(\{ id: 'vault', tabType: 'vault'/)
})
