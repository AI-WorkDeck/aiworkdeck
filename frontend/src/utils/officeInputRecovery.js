// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

// The browser and desktop store use the same revision rules. Tombstones prevent
// delayed writes from resurrecting text explicitly discarded or already saved.
export function updateInputRecovery(previous, operation) {
  const state = structuredClone({ entries: {}, discarded: {}, completed: {}, active: {}, ...previous })
  const { action, input, sessionId, entryId, revision } = operation
  if (action === 'lease') {
    state.active[sessionId] = Math.min(Date.now() + 30000, Number(operation.until) || 0)
  } else if (action === 'write') {
    const key = input.sessionId + '/' + input.entryId
    if (input.revision > (state.completed[input.sessionId] || 0) && input.revision > (state.discarded[key] || 0)
        && input.revision > (state.entries[key]?.revision || 0)) state.entries[key] = input
  } else if (action === 'discard') {
    if (state.active[sessionId] > Date.now() && operation.ownerSession !== sessionId) throw Error('INPUT_RECOVERY_ACTIVE')
    const key = sessionId + '/' + entryId
    state.discarded[key] = Math.max(state.discarded[key] || 0, revision)
    if ((state.entries[key]?.revision || 0) <= revision) delete state.entries[key]
  } else if (action === 'complete') {
    state.completed[sessionId] = Math.max(state.completed[sessionId] || 0, revision)
    for (const [key, value] of Object.entries(state.entries)) {
      if (value.sessionId === sessionId && value.revision <= revision) delete state.entries[key]
    }
    for (const [key, value] of Object.entries(state.discarded)) {
      if (key.startsWith(sessionId + '/') && value <= revision) delete state.discarded[key]
    }
  }
  return state
}

/** Records confirmed input fragments, never IME preedit or inferred cursor edits. */
export function createInputRecorder({ write, fileName, onFailure = () => {}, trackPresence = false }) {
  const sessionId = crypto.randomUUID()
  let revision = 0, entry = null, firstInputId = null, queue = Promise.resolve()
  const pending = new Map(), failedEntries = new Set(), entries = new Map()
  const persist = operation => {
    queue = queue.then(() => write(operation)).catch(() => { try { onFailure() } catch {} })
  }
  const heartbeat = () => persist({ action: 'lease', sessionId, until: Date.now() + 30000 })
  let timer
  if (trackPresence) { heartbeat(); timer = setInterval(heartbeat, 10000); timer.unref?.() }
  return {
    close() { if (timer) { clearInterval(timer); timer = null; persist({ action: 'lease', sessionId, until: 0 }) } },
    sessionId,
    event(event) {
      if (event.kind === 'text' && typeof event.text === 'string' && event.text) {
        // A witnessed cell change starts another snippet; no guessed location.
        const location = event.location || {}
        if (entry && location.cell && entry.cell && (entry.cell !== location.cell || entry.sheet !== location.sheet)) entry = null
        if (!entry) {
          firstInputId = event.id
          entry = { sessionId, entryId: crypto.randomUUID(), fileName, text: '',
            sheet: location.sheet || null, cell: location.cell || null }
        }
        if (event.pending && event.id) pending.set(event.id, entry.entryId)
        entry = { ...entry, revision: ++revision, text: entry.text + event.text, at: new Date().toISOString() }
        entries.set(entry.entryId, entry.revision)
        persist({ action: 'write', input: { ...entry } })
      } else if (event.kind === 'applied') {
        pending.delete(event.id)
        if (entry && event.id === firstInputId && event.location) {
          entry = { ...entry, revision: ++revision, sheet: event.location.sheet || null, cell: event.location.cell || null }
          entries.set(entry.entryId, entry.revision)
          persist({ action: 'write', input: { ...entry } })
        }
      } else if (event.kind === 'failed') {
        const owner = pending.get(event.id)
        if (owner) {
          failedEntries.add(owner)
          if (entry?.entryId === owner) entry = null
        }
        pending.delete(event.id) // A later unrelated successful export cannot prove this input survived.
      } else if (event.kind === 'discard' && entry) {
        persist({ action: 'discard', sessionId, ownerSession: sessionId, entryId: entry.entryId, revision: ++revision })
        entries.delete(entry.entryId)
        failedEntries.delete(entry.entryId)
        for (const [id, owner] of pending) if (owner === entry.entryId) pending.delete(id)
        entry = null
      } else if (event.kind === 'submit') entry = null
    },
    snapshot: () => pending.size ? 0 : revision,
    saved(through, check) {
      if (through > 0 && ['ok', 'none'].includes(check)) {
        if (failedEntries.size) {
          for (const [entryId, savedRevision] of entries) {
            if (savedRevision <= through && !failedEntries.has(entryId)) {
              persist({ action: 'discard', sessionId, ownerSession: sessionId, entryId, revision: through })
              entries.delete(entryId)
            }
          }
        } else {
          persist({ action: 'complete', sessionId, revision: through })
          for (const [entryId, savedRevision] of entries) if (savedRevision <= through) entries.delete(entryId)
        }
        if (entry && entry.revision <= through && !failedEntries.has(entry.entryId)) entry = null
      }
    },
    settled: () => queue,
  }
}

/** Web records never leave this browser profile. Transaction completion is the durability boundary. */
export function browserInputStore(scope, indexedDB = globalThis.indexedDB) {
  const open = () => new Promise((resolve, reject) => {
    const request = indexedDB.open('awd-office-input-recovery', 1)
    request.onupgradeneeded = () => request.result.createObjectStore('files')
    request.onsuccess = () => resolve(request.result)
    request.onerror = () => reject(Error('INPUT_RECOVERY_UNAVAILABLE'))
  })
  const transaction = async operation => {
    const db = await open()
    try {
      return await new Promise((resolve, reject) => {
        const tx = db.transaction('files', operation ? 'readwrite' : 'readonly', { durability: 'strict' })
        const store = tx.objectStore('files'), read = store.get(scope)
        let result
        read.onsuccess = () => {
          const state = read.result || {}
          if (operation) store.put(updateInputRecovery(state, operation), scope)
          else result = Object.values(state.entries || {}).map(record => ({ ...record, active: (state.active?.[record.sessionId] || 0) > Date.now() }))
        }
        tx.oncomplete = () => resolve(result)
        tx.onerror = tx.onabort = () => reject(Error('INPUT_RECOVERY_UNAVAILABLE'))
      })
    } finally { db.close() }
  }
  return { list: () => transaction(), write: operation => transaction(operation) }
}

/** Web Locks stay held while a window is alive, even when background timers are throttled. */
export function withInputPresence(store, scope, locks = globalThis.navigator?.locks) {
  if (!locks?.request || !locks?.query) return store
  const prefix = 'awd-office-input:' + scope + ':', held = new Map()
  const activeNames = async () => new Set((await locks.query()).held.map(lock => lock.name))
  return {
    async list() {
      const active = await activeNames(), records = await store.list()
      return records.map(record => ({ ...record, active: record.active || active.has(prefix + record.sessionId) }))
    },
    async write(operation) {
      const name = prefix + operation.sessionId
      if (operation.action === 'lease') {
        if (operation.until > Date.now() && !held.has(name)) {
          await new Promise((resolve, reject) => {
            let release
            const lifetime = new Promise(done => { release = done })
            locks.request(name, { ifAvailable: true }, async lock => {
              if (!lock) { reject(Error('INPUT_RECOVERY_ACTIVE')); return }
              held.set(name, release); resolve(); await lifetime
            }).catch(reject)
          })
        } else if (operation.until <= Date.now()) { held.get(name)?.(); held.delete(name) }
      } else if (operation.action === 'discard' && operation.ownerSession !== operation.sessionId
          && (await activeNames()).has(name)) throw Error('INPUT_RECOVERY_ACTIVE')
      return store.write(operation)
    },
  }
}
