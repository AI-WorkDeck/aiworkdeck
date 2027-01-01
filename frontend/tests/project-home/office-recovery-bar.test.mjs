// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { localContentUrl } from '../../src/utils/localContentProtocol.js'
import { withInputPresence } from '../../src/utils/officeInputRecovery.js'
import { pageUrl } from '../../../shared/page-url.mjs'

const source = readFileSync(new URL('../../src/components/OfficeRecoveryBar.vue', import.meta.url), 'utf8')
const body = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>'))
  .replace(/^import .*$/gm, '').replace('export default {', 'return {')
const deferred = () => { let resolve; const promise = new Promise(r => { resolve = r }); return { promise, resolve } }
const draft = { id: 'draft-one', sourceSha256: 'source', savedAt: '2026-12-27T00:00:00Z',
  context: { documentSession: 'session', actorId: 3, fileUid: 'stable' } }
function vm({ status = async () => ({ data: { original: { keptAt: '2026-12-27T00:00:00Z' }, currentSha256: 'source', fileUid: 'stable' } }),
  inputStore = { list: async () => [], write: async () => {} }, openStore = () => inputStore,
  drafts = async () => ({ data: [draft] }), bytes = async () => Uint8Array.of(1, 2, 3) } = {}) {
  const options = new Function('officeInputStore', 'getRetainedOfficeOriginal', 'listOfficeRecoveryDrafts', 'readOfficeRecoveryDraft', body)(openStore, status, drafts, bytes)
  const events = [], instance = { ...options.data(), projectId: 9, file: { id: 7, uid: 'stable', name: 'contract.docx' },
    active: true, canWrite: true, $emit: (...args) => events.push(args), $t: key => key }
  for (const [key, method] of Object.entries(options.methods)) instance[key] = method.bind(instance)
  return { instance, events }
}

test('kept originals and pending drafts stay visible after reopening the file', async () => {
  const { instance } = vm()
  await instance.refresh()
  assert.notEqual(instance.original, null)
  assert.equal(instance.drafts[0].id, draft.id)
  assert.equal(instance.currentSha256, 'source')
})

test('an ordinary contract opens without an error when the web page and its API share an origin', async () => {
  const store = readFileSync(new URL('../../src/services/officeInputRecovery.js', import.meta.url), 'utf8')
    .replace(/^import .*$/gm, '').replace('export function officeInputStore', 'function officeInputStore') + '\nreturn officeInputStore'
  let scope
  const openStore = new Function('pageUrl', 'getFileBytesUrl', 'getCurrentUser', 'localContentUrl', 'browserInputStore', 'withInputPresence', store)(
    pageUrl, id => `/api/files/${id}/download`, () => ({ id: 3 }), localContentUrl,
    value => { scope = value; return { list: async () => [], write: async () => {} } }, withInputPresence)
  globalThis.location = { href: 'https://office.example/#/pages/project-overview/project-overview?id=9' }
  try {
    const { instance } = vm({ openStore, drafts: async () => ({ data: [] }),
      status: async () => ({ data: { original: null, currentSha256: 'source', fileUid: 'stable' } }) })
    await instance.refresh()
    assert.equal(instance.error, '')
    assert.deepEqual(JSON.parse(scope), ['https://office.example', '3', '9', 'stable'])
  } finally { delete globalThis.location }
})

test('restoring is one explicit click and delegates to the shared editor save barrier', async () => {
  const { instance, events } = vm()
  await instance.refresh()
  instance.restore()
  assert.deepEqual(events, [['restore', { projectId: 9, fileId: 7 }]])
})

test('a late response cannot expose the previous file recovery entries in the next file', async () => {
  const wait = deferred(), { instance } = vm({ status: () => wait.promise })
  const refreshing = instance.refresh()
  instance.file = { id: 8, uid: 'other' }
  wait.resolve({ data: { original: { keptAt: 'old' }, currentSha256: 'old', fileUid: 'stable' } })
  await refreshing
  assert.equal(instance.original, null)
  assert.deepEqual(instance.drafts, [])
})

test('resume checks the source digest and passes exact draft bytes without an upload', async () => {
  const { instance, events } = vm()
  await instance.refresh()
  assert.equal(await instance.resume(draft), true)
  assert.deepEqual(events[0][0], 'resume')
  assert.deepEqual([...events[0][1].bytes], [1, 2, 3])
  instance.currentSha256 = 'newer-source'
  assert.equal(await instance.resume(draft), false)
  assert.equal(events.length, 1)
})

test('recovered text shows only this file, copy keeps it, explicit dismissal removes it', async t => {
  const record = { sessionId: 'old', entryId: 'entry', revision: 2, text: '原文𠮷🙂', fileName: 'contract.docx' }
  const operations = [], copied = []
  const descriptor = Object.getOwnPropertyDescriptor(globalThis, 'navigator')
  Object.defineProperty(globalThis, 'navigator', { configurable: true, value: { clipboard: { writeText: async text => copied.push(text) } } })
  t.after(() => { if (descriptor) Object.defineProperty(globalThis, 'navigator', descriptor); else delete globalThis.navigator })
  const { instance } = vm({ inputStore: { list: async () => [record], write: async op => operations.push(op) } })
  await instance.refresh()
  assert.deepEqual(instance.inputRecords, [record])
  await instance.copyInput(record)
  assert.deepEqual(copied, [record.text]); assert.equal(instance.inputRecords.length, 1); assert.equal(operations.length, 0)
  await instance.dismissInput(record)
  assert.equal(instance.inputRecords.length, 0); assert.equal(operations[0].action, 'discard')
})
test('a late local input list cannot cross into another file', async () => {
  const pending = deferred()
  const { instance } = vm({ inputStore: { list: () => pending.promise } })
  const refreshing = instance.refresh()
  instance.file = { id: 8, uid: 'other' }
  pending.resolve([{ text: 'private previous file' }])
  await refreshing
  assert.deepEqual(instance.inputRecords, [])
})


test('an older server without recovery endpoints shows no error banner', async () => {
  const { instance } = vm({ status: async () => { throw { statusCode: 404 } } })
  await instance.refresh()
  assert.equal(instance.error, '')
})

test('another active window input is visible but cannot be dismissed', async () => {
  let writes = 0
  const record = { active: true, sessionId: 'other', entryId: 'typing', text: 'still typing' }
  const { instance } = vm({ inputStore: { list: async () => [record], write: async () => { writes++ } } })
  await instance.refresh(); await instance.dismissInput(record)
  assert.equal(writes, 0); assert.deepEqual(instance.inputRecords, [record])
})

// dev-board#2891: --bg-secondary / --border-color are defined nowhere, so dark mode drew light text on the light fallback.
test('the recovery bar styles use the app theme tokens', () => {
  const style = source.slice(source.indexOf('<style'))
  assert.doesNotMatch(style, /--bg-secondary|--border-color/)
  for (const token of ['--awd-surface', '--awd-text', '--awd-border']) assert.ok(style.includes(`var(${token},`), token)
})
