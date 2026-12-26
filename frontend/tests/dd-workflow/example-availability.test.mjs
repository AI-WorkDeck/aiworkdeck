// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2820: reference images are not offered on the international platform channel. The checklist response says so;
// both entries disappear and neither handler sends anything. A response without the field (older server) changes nothing.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createEditor, detail } from './editor-harness.mjs'

const SOURCE = readFileSync(new URL('../../src/components/DdRequestEditor.vue', import.meta.url), 'utf8')

async function editor(extra) {
  const calls = []
  const { vm } = createEditor({
    api: { getDdRequestDetails: async () => ({ ...detail(), ...extra }) },
    services: { generateDdExample: async id => { calls.push(id); return { id, status: 'SUCCEEDED' } }, waitForDdJob: async () => ({}) },
  })
  await vm.fetchData()
  return { vm, calls }
}

test('not offered: no entry, and neither handler sends a request', async () => {
  const { vm, calls } = await editor({ referenceImagesAvailable: false })
  assert.equal(vm.editable, true)
  assert.equal(vm.canGenerateExamples, false)
  await vm.generateExample(); await vm.generateMissingExamples()
  assert.deepEqual(calls, [])
  assert.equal(vm.error, ''); assert.equal(vm.exampleBatch, null)
})

test('offered, or an older server without the field: entries work as before', async () => {
  for (const extra of [{ referenceImagesAvailable: true }, {}]) {
    const { vm, calls } = await editor(extra)
    assert.equal(vm.canGenerateExamples, true)
    await vm.generateExample()
    assert.deepEqual(calls, [5])
  }
})

test('both buttons follow the switch; the section stays only for an example that already exists', () => {
  for (const handler of ['generateMissingExamples', 'generateExample']) {
    const buttons = SOURCE.match(new RegExp(`<button [^>]*@tap="${handler}"`, 'g'))
    assert.equal(buttons.length, 1, handler)
    assert.match(buttons[0], /v-if="canGenerateExamples"/, handler)
  }
  assert.match(SOURCE, /v-if="!selectedIsCategory && \(referenceImagesAvailable \|\| selected\.exampleFileId\)"/)
})
