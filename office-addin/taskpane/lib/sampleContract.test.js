// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test, { afterEach } from 'node:test'
import assert from 'node:assert/strict'
import { insertSampleContract, isFirstUse, runSample, wordDocumentIsBlank } from './sampleContract.js'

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

test('only the workspace of the add-in itself, without conversations, means a new user', async () => {
  const asked = []
  const list = items => async (options) => { asked.push(options); return items }
  assert.equal(await isFirstUse(true, list([])), true)
  assert.equal(await isFirstUse(true, list([{}])), false)
  assert.deepEqual(asked, [{ strict: true }, { strict: true }])
  // A matter of the user is never asked, and a list that did not load is not an empty one
  assert.equal(await isFirstUse(false, list([])), null)
  assert.equal(asked.length, 2)
  assert.equal(await isFirstUse(true, async () => { throw new Error('offline') }), null)
})

test('a conversation list that did not load says so when asked to', async () => {
  const { fetchConversations } = await import('./api.js')
  const settings = { serverUrl: 'http://127.0.0.1:1', token: 'x' }
  globalThis.fetch = async () => ({ ok: false, status: 500, headers: new Headers() })
  assert.deepEqual(await fetchConversations(settings, 1), [])
  await assert.rejects(fetchConversations(settings, 1, { strict: true }))
})

test('a matter picked while the sample goes in never gets the request', async () => {
  const run = async (before, after) => {
    const log = []
    let selected = before
    await runSample(() => selected, async () => { log.push('insert'); selected = after }, async () => { log.push('send') })
    return log
  }
  assert.deepEqual(await run('17', '17'), ['insert', 'send'])
  assert.deepEqual(await run('17', ''), ['insert'])
  assert.deepEqual(await run('17', '18'), ['insert'])
  assert.deepEqual(await run('', ''), [])
  await assert.rejects(runSample(() => '17', async () => { throw new Error('not blank') }, async () => assert.fail('sent')))
})
