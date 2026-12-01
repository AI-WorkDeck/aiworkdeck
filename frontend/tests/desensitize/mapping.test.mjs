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
  { token: '[[公司名称1_0123456789ab]]', value: '深圳华晟科技有限公司', type: 'COMPANY', variants: [], legacy: [] },
  { token: '[[自定义2_0123456789ab]]', value: '华晟公司', type: 'CUSTOM', variants: [], legacy: [] },
  { token: '[[手机号3_0123456789ab]]', value: '13800001111', type: 'PHONE', variants: [], legacy: [] },
]

test('mapping tab asks only whether a mapping exists until a password is given', async () => {
  const calls = []
  const { state } = pane({ getSensitiveMapping: async payload => { calls.push(payload); return { exists: true, name: 'm.awd-recovery' } } })
  state.selectFile({ id: 7, name: 'a.docx', filePath: 'a.docx' })
  state.chooseOperation('mapping')
  await new Promise(resolve => setTimeout(resolve, 0))
  assert.equal(JSON.stringify(calls.slice(-1)), JSON.stringify([{ fileId: 7, password: '' }]))
  assert.equal(state.mappingExists, true)
  assert.equal(state.mappingOpenDisabled, true, 'needs a password')
})

test('add, merge and password change are server operations; originals are never edited client-side', async () => {
  const saves = []
  const { state } = pane({
    getSensitiveMapping: async () => ({ exists: true, entries: entries() }),
    saveSensitiveMapping: async payload => { saves.push(JSON.parse(JSON.stringify(payload))); return { exists: true, entries: entries() } },
  })
  state.operation = 'mapping'; state.fileId = 7; state.mappingExists = true; state.password = 'pw'
  await state.openMapping()
  assert.equal(state.mappingEntries.length, 3)
  assert.doesNotMatch(sfc, /v-model="(?:item\.)?entry\.value"/, 'no editable original')
  state.mappingNewTerm = ' 李四 '; await state.addMappingTerm()
  assert.deepEqual(saves[0], { fileId: 7, password: 'pw', add: ['李四'] })
  assert.equal(state.mappingNewTerm, '')
  state.mappingNewTerm = '华晟公司'; await state.addMappingTerm()
  assert.match(state.error, /deMappingDuplicate/)
  assert.equal(saves.length, 1)
  state.toggleMappingSelection('[[公司名称1_0123456789ab]]'); state.toggleMappingSelection('[[自定义2_0123456789ab]]')
  await state.mergeSelectedMapping()
  assert.deepEqual(saves[1], { fileId: 7, password: 'pw', merge: [{ keep: '[[公司名称1_0123456789ab]]', absorb: ['[[自定义2_0123456789ab]]'] }] })
  state.mappingNewPassword = 'pw2'; await state.changeMappingPassword()
  assert.deepEqual(saves[2], { fileId: 7, password: 'pw', newPassword: 'pw2' })
  assert.equal(state.password, 'pw2')
})

test('reset needs a second click and no password', async () => {
  const saves = []
  const { state } = pane({ saveSensitiveMapping: async payload => { saves.push(JSON.parse(JSON.stringify(payload))); return { exists: false, reset: true } } })
  state.operation = 'mapping'; state.fileId = 7; state.mappingExists = true
  await state.resetMapping()
  assert.equal(saves.length, 0); assert.equal(state.mappingResetArmed, true)
  await state.resetMapping()
  assert.deepEqual(saves, [{ fileId: 7, reset: true }])
  assert.equal(state.mappingExists, false)
})

test('with a project mapping, preview and generation carry the mapping password in every mode', async () => {
  const payloads = []
  const { state } = pane({ previewSensitiveFile: async payload => { payloads.push(JSON.parse(JSON.stringify(payload))); return { text: '', counts: {} } } })
  state.selectFile({ id: 1, name: 'a.pdf', filePath: 'a.pdf' })
  state.selectedStrategies = ['COMPANY']; state.password = 'pw'
  await state.handlePreview()
  assert.equal(payloads[0].password, undefined, 'no mapping, no password')
  state.mappingExists = true
  await state.handlePreview()
  assert.equal(payloads[1].mode, 'MASK')
  assert.equal(payloads[1].password, 'pw')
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

test('host broker: only the desensitize plugin may use the mapping; read needs file_read, save file_write; payload sanitised', async () => {
  const seen = []
  const api = {
    getSensitiveMapping: async payload => { seen.push(['get', payload]); return { exists: false } },
    saveSensitiveMapping: async payload => { seen.push(['save', payload]); return { exists: true, entries: [] } },
  }
  const make = (permissions, id = 'desensitize') => createPluginBusinessServices({ api, projectId: () => 1, permissions: () => permissions, isCurrent: () => true,
    listFiles: async () => [{ id: 7, name: 'a.docx' }], openFile: () => {}, pluginId: () => id })
  const other = make(['file_read', 'file_write'], 'some-other-plugin')
  await assert.rejects(other.request('sensitive', 'mapping', { fileId: 7, password: 'pw' }), /desensitize/)
  await assert.rejects(other.request('sensitive', 'saveMapping', { fileId: 7, password: 'pw', add: ['x'] }), /desensitize/)
  assert.equal(seen.length, 0)
  const reader = make(['file_read'])
  await reader.request('sensitive', 'mapping', { fileId: 7, password: 'pw' })
  await assert.rejects(reader.request('sensitive', 'saveMapping', { fileId: 7, password: 'pw', add: [] }), /file_write/)
  const writer = make(['file_read', 'file_write'])
  await writer.request('sensitive', 'saveMapping', { fileId: 7, password: 'pw', add: ['李四', 3], merge: [{ keep: 'k', absorb: ['a', {}], extra: 1 }], newPassword: 'n', entries: [{ value: 'x' }] })
  assert.deepEqual(seen[1], ['save', { fileId: 7, password: 'pw', add: ['李四'], merge: [{ keep: 'k', absorb: ['a'] }], newPassword: 'n' }])
  await writer.request('sensitive', 'saveMapping', { fileId: 7, reset: true, password: 'ignored' })
  assert.deepEqual(seen[2], ['save', { fileId: 7, reset: true }])
  await assert.rejects(writer.request('sensitive', 'mapping', { fileId: 99, password: 'pw' }), /not found/i)
})

test('panel source keeps the mapping list out of AI paths and tokenised', () => {
  assert.doesNotMatch(sfc, /mapping[^\n]*(aiChat|sendToAi|conversation)/i)
  for (const key of ['deMappingTab', 'deMappingMerge', 'deUnresolvedTitle', 'deProjectMappingNotice']) assert.match(sfc, new RegExp(`panels\\.${key}`))
})
