// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2237: every docx save goes through the executor client; one taken from the Final view is corrected there.
import test from 'node:test'
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import * as client from '../../src/composables/libreofficeExecutorClient.js'
const create = client.createLibreOfficeExecutor || client.default
const docx = async (settings) => { const z = new JSZip(); z.file('word/document.xml', '<w:document/>'); z.file('word/settings.xml', settings); return z.generateAsync({ type: 'uint8array' }) }

function worker(reply) {
  const sent = []
  const port = { postMessage(m) { sent.push(m.params); Promise.resolve(reply(m.params)).then((result) => port.onmessage({ data: { cmd: 'result', reqId: m.reqId, result } })) } }
  const executor = create({}); executor.connect(port)
  return { sent, run: (p) => executor.executeCommand('export_document', p) }
}

test('a docx saved from Final reaches the caller without the hidden-revisions setting', async () => {
  const bytes = await docx('<w:settings><w:revisionView w:insDel="0" w:formatting="0"/></w:settings>')
  const w = worker(() => ({ success: true, bytes, size: bytes.length, revisionsHiddenInSettings: true }))
  const r = await w.run({ name: 'a.docx' })
  assert.equal(await (await JSZip.loadAsync(r.bytes)).file('word/settings.xml').async('string'), '<w:settings></w:settings>')
  assert.equal(r.size, r.bytes.length)
  assert.equal(w.sent.length, 1)
})

test('bytes it cannot correct are saved again with the changes shown', async () => {
  const good = new Uint8Array([7])
  const w = worker((p) => (p.showChanges ? { success: true, bytes: good } : { success: true, bytes: new Uint8Array([1, 2]), revisionsHiddenInSettings: true }))
  assert.equal((await w.run({ name: 'a.docx' })).bytes, good)
  assert.deepEqual(w.sent.map((p) => !!p.showChanges), [false, true])
})

test('every other save passes through untouched', async () => {
  const bytes = await docx('<w:settings><w:revisionView w:insDel="0"/></w:settings>')
  const w = worker(() => ({ success: true, bytes }))
  assert.equal((await w.run({ name: 'a.docx' })).bytes, bytes)
})
