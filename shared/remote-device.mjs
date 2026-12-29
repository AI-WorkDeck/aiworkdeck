// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later AND MIT
//
// Remote workbench: how a browser proves to the computer which device it is (dev-board#1918).
// Rules and wire format: docs/superpowers/specs/2026-12-29-remote-device-protocol.md
// The computer's side is backend/.../service/mobile/RemoteDeviceProof.java; both are checked against
// shared/remote-device-vectors.json. No dependencies: runs in a browser and in Node 20+.
//
// Ported from Orca (https://github.com/stablyai/orca, commit a4bea46f4157784d25643d6ab25132f5b726e325):
//   web-device-key.ts        -> detectDeviceKeySupport, getOrCreateDeviceKey
//   web-device-key-store.ts  -> createIndexedDbDeviceKeyStore, createMemoryDeviceKeyStore
//   device-key-proof.ts      -> decodeCanonicalBase64
// Changes: JavaScript instead of TypeScript; the key that lives only in page memory and the stored
// pairing code are left out (a browser without these keys is told to update); one key per computer;
// the message format, the commitment and the comparison code are ours.
//
// MIT License
//
// Copyright (c) 2026 Lovecast Inc.
//
// Permission is hereby granted, free of charge, to any person obtaining a copy
// of this software and associated documentation files (the "Software"), to deal
// in the Software without restriction, including without limitation the rights
// to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
// copies of the Software, and to permit persons to whom the Software is
// furnished to do so, subject to the following conditions:
//
// The above copyright notice and this permission notice shall be included in all
// copies or substantial portions of the Software.
//
// THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
// IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
// FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
// AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
// LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
// OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
// SOFTWARE.

const DOMAIN = 'awd-remote-device/v1'
const ED25519 = { name: 'Ed25519' }
const encoder = new TextEncoder()

export const REQUEST_WINDOW_MS = 120_000
export const MAX_BODY_CHARS = 64 * 1024
export const MAX_NAME_CHARS = 64
export const PAIRING_WINDOW_MS = 10 * 60_000
export const MAX_PAIRINGS_PER_WINDOW = 5

// ---------------------------------------------------------------- bytes

/** Every field as 4-byte big-endian length + bytes, so no two field lists share an encoding. Strings are UTF-8. */
export function encodeFields(...fields) {
  const parts = fields.map((f) => (typeof f === 'string' ? encoder.encode(f) : f))
  const out = new Uint8Array(parts.reduce((n, p) => n + 4 + p.length, 0))
  const view = new DataView(out.buffer)
  let at = 0
  for (const p of parts) {
    view.setUint32(at, p.length)
    out.set(p, at + 4)
    at += 4 + p.length
  }
  return out
}

export function bytesToBase64(bytes) {
  let binary = ''
  for (const byte of bytes) binary += String.fromCharCode(byte)
  return btoa(binary)
}

/** Standard padded base64 of exactly byteLength bytes in its only valid spelling, or null. */
export function decodeCanonicalBase64(value, byteLength) {
  if (typeof value !== 'string' || value.length === 0 || value.length > 256) return null
  try {
    const binary = atob(value)
    if (binary.length !== byteLength || btoa(binary) !== value) return null
    return Uint8Array.from(binary, (c) => c.charCodeAt(0))
  } catch {
    return null
  }
}

async function sha256(bytes) {
  return new Uint8Array(await crypto.subtle.digest('SHA-256', bytes))
}

const hex = (bytes) => Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('')

// ---------------------------------------------------------------- what is hashed and signed

export async function deviceKeyId(publicKey) {
  return hex(await sha256(encodeFields(DOMAIN, 'key', publicKey)))
}

export function pairingCommitment({ deviceId, publicKey, clientNonce, name }) {
  return sha256(encodeFields(DOMAIN, 'commit', deviceId, publicKey, clientNonce, name))
}

export function pairingMessage({ deviceId, pairingId, commitment, desktopNonce }) {
  return encodeFields(DOMAIN, 'pair', deviceId, pairingId, commitment, desktopNonce)
}

/** The six digits both sides show. Each side works them out itself; they are never sent. */
export async function pairingCode({ deviceId, publicKey, clientNonce, name, pairingId, desktopNonce }) {
  const digest = await sha256(encodeFields(DOMAIN, 'code', deviceId, publicKey, clientNonce, name, pairingId, desktopNonce))
  let n = 0
  for (const byte of digest.subarray(0, 6)) n = n * 256 + byte
  return String(n % 1_000_000).padStart(6, '0')
}

export async function requestMessage({ deviceId, action, body, ts, nonce }) {
  return encodeFields(DOMAIN, 'request', deviceId, action, await sha256(encoder.encode(body)), String(ts), nonce)
}

// ---------------------------------------------------------------- pairing and requests

/** The name to send: both sides hash its UTF-8, so no broken characters, and an emoji is never cut in half. */
export function cleanDeviceName(name) {
  const whole = String(name ?? '').replace(/\p{Cs}/gu, '')
  return whole.slice(0, MAX_NAME_CHARS).replace(/\p{Cs}$/u, '')
}

/**
 * Counts one more try, before anything is sent; null, or the moment the next one is possible.
 * One count for the whole browser, not per computer: the server names the computer and is not trusted.
 */
async function takePairingTry(store, now) {
  let retryAt = null
  await store.update('pairing-tries', (record) => {
    const recent = (record?.times ?? []).filter((at) => Math.abs(now - at) < PAIRING_WINDOW_MS)
    if (recent.length >= MAX_PAIRINGS_PER_WINDOW) {
      retryAt = Math.min(...recent) + PAIRING_WINDOW_MS
      return undefined
    }
    return { id: 'pairing-tries', times: [...recent, now] }
  })
  return retryAt
}

/**
 * Pairs this browser with one computer. `call(action, params)` sends one relay action and resolves to its data.
 * `store` is the key store. Resolves once the computer has the request: show `code` until `expiresAt` and wait
 * with WB_PAIR_STATUS. Resolves to `{ limited: true, retryAt }`, with nothing sent, after 5 tries in 10 minutes:
 * every try gives a dishonest server another chance at a matching number. Never call it again by itself after a
 * failure; only the person may start another try.
 * Every run uses a new clientNonce, and the reveal answers exactly one desktopNonce.
 */
export async function startPairing({ store, key, deviceId, name: givenName, call, now = Date.now() }) {
  const retryAt = await takePairingTry(store, now)
  if (retryAt !== null) return { limited: true, retryAt }
  const name = cleanDeviceName(givenName)
  const publicKey = decodeCanonicalBase64(key.publicKey, 32)
  const clientNonce = crypto.getRandomValues(new Uint8Array(32))
  const commitment = await pairingCommitment({ deviceId, publicKey, clientNonce, name })
  const started = await call('WB_PAIR_START', { commitment: bytesToBase64(commitment) })
  const desktopNonce = decodeCanonicalBase64(started?.desktopNonce, 32)
  const pairingId = started?.pairingId
  if (!desktopNonce || typeof pairingId !== 'string' || !/^[0-9a-f]{32}$/.test(pairingId)
      || !Number.isFinite(started.expiresAt)) {
    throw new Error('invalid pairing answer')
  }
  const sig = await sign(key, pairingMessage({ deviceId, pairingId, commitment, desktopNonce }))
  await call('WB_PAIR_REVEAL', {
    pairingId, publicKey: key.publicKey, clientNonce: bytesToBase64(clientNonce), name, sig
  })
  return {
    pairingId,
    expiresAt: Math.min(started.expiresAt, now + PAIRING_WINDOW_MS),
    code: await pairingCode({ deviceId, publicKey, clientNonce, name, pairingId, desktopNonce })
  }
}

/** Params of one signed action. `body` is a string and must be passed on unchanged. Sign again for every retry. */
export async function signRequest({ key, deviceId, action, body, ts = Date.now(), nonce = crypto.getRandomValues(new Uint8Array(16)) }) {
  const sig = await sign(key, await requestMessage({ deviceId, action, body, ts, nonce }))
  return {
    keyId: await deviceKeyId(decodeCanonicalBase64(key.publicKey, 32)),
    ts, nonce: bytesToBase64(nonce), body, sig
  }
}

async function sign(key, message) {
  return bytesToBase64(new Uint8Array(await crypto.subtle.sign(ED25519, key.privateKey, message)))
}

// ---------------------------------------------------------------- the key in this browser

/** false: tell the person to update the browser (or open the page over https). There is no weaker fallback. */
export async function detectDeviceKeySupport(scope = globalThis) {
  const subtle = scope.isSecureContext ? scope.crypto?.subtle : null
  if (!subtle || !scope.indexedDB) return false
  try {
    await subtle.generateKey(ED25519, false, ['sign', 'verify'])
    return true
  } catch {
    return false
  }
}

/** The key for one computer, created on first use; a tab that loses the create race adopts the winner's. */
export async function getOrCreateDeviceKey(store, id) {
  const existing = await store.get(id)
  if (existing) return existing
  // false: scripts of this page can sign with the key but cannot read it out
  const pair = await crypto.subtle.generateKey(ED25519, false, ['sign', 'verify'])
  const record = {
    id,
    privateKey: pair.privateKey,
    publicKey: bytesToBase64(new Uint8Array(await crypto.subtle.exportKey('raw', pair.publicKey)))
  }
  if (await store.add(record)) return record
  const winner = await store.get(id)
  if (!winner) throw new Error('Device key vanished while another tab created it')
  return winner
}

const DB_NAME = 'awd-remote-device-keys'
const STORE_NAME = 'keys'

/** Record id: signed-in account and computer, so accounts on one browser never share a key. */
export function deviceKeyRecordId(accountId, deviceId) {
  return `${accountId}|${deviceId}`
}

export function createIndexedDbDeviceKeyStore(factory = globalThis.indexedDB) {
  // Best effort: without it the browser may evict the key, and the person has to allow this browser again.
  globalThis.navigator?.storage?.persist?.().catch(() => {})
  let opened = null
  const database = () => {
    opened ??= new Promise((resolve, reject) => {
      const request = factory.open(DB_NAME, 1)
      request.onupgradeneeded = () => request.result.createObjectStore(STORE_NAME, { keyPath: 'id' })
      request.onsuccess = () => resolve(request.result)
      request.onerror = () => {
        opened = null
        reject(request.error ?? new Error('IndexedDB open failed'))
      }
    })
    return opened
  }
  const run = async (mode, action) => {
    const db = await database()
    return new Promise((resolve, reject) => {
      const transaction = db.transaction(STORE_NAME, mode)
      const request = action(transaction.objectStore(STORE_NAME))
      let result
      request.onsuccess = () => { result = request.result }
      // oncomplete: a write is durable only once its transaction commits
      transaction.oncomplete = () => resolve(result)
      transaction.onerror = () => reject(transaction.error ?? request.error)
      transaction.onabort = () => reject(transaction.error ?? request.error)
    })
  }
  return {
    get: (id) => run('readonly', (store) => store.get(id)),
    add: async (record) => {
      try {
        await run('readwrite', (store) => store.add(record))
        return true
      } catch (error) {
        if (error?.name === 'ConstraintError') return false
        throw error
      }
    },
    // One transaction for read and write, so tabs cannot both take the last try. Rejects if it was not stored.
    update: async (id, change) => {
      await run('readwrite', (store) => {
        const request = store.get(id)
        request.addEventListener('success', () => {
          const next = change(request.result)
          if (next) store.put(next)
        })
        return request
      })
    },
    remove: async (id) => { await run('readwrite', (store) => store.delete(id)) }
  }
}

/** Same contract in memory, for tests. */
export function createMemoryDeviceKeyStore() {
  const records = new Map()
  return {
    get: async (id) => records.get(id),
    add: async (record) => {
      if (records.has(record.id)) return false
      records.set(record.id, record)
      return true
    },
    update: async (id, change) => {
      const next = change(records.get(id))
      if (next) records.set(id, next)
    },
    remove: async (id) => { records.delete(id) }
  }
}
