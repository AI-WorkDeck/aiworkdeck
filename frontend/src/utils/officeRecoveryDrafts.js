// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

const DATABASE = 'awd-office-recovery-v1'
const STORE = 'drafts'

function open() {
  return new Promise((resolve, reject) => {
    const request = indexedDB.open(DATABASE, 1)
    request.onupgradeneeded = () => {
      const store = request.result.createObjectStore(STORE, { keyPath: 'key' })
      store.createIndex('scope', 'scope')
    }
    request.onerror = () => reject(request.error)
    request.onblocked = () => reject(new Error('Recovery storage is blocked'))
    request.onsuccess = () => resolve(request.result)
  })
}

async function transaction(mode, action) {
  const db = await open()
  try {
    return await new Promise((resolve, reject) => {
      const tx = db.transaction(STORE, mode, mode === 'readwrite' ? { durability: 'strict' } : undefined)
      let result
      tx.oncomplete = () => resolve(result)
      tx.onabort = () => reject(tx.error || new Error('Recovery storage write was interrupted'))
      tx.onerror = () => reject(tx.error)
      action(tx.objectStore(STORE), value => { result = value })
    })
  } finally { db.close() }
}

/** Resolve only after the durable transaction completes, never at an individual put's success. */
export function writeOfficeDraft(draft) {
  if (!draft.key || !draft.scope || !Number.isSafeInteger(draft.revision) || draft.revision < 0)
    return Promise.reject(new Error('Invalid recovery draft identity'))
  const record = { ...draft, savedAt: Date.now(), bytes: new Blob([draft.bytes], { type: 'application/octet-stream' }) }
  return transaction('readwrite', (store, result) => {
    const existing = store.get(draft.key)
    existing.onsuccess = () => {
      if (existing.result && existing.result.revision > draft.revision) { result(false); return }
      store.put(record)
      result(true)
    }
  })
}

export async function readOfficeDraft(key) {
  const record = await transaction('readonly', (store, result) => {
    const read = store.get(key)
    read.onsuccess = () => result(read.result || null)
  })
  return record ? { ...record, bytes: new Uint8Array(await record.bytes.arrayBuffer()) } : null
}

export function listOfficeDrafts(scope) {
  return transaction('readonly', (store, result) => {
    const read = store.index('scope').getAll(scope)
    read.onsuccess = () => result(read.result.map(({ bytes, ...metadata }) => metadata).sort((a, b) => b.savedAt - a.savedAt))
  })
}

/** Only a confirmed save of this exact revision may remove its pending draft. */
export function removeOfficeDraft(key, revision) {
  return transaction('readwrite', (store, result) => {
    const read = store.get(key)
    read.onsuccess = () => {
      if (!read.result || read.result.revision !== revision) { result(false); return }
      store.delete(key)
      result(true)
    }
  })
}
