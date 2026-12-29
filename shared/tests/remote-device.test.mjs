// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 远程访问的浏览器一侧（dev-board#1918）。固定数据与电脑一侧（RemoteDeviceProofTest）共用一份。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import {
  bytesToBase64, createMemoryDeviceKeyStore, decodeCanonicalBase64, detectDeviceKeySupport, deviceKeyId, deviceKeyRecordId,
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
      if (action === 'WB_PAIR_START') return { pairingId, desktopNonce: bytesToBase64(desktopNonce), expiresAt: 1 }
      return { state: 'PENDING' }
    },
    code: (reveal) => pairingCode({ deviceId, publicKey: raw(reveal.publicKey, 32), clientNonce: raw(reveal.clientNonce, 32), name: reveal.name, pairingId, desktopNonce })
  }
}

test('pairing commits before it reveals, and both sides reach the same number', async () => {
  const key = await getOrCreateDeviceKey(createMemoryDeviceKeyStore(), 'a')
  const pc = computer('desk-1')
  const { code } = await startPairing({ key, deviceId: 'desk-1', name: 'Test Browser', call: pc.call })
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
    const browser = await startPairing({ key: mine, deviceId: 'desk-1', name: 'Test Browser', call: toBrowser.call })
    await startPairing({ key: theirs, deviceId: 'desk-1', name: 'Test Browser', call: real.call })
    if (await real.code(real.seen[1][1]) === browser.code) same++
  }
  assert.ok(same < 2, `${same} of 20 numbers matched`)
})

test('a malformed first answer stops pairing before anything is revealed', async () => {
  const key = await getOrCreateDeviceKey(createMemoryDeviceKeyStore(), 'a')
  const seen = []
  await assert.rejects(startPairing({ key, deviceId: 'd', name: 'n', call: async (a) => { seen.push(a); return { pairingId: 'x', desktopNonce: 'y' } } }))
  assert.deepEqual(seen, ['WB_PAIR_START'])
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
