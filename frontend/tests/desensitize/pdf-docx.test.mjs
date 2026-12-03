// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

// dev-board#1897 follow-up: a PDF can opt into "convert to DOCX (restorable)"; black boxes stay the
// default on every PDF selection and the document mode for other files is untouched.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'

const sfc = readFileSync(new URL('../../src/components/DesensitizePane.vue', import.meta.url), 'utf8')
const script = sfc.slice(sfc.indexOf('<script>') + 8, sfc.indexOf('</script>'))
  .replace(/^import .*$/m, '').replace('export default', 'const component =') + '\ncomponent'
function pane(api = {}) {
  const component = vm.runInNewContext(script, { getSensitiveRecovery: async () => ({ recoveryKit: '' }), ...api, URL, Blob, setTimeout })
  const state = { ...component.data(), projectId: 1, prepareFile: async () => false, $t: x => x, $emit: () => {} }
  for (const [key, fn] of Object.entries(component.methods)) state[key] = fn.bind(state)
  for (const [key, fn] of Object.entries(component.computed)) Object.defineProperty(state, key, { get: fn.bind(state) })
  return state
}

test('PDF defaults to black boxes; choosing DOCX sends TOKEN; the next PDF starts on black boxes again', async () => {
  const payloads = []
  const state = pane({ previewSensitiveFile: async payload => { payloads.push(payload); return { text: '', counts: {} } } })
  state.selectFile({ id: 1, name: 'scan-text.pdf', filePath: 'scan-text.pdf' })
  assert.equal(state.effectiveMode, 'MASK')
  state.selectedStrategies = ['COMPANY']
  await state.handlePreview()
  assert.equal(payloads[0].mode, 'MASK')
  state.setMode('TOKEN')
  assert.equal(state.effectiveMode, 'TOKEN')
  assert.equal(state.mode, 'TOKEN', 'document mode unchanged')
  await state.handlePreview()
  assert.equal(payloads[1].mode, 'TOKEN')
  assert.equal(state.generateDisabled, true, 'restorable PDF needs a password')
  state.selectFile({ id: 2, name: 'other.PDF', filePath: 'other.PDF' })
  assert.equal(state.effectiveMode, 'MASK')
})

test('choosing black boxes on a PDF does not change the mode used for Word files', () => {
  const state = pane()
  state.selectFile({ id: 1, name: 'a.pdf', filePath: 'a.pdf' })
  state.setMode('MASK')
  state.selectFile({ id: 2, name: 'b.docx', filePath: 'b.docx' })
  assert.equal(state.effectiveMode, 'TOKEN')
})

test('PDF mode labels and notices are tokenised', () => {
  for (const key of ['dePdfDocxMode', 'dePdfMaskMode', 'dePdfDocxNotice', 'dePdfNotice']) assert.match(sfc, new RegExp(`panels\\.${key}`))
})
