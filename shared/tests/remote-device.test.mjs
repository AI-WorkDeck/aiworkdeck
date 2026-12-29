// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 远程访问的浏览器一侧（dev-board#1918）。固定数据与电脑一侧（RemoteDeviceProofTest）共用一份。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import {
  bytesToBase64, cleanDeviceName, createMemoryDeviceKeyStore, decodeCanonicalBase64, detectDeviceKeySupport, deviceKeyId, deviceKeyRecordId,
  encodeFields, getOrCreateDeviceKey, pairingCode, pairingCommitment, pairingMessage, requestMessage, signRequest, startPairing
} from '../remote-device.mjs'

const vectors = JSON.parse(readFileSync(new URL('../remote-device-vectors.json', import.meta.url), 'utf8'))
const hex = (b) => Buffer.from(b).toString('hex')
const raw = (s, n) => decodeCanonicalBase64(s, n)
const pkcs8 = Buffer.from('302e020100300506032b657004220420' + vectors.seedHex, 'hex')
const fixedKey = {
  publicKey: vectors.publicKey,
  privateKey: await crypto.subtle.importKey('pkcs8', pkcs8, { name: 'Ed25519' }, false, ['sign'])
}

test('fixed data: key id, commitment, signed bytes, signature and check number', async () => {
  assert.equal(await deviceKeyId(raw(vectors.publicKey, 32)), vectors.keyId)
  for (const v of vectors.pairings) {
    const given = { deviceId: v.deviceId, publicKey: raw(vectors.publicKey, 32), clientNonce: raw(v.clientNonce, 32), name: v.name }
    const commitment = await pairingCommitment(given)
    assert.equal(bytesToBase64(commitment), v.commitment)
    const message = pairingMessage({ deviceId: v.deviceId, pairingId: v.pairingId, commitment, desktopNonce: raw(v.desktopNonce, 32) })
    assert.equal(hex(message), v.messageHex)
    assert.equal(Buffer.from(await crypto.subtle.sign('Ed25519', fixedKey.privateKey, message)).toString('base64'), v.sig)
    assert.equal(await pairingCode({ ...given, pairingId: v.pairingId, desktopNonce: raw(v.desktopNonce, 32) }), v.code)
  }
  for (const v of vectors.requests) {
    const nonce = raw(v.params.nonce, 16)
    assert.equal(hex(await requestMessage({ deviceId: v.deviceId, action: v.action, body: v.params.body, ts: v.params.ts, nonce })), v.messageHex)
    assert.deepEqual(await signRequest({ key: fixedKey, deviceId: v.deviceId, action: v.action, body: v.params.body, ts: v.params.ts, nonce }), v.params)
  }
})

/** 照规格做的电脑一侧，只为核对浏览器发出的东西。 */
function computer(deviceId) {
  const desktopNonce = crypto.getRandomValues(new Uint8Array(32))
  const pairingId = 'ab'.repeat(16)
  const seen = []
  return {
    seen,
    async call(action, params) {
      seen.push([action, params])
      if (action === 'WB_PAIR_START') return { pairingId, desktopNonce: bytesToBase64(desktopNonce), expiresAt: Date.now() + 60_000 }
      return { state: 'PENDING' }
    },
    code: (reveal) => pairingCode({ deviceId, publicKey: raw(reveal.publicKey, 32), clientNonce: raw(reveal.clientNonce, 32), name: reveal.name, pairingId, desktopNonce })
  }
}

test('pairing commits before it reveals, and both sides reach the same number', async () => {
  const key = await getOrCreateDeviceKey(createMemoryDeviceKeyStore(), 'a')
  const pc = computer('desk-1')
  const { code } = await startPairing({ store: createMemoryDeviceKeyStore(), key, deviceId: 'desk-1', name: 'Test Browser', call: pc.call })
  assert.deepEqual(pc.seen.map(([a]) => a), ['WB_PAIR_START', 'WB_PAIR_REVEAL'])
  assert.deepEqual(Object.keys(pc.seen[0][1]), ['commitment'])
  assert.match(code, /^\d{6}$/)
  assert.equal(await pc.code(pc.seen[1][1]), code)
})

test('a relay that swaps in its own key ends with a different number', async () => {
  const mine = await getOrCreateDeviceKey(createMemoryDeviceKeyStore(), 'mine')
  const theirs = await getOrCreateDeviceKey(createMemoryDeviceKeyStore(), 'theirs')
  let same = 0
  for (let i = 0; i < 20; i++) {
    const toBrowser = computer('desk-1')
    const real = computer('desk-1')
    const browser = await startPairing({ store: createMemoryDeviceKeyStore(), key: mine, deviceId: 'desk-1', name: 'Test Browser', call: toBrowser.call })
    await startPairing({ store: createMemoryDeviceKeyStore(), key: theirs, deviceId: 'desk-1', name: 'Test Browser', call: real.call })
    if (await real.code(real.seen[1][1]) === browser.code) same++
  }
  assert.ok(same < 2, `${same} of 20 numbers matched`)
})

test('a malformed first answer stops pairing before anything is revealed', async () => {
  const key = await getOrCreateDeviceKey(createMemoryDeviceKeyStore(), 'a')
  const seen = []
  await assert.rejects(startPairing({ store: createMemoryDeviceKeyStore(), key, deviceId: 'd', name: 'n', call: async (a) => { seen.push(a); return { pairingId: 'x', desktopNonce: 'y' } } }))
  assert.deepEqual(seen, ['WB_PAIR_START'])
})

test('five tries in ten minutes for the whole browser; the sixth sends nothing', async () => {
  const store = createMemoryDeviceKeyStore()
  const key = await getOrCreateDeviceKey(store, 'a')
  let sent = 0
  const start = (now, deviceId = 'desk-1') => {
    const pc = computer(deviceId)
    return startPairing({ store, key, deviceId, name: 'n', now, call: (...a) => { sent++; return pc.call(...a) } })
  }
  const t = Date.now()
  await assert.rejects(startPairing({ store, key, deviceId: 'd', name: 'n', now: t, call: async () => { throw new Error('offline') } }))
  for (let i = 1; i < 5; i++) assert.match((await start(t + i, `desk-${i}`)).code, /^\d{6}$/)
  assert.equal(sent, 8)
  assert.deepEqual(await start(t + 5), { limited: true, retryAt: t + 600_000 })
  assert.deepEqual(await start(t - 1000), { limited: true, retryAt: t + 600_000 }, 'turning the clock back does not help')
  assert.equal(sent, 8)
  assert.ok((await start(t + 600_000)).code)
  assert.ok((await start(t + 600_000)).limited)
})

test('without a place to count, nothing is sent', async () => {
  const key = await getOrCreateDeviceKey(createMemoryDeviceKeyStore(), 'a')
  const store = { update: async () => { throw new Error('storage is full') } }
  await assert.rejects(startPairing({ store, key, deviceId: 'd', name: 'n', call: () => assert.fail('sent') }), /storage is full/)
})

test('the number is shown until the earlier of the two times, and never without one', async () => {
  const key = await getOrCreateDeviceKey(createMemoryDeviceKeyStore(), 'a')
  const until = async (expiresAt) => {
    const pc = computer('d')
    const call = async (a, p) => ({ ...await pc.call(a, p), expiresAt })
    return (await startPairing({ store: createMemoryDeviceKeyStore(), key, deviceId: 'd', name: 'n', now: 1000, call })).expiresAt
  }
  assert.equal(await until(5000), 5000)
  assert.equal(await until(9e15), 601_000)
  for (const odd of [undefined, null, '5000', Infinity]) await assert.rejects(until(odd))
})

test('a name is sent without broken characters and never cut inside an emoji', async () => {
  assert.equal(cleanDeviceName('a\ud83db\ude00'), 'ab')
  assert.equal(cleanDeviceName('x'.repeat(63) + '😀y'), 'x'.repeat(63))
  assert.equal(cleanDeviceName('x'.repeat(62) + '😀y'), 'x'.repeat(62) + '😀')
  assert.equal(cleanDeviceName(undefined), '')
  const key = await getOrCreateDeviceKey(createMemoryDeviceKeyStore(), 'a')
  const pc = computer('d')
  const { code } = await startPairing({ store: createMemoryDeviceKeyStore(), key, deviceId: 'd', name: 'Phone \ud83d' + 'x'.repeat(100), call: pc.call })
  const sent = pc.seen[1][1]
  assert.equal(sent.name, 'Phone ' + 'x'.repeat(58))
  assert.equal(await pc.code(sent), code)
})

test('the private key cannot be read out, one per account and computer; a lost race adopts the winner', async () => {
  const store = createMemoryDeviceKeyStore()
  const key = await getOrCreateDeviceKey(store, deviceKeyRecordId('acc', 'desk'))
  assert.equal(key.privateKey.extractable, false)
  await assert.rejects(crypto.subtle.exportKey('pkcs8', key.privateKey))
  assert.equal(await getOrCreateDeviceKey(store, deviceKeyRecordId('acc', 'desk')), key)
  assert.notEqual(await getOrCreateDeviceKey(store, deviceKeyRecordId('other', 'desk')), key)
  let first = true
  const racing = { get: async (id) => { if (first) { first = false; return undefined } return store.get(id) }, add: store.add }
  assert.equal(await getOrCreateDeviceKey(racing, deviceKeyRecordId('acc', 'desk')), key)
})

test('an old browser is reported, never given a weaker way in', async () => {
  assert.equal(await detectDeviceKeySupport({ isSecureContext: true, crypto, indexedDB: {} }), true)
  assert.equal(await detectDeviceKeySupport({ isSecureContext: false, crypto, indexedDB: {} }), false)
  assert.equal(await detectDeviceKeySupport({ isSecureContext: true, crypto }), false)
  assert.equal(await detectDeviceKeySupport({ isSecureContext: true, indexedDB: {}, crypto: { subtle: { generateKey: async () => { throw new Error('NotSupportedError') } } } }), false)
})

test('one spelling per value, and field boundaries count', () => {
  assert.equal(raw('AB==', 1), null)
  assert.equal(raw(' AA==', 1), null)
  assert.equal(raw('AA', 1), null)
  assert.deepEqual([...raw('AA==', 1)], [0])
  assert.notEqual(hex(encodeFields('ab', 'c')), hex(encodeFields('a', 'bc')))
})
