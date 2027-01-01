// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 还没传上的录音段在本机的一份（dev-board#3198）：窗口关了、崩溃了，下次打开按原位置接着传。
// 只存在本机的 IndexedDB，会议收尾后删掉。
//   takes  { id, owner, meetingId, fileId, durationMs, done, transcribe }
//   parts  [id, offset] → Blob
// 一场录音由一个窗口占着（Web Locks，窗口没了锁自动放），别的窗口不会去传它正在录的东西。
// 没有 IndexedDB 或 Web Locks、或写不进去时，录音照旧，只是段只在内存里。
const DB = 'awd-recordings'

const supported = () => !!(globalThis.indexedDB && globalThis.navigator?.locks?.request)

function open() {
  return new Promise((resolve, reject) => {
    const request = globalThis.indexedDB.open(DB, 1)
    request.onupgradeneeded = () => {
      request.result.createObjectStore('takes', { keyPath: 'id' })
      request.result.createObjectStore('parts')
    }
    request.onsuccess = () => resolve(request.result)
    request.onerror = () => reject(request.error)
  })
}

/** Runs work(takes, parts) in one transaction; resolves with its request's result once that is on disk. */
async function transact(mode, work) {
  const db = await open()
  try {
    return await new Promise((resolve, reject) => {
      const tx = db.transaction(['takes', 'parts'], mode, { durability: 'strict' })
      const request = work(tx.objectStore('takes'), tx.objectStore('parts'))
      tx.oncomplete = () => resolve(request?.result)
      tx.onerror = tx.onabort = () => reject(tx.error || new Error('RECORDING_STORE'))
    })
  } finally { db.close() }
}

const partsOf = (id, last = Infinity) => IDBKeyRange.bound([id, 0], [id, last])

/** Resolves with the function that lets the take go, once no other window has it. */
function claim(id) {
  return new Promise((resolve, reject) => {
    navigator.locks.request('awd-recording:' + id, () => new Promise((release) => resolve(release))).catch(reject)
  })
}

function handle(record, claimed) {
  let row = { ...record }
  const save = (work) => transact('readwrite', work)
  const kept = {
    /** Everything recorded so far is on this computer, not only in this window. */
    ok: true,
    add: (offset, blob, durationMs) => step(() => {
      row = { ...row, durationMs }
      return save((takes, parts) => { parts.put(blob, [row.id, offset]); takes.put(row) })
    }),
    update: (change) => step(() => {
      row = { ...row, ...change }
      return save((takes) => { takes.put(row) })
    }),
    /** The server has everything up to and including this part. Runs after a failed write too: what stays must never be older than what the server has. */
    drop: (offset) => {
      queue = queue.then(() => save((takes, parts) => { parts.delete(partsOf(row.id, offset)) })).catch(() => {})
      return queue
    },
    /** Leaves the take on this computer for the next window. */
    release: () => { queue = queue.then(() => free?.()); return queue },
    /** The server has it all, or no longer wants it. */
    forget: () => {
      queue = queue.then(() => save((takes, parts) => { takes.delete(row.id); parts.delete(partsOf(row.id)) }))
        .catch(() => {}).then(() => free?.())
      return queue
    },
  }
  let free = null
  // 一场录音的读写按先后排队；有一步没成，后面就不再加，免得中间缺一段
  let queue = claimed.then((release) => { free = release }).catch(() => { kept.ok = false })
  const step = (work) => {
    queue = queue.then(() => (kept.ok ? work() : undefined)).catch(() => { kept.ok = false })
    return queue
  }
  return kept
}

/** A take that starts now. */
export function keepTake(record) {
  if (!supported()) {
    const nothing = async () => {}
    return { ok: false, add: nothing, update: nothing, drop: nothing, release: nothing, forget: nothing }
  }
  const kept = handle(record, claim(record.id))
  kept.update({})
  return kept
}

/** The takes an earlier window left behind for this owner. */
export async function leftTakes(owner) {
  if (!supported()) return []
  try {
    return (await transact('readonly', (takes) => takes.getAll())).filter((one) => one.owner === owner)
  } catch (e) { return [] }
}

/** Waits until no other window has the take, then resolves { record, parts: [{ offset, blob }], kept }, or null when it is finished. */
export async function takeOver(id) {
  const release = await claim(id)
  try {
    const record = await transact('readonly', (takes) => takes.get(id))
    if (record) {
      const offsets = await transact('readonly', (takes, parts) => parts.getAllKeys(partsOf(id)))
      const blobs = await transact('readonly', (takes, parts) => parts.getAll(partsOf(id)))
      return {
        record,
        parts: blobs.map((blob, i) => ({ offset: offsets[i][1], blob })),
        kept: handle(record, Promise.resolve(release)),
      }
    }
  } catch (e) {
    release()
    throw e
  }
  release()
  return null
}
