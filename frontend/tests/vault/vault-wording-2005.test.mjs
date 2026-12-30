// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'
import { EditorSelection, EditorState, Transaction } from '@codemirror/state'
import { EditorView } from '@codemirror/view'
import { history, moveLineUp, transposeChars, undo } from '@codemirror/commands'
import { vaultMetadataExtensions, vaultMetadataRange, vaultMetadataBodyStart, toggleVaultMetadata } from '../../src/utils/vaultMetadata.js'
import { createVaultNoteAdapter } from '../../src/components/vault/vaultNoteAdapter.js'
import { vaultDisplayPath, vaultEntryLabel, noteFileName, isSystemTeamRulesRow, vaultDisplaySnippet, vaultErrorText } from '../../src/components/vault/vaultTree.js'
import { stripFrontMatter } from '../../src/components/vault/vaultHome.js'

const t = (key) => ({ 'vault.teamRules': '团队规矩' })[key] || key

test('only the root protocol folder gets a translated display name; paths remain unchanged', () => {
  const rows = [
    { name: 'AI Memory', path: 'AI Memory', dir: true },
    { name: 'AI Memory', path: 'Notes/AI Memory', dir: true },
    { name: 'AI Memory', path: 'AI Memory/AI Memory', dir: true },
    { name: 'AI Memory.md', path: 'AI Memory.md', dir: false },
    { name: 'Memo.MD', path: 'AI Memory/Memo.MD', dir: false },
    { name: 'Memo.docx', path: 'Memo.docx', dir: false },
  ]
  const before = structuredClone(rows)
  assert.deepEqual(rows.map((row) => vaultEntryLabel(row, t)), ['团队规矩', 'AI Memory', 'AI Memory', 'AI Memory', 'Memo', 'Memo.docx'])
  assert.equal(vaultDisplayPath('AI Memory/Memo.md', t), '团队规矩/Memo')
  assert.equal(vaultDisplayPath('Notes/AI Memory/Memo.md', t), 'Notes/AI Memory/Memo')
  assert.equal(vaultDisplayPath('AI Memory/AI Memory/Memo.md', t), '团队规矩/AI Memory/Memo')
  assert.equal(vaultDisplayPath('AI Memory', t), 'AI Memory', 'a note link without a suffix is not the root directory')
  assert.deepEqual(rows, before)
})

test('rename keeps the note extension even when the user sees only its title', async () => {
  for (const [typed, file] of [['New name', 'New name.md'], ['New name.md', 'New name.md'], ['New name.MD', 'New name.MD']]) {
    assert.equal(noteFileName(typed), file)
  }
  const workspace = readFileSync(new URL('../../src/components/vault/VaultWorkspace.vue', import.meta.url), 'utf8')
  const method = workspace.match(/    async renameEntry\(row\) \{[\s\S]*?\n    },\n/)[0]
  const calls = []
  const renameEntry = new Function('renameVaultEntry', 'noteFileName', `return ({${method}}).renameEntry`)(
    async (...args) => { calls.push(args); return {} }, noteFileName,
  )
  for (const typed of ['New name', 'New name.md']) {
    const ctx = {
      $t: t, displayName: (row) => vaultEntryLabel(row, t),
      askName: async (_title, current) => { assert.equal(current, 'Memo'); return typed },
      isNote: (path) => /\.md$/i.test(path), flushOpenNote: async () => true,
      openPath: 'AI Memory/Memo.md', showNote(path) { this.openPath = path },
      refreshTree: async () => {}, loadBacklinks: () => {}, toast: (e) => { throw e },
    }
    await renameEntry.call(ctx, { name: 'Memo.md', path: 'AI Memory/Memo.md', dir: false })
    assert.equal(ctx.openPath, 'AI Memory/New name.md')
  }
  assert.deepEqual(calls, [
    ['AI Memory/Memo.md', 'AI Memory/New name.md', true],
    ['AI Memory/Memo.md', 'AI Memory/New name.md', true],
  ])
  assert.match(workspace, /name: this\.displayPath\(this\.openPath\)/)
})

function decorations(state) {
  return state.facet(EditorView.decorations).flatMap((set) => {
    if (typeof set === 'function') return []
    const result = []
    set.between(0, state.doc.length, (from, to, value) => result.push({ from, to, value }))
    return result
  })
}

for (const [name, source] of [
  ['LF', '---\ntags: [contract, "合同"]\nsource: "sample.docx"\n# Keep this comment\ncustom: &id {a: 1}\ncopy: *id\n---\n\n# Memo\nBody.\n'],
  ['BOM and CRLF', '\uFEFF---\r\ntags: [contract]\r\nsource: "sample.docx"\r\n---\r\n\r\n# Memo\r\nBody.\r\n'],
  ['mixed newlines and no final newline', '---\r\ntags:\n  - contract\r\nsource: |\n  first line\r\n  second line\n...\r\nBody.'],
]) {
  test(`properties expand/collapse, body edit/undo and adapter save preserve exact bytes: ${name}`, async () => {
    let saved
    const adapter = createVaultNoteAdapter('AI Memory/Memo.md', {
      read: async () => ({ content: source, revision: 'r1' }),
      write: async (path, content, revision) => {
        assert.equal(path, 'AI Memory/Memo.md')
        assert.equal(revision, 'r1')
        saved = Buffer.from(content, 'utf8')
        return { revision: 'r2' }
      },
    })
    let state = EditorState.create({ doc: await adapter.load(), extensions: [history(), ...vaultMetadataExtensions(() => 'Tags and sources')] })
    const range = vaultMetadataRange(state.doc)
    assert.ok(range)
    assert.doesNotMatch(stripFrontMatter(source), /tags:|source:|custom:/, 'preview also hides properties, including a BOM-prefixed block')
    assert.deepEqual(decorations(state).map(({ from, to }) => ({ from, to })), [range])
    for (const expanded of [true, false, true, false]) {
      const tr = state.update({ effects: toggleVaultMetadata.of(expanded) })
      assert.equal(tr.docChanged, false, 'a fold toggle must not trigger autosave')
      state = tr.state
      assert.deepEqual(Buffer.from(state.doc.toString()), Buffer.from(source))
      assert.equal(decorations(state)[0].to, expanded ? 0 : range.to)
    }
    state = state.update({ changes: { from: state.doc.length, insert: ' More.' } }).state
    assert.deepEqual(Buffer.from(state.doc.sliceString(0, range.to)), Buffer.from(source.slice(0, range.to)))
    assert.equal(undo({ state, dispatch: (tr) => { state = tr.state } }), true)
    await adapter.save(state.doc.toString())
    assert.deepEqual(saved, Buffer.from(source, 'utf8'))
  })
}

test('ordinary notes and unclosed properties stay visible, remote text refresh recomputes the fold', () => {
  for (const doc of ['# Memo\nBody', '---\ntags: [one]', '# Memo\n---\nBody\n---', '---\rsource: x\r---\rBody']) {
    const state = EditorState.create({ doc, extensions: vaultMetadataExtensions(() => 'Tags and sources') })
    assert.equal(vaultMetadataRange(state.doc), null)
    assert.equal(decorations(state).length, 0)
    assert.deepEqual(Buffer.from(state.doc.toString()), Buffer.from(doc))
  }
  let state = EditorState.create({ doc: '---\ntags: []\n---\nBody', extensions: vaultMetadataExtensions(() => 'Tags and sources') })
  // User edit straddling collapsed frontmatter keeps frontmatter untouched and replaces only body
  const userReplaced = state.update({ changes: { from: 0, to: state.doc.length, insert: 'New body' } }).state
  assert.equal(userReplaced.doc.toString(), '---\ntags: []\n---\nNew body')
  assert.equal(decorations(userReplaced).length, 1)
  // Backspace at first body offset is blocked while collapsed
  const guard = vaultMetadataBodyStart(state.doc)
  const backspaced = state.update({ changes: { from: guard - 1, to: guard, insert: '' } }).state
  assert.equal(backspaced.doc.toString(), '---\ntags: []\n---\nBody')
  // Remote disk refresh (Transaction.remote) still replaces the full document and recomputes the fold
  state = state.update({
    changes: { from: 0, to: state.doc.length, insert: 'No properties' },
    annotations: Transaction.remote.of(true),
  }).state
  assert.equal(decorations(state).length, 0)
})

test('collapsed metadata blocks Option+Up (moveLineUp) and Ctrl+T (transposeChars) across the boundary', () => {
  const fm = '---\ntags: [合同]\nawd-review: checked\n---\n'
  for (const body of ['# 标题\n第一行\n', '# 标题']) {
    const doc = fm + body
    let state = EditorState.create({ doc, extensions: vaultMetadataExtensions(() => '标签和来源') })
    const guard = vaultMetadataBodyStart(state.doc)
    // Cursor on first body line: Alt+Up (moveLineUp) must be a complete no-op (must not insert --- into body)
    state = state.update({ selection: EditorSelection.cursor(guard + 2) }).state
    let dispatches = 0
    moveLineUp({ state, dispatch: (tr) => { dispatches++; state = tr.state } })
    assert.equal(state.doc.toString(), doc, `moveLineUp at first body line must not modify doc (${JSON.stringify(body)})`)
    // Cursor at start of first body line: Ctrl+T (transposeChars) must be a complete no-op (must not insert extra newline)
    state = state.update({ selection: EditorSelection.cursor(guard) }).state
    transposeChars({ state, dispatch: (tr) => { dispatches++; state = tr.state } })
    assert.equal(state.doc.toString(), doc, `transposeChars at body start must not modify doc (${JSON.stringify(body)})`)
    assert.ok(dispatches >= 2)
  }
  // Moving line 2 above line 1 within the body still works normally while collapsed
  let bodyMove = EditorState.create({ doc: fm + '# 标题\n第一行\n', extensions: vaultMetadataExtensions(() => '标签和来源') })
  const secondLinePos = bodyMove.doc.toString().indexOf('第一行')
  bodyMove = bodyMove.update({ selection: EditorSelection.cursor(secondLinePos) }).state
  moveLineUp({ state: bodyMove, dispatch: (tr) => { bodyMove = tr.state } })
  assert.equal(bodyMove.doc.toString(), fm + '第一行\n# 标题\n')
})

test('editing an expanded property changes only the intended bytes', async () => {
  const source = '\uFEFF---\r\ntags: [one]\r\nsource: "sample.docx" # comment\r\n---\r\nBody\r\n'
  let state = EditorState.create({ doc: source, extensions: vaultMetadataExtensions(() => 'Tags and sources') })
  state = state.update({ effects: toggleVaultMetadata.of(true) }).state
  const from = source.indexOf('one')
  state = state.update({ changes: { from, to: from + 3, insert: 'two' } }).state
  state = state.update({ effects: toggleVaultMetadata.of(false) }).state
  assert.deepEqual(Buffer.from(state.doc.toString()), Buffer.from(source.replace('[one]', '[two]')))
})

test('all 20 languages use plain main-surface copy and put format details in Learn More', async () => {
  const root = new URL('../../src/locales/', import.meta.url)
  const locales = readdirSync(root, { withFileTypes: true }).filter((d) => d.isDirectory())
  let checked = 0
  for (const locale of locales) {
    const path = new URL(`${locale.name}/vault.js`, root)
    const { default: strings } = await import(path.href)
    for (const key of ['teamRules', 'teamRulesHint', 'errSystemFolder', 'searchTagHint', 'metadata', 'learnMore', 'searchPlaceholder', 'backlinks', 'noNoteOpen', 'noBacklinks', 'conflictBanner', 'settingsDescription', 'errNotNote', 'obHaveVaultHint', 'tabName', 'emptyHomeText', 'emptyHomeTitle', 'deleteConfirm', 'readOnlyNotUtf8', 'linksSkipped', 'errNotUtf8', 'errLocalAiMemory']) {
      assert.ok(strings[key], `${locale.name}.${key}`)
      assert.doesNotMatch(strings[key], /Markdown|Obsidian|YAML|\[\[|\bvault\b|\.md\b|\.trash|UTF-8|AI Memory/i, `${locale.name}.${key}`)
    }
    assert.match(strings.formatDetails, /Markdown/)
    assert.match(strings.searchTagHint, /#/)
    checked++
  }
  assert.equal(checked, 20)
  const enVault = (await import('../../src/locales/en-US/vault.js')).default
  assert.ok(enVault.railLabel.length <= 8, `en-US vault.railLabel must fit rail without ellipsis (got "${enVault.railLabel}")`)
  assert.equal(enVault.tabName, enVault.railLabel, 'en-US rail and page title must match')
  assert.equal(enVault.teamVault, enVault.railLabel, 'en-US rail and sidebar header must match')
  const enFileTree = (await import('../../src/locales/en-US/fileTree.js')).default
  for (const key of ['aiAccessVaultTitle', 'aiAccessVaultBlocked', 'aiAccessVaultMaybe', 'aiAccessVaultManualNote', 'aiAccessVaultOpen']) {
    assert.ok(enFileTree[key], `en-US/fileTree.${key}`)
    assert.doesNotMatch(enFileTree[key], /Knowledge Base/i, `en-US/fileTree.${key} must use Library instead of Knowledge Base`)
    assert.match(enFileTree[key], /library/i, `en-US/fileTree.${key} must name Library`)
  }
  const vaultHome = readFileSync(new URL('../../src/components/vault/VaultHome.vue', import.meta.url), 'utf8')
  assert.match(vaultHome, /:title="displayPath\(n\.path\)"/)
  const vaultMeta = readFileSync(new URL('../../src/utils/vaultMetadata.js', import.meta.url), 'utf8')
  assert.match(vaultMeta, /'\.cm-line':\s*\{\s*minHeight:/)
  const workspace = readFileSync(new URL('../../src/components/vault/VaultWorkspace.vue', import.meta.url), 'utf8')
  assert.match(workspace, /v-if="!isSystemTeamRules\(row\)"/)
  assert.match(workspace, /data-vault-system-rules/)
  assert.match(workspace, /displaySnippet\(hit\.snippet\)/)
  assert.match(workspace, /displaySnippet\(b\.context\)/)
  assert.match(workspace, /vault-search-hint/)
  const rootBubble = readFileSync(new URL('../../src/components/AgentMessage/RootBubble.vue', import.meta.url), 'utf8')
  assert.match(rootBubble, /displayVaultSource\(source\)/)
  const starterModal = readFileSync(new URL('../../src/components/vault/VaultStarterTemplatesModal.vue', import.meta.url), 'utf8')
  assert.match(starterModal, /displayPath\(activeState\.path\)/)
  const locationSetting = readFileSync(new URL('../../src/components/settings/VaultLocationSetting.vue', import.meta.url), 'utf8')
  assert.match(locationSetting, /class="vault-setting-path"/)
})

test('system Team rules folder is distinguished, blocked from rename, and snippets hide raw syntax', () => {
  assert.equal(isSystemTeamRulesRow({ dir: true, path: 'AI Memory', name: 'AI Memory' }), true)
  assert.equal(isSystemTeamRulesRow({ dir: true, path: '团队规矩', name: '团队规矩' }), false)
  assert.equal(isSystemTeamRulesRow({ dir: true, path: 'Notes/AI Memory', name: 'AI Memory' }), false)
  assert.equal(isSystemTeamRulesRow({ dir: false, path: 'AI Memory', name: 'AI Memory' }), false)
  assert.equal(vaultErrorText({ data: { error: 'system_folder' } }, (k) => k), 'vault.errSystemFolder')
  assert.equal(vaultDisplaySnippet('参见 [[AI Memory/合同审查口径]] 与 [[AI Memory/规范|审核规范]]', t), '参见 团队规矩/合同审查口径 与 审核规范')
  assert.equal(vaultDisplaySnippet('--- tags: [合同] --- # 标题', t), '# 标题')
  assert.equal(
    vaultDisplaySnippet('…ew: checked --- # 保密协议审查要点 审查保密期限与违约金上限时，同时参照 [[AI Memory/合同审查口径]]。', t),
    '# 保密协议审查要点 审查保密期限与违约金上限时，同时参照 团队规矩/合同审查口径。',
  )
  assert.equal(vaultDisplaySnippet('…ew: checked # 保密协议审查要点', t), '# 保密协议审查要点')
  assert.equal(vaultDisplaySnippet('…awd-category: guide awd-review: checked # 保密协议审查要点', t), '# 保密协议审查要点')
  assert.equal(vaultDisplaySnippet('…checked --- # 标题', t), '# 标题')
  assert.equal(vaultDisplaySnippet('--- tags: [合同] source: "a.docx"…', t), '')
  assert.equal(vaultDisplaySnippet('tags: [合同]\nsource: "a.docx"\n# 标题', t), '# 标题')
  assert.equal(vaultDisplaySnippet('---', t), '')
  // Normal body "Name: content" / "名称：内容" must NOT be deleted
  assert.equal(vaultDisplaySnippet('名称：内容', t), '名称：内容')
  assert.equal(vaultDisplaySnippet('赔偿上限：不超过合同总价的 100%。', t), '赔偿上限：不超过合同总价的 100%。')
  assert.equal(vaultDisplaySnippet('甲方: 某公司，乙方: 另一公司', t), '甲方: 某公司，乙方: 另一公司')
  assert.equal(vaultDisplaySnippet('Note: liability cap is 100%.', t), 'Note: liability cap is 100%.')
  assert.equal(vaultDisplaySnippet('…note: review liability cap carefully', t), '…note: review liability cap carefully')
})
