// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#3186: a command's deadline starts when it is posted to the engine. The host's own preparation of a Word file
// (holdFields) and the wait behind another file's preparation in the same relay are not the engine's time.
import { test, mock } from 'node:test'
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { createRelayExecutor } from '../../src/composables/zetaOfficeRelay.js'
import '../../src/utils/docxFieldText.js' // the relay loads it on first use; a slow disk must not use up the turns waited below

// How many turns preparing a file takes depends on the machine, so wait for the event itself (setTimeout is mocked, Date is not).
async function until(done) {
  const end = Date.now() + 20000
  while (!done() && Date.now() < end) await new Promise(r => setImmediate(r))
}

const W = 'http://schemas.openxmlformats.org/wordprocessingml/2006/main'
async function docx() {
  const zip = new JSZip()
  zip.file('[Content_Types].xml', '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"/>')
  zip.file('word/document.xml', `<w:document xmlns:w="${W}"><w:body><w:p><w:r><w:t>Text</w:t></w:r></w:p></w:body></w:document>`)
  return zip.generateAsync({ type: 'uint8array' })
}

test('the time spent preparing a file and queued behind it does not count against the budget', async () => {
  const bytes = await docx()
  const posted = []
  const executor = createRelayExecutor({ subscribe: () => () => {}, send: msg => { posted.push(msg.action) } })
  mock.timers.enable({ apis: ['setTimeout'] })
  try {
    const settled = []
    const issued = []
    executor.executeCommand('load_document', { bytes, name: 'a.docx' }, { timeoutMs: 1000, onIssued: () => issued.push('load') }).then(r => settled.push(['load', r.code]))
    executor.executeCommand('get_doc_kind', {}, { timeoutMs: 1000, onIssued: () => issued.push('kind') }).then(r => settled.push(['kind', r.code]))
    // both commands are issued to the relay; the file is still being prepared (holdFields), the second waits behind it
    await until(() => issued.length === 2)
    assert.deepEqual(issued, ['load', 'kind'])
    assert.deepEqual(posted, [], 'still being prepared')
    mock.timers.tick(5000) // far past both budgets while the host prepares the file
    await new Promise(r => setImmediate(r))
    assert.deepEqual(settled, [], 'nothing timed out before it was posted')
    await until(() => posted.length === 2)
    assert.deepEqual(posted, ['load_document', 'get_doc_kind'], 'posted in order')
    mock.timers.tick(999)
    await new Promise(r => setImmediate(r))
    assert.deepEqual(settled, [])
    mock.timers.tick(1)
    await new Promise(r => setImmediate(r))
    assert.deepEqual(settled.sort(), [['kind', 'EDITOR_RESULT_TIMEOUT'], ['load', 'EDITOR_RESULT_TIMEOUT']])
  } finally { mock.timers.reset(); executor.dispose() }
})

test('a command posted at once still times out on its own budget', async () => {
  const executor = createRelayExecutor({ subscribe: () => () => {}, send: () => {} })
  mock.timers.enable({ apis: ['setTimeout'] })
  try {
    let result = null
    executor.executeCommand('get_doc_kind', {}, { timeoutMs: 1000 }).then(r => { result = r })
    mock.timers.tick(999)
    await Promise.resolve()
    assert.equal(result, null)
    mock.timers.tick(1)
    await new Promise(r => setImmediate(r))
    assert.equal(result?.code, 'EDITOR_RESULT_TIMEOUT')
  } finally { mock.timers.reset(); executor.dispose() }
})
