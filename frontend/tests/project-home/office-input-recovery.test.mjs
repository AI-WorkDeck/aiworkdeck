// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { localContentUrl } from '../../src/utils/localContentProtocol.js'
import { withInputPresence, createInputRecorder, updateInputRecovery } from '../../src/utils/officeInputRecovery.js'
import { pageUrl } from '../../../shared/page-url.mjs'

function fixture() {
  let state = {}, errors = 0
  const write = async operation => { state = updateInputRecovery(state, operation) }
  const recorder = createInputRecorder({ write, fileName: 'Synthetic.xlsx', onFailure: () => errors++ })
  return { recorder, records: () => Object.values(state.entries || {}), errors: () => errors }
}
test('confirmed Unicode and observed location survive storage without normalization', async () => {
  const f = fixture()
  f.recorder.event({ kind: 'text', text: '原文𠮷🙂', location: { sheet: '甲', cell: 'B7' } })
  f.recorder.event({ kind: 'text', text: '\n第二行' })
  await f.recorder.settled()
  assert.equal(f.records()[0].text, '原文𠮷🙂\n第二行')
  assert.equal(f.records()[0].cell, 'B7')
  assert.equal(f.records()[0].sheet, '甲')
})
test('only publication covering submitted input clears it, not pending cell export', async () => {
  const f = fixture()
  f.recorder.event({ kind: 'text', text: '未提交' })
  const pending = f.recorder.snapshot()
  f.recorder.saved(pending, 'pending')
  await f.recorder.settled()
  assert.equal(f.records().length, 1)
  f.recorder.event({ kind: 'submit' })
  const snapshot = f.recorder.snapshot()
  f.recorder.event({ kind: 'text', text: '下一格' })
  f.recorder.saved(snapshot, 'ok')
  await f.recorder.settled()
  assert.deepEqual(f.records().map(x => x.text), ['下一格'])
})
test('Escape deletes only current entry and rejects a late old write', async () => {
  const f = fixture()
  f.recorder.event({ kind: 'text', text: '上格' }); f.recorder.event({ kind: 'submit' })
  f.recorder.event({ kind: 'text', text: '放弃' }); f.recorder.event({ kind: 'discard' })
  await f.recorder.settled()
  assert.deepEqual(f.records().map(x => x.text), ['上格'])
  const input = f.records()[0]
  const dismissed = updateInputRecovery({}, { action: 'discard', ...input })
  assert.deepEqual(Object.values(updateInputRecovery(dismissed, { action: 'write', input }).entries), [])
})
test('failed storage never throws into input or save and subsequent writes retry', async () => {
  let calls = 0
  const r = createInputRecorder({ fileName: 'file', write: async () => { calls++; throw Error('full') } })
  assert.doesNotThrow(() => r.event({ kind: 'text', text: '原文' }))
  await r.settled()
  assert.doesNotThrow(() => r.saved(r.snapshot(), 'ok'))
  await r.settled()
  assert.equal(calls, 2)
})
test('equal revision cannot replace text; completion cannot clear newer input', () => {
  const input = { sessionId: 's', entryId: 'e', revision: 2, text: '新' }
  let state = updateInputRecovery({}, { action: 'write', input })
  state = updateInputRecovery(state, { action: 'write', input: { ...input, text: '迟到' } })
  state = updateInputRecovery(state, { action: 'complete', sessionId: 's', revision: 1 })
  assert.equal(Object.values(state.entries)[0].text, '新')
})

test('input in flight or refused by the engine survives unrelated successful saves', async () => {
  const f = fixture()
  f.recorder.event({ kind: 'text', text: '原文𠮷🙂', id: 'input-one', pending: true })
  assert.equal(f.recorder.snapshot(), 0)
  f.recorder.event({ kind: 'failed', id: 'input-one' })
  f.recorder.saved(f.recorder.snapshot(), 'ok')
  await f.recorder.settled()
  assert.equal(f.records()[0].text, '原文𠮷🙂')
})

test('web input stays in browser storage and loopback input rejects a changed account', async () => {
  const body = readFileSync(new URL('../../src/services/officeInputRecovery.js', import.meta.url), 'utf8')
    .replace(/^import .*$/gm, '').replace('export function officeInputStore', 'function officeInputStore') + '\nreturn officeInputStore'
  let actor = 3, sent = 0, scope
  const make = download => new Function('pageUrl', 'getFileBytesUrl', 'getCurrentUser', 'getAuthHeaders', 'localContentUrl', 'requestContent', 'browserInputStore', 'withInputPresence', 'getLocalIdentityStatus', body)(
    pageUrl, () => download, () => ({ id: actor }), () => ({}), localContentUrl,
    async () => { sent++; return { status: 200, bytes: new TextEncoder().encode('{"data":[]}') } },
    value => { scope = value; return { list: async () => [], write: async () => {} } }, withInputPresence, async () => { throw Error('unused') })
  const remote = make('https://synthetic.example/api/files/7/download')(9, { id: 7, uid: 'stable' })
  await remote.write({ action: 'write', input: { text: '原文' } })
  assert.equal(sent, 0); assert.deepEqual(JSON.parse(scope), ['https://synthetic.example', '3', '9', 'stable'])
  globalThis.location = { href: 'https://office.example/#/pages/project-overview/project-overview?id=9' }
  try {
    const sameOrigin = make('/api/files/7/download')(9, { id: 7, uid: 'stable' })
    await sameOrigin.write({ action: 'write', input: { text: '原文' } })
    assert.deepEqual(await sameOrigin.list(), [])
    assert.equal(sent, 0); assert.deepEqual(JSON.parse(scope), ['https://office.example', '3', '9', 'stable'])
  } finally { delete globalThis.location }
  const local = make('http://127.0.0.1:5269/api/files/7/download')(9, { id: 7, uid: 'stable' })
  await local.list(); assert.equal(sent, 1)
  actor = 4
  await assert.rejects(local.write({ action: 'write' }), /IDENTITY_CHANGED/)
  assert.equal(sent, 1)
})

test('one failed input does not keep 37 later successfully saved entries', async () => {
  const f = fixture()
  f.recorder.event({ kind: 'text', text: '失败原文', id: 1, pending: true })
  f.recorder.event({ kind: 'failed', id: 1 }); f.recorder.event({ kind: 'submit' })
  for (let i = 2; i < 39; i++) {
    f.recorder.event({ kind: 'text', text: '已保存' + i, id: i, pending: true })
    f.recorder.event({ kind: 'applied', id: i }); f.recorder.event({ kind: 'submit' })
    f.recorder.saved(f.recorder.snapshot(), 'ok')
  }
  await f.recorder.settled()
  assert.deepEqual(f.records().map(record => record.text), ['失败原文'])
})


test('a live background window keeps its input protected after its heartbeat expires', async () => {
  const held = new Set(), writes = []
  const locks = { query: async () => ({ held: [...held].map(name => ({ name })) }),
    request: async (name, _, callback) => { held.add(name); try { return await callback({ name }) } finally { held.delete(name) } } }
  const raw = { list: async () => [{ sessionId: 'one', active: false, text: 'still open' }], write: async op => writes.push(op) }
  const owner = withInputPresence(raw, 'same-file', locks), other = withInputPresence(raw, 'same-file', locks)
  await owner.write({ action: 'lease', sessionId: 'one', until: Date.now() + 30000 })
  assert.equal((await other.list())[0].active, true, 'lock outlives the persisted heartbeat')
  await assert.rejects(other.write({ action: 'discard', sessionId: 'one' }), /INPUT_RECOVERY_ACTIVE/)
  assert.equal(writes.length, 1)
  await owner.write({ action: 'lease', sessionId: 'one', until: 0 })
  await other.write({ action: 'discard', sessionId: 'one' })
  assert.equal(writes.at(-1).action, 'discard')
})

// The real module against a fake local backend: same revision rules, keyed by the actor header.
function desktop({ user = null, identity = { localMode: true, needsSelection: false, userId: 1 }, origin = 'http://127.0.0.1:5269' } = {}) {
  const body = readFileSync(new URL('../../src/services/officeInputRecovery.js', import.meta.url), 'utf8')
    .replace(/^import .*$/gm, '').replace('export function officeInputStore', 'function officeInputStore') + '\nreturn officeInputStore'
  const world = { user, identity, origin, disk: {}, requests: [] }
  const send = async ({ method, headers, bytes }) => {
    world.requests.push(headers['X-AWD-Actor-Id'])
    if (headers['X-AWD-Actor-Id'] !== String(world.identity.userId)) return { status: 409 }
    const key = headers['X-AWD-Actor-Id'] + ':' + headers['X-AWD-File-Uid']
    if (method === 'POST') world.disk[key] = updateInputRecovery(world.disk[key], JSON.parse(new TextDecoder().decode(bytes)))
    const data = method === 'GET' ? Object.values(world.disk[key]?.entries || {}) : true
    return { status: 200, bytes: new TextEncoder().encode(JSON.stringify({ data })) }
  }
  const store = new Function('pageUrl', 'getFileBytesUrl', 'getCurrentUser', 'getAuthHeaders', 'localContentUrl', 'requestContent', 'browserInputStore', 'withInputPresence', 'getLocalIdentityStatus', body)(
    pageUrl, () => world.origin + '/api/files/7/download', () => world.user, () => ({}), localContentUrl, send,
    () => ({ list: async () => [], write: async () => {} }), store => store, async () => world.identity)
  return { world, open: metadata => store(9, { id: 7, uid: 'stable' }, metadata) }
}
const typed = { action: 'write', input: { sessionId: 's', entryId: 'e', revision: 1, text: '第四格' } }

test('desktop without sign-in: empty list, write, read back after reopening, discard', async () => {
  const app = desktop()
  assert.deepEqual(await app.open().list(), [])
  await app.open({ actorId: '1', uid: 'stable' }).write(typed)
  assert.deepEqual((await app.open().list()).map(x => x.text), ['第四格'])
  await app.open().write({ action: 'discard', sessionId: 's', entryId: 'e', revision: 1 })
  assert.deepEqual(await app.open().list(), [])
  assert.deepEqual([...new Set(app.world.requests)], ['1'])
})

test('desktop without sign-in follows the backend-selected local user, not a fixed id', async () => {
  const app = desktop({ identity: { localMode: true, userId: 2 } })
  await app.open().write(typed)
  assert.deepEqual(app.world.requests, ['2'])
})

test('signed-in account reads and writes under its own id', async () => {
  const app = desktop({ user: { id: 1 } })
  await app.open().write(typed)
  assert.equal((await app.open().list()).length, 1)
})

test('no identity is borrowed when the backend is not a local desktop or has none selected', async () => {
  for (const identity of [{ localMode: false }, { localMode: true, needsSelection: true, userId: null }]) {
    const app = desktop({ identity })
    await assert.rejects(app.open().list(), /IDENTITY_REQUIRED/)
    assert.equal(app.world.requests.length, 0)
  }
})

test('account and sign-in switches never carry a store across identities', async () => {
  const signedIn = desktop({ user: { id: 1 } }), a = signedIn.open()
  await a.write(typed)
  signedIn.world.user = { id: 2 }
  await assert.rejects(a.list(), /IDENTITY_CHANGED/)
  signedIn.world.user = null
  await assert.rejects(a.list(), /IDENTITY_CHANGED/)

  const app = desktop(), local = app.open()
  await local.write(typed)
  app.world.user = { id: 2 }
  await assert.rejects(local.list(), /IDENTITY_CHANGED/)
  await assert.rejects(local.write(typed), /IDENTITY_CHANGED/)
  app.world.user = { id: 1 } // the same local user, cached by a settings page
  assert.equal((await local.list()).length, 1)
  app.world.origin = 'https://cloud.example' // a server account that happens to share the number
  await assert.rejects(local.list(), /IDENTITY_CHANGED/)

  const switched = desktop(), before = switched.open()
  await before.write(typed)
  switched.world.identity = { localMode: true, userId: 2 }
  await assert.rejects(before.list(), /UNAVAILABLE/)
  assert.deepEqual(await switched.open().list(), [])
})
