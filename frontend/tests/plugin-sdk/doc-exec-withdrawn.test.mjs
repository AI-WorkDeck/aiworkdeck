// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2793: undo and reject from a plugin panel run with __agent (silent in the editor), so PluginPane reports them itself.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { withdrawsChanges } from '../../src/utils/aiChangesWithdrawn.js'
import { PLUGIN_DOC_ACTIONS } from '../../src/config/pluginDocActions.js'

const source = readFileSync(new URL('../../src/components/PluginPane.vue', import.meta.url), 'utf8')
const body = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>'))
  .replace(/^\s*import[\s\S]*?from\s*'[^']*'\s*$/gm, '').replace(/export\s+default/, 'return')

function harness({ projectId = 5, openProjectId = null, permissions = ['editor'], result = { success: true }, onRun } = {}) {
  const withdrawn = [], sent = []
  const options = new Function('uni', 'window', 'getAppLanguage', 'PLUGIN_DOC_ACTIONS', 'withdrawsChanges', 'announceAiChangesWithdrawn', body)(
    { $on() {}, $off() {}, $emit() {} }, { addEventListener() {}, removeEventListener() {} }, () => 'en-US',
    PLUGIN_DOC_ACTIONS, withdrawsChanges, id => withdrawn.push(id))
  const vm = { ...options.data(), projectId, openProjectId, pluginId: 'p', permissions, $refs: {}, $emit() {} }
  for (const [key, fn] of Object.entries(options.methods)) vm[key] = fn.bind(vm)
  for (const [key, fn] of Object.entries(options.computed)) Object.defineProperty(vm, key, { get: fn.bind(vm) })
  vm.getActiveEditor = () => ({ fileId: 9, executor: async (action, params) => { sent.push([action, params]); onRun?.(vm); return result } })
  return { vm, withdrawn, sent, run: (action, params) => vm.handleCall('doc.exec', { action, params }) }
}

test('undo and reject from a plugin report once, for the matter they ran in, and still run as __agent', async () => {
  for (const [action, params] of [['undo', undefined], ['resolve_revision', { index: 0, action: 'reject' }], ['resolve_all_revisions', { action: 'reject' }],
    ['undo', { __agent: true }]]) {
    const h = harness({ onRun: vm => { vm.projectId = 6 } })
    assert.equal((await h.run(action, params)).ok, true)
    assert.equal(h.sent[0][1].__agent, true)
    assert.deepEqual(h.withdrawn, [5], action)
  }
  const globalView = harness({ projectId: null, openProjectId: 8 })
  await globalView.run('undo')
  assert.deepEqual(globalView.withdrawn, [8])
})

test('accept, redo, ordinary edits, nothing undone and refused calls report nothing', async () => {
  const h = harness()
  for (const [action, params] of [['resolve_all_revisions', { action: 'accept' }], ['redo', {}], ['find_replace', {}], ['sheet_write_cells', {}]]) await h.run(action, params)
  assert.equal(h.sent.length, 4)
  const nothing = harness({ result: { success: false, undone: 0, message: 'nothing to undo' } })
  await nothing.run('undo'); await nothing.run('resolve_all_revisions', { action: 'reject' })
  const denied = harness({ permissions: [] })
  assert.equal((await denied.run('undo')).ok, false)
  assert.deepEqual([h.withdrawn, nothing.withdrawn, denied.withdrawn], [[], [], []])
})
