// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test, { afterEach } from 'node:test'
import assert from 'node:assert/strict'
import { insertSampleContract, wordDocumentIsBlank } from './sampleContract.js'

function word({ text = '', pictures = 0, tables = 0, mode = 'TrackAll' } = {}) {
  const log = []
  const document = {
    load() {},
    body: {
      text, load() {}, inlinePictures: { items: Array(pictures).fill({}), load() {} }, tables: { items: Array(tables).fill({}), load() {} },
      insertFileFromBase64: (data, where) => log.push(['insert', where, atob(data), mode]),
    },
    get changeTrackingMode() { return mode },
    set changeTrackingMode(value) { mode = value; log.push(['mode', value]) },
  }
  globalThis.Office = { context: { host: 'Word' }, HostType: { Word: 'Word', Excel: 'Excel', PowerPoint: 'PowerPoint' } }
  globalThis.Word = { run: fn => fn({ document, sync: async () => {} }) }
  globalThis.fetch = async (url) => { log.push(['fetch', url]); return { ok: true, arrayBuffer: async () => new TextEncoder().encode('docx').buffer } }
  return log
}
const realFetch = globalThis.fetch
afterEach(() => { delete globalThis.Office; delete globalThis.Word; globalThis.fetch = realFetch })

test('blank means no text, no picture and no table', async () => {
  word({ text: ' \n' }); assert.equal(await wordDocumentIsBlank(), true)
  word({ text: 'a' }); assert.equal(await wordDocumentIsBlank(), false)
  word({ pictures: 1 }); assert.equal(await wordDocumentIsBlank(), false)
  word({ tables: 1 }); assert.equal(await wordDocumentIsBlank(), false)
})

test('outside Microsoft Word, or when Word refuses, the answer is unknown', async () => {
  assert.equal(await wordDocumentIsBlank(), null)
  word(); globalThis.Word.run = async () => { throw new Error('busy') }
  assert.equal(await wordDocumentIsBlank(), null)
})

test('the sample goes in untracked, and tracking is put back', async () => {
  const log = word({ mode: 'TrackAll' })
  await insertSampleContract(true)
  assert.deepEqual(log, [['fetch', './sample-contract-zh.docx'], ['mode', 'Off'], ['insert', 'Start', 'docx', 'Off'], ['mode', 'TrackAll']])
})

test('a document with content is never touched', async () => {
  const log = word({ text: 'client text' })
  await assert.rejects(insertSampleContract(false))
  assert.deepEqual(log, [])
})
