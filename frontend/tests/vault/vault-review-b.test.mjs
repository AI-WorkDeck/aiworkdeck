// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// #1879 second review (b-1, b-2), frontend side.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const read = (rel) => readFileSync(new URL(rel, import.meta.url), 'utf8')
// 与 tests/version-history/versionReloadPool.test.mjs 同法：剥掉 import 后取出纯函数真跑
const actions = read('../../src/pages/project-overview/agentClientActions.js')
const fnSrc = actions.match(/export function versionEditorInstances[\s\S]*?\n}\n/)[0].replace('export ', '')
// eslint-disable-next-line no-new-func
const versionEditorInstances = new Function(`${fnSrc}; return versionEditorInstances`)()

test('b-1: a version restore never touches the vault editor (no project file id)', () => {
  const project = { file: { id: 12, name: 'memo.md' } }
  const office = { file: { id: 7, name: 'a.docx' } }
  const vault = { file: { id: null, name: 'Notes/A.md' }, _vault: { path: 'Notes/A.md' } }
  const got = versionEditorInstances({ 'left:7': office }, { left: project, vault })
  assert.deepEqual(got, [office, project])
  assert.match(actions, /const instances = \(\) => versionEditorInstances\(this\._libreRefs, this\._plainTextRefs\)/)
})

test('b-1: the vault editor is still flushed on project switch / logout / quit', () => {
  const flush = read('../../src/pages/project-overview/flushDirtyEditors.js')
  assert.doesNotMatch(flush, /_vault/, 'save paths keep including the vault editor')
})

test('b-2: live changes refresh the "vault too large" flag', () => {
  const ws = read('../../src/components/vault/VaultWorkspace.vue')
  assert.match(ws, /async refreshTree\(\) \{[\s\S]*?this\.info = await getVaultInfo\(false\)/)
})
