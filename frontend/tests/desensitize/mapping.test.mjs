// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

// dev-board#1897: project mapping list in the de-identification panel, restore via the project
// mapping, and the unresolved-placeholder report.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'
import { createPluginBusinessServices } from '../../src/utils/pluginBusinessServices.js'

const sfc = readFileSync(new URL('../../src/components/DesensitizePane.vue', import.meta.url), 'utf8')
const script = sfc.slice(sfc.indexOf('<script>') + 8, sfc.indexOf('</script>'))
  .replace(/^import .*$/m, '').replace('export default', 'const component =') + '\ncomponent'
function pane(api = {}) {
  const events = []
  const component = vm.runInNewContext(script, { getSensitiveRecovery: async () => ({ recoveryKit: '', name: '' }), ...api, URL, Blob, setTimeout })
  const state = { ...component.data(), projectId: 1, prepareFile: async () => false, $t: (x, p) => p ? x + JSON.stringify(p) : x, $emit: (...args) => events.push(args), $nextTick: async () => {} }
  for (const [key, fn] of Object.entries(component.methods)) state[key] = fn.bind(state)
  for (const [key, fn] of Object.entries(component.computed)) Object.defineProperty(state, key, { get: fn.bind(state) })
  return { state, events }
}

const entries = () => [
  { token: '[[公司1_0123456789ab]]', value: '深圳华晟科技有限公司', type: 'COMPANY', aliases: [], mergedTokens: [] },
  { token: '[[自定义2_0123456789ab]]', value: '华晟公司', type: 'CUSTOM', aliases: ['华晟'], mergedTokens: [] },
  { token: '[[电话3_0123456789ab]]', value: '13800001111', type: 'PHONE', aliases: [], mergedTokens: [] },
]

test('mapping tab asks only whether a mapping exists until a password is given', async () => {
  const calls = []
  const { state } = pane({ getSensitiveMapping: async payload => { calls.push(payload); return { exists: true, name: 'm.awd-recovery' } } })
  state.selectFile({ id: 7, name: 'a.docx', filePath: 'a.docx' })
  state.chooseOperation('mapping')
  await new Promise(resolve => setTimeout(resolve, 0))
  assert.equal(JSON.stringify(calls), JSON.stringify([{ fileId: 7, password: '' }]))
  assert.equal(state.mappingExists, true)
  assert.equal(state.mappingOpenDisabled, true, 'needs a password')
})

test('open, merge, add and save send whole entries; merged tokens and aliases are kept', async () => {
  let saved
  const { state } = pane({
    getSensitiveMapping: async () => ({ exists: true, entries: entries() }),
    saveSensitiveMapping: async payload => { saved = payload; return { exists: true, entries: payload.entries.map(e => ({ ...e, token: e.token || '[[自定义4_0123456789ab]]' })) } },
  })
  state.operation = 'mapping'; state.fileId = 7; state.mappingExists = true; state.password = 'pw'
  await state.openMapping()
  assert.equal(state.mappingEntries.length, 3)
  const [full, short] = state.mappingEntries
  state.toggleMappingSelection(full.key); state.toggleMappingSelection(short.key)
  state.mergeSelectedMapping()
  assert.equal(state.mappingEntries.length, 2)
  assert.deepEqual(Array.from(full.entry.aliases), ['华晟公司', '华晟'])
  assert.deepEqual(Array.from(full.entry.mergedTokens), ['[[自定义2_0123456789ab]]'])
  state.mappingNewTerm = ' 李四 '; state.addMappingTerm()
  state.mappingNewTerm = '华晟'; state.addMappingTerm()
  assert.match(state.error, /deMappingDuplicate/)
  assert.equal(state.mappingEntries.length, 3)
  await state.saveMapping()
  assert.equal(saved.password, 'pw')
  assert.equal(saved.fileId, 7)
  assert.deepEqual(saved.entries.map(e => e.value), ['深圳华晟科技有限公司', '13800001111', '李四'])
  assert.equal(saved.entries[2].token, '')
  assert.equal(state.mappingDirty, false)
  assert.equal(state.mappingNotice, 'panels.deMappingSaved')
})

test('leaving the mapping tab drops originals and the password from memory', async () => {
  const { state } = pane({ getSensitiveMapping: async () => ({ exists: true, entries: entries() }) })
  state.operation = 'mapping'; state.fileId = 7; state.mappingExists = true; state.password = 'pw'
  await state.openMapping()
  state.chooseOperation('redact')
  assert.equal(state.mappingEntries, null)
  assert.equal(state.password, '')
})

test('a counterparty copy without its own kit restores through the project mapping and lists leftovers', async () => {
  let payload
  const { state } = pane({
    getSensitiveRecovery: async () => ({ recoveryKit: '', name: '', projectMapping: true }),
    restoreSensitiveFile: async value => { payload = value; return { file: { id: 9 }, counts: { RESTORED: 3 },
      unresolved: [{ placeholder: '[[公司1X_0123456789ab]]', reason: 'damaged', location: '正文', count: 1 }] } },
  })
  state.operation = 'restore'
  state.selectFile({ id: 8, name: 'returned.docx', filePath: 'returned.docx' })
  await new Promise(resolve => setTimeout(resolve, 0))
  assert.equal(state.projectMapping, true)
  state.password = 'pw'
  assert.equal(state.restoreDisabled, false)
  await state.handleRestore()
  assert.equal(payload.recoveryKit, '')
  assert.equal(state.unresolvedItems.length, 1)
  assert.equal(state.unresolvedReasonKey('damaged'), 'panels.deUnresolvedDamaged')
  assert.equal(state.unresolvedReasonKey('other'), 'panels.deUnresolvedUnknown')
})

test('host broker: reading the mapping needs file_read only, saving needs file_write, entries are sanitised', async () => {
  const seen = []
  const api = {
    getSensitiveMapping: async payload => { seen.push(['get', payload]); return { exists: false } },
    saveSensitiveMapping: async payload => { seen.push(['save', payload]); return { exists: true, entries: [] } },
  }
  const make = permissions => createPluginBusinessServices({ api, projectId: () => 1, permissions: () => permissions, isCurrent: () => true,
    listFiles: async () => [{ id: 7, name: 'a.docx' }], openFile: () => {} })
  const reader = make(['file_read'])
  await reader.request('sensitive', 'mapping', { fileId: 7, password: 'pw' })
  await assert.rejects(reader.request('sensitive', 'saveMapping', { fileId: 7, password: 'pw', entries: [] }), /file_write/)
  const writer = make(['file_read', 'file_write'])
  await writer.request('sensitive', 'saveMapping', { fileId: 7, password: 'pw', entries: [{ value: '李四', extra: 'x', aliases: ['a', 3] }] })
  assert.deepEqual(seen[1], ['save', { fileId: 7, password: 'pw', entries: [{ token: '', value: '李四', type: 'CUSTOM', aliases: ['a'], mergedTokens: [] }] }])
  await assert.rejects(writer.request('sensitive', 'mapping', { fileId: 99, password: 'pw' }), /not found/i)
})

test('panel source keeps the mapping list out of AI paths and tokenised', () => {
  assert.doesNotMatch(sfc, /mapping[^\n]*(aiChat|sendToAi|conversation)/i)
  for (const key of ['deMappingTab', 'deMappingMerge', 'deUnresolvedTitle', 'deProjectMappingNotice']) assert.match(sfc, new RegExp(`panels\\.${key}`))
})
