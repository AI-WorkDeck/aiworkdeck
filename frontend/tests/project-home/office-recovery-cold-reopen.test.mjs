// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2891: a restored tab mounted before its uid never asked for the unsaved input.
// The component is really mounted (real watchers), over the real input store service.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRenderer, h, nextTick, reactive } from '@vue/runtime-core'
import { pageUrl } from '../../../shared/page-url.mjs'
import { localContentUrl } from '../../src/utils/localContentProtocol.js'
import { restore } from '../../src/pages/project-overview/tabSnapshot.js'

const read = path => readFileSync(new URL(path, import.meta.url), 'utf8')
const sfc = read('../../src/components/OfficeRecoveryBar.vue')
const script = sfc.slice(sfc.indexOf('<script>') + 8, sfc.indexOf('</script>'))
  .replace(/^import .*$/gm, '').replace('export default {', 'return {')
const service = read('../../src/services/officeInputRecovery.js')
  .replace(/^import .*$/gm, '').replace('export function officeInputStore', 'function officeInputStore') + '\nreturn officeInputStore'

const { createApp } = createRenderer({
  createElement: () => ({}), createText: () => ({}), createComment: () => ({}), insert() {}, remove() {},
  patchProp() {}, setText() {}, setElementText() {}, parentNode: () => null, nextSibling: () => null,
})
const deferred = () => { let resolve; const promise = new Promise(r => { resolve = r }); return { promise, resolve } }
const settle = async () => { for (let i = 0; i < 5; i++) { await new Promise(r => setTimeout(r)); await nextTick() } }
const texts = bar => bar.inputRecords.map(record => record.text)

// Desktop without sign-in; records are keyed by the file uid the request names.
function mount(file, { status, hold, active = false } = {}) {
  const disk = { 'uid-a': 'A 未存的第四格', 'uid-b': 'B 的输入' }, requests = []
  const send = async ({ headers }) => {
    requests.push([headers['X-AWD-File-Uid'], headers['X-AWD-Actor-Id']])
    await hold?.(headers['X-AWD-File-Uid'])
    const data = [{ sessionId: 's', entryId: 'e', revision: 1, text: disk[headers['X-AWD-File-Uid']], active }]
    return { status: 200, bytes: new TextEncoder().encode(JSON.stringify({ data })) }
  }
  const officeInputStore = new Function('pageUrl', 'getFileBytesUrl', 'getCurrentUser', 'getAuthHeaders', 'localContentUrl', 'requestContent', 'browserInputStore', 'withInputPresence', 'getLocalIdentityStatus', service)(
    pageUrl, id => `http://127.0.0.1:5269/api/files/${id}/download`, () => null, () => ({}), localContentUrl, send,
    () => { throw Error('unused') }, store => store, async () => ({ localMode: true, userId: 1 }))
  const answer = async (projectId, fileId) => ({ data: { original: null, currentSha256: 'now', fileUid: fileId === 185 ? 'uid-a' : 'uid-b' } })
  globalThis.uni = { $on() {}, $off() {} }
  const options = new Function('officeInputStore', 'getRetainedOfficeOriginal', 'listOfficeRecoveryDrafts', script)(
    officeInputStore, status || answer, async () => ({ data: [] }))
  const props = reactive({ file, projectId: 107, active: true, canWrite: true })
  const Bar = { ...options, render: () => null }
  let bar
  const app = createApp({ render: () => h(Bar, { ...props, ref: el => { if (el) bar = el } }) })
  app.mount({})
  return { bar, props, requests, unmount: () => app.unmount() }
}

test('uid added in place to the mounted placeholder loads the unsaved input', async () => {
  const tab = reactive({ id: 185, name: 'case-ledger.xlsx' })
  const stalled = deferred() // the original status has not answered yet, so only the watcher can act
  const { bar, requests, unmount } = mount(tab, { status: () => stalled.promise })
  await settle()
  assert.deepEqual(requests, [])
  Object.assign(tab, { uid: 'uid-a' }, { id: 185 }) // what openFile does
  await settle()
  assert.deepEqual(texts(bar), ['A 未存的第四格'])
  assert.deepEqual(requests, [['uid-a', '1']])
  unmount()
})

test('a tab that never gets a uid uses the one reported for the retained original', async () => {
  const { bar, requests, unmount } = mount(reactive({ id: 185 }))
  await settle()
  assert.deepEqual(texts(bar), ['A 未存的第四格'])
  assert.deepEqual(requests, [['uid-a', '1']])
  assert.equal(bar.error, '')
  unmount()
})

test('a late answer for the previous file never reaches the next one', async () => {
  const first = deferred()
  const { bar, props, requests, unmount } = mount(reactive({ id: 185 }), { status: (_, fileId) => fileId === 185
    ? first.promise : Promise.resolve({ data: { original: null, fileUid: 'uid-b' } }) })
  await settle()
  props.file = reactive({ id: 186, uid: 'uid-b' })
  await settle()
  first.resolve({ data: { original: null, fileUid: 'uid-a' } })
  await settle()
  assert.deepEqual(texts(bar), ['B 的输入'])
  assert.ok(requests.every(([uid]) => uid === 'uid-b'))
  unmount()
})

test('a stale fallback call leaves the next file polling', async t => {
  const timers = new Set(), realSet = globalThis.setTimeout, realClear = globalThis.clearTimeout
  t.mock.method(globalThis, 'setTimeout', (fn, ms, ...args) => {
    if (ms !== 31000) return realSet(fn, ms, ...args)
    const timer = { fn }
    timers.add(timer)
    return timer
  })
  t.mock.method(globalThis, 'clearTimeout', timer => { if (!timers.delete(timer)) realClear(timer) })
  const slow = deferred() // A's input list answers only after B is on screen and polling
  const { bar, props, requests, unmount } = mount(reactive({ id: 185, uid: 'uid-a' }), {
    active: true, hold: uid => uid === 'uid-a' ? slow.promise : null,
  })
  await settle()
  props.file = reactive({ id: 186 })
  await settle()
  assert.equal(timers.size, 1)
  slow.resolve()
  await settle()
  assert.equal(timers.size, 1)
  const [timer] = timers
  timers.delete(timer)
  requests.length = 0
  await timer.fn()
  await settle()
  assert.deepEqual(requests, [['uid-b', '1']])
  assert.deepEqual(texts(bar), ['B 的输入'])
  unmount()
})

test('a restored tab carries the uid from the file index', () => {
  const restored = restore({ v: 1, left: [{ id: 185, name: 'case-ledger.xlsx' }], right: [], activeLeft: 185 }, {
    fileExists: () => true, resolveFile: () => ({ id: 185, name: 'case-ledger.xlsx', uid: 'uid-a' }),
  })
  assert.equal(restored.leftFiles[0].uid, 'uid-a')
})
